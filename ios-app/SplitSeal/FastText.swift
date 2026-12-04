import Foundation

// ──────────────────────────── send while you type ─────────────────────────────────
//
// Same design as android-app/.../FastText.kt. A text message is a few hundred bytes; moving it
// costs nothing. What the recipient waits for is the chain: a message's signed leaf must be
// anchored and FINAL before either phone will open it (about 1-1.5 s), and then the
// recipient's next mailbox check. Both now happen while the sender is still typing:
//
//   typing  ──▶ a signed "is typing" note to the relays ──▶ the recipient's app shows
//               "typing…" and checks its mailbox every 0.4 s instead of every 1.5 s
//   a pause ──▶ the draft is sealed and its leaf goes to the batcher: the chain records
//               the exact leaf that Send will use
//   Send    ──▶ draft unchanged: only the ciphertext and the key shares go out. The anchor
//               is already final, so the gateways release the shares at once.
//
// Nothing is readable before Send: no key share and no ciphertext leave the phone until then.
// A draft changed after its pause is never sent; the chain holds only a hash of it. Each
// pre-seal costs one anchor whenever the batcher has nothing else to send with it, so they
// are limited (see PreSeal).

/// The sender repeats its typing note this often while the text keeps changing.
let TYPING_NOTE_EVERY: TimeInterval = 4
/// "typing…" stays on screen this long after the last note.
let TYPING_SHOWN: TimeInterval = 6
/// After a typing note the recipient checks its mailbox quickly for this long…
let HOT_WINDOW: TimeInterval = 15
/// …this often.
let HOT_POLL_NANOS: UInt64 = 400_000_000
/// A pause this long in typing seals the draft ahead of Send.
let PRESEAL_PAUSE_NANOS: UInt64 = 700_000_000

private func ftParse(_ s: String) -> [String: Any]? {
    (try? JSONSerialization.jsonObject(with: Data(s.utf8))) as? [String: Any]
}

private func ftString(_ o: Any) -> String? {
    (try? JSONSerialization.data(withJSONObject: o)).flatMap { String(data: $0, encoding: .utf8) }
}

private func randomHex32() -> String {
    (0..<32).map { _ in String(format: "%02x", UInt8.random(in: 0...255)) }.joined()
}

/// GET with the status code, so "this relay has no such route" (404) can be told apart from
/// "this relay is down".
private func ftGet(_ urlStr: String) async -> (Int, String?) {
    guard let url = URL(string: urlStr) else { return (-1, nil) }
    var req = URLRequest(url: url)
    req.timeoutInterval = 4
    guard let (data, resp) = try? await URLSession.shared.data(for: req) else { return (-1, nil) }
    let code = (resp as? HTTPURLResponse)?.statusCode ?? -1
    return (code, code == 200 ? String(data: data, encoding: .utf8) : nil)
}

/// Tell the other phone we are typing. Posted to every relay: we cannot know which is theirs.
func sendTypingNote(_ myIdentitySeed: String, _ peerDevicePub: String) async {
    guard !myIdentitySeed.isEmpty, !peerDevicePub.isEmpty else { return }
    // The Send-before-Send note (signed, addressed to their device, timestamped) with a random
    // seal id: nothing is ever sent under that id, so it can only mean "typing".
    guard let made = ftParse(SealCore.prefetchNote(myIdentitySeed, randomHex32(), peerDevicePub)),
          (made["ok"] as? Bool) == true,
          let tag = made["mailbox_tag"] as? String,
          let note = made["note"], let body = ftString(note) else { return }
    let relays = relayURLs
    await withTaskGroup(of: Void.self) { group in
        for r in relays { group.addTask { _ = await httpPost("\(r)/typing/\(tag)", body) } }
    }
}

/// Who is typing to us, for the conversation header and the poll rhythm.
@MainActor final class TypingState: ObservableObject {
    static let shared = TypingState()
    @Published private(set) var lastNote: [String: Date] = [:]

