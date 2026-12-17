import AVFoundation
import CoreMedia
import CryptoKit
import Foundation
import Security
import UIKit
import WebRTC

// ───────────────────────────── Denvion Meet ──────────────────────────────────────
//
// Mirrors android-app/.../Meet.kt (same invites, same node, same data channel messages, same
// encryption: an iPhone and an Android phone sit in the same meeting).
//
// Meetings: everyone talks and shows video at once, like a Teams call (a live is one person
// showing, the rest watching: Live.swift).
//
//   camera + mic ──▶ WebRTC (UDP, real time) ──▶ meeting node (meet-node, our own Rust SFU)
//   ──▶ everyone else in the same meeting, and nowhere else.
//
// * Every audio and video frame is encrypted on the phone (RTCFrameCryptor, AES-GCM) with the
//   meeting key before it leaves; the node forwards frames it cannot open. Meeting chat is
//   encrypted with the same key (AES-GCM, below) and relayed unopened.
// * The room id and key travel only in sealed, signed invites: the same invite as a live
//   (seal-ffi live.rs live_invite) under the mailbox key "meet", meta kind "meet". Old apps
//   don't know "meet" and skip it.
// * To get in, a phone shows the node a pass signed with its identity (seal-core meet.rs), so
//   the names on the tiles are real Denvion identities. The room id is H(host || nonce) and only
//   the host's phone knows the nonce: the host's pass proves they made the room, which lets them
//   remove people, ask everyone to mute and end the meeting for all. Nothing for that is stored
//   on the node.
// * The node adds, over one data channel (meet-node protocol.rs): the roster (verified ids,
//   mic / camera / hand), who is speaking (from the audio level in each packet's header, which
//   stays readable), reactions, chat, and the host's controls.
//
// Leaving the app: the camera stops (iOS allows no camera in the background), the meeting goes
// on with my voice (audio background mode), and the picture comes back when I do.
//
// One media thing at a time on a phone: a meeting, my live, or a live I watch.

/// At most this many people in one meeting (meet-node MEET_MAX_ROOM).
let MEET_MAX_PEOPLE = 12
/// Longest chat message (meet-node takes 12,000 characters of ciphertext).
let MEET_CHAT_MAX = 2000
/// An invite older than this is not offered: the meeting is long over.
private let MEET_INVITE_MAX_AGE_S: Int64 = 8 * 3600
/// A new invite shows as a card ("Maya invited you", Join / Not now) for this long; after that only in the row.
private let MEET_RING_S: Int64 = 120
/// The salt the frame key is derived with (HKDF in libwebrtc's FrameCryptor). Same on Android.
private let FRAME_SALT = Data("DSCP-2/meet-frames".utf8)
/// Frames starting with these bytes pass unencrypted: none of ours do (never sent).
private let FRAME_MAGIC = Data("DSCP-2/meet-none".utf8)

private let CAPTURE_W: Int32 = 960
private let CAPTURE_H: Int32 = 540
private let CAPTURE_FPS = 24
private let VIDEO_MAX_BPS = 700_000
/// What the host presents: one track, so it can have more than a camera.
private let SHARE_MAX_BPS = 1_500_000
private let MAX_ATTEMPTS = 8

/// Meeting nodes. RPC2 (London) only so far (owner OK 2026-12-05); more regions, linked, later.
enum MeetNodes {
    static let urls = ["http://51.89.43.171:7880"]
}

private func mtParse(_ s: String) -> [String: Any]? {
    (try? JSONSerialization.jsonObject(with: Data(s.utf8))) as? [String: Any]
}

private func mtString(_ o: Any) -> String? {
    (try? JSONSerialization.data(withJSONObject: o)).flatMap { String(data: $0, encoding: .utf8) }
}

private func unhex(_ s: String) -> Data? {
    let t = Array(s.trimmingCharacters(in: .whitespaces).utf8)
    guard t.count % 2 == 0 else { return nil }
    var out = Data(capacity: t.count / 2)
    var i = 0
    while i < t.count {
        guard let b = UInt8(String(bytes: t[i..<i + 2], encoding: .ascii) ?? "", radix: 16) else { return nil }
        out.append(b)
        i += 2
    }
    return out
}

private func randomHex(_ n: Int) -> String {
    var b = [UInt8](repeating: 0, count: n)
    _ = SecRandomCopyBytes(kSecRandomDefault, b.count, &b)
    return b.map { String(format: "%02x", $0) }.joined()
}

private final class MeetBox<T>: @unchecked Sendable {
    var v: T
    init(_ v: T) { self.v = v }
}

private struct MeetError: Error, CustomStringConvertible {
    let description: String
    init(_ d: String) { description = d }
}

private let meetHTTP: URLSession = {
    let c = URLSessionConfiguration.ephemeral
    c.timeoutIntervalForRequest = 8
    return URLSession(configuration: c)
}()

/// POST JSON from the meeting's thread (never the main thread): (http code, the JSON answer if
/// there was one). -1 when the node can't be reached.
private func meetPost(_ urlStr: String, _ body: String, timeout: TimeInterval = 8) -> (Int, [String: Any]?) {
    guard let url = URL(string: urlStr) else { return (-1, nil) }
    var req = URLRequest(url: url)
    req.httpMethod = "POST"
    req.timeoutInterval = timeout
    req.setValue("application/json", forHTTPHeaderField: "Content-Type")
    req.httpBody = Data(body.utf8)
    let out = MeetBox<(Int, [String: Any]?)>((-1, nil))
    let done = DispatchSemaphore(value: 0)
    meetHTTP.dataTask(with: req) { data, resp, _ in
        let json = data.flatMap { (try? JSONSerialization.jsonObject(with: $0)) as? [String: Any] }
        out.v = ((resp as? HTTPURLResponse)?.statusCode ?? -1, json)
        done.signal()
    }.resume()
    done.wait()
    return out.v
}

/// GET JSON from a background thread (never the main thread): (http code, the JSON answer if
/// there was one). -1 when the node can't be reached.
private func meetGet(_ urlStr: String) -> (Int, [String: Any]?) {
    guard let url = URL(string: urlStr) else { return (-1, nil) }
    var req = URLRequest(url: url)
    req.timeoutInterval = 6
    let out = MeetBox<(Int, [String: Any]?)>((-1, nil))
    let done = DispatchSemaphore(value: 0)
    meetHTTP.dataTask(with: req) { data, resp, _ in
        let json = data.flatMap { (try? JSONSerialization.jsonObject(with: $0)) as? [String: Any] }
        out.v = ((resp as? HTTPURLResponse)?.statusCode ?? -1, json)
        done.signal()
    }.resume()
    done.wait()
    return out.v
}

/// Whether anyone is in this meeting on any node; nil when no node could tell (down, or too old to know).
private func meetRoomLive(_ room: String) -> Bool? {
    var told = false
    for node in MeetNodes.urls {
        let (code, resp) = meetGet("\(node)/meet/room/\(room)")
        guard code == 200, let resp, (resp["ok"] as? Bool) == true else { continue }
        if (resp["live"] as? Bool) == true { return true }
        told = true
    }
    return told ? false : nil
}

// ───────────────────────────── invites ─────────────────────────────────────────

/// A meeting a contact (or, for a group's meeting, one of the group's admins) invited me to.
/// Touched on the main thread only (MeetInvites, the screens).
final class MeetInvite: Identifiable, @unchecked Sendable {
    let room: String
    let key: String
    let from: String
    let fromName: String
    let title: String
    /// When the meeting started (the inviter's clock, seconds).
    let started: Int64
    /// When this invite was made (seconds): someone can be invited into a meeting that is already on.
    let invitedAt: Int64
    /// The group whose meeting this is (an admin started it from the group), or "".
    let group: String
    /// A call (Calls.swift): CALL_VOICE or CALL_VIDEO; "" for a meeting.
    let call: String
    var ended = false
    /// "Not now", or I joined it: no card again for this invite (it stays in the row to join).
    var dismissed = false
    /// The node says no one is in the meeting (its host's app was closed without an end notice):
    /// hidden while so. MeetInvites asks the node now and then; someone joining brings it back.
    var empty = false
    var checkedAt: Int64 = 0
    var misses = 0
    var id: String { room }

    init(room: String, key: String, from: String, fromName: String, title: String, started: Int64, invitedAt: Int64,
         group: String = "", call: String = "") {
        self.group = group
        self.call = call
        self.room = room
        self.key = key
        self.from = from
        self.fromName = fromName
        self.title = title
        self.started = started
        self.invitedAt = invitedAt
    }

    var age: Int64 { Int64(Date().timeIntervalSince1970) - invitedAt }
    var fresh: Bool { !ended && !empty && age < MEET_INVITE_MAX_AGE_S }
    var ringing: Bool { fresh && !dismissed && age < (call.isEmpty ? MEET_RING_S : CALL_RING_S) }
}

@MainActor final class MeetInvites: ObservableObject {
    static let shared = MeetInvites()
    /// room -> the newest invite to it.
    @Published private(set) var active: [String: MeetInvite] = [:]
    private var handled = Set<String>()
    /// Meetings whose end notice I've had: a late invite to one doesn't bring it back.
    private var endedRooms = Set<String>()

