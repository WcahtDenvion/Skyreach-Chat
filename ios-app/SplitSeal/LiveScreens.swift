import AVFoundation
import PhotosUI
import SwiftUI
import UIKit
import UniformTypeIdentifiers

// Squad live screens (mirror android-app/.../LiveScreens.kt): the "is live" banner, picking
// the squad, streaming, watching. The work itself is in Live.swift and LiveMedia.swift; the live's
// folder (show a photo, video or file to viewers) in LiveShow.swift.

private let liveRed = Color(red: 0.89, green: 0.22, blue: 0.21)
private let liveGreen = Color(red: 0.25, green: 0.78, blue: 0.42)
private let liveScrim = Color.black.opacity(0.45)
/// The red of the chat's Go live button (the owner's design).
private let goLiveRed = Color(red: 225 / 255, green: 29 / 255, blue: 35 / 255)

/// The chat's Go live button (mirror of GoLiveButton in LiveScreens.kt; owner's design 2026-12-06):
/// a red pill with a record mark (a white dot in a thin white ring) and LIVE, on a soft red glow.
struct GoLiveButton: View {
    let action: () -> Void
    var body: some View {
        Button(action: action) {
            HStack(spacing: 5) {
                ZStack {
                    Circle().strokeBorder(Color.white.opacity(0.8), lineWidth: 1.5)
                    Circle().fill(Color.white).padding(3.5)
                }
                .frame(width: 15, height: 15)
                Text("LIVE").font(.system(size: 14, weight: .heavy)).tracking(0.3).foregroundColor(.white)
            }
            .padding(.leading, 8).padding(.trailing, 11)
            .frame(height: 36)
            .background(Capsule().fill(goLiveRed))
            .shadow(color: goLiveRed.opacity(0.35), radius: 8, x: 0, y: 3)
        }
        .buttonStyle(.plain)
        .accessibilityLabel("Go live")
    }
}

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
                Text(inv.title.isEmpty ? (inv.isPublic ? "Public live: anyone can watch" : "Only you and their squad can watch") : inv.title)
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

/// The live ring: red into orange, the look people know a live by (steady, no blinking).
private let liveRing = LinearGradient(colors: [Color(red: 1, green: 0.18, blue: 0.33), Color(red: 1, green: 0.48, blue: 0.18)],
                                      startPoint: .topLeading, endPoint: .bottomTrailing)

/// Public lives shown as tiles in the row; past this many, an "All lives" tile opens the rest.
private let STRIP_PUBLIC_MAX = 12

/// Who is live right now: one clean row under the search, scrolling sideways (owner 2026-12-05: a clean
/// look; 2026-12-10: "live in square mode ... more unique"). Each live is a rounded square showing the live
/// itself (its newest picture, LiveThumbs in Live.swift: every 3 s), LIVE in its corner and the name under
/// it: friends' lives first, then public ones anyone can watch. Meetings I can join keep their round blue
/// ring. Tap to watch. (Mirror of Android's LiveStrip.)
struct LiveStrip: View {
    let lives: [LiveInvite]
    let publicLives: [LiveInvite]
    let onWatch: (LiveInvite) -> Void
    let onPublic: () -> Void
    /// Meetings I'm invited to and can join now (Meet.swift): first, with a blue ring.
    var meetings: [MeetInvite] = []
    var onJoinMeeting: (MeetInvite) -> Void = { _ in }
    @ObservedObject private var thumbs = LiveThumbs.shared

    /// Public lives not already among my friends' (a friend's public live shows once).
    private var others: [LiveInvite] {
        let friends = Set(lives.map(\.stream))
        return publicLives.filter { !friends.contains($0.stream) }
    }

    var body: some View {
        let tiles = lives + Array(others.prefix(STRIP_PUBLIC_MAX))
        if !tiles.isEmpty || !meetings.isEmpty {
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 2) {
                    ForEach(meetings) { inv in
                        LiveStripItem(label: "Join \(inv.fromName)", action: { onJoinMeeting(inv) }) {
                            MeetRingAvatar(name: inv.fromName, size: 64)
                        }
                    }
                    ForEach(tiles) { inv in
                        LiveStripItem(label: inv.fromName, width: 88, gap: 8, action: { onWatch(inv) }) {
                            LiveTile(name: inv.fromName, pic: thumbs.pics[inv.stream], viewers: inv.viewers)
                        }
                    }
                    if others.count > STRIP_PUBLIC_MAX {
                        LiveStripItem(label: "All lives", width: 88, gap: 8, action: onPublic) {
                            RoundedRectangle(cornerRadius: 18).fill(Color(red: 0.945, green: 0.953, blue: 0.961))
                                .frame(width: 78, height: 78)
                                .overlay(Image(systemName: "globe").font(.system(size: 26)).foregroundColor(.dvInk))
                        }
                    }
                }
                .padding(.horizontal, 10)
            }
            .padding(.top, 14).padding(.bottom, 2)
            // each live's newest picture, every 3 s while the row is on screen
            .task(id: tiles.map(\.stream)) {
                while !Task.isCancelled {
                    await LiveThumbs.shared.poll(tiles)
                    try? await Task.sleep(nanoseconds: 3_000_000_000)
                }
            }
        }
    }
}

