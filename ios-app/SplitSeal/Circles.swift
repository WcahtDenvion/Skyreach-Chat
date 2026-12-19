import SwiftUI
import PhotosUI

/*
 Circles: a row across the top of a group chat, for a company's group (owner 2026-12-19; mirrors
 Android Circles.kt).

   Chat           everything, as before; a post to a circle shows here too, as a marked card
   Announcements  posts from the group's admins (SEC_ANN)
   Upcoming       posts set to open later: a card that counts down, until the post opens
   Pinned         the chat's pinned messages
   Files          the chat's folder (ChatFiles.swift)
   Daily, HR…     circles the admins add (GroupCircle, Groups.swift), and "+" for a new one

 Only admins post in Announcements, Upcoming and the added circles; everyone can react and reply
 privately. On the wire a post carries its circle in the group envelope (Groups.swift "s").

 The admins change any circle (press and hold it): the company's own picture in place of its icon,
 its name, and Hide for a built-in one they don't use (never Chat; Group info brings it back), or
 Remove for one they added. Everyone in the group sees the change (Groups.swift "c", "cp").
*/

/// A built-in circle's own name.
func builtinCircleLabel(_ id: String) -> String {
    switch id {
    case CIRCLE_CHAT: return "Chat"
    case SEC_ANN: return "Announcements"
    case SEC_SOON: return "Upcoming"
    case CIRCLE_PINS: return "Pinned"
    case CIRCLE_FILES: return "Files"
    default: return ""
    }
}

/// A built-in circle's own icon (an added one shows its first letter).
func builtinCircleIcon(_ id: String) -> String? {
    switch id {
    case CIRCLE_CHAT: return "bubble.left"
    case SEC_ANN: return "megaphone"
    case SEC_SOON: return "clock"
    case CIRCLE_PINS: return "pin"
    case CIRCLE_FILES: return "folder"
    default: return nil
    }
}

/// A circle's name in the row: the admins' name for it, or a built-in one's own.
func circleLabel(_ id: String, _ g: ChatGroup?) -> String {
    if let n = g?.circle(id)?.name, !n.isEmpty { return n }
    return builtinCircleLabel(id)
}

/// The admins renamed Announcements (its posts then go by that name, not "announcement").
private func annRenamed(_ g: ChatGroup?) -> Bool { !(g?.circle(SEC_ANN)?.name ?? "").isEmpty }

/// How long an Upcoming notice stays in Upcoming after its time if its post never comes.
let SOON_GRACE_SECS: Int64 = 6 * 3600

/// A post's key: ties an Upcoming notice to the post it is for.
func newPostKey() -> String { String(newGroupId().prefix(16)) }

/// The name of the circle a post is for (`section`), or "" for an ordinary message.
func circleName(_ section: String, _ g: ChatGroup?) -> String {
    switch section {
    case "", SEC_SOON: return ""
    case SEC_ANN: return annRenamed(g) ? circleLabel(SEC_ANN, g) : "Announcement"
    default: return g?.circle(section)?.name ?? ""
    }
}

/// What an Upcoming notice says to a build from before circles, which shows it as a message.
func soonNoticeText(_ section: String, _ g: ChatGroup?, at: Int64, now: Int64) -> String {
    let when = opensLabel(at, now)
    if section == SEC_ANN && !annRenamed(g) { return "📢 An announcement opens \(when)" }
    let n = circleName(section, g)
    return "🔔 A post in \(n.isEmpty ? "the group" : n) opens \(when)"
}

/// "in 2d 3h", "in 4h 10m", "in 12 min", "in 40 sec".
func circleCountdown(_ secs: Int64) -> String {
    let s = max(0, secs)
    if s >= 86_400 { return "in \(s / 86_400)d \((s % 86_400) / 3600)h" }
    if s >= 3600 { return "in \(s / 3600)h \((s % 3600) / 60)m" }
    if s >= 60 { return "in \(s / 60) min" }
    return "in \(s) sec"
}

