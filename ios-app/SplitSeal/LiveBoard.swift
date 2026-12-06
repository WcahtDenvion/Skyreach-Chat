import Security
import SwiftUI
import UIKit

// ─────────────── a live's whiteboard and notes (owner 2026-12-06) ───────────────
// (mirror of android-app/.../LiveBoard.kt)
//
// Besides a photo, video or file from the folder (LiveShow.swift), a streamer can show a whiteboard
// they draw on, or a note they type. Both travel in the live's own show frame (track 5,
// LiveMedia.swift), which rides in every segment, signed and sealed under the live's key with the
// rest: {"board": {...}} or {"note": {...}} where a file is {"show": {...}}. So they need no relay or
// piece of their own, someone who joins sees the whole board at once, and the live's fingerprint
// covers what was drawn and written, and when. Players older than this find no "show" in the frame
// and just show the picture.
//
// The board is a 3:4 page. A stroke is its ink, whether it's thick or a highlighter, and its points
// on a 4096 x 4096 grid (three bytes a point, base64): "ink,flags,points". At most BOARD_MAX_POINTS
// points in all, so the frame stays small.

let BOARD_MAX_POINTS = 4000
let NOTE_MAX_CHARS = 600
private let GRID: CGFloat = 4095
/// The board's shape: 3 wide by 4 high (a phone held upright).
private let BOARD_RATIO: CGFloat = 3.0 / 4.0

/// The inks: black, blue, red, green, and the highlighter's yellow.
let boardInks: [Color] = [Color(hex: 0x111827), Color(hex: 0x2E7CF6), Color(hex: 0xE0403A), Color(hex: 0x16A34A), Color(hex: 0xF5B400)]
private let MARKER_INK = 4
/// A note's paper: yellow, white, light blue, dark.
let noteColors: [Color] = [Color(hex: 0xFFF4B8), .white, Color(hex: 0xDCEEFD), Color(hex: 0x1F2937)]

/// One line drawn: its points from 0 to 1 across and down the board.
struct BoardStroke: Equatable {
    var ink: Int
    var wide: Bool
    var marker: Bool
    var points: [CGPoint]
}

func boardPoints(_ strokes: [BoardStroke]) -> Int { strokes.reduce(0) { $0 + $1.points.count } }

/// A whiteboard or a note on show in a live, instead of something from the folder.
enum LiveExtra: Equatable {
    case board(id: String, strokes: [BoardStroke])
    case note(id: String, text: String, color: Int)

