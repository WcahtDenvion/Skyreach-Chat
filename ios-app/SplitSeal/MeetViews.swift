import AVFoundation
import QuickLook
import PhotosUI
import SwiftUI
import UIKit
import UniformTypeIdentifiers
import WebRTC

// Denvion Meet screens (mirror android-app/.../MeetScreens.kt): starting a meeting (the Meeting
// side of the Go live screen), the invite card, the meeting itself (everyone's picture, my
// controls, chat, people, invite), and the pill while the app is used underneath. The work itself
// is in Meet.swift.

private let meetBg = Color(hex: 0x0F1318)
private let tileBg = Color(hex: 0x1E242C)
private let meetSub = Color(hex: 0x9AA5B1)
private let meetBlue = Color(hex: 0x2F9BF0)
private let joinGreen = Color(hex: 0x2FB463)
private let meetRed = Color(red: 0.89, green: 0.22, blue: 0.21)
private let handYellow = Color(hex: 0xFFC233)
private let fieldBg = Color(hex: 0xF1F4F7)

/// Reactions offered in a meeting.
private let REACTIONS = ["👍", "❤️", "😂", "👏", "🎉", "😮"]
/// A reaction stays on the tile this long.
private let REACTION_S: TimeInterval = 3

private func meetClock(_ s: Int) -> String {
    s >= 3600 ? String(format: "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) : String(format: "%d:%02d", s / 60, s % 60)
}

// ───────────────────────────── starting one ─────────────────────────────────────

/// "Go live" or "Meeting": the two things the Go live button starts, side by side at the top.
struct LiveMeetToggle: View {
    let meeting: Bool
    let onLive: () -> Void
    let onMeeting: () -> Void
    var body: some View {
        HStack(spacing: 0) {
            segment("Go live", !meeting, onLive)
            segment("Meeting", meeting, onMeeting)
        }
        .padding(3).background(fieldBg).clipShape(RoundedRectangle(cornerRadius: 20))
    }

    private func segment(_ text: String, _ on: Bool, _ action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(text).font(.system(size: 15, weight: .semibold)).foregroundColor(on ? .dvInk : .dvSub)
                .padding(.horizontal, 16).padding(.vertical, 7)
                .background(on ? Color.white : Color.clear).clipShape(RoundedRectangle(cornerRadius: 17))
        }
        .buttonStyle(.plain)
    }
}

/// A name (optional) and who to invite, then start the meeting. Nobody picked is fine: invite later.
struct MeetSetupView: View {
    /// Who can be invited: my contacts, or the group's members when it came from a group.
    let friends: [LiveFriend]
    /// Opened from a group: invite its members (all picked, as many as a meeting holds).
    let group: LiveGroup?
    let onCancel: () -> Void
    let onLive: () -> Void
    let onStart: ([LiveFriend], String) -> Void
    @State private var picked: Set<String>
    @State private var title = ""

    init(friends: [LiveFriend], preselected: Set<String>, group: LiveGroup? = nil, onCancel: @escaping () -> Void,
         onLive: @escaping () -> Void, onStart: @escaping ([LiveFriend], String) -> Void) {
        self.friends = group?.members ?? friends
        self.group = group
        self.onCancel = onCancel
        self.onLive = onLive
        self.onStart = onStart
        _picked = State(initialValue: Set(preselected.prefix(MEET_MAX_PEOPLE - 1)))
    }

    private func startLabel(_ squad: [LiveFriend]) -> String {
        if squad.isEmpty { return "Start meeting" }
        if let group, squad.count == friends.count { return "Start meeting with \(group.name)" }
        return "Start meeting with \(squad.count)"
    }

    var body: some View {
        let room = MEET_MAX_PEOPLE - 1
        let squad = friends.filter { picked.contains($0.identityPub) }
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 10) {
                Button(action: onCancel) { Image(systemName: "xmark").font(.system(size: 20, weight: .semibold)).foregroundColor(.dvInk) }
                    .accessibilityLabel("Cancel")
                LiveMeetToggle(meeting: true, onLive: onLive, onMeeting: {})
                Spacer()
            }
            .padding(.horizontal, 16).padding(.vertical, 12)

            TextField("Meeting name (optional)", text: $title)
                .font(.system(size: 16)).foregroundColor(.dvInk)
                .padding(14).background(fieldBg).clipShape(RoundedRectangle(cornerRadius: 12))
                .padding(.horizontal, 20)
                .onChange(of: title) { _, v in if v.count > 60 { title = String(v.prefix(60)) } }

            Text(group.map { "INVITE · EVERYONE IN “\($0.name.uppercased())”" } ?? "INVITE")
                .font(.system(size: 12, weight: .semibold)).foregroundColor(.dvSub).lineLimit(1)
                .padding(.horizontal, 20).padding(.top, 18).padding(.bottom, 4)
            if group != nil && friends.count > room {
                Text("A meeting holds \(MEET_MAX_PEOPLE) people: the first \(room) are picked.")
                    .font(.system(size: 13)).foregroundColor(.dvSub).padding(.horizontal, 20).padding(.top, 4)
            }
            if friends.isEmpty {
                Text("No contacts yet. Start it and share later, once you've added someone.")
                    .font(.system(size: 13)).foregroundColor(.dvSub).padding(.horizontal, 20).padding(.top, 4)
            }
            ScrollView {
                LazyVStack(spacing: 0) {
                    ForEach(friends, id: \.identityPub) { f in
                        let on = picked.contains(f.identityPub)
                        let full = !on && picked.count >= room
                        HStack(spacing: 12) {
                            Avatar(f.name, 40)
                            Text(f.name).font(.system(size: 16)).foregroundColor(full ? .dvSub : .dvInk).lineLimit(1)
                            Spacer()
                            Image(systemName: on ? "checkmark.circle.fill" : "circle")
                                .font(.system(size: 24)).foregroundColor(on ? meetBlue : .dvSub)
                        }
                        .padding(.horizontal, 20).padding(.vertical, 10)
                        .contentShape(Rectangle())
                        .onTapGesture {
                            if on { picked.remove(f.identityPub) } else if !full { picked.insert(f.identityPub) }
                        }
                    }
                }
            }
            .padding(.top, 6)

            VStack(spacing: 12) {
                HStack(alignment: .top, spacing: 6) {
                    Image(systemName: "lock.fill").font(.system(size: 12)).foregroundColor(.dvSub)
                    Text("Only the people invited can join, up to \(MEET_MAX_PEOPLE). Voices, video and chat are encrypted end to end: our servers pass them on but can't see or hear them.")
                        .font(.system(size: 12)).foregroundColor(.dvSub)
                }
                Button(action: { onStart(squad, title.trimmingCharacters(in: .whitespaces)) }) {
                    Text(startLabel(squad))
                        .font(.system(size: 16, weight: .semibold)).foregroundColor(.white)
                        .frame(maxWidth: .infinity).padding(.vertical, 14)
                        .background(meetBlue).clipShape(Capsule())
                }
            }
            .padding(20)
        }
        .background(Color.white)
    }
}

/// "Maya invited you to a meeting": Join, or Not now (it stays in the row at the top of Chats to join later).
struct MeetInviteCard: View {
    let inv: MeetInvite
    let onJoin: () -> Void
    let onDismiss: () -> Void
    var body: some View {
        HStack(spacing: 12) {
            Avatar(inv.fromName, 44)
            VStack(alignment: .leading, spacing: 2) {
                Text("\(inv.fromName) invited you to a meeting").font(.system(size: 15, weight: .semibold)).foregroundColor(.dvInk).lineLimit(2)
                Text(inv.title.isEmpty ? "Video meeting · encrypted end to end" : inv.title)
                    .font(.system(size: 12)).foregroundColor(.dvSub).lineLimit(1)
            }
            Spacer(minLength: 4)
            Button(action: onDismiss) {
                Text("Not now").font(.system(size: 14)).foregroundColor(.dvSub).padding(.horizontal, 8).padding(.vertical, 6)
            }
            .buttonStyle(.plain)
            Button(action: onJoin) {
                Text("Join").font(.system(size: 14, weight: .semibold)).foregroundColor(.white)
                    .padding(.horizontal, 16).padding(.vertical, 7).background(joinGreen).clipShape(Capsule())
            }
            .buttonStyle(.plain)
        }
        .padding(.horizontal, 14).padding(.vertical, 12)
        .background(Color.white).clipShape(RoundedRectangle(cornerRadius: 18))
        .shadow(color: .black.opacity(0.18), radius: 12, y: 4)
        .padding(.horizontal, 12)
    }
}

/// A joinable meeting in the "who is live" row: a blue ring with a camera tag.
struct MeetRingAvatar: View {
    let name: String
    let size: CGFloat
    var body: some View {
        ZStack(alignment: .bottom) {
            Avatar(name, size - 10)
                .frame(width: size, height: size)
                .overlay(Circle().strokeBorder(LinearGradient(colors: [Color(hex: 0x2F9BF0), Color(hex: 0x2FB4A0)],
                                                              startPoint: .topLeading, endPoint: .bottomTrailing), lineWidth: 2))
            Image(systemName: "video.fill").font(.system(size: 8, weight: .bold)).foregroundColor(.white)
                .padding(.horizontal, 6).padding(.vertical, 2)
                .background(meetBlue).clipShape(RoundedRectangle(cornerRadius: 4))
                .padding(2).background(Color.white).clipShape(RoundedRectangle(cornerRadius: 5))
                .offset(y: 8)
        }
    }
}

