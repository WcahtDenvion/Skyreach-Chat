import CoreGraphics
import CryptoKit
import Foundation
import Security
import UIKit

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
// Who a live is for (LiveMode): friends you pick, all your contacts, or anyone on Denvion. A
// public live is the same stream, but its key goes into a card signed by the streamer on the
// relays' /lives list (seal-core public_live.rs), so anyone with the app can find and watch it,
// and contacts still get the usual invite. Not secret, but still signed: nobody can fake what
// was shown or said, or post a card for someone else's live.
//
// Kick out and ban. Kick out: off this live. In a live for friends the key changes and their
// phone can't open anything after; in a public live, whose key is on the card, the streamer's
// signed "out" list in every segment (LiveMedia.swift track 4) makes their app close it and turn
// them away if they come back, and their messages and "watching" notes are dropped. Ban: the
// same, and for every later live too until lifted (LiveBans, on the streamer's phone): no invite,
// no key, and on the out list of public lives.
//
// Let back in (during the live; lifts a ban too): off the out list, and a signed notice ("back",
// with the current key) puts the live on their phone again. Someone in a public live who isn't
// my contact can't be sent a notice: the public card lists them under "back" instead. Kick and
// let-back-in notices carry the time they were sent ("at"), so the newest wins in any order.
//
// The folder (LiveShow.swift): during the live the streamer shows a photo, a video or a file
// from the folder on the right; viewers see it big with the picture small in the corner, and
// save it where the streamer allows. Sealed and signed in pieces like segments, named by the show
// frame in every segment (LiveMedia.swift track 5).
//
// Leaving the app: the camera stops (iOS allows no camera in the background), but the live goes
// on with my voice, chat and who's watching (audio background mode) and the picture comes back
// when I do. Viewers keep the last picture meanwhile.
//
// The streaming and watching loops run on their own threads with blocking HTTP, like the
// Android version; anything the screens show is published on the main thread.

/// Who a live is for. The raw value travels in the live's meta.
enum LiveMode: String {
    case publicLive = "public"
    case contacts = "contacts"
    case pick = "private"
}

/// A public live's card is repeated this often; one not seen for CARD_GONE_S is over.
private let CARD_EVERY_S: TimeInterval = 10
/// Room in a public card for the app's meta (seal-core public_live.rs MAX_META).
private let CARD_META_MAX = 600
private let CARD_GONE_S: TimeInterval = 45
/// Viewers from outside my contacts that one public live keeps track of.
private let MAX_STRANGERS = 500

/// A contact who can be invited to (or stream) a live.
struct LiveFriend: Hashable {
    let name: String
    let identityPub: String
    let devicePub: String
}

/// A live or a meeting started from a group (by one of its admins): its name and the members to
/// invite, every one picked to start with (owner 2026-12-06), contacts or not.
struct LiveGroup {
    let name: String
    let members: [LiveFriend]
    /// The group's id: its invites carry the group's tag (liveGroupTag), so members' pinned tab shows the live.
    var id: String = ""
}

/// Someone I banned from my lives: they get no invite, and are turned away from public ones.
struct LiveBan: Hashable {
    let identityPub: String
    let name: String
    let at: Int64
}

/// Bans last across lives until lifted (kick-outs last one live). Kept on this phone only: the
/// streamer's phone is what enforces them, by never sending the key and by the signed out list.
final class LiveBans: ObservableObject, @unchecked Sendable {
    static let shared = LiveBans()
    private static let key = "denvion_live_bans"
    private let lock = NSLock()
    private var bans: [LiveBan]
    /// For the screens (main thread).
    @Published private(set) var list: [LiveBan]

    private init() {
        let raw = UserDefaults.standard.array(forKey: LiveBans.key) as? [[String: Any]] ?? []
        let loaded = raw.compactMap { d -> LiveBan? in
            guard let pub = d["pub"] as? String, !pub.isEmpty else { return nil }
            return LiveBan(identityPub: pub, name: d["name"] as? String ?? "", at: (d["at"] as? NSNumber)?.int64Value ?? 0)
        }
        bans = loaded
        list = loaded
    }

    var all: [LiveBan] { lock.withLock { bans } }
    func has(_ identityPub: String) -> Bool { lock.withLock { bans.contains { $0.identityPub == identityPub } } }

    func ban(_ f: LiveFriend) {
        guard !has(f.identityPub) else { return }
        save(all + [LiveBan(identityPub: f.identityPub, name: f.name, at: Int64(Date().timeIntervalSince1970))])
    }

    func unban(_ identityPub: String) { save(all.filter { $0.identityPub != identityPub }) }

    private func save(_ next: [LiveBan]) {
        lock.withLock { bans = next }
        UserDefaults.standard.set(next.map { ["pub": $0.identityPub, "name": $0.name, "at": NSNumber(value: $0.at)] as [String: Any] },
                                  forKey: LiveBans.key)
        if Thread.isMainThread { list = next } else { DispatchQueue.main.async { self.list = next } }
    }
}

/// How the signed out list names someone: enough of their key to be unique, short enough to repeat.
func liveOutId(_ identityPub: String) -> String { String(identityPub.prefix(16)) }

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

/// How long the nearest relay gets to store a live segment before the next relay gets it too.
private let LIVE_HEDGE_MS = 1200