/// One live in the row: a rounded square in the red-orange live ring showing the live's newest picture
/// (fading in as each new one comes; the streamer's initial until the first, and for a screen live), LIVE
/// in the top corner and, for a public live, how many watch.
private struct LiveTile: View {
    let name: String
    let pic: UIImage?
    let viewers: Int
    var body: some View {
        ZStack {
            Color(red: 0.945, green: 0.953, blue: 0.961)
            if let pic {
                Image(uiImage: pic).resizable().scaledToFill()
                    .id(ObjectIdentifier(pic))
                    .transition(.opacity)
            } else {
                Avatar(name, 44)
            }
        }
        .frame(width: 72, height: 72)
        .clipShape(RoundedRectangle(cornerRadius: 15))
        .animation(.easeInOut(duration: 0.45), value: pic.map { ObjectIdentifier($0) })
        .overlay(alignment: .topLeading) {
            Text("LIVE").font(.system(size: 8, weight: .bold)).kerning(0.6).foregroundColor(.white)
                .padding(.horizontal, 5).padding(.vertical, 2)
                .background(liveRing).clipShape(RoundedRectangle(cornerRadius: 4))
                .padding(5)
        }
        .overlay(alignment: .bottomLeading) {
            if viewers > 0 {
                HStack(spacing: 2) {
                    Image(systemName: "eye.fill").font(.system(size: 7))
                    Text("\(viewers)").font(.system(size: 8, weight: .semibold))
                }
                .foregroundColor(.white)
                .padding(.horizontal, 4).padding(.vertical, 1)
                .background(Color.black.opacity(0.55)).clipShape(RoundedRectangle(cornerRadius: 4))
                .padding(5)
            }
        }
        .padding(3)
        .overlay(RoundedRectangle(cornerRadius: 18).strokeBorder(liveRing, lineWidth: 2))
    }
}

private struct LiveStripItem<Picture: View>: View {
    let label: String
    var width: CGFloat = 76
    var gap: CGFloat = 12
    let action: () -> Void
    @ViewBuilder let picture: () -> Picture
    var body: some View {
        Button(action: action) {
            VStack(spacing: gap) {
                picture()
                Text(label).font(.system(size: 12)).foregroundColor(Color(red: 0.23, green: 0.27, blue: 0.31))
                    .lineLimit(1).frame(width: width - 8)
            }
            .frame(width: width).padding(.top, 4).padding(.bottom, 8)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }
}

/// A person's round picture: while they're live, inside a thin red-orange ring, with a small LIVE
/// label sitting on the ring's lower edge in the live row (`tag`); the list rows show the ring only.
struct LiveAvatar: View {
    let name: String
    let size: CGFloat
    let live: Bool
    var tag: Bool = true
    var body: some View {
        if !live {
            Avatar(name, size)
        } else {
            ZStack(alignment: .bottom) {
                Avatar(name, size - 10)
                    .frame(width: size, height: size)
                    .overlay(Circle().strokeBorder(liveRing, lineWidth: 2))
                if tag {
                    // centred on the ring's lower edge, clear of the initials
                    Text("LIVE").font(.system(size: 8, weight: .bold)).kerning(0.6).foregroundColor(.white)
                        .padding(.horizontal, 6).padding(.vertical, 1)
                        .background(liveRing).clipShape(RoundedRectangle(cornerRadius: 4))
                        .padding(2).background(Color.white).clipShape(RoundedRectangle(cornerRadius: 5))
                        .offset(y: 8)
                }
            }
        }
    }
}

/// A quiet LIVE tag next to a name on the Chats and Contacts lists.
struct LiveTag: View {
    var body: some View {
        Text("LIVE").font(.system(size: 10, weight: .bold)).kerning(0.6).foregroundColor(liveRed)
            .padding(.horizontal, 6).padding(.vertical, 2)
            .background(liveRed.opacity(0.10)).clipShape(RoundedRectangle(cornerRadius: 5))
    }
}

/// One "who can watch" choice on the Go live screen.
private struct LiveModeRow: View {
    let title: String
    let sub: String
    let icon: String
    let on: Bool
    let onPick: () -> Void

    init(_ title: String, _ sub: String, _ icon: String, _ on: Bool, onPick: @escaping () -> Void) {
        self.title = title
        self.sub = sub
        self.icon = icon
        self.on = on
        self.onPick = onPick
    }

