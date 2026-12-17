import SwiftUI
import UIKit
import WebRTC

// ───────────────────────────── the call screens ──────────────────────────────────
//
// Mirrors android-app/.../CallScreens.kt: a call ringing here (Answer / Decline), the call itself
// (their picture big, mine in the corner, Camera, Flip, Speaker, Mute, End), a moment of "Call
// ended · 2:31", and the green bar over the app while the call goes on. Calls.swift has the rest.

private let callBg = Color(hex: 0x0F1318)
private let callBgTop = Color(hex: 0x1E2B39)
private let callSub = Color(hex: 0xA9B4C0)
private let callGreen = Color(hex: 0x2FB463)
private let callRed = Color(hex: 0xE5484D)
/// A control that is off: a light circle on the dark screen.
private let callKeyBg = Color.white.opacity(0.2)

private let callBackground = LinearGradient(colors: [callBgTop, callBg], startPoint: .top, endPoint: .bottom)

/// The other person's name: my contact's name for them, else what the node says, else the host's.
func callPeerName(_ s: MeetSession, _ other: MeetPerson? = nil) -> String {
    if let f = LiveMe.current.friends.first(where: { $0.identityPub == s.peer }) { return f.name }
    if let o = other ?? s.people.first(where: { !$0.me }) { return o.name }
    return s.isHost ? "Call" : s.hostName
}

