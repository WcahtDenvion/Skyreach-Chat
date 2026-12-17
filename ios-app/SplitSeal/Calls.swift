import AudioToolbox
import AVFoundation
import Foundation
import UserNotifications

// ───────────────────────────── Calls ──────────────────────────────────────────
//
// Mirrors android-app/.../Calls.kt: a call is a meeting with one other person (Meet.swift), plus
// ringing (owner 2026-12-17: the Call button did nothing, and the Calls tab only listed contacts).
//
//   Call ──▶ a meeting room of my own (MeetHost.start, call = "voice" / "video") ──▶ its invite,
//   sealed and signed, to the one contact (meta "call") ──▶ their phone rings full screen ──▶
//   Answer joins the room; Decline answers back.
//
// * The answers ("ringing", "declined", "busy") go back the same way, as signed notes with no key
//   (meta "re"): old apps drop them. An old app shows the call as a meeting invite it can join.
// * Hanging up tells the other phone (["bye": 1] under the meeting key) and, from the caller, ends
//   the room; a call that is never answered ends after CALL_RING_S, and the callee's ring stops.
// * The app hears an invite on its own poll while it runs; while it's closed or suspended, the
//   relay wakes it (Push.swift, owner 2026-12-17) and the system's call screen rings (CallKit).
//   Where CallKit isn't there (the simulator) the app rings itself, as before.
// * The call history (the Calls tab) is only on this phone.

let CALL_VOICE = "voice"
let CALL_VIDEO = "video"
/// How long a call rings (both ends: the caller gives up a little later).
let CALL_RING_S: Int64 = 45

/// One call in the history (the Calls tab).
struct CallEntry: Codable, Identifiable, Equatable {
    /// The call's room: one entry per call.
    let id: String
    /// The other person (their identity), and their name when the call was made.
    let peer: String
    let name: String
    let video: Bool
    /// I rang them.
    let out: Bool
    /// "answered", "missed", "declined", "no_answer", "busy" or "cancelled".
    var outcome: String
    /// When it rang (seconds).
    let at: Double
    /// How long we talked (seconds), once answered and over.
    var secs: Int = 0

    var missed: Bool { !out && outcome == "missed" }
}

/// The call history, newest first. Only on this phone.
@MainActor final class CallLog: ObservableObject {
    static let shared = CallLog()
    private static let key = "calls_log"
    private static let max = 300
    @Published private(set) var entries: [CallEntry] = []

    private init() {
        if let d = UserDefaults.standard.data(forKey: Self.key), let e = try? JSONDecoder().decode([CallEntry].self, from: d) {
            entries = e
        }
    }

    func has(_ id: String) -> Bool { entries.contains { $0.id == id } }

    /// Add a call, or replace the one with its id.
    func put(_ e: CallEntry) { save(([e] + entries.filter { $0.id != e.id }).sorted { $0.at > $1.at }) }

    func update(_ id: String, _ change: (inout CallEntry) -> Void) {
        save(entries.map { e in
            guard e.id == id else { return e }
            var x = e
            change(&x)
            return x
        })
    }

    func remove(_ id: String) { save(entries.filter { $0.id != id }) }

    func clear() { save([]) }

    private func save(_ next: [CallEntry]) {
        entries = Array(next.prefix(Self.max))
        if let d = try? JSONEncoder().encode(entries) { UserDefaults.standard.set(d, forKey: Self.key) }
    }
}

@MainActor final class Calls: ObservableObject {
    static let shared = Calls()
    /// The call ringing on this phone, or nil.
    @Published private(set) var ringing: MeetInvite?
    /// The room of the call ringing on the system's call screen (Push.swift CallKitBridge): the
    /// app's own ringing screen, ring and notification stay away.
    @Published private(set) var onSystem: String?
    /// The app is on screen (scene active): a ringing call then needs no notification.
    private(set) var appVisible = true
    private var ticker: Task<Void, Never>?

    nonisolated static let categoryId = "DENVION_CALL"
    nonisolated static let answerAction = "ANSWER"
    nonisolated static let declineAction = "DECLINE"