// ───────────────────────────── in the meeting ─────────────────────────────────────

/// The meeting: everyone's picture, my controls, chat and people. Full screen, or a small pill at
/// the top while the app is used underneath (`full` false).
struct MeetView: View {
    @ObservedObject var session: MeetSession
    let full: Bool
    let onMinimize: () -> Void
    let onExpand: () -> Void
    @State private var toast: String?

    var body: some View {
        ZStack(alignment: .top) {
            if session.isCall {
                // a call (CallViews.swift): minimised, its bar is over the app (ContentView), not here
                if case .ended(let reason) = session.status {
                    if let reason { CallEndedView(session: session, reason: reason) }
                } else if full {
                    CallFullView(session: session, onMinimize: onMinimize)
                }
            } else if case .ended(let reason) = session.status {
                if let reason { MeetEndedView(reason: reason) { MeetHost.shared.close(session) } }
            } else if full {
                MeetFullView(session: session, onMinimize: onMinimize)
            } else {
                MeetPill(session: session, onExpand: onExpand)
            }
            if let t = toast {
                Text(t).font(.system(size: 14, weight: .semibold)).foregroundColor(.white).multilineTextAlignment(.center)
                    .padding(.horizontal, 16).padding(.vertical, 10)
                    .background(Color.black.opacity(0.8)).clipShape(Capsule())
                    .padding(.top, full ? 90 : 96).padding(.horizontal, 24)
                    .allowsHitTesting(false)
            }
        }
        .task { await askAndBegin() }
        .onChange(of: session.notice) { _, n in
            guard let n else { return }
            session.clearNotice()
            toast = n
            Task {
                try? await Task.sleep(nanoseconds: 3_500_000_000)
                if toast == n { toast = nil }
            }
        }
    }

    /// The camera and the microphone, asked for once; then the meeting starts with what was allowed.
    /// A voice call asks only for the microphone (the camera, if already allowed, can be turned on).
    private func askAndBegin() async {
        let cam: Bool
        if session.call == CALL_VOICE {
            cam = AVCaptureDevice.authorizationStatus(for: .video) == .authorized
        } else {
            cam = await allowed(.video)
        }
        let mic = await allowed(.audio)
        session.begin(micOk: mic, camOk: cam)
    }

    private func allowed(_ type: AVMediaType) async -> Bool {
        switch AVCaptureDevice.authorizationStatus(for: type) {
        case .authorized: return true
        case .notDetermined: return await AVCaptureDevice.requestAccess(for: type)
        default: return false
        }
    }
}

private struct MeetEndedView: View {
    let reason: String
    let onClose: () -> Void
    var body: some View {
        VStack(spacing: 0) {
            Spacer()
            Image(systemName: "phone.down.fill").font(.system(size: 40)).foregroundColor(meetSub)
            Text(reason).font(.system(size: 18, weight: .semibold)).foregroundColor(.white).multilineTextAlignment(.center)
                .padding(.top, 16)
            Button(action: onClose) {
                Text("Close").font(.system(size: 16, weight: .semibold)).foregroundColor(.dvInk)
                    .padding(.horizontal, 36).padding(.vertical, 12).background(Color.white).clipShape(Capsule())
            }
            .padding(.top, 28)
            Spacer()
        }
        .padding(32)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(meetBg.ignoresSafeArea())
    }
}

/// Minimised: a small pill at the top; tap to go back in.
private struct MeetPill: View {
    @ObservedObject var session: MeetSession
    let onExpand: () -> Void
    var body: some View {
        HStack {
            Spacer()
            Button(action: onExpand) {
                HStack(spacing: 8) {
                    Circle().fill(joinGreen).frame(width: 8, height: 8)
                    Text("Meeting · \(max(1, session.people.count))").font(.system(size: 14, weight: .semibold)).foregroundColor(.white)
                    if session.recording != nil || session.recordedBy != nil { RecBadge(time: nil) }
                    if !session.mic {
                        Image(systemName: "mic.slash.fill").font(.system(size: 13)).foregroundColor(meetSub)
                    }
                }
                .padding(.horizontal, 14).padding(.vertical, 9)
                .background(meetBg).clipShape(Capsule())
                .shadow(color: .black.opacity(0.25), radius: 8, y: 3)
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Back to the meeting")
        }
        .padding(.top, 6).padding(.trailing, 12)
    }
}

/// Red for "recording" on the dark meeting screen.
private let recRed = Color(hex: 0xFF4D4F)

/// "● REC", and how long when it's my recording.
private struct RecBadge: View {
    let time: String?
    var body: some View {
        HStack(spacing: 4) {
            Circle().fill(recRed).frame(width: 7, height: 7)
            Text(time.map { "REC \($0)" } ?? "REC").font(.system(size: 12, weight: .bold)).foregroundColor(recRed)
                .monospacedDigit().lineLimit(1).fixedSize()
        }
    }
}

/// Record: a red dot in a white ring; while recording, a red square (stop).
private struct RecordGlyph: View {
    let recording: Bool
    var body: some View {
        ZStack {
            Circle().stroke(Color.white, lineWidth: 2).frame(width: 22, height: 22)
            if recording {
                RoundedRectangle(cornerRadius: 2).fill(recRed).frame(width: 9, height: 9)
            } else {
                Circle().fill(recRed).frame(width: 11, height: 11)
            }
        }
    }
}

/// A finished meeting recording (owner 2026-12-15: "add option to record and save option too"):
/// Save to Photos, Share, or Delete. It shows over everything while one waits, in the meeting or
/// after it. "Later" keeps it in the app; the card comes back when the app next starts, so a
/// recording is never lost unseen.
struct MeetRecordingPrompt: View {
    @ObservedObject private var store = MeetRecordings.shared
    @State private var later: Set<URL> = []
    @State private var about: [URL: String] = [:]
    @State private var saving = false
    @State private var confirmDelete = false
    @State private var toast: String?

    var body: some View {
        ZStack {
            if let f = store.waiting.first(where: { !later.contains($0) }) {
                Color.black.opacity(0.45).ignoresSafeArea()
                VStack(alignment: .leading, spacing: 0) {
                    Text("Meeting recording").font(.system(size: 20, weight: .semibold)).foregroundColor(.dvInk)
                    Text(f.deletingPathExtension().lastPathComponent).font(.system(size: 15, weight: .semibold)).foregroundColor(.dvInk)
                        .padding(.top, 12)
                    if let a = about[f] {
                        Text(a).font(.system(size: 13)).foregroundColor(.secondary).padding(.top, 2)
                    }
                    Divider().padding(.vertical, 10)
                    if saving {
                        HStack(spacing: 12) {
                            ProgressView()
                            Text("Saving to Photos…").font(.system(size: 16)).foregroundColor(.dvInk)
                        }
                        .padding(.vertical, 12)
                    } else {
                        Button(action: { save(f) }) { row("Save to Photos", "square.and.arrow.down", .dvInk) }
                        ShareLink(item: f) { row("Share", "square.and.arrow.up", .dvInk) }
                        Button(action: { confirmDelete = true }) { row("Delete", "trash", .red) }
                    }
                    HStack {
                        Spacer()
                        Button("Later") { later.insert(f) }.font(.system(size: 16, weight: .semibold)).disabled(saving)
                    }
                    .padding(.top, 10)
                }
                .padding(22)
                .background(Color(.systemBackground))
                .clipShape(RoundedRectangle(cornerRadius: 22))
                .padding(.horizontal, 28)
                .task(id: f) { about[f] = await MeetRecordings.describe(f) }
                .alert("Delete this recording?", isPresented: $confirmDelete) {
                    Button("Delete", role: .destructive) { store.forget(f) }
                    Button("Cancel", role: .cancel) {}
                } message: {
                    Text("It's only on this phone, so it can't be brought back.")
                }
            }
            if let t = toast {
                VStack {
                    Spacer()
                    Text(t).font(.system(size: 14, weight: .semibold)).foregroundColor(.white).multilineTextAlignment(.center)
                        .padding(.horizontal, 16).padding(.vertical, 10)
                        .background(Color.black.opacity(0.8)).clipShape(Capsule())
                        .padding(.bottom, 110).padding(.horizontal, 24)
                }
                .allowsHitTesting(false)
            }
        }
        .onAppear { store.scan() }
    }

    private func row(_ title: String, _ icon: String, _ color: Color) -> some View {
        HStack(spacing: 14) {
            Image(systemName: icon).font(.system(size: 18)).frame(width: 24)
            Text(title).font(.system(size: 16))
            Spacer()
        }
        .foregroundColor(color)
        .padding(.vertical, 11)
        .contentShape(Rectangle())
    }