    /// A mailbox item with a "meet" invite or end notice. Contacts' invites count, and a group's
    /// meeting from one of that group's admins (in my copy of the group), contact or not.
    func consider(_ item: [String: Any]) {
        guard let id = item["seal_id"] as? String, !id.isEmpty, !handled.contains(id) else { return }
        let me = LiveMe.current
        guard !me.deviceSeed.isEmpty, let m = item["meet"], let mStr = mtString(m),
              let a = mtParse(SealCore.liveAccept(me.deviceSeed, mStr)) else { return }
        guard (a["ok"] as? Bool) == true else {
            handled.insert(id)
            print("Meet: invite refused: \(a["reason"] as? String ?? "")")
            return
        }
        let meta = (a["meta"] as? [String: Any]) ?? mtParse(a["meta"] as? String ?? "") ?? [:]
        guard (meta["kind"] as? String) == "meet" else {
            handled.insert(id)
            return
        }
        let from = a["from"] as? String ?? ""
        let room = a["stream"] as? String ?? ""
        // A group's meeting (owner 2026-12-11: the pinned group's tab shows MEETING while it's on):
        // the tag is a hash of the group and this room (as a group's live, Live.swift liveGroupTag),
        // so the signed but readable invite doesn't name the group; only a member can match it.
        var group: ChatGroup? = nil
        if let tag = meta["g"] as? String, tag.count == 64 {
            group = me.groups.first { !$0.gone && $0.isAdmin(from) && liveGroupTag($0.id, room) == tag }
        }
        // Not (yet) a contact or the group's admin: look again next time; the lists may still be loading.
        guard let fromName = me.friends.first(where: { $0.identityPub == from })?.name ?? group?.member(from)?.name
        else { return }
        handled.insert(id)
        guard !room.isEmpty else { return }
        let ts = (a["ts"] as? NSNumber)?.int64Value ?? 0
        if Int64(Date().timeIntervalSince1970) - ts > MEET_INVITE_MAX_AGE_S { return }
        let callKind = meta["call"] as? String ?? ""
        let call = callKind == CALL_VOICE || callKind == CALL_VIDEO ? callKind : ""
        // The answer to a call I made (Calls.swift): their phone rings, they declined, or they're
        // busy. It carries no key, so an older app drops it below.
        if !call.isEmpty, let re = meta["re"] as? String, !re.isEmpty {
            Calls.shared.reply(room: room, from: from, re: re)
            return
        }
        if (meta["ended"] as? Bool) == true {
            endedRooms.insert(room)
            active[room]?.ended = true
            var next = active
            next[room] = nil
            active = next
            // a call still ringing here: the caller hung up first (missed)
            if !call.isEmpty { Calls.shared.cancelled(room) }
            // I'm in it, and the host's end on the node didn't reach me (it closed first): end it
            // now. Only the host sends end notices; it counts only from whoever the node says hosts it.
            if let s = MeetHost.shared.current, s.room == room, !s.isHost { s.endedByHost(from) }
            print("Meet: \(fromName)'s \(call.isEmpty ? "meeting" : "call") \(room.prefix(10)) ended")
            return
        }
        let key = a["key"] as? String ?? ""
        if key.isEmpty || endedRooms.contains(room) { return }
        // a call comes only from a contact (not a group's admin)
        if !call.isEmpty && !me.friends.contains(where: { $0.identityPub == from }) { return }
        let inv = MeetInvite(room: room, key: key, from: from, fromName: fromName,
                             title: meta["title"] as? String ?? "",
                             started: (meta["started"] as? NSNumber)?.int64Value ?? ts, invitedAt: ts,
                             group: call.isEmpty ? (group?.id ?? "") : "", call: call)
        print("Meet: invite from \(fromName) to \(call.isEmpty ? "meeting" : "a \(call) call") \(room.prefix(10))\(group != nil ? " (a group's)" : "")")
        var next = active
        next[room] = inv
        active = next
        if !call.isEmpty { Calls.shared.incoming(inv) }
        startChecking()
    }

    // An invite to a meeting whose host's app closed (or crashed) gets no end notice: the node's
    // count of people in it is what tells. Two "empty" answers 15 s apart hide it (one, if the
    // invite is old), and never in its first minute: a host reconnecting leaves it empty briefly.
    private var checking = false

    private func startChecking() {
        if checking { return }
        checking = true
        Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: 3_000_000_000)
            while let self {
                await self.checkRooms()
                try? await Task.sleep(nanoseconds: 5_000_000_000)
            }
        }
    }

    private func checkRooms() async {
        let now = Int64(Date().timeIntervalSince1970)
        var changed = false
        for inv in active.values {
            if inv.ended || inv.age >= MEET_INVITE_MAX_AGE_S || inv.room.count != 64 { continue }
            if now - inv.checkedAt < (inv.empty ? 60 : 15) { continue }
            inv.checkedAt = now
            let room = inv.room
            // No node answered: leave it as it is.
            guard let live = await Task.detached(operation: { meetRoomLive(room) }).value else { continue }
            if live {
                inv.misses = 0
                if inv.empty {
                    inv.empty = false
                    changed = true
                    print("Meet: \(inv.fromName)'s meeting \(room.prefix(10)) has people again")
                }
            } else {
                inv.misses += 1
                if !inv.empty && inv.age >= 60 && inv.misses >= (inv.age > 300 ? 1 : 2) {
                    inv.empty = true
                    changed = true
                    print("Meet: \(inv.fromName)'s meeting \(room.prefix(10)) has no one in it: invite hidden")
                }
            }
        }
        if changed {
            let same = active
            active = same // the screens look again
        }
    }

    func dismiss(_ inv: MeetInvite) {
        inv.dismissed = true
        let same = active
        active = same // the screens look again
    }

    /// Meetings I can join now, newest invite first.
    var joinable: [MeetInvite] { active.values.filter { $0.fresh && $0.call.isEmpty }.sorted { $0.invitedAt > $1.invitedAt } }

    /// The group's meeting I can join now (the newest), or nil.
    func ofGroup(_ groupId: String) -> MeetInvite? {
        groupId.isEmpty ? nil : joinable.first { $0.group == groupId }
    }

    /// New meeting invites to show as a card (a call rings full screen instead: Calls.swift).
    var ringing: [MeetInvite] { active.values.filter { $0.ringing && $0.call.isEmpty }.sorted { $0.invitedAt > $1.invitedAt } }
}

/// Signed invites (with the meeting key) or end notices (empty key) to these friends.
private func sendMeetInvites(_ friends: [LiveFriend], room: String, key: String, meta: String) async {
    guard !friends.isEmpty else { return }
    let me = LiveMe.current
    let relays = await Pieces.relays()
    for f in friends {
        guard let inv = mtParse(SealCore.liveInvite(me.identitySeed, room, 0, key, f.devicePub, meta)),
              (inv["ok"] as? Bool) == true, let tag = inv["mailbox_tag"] as? String, let live = inv["live"],
              let body = mtString(["seal_id": "meet-\(room.prefix(16))-\(randomHex(6))", "meet": live] as [String: Any])
        else {
            print("Meet: no invite for \(f.name)")
            continue
        }
        // Every relay: the nearest copies to the others, but a meeting invite must not wait.
        for r in relays { _ = await httpPost("\(r)/inbox/\(tag)", body) }
    }
}

/// A call's answer back to whoever rang (Calls.swift): "ringing", "declined" or "busy". No key: old apps drop it.
func sendCallReply(_ to: LiveFriend, room: String, call: String, re: String) async {
    let m: [String: Any] = ["kind": "meet", "call": call, "re": re, "name": String(LiveMe.current.name.prefix(48))]
    await sendMeetInvites([to], room: room, key: "", meta: mtString(m) ?? "{}")
}

// ───────────────────────────── the meeting ─────────────────────────────────────

enum MeetStatus: Equatable {
    case connecting
    case inMeeting
    case reconnecting
    /// Over for me. `nil`: I left.
    case ended(String?)
}

/// One person in the meeting, as the node's roster says (ids are verified from their pass).
struct MeetPerson: Identifiable, Equatable {
    let id: String
    let name: String
    let host: Bool
    var mic: Bool
    var cam: Bool
    var hand: Bool
    let me: Bool
    /// What they present ("photo", "video", "doc", "screen"; only the host can), else "".
    var share = ""
}

struct MeetChat: Identifiable, Equatable {
    let n: Int
    let from: String
    let name: String
    let text: String
    let mine: Bool
    let at: Date
    /// A photo, video or file (MeetFiles.swift); `text` is then its caption, or what it is.
    var file: MeetFile? = nil
    /// Where the file is on this phone (being sent, or fetched).
    var path = ""
    /// How far its sending or fetching is (1 = done).
    var progress: Double = 1
    var failed = false
    var id: Int { n }
}

/// The longest chat message the node passes on (meet-node MAX_CHAT, 12,000), with room to spare.
private let MEET_CHAT_WIRE_MAX = 11_900

struct MeetReaction: Equatable {
    let emoji: String
    let at: Date
}

/// WebRTC set up once per app run.
enum MeetRtc {
    private static let lock = NSLock()
    private static var ready = false

    /// The iOS Simulator (used for testing; it has no camera), not a real iPhone.
    static let onSimulator: Bool = {
        #if targetEnvironment(simulator)
        return true
        #else
        return false
        #endif
    }()

    static func initialize() {
        lock.withLock {
            if ready { return }
            RTCInitializeSSL()
            ready = true
        }
    }

    /// Call audio: the voice path (echo cancelling), out of the loudspeaker (a meeting, a video
    /// call) or the earpiece (a voice call, Calls.swift). WebRTC applies this when its sound
    /// starts; each meeting sets it (setUpMedia).
    static func useSpeaker(_ speaker: Bool) {
        let c = RTCAudioSessionConfiguration.webRTC()
        c.category = AVAudioSession.Category.playAndRecord.rawValue
        c.mode = (speaker ? AVAudioSession.Mode.videoChat : AVAudioSession.Mode.voiceChat).rawValue
        c.categoryOptions = speaker ? [.defaultToSpeaker, .allowBluetooth] : [.allowBluetooth]
        RTCAudioSessionConfiguration.setWebRTC(c)
    }
}

/// The meeting on this phone (mine or one I joined), or nil.
@MainActor final class MeetHost: ObservableObject {
    static let shared = MeetHost()
    @Published private(set) var current: MeetSession?

    /// Start a meeting I host, and invite these friends. Nil while a live is on (one at a time).
    func start(invitees: [LiveFriend], title: String, group: String = "", call: String = "") -> MeetSession? {
        guard LiveHost.shared.current == nil, current == nil else { return nil }
        let me = LiveMe.current
        guard let m = mtParse(SealCore.meetNew(me.identitySeed)), (m["ok"] as? Bool) == true,
              let room = m["room"] as? String, let key = m["key"] as? String, let nonce = m["nonce"] as? String
        else {
            print("Meet: no meeting")
            return nil
        }
        let s = MeetSession(room: room, key: key, nonce: nonce, title: title, hostName: me.name, group: group,
                            call: call, peer: call.isEmpty ? "" : invitees.first?.identityPub ?? "")
        current = s
        s.invite(invitees)
        return s
    }

    /// Join a meeting I was invited to. Nil while a live is on.
    func join(_ inv: MeetInvite) -> MeetSession? {
        if let c = current, c.room == inv.room { return c }
        guard LiveHost.shared.current == nil, current == nil else { return nil }
        MeetInvites.shared.dismiss(inv)
        let s = MeetSession(room: inv.room, key: inv.key, nonce: "", title: inv.title, hostName: inv.fromName,
                            group: inv.group, call: inv.call, peer: inv.from)
        current = s
        return s
    }

    /// The meeting's screen is done with it (after it ended).
    func close(_ s: MeetSession) {
        if current === s { current = nil }
    }
}

