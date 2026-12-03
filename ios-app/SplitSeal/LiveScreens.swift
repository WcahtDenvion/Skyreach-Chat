import AVFoundation
import SwiftUI
import UIKit

// Squad live screens (mirror android-app/.../LiveScreens.kt): the "is live" banner, picking
// the squad, streaming, watching. The work itself is in Live.swift and LiveMedia.swift.

private let liveRed = Color(red: 0.89, green: 0.22, blue: 0.21)
private let liveGreen = Color(red: 0.25, green: 0.78, blue: 0.42)
private let liveScrim = Color.black.opacity(0.45)

struct LivePill: View {
    let text: String
    init(_ text: String) { self.text = text }
    var body: some View {
        Text(text).font(.system(size: 12, weight: .heavy)).foregroundColor(.white)
            .padding(.horizontal, 8).padding(.vertical, 4)
            .background(liveRed).clipShape(RoundedRectangle(cornerRadius: 5))
    }
}

private func liveClock(_ s: Int) -> String { String(format: "%d:%02d", s / 60, s % 60) }

/// "Maya is live" with a Watch button: on the chat list and inside the chat.
struct LiveBanner: View {
    let inv: LiveInvite
    let onWatch: () -> Void
    var body: some View {
        HStack(spacing: 12) {
            LivePill("LIVE")
            VStack(alignment: .leading, spacing: 2) {
                Text("\(inv.fromName) is live").font(.system(size: 15, weight: .semibold)).foregroundColor(.dvInk)
                Text(inv.title.isEmpty ? "Only you and their squad can watch" : inv.title)
                    .font(.system(size: 12)).foregroundColor(.dvSub).lineLimit(1)
            }
            Spacer(minLength: 8)
            Button(action: onWatch) {
                Text("Watch").font(.system(size: 14, weight: .semibold)).foregroundColor(.white)
                    .padding(.horizontal, 16).padding(.vertical, 8)
                    .background(liveRed).clipShape(Capsule())
            }
        }
        .padding(12)
        .background(Color(red: 1, green: 0.93, blue: 0.93))
        .clipShape(RoundedRectangle(cornerRadius: 14))
        .padding(.horizontal, 12).padding(.vertical, 6)
    }
}

/// Pick the squad and a title, then go live.
struct LiveSetupView: View {
    let friends: [LiveFriend]
    let onCancel: () -> Void
    let onStart: ([LiveFriend], String) -> Void
    @State private var picked: Set<String>
    @State private var title = ""

    init(friends: [LiveFriend], preselected: Set<String>, onCancel: @escaping () -> Void,
         onStart: @escaping ([LiveFriend], String) -> Void) {
        self.friends = friends
        self.onCancel = onCancel
        self.onStart = onStart
        _picked = State(initialValue: preselected)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 10) {
                Button(action: onCancel) { Image(systemName: "xmark").font(.system(size: 20, weight: .semibold)).foregroundColor(.dvInk) }
                Text("Go live").font(.system(size: 20, weight: .bold)).foregroundColor(.dvInk)
                Spacer()
            }
            .padding(.horizontal, 16).padding(.vertical, 12)

            TextField("What are you streaming?", text: $title)
                .font(.system(size: 16)).foregroundColor(.dvInk)
                .padding(14).background(Color(red: 0.945, green: 0.957, blue: 0.969))
                .clipShape(RoundedRectangle(cornerRadius: 12))
                .padding(.horizontal, 20)
                .onChange(of: title) { _, v in if v.count > 60 { title = String(v.prefix(60)) } }

            Text("WHO CAN WATCH").font(.system(size: 12, weight: .semibold)).foregroundColor(.dvSub)
                .padding(.horizontal, 20).padding(.top, 18).padding(.bottom, 6)

