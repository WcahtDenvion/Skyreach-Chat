import CryptoKit
import Foundation
import UIKit

// ─────────────── a presented document on everyone's phone (owner 2026-12-06: "pretty slow") ───────────────
// (mirror of android-app/.../MeetDeck.kt)
//
// What the host presents goes out as video (MeetShare.swift), drawing and all, for every app. But video
// is as slow as its slowest part (encoder, the node in London, the decoder, a reconnect), so the
// document itself also goes to everyone, and each phone shows the pages itself, sharp:
//
//   * the PDF (or the photo) is sealed in pieces on the relays' blob store, as a meeting chat file is
//     (MeetFiles.swift, under the meeting's file key, signed by the host); a small description (what it
//     is, how many pages, the pieces) is one more sealed blob;
//   * where the host is (which document, page, the drawing on it) goes as a tiny note, sealed under a key
//     made from the meeting key and signed by the host (seal-ffi live_comment, as a live's quick board
//     notes), to every relay's short-lived store (POST /typing/<tag>), on every change and every 1.5 s; a
//     page's drawing goes up as a sealed blob once the pen rests, its name in the note;
//   * lines and letters as they're drawn go as quick notes the same way (LiveBoard.swift fastStrokeNote).
//
// The others poll their nearest relay several times a second while the host presents, check every note
// and blob is the host's (the node's roster says who hosts), and draw the page and the ink themselves. A
// page turn or a line is then a few hundred bytes over plain HTTPS to a relay nearby: no video, no node,
// no WebRTC on the way. Until the document is on a phone, or if the host's notes stop for 6 s, that phone
// shows the video. Nothing changes on the node or the relays. The files are kept in the app's cache for
// the meeting only.

/// The host says where it is this often (someone joining, or who missed a note, is caught up this soon).
private let DECK_EVERY_S: TimeInterval = 1.5
/// A phone looks for the host's notes this often while a document is up.
private let DECK_POLL_S: TimeInterval = 0.14
/// No word from the host this long: back to the video.
private let DECK_STALE_S: TimeInterval = 6
/// A page's drawing goes up once the pen has rested this long.
private let DECK_INK_SETTLE_MS = 250

private func deckParse(_ s: String) -> [String: Any]? {
    (try? JSONSerialization.jsonObject(with: Data(s.utf8))) as? [String: Any]
}

private func deckString(_ o: Any) -> String? {
    (try? JSONSerialization.data(withJSONObject: o)).flatMap { String(data: $0, encoding: .utf8) }
}

private func deckIsHex64(_ s: String) -> Bool {
    s.count == 64 && s.allSatisfy { ("0"..."9").contains($0) || ("a"..."f").contains($0) }
}

private func deckTagged(_ domain: String, _ hex: String) -> String {
    var data = Data(domain.utf8)
    let chars = Array(hex.utf8)
    var i = 0
    while i + 1 < chars.count {
        data.append(UInt8(String(bytes: chars[i..<i + 2], encoding: .ascii) ?? "", radix: 16) ?? 0)
        i += 2
    }
    return SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
}

/// The keys and the relay tag of a meeting's document: made from the meeting key and room, never them.
private func deckNoteKey(_ meetingKey: String) -> String { deckTagged("DSCP-2/meet-deck-note", meetingKey) }
private func deckBlobKey(_ meetingKey: String) -> String { deckTagged("DSCP-2/meet-deck-blob", meetingKey) }
private func deckTag(_ room: String) -> String { deckTagged("DSCP-2/meet-deck", room) }

private final class DeckBox<T>: @unchecked Sendable {
    var v: T
    init(_ v: T) { self.v = v }
}

/// A request from a plain thread: (http code, body).
private func deckRequest(_ urlStr: String, method: String = "GET", body: Data? = nil, timeout: TimeInterval = 4) -> (Int, Data?) {
    guard let url = URL(string: urlStr) else { return (-1, nil) }
    var req = URLRequest(url: url)
    req.httpMethod = method
    req.timeoutInterval = timeout
    if let body {
        req.httpBody = body
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
    }
    let out = DeckBox<(Int, Data?)>((-1, nil))
    let done = DispatchSemaphore(value: 0)
    URLSession.shared.dataTask(with: req) { data, resp, _ in
        out.v = ((resp as? HTTPURLResponse)?.statusCode ?? -1, data)
        done.signal()
    }.resume()
    done.wait()
    return out.v
}