    var body: some View {
        Button(action: onPick) {
            HStack(spacing: 12) {
                Image(systemName: icon).font(.system(size: 20)).foregroundColor(on ? .dvBlue : .dvSub).frame(width: 28)
                VStack(alignment: .leading, spacing: 2) {
                    Text(title).font(.system(size: 16, weight: .semibold)).foregroundColor(.dvInk)
                    Text(sub).font(.system(size: 12)).foregroundColor(.dvSub)
                }
                Spacer()
                Image(systemName: on ? "checkmark.circle.fill" : "circle").font(.system(size: 22)).foregroundColor(on ? .dvBlue : .dvSub)
            }
            .padding(.horizontal, 14).padding(.vertical, 12)
            .background(on ? Color(red: 0.918, green: 0.957, blue: 0.996) : Color(red: 0.965, green: 0.973, blue: 0.98))
            .clipShape(RoundedRectangle(cornerRadius: 12))
        }
        .buttonStyle(.plain)
    }
}

/// A title, who can watch (anyone, all my contacts, or the friends I pick), then go live.
struct LiveSetupView: View {
    private let allFriends: [LiveFriend]
    /// Opened from a group: the friends to pick are its members, all picked.
    private let group: LiveGroup?
    let onCancel: () -> Void
    /// Set: the header offers "Go live | Meeting" (Meet.swift), and this switches to the meeting side.
    let onMeeting: (() -> Void)?
    let onStart: ([LiveFriend], String, LiveMode) -> Void
    @ObservedObject private var bans = LiveBans.shared
    @State private var picked: Set<String>
    @State private var title = ""
    /// Never public unless chosen: a live starts as friends you pick.
    @State private var mode = LiveMode.pick
    @State private var showBanned = false

    /// Banned people aren't offered: unban them first (the Banned row).
    private var friends: [LiveFriend] {
        allFriends.filter { f in !bans.list.contains { $0.identityPub == f.identityPub } }
    }
    /// Who "pick" picks from: the group's members when it came from a group, else my contacts.
    private var choices: [LiveFriend] {
        guard let group else { return friends }
        return group.members.filter { f in !bans.list.contains { $0.identityPub == f.identityPub } }
    }

    init(friends: [LiveFriend], preselected: Set<String>, group: LiveGroup? = nil, onCancel: @escaping () -> Void,
         onMeeting: (() -> Void)? = nil,
         onStart: @escaping ([LiveFriend], String, LiveMode) -> Void) {
        self.allFriends = friends
        self.group = group
        self.onCancel = onCancel
        self.onMeeting = onMeeting
        self.onStart = onStart
        _picked = State(initialValue: preselected)
    }

