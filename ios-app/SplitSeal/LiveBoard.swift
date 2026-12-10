import CryptoKit
import Security
import SwiftUI
import UIKit

// ─────────────── a live's whiteboard and notes (owner 2026-12-06) ───────────────
// (mirror of android-app/.../LiveBoard.kt)
//
// Besides a photo, video or file from the folder (LiveShow.swift), a streamer can show a whiteboard
// they draw and type on, or a note. Both travel in the live's own show frame (track 5,
// LiveMedia.swift), which rides in every segment, signed and sealed under the live's key with the
// rest: {"board": {...}} or {"note": {...}} where a file is {"show": {...}}. So they need no relay
// pieces of their own, someone who joins sees the whole board at once, and the live's fingerprint
// covers what was drawn and written, and when. Players older than this find no "show" in the frame
// and just show the picture.
//
// The board is a 3:4 page. A stroke is its ink, flags (1 thick, 2 highlighter, its number from bit 2
// up) and points on a 4096 x 4096 grid (three bytes a point, base64): "ink,flags,points". Text typed
// on it ("x") is [ink, big, x, y, text, number], its top-left corner on the same grid. At most
// BOARD_MAX_POINTS points and BOARD_MAX_LABELS texts, so the frame stays small.
//
// The quick path (owner: "fast speed"): the live carries the board about two seconds behind, with the
// picture. So viewers see a line while it's drawn and letters as they're typed, each new bit also
// goes as a tiny note, sealed under the live's key and signed by the streamer (seal-ffi live_comment,
// as a viewer's message is), posted to every relay under a tag made from the live's id
// (POST /typing/<tag>: relay memory only, gone in 15 s). While a board is up, viewers poll their
// nearest relay several times a second, open each note, check it's the streamer's, and draw it at
// once. The board in the live catches up and takes over: a quick line or text it doesn't have a few
// seconds later (undone, say) goes. Lines and texts carry their numbers so the two agree.

let BOARD_MAX_POINTS = 4000
let BOARD_MAX_LABELS = 40
let LABEL_MAX_CHARS = 120
let NOTE_MAX_CHARS = 600
private let GRID: CGFloat = 4095
/// The board's shape: 3 wide by 4 high (a phone held upright).
private let BOARD_RATIO: CGFloat = 3.0 / 4.0
/// Points in one quick note (a note holds 300 characters).
private let FAST_POINTS = 55
/// A quick line or text the live hasn't taken over this long after its last word is dropped.
private let FAST_KEEP_S: TimeInterval = 5

/// The inks: black, blue, red, green, and the highlighter's yellow.
let boardInks: [Color] = [Color(hex: 0x111827), Color(hex: 0x2E7CF6), Color(hex: 0xE0403A), Color(hex: 0x16A34A), Color(hex: 0xF5B400)]
private let MARKER_INK = 4
/// A note's paper: yellow, white, light blue, dark.
let noteColors: [Color] = [Color(hex: 0xFFF4B8), .white, Color(hex: 0xDCEEFD), Color(hex: 0x1F2937)]

/// One line drawn: its points from 0 to 1 across and down the board; `k` its number on the board.
struct BoardStroke: Equatable {
    var ink: Int
    var wide: Bool
    var marker: Bool
    var points: [CGPoint]
    var k = 0
}

/// Text typed on the board (the A tool): its top-left corner (0 to 1), its ink, big or not, its number.
struct BoardLabel: Equatable {
    var ink: Int
    var big: Bool
    var at: CGPoint
    var text: String
    var k = 0
}

/// Something on the board: a line drawn, or text typed (in the order they were put there).
enum BoardItem: Equatable {
    case stroke(BoardStroke)
    case label(BoardLabel)

    var k: Int {
        switch self {
        case .stroke(let s): return s.k
        case .label(let l): return l.k
        }
    }
    var isStroke: Bool { if case .stroke = self { return true } else { return false } }
}

func boardPoints(_ items: [BoardItem]) -> Int {
    items.reduce(0) { n, item in
        if case .stroke(let s) = item { return n + s.points.count }
        return n
    }
}

func boardLabels(_ items: [BoardItem]) -> Int {
    items.reduce(0) { n, item in item.isStroke ? n : n + 1 }
}

private func gridOf(_ v: CGFloat) -> Int { Int((min(max(v, 0), 1) * GRID).rounded()) }