/// Wait, on a plain thread, for something async (the piece store's calls).
private func deckWait<T>(_ fallback: T, _ work: @escaping () async -> T) -> T {
    let out = DeckBox(fallback)
    let done = DispatchSemaphore(value: 0)
    Task.detached {
        out.v = await work()
        done.signal()
    }
    done.wait()
    return out.v
}

private func deckFileLength(_ url: URL) -> Int64 {
    ((try? FileManager.default.attributesOfItem(atPath: url.path)[.size]) as? NSNumber)?.int64Value ?? 0
}

/// A meeting's document files: one folder per meeting under the app's caches, gone when the meeting ends.
/// Folders of other meetings (an app stopped mid-meeting never cleared its own) go now.
private func deckRoot(_ room: String) -> URL {
    let fm = FileManager.default
    let caches = fm.urls(for: .cachesDirectory, in: .userDomainMask).first ?? fm.temporaryDirectory
    let all = caches.appendingPathComponent("meet-deck", isDirectory: true)
    let mine = String(room.prefix(16))
    for name in (try? fm.contentsOfDirectory(atPath: all.path)) ?? [] where name != mine {
        try? fm.removeItem(at: all.appendingPathComponent(name))
    }
    return all.appendingPathComponent(mine, isDirectory: true)
}

/// A photo as the host presents it (`pic.w` x `pic.h`, the shape the drawing is made on), as a JPEG for the
/// others' phones.
func meetPictureJPEG(_ pic: MeetPicture) -> Data? {
    let format = UIGraphicsImageRendererFormat()
    format.scale = 1
    format.opaque = true
    let size = CGSize(width: pic.w, height: pic.h)
    let img = UIGraphicsImageRenderer(size: size, format: format).image { _ in
        UIColor.black.setFill()
        UIRectFill(CGRect(origin: .zero, size: size))
        let s = min(size.width / max(pic.image.size.width, 1), size.height / max(pic.image.size.height, 1))
        let dw = pic.image.size.width * s, dh = pic.image.size.height * s
        pic.image.draw(in: CGRect(x: (size.width - dw) / 2, y: (size.height - dh) / 2, width: dw, height: dh))
    }
    return img.jpegData(compressionQuality: 0.9)
}

/// Where the host is: the document (its description's blob; "" = stopped presenting), the page's board id
/// and number, how many pages, a number that grows with every note, the page's drawing (its blob; "" =
/// nothing drawn) and the highest line or text number the host had drawn on it.
struct DeckState: Equatable {
    let deck: String
    let board: String
    let page: Int
    let pages: Int
    let v: Int64
    let ink: String
    let upTo: Int

    func text() -> String {
        deckString(["d": deck, "i": board, "p": page, "n": pages, "v": NSNumber(value: v), "h": ink, "q": upTo]) ?? "{}"
    }

    /// Same document, page and drawing (the heartbeat repeats them with a new number).
    func sameAs(_ o: DeckState?) -> Bool {
        guard let o else { return false }
        return deck == o.deck && board == o.board && page == o.page && ink == o.ink
    }

    static func of(_ text: String) -> DeckState? {
        guard let o = deckParse(text) else { return nil }
        let d = o["d"] as? String ?? ""
        let h = o["h"] as? String ?? ""
        guard d.isEmpty || deckIsHex64(d), h.isEmpty || deckIsHex64(h) else { return nil }
        func num(_ k: String) -> Int64 { (o[k] as? NSNumber)?.int64Value ?? 0 }
        let pages = Int(min(max(num("n"), 0), 2000))
        return DeckState(deck: d, board: String((o["i"] as? String ?? "").prefix(16)),
                         page: Int(min(max(num("p"), 0), Int64(max(0, pages - 1)))), pages: pages,
                         v: num("v"), ink: h, upTo: Int(max(num("q"), 0)))
    }
}

