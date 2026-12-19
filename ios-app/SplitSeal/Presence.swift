import SwiftUI
import UIKit

/*
 Status ("presence", owner 2026-12-19, from a work chat's chat list): a small badge on each
 person's picture. Mirrors Android Presence.kt.

   Set by the app   Available (the app is open), Away (just left it), In a call (a call, a
                    meeting, or my live), Offline (closed a while ago)
   Picked by me     Busy, Do not disturb (message alerts make no sound; calls still ring),
                    Be right back, Appear away, Out of office, Appear offline: tap my own picture
                    on Chats. Kept until I change it, even with the phone off.

 How: my phone signs a status card (seal-core presence.rs) and posts it to every relay
 (POST /presence), which keeps each person's newest card under a tag made from their identity
 key. A card the app chose is kept 5 minutes and signed again every minute while the app is on
 screen (or a call is on), so a closed app shows Offline within ~2.5 minutes; a picked one is kept
 a week and signed again every 6 hours while the app runs. Every phone asks the nearest relay for
 the cards of its contacts and group members every 15 s while the app is on screen
 (POST /presence/get, one request) and checks each signature. Only someone with my identity key
 can ask for mine; the relays can read a status (signed, not sealed). "Share my status" off
 (Settings) posts one Offline card and stops. Someone on an older app shows no badge at all.
 (An iPhone locks itself after a while, so "not touched for 5 minutes" is Android's alone.)
*/

let ST_AVAILABLE = "available"
let ST_AWAY = "away"
let ST_BRB = "brb"
let ST_BUSY = "busy"
let ST_DND = "dnd"
let ST_CALL = "call"
let ST_OOO = "ooo"
let ST_OFFLINE = "offline"

/// What I can pick, in the menu's order. Available = back to what the app sets.
let PICKABLE = [ST_AVAILABLE, ST_BUSY, ST_DND, ST_BRB, ST_AWAY, ST_OOO, ST_OFFLINE]

private let AUTO_KEEP_S: UInt32 = 300
private let PICKED_KEEP_S: UInt32 = 7 * 24 * 3600
/// A card the app chose, older than this, means the app has closed: Offline.
private let AUTO_STALE_S: Int64 = 150
private let HEARTBEAT_S: TimeInterval = 60
private let PICKED_REPOST_S: TimeInterval = 6 * 3600
private let POLL_S: TimeInterval = 15
private let MAX_ASKED = 300
private let PICKED_KEY = "presence_picked"
private let SHARE_KEY = "presence_share"

/// A status in words; `picked`: as the menu says it ("Appear away"). "" for a word this app doesn't know.
func statusLabel(_ s: String, picked: Bool = false) -> String {
    switch s {
    case ST_AVAILABLE: return "Available"
    case ST_AWAY: return picked ? "Appear away" : "Away"
    case ST_BRB: return "Be right back"
    case ST_BUSY: return "Busy"
    case ST_DND: return "Do not disturb"
    case ST_CALL: return "In a call"
    case ST_OOO: return "Out of office"
    case ST_OFFLINE: return picked ? "Appear offline" : "Offline"
    default: return ""
    }
}

/// The badge's colour.
func statusColor(_ s: String) -> Color {
    switch s {
    case ST_AVAILABLE: return Color(hex: 0x13A10E)
    case ST_AWAY, ST_BRB: return Color(hex: 0xF2A100)
    case ST_BUSY, ST_DND, ST_CALL: return Color(hex: 0xD13438)
    case ST_OOO: return Color(hex: 0xB4009E)
    default: return Color(hex: 0x8A8F98)
    }
}

/// A status in words, coloured dark enough to read on white.
func statusTextColor(_ s: String) -> Color {
    switch s {
    case ST_AWAY, ST_BRB: return Color(hex: 0xB7791F)
    case ST_OFFLINE: return .dvSub
    default: return statusColor(s)
    }
}

/// Message alerts make no sound (Do not disturb). Read from settings: callable from anywhere.
func presenceQuiet() -> Bool { UserDefaults.standard.string(forKey: PICKED_KEY) == ST_DND }

/// Someone's newest checked card.
struct PeerStatus: Equatable {
    let status: String
    let auto: Bool
    let ts: Int64
    let exp: Int64
}

/// What to show for a card now (seconds): nil = no badge (no card, or a word this app doesn't know).
func shownStatus(_ p: PeerStatus?, _ nowS: Int64) -> String? {
    guard let p else { return nil }
    if p.exp <= nowS || (p.auto && nowS - p.ts > AUTO_STALE_S) { return ST_OFFLINE }
    return statusLabel(p.status).isEmpty ? nil : p.status
}

