import AVFoundation
import CallKit
import CryptoKit
import Foundation
import PushKit
import UIKit
import UserNotifications
import WebRTC

// ─────────────── waking the app when it's closed (owner 2026-12-17: "go with b, same as WhatsApp and Signal") ───────────────
//
// Mirrors android-app/.../Push.kt. Calls rang and messages came only while the app was running:
// iOS suspends an app it isn't showing. Now the relays wake it (wcaht-seal-sdk push.rs):
//
// * A call: a VoIP push through Apple with only the call's room in it ──▶ the system's call screen
//   rings at once (CallKit: iOS ends an app that gets a call's push and doesn't show a call) as
//   "SoonLoop" ──▶ the app reads its mailbox here (PushWake) ──▶ the caller's name and voice / video
//   are filled in (Calls.incoming); no invite in time ──▶ the call goes.
// * A message: an alert through Apple that says only "New message" (no name, no words: Apple
//   never sees who wrote or what). Opening the app reads it. While the app is open those alerts
//   don't show: the app shows its own, with the name and the words.
//
// Apple never sees who wrote, who called or what was said. The relays learn where to wake me
// (PushReg) the same way as on Android: each sends a challenge only my device key can open (bound
// to a random stream I pick), and takes my tokens with the proof. The first relay is my home
// relay; the other wakes me only while my home relay is down.
//
// A call ringing here shows on the system's call screen whenever CallKit is there (not in the
// simulator): the in-app ringing screen and ring are the fallback.

/// The meta of a relay's challenge (push.rs make_invite): anything else is not one.
private let PUSH_META = "{\"kind\":\"push\"}"

/// Who I am, my contacts and my groups for the live, meeting and call code (LiveMe), read from the
/// store: a wake-up starts the app without its screens. Never makes an identity.
@MainActor func syncLiveMeFromStore() {
    guard let id = Store.identity() else { return }
    let devicePub = id["device_pub"] as? String ?? ""
    let tag = ((try? JSONSerialization.jsonObject(with: Data(SealCore.mailboxTag(devicePub).utf8))) as? [String: Any])?["mailbox_tag"] as? String ?? ""
    var seen = Set<String>()
    let friends = loadContacts().filter { !$0.devicePub.isEmpty && !$0.identityPub.isEmpty && seen.insert($0.identityPub).inserted }
        .map { LiveFriend(name: $0.name, identityPub: $0.identityPub, devicePub: $0.devicePub) }
    let groups = GroupStore.all()
    LiveMe.update { me in
        me.identitySeed = id["identity_seed"] as? String ?? ""
        me.identityPub = id["identity_pub"] as? String ?? ""
        me.deviceSeed = id["device_seed"] as? String ?? ""
        me.devicePub = devicePub
        me.name = id["name"] as? String ?? ""
        me.tag = tag
        me.friends = friends
        me.groups = groups
    }
}

/// The app's delegate, for push only: PushKit has to be set up as the app starts, or a call's
/// wake-up that started it is lost.
@MainActor final class AppDelegate: NSObject, UIApplicationDelegate {
    func application(_ application: UIApplication, didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        UNUserNotificationCenter.current().delegate = NotifDelegate.shared
        CallKitBridge.shared.setUp()
        PushReg.shared.start()
        return true
    }

    func application(_ application: UIApplication, didRegisterForRemoteNotificationsWithDeviceToken deviceToken: Data) {
        PushReg.shared.gotAlertToken(deviceToken.map { String(format: "%02x", $0) }.joined())
    }

    func application(_ application: UIApplication, didFailToRegisterForRemoteNotificationsWithError error: Error) {
        print("Push: no Apple push here: \(error.localizedDescription)")
    }
}

/// Where to wake this phone: told to every relay.
@MainActor final class PushReg: NSObject, PKPushRegistryDelegate {
    static let shared = PushReg()
    private var registry: PKPushRegistry?
    private var voipToken = ""
    private var alertToken = ""
    private var pending: Task<Void, Never>?

    func start() {
        guard registry == nil else { return }
        let r = PKPushRegistry(queue: .main)
        r.delegate = self
        r.desiredPushTypes = [.voIP]
        registry = r
        UIApplication.shared.registerForRemoteNotifications()
    }

    func gotAlertToken(_ t: String) {
        alertToken = t
        later()
    }

    /// At start (ContentView): tell the relays again if anything changed, or once a day.
    func refresh() { later() }

    // ── PushKit (on the main queue) ──

    nonisolated func pushRegistry(_ registry: PKPushRegistry, didUpdate pushCredentials: PKPushCredentials, for type: PKPushType) {
        let hex = pushCredentials.token.map { String(format: "%02x", $0) }.joined()
        MainActor.assumeIsolated {
            self.voipToken = hex
            self.later()
        }
    }