    private var squad: [LiveFriend] { mode == .pick ? choices.filter { picked.contains($0.identityPub) } : friends }
    private var ready: Bool { mode == .publicLive || !squad.isEmpty }
    private var buttonText: String {
        let n = squad.count
        switch mode {
        case .publicLive: return "Go live to anyone"
        case .contacts: return n == 0 ? "No contacts yet" : "Go live to all \(n) contact\(n == 1 ? "" : "s")"
        case .pick:
            if n == 0 { return "Pick at least one friend" }
            if let group, n == choices.count { return "Go live to \(group.name)" }
            return "Go live to \(n) friend\(n == 1 ? "" : "s")"
        }
    }
    private var note: String {
        switch mode {
        case .publicLive:
            return "Anyone can watch and chat, including people you don't know, and it isn't secret. It's still signed by you, and you can block people."
        case .contacts: return "Only your contacts can watch. Encrypted end to end: our servers can't see it."
        case .pick:
            return group != nil ? "Only the members you tick can watch. Encrypted end to end: our servers can't see it."
                : "Only the friends you pick can watch. Encrypted end to end: our servers can't see it."
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 10) {
                Button(action: onCancel) { Image(systemName: "xmark").font(.system(size: 20, weight: .semibold)).foregroundColor(.dvInk) }
                if let onMeeting {
                    LiveMeetToggle(meeting: false, onLive: {}, onMeeting: onMeeting)
                } else {
                    Text("Go live").font(.system(size: 20, weight: .bold)).foregroundColor(.dvInk)
                }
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
                .padding(.horizontal, 20).padding(.top, 18).padding(.bottom, 8)
            VStack(spacing: 8) {
                if let group {
                    // From a group: its members first, all picked.
                    LiveModeRow("Everyone in “\(group.name)”", "Its \(choices.count) member\(choices.count == 1 ? "" : "s"), nobody else",
                                "person.3.fill", mode == .pick) { mode = .pick }
                }
                LiveModeRow("Anyone on Denvion", "Listed under Live now for anyone with the app", "globe", mode == .publicLive) { mode = .publicLive }
                LiveModeRow("All my contacts", "Every contact (\(friends.count)) can watch, nobody else", "person.2.fill", mode == .contacts) { mode = .contacts }
                if group == nil {
                    LiveModeRow("Choose who", "Only the friends you tick", "lock.fill", mode == .pick) { mode = .pick }
                }
            }
            .padding(.horizontal, 20)

            if !bans.list.isEmpty {
                Button(action: { showBanned = true }) {
                    HStack(spacing: 8) {
                        Image(systemName: "nosign").font(.system(size: 15)).foregroundColor(.dvSub)
                        Text("Banned from your lives · \(bans.list.count)").font(.system(size: 14)).foregroundColor(.dvInk)
                        Spacer()
                        Text("Manage").font(.system(size: 14, weight: .semibold)).foregroundColor(.dvBlue)
                    }
                    .padding(.horizontal, 20).padding(.vertical, 10)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .padding(.top, 6)
            }

            if mode == .pick {
                ScrollView {
                    LazyVStack(spacing: 0) {
                        ForEach(choices, id: \.identityPub) { f in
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
                .padding(.top, 6)
            } else {
                Spacer()
            }

            VStack(spacing: 12) {
                HStack(alignment: .top, spacing: 6) {
                    Image(systemName: mode == .publicLive ? "globe" : "lock.fill").font(.system(size: 12))
                        .foregroundColor(mode == .publicLive ? liveRed : .dvSub)
                    Text(note).font(.system(size: 12)).foregroundColor(mode == .publicLive ? liveRed : .dvSub)
                }
                Button(action: { onStart(squad, title.trimmingCharacters(in: .whitespaces), mode) }) {
                    Text(buttonText)
                        .font(.system(size: 16, weight: .semibold)).foregroundColor(.white)
                        .frame(maxWidth: .infinity).padding(.vertical, 14)
                        .background(ready ? liveRed : Color.dvSub).clipShape(Capsule())
                }
                .disabled(!ready)
            }
            .padding(20)
        }
        .background(Color.white)
        .sheet(isPresented: $showBanned) { LiveBannedView { showBanned = false } }
    }
}

/// People I banned from my lives: unban them here.
struct LiveBannedView: View {
    let onClose: () -> Void
    @ObservedObject private var bans = LiveBans.shared

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 10) {
                Button(action: onClose) { Image(systemName: "xmark").font(.system(size: 20, weight: .semibold)).foregroundColor(.dvInk) }
                Text("Banned from your lives").font(.system(size: 20, weight: .bold)).foregroundColor(.dvInk)
                Spacer()
            }
            .padding(.horizontal, 16).padding(.vertical, 12)
            Text("They get no invite and can't watch or chat, in lives for friends or public ones. Only this phone knows the list.")
                .font(.system(size: 12)).foregroundColor(.dvSub).padding(.horizontal, 20).padding(.bottom, 6)
            if bans.list.isEmpty {
                Text("Nobody is banned").font(.system(size: 15)).foregroundColor(.dvSub)
                    .frame(maxWidth: .infinity).padding(.top, 60)
            }
            ScrollView {
                LazyVStack(spacing: 0) {
                    ForEach(bans.list, id: \.identityPub) { b in
                        HStack(spacing: 12) {
                            Avatar(b.name, 40)
                            Text(b.name).font(.system(size: 16)).foregroundColor(.dvInk).lineLimit(1)
                            Spacer()
                            Button("Unban") { bans.unban(b.identityPub) }
                                .font(.system(size: 14, weight: .semibold)).foregroundColor(.dvBlue)
                        }
                        .padding(.horizontal, 20).padding(.vertical, 10)
                    }
                }
            }
        }
        .background(Color.white)
    }
}

/// "Live now": a row on the chat list while public lives are on.
struct LiveNowRow: View {
    let count: Int
    let onOpen: () -> Void
    var body: some View {
        Button(action: onOpen) {
            HStack(spacing: 8) {
                Image(systemName: "globe").font(.system(size: 18)).foregroundColor(liveRed)
                Text("Live now").font(.system(size: 15, weight: .semibold)).foregroundColor(.dvInk)
                Text("· \(count) public live\(count == 1 ? "" : "s")").font(.system(size: 14)).foregroundColor(.dvSub)
                Spacer()
                Text("See all").font(.system(size: 14, weight: .semibold)).foregroundColor(.dvBlue)
            }
            .padding(.horizontal, 12).padding(.vertical, 10)
            .background(Color(red: 0.965, green: 0.973, blue: 0.98))
            .clipShape(RoundedRectangle(cornerRadius: 14))
        }
        .buttonStyle(.plain)
        .padding(.horizontal, 12).padding(.vertical, 4)
    }
}

/// Every public live on right now, anyone's: watch one.
struct LiveNowView: View {
    let onWatch: (LiveInvite) -> Void
    let onClose: () -> Void
    @ObservedObject private var lives = LiveInvites.shared