    private func save(_ f: URL) {
        saving = true
        Task {
            let why = await saveShownToPhotos(f, ShowMeta(id: "", kind: .video, mime: "video/mp4", name: f.lastPathComponent,
                                                          size: 0, save: true, pieces: []))
            saving = false
            let inGroup = RoomFiles.has(f.path)
            if why == nil { store.saved(f) }
            let t = why ?? (inGroup ? "Saved to Photos, and kept in the group's folder" : "Saved to Photos")
            toast = t
            try? await Task.sleep(nanoseconds: 3_000_000_000)
            if toast == t { toast = nil }
        }
    }
}

/// How long a chat message shows above the controls.
private let CHAT_TICKER_S: TimeInterval = 6

/// The chat bar's small pictures, decoded once (the bar redraws twice a second).
private enum TickerThumbs {
    static let cache = NSCache<NSString, UIImage>()
}

private enum MeetSheet: String, Identifiable {
    case chat, people, invite
    var id: String { rawValue }
}

private struct MeetFullView: View {
    @ObservedObject var session: MeetSession
    let onMinimize: () -> Void
    @State private var now = Date()
    @State private var sheet: MeetSheet?
    @State private var reacting = false
    @State private var confirmLeave = false
    @State private var removing: MeetPerson?
    /// Someone the host tapped: mute them, or remove them.
    @State private var acting: MeetPerson?
    // The host's Present: the sheet of what to show, then the system's pickers.
    @State private var presentOpen = false
    @State private var picking = false
    @State private var pickVideo = false
    @State private var picked: PhotosPickerItem?
    @State private var pickingDoc = false
    @State private var confirmRecord = false
    private let tick = Timer.publish(every: 0.5, on: .main, in: .common).autoconnect()

    var body: some View {
        let people = session.people
        // Until the node's roster arrives, I'm the only one I know of.
        let me = people.first { $0.me } ?? MeetPerson(id: session.myId, name: "You", host: session.isHost, mic: session.mic,
                                                       cam: session.cam, hand: session.hand, me: true)
        let others = people.filter { !$0.me }
        // Who presents (the host; me, if I do): the top three quarters show it, everyone else underneath.
        // (the host's document on this phone keeps the stage up through a reconnect's roster without them)
        let presenter: MeetPerson? = session.presenting != nil ? me
            : (others.first(where: { !$0.share.isEmpty }) ?? (session.deckView != nil ? others.first(where: { $0.host }) : nil))
        VStack(spacing: 0) {
            header(people)
            Group {
                if let presenter {
                    stage(presenter, me, others)
                } else {
                    ZStack(alignment: .bottomTrailing) {
                        if others.isEmpty {
                            tile(me, others)
                            waiting.frame(maxWidth: .infinity, maxHeight: .infinity)
                        } else if others.count == 1 {
                            tile(others[0], others)
                            tile(me, others, overlay: true).frame(width: 104, height: 156).padding(10)
                        } else if people.count <= 6 {
                            let cols = people.count <= 2 ? 1 : 2
                            let all = others + [me]
                            VStack(spacing: 6) {
                                ForEach(Array(stride(from: 0, to: all.count, by: cols)), id: \.self) { start in
                                    HStack(spacing: 6) {
                                        ForEach(all[start..<min(start + cols, all.count)]) { p in tile(p, others) }
                                    }
                                }
                            }
                        } else {
                            ScrollView {
                                LazyVGrid(columns: [GridItem(.flexible(), spacing: 6), GridItem(.flexible(), spacing: 6)], spacing: 6) {
                                    ForEach(others + [me]) { p in tile(p, others).frame(height: 210) }
                                }
                            }
                        }
                    }
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .padding(.horizontal, 8).padding(.vertical, 6)
            // A new chat message shows above the controls, on everyone's screen, for a few seconds
            // (owner 2026-12-06); a tap opens the chat.
            .overlay(alignment: .bottomLeading) { chatTicker }

            if reacting {
                HStack(spacing: 0) {
                    ForEach(REACTIONS, id: \.self) { e in
                        Button(action: { session.react(e); reacting = false }) { Text(e).font(.system(size: 28)).padding(6) }
                            .buttonStyle(.plain)
                    }
                }
                .padding(.horizontal, 8).padding(.vertical, 4).background(tileBg).clipShape(Capsule())
                .padding(.bottom, 6)
            }
            controls(others)
        }
        .background(meetBg.ignoresSafeArea())
        // the host's Present: slides up from the bottom
        .overlay(alignment: .bottom) {
            ZStack(alignment: .bottom) {
                if presentOpen {
                    Color.black.opacity(0.6).ignoresSafeArea()
                        .onTapGesture { presentOpen = false }
                        .transition(.opacity)
                    MeetPresentSheet(presenting: session.presenting, onPick: { present($0) }, onStop: {
                        presentOpen = false
                        session.stopPresenting()
                    }, onClose: { presentOpen = false })
                    .transition(.move(edge: .bottom))
                }
            }
            .ignoresSafeArea(edges: .bottom)
            .animation(.spring(response: 0.38, dampingFraction: 0.84), value: presentOpen)
        }
        .photosPicker(isPresented: $picking, selection: $picked, matching: pickVideo ? .videos : .images)
        .onChange(of: picked) { _, item in
            guard let item else { return }
            picked = nil
            let video = pickVideo
            Task {
                if video {
                    if let movie = try? await item.loadTransferable(type: PickedMovie.self) {
                        session.presentVideo(movie.url, name: "Video")
                    } else {
                        session.notice = "That video couldn't be opened"
                    }
                } else if let data = try? await item.loadTransferable(type: Data.self) {
                    session.presentPhoto(data, name: "Photo")
                } else {
                    session.notice = "That photo couldn't be opened"
                }
            }
        }
        .fileImporter(isPresented: $pickingDoc, allowedContentTypes: [.pdf, .presentation]) { result in
            guard case .success(let url) = result else { return }
            guard url.pathExtension.lowercased() == "pdf" else {
                session.notice = "PowerPoint and Word files don't open here yet: save it as a PDF and present that"
                return
            }
            // a copy of our own: the picked file is only ours while it's being opened
            let scoped = url.startAccessingSecurityScopedResource()
            defer { if scoped { url.stopAccessingSecurityScopedResource() } }
            let copy = FileManager.default.temporaryDirectory.appendingPathComponent("present-\(UUID().uuidString).pdf")
            do {
                try FileManager.default.copyItem(at: url, to: copy)
                session.presentDoc(copy, name: url.lastPathComponent)
            } catch {
                session.notice = "That document couldn't be opened"
            }
        }
        .onReceive(tick) { now = $0 }
        // a video meeting keeps the screen on
        .onAppear { UIApplication.shared.isIdleTimerDisabled = true }
        .onDisappear { UIApplication.shared.isIdleTimerDisabled = false }
        .sheet(item: $sheet) { s in
            switch s {
            case .chat: MeetChatSheet(session: session)
            case .people:
                MeetPeopleSheet(session: session, onInvite: { sheet = .invite }, onRemove: { p in
                    sheet = nil
                    // the question comes once the sheet has gone
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.45) { removing = p }
                })
            case .invite: MeetInviteSheet(session: session) { sheet = nil }
            }
        }
        .alert("Record this meeting?", isPresented: $confirmRecord) {
            Button("Start recording") { session.startRecording() }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("Everyone in the meeting sees that it's being recorded. The recording stays on this phone until you save it, share it or delete it.")
        }
        .alert("Leave the meeting?", isPresented: $confirmLeave) {
            Button("End for everyone", role: .destructive) { session.leave(endForAll: true) }
            Button("Leave") { session.leave() }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("End it for everyone, or leave and let the others carry on without you.")
        }
        .confirmationDialog(acting?.name ?? "", isPresented: Binding(get: { acting != nil }, set: { if !$0 { acting = nil } }),
                            titleVisibility: .visible) {
            if let tapped = acting {
                let p = session.people.first(where: { $0.id == tapped.id }) ?? tapped
                if p.mic {
                    Button("Mute") { session.mute(p.id); acting = nil }
                }
                Button("Remove from the meeting", role: .destructive) {
                    acting = nil
                    // one question at a time: the confirm comes once this menu has gone
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) { removing = p }
                }
            }
            Button("Cancel", role: .cancel) { acting = nil }
        }
        .alert(removing.map { "Remove \($0.name)?" } ?? "", isPresented: Binding(get: { removing != nil }, set: { if !$0 { removing = nil } })) {
            Button("Remove", role: .destructive) {
                if let p = removing { session.remove(p.id) }
                removing = nil
            }
            Button("Cancel", role: .cancel) { removing = nil }
        } message: {
            Text("They leave the meeting at once and can't come back into it.")
        }
    }

