import CoreGraphics
import Foundation
import Security

// ───────────────────────────── squad live ──────────────────────────────────────
//
// Mirrors android-app/.../Live.kt (same messages, same relay calls: the two apps watch each
// other). Live video to a group of friends, sealed end to end:
//
//   camera ──▶ ½-second segments (LiveMedia.swift) ──▶ encrypted, signed, chained (seal-ffi
//   live.rs) ──▶ one relay (copies to the other) ──▶ friends' phones follow the streamer's
//   piece list, check every signature and the chain, decrypt, play.
//
// * Only invited friends hold the key. Each gets it in a signed invite wrapped to their phone.
// * Remove someone and the key changes: everyone else gets the new one first, the removed
//   phone is told, and it can never open another segment.
// * Every segment is signed by the streamer and names the one before it. When the live ends,
//   its fingerprint (the last segment's name) goes out as an ordinary sealed message, which the
//   WCAHT chain records: proof of exactly what was streamed, and when.
// * The relays carry ciphertext and piece lists. They never see a key or a picture.
//
// Watchers tell the streamer they are there with the signed note "typing" uses (FastText.swift),
// under the stream's watch id: memory-only on the relays, gone after 15 s.
//
// Live chat: a viewer's message is signed by them and sealed under the live's key into a note in
// the streamer's mailbox (same 15-second store). The streamer's phone checks it (in the squad,
// not removed) and puts it into the next segment as a chat frame, so everyone sees it with the
// picture it was said over, and the live's fingerprint covers it. Viewers check each message's
// own signature as well. Someone removed can't read what is said after, and can't say anything.
//
// The streaming and watching loops run on their own threads with blocking HTTP, like the
// Android version; anything the screens show is published on the main thread.

/// A contact who can be invited to (or stream) a live.
struct LiveFriend: Hashable {
    let name: String
    let identityPub: String
    let devicePub: String
}

/// One chat message on a live, as this phone shows it.
struct LiveChat: Identifiable, Equatable {
    enum State { case sent, sending, failed }
    /// The message's signature: the same on every phone.
    let id: String
    let from: String
    let name: String
    let text: String
    var mine = false
    /// Said by the streamer.
    var host = false
    /// `.sending`: mine, not yet back in the stream. `.failed`: the stream never carried it.
    var state: State = .sent
    var at = Date()
}

let LIVE_CHAT_KEEP = 60
/// The longest message the box takes (the note must stay under the relay's 1 KB).
let LIVE_CHAT_MAX_CHARS = 150

/// Invites older than this are not shown: a live that never sent its end notice is long over.
private let INVITE_MAX_AGE_S: Int64 = 6 * 3600

private func lvParse(_ s: String) -> [String: Any]? {
    (try? JSONSerialization.jsonObject(with: Data(s.utf8))) as? [String: Any]
}

private func lvString(_ o: Any) -> String? {
    (try? JSONSerialization.data(withJSONObject: o)).flatMap { String(data: $0, encoding: .utf8) }
}

private func liveIds(_ stream: String, _ part: Int) -> (part: String, watch: String) {
    let o = lvParse(SealCore.liveIds(stream, part)) ?? [:]
    return (o["part_id"] as? String ?? "", o["watch_id"] as? String ?? "")
}

private func randomTag() -> String {
    var b = [UInt8](repeating: 0, count: 6)
    _ = SecRandomCopyBytes(kSecRandomDefault, b.count, &b)
    return b.map { String(format: "%02x", $0) }.joined()
}

private final class LiveBox<T>: @unchecked Sendable {
    var v: T
    init(_ v: T) { self.v = v }
}

private let liveHTTP: URLSession = {
    let c = URLSessionConfiguration.ephemeral
    c.httpMaximumConnectionsPerHost = 6
    return URLSession(configuration: c)
}()

/// Blocking HTTP, for the live threads only (never the main thread): (status, body).
private func liveRequest(_ urlStr: String, method: String = "GET", body: Data? = nil,
                         contentType: String? = nil, timeout: TimeInterval = 8) -> (Int, Data?) {
    guard let url = URL(string: urlStr) else { return (-1, nil) }
    var req = URLRequest(url: url)
    req.httpMethod = method
    req.timeoutInterval = timeout
    if let contentType { req.setValue(contentType, forHTTPHeaderField: "Content-Type") }
    req.httpBody = body
    let out = LiveBox<(Int, Data?)>((-1, nil))
    let done = DispatchSemaphore(value: 0)
    liveHTTP.dataTask(with: req) { data, resp, _ in
        out.v = ((resp as? HTTPURLResponse)?.statusCode ?? -1, data)
        done.signal()
    }.resume()
    done.wait()
    return out.v
}

@discardableResult
private func postJSON(_ url: String, _ body: String) -> Int {
    liveRequest(url, method: "POST", body: Data(body.utf8), contentType: "application/json", timeout: 6).0
}

private func putBlob(_ relay: String, _ name: String, _ bytes: Data) -> Bool {
    let code = liveRequest("\(relay)/blob/\(name)", method: "PUT", body: bytes,
                           contentType: "application/octet-stream", timeout: 8).0
    return (200..<300).contains(code)
}