/// Store one live segment on the first relay that takes it (its "home"), nearest first.
///
/// If the nearest relay hasn't answered within `hedgeMs` (a dead kept-alive connection, a lost
/// packet, a busy relay), the next relay gets the same piece at the same time, and whichever stores
/// it first is home. The slow upload is left to finish or time out on its own. A relay that fails
/// outright hands over at once.
///
/// Before this, a stuck upload waited out its own timeout before the next relay was tried, and that
/// held the whole live: on 2026-12-04 one stuck piece stopped a live for 13 s and the 28 segments
/// queued behind it were dropped for every viewer.
///
/// Storing a piece on two relays is harmless: a relay answers "exists" to a piece it has, and the
/// relays copy pieces to each other anyway. Same logic as Android's LiveUpload.kt.
private func storeOnFirstRelay(_ relays: [String], hedgeMs: Int = LIVE_HEDGE_MS,
                               note: (String) -> Void = { _ in },
                               put: @escaping (String) -> Bool) -> String? {
    if relays.isEmpty { return nil }
    let answers = LiveBox<[(String, Bool)]>([])
    let answersLock = NSLock()
    let answered = DispatchSemaphore(value: 0)
    let t0 = Date()
    func ms() -> Int { Int(Date().timeIntervalSince(t0) * 1000) }
    var next = 0
    var inFlight = 0
    func send() {
        let r = relays[next]
        next += 1
        inFlight += 1
        DispatchQueue.global(qos: .userInitiated).async {
            let ok = put(r)
            answersLock.withLock { answers.v.append((r, ok)) }
            answered.signal()
        }
    }
    send()
    while inFlight > 0 {
        // While another relay is left, wait only hedgeMs for an answer; after that, for any answer.
        let deadline: DispatchTime = next < relays.count ? .now() + .milliseconds(hedgeMs) : .distantFuture
        if answered.wait(timeout: deadline) == .timedOut {
            note("\(relays[next - 1]) hasn't answered in \(ms()) ms: sending to \(relays[next]) too")
            send()
            continue
        }
        inFlight -= 1
        let (r, ok) = answersLock.withLock { answers.v.removeFirst() }
        if ok { return r }
        if next < relays.count {
            note("\(r) didn't take it (\(ms()) ms): trying \(relays[next])")
            send()
        }
    }
    return nil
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
        /// My groups: a group's admin may invite me to the group's live without being my contact.
        var groups: [ChatGroup] = []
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
    /// Listed on the relays for anyone (its key came from the card, or could have).
    let isPublic: Bool
    /// The streamer is one of my contacts.
    let contact: Bool
    /// Started from this group of mine (its id) by one of its admins, or "": the group's tab on the bar shows
    /// the live (owner 2026-12-11). From the invite's signed group tag, checked against my copy of the group.
    let group: String
    var id: String { stream }

    private let lock = NSLock()
    private var keys: [Int: String] = [:]
    private var endedFlag = false
    private var removedFlag = false
    private var invitedFlag = false
    private var cardSeen = Date.distantPast
    private var viewerCount = -1

    init(stream: String, from: String, fromName: String, fromDevicePub: String, title: String, started: Int64,
         isPublic: Bool = false, contact: Bool = true, group: String = "") {
        self.stream = stream
        self.from = from
        self.fromName = fromName
        self.fromDevicePub = fromDevicePub
        self.title = title
        self.started = started
        self.isPublic = isPublic
        self.contact = contact
        self.group = group
    }

    /// A key came in an invite to me (not only from the public card).
    var invited: Bool {
        get { lock.withLock { invitedFlag } }
        set { lock.withLock { invitedFlag = newValue } }
    }

    /// When the public card was last seen on a relay.
    var cardAt: Date {
        get { lock.withLock { cardSeen } }
        set { lock.withLock { cardSeen = newValue } }
    }

    /// The viewer count on the public card (-1: not known).
    var viewers: Int {
        get { lock.withLock { viewerCount } }
        set { lock.withLock { viewerCount = newValue } }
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

    /// The keys the live's tile pictures are sealed with (one per epoch), for opening them.
    func thumbKeysJson() -> String {
        let k = lock.withLock { keys }
        var o: [String: String] = [:]
        for (e, v) in k { o[String(e)] = liveThumbKey(v) }
        return lvString(o) ?? "{}"
    }

    var fresh: Bool {
        !ended && Int64(Date().timeIntervalSince1970) - started < INVITE_MAX_AGE_S &&
            (invited || Date().timeIntervalSince(cardAt) < CARD_GONE_S)
    }
}

@MainActor final class LiveInvites: ObservableObject {
    static let shared = LiveInvites()
    /// stream id -> invite, for lives I was invited to.
    @Published private(set) var active: [String: LiveInvite] = [:]
    private var handled = Set<String>()
    /// Lives found over by watching them (ended, or I was removed): no banner for them again.
    private var over = Set<String>()
    /// Public lives that turned me away: their card may later say I'm let back in.
    private var outOf = Set<String>()
    /// Per live: when (the streamer's clock, ms) the newest kick-out or let-back-in I acted on was sent.
    private var turnAt: [String: Int64] = [:]

    /// A kick-out or let-back-in notice: true if it is the newest one so far for this live.
    private func newestTurn(_ stream: String, _ meta: [String: Any]) -> Bool {
        let at = (meta["at"] as? NSNumber)?.int64Value ?? 0
        if at == 0 { return true } // from a build that doesn't say when
        if let before = turnAt[stream], at < before { return false }
        turnAt[stream] = at
        return true
    }

    /// A public live's out list named me (watching it): its card may let me back in later.
    func turnedAway(_ stream: String) { outOf.insert(stream) }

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
        let meta = (a["meta"] as? [String: Any]) ?? lvParse(a["meta"] as? String ?? "") ?? [:]
        let stream = a["stream"] as? String ?? ""
        // A live from one of my groups, by one of its admins (in my copy of the group): it lights the group's
        // tab, and its admin needn't be my contact (a company's live to all its people).
        var group: ChatGroup? = nil
        if let tag = meta["g"] as? String, tag.count == 64 {
            group = me.groups.first { !$0.gone && $0.isAdmin(from) && liveGroupTag($0.id, stream) == tag }
        }
        // Not (yet) a contact or a group's admin: look again next time; the lists may still be loading.
        let viaGroup = group?.member(from).map { LiveFriend(name: $0.name, identityPub: $0.identityPub, devicePub: $0.devicePub) }
        guard let friend = me.friends.first(where: { $0.identityPub == from }) ?? viaGroup else { return }
        handled.insert(id)
        guard !stream.isEmpty else { return }
        let ts = (a["ts"] as? NSNumber)?.int64Value ?? 0
        let started = (meta["started"] as? NSNumber)?.int64Value ?? ts
        if Int64(Date().timeIntervalSince1970) - started > INVITE_MAX_AGE_S { return }
        let removedNow = (meta["removed"] as? Bool) == true
        let back = (meta["back"] as? Bool) == true && (meta["ended"] as? Bool) != true
        // Kicked out and let back in quickly: the two notices may come in either order.
        if (removedNow || back) && !newestTurn(stream, meta) {
            print("Live: an older notice from \(friend.name) (\(back ? "let back in" : "removed")): ignored")
            return
        }
        if back {
            // Let back in: this live counts again (watching it had marked it over), as a new invite.
            over.remove(stream)
            outOf.remove(stream)
        }
        let known = active[stream].flatMap { back && ($0.removed || $0.ended) ? nil : $0 }
        let inv = known ?? LiveInvite(stream: stream, from: from, fromName: friend.name,
                                      fromDevicePub: friend.devicePub,
                                      title: meta["title"] as? String ?? "", started: started,
                                      isPublic: (meta["mode"] as? String) == LiveMode.publicLive.rawValue,
                                      group: group?.id ?? "")
        inv.invited = true
        let epoch = (a["epoch"] as? NSNumber)?.intValue ?? 0
        if let key = a["key"] as? String, !key.isEmpty { inv.setKey(epoch, key) }
        if (meta["ended"] as? Bool) == true || over.contains(stream) { inv.ended = true }
        if removedNow {
            inv.removed = true
            inv.ended = true
            if inv.isPublic { outOf.insert(stream) }
        }
        if back { print("Live: \(friend.name) let me back into their live") }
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

    /// Watching this live found it over for me. Not if I've been let back in since (a newer invite took its place).
    func markOver(_ inv: LiveInvite) {
        inv.ended = true
        if let now = active[inv.stream], now !== inv { return }
        over.insert(inv.stream)
        var next = active
        next[inv.stream] = nil
        active = next
    }

    /// The live this contact is running right now, if I'm invited or it is public.
    func liveFrom(_ identityPub: String) -> LiveInvite? {
        active.values.filter { $0.from == identityPub && $0.contact && $0.fresh }.max { $0.started < $1.started }
    }

    /// The live running now in this group of mine (its admin's), for the group's tab on the bar.
    func ofGroup(_ groupId: String) -> LiveInvite? {
        groupId.isEmpty ? nil : active.values.filter { $0.group == groupId && $0.fresh }.max { $0.started < $1.started }
    }

    /// My contacts' lives I can watch now (the banners): invited, or public. Newest first.
    var current: [LiveInvite] { active.values.filter { $0.fresh && $0.contact }.sorted { $0.started > $1.started } }

    /// Public lives anyone can watch now ("Live now"): contacts first, then the most watched.
    var publicNow: [LiveInvite] {
        active.values.filter { $0.isPublic && $0.fresh }.sorted { a, b in
            if a.contact != b.contact { return a.contact }
            if a.viewers != b.viewers { return a.viewers > b.viewers }
            return a.started > b.started
        }
    }

    /// Read the public lives on the relays (GET /lives: the nearest relay, the next if it fails).
    /// Every card is checked (signed by its streamer) before it is shown.
    func pollPublic() async {
        guard !LiveMe.current.identityPub.isEmpty else { return }
        var body: String?
        for r in await Pieces.relays() {
            body = await httpGet("\(r)/lives")
            if body != nil { break }
        }
        guard let body, let cards = lvParse(body)?["lives"] as? [[String: Any]] else { return }
        var next = active
        for card in cards {
            if let inv = considerCard(card, next) { next[inv.stream] = inv }
        }
        active = next
    }

    /// One card from /lives: the live it describes (new or updated), or nil.
    private func considerCard(_ card: [String: Any], _ all: [String: LiveInvite]) -> LiveInvite? {
        guard let cardStr = lvString(card), let c = lvParse(SealCore.liveCheckPublic(cardStr)),
              (c["ok"] as? Bool) == true else { return nil }
        let me = LiveMe.current
        let from = c["from"] as? String ?? ""
        let stream = c["stream"] as? String ?? ""
        if from == me.identityPub || stream.isEmpty { return nil } // mine
        let ts = (c["ts"] as? NSNumber)?.int64Value ?? 0
        if abs(Int64(Date().timeIntervalSince1970) - ts) > 90 { return nil } // a stale card
        let meta = lvParse(c["meta"] as? String ?? "") ?? [:]
        let letBack = over.contains(stream)
        if letBack {
            // One I saw end, or one that turned me away: unless its streamer has let me back in
            // since (their signed card lists me, how someone who isn't their contact hears it).
            let back = meta["back"] as? [String] ?? []
            if (c["ended"] as? Bool) == true || !outOf.contains(stream) || !back.contains(liveOutId(me.identityPub)) { return nil }
            over.remove(stream)
            outOf.remove(stream)
            print("Live: let back into a public live: stream \(stream.prefix(12))")
        }
        let friend = me.friends.first { $0.identityPub == from }
        if let k = all[stream], k.from != from { return nil }
        let known = letBack ? nil : all[stream] // let back in: a new invite, not the one that turned me away
        let given = (meta["name"] as? String ?? "").trimmingCharacters(in: .whitespaces)
        let inv = known ?? LiveInvite(
            stream: stream, from: from,
            // a stranger names themselves: the screens say they are not a contact
            fromName: friend?.name ?? (given.isEmpty ? "Someone" : String(given.prefix(32))),
            fromDevicePub: c["device"] as? String ?? "",
            title: String((meta["title"] as? String ?? "").prefix(60)),
            started: (meta["started"] as? NSNumber)?.int64Value ?? ts,
            isPublic: true, contact: friend != nil
        )
        if let key = c["key"] as? String, !key.isEmpty { inv.setKey((c["epoch"] as? NSNumber)?.intValue ?? 0, key) }
        inv.viewers = (meta["watching"] as? NSNumber)?.intValue ?? -1
        inv.cardAt = Date()
        if (c["ended"] as? Bool) == true { inv.ended = true }
        if known == nil && !inv.ended {
            print("Live: public live from \(inv.fromName)\(friend == nil ? " (not a contact)" : ""): stream \(stream.prefix(12))")
        }
        return inv
    }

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

// ─────────────── the chat list's live tile (owner 2026-12-10: "live in square mode") ───────────────
// (mirror of android-app/.../Live.kt)
//
// Each live in the row at the top of the chats is a square showing the live: a small picture of the
// streamer's camera (LiveMedia.swift thumbJPEG, 200 x 200, a ~10 KB JPEG) every 3 s. The streamer seals it
// (seal-ffi live segment: signed, under a key made from the live's key, so it can't pass for a segment)
// and puts it on the nearest relay's blob store; a tiny note, sealed and signed like a viewer's message,
// names the newest one on every relay's short-lived store (POST /typing/<tag>, the tag made from the
// live's id). The chat list looks every 3 s for each live it shows, checks the note and the picture are
// the streamer's, and shows it. Screen lives have no camera picture: their tile shows the streamer's
// initial. Nothing changes on the relays.

private func liveTagged(_ domain: String, _ hex: String) -> String {
    var data = Data(domain.utf8)
    let chars = Array(hex.utf8)
    var i = 0
    while i + 1 < chars.count {
        data.append(UInt8(String(bytes: chars[i..<i + 2], encoding: .ascii) ?? "", radix: 16) ?? 0)
        i += 2
    }
    return SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
}

/// The relay tag a live's tile pictures are named under, and the key they're sealed with.
func liveThumbTag(_ stream: String) -> String { liveTagged("DSCP-2/live-thumb", stream) }
func liveThumbKey(_ key: String) -> String { liveTagged("DSCP-2/live-thumb-key", key) }

/// What an invite says about the group a live was started from: not the group's id (an invite's meta is
/// signed, not sealed, so the relays read it) but SHA-256("DSCP-2/live-group" 0 id 0 stream), different for
/// every live. Only a member, who knows the id, can tell which group it is. Same as Android's liveGroupTag.
func liveGroupTag(_ groupId: String, _ stream: String) -> String {
    var data = Data("DSCP-2/live-group".utf8)
    data.append(0)
    data.append(contentsOf: Array(groupId.utf8))
    data.append(0)
    data.append(contentsOf: Array(stream.utf8))
    return SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
}

/// The chat list's side: each live's newest tile picture, by stream.
@MainActor final class LiveThumbs: ObservableObject {
    static let shared = LiveThumbs()
    @Published private(set) var pics: [String: UIImage] = [:]
    /// stream -> the picture (its blob name) shown now.
    private var shown: [String: String] = [:]

    /// Look once for these lives' newest pictures (the fetching off the main thread). `prune`: pictures of
    /// lives not in `lives` go (the row's look); the pinned group's tab looks at its one live without it.
    func poll(_ lives: [LiveInvite], prune: Bool = true) async {
        let known = shown
        // on a plain queue: the fetching blocks (HTTP), which a Swift task's thread must not
        let found: [(String, String, UIImage)] = await withCheckedContinuation { done in
            DispatchQueue.global(qos: .utility).async { done.resume(returning: liveThumbsFetch(lives, known)) }
        }
        for (stream, name, img) in found {
            shown[stream] = name
            pics[stream] = img
        }
        // lives that ended go from the row and their pictures with them
        guard prune else { return }
        let now = Set(lives.map(\.stream))
        if pics.keys.contains(where: { !now.contains($0) }) { pics = pics.filter { now.contains($0.key) } }
        shown = shown.filter { now.contains($0.key) }
    }
}

/// For each live, its newest tile picture if it isn't the one shown (`known`): (stream, name, picture). Blocking.
private func liveThumbsFetch(_ lives: [LiveInvite], _ known: [String: String]) -> [(String, String, UIImage)] {
    let relays = liveRelays()
    guard let relay = relays.first else { return [] }
    let fm = FileManager.default
    let dir = fm.temporaryDirectory.appendingPathComponent("live-tiles", isDirectory: true)
    try? fm.createDirectory(at: dir, withIntermediateDirectories: true)
    var out: [(String, String, UIImage)] = []
    for inv in lives {
        let tkeys = inv.thumbKeysJson()
        guard tkeys != "{}" else { continue }
        let (code, data) = liveRequest("\(relay)/inbox-since/\(liveThumbTag(inv.stream))/0", timeout: 3)
        guard code == 200, let data, let o = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              let notes = o["typing"] as? [[String: Any]] else { continue }
        var bestN: Int64 = -1
        var best = ""
        for n in notes {
            guard let ns = lvString(n), let r = lvParse(SealCore.liveOpenComment(inv.stream, inv.keysJson(), ns)),
                  (r["ok"] as? Bool) == true, (r["from"] as? String) == inv.from, (r["name"] as? String) == "thumb",
                  let t = lvParse(r["text"] as? String ?? ""), let name = t["h"] as? String, name.count == 64 else { continue }
            let num = (t["n"] as? NSNumber)?.int64Value ?? 0
            if num > bestN {
                bestN = num
                best = name
            }
        }
        guard !best.isEmpty, known[inv.stream] != best else { continue }
        // the nearest relay, else the next (the relays copy pieces between them)
        var bytes: Data?
        for r in relays {
            let (c, d) = liveRequest("\(r)/blob/\(best)", timeout: 6)
            if c == 200, let d {
                bytes = d
                break
            }
        }
        guard let bytes else { continue }
        let sealed = dir.appendingPathComponent(UUID().uuidString)
        let plain = dir.appendingPathComponent(UUID().uuidString)
        defer {
            try? fm.removeItem(at: sealed)
            try? fm.removeItem(at: plain)
        }
        guard (try? bytes.write(to: sealed)) != nil,
              let r = lvParse(SealCore.liveOpenSegment(inv.stream, inv.from, tkeys, sealed.path, plain.path)),
              (r["ok"] as? Bool) == true, (r["name"] as? String) == best,
              let img = UIImage(contentsOfFile: plain.path) else { continue }
        out.append((inv.stream, best, img))
    }
    return out
}

final class LiveSession: ObservableObject, @unchecked Sendable {
    let stream: String
    let title: String
    let mode: LiveMode
    /// Started from this group (its id), or "": the invites carry its tag, so members' group tab shows the live.
    let group: String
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
    /// The same people, oldest first (the out list keeps the newest 100). Under `lock`.
    private var removedOrder: [String] = []
    /// Kicked out or banned during this live, newest last: the live's screen shows them, to let back in. Main thread.
    @Published private(set) var outHere: [LiveFriend] = []
    /// Let back in during this live and not kicked out again since, newest last: a public card lists them. Under `lock`.
    private var letBack: [String] = []
    /// Post the public card now, not at its next turn (someone was just let back in or kicked out). Under `lock`.
    private var cardNow = false
    /// Key changes and kick / let-back-in notices, one at a time in the order I made them.
    private let turns = DispatchQueue(label: "denvion.live.turns")
    private var notesSeen = Set<String>()
    private var chatIds = Set<String>()
    /// Everyone who watched at some point: in a contacts or public live, the end summary goes to them.
    private var everWatched = Set<String>()
    private var cardsPosted = 0
    private let cardDone = DispatchSemaphore(value: 0)
    private var running = true
    private var queue: [Data] = []
    private let queueSignal = DispatchSemaphore(value: 0)
    private let uploaderDone = DispatchSemaphore(value: 0)
    private var n: Int64 = 0
    private var prev = ""
    /// Parts whose piece list is on every relay.
    private var made = Set<Int>()
    private var listWriters: [String: DispatchQueue] = [:]
    /// Pieces waiting to go onto each relay's list, oldest first. Under `lock`.
    private var listBacklog: [String: [(part: String, name: String)]] = [:]
    /// Relays with an update already queued in their writer (at most one waits at a time). Under `lock`.
    private var listDue = Set<String>()
    /// Per relay: pieces listed, updates sent. Under `lock`.
    private var listStats: [String: (pieces: Int, updates: Int)] = [:]
    private var relayCache: (list: [String], at: Date) = ([], .distantPast)
    private let dir: URL

    /// The live's folder (LiveShow.swift): things I can show viewers, newest last. Main thread.
    @Published private(set) var folder: [ShowItem] = []
    /// What I'm showing over the picture (nil: just me). Viewers get it once it's sent. Main thread.
    @Published private(set) var showing: ShowItem?
    /// A whiteboard or a note on show instead (LiveBoard.swift; nil: none).
    @Published private(set) var extra: LiveExtra?
    /// The board as I left it, so it's there again when I go back to it.
    var lastBoard: LiveExtra?
    /// The board's quick path (LiveBoard.swift): sealed in order, then each relay in order.
    private let fastSeal = DispatchQueue(label: "live-fast-seal")
    /// Under `lock`.
    private var fastPosters: [String: DispatchQueue] = [:]
    private var fastTag = ""
    /// Things being sealed and sent: id -> how far (0...1). Main thread.
    @Published private(set) var sendingShow: [String: Double] = [:]
    /// Something couldn't go out (shown once, then cleared by the screen). Main thread.
    @Published var showError: String?
    /// `showing`, for the sender queue. Set together with the encoder's show frame, under `lock`,
    /// so a send that finishes late can't put back something I've stopped showing since.
    private var showingNow: ShowItem?
    /// Sealing and sending shown things, one at a time.
    private let showSender = DispatchQueue(label: "denvion.live.show")
    /// The next shown piece's number (sender queue only).
    private var showN = SHOW_N0

    private(set) lazy var encoder = LiveEncoder { [weak self] seg in self?.enqueue(seg) }
    /// The chat list's live tile: the camera's small picture, sealed and posted every few seconds (one at a time).
    private let thumbQ = DispatchQueue(label: "live-thumb")
    private var thumbBusy = false // under lock
    private var thumbN: Int64 = 0 // on thumbQ

    /// A small picture of the camera (the encoder's, every 3 s): to the relays for the chat list's tile.
    private func postThumb(_ jpg: Data) {
        let go: Bool = lock.withLock {
            guard running, !thumbBusy else { return false }
            thumbBusy = true
            return true
        }
        guard go else { return }
        thumbQ.async { [self] in
            defer { lock.withLock { thumbBusy = false } }
            let (ep, key) = lock.withLock { (epoch, keys[epoch]) }
            guard let key else { return }
            let fm = FileManager.default
            let dir = fm.temporaryDirectory.appendingPathComponent("live-thumb", isDirectory: true)
            try? fm.createDirectory(at: dir, withIntermediateDirectories: true)
            let plain = dir.appendingPathComponent("p")
            let sealed = dir.appendingPathComponent("s")
            defer {
                try? fm.removeItem(at: plain)
                try? fm.removeItem(at: sealed)
            }
            guard (try? jpg.write(to: plain)) != nil else { return }
            thumbN += 1
            let seed = LiveMe.current.identitySeed
            guard let r = lvParse(SealCore.liveSealSegment(seed, stream, ep, thumbN, "", liveThumbKey(key), plain.path, sealed.path)),
                  (r["ok"] as? Bool) == true, let name = r["name"] as? String, let bytes = try? Data(contentsOf: sealed),
                  liveRelays().contains(where: { putBlob($0, name, bytes) }) else { return }
            guard let text = lvString(["h": name, "n": NSNumber(value: thumbN)]),
                  let c = lvParse(SealCore.liveComment(seed, stream, ep, key, "thumb", text)), (c["ok"] as? Bool) == true,
                  let note = c["note"], let body = lvString(note) else { return }
            let tag = liveThumbTag(stream)
            for relay in relayURLs { DispatchQueue.global(qos: .utility).async { postJSON("\(relay)/typing/\(tag)", body) } }
        }
    }

    init?(audience: [LiveFriend], title: String, mode: LiveMode = .pick, group: String = "") {
        guard let s = lvParse(SealCore.liveNew()),
              let stream = s["stream"] as? String, !stream.isEmpty,
              let token = s["token"] as? String, let key = s["key"] as? String else { return nil }
        self.stream = stream
        self.token = token
        self.title = title
        self.mode = mode
        self.group = group
        self.watchId = liveIds(stream, 0).watch
        // Banned people never join (the setup screen leaves them out too), and are out from the start.
        let open = audience.filter { !LiveBans.shared.has($0.identityPub) }
        self.audience = open
        self.audienceNow = open
        let banned = LiveBans.shared.all.map(\.identityPub)
        self.removedOrder = banned
        self.removedSet = Set(banned)
        self.dir = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0].appendingPathComponent("live-out")
        self.keys = [0: key]
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        updateOutList()
    }

    /// The out list in every segment of a public live: everyone kicked out or banned (the newest
    /// 100), so their app turns them away. Not in a live for friends: the key already does that,
    /// and the squad needn't learn whom I banned.
    private func updateOutList() {
        guard mode == .publicLive else { return }
        let ids = lock.withLock { removedOrder.suffix(100).map(liveOutId) }
        encoder.outList = ids.isEmpty ? nil : lvString(["out": ids]).map { Data($0.utf8) }
    }

    /// The live's meta. The group's tag (liveGroupTag) goes only in invites, never on a public card.
    private func meta(ended: Bool = false, card: Bool = false, extra: [String: Any] = [:]) -> String {
        var m: [String: Any] = [
            "title": title, "name": String(LiveMe.current.name.prefix(48)), "started": Int64(startedAt.timeIntervalSince1970),
            "seg_ms": LIVE_SEG_MS, "part": LIVE_PART_SEGMENTS, "mode": mode.rawValue,
        ]
        if !group.isEmpty && !card { m["g"] = liveGroupTag(group, stream) }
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
        encoder.onThumb = { [weak self] jpg in self?.postThumb(jpg) }
        encoder.start(mic: mic)
        Thread { [self] in makeList(0) }.start() // ready before the first segment is
        let up = Thread { [self] in upload() }
        up.name = "live-up"
        up.start()
        let squad = lock.withLock { audienceNow }
        let first = lock.withLock { keys[0] ?? "" }
        let m = meta()
        Thread { [self] in notify(squad, 0, first, m) }.start()
        if mode == .publicLive {
            let t = Thread { [self] in postCards() }
            t.name = "live-card"
            t.start()
        }
        let who = squad.map(\.name).joined(separator: ", ")
        print("Live: live \(stream.prefix(12)) (\(mode.rawValue)) started for \(mode == .publicLive ? "anyone on Denvion, invites to " : "")\(who)")
    }

    /// A public live: its signed card on every relay, repeated (with the viewer count) until the end.
    private func postCards() {
        defer { cardDone.signal() }
        while lock.withLock({ running }) {
            lock.withLock { cardNow = false }
            postCard(ended: false)
            let until = Date().addingTimeInterval(CARD_EVERY_S)
            while lock.withLock({ running && !cardNow }) && Date() < until { Thread.sleep(forTimeInterval: 0.25) }
        }
    }

    /// The card's meta, with as many of the newest people let back in as fit.
    private func cardMeta(ended: Bool, watching count: Int) -> String {
        var back: [String] = ended ? [] : lock.withLock { letBack.reversed().map(liveOutId) }
        while true {
            var extra: [String: Any] = ["watching": count]
            if !back.isEmpty { extra["back"] = back }
            let m = meta(ended: ended, card: true, extra: extra)
            if back.isEmpty || m.utf8.count <= CARD_META_MAX { return m }
            back.removeLast()
        }
    }

    private func postCard(ended: Bool) {
        let count = DispatchQueue.main.sync { watching.count }
        let me = LiveMe.current
        let key = ended ? "" : lock.withLock { keys[0] ?? "" }
        guard let made = lvParse(SealCore.livePublicCard(me.identitySeed, stream, me.devicePub, 0, key, ended,
                                                         cardMeta(ended: ended, watching: count))) else { return }
        guard (made["ok"] as? Bool) == true, let card = made["card"], let body = lvString(card) else {
            print("Live: public card not made: \(made["reason"] as? String ?? "")")
            return
        }
        let ok = relayURLs.filter { (200..<300).contains(postJSON("\($0)/lives", body)) }.count
        let first = lock.withLock { () -> Bool in
            cardsPosted += 1
            return cardsPosted == 1
        }
        if first || ended || ok == 0 { print("Live: public card\(ended ? " (ended)" : "") on \(ok) of \(relayURLs.count) relays") }
    }

    /// Someone outside my contacts, in a public live: known by their key, named as they say. Main thread.
    @MainActor private func stranger(_ from: String, _ name: String) -> LiveFriend? {
        guard mode == .publicLive, !lock.withLock({ removedSet.contains(from) }) else { return nil }
        let given = String(name.trimmingCharacters(in: .whitespaces).prefix(32))
        if let known = audience.first(where: { $0.identityPub == from }) {
            // Known so far as "Viewer ab12" (from a watching note): now they said who they are.
            if !known.devicePub.isEmpty || given.isEmpty || known.name == given { return known }
            let named = LiveFriend(name: given, identityPub: from, devicePub: "")
            audience = audience.map { $0.identityPub == from ? named : $0 }
            lock.withLock { audienceNow = audienceNow.map { $0.identityPub == from ? named : $0 } }
            return named
        }
        guard audience.count < MAX_STRANGERS + LiveMe.current.friends.count else { return nil }
        let f = LiveFriend(name: given.isEmpty ? "Viewer \(from.prefix(4))" : given, identityPub: from, devicePub: "")
        audience.append(f)
        lock.withLock { audienceNow.append(f) }
        return f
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

    /// Put a stored piece on these relays' lists. Each relay has one writer, so its list grows in
    /// order and a slow update never holds the next segment; the writer sends everything queued for
    /// its relay in one update per part, so a far relay stays one round trip behind at most. One
    /// update per segment could not keep up with RPC2 from Sydney (~0.58 s a request, two segments
    /// a second): its list fell further behind for as long as the live ran. Same as Android.
    private func addToLists(_ relays: [String], _ partId: String, _ name: String) {
        for relay in relays {
            lock.withLock { listBacklog[relay, default: []].append((part: partId, name: name)) }
            scheduleListUpdate(relay)
        }
    }

    private func scheduleListUpdate(_ relay: String) {
        let first = lock.withLock { listDue.insert(relay).inserted }
        guard first else { return } // the queued update will take this piece too
        writer(relay).async { [self] in
            lock.withLock { _ = listDue.remove(relay) } // pieces added from here on get an update of their own
            sendListUpdate(relay)
        }
    }

    /// On the relay's writer queue: everything queued, one request per part, in order.
    private func sendListUpdate(_ relay: String) {
        let batch = lock.withLock { () -> [(part: String, name: String)] in
            let b = listBacklog[relay] ?? []
            listBacklog[relay] = []
            return b
        }
        var i = 0
        while i < batch.count {
            let start = i
            let part = batch[i].part
            var names: [String] = []
            while i < batch.count && batch[i].part == part {
                names.append(batch[i].name)
                i += 1
            }
            guard let body = lvString(["token": token, "add": names] as [String: Any]) else { continue }
            let code = postJSON("\(relay)/pending/\(part)", body)
            if code == -1 || code >= 500 {
                // Not taken: back to the front, in order; the next update tries them again.
                let rest = Array(batch[start...])
                lock.withLock { listBacklog[relay] = rest + (listBacklog[relay] ?? []) }
                return
            }
            if (200..<300).contains(code) {
                lock.withLock {
                    let s = listStats[relay] ?? (pieces: 0, updates: 0)
                    listStats[relay] = (pieces: s.pieces + names.count, updates: s.updates + 1)
                }
            }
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
            let seg = cur.n
            // Nearest relay first; a stuck one hands the piece to the next after LIVE_HEDGE_MS
            // instead of holding the live for its whole timeout.
            guard let home = storeOnFirstRelay(rs, note: { print("Live: segment \(seg): \($0)") },
                                               put: { putBlob($0, name, bytes) }) else {
                // Not stored anywhere: skip it without breaking the chain (n and prev stay).
                print("Live: segment \(cur.n): no relay took it")
                setError("Connection problem: some video didn't go out")
                encoder.requestKeyFrame()
                continue
            }
            let took = Int(Date().timeIntervalSince(t0) * 1000)
            if took > LIVE_HEDGE_MS { print("Live: segment \(seg) stored on \(home) after \(took) ms") }
            setError(nil)
            // The home relay's list first (most viewers read there), the rest behind it.
            addToLists([home] + rs.filter({ $0 != home }), partId, name)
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
        let inSquad = audience.first(where: { $0.identityPub == from })
        let found = mode == .publicLive ? (stranger(from, o["name"] as? String ?? "") ?? inSquad) : inSquad
        guard let friend = found, !lock.withLock({ removedSet.contains(from) }) else {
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
        if lock.withLock({ removedSet.contains(from) }) { return true }
        if !audience.contains(where: { $0.identityPub == from }) && stranger(from, "") == nil { return true }
        let isNew = watching[from] == nil
        watching[from] = Date()
        lock.withLock { _ = everWatched.insert(from) }
        if isNew {
            print("Live: \(audience.first { $0.identityPub == from }?.name ?? "someone") is watching")
            encoder.requestKeyFrame() // their picture starts now, not at the next scheduled key frame
        }
        return true
    }

    /// Ban: kicked out now, and kept out of every later live of mine until unbanned.
    @MainActor func ban(_ f: LiveFriend) {
        LiveBans.shared.ban(f)
        kick(f)
        print("Live: banned \(f.name) from my lives")
    }

    /// Kick a viewer out of this live. For friends: everyone left gets a new key first, then the
    /// segments switch to it, and the kicked phone keeps nothing that opens them, and is told.
    /// Public: they go on the signed out list in every segment, so their app closes the live.
    @MainActor func kick(_ f: LiveFriend) {
        let at = NSNumber(value: Int64(Date().timeIntervalSince1970 * 1000))
        lock.withLock {
            removedSet.insert(f.identityPub)
            removedOrder.removeAll { $0 == f.identityPub }
            removedOrder.append(f.identityPub)
            audienceNow.removeAll { $0.identityPub == f.identityPub }
            letBack.removeAll { $0 == f.identityPub }
            if mode == .publicLive { cardNow = true }
        }
        outHere.removeAll { $0.identityPub == f.identityPub }
        outHere.append(f)
        audience.removeAll { $0.identityPub == f.identityPub }
        watching[f.identityPub] = nil
        updateOutList()
        if mode == .publicLive {
            // The key is on the public card: a new one would be there too. Their messages and
            // "watching" notes are dropped, the out list closes it on their phone, and a
            // contact's app is told at once as well.
            if !f.devicePub.isEmpty {
                let m = meta(ended: true, extra: ["removed": true, "at": at])
                turns.async { [self] in notify([f], lock.withLock { epoch }, "", m) }
            }
            print("Live: kicked \(f.name) out of this public live")
            return
        }
        turns.async { [self] in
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
            notify([f], ep, "", meta(ended: true, extra: ["removed": true, "at": at]))
            print("Live: removed \(f.name): now on key \(ep)")
            // What I'm showing goes again under the new key (the old pieces stay up meanwhile),
            // so someone who joins or is let back in from now on can open it, and they can't.
            Task { @MainActor [weak self] in
                guard let self, let item = self.showing else { return }
                self.show(item)
            }
        }
    }

    // ── the folder: show a photo, a video or a file over the picture (LiveShow.swift) ──

    @MainActor func addToFolder(_ item: ShowItem) { folder.append(item) }

    /// A quick board note (LiveBoard.swift): sealed under the live's key and signed like a message, then
    /// to every relay, so viewers see a line as it's drawn instead of two seconds later.
    func fastInk(_ payload: String) {
        let (live, ep, key) = lock.withLock { (running, epoch, keys[epoch]) }
        guard live, let key else { return }
        let seed = LiveMe.current.identitySeed
        let stream = self.stream
        fastSeal.async { [self] in
            guard let r = lvParse(SealCore.liveComment(seed, stream, ep, key, "board", payload)), (r["ok"] as? Bool) == true,
                  let note = r["note"], let noteStr = lvString(note) else { return }
            let tag = lock.withLock { () -> String in
                if fastTag.isEmpty { fastTag = boardFastTag(stream) }
                return fastTag
            }
            for relay in relayURLs {
                let q = lock.withLock { () -> DispatchQueue in
                    if let q = fastPosters[relay] { return q }
                    let q = DispatchQueue(label: "live-fast-post")
                    fastPosters[relay] = q
                    return q
                }
                q.async { postJSON("\(relay)/typing/\(tag)", noteStr) }
            }
        }
    }

    /// Show a whiteboard or a note (LiveBoard.swift): it goes in the show frame itself, at once.
    @MainActor func showExtra(_ x: LiveExtra) {
        guard lock.withLock({ running }) else { return }
        showing = nil
        extra = x
        if case .board = x { lastBoard = x }
        let frame = x.frame()
        lock.withLock {
            showingNow = nil
            encoder.showFrame = frame
        }
    }

    /// Show this to viewers: sealed and sent first, unless it already went under the key in use now.
    @MainActor func show(_ item: ShowItem) {
        let (live, ep) = lock.withLock { (running, epoch) }
        guard live else { return }
        extra = nil
        let was = showing
        showing = item
        if !item.pieces.isEmpty && item.epoch == ep {
            let frame = item.meta().frame()
            lock.withLock {
                showingNow = item
                encoder.showFrame = frame
            }
            print("Live: showing \(item.kind.rawValue) \(item.name)")
            return
        }
        lock.withLock {
            showingNow = item
            if was !== item { encoder.showFrame = nil } // viewers keep the picture until this one is there
        }
        sendingShow[item.id] = 0
        showSender.async { [self] in send(item) }
    }

    @MainActor func stopShowing() {
        showing = nil
        extra = nil
        lock.withLock {
            showingNow = nil
            encoder.showFrame = nil
        }
        print("Live: showing nothing")
    }

    /// Out of the folder (and off the screen if shown). Viewers who saved it keep their copy.
    @MainActor func removeFromFolder(_ item: ShowItem) {
        if showing === item { stopShowing() }
        folder.removeAll { $0 === item }
        try? FileManager.default.removeItem(at: item.local)
    }

    /// On the sender queue: seal and store the pieces, then (if still wanted) put it on screen.
    private func send(_ item: ShowItem) {
        let t0 = Date()
        var failed: String?
        while failed == nil {
            let (live, ep) = lock.withLock { (running, epoch) }
            if !live || (!item.pieces.isEmpty && item.epoch == ep) { break }
            if let pieces = sealPieces(item, ep) {
                item.pieces = pieces
                item.epoch = ep
            } else {
                failed = "no relay took it"
            }
        }
        let live = lock.withLock { running }
        let failure = failed
        if failure == nil && live {
            print("Live: \(item.name) (\(sizeText(item.size)), \(item.pieces.count) piece(s)) sent in \(Int(Date().timeIntervalSince(t0) * 1000)) ms")
            let frame = item.meta().frame()
            let shown = lock.withLock { () -> Bool in
                guard showingNow === item, running else { return false }
                encoder.showFrame = frame
                return true
            }
            if shown { print("Live: showing \(item.kind.rawValue) \(item.name)") }
        } else if let failure, live {
            print("Live: couldn't send \(item.name): \(failure)")
            lock.withLock {
                if showingNow === item {
                    showingNow = nil
                    encoder.showFrame = nil
                }
            }
        }
        DispatchQueue.main.async { [self] in
            sendingShow[item.id] = nil
            guard failure != nil, live else { return }
            if showing === item { showing = nil }
            if folder.contains(where: { $0 === item }) { showError = "Couldn't send \(item.name) to your viewers" }
        }
    }

    /// The file sealed under key `ep` in pieces, each stored on a relay and listed for the end wipe.
    private func sealPieces(_ item: ShowItem, _ ep: Int) -> [String]? {
        guard let key = lock.withLock({ keys[ep] }), let input = try? FileHandle(forReadingFrom: item.local) else { return nil }
        defer { try? input.close() }
        makeList(SHOW_PART)
        let partId = liveIds(stream, SHOW_PART).part
        let me = LiveMe.current
        let total = Double(max(item.size, 1))
        var done = 0
        var names: [String] = []
        while lock.withLock({ running }) {
            guard let chunk = try? input.read(upToCount: SHOW_PIECE_BYTES), !chunk.isEmpty else { break }
            let inF = dir.appendingPathComponent("show-in")
            let outF = dir.appendingPathComponent("show-out")
            defer {
                try? FileManager.default.removeItem(at: inF)
                try? FileManager.default.removeItem(at: outF)
            }
            let n = showN
            showN += 1
            guard (try? chunk.write(to: inF)) != nil,
                  let r = lvParse(SealCore.liveSealSegment(me.identitySeed, stream, ep, n, "", key, inF.path, outF.path)),
                  (r["ok"] as? Bool) == true, let name = r["name"] as? String,
                  let bytes = try? Data(contentsOf: outF) else {
                print("Live: \(item.name): piece not sealed")
                return nil
            }
            let rs = relays()
            // A big piece takes a while to go up: no second copy to the far relay unless this one fails.
            guard let home = storeOnFirstRelay(rs, hedgeMs: 30_000, note: { print("Live: \(item.name): \($0)") },
                                               put: { putBlob($0, name, bytes) }) else { return nil }
            addToLists([home] + rs.filter { $0 != home }, partId, name)
            names.append(name)
            done += chunk.count
            let p = Double(done) / total
            DispatchQueue.main.async { [self] in if sendingShow[item.id] != nil { sendingShow[item.id] = p } }
            if chunk.count < SHOW_PIECE_BYTES { break }
        }
        return names.isEmpty ? nil : names
    }

    /// Let someone I kicked out or banned back into this live (a ban is lifted too). For friends:
    /// back on the list, with the key in use now (after any change a kick-out made). Public: off
    /// the out list, and the card names them, for someone who isn't my contact to hear it.
    @MainActor func letBackIn(_ f: LiveFriend) {
        guard lock.withLock({ removedSet.contains(f.identityPub) }) else { return }
        let at = NSNumber(value: Int64(Date().timeIntervalSince1970 * 1000))
        LiveBans.shared.unban(f.identityPub)
        let contact = !f.devicePub.isEmpty
        lock.withLock {
            removedSet.remove(f.identityPub)
            removedOrder.removeAll { $0 == f.identityPub }
            if mode == .publicLive {
                letBack.removeAll { $0 == f.identityPub }
                letBack.append(f.identityPub)
                cardNow = true
            }
            if contact && !audienceNow.contains(where: { $0.identityPub == f.identityPub }) { audienceNow.append(f) }
        }
        outHere.removeAll { $0.identityPub == f.identityPub }
        updateOutList()
        // A contact is back on the list now, and told; anyone else joins it again when they watch.
        if contact {
            if !audience.contains(where: { $0.identityPub == f.identityPub }) { audience.append(f) }
            turns.async { [self] in
                let (ep, key) = lock.withLock { (epoch, keys[epoch]) }
                guard let key else { return }
                notify([f], ep, key, meta(extra: ["back": true, "at": at]))
                print("Live: \(f.name) told they're back in (key \(ep))")
            }
        }
        print("Live: let \(f.name) back in")
    }

    /// End the live: last pieces out, everyone told, pieces wiped from the relays shortly after.
    /// Blocking: call it off the main thread.
    func end() -> LiveSummary {
        encoder.onThumb = nil
        lock.withLock {
            showingNow = nil
            encoder.showFrame = nil
        }
        encoder.stop()
        lock.withLock { running = false }
        // The folder goes with the live (a piece being sealed stops at the next one).
        let items = DispatchQueue.main.sync { () -> [ShowItem] in
            showing = nil
            extra = nil
            return folder
        }
        showSender.async { for item in items { try? FileManager.default.removeItem(at: item.local) } }
        queueSignal.signal()
        _ = uploaderDone.wait(timeout: .now() + 4)
        // The last pieces' list updates go out before "done", so no viewer stops reading short
        // (one more update per relay, for pieces a failed update put back).
        for relay in lock.withLock({ Array(listWriters.keys) }) { scheduleListUpdate(relay) }
        let drained = DispatchGroup()
        for q in lock.withLock({ Array(listWriters.values) }) {
            drained.enter()
            q.async { drained.leave() }
        }
        _ = drained.wait(timeout: .now() + 4)
        for (relay, s) in lock.withLock({ listStats }) {
            let left = lock.withLock { listBacklog[relay]?.count ?? 0 }
            print("Live: list on \(relay): \(s.pieces) pieces in \(s.updates) updates, \(left) left")
        }
        let s = lock.withLock { (n: n, prev: prev, ep: epoch, squad: audienceNow.filter { !$0.devicePub.isEmpty }, watched: everWatched) }
        let parts = s.n == 0 ? 0 : Int((s.n - 1) / Int64(LIVE_PART_SEGMENTS)) + 1
        let seconds = Int64(Date().timeIntervalSince(startedAt))
        let lastPart = max(parts - 1, 0)
        if let done = lvString(["token": token, "done": true] as [String: Any]) {
            for r in relayURLs { postJSON("\(r)/pending/\(liveIds(stream, lastPart).part)", done) }
        }
        notify(s.squad, s.ep, "", meta(ended: true, extra: ["segments": s.n, "fingerprint": s.prev]))
        if mode == .publicLive {
            _ = cardDone.wait(timeout: .now() + 9) // its last card must not land after the end card
            postCard(ended: true)
        }
        // The fingerprint message: to the squad I picked; for a contacts or public live, to the contacts who watched.
        let summaryTo = mode == .pick ? s.squad : s.squad.filter { s.watched.contains($0.identityPub) }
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
        return LiveSummary(seconds: seconds, segments: s.n, fingerprint: s.prev, audience: summaryTo)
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
    /// What the streamer shows over the picture now (nil: nothing), and the file once it's here. Main thread.
    @Published private(set) var shown: LiveShown?
    /// Or a whiteboard or a note (LiveBoard.swift), straight from the frame.
    @Published private(set) var extra: LiveExtra?
    /// The last board / note frame, so an unchanged one isn't read again every segment.
    private var extraFrame: Data?
    /// The quick path's lines and text for the board on show (LiveBoard.swift), newer than the live's.
    @Published private(set) var fast: [BoardItem] = []
    private let fastInk = FastInk()
    /// The board on show now, for the quick path's thread. Under `lock`.
    private var boardNow: String?

    private let lock = NSLock()
    private var running = true
    private var player: LivePlayer?
    /// The show frame on screen now, for the watch thread. Under `lock`.
    private var shownMeta: ShowMeta?
    /// Fetched already, by first piece: shown again, it's there at once. Under `lock`.
    private var fetched: [String: URL] = [:]
    private var fetching = Set<String>()
    private let showDir: URL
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
        showDir = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0].appendingPathComponent("live-show")
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try? FileManager.default.createDirectory(at: showDir, withIntermediateDirectories: true)
        let t = Thread { [weak self] in self?.follow() }
        t.name = "live-watch"
        t.start()
        let f = Thread { [weak self] in self?.fastLoop() }
        f.name = "live-fast-ink"
        f.start()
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
        // What was shown goes with the live (saving it, where allowed, made a copy).
        let mine = "\(inv.stream.prefix(12))-"
        let folder = showDir
        DispatchQueue.global(qos: .utility).async {
            let names = (try? FileManager.default.contentsOfDirectory(atPath: folder.path)) ?? []
            for n in names where n.hasPrefix(mine) { try? FileManager.default.removeItem(at: folder.appendingPathComponent(n)) }
        }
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
                        if let newest = inv.newestKey(), newest.epoch > epoch {
                            // An older key than any I hold (let back in just as the key changed): skip it.
                            cursor += 1
                            continue segments
                        }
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
            let watched = inv
            Task { @MainActor in LiveInvites.shared.markOver(watched) }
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
        if let out = parsed.1.last(where: { $0.track == 4 }) { checkOut(out.data) }
        onShow(parsed.1.last(where: { $0.track == 5 })?.data)
        currentPlayer?.push(parsed.0, parsed.1)
        let n = (r["n"] as? NSNumber)?.int64Value ?? 0
        if n % 20 == 0, let f = parsed.1.last(where: { $0.track == 1 }) {
            let age = (Int64(Date().timeIntervalSince1970 * 1_000_000) - (parsed.0.wallAtPts0Us + f.ptsUs)) / 1000
            print("Live: segment \(n) here: newest picture \(age) ms old")
        }
        return .ok(n, r["prev"] as? String ?? "")
    }

    /// While a board is on show: the nearest relay, several times a second, for the streamer's quick
    /// notes. Each is opened with the live's key and must be signed by the streamer.
    private func fastLoop() {
        let tag = boardFastTag(inv.stream)
        var seen = Set<String>()
        var newest: Int64 = 0
        var relays: [String] = []
        var rankedAt = Date.distantPast
        var lastBoard: String?
        while lock.withLock({ running }) {
            guard let board = lock.withLock({ boardNow }) else {
                lastBoard = nil
                DispatchQueue.main.async { if !self.fast.isEmpty { self.fast = [] } }
                Thread.sleep(forTimeInterval: 0.4)
                continue
            }
            if Date().timeIntervalSince(rankedAt) > 30 {
                relays = liveRelays()
                rankedAt = Date()
            }
            var changed = board != lastBoard
            lastBoard = board
            if let relay = relays.first {
                let (code, data) = liveRequest("\(relay)/inbox-since/\(tag)/0", timeout: 3)
                if code == 200, let data, let o = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
                   let notes = o["typing"] as? [[String: Any]] {
                    var there = Set<String>()
                    for n in notes {
                        // a note is told by its sealed box (a dictionary's keys come back in any order)
                        guard let box = n["b"] as? String, let ns = lvString(n) else { continue }
                        there.insert(box)
                        guard seen.insert(box).inserted else { continue }
                        guard let r = lvParse(SealCore.liveOpenComment(inv.stream, inv.keysJson(), ns)), (r["ok"] as? Bool) == true,
                              (r["from"] as? String) == inv.from, (r["name"] as? String) == "board" else { continue }
                        let ts = (r["ts"] as? NSNumber)?.int64Value ?? 0
                        if ts < newest - 4 { continue } // an old one the relay still holds
                        newest = max(newest, ts)
                        if fastInk.take(r["text"] as? String ?? "", now: Date()) { changed = true }
                    }
                    seen = seen.intersection(there) // the relay has forgotten the rest
                }
            }
            if fastInk.prune(now: Date()) { changed = true }
            if changed {
                let items = fastInk.items(board)
                DispatchQueue.main.async { self.fast = items }
            }
            Thread.sleep(forTimeInterval: 0.14)
        }
    }

    /// The segment's show frame (or none: nothing is shown). Something new is fetched on its own thread.
    private func onShow(_ data: Data?) {
        // a whiteboard or a note: everything is in the frame
        if let data {
            if lock.withLock({ extraFrame == data }) { return }
            if let x = parseLiveExtra(data) {
                lock.withLock {
                    extraFrame = data
                    shownMeta = nil
                    if case .board(let id, _) = x { boardNow = id } else { boardNow = nil }
                }
                DispatchQueue.main.async {
                    self.extra = x
                    self.shown = nil
                }
                return
            }
        }
        let hadExtra = lock.withLock { () -> Bool in
            let had = extraFrame != nil
            extraFrame = nil
            boardNow = nil
            return had
        }
        if hadExtra { DispatchQueue.main.async { self.extra = nil } }
        guard let m = data.flatMap(ShowMeta.parse) else {
            let had = lock.withLock { () -> Bool in
                let had = shownMeta != nil
                shownMeta = nil
                return had
            }
            if had {
                DispatchQueue.main.async { self.shown = nil }
                print("Live: \(inv.fromName) stopped showing")
            }
            return
        }
        let first = m.pieces[0]
        let (same, ready, start) = lock.withLock { () -> (Bool, URL?, Bool) in
            if shownMeta == m { return (true, nil, false) }
            shownMeta = m
            if let f = fetched[first] { return (false, f, false) }
            return (false, nil, fetching.insert(first).inserted)
        }
        if same { return }
        if let ready {
            DispatchQueue.main.async { self.shown = LiveShown(meta: m, file: ready, progress: 1) }
            return
        }
        DispatchQueue.main.async { self.shown = LiveShown(meta: m) }
        print("Live: \(inv.fromName) is showing \(m.kind.rawValue) \(m.name) (\(sizeText(m.size)))")
        if start {
            let t = Thread { [weak self] in self?.fetchShow(m) }
            t.name = "live-show"
            t.start()
        }
    }

    /// Every piece: fetched, its signature checked, that it is the piece named, opened; in order.
    private func fetchShow(_ m: ShowMeta) {
        let first = m.pieces[0]
        let folder = showDir.appendingPathComponent("\(inv.stream.prefix(12))-\(first.prefix(16))")
        let out = folder.appendingPathComponent(shownFileName(m))
        let t0 = Date()
        let relays = liveRelays()
        var problem: String?
        do {
            try? FileManager.default.removeItem(at: folder)
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
            guard FileManager.default.createFile(atPath: out.path, contents: nil) else { throw ShowProblem("couldn't write it") }
            let sink = try FileHandle(forWritingTo: out)
            defer { try? sink.close() }
            for (i, name) in m.pieces.enumerated() {
                guard isRunning else { throw ShowProblem("closed") }
                var bytes: Data?
                for attempt in 0..<4 { // the far relay may not have its copy yet
                    bytes = relays.lazy.compactMap({ getBlob($0, name) }).first
                    if bytes != nil { break }
                    if attempt < 3 { Thread.sleep(forTimeInterval: 0.7) }
                }
                guard let bytes else { throw ShowProblem("piece \(i + 1) isn't on the relays") }
                let inF = dir.appendingPathComponent("show-\(name)")
                let plainF = dir.appendingPathComponent("show-plain-\(name)")
                defer {
                    try? FileManager.default.removeItem(at: inF)
                    try? FileManager.default.removeItem(at: plainF)
                }
                try bytes.write(to: inF)
                guard let r = lvParse(SealCore.liveOpenSegment(inv.stream, inv.from, inv.keysJson(), inF.path, plainF.path)) else {
                    throw ShowProblem("couldn't open it")
                }
                guard (r["ok"] as? Bool) == true else { throw ShowProblem(r["reason"] as? String ?? "refused") }
                guard (r["name"] as? String) == name, ((r["n"] as? NSNumber)?.int64Value ?? 0) >= SHOW_N0 else {
                    throw ShowProblem("not the piece named")
                }
                try sink.write(contentsOf: Data(contentsOf: plainF))
                let p = Double(i + 1) / Double(m.pieces.count)
                DispatchQueue.main.async { if self.shown?.meta == m { self.shown?.progress = p } }
            }
        } catch {
            problem = (error as? ShowProblem)?.message ?? error.localizedDescription
        }
        let ok = problem == nil
        lock.withLock {
            fetching.remove(first)
            if ok { fetched[first] = out }
        }
        if ok {
            print("Live: \(m.name) here in \(Int(Date().timeIntervalSince(t0) * 1000)) ms")
        } else {
            print("Live: couldn't get \(m.name) from \(inv.fromName): \(problem ?? "")")
            try? FileManager.default.removeItem(at: folder)
        }
        DispatchQueue.main.async {
            guard self.shown?.meta == m else { return }
            self.shown?.file = ok ? out : nil
            self.shown?.failed = !ok
        }
    }

    /// The streamer's signed out list (a public live): am I on it? Then this live is over for me.
    private func checkOut(_ data: Data) {
        guard !inv.removed, let o = lvParse(String(decoding: data, as: UTF8.self)), let out = o["out"] as? [String] else { return }
        if out.contains(liveOutId(LiveMe.current.identityPub)) {
            inv.removed = true
            let stream = inv.stream
            Task { @MainActor in LiveInvites.shared.turnedAway(stream) }
            print("Live: \(inv.fromName) removed me from their live")
        }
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