/// One circle in the row. `custom`: an admin added it. `photo`: its picture's hash ("" = its icon).
struct CircleItem: Identifiable {
    let id: String
    let label: String
    let icon: String?
    var unread: Int = 0
    var custom: Bool = false
    var photo: String = ""
}

/// The circles a group shows, in order: the built-in ones its admins haven't hidden, then theirs.
func circleItems(_ g: ChatGroup, unread: (String) -> Int) -> [CircleItem] {
    BUILTIN_CIRCLES.filter { g.circle($0)?.hidden != true }.map { id in
        CircleItem(id: id, label: circleLabel(id, g), icon: builtinCircleIcon(id),
                   unread: id == SEC_ANN || id == SEC_SOON ? unread(id) : 0,
                   photo: g.circle(id)?.photo ?? "")
    } + g.added.map { CircleItem(id: $0.id, label: $0.name, icon: nil, unread: unread($0.id), custom: true, photo: $0.photo) }
}

struct CirclesRow: View {
    let items: [CircleItem]
    let selected: String
    /// An admin: adds circles, and changes any of them.
    let canAdd: Bool
    /// Whose circles (their pictures are kept by group).
    let groupId: String
    let onPick: (String) -> Void
    /// Press and hold a circle (admins): its picture, its name, Hide or Remove.
    let onHold: (String) -> Void
    let onAdd: () -> Void
    @ObservedObject var photos = GroupPhotoCache.shared

    var body: some View {
        let _ = photos.stamp // a picture written: draw again
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(alignment: .top, spacing: 4) {
                ForEach(items) { c in
                    CircleButton(label: c.label, icon: c.icon, photo: photos.circleImage(groupId, c.photo),
                                 selected: c.id == selected, unread: c.unread,
                                 onTap: { onPick(c.id) }, onHold: canAdd ? { onHold(c.id) } : nil)
                }
                if canAdd && items.filter({ $0.custom }).count < GROUP_MAX_CIRCLES {
                    CircleButton(label: "New", icon: "plus", photo: nil, selected: false, unread: 0, onTap: onAdd, onHold: nil, faint: true)
                }
            }
            .padding(.horizontal, 10).padding(.vertical, 8)
        }
        .background(Color.white)
    }
}

/// A circle's face: its picture, or its icon, or (one the admins added) its first letter.
struct CircleFace: View {
    let label: String
    let icon: String?
    let photo: UIImage?
    let size: CGFloat
    var bg: Color = Color(hex: 0xF1F4F7)
    var tint: Color = .dvInk
    var body: some View {
        if let photo {
            Image(uiImage: photo).resizable().scaledToFill().frame(width: size, height: size).clipShape(Circle())
        } else {
            ZStack {
                Circle().fill(bg)
                if let icon {
                    Image(systemName: icon).font(.system(size: size * 0.41)).foregroundColor(tint)
                } else {
                    Text(String(label.prefix(1)).uppercased()).font(.system(size: size * 0.39, weight: .semibold)).foregroundColor(tint)
                }
            }
            .frame(width: size, height: size)
        }
    }
}

private struct CircleButton: View {
    let label: String
    let icon: String?
    let photo: UIImage?
    let selected: Bool
    let unread: Int
    let onTap: () -> Void
    let onHold: (() -> Void)?
    var faint = false