private func getBlob(_ relay: String, _ name: String) -> Data? {
    let (code, data) = liveRequest("\(relay)/blob/\(name)", timeout: 8)
    return code == 200 ? data : nil
}

/// A relay piece list: (http code, body).
private func getList(_ relay: String, _ id: String) -> (Int, [String: Any]?) {
    let (code, data) = liveRequest("\(relay)/pending/\(id)", timeout: 4)
    guard code == 200, let data else { return (code, nil) }
    return (code, (try? JSONSerialization.jsonObject(with: data)) as? [String: Any])
}

/// The relays, nearest first (FastMedia's ranking), from a live thread.
private func liveRelays() -> [String] {
    let out = LiveBox<[String]>(relayURLs)
    let done = DispatchSemaphore(value: 0)
    Task.detached {
        out.v = await Pieces.relays()
        done.signal()
    }
    _ = done.wait(timeout: .now() + 6)
    return out.v
}

/// Who I am, and the contacts I may watch: set by ContentView once known.
enum LiveMe {
    struct Me {
        var identitySeed = ""
        var identityPub = ""
        var deviceSeed = ""
        var devicePub = ""
        var tag = ""
        var name = ""
        var friends: [LiveFriend] = []
    }

    private static let lock = NSLock()
    private static var me = Me()

    static var current: Me { lock.withLock { me } }
    static func update(_ change: (inout Me) -> Void) { lock.withLock { change(&me) } }
}

// ───────────────────────────── invites (viewer side) ─────────────────────────────

final class LiveInvite: Identifiable, @unchecked Sendable {
    let stream: String
    let from: String
    let fromName: String
    let fromDevicePub: String
    let title: String
    let started: Int64
    var id: String { stream }

    private let lock = NSLock()
    private var keys: [Int: String] = [:]
    private var endedFlag = false
    private var removedFlag = false

    init(stream: String, from: String, fromName: String, fromDevicePub: String, title: String, started: Int64) {
        self.stream = stream
        self.from = from
        self.fromName = fromName
        self.fromDevicePub = fromDevicePub
        self.title = title
        self.started = started
    }

    var ended: Bool {
        get { lock.withLock { endedFlag } }
        set { lock.withLock { endedFlag = newValue } }
    }

    /// The streamer removed me from this live (their signed notice said so).
    var removed: Bool {
        get { lock.withLock { removedFlag } }
        set { lock.withLock { removedFlag = newValue } }
    }

    func setKey(_ epoch: Int, _ key: String) { lock.withLock { keys[epoch] = key } }
    /// The key of the newest epoch I hold: the one messages are sealed under.
    func newestKey() -> (epoch: Int, key: String)? { lock.withLock { keys.max { $0.key < $1.key }.map { (epoch: $0.key, key: $0.value) } } }
    func hasKey(_ epoch: Int) -> Bool { lock.withLock { keys[epoch] != nil } }

    func keysJson() -> String {
        let k = lock.withLock { keys }
        var o: [String: String] = [:]
        for (e, v) in k { o[String(e)] = v }
        return lvString(o) ?? "{}"
    }

    var fresh: Bool { !ended && Int64(Date().timeIntervalSince1970) - started < INVITE_MAX_AGE_S }
}

@MainActor final class LiveInvites: ObservableObject {
    static let shared = LiveInvites()
    /// stream id -> invite, for lives I was invited to.
    @Published private(set) var active: [String: LiveInvite] = [:]
    private var handled = Set<String>()
    /// Lives found over by watching them (ended, or I was removed): no banner for them again.
    private var over = Set<String>()

    /// A mailbox item with a "live" invite or notice. Only contacts' invites count.
    func consider(_ item: [String: Any]) {
        guard let id = item["seal_id"] as? String, !id.isEmpty, !handled.contains(id) else { return }
        let me = LiveMe.current
        guard !me.deviceSeed.isEmpty, let live = item["live"], let liveStr = lvString(live),
              let a = lvParse(SealCore.liveAccept(me.deviceSeed, liveStr)) else { return }
        guard (a["ok"] as? Bool) == true else {
            handled.insert(id)
            print("Live: invite refused: \(a["reason"] as? String ?? "")")
            return
        }
        let from = a["from"] as? String ?? ""
        // Not (yet) a contact: look again next time; the contact list may still be loading.
        guard let friend = me.friends.first(where: { $0.identityPub == from }) else { return }
        handled.insert(id)
        let meta = (a["meta"] as? [String: Any]) ?? lvParse(a["meta"] as? String ?? "") ?? [:]
        let stream = a["stream"] as? String ?? ""
        guard !stream.isEmpty else { return }
        let ts = (a["ts"] as? NSNumber)?.int64Value ?? 0
        let started = (meta["started"] as? NSNumber)?.int64Value ?? ts
        if Int64(Date().timeIntervalSince1970) - started > INVITE_MAX_AGE_S { return }
        let inv = active[stream] ?? LiveInvite(stream: stream, from: from, fromName: friend.name,
                                               fromDevicePub: friend.devicePub,
                                               title: meta["title"] as? String ?? "", started: started)
        let epoch = (a["epoch"] as? NSNumber)?.intValue ?? 0
        if let key = a["key"] as? String, !key.isEmpty { inv.setKey(epoch, key) }
        if (meta["ended"] as? Bool) == true || over.contains(stream) { inv.ended = true }
        if (meta["removed"] as? Bool) == true {
            inv.removed = true
            inv.ended = true
        }
        // One live at a time per person: their newer live ends any older one here, even if
        // that one's end notice never reached me (their app closed, or I was removed from it).
        if active.values.contains(where: { $0.from == from && $0.stream != stream && $0.started > started }) { inv.ended = true }
        if !inv.ended {
            for old in active.values where old.from == from && old.stream != stream && old.started <= started { old.ended = true }
        }
        let what = inv.removed ? " (removed)" : (inv.ended ? " (ended)" : "")
        print("Live: invite from \(friend.name): stream \(stream.prefix(12)) epoch \(epoch)\(what)")
        var next = active
        next[stream] = inv
        active = next
    }