    // top: minimise, name and time, flip camera, people
    private func header(_ people: [MeetPerson]) -> some View {
        HStack(spacing: 4) {
            Button(action: onMinimize) {
                Image(systemName: "chevron.down").font(.system(size: 18, weight: .semibold)).foregroundColor(.white).frame(width: 44, height: 44)
            }
            .accessibilityLabel("Minimise")
            VStack(alignment: .leading, spacing: 2) {
                Text(session.title.isEmpty ? (session.isHost ? "Your meeting" : "\(session.hostName)'s meeting") : session.title)
                    .font(.system(size: 16, weight: .semibold)).foregroundColor(.white).lineLimit(1)
                HStack(spacing: 4) {
                    Image(systemName: "lock.fill").font(.system(size: 10)).foregroundColor(meetSub)
                    Text(statusText).font(.system(size: 12)).foregroundColor(meetSub).monospacedDigit()
                    // recorded: everyone sees it (the host also how long)
                    if session.recording != nil || session.recordedBy != nil {
                        RecBadge(time: session.recording.map { meetClock(max(0, Int(now.timeIntervalSince($0)))) })
                            .padding(.leading, 4)
                    }
                }
            }
            Spacer()
            // the host: everyone else muted in one tap (while presenting, say)
            if session.isHost && people.contains(where: { !$0.me && $0.mic }) {
                Button(action: { session.muteAll() }) {
                    Text("Mute all").font(.system(size: 13, weight: .semibold)).foregroundColor(.white)
                        .padding(.horizontal, 12).padding(.vertical, 7).background(tileBg).clipShape(Capsule())
                }
                .buttonStyle(.plain)
            }
            // the host records the meeting (owner 2026-12-15); while it records, the same place stops it
            if session.isHost {
                Button(action: { if session.recording != nil { session.stopRecording() } else { confirmRecord = true } }) {
                    RecordGlyph(recording: session.recording != nil).frame(width: 44, height: 44)
                }
                .accessibilityLabel(session.recording != nil ? "Stop recording" : "Record the meeting")
            }
            if session.cam && session.localVideo != nil {
                Button(action: { session.flipCamera() }) {
                    Image(systemName: "arrow.triangle.2.circlepath.camera").font(.system(size: 18)).foregroundColor(.white).frame(width: 44, height: 44)
                }
                .accessibilityLabel("Switch camera")
            }
            Button(action: { sheet = .people }) {
                ZStack(alignment: .topTrailing) {
                    Image(systemName: "person.2.fill").font(.system(size: 17)).foregroundColor(.white).frame(width: 44, height: 44)
                    if people.count > 1 {
                        Text("\(people.count)").font(.system(size: 10, weight: .bold)).foregroundColor(.white)
                            .padding(.horizontal, 5).padding(.vertical, 1).background(meetBlue).clipShape(Capsule())
                            .offset(x: -2, y: 6)
                    }
                }
            }
            .accessibilityLabel("People")
        }
        .padding(.horizontal, 4).padding(.top, 4)
    }

    private var statusText: String {
        switch session.status {
        case .connecting: return "Joining…"
        case .reconnecting: return "Reconnecting…"
        default: return meetClock(max(0, Int(now.timeIntervalSince(session.startedAt))))
        }
    }

    private var waiting: some View {
        VStack(spacing: 12) {
            Text("Waiting for others to join").font(.system(size: 15, weight: .semibold)).foregroundColor(.white)
            Button(action: { sheet = .invite }) {
                HStack(spacing: 6) {
                    Image(systemName: "person.badge.plus").font(.system(size: 15))
                    Text("Invite people").font(.system(size: 14, weight: .semibold))
                }
                .foregroundColor(.dvInk).padding(.horizontal, 16).padding(.vertical, 8).background(Color.white).clipShape(Capsule())
            }
            .buttonStyle(.plain)
        }
        .padding(.horizontal, 22).padding(.vertical, 16)
        .background(meetBg.opacity(0.7)).clipShape(RoundedRectangle(cornerRadius: 16))
    }

    /// What is presented, big on top; everyone in a slim row underneath (owner 12-05: the row a third
    /// smaller than a quarter, so 17.5 % of the height, the rest for what is shown). As on Android.
    private func stage(_ presenter: MeetPerson, _ me: MeetPerson, _ others: [MeetPerson]) -> some View {
        GeometryReader { geo in
            let rowH = max(72, (geo.size.height - 6) * 0.175)
            VStack(spacing: 6) {
                MeetStageView(
                    presenter: presenter,
                    kind: session.presenting?.kind ?? MeetShareKind(rawValue: presenter.share) ?? (session.deckView != nil ? MeetShareKind.doc : nil),
                    track: session.presenting != nil ? session.localShare : session.shares[presenter.id],
                    mine: session.presenting,
                    ink: session.inkPage,
                    deck: session.deckView,
                    deckFast: session.deckFast,
                    onPage: { session.turnPage($0) }, onPlay: { session.playVideo($0) }, onStop: { session.stopPresenting() },
                    onInk: { session.drawInk($0, $1) }, inkItems: { session.inkItems($0) },
                    onInkFast: { session.inkFast($0) }
                )
                .frame(height: geo.size.height - 6 - rowH)
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 6) {
                        ForEach(others + [me]) { p in tile(p, others, small: true).frame(width: rowH * 0.8, height: rowH) }
                    }
                }
                .frame(height: rowH)
            }
        }
    }

    private func present(_ kind: MeetShareKind) {
        presentOpen = false
        switch kind {
        case .photo, .video:
            pickVideo = kind == .video
            picking = true
        case .doc:
            pickingDoc = true
        case .screen:
            break // an iPhone shares its screen only through a broadcast extension: not yet
        }
    }

    private func tile(_ p: MeetPerson, _ others: [MeetPerson], overlay: Bool = false, small: Bool = false) -> some View {
        var shown = p
        if p.me {
            shown.mic = session.mic
            shown.cam = session.cam
            shown.hand = session.hand
        }
        let reaction = session.reactions[p.id].flatMap { now.timeIntervalSince($0.at) < REACTION_S ? $0 : nil }
        return MeetTile(p: shown, track: p.me ? session.localVideo : session.videos[p.id],
                        mirror: p.me && session.frontCamera, speaking: session.speaker == p.id && !others.isEmpty,
                        reaction: reaction, overlay: overlay, small: small)
            .contentShape(Rectangle())
            // the host taps someone's picture to mute or remove them
            .onTapGesture { if session.isHost && !p.me { acting = p } }
    }

    /// The small picture a photo or video message carried (decoded once, then kept).
    private func tickerThumb(_ f: MeetFile) -> UIImage? {
        guard !f.thumb.isEmpty else { return nil }
        if let hit = TickerThumbs.cache.object(forKey: f.thumb as NSString) { return hit }
        guard let d = Data(base64Encoded: f.thumb), let img = UIImage(data: d) else { return nil }
        TickerThumbs.cache.setObject(img, forKey: f.thumb as NSString)
        return img
    }

    /// New chat messages, above the controls for a few seconds; a tap opens the chat.
    @ViewBuilder private var chatTicker: some View {
        let recent: [MeetChat] = sheet == .chat ? [] : Array(session.chat.filter { now.timeIntervalSince($0.at) < CHAT_TICKER_S }.suffix(3))
        VStack(alignment: .leading, spacing: 6) {
            ForEach(recent) { m in
                Button(action: { sheet = .chat }) {
                    HStack(alignment: .center, spacing: 8) {
                        Avatar(m.name, 26)
                        VStack(alignment: .leading, spacing: 1) {
                            Text(m.name).font(.system(size: 12, weight: .semibold)).foregroundColor(Color(hex: 0x8FC9FF)).lineLimit(1)
                            Text(m.text).font(.system(size: 14)).foregroundColor(.white).lineLimit(2).multilineTextAlignment(.leading)
                        }
                        // a photo or video small: the picture the message carried, at once (owner 2026-12-06)
                        if let f = m.file, f.isImage || f.isVideo {
                            Spacer(minLength: 0)
                            ZStack {
                                Color(hex: 0x2A323C)
                                if let img = tickerThumb(f) { Image(uiImage: img).resizable().scaledToFill() }
                                if f.isVideo { Image(systemName: "play.fill").font(.system(size: 14)).foregroundColor(.white) }
                            }
                            .frame(width: 46, height: 46).clipShape(RoundedRectangle(cornerRadius: 8))
                        }
                    }
                    .padding(.horizontal, 10).padding(.vertical, 8)
                    // across the bottom of the pictures, just above the buttons (owner's sketch)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(Color(hex: 0x1B222B).opacity(0.85)).clipShape(RoundedRectangle(cornerRadius: 16))
                }
                .buttonStyle(.plain)
                .transition(.opacity)
            }
        }
        .padding(.horizontal, 14).padding(.bottom, 10)
        .animation(.easeOut(duration: 0.25), value: recent.map { $0.n })
    }

    // my controls
    // (the host has one more: Present, so they're a little smaller)
    private func controls(_ others: [MeetPerson]) -> some View {
        let cs: CGFloat = session.isHost ? 44 : 48
        return HStack {
            MeetControl(icon: session.mic ? "mic.fill" : "mic.slash.fill", label: session.mic ? "Mute" : "Unmute", on: session.mic, size: cs) {
                session.setMic(!session.mic)
            }
            Spacer()
            MeetControl(icon: session.cam ? "video.fill" : "video.slash.fill", label: session.cam ? "Camera off" : "Camera on",
                        on: session.cam, enabled: session.localVideo != nil || session.cam, size: cs) {
                session.setCam(!session.cam)
            }
            Spacer()
            MeetControl(icon: "face.smiling", label: "React", on: !reacting, size: cs) { reacting.toggle() }
            Spacer()
            MeetControl(icon: "hand.raised.fill", label: session.hand ? "Lower hand" : "Raise hand", on: !session.hand, lit: session.hand, size: cs) {
                session.setHand(!session.hand)
            }
            Spacer()
            MeetControl(icon: "bubble.left.fill", label: "Chat", on: true, badge: session.unread, size: cs) { sheet = .chat }
            Spacer()
            if session.isHost {
                MeetControl(icon: "rectangle.inset.filled.and.person.filled", label: "Present", on: true, lit: session.presenting != nil, size: cs) {
                    presentOpen.toggle()
                }
                Spacer()
            }
            Button(action: {
                if session.isHost {
                    // the host alone: nobody to carry on, so it ends (invites stop showing)
                    if others.isEmpty { session.leave(endForAll: true) } else { confirmLeave = true }
                } else {
                    session.leave()
                }
            }) {
                Image(systemName: "phone.down.fill").font(.system(size: 22)).foregroundColor(.white)
                    .frame(width: 52, height: 52).background(meetRed).clipShape(Circle())
            }
            .accessibilityLabel("Leave")
        }
        .padding(.horizontal, 16).padding(.top, 6).padding(.bottom, 16)
    }
}