    func noted(_ from: String) { lastNote[from] = Date() }
    func stop(_ from: String) { if lastNote[from] != nil { lastNote[from] = nil } }
    func isTyping(_ id: String, at now: Date = Date()) -> Bool {
        lastNote[id].map { now.timeIntervalSince($0) < TYPING_SHOWN } ?? false
    }
    /// Recently typing to us: check the mailbox quickly.
    func isHot(_ id: String) -> Bool {
        lastNote[id].map { Date().timeIntervalSince($0) < HOT_WINDOW } ?? false
    }
}

/// Mailbox reads that move only what is new.
///
/// Before, every check downloaded the WHOLE mailbox (every message ever received) from EVERY
/// relay and waited for the slowest; from Sydney the European relay alone takes most of a
/// second. Now each relay is asked only for the items after the last one this phone has read
/// there, the nearest relay on every check and the others every few seconds (and at once if the
/// nearest fails). The relays copy messages to each other, and every sender posts to all of
/// them. Callers still get the full merged list, as before.
@MainActor final class InboxSync {
    static let shared = InboxSync()
    /// Ask the far relay(s) at least this often.
    private let farEvery: TimeInterval = 6
    /// Read everything again from the start this often, in case a relay restarted.
    private let fullEvery: TimeInterval = 120

    private var tag = ""
    private var order: [String] = []
    private var items: [String: [String: Any]] = [:]
    private var cursor: [String: Int] = [:]
    private var legacy = Set<String>()
    private var farAt = Date.distantPast
    private var fullAt = Date.distantPast
    private var notesSeen: [String] = []
    /// seal id -> when it first showed up; `.distantPast` = it was already there at startup.
    private var arrived: [String: Date] = [:]
    private var startupRead = true
    private var inflight: Task<[[String: Any]], Never>?

    /// Did this item land in the mailbox while the app was running, within `secs`?
    func arrivedWithin(_ sealId: String, _ secs: TimeInterval) -> Bool {
        guard let a = arrived[sealId] else { return true }
        return a != .distantPast && Date().timeIntervalSince(a) < secs
    }

    func fetch(_ myTag: String, _ myDevicePub: String) async -> [[String: Any]] {
        // the chat list and an open chat may both poll: one read serves both
        if let running = inflight { return await running.value }
        let task = Task { await self.read(myTag, myDevicePub) }
        inflight = task
        let out = await task.value
        inflight = nil
        return out
    }

    private struct Answer: Sendable {
        let body: String
        let since: Bool
        let becameLegacy: Bool
    }

    private func read(_ myTag: String, _ myDevicePub: String) async -> [[String: Any]] {
        if myTag != tag {
            tag = myTag
            order = []; items = [:]; cursor = [:]; arrived = [:]
            farAt = .distantPast; fullAt = .distantPast; startupRead = true
        }
        let now = Date()
        if now.timeIntervalSince(fullAt) > fullEvery {
            cursor = [:]
            fullAt = now
        }
        let ranked = await Pieces.relays()
        let askAll = ranked.count <= 1 || now.timeIntervalSince(farAt) > farEvery
        let first = askAll ? ranked : Array(ranked.prefix(1))
        if askAll { farAt = now }
        var answers = await readAll(first, myTag)
        if !answers.contains(where: { $0.1 != nil }), first.count < ranked.count {
            answers = await readAll(ranked.filter { !first.contains($0) }, myTag) // nearest is down
        }
        for (r, answer) in answers {
            guard let answer else { continue }
            if answer.becameLegacy { legacy.insert(r) }
            var objs: [[String: Any]] = []
            var notes: [[String: Any]] = []
            if answer.since, let o = ftParse(answer.body) {
                objs = o["items"] as? [[String: Any]] ?? []
                notes = o["typing"] as? [[String: Any]] ?? []
                let next = (o["next"] as? NSNumber)?.intValue ?? 0
                let total = (o["total"] as? NSNumber)?.intValue ?? -1
                let from = cursor[r] ?? 0
                // A relay now holding fewer items than we had read restarted: read it all again.
                cursor[r] = (total >= 0 && total < from) ? 0 : next
            } else if let arr = (try? JSONSerialization.jsonObject(with: Data(answer.body.utf8))) as? [[String: Any]] {
                objs = arr
            }
            for o in objs {
                if let id = o["seal_id"] as? String, !id.isEmpty, items[id] == nil {
                    items[id] = o
                    order.append(id)
                    arrived[id] = startupRead ? .distantPast : now
                }
            }
            for n in notes { noteTyping(n, myDevicePub) }
        }
        if answers.contains(where: { $0.1 != nil }) { startupRead = false }
        return order.compactMap { items[$0] }
    }