/// One meeting on this phone. Created by MeetHost; `begin` (from the meeting's screen, once the
/// camera and microphone have been asked for) starts the media and joins the node.
///
/// The work runs on one serial queue (`q`) with blocking HTTP, like the Android version; what the
/// screens show is published on the main thread.
final class MeetSession: ObservableObject, @unchecked Sendable {
    let room: String
    private let key: String
    /// "" unless I host it: proves to the node that I made the room. Only in this phone's memory.
    private let nonce: String
    let title: String
    /// Who started it (shown while connecting).
    let hostName: String
    /// The group whose meeting this is (started from the group), or "": its tab shows MEETING.
    let group: String
    /// A call (Calls.swift): CALL_VOICE or CALL_VIDEO, with one other person; "" for a meeting.
    let call: String
    /// A call: the other person (their identity).
    let peer: String
    var isHost: Bool { !nonce.isEmpty }
    var isCall: Bool { !call.isEmpty }
    let startedAt = Date()
    /// A call: when the other person first came in, or nil while it rings.
    @Published private(set) var connectedAt: Date?
    /// A call I made: their phone is ringing (it said so).
    @Published var ringingThere = false
    /// The loudspeaker: on for a meeting or a video call; a voice call starts on the earpiece.
    @Published private(set) var speakerOn: Bool
    /// The same, for the meeting's queue: when they came in (nil while it rings).
    var connectedSince: Date? { lock.withLock { connectedQ } }
    private var connectedQ: Date?
    /// A call I made that ends unanswered: why, for the call log ("no_answer", "declined", "busy").
    var callOutcome: String? {
        get { lock.withLock { outcomeQ } }
        set { lock.withLock { outcomeQ = newValue } }
    }
    private var outcomeQ: String?
    /// A call: since when the other person has been gone (on `q`).
    private var aloneSince: Date?
    /// Who the node last said hosts this meeting (their id), kept after they've gone.
    private var lastHost = ""

    @Published private(set) var status: MeetStatus = .connecting
    @Published private(set) var people: [MeetPerson] = []
    /// Whoever spoke last (id), for the highlighted tile.
    @Published private(set) var speaker: String?
    /// id -> their video, while they send it.
    @Published private(set) var videos: [String: RTCVideoTrack] = [:]
    @Published private(set) var mic = true
    @Published private(set) var cam = true
    @Published private(set) var hand = false
    @Published private(set) var chat: [MeetChat] = []
    @Published private(set) var unread = 0
    /// id -> their latest reaction (shown on their tile for a few seconds).
    @Published private(set) var reactions: [String: MeetReaction] = [:]
    /// Something to tell me once ("Maya asked everyone to mute"); the screen clears it.
    @Published var notice: String?
    /// My own camera, for my tile.
    @Published private(set) var localVideo: RTCVideoTrack?
    @Published private(set) var frontCamera = true
    /// What I present (the host only), or nil.
    @Published private(set) var presenting: MeetPresenting?
    /// What I present, for the stage on my own screen.
    @Published private(set) var localShare: RTCVideoTrack?
    /// id -> what they present, while the node forwards it (the roster says when it's on).
    @Published private(set) var shares: [String: RTCVideoTrack] = [:]
    /// The photo or document page I present, to draw on (the host's Draw), or nil.
    @Published private(set) var inkPage: MeetInkPage?
    /// The host's document as this phone shows it (MeetDeck.swift), and the lines being drawn on it.
    @Published private(set) var deckView: MeetDeckView?
    @Published private(set) var deckFast: [BoardItem] = []
    /// I record this meeting (the host, MeetRecord.swift): since when, or nil.
    @Published private(set) var recording: Date?
    /// Someone else (the host) records it: their name, or nil.
    @Published private(set) var recordedBy: String?
    /// The recording, and what tells it who and what to show (main thread only).
    private var recorder: MeetRecorder?
    private var recTimer: Timer?
    /// WebRTC's sound hooks for a recording: held here (WebRTC holds them weakly).
    private let micTap = MeetSoundTap(mic: true)
    private let playTap = MeetSoundTap(mic: false)

    private let q = DispatchQueue(label: "meet", qos: .userInitiated)
    private let lock = NSLock()
    private var meId: String
    /// Who hosts, by the node's roster (its "host" comes from the verified pass).
    private var hostIdent = ""
    /// The host as the roster last had them (kept through a reconnect's roster without them) and what
    /// they present: for the host's document on this phone (MeetDeck.swift).
    private var deckHost = ""
    private var deckShare = ""
    /// The host: what it presents goes to the others' phones too. The others: the host's document here.
    private var deckOut: DeckOut?
    private var deckIn: DeckIn?
    private var begun = false
    private var over = false
    /// Each connection attempt's number: callbacks from an older connection are ignored.
    private var gen = 0
    /// Friends invited to this meeting from this phone (they get the end notice when I end it).
    private var invited: [LiveFriend] = []
    /// Frame cryptors by sender / receiver id; receiver id -> (whose, track id, what they present?).
    private var cryptors: [String: RTCFrameCryptor] = [:]
    private var receivers: [String: (who: String, track: String, share: Bool)] = [:]
    /// mid -> the node's name for the track there ("share-2cd9aa3d26"), from its latest offer.
    private var trackNames: [String: String] = [:]
    /// I'm recording (read from `q` too).
    private var recActive = false

    // on `q` only
    /// Who was in the roster last time (someone new while I record is told too).
    private var rosterIds: Set<String> = []
    /// Who `recordedBy` is (their id), to forget it when they're gone.
    private var recorderId: String?
    private var attempts = 0
    private var chatN = 0
    /// Each chat line's number (lines come from the meeting's queue and from file tasks).
    private func nextChatN() -> Int { lock.withLock { chatN += 1; return chatN } }
    private var micOn = true
    private var camOn = true
    private var handUp = false
    private var factory: RTCPeerConnectionFactory?
    private var keyProvider: RTCFrameCryptorKeyProvider?
    private var audioTrack: RTCAudioTrack?
    private var videoSource: RTCVideoSource?
    private var videoTrack: RTCVideoTrack?
    private var capturer: RTCCameraVideoCapturer?
    private var cameraDevice: AVCaptureDevice?
    /// On the Simulator, in place of the camera: see MeetTestPicture.swift.
    private var testPicture: MeetTestPicture?
    // What the host presents: its own track, made at the start so presenting needs no renegotiation.
    private var shareSource: RTCVideoSource?
    private var shareTrack: RTCVideoTrack?
    private var stills: MeetStillFrames?
    private var shareVideo: MeetVideoFile?
    private var doc: MeetDoc?
    private var presentingNow: MeetPresenting?
    // Drawing on what I present (owner 12-06): the clean picture and what's drawn on each page, all
    // under `lock`; the picture with the drawing on it is made on `inkQ`, the latest only.
    private let inkQ = DispatchQueue(label: "meet-ink", qos: .userInitiated)
    private var inkStills: MeetStillFrames?
    private var inkClean: MeetPicture?
    private var inkBackground: UIColor = .black
    private var inkId = ""
    private var inkSerial = 0
    private var inkPages: [String: [BoardItem]] = [:]
    private var inkQueued = false
    private var pc: RTCPeerConnection?
    private var dc: RTCDataChannel?
    private var pcEvents: MeetPcEvents?
    private var dcEvents: MeetChannelEvents?
    private let cryptorEvents = MeetCryptorEvents()

    init(room: String, key: String, nonce: String, title: String, hostName: String, group: String = "",
         call: String = "", peer: String = "") {
        self.group = group
        self.call = call
        self.peer = peer
        speakerOn = call != CALL_VOICE
        self.room = room
        self.key = key
        self.nonce = nonce
        self.title = title
        self.hostName = hostName
        meId = LiveMe.current.identityPub
        if !nonce.isEmpty {
            deckOut = DeckOut(room: room, meetingKey: key, fileKey: meetFileKey(key))
        } else {
            deckIn = DeckIn(
                room: room, meetingKey: key, fileKey: meetFileKey(key),
                hostId: { [weak self] in
                    guard let self else { return nil }
                    let h = lock.withLock { deckHost }
                    return h.isEmpty ? nil : h
                },
                wanted: { [weak self] in
                    guard let self else { return false }
                    return lock.withLock { deckShare == MeetShareKind.doc.rawValue || deckShare == MeetShareKind.photo.rawValue }
                },
                onView: { [weak self] v in DispatchQueue.main.async { self?.deckView = v } },
                onFast: { [weak self] f in DispatchQueue.main.async { self?.deckFast = f } }
            )
        }
    }

    /// A quick note from my drawing (a bit of a line, a letter): to everyone's phone at once.
    func inkFast(_ payload: String) {
        deckOut?.fast(payload)
    }

    /// My id as the node knows it (verified from my pass).
    var myId: String { lock.withLock { meId } }
    private var generation: Int { lock.withLock { gen } }
    private var isOver: Bool { lock.withLock { over } }
    private func ui(_ change: @escaping () -> Void) { DispatchQueue.main.async(execute: change) }
    private func onWorker(_ block: @escaping () -> Void) { q.async(execute: block) }
    private func later(_ ms: Int, _ block: @escaping () -> Void) { q.asyncAfter(deadline: .now() + .milliseconds(ms), execute: block) }

    // ── starting ──

    /// Start the camera and microphone (those allowed) and join. Once, however often the screen asks.
    func begin(micOk: Bool, camOk: Bool) {
        let first = lock.withLock { () -> Bool in
            if begun { return false }
            begun = true
            return true
        }
        guard first else { return }
        // A call I make rings for as long as their phone does (and the invite's trip), then gives up.
        if isCall && isHost {
            later(Int(CALL_RING_S) * 1000 + 5000) { [self] in
                if connectedSince == nil && !isOver {
                    callOutcome = "no_answer"
                    hangUp("No answer")
                }
            }
        }
        onWorker { [self] in
            setUpMedia(micOk: micOk, camOk: camOk)
            do {
                try connect()
            } catch {
                print("Meet: didn't connect: \(error)")
                retry("\(error)")
            }
        }
    }