private func flagsOf(_ s: BoardStroke) -> Int { (s.wide ? 1 : 0) | (s.marker ? 2 : 0) | (s.k << 2) }

private func encodePoints(_ pts: [CGPoint]) -> String {
    var b = [UInt8]()
    b.reserveCapacity(pts.count * 3)
    for p in pts {
        let px = gridOf(p.x), py = gridOf(p.y)
        b.append(UInt8(px >> 4))
        b.append(UInt8(((px & 0xF) << 4) | (py >> 8)))
        b.append(UInt8(py & 0xFF))
    }
    return Data(b).base64EncodedString()
}

private func decodePoints(_ b64: String) -> [CGPoint]? {
    guard let bytes = Data(base64Encoded: b64) else { return nil }
    let raw = [UInt8](bytes)
    var pts: [CGPoint] = []
    pts.reserveCapacity(raw.count / 3)
    for k in 0..<(raw.count / 3) {
        let b0 = Int(raw[3 * k]), b1 = Int(raw[3 * k + 1]), b2 = Int(raw[3 * k + 2])
        pts.append(CGPoint(x: CGFloat((b0 << 4) | (b1 >> 4)) / GRID, y: CGFloat(((b1 & 0xF) << 8) | b2) / GRID))
    }
    return pts
}

private func labelArray(_ l: BoardLabel) -> [Any] { [l.ink, l.big ? 1 : 0, gridOf(l.at.x), gridOf(l.at.y), l.text, l.k] }

private func labelOf(_ l: [Any], _ from: Int = 0) -> BoardLabel? {
    guard l.count >= from + 5, let text = l[from + 4] as? String else { return nil }
    func num(_ i: Int) -> Int { i < l.count ? ((l[i] as? NSNumber)?.intValue ?? 0) : 0 }
    return BoardLabel(ink: min(max(num(from), 0), MARKER_INK - 1), big: num(from + 1) == 1,
                      at: CGPoint(x: CGFloat(min(max(num(from + 2), 0), 4095)) / GRID, y: CGFloat(min(max(num(from + 3), 0), 4095)) / GRID),
                      text: String(text.prefix(LABEL_MAX_CHARS)), k: num(from + 5))
}

/// A whiteboard or a note on show in a live, instead of something from the folder.
enum LiveExtra: Equatable {
    case board(id: String, items: [BoardItem])
    case note(id: String, text: String, color: Int)

    func frame() -> Data {
        let o: [String: Any]
        switch self {
        case .board(let id, let items):
            var s: [String] = []
            var x: [[Any]] = []
            for item in items {
                switch item {
                case .stroke(let st): s.append("\(st.ink),\(flagsOf(st)),\(encodePoints(st.points))")
                case .label(let l): if !l.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { x.append(labelArray(l)) }
                }
            }
            var board: [String: Any] = ["id": id, "s": s]
            if !x.isEmpty { board["x"] = x }
            o = ["board": board]
        case .note(let id, let text, let color):
            o = ["note": ["id": id, "t": text, "c": color]]
        }
        return (try? JSONSerialization.data(withJSONObject: o)) ?? Data()
    }
}

func newExtraId() -> String {
    var b = [UInt8](repeating: 0, count: 6)
    _ = SecRandomCopyBytes(kSecRandomDefault, b.count, &b)
    return b.map { String(format: "%02x", $0) }.joined()
}

/// A show frame that is a board or a note (else nil: a file's frame, or nothing sound).
func parseLiveExtra(_ data: Data) -> LiveExtra? {
    guard let o = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else { return nil }
    if let n = o["note"] as? [String: Any] {
        let t = String((n["t"] as? String ?? "").prefix(NOTE_MAX_CHARS))
        guard !t.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
        let c = (n["c"] as? NSNumber)?.intValue ?? 0
        return .note(id: String((n["id"] as? String ?? "").prefix(16)), text: t, color: min(max(c, 0), noteColors.count - 1))
    }
    guard let b = o["board"] as? [String: Any] else { return nil }
    var total = 0
    var items: [BoardItem] = []
    for item in (b["s"] as? [String]) ?? [] {
        let parts = item.split(separator: ",", maxSplits: 2, omittingEmptySubsequences: false)
        guard parts.count == 3, let ink = Int(parts[0]), let flags = Int(parts[1]),
              let pts = decodePoints(String(parts[2])), !pts.isEmpty else { continue }
        if total + pts.count > BOARD_MAX_POINTS { break }
        total += pts.count
        items.append(.stroke(BoardStroke(ink: min(max(ink, 0), boardInks.count - 1), wide: flags & 1 != 0, marker: flags & 2 != 0,
                                         points: pts, k: flags >> 2)))
    }
    for l in ((b["x"] as? [[Any]]) ?? []).prefix(BOARD_MAX_LABELS) {
        guard let lab = labelOf(l), !lab.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { continue }
        items.append(.label(lab))
    }
    return .board(id: String((b["id"] as? String ?? "").prefix(16)), items: items)
}