private func psParse(_ s: String) -> [String: Any]? {
    (try? JSONSerialization.jsonObject(with: Data(s.utf8))) as? [String: Any]
}

private func psString(_ o: Any) -> String? {
    guard let d = try? JSONSerialization.data(withJSONObject: o) else { return nil }
    return String(data: d, encoding: .utf8)
}

/// A POST whose answer I read (nil: no answer, or not 200).
private func psPost(_ urlStr: String, _ body: String) async -> Data? {
    guard let url = URL(string: urlStr) else { return nil }
    var req = URLRequest(url: url)
    req.httpMethod = "POST"
    req.timeoutInterval = 5
    req.setValue("application/json", forHTTPHeaderField: "Content-Type")
    req.httpBody = body.data(using: .utf8)
    guard let (data, resp) = try? await URLSession.shared.data(for: req),
          (resp as? HTTPURLResponse)?.statusCode == 200 else { return nil }
    return data
}

@MainActor final class Presence: ObservableObject {
    static let shared = Presence()

    /// What I picked ("" = what the app sets), and whether I share my status at all.
    @Published private(set) var picked: String
    @Published private(set) var share: Bool
    /// What others see of me now (my own badge).
    @Published private(set) var mine = ST_AVAILABLE
    /// My contacts and group members: identity pub -> their newest checked card.
    @Published private(set) var peers: [String: PeerStatus] = [:]
    /// Now, in seconds, moved on with each look: an aging card turns Offline on screen.
    @Published private(set) var clock = Int64(Date().timeIntervalSince1970)

    private var onScreen = false
    /// The app has been on screen since it started: only then does it speak for me (a push wake-up doesn't).
    private var seenOnScreen = false
    private var lastSent = ""
    private var lastSentAuto = true
    private var lastSentAt = Date.distantPast
    private var lastPoll = Date.distantPast
    private var sending = false
    private var looking = false
    private var tags: [String: String] = [:]
    private var timer: Timer?
    /// Leaving the app: the moment iOS gives to finish saying "away".
    private var bgTask = UIBackgroundTaskIdentifier.invalid

    private func endBackground() {
        if bgTask != .invalid { UIApplication.shared.endBackgroundTask(bgTask); bgTask = .invalid }
    }

    private init() {
        let p = UserDefaults.standard.string(forKey: PICKED_KEY) ?? ""
        picked = PICKABLE.contains(p) && p != ST_AVAILABLE ? p : ""
        share = UserDefaults.standard.object(forKey: SHARE_KEY) as? Bool ?? true
    }

    /// Start the 5-second tick (ContentView, once).
    func start() {
        guard timer == nil else { return }
        timer = Timer.scheduledTimer(withTimeInterval: 5, repeats: true) { _ in
            Task { @MainActor in Presence.shared.tick() }
        }
    }

    /// The app came on screen or went off it (ContentView's scene phase): say so now, and look.
    func setOnScreen(_ on: Bool) {
        onScreen = on
        if on { seenOnScreen = true; lastPoll = .distantPast }
        tick()
    }

    /// I picked a status; Available = back to what the app sets.
    func pick(_ status: String) {
        let s = status == ST_AVAILABLE ? "" : status
        picked = s
        UserDefaults.standard.set(s, forKey: PICKED_KEY)
        tick()
    }

    func setShare(_ on: Bool) {
        share = on
        UserDefaults.standard.set(on, forKey: SHARE_KEY)
        tick()
    }

    private var inCall: Bool { MeetHost.shared.current != nil || LiveHost.shared.current != nil }

    /// What others should see of me now, and whether the app chose it.
    private func now() -> (String, Bool) {
        if !share { return (ST_OFFLINE, false) }
        if picked == ST_OFFLINE || picked == ST_DND { return (picked, false) }
        if inCall { return (ST_CALL, true) }
        if !picked.isEmpty { return (picked, false) }
        return (onScreen ? ST_AVAILABLE : ST_AWAY, true)
    }

    func tick() {
        let (s, auto) = now()
        if mine != s { mine = s }
        let seed = LiveMe.current.identitySeed
        if !seed.isEmpty, seenOnScreen, !sending {
            let alive = onScreen || inCall
            let since = Date().timeIntervalSince(lastSentAt)
            let due = s != lastSent || auto != lastSentAuto ||
                (auto && alive && since > HEARTBEAT_S) || (!auto && since > PICKED_REPOST_S)
            if due { send(seed, s, auto) }
        }
        if onScreen, !looking, Date().timeIntervalSince(lastPoll) >= POLL_S {
            lastPoll = Date()
            look()
        }
    }