    var body: some View {
        VStack(spacing: 4) {
            ZStack(alignment: .topTrailing) {
                ZStack {
                    CircleFace(label: label, icon: icon, photo: photo, size: 46,
                               bg: selected ? Color.dvBlue : Color(hex: 0xF1F4F7),
                               tint: selected ? .white : (faint ? .dvSub : .dvInk))
                    if faint { Circle().stroke(Color.dvHair, lineWidth: 1) }
                    // a picture keeps its colours: a blue ring shows it is the open one
                    if photo != nil && selected { Circle().stroke(Color.dvBlue, lineWidth: 2.5) }
                }
                .frame(width: 46, height: 46)
                if unread > 0 {
                    Text(unread > 9 ? "9+" : "\(unread)")
                        .font(.system(size: 10, weight: .bold)).foregroundColor(.white)
                        .padding(.horizontal, 5).frame(minWidth: 18, minHeight: 18)
                        .background(Capsule().fill(Color(hex: 0xE0403A)))
                        .overlay(Capsule().stroke(Color.white, lineWidth: 2))
                        .offset(x: 4, y: -2)
                }
            }
            .frame(width: 50, height: 50)
            Text(label).font(.system(size: 11, weight: selected ? .semibold : .regular))
                .foregroundColor(selected ? .dvBlue : .dvSub).lineLimit(1)
        }
        .frame(minWidth: 62)
        .padding(.horizontal, 4)
        .contentShape(Rectangle())
        .onTapGesture { onTap() }
        // press and hold: only an admin's row has it, so it never holds up anyone else's scrolling
        .simultaneousGesture(LongPressGesture(minimumDuration: 0.5).onEnded { _ in onHold?() },
                             including: onHold == nil ? .none : .all)
        .accessibilityLabel(label + (unread > 0 ? ", \(unread) new" : ""))
    }
}

/// The line at the top of a post to a circle, in the chat: "📢 ANNOUNCEMENT", "DAILY".
struct PostTag: View {
    let name: String
    let announcement: Bool
    var body: some View {
        HStack(spacing: 4) {
            Image(systemName: announcement ? "megaphone" : "bubble.left").font(.system(size: 11))
            Text(name.uppercased()).font(.system(size: 11, weight: .bold)).kerning(0.6).lineLimit(1)
        }
        .foregroundColor(.dvBlue)
        .padding(.bottom, 2)
    }
}

/// A post that opens later: who it is from and in which circle, when it opens, and how long until
/// then. `preview`: my own post's words (I wrote them); a post someone else wrote stays unseen.
struct UpcomingCard: View {
    let from: String
    let circle: String
    let opensAt: Int64
    let now: Int64
    var preview: String = ""
    var body: some View {
        HStack(spacing: 12) {
            Image(systemName: "clock").font(.system(size: 20)).foregroundColor(.dvBlue)
                .frame(width: 40, height: 40).background(Circle().fill(Color.dvBlue.opacity(0.12)))
            VStack(alignment: .leading, spacing: 2) {
                Text([circle.isEmpty ? "Post" : circle, from].filter { !$0.isEmpty }.joined(separator: " · "))
                    .font(.system(size: 12)).foregroundColor(.dvSub).lineLimit(1)
                Text("Opens " + opensLabel(opensAt, now)).font(.system(size: 15, weight: .semibold)).foregroundColor(.dvInk)
                if !preview.isEmpty {
                    Text(preview).font(.system(size: 14)).foregroundColor(.dvInk).lineLimit(2)
                }
                Text(opensAt > now ? circleCountdown(opensAt - now) : "Opening…")
                    .font(.system(size: 12, weight: .semibold)).foregroundColor(.dvBlue)
            }
            Spacer(minLength: 0)
        }
        .padding(12)
        .background(RoundedRectangle(cornerRadius: 14).fill(Color.white))
        .overlay(RoundedRectangle(cornerRadius: 14).stroke(Color.dvBlue.opacity(0.25), lineWidth: 1))
        .padding(.vertical, 4)
    }
}