// ── the quick path ──

/// The relay tag a live's quick board notes go under.
func boardFastTag(_ stream: String) -> String {
    var bytes = [UInt8]()
    let chars = Array(stream.utf8)
    var i = 0
    while i + 1 < chars.count {
        bytes.append(UInt8(String(bytes: chars[i..<i + 2], encoding: .ascii) ?? "", radix: 16) ?? 0)
        i += 2
    }
    var d = SHA256()
    d.update(data: Data("DSCP-2/live-board-fast".utf8))
    d.update(data: Data(bytes))
    return d.finalize().map { String(format: "%02x", $0) }.joined()
}

private func compactJSON(_ o: Any) -> String? {
    (try? JSONSerialization.data(withJSONObject: o)).flatMap { String(data: $0, encoding: .utf8) }
}

/// A piece of a line being drawn: {"s": [board, number, piece, ink, flags, points]}.
func fastStrokeNote(_ boardId: String, _ s: BoardStroke, _ piece: Int, _ pts: [CGPoint]) -> String? {
    compactJSON(["s": [boardId, s.k, piece, s.ink, flagsOf(s), encodePoints(pts)] as [Any]])
}

/// Text being typed: {"l": [board, ink, big, x, y, text, number]}; nil if it doesn't fit a note.
func fastLabelNote(_ boardId: String, _ l: BoardLabel) -> String? {
    guard let t = compactJSON(["l": ([boardId] as [Any]) + labelArray(l)]), t.utf8.count <= 300 else { return nil }
    return t
}

/// What a viewer has from the quick path, newer than the board in the live.
final class FastInk: @unchecked Sendable {
    private struct Line {
        var ink: Int
        var flags: Int
        var pieces: [Int: [CGPoint]]
        var at: Date
    }
    private let lock = NSLock()
    private var lines: [String: Line] = [:]
    private var texts: [String: (BoardLabel, Date)] = [:]

    /// One opened note. True if something changed.
    func take(_ text: String, now: Date) -> Bool {
        guard let o = (try? JSONSerialization.jsonObject(with: Data(text.utf8))) as? [String: Any] else { return false }
        return lock.withLock { () -> Bool in
            if let a = o["s"] as? [Any], a.count >= 6, let board = a[0] as? String, let b64 = a[5] as? String,
               let pts = decodePoints(b64) {
                func num(_ i: Int) -> Int { (a[i] as? NSNumber)?.intValue ?? 0 }
                let key = "\(board):\(num(1))"
                var line = lines[key] ?? Line(ink: min(max(num(3), 0), boardInks.count - 1), flags: num(4), pieces: [:], at: now)
                if line.pieces.count > BOARD_MAX_POINTS / FAST_POINTS { return false }
                line.pieces[num(2)] = pts
                line.at = now
                lines[key] = line
                return true
            }
            if let a = o["l"] as? [Any], a.count >= 6, let board = a[0] as? String, let l = labelOf(a, 1) {
                texts["\(board):\(l.k)"] = (l, now)
                return true
            }
            return false
        }
    }

    /// Drop what the live should have by now. True if something went.
    func prune(now: Date) -> Bool {
        lock.withLock {
            let before = lines.count + texts.count
            lines = lines.filter { now.timeIntervalSince($0.value.at) <= FAST_KEEP_S }
            texts = texts.filter { now.timeIntervalSince($0.value.1) <= FAST_KEEP_S }
            return lines.count + texts.count != before
        }
    }