    private func send(_ seed: String, _ s: String, _ auto: Bool) {
        guard let r = psParse(SealCore.presenceCard(seed, s, auto, auto ? AUTO_KEEP_S : PICKED_KEEP_S)),
              (r["ok"] as? Bool) == true, let c = r["card"], let card = psString(c) else {
            print("Presence: no card")
            return
        }
        sending = true
        // leaving the app: iOS gives a moment to finish saying "away" (its handler runs on the main thread)
        endBackground()
        bgTask = UIApplication.shared.beginBackgroundTask(withName: "status") {
            MainActor.assumeIsolated { Presence.shared.endBackground() }
        }
        let relays = relayURLs
        Task {
            var ok = 0
            await withTaskGroup(of: Int.self) { group in
                for r in relays { group.addTask { await httpPost("\(r)/presence", card) } }
                for await code in group where (200..<300).contains(code) { ok += 1 }
            }
            if ok > 0 {
                if s != lastSent || auto != lastSentAuto {
                    print("Presence: my status \(s)\(auto ? " (set by the app)" : "") on \(ok) of \(relays.count) relay(s)")
                }
                lastSent = s; lastSentAuto = auto; lastSentAt = Date()
            }
            sending = false
            endBackground()
        }
    }

    /// Whose status I look for: my contacts, then the people in my groups (not me).
    private func watched() -> [String] {
        let me = LiveMe.current
        var seen = Set<String>([me.identityPub])
        var out: [String] = []
        for f in me.friends where f.identityPub.count == 64 && seen.insert(f.identityPub).inserted { out.append(f.identityPub) }
        for g in me.groups where !g.gone {
            for m in g.members where m.identityPub.count == 64 && seen.insert(m.identityPub).inserted { out.append(m.identityPub) }
        }
        return Array(out.prefix(MAX_ASKED))
    }

    private func tagOf(_ pub: String) -> String? {
        if let t = tags[pub] { return t }
        guard let t = psParse(SealCore.presenceTag(pub))?["tag"] as? String, t.count == 64 else { return nil }
        tags[pub] = t
        return t
    }

    private func look() {
        clock = Int64(Date().timeIntervalSince1970)
        let people = watched()
        if people.isEmpty { if !peers.isEmpty { peers = [:] }; return }
        var byTag: [String: String] = [:]
        for p in people { if let t = tagOf(p) { byTag[t] = p } }
        guard let body = psString(["tags": Array(byTag.keys)]) else { return }
        let wanted = Set(people)
        let relays = relayURLs
        looking = true
        Task {
            defer { looking = false }
            // the nearest relay that answers; every relay holds every card (the phone posts to all)
            var answer: Data? = nil
            for r in relays { if let d = await psPost("\(r)/presence/get", body) { answer = d; break } }
            guard let answer, let o = (try? JSONSerialization.jsonObject(with: answer)) as? [String: Any],
                  let cards = o["cards"] as? [Any] else { return }
            var next: [String: PeerStatus] = [:]
            for card in cards {
                guard let cs = psString(card), let c = psParse(SealCore.presenceCheck(cs)), (c["ok"] as? Bool) == true,
                      let from = c["from"] as? String, wanted.contains(from) else { continue }
                let p = PeerStatus(status: c["s"] as? String ?? "", auto: c["auto"] as? Bool ?? false,
                                   ts: (c["ts"] as? NSNumber)?.int64Value ?? 0, exp: (c["exp"] as? NSNumber)?.int64Value ?? 0)
                if (next[from]?.ts ?? -1) < p.ts { next[from] = p }
            }
            if next != peers { peers = next }
        }
    }
}

/// The small round status mark: green tick, yellow clock, red, red bar, phone, purple arrow, grey ring.
struct StatusBadge: View {
    let status: String
    let size: CGFloat
    private var glyph: String? {
        switch status {
        case ST_AVAILABLE: return "checkmark"
        case ST_AWAY, ST_BRB: return "clock"
        case ST_DND: return "minus"
        case ST_CALL: return "phone.fill"
        case ST_OOO: return "arrow.left"
        case ST_OFFLINE: return "xmark"
        default: return nil
        }
    }
    var body: some View {
        let c = statusColor(status)
        let inner = size * 0.78
        ZStack {
            Circle().fill(Color.white)
            if status == ST_OFFLINE {
                Circle().fill(Color.white).frame(width: inner, height: inner)
                    .overlay(Circle().stroke(c, lineWidth: size * 0.1))
            } else {
                Circle().fill(c).frame(width: inner, height: inner)
            }
            if let glyph {
                Image(systemName: glyph).font(.system(size: size * 0.42, weight: .bold))
                    .foregroundColor(status == ST_OFFLINE ? c : .white)
            }
        }
        .frame(width: size, height: size)
        .accessibilityLabel(statusLabel(status))
    }
}