    private func setUpMedia(micOk: Bool, camOk: Bool) {
        MeetRtc.initialize()
        MeetRtc.useSpeaker(call != CALL_VOICE)
        // The platform's audio device, as the plain factory makes it, with WebRTC's own audio
        // processing; its two custom hooks give a recording the meeting's sound (MeetRecord.swift).
        let apm = RTCDefaultAudioProcessingModule(config: nil, capturePostProcessingDelegate: micTap,
                                                  renderPreProcessingDelegate: playTap)
        let f = RTCPeerConnectionFactory(audioDeviceModuleType: .platformDefault, bypassVoiceProcessing: false,
                                         encoderFactory: RTCDefaultVideoEncoderFactory(),
                                         decoderFactory: RTCDefaultVideoDecoderFactory(),
                                         audioProcessingModule: apm)
        factory = f
        let kp = RTCFrameCryptorKeyProvider(
            ratchetSalt: FRAME_SALT, ratchetWindowSize: 0, sharedKeyMode: true, uncryptedMagicBytes: FRAME_MAGIC,
            failureTolerance: -1, keyRingSize: 16,
            discardFrameWhenCryptorNotReady: true, // never send a frame unencrypted, even before the cryptor is ready
            keyDerivationAlgorithm: .HKDF
        )
        kp.setSharedKey(unhex(key) ?? Data(), with: 0)
        keyProvider = kp

        if micOk {
            let src = f.audioSource(with: RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil))
            audioTrack = f.audioTrack(with: src, trackId: "mic")
        } else {
            micOn = false
        }
        micTap.setOpen(micOn)
        // The Simulator's test picture needs no camera permission (it has no camera to permit).
        // a voice call: the camera is made ready but stays off (and dark) until Camera is tapped
        if camOk || MeetRtc.onSimulator { startCamera(f, on: call != CALL_VOICE) }
        if videoTrack == nil || call == CALL_VOICE { camOn = false }
        if isHost {
            // a screencast source: kept sharp (fewer pictures a second rather than a blurred page)
            let src = f.videoSource(forScreenCast: true)
            shareSource = src
            shareTrack = f.videoTrack(with: src, trackId: "share")
        }
        let (m, c) = (micOn, camOn)
        ui { self.mic = m; self.cam = c }