    /// A board's drawing came from the streamer or host: its lines and texts numbered up to `upTo` that aren't
    /// in it (`present`) were undone or cleared, so the quick ones go too. True if any went.
    func dropAbsent(_ boardId: String, upTo: Int, present: Set<Int>) -> Bool {
        lock.withLock {
            let before = lines.count + texts.count
            func gone(_ key: String) -> Bool {
                guard key.hasPrefix(boardId + ":"), let k = Int(key.dropFirst(boardId.count + 1)) else { return false }
                return k <= upTo && !present.contains(k)
            }
            lines = lines.filter { !gone($0.key) }
            texts = texts.filter { !gone($0.key) }
            return lines.count + texts.count != before
        }
    }

    func items(_ boardId: String) -> [BoardItem] {
        lock.withLock {
            var out: [BoardItem] = []
            for (key, line) in lines where key.hasPrefix(boardId + ":") {
                let k = Int(key.dropFirst(boardId.count + 1)) ?? 0
                let pts = line.pieces.keys.sorted().flatMap { line.pieces[$0] ?? [] }
                out.append(.stroke(BoardStroke(ink: line.ink, wide: line.flags & 1 != 0, marker: line.flags & 2 != 0, points: pts, k: k)))
            }
            for (key, t) in texts where key.hasPrefix(boardId + ":") { out.append(.label(t.0)) }
            return out
        }
    }
}

/// The board in the live, with the quick path's newer lines and text over it.
func mergeFast(_ items: [BoardItem], _ fast: [BoardItem]) -> [BoardItem] {
    if fast.isEmpty { return items }
    var out = items
    for f in fast {
        let i = f.k == 0 ? nil : out.firstIndex { $0.isStroke == f.isStroke && $0.k == f.k }
        guard let i else {
            out.append(f)
            continue
        }
        // a line: whichever has more of it; text: the quick one is the newer
        if case .stroke(let fs) = f, case .stroke(let have) = out[i] {
            if fs.points.count > have.points.count { out[i] = f }
        } else {
            out[i] = f
        }
    }
    return out
}

/// The pen: its ink, highlighter, thick. An editor keeps its own unless given one that should outlive
/// it: a meeting's document gets a fresh editor for each page, and the pen stays as picked.
final class BoardTools: ObservableObject {
    @Published var ink = 0
    @Published var marker = false
    @Published var wide = false
}

/// The board's size inside a space: 3:4 (or `ratio`, width / height: a slide's), as big as fits.
private func boardFit(_ size: CGSize, _ ratio: CGFloat = BOARD_RATIO) -> CGSize {
    guard size.width > 0, size.height > 0, ratio > 0 else { return .zero }
    return size.width / size.height > ratio
        ? CGSize(width: size.height * ratio, height: size.height)
        : CGSize(width: size.width, height: size.width / ratio)
}

/// The inks as UIKit colours, for drawing onto a picture away from the screen.
private let boardUIInks: [UIColor] = [0x111827, 0x2E7CF6, 0xE0403A, 0x16A34A, 0xF5B400].map { (v: Int) in
    UIColor(red: CGFloat((v >> 16) & 0xFF) / 255, green: CGFloat((v >> 8) & 0xFF) / 255, blue: CGFloat(v & 0xFF) / 255, alpha: 1)
}

/// The board's lines and text drawn with UIKit into the current context (pushed, counting from the
/// top), `size` big and sized by it as on screen: a meeting's slide or photo the host draws on goes
/// out to everyone like this (MeetSession.drawInk). Any thread.
func drawBoardUIKit(_ size: CGSize, _ items: [BoardItem]) {
    for item in items {
        guard case .stroke(let s) = item, !s.points.isEmpty else { continue }
        let color = s.marker ? boardUIInks[MARKER_INK].withAlphaComponent(0.4) : boardUIInks[min(max(s.ink, 0), boardUIInks.count - 1)]
        let width = size.width * (s.marker ? 0.04 : (s.wide ? 0.016 : 0.0065))
        let first = CGPoint(x: s.points[0].x * size.width, y: s.points[0].y * size.height)
        color.set()
        if s.points.count == 1 {
            UIBezierPath(ovalIn: CGRect(x: first.x - width / 2, y: first.y - width / 2, width: width, height: width)).fill()
            continue
        }
        let path = UIBezierPath()
        path.move(to: first)
        for p in s.points.dropFirst() { path.addLine(to: CGPoint(x: p.x * size.width, y: p.y * size.height)) }
        path.lineWidth = width
        path.lineCapStyle = .round
        path.lineJoinStyle = .round
        path.stroke()
    }
    for item in items {
        guard case .label(let l) = item, !l.text.isEmpty else { continue }
        let origin = CGPoint(x: l.at.x * size.width, y: l.at.y * size.height)
        let attrs: [NSAttributedString.Key: Any] = [
            .font: UIFont.systemFont(ofSize: labelSize(l.big, size.width), weight: .semibold),
            .foregroundColor: boardUIInks[min(max(l.ink, 0), boardUIInks.count - 1)],
        ]
        (l.text as NSString).draw(
            with: CGRect(x: origin.x, y: origin.y, width: max(1, size.width - origin.x), height: max(1, size.height - origin.y)),
            options: [.usesLineFragmentOrigin], attributes: attrs, context: nil
        )
    }
}