/// What a circle shows when there is nothing in it yet.
struct CircleEmpty: View {
    let circle: String
    let name: String
    let admin: Bool
    /// The picture, the heading and the line under it.
    private var words: (icon: String, title: String, line: String) {
        switch circle {
        case SEC_ANN where name != builtinCircleLabel(SEC_ANN):
            return ("megaphone", "Nothing in \(name) yet",
                    admin ? "Write one below: everyone in the group gets it." : "Posts from the group's admins gather here.")
        case SEC_ANN:
            return ("megaphone", "No announcements yet",
                    admin ? "Write one below: everyone in the group gets it." : "Announcements from the group's admins gather here.")
        case SEC_SOON:
            return ("clock", "Nothing coming up",
                    admin ? "Write an announcement and choose when it opens." : "Announcements set for later show here until they open.")
        case CIRCLE_PINS:
            return ("pin", "No pinned messages", "Press and hold a message in Chat to pin it.")
        default:
            return ("bubble.left", "Nothing in \(name) yet",
                    admin ? "Posts you write here gather in \(name)." : "Posts from the group's admins gather here.")
        }
    }
    var body: some View {
        VStack(spacing: 6) {
            Image(systemName: words.icon).font(.system(size: 28)).foregroundColor(.dvBlue)
                .frame(width: 64, height: 64).background(Circle().fill(Color.white))
            Text(words.title).font(.system(size: 16, weight: .semibold)).foregroundColor(.dvInk).padding(.top, 6)
            Text(words.line).font(.system(size: 13)).foregroundColor(.dvSub).multilineTextAlignment(.center)
        }
        .padding(.horizontal, 32).padding(.vertical, 48)
        .frame(maxWidth: .infinity)
    }
}

/// In place of the message box where I can't post: why, in one line.
struct CircleReadOnlyBar: View {
    let text: String
    var body: some View {
        Text(text).font(.system(size: 13)).foregroundColor(.dvSub).multilineTextAlignment(.center)
            .padding(.horizontal, 28).padding(.vertical, 16)
            .frame(maxWidth: .infinity).background(Color.white)
    }
}

/// Which circle the edit sheet is for: a circle's id, or `NEW_CIRCLE_SHEET` for a new one.
struct CircleSheetTarget: Identifiable { let id: String }
let NEW_CIRCLE_SHEET = "+new"

/// A new circle, or an admin's change to one (press and hold it): the company's own picture, its
/// name, and Hide (a built-in one but Chat) or Remove (one they added). `defaultName`: a built-in
/// one's own name (left empty, the name stays that). Mirrors Android CircleEditDialog.
struct CircleEditSheet: View {
    let title: String
    let initialName: String
    let defaultName: String
    let icon: String?
    let photo: UIImage?
    let canHide: Bool
    let canRemove: Bool
    /// The name ("" = a built-in one's own), a newly picked picture (nil = none), and whether the
    /// picture was taken off.
    let onSave: (String, Data?, Bool) -> Void
    let onHide: () -> Void
    let onRemove: () -> Void
    let onDismiss: () -> Void

    @State private var name: String
    @State private var picked: Data? = nil
    @State private var pickedImage: UIImage? = nil
    @State private var removed = false
    @State private var item: PhotosPickerItem? = nil
    @State private var picking = false
    @State private var cantUse = false
    @FocusState private var focused: Bool

    init(title: String, initialName: String, defaultName: String, icon: String?, photo: UIImage?,
         canHide: Bool, canRemove: Bool, onSave: @escaping (String, Data?, Bool) -> Void,
         onHide: @escaping () -> Void, onRemove: @escaping () -> Void, onDismiss: @escaping () -> Void) {
        self.title = title; self.initialName = initialName; self.defaultName = defaultName
        self.icon = icon; self.photo = photo; self.canHide = canHide; self.canRemove = canRemove
        self.onSave = onSave; self.onHide = onHide; self.onRemove = onRemove; self.onDismiss = onDismiss
        _name = State(initialValue: initialName)
    }