/// A page as this phone shows it: the picture, its shape, and the drawing the host put up for it.
struct MeetDeckView {
    let deck: String
    let board: String
    let page: Int
    let pages: Int
    let paper: UIImage
    let ratio: CGFloat
    let items: [BoardItem]
}

/// Seal `plain` (signed by me, under `key`, numbered `n`) and put it on the nearest relay: its name, or nil.
private func sealDeckBlob(_ dir: URL, _ room: String, _ key: String, _ n: Int64, _ plain: Data) -> String? {
    let fm = FileManager.default
    try? fm.createDirectory(at: dir, withIntermediateDirectories: true)
    let p = dir.appendingPathComponent("b-\(UUID().uuidString)")
    let s = dir.appendingPathComponent("s-\(UUID().uuidString)")
    defer {
        try? fm.removeItem(at: p)
        try? fm.removeItem(at: s)
    }
    guard (try? plain.write(to: p)) != nil,
          let r = deckParse(SealCore.liveSealSegment(LiveMe.current.identitySeed, room, 0, n, "", key, p.path, s.path)),
          (r["ok"] as? Bool) == true, let name = r["name"] as? String, deckIsHex64(name) else { return nil }
    return deckWait(false, { await Pieces.upload(name, s) }) ? name : nil
}

/// Fetch the blob `name`, check it was sealed by `from` under `key`, and open it.
private func openDeckBlob(_ dir: URL, _ room: String, _ from: String, _ key: String, _ name: String) -> Data? {
    let fm = FileManager.default
    try? fm.createDirectory(at: dir, withIntermediateDirectories: true)
    guard deckWait(false, { await Pieces.fetchInto(dir, name) }) else { return nil }
    let sealed = dir.appendingPathComponent(name)
    let plain = dir.appendingPathComponent("o-\(UUID().uuidString)")
    defer {
        try? fm.removeItem(at: sealed)
        try? fm.removeItem(at: plain)
    }
    guard let r = deckParse(SealCore.liveOpenSegment(room, from, "{\"0\":\"\(key)\"}", sealed.path, plain.path)),
          (r["ok"] as? Bool) == true, (r["name"] as? String) == name else { return nil }
    return try? Data(contentsOf: plain)
}

// ── the host ──

/// The host's side: the document goes up, then where the host is, as it changes.
final class DeckOut: @unchecked Sendable {
    private let room: String
    private let fileKey: String
    private let noteKey: String
    private let blobKey: String
    private let tag: String
    private let root: URL
    private let dir: URL
    /// Notes and the heartbeat: one at a time, in order.
    private let q = DispatchQueue(label: "meet-deck")
    /// A page's drawing going up (quick notes don't wait for it).
    private let inkQ = DispatchQueue(label: "meet-deck-ink")
    /// The document itself (it can take a while; notes don't wait for it).
    private let upQ = DispatchQueue(label: "meet-deck-up")
    private let lock = NSLock()
    // under `lock`
    private var version = Int64(Date().timeIntervalSince1970 * 1000)
    private var serial = 0
    private var deck = ""
    private var board = ""
    private var page = 0
    private var pages = 0
    private var closed = false
    /// board -> its drawing's blob ("" = nothing) and the highest number in it.
    private var inks: [String: (String, Int)] = [:]
    /// board -> the newest drawing not up yet.
    private var pending: [String: [BoardItem]] = [:]
    /// board -> the highest line or text number seen on it.
    private var upTo: [String: Int] = [:]
    // on `q`
    private var posters: [String: DispatchQueue] = [:]
    private var heartbeat: DispatchSourceTimer?
    // on `inkQ`
    private var settle: DispatchWorkItem?

    init(room: String, meetingKey: String, fileKey: String) {
        self.room = room
        self.fileKey = fileKey
        noteKey = deckNoteKey(meetingKey)
        blobKey = deckBlobKey(meetingKey)
        tag = deckTag(room)
        root = deckRoot(room)
        dir = root.appendingPathComponent("out", isDirectory: true)
    }