/// The size text is on the board, for a board this wide.
private func labelSize(_ big: Bool, _ boardWidth: CGFloat) -> CGFloat { boardWidth * (big ? 0.075 : 0.05) }

/// Everything on the board: lines, then text over them (sized by the board, the same on every screen).
private func drawBoard(_ ctx: inout GraphicsContext, _ size: CGSize, _ items: [BoardItem]) {
    for item in items {
        guard case .stroke(let s) = item, !s.points.isEmpty else { continue }
        let color = s.marker ? boardInks[MARKER_INK].opacity(0.4) : boardInks[s.ink]
        let width = size.width * (s.marker ? 0.04 : (s.wide ? 0.016 : 0.0065))
        let first = CGPoint(x: s.points[0].x * size.width, y: s.points[0].y * size.height)
        if s.points.count == 1 {
            ctx.fill(Path(ellipseIn: CGRect(x: first.x - width / 2, y: first.y - width / 2, width: width, height: width)), with: .color(color))
            continue
        }
        var path = Path()
        path.move(to: first)
        for p in s.points.dropFirst() { path.addLine(to: CGPoint(x: p.x * size.width, y: p.y * size.height)) }
        ctx.stroke(path, with: .color(color), style: StrokeStyle(lineWidth: width, lineCap: .round, lineJoin: .round))
    }
    for item in items {
        guard case .label(let l) = item, !l.text.isEmpty else { continue }
        let text = Text(l.text).font(.system(size: labelSize(l.big, size.width), weight: .semibold)).foregroundColor(boardInks[l.ink])
        let origin = CGPoint(x: l.at.x * size.width, y: l.at.y * size.height)
        ctx.draw(text, in: CGRect(x: origin.x, y: origin.y, width: max(1, size.width - origin.x), height: max(1, size.height - origin.y)))
    }
}

/// A meeting's page as the others see it on their own phone (MeetDeck.swift): the page's picture, as big as
/// fits at its shape (`ratio`, width / height), with `items` drawn over it.
struct PageView: View {
    let paper: UIImage
    let ratio: CGFloat
    let items: [BoardItem]
    var body: some View {
        GeometryReader { geo in
            let fit = boardFit(geo.size, ratio)
            Canvas { ctx, size in drawBoard(&ctx, size, items) }
                .frame(width: fit.width, height: fit.height)
                .background(Image(uiImage: paper).resizable())
                .frame(width: geo.size.width, height: geo.size.height)
        }
    }
}

/// The board as viewers see it: a white 3:4 page in the middle of the space.
struct BoardView: View {
    let items: [BoardItem]
    var body: some View {
        GeometryReader { geo in
            let fit = boardFit(geo.size)
            Canvas { ctx, size in drawBoard(&ctx, size, items) }
                .frame(width: fit.width, height: fit.height)
                .background(Color.white).clipShape(RoundedRectangle(cornerRadius: 12))
                .frame(width: geo.size.width, height: geo.size.height)
        }
    }
}