    /// The incoming call notification's buttons (Decline, Answer). Once, at launch.
    nonisolated static func registerCategory() {
        let answer = UNNotificationAction(identifier: answerAction, title: "Answer", options: [.foreground])
        let decline = UNNotificationAction(identifier: declineAction, title: "Decline", options: [.destructive])
        let cat = UNNotificationCategory(identifier: categoryId, actions: [decline, answer], intentIdentifiers: [], options: [])
        UNUserNotificationCenter.current().getNotificationCategories { have in
            var all = have.filter { $0.identifier != categoryId }
            all.insert(cat)
            UNUserNotificationCenter.current().setNotificationCategories(all)
        }
    }

    // ── making a call ──

    /// Ring a contact. Nil while a live or another call / meeting is on.
    func start(_ friend: LiveFriend, video: Bool) -> MeetSession? {
        let kind = video ? CALL_VIDEO : CALL_VOICE
        guard let s = MeetHost.shared.start(invitees: [friend], title: video ? "Video call" : "Voice call", call: kind) else { return nil }
        CallLog.shared.put(CallEntry(id: s.room, peer: friend.identityPub, name: friend.name, video: video, out: true,
                                     outcome: "cancelled", at: Date().timeIntervalSince1970))
        print("Calls: calling \(friend.name) (\(kind)) in \(s.room.prefix(10))")
        return s
    }

    /// Their answer to my call: their phone rings, or they declined, or they're busy.
    func reply(room: String, from: String, re: String) {
        guard let s = MeetHost.shared.current, s.room == room, s.isCall, s.isHost, s.peer == from else { return }
        print("Calls: call \(room.prefix(10)): \(re)")
        switch re {
        case "ringing": if s.connectedSince == nil { s.ringingThere = true }
        case "declined", "busy": s.declined(re)
        default: break
        }
    }

    /// The other person came in.
    func connected(_ s: MeetSession) {
        CallLog.shared.update(s.room) { $0.outcome = "answered" }
    }

    /// Over (either end): how long it lasted, or why no one talked.
    func ended(_ s: MeetSession) {
        CallKitBridge.shared.end(s.room, .remote) // an answered call on the system's call screen
        let since = s.connectedSince
        let outcome = s.callOutcome
        CallLog.shared.update(s.room) { e in
            if let since {
                e.outcome = "answered"
                e.secs = Int(Date().timeIntervalSince(since))
            } else if s.isHost {
                e.outcome = outcome ?? "cancelled"
            }
        }
    }

    // ── a call to me ──

    /// A call's invite came in (MeetInvites.consider).
    func incoming(_ inv: MeetInvite) {
        // seen before (the app was restarted and the mailbox still has it): nothing new
        if CallLog.shared.has(inv.room) {
            CallKitBridge.shared.giveUp(inv.room) // a wake-up for it: nothing rings
            return
        }
        CallLog.shared.put(CallEntry(id: inv.room, peer: inv.from, name: inv.fromName, video: inv.call == CALL_VIDEO, out: false,
                                     outcome: "missed", at: Double(inv.invitedAt)))
        let friend = LiveMe.current.friends.first { $0.identityPub == inv.from }
        if !inv.ringing {
            // it reached me after it had stopped ringing (the app wasn't running)
            MeetInvites.shared.dismiss(inv)
            CallKitBridge.shared.end(inv.room, .missed)
            if inv.age < 600 { notifyMissed(inv) }
            return
        }
        let busy = MeetHost.shared.current != nil || LiveHost.shared.current != nil || (ringing.map { $0.room != inv.room } ?? false)
        if busy {
            print("Calls: \(inv.fromName) called while I'm busy")
            MeetInvites.shared.dismiss(inv)
            CallKitBridge.shared.end(inv.room, .missed)
            if let friend {
                let (room, call) = (inv.room, inv.call)
                Task.detached { await sendCallReply(friend, room: room, call: call, re: "busy") }
            }
            notifyMissed(inv)
            return
        }
        print("Calls: \(inv.fromName) is calling (\(inv.call))")
        ringing = inv
        // the system's call screen rings; where it can't, the app does
        CallKitBridge.shared.report(inv) { [weak self] system in
            guard let self, self.ringing?.room == inv.room else { return }
            if system {
                self.onSystem = inv.room
            } else {
                CallRinger.shared.start()
                if !self.appVisible { self.showIncoming(inv) }
            }
        }
        if let friend {
            let (room, call) = (inv.room, inv.call)
            Task.detached { await sendCallReply(friend, room: room, call: call, re: "ringing") }
        }
        if ticker == nil {
            ticker = Task { @MainActor [weak self] in
                while !Task.isCancelled {
                    try? await Task.sleep(nanoseconds: 2_000_000_000)
                    self?.tick()
                }
            }
        }
    }