    func markOver(_ stream: String) {
        over.insert(stream)
        guard let inv = active[stream] else { return }
        inv.ended = true
        var next = active
        next[stream] = nil
        active = next
    }

    /// The live this contact is running right now, if I'm invited.
    func liveFrom(_ identityPub: String) -> LiveInvite? {
        active.values.filter { $0.from == identityPub && $0.fresh }.max { $0.started < $1.started }
    }

    /// Lives I can watch now, newest first.
    var current: [LiveInvite] { active.values.filter { $0.fresh }.sorted { $0.started > $1.started } }

    /// Read my mailbox now (a new key may be on its way after someone was removed).
    func refresh() async {
        let me = LiveMe.current
        guard !me.tag.isEmpty else { return }
        for item in await InboxSync.shared.fetch(me.tag, me.devicePub) where item["live"] != nil { consider(item) }
    }
}

// ───────────────────────────── streaming (host side) ─────────────────────────────

/// The live this phone is running, if any.
@MainActor final class LiveHost: ObservableObject {
    static let shared = LiveHost()
    @Published var current: LiveSession?

    func onWatchNote(_ seal: String, _ from: String) -> Bool { current?.onWatchNote(seal, from) ?? false }

    /// A chat note ("lc") from my mailbox, for my live if I'm streaming.
    func onCommentNote(_ note: [String: Any]) { current?.onCommentNote(note) }
}

struct LiveSummary {
    let seconds: Int64
    let segments: Int64
    let fingerprint: String
    let audience: [LiveFriend]
}

final class LiveSession: ObservableObject, @unchecked Sendable {
    let stream: String
    let title: String
    let watchId: String
    private let token: String
    private let startedAt = Date()

    /// Friends who may watch (removed ones leave this list). Main thread.
    @Published private(set) var audience: [LiveFriend]
    /// identity pub -> when their last "watching" note arrived. Main thread.
    @Published var watching: [String: Date] = [:]
    @Published private(set) var error: String?
    /// The live's chat, oldest first (the last LIVE_CHAT_KEEP). Main thread.
    @Published private(set) var chat: [LiveChat] = []

    private let lock = NSLock()
    private var keys: [Int: String] = [:]
    private var epoch = 0
    private var audienceNow: [LiveFriend]
    private var removedSet = Set<String>()
    private var notesSeen = Set<String>()
    private var chatIds = Set<String>()
    private var running = true
    private var queue: [Data] = []
    private let queueSignal = DispatchSemaphore(value: 0)
    private let uploaderDone = DispatchSemaphore(value: 0)
    private var n: Int64 = 0
    private var prev = ""
    /// Parts whose piece list is on every relay.
    private var made = Set<Int>()
    private var listWriters: [String: DispatchQueue] = [:]
    private var relayCache: (list: [String], at: Date) = ([], .distantPast)
    private let dir: URL

    private(set) lazy var encoder = LiveEncoder { [weak self] seg in self?.enqueue(seg) }