/// My whiteboard while I'm live: pick an ink and draw with a finger, or the A tool: tap the board and
/// type right there. Everything goes to viewers two ways: on the quick path (`onFast`, about a tenth
/// of a second apart) and in the live itself (`onChange`, a few times a second; what a viewer who
/// joins later sees). Undo (the last line or text) and clear.
///
/// In a meeting the host draws on what they present with it (MeetViews.swift): the board is then the
/// slide's or photo's shape (`ratio`, width / height) with the picture under the ink (`paper`), and
/// `onChange` comes every `every` seconds while drawing (a meeting's picture is live, not seconds behind).
struct BoardEditor: View {
    let ratio: CGFloat
    let paper: UIImage?
    let every: TimeInterval
    let onFast: (String) -> Void
    let onChange: ([BoardItem]) -> Void
    /// The board as I draw it, kept here: a quick next line builds on the last one even before the
    /// live has handed it back (it would otherwise start from the board as it was, and lose a line).
    @State private var items: [BoardItem]
    @State private var boardId: String
    @StateObject private var tools: BoardTools
    private var ink: Int {
        get { tools.ink }
        nonmutating set { tools.ink = newValue }
    }
    private var marker: Bool {
        get { tools.marker }
        nonmutating set { tools.marker = newValue }
    }
    private var wide: Bool {
        get { tools.wide }
        nonmutating set { tools.wide = newValue }
    }
    /// The line being drawn, its number, and the board as it was when it started.
    @State private var current: [CGPoint] = []
    @State private var strokeK = 0
    @State private var base: [BoardItem]?
    @State private var lastSent = Date.distantPast
    /// The quick path: how much of the line has gone, in how many pieces.
    @State private var fastSent = 0
    @State private var fastPiece = 0
    @State private var lastFast = Date.distantPast
    /// Every line and text gets a number of its own, never used twice on this board.
    @State private var serial: Int
    /// The A tool: on, then a tap on the board starts text there, typed in place.
    @State private var texting = false
    @State private var typing: BoardLabel?
    @FocusState private var typingFocus: Bool

    init(
        id: String, items: [BoardItem], ratio: CGFloat? = nil, paper: UIImage? = nil, every: TimeInterval = 0.25,
        tools: BoardTools? = nil, onFast: @escaping (String) -> Void = { _ in }, onChange: @escaping ([BoardItem]) -> Void
    ) {
        _tools = StateObject(wrappedValue: tools ?? BoardTools())
        self.ratio = ratio ?? BOARD_RATIO
        self.paper = paper
        self.every = every
        self.onFast = onFast
        self.onChange = onChange
        _items = State(initialValue: items)
        _boardId = State(initialValue: id)
        _serial = State(initialValue: items.map(\.k).max() ?? 0)
    }

    private func commit(_ s: [BoardItem]) {
        items = s
        onChange(s)
    }

    private func nextK() -> Int {
        serial += 1
        return serial
    }

    private var drawingStroke: BoardStroke { BoardStroke(ink: ink, wide: wide, marker: marker, points: current, k: strokeK) }
    private var shown: [BoardItem] { base.map { $0 + [.stroke(drawingStroke)] } ?? items }

    /// The points of the line not sent yet (with the one before, so the pieces join), in notes.
    private func flushFast(_ s: BoardStroke) {
        var from = fastSent
        while from < s.points.count {
            let start = max(from - 1, 0)
            let end = min(s.points.count, start + FAST_POINTS)
            if let note = fastStrokeNote(boardId, s, fastPiece, Array(s.points[start..<end])) { onFast(note) }
            fastPiece += 1
            from = end
        }
        fastSent = from
    }

    private func typed(_ t: String) {
        guard let l = typing else { return }
        // Return ends the text
        if t.contains("\n") {
            typing?.text = String(t.replacingOccurrences(of: "\n", with: "").prefix(LABEL_MAX_CHARS))
            finishTyping()
            return
        }
        var now = l
        now.text = String(t.prefix(LABEL_MAX_CHARS))
        typing = now
        if let note = fastLabelNote(boardId, now) { onFast(note) } // every letter, on the quick path
        if Date().timeIntervalSince(lastSent) > every {
            lastSent = Date()
            onChange(items + [.label(now)])
        }
    }

    private func finishTyping() {
        guard var l = typing else { return }
        typing = nil
        texting = false
        typingFocus = false
        l.text = l.text.trimmingCharacters(in: .whitespacesAndNewlines)
        if l.text.isEmpty {
            onChange(items) // the empty box goes from viewers' boards
        } else {
            commit(items + [.label(l)])
            if let note = fastLabelNote(boardId, l) { onFast(note) }
        }
    }