    nonisolated func pushRegistry(_ registry: PKPushRegistry, didInvalidatePushTokenFor type: PKPushType) {}

    /// A call's wake-up: the system's call screen first, at once (iOS requires it), then who it is.
    nonisolated func pushRegistry(_ registry: PKPushRegistry, didReceiveIncomingPushWith payload: PKPushPayload,
                                  for type: PKPushType, completion: @escaping () -> Void) {
        let room = payload.dictionaryPayload["r"] as? String ?? ""
        MainActor.assumeIsolated {
            CallKitBridge.shared.woken(room)
            PushWake.shared.readForCall(room)
        }
        completion()
    }

    // ── telling the relays ──

    /// Both tokens usually come within a moment of each other: one registration for both.
    private func later() {
        pending?.cancel()
        pending = Task { @MainActor in
            try? await Task.sleep(nanoseconds: 1_500_000_000)
            if Task.isCancelled { return }
            await self.register()
        }
    }

    private func register() async {
        guard !voipToken.isEmpty || !alertToken.isEmpty else { return }
        syncLiveMeFromStore()
        let me = LiveMe.current
        guard !me.devicePub.isEmpty, !me.deviceSeed.isEmpty else { return }
        let relays = relayURLs
        let stamp = [voipToken, alertToken, me.devicePub, relays.joined(separator: ",")].joined(separator: "|")
        let d = UserDefaults.standard
        if d.string(forKey: "push_stamp") == stamp, Date().timeIntervalSince1970 - d.double(forKey: "push_at") < 86400 { return }
        var home = true
        var ok = 0
        for r in relays {
            if await registerAt(r, me, home: home) {
                ok += 1
                home = false // the first relay that took it is my home relay
            }
        }
        // every relay told: nothing to do for a day; otherwise again at the next start
        if ok == relays.count {
            d.set(stamp, forKey: "push_stamp")
            d.set(Date().timeIntervalSince1970, forKey: "push_at")
        }
        print("Push: registered for wake-ups with \(ok) of \(relays.count) relay(s)")
    }

    private func registerAt(_ relay: String, _ me: LiveMe.Me, home: Bool) async -> Bool {
        let stream = (0..<32).map { _ in String(format: "%02x", UInt8.random(in: 0...255)) }.joined()
        guard let c = await postJSON("\(relay)/push/challenge", ["device_pub": me.devicePub, "stream": stream]),
              let live = c["live"] as? [String: Any] else {
            print("Push: \(relay): no challenge")
            return false
        }
        // Only a box bound to the stream I just picked: it can't be anyone's live or meeting key.
        guard live["stream"] as? String == stream, live["meta"] as? String == PUSH_META,
              let ld = try? JSONSerialization.data(withJSONObject: live), let liveStr = String(data: ld, encoding: .utf8),
              let a = (try? JSONSerialization.jsonObject(with: Data(SealCore.liveAccept(me.deviceSeed, liveStr).utf8))) as? [String: Any],
              (a["ok"] as? Bool) == true, a["stream"] as? String == stream, a["meta"] as? String == PUSH_META,
              let key = a["key"] as? String, key.count == 64 else {
            print("Push: \(relay): not a challenge for me")
            return false
        }
        #if DEBUG
        let env = "dev" // a build run from Xcode gets Apple's test push service
        #else
        let env = "prod"
        #endif
        let reg: [String: Any] = ["device_pub": me.devicePub, "proof": key, "apns": alertToken, "voip": voipToken, "env": env, "home": home]
        guard let data = try? JSONSerialization.data(withJSONObject: reg), let body = String(data: data, encoding: .utf8) else { return false }
        let code = await httpPost("\(relay)/push/register", body)
        if code != 200 { print("Push: \(relay): register refused (\(code))") }
        return code == 200
    }

    private func postJSON(_ url: String, _ body: [String: Any]) async -> [String: Any]? {
        guard let u = URL(string: url), let data = try? JSONSerialization.data(withJSONObject: body) else { return nil }
        var req = URLRequest(url: u)
        req.httpMethod = "POST"
        req.timeoutInterval = 8
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.httpBody = data
        guard let (d, resp) = try? await URLSession.shared.data(for: req), (resp as? HTTPURLResponse)?.statusCode == 200 else { return nil }
        return (try? JSONSerialization.jsonObject(with: d)) as? [String: Any]
    }
}

/// "New message" alerts from the relays (they carry "dv"): not while the app is open (it shows
/// its own, with the name), and gone once it is.
func isWakeAlert(_ n: UNNotification) -> Bool { n.request.content.userInfo["dv"] != nil }