/// A person's picture with their status at its corner (none: no card from them).
struct StatusAvatar: View {
    let name: String
    let size: CGFloat
    let identityPub: String
    @ObservedObject private var presence = Presence.shared
    init(_ name: String, _ size: CGFloat, identityPub: String) {
        self.name = name; self.size = size; self.identityPub = identityPub
    }
    var body: some View {
        let st = identityPub.isEmpty ? nil : shownStatus(presence.peers[identityPub], presence.clock)
        Avatar(name, size)
            .overlay(alignment: .bottomTrailing) {
                if let st { StatusBadge(status: st, size: size * 0.34).offset(x: 2, y: 2) }
            }
    }
}

/// My own picture with my status: tap it to pick one.
struct MyStatusAvatar: View {
    let name: String
    let size: CGFloat
    let onTap: () -> Void
    @ObservedObject private var presence = Presence.shared
    init(_ name: String, _ size: CGFloat, onTap: @escaping () -> Void) {
        self.name = name; self.size = size; self.onTap = onTap
    }
    var body: some View {
        Button(action: onTap) {
            Avatar(name, size)
                .overlay(alignment: .bottomTrailing) { StatusBadge(status: presence.mine, size: size * 0.38) }
        }
        .buttonStyle(.plain)
        .accessibilityLabel("Your status: \(statusLabel(presence.mine))")
    }
}

/// Picking my status (tap my picture on Chats).
struct StatusSheet: View {
    let myName: String
    let onDismiss: () -> Void
    @ObservedObject private var presence = Presence.shared
    init(myName: String, onDismiss: @escaping () -> Void) { self.myName = myName; self.onDismiss = onDismiss }
    var body: some View {
        let name = myName.isEmpty ? "Me" : myName
        ScrollView {
            VStack(alignment: .leading, spacing: 0) {
                HStack(spacing: 14) {
                    Avatar(name, 52).overlay(alignment: .bottomTrailing) { StatusBadge(status: presence.mine, size: 19) }
                    VStack(alignment: .leading, spacing: 2) {
                        Text(name).font(.system(size: 18, weight: .semibold)).foregroundColor(.dvInk)
                        Text(statusLabel(presence.mine)).font(.system(size: 14, weight: .semibold))
                            .foregroundColor(statusTextColor(presence.mine))
                    }
                    Spacer()
                }
                .padding(.horizontal, 20).padding(.top, 22).padding(.bottom, 12)
                Rectangle().fill(Color(hex: 0xEDEFF2)).frame(height: 1).padding(.bottom, 4)
                ForEach(PICKABLE, id: \.self) { s in
                    let chosen = s == ST_AVAILABLE ? presence.picked.isEmpty : presence.picked == s
                    Button(action: { presence.pick(s); onDismiss() }) {
                        HStack(spacing: 16) {
                            StatusBadge(status: s, size: 22)
                            VStack(alignment: .leading, spacing: 2) {
                                Text(statusLabel(s, picked: true)).font(.system(size: 16)).foregroundColor(.dvInk)
                                let line = s == ST_AVAILABLE ? "Set for you: Away when you leave the app, In a call during calls"
                                    : s == ST_DND ? "Message alerts make no sound. Calls still ring."
                                    : s == ST_OFFLINE ? "Others see you as offline" : ""
                                if !line.isEmpty { Text(line).font(.system(size: 12)).foregroundColor(.dvSub) }
                            }
                            Spacer()
                            if chosen { Image(systemName: "checkmark").font(.system(size: 16, weight: .semibold)).foregroundColor(.dvBlue) }
                        }
                        .padding(.horizontal, 20).padding(.vertical, 11)
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                }
                Text(presence.share ? "Your contacts and the people in your groups see your status."
                     : "Sharing is off in Settings: everyone sees you as offline.")
                    .font(.system(size: 12)).foregroundColor(.dvSub)
                    .padding(.horizontal, 20).padding(.top, 8).padding(.bottom, 24)
            }
        }
        .background(Color.white)
        .presentationDetents([.medium, .large])
    }
}
