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

/// The chat over the video: the last few messages, newest at the bottom.
private struct LiveChatList: View {
    let items: [LiveChat]
    var onTap: ((LiveChat) -> Void)? = nil

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            ForEach(items.suffix(6)) { m in
                HStack(spacing: 6) {
                    (Text(m.name).bold()
                        .foregroundColor(m.host ? Color(red: 1, green: 0.78, blue: 0.34) : Color(red: 0.6, green: 0.82, blue: 1))
                     + Text("  " + m.text).foregroundColor(m.state == .sending ? .white.opacity(0.7) : .white))
                        .font(.system(size: 14))
                    if m.state == .failed {
                        Text("not sent").font(.system(size: 11)).foregroundColor(Color(red: 1, green: 0.7, blue: 0.66))
                    }
                }
                .padding(.horizontal, 10).padding(.vertical, 5)
                .background(liveScrim).clipShape(RoundedRectangle(cornerRadius: 12))
                .onTapGesture { if !m.mine { onTap?(m) } }
            }
        }
        .frame(maxWidth: 320, alignment: .leading)
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(.horizontal, 12)
    }
}

/// "Say something…" with Send. `onSend` returns nil, or why the message can't go.
private struct LiveChatInput: View {
    let enabled: Bool
    let onSend: (String) -> String?
    @State private var text = ""
    @State private var problem: String?

    init(enabled: Bool, onSend: @escaping (String) -> String?) {
        self.enabled = enabled
        self.onSend = onSend
    }

    private var ready: Bool { enabled && !text.trimmingCharacters(in: .whitespaces).isEmpty }

    var body: some View {
        HStack(spacing: 4) {
            TextField("", text: $text, prompt: Text(problem ?? "Say something…")
                .foregroundColor(problem != nil ? Color(red: 1, green: 0.7, blue: 0.66) : .white.opacity(0.7)))
                .font(.system(size: 15)).foregroundColor(.white).tint(.white)
                .submitLabel(.send)
                .onSubmit(send)
                .disabled(!enabled)
                .onChange(of: text) { _, v in
                    if v.count > LIVE_CHAT_MAX_CHARS { text = String(v.prefix(LIVE_CHAT_MAX_CHARS)) }
                    if !v.isEmpty { problem = nil }
                }
            Button(action: send) {
                Image(systemName: "paperplane.fill").font(.system(size: 18))
                    .foregroundColor(ready ? .white : .white.opacity(0.4))
                    .frame(width: 40, height: 40)
            }
            .disabled(!ready)
            .accessibilityLabel("Send")
        }
        .padding(.leading, 14).padding(.trailing, 2)
        .frame(height: 44)
        .background(liveScrim).clipShape(Capsule())
    }

    private func send() {
        let t = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard enabled, !t.isEmpty else { return }
        problem = onSend(t)
        if problem == nil { text = "" }
    }
}

/// Full screen, or a floating window in the bottom-right corner that can be dragged and tapped.
/// The view it wraps is always the same one, so a camera or player is never restarted.
private struct LiveWindow: ViewModifier {
    let full: Bool
    let size: CGSize
    let onTap: () -> Void
    @State private var drag: CGSize = .zero
    @State private var dragStart: CGSize = .zero

    init(full: Bool, size: CGSize, onTap: @escaping () -> Void) {
        self.full = full
        self.size = size
        self.onTap = onTap
    }

    func body(content: Content) -> some View {
        content
            .frame(width: full ? nil : size.width, height: full ? nil : size.height)
            .frame(maxWidth: full ? .infinity : nil, maxHeight: full ? .infinity : nil)
            .clipShape(RoundedRectangle(cornerRadius: full ? 0 : 14))
            .contentShape(Rectangle())
            .offset(full ? .zero : drag)
            .padding(.trailing, full ? 0 : 12).padding(.bottom, full ? 0 : 110)
            .ignoresSafeArea(edges: full ? .all : [])
            .gesture(
                DragGesture()
                    .onChanged { v in
                        drag = CGSize(width: min(0, dragStart.width + v.translation.width),
                                      height: min(0, dragStart.height + v.translation.height))
                    }
                    .onEnded { _ in dragStart = drag },
                including: full ? .subviews : .all
            )
            .onTapGesture { if !full { onTap() } }
    }
}