    private func readAll(_ relays: [String], _ myTag: String) async -> [(String, Answer?)] {
        let asks = relays.map { (relay: $0, from: cursor[$0] ?? 0, legacy: legacy.contains($0)) }
        return await withTaskGroup(of: (String, Answer?).self) { group in
            for a in asks {
                group.addTask { (a.relay, await InboxSync.readRelay(a.relay, myTag, a.from, a.legacy)) }
            }
            var out: [(String, Answer?)] = []
            for await x in group { out.append(x) }
            return out
        }
    }

    nonisolated private static func readRelay(_ r: String, _ myTag: String, _ from: Int, _ legacy: Bool) async -> Answer? {
        if !legacy {
            let (code, body) = await ftGet("\(r)/inbox-since/\(myTag)/\(from)")
            if code == 200, let body { return Answer(body: body, since: true, becameLegacy: false) }
            if code != 404 { return nil }
            print("InboxSync: \(r) has no /inbox-since; reading its whole mailbox")
        }
        guard let body = await httpGet("\(r)/inbox/\(myTag)") else { return nil }
        return Answer(body: body, since: false, becameLegacy: !legacy)
    }

    private func noteTyping(_ note: [String: Any], _ myDevicePub: String) {
        // A message for my live (Live.swift): sealed under the live's key, opened there.
        if note["lc"] != nil {
            LiveHost.shared.onCommentNote(note)
            return
        }
        guard let sig = note["sig"] as? String, !sig.isEmpty, !notesSeen.contains(sig) else { return }
        notesSeen.append(sig)
        if notesSeen.count > 512 { notesSeen.removeFirst(notesSeen.count - 512) }
        guard let s = ftString(note),
              let v = ftParse(SealCore.verifyPrefetchNote(s, myDevicePub)),
              (v["ok"] as? Bool) == true,
              let from = v["from"] as? String else { return }
        // Signed by `from`, for this device. Old notes replayed by someone else are ignored.
        let ts = (v["ts"] as? NSNumber)?.doubleValue ?? 0
        guard abs(Date().timeIntervalSince1970 - ts) <= 60 else { return }
        // Someone watching my live sends the same note under the live's watch id (Live.swift).
        if LiveHost.shared.onWatchNote(v["seal"] as? String ?? "", from) { return }
        TypingState.shared.noted(from)
    }
}

/// Seal a draft ahead of Send and hand its leaf to the batcher. Returns the shippable JSON
/// (with `leaf_queued`), or nil.
func presealText(_ myIdentitySeed: String, _ myCard: String, _ peerDevicePub: String,
                 _ text: String, _ fast: Bool, _ destroyAt: Int64) async -> String? {
    let shipStr = SealCore.sealShippable(myIdentitySeed, myCard, peerDevicePub, text, fast, 0, destroyAt, 0)
    guard var ship = ftParse(shipStr), (ship["ok"] as? Bool) == true,
          let sid = ship["seal_id"] as? String,
          let bundle = ship["bundle"] as? [String: Any] else { return nil }
    let queued = await submitLeafForBatching(sid, bundle)
    print("FastText: pre-sealed \(sid.prefix(12)) (\(text.count) chars), chain record started=\(queued)")
    await sendTypingNote(myIdentitySeed, peerDevicePub) // keep their app checking quickly
    if queued { CarriedProofs.fetchSoon(sid) }
    ship["leaf_queued"] = queued
    return ftString(ship)
}

/// The draft, sealed ahead of Send.
///
/// After a pause in typing, `prepare` seals the current text and hands its leaf to the batcher,
/// so the leaf is anchored while the user reads over what they wrote. `take` gives that sealed
/// message to Send if the text and settings are still exactly the same; otherwise Send seals as
/// before.
///
/// Cost: a pre-seal that is never sent still went to the batcher. When nobody else's leaf is in
/// the same batch, that is one anchor transaction (paid by the chat service, not the user). So
/// at most `maxPerMessage` per message, and not more often than every `minGap` seconds.
@MainActor final class PreSeal {
    private struct Key: Equatable {
        let text: String
        let fast: Bool
        let destroyAt: Int64
    }