    var body: some View {
        let clean = cleanGroupText(name, GROUP_CIRCLE_NAME_MAX)
        let canSave = !clean.isEmpty || !defaultName.isEmpty
        let shown = pickedImage ?? (removed ? nil : photo)
        NavigationStack {
            ScrollView {
                VStack(spacing: 0) {
                    // its picture: tap to choose one
                    Button(action: { picking = true }) {
                        CircleFace(label: clean.isEmpty ? (defaultName.isEmpty ? "?" : defaultName) : clean,
                                   icon: icon, photo: shown, size: 84)
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("Choose picture")
                    .padding(.top, 12)
                    HStack(spacing: 14) {
                        Button(action: { picking = true }) {
                            Label(shown == nil ? "Choose picture" : "Change", systemImage: "photo.on.rectangle")
                                .font(.system(size: 15)).foregroundColor(.dvBlue)
                        }
                        if shown != nil {
                            Button("Remove picture") { picked = nil; pickedImage = nil; removed = true }
                                .font(.system(size: 15)).foregroundColor(.dvSub)
                        }
                    }
                    .padding(.top, 10)
                    VStack(alignment: .leading, spacing: 6) {
                        Text("Name").font(.system(size: 13, weight: .semibold)).foregroundColor(.dvSub)
                        TextField(defaultName.isEmpty ? "Daily, HR, Sales…" : defaultName, text: $name)
                            .textInputAutocapitalization(.words)
                            .focused($focused)
                            .submitLabel(.done)
                            .padding(.horizontal, 12).padding(.vertical, 11)
                            .background(RoundedRectangle(cornerRadius: 10).fill(fieldBg))
                        Text(canRemove || defaultName.isEmpty
                             ? "Its posts gather in this circle at the top of the chat. Only admins post there."
                             : "Everyone in the group sees the new name and picture.")
                            .font(.system(size: 13)).foregroundColor(.dvSub)
                            .padding(.top, 2)
                    }
                    .padding(.top, 18)
                    if canHide || canRemove {
                        Button(action: { if canRemove { onRemove() } else { onHide() } }) {
                            HStack(spacing: 12) {
                                Image(systemName: canRemove ? "trash" : "eye.slash").font(.system(size: 18))
                                    .foregroundColor(canRemove ? dangerRed : .dvInk).frame(width: 24)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(canRemove ? "Remove circle" : "Hide this circle")
                                        .font(.system(size: 15)).foregroundColor(canRemove ? dangerRed : .dvInk)
                                    Text(canRemove ? "Its posts stay in Chat." : "It goes from the row for everyone. Group info brings it back.")
                                        .font(.system(size: 12)).foregroundColor(.dvSub)
                                        .multilineTextAlignment(.leading)
                                }
                                Spacer(minLength: 0)
                            }
                            .padding(.vertical, 10)
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .padding(.top, 14)
                    }
                }
                .padding(.horizontal, 22).padding(.bottom, 24)
            }
            .background(Color.white)
            .navigationTitle(title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel", action: onDismiss).foregroundColor(.dvSub)
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save") { onSave(clean, picked, removed && picked == nil) }
                        .fontWeight(.semibold)
                        .disabled(!canSave)
                }
            }
        }
        .presentationDetents([.medium, .large])
        .photosPicker(isPresented: $picking, selection: $item, matching: .images)
        .onChange(of: item) { _, it in
            guard let it else { return }
            Task {
                if let data = try? await it.loadTransferable(type: Data.self), let b = circlePhotoFrom(data),
                   let img = UIImage(data: b) {
                    picked = b; pickedImage = img; removed = false
                } else {
                    cantUse = true
                }
                item = nil
            }
        }
        .onChange(of: name) { _, v in
            if v.count > GROUP_CIRCLE_NAME_MAX { name = String(v.prefix(GROUP_CIRCLE_NAME_MAX)) }
        }
        .alert("That picture can't be used", isPresented: $cantUse) { Button("OK", role: .cancel) {} }
        .onAppear {
            // a new circle: the keyboard up, ready for its name
            if initialName.isEmpty && defaultName.isEmpty {
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { focused = true }
            }
        }
    }
}