            ScrollView {
                LazyVStack(spacing: 0) {
                    ForEach(friends, id: \.identityPub) { f in
                        let on = picked.contains(f.identityPub)
                        HStack(spacing: 12) {
                            Avatar(f.name, 40)
                            Text(f.name).font(.system(size: 16)).foregroundColor(.dvInk)
                            Spacer()
                            Image(systemName: on ? "checkmark.circle.fill" : "circle")
                                .font(.system(size: 24)).foregroundColor(on ? .dvBlue : .dvSub)
                        }
                        .padding(.horizontal, 20).padding(.vertical, 10)
                        .contentShape(Rectangle())
                        .onTapGesture { if on { picked.remove(f.identityPub) } else { picked.insert(f.identityPub) } }
                    }
                }
            }

            VStack(spacing: 12) {
                HStack(alignment: .top, spacing: 6) {
                    Image(systemName: "lock.fill").font(.system(size: 12)).foregroundColor(.dvSub)
                    Text("Only the friends you pick can watch. Encrypted end to end: our servers can't see it.")
                        .font(.system(size: 12)).foregroundColor(.dvSub)
                }
                let ready = !picked.isEmpty
                Button(action: {
                    onStart(friends.filter { picked.contains($0.identityPub) }, title.trimmingCharacters(in: .whitespaces))
                }) {
                    Text(ready ? "Go live to \(picked.count) friend\(picked.count == 1 ? "" : "s")" : "Pick at least one friend")
                        .font(.system(size: 16, weight: .semibold)).foregroundColor(.white)
                        .frame(maxWidth: .infinity).padding(.vertical, 14)
                        .background(ready ? liveRed : Color.dvSub).clipShape(Capsule())
                }
                .disabled(!ready)
            }
            .padding(20)
        }
        .background(Color.white)
    }
}

/// The camera picture while streaming.
private struct LiveCameraPreview: UIViewRepresentable {
    let session: AVCaptureSession

    final class PreviewView: UIView {
        override class var layerClass: AnyClass { AVCaptureVideoPreviewLayer.self }
        var preview: AVCaptureVideoPreviewLayer { layer as! AVCaptureVideoPreviewLayer }
    }

    func makeUIView(context: Context) -> PreviewView {
        let v = PreviewView()
        v.backgroundColor = .black
        v.preview.session = session
        v.preview.videoGravity = .resizeAspectFill
        return v
    }

    func updateUIView(_ v: PreviewView, context: Context) {}
}

/// Streaming: camera, who's watching (with Remove), flip, mute, end.
struct LiveHostView: View {
    @ObservedObject var session: LiveSession
    let onEnded: (LiveSummary) -> Void
    @State private var startedAt = Date()
    @State private var elapsed = 0
    @State private var muted = false
    @State private var confirmEnd = false
    @State private var removing: LiveFriend?
    @State private var ending = false
    @State private var cameraOk = true
    @State private var cameras = -1
    @State private var started = false
    private let tick = Timer.publish(every: 1, on: .main, in: .common).autoconnect()

    init(session: LiveSession, onEnded: @escaping (LiveSummary) -> Void) {
        _session = ObservedObject(wrappedValue: session)
        self.onEnded = onEnded
    }

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            if cameraOk && cameras != 0 {
                LiveCameraPreview(session: session.encoder.session).ignoresSafeArea()
            } else {
                Text(cameraOk ? "This phone has no camera we can use" : "Camera permission is needed to go live")
                    .foregroundColor(.white).multilineTextAlignment(.center).padding(24)
            }