    /// Answer the call ringing here. False when it can't be (a live is on, or it stopped).
    @discardableResult
    func answer(_ inv: MeetInvite) -> Bool {
        stopRinging(inv.room)
        if inv.ended { return false }
        CallLog.shared.update(inv.room) { $0.outcome = "answered" }
        return MeetHost.shared.join(inv) != nil
    }

    func decline(_ inv: MeetInvite) {
        stopRinging(inv.room)
        CallKitBridge.shared.end(inv.room, .declined)
        MeetInvites.shared.dismiss(inv)
        CallLog.shared.update(inv.room) { $0.outcome = "declined" }
        guard let friend = LiveMe.current.friends.first(where: { $0.identityPub == inv.from }) else { return }
        let (room, call) = (inv.room, inv.call)
        Task.detached { await sendCallReply(friend, room: room, call: call, re: "declined") }
    }

    /// The caller hung up (or gave up) before I answered.
    func cancelled(_ room: String) {
        CallKitBridge.shared.end(room, .remote)
        guard let inv = ringing, inv.room == room else { return }
        stopRinging(room)
        notifyMissed(inv)
    }

    /// From the incoming call's notification: Answer or Decline.
    func fromNotification(room: String, action: String) {
        guard let inv = ringing, inv.room == room else { return }
        if action == Self.answerAction { answer(inv) } else if action == Self.declineAction { decline(inv) }
    }

    private func tick() {
        guard let inv = ringing else {
            ticker?.cancel()
            ticker = nil
            return
        }
        if !inv.ringing {
            // no answer here in time
            stopRinging(inv.room)
            CallKitBridge.shared.end(inv.room, .missed)
            MeetInvites.shared.dismiss(inv)
            notifyMissed(inv)
            return
        }
        if onSystem != inv.room { CallRinger.shared.buzz() }
    }

    private func stopRinging(_ room: String) {
        guard let inv = ringing, inv.room == room else { return }
        ringing = nil
        onSystem = nil
        CallRinger.shared.stop()
        UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: ["call-\(room)"])
        UNUserNotificationCenter.current().removePendingNotificationRequests(withIdentifiers: ["call-\(room)"])
    }

    // ── the app on screen or not (ContentView's scene phase) ──

    func setAppVisible(_ visible: Bool) {
        appVisible = visible
        guard let inv = ringing else { return }
        // leaving the app while it rings: the notification takes over (and back: the screen does)
        if visible {
            UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: ["call-\(inv.room)"])
        } else if onSystem != inv.room {
            showIncoming(inv)
        }
    }

    // ── notifications ──

    private func showIncoming(_ inv: MeetInvite) {
        let c = UNMutableNotificationContent()
        c.title = inv.fromName
        c.body = inv.call == CALL_VIDEO ? "Incoming video call" : "Incoming voice call"
        c.sound = .default
        c.categoryIdentifier = Self.categoryId
        c.userInfo = ["call_room": inv.room]
        c.interruptionLevel = .timeSensitive
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: "call-\(inv.room)", content: c, trigger: nil))
    }

    private func notifyMissed(_ inv: MeetInvite) {
        let c = UNMutableNotificationContent()
        c.title = inv.fromName
        c.body = inv.call == CALL_VIDEO ? "Missed video call" : "Missed voice call"
        c.sound = .default
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: "missed-\(inv.room)", content: c, trigger: nil))
    }
}