func clearWakeAlerts() {
    let c = UNUserNotificationCenter.current()
    c.getDeliveredNotifications { all in
        let ids = all.filter(isWakeAlert).map { $0.request.identifier }
        if !ids.isEmpty { c.removeDeliveredNotifications(withIdentifiers: ids) }
    }
}

/// A call's wake-up: read the mailbox until the call's invite is here (MeetInvites → Calls), then
/// on while it rings, so "they hung up" is read too: nothing wakes the phone for that.
@MainActor final class PushWake {
    static let shared = PushWake()
    private var rooms = Set<String>()

    func readForCall(_ room: String) {
        guard !room.isEmpty, rooms.insert(room).inserted else { return }
        Task { @MainActor in
            defer { self.rooms.remove(room) }
            syncLiveMeFromStore()
            let me = LiveMe.current
            let began = Date()
            var rang = false
            // Up to 15 s for the invite; once it rings, up to 60 s (a call rings for 45).
            while !me.tag.isEmpty, Date().timeIntervalSince(began) < (rang ? 60 : 15) {
                // Only invites and their ends here: messages wait for the app's own read (the mailbox keeps them).
                for item in await fetchInboxAll(me.tag, me.devicePub) where item["meet"] != nil {
                    MeetInvites.shared.consider(item)
                }
                if Calls.shared.ringing?.room == room {
                    rang = true
                } else if rang || !CallKitBridge.shared.waiting(room) {
                    return // answered, declined, hung up or missed; or nothing to wait for
                }
                try? await Task.sleep(nanoseconds: 1_500_000_000)
            }
            // Nothing to ring for (it ended, or the invite never came): the system's call goes.
            if !rang { CallKitBridge.shared.giveUp(room) }
        }
    }
}

/// Why a call on the system's call screen ended.
enum CallEnd { case missed, remote, declined, failed }

/// The system's call screen (CallKit) for calls to me.
@MainActor final class CallKitBridge: NSObject, CXProviderDelegate {
    static let shared = CallKitBridge()
    private var provider: CXProvider?
    /// Calls on the system's call screen, by room.
    private var shown = [String: UUID]()
    /// Of those: shown from a wake-up, and who it is not known yet.
    private var placeholders = Set<String>()
    /// Calls that ended here: a late or second wake-up for one is shown and ended at once.
    private var over = Set<String>()

    func setUp() {
        guard provider == nil else { return }
        let c = CXProviderConfiguration()
        c.supportsVideo = true
        c.maximumCallGroups = 1
        c.maximumCallsPerCallGroup = 1
        c.supportedHandleTypes = [.generic]
        // the call history stays in the app (the Calls tab), not the phone's Recents
        c.includesCallsInRecents = false
        let p = CXProvider(configuration: c)
        p.setDelegate(self, queue: nil) // main queue
        provider = p
    }