/// One round control under the pictures: dark when on, white when off.
private struct MeetControl: View {
    let icon: String
    let label: String
    let on: Bool
    var enabled = true
    var lit = false
    var badge = 0
    var size: CGFloat = 48
    let action: () -> Void
    var body: some View {
        Button(action: action) {
            ZStack(alignment: .topTrailing) {
                Image(systemName: icon).font(.system(size: size < 48 ? 17 : 19))
                    .foregroundColor(!enabled ? meetSub : (lit ? .dvInk : (on ? .white : .dvInk)))
                    .frame(width: size, height: size)
                    .background(lit ? handYellow : (on ? tileBg : Color.white)).clipShape(Circle())
                if badge > 0 {
                    Text(badge > 9 ? "9+" : "\(badge)").font(.system(size: 10, weight: .bold)).foregroundColor(.white)
                        .padding(.horizontal, 5).padding(.vertical, 1).background(meetBlue).clipShape(Capsule())
                }
            }
        }
        .buttonStyle(.plain)
        .disabled(!enabled)
        .accessibilityLabel(label)
    }
}

/// One person's picture (or their initials while their camera is off), name, mic, hand, reaction.
private struct MeetTile: View {
    let p: MeetPerson
    let track: RTCVideoTrack?
    let mirror: Bool
    let speaking: Bool
    let reaction: MeetReaction?
    let overlay: Bool
    /// In the row under what is presented: smaller name, initials and reaction.
    var small = false
    var body: some View {
        ZStack {
            tileBg
            if let track, p.cam {
                MeetVideo(track: track, mirror: mirror)
            } else {
                Avatar(p.name, small ? 40 : (overlay ? 48 : 72))
            }
            VStack {
                if p.hand {
                    HStack {
                        Image(systemName: "hand.raised.fill").font(.system(size: 14)).foregroundColor(.dvInk)
                            .padding(6).background(handYellow).clipShape(Circle())
                        Spacer()
                    }
                }
                Spacer()
                HStack {
                    HStack(spacing: 4) {
                        if !p.mic { Image(systemName: "mic.slash.fill").font(.system(size: 11)).foregroundColor(.white) }
                        if !overlay {
                            Text(small ? p.name : p.name + (p.host && !p.me ? " · host" : "")).font(.system(size: small ? 11 : 12))
                                .foregroundColor(.white).lineLimit(1)
                        } else if p.mic {
                            Text("You").font(.system(size: 11)).foregroundColor(.white)
                        }
                    }
                    .padding(.horizontal, 8).padding(.vertical, 4).background(Color.black.opacity(0.6))
                    .clipShape(RoundedRectangle(cornerRadius: 8))
                    Spacer()
                }
            }
            .padding(small ? 5 : 8)
            if let reaction { Text(reaction.emoji).font(.system(size: overlay || small ? 30 : 48)) }
        }
        .clipShape(RoundedRectangle(cornerRadius: small ? 12 : 14))
        .overlay(RoundedRectangle(cornerRadius: small ? 12 : 14).strokeBorder(speaking ? meetBlue : Color.clear, lineWidth: 2))
    }
}

/// A person's video, drawn by WebRTC straight into a Metal view (no copies through SwiftUI).
struct MeetVideo: UIViewRepresentable {
    let track: RTCVideoTrack
    let mirror: Bool
    /// What is presented is shown whole (black around it); a person's picture fills their tile.
    var fit = false

    final class Coordinator {
        var track: RTCVideoTrack?
    }

    func makeCoordinator() -> Coordinator { Coordinator() }

    func makeUIView(context: Context) -> RTCMTLVideoView {
        let v = RTCMTLVideoView(frame: .zero)
        v.videoContentMode = fit ? .scaleAspectFit : .scaleAspectFill
        v.backgroundColor = .black
        v.clipsToBounds = true
        track.add(v)
        context.coordinator.track = track
        return v
    }

    func updateUIView(_ v: RTCMTLVideoView, context: Context) {
        if context.coordinator.track !== track {
            context.coordinator.track?.remove(v)
            track.add(v)
            context.coordinator.track = track
        }
        v.transform = mirror ? CGAffineTransform(scaleX: -1, y: 1) : .identity
    }

    static func dismantleUIView(_ v: RTCMTLVideoView, coordinator: Coordinator) {
        coordinator.track?.remove(v)
        coordinator.track = nil
    }
}

// ───────────────────────────── presenting ─────────────────────────────────────

private func shareIcon(_ kind: MeetShareKind?) -> String {
    switch kind {
    case .photo: return "photo.fill"
    case .video: return "film.fill"
    case .doc: return "doc.text.fill"
    case .screen, nil: return "rectangle.on.rectangle"
    }
}

/// What is presented, big, on the top three quarters of the meeting. The presenter's own controls on
/// it; on a photo or a document page, Draw (owner 12-06): the whiteboard's tools over the picture, and
/// what's drawn goes onto it for everyone (MeetSession.drawInk). As on Android.
private struct MeetStageView: View {
    let presenter: MeetPerson
    let kind: MeetShareKind?
    let track: RTCVideoTrack?
    let mine: MeetPresenting?
    let ink: MeetInkPage?
    /// The host's document on this phone (MeetDeck.swift), shown in place of the video once it's here.
    let deck: MeetDeckView?
    let deckFast: [BoardItem]
    let onPage: (Int) -> Void
    let onPlay: (Bool) -> Void
    let onStop: () -> Void
    let onInk: (String, [BoardItem]) -> Void
    let inkItems: (String) -> [BoardItem]
    let onInkFast: (String) -> Void
    @State private var drawing = false
    /// The pen as picked stays from page to page.
    @StateObject private var pen = BoardTools()

    private var canDraw: Bool { ink != nil && (mine?.kind == .doc || mine?.kind == .photo) }
    private var ownCopy: Bool { mine == nil && deck != nil && (kind == .doc || kind == .photo) }

    var body: some View {
        Group {
            if drawing, canDraw, let ink, let mine {
                // drawing: the tools on top, the picture with its drawing under them (as everyone sees it), my controls under it
                VStack(spacing: 4) {
                    BoardEditor(id: ink.id, items: inkItems(ink.id), ratio: ink.ratio, paper: ink.paper, every: 0.06, tools: pen, onFast: onInkFast) { onInk(ink.id, $0) }
                        .id(ink.id)
                    controls(mine).padding(.bottom, 6)
                }
                .padding(.top, 6)
                .background(Color.black)
                .clipShape(RoundedRectangle(cornerRadius: 14))
            } else {
                presented
            }
        }
        .onChange(of: mine?.kind) { drawing = false }
    }

    private var presented: some View {
        ZStack {
            Color.black
            if ownCopy, let deck {
                // the document on this phone: the page drawn here, sharp, with the host's ink (no video on the way)
                PageView(paper: deck.paper, ratio: deck.ratio, items: mergeFast(deck.items, deckFast))
            } else if let track {
                MeetVideo(track: track, mirror: false, fit: true)
            } else {
                VStack(spacing: 10) {
                    ProgressView().tint(.white)
                    Text("Getting \(presenter.name)'s \(noun)…").font(.system(size: 13)).foregroundColor(meetSub)
                }
            }
            VStack(spacing: 0) {
                HStack {
                    HStack(spacing: 6) {
                        Image(systemName: shareIcon(kind)).font(.system(size: 12)).foregroundColor(.white)
                        Text(mine != nil ? "You're presenting \(mine!.kind == .screen ? "your screen" : mine!.kind.label)"
                             : "\(presenter.name) is presenting \(kind?.label ?? "")" + pageNote)
                            .font(.system(size: 12)).foregroundColor(.white).lineLimit(1)
                    }
                    .padding(.horizontal, 8).padding(.vertical, 4).background(Color.black.opacity(0.6))
                    .clipShape(RoundedRectangle(cornerRadius: 8))
                    Spacer()
                }
                Spacer()
                if let mine { controls(mine) }
            }
            .padding(8)
        }
        .clipShape(RoundedRectangle(cornerRadius: 14))
    }