        let s = RTCAudioSession.sharedInstance()
        s.lockForConfiguration()
        do {
            if call == CALL_VOICE {
                try s.setCategory(.playAndRecord, mode: .voiceChat, options: [.allowBluetooth])
            } else {
                try s.setCategory(.playAndRecord, mode: .videoChat, options: [.defaultToSpeaker, .allowBluetooth])
            }
        } catch {
            print("Meet: audio session: \(error)")
        }
        s.unlockForConfiguration()
    }

    /// The camera format nearest 960 x 540 that does 24 frames a second.
    private func pickFormat(_ dev: AVCaptureDevice) -> AVCaptureDeviceFormat? {
        let all = RTCCameraVideoCapturer.supportedFormats(for: dev)
        var best: AVCaptureDeviceFormat?
        var bestGap = Int32.max
        for fmt in all {
            let d = CMVideoFormatDescriptionGetDimensions(fmt.formatDescription)
            let fps = fmt.videoSupportedFrameRateRanges.map { $0.maxFrameRate }.max() ?? 0
            if fps < Double(CAPTURE_FPS) { continue }
            let gap = abs(d.width - CAPTURE_W) + abs(d.height - CAPTURE_H)
            if gap < bestGap {
                best = fmt
                bestGap = gap
            }
        }
        return best ?? all.first
    }

    /// `on` false: ready, but not capturing (a voice call), until `setCam`.
    private func startCamera(_ f: RTCPeerConnectionFactory, on: Bool = true) {
        if MeetRtc.onSimulator {
            startTestPicture(f, on: on)
            return
        }
        let devices = RTCCameraVideoCapturer.captureDevices()
        guard let dev = devices.first(where: { $0.position == .front }) ?? devices.first,
              let fmt = pickFormat(dev) else { return }
        let src = f.videoSource()
        src.adaptOutputFormat(toWidth: CAPTURE_W, height: CAPTURE_H, fps: Int32(CAPTURE_FPS))
        let cap = RTCCameraVideoCapturer(delegate: src)
        if on { cap.startCapture(with: dev, format: fmt, fps: CAPTURE_FPS) }
        capturer = cap
        cameraDevice = dev
        videoSource = src
        let t = f.videoTrack(with: src, trackId: "camera")
        t.isEnabled = on
        videoTrack = t
        let front = dev.position == .front
        ui { self.localVideo = t; self.frontCamera = front }
    }

    /// On the Simulator: a picture of its own in place of the camera, so testers can tell the videos apart.
    private func startTestPicture(_ f: RTCPeerConnectionFactory, on: Bool = true) {
        let src = f.videoSource()
        let tp = MeetTestPicture(source: src, denvionName: LiveMe.current.name)
        if on { tp.start() }
        testPicture = tp
        videoSource = src
        let t = f.videoTrack(with: src, trackId: "camera")
        t.isEnabled = on
        videoTrack = t
        // Not mirrored in my own corner: the words read the right way round.
        ui { self.localVideo = t; self.frontCamera = false }
        print("Meet: Simulator: sending a test picture in place of the camera")
    }

    // ── joining the node ──

    private func connect() throws {
        if isOver { return }
        guard let f = factory else { return }
        let g = lock.withLock { () -> Int in
            gen += 1
            return gen
        }
        dropConnection()
        let cfg = RTCConfiguration()
        cfg.iceServers = []
        cfg.sdpSemantics = .unifiedPlan
        cfg.bundlePolicy = .maxBundle
        cfg.rtcpMuxPolicy = .require
        cfg.continualGatheringPolicy = .gatherOnce
        let gathered = DispatchSemaphore(value: 0)
        let events = MeetPcEvents(self, g, gathered)
        guard let p = f.peerConnection(with: cfg, constraints: RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil),
                                       delegate: events) else { throw MeetError("no peer connection") }
        pc = p
        pcEvents = events
        let me = myId
        if let t = audioTrack {
            let ti = RTCRtpTransceiverInit()
            ti.direction = .sendOnly
            ti.streamIds = [me]
            if let tr = p.addTransceiver(with: t, init: ti) { encrypt(tr.sender) }
        }
        if let t = videoTrack {
            let ti = RTCRtpTransceiverInit()
            ti.direction = .sendOnly
            ti.streamIds = [me]
            if let tr = p.addTransceiver(with: t, init: ti) {
                limitVideo(tr.sender)
                encrypt(tr.sender)
            }
        }
        // after the camera: a node that doesn't pass track names on still sees it second
        if let t = shareTrack {
            let ti = RTCRtpTransceiverInit()
            ti.direction = .sendOnly
            ti.streamIds = [me]
            if let tr = p.addTransceiver(with: t, init: ti) {
                limitShare(tr.sender)
                encrypt(tr.sender)
            }
        }
        let dcc = RTCDataChannelConfiguration()
        dcc.isOrdered = true
        guard let ch = p.dataChannel(forLabel: "meet", configuration: dcc) else { throw MeetError("no data channel") }
        let chEvents = MeetChannelEvents(self, g)
        ch.delegate = chEvents
        dc = ch
        dcEvents = chEvents

        let offer = try makeSdp(p, offer: true)
        try applySdp(p, local: true, offer)
        // The node answers with its one public address; my candidates only help, so wait a moment for them.
        _ = gathered.wait(timeout: .now() + .milliseconds(700))
        let sdp = p.localDescription?.sdp ?? offer.sdp

        let id = LiveMe.current
        guard let passJson = mtParse(SealCore.meetPass(id.identitySeed, room, nonce, id.name)),
              (passJson["ok"] as? Bool) == true, let pass = passJson["pass"] else {
            throw MeetError("no pass")
        }
        guard let body = mtString(["pass": pass, "offer": ["type": "offer", "sdp": sdp]] as [String: Any]) else {
            throw MeetError("no request")
        }
        var answer: String?
        var refused: String?
        for node in MeetNodes.urls {
            let (code, resp) = meetPost("\(node)/meet/join", body)
            if code == 200, (resp?["ok"] as? Bool) == true {
                answer = (resp?["answer"] as? [String: Any])?["sdp"] as? String
                if let ident = resp?["identity"] as? String, ident.count == 64 { lock.withLock { meId = ident } }
                break
            }
            // Refused for a reason that another try won't change: ended, removed, full, bad pass.
            if (400...499).contains(code) {
                let e = (resp?["error"] as? String ?? "").trimmingCharacters(in: .whitespaces)
                refused = e.isEmpty ? "the meeting refused to let you in (\(code))" : e
            }
            print("Meet: join at \(node): \(code) \(resp?["error"] as? String ?? "")")
        }
        if g != generation || isOver { return }
        guard let answer else {
            if let refused { end(refused.prefix(1).uppercased() + refused.dropFirst()) } else { retry("no meeting node answered") }
            return
        }
        try applySdp(p, local: false, RTCSessionDescription(type: .answer, sdp: answer))
        print("Meet: joined \(room.prefix(10))\(isHost ? " (host)" : "")")
    }

    /// Keep the video modest: up to 11 people each get every other person's picture.
    private func limitVideo(_ sender: RTCRtpSender) {
        let params = sender.parameters
        for e in params.encodings {
            e.maxBitrateBps = NSNumber(value: VIDEO_MAX_BPS)
            e.maxFramerate = NSNumber(value: CAPTURE_FPS)
        }
        sender.parameters = params
    }

    /// What I present: sharp before smooth, and more of it than a camera (one at a time).
    private func limitShare(_ sender: RTCRtpSender) {
        let params = sender.parameters
        params.degradationPreference = NSNumber(value: RTCDegradationPreference.maintainResolution.rawValue)
        for e in params.encodings {
            e.maxBitrateBps = NSNumber(value: SHARE_MAX_BPS)
            e.maxFramerate = NSNumber(value: SHARE_VIDEO_FPS)
        }
        sender.parameters = params
    }

    private func encrypt(_ sender: RTCRtpSender) {
        guard let f = factory, let kp = keyProvider,
              let c = RTCFrameCryptor(factory: f, rtpSender: sender, participantId: myId, algorithm: .aesGcm, keyProvider: kp)
        else {
            print("Meet: no frame encryption for my \(sender.track?.kind ?? "track")")
            return
        }
        c.keyIndex = 0
        c.enabled = true
        c.delegate = cryptorEvents
        lock.withLock {
            cryptors[sender.senderId]?.enabled = false
            cryptors[sender.senderId] = c
        }
    }

    private func decrypt(_ receiver: RTCRtpReceiver, _ who: String) {
        guard let f = factory, let kp = keyProvider,
              let c = RTCFrameCryptor(factory: f, rtpReceiver: receiver, participantId: who, algorithm: .aesGcm, keyProvider: kp)
        else { return }
        c.keyIndex = 0
        c.enabled = true
        c.delegate = cryptorEvents
        lock.withLock {
            cryptors[receiver.receiverId]?.enabled = false
            cryptors[receiver.receiverId] = c
        }
    }

    private func makeSdp(_ p: RTCPeerConnection, offer: Bool) throws -> RTCSessionDescription {
        let done = DispatchSemaphore(value: 0)
        let out = MeetBox<(RTCSessionDescription?, String?)>((nil, nil))
        let handler: (RTCSessionDescription?, Error?) -> Void = { d, e in
            out.v = (d, e?.localizedDescription)
            done.signal()
        }
        let c = RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)
        if offer { p.offer(for: c, completionHandler: handler) } else { p.answer(for: c, completionHandler: handler) }
        if done.wait(timeout: .now() + 15) == .timedOut { throw MeetError("timed out making the \(offer ? "offer" : "answer")") }
        guard let d = out.v.0 else { throw MeetError(out.v.1 ?? "no session description") }
        return d
    }

    private func applySdp(_ p: RTCPeerConnection, local: Bool, _ d: RTCSessionDescription) throws {
        let done = DispatchSemaphore(value: 0)
        let err = MeetBox<String?>(nil)
        let handler: (Error?) -> Void = { e in
            err.v = e?.localizedDescription
            done.signal()
        }
        if local { p.setLocalDescription(d, completionHandler: handler) } else { p.setRemoteDescription(d, completionHandler: handler) }
        if done.wait(timeout: .now() + 15) == .timedOut { throw MeetError("timed out setting the session") }
        if let e = err.v { throw MeetError(e) }
    }

    /// Lost the node (or never reached it): try again, a little later each time.
    private func retry(_ why: String) {
        if isOver { return }
        attempts += 1
        if attempts > MAX_ATTEMPTS {
            end("Lost the connection to the meeting")
            return
        }
        print("Meet: reconnecting (\(why)), try \(attempts)")
        ui { if case .ended = self.status {} else { self.status = .reconnecting } }
        let g = generation
        later(min(1000 * attempts, 8000)) { [self] in
            guard g == generation else { return }
            do { try connect() } catch { retry("\(error)") }
        }
    }

    // ── what WebRTC tells me (on its own threads) ──

    fileprivate func onConnection(_ g: Int, _ state: RTCPeerConnectionState) {
        onWorker { [self] in
            guard g == generation, !isOver else { return }
            switch state {
            case .connected:
                attempts = 0
                ui { if case .ended = self.status {} else { self.status = .inMeeting } }
            case .disconnected:
                // A blip (a lift, Wi-Fi to mobile) often comes back by itself: give it a few seconds.
                ui { if case .ended = self.status {} else { self.status = .reconnecting } }
                later(4000) { [self] in
                    if g == generation, !isOver, pc?.connectionState != .connected { retry("disconnected") }
                }
            case .failed:
                retry("connection failed")
            default:
                break
            }
        }
    }

    fileprivate func onAddTrack(_ g: Int, _ p: RTCPeerConnection, _ receiver: RTCRtpReceiver, _ streams: [RTCMediaStream]) {
        guard g == generation, !isOver else { return }
        // The node names each track's stream after its owner's identity.
        guard let who = streams.first?.streamId, !who.isEmpty else { return }
        decrypt(receiver, who)
        if let track = receiver.track as? RTCVideoTrack {
            let tid = track.trackId
            // ...and the track itself "<their name for it>-<their id>" ("camera-…", "share-…"), by mid in its offer
            let mid = p.transceivers.first { $0.receiver.receiverId == receiver.receiverId }?.mid ?? ""
            let share = lock.withLock { () -> Bool in
                let name = trackNames[mid] ?? ""
                let s: Bool
                if name.hasPrefix("share-") {
                    s = true
                } else if name.hasPrefix("camera-") {
                    s = false
                } else {
                    // a node that doesn't name them: a second picture from one person is what they present
                    s = receivers.values.contains { $0.who == who && !$0.share }
                }
                receivers[receiver.receiverId] = (who, tid, s)
                return s
            }
            ui { if share { self.shares[who] = track } else { self.videos[who] = track } }
        }
    }

    fileprivate func onRemoveTrack(_ g: Int, _ receiver: RTCRtpReceiver) {
        guard g == generation, !isOver else { return }
        let gone = lock.withLock { () -> (who: String, track: String, share: Bool)? in
            cryptors.removeValue(forKey: receiver.receiverId)?.enabled = false
            return receivers.removeValue(forKey: receiver.receiverId)
        }
        guard let gone else { return }
        ui {
            if gone.share {
                if self.shares[gone.who]?.trackId == gone.track { self.shares[gone.who] = nil }
            } else if self.videos[gone.who]?.trackId == gone.track {
                self.videos[gone.who] = nil
            }
        }
    }

    fileprivate func onChannelOpen(_ g: Int) {
        onWorker { [self] in
            guard g == generation else { return }
            sendState()
            if lock.withLock({ recActive }) { sayRecording(true) } // back after a reconnect: still recording
        }
    }

    fileprivate func onChannelMessage(_ g: Int, _ data: Data) {
        guard let text = String(data: data, encoding: .utf8) else { return }
        onWorker { [self] in if g == generation { handle(text) } }
    }

    // ── the data channel ──

    @discardableResult
    private func send(_ v: [String: Any]) -> Bool {
        guard let ch = dc, ch.readyState == .open, let s = mtString(v) else { return false }
        return ch.sendData(RTCDataBuffer(data: Data(s.utf8), isBinary: false))
    }

    private func sendState() {
        send(["t": "state", "mic": micOn, "cam": camOn, "hand": handUp, "share": presentingNow?.kind.rawValue ?? ""])
    }

    /// The node offers a change (someone's camera or microphone came or went); I answer it.
    /// Each step runs when WebRTC finishes the one before, with no time limit: a slow phone
    /// can take many seconds to set up a new decoder, and giving up then would only drop the
    /// call and start it all again. Only a real refusal from WebRTC restarts the connection.
    private func answerOffer(_ p: RTCPeerConnection, _ g: Int, _ sdp: String) {
        if sdp.isEmpty { return }
        let t0 = DispatchTime.now()
        func current() -> Bool { g == generation && pc === p && !isOver }
        func ms() -> Int { Int((DispatchTime.now().uptimeNanoseconds - t0.uptimeNanoseconds) / 1_000_000) }
        func failed(_ why: String?) {
            onWorker { [self] in
                guard current() else { return }
                print("Meet: renegotiation failed: \(why ?? "unknown")")
                retry("renegotiation failed")
            }
        }
        print("Meet: node offer: \(sdpSummary(sdp))")
        let names = msidNames(sdp)
        lock.withLock { trackNames.merge(names) { _, new in new } }
        p.setRemoteDescription(RTCSessionDescription(type: .offer, sdp: sdp)) { [self] e in
            if let e { failed(e.localizedDescription); return }
            onWorker { [self] in
                guard current() else { return }
                let c = RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)
                p.answer(for: c) { [self] answer, e in
                    guard let answer else { failed(e?.localizedDescription ?? "no answer"); return }
                    onWorker { [self] in
                        guard current() else { return }
                        p.setLocalDescription(answer) { [self] e in
                            if let e { failed(e.localizedDescription); return }
                            onWorker { [self] in
                                guard current() else { return }
                                let sent = send(["type": "answer", "sdp": answer.sdp])
                                print("Meet: answer \(sent ? "sent" : "NOT SENT (channel closed)") after \(ms()) ms: \(sdpSummary(answer.sdp))")
                            }
                        }
                    }
                }
            }
        }
    }

    /// "audio 111 recvonly | video 96,97 recvonly": enough to see a refused or one-way media line in the log.
    private func sdpSummary(_ sdp: String) -> String {
        sdp.components(separatedBy: "\nm=").dropFirst().map { sec -> String in
            let lines = sec.components(separatedBy: "\n").map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            let head = (lines.first ?? "").split(separator: " ").map(String.init)
            let dir = lines.first { ["a=sendrecv", "a=sendonly", "a=recvonly", "a=inactive"].contains($0) }
                .map { String($0.dropFirst(2)) } ?? "?"
            let kind = head.first ?? "?"
            let port = head.count > 1 ? head[1] : "?"
            return "\(kind) port \(port) \(head.dropFirst(3).joined(separator: ",")) \(dir)"
        }.joined(separator: " | ")
    }

    /// mid -> track name, from each media section's "a=msid:<stream> <track>".
    private func msidNames(_ sdp: String) -> [String: String] {
        var out: [String: String] = [:]
        for sec in sdp.components(separatedBy: "\nm=").dropFirst() {
            var mid: String?
            var name: String?
            for raw in sec.components(separatedBy: "\n") {
                let l = raw.trimmingCharacters(in: .whitespacesAndNewlines)
                if l.hasPrefix("a=mid:") {
                    mid = String(l.dropFirst(6))
                } else if l.hasPrefix("a=msid:") {
                    let parts = l.dropFirst(7).split(separator: " ")
                    if parts.count > 1 { name = String(parts[1]) }
                }
            }
            if let mid, let name { out[mid] = name }
        }
        return out
    }

    /// A contact's name as I saved it; otherwise the name in their pass.
    private func nameOf(_ id: String, _ given: String = "") -> String {
        if id == myId { return "You" }
        if let f = LiveMe.current.friends.first(where: { $0.identityPub == id }) { return f.name }
        return given.isEmpty ? String(id.prefix(8)) : given
    }

    /// One message from the node on the data channel (on `q`).
    private func handle(_ text: String) {
        guard let v = mtParse(text) else { return }
        if (v["type"] as? String) == "offer" {
            // Someone's camera or microphone came or went: the node offers the change, I answer.
            guard let p = pc, let sdp = v["sdp"] as? String else { return }
            answerOffer(p, generation, sdp)
            return
        }
        let from = v["from"] as? String ?? ""
        let by = (v["by"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? "The host"
        switch v["t"] as? String ?? "" {
        case "roster":
            if let me = v["me"] as? String, me.count == 64 { lock.withLock { meId = me } }
            guard let arr = v["people"] as? [[String: Any]] else { return }
            let me = myId
            let friends = LiveMe.current.friends
            let list = arr.compactMap { o -> MeetPerson? in
                guard let id = o["id"] as? String, !id.isEmpty else { return nil }
                let given = o["name"] as? String ?? ""
                return MeetPerson(id: id,
                                  name: friends.first { $0.identityPub == id }?.name ?? (given.isEmpty ? String(id.prefix(8)) : given),
                                  host: (o["host"] as? Bool) == true, mic: (o["mic"] as? Bool) ?? true,
                                  cam: (o["cam"] as? Bool) ?? true, hand: (o["hand"] as? Bool) == true, me: id == me,
                                  share: MeetShareKind(rawValue: o["share"] as? String ?? "") != nil ? (o["share"] as? String ?? "") : "")
            }
            lock.withLock {
                hostIdent = list.first(where: { $0.host })?.id ?? ""
                if let h = list.first(where: { $0.host }) { lastHost = h.id }
                let h = list.first(where: { $0.host && !$0.me })
                if let h { deckHost = h.id }
                deckShare = h?.share ?? ""
            }
            ui {
                self.people = list
                if case .ended = self.status {} else { self.status = .inMeeting }
            }
            if isCall { callRoster(list) }
            // someone new while I record: they're told too
            let ids = Set(list.map(\.id))
            if lock.withLock({ recActive }) && !ids.subtracting(rosterIds).isEmpty { sayRecording(true) }
            rosterIds = ids
            // whoever was recording has gone
            if let r = recorderId, !ids.contains(r) {
                recorderId = nil
                ui { self.recordedBy = nil }
            }
        case "speaker":
            let id = v["id"] as? String ?? ""
            ui { self.speaker = id.count == 64 ? id : nil }
        case "react":
            let e = v["e"] as? String ?? ""
            if !from.isEmpty, !e.isEmpty, e.count <= 32 {
                ui { self.reactions[from] = MeetReaction(emoji: e, at: Date()) }
            }
        case "chat":
            guard !from.isEmpty, let o = openDict(v["c"] as? String ?? "") else { return }
            // A call's other end hung up (["bye": 1] under the meeting key; old apps drop it).
            if o["bye"] != nil {
                if isCall && from != myId { end("Call ended") }
                return
            }
            // The host recording the meeting (MeetRecord.swift): ["rec": 1] / ["rec": 0], under the
            // meeting key like the mute below; it counts only from the host. Older apps drop it.
            if let rec = o["rec"] as? Int {
                let host = lock.withLock { hostIdent }
                if !host.isEmpty && from == host && from != myId {
                    let on = rec == 1
                    let who = nameOf(from)
                    recorderId = on ? from : nil
                    ui {
                        let was = self.recordedBy
                        self.recordedBy = on ? who : nil
                        if on && was == nil { self.notice = "\(who) is recording this meeting" }
                        if !on && was != nil { self.notice = "\(who) stopped recording" }
                    }
                }
                return
            }
            // The host muting one person. The node has no such command, so it travels as a chat
            // message under the meeting key; it counts only from the host, by the node's own word for
            // who sent it ("from", from their verified pass). Older apps see an empty message and drop it.
            if let target = o["mute"] as? String, !target.isEmpty {
                let host = lock.withLock { hostIdent }
                if !host.isEmpty && from == host && target == myId {
                    setMic(false)
                    let who = nameOf(from)
                    ui { self.notice = "\(who) muted you" }
                }
                return
            }
            // A photo, video or file: its pieces come from the relays (MeetFiles.swift).
            if let fd = o["f"] as? [String: Any] {
                guard let f = MeetFile.from(fd) else { return }
                let cap = String((o["cap"] as? String ?? "").prefix(MEET_CHAT_MAX)).trimmingCharacters(in: .whitespacesAndNewlines)
                let n = nextChatN()
                let m = MeetChat(n: n, from: from, name: nameOf(from), text: cap.isEmpty ? f.label() : cap, mine: false, at: Date(),
                                 file: f, progress: 0)
                ui {
                    self.chat = Array((self.chat + [m]).suffix(200))
                    self.unread += 1
                }
                fetchFile(n, from, f, caption: cap, by: m.name)
                return
            }
            let words = String((o["x"] as? String ?? "").prefix(MEET_CHAT_MAX))
            guard !words.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return }
            let m = MeetChat(n: nextChatN(), from: from, name: nameOf(from), text: words, mine: false, at: Date())
            ui {
                self.chat = Array((self.chat + [m]).suffix(200))
                self.unread += 1
            }
        case "please_mute":
            setMic(false)
            ui { self.notice = "\(by) muted everyone" }
        case "removed":
            end("\(by) removed you from the meeting")
        case "ended":
            end(isCall ? "Call ended" : "\(by) ended the meeting")
        default:
            break
        }
    }

    // ── chat (encrypted with the meeting key; the node relays it unopened) ──

    private lazy var chatKey: SymmetricKey = {
        var d = SHA256()
        d.update(data: Data("DSCP-2/meet-chat".utf8))
        d.update(data: unhex(key) ?? Data())
        return SymmetricKey(data: Data(d.finalize()))
    }()

    private func seal(_ text: String) -> String? { sealDict(["x": text]) }

    /// A chat message (["x": text]) or a host's control (["mute": id]), under the meeting key.
    private func sealDict(_ o: [String: Any]) -> String? {
        guard let plain = mtString(o), let roomBytes = unhex(room),
              let box = try? AES.GCM.seal(Data(plain.utf8), using: chatKey, nonce: AES.GCM.Nonce(), authenticating: roomBytes),
              let joined = box.combined // nonce (12) || ciphertext || tag (16): the Android layout
        else { return nil }
        return joined.base64EncodedString()
    }

    private func openDict(_ sealed: String) -> [String: Any]? {
        guard let b = Data(base64Encoded: sealed), b.count > 28, let roomBytes = unhex(room),
              let box = try? AES.GCM.SealedBox(combined: b),
              let plain = try? AES.GCM.open(box, using: chatKey, authenticating: roomBytes),
              let s = String(data: plain, encoding: .utf8)
        else { return nil }
        return mtParse(s)
    }

    // ── what I can do ──

    func setMic(_ on: Bool) {
        onWorker { [self] in
            guard let t = audioTrack else {
                micOn = false
                ui { self.mic = false }
                return
            }
            t.isEnabled = on
            micOn = on
            micTap.setOpen(on)
            ui { self.mic = on }
            sendState()
        }
    }

    func setCam(_ on: Bool) {
        onWorker { [self] in
            guard let t = videoTrack, on != camOn else { return }
            // a voice call turned to video: off the earpiece, as the phone is now held away
            if on && isCall { speakerNow(true) }
            if let tp = testPicture {
                if on { tp.start() } else { tp.stop() }
                t.isEnabled = on
                camOn = on
                ui { self.cam = on }
                sendState()
                return
            }
            guard let cap = capturer, let dev = cameraDevice else { return }
            if on {
                if let fmt = pickFormat(dev) { cap.startCapture(with: dev, format: fmt, fps: CAPTURE_FPS) }
                t.isEnabled = true
            } else {
                t.isEnabled = false
                cap.stopCapture() // the camera light goes off too
            }
            camOn = on
            ui { self.cam = on }
            sendState()
        }
    }

    /// The loudspeaker on or off (the earpiece).
    func setSpeaker(_ on: Bool) {
        onWorker { [self] in speakerNow(on) }
    }

    private func speakerNow(_ on: Bool) {
        let s = RTCAudioSession.sharedInstance()
        s.lockForConfiguration()
        do {
            try s.overrideOutputAudioPort(on ? .speaker : .none)
        } catch {
            print("Meet: speaker: \(error)")
        }
        s.unlockForConfiguration()
        ui { self.speakerOn = on }
    }

    /// A call: hang up, for both ends. The other phone hears "bye" (and, if I rang, the node ends
    /// the room and their ring stops). `reason` is what my screen says for a moment after.
    func hangUp(_ reason: String? = "Call ended") {
        onWorker { [self] in
            if isOver { return }
            if let c = sealDict(["bye": 1]) { send(["t": "chat", "c": c]) }
            if isHost {
                send(["t": "end"])
                let all = lock.withLock { invited }
                let (r, m) = (room, meta(ended: true))
                Task.detached { await sendMeetInvites(all, room: r, key: "", meta: m) }
            }
            later(300) { [self] in end(reason) }
        }
    }

    /// A call I made: they declined, or they're on another call (their phone said so).
    func declined(_ re: String) {
        guard isCall, isHost, connectedSince == nil else { return }
        callOutcome = re == "busy" ? "busy" : "declined"
        hangUp(re == "busy" ? "On another call" : "Declined")
    }

    /// The host's signed end notice came by the relays (MeetInvites): over, if `from` hosts it.
    func endedByHost(_ from: String) {
        onWorker { [self] in
            let host = lock.withLock { lastHost }
            guard !isOver, !from.isEmpty, from == host else { return }
            end(isCall ? "Call ended" : "\(nameOf(from)) ended the meeting")
        }
    }

    /// A call: the other person came in, or went (hung up without a word, or lost for good). On `q`.
    private func callRoster(_ list: [MeetPerson]) {
        if list.contains(where: { !$0.me }) {
            aloneSince = nil
            let first = lock.withLock { () -> Bool in
                if connectedQ != nil { return false }
                connectedQ = Date()
                return true
            }
            if first {
                let at = connectedSince
                ui {
                    self.connectedAt = at
                    self.ringingThere = false
                }
                Task { @MainActor in Calls.shared.connected(self) }
            }
        } else if connectedSince != nil && aloneSince == nil {
            let since = Date()
            aloneSince = since
            later(2500) { [self] in
                if aloneSince == since && !isOver { hangUp("Call ended") }
            }
        }
    }

    func flipCamera() {
        onWorker { [self] in
            guard let cap = capturer, camOn, let now = cameraDevice else { return }
            let want: AVCaptureDevice.Position = now.position == .front ? .back : .front
            guard let dev = RTCCameraVideoCapturer.captureDevices().first(where: { $0.position == want }),
                  let fmt = pickFormat(dev) else { return }
            cap.startCapture(with: dev, format: fmt, fps: CAPTURE_FPS)
            cameraDevice = dev
            ui { self.frontCamera = want == .front }
        }
    }

    func setHand(_ up: Bool) {
        onWorker { [self] in
            handUp = up
            ui { self.hand = up }
            sendState()
        }
    }

    func react(_ emoji: String) {
        onWorker { [self] in
            let me = myId
            ui { self.reactions[me] = MeetReaction(emoji: emoji, at: Date()) }
            send(["t": "react", "e": emoji])
        }
    }

    /// Say something in the meeting chat. Nil when it went, else why not.
    func say(_ text: String) -> String? {
        let t = String(text.trimmingCharacters(in: .whitespacesAndNewlines).prefix(MEET_CHAT_MAX))
        if t.isEmpty { return nil }
        if status == .connecting { return "Not connected yet" }
        onWorker { [self] in
            if let c = seal(t), send(["t": "chat", "c": c]) {
                let m = MeetChat(n: nextChatN(), from: myId, name: "You", text: t, mine: true, at: Date())
                ui { self.chat = Array((self.chat + [m]).suffix(200)) }
            } else {
                ui { self.notice = "Your message didn't go: not connected" }
            }
        }
        return nil
    }

    func chatSeen() { unread = 0 }

    // ── photos, videos and files in the chat (MeetFiles.swift) ──

    /// The key the meeting's files are sealed under (made from the meeting key).
    private var fileKeyHex: String { meetFileKey(key) }

    /// The group's folder this meeting's files and recordings go in (RoomFiles.swift), or "".
    private var roomKey: String { RoomFiles.keyOf(group) }

    /// A file sent or received in this meeting, into the group's folder (any thread).
    private func keepForRoom(_ id: String, _ url: URL, _ f: MeetFile, caption: String, by: String) {
        let roomKey = self.roomKey
        guard !roomKey.isEmpty else { return }
        let media = f.isImage || f.isVideo
        RoomFiles.add(roomKey, ChatFile(
            id: "meet-\(room)-\(id)", url: url, mime: f.mime, name: media && !caption.isEmpty ? caption : f.name,
            size: f.size, ts: Date().timeIntervalSince1970, by: by, asFile: !media
        ), keepCopy: true)
    }

    private func updateChat(_ n: Int, _ change: @escaping (inout MeetChat) -> Void) {
        ui {
            if let i = self.chat.firstIndex(where: { $0.n == n }) { change(&self.chat[i]) }
        }
    }

    /// Send a photo, video or file to everyone, with `caption` if one was typed. It shows in the chat
    /// at once and fills in as it goes.
    func sendFile(_ src: URL, mime: String, name: String, caption: String, fullSize: Bool) {
        let room = self.room
        let seed = LiveMe.current.identitySeed
        let fileKey = fileKeyHex
        Task.detached { [self] in
            let (prepared, why) = prepareMeetFile(src, mime: mime, name: name, room: room, fullSize: fullSize)
            guard let out = prepared else {
                ui { self.notice = why ?? "Couldn't send that" }
                return
            }
            let cap = String(caption.trimmingCharacters(in: .whitespacesAndNewlines).prefix(MEET_CHAT_MAX))
            let local = out.meta([])
            let n = nextChatN()
            let me = myId
            let line = MeetChat(n: n, from: me, name: "You", text: cap.isEmpty ? local.label() : cap, mine: true, at: Date(),
                                file: local, path: out.file.path, progress: 0)
            ui { self.chat = Array((self.chat + [line]).suffix(200)) }
            let pieces = await sealAndUploadMeetFile(out.file, room: room, identitySeed: seed, fileKey: fileKey) { p in
                self.updateChat(n) { $0.progress = p * 0.97 }
            }
            guard let pieces else {
                updateChat(n) { $0.failed = true }
                ui { self.notice = "\(local.label()) didn't go: couldn't reach the server" }
                return
            }
            let meta = out.meta(pieces)
            onWorker { [self] in
                // "x" is for older apps, which show only text
                let x = [meta.label(), String(cap.prefix(200))].filter { !$0.isEmpty }.joined(separator: " · ")
                var c = sealDict(["x": x, "cap": cap, "f": meta.dict()])
                if (c?.count ?? 0) > MEET_CHAT_WIRE_MAX {
                    var small = meta
                    small.thumb = "" // the node's limit: drop the little picture
                    c = sealDict(["x": x, "cap": cap, "f": small.dict()])
                }
                var ok = false
                if let c, c.count <= MEET_CHAT_WIRE_MAX { ok = send(["t": "chat", "c": c]) }
                updateChat(n) {
                    $0.file = meta
                    $0.progress = 1
                    $0.failed = !ok
                }
                if !ok { ui { self.notice = "\(meta.label()) didn't go: not connected" } }
                else { keepForRoom("out-\(n)", out.file, meta, caption: cap, by: "You") }
            }
        }
    }

    /// Fetch and open someone's file, showing how far it is.
    private func fetchFile(_ n: Int, _ from: String, _ f: MeetFile, caption: String, by: String) {
        let room = self.room
        let fileKey = fileKeyHex
        Task.detached { [self] in
            let out = meetFileDir(room).appendingPathComponent("in-\(n)-\(f.name)")
            let ok = await fetchMeetFile(f, room: room, from: from, fileKey: fileKey, out: out) { p in
                self.updateChat(n) { $0.progress = p * 0.99 }
            }
            updateChat(n) {
                if ok {
                    $0.path = out.path
                    $0.progress = 1
                } else {
                    $0.failed = true
                }
            }
            if ok { keepForRoom("in-\(n)", out, f, caption: caption, by: by) }
            if !ok { print("Meet: a file didn't come (\(f.pieces.count) pieces)") }
        }
    }

    func clearNotice() { notice = nil }

    // ── presenting (the host): a photo, a video or a document, to everyone ──

    /// Present a photo (its bytes, from the photo picker).
    func presentPhoto(_ data: Data, name: String) {
        onWorker { [self] in
            guard isHost, !isOver, let src = shareSource else { return }
            guard let pic = meetPhotoPicture(data), let pb = meetPixelBuffer(pic.image, pic.w, pic.h) else {
                ui { self.notice = "That photo couldn't be opened" }
                return
            }
            stopShare()
            let st = MeetStillFrames(source: src)
            st.show(pb)
            st.start()
            stills = st
            deckOut?.start(kind: "image", name: name, mime: "image/jpeg", pages: 1) { out in
                (meetPictureJPEG(pic).map { (try? $0.write(to: out)) != nil }) ?? false
            }
            inkOn(st, pic, background: .black, page: 0) // kept: the host may draw on it
            setPresenting(MeetPresenting(kind: .photo, name: name))
        }
    }

    /// Present a document (a PDF file), from its first page.
    func presentDoc(_ url: URL, name: String) {
        onWorker { [self] in
            guard isHost, !isOver, let src = shareSource else { return }
            guard let d = MeetDoc(url: url), let pic = d.page(0), let first = meetPixelBuffer(pic.image, pic.w, pic.h, background: .white) else {
                ui { self.notice = "That document couldn't be opened" }
                return
            }
            stopShare()
            let st = MeetStillFrames(source: src)
            st.show(first)
            st.start()
            stills = st
            doc = d
            deckOut?.start(kind: "pdf", name: name, mime: "application/pdf", pages: d.pages) { out in
                (try? FileManager.default.copyItem(at: url, to: out)) != nil
            }
            inkOn(st, pic, background: .white, page: 0)
            setPresenting(MeetPresenting(kind: .doc, name: name, page: 0, pages: d.pages))
        }
    }

    /// A document: the next page (+1) or the one before (-1).
    func turnPage(_ by: Int) {
        onWorker { [self] in
            guard let d = doc, let st = stills, var now = presentingNow else { return }
            let to = max(0, min(d.pages - 1, now.page + by))
            guard to != now.page, let pic = d.page(to) else { return }
            inkOn(st, pic, background: .white, page: to) // with what was drawn on that page before
            now.page = to
            presentingNow = now
            ui { self.presenting = now }
        }
    }

    // ── drawing on what I present (the host's Draw, owner 12-06) ──
    //
    // The host draws on a photo or a document page with the whiteboard's tools (LiveBoard.swift). The
    // drawing goes onto the picture itself, so everyone gets it in the presented video, live, as it is
    // drawn: nothing new on the wire, the node or other phones (older apps see it too). Each page keeps
    // its own drawing while the document is up; stopping presenting drops them all. As on Android.

    /// On `q`: present this clean picture (page `page`), with what was drawn on it.
    private func inkOn(_ st: MeetStillFrames, _ pic: MeetPicture, background: UIColor, page: Int) {
        let p: MeetInkPage = lock.withLock {
            inkStills = st
            inkClean = pic
            inkBackground = background
            inkId = "\(inkSerial)-\(page)"
            return MeetInkPage(id: inkId, paper: pic.image, ratio: CGFloat(pic.w) / CGFloat(max(pic.h, 1)))
        }
        ui { self.inkPage = p }
        deckOut?.page(p.id, page)
        paintInk()
    }

    /// The host drew on page `id` (from the editor, on the main thread): everyone sees it a moment later.
    func drawInk(_ id: String, _ items: [BoardItem]) {
        let ok: Bool = lock.withLock {
            guard id == inkId, inkStills != nil else { return false }
            inkPages[id] = items
            return true
        }
        guard ok else { return }
        deckOut?.ink(id, items)
        paintInk()
    }

    /// What's drawn on page `id` so far (for the editor, when it opens).
    func inkItems(_ id: String) -> [BoardItem] { lock.withLock { inkPages[id] ?? [] } }

    /// Make the picture with the drawing on it and send it; the newest drawing only, one at a time.
    private func paintInk() {
        let go: Bool = lock.withLock {
            if inkQueued { return false }
            inkQueued = true
            return true
        }
        guard go else { return }
        inkQ.async { [weak self] in
            guard let self else { return }
            let (st, pic, bg, items) = self.lock.withLock { () -> (MeetStillFrames?, MeetPicture?, UIColor, [BoardItem]) in
                self.inkQueued = false
                return (self.inkStills, self.inkClean, self.inkBackground, self.inkPages[self.inkId] ?? [])
            }
            guard let st, let pic, let pb = meetPixelBuffer(pic.image, pic.w, pic.h, background: bg, ink: items) else { return }
            st.show(pb)
        }
    }

    /// On `q`: presenting stopped; the drawings go.
    private func inkOff() {
        lock.withLock {
            inkStills = nil
            inkClean = nil
            inkId = ""
            inkSerial += 1
            inkPages = [:]
        }
        ui { self.inkPage = nil }
        deckOut?.stop()
    }

    /// Present a video file (it plays here; its pictures go to everyone).
    func presentVideo(_ url: URL, name: String) {
        Task.detached { [self] in
            let rotation = await meetVideoRotation(url)
            onWorker { [self] in
                guard isHost, !isOver, let src = shareSource else { return }
                stopShare()
                let v = MeetVideoFile(source: src, url: url, rotation: rotation)
                v.start()
                shareVideo = v
                setPresenting(MeetPresenting(kind: .video, name: name))
            }
        }
    }

    /// A video: pause it or play on.
    func playVideo(_ on: Bool) {
        onWorker { [self] in
            guard let v = shareVideo, var now = presentingNow else { return }
            v.setPlaying(on)
            now.playing = on
            presentingNow = now
            ui { self.presenting = now }
        }
    }

    /// Stop presenting: the stage goes from everyone's screen.
    func stopPresenting() {
        onWorker { [self] in
            stopShare()
            setPresenting(nil)
        }
    }

    /// On `q`: stop whatever I present (the track stays, sending nothing).
    private func stopShare() {
        stills?.stop()
        stills = nil
        shareVideo?.stop()
        shareVideo = nil
        doc = nil
        inkOff()
    }

    /// On `q`.
    private func setPresenting(_ p: MeetPresenting?) {
        presentingNow = p
        let t = p != nil ? shareTrack : nil
        ui {
            self.presenting = p
            self.localShare = t
        }
        print("Meet: \(p.map { "presenting \($0.kind.rawValue)" } ?? "not presenting")")
        sendState()
    }

    /// Invite more people (anyone in the meeting may: they hold the key).
    func invite(_ friends: [LiveFriend]) {
        let fresh = lock.withLock { () -> [LiveFriend] in
            let f = friends.filter { x in !invited.contains { $0.identityPub == x.identityPub } }
            invited += f
            return f
        }
        guard !fresh.isEmpty else { return }
        let (r, k, m) = (room, key, meta())
        Task.detached { await sendMeetInvites(fresh, room: r, key: k, meta: m) }
        print("Meet: invited \(fresh.map { $0.name }.joined(separator: ", ")) to \(room.prefix(10))")
    }

    private func meta(ended: Bool = false) -> String {
        var m: [String: Any] = [
            "kind": "meet", "title": title, "name": String(LiveMe.current.name.prefix(48)),
            "started": Int64(startedAt.timeIntervalSince1970),
        ]
        if ended { m["ended"] = true }
        if isCall { m["call"] = call }
        // A group's meeting, as a hash of the group and this room (Live.swift liveGroupTag): the
        // invitees who are in the group see it on the group's tab; the group isn't named.
        if !group.isEmpty { m["g"] = liveGroupTag(group, room) }
        return mtString(m) ?? "{}"
    }

    /// Host: out of this meeting, and they can't come back into it.
    func remove(_ id: String) {
        onWorker { [self] in if isHost { send(["t": "remove", "id": id]) } }
    }

    /// Host: mute everyone else (they can unmute themselves again).
    func muteAll() {
        onWorker { [self] in
            guard isHost else { return }
            send(["t": "mute_all"])
            ui { self.notice = "Everyone else is muted" }
        }
    }

    /// Host: mute one person (a control under the meeting key, see "chat" in `handle`).
    func mute(_ id: String) {
        onWorker { [self] in
            guard isHost, id != myId, let c = sealDict(["mute": id]) else { return }
            send(["t": "chat", "c": c])
            let who = nameOf(id)
            ui { self.notice = "\(who) is muted" }
        }
    }

    // ── recording (the host; MeetRecord.swift). From the main thread. ──

    /// Host: record the meeting on this phone. Everyone in it is told while it records.
    func startRecording() {
        guard isHost, recorder == nil, !isOver else { return }
        // a group's meeting is named after the group ("board room 2026-12-16 22.18.22")
        let name = group.isEmpty ? title : (GroupStore.get(group)?.name ?? title)
        let r = MeetRecorder(out: MeetRecordings.newFile(title: name))
        if let why = r.begin(onTrouble: { [weak self, weak r] trouble in
            DispatchQueue.main.async {
                guard let self, let r, self.recorder === r else { return }
                self.stopRecordingNow(trouble)
            }
        }) {
            notice = why
            return
        }
        recorder = r
        recording = r.startedAt
        lock.withLock { recActive = true }
        micTap.feed(r)
        playTap.feed(r)
        r.show(recScene())
        recTimer = Timer.scheduledTimer(withTimeInterval: 0.3, repeats: true) { [weak self] _ in
            guard let self, let r = self.recorder else { return }
            r.show(self.recScene())
        }
        onWorker { [self] in sayRecording(true) }
        notice = "Recording. Everyone in the meeting can see that."
    }

    /// Host: stop recording; the finished file waits for Save / Share / Delete (MeetRecordings).
    func stopRecording() { stopRecordingNow(nil) }

    private func stopRecordingNow(_ why: String?) {
        guard let r = recorder else { return }
        recorder = nil
        recording = nil
        recTimer?.invalidate()
        recTimer = nil
        lock.withLock { recActive = false }
        micTap.feed(nil)
        playTap.feed(nil)
        onWorker { [self] in sayRecording(false) }
        let roomKey = self.roomKey
        r.stop { [weak self] file in
            // into the group's folder at once (still there after Save to Photos; gone if deleted)
            if let file, !roomKey.isEmpty {
                let size = ((try? FileManager.default.attributesOfItem(atPath: file.path))?[.size] as? NSNumber)?.int64Value ?? 0
                RoomFiles.add(roomKey, ChatFile(
                    id: "rec-\(file.lastPathComponent)", url: file, mime: "video/mp4",
                    name: file.deletingPathExtension().lastPathComponent, size: size,
                    ts: Date().timeIntervalSince1970, by: "You", asFile: false, rec: true
                ))
            }
            Task { @MainActor in MeetRecordings.shared.scan() }
            if file == nil { self?.notice = why ?? "The recording couldn't be saved" } else if let why { self?.notice = why }
        }
    }

    /// As the meeting's screen lays it out (MeetViews.swift MeetFullView): what is presented, then others, then me.
    private func recScene() -> RecScene {
        let all = people
        let me = all.first { $0.me } ?? MeetPerson(id: myId, name: LiveMe.current.name, host: isHost, mic: mic, cam: cam, hand: hand, me: true)
        let others = all.filter { !$0.me }
        let presenter: MeetPerson? = presenting != nil ? me : others.first(where: { !$0.share.isEmpty })
        let stageTrack: RTCVideoTrack? = presenting != nil ? localShare : presenter.flatMap { shares[$0.id] }
        let myName = LiveMe.current.name.isEmpty ? me.name : LiveMe.current.name
        func tile(_ p: MeetPerson) -> RecTile {
            p.me ? RecTile(key: p.id, name: myName, track: cam ? localVideo : nil, hand: hand)
                : RecTile(key: p.id, name: p.name, track: p.cam ? videos[p.id] : nil, hand: p.hand)
        }
        return RecScene(
            tiles: (others + [me]).map(tile),
            stage: presenter.map { RecTile(key: "stage", name: "\($0.me ? myName : $0.name) is presenting", track: stageTrack, hand: false) },
            pip: presenter == nil && others.count == 1
        )
    }

    /// Tell everyone the meeting is (no longer) being recorded: a control under the meeting key, as `mute` (on `q`).
    private func sayRecording(_ on: Bool) {
        guard let c = sealDict(["rec": on ? 1 : 0]) else { return }
        send(["t": "chat", "c": c])
    }

    /// Leave; the host can end the meeting for everyone instead.
    func leave(endForAll: Bool = false) {
        if endForAll && isHost {
            onWorker { [self] in
                send(["t": "end"])
                let all = lock.withLock { invited }
                let (r, m) = (room, meta(ended: true))
                Task.detached { await sendMeetInvites(all, room: r, key: "", meta: m) }
            }
        }
        // a moment for "end" to leave before the connection closes
        later(endForAll ? 400 : 0) { [self] in end(nil) }
    }

    /// Over for me (left, removed, ended, or lost). The screen shows why, then closes it.
    func end(_ reason: String?) {
        let first = lock.withLock { () -> Bool in
            if over { return false }
            over = true
            return true
        }
        guard first else { return }
        print("Meet: \(isCall ? "call" : "meeting") \(room.prefix(10)) over for me: \(reason ?? "left")")
        if isCall { Task { @MainActor in Calls.shared.ended(self) } }
        ui { self.status = .ended(reason) }
        // a recording ends with the meeting; the file then waits for Save / Share / Delete
        ui { self.stopRecordingNow(nil) }
        // The screen lets go of the video first; then everything is closed.
        later(500) { [self] in teardown() }
        if reason == nil { Task { @MainActor in MeetHost.shared.close(self) } }
    }

    private func dropConnection() {
        ui {
            self.videos = [:]
            self.shares = [:]
        }
        let old = lock.withLock { () -> [RTCFrameCryptor] in
            let all = Array(cryptors.values)
            cryptors.removeAll()
            receivers.removeAll()
            trackNames.removeAll()
            return all
        }
        for c in old { c.enabled = false }
        if let ch = dc {
            ch.delegate = nil
            ch.close()
        }
        dc = nil
        dcEvents = nil
        pc?.close()
        pc = nil
        pcEvents = nil
    }

    private func teardown() {
        lock.withLock { gen += 1 }
        dropConnection()
        capturer?.stopCapture()
        capturer = nil
        cameraDevice = nil
        testPicture?.stop()
        testPicture = nil
        stopShare()
        deckOut?.close()
        deckIn?.close()
        presentingNow = nil
        shareTrack = nil
        shareSource = nil
        ui {
            self.localVideo = nil
            self.presenting = nil
            self.localShare = nil
        }
        videoTrack = nil
        videoSource = nil
        audioTrack = nil
        keyProvider = nil
        factory = nil
    }
}