    var body: some View {
        let full = boardPoints(items) >= BOARD_MAX_POINTS
        let canType = boardLabels(items) < BOARD_MAX_LABELS
        VStack(spacing: 6) {
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    ForEach(0..<MARKER_INK, id: \.self) { i in
                        let on = !marker && ink == i
                        Circle().fill(boardInks[i]).frame(width: 30, height: 30)
                            .overlay(Circle().strokeBorder(on ? Color.white : Color.white.opacity(0.4), lineWidth: on ? 3 : 1))
                            .onTapGesture {
                                ink = i
                                marker = false
                                typing?.ink = i // text being typed takes the ink too
                            }
                    }
                    tool("highlighter", "Highlighter", on: marker) { marker.toggle() }
                    tool("lineweight", "Thick", on: wide && !marker) {
                        wide.toggle()
                        marker = false
                        typing?.big = wide
                    }
                    // A: type on the board itself
                    Button(action: { if typing != nil { finishTyping() } else { texting.toggle() } }) {
                        Text("A").font(.system(size: 18, weight: .bold))
                            .foregroundColor(texting || typing != nil ? .dvInk : (canType ? .white : .white.opacity(0.4)))
                            .frame(width: 34, height: 34)
                            .background(texting || typing != nil ? Color.white : Color.black.opacity(0.6)).clipShape(Circle())
                    }
                    .buttonStyle(.plain)
                    .disabled(!canType && typing == nil)
                    .accessibilityLabel("Text")
                    tool("arrow.uturn.backward", "Undo", enabled: !items.isEmpty && typing == nil) { commit(Array(items.dropLast())) }
                    tool("trash", "Clear the board", enabled: !items.isEmpty && typing == nil) { commit([]) }
                    if typing != nil {
                        Text("Typing: tap the board or Return to finish").font(.system(size: 12)).foregroundColor(.white)
                    } else if texting {
                        Text("Tap the board where the text goes").font(.system(size: 12)).foregroundColor(.white)
                    } else if full {
                        Text("Board full: clear or undo to draw more").font(.system(size: 12)).foregroundColor(Color(hex: 0xFFC857))
                    }
                }
                .padding(.horizontal, 12)
            }
            GeometryReader { geo in
                let fit = boardFit(geo.size, ratio)
                ZStack(alignment: .topLeading) {
                    Canvas { ctx, size in drawBoard(&ctx, size, shown) }
                        .frame(width: fit.width, height: fit.height)
                        .background(paperLayer) // a meeting's slide or photo, under the ink
                        .background(Color.white).clipShape(RoundedRectangle(cornerRadius: paper == nil ? 12 : 4))
                        .contentShape(Rectangle())
                        .gesture(
                            DragGesture(minimumDistance: 0)
                                .onChanged { v in
                                    guard fit.width > 0, fit.height > 0, !texting, typing == nil else { return }
                                    let n = CGPoint(x: min(max(v.location.x / fit.width, 0), 1), y: min(max(v.location.y / fit.height, 0), 1))
                                    guard let b = base else {
                                        if boardPoints(items) < BOARD_MAX_POINTS {
                                            base = items
                                            current = [n]
                                            strokeK = nextK()
                                            fastSent = 0
                                            fastPiece = 0
                                        }
                                        return
                                    }
                                    // a point every few pixels: smooth enough, and the board stays small
                                    let far = current.last.map { hypot(Double(n.x - $0.x), Double(n.y - $0.y)) > 0.006 } ?? true
                                    if far && boardPoints(b) + current.count < BOARD_MAX_POINTS { current.append(n) }
                                    if Date().timeIntervalSince(lastFast) > 0.09 {
                                        lastFast = Date()
                                        flushFast(drawingStroke) // the quick path
                                    }
                                    if Date().timeIntervalSince(lastSent) > every {
                                        lastSent = Date()
                                        onChange(b + [.stroke(drawingStroke)]) // the live itself
                                    }
                                }
                                .onEnded { v in
                                    if typing != nil {
                                        finishTyping() // a tap away from the text ends it
                                        return
                                    }
                                    if texting {
                                        // text starts where tapped (kept a little in from the right and bottom)
                                        guard fit.width > 0, fit.height > 0 else { return }
                                        let at = CGPoint(x: min(max(v.location.x / fit.width, 0), 0.9), y: min(max(v.location.y / fit.height, 0), 0.94))
                                        typing = BoardLabel(ink: marker ? 0 : ink, big: wide, at: at, text: "", k: nextK())
                                        return
                                    }
                                    if let b = base, !current.isEmpty {
                                        let s = drawingStroke
                                        flushFast(s)
                                        commit(b + [.stroke(s)])
                                    }
                                    base = nil
                                    current = []
                                }
                        )
                    // the text being typed: right on the board, as viewers see it
                    if let l = typing {
                        TextField("Type here", text: Binding(get: { typing?.text ?? "" }, set: { typed($0) }), axis: .vertical)
                            .font(.system(size: labelSize(l.big, fit.width), weight: .semibold))
                            .foregroundColor(boardInks[l.ink])
                            .focused($typingFocus)
                            .frame(width: max(1, fit.width * (1 - l.at.x)), alignment: .leading)
                            .overlay(RoundedRectangle(cornerRadius: 4).stroke(Color(hex: 0x2E7CF6).opacity(0.35), lineWidth: 1))
                            .offset(x: fit.width * l.at.x, y: fit.height * l.at.y)
                            .onAppear { typingFocus = true }
                    }
                }
                .frame(width: fit.width, height: fit.height)
                .frame(width: geo.size.width, height: geo.size.height)
            }
        }
    }

    @ViewBuilder private var paperLayer: some View {
        if let paper { Image(uiImage: paper).resizable() }
    }

    private func tool(_ icon: String, _ label: String, on: Bool = false, enabled: Bool = true, _ action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: icon).font(.system(size: 15, weight: .semibold))
                .foregroundColor(on ? .dvInk : (enabled ? .white : .white.opacity(0.4)))
                .frame(width: 34, height: 34).background(on ? Color.white : Color.black.opacity(0.6)).clipShape(Circle())
        }
        .buttonStyle(.plain)
        .disabled(!enabled)
        .accessibilityLabel(label)
    }
}