    init?(audience: [LiveFriend], title: String) {
        guard let s = lvParse(SealCore.liveNew()),
              let stream = s["stream"] as? String, !stream.isEmpty,
              let token = s["token"] as? String, let key = s["key"] as? String else { return nil }
        self.stream = stream
        self.token = token
        self.title = title
        self.watchId = liveIds(stream, 0).watch
        self.audience = audience
        self.audienceNow = audience
        self.dir = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0].appendingPathComponent("live-out")
        self.keys = [0: key]
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    }

    private func meta(ended: Bool = false, extra: [String: Any] = [:]) -> String {
        var m: [String: Any] = [
            "title": title, "name": LiveMe.current.name, "started": Int64(startedAt.timeIntervalSince1970),
            "seg_ms": LIVE_SEG_MS, "part": LIVE_PART_SEGMENTS,
        ]
        if ended { m["ended"] = true }
        for (k, v) in extra { m[k] = v }
        return lvString(m) ?? "{}"
    }

    private func relays() -> [String] {
        let c = lock.withLock { relayCache }
        if !c.list.isEmpty, Date().timeIntervalSince(c.at) < 30 { return c.list }
        let fresh = liveRelays()
        lock.withLock { relayCache = (fresh, Date()) }
        return fresh
    }

    /// Signed invites (with the key of `ep`) or plain notices (empty key) to these friends.
    private func notify(_ friends: [LiveFriend], _ ep: Int, _ key: String, _ meta: String) {
        let me = LiveMe.current
        let rs = relays()
        var later: [(String, String)] = []
        for f in friends {
            guard let inv = lvParse(SealCore.liveInvite(me.identitySeed, stream, ep, key, f.devicePub, meta)),
                  (inv["ok"] as? Bool) == true, let tag = inv["mailbox_tag"] as? String, let live = inv["live"],
                  let body = lvString(["seal_id": "live-\(stream.prefix(16))-\(ep)-\(randomTag())", "live": live])
            else { continue }
            // The nearest relay now (it copies to the others); the far one behind, as a backup.
            if let r = rs.first { postJSON("\(r)/inbox/\(tag)", body) }
            for r in rs.dropFirst() { later.append(("\(r)/inbox/\(tag)", body)) }
        }
        let behind = later
        if !behind.isEmpty { Thread { for (u, b) in behind { postJSON(u, b) } }.start() }
    }

    private func makeList(_ part: Int) {
        if lock.withLock({ made.contains(part) }) { return }
        guard let body = lvString(["token": token, "add": [String]()] as [String: Any]) else { return }
        let id = liveIds(stream, part).part
        for r in relayURLs { postJSON("\(r)/pending/\(id)", body) }
        lock.withLock { _ = made.insert(part) }
    }

    /// Camera, microphone (with `mic`), uploads, invites.
    func start(mic: Bool) {
        encoder.start(mic: mic)
        Thread { [self] in makeList(0) }.start() // ready before the first segment is
        let up = Thread { [self] in upload() }
        up.name = "live-up"
        up.start()
        let squad = lock.withLock { audienceNow }
        let first = lock.withLock { keys[0] ?? "" }
        let m = meta()
        Thread { [self] in notify(squad, 0, first, m) }.start()
        print("Live: live \(stream.prefix(12)) started for \(squad.map(\.name).joined(separator: ", "))")
    }

    private func enqueue(_ seg: Data) {
        let ok = lock.withLock { () -> Bool in
            guard running else { return false }
            queue.append(seg)
            return true
        }
        if ok { queueSignal.signal() }
    }

    private func setError(_ e: String?) {
        DispatchQueue.main.async { if self.error != e { self.error = e } }
    }

    private func writer(_ relay: String) -> DispatchQueue {
        lock.withLock {
            if let q = listWriters[relay] { return q }
            let q = DispatchQueue(label: "denvion.live.list.\(listWriters.count)")
            listWriters[relay] = q
            return q
        }
    }

    private func upload() {
        defer { uploaderDone.signal() }
        var slow = false
        var partReady = -1
        let me = LiveMe.current
        while true {
            _ = queueSignal.wait(timeout: .now() + .milliseconds(200))
            let next = lock.withLock { () -> (seg: Data?, left: Int, live: Bool) in
                (queue.isEmpty ? nil : queue.removeFirst(), queue.count, running)
            }
            guard let plain = next.seg else {
                if !next.live { break }
                continue
            }
            // More than 3 s waiting: the upload can't keep up. Drop the backlog (the next key
            // frame restarts the picture) and spend fewer bits until it recovers.
            if next.left > 6 {
                print("Live: upload behind by \(next.left) segments: dropping them, lowering the bit rate")
                lock.withLock { queue.removeAll() }
                encoder.scaleBitrate(0.6)
                encoder.requestKeyFrame()
                slow = true
                continue
            }
            if slow && next.left == 0 {
                encoder.scaleBitrate(1.0)
                slow = false
            }
            let cur = lock.withLock { (n: n, prev: prev, ep: epoch, key: keys[epoch] ?? "") }
            let part = Int(cur.n / Int64(LIVE_PART_SEGMENTS))
            let partId = liveIds(stream, part).part
            if part != partReady {
                // A part's list exists on every relay BEFORE its first piece (a relay deletes only
                // pieces stored after their list existed when the live is wiped at the end). The
                // next part's list is made now, in the background, so no part boundary waits on it.
                makeList(part)
                partReady = part
                Thread { [self] in makeList(part + 1) }.start()
            }
            let inF = dir.appendingPathComponent("plain-\(cur.n)")
            let outF = dir.appendingPathComponent("seg-\(cur.n)")
            defer {
                try? FileManager.default.removeItem(at: inF)
                try? FileManager.default.removeItem(at: outF)
            }
            guard (try? plain.write(to: inF)) != nil,
                  let r = lvParse(SealCore.liveSealSegment(me.identitySeed, stream, cur.ep, cur.n, cur.prev, cur.key, inF.path, outF.path)),
                  (r["ok"] as? Bool) == true, let name = r["name"] as? String,
                  let bytes = try? Data(contentsOf: outF) else {
                print("Live: segment \(cur.n) not sealed")
                continue
            }
            let t0 = Date()
            let rs = relays()
            guard let home = rs.first(where: { putBlob($0, name, bytes) }) else {
                // Not stored anywhere: skip it without breaking the chain (n and prev stay).
                print("Live: segment \(cur.n): no relay took it")
                setError("Connection problem: some video didn't go out")
                encoder.requestKeyFrame()
                continue
            }
            setError(nil)
            guard let add = lvString(["token": token, "add": [name]] as [String: Any]) else { continue }
            // The nearest relay's list first (most viewers read there), the rest in order behind it.
            postJSON("\(home)/pending/\(partId)", add)
            for other in rs where other != home {
                writer(other).async { postJSON("\(other)/pending/\(partId)", add) }
            }
            if cur.n % 20 == 0 {
                print("Live: segment \(cur.n) (\(bytes.count / 1000) KB, epoch \(cur.ep)) out in \(Int(Date().timeIntervalSince(t0) * 1000)) ms")
            }
            lock.withLock {
                prev = name
                n += 1
            }
        }
    }

    private func keysJson() -> String {
        let k = lock.withLock { keys }
        var o: [String: String] = [:]
        for (e, v) in k { o[String(e)] = v }
        return lvString(o) ?? "{}"
    }

    @MainActor private func addChat(_ m: LiveChat) { chat = Array((chat + [m]).suffix(LIVE_CHAT_KEEP)) }

    /// A viewer's message (InboxSync, main thread): checked, then into the stream for everyone.
    @MainActor func onCommentNote(_ note: [String: Any]) {
        guard let boxed = note["b"] as? String, !boxed.isEmpty else { return }
        let fresh = lock.withLock { () -> Bool in
            if notesSeen.count > 512 { notesSeen.removeAll() }
            return notesSeen.insert(boxed).inserted // the relay hands a note out for 15 s
        }
        guard fresh, let noteStr = lvString(note),
              let o = lvParse(SealCore.liveOpenComment(stream, keysJson(), noteStr)) else { return }
        guard (o["ok"] as? Bool) == true else {
            if (o["reason"] as? String) != "another live" { print("Live: message refused: \(o["reason"] as? String ?? "")") }
            return
        }
        let from = o["from"] as? String ?? ""
        guard let friend = audience.first(where: { $0.identityPub == from }),
              !lock.withLock({ removedSet.contains(from) }) else {
            print("Live: message from someone not in the squad: dropped")
            return
        }
        let ts = (o["ts"] as? NSNumber)?.int64Value ?? 0
        guard abs(Int64(Date().timeIntervalSince1970) - ts) <= 120 else { return } // an old one, replayed
        guard let comment = o["comment"] as? [String: Any], let commentStr = lvString(comment) else { return }
        let id = comment["sig"] as? String ?? ""
        guard lock.withLock({ chatIds.insert(id).inserted }) else { return }
        encoder.addChat(commentStr)
        addChat(LiveChat(id: id, from: from, name: friend.name, text: o["text"] as? String ?? ""))
        print("Live: message from \(friend.name): into the stream")
    }

    /// My own message: straight into the stream. Nil, or why it can't go.
    @MainActor func say(_ text: String) -> String? {
        let me = LiveMe.current
        let cur = lock.withLock { (ep: epoch, key: keys[epoch]) }
        guard let key = cur.key,
              let r = lvParse(SealCore.liveComment(me.identitySeed, stream, cur.ep, key, me.name, text)) else { return "Couldn't send" }
        guard (r["ok"] as? Bool) == true else { return (r["reason"] as? String) == "too long" ? "Too long" : "Couldn't send" }
        guard let comment = r["comment"] as? [String: Any], let commentStr = lvString(comment) else { return "Couldn't send" }
        let id = comment["sig"] as? String ?? ""
        lock.withLock { _ = chatIds.insert(id) }
        encoder.addChat(commentStr)
        addChat(LiveChat(id: id, from: me.identityPub, name: "You", text: comment["t"] as? String ?? text, mine: true, host: true))
        return nil
    }

    /// A "watching" note under this live's id (InboxSync, main thread).
    @MainActor func onWatchNote(_ seal: String, _ from: String) -> Bool {
        guard seal == watchId else { return false }
        if lock.withLock({ removedSet.contains(from) }) || !audience.contains(where: { $0.identityPub == from }) { return true }
        let isNew = watching[from] == nil
        watching[from] = Date()
        if isNew {
            print("Live: \(audience.first { $0.identityPub == from }?.name ?? "someone") is watching")
            encoder.requestKeyFrame() // their picture starts now, not at the next scheduled key frame
        }
        return true
    }

    /// Remove a friend from this live. Everyone left gets a new key first; then the segments
    /// switch to it. The removed phone keeps nothing that opens them, and is told.
    @MainActor func remove(_ f: LiveFriend) {
        lock.withLock {
            removedSet.insert(f.identityPub)
            audienceNow.removeAll { $0.identityPub == f.identityPub }
        }
        audience.removeAll { $0.identityPub == f.identityPub }
        watching[f.identityPub] = nil
        Thread { [self] in
            guard let key = lvParse(SealCore.liveKey())?["key"] as? String else { return }
            let ep = lock.withLock { () -> Int in
                let e = epoch + 1
                keys[e] = key
                return e
            }
            notify(lock.withLock { audienceNow }, ep, key, meta())
            lock.withLock { epoch = ep }
            encoder.requestKeyFrame()
            // Tell them too (no key in it): their phone stops at once and drops the banner.
            notify([f], ep, "", meta(ended: true, extra: ["removed": true]))
            print("Live: removed \(f.name): now on key \(ep)")
        }.start()
    }

    /// End the live: last pieces out, everyone told, pieces wiped from the relays shortly after.
    /// Blocking: call it off the main thread.
    func end() -> LiveSummary {
        encoder.stop()
        lock.withLock { running = false }
        queueSignal.signal()
        _ = uploaderDone.wait(timeout: .now() + 4)
        let s = lock.withLock { (n: n, prev: prev, ep: epoch, squad: audienceNow) }
        let parts = s.n == 0 ? 0 : Int((s.n - 1) / Int64(LIVE_PART_SEGMENTS)) + 1
        let seconds = Int64(Date().timeIntervalSince(startedAt))
        let lastPart = max(parts - 1, 0)
        if let done = lvString(["token": token, "done": true] as [String: Any]) {
            for r in relayURLs { postJSON("\(r)/pending/\(liveIds(stream, lastPart).part)", done) }
        }
        notify(s.squad, s.ep, "", meta(ended: true, extra: ["segments": s.n, "fingerprint": s.prev]))
        // Live means live: a minute later the pieces are deleted from the relays (viewers a few
        // seconds behind still get the end).
        if let cancel = lvString(["token": token, "cancel": true] as [String: Any]) {
            Thread { [self] in
                Thread.sleep(forTimeInterval: 60)
                // every list made, the empty one made ahead for the next part included
                let lists = lock.withLock { made.sorted() }
                for p in lists { for r in relayURLs { postJSON("\(r)/pending/\(liveIds(stream, p).part)", cancel) } }
                print("Live: live \(stream.prefix(12)): \(lists.count) piece list(s) wiped")
            }.start()
        }
        print("Live: live \(stream.prefix(12)) ended after \(seconds)s, \(s.n) segments, fingerprint \(s.prev.prefix(16))")
        return LiveSummary(seconds: seconds, segments: s.n, fingerprint: s.prev, audience: s.squad)
    }
}

