import SwiftUI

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
*/

/// The circles that are not a section a post can carry.
let CIRCLE_CHAT = "chat"
let CIRCLE_PINS = "pins"
let CIRCLE_FILES = "files"

/// How long an Upcoming notice stays in Upcoming after its time if its post never comes.
let SOON_GRACE_SECS: Int64 = 6 * 3600

/// A post's key: ties an Upcoming notice to the post it is for.
func newPostKey() -> String { String(newGroupId().prefix(16)) }

/// The name of the circle a post is for (`section`), or "" for an ordinary message.
func circleName(_ section: String, _ g: ChatGroup?) -> String {
    switch section {
    case "", SEC_SOON: return ""
    case SEC_ANN: return "Announcement"
    default: return g?.circles.first { $0.id == section }?.name ?? ""
    }
}

/// What an Upcoming notice says to a build from before circles, which shows it as a message.
func soonNoticeText(_ section: String, _ g: ChatGroup?, at: Int64, now: Int64) -> String {
    let when = opensLabel(at, now)
    if section == SEC_ANN { return "📢 An announcement opens \(when)" }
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

/// One circle in the row. `custom`: an admin added it (it can be renamed or removed).
struct CircleItem: Identifiable {
    let id: String
    let label: String
    let icon: String?
    var unread: Int = 0
    var custom: Bool = false
}

/// The circles a group shows, in order.
func circleItems(_ g: ChatGroup, unread: (String) -> Int) -> [CircleItem] {
    [
        CircleItem(id: CIRCLE_CHAT, label: "Chat", icon: "bubble.left"),
        CircleItem(id: SEC_ANN, label: "Announcements", icon: "megaphone", unread: unread(SEC_ANN)),
        CircleItem(id: SEC_SOON, label: "Upcoming", icon: "clock", unread: unread(SEC_SOON)),
        CircleItem(id: CIRCLE_PINS, label: "Pinned", icon: "pin"),
        CircleItem(id: CIRCLE_FILES, label: "Files", icon: "folder"),
    ] + g.circles.map { CircleItem(id: $0.id, label: $0.name, icon: nil, unread: unread($0.id), custom: true) }
}

struct CirclesRow: View {
    let items: [CircleItem]
    let selected: String
    let canAdd: Bool
    let onPick: (String) -> Void
    /// Press and hold an added circle (admins): rename or remove it.
    let onHold: (String) -> Void
    let onAdd: () -> Void

    var body: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(alignment: .top, spacing: 4) {
                ForEach(items) { c in
                    CircleButton(label: c.label, icon: c.icon, selected: c.id == selected, unread: c.unread,
                                 onTap: { onPick(c.id) }, onHold: c.custom && canAdd ? { onHold(c.id) } : nil)
                }
                if canAdd && items.filter({ $0.custom }).count < GROUP_MAX_CIRCLES {
                    CircleButton(label: "New", icon: "plus", selected: false, unread: 0, onTap: onAdd, onHold: nil, faint: true)
                }
            }
            .padding(.horizontal, 10).padding(.vertical, 8)
        }
        .background(Color.white)
    }
}

private struct CircleButton: View {
    let label: String
    let icon: String?
    let selected: Bool
    let unread: Int
    let onTap: () -> Void
    let onHold: (() -> Void)?
    var faint = false

    var body: some View {
        VStack(spacing: 4) {
            ZStack(alignment: .topTrailing) {
                ZStack {
                    Circle().fill(selected ? Color.dvBlue : Color(hex: 0xF1F4F7))
                    if faint { Circle().stroke(Color.dvHair, lineWidth: 1) }
                    let tint: Color = selected ? .white : (faint ? .dvSub : .dvInk)
                    if let icon {
                        Image(systemName: icon).font(.system(size: 19)).foregroundColor(tint)
                    } else {
                        Text(String(label.prefix(1)).uppercased()).font(.system(size: 18, weight: .semibold)).foregroundColor(tint)
                    }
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
        // press and hold: only an admin's own circle has it, so it never holds up the row's scrolling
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