    func frame() -> Data {
        let o: [String: Any]
        switch self {
        case .board(let id, let strokes):
            let s: [String] = strokes.map { st in
                var b = [UInt8]()
                b.reserveCapacity(st.points.count * 3)
                for p in st.points {
                    let x = Int((min(max(p.x, 0), 1) * GRID).rounded())
                    let y = Int((min(max(p.y, 0), 1) * GRID).rounded())
                    b.append(UInt8(x >> 4))
                    b.append(UInt8(((x & 0xF) << 4) | (y >> 8)))
                    b.append(UInt8(y & 0xFF))
                }
                let flags = (st.wide ? 1 : 0) | (st.marker ? 2 : 0)
                return "\(st.ink),\(flags),\(Data(b).base64EncodedString())"
            }
            o = ["board": ["id": id, "s": s]]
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
    var strokes: [BoardStroke] = []
    for item in (b["s"] as? [String]) ?? [] {
        let parts = item.split(separator: ",", maxSplits: 2, omittingEmptySubsequences: false)
        guard parts.count == 3, let ink = Int(parts[0]), let flags = Int(parts[1]),
              let bytes = Data(base64Encoded: String(parts[2])) else { continue }
        let raw = [UInt8](bytes)
        let n = raw.count / 3
        if n == 0 { continue }
        if total + n > BOARD_MAX_POINTS { break }
        var pts: [CGPoint] = []
        pts.reserveCapacity(n)
        for k in 0..<n {
            let b0 = Int(raw[3 * k]), b1 = Int(raw[3 * k + 1]), b2 = Int(raw[3 * k + 2])
            pts.append(CGPoint(x: CGFloat((b0 << 4) | (b1 >> 4)) / GRID, y: CGFloat(((b1 & 0xF) << 8) | b2) / GRID))
        }
        total += n
        strokes.append(BoardStroke(ink: min(max(ink, 0), boardInks.count - 1), wide: flags & 1 != 0, marker: flags & 2 != 0, points: pts))
    }
    return .board(id: String((b["id"] as? String ?? "").prefix(16)), strokes: strokes)
}

/// The board's size inside a space: 3:4, as big as fits.
private func boardFit(_ size: CGSize) -> CGSize {
    guard size.width > 0, size.height > 0 else { return .zero }
    return size.width / size.height > BOARD_RATIO
        ? CGSize(width: size.height * BOARD_RATIO, height: size.height)
        : CGSize(width: size.width, height: size.width / BOARD_RATIO)
}

private func drawStrokes(_ ctx: inout GraphicsContext, _ size: CGSize, _ strokes: [BoardStroke]) {
    for s in strokes where !s.points.isEmpty {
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
}

/// The board as viewers see it: a white 3:4 page in the middle of the space.
struct BoardView: View {
    let strokes: [BoardStroke]
    var body: some View {
        GeometryReader { geo in
            let fit = boardFit(geo.size)
            Canvas { ctx, size in drawStrokes(&ctx, size, strokes) }
                .frame(width: fit.width, height: fit.height)
                .background(Color.white).clipShape(RoundedRectangle(cornerRadius: 12))
                .frame(width: geo.size.width, height: geo.size.height)
        }
    }
}

/// My whiteboard while I'm live: pick an ink, draw with a finger, and each stroke goes to viewers
/// (while drawing too, a few times a second). Undo and clear.
struct BoardEditor: View {
    let onChange: ([BoardStroke]) -> Void
    /// The board as I draw it, kept here: a quick next stroke builds on the last one even before the
    /// live has handed it back (it would otherwise start from the board as it was, and lose a line).
    @State private var strokes: [BoardStroke]
    @State private var ink = 0
    @State private var marker = false
    @State private var wide = false
    /// The stroke being drawn, and the board as it was when it started.
    @State private var current: [CGPoint] = []
    @State private var base: [BoardStroke]?
    @State private var lastSent = Date.distantPast

    init(strokes: [BoardStroke], onChange: @escaping ([BoardStroke]) -> Void) {
        self.onChange = onChange
        _strokes = State(initialValue: strokes)
    }

    private func commit(_ s: [BoardStroke]) {
        strokes = s
        onChange(s)
    }

    private var drawing: BoardStroke { BoardStroke(ink: ink, wide: wide, marker: marker, points: current) }
    private var shown: [BoardStroke] { base.map { $0 + [drawing] } ?? strokes }

    var body: some View {
        let full = boardPoints(strokes) >= BOARD_MAX_POINTS
        VStack(spacing: 6) {
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    ForEach(0..<MARKER_INK, id: \.self) { i in
                        let on = !marker && ink == i
                        Circle().fill(boardInks[i]).frame(width: 30, height: 30)
                            .overlay(Circle().strokeBorder(on ? Color.white : Color.white.opacity(0.4), lineWidth: on ? 3 : 1))
                            .onTapGesture { ink = i; marker = false }
                    }
                    tool("highlighter", "Highlighter", on: marker) { marker.toggle() }
                    tool("lineweight", "Thick", on: wide && !marker) { wide.toggle(); marker = false }
                    tool("arrow.uturn.backward", "Undo", enabled: !strokes.isEmpty) { commit(Array(strokes.dropLast())) }
                    tool("trash", "Clear the board", enabled: !strokes.isEmpty) { commit([]) }
                    if full {
                        Text("Board full: clear or undo to draw more").font(.system(size: 12)).foregroundColor(Color(hex: 0xFFC857))
                    }
                }
                .padding(.horizontal, 12)
            }
            GeometryReader { geo in
                let fit = boardFit(geo.size)
                Canvas { ctx, size in drawStrokes(&ctx, size, shown) }
                    .frame(width: fit.width, height: fit.height)
                    .background(Color.white).clipShape(RoundedRectangle(cornerRadius: 12))
                    .contentShape(Rectangle())
                    .gesture(
                        DragGesture(minimumDistance: 0)
                            .onChanged { v in
                                guard fit.width > 0, fit.height > 0 else { return }
                                let n = CGPoint(x: min(max(v.location.x / fit.width, 0), 1), y: min(max(v.location.y / fit.height, 0), 1))
                                guard let b = base else {
                                    if boardPoints(strokes) < BOARD_MAX_POINTS {
                                        base = strokes
                                        current = [n]
                                    }
                                    return
                                }
                                // a point every few pixels: smooth enough, and the board stays small
                                let far = current.last.map { hypot(Double(n.x - $0.x), Double(n.y - $0.y)) > 0.006 } ?? true
                                if far && boardPoints(b) + current.count < BOARD_MAX_POINTS { current.append(n) }
                                if Date().timeIntervalSince(lastSent) > 0.25 {
                                    lastSent = Date()
                                    onChange(b + [drawing]) // what's drawn so far, to viewers
                                }
                            }
                            .onEnded { _ in
                                if let b = base, !current.isEmpty { commit(b + [drawing]) }
                                base = nil
                                current = []
                            }
                    )
                    .frame(width: geo.size.width, height: geo.size.height)
            }
        }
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