/// The round dark button behind the shrink and close icons: readable over any picture.
private func liveRoundIcon(_ name: String, _ size: CGFloat = 20) -> some View {
    Image(systemName: name).font(.system(size: size, weight: .semibold)).foregroundColor(.white)
        .frame(width: 40, height: 40).background(liveScrim).clipShape(Circle())
}

/// Streaming: camera, chat, who's watching (with Remove), flip, mute, end. `full` false shrinks
/// it to a floating window over the app; the live keeps going.
struct LiveHostView: View {
    @ObservedObject var session: LiveSession
    let full: Bool
    let onMinimize: () -> Void
    let onExpand: () -> Void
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

    init(session: LiveSession, full: Bool, onMinimize: @escaping () -> Void, onExpand: @escaping () -> Void,
         onEnded: @escaping (LiveSummary) -> Void) {
        _session = ObservedObject(wrappedValue: session)
        self.full = full
        self.onMinimize = onMinimize
        self.onExpand = onExpand
        self.onEnded = onEnded
    }

    var body: some View {
        ZStack(alignment: .bottomTrailing) {
            if full { Color.black.ignoresSafeArea() }

            // The camera picture: full screen or the floating window, always this same view.
            ZStack {
                Color.black
                if cameraOk && cameras != 0 {
                    LiveCameraPreview(session: session.encoder.session)
                } else if full {
                    Text(cameraOk ? "This phone has no camera we can use" : "Camera permission is needed to go live")
                        .foregroundColor(.white).multilineTextAlignment(.center).padding(24)
                }
                if !full {
                    VStack(alignment: .leading) {
                        LivePill("LIVE")
                        Spacer()
                        HStack(spacing: 3) {
                            Image(systemName: "eye.fill").font(.system(size: 10))
                            Text("\(session.watching.count)").font(.system(size: 12, weight: .semibold))
                        }
                        .foregroundColor(.white).padding(.horizontal, 6).padding(.vertical, 2)
                        .background(liveScrim).clipShape(RoundedRectangle(cornerRadius: 6))
                    }
                    .padding(6)
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
                }
            }
            .modifier(LiveWindow(full: full, size: CGSize(width: 108, height: 192), onTap: onExpand))

            if full { controls }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomTrailing)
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
            let now = Date()
            let fresh = session.watching.filter { now.timeIntervalSince($0.value) < 15 }
            if fresh.count != session.watching.count { session.watching = fresh }
        }
        .task {
            // Chat and who's watching both arrive as notes with my mailbox reads (InboxSync):
            // twice a second here, so a message is on screen (and in the stream) within ~0.5 s.
            while !Task.isCancelled {
                let me = LiveMe.current
                if !me.tag.isEmpty { _ = await InboxSync.shared.fetch(me.tag, me.devicePub) }
                try? await Task.sleep(nanoseconds: 500_000_000)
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

    private var controls: some View {
        VStack(spacing: 0) {
            // top: shrink, LIVE + time, viewers, end
            HStack(spacing: 8) {
                Button(action: onMinimize) { liveRoundIcon("chevron.down") }.accessibilityLabel("Shrink")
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

            // bottom: chat (tap a message to remove who wrote it), the squad, then say / mute / flip
            LiveChatList(items: session.chat) { m in
                if let f = session.audience.first(where: { $0.identityPub == m.from }) { removing = f }
            }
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
            .padding(.top, 10)
            HStack(spacing: 8) {
                LiveChatInput(enabled: !ending) { session.say($0) }
                Button(action: {
                    muted.toggle()
                    session.encoder.muted = muted
                }) {
                    Image(systemName: muted ? "mic.slash.fill" : "mic.fill").font(.system(size: 18)).foregroundColor(.white)
                        .frame(width: 44, height: 44).background(liveScrim).clipShape(Circle())
                }
                .accessibilityLabel(muted ? "Unmute" : "Mute")
                if cameras > 1 {
                    Button(action: { session.encoder.flip() }) {
                        Image(systemName: "arrow.triangle.2.circlepath.camera.fill").font(.system(size: 18)).foregroundColor(.white)
                            .frame(width: 44, height: 44).background(liveScrim).clipShape(Circle())
                    }
                    .accessibilityLabel("Switch camera")
                }
            }
            .padding(.horizontal, 12).padding(.top, 10).padding(.bottom, 16)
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
            CATransaction.begin()
            CATransaction.setDisableActions(true) // follow the window's size at once, no animation
            player?.layer.frame = bounds
            CATransaction.commit()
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

/// Watching a friend's live, with its chat. `full` false: a floating window over the app.
struct LiveWatchView: View {
    let full: Bool
    let onMinimize: () -> Void
    let onExpand: () -> Void
    let onClose: () -> Void
    @StateObject private var watch: LiveWatch

    init(inv: LiveInvite, full: Bool, onMinimize: @escaping () -> Void, onExpand: @escaping () -> Void,
         onClose: @escaping () -> Void) {
        self.full = full
        self.onMinimize = onMinimize
        self.onExpand = onExpand
        self.onClose = onClose
        _watch = StateObject(wrappedValue: LiveWatch(inv))
    }

    private var over: Bool { watch.state == .ended || watch.state == .removed }

    var body: some View {
        let inv = watch.inv
        let miniW: CGFloat = 110
        let miniH = miniW / (watch.aspect ?? (9.0 / 16.0))
        ZStack(alignment: .bottomTrailing) {
            if full { Color.black.ignoresSafeArea() }

            // The picture: full screen or the floating window, always this same view (and player).
            ZStack(alignment: .topLeading) {
                LivePlayerSurface(watch: watch)
                if !full {
                    LivePill(over ? "ENDED" : "LIVE").padding(6)
                    Button(action: close) {
                        Image(systemName: "xmark").font(.system(size: 12, weight: .bold)).foregroundColor(.white)
                            .frame(width: 26, height: 26).background(liveScrim).clipShape(Circle())
                    }
                    .padding(5)
                    .frame(maxWidth: .infinity, alignment: .topTrailing)
                    .accessibilityLabel("Close")
                }
            }
            .modifier(LiveWindow(full: full, size: CGSize(width: miniW, height: miniH), onTap: onExpand))

            if full { controls(inv) }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomTrailing)
        .onAppear { UIApplication.shared.isIdleTimerDisabled = true }
        .onDisappear {
            UIApplication.shared.isIdleTimerDisabled = false
            watch.stop()
        }
        // Floating and over: it goes away by itself after a moment.
        .task(id: over && !full) {
            guard over && !full else { return }
            try? await Task.sleep(nanoseconds: 4_000_000_000)
            if !Task.isCancelled { close() }
        }
    }

    private func controls(_ inv: LiveInvite) -> some View {
        ZStack {
            VStack(alignment: .leading, spacing: 6) {
                HStack(spacing: 8) {
                    Button(action: onMinimize) { liveRoundIcon("chevron.down") }.accessibilityLabel("Shrink")
                    LivePill(watch.state == .live || watch.state == .connecting ? "LIVE" : "ENDED")
                    Text(inv.fromName).font(.system(size: 16, weight: .semibold)).foregroundColor(.white)
                    Spacer()
                    Button(action: close) { liveRoundIcon("xmark", 17) }.accessibilityLabel("Close")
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
                .padding(.horizontal, 8).padding(.vertical, 3).background(liveScrim).clipShape(RoundedRectangle(cornerRadius: 6))
                if !inv.title.isEmpty {
                    Text(inv.title).font(.system(size: 14)).foregroundColor(.white)
                        .padding(.horizontal, 12).padding(.vertical, 6).background(liveScrim).clipShape(RoundedRectangle(cornerRadius: 10))
                }
                Spacer()
                LiveChatList(items: watch.chat).padding(.horizontal, -12)
                LiveChatInput(enabled: watch.state == .live) { watch.say($0) }
                    .padding(.top, 10).padding(.bottom, 16)
            }
            .padding(.horizontal, 12).padding(.top, 8)

            if let message = status(inv) {
                Text(message).font(.system(size: 16)).foregroundColor(.white).multilineTextAlignment(.center)
                    .padding(.horizontal, 18).padding(.vertical, 12).background(liveScrim).clipShape(RoundedRectangle(cornerRadius: 12))
            }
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