// ───────────────────────────── WebRTC callbacks ─────────────────────────────────────
//
// Separate small objects, each tied to one connection attempt (`gen`): a late callback from an
// older connection is ignored.

private final class MeetPcEvents: NSObject, RTCPeerConnectionDelegate {
    private weak var s: MeetSession?
    private let gen: Int
    private let gathered: DispatchSemaphore

    init(_ s: MeetSession, _ gen: Int, _ gathered: DispatchSemaphore) {
        self.s = s
        self.gen = gen
        self.gathered = gathered
    }

    func peerConnection(_ peerConnection: RTCPeerConnection, didChange stateChanged: RTCSignalingState) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didAdd stream: RTCMediaStream) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didRemove stream: RTCMediaStream) {}
    /// The node offers every change; this phone only answers.
    func peerConnectionShouldNegotiate(_ peerConnection: RTCPeerConnection) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCIceConnectionState) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCIceGatheringState) {
        if newState == .complete { gathered.signal() }
    }
    func peerConnection(_ peerConnection: RTCPeerConnection, didGenerate candidate: RTCIceCandidate) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didRemove candidates: [RTCIceCandidate]) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didOpen dataChannel: RTCDataChannel) {}

    func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCPeerConnectionState) {
        s?.onConnection(gen, newState)
    }

    func peerConnection(_ peerConnection: RTCPeerConnection, didAdd rtpReceiver: RTCRtpReceiver, streams mediaStreams: [RTCMediaStream]) {
        s?.onAddTrack(gen, peerConnection, rtpReceiver, mediaStreams)
    }

    func peerConnection(_ peerConnection: RTCPeerConnection, didRemove rtpReceiver: RTCRtpReceiver) {
        s?.onRemoveTrack(gen, rtpReceiver)
    }
}

private final class MeetChannelEvents: NSObject, RTCDataChannelDelegate {
    private weak var s: MeetSession?
    private let gen: Int

    init(_ s: MeetSession, _ gen: Int) {
        self.s = s
        self.gen = gen
    }

    func dataChannelDidChangeState(_ dataChannel: RTCDataChannel) {
        if dataChannel.readyState == .open { s?.onChannelOpen(gen) }
    }

    func dataChannel(_ dataChannel: RTCDataChannel, didReceiveMessageWith buffer: RTCDataBuffer) {
        s?.onChannelMessage(gen, buffer.data)
    }
}

private final class MeetCryptorEvents: NSObject, RTCFrameCryptorDelegate {
    func frameCryptor(_ frameCryptor: RTCFrameCryptor, didStateChangeWithParticipantId participantId: String,
                      with stateChanged: RTCFrameCryptorState) {
        if stateChanged != .ok && stateChanged != .new {
            print("Meet: frames of \(participantId.prefix(10)): state \(stateChanged.rawValue)")
        }
    }
}