    private func bumpLocked() -> Int64 {
        version += 1
        return version
    }

    /// A new document or photo (`kind` "pdf" or "image", `count` pages). `write` puts the file to send in the
    /// URL it's given (false: it couldn't); until it's up, everyone sees the video.
    func start(kind: String, name: String, mime: String, pages count: Int, write: @escaping (URL) -> Bool) {
        let s: Int? = lock.withLock {
            if closed { return nil }
            serial += 1
            deck = ""
            pages = count
            inks = [:]
            pending = [:]
            upTo = [:]
            return serial
        }
        guard let s else { return }
        q.async { [self] in
            heartbeat?.cancel()
            heartbeat = nil
        }
        upQ.async { [self] in
            try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            let file = dir.appendingPathComponent("doc-\(UUID().uuidString)")
            defer { try? FileManager.default.removeItem(at: file) }
            let size = write(file) ? deckFileLength(file) : 0
            guard size > 0, size <= MEET_FILE_MAX_BYTES else {
                print("Meet: deck: not sent (\(size) bytes); the video carries it")
                return
            }
            let t0 = Date()
            let seed = LiveMe.current.identitySeed
            let (room, fileKey) = (self.room, self.fileKey)
            guard let pieces = deckWait(nil as [String]?, {
                await sealAndUploadMeetFile(file, room: room, identitySeed: seed, fileKey: fileKey) { _ in }
            }) else {
                print("Meet: deck: the document didn't go up")
                return
            }
            let info: [String: Any] = ["deck": ["k": kind, "pg": count,
                                                "f": MeetFile(name: name, mime: mime, size: size, pieces: pieces).dict()]]
            guard let data = try? JSONSerialization.data(withJSONObject: info),
                  let h = sealDeckBlob(dir, room, blobKey, 0, data) else { return }
            let current: Bool = lock.withLock {
                guard serial == s else { return false }
                deck = h
                return true
            }
            guard current else { return }
            print("Meet: deck: \(kind) of \(count) page(s), \(size) bytes, up in \(Int(Date().timeIntervalSince(t0) * 1000)) ms")
            q.async { [self] in
                postState()
                heartbeat?.cancel()
                let t = DispatchSource.makeTimerSource(queue: q)
                t.schedule(deadline: .now() + DECK_EVERY_S, repeating: DECK_EVERY_S)
                t.setEventHandler { [weak self] in self?.postState() }
                t.resume()
                heartbeat = t
            }
        }
    }

    /// The host shows page `page` (board id `board`).
    func page(_ board: String, _ page: Int) {
        print("Meet: deck: page \(page + 1) on")
        lock.withLock {
            self.board = board
            self.page = page
        }
        q.async { [self] in postState() }
    }

    /// The host drew on `board`: it goes up once the pen rests.
    func ink(_ board: String, _ items: [BoardItem]) {
        lock.withLock {
            pending[board] = items
            upTo[board] = max(upTo[board] ?? 0, items.map(\.k).max() ?? 0)
        }
        inkQ.async { [self] in
            settle?.cancel()
            let w = DispatchWorkItem { [weak self] in self?.flushInk() }
            settle = w
            inkQ.asyncAfter(deadline: .now() + .milliseconds(DECK_INK_SETTLE_MS), execute: w)
        }
    }

    /// A quick note from the editor (a bit of a line, a letter): to everyone at once.
    func fast(_ payload: String) {
        guard lock.withLock({ !deck.isEmpty }) else { return }
        q.async { [self] in note("board", payload) }
    }

    /// Presenting stopped: everyone back to nothing on the stage.
    func stop() {
        let (was, v): (String, Int64) = lock.withLock {
            serial += 1
            let d = deck
            deck = ""
            inks = [:]
            pending = [:]
            return (d, bumpLocked())
        }
        inkQ.async { [self] in
            settle?.cancel()
            settle = nil
        }
        q.async { [self] in
            heartbeat?.cancel()
            heartbeat = nil
            if !was.isEmpty { note("deck", DeckState(deck: "", board: "", page: 0, pages: 0, v: v, ink: "", upTo: 0).text()) }
        }
    }