// ───────────────────────────── watching (viewer side) ─────────────────────────────

enum WatchState { case connecting, live, removed, ended }

final class LiveWatch: ObservableObject, @unchecked Sendable {
    let inv: LiveInvite
    @Published private(set) var state: WatchState = .connecting
    /// Every segment so far carried the streamer's signature and named the one before it.
    @Published private(set) var verified = true
    @Published private(set) var delayMs: Int64 = -1
    /// Picture width / height, once known.
    @Published private(set) var aspect: CGFloat?
    /// The live's chat since I joined, oldest first. Main thread.
    @Published private(set) var chat: [LiveChat] = []

    private let lock = NSLock()
    private var running = true
    private var player: LivePlayer?
    private var stateNow: WatchState = .connecting
    private let watchId: String
    private let dir: URL
    /// The streamer's mailbox, where my messages go.
    private let streamerTag: String

    init(_ inv: LiveInvite) {
        self.inv = inv
        watchId = liveIds(inv.stream, 0).watch
        streamerTag = lvParse(SealCore.mailboxTag(inv.fromDevicePub))?["mailbox_tag"] as? String ?? ""
        dir = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0].appendingPathComponent("live-in")
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let t = Thread { [weak self] in self?.follow() }
        t.name = "live-watch"
        t.start()
    }

    func attach(_ p: LivePlayer) {
        p.onChat = { [weak self] json in self?.onChatFrame(json) }
        lock.withLock { player = p }
    }

    private func nameOf(_ from: String, _ given: String) -> String {
        let me = LiveMe.current
        if from == inv.from { return inv.fromName }
        if from == me.identityPub { return "You" }
        return me.friends.first { $0.identityPub == from }?.name ?? (given.isEmpty ? "Someone" : given)
    }

    /// A message the stream carried, at its moment of the picture (player's video thread).
    private func onChatFrame(_ json: String) {
        guard let c = lvParse(SealCore.liveCheckComment(inv.stream, json)) else { return }
        guard (c["ok"] as? Bool) == true else {
            print("Live: message in the stream refused: \(c["reason"] as? String ?? "")")
            DispatchQueue.main.async { self.verified = false }
            return
        }
        let id = lvParse(json)?["sig"] as? String ?? ""
        let from = c["from"] as? String ?? ""
        let m = LiveChat(id: id, from: from, name: nameOf(from, c["name"] as? String ?? ""), text: c["text"] as? String ?? "",
                         mine: from == LiveMe.current.identityPub, host: from == inv.from)
        DispatchQueue.main.async {
            if let i = self.chat.firstIndex(where: { $0.id == id }) {
                if self.chat[i].state != .sent {
                    print("Live: my message is back in the stream \(Int(Date().timeIntervalSince(self.chat[i].at) * 1000)) ms after Send")
                }
                self.chat[i].state = .sent // one of mine, now in the stream: everyone has it
            } else {
                self.chat = Array((self.chat + [m]).suffix(LIVE_CHAT_KEEP))
            }
        }
    }

    /// Say something on this live. Nil, or why it can't go.
    @MainActor func say(_ text: String) -> String? {
        guard !inv.removed, state == .live, let k = inv.newestKey() else { return "Not connected" }
        let me = LiveMe.current
        guard let r = lvParse(SealCore.liveComment(me.identitySeed, inv.stream, k.epoch, k.key, me.name, text)) else { return "Couldn't send" }
        guard (r["ok"] as? Bool) == true else { return (r["reason"] as? String) == "too long" ? "Too long" : "Couldn't send" }
        guard let comment = r["comment"] as? [String: Any], let note = r["note"], let noteStr = lvString(note),
              !streamerTag.isEmpty else { return "Couldn't send" }
        chat = Array((chat + [LiveChat(id: comment["sig"] as? String ?? "", from: me.identityPub, name: "You",
                                       text: comment["t"] as? String ?? text, mine: true, state: .sending)]).suffix(LIVE_CHAT_KEEP))
        // Every relay at once: the streamer reads whichever is nearest to them.
        let tag = streamerTag
        for r in relayURLs { Thread { postJSON("\(r)/typing/\(tag)", noteStr) }.start() }
        print("Live: message sent to \(inv.fromName)")
        return nil
    }

    func stop() {
        let p = lock.withLock { () -> LivePlayer? in
            running = false
            let p = player
            player = nil
            return p
        }
        p?.release()
    }

    private var isRunning: Bool { lock.withLock { running } }
    private var currentPlayer: LivePlayer? { lock.withLock { player } }

    private func setState(_ s: WatchState) {
        lock.withLock { stateNow = s }
        DispatchQueue.main.async { self.state = s }
    }

    private func follow() {
        var part = findPart()
        // nothing to show it on yet: don't use up segments (and the key frame) before the screen is ready
        while isRunning && currentPlayer == nil { Thread.sleep(forTimeInterval: 0.02) }
        var cursor = -1 // -1: just joined, start near the end of the list
        var lastN: Int64 = -1
        var lastName = ""
        var lastNew = Date()
        var lastNote = Date.distantPast
        let relays = liveRelays()
        loop: while isRunning {
            if inv.removed {
                setState(.removed)
                break
            }
            if Date().timeIntervalSince(lastNote) > 4 {
                lastNote = Date()
                Thread { [weak self] in self?.sayWatching() }.start()
            }
            let id = liveIds(inv.stream, part).part
            var list: [String: Any]?
            var code = -1
            for r in relays {
                let got = getList(r, id)
                code = got.0
                if let body = got.1 {
                    list = body
                    break
                }
            }
            let hashes = list?["hashes"] as? [String]
            let now = lock.withLock { stateNow }
            if (list?["cancelled"] as? Bool) == true || (code == 404 && now == .live && inv.ended) {
                setState(.ended)
                break
            }
            if let hashes {
                // Joining: load the last few segments (a key frame is among them) before playing,
                // so the player can start right at the live edge instead of at the oldest one.
                let joining = cursor < 0
                if joining {
                    cursor = max(hashes.count - 3, 0)
                    currentPlayer?.holding = true
                }
                segments: while cursor < hashes.count && isRunning {
                    let name = hashes[cursor]
                    switch take(name, relays) {
                    case let .ok(n, prevName):
                        if lastN >= 0 && n == lastN + 1 && prevName != lastName {
                            DispatchQueue.main.async { self.verified = false }
                            print("Live: segment \(n) does not follow \(lastN): chain broken")
                        }
                        lastN = n
                        lastName = name
                        lastNew = Date()
                        if lock.withLock({ stateNow }) == .connecting { setState(.live) }
                        cursor += 1
                    case let .noKey(epoch):
                        // A new key after someone was removed: it is in my mailbox, or I am the one removed.
                        if !waitForKey(epoch) {
                            setState(.removed)
                            lock.withLock { running = false }
                        }
                    case .bad:
                        DispatchQueue.main.async { self.verified = false }
                        cursor += 1
                    case .missing:
                        break segments // not reachable yet: try again next round
                    }
                }
                if joining { currentPlayer?.holding = false }
                if hashes.count >= LIVE_PART_SEGMENTS && cursor >= hashes.count {
                    part += 1
                    cursor = 0
                    continue loop
                }
                if (list?["done"] as? Bool) == true && cursor >= hashes.count {
                    setState(.ended)
                    break loop
                }
            }
            let quiet = Date().timeIntervalSince(lastNew)
            if (inv.ended && quiet > 3) || quiet > 20 {
                setState(.ended)
                break
            }
            // My messages the stream never carried (the streamer's phone didn't get them): say so.
            DispatchQueue.main.async {
                let stale = Date().addingTimeInterval(-10)
                if self.chat.contains(where: { $0.state == .sending && $0.at < stale }) {
                    self.chat = self.chat.map { m in
                        var m = m
                        if m.state == .sending && m.at < stale { m.state = .failed }
                        return m
                    }
                }
            }
            if let p = currentPlayer {
                let d = p.delayMs()
                let ratio: CGFloat? = p.size.flatMap { $0.0 > 0 && $0.1 > 0 ? CGFloat($0.0) / CGFloat($0.1) : nil }
                DispatchQueue.main.async {
                    self.delayMs = d
                    if self.aspect == nil, let ratio { self.aspect = ratio }
                }
            }
            // Segments come every LIVE_SEG_MS: rest until the next one is due, then look often
            // until it is there (a late one: back off). Few requests, little waiting.
            let since = Date().timeIntervalSince(lastNew)
            let seg = Double(LIVE_SEG_MS) / 1000
            let wait = since < seg - 0.12 ? seg - 0.12 - since : (since < seg * 4 ? 0.05 : 0.25)
            Thread.sleep(forTimeInterval: wait)
        }
        let end = lock.withLock { stateNow }
        if end == .ended || end == .removed {
            let stream = inv.stream
            Task { @MainActor in LiveInvites.shared.markOver(stream) }
        }
    }

    private enum Took {
        case ok(Int64, String)
        case noKey(Int)
        case bad
        case missing
    }

    private func take(_ name: String, _ relays: [String]) -> Took {
        guard let bytes = relays.lazy.compactMap({ getBlob($0, name) }).first else { return .missing }
        let inF = dir.appendingPathComponent("in-\(name)")
        let outF = dir.appendingPathComponent("out-\(name)")
        defer {
            try? FileManager.default.removeItem(at: inF)
            try? FileManager.default.removeItem(at: outF)
        }
        guard (try? bytes.write(to: inF)) != nil,
              let r = lvParse(SealCore.liveOpenSegment(inv.stream, inv.from, inv.keysJson(), inF.path, outF.path)) else { return .bad }
        guard (r["ok"] as? Bool) == true else {
            if (r["reason"] as? String) == "no key" { return .noKey((r["epoch"] as? NSNumber)?.intValue ?? 0) }
            print("Live: segment refused: \(r["reason"] as? String ?? "")")
            return .bad
        }
        if (r["name"] as? String) != name { return .bad } // the relay handed back something else
        guard let plain = try? Data(contentsOf: outF), let parsed = LiveFormat.read(plain) else { return .bad }
        currentPlayer?.push(parsed.0, parsed.1)
        let n = (r["n"] as? NSNumber)?.int64Value ?? 0
        if n % 20 == 0, let f = parsed.1.last(where: { $0.track == 1 }) {
            let age = (Int64(Date().timeIntervalSince1970 * 1_000_000) - (parsed.0.wallAtPts0Us + f.ptsUs)) / 1000
            print("Live: segment \(n) here: newest picture \(age) ms old")
        }
        return .ok(n, r["prev"] as? String ?? "")
    }

    /// Up to 8 s for the new key to reach my mailbox.
    private func waitForKey(_ epoch: Int) -> Bool {
        let until = Date().addingTimeInterval(8)
        while isRunning && Date() < until {
            if inv.hasKey(epoch) { return true }
            let done = DispatchSemaphore(value: 0)
            Task { @MainActor in
                await LiveInvites.shared.refresh()
                done.signal()
            }
            _ = done.wait(timeout: .now() + 5)
            if inv.hasKey(epoch) { return true }
            if inv.removed { return false }
            Thread.sleep(forTimeInterval: 0.7)
        }
        return inv.hasKey(epoch)
    }

    /// The streamer's list holds 30 s per part: find the one being written now.
    private func findPart() -> Int {
        let relays = liveRelays()
        // A part counts once it holds pieces: the streamer makes the next part's list ahead, empty.
        func exists(_ p: Int) -> Bool {
            let id = liveIds(inv.stream, p).part
            return relays.contains { ((getList($0, id).1?["hashes"] as? [String])?.count ?? 0) > 0 }
        }
        let elapsed = max(Int64(Date().timeIntervalSince1970) - inv.started, 0)
        var p = Int(elapsed * 1000 / LIVE_SEG_MS / Int64(LIVE_PART_SEGMENTS))
        while p > 0 && !exists(p) { p -= 1 }
        while exists(p + 1) { p += 1 }
        return p
    }

    /// "I'm watching": the same signed note as typing, under this live's watch id.
    private func sayWatching() {
        let me = LiveMe.current
        guard let note = lvParse(SealCore.prefetchNote(me.identitySeed, watchId, inv.fromDevicePub)),
              (note["ok"] as? Bool) == true, let tag = note["mailbox_tag"] as? String,
              let n = note["note"], let body = lvString(n) else { return }
        for r in relayURLs { postJSON("\(r)/typing/\(tag)", body) }
    }
}