/// "2:31", or "1:02:31" past an hour.
func callClock(_ secs: Int) -> String {
    let s = max(0, secs)
    return s >= 3600 ? String(format: "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) : String(format: "%d:%02d", s / 60, s % 60)
}

/// What the call's screen and bar say under the name: Calling…, Ringing…, the time, Reconnecting….
private func callLine(_ s: MeetSession, _ now: Date) -> String {
    if let since = s.connectedAt {
        if s.status == .reconnecting { return "Reconnecting…" }
        return callClock(Int(now.timeIntervalSince(since)))
    }
    if s.isHost { return s.ringingThere ? "Ringing…" : "Calling…" }
    return "Connecting…"
}

private struct EncryptedLine: View {
    var body: some View {
        HStack(spacing: 5) {
            Image(systemName: "lock.fill").font(.system(size: 11))
            Text("End-to-end encrypted").font(.system(size: 13))
        }
        .foregroundColor(callSub)
    }
}

// ───────────────────────────── ringing ───────────────────────────────────────────

/// "Maya · Incoming voice call": Decline or Answer.
struct IncomingCallView: View {
    let inv: MeetInvite
    let onAnswer: () -> Void
    let onDecline: () -> Void
    @State private var pulse = false

    var body: some View {
        let video = inv.call == CALL_VIDEO
        VStack(spacing: 0) {
            EncryptedLine().padding(.top, 20)
            Spacer().frame(maxHeight: 120)
            ZStack {
                Circle().strokeBorder(Color.white, lineWidth: 2)
                    .frame(width: 132, height: 132)
                    .scaleEffect(pulse ? 1.45 : 1)
                    .opacity(pulse ? 0 : 0.5)
                Avatar(inv.fromName, 132)
            }
            Text(inv.fromName).font(.system(size: 30, weight: .semibold)).foregroundColor(.white)
                .multilineTextAlignment(.center).lineLimit(2)
                .padding(.top, 26)
            Text(video ? "Incoming video call" : "Incoming voice call").font(.system(size: 16)).foregroundColor(callSub)
                .padding(.top, 6)
            Spacer()
            HStack {
                Spacer()
                RoundAction(icon: "phone.down.fill", label: "Decline", color: callRed, action: onDecline)
                Spacer()
                RoundAction(icon: video ? "video.fill" : "phone.fill", label: "Answer", color: callGreen, action: onAnswer)
                Spacer()
            }
            .padding(.bottom, 36)
        }
        .padding(.horizontal, 24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(callBackground.ignoresSafeArea())
        .onAppear {
            withAnimation(.easeOut(duration: 1.5).repeatForever(autoreverses: false)) { pulse = true }
        }
    }
}

private struct RoundAction: View {
    let icon: String
    let label: String
    let color: Color
    let action: () -> Void
    var body: some View {
        VStack(spacing: 10) {
            Button(action: action) {
                Image(systemName: icon).font(.system(size: 28)).foregroundColor(.white)
                    .frame(width: 72, height: 72).background(color).clipShape(Circle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel(label)
            Text(label).font(.system(size: 14)).foregroundColor(.white)
        }
    }
}

// ───────────────────────────── the call ───────────────────────────────────────────

/// The call: their picture big (or their initials), mine in the corner, the time, and Camera, Flip,
/// Speaker, Mute and End. While it rings, my own camera fills the screen in a video call.
struct CallFullView: View {
    @ObservedObject var session: MeetSession
    let onMinimize: () -> Void
    @State private var now = Date()
    private let clock = Timer.publish(every: 0.5, on: .main, in: .common).autoconnect()

    var body: some View {
        let other = session.people.first { !$0.me }
        let name = callPeerName(session, other)
        let line = callLine(session, now)
        let since = session.connectedAt
        let theirVideo: RTCVideoTrack? = other.flatMap { p in p.cam ? session.videos[p.id] : nil }
        let myVideo: RTCVideoTrack? = session.cam ? session.localVideo : nil
        // big: theirs; while it rings, mine (a video call shows you yourself first)
        let big = theirVideo ?? (since == nil ? myVideo : nil)
        let pip = big !== myVideo ? myVideo : nil
        let bigIsMine = big != nil && big === myVideo
        ZStack {
            if let big {
                MeetVideo(track: big, mirror: bigIsMine && session.frontCamera).ignoresSafeArea()
                // the name and time stay readable over a bright picture
                VStack {
                    LinearGradient(colors: [Color.black.opacity(0.6), .clear], startPoint: .top, endPoint: .bottom)
                        .frame(height: 200)
                    Spacer()
                }
                .ignoresSafeArea()
                .allowsHitTesting(false)
            } else {
                callBackground.ignoresSafeArea()
            }

            if big == nil {
                VStack(spacing: 0) {
                    Spacer()
                    Avatar(name, 120)
                    Text(name).font(.system(size: 28, weight: .semibold)).foregroundColor(.white)
                        .multilineTextAlignment(.center).lineLimit(2).padding(.top, 22)
                    Text(line).font(.system(size: 16)).foregroundColor(callSub).monospacedDigit().padding(.top, 6)
                    if let other, !other.mic { MutedTag(name: name).padding(.top, 10) }
                    Spacer()
                    Spacer().frame(height: 120)
                }
                .padding(.horizontal, 24)
            } else {
                VStack(spacing: 2) {
                    Text(name).font(.system(size: 22, weight: .semibold)).foregroundColor(.white).lineLimit(1)
                    Text(line).font(.system(size: 14)).foregroundColor(.white).monospacedDigit()
                    if let other, !other.mic, since != nil { MutedTag(name: name).padding(.top, 6) }
                    Spacer()
                }
                .shadow(color: .black.opacity(0.5), radius: 4)
                .padding(.top, 52).padding(.horizontal, 24)
            }

            // back to the app (the call goes on in the bar), and the lock
            VStack {
                HStack {
                    Button(action: onMinimize) {
                        Image(systemName: "chevron.left").font(.system(size: 20, weight: .semibold)).foregroundColor(.white)
                            .frame(width: 44, height: 44)
                    }
                    .accessibilityLabel("Back to chats")
                    Spacer()
                    EncryptedLine()
                    Spacer()
                    Color.clear.frame(width: 44, height: 44)
                }
                .padding(.horizontal, 6)
                Spacer()
            }

            // my picture in the corner
            if let pip {
                VStack {
                    HStack {
                        Spacer()
                        MeetVideo(track: pip, mirror: session.frontCamera)
                            .frame(width: 104, height: 150)
                            .background(Color.black)
                            .clipShape(RoundedRectangle(cornerRadius: 14))
                    }
                    Spacer()
                }
                .padding(.top, 56).padding(.trailing, 14)
            }

            // the controls
            VStack {
                Spacer()
                HStack(spacing: 14) {
                    if session.localVideo != nil {
                        CallKey(icon: session.cam ? "video.fill" : "video.slash.fill",
                                label: session.cam ? "Turn camera off" : "Turn camera on", lit: session.cam) { session.setCam(!session.cam) }
                    }
                    if session.cam {
                        CallKey(icon: "arrow.triangle.2.circlepath.camera", label: "Flip camera", lit: false) { session.flipCamera() }
                    }
                    CallKey(icon: "speaker.wave.2.fill", label: session.speakerOn ? "Speaker off" : "Speaker on",
                            lit: session.speakerOn) { session.setSpeaker(!session.speakerOn) }
                    CallKey(icon: session.mic ? "mic.fill" : "mic.slash.fill", label: session.mic ? "Mute" : "Unmute",
                            lit: !session.mic) { session.setMic(!session.mic) }
                    Button(action: { session.hangUp() }) {
                        Image(systemName: "phone.down.fill").font(.system(size: 24)).foregroundColor(.white)
                            .frame(width: 58, height: 58).background(callRed).clipShape(Circle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("End call")
                }
                .padding(.horizontal, 14).padding(.vertical, 12)
                .background(Color.black.opacity(0.4))
                .clipShape(Capsule())
                .padding(.bottom, 28)
            }
        }
        .onReceive(clock) { now = $0 }
        .onAppear { UIApplication.shared.isIdleTimerDisabled = true }
        .onDisappear {
            UIApplication.shared.isIdleTimerDisabled = false
            UIDevice.current.isProximityMonitoringEnabled = false
            CallRinger.shared.stopRingback()
        }
        // held to the ear (earpiece, no camera): the screen goes dark there, as in a phone call
        .onChange(of: !session.speakerOn && !session.cam, initial: true) { _, ear in
            UIDevice.current.isProximityMonitoringEnabled = ear
        }
        // the ringback tone while their phone rings
        .onChange(of: session.isHost && since == nil && session.ringingThere, initial: true) { _, ringing in
            if ringing { CallRinger.shared.startRingback() } else { CallRinger.shared.stopRingback() }
        }
    }
}

private struct MutedTag: View {
    let name: String
    var body: some View {
        HStack(spacing: 5) {
            Image(systemName: "mic.slash.fill").font(.system(size: 12))
            Text("\(name) muted").font(.system(size: 13)).lineLimit(1)
        }
        .foregroundColor(.white)
        .padding(.horizontal, 10).padding(.vertical, 4)
        .background(Color.black.opacity(0.35))
        .clipShape(RoundedRectangle(cornerRadius: 12))
    }
}

/// One round control: white when it's on (mute on, speaker on, camera on), see-through when off.
private struct CallKey: View {
    let icon: String
    let label: String
    let lit: Bool
    let action: () -> Void
    var body: some View {
        Button(action: action) {
            Image(systemName: icon).font(.system(size: 20)).foregroundColor(lit ? callBg : .white)
                .frame(width: 50, height: 50).background(lit ? Color.white : callKeyBg).clipShape(Circle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(label)
    }
}

/// "Call ended · 2:31", "No answer", "Declined": for a moment, then the call's screen goes.
struct CallEndedView: View {
    let session: MeetSession
    let reason: String
    @State private var endedAt = Date()

    var body: some View {
        let name = callPeerName(session)
        VStack(spacing: 0) {
            Avatar(name, 96)
            Text(name).font(.system(size: 24, weight: .semibold)).foregroundColor(.white)
                .multilineTextAlignment(.center).lineLimit(2).padding(.top, 18)
            Text(session.connectedAt.map { since in
                reason == "Call ended" ? "Call ended · \(callClock(Int(endedAt.timeIntervalSince(since))))" : reason
            } ?? reason)
                .font(.system(size: 16)).foregroundColor(callSub).multilineTextAlignment(.center).padding(.top, 6)
        }
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(callBackground.ignoresSafeArea())
        .contentShape(Rectangle())
        .onTapGesture { MeetHost.shared.close(session) }
        .task {
            try? await Task.sleep(nanoseconds: 1_800_000_000)
            MeetHost.shared.close(session)
        }
    }
}

/// The call goes on while the app is used: a green bar across the top, "Maya · 1:23 · Tap to
/// return". It sits above the app's screen (pushing it down), so it covers nothing.
struct CallBar: View {
    @ObservedObject var session: MeetSession
    let onExpand: () -> Void
    @State private var now = Date()
    private let clock = Timer.publish(every: 1, on: .main, in: .common).autoconnect()

    var body: some View {
        if case .ended = session.status {
            EmptyView()
        } else {
            Button(action: onExpand) {
                HStack(spacing: 0) {
                    Image(systemName: session.call == CALL_VIDEO ? "video.fill" : "phone.fill").font(.system(size: 14))
                        .padding(.trailing, 8)
                    Text(callPeerName(session)).font(.system(size: 14, weight: .semibold)).lineLimit(1)
                    Text(" · \(callLine(session, now))").font(.system(size: 14, weight: .semibold)).monospacedDigit()
                        .lineLimit(1).fixedSize()
                    if !session.mic {
                        Image(systemName: "mic.slash.fill").font(.system(size: 13)).padding(.leading, 6)
                            .accessibilityLabel("Muted")
                    }
                    Text("Tap to return").font(.system(size: 13)).foregroundColor(.white.opacity(0.9))
                        .lineLimit(1).fixedSize().padding(.leading, 12)
                }
                .foregroundColor(.white)
                .padding(.horizontal, 16).padding(.vertical, 9)
                .frame(maxWidth: .infinity)
                .background(callGreen.ignoresSafeArea(edges: .top))
            }
            .buttonStyle(.plain)
            .onReceive(clock) { now = $0 }
        }
    }
}