    func close() {
        stop()
        lock.withLock { closed = true }
        let root = self.root
        q.async { try? FileManager.default.removeItem(at: root) }
    }

    /// On `inkQ`.
    private func flushInk() {
        let todo: [String: [BoardItem]] = lock.withLock {
            let t = pending
            pending = [:]
            return t
        }
        guard !todo.isEmpty else { return }
        for (b, items) in todo {
            var h = ""
            if !items.isEmpty {
                let n = lock.withLock { bumpLocked() }
                guard let name = sealDeckBlob(dir, room, blobKey, n, LiveExtra.board(id: b, items: items).frame()) else { continue }
                h = name
            }
            lock.withLock { inks[b] = (h, upTo[b] ?? 0) }
        }
        q.async { [self] in postState() }
    }

    /// On `q`.
    private func postState() {
        let st: DeckState? = lock.withLock {
            guard !deck.isEmpty else { return nil }
            let i = inks[board]
            return DeckState(deck: deck, board: board, page: page, pages: pages, v: bumpLocked(), ink: i?.0 ?? "", upTo: i?.1 ?? 0)
        }
        if let st { note("deck", st.text()) }
    }

    /// Seal a note (signed by me) and send it to every relay. On `q`.
    private func note(_ name: String, _ text: String) {
        guard let r = deckParse(SealCore.liveComment(LiveMe.current.identitySeed, room, 0, noteKey, name, text)),
              (r["ok"] as? Bool) == true, let n = r["note"], let body = deckString(n) else { return }
        let tag = self.tag
        for relay in relayURLs {
            let p = posters[relay] ?? DispatchQueue(label: "meet-deck-post")
            posters[relay] = p
            p.async { _ = deckRequest("\(relay)/typing/\(tag)", method: "POST", body: Data(body.utf8), timeout: 6) }
        }
    }
}

// ── everyone else ──

/// The others' side: while the host presents a document or photo (`wanted`), the nearest relay several
/// times a second for the host's notes (`hostId` signs them); the document is fetched once, and each page
/// shown with its drawing (`onView`) and the lines being drawn (`onFast`). Both called off the main thread.
final class DeckIn: @unchecked Sendable {
    private let room: String
    private let fileKey: String
    private let noteKeys: String
    private let blobKey: String
    private let tag: String
    private let root: URL
    private let dir: URL
    private let hostId: () -> String?
    private let wanted: () -> Bool
    private let onView: (MeetDeckView?) -> Void
    private let onFast: ([BoardItem]) -> Void
    private let ink = FastInk()
    private let lock = NSLock()
    // under `lock`
    private var running = true
    /// The newest state from the host, and who signed it.
    private var want: DeckState?
    private var from = ""
    private var shown: MeetDeckView?
    private var queued = false
    private let worker = DispatchQueue(label: "meet-deck-in")
    // the worker's own
    private var loaded = ""
    private var failed = ""
    private var doc: MeetDoc?
    private var image: UIImage?
    private var pageCount = 0
    private var pageCache: [Int: (UIImage, CGFloat)] = [:]
    private var pageOrder: [Int] = []
    private var inkCache: [String: [BoardItem]] = [:]
    private var inkOrder: [String] = []

    init(room: String, meetingKey: String, fileKey: String, hostId: @escaping () -> String?, wanted: @escaping () -> Bool,
         onView: @escaping (MeetDeckView?) -> Void, onFast: @escaping ([BoardItem]) -> Void) {
        self.room = room
        self.fileKey = fileKey
        noteKeys = "{\"0\":\"\(deckNoteKey(meetingKey))\"}"
        blobKey = deckBlobKey(meetingKey)
        tag = deckTag(room)
        root = deckRoot(room)
        dir = root.appendingPathComponent("in", isDirectory: true)
        self.hostId = hostId
        self.wanted = wanted
        self.onView = onView
        self.onFast = onFast
        let t = Thread { [weak self] in self?.loop() }
        t.name = "meet-deck-poll"
        t.start()
    }