    /// " · 2 / 5" while this phone shows the host's document itself.
    private var pageNote: String {
        guard ownCopy, let deck, deck.pages > 1 else { return "" }
        return " · \(deck.page + 1) / \(deck.pages)"
    }

    private var noun: String {
        switch kind {
        case .photo: return "photo"
        case .video: return "video"
        case .doc: return "document"
        case .screen: return "screen"
        case nil: return "picture"
        }
    }

    private func controls(_ mine: MeetPresenting) -> some View {
        HStack(spacing: 4) {
            if mine.kind == .doc {
                Button(action: { onPage(-1) }) {
                    Image(systemName: "chevron.left").font(.system(size: 16, weight: .semibold)).frame(width: 40, height: 40)
                }
                .foregroundColor(mine.page > 0 ? .white : meetSub).disabled(mine.page == 0)
                .accessibilityLabel("Page before")
                Text("\(mine.page + 1) / \(mine.pages)").font(.system(size: 13).monospacedDigit()).foregroundColor(.white)
                Button(action: { onPage(1) }) {
                    Image(systemName: "chevron.right").font(.system(size: 16, weight: .semibold)).frame(width: 40, height: 40)
                }
                .foregroundColor(mine.page < mine.pages - 1 ? .white : meetSub).disabled(mine.page >= mine.pages - 1)
                .accessibilityLabel("Next page")
            }
            if mine.kind == .video {
                Button(action: { onPlay(!mine.playing) }) {
                    Image(systemName: mine.playing ? "pause.fill" : "play.fill").font(.system(size: 16)).foregroundColor(.white)
                        .frame(width: 40, height: 40)
                }
                .accessibilityLabel(mine.playing ? "Pause" : "Play")
            }
            // draw on it: the pen lit while the tools are up
            if canDraw {
                Button(action: { drawing.toggle() }) {
                    Image(systemName: "pencil.tip").font(.system(size: 16, weight: .semibold))
                        .foregroundColor(drawing ? .dvInk : .white)
                        .frame(width: 38, height: 38).background(drawing ? Color.white : Color.clear).clipShape(Circle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(drawing ? "Done drawing" : "Draw on it")
            }
            Button(action: onStop) {
                Text("Stop presenting").font(.system(size: 13, weight: .semibold)).foregroundColor(.white)
                    .padding(.horizontal, 14).padding(.vertical, 8).background(meetRed).clipShape(Capsule())
            }
            .buttonStyle(.plain)
            .padding(.leading, 4)
        }
        .padding(.horizontal, 6).padding(.vertical, 4)
        .background(tileBg.opacity(0.9)).clipShape(Capsule())
        .padding(.bottom, 2)
    }
}

/// The host's Present: slides up from the bottom with what can be shown to everyone; the choices
/// pop in one after another.
private struct MeetPresentSheet: View {
    let presenting: MeetPresenting?
    let onPick: (MeetShareKind) -> Void
    let onStop: () -> Void
    let onClose: () -> Void
    @State private var shown = false

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            Capsule().fill(Color(hex: 0xD5DBE1)).frame(width: 40, height: 4).frame(maxWidth: .infinity).padding(.top, 10)
            HStack {
                Text("Present to everyone").font(.system(size: 18, weight: .bold)).foregroundColor(.dvInk)
                Spacer()
                Button(action: onClose) {
                    Image(systemName: "xmark").font(.system(size: 16, weight: .semibold)).foregroundColor(.dvInk).frame(width: 44, height: 44)
                }
                .accessibilityLabel("Close")
            }
            .padding(.leading, 20).padding(.trailing, 8).padding(.top, 2)
            Text("It fills the top of everyone's screen, with all of you in a row underneath.")
                .font(.system(size: 13)).foregroundColor(meetSub).padding(.horizontal, 20).padding(.bottom, 14)
            LazyVGrid(columns: [GridItem(.flexible(), spacing: 10), GridItem(.flexible(), spacing: 10)], spacing: 10) {
                ForEach(Array(MeetShareKind.allCases.enumerated()), id: \.element) { i, k in
                    option(k)
                        .scaleEffect(shown ? 1 : 0.7).opacity(shown ? 1 : 0)
                        .animation(.spring(response: 0.34, dampingFraction: 0.72).delay(0.09 + 0.06 * Double(i)), value: shown)
                }
            }
            .padding(.horizontal, 16)
            if presenting != nil {
                Button(action: onStop) {
                    HStack(spacing: 6) {
                        Image(systemName: "xmark").font(.system(size: 14, weight: .semibold))
                        Text("Stop presenting").font(.system(size: 15, weight: .semibold))
                    }
                    .foregroundColor(meetRed).frame(maxWidth: .infinity).padding(.vertical, 13)
                    .overlay(RoundedRectangle(cornerRadius: 14).strokeBorder(meetRed, lineWidth: 1.5))
                }
                .buttonStyle(.plain)
                .padding(.horizontal, 16).padding(.top, 14)
            }
        }
        .padding(.bottom, 40)
        .background(Color.white)
        .clipShape(UnevenRoundedRectangle(topLeadingRadius: 24, topTrailingRadius: 24))
        .onAppear { shown = true }
    }

    private func option(_ k: MeetShareKind) -> some View {
        let on = presenting?.kind == k
        let (title, sub, colour): (String, String, Color) = {
            switch k {
            case .photo: return ("Photo", "From your library", Color(hex: 0x2F9BF0))
            case .video: return ("Video", "Plays for everyone", Color(hex: 0xE5484D))
            case .doc: return ("Document", "A PDF, page by page (slides: save as PDF)", Color(hex: 0xF59E0B))
            case .screen: return ("Your screen", "Not on iPhone yet (Android only)", Color(hex: 0x2FB463))
            }
        }()
        let ready = k != .screen
        return Button(action: { if ready { onPick(k) } }) {
            VStack(spacing: 0) {
                Image(systemName: shareIcon(k)).font(.system(size: 22)).foregroundColor(.white)
                    .frame(width: 52, height: 52).background(ready ? colour : meetSub).clipShape(Circle())
                Text(title).font(.system(size: 15, weight: .semibold)).foregroundColor(ready ? .dvInk : meetSub).padding(.top, 10)
                Text(on ? "Showing now · tap to change" : sub).font(.system(size: 12)).foregroundColor(meetSub)
                    .multilineTextAlignment(.center).lineLimit(2, reservesSpace: true).padding(.top, 2)
            }
            .frame(maxWidth: .infinity).padding(.vertical, 16).padding(.horizontal, 10)
            .background(on ? colour.opacity(0.12) : Color(hex: 0xF3F6F9))
            .overlay(RoundedRectangle(cornerRadius: 18).strokeBorder(on ? colour : Color.clear, lineWidth: 1.5))
            .clipShape(RoundedRectangle(cornerRadius: 18))
        }
        .buttonStyle(.plain)
        .disabled(!ready)
    }
}

// ───────────────────────────── sheets ─────────────────────────────────────

private struct MeetChatSheet: View {
    @ObservedObject var session: MeetSession
    @Environment(\.dismiss) private var dismiss
    @State private var draft = ""
    @State private var why: String?
    /// The + panel (Attach.swift, as in a chat), in the keyboard's place under the message box.
    @State private var attachOpen = false
    @State private var fullSize = false
    @State private var pickedItem: PhotosPickerItem?
    @State private var pickingDoc = false
    @State private var shooting = false
    @State private var camWasOn = false
    /// A photo, video or file opened from the chat (Quick Look).
    @State private var looking: URL?
    /// "Saved to Photos", for a moment.
    @State private var note: String?
    @FocusState private var typing: Bool