    init(onWatch: @escaping (LiveInvite) -> Void, onClose: @escaping () -> Void) {
        self.onWatch = onWatch
        self.onClose = onClose
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 10) {
                Button(action: onClose) { Image(systemName: "xmark").font(.system(size: 20, weight: .semibold)).foregroundColor(.dvInk) }
                    .accessibilityLabel("Close")
                Text("Live now").font(.system(size: 20, weight: .bold)).foregroundColor(.dvInk)
                Spacer()
            }
            .padding(.horizontal, 16).padding(.vertical, 12)
            Text("Public lives anyone on Denvion can watch. Lives only for friends never show here.")
                .font(.system(size: 12)).foregroundColor(.dvSub).padding(.horizontal, 20).padding(.bottom, 6)
            let list = lives.publicNow
            if list.isEmpty {
                Text("No public lives right now").font(.system(size: 15)).foregroundColor(.dvSub)
                    .frame(maxWidth: .infinity).padding(.top, 60)
            }
            ScrollView {
                LazyVStack(spacing: 0) {
                    ForEach(list) { inv in
                        Button(action: { onWatch(inv) }) {
                            HStack(spacing: 12) {
                                Avatar(inv.fromName, 44)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(inv.fromName).font(.system(size: 16, weight: .semibold)).foregroundColor(.dvInk).lineLimit(1)
                                    Text(subtitle(inv)).font(.system(size: 12)).foregroundColor(.dvSub).lineLimit(1)
                                }
                                Spacer()
                                Text("Watch").font(.system(size: 14, weight: .semibold)).foregroundColor(.white)
                                    .padding(.horizontal, 14).padding(.vertical, 6).background(liveRed).clipShape(Capsule())
                            }
                            .padding(.horizontal, 20).padding(.vertical, 10)
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                    }
                }
            }
        }
        .background(Color.white)
        .task {
            while !Task.isCancelled {
                await LiveInvites.shared.pollPublic()
                try? await Task.sleep(nanoseconds: 3_000_000_000)
            }
        }
    }