    func close() {
        lock.withLock { running = false }
        let root = self.root
        worker.async { [self] in
            doc = nil
            try? FileManager.default.removeItem(at: root)
        }
        onView(nil)
        onFast([])
    }

    private func loop() {
        var seen = Set<String>()
        var lastState = Date.distantPast
        var lastPeek = Date.distantPast
        var relays: [String] = []
        var rankedAt = Date.distantPast
        while lock.withLock({ running }) {
            let now = Date()
            guard let host = hostId() else {
                Thread.sleep(forTimeInterval: 0.4)
                continue
            }
            // Several times a second while the host presents; otherwise a look now and then, as the roster
            // can be late saying so (the notes come straight from the relays).
            if !wanted() && lock.withLock({ want == nil }) && now.timeIntervalSince(lastPeek) < DECK_EVERY_S {
                Thread.sleep(forTimeInterval: 0.15)
                continue
            }
            lastPeek = now
            if now.timeIntervalSince(rankedAt) > 30 {
                relays = deckWait(relayURLs, { await Pieces.relays() })
                rankedAt = now
            }
            var changed = false
            var newest: DeckState?
            if let relay = relays.first {
                let (code, data) = deckRequest("\(relay)/inbox-since/\(tag)/0", timeout: 3)
                if code == 200, let data, let o = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
                   let notes = o["typing"] as? [[String: Any]] {
                    var there = Set<String>()
                    for n in notes {
                        // a note is told by its sealed box (a dictionary's keys come back in any order)
                        guard let box = n["b"] as? String, let ns = deckString(n) else { continue }
                        there.insert(box)
                        guard seen.insert(box).inserted else { continue }
                        guard let r = deckParse(SealCore.liveOpenComment(room, noteKeys, ns)), (r["ok"] as? Bool) == true,
                              (r["from"] as? String) == host else { continue }
                        let text = r["text"] as? String ?? ""
                        switch r["name"] as? String {
                        case "deck":
                            if let st = DeckState.of(text), st.v > (newest?.v ?? 0) { newest = st }
                        case "board":
                            if ink.take(text, now: now) { changed = true }
                        default:
                            break
                        }
                    }
                    seen = seen.intersection(there) // the relay has forgotten the rest
                }
            }
            if let st = newest {
                let (apply, before): (Bool, DeckState?) = lock.withLock {
                    let b = want
                    guard st.v > (b?.v ?? 0) else { return (false, b) }
                    want = st
                    from = host
                    return (true, b)
                }
                if apply {
                    lastState = now
                    if st.deck.isEmpty {
                        drop()
                    } else if !st.sameAs(before) || lock.withLock({ shown == nil }) {
                        kick()
                    }
                }
            }
            if lock.withLock({ want != nil }) && now.timeIntervalSince(lastState) > DECK_STALE_S { drop() } // the host went quiet
            if ink.prune(now: now) { changed = true }
            if changed {
                let b = lock.withLock { want?.board }
                onFast(b.map { ink.items($0) } ?? [])
            }
            Thread.sleep(forTimeInterval: DECK_POLL_S)
        }
    }

    private func drop() {
        lock.withLock {
            want = nil
            shown = nil
        }
        onView(nil)
        onFast([])
    }

    private func kick() {
        let go: Bool = lock.withLock {
            if queued { return false }
            queued = true
            return true
        }
        if go { worker.async { [self] in sync() } }
    }