/// A note as viewers see it: big on its paper, smaller the longer it is.
struct NoteView: View {
    let text: String
    let color: Int
    var body: some View {
        let short = text.count < 60
        let size: CGFloat = text.count < 40 ? 30 : (text.count < 120 ? 24 : (text.count < 300 ? 19 : 16))
        let card = Text(text)
            .font(.system(size: size, weight: short ? .bold : .medium))
            .foregroundColor(color == noteColors.count - 1 ? .white : Color(hex: 0x111827))
            .multilineTextAlignment(short ? .center : .leading)
            .frame(maxWidth: .infinity, alignment: short ? .center : .leading)
            .padding(22)
            .background(noteColors[min(max(color, 0), noteColors.count - 1)])
            .clipShape(RoundedRectangle(cornerRadius: 18))
        ViewThatFits(in: .vertical) {
            card
            ScrollView { card }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}

/// Write (or change) the note viewers see.
struct NoteEditorSheet: View {
    let changing: Bool
    let onShow: (String, Int) -> Void
    let onCancel: () -> Void
    @State private var text: String
    @State private var color: Int

    init(text: String, color: Int, changing: Bool, onShow: @escaping (String, Int) -> Void, onCancel: @escaping () -> Void) {
        self.changing = changing
        self.onShow = onShow
        self.onCancel = onCancel
        _text = State(initialValue: text)
        _color = State(initialValue: color)
    }

    var body: some View {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        NavigationStack {
            VStack(alignment: .leading, spacing: 14) {
                TextField("An agenda, a question, the main points…", text: $text, axis: .vertical)
                    .lineLimit(3...8).font(.system(size: 16))
                    .padding(12).background(fieldBg).clipShape(RoundedRectangle(cornerRadius: 12))
                    .onChange(of: text) { _, v in if v.count > NOTE_MAX_CHARS { text = String(v.prefix(NOTE_MAX_CHARS)) } }
                HStack(spacing: 10) {
                    ForEach(noteColors.indices, id: \.self) { i in
                        Circle().fill(noteColors[i]).frame(width: 30, height: 30)
                            .overlay(Circle().strokeBorder(color == i ? Color.dvInk : Color.black.opacity(0.2), lineWidth: color == i ? 3 : 1))
                            .onTapGesture { color = i }
                    }
                    Spacer()
                    Text("\(text.count)/\(NOTE_MAX_CHARS)").font(.system(size: 12)).foregroundColor(.dvSub)
                }
                Spacer()
            }
            .padding(20)
            .navigationTitle(changing ? "Change the note" : "A note for viewers")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel", action: onCancel) }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Show") { onShow(trimmed, color) }.disabled(trimmed.isEmpty)
                }
            }
        }
        .presentationDetents([.medium, .large])
    }
}