    private func subtitle(_ inv: LiveInvite) -> String {
        var parts: [String] = []
        if !inv.title.isEmpty { parts.append(inv.title) }
        if !inv.contact { parts.append("not in your contacts") }
        if inv.viewers >= 0 { parts.append("\(inv.viewers) watching") }
        return parts.isEmpty ? "Live" : parts.joined(separator: " · ")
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
/// With `pip` (full screen, but something from the live's folder is on show): small and fixed in
/// the corner above the chat. The view it wraps is always the same one, so a camera or player is
/// never restarted.
private struct LiveWindow: ViewModifier {
    let full: Bool
    let size: CGSize
    let pip: CGSize?
    let pipBottom: CGFloat
    let onTap: () -> Void
    @State private var drag: CGSize = .zero
    @State private var dragStart: CGSize = .zero

    init(full: Bool, size: CGSize, pip: CGSize? = nil, pipBottom: CGFloat = 150, onTap: @escaping () -> Void) {
        self.full = full
        self.size = size
        self.pip = full ? pip : nil
        self.pipBottom = pipBottom
        self.onTap = onTap
    }

    func body(content: Content) -> some View {
        let whole = full && pip == nil
        let box = pip ?? size
        content
            .frame(width: whole ? nil : box.width, height: whole ? nil : box.height)
            .frame(maxWidth: whole ? .infinity : nil, maxHeight: whole ? .infinity : nil)
            .clipShape(RoundedRectangle(cornerRadius: whole ? 0 : (pip != nil ? 12 : 14)))
            .contentShape(Rectangle())
            .offset(full ? .zero : drag)
            .padding(.trailing, whole ? 0 : 12).padding(.bottom, whole ? 0 : (pip != nil ? pipBottom : 110))
            .ignoresSafeArea(edges: whole ? .all : [])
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

/// Streaming: camera, chat, who's watching (kick out or ban), flip, mute, end. `full` false shrinks
/// it to a floating window over the app; the live keeps going, in the background too (sound only:
/// iOS stops the camera outside the app).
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
    @State private var lettingBack: LiveFriend?
    @ObservedObject private var bans = LiveBans.shared
    @State private var ending = false
    @State private var cameraOk = true
    @State private var cameras = -1
    @State private var started = false
    // the live's folder: things to show over the picture (LiveShow.swift)
    @State private var folderOpen = false
    /// The note being written or changed (LiveBoard.swift).
    @State private var editingNote = false
    @State private var pickingMedia = false
    @State private var pickingFile = false
    @State private var pickedMedia: PhotosPickerItem?
    @State private var picked: PickedForShow?
    @State private var preparing = false
    @State private var folderProblem: String?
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

            // Something from the folder on show: between the controls at the top (and "Viewers see
            // this") and the chat at the bottom, never under them (a screenshot of a live, say, would
            // mix its own buttons with mine); I go small in the corner.
            if full, let x = session.extra {
                switch x {
                case .board(let id, let items):
                    // my whiteboard: I draw (and type) on it here, and viewers see each stroke
                    BoardEditor(id: id, items: items, onFast: { session.fastInk($0) }) { session.showExtra(.board(id: id, items: $0)) }
                        .id(id) // another board starts from its own strokes
                        .padding(.top, 92).padding(.bottom, 116)
                case .note(_, let text, let color):
                    // my note: tap it to change it
                    NoteView(text: text, color: color)
                        .padding(.horizontal, 18).padding(.top, 100).padding(.bottom, 116)
                        .contentShape(Rectangle())
                        .onTapGesture { editingNote = true }
                }
            } else if full, let item = session.showing {
                ShownContentView(kind: item.kind, name: item.name, size: item.size, file: item.local)
                    .padding(.top, 100).padding(.bottom, 116)
            }

            // The camera picture: full screen, small in the corner, or the floating window. Always
            // this same view, so the camera never restarts when it changes size.
            ZStack {
                Color.black
                if cameraOk && cameras != 0 {
                    LiveCameraPreview(session: session.encoder.session)
                } else if full && session.showing == nil && session.extra == nil {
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
            .modifier(LiveWindow(full: full, size: CGSize(width: 108, height: 192),
                                 pip: session.showing != nil || session.extra != nil ? CGSize(width: 96, height: 170) : nil,
                                 pipBottom: 150, onTap: onExpand))

            if full { controls }
            if full { folderLayer }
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
        .sheet(isPresented: $editingNote) {
            let n = noteNow
            NoteEditorSheet(text: n.text, color: n.color, changing: !n.text.isEmpty,
                            onShow: { t, c in
                                session.showExtra(.note(id: n.id.isEmpty ? newExtraId() : n.id, text: t, color: c))
                                editingNote = false
                            },
                            onCancel: { editingNote = false })
        }
        .alert("End your live?", isPresented: $confirmEnd) {
            Button("Keep going", role: .cancel) {}
            Button("End live", role: .destructive) { end() }
        } message: {
            Text(session.mode == .pick ? "Your squad gets a message with its fingerprint, recorded on the WCAHT chain as proof."
                : "Contacts who watched get a message with its fingerprint, recorded on the WCAHT chain as proof.")
        }
        // Tap a viewer or their message: kick them out of this live, or ban them from all my lives.
        .confirmationDialog(removing?.name ?? "", isPresented: Binding(get: { removing != nil }, set: { if !$0 { removing = nil } }),
                            titleVisibility: .visible) {
            Button("Kick out", role: .destructive) {
                if let f = removing { session.kick(f) }
                removing = nil
            }
            Button("Ban from all my lives", role: .destructive) {
                if let f = removing { session.ban(f) }
                removing = nil
            }
            Button("Cancel", role: .cancel) { removing = nil }
        } message: {
            Text(isPublic
                ? "Kick out: their app closes this live and their messages stop; they can watch your next one. Ban: this live and every one after it, until you lift it (Go live → Banned). A public live isn't encrypted for one person: Denvion's app keeps them out, but a modified one could still watch. Changed your mind? Tap their name at the bottom of your live to let them back in."
                : "Kick out: locked out of this live right away (the key changes); they can watch your next one. Ban: this live and every one after it, until you lift it (Go live → Banned). Changed your mind? Tap their name at the bottom of your live to let them back in.")
        }
        // Tap someone I put out: let them back in (a ban is lifted too).
        .alert("Let \(lettingBack?.name ?? "them") back in?", isPresented: Binding(get: { lettingBack != nil }, set: { if !$0 { lettingBack = nil } })) {
            Button("Cancel", role: .cancel) { lettingBack = nil }
            Button("Let back in") {
                if let f = lettingBack { session.letBackIn(f) }
                lettingBack = nil
            }
        } message: {
            Text(letBackText)
        }
        // The folder: pick a photo or video, or a file; then show it only, or let viewers save it.
        .photosPicker(isPresented: $pickingMedia, selection: $pickedMedia, matching: .any(of: [.images, .videos]))
        .fileImporter(isPresented: $pickingFile, allowedContentTypes: [.item]) { result in
            guard case .success(let url) = result else { return }
            preparing = true
            Task.detached {
                let r = Result { try pickedFromFiles(url) }
                await MainActor.run {
                    preparing = false
                    switch r {
                    case .success(let p): picked = p
                    case .failure(let e): folderProblem = e.localizedDescription
                    }
                }
            }
        }
        .onChange(of: pickedMedia) { _, item in
            guard let item else { return }
            pickedMedia = nil
            preparing = true
            Task {
                do { picked = try await pickedFromLibrary(item) } catch { folderProblem = error.localizedDescription }
                preparing = false
            }
        }
        .confirmationDialog("Show to your viewers?", isPresented: Binding(get: { picked != nil }, set: { if !$0 { picked = nil } }),
                            titleVisibility: .visible, presenting: picked) { p in
            if p.kind == .file {
                Button("Share it") { prepare(p, save: true) }
            } else {
                Button("Just show it") { prepare(p, save: false) }
                Button("Show it and let them save it") { prepare(p, save: true) }
            }
            Button("Cancel", role: .cancel) { try? FileManager.default.removeItem(at: p.src) }
        } message: { p in
            Text(showPickedMessage(p))
        }
        .alert(folderProblem ?? "", isPresented: Binding(get: { folderProblem != nil }, set: { if !$0 { folderProblem = nil } })) {
            Button("OK", role: .cancel) { folderProblem = nil }
        }
        .onChange(of: session.showError) { _, e in
            guard let e else { return }
            folderProblem = e
            session.showError = nil
        }
    }

    /// Into the folder and on show, once copied in (a photo shown only goes out smaller).
    private func prepare(_ p: PickedForShow, save: Bool) {
        preparing = true
        let s = session
        Task.detached {
            let r = Result { try prepareShowItem(p, save: save) }
            await MainActor.run {
                preparing = false
                switch r {
                case .success(let item):
                    s.addToFolder(item)
                    s.show(item)
                    folderOpen = false
                case .failure(let e):
                    folderProblem = e.localizedDescription
                }
            }
        }
    }

    /// The note on show now (or an empty one to write).
    private var noteNow: (id: String, text: String, color: Int) {
        if case .note(let i, let t, let c) = session.extra { return (i, t, c) }
        return ("", "", 0)
    }

    /// The folder on the right, and what's on show: with the viewers yet? Stop showing it.
    private var folderLayer: some View {
        ZStack {
            if session.showing != nil || session.extra != nil {
                let sent = session.showing.flatMap { session.sendingShow[$0.id] }
                HStack(spacing: 2) {
                    Text(sent != nil ? "Sending to viewers · \(Int((sent ?? 0) * 100))%" : "Viewers see this")
                        .font(.system(size: 13)).foregroundColor(.white)
                    Button(action: { session.stopShowing() }) {
                        Image(systemName: "xmark").font(.system(size: 13, weight: .semibold)).foregroundColor(.white)
                            .frame(width: 30, height: 30)
                    }
                    .accessibilityLabel("Stop showing")
                }
                .padding(.leading, 12).padding(.trailing, 2).padding(.vertical, 2)
                .background(liveScrim).clipShape(Capsule())
                .padding(.top, 58).padding(.trailing, 10)
                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topTrailing)
            }
            Group {
                if folderOpen {
                    LiveFolderPanel(
                        items: session.folder, showing: session.showing, sending: session.sendingShow, busy: preparing,
                        onAddMedia: { pickingMedia = true },
                        onAddFile: { pickingFile = true },
                        onShow: { session.show($0); folderOpen = false },
                        onStop: { session.stopShowing() },
                        onDelete: { session.removeFromFolder($0) },
                        onClose: { folderOpen = false },
                        extraOn: session.extra != nil,
                        onBoard: {
                            folderOpen = false
                            session.showExtra(session.lastBoard ?? .board(id: newExtraId(), items: []))
                        },
                        onNote: {
                            folderOpen = false
                            editingNote = true
                        }
                    )
                } else {
                    LiveFolderButton(count: session.folder.count) { folderOpen = true }
                }
            }
            .padding(.trailing, 10)
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .trailing)
        }
    }

    private func isBanned(_ f: LiveFriend) -> Bool { bans.list.contains { $0.identityPub == f.identityPub } }

    private var letBackText: String {
        guard let f = lettingBack else { return "" }
        switch (isBanned(f), isPublic) {
        case (true, true): return "This lifts the ban: they can watch this live again, and your next ones."
        case (true, false): return "This lifts the ban: this live shows on their phone again, and they're invited to your next ones."
        case (false, true): return "They can watch this live again."
        case (false, false): return "This live shows on their phone again, with the key in use now."
        }
    }

    private var isPublic: Bool { session.mode == .publicLive }

    /// The squad I picked; for a contacts or public live, whoever is watching now.
    private var chips: [LiveFriend] {
        session.mode == .pick ? session.audience : session.audience.filter { session.watching[$0.identityPub] != nil }
    }

    private var controls: some View {
        VStack(spacing: 0) {
            // top: shrink, LIVE + time, viewers, end
            HStack(spacing: 8) {
                Button(action: onMinimize) { liveRoundIcon("chevron.down") }.accessibilityLabel("Shrink")
                LivePill(ending ? "ENDING" : (isPublic ? "LIVE · PUBLIC" : "LIVE"))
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

            // bottom: chat (tap a message to kick out or ban who wrote it), the squad and who I
            // put out (tap to let them back in), then say / mute / flip
            LiveChatList(items: session.chat) { m in
                if let f = session.audience.first(where: { $0.identityPub == m.from }) { removing = f }
            }
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    ForEach(chips, id: \.identityPub) { f in
                        Button(action: { removing = f }) {
                            HStack(spacing: 6) {
                                Circle().fill(session.watching[f.identityPub] != nil ? liveGreen : Color.dvSub).frame(width: 8, height: 8)
                                Text(f.name).font(.system(size: 13)).foregroundColor(.white)
                                Image(systemName: "xmark").font(.system(size: 11, weight: .semibold)).foregroundColor(.white.opacity(0.8))
                            }
                            .padding(.leading, 10).padding(.trailing, 12).padding(.vertical, 6)
                            .background(liveScrim).clipShape(Capsule())
                        }
                        .accessibilityLabel("Kick out or ban \(f.name)")
                    }
                    ForEach(session.outHere, id: \.identityPub) { f in
                        Button(action: { lettingBack = f }) {
                            HStack(spacing: 6) {
                                Image(systemName: "nosign").font(.system(size: 12, weight: .semibold)).foregroundColor(.white)
                                Text("\(f.name) · \(isBanned(f) ? "banned" : "out")").font(.system(size: 13)).foregroundColor(.white)
                            }
                            .padding(.leading, 9).padding(.trailing, 12).padding(.vertical, 6)
                            .background(Color(red: 0.70, green: 0.15, blue: 0.12).opacity(0.6)).clipShape(Capsule())
                        }
                        .accessibilityLabel("Let \(f.name) back in")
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
    // Saving what the streamer shows (where they allow it): ids saved, the one being saved, a note.
    @State private var saved = Set<String>()
    @State private var saving: String?
    @State private var saveNote: String?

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

            // What the streamer is showing: between the name, signature and Save at the top and the
            // chat at the bottom, never under them; their picture goes small in the corner.
            if full, let x = watch.extra {
                switch x {
                case .board(_, let items):
                    // the board in the live, with the quick path's newer lines and text over it
                    BoardView(items: mergeFast(items, watch.fast)).padding(.horizontal, 8).padding(.top, 144).padding(.bottom, 84)
                case .note(_, let text, let color):
                    NoteView(text: text, color: color).padding(.horizontal, 18).padding(.top, 144).padding(.bottom, 84)
                }
            } else if full, let s = watch.shown {
                ShownContentView(kind: s.meta.kind, name: s.meta.name, size: s.meta.size, file: s.file,
                                 progress: s.progress, failed: s.failed)
                    .padding(.top, 144).padding(.bottom, 84)
            }

            // The picture: full screen, small in the corner, or the floating window. Always this same view (and player).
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
            .modifier(LiveWindow(full: full, size: CGSize(width: miniW, height: miniH),
                                 pip: watch.shown != nil || watch.extra != nil ? CGSize(width: miniW, height: miniH) : nil,
                                 pipBottom: 100, onTap: onExpand))

            if full { controls(inv) }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomTrailing)
        .onAppear { UIApplication.shared.isIdleTimerDisabled = true }
        .onDisappear {
            UIApplication.shared.isIdleTimerDisabled = false
            watch.stop()
        }
        // Over (the live ended, or I was removed): the message shows for a moment, then the screen
        // closes by itself, full screen or floating. Full screen used to stay on the last picture until ✕.
        .task(id: over) {
            guard over else { return }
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
                    VStack(alignment: .leading, spacing: 1) {
                        Text(inv.fromName).font(.system(size: 16, weight: .semibold)).foregroundColor(.white).lineLimit(1)
                        if inv.isPublic {
                            Text(inv.contact ? "Public live" : "Public live · not in your contacts")
                                .font(.system(size: 11)).foregroundColor(.white.opacity(0.8)).lineLimit(1)
                        }
                    }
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

            // What's shown, if the streamer lets viewers keep it: save it to this phone.
            if let s = watch.shown, s.meta.save, let file = s.file {
                saveButton(s, file)
                    .padding(.top, 104).padding(.trailing, 12)
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topTrailing)
            }

            if let message = status(inv) {
                Text(message).font(.system(size: 16)).foregroundColor(.white).multilineTextAlignment(.center)
                    .padding(.horizontal, 18).padding(.vertical, 12).background(liveScrim).clipShape(RoundedRectangle(cornerRadius: 12))
            } else if let note = saveNote {
                Text(note).font(.system(size: 14)).foregroundColor(.white).multilineTextAlignment(.center)
                    .padding(.horizontal, 16).padding(.vertical, 10).background(liveScrim).clipShape(RoundedRectangle(cornerRadius: 12))
                    .padding(.horizontal, 24)
            }
        }
        .task(id: saveNote) {
            guard saveNote != nil else { return }
            try? await Task.sleep(nanoseconds: 2_500_000_000)
            if !Task.isCancelled { saveNote = nil }
        }
    }

    /// Save: a photo or video into Photos; a file through the share sheet (Save to Files, or send it on).
    @ViewBuilder private func saveButton(_ s: LiveShown, _ file: URL) -> some View {
        let done = saved.contains(s.meta.id)
        let label = HStack(spacing: 6) {
            Image(systemName: done ? "checkmark" : "square.and.arrow.down").font(.system(size: 15, weight: .semibold))
            Text(done ? "Saved" : saving == s.meta.id ? "Saving…" : "Save").font(.system(size: 14, weight: .semibold))
        }
        .foregroundColor(done ? .white : Color.dvInk)
        .padding(.horizontal, 14).padding(.vertical, 8)
        .background(done ? liveScrim : Color.white).clipShape(Capsule())
        if s.meta.kind == .file {
            ShareLink(item: file) { label }
        } else {
            Button(action: { save(s, file) }) { label }.disabled(done || saving != nil)
        }
    }

    private func save(_ s: LiveShown, _ file: URL) {
        saving = s.meta.id
        Task {
            let err = await saveShownToPhotos(file, s.meta)
            saving = nil
            if err == nil { saved.insert(s.meta.id) }
            saveNote = err ?? "Saved to your photos"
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