/// A ring and a buzz while a call rings here. An iPhone app can't play the phone's own ringtone,
/// so the ring is two soft notes made here; it follows the ring / silent switch (a silent phone
/// only buzzes).
@MainActor final class CallRinger {
    static let shared = CallRinger()
    private var player: AVAudioPlayer?

    func start() {
        stop()
        let s = AVAudioSession.sharedInstance()
        // .soloAmbient: silent when the ring switch is on silent, as a ringtone is
        try? s.setCategory(.soloAmbient, mode: .default, options: [])
        try? s.setActive(true)
        if let p = try? AVAudioPlayer(data: Self.tone, fileTypeHint: AVFileType.wav.rawValue) {
            p.numberOfLoops = -1
            p.volume = 0.9
            p.play()
            player = p
        }
        buzz()
    }

    func buzz() {
        AudioServicesPlaySystemSound(kSystemSoundID_Vibrate)
    }

    func stop() {
        player?.stop()
        player = nil
    }

    private var ringback: AVAudioPlayer?

    /// The caller hears their phone ring: a steady 425 Hz, one second in five, on the call's own
    /// sound path (WebRTC's session is already set; this doesn't change it).
    func startRingback() {
        guard ringback == nil, let p = try? AVAudioPlayer(data: Self.ringbackTone, fileTypeHint: AVFileType.wav.rawValue) else { return }
        p.numberOfLoops = -1
        p.volume = 0.5
        p.play()
        ringback = p
    }

    func stopRingback() {
        ringback?.stop()
        ringback = nil
    }

    /// Two soft notes and a pause (2.4 s): a chime, not a beep.
    private static let tone: Data = wav(seconds: 2.4, notes: [(0.0, 0.42, 784, true), (0.42, 0.62, 1047, true)])

    /// 425 Hz for a second, then four seconds of quiet.
    private static let ringbackTone: Data = wav(seconds: 5, notes: [(0.0, 1.0, 425, false)])

    /// A 16-bit mono WAV of these notes: (start s, length s, frequency Hz, chime = fading).
    private static func wav(seconds: Double, notes: [(Double, Double, Double, Bool)]) -> Data {
        let rate = 22_050
        let total = Int(Double(rate) * seconds)
        var pcm = [Int16](repeating: 0, count: total)
        for (start, length, f, chime) in notes {
            let a = Int(start * Double(rate))
            let n = Int(length * Double(rate))
            for i in 0..<n where a + i < total {
                let t = Double(i) / Double(rate)
                // quick rise, then a soft fall (a chime) or steady with a soft end (a tone)
                let env = chime ? min(1, t / 0.012) * exp(-t * 4.2) : min(1, t / 0.02, (length - t) / 0.02)
                let v = chime ? (sin(2 * .pi * f * t) + 0.25 * sin(4 * .pi * f * t)) * env * 0.55 : sin(2 * .pi * f * t) * env * 0.6
                pcm[a + i] = Int16(max(-1, min(1, v)) * 32_000)
            }
        }
        var d = Data()
        func u32(_ v: Int) { var x = UInt32(v).littleEndian; d.append(Data(bytes: &x, count: 4)) }
        func u16(_ v: Int) { var x = UInt16(v).littleEndian; d.append(Data(bytes: &x, count: 2)) }
        let bytes = total * 2
        d.append(Data("RIFF".utf8)); u32(36 + bytes); d.append(Data("WAVE".utf8))
        d.append(Data("fmt ".utf8)); u32(16); u16(1); u16(1); u32(rate); u32(rate * 2); u16(2); u16(16)
        d.append(Data("data".utf8)); u32(bytes)
        pcm.withUnsafeBytes { d.append(contentsOf: $0) }
        return d
    }
}