            VStack(spacing: 0) {
                // top: LIVE + time, viewers, end
                HStack(spacing: 8) {
                    LivePill(ending ? "ENDING" : "LIVE")
                    Text(liveClock(elapsed)).font(.system(size: 14, weight: .semibold)).foregroundColor(.white)
                        .padding(.horizontal, 8).padding(.vertical, 3).background(liveScrim).clipShape(RoundedRectangle(cornerRadius: 6))
                    HStack(spacing: 4) {
                        Image(systemName: "eye.fill").font(.system(size: 12))
                        Text("\(session.watching.count)").font(.system(size: 14, weight: .semibold))
                    }
                    .foregroundColor(.white)
                    .padding(.horizontal, 8).padding(.vertical, 3).background(liveScrim).clipShape(RoundedRectangle(cornerRadius: 6))
                    Spacer()
                    Button(action: { confirmEnd = true }) {
                        Text("End").font(.system(size: 15, weight: .semibold)).foregroundColor(.white)
                            .padding(.horizontal, 16).padding(.vertical, 7).background(liveRed).clipShape(Capsule())
                    }
                    .disabled(ending)
                }
                .padding(.horizontal, 12).padding(.top, 8)

                if let e = session.error {
                    Text(e).font(.system(size: 12)).foregroundColor(.white)
                        .padding(.horizontal, 10).padding(.vertical, 5)
                        .background(Color(red: 0.70, green: 0.15, blue: 0.12).opacity(0.8))
                        .clipShape(RoundedRectangle(cornerRadius: 8)).padding(.top, 10)
                }
                Spacer()

                // bottom: the squad (watching or not) with Remove, then mute + flip
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach(session.audience, id: \.identityPub) { f in
                            Button(action: { removing = f }) {
                                HStack(spacing: 6) {
                                    Circle().fill(session.watching[f.identityPub] != nil ? liveGreen : Color.dvSub).frame(width: 8, height: 8)
                                    Text(f.name).font(.system(size: 13)).foregroundColor(.white)
                                    Image(systemName: "xmark").font(.system(size: 11, weight: .semibold)).foregroundColor(.white.opacity(0.8))
                                }
                                .padding(.leading, 10).padding(.trailing, 12).padding(.vertical, 6)
                                .background(liveScrim).clipShape(Capsule())
                            }
                            .accessibilityLabel("Remove \(f.name)")
                        }
                    }
                    .padding(.horizontal, 12)
                }
                HStack(spacing: 24) {
                    Button(action: {
                        muted.toggle()
                        session.encoder.muted = muted
                    }) {
                        Image(systemName: muted ? "mic.slash.fill" : "mic.fill").font(.system(size: 20)).foregroundColor(.white)
                            .frame(width: 52, height: 52).background(liveScrim).clipShape(Circle())
                    }
                    .accessibilityLabel(muted ? "Unmute" : "Mute")
                    if cameras > 1 {
                        Button(action: { session.encoder.flip() }) {
                            Image(systemName: "arrow.triangle.2.circlepath.camera.fill").font(.system(size: 20)).foregroundColor(.white)
                                .frame(width: 52, height: 52).background(liveScrim).clipShape(Circle())
                        }
                        .accessibilityLabel("Switch camera")
                    }
                }
                .padding(.top, 16).padding(.bottom, 24)
            }
        }
        .onAppear {
            UIApplication.shared.isIdleTimerDisabled = true
            guard !started else { return }
            started = true
            AVCaptureDevice.requestAccess(for: .video) { cam in
                AVCaptureDevice.requestAccess(for: .audio) { mic in
                    DispatchQueue.main.async {
                        cameraOk = cam
                        session.start(mic: mic)
                    }
                }
            }
        }
        .onDisappear { UIApplication.shared.isIdleTimerDisabled = false }
        .onReceive(tick) { _ in
            elapsed = Int(Date().timeIntervalSince(startedAt))
            if cameras < 0 { cameras = session.encoder.cameras }
        }
        .task {
            // Who's watching: their notes arrive with my mailbox reads (InboxSync), every 2 s here.
            while !Task.isCancelled {
                let me = LiveMe.current
                if !me.tag.isEmpty { _ = await InboxSync.shared.fetch(me.tag, me.devicePub) }
                let now = Date()
                let fresh = session.watching.filter { now.timeIntervalSince($0.value) < 15 }
                if fresh.count != session.watching.count { session.watching = fresh }
                try? await Task.sleep(nanoseconds: 2_000_000_000)
            }
        }
        .alert("End your live?", isPresented: $confirmEnd) {
            Button("Keep going", role: .cancel) {}
            Button("End live", role: .destructive) { end() }
        } message: {
            Text("Your squad gets a message with its fingerprint, recorded on the WCAHT chain as proof.")
        }
        .alert("Remove \(removing?.name ?? "")?", isPresented: Binding(get: { removing != nil }, set: { if !$0 { removing = nil } })) {
            Button("Cancel", role: .cancel) { removing = nil }
            Button("Remove", role: .destructive) {
                if let f = removing { session.remove(f) }
                removing = nil
            }
        } message: {
            Text("They're locked out of this live right away: the key changes and their phone can't open anything after this.")
        }
    }

    private func end() {
        guard !ending else { return }
        ending = true
        let s = session
        Task.detached {
            let summary = s.end()
            await MainActor.run { onEnded(summary) }
        }
    }
}