    var body: some View {
        VStack(spacing: 0) {
            sheetHeader("Chat") { dismiss() }
            if session.chat.isEmpty {
                Spacer()
                Text("Messages, photos, videos and files here are only for the people in this meeting, encrypted end to end.")
                    .font(.system(size: 13)).foregroundColor(.dvSub).multilineTextAlignment(.center).padding(32)
                Spacer()
            } else {
                ScrollViewReader { proxy in
                    ScrollView {
                        LazyVStack(spacing: 8) {
                            ForEach(session.chat) { m in
                                VStack(alignment: m.mine ? .trailing : .leading, spacing: 4) {
                                    if !m.mine { Text(m.name).font(.system(size: 11)).foregroundColor(.dvSub).padding(.leading, 4) }
                                    if let f = m.file {
                                        MeetFileBubble(m: m, f: f, onOpen: { if !m.path.isEmpty { looking = URL(fileURLWithPath: m.path) } },
                                                       onNote: { show($0) })
                                    }
                                    // the caption under a file (its label alone says nothing the picture doesn't)
                                    if m.file == nil || m.text != m.file?.label() {
                                        Text(m.text).font(.system(size: 15)).foregroundColor(m.mine ? .white : .dvInk)
                                            .padding(.horizontal, 12).padding(.vertical, 8)
                                            .background(m.mine ? meetBlue : fieldBg).clipShape(RoundedRectangle(cornerRadius: 16))
                                            .contextMenu {
                                                Button(action: { UIPasteboard.general.string = m.text }) { Label("Copy", systemImage: "doc.on.doc") }
                                                ShareLink(item: m.text) { Label("Share", systemImage: "square.and.arrow.up") }
                                            }
                                    }
                                }
                                .frame(maxWidth: .infinity, alignment: m.mine ? .trailing : .leading)
                                .id(m.n)
                            }
                        }
                        .padding(.horizontal, 16).padding(.vertical, 8)
                    }
                    .onAppear { if let last = session.chat.last { proxy.scrollTo(last.n, anchor: .bottom) } }
                    .onChange(of: session.chat.count) { _, _ in
                        if let last = session.chat.last { withAnimation { proxy.scrollTo(last.n, anchor: .bottom) } }
                    }
                }
            }
            if let why { Text(why).font(.system(size: 12)).foregroundColor(meetRed).padding(.top, 4) }
            if let note { Text(note).font(.system(size: 12)).foregroundColor(.dvSub).padding(.top, 4) }
            HStack(spacing: 6) {
                // + : photos, the camera, documents… as in a chat. A keyboard while its panel is open.
                Button(action: {
                    if attachOpen {
                        attachOpen = false
                        typing = true
                    } else {
                        typing = false
                        attachOpen = true
                    }
                }) {
                    Image(systemName: attachOpen ? "keyboard" : "plus").font(.system(size: 21))
                        .foregroundColor(attachOpen ? meetBlue : .dvSub).frame(width: 36, height: 40)
                }
                .accessibilityLabel(attachOpen ? "Keyboard" : "Attach")
                TextField("Message everyone", text: $draft, axis: .vertical)
                    .lineLimit(1...4).font(.system(size: 15))
                    .focused($typing)
                    .padding(.horizontal, 14).padding(.vertical, 10).background(fieldBg).clipShape(RoundedRectangle(cornerRadius: 20))
                    .onChange(of: draft) { _, v in if v.count > MEET_CHAT_MAX { draft = String(v.prefix(MEET_CHAT_MAX)) } }
                    .onSubmit(send)
                Button(action: send) {
                    Image(systemName: "paperplane.fill").font(.system(size: 20))
                        .foregroundColor(draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? .dvSub : meetBlue)
                }
                .disabled(draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                .accessibilityLabel("Send")
            }
            .padding(.horizontal, 12).padding(.top, 6).padding(.bottom, attachOpen ? 6 : 12)
            if attachOpen {
                AttachPanel(pickedItem: $pickedItem, fullSize: $fullSize,
                            onCamera: { openCamera() },
                            onDocument: {
                                attachOpen = false
                                pickingDoc = true
                            },
                            onPickRecent: { url, mime in sendPicked(url, mime: mime, name: url.lastPathComponent) },
                            onClose: { attachOpen = false })
            }
        }
        .onAppear { session.chatSeen() }
        .onChange(of: session.chat.count) { _, _ in session.chatSeen() }
        // typing again puts the panel away
        .onChange(of: typing) { _, t in if t { attachOpen = false } }
        .onChange(of: pickedItem) { _, item in
            guard let item else { return }
            pickedItem = nil
            attachOpen = false
            Task {
                let isVideo = item.supportedContentTypes.contains { $0.conforms(to: .movie) }
                if isVideo, let movie = try? await item.loadTransferable(type: PickedMovie.self) {
                    await MainActor.run { sendPicked(movie.url, mime: fileMime(movie.url), name: movie.url.lastPathComponent) }
                } else if !isVideo, let data = try? await item.loadTransferable(type: Data.self) {
                    let raw = FileManager.default.temporaryDirectory.appendingPathComponent("meet-pick-\(UUID().uuidString)")
                    try? data.write(to: raw)
                    let jpg = jpegFile(raw)
                    await MainActor.run { sendPicked(jpg, mime: "image/jpeg", name: "Photo.jpg") }
                } else {
                    await MainActor.run { why = "Couldn't read that item" }
                }
            }
        }
        .fileImporter(isPresented: $pickingDoc, allowedContentTypes: [.item]) { result in
            guard case .success(let url) = result else { return }
            // a copy of our own: the picked file is only ours while it's being opened
            let scoped = url.startAccessingSecurityScopedResource()
            defer { if scoped { url.stopAccessingSecurityScopedResource() } }
            let copy = FileManager.default.temporaryDirectory.appendingPathComponent("meet-doc-\(UUID().uuidString)-\(safeFileName(url.lastPathComponent))")
            do {
                try FileManager.default.copyItem(at: url, to: copy)
                sendPicked(copy, mime: fileMime(url), name: url.lastPathComponent)
            } catch {
                why = "That file couldn't be opened"
            }
        }
        // the camera: one app at a time can use it, so the meeting's camera pauses meanwhile
        .fullScreenCover(isPresented: $shooting, onDismiss: { if camWasOn { session.setCam(true) } }) {
            MeetCameraShot { img in
                shooting = false
                guard let img, let data = img.jpegData(compressionQuality: 0.9) else { return }
                let f = FileManager.default.temporaryDirectory.appendingPathComponent("meet-shot-\(UUID().uuidString).jpg")
                if (try? data.write(to: f)) != nil { sendPicked(f, mime: "image/jpeg", name: "Photo.jpg") }
            }
            .ignoresSafeArea()
        }
        .quickLookPreview($looking)
        .presentationDetents([.fraction(0.72), .large])
    }

    private func send() {
        if let w = session.say(draft) { why = w } else { draft = ""; why = nil }
    }

    /// A short note under the chat ("Saved to Photos"), gone after a moment.
    private func show(_ text: String) {
        note = text
        DispatchQueue.main.asyncAfter(deadline: .now() + 3) { if note == text { note = nil } }
    }

    /// What's picked goes at once, with what's typed as its caption.
    private func sendPicked(_ url: URL, mime: String, name: String) {
        attachOpen = false
        session.sendFile(url, mime: mime, name: name, caption: draft, fullSize: fullSize)
        draft = ""
        why = nil
    }

    private func openCamera() {
        attachOpen = false
        guard UIImagePickerController.isSourceTypeAvailable(.camera) else {
            why = "There's no camera here to take it with"
            return
        }
        camWasOn = session.cam
        if camWasOn { session.setCam(false) }
        shooting = true
    }
}

/// A photo, video or file in the meeting chat: its picture (or name), and how far it is. Tap opens it;
/// press and hold, or its ⋯, to save or share.
private struct MeetFileBubble: View {
    let m: MeetChat
    let f: MeetFile
    let onOpen: () -> Void
    /// "Saved to Photos" (or why not), for the sheet to show.
    let onNote: (String) -> Void
    @State private var pic: UIImage?

    private var ready: Bool { !m.path.isEmpty && m.progress >= 1 && !m.failed }
    private var percent: String { "\(min(99, max(0, Int(m.progress * 100)))) %" }
    private var picKey: String { "\(m.path)|\(ready)" }

    var body: some View {
        Group {
            if f.isImage || f.isVideo { media } else { document }
        }
        .contextMenu { if ready { actions } }
        .onAppear { load() }
        .onChange(of: picKey) { _, _ in load() }
    }

    /// Open, save (a photo or video to Photos), share (which also saves to Files).
    @ViewBuilder private var actions: some View {
        let url = URL(fileURLWithPath: m.path)
        Button(action: onOpen) { Label("Open", systemImage: "arrow.up.forward.app") }
        if f.isImage || f.isVideo {
            Button(action: {
                Task {
                    let why = await saveShownToPhotos(url, ShowMeta(id: "", kind: f.isVideo ? .video : .image, mime: f.mime,
                                                                     name: f.name, size: f.size, save: true, pieces: []))
                    await MainActor.run { onNote(why ?? "Saved to Photos") }
                }
            }) { Label("Save to Photos", systemImage: "square.and.arrow.down") }
        }
        ShareLink(item: url) { Label("Share or save to Files", systemImage: "square.and.arrow.up") }
    }

    /// The ⋯ on a bubble: the same as press and hold.
    private var moreButton: some View {
        Menu { actions } label: {
            Image(systemName: "ellipsis").font(.system(size: 14, weight: .bold)).foregroundColor(.white)
                .frame(width: 30, height: 30).background(Color.black.opacity(0.55)).clipShape(Circle())
        }
        .accessibilityLabel("Save or share")
    }