    /// Bring the page on show up to the newest state: the document, the page, its drawing. On the worker.
    private func sync() {
        let (st0, signer, alive): (DeckState?, String, Bool) = lock.withLock {
            queued = false
            return (want, from, running)
        }
        guard alive, let st = st0, !st.deck.isEmpty else { return }
        if st.deck != loaded {
            if st.deck == failed { return }
            lock.withLock { shown = nil }
            onView(nil)
            guard load(st.deck, signer) else {
                failed = st.deck
                return
            }
            loaded = st.deck
        }
        if lock.withLock({ want?.deck }) != st.deck { return kick() }
        guard let pg = pageOf(st.page) else { return }
        let (paper, ratio) = pg
        let cur = lock.withLock { shown }
        let known: [BoardItem]? = st.ink.isEmpty ? [] : inkCache[st.ink]
        if let known {
            _ = ink.dropAbsent(st.board, upTo: st.upTo, present: Set(known.map(\.k)))
            publish(st, paper, ratio, known)
        } else {
            // the page at once (with what was on it, if it's the same page), its drawing a moment later
            publish(st, paper, ratio, cur?.board == st.board ? (cur?.items ?? []) : [])
            if let data = openDeckBlob(dir, room, signer, blobKey, st.ink), case .board(_, let items)? = parseLiveExtra(data) {
                inkCache[st.ink] = items
                inkOrder.append(st.ink)
                if inkOrder.count > 24 { inkCache[inkOrder.removeFirst()] = nil }
                _ = ink.dropAbsent(st.board, upTo: st.upTo, present: Set(items.map(\.k)))
                if lock.withLock({ want?.sameAs(st) }) == true { publish(st, paper, ratio, items) }
            }
        }
        if lock.withLock({ want?.sameAs(st) }) != true { return kick() }
        // the next page, ready before it's asked for
        if st.page + 1 < pageCount { _ = pageOf(st.page + 1) }
    }

    private func publish(_ st: DeckState, _ paper: UIImage, _ ratio: CGFloat, _ items: [BoardItem]) {
        let v = MeetDeckView(deck: st.deck, board: st.board, page: st.page, pages: max(st.pages, pageCount),
                             paper: paper, ratio: ratio, items: items)
        let before: MeetDeckView? = lock.withLock {
            let b = shown
            shown = v
            return b
        }
        if before == nil || before?.board != st.board { print("Meet: deck: page \(st.page + 1) shown") }
        onView(v)
        onFast(ink.items(st.board))
    }

    /// Fetch and open the document `deck` the host `signer` put up.
    private func load(_ deck: String, _ signer: String) -> Bool {
        let t0 = Date()
        doc = nil
        image = nil
        pageCache = [:]
        pageOrder = []
        guard let bytes = openDeckBlob(dir, room, signer, blobKey, deck),
              let o = (try? JSONSerialization.jsonObject(with: bytes)) as? [String: Any],
              let d = o["deck"] as? [String: Any], let fd = d["f"] as? [String: Any], let f = MeetFile.from(fd) else { return false }
        let t1 = Date()
        let kind = d["k"] as? String ?? ""
        let out = dir.appendingPathComponent("deck-\(deck.prefix(16))" + (kind == "pdf" ? ".pdf" : ".img"))
        if !FileManager.default.fileExists(atPath: out.path) {
            let (room, fileKey) = (self.room, self.fileKey)
            guard deckWait(false, { await fetchMeetFile(f, room: room, from: signer, fileKey: fileKey, out: out) { _ in } }) else { return false }
        }
        switch kind {
        case "pdf":
            guard let m = MeetDoc(url: out) else { return false }
            doc = m
            pageCount = m.pages
        case "image":
            guard let img = UIImage(contentsOfFile: out.path) else { return false }
            image = img
            pageCount = 1
        default:
            return false
        }
        print("Meet: deck: \(kind) of \(pageCount) page(s), \(f.size) bytes, here in \(Int(Date().timeIntervalSince(t0) * 1000)) ms "
            + "(description \(Int(t1.timeIntervalSince(t0) * 1000)) ms)")
        return true
    }

    /// Page `i` and its shape (as the host's: the same size rule).
    private func pageOf(_ i: Int) -> (UIImage, CGFloat)? {
        if let p = pageCache[i] { return p }
        let made: (UIImage, CGFloat)?
        if let image {
            made = (image, image.size.width / max(image.size.height, 1))
        } else if let pic = doc?.page(i) {
            made = (pic.image, CGFloat(pic.w) / CGFloat(max(pic.h, 1)))
        } else {
            made = nil
        }
        guard let made else { return nil }
        pageCache[i] = made
        pageOrder.append(i)
        if pageOrder.count > 3 { pageCache[pageOrder.removeFirst()] = nil }
        return made
    }
}