/// Shows a LivePlayer's picture layer, and hands the player to the watch when it is on screen.
private struct LivePlayerSurface: UIViewRepresentable {
    let watch: LiveWatch

    final class Surface: UIView {
        var player: LivePlayer?
        override func layoutSubviews() {
            super.layoutSubviews()
            player?.layer.frame = bounds
        }
    }

    func makeUIView(context: Context) -> Surface {
        let v = Surface()
        v.backgroundColor = .black
        let p = LivePlayer()
        v.player = p
        v.layer.addSublayer(p.layer)
        watch.attach(p)
        return v
    }

    func updateUIView(_ v: Surface, context: Context) {}

    static func dismantleUIView(_ v: Surface, coordinator: ()) {
        v.player?.release()
        v.player = nil
    }
}

/// Watching a friend's live.
struct LiveWatchView: View {
    let onClose: () -> Void
    @StateObject private var watch: LiveWatch

    init(inv: LiveInvite, onClose: @escaping () -> Void) {
        self.onClose = onClose
        _watch = StateObject(wrappedValue: LiveWatch(inv))
    }

    var body: some View {
        let inv = watch.inv
        ZStack {
            Color.black.ignoresSafeArea()
            // One surface for the whole watch (its layer letterboxes the picture): swapping it
            // would start a new player and lose the stream until the next key frame.
            LivePlayerSurface(watch: watch)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .ignoresSafeArea()

            VStack(alignment: .leading, spacing: 6) {
                HStack(spacing: 8) {
                    LivePill(watch.state == .live || watch.state == .connecting ? "LIVE" : "ENDED")
                    Text(inv.fromName).font(.system(size: 16, weight: .semibold)).foregroundColor(.white)
                    Spacer()
                    Button(action: close) {
                        Image(systemName: "xmark").font(.system(size: 20, weight: .semibold)).foregroundColor(.white)
                            .frame(width: 44, height: 44)
                    }
                    .accessibilityLabel("Close")
                }
                HStack(spacing: 4) {
                    Image(systemName: watch.verified ? "checkmark.seal.fill" : "exclamationmark.triangle.fill")
                        .font(.system(size: 13)).foregroundColor(watch.verified ? liveGreen : .orange)
                    Text(watch.verified ? "Signed by \(inv.fromName)" : "Couldn't verify all of it")
                        .font(.system(size: 12)).foregroundColor(.white)
                    if watch.state == .live && (0...60_000).contains(watch.delayMs) {
                        Text(String(format: "  ·  %.1f s behind", Double(watch.delayMs) / 1000))
                            .font(.system(size: 12)).foregroundColor(.white.opacity(0.8))
                    }
                }
                if !inv.title.isEmpty {
                    Text(inv.title).font(.system(size: 13)).foregroundColor(.white.opacity(0.9))
                }
                Spacer()
            }
            .padding(.horizontal, 12).padding(.top, 8)

            if let message = status(inv) {
                Text(message).font(.system(size: 16)).foregroundColor(.white).multilineTextAlignment(.center).padding(24)
            }
        }
        .onAppear { UIApplication.shared.isIdleTimerDisabled = true }
        .onDisappear {
            UIApplication.shared.isIdleTimerDisabled = false
            watch.stop()
        }
    }

    private func status(_ inv: LiveInvite) -> String? {
        switch watch.state {
        case .connecting: return "Joining \(inv.fromName)'s live…"
        case .removed: return "You were removed from this live"
        case .ended: return "\(inv.fromName)'s live has ended"
        case .live: return nil
        }
    }

    private func close() {
        watch.stop()
        onClose()
    }
}