    private var media: some View {
        let ratio: CGFloat = f.w > 0 && f.h > 0 ? min(1.8, max(0.6, CGFloat(f.w) / CGFloat(f.h))) : 1.33
        return ZStack {
            Color(hex: 0x1B222B)
            if let pic { Image(uiImage: pic).resizable().scaledToFill() }
            if m.failed {
                Text(m.mine ? "Didn't send" : "Couldn't get it").font(.system(size: 13)).foregroundColor(.white)
                    .padding(.horizontal, 10).padding(.vertical, 5).background(Color.black.opacity(0.6)).clipShape(Capsule())
            } else if !ready {
                VStack(spacing: 6) {
                    ProgressView().tint(.white).scaleEffect(1.3)
                    Text(percent).font(.system(size: 12, weight: .semibold)).foregroundColor(.white)
                        .padding(.horizontal, 6).padding(.vertical, 2).background(Color.black.opacity(0.4)).clipShape(Capsule())
                }
            } else if f.isVideo {
                Image(systemName: "play.fill").font(.system(size: 22)).foregroundColor(.white)
                    .frame(width: 46, height: 46).background(Color.black.opacity(0.6)).clipShape(Circle())
            }
        }
        .overlay(alignment: .topTrailing) { if ready { moreButton.padding(6) } }
        .frame(width: 220, height: 220 / ratio)
        .clipShape(RoundedRectangle(cornerRadius: 14))
        .contentShape(Rectangle())
        .onTapGesture { if ready { onOpen() } }
    }

    private var document: some View {
        HStack(spacing: 10) {
            ZStack {
                RoundedRectangle(cornerRadius: 10).fill(Color.white)
                if !ready && !m.failed {
                    ProgressView().tint(meetBlue)
                } else {
                    Image(systemName: "doc.fill").font(.system(size: 20)).foregroundColor(m.failed ? .dvSub : meetBlue)
                }
            }
            .frame(width: 42, height: 42)
            VStack(alignment: .leading, spacing: 2) {
                Text(f.name).font(.system(size: 14, weight: .semibold)).foregroundColor(.dvInk).lineLimit(2)
                Text(m.failed ? (m.mine ? "Didn't send" : "Couldn't get it")
                     : (ready ? "\(sizeLabel(f.size)) · tap to open" : "\(percent) · \(sizeLabel(f.size))"))
                    .font(.system(size: 12)).foregroundColor(.dvSub)
            }
            if ready {
                Menu { actions } label: {
                    Image(systemName: "ellipsis").font(.system(size: 15, weight: .bold)).foregroundColor(.dvSub).frame(width: 32, height: 32)
                }
                .accessibilityLabel("Save or share")
            }
        }
        .padding(10)
        .frame(maxWidth: 290, alignment: .leading)
        .background(m.mine ? chipOn : fieldBg).clipShape(RoundedRectangle(cornerRadius: 14))
        .contentShape(Rectangle())
        .onTapGesture { if ready { onOpen() } }
    }

    /// The photo itself once it's here (or mine); until then the small picture the message carried.
    private func load() {
        let path = m.path, isImage = f.isImage, thumb = f.thumb, show = ready || m.mine
        Task.detached {
            var img: UIImage?
            if isImage, show, !path.isEmpty, let full = UIImage(contentsOfFile: path) {
                img = full.preparingThumbnail(of: CGSize(width: 720, height: 720 * full.size.height / max(full.size.width, 1))) ?? full
            } else if !thumb.isEmpty, let d = Data(base64Encoded: thumb) {
                img = UIImage(data: d)
            }
            let got = img
            await MainActor.run { pic = got }
        }
    }
}

private struct MeetPeopleSheet: View {
    @ObservedObject var session: MeetSession
    let onInvite: () -> Void
    let onRemove: (MeetPerson) -> Void
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        let people = session.people
        // raised hands first, then me, then everyone else
        let sorted = people.sorted { a, b in a.hand != b.hand ? a.hand : (a.me != b.me ? a.me : false) }
        VStack(spacing: 0) {
            sheetHeader("People · \(people.count)", { dismiss() }) {
                if session.isHost && people.count > 1 {
                    Button("Mute all") { session.muteAll() }.font(.system(size: 15)).foregroundColor(.dvInk)
                }
                if people.count < MEET_MAX_PEOPLE {
                    Button("Invite", action: onInvite).font(.system(size: 15, weight: .semibold)).foregroundColor(meetBlue)
                }
            }
            ScrollView {
                LazyVStack(spacing: 0) {
                    ForEach(sorted) { p in
                        HStack(spacing: 12) {
                            Avatar(p.name, 40)
                            VStack(alignment: .leading, spacing: 2) {
                                Text(p.name).font(.system(size: 16)).foregroundColor(.dvInk).lineLimit(1)
                                if p.host { Text("Host").font(.system(size: 12)).foregroundColor(.dvSub) }
                            }
                            Spacer()
                            if p.hand { Image(systemName: "hand.raised.fill").font(.system(size: 15)).foregroundColor(Color(hex: 0xE0A200)) }
                            Image(systemName: p.mic ? "mic.fill" : "mic.slash.fill").font(.system(size: 15)).foregroundColor(p.mic ? .dvInk : .dvSub)
                            Image(systemName: p.cam ? "video.fill" : "video.slash.fill").font(.system(size: 14)).foregroundColor(p.cam ? .dvInk : .dvSub)
                            if session.isHost && !p.me && p.mic {
                                Button(action: { session.mute(p.id) }) {
                                    Text("Mute").font(.system(size: 13)).foregroundColor(.dvInk).padding(.horizontal, 8).padding(.vertical, 5)
                                }
                                .buttonStyle(.plain)
                            }
                            if session.isHost && !p.me {
                                Button(action: { onRemove(p) }) {
                                    Text("Remove").font(.system(size: 13)).foregroundColor(meetRed).padding(.horizontal, 8).padding(.vertical, 5)
                                }
                                .buttonStyle(.plain)
                            }
                        }
                        .padding(.horizontal, 20).padding(.vertical, 10)
                    }
                }
            }
        }
        .presentationDetents([.fraction(0.72), .large])
    }
}

private struct MeetInviteSheet: View {
    @ObservedObject var session: MeetSession
    let onClose: () -> Void
    @State private var picked = Set<String>()

    var body: some View {
        let inMeeting = Set(session.people.map { $0.id })
        let open = LiveMe.current.friends.filter { !inMeeting.contains($0.identityPub) }
        let room = max(0, MEET_MAX_PEOPLE - max(1, session.people.count))
        let chosen = open.filter { picked.contains($0.identityPub) }
        VStack(spacing: 0) {
            sheetHeader("Invite to the meeting", onClose)
            if open.isEmpty {
                Spacer()
                Text("Everyone in your contacts is here already.").font(.system(size: 14)).foregroundColor(.dvSub).padding(32)
                Spacer()
            } else {
                ScrollView {
                    LazyVStack(spacing: 0) {
                        ForEach(open, id: \.identityPub) { f in
                            let on = picked.contains(f.identityPub)
                            let full = !on && picked.count >= room
                            HStack(spacing: 12) {
                                Avatar(f.name, 40)
                                Text(f.name).font(.system(size: 16)).foregroundColor(full ? .dvSub : .dvInk).lineLimit(1)
                                Spacer()
                                Image(systemName: on ? "checkmark.circle.fill" : "circle").font(.system(size: 24)).foregroundColor(on ? meetBlue : .dvSub)
                            }
                            .padding(.horizontal, 20).padding(.vertical, 10)
                            .contentShape(Rectangle())
                            .onTapGesture {
                                if on { picked.remove(f.identityPub) } else if !full { picked.insert(f.identityPub) }
                            }
                        }
                    }
                }
            }
            Button(action: {
                session.invite(chosen)
                onClose()
            }) {
                Text(chosen.isEmpty ? "Pick who to invite" : "Send \(chosen.count) invite\(chosen.count == 1 ? "" : "s")")
                    .font(.system(size: 16, weight: .semibold)).foregroundColor(.white)
                    .frame(maxWidth: .infinity).padding(.vertical, 14)
                    .background(chosen.isEmpty ? Color.dvSub : meetBlue).clipShape(Capsule())
            }
            .disabled(chosen.isEmpty)
            .padding(.horizontal, 20).padding(.top, 8).padding(.bottom, 16)
        }
        .presentationDetents([.fraction(0.72), .large])
    }
}

private func sheetHeader(_ title: String, _ onClose: @escaping () -> Void) -> some View {
    sheetHeader(title, onClose) { EmptyView() }
}

private func sheetHeader<Actions: View>(_ title: String, _ onClose: @escaping () -> Void, @ViewBuilder actions: () -> Actions) -> some View {
    HStack(spacing: 12) {
        Text(title).font(.system(size: 18, weight: .bold)).foregroundColor(.dvInk)
        Spacer()
        actions()
        Button(action: onClose) {
            Image(systemName: "xmark").font(.system(size: 16, weight: .semibold)).foregroundColor(.dvInk).frame(width: 36, height: 36)
        }
        .accessibilityLabel("Close")
    }
    .padding(.leading, 20).padding(.trailing, 8).padding(.top, 14).padding(.bottom, 4)
}