    /// One id per call, the same from a wake-up and from the app's own read.
    nonisolated static func uuid(_ room: String) -> UUID {
        var b = Array(SHA256.hash(data: Data("denvion-call|\(room)".utf8)).prefix(16))
        b[6] = (b[6] & 0x0F) | 0x40
        b[8] = (b[8] & 0x3F) | 0x80
        return UUID(uuid: (b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7], b[8], b[9], b[10], b[11], b[12], b[13], b[14], b[15]))
    }

    private func update(_ name: String, video: Bool) -> CXCallUpdate {
        let u = CXCallUpdate()
        u.remoteHandle = CXHandle(type: .generic, value: name)
        u.localizedCallerName = name
        u.hasVideo = video
        u.supportsGrouping = false
        u.supportsUngrouping = false
        u.supportsHolding = false
        u.supportsDTMF = false
        return u
    }

    /// A call's wake-up (PushReg): ring now as "SoonLoop"; the name comes with the invite. Every
    /// wake-up is reported, even for a call already on screen (that one is refused as a repeat).
    func woken(_ room: String) {
        guard let provider else { return }
        let key = room.isEmpty ? UUID().uuidString : room
        let id = Self.uuid(key)
        let here = Calls.shared.ringing.flatMap { $0.room == room ? $0 : nil } // the app's own read got there first
        let already = shown[key] != nil
        shown[key] = id
        if !already && here == nil { placeholders.insert(key) }
        let u = here.map { update($0.fromName, video: $0.call == CALL_VIDEO) } ?? update("SoonLoop", video: false)
        provider.reportNewIncomingCall(with: id, update: u) { err in
            Task { @MainActor in
                guard let err else { return }
                // already on screen (the app's own read got there first): nothing to do
                if (err as? CXErrorCodeIncomingCallError)?.code == .callUUIDAlreadyExists { return }
                print("CallKit: \(err.localizedDescription)")
                if !already { self.forget(key) }
            }
        }
        if room.isEmpty || over.contains(key) { end(key, .remote) }
    }

    /// A call ringing here (Calls.incoming): on the system's call screen. `done(false)`: CallKit
    /// isn't there (the simulator) or refused it: the app rings itself.
    func report(_ inv: MeetInvite, done: @escaping (Bool) -> Void) {
        guard let provider else { return done(false) }
        let u = update(inv.fromName, video: inv.call == CALL_VIDEO)
        if let id = shown[inv.room] {
            // shown from a wake-up: now who it is
            placeholders.remove(inv.room)
            provider.reportCall(with: id, updated: u)
            return done(true)
        }
        let id = Self.uuid(inv.room)
        shown[inv.room] = id
        provider.reportNewIncomingCall(with: id, update: u) { err in
            Task { @MainActor in
                guard let err else { return done(true) }
                let code = (err as? CXErrorCodeIncomingCallError)?.code
                if code == .callUUIDAlreadyExists { return done(true) }
                self.forget(inv.room)
                // Do Not Disturb or a blocked caller: the phone stays quiet, as for a phone call
                if code == .filteredByDoNotDisturb || code == .filteredByBlockList { return done(true) }
                print("CallKit: \(err.localizedDescription)")
                done(false)
            }
        }
    }

    /// Still on the system's call screen, waiting for who it is.
    func waiting(_ room: String) -> Bool { placeholders.contains(room) }

    /// A wake-up whose invite never came (or had ended): the system's call goes.
    func giveUp(_ room: String) {
        guard placeholders.contains(room) else { return }
        end(room, .failed)
    }

    /// The call is over here (Calls.swift): off the system's call screen.
    func end(_ room: String, _ why: CallEnd) {
        over.insert(room)
        guard let id = shown[room] else { return }
        forget(room)
        let reason: CXCallEndedReason
        switch why {
        case .missed: reason = .unanswered
        case .remote: reason = .remoteEnded
        case .declined: reason = .declinedElsewhere
        case .failed: reason = .failed
        }
        provider?.reportCall(with: id, endedAt: Date(), reason: reason)
    }

    private func forget(_ room: String) {
        shown[room] = nil
        placeholders.remove(room)
    }

    private func room(_ id: UUID) -> String? { shown.first { $0.value == id }?.key }

    // ── the system's call screen (main queue) ──

    nonisolated func providerDidReset(_ provider: CXProvider) {
        MainActor.assumeIsolated {
            self.shown = [:]
            self.placeholders = []
        }
    }

    nonisolated func provider(_ provider: CXProvider, perform action: CXAnswerCallAction) {
        MainActor.assumeIsolated {
            guard let room = self.room(action.callUUID), let inv = Calls.shared.ringing, inv.room == room else { return action.fail() }
            syncLiveMeFromStore()
            // The system turns the sound on for the call (didActivate), not WebRTC.
            let rtc = RTCAudioSession.sharedInstance()
            rtc.useManualAudio = true
            rtc.isAudioEnabled = false
            if Calls.shared.answer(inv) {
                action.fulfill()
            } else {
                rtc.useManualAudio = false
                self.forget(room)
                action.fail()
            }
        }
    }

    nonisolated func provider(_ provider: CXProvider, perform action: CXEndCallAction) {
        MainActor.assumeIsolated {
            guard let room = self.room(action.callUUID) else { return action.fulfill() }
            self.forget(room) // ended here: nothing more to tell the system
            self.over.insert(room)
            if let inv = Calls.shared.ringing, inv.room == room {
                Calls.shared.decline(inv)
            } else if let s = MeetHost.shared.current, s.room == room {
                s.hangUp()
            }
            action.fulfill()
        }
    }

    nonisolated func provider(_ provider: CXProvider, perform action: CXSetMutedCallAction) {
        MainActor.assumeIsolated {
            if let room = self.room(action.callUUID), let s = MeetHost.shared.current, s.room == room {
                s.setMic(!action.isMuted)
            }
            action.fulfill()
        }
    }

    nonisolated func provider(_ provider: CXProvider, didActivate audioSession: AVAudioSession) {
        let rtc = RTCAudioSession.sharedInstance()
        rtc.audioSessionDidActivate(audioSession)
        rtc.isAudioEnabled = true
    }

    nonisolated func provider(_ provider: CXProvider, didDeactivate audioSession: AVAudioSession) {
        let rtc = RTCAudioSession.sharedInstance()
        rtc.audioSessionDidDeactivate(audioSession)
        rtc.isAudioEnabled = false
        // meetings and calls I make start their own sound again
        rtc.useManualAudio = false
    }
}