    static let maxPerMessage = 3
    static let minGap: TimeInterval = 2

    private var current: (key: Key, task: Task<String?, Never>)?
    private var made = 0
    private var lastAt = Date.distantPast
    private var startedAt = Date.distantPast

    /// Seconds to wait before another pre-seal is allowed (0 = now).
    func waitBeforeNext() -> TimeInterval { max(0, PreSeal.minGap - Date().timeIntervalSince(lastAt)) }

    func prepare(_ text: String, fast: Bool, destroyAt: Int64, seal: @escaping @Sendable () async -> String?) {
        let key = Key(text: text, fast: fast, destroyAt: destroyAt)
        guard !text.isEmpty, current?.key != key, made < PreSeal.maxPerMessage else { return }
        made += 1
        lastAt = Date()
        startedAt = lastAt
        current = (key, Task.detached { await seal() })
    }

    /// The message already sealed for exactly this text and settings (and how many ms ahead of
    /// Send it was started), or nil: seal it now.
    func take(_ text: String, fast: Bool, destroyAt: Int64) -> (task: Task<String?, Never>, aheadMs: Int)? {
        let c = current
        let ahead = Int(Date().timeIntervalSince(startedAt) * 1000)
        reset()
        guard let c, c.key == Key(text: text, fast: fast, destroyAt: destroyAt) else { return nil }
        return (c.task, ahead)
    }

    func reset() {
        current = nil
        made = 0
    }
}

/// Batch proofs fetched by the SENDER for messages sealed while typing, carried inside the
/// message so the recipient need not ask a batcher (often on another continent) for it. The
/// recipient checks a carried proof against the chain like any other.
enum CarriedProofs {
    private static let lock = NSLock()
    private static var proofs: [String: String] = [:]

    /// Wait for the pre-sealed leaf's anchor, then keep its proof for Send.
    static func fetchSoon(_ sealId: String) {
        Task.detached {
            let until = Date().addingTimeInterval(10)
            while Date() < until {
                for b in batcherURLs(for: sealId) {
                    guard let body = await httpGet("\(b)/proof/\(sealId)") else { continue } // 425 until anchored
                    if let sig = ftParse(body)?["anchor_signature"] as? String, !sig.isEmpty {
                        lock.withLock {
                            proofs[sealId] = body
                            if proofs.count > 64, let k = proofs.keys.first { proofs[k] = nil }
                        }
                        print("FastText: proof for \(sealId.prefix(12)) is here, ready to travel with it")
                        return
                    }
                }
                try? await Task.sleep(nanoseconds: 400_000_000)
            }
        }
    }

    static func take(_ sealId: String) -> String? {
        lock.withLock { proofs.removeValue(forKey: sealId) }
    }
}

/// Batchers that passed the readiness check: url -> when. A passed check is trusted for a short
/// while, so a send prepared ahead (a staged photo or video) only hands over its leaf at Send.
enum BatcherReady {
    private static let lock = NSLock()
    private static var at: [String: Date] = [:]
    private static let trustFor: TimeInterval = 15

    static func fresh(_ b: String) -> Bool {
        lock.withLock { at[b].map { Date().timeIntervalSince($0) < trustFor } ?? false }
    }
    static func mark(_ b: String) { lock.withLock { at[b] = Date() } }
    static func forget(_ b: String) { lock.withLock { at[b] = nil } }
}

/// Check this seal's batcher now, while the user is still composing (see PreSend.start).
func warmBatcherFor(_ sealId: String) async {
    guard let b = batcherURLs(for: sealId).first else { return }
    _ = await batcherReady(b)
}

/// /leaf can queue while anchoring is degraded; /health decides whether to fail over.
func batcherReady(_ b: String) async -> Bool {
    if BatcherReady.fresh(b) { return true }
    let ok = await httpGet("\(b)/health") != nil
    if ok { BatcherReady.mark(b) } else { BatcherReady.forget(b) }
    return ok
}
