import SwiftUI
import UIKit
import PhotosUI

/*
 The "New chat" sheet and the group screens: picking members, naming the group, group info
 (mirrors Android ChatScreens.kt). The chat list itself is in ContentView.swift, next to the
 bottom bar it shares with Settings. Groups themselves: Groups.swift.
*/

let sheetBg = Color(hex: 0xF2F3F5)

/// Put the keyboard away, wherever the cursor is.
func hideKeyboard() {
    UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
}
let fieldBg = Color(hex: 0xEFF1F4)
let chipLine = Color(hex: 0xD5DAE0)
let chipOn = Color(hex: 0xDCEEFD)
let dangerRed = Color(hex: 0xE0403A)

/// "9:41 AM" today, "Yesterday", "Mon" within the week, then "4/12/26". `ts` in seconds.
func chatTime(_ ts: Double) -> String {
    guard ts > 0 else { return "" }
    let date = Date(timeIntervalSince1970: ts)
    let cal = Calendar.current
    let today = cal.startOfDay(for: Date())
    let f = DateFormatter()
    f.locale = Locale(identifier: "en_US")
    if date >= today {
        f.dateFormat = "h:mm a"
    } else if date >= today.addingTimeInterval(-86_400) {
        return "Yesterday"
    } else if date >= today.addingTimeInterval(-6 * 86_400) {
        f.dateFormat = "EEE"
    } else {
        f.dateFormat = "d/M/yy"
    }
    return f.string(from: date)
}

/// What a contact row says under the name.
func contactLine(_ c: Contact) -> String {
    if !c.phone.isEmpty { return c.phone }
    if !c.address.isEmpty { return String(c.address.prefix(14)) + "…" }
    return "SoonLoop"
}

/// One of my own lists on the chat list's top row, after Groups (mirror of CustomList in
/// ChatScreens.kt; owner: "not just groups", for large organizations: "Sales team", "Head
/// office" and so on). A name and the chats in it: transcript keys, a person's identity or
/// "g:<id>" for a group. Kept only on this phone, as favourites are.
struct CustomList: Codable, Identifiable, Equatable {
    var id: String
    var name: String
    var keys: Set<String>
}

/// Make or change one of my lists (mirror of EditListScreen in ChatScreens.kt): its name and the
/// people and groups in it. `onDelete` is nil for a new list.
struct EditListView: View {
    let list: CustomList
    let chats: [Chat]
    let contacts: [Contact]
    let onBack: () -> Void
    let onSave: (CustomList) -> Void
    let onDelete: (() -> Void)?
    @State private var name: String
    @State private var keys: Set<String>
    @State private var query = ""
    @State private var confirmDelete = false
    @FocusState private var naming: Bool

    init(list: CustomList, chats: [Chat], contacts: [Contact], onBack: @escaping () -> Void,
         onSave: @escaping (CustomList) -> Void, onDelete: (() -> Void)?) {
        self.list = list; self.chats = chats; self.contacts = contacts
        self.onBack = onBack; self.onSave = onSave; self.onDelete = onDelete
        _name = State(initialValue: list.name)
        _keys = State(initialValue: list.keys)
    }

    /// Someone or a group that can go in the list.
    private struct Pick: Identifiable { let id: String; let name: String; let sub: String; let group: Bool }

    /// The chats first (groups and people, newest first), then contacts not talked to yet.
    private var picks: [Pick] {
        let fromChats: [Pick] = chats.filter { $0.isContact || !$0.group.isEmpty }.map { c in
            Pick(id: c.identityPub, name: c.name, sub: c.group.isEmpty ? "" : "Group", group: !c.group.isEmpty)
        }
        var seen = Set(fromChats.map { $0.id })
        let more: [Pick] = contacts.filter { !$0.identityPub.isEmpty }
            .sorted { $0.name.lowercased() < $1.name.lowercased() }
            .filter { seen.insert($0.identityPub).inserted }
            .map { c in Pick(id: c.identityPub, name: c.name, sub: contactLine(c), group: false) }
        return fromChats + more
    }

    private func tick(_ on: Bool) -> some View {
        ZStack {
            Circle().strokeBorder(on ? Color.dvBlue : chipLine, lineWidth: 2)
                .background(Circle().fill(on ? Color.dvBlue : Color.clear))
            if on { Image(systemName: "checkmark").font(.system(size: 13, weight: .bold)).foregroundColor(.white) }
        }
        .frame(width: 26, height: 26)
    }

    var body: some View {
        let q = query.trimmingCharacters(in: .whitespaces)
        let all = picks
        let shown = all.filter { q.isEmpty || $0.name.localizedCaseInsensitiveContains(q) }
        let isNew = list.id.isEmpty
        let trimmed = name.trimmingCharacters(in: .whitespaces)
        VStack(spacing: 0) {
            HStack {
                Button("Cancel", action: onBack).foregroundColor(.dvBlue)
                Spacer()
                VStack(spacing: 1) {
                    Text(isNew ? "New list" : "Edit list").font(.system(size: 17, weight: .semibold)).foregroundColor(.dvInk)
                    Text(keys.count == 1 ? "1 chat" : "\(keys.count) chats").font(.system(size: 12)).foregroundColor(.dvSub)
                }
                Spacer()
                Button(action: { naming = false; onSave(CustomList(id: list.id, name: trimmed, keys: keys)) }) {
                    Text(isNew ? "Create" : "Save").font(.system(size: 17, weight: .semibold))
                        .foregroundColor(trimmed.isEmpty ? .dvSub : .dvBlue)
                }
                .disabled(trimmed.isEmpty)
            }
            .padding(.horizontal, 16).padding(.vertical, 10)
            TextField("List name, like Sales team", text: $name)
                .font(.system(size: 17, weight: .semibold)).foregroundColor(.dvInk)
                .focused($naming)
                .submitLabel(.done)
                .onChange(of: name) { _, v in if v.count > 30 { name = String(v.prefix(30)) } }
                .padding(.horizontal, 16).padding(.vertical, 14)
                .background(sheetBg).clipShape(RoundedRectangle(cornerRadius: 14))
                .padding(.horizontal, 16).padding(.vertical, 6)
            Text("PEOPLE AND GROUPS IN IT").font(.system(size: 13, weight: .semibold)).foregroundColor(.dvSub)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.leading, 20).padding(.top, 16).padding(.bottom, 2)
            SearchField(query: $query, hint: "Search").padding(.horizontal, 16).padding(.vertical, 6)
            ScrollView {
                LazyVStack(spacing: 0) {
                    ForEach(shown) { p in
                        let on = keys.contains(p.id)
                        HStack(spacing: 14) {
                            if p.group { GroupAvatar(p.name, 46, groupId: p.id.hasPrefix("g:") ? String(p.id.dropFirst(2)) : "") } else { Avatar(p.name, 46) }
                            VStack(alignment: .leading, spacing: 2) {
                                Text(p.name).font(.system(size: 17)).foregroundColor(.dvInk).lineLimit(1)
                                if !p.sub.isEmpty { Text(p.sub).font(.system(size: 13)).foregroundColor(.dvSub).lineLimit(1) }
                            }
                            Spacer()
                            tick(on)
                        }
                        .padding(.horizontal, 16).padding(.vertical, 10)
                        .contentShape(Rectangle())
                        .onTapGesture {
                            naming = false
                            if on { keys.remove(p.id) } else { keys.insert(p.id) }
                        }
                    }
                    if all.isEmpty {
                        Text("No chats or contacts yet.").font(.system(size: 15)).foregroundColor(.dvSub).padding(32)
                    }
                    if onDelete != nil {
                        Button(action: { naming = false; confirmDelete = true }) {
                            Text("Delete list").font(.system(size: 16, weight: .semibold)).foregroundColor(dangerRed)
                                .frame(maxWidth: .infinity, alignment: .leading)
                                .padding(.horizontal, 20).padding(.vertical, 18)
                        }
                    }
                }
                .padding(.bottom, 24)
            }
            .scrollDismissesKeyboard(.immediately)
        }
        .background(Color.white)
        // A new list starts at its name.
        .onAppear { if isNew { DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) { naming = true } } }
        .alert("Delete “\(list.name)”?", isPresented: $confirmDelete) {
            Button("Delete", role: .destructive) { onDelete?() }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("Only the list goes. Its chats stay in All.")
        }
    }
}

/// A group's picture (`groupId`'s, or `picked` while one is being chosen), else its icon.
struct GroupAvatar: View {
    let name: String
    let size: CGFloat
    let groupId: String
    let picked: UIImage?
    @ObservedObject private var photos = GroupPhotoCache.shared
    init(_ name: String, _ size: CGFloat, groupId: String = "", picked: UIImage? = nil) {
        self.name = name; self.size = size; self.groupId = groupId; self.picked = picked
    }
    var body: some View {
        let _ = photos.stamp // a picture written: draw again
        if let img = picked ?? photos.image(groupId) {
            Image(uiImage: img).resizable().scaledToFill().frame(width: size, height: size).clipShape(Circle())
        } else {
            Circle().fill(avatarColor(name).opacity(0.16)).frame(width: size, height: size)
                .overlay(Image(systemName: "person.3.fill").font(.system(size: size * 0.32)).foregroundColor(avatarColor(name)))
        }
    }
}

/// The small camera on a group's picture that can be changed.
private struct CameraBadge: View {
    let size: CGFloat
    var body: some View {
        Image(systemName: "camera.fill").font(.system(size: size * 0.15, weight: .semibold)).foregroundColor(.white)
            .frame(width: size * 0.34, height: size * 0.34).background(Color.dvBlue).clipShape(Circle())
            .overlay(Circle().stroke(Color.white, lineWidth: 2))
    }
}

/// A picked photo, made into a group picture (Groups.swift), or nil when it can't be used.
private func loadGroupPhoto(_ item: PhotosPickerItem) async -> Data? {
    guard let data = try? await item.loadTransferable(type: Data.self) else { return nil }
    return groupPhotoFrom(data)
}

struct SearchField: View {
    @Binding var query: String
    let hint: String
    var bg: Color = fieldBg
    var body: some View {
        HStack(spacing: 10) {
            Image(systemName: "magnifyingglass").foregroundColor(.dvSub).font(.system(size: 17))
            TextField(hint, text: $query)
                .font(.system(size: 17)).foregroundColor(.dvInk)
                .autocorrectionDisabled()
                .textInputAutocapitalization(.never)
                .submitLabel(.search) // its key puts the keyboard away
            if !query.isEmpty {
                Button(action: { query = "" }) {
                    Image(systemName: "xmark.circle.fill").foregroundColor(.dvSub).font(.system(size: 16))
                }
            }
        }
        .padding(.horizontal, 14).padding(.vertical, 11)
        .background(bg).clipShape(Capsule())
    }
}

private struct SectionLabel: View {
    let text: String
    init(_ text: String) { self.text = text }
    var body: some View {
        Text(text).font(.system(size: 15, weight: .semibold)).foregroundColor(.dvSub)
            .padding(.leading, 32).padding(.top, 22).padding(.bottom, 8)
            .frame(maxWidth: .infinity, alignment: .leading)
    }
}

private struct CardDivider: View {
    var leading: CGFloat = 64
    var body: some View {
        Rectangle().fill(Color.dvHair).frame(height: 1).padding(.leading, leading)
    }
}

private struct ActionRow: View {
    let icon: String
    let label: String
    var tint: Color = .dvBlue
    let onTap: () -> Void
    var body: some View {
        Button(action: onTap) {
            HStack(spacing: 18) {
                Image(systemName: icon).font(.system(size: 20)).foregroundColor(tint).frame(width: 30)
                Text(label).font(.system(size: 17)).foregroundColor(tint == dangerRed ? dangerRed : .dvInk)
                Spacer()
            }
            .padding(.horizontal, 18).padding(.vertical, 14)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }
}

private struct PersonRow: View {
    let name: String
    var sub: String = ""
    var badge: String? = nil
    var ticked: Bool? = nil
    /// Their identity: their status at the picture's corner (Presence.swift).
    var identityPub: String = ""
    var body: some View {
        HStack(spacing: 14) {
            StatusAvatar(name, 46, identityPub: identityPub)
            VStack(alignment: .leading, spacing: 2) {
                Text(name).font(.system(size: 17)).foregroundColor(.dvInk).lineLimit(1)
                if !sub.isEmpty { Text(sub).font(.system(size: 13)).foregroundColor(.dvSub).lineLimit(1) }
            }
            Spacer()
            if let badge {
                Text(badge).font(.system(size: 12, weight: .semibold)).foregroundColor(.dvBlue)
                    .padding(.horizontal, 8).padding(.vertical, 3)
                    .background(chipOn).clipShape(RoundedRectangle(cornerRadius: 8))
            }
            if let ticked {
                ZStack {
                    Circle().strokeBorder(ticked ? Color.dvBlue : chipLine, lineWidth: 2)
                        .background(Circle().fill(ticked ? Color.dvBlue : Color.clear))
                    if ticked { Image(systemName: "checkmark").font(.system(size: 13, weight: .bold)).foregroundColor(.white) }
                }
                .frame(width: 26, height: 26)
            }
        }
        .padding(.horizontal, 16).padding(.vertical, 10)
        .contentShape(Rectangle())
    }
}

private extension View {
    func card() -> some View {
        self.background(Color.white).clipShape(RoundedRectangle(cornerRadius: 18)).padding(.horizontal, 16)
    }
}

private struct LetterGroup: Identifiable {
    let id: String
    let people: [Contact]
}

// ─────────────────────────────── New chat ───────────────────────────────────

/// "+" on the chat list: start a group, add a contact, or open a chat with someone saved.
struct NewChatView: View {
    let contacts: [Contact]
    let onClose: () -> Void
    let onNewGroup: () -> Void
    let onNewContact: () -> Void
    let onScan: () -> Void
    let onOpen: (Contact) -> Void
    @State private var query = ""

    init(contacts: [Contact], onClose: @escaping () -> Void, onNewGroup: @escaping () -> Void,
         onNewContact: @escaping () -> Void, onScan: @escaping () -> Void, onOpen: @escaping (Contact) -> Void) {
        self.contacts = contacts; self.onClose = onClose; self.onNewGroup = onNewGroup
        self.onNewContact = onNewContact; self.onScan = onScan; self.onOpen = onOpen
    }

    private func letters(_ q: String) -> [LetterGroup] {
        var seen = Set<String>()
        let shown = contacts
            .filter { q.isEmpty || $0.name.localizedCaseInsensitiveContains(q) || $0.phone.contains(q) }
            .filter { seen.insert($0.identityPub.isEmpty ? $0.name : $0.identityPub).inserted }
            .sorted { $0.name.lowercased() < $1.name.lowercased() }
        var order: [String] = []
        var by: [String: [Contact]] = [:]
        for c in shown {
            let first = c.name.trimmingCharacters(in: .whitespaces).first
            let key = first.map { $0.isLetter ? String($0).uppercased() : "#" } ?? "#"
            if by[key] == nil { order.append(key) }
            by[key, default: []].append(c)
        }
        let sorted = order.filter { $0 != "#" } + order.filter { $0 == "#" }
        return sorted.map { LetterGroup(id: $0, people: by[$0] ?? []) }
    }

    var body: some View {
        let q = query.trimmingCharacters(in: .whitespaces)
        let groups = letters(q)
        ScrollView {
            VStack(alignment: .leading, spacing: 0) {
                ZStack {
                    Text("New chat").font(.system(size: 18, weight: .semibold)).foregroundColor(.dvInk)
                    HStack {
                        Spacer()
                        Button(action: onClose) {
                            Image(systemName: "xmark").font(.system(size: 17, weight: .semibold)).foregroundColor(.dvInk)
                                .frame(width: 42, height: 42).background(Color.white).clipShape(Circle())
                        }
                        .accessibilityLabel("Close")
                    }
                }
                .padding(.horizontal, 16).padding(.vertical, 10)
                SearchField(query: $query, hint: "Name or number", bg: .white).padding(.horizontal, 16)
                if q.isEmpty {
                    VStack(spacing: 0) {
                        ActionRow(icon: "person.2.badge.plus", label: "New group", onTap: onNewGroup)
                        CardDivider()
                        ActionRow(icon: "person.badge.plus", label: "New contact", onTap: onNewContact)
                        CardDivider()
                        ActionRow(icon: "qrcode.viewfinder", label: "Scan a contact code", onTap: onScan)
                    }
                    .card()
                    .padding(.top, 16)
                }
                SectionLabel("Contacts on SoonLoop")
                if groups.isEmpty {
                    Text(q.isEmpty ? "No contacts yet. Add someone with New contact." : "No contact matches “\(q)”.")
                        .font(.system(size: 15)).foregroundColor(.dvSub).padding(.horizontal, 32)
                }
                ForEach(groups) { g in
                    Text(g.id).font(.system(size: 13, weight: .semibold)).foregroundColor(.dvSub)
                        .padding(.leading, 32).padding(.top, 10).padding(.bottom, 6)
                    VStack(spacing: 0) {
                        ForEach(g.people.indices, id: \.self) { i in
                            let c = g.people[i]
                            PersonRow(name: c.name, sub: contactLine(c)).onTapGesture { onOpen(c) }
                            if i < g.people.count - 1 { CardDivider(leading: 76) }
                        }
                    }
                    .card()
                }
            }
            .padding(.bottom, 40)
        }
        .background(sheetBg.ignoresSafeArea())
    }
}

// ─────────────────────────────── groups ─────────────────────────────────────

/// Pick people for a group: `exclude` are already in it, `max` is how many more fit. `done` names
/// the button ("Next" for a new group, "Add" for an existing one).
struct PickMembersView: View {
    let title: String
    let contacts: [Contact]
    let exclude: Set<String>
    let max: Int
    let done: String
    let onBack: () -> Void
    let onDone: ([Contact]) -> Void
    @State private var query = ""
    @State private var picked: [Contact] = []
    @State private var full = false

    init(title: String, contacts: [Contact], exclude: Set<String>, max: Int, done: String,
         onBack: @escaping () -> Void, onDone: @escaping ([Contact]) -> Void) {
        self.title = title; self.contacts = contacts; self.exclude = exclude; self.max = max
        self.done = done; self.onBack = onBack; self.onDone = onDone
    }

    /// Only people with keys can be in a group: every message is sealed to each one's device.
    private var eligible: [Contact] {
        var seen = Set<String>()
        return contacts
            .filter { !$0.devicePub.isEmpty && !$0.identityPub.isEmpty && !exclude.contains($0.identityPub) }
            .filter { seen.insert($0.identityPub).inserted }
            .sorted { $0.name.lowercased() < $1.name.lowercased() }
    }

    private func isPicked(_ c: Contact) -> Bool { picked.contains { $0.identityPub == c.identityPub } }

    var body: some View {
        let q = query.trimmingCharacters(in: .whitespaces)
        let all = eligible
        let shown = all.filter { q.isEmpty || $0.name.localizedCaseInsensitiveContains(q) || $0.phone.contains(q) }
        VStack(spacing: 0) {
            HStack {
                Button("Cancel", action: onBack).foregroundColor(.dvBlue)
                Spacer()
                VStack(spacing: 1) {
                    Text(title).font(.system(size: 17, weight: .semibold)).foregroundColor(.dvInk).lineLimit(1)
                    Text("\(picked.count) of \(max)").font(.system(size: 12)).foregroundColor(.dvSub)
                }
                Spacer()
                Button(action: { onDone(picked) }) {
                    Text(done).font(.system(size: 17, weight: .semibold))
                        .foregroundColor(picked.isEmpty ? .dvSub : .dvBlue)
                }
                .disabled(picked.isEmpty)
            }
            .padding(.horizontal, 16).padding(.vertical, 10)
            if !picked.isEmpty {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 10) {
                        ForEach(picked) { c in
                            VStack(spacing: 3) {
                                Avatar(c.name, 50)
                                    .overlay(alignment: .bottomTrailing) {
                                        Image(systemName: "xmark").font(.system(size: 9, weight: .bold)).foregroundColor(.white)
                                            .frame(width: 20, height: 20).background(Color(hex: 0x9AA5B1)).clipShape(Circle())
                                            .overlay(Circle().strokeBorder(Color.white, lineWidth: 2))
                                    }
                                Text(c.name.split(separator: " ").first.map(String.init) ?? c.name)
                                    .font(.system(size: 12)).foregroundColor(.dvInk).lineLimit(1)
                            }
                            .frame(width: 64)
                            .onTapGesture { picked.removeAll { $0.identityPub == c.identityPub } }
                        }
                    }
                    .padding(.horizontal, 12).padding(.vertical, 6)
                }
            }
            SearchField(query: $query, hint: "Search name or number").padding(.horizontal, 16).padding(.vertical, 6)
            if all.isEmpty {
                Text(exclude.count > 1 ? "Everyone in your contacts is already in this group."
                     : "No contacts yet. People you add as contacts show here.")
                    .font(.system(size: 15)).foregroundColor(.dvSub).multilineTextAlignment(.center).padding(32)
            }
            ScrollView {
                LazyVStack(spacing: 0) {
                    ForEach(shown) { c in
                        PersonRow(name: c.name, sub: contactLine(c), ticked: isPicked(c))
                            .onTapGesture {
                                if isPicked(c) {
                                    picked.removeAll { $0.identityPub == c.identityPub }
                                } else if picked.count >= max {
                                    full = true
                                } else {
                                    picked.append(c)
                                }
                            }
                    }
                }
            }
        }
        .background(Color.white.ignoresSafeArea())
        .alert("A group holds up to \(GROUP_MAX_MEMBERS) people", isPresented: $full) {
            Button("OK", role: .cancel) {}
        }
    }
}

/// Second step of a new group: its name, and a picture if they like (tap the circle).
struct NameGroupView: View {
    let myName: String
    let members: [Contact]
    let onBack: () -> Void
    /// the name, and the picture (Groups.swift groupPhotoFrom) or nil
    let onCreate: (String, Data?) -> Void
    @State private var name = ""
    @State private var photo: Data? = nil
    @State private var picking = false
    @State private var pickedItem: PhotosPickerItem? = nil
    @State private var cantUse = false
    @FocusState private var focused: Bool

    init(myName: String, members: [Contact], onBack: @escaping () -> Void, onCreate: @escaping (String, Data?) -> Void) {
        self.myName = myName; self.members = members; self.onBack = onBack; self.onCreate = onCreate
    }

    var body: some View {
        let ok = !name.trimmingCharacters(in: .whitespaces).isEmpty
        ScrollView {
            VStack(alignment: .leading, spacing: 0) {
                HStack {
                    Button("Back", action: onBack).foregroundColor(.dvBlue)
                    Spacer()
                    Text("New group").font(.system(size: 17, weight: .semibold)).foregroundColor(.dvInk)
                    Spacer()
                    Button(action: { onCreate(name.trimmingCharacters(in: .whitespaces), photo) }) {
                        Text("Create").font(.system(size: 17, weight: .semibold)).foregroundColor(ok ? .dvBlue : .dvSub)
                    }
                    .disabled(!ok)
                }
                .padding(.horizontal, 16).padding(.vertical, 10)
                HStack(spacing: 14) {
                    Button(action: { picking = true }) {
                        GroupAvatar(name.isEmpty ? "Group" : name, 60, picked: photo.flatMap { UIImage(data: $0) })
                            .overlay(alignment: .bottomTrailing) { CameraBadge(size: 60).offset(x: 2, y: 2) }
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("Add group picture")
                    TextField("Group name", text: $name)
                        .font(.system(size: 18)).foregroundColor(.dvInk)
                        .focused($focused)
                        .onChange(of: name) { _, v in if v.count > 60 { name = String(v.prefix(60)) } }
                }
                .padding(16)
                .card()
                .padding(.top, 8)
                SectionLabel("MEMBERS: \(members.count + 1)")
                VStack(spacing: 0) {
                    PersonRow(name: myName.isEmpty ? "You" : myName, sub: "You")
                    ForEach(members) { c in
                        CardDivider(leading: 76)
                        PersonRow(name: c.name, sub: contactLine(c))
                    }
                }
                .card()
                Text("Each message is sealed separately for every member, so only their phones can open it.")
                    .font(.system(size: 13)).foregroundColor(.dvSub)
                    .padding(.horizontal, 32).padding(.vertical, 14)
            }
            .padding(.bottom, 40)
        }
        .background(sheetBg.ignoresSafeArea())
        .onAppear { focused = true }
        .photosPicker(isPresented: $picking, selection: $pickedItem, matching: .images)
        .onChange(of: pickedItem) { _, item in
            guard let item else { return }
            Task {
                if let b = await loadGroupPhoto(item) { photo = b } else { cantUse = true }
                pickedItem = nil
            }
        }
        .alert("That picture can't be used", isPresented: $cantUse) { Button("OK", role: .cancel) {} }
    }
}

/// Tap a group chat's name: its members, and (for the admin) adding, removing and renaming.
struct GroupInfoView: View {
    let group: ChatGroup
    let me: String
    let nameOf: (GroupMember) -> String
    let onBack: () -> Void
    let onAddMembers: () -> Void
    let onRemove: (GroupMember) -> Void
    let onRename: (String) -> Void
    let onLeave: () -> Void
    let onDelete: () -> Void
    let onGoLive: () -> Void
    /// Make a member an admin (true) or dismiss them as one (false).
    let onSetAdmin: (GroupMember, Bool) -> Void
    /// This group is the one on the tab bar; pinning it there (true) or taking it off.
    let pinned: Bool
    let onPin: ((Bool) -> Void)?
    /// An admin's new picture for the group (Groups.swift groupPhotoFrom), or nil to take it off.
    let onSetPhoto: (Data?) -> Void
    /// An admin brings back a circle the admins hid (Circles.swift).
    let onShowCircle: (String) -> Void
    @State private var photoMenu = false
    @State private var picking = false
    @State private var pickedItem: PhotosPickerItem? = nil
    @State private var cantUse = false
    @State private var renaming = false
    @State private var newName = ""
    @State private var removing: GroupMember? = nil
    /// A member tapped by an admin: make admin / dismiss, or remove.
    @State private var acting: GroupMember? = nil
    @State private var leaving = false

    init(group: ChatGroup, me: String, nameOf: @escaping (GroupMember) -> String, onBack: @escaping () -> Void,
         onAddMembers: @escaping () -> Void, onRemove: @escaping (GroupMember) -> Void,
         onRename: @escaping (String) -> Void, onLeave: @escaping () -> Void, onDelete: @escaping () -> Void,
         onGoLive: @escaping () -> Void, onSetAdmin: @escaping (GroupMember, Bool) -> Void = { _, _ in },
         pinned: Bool = false, onPin: ((Bool) -> Void)? = nil, onSetPhoto: @escaping (Data?) -> Void = { _ in },
         onShowCircle: @escaping (String) -> Void = { _ in }) {
        self.group = group; self.me = me; self.nameOf = nameOf; self.onBack = onBack
        self.onAddMembers = onAddMembers; self.onRemove = onRemove; self.onRename = onRename
        self.onLeave = onLeave; self.onDelete = onDelete; self.onGoLive = onGoLive; self.onSetAdmin = onSetAdmin
        self.pinned = pinned; self.onPin = onPin; self.onSetPhoto = onSetPhoto; self.onShowCircle = onShowCircle
    }

    private var admin: Bool { group.isAdmin(me) && !group.gone }

    private func infoButton(_ icon: String, _ label: String, _ action: @escaping () -> Void) -> some View {
        Button(action: action) {
            VStack(spacing: 4) {
                Image(systemName: icon).font(.system(size: 20)).foregroundColor(.dvBlue)
                Text(label).font(.system(size: 13)).foregroundColor(.dvInk)
            }
            .frame(width: 96).padding(.vertical, 12)
            .background(Color.white).clipShape(RoundedRectangle(cornerRadius: 16))
        }
        .buttonStyle(.plain)
    }

    var body: some View {
        let ordered = group.members.sorted { a, b in
            let ka = (a.identityPub != me ? 1 : 0, group.isAdmin(a.identityPub) ? 0 : 1, nameOf(a).lowercased())
            let kb = (b.identityPub != me ? 1 : 0, group.isAdmin(b.identityPub) ? 0 : 1, nameOf(b).lowercased())
            return ka < kb
        }
        ScrollView {
            VStack(spacing: 0) {
                HStack(spacing: 6) {
                    Button(action: onBack) {
                        Image(systemName: "chevron.left").font(.system(size: 20, weight: .semibold)).foregroundColor(.dvBlue)
                    }
                    Text("Group info").font(.system(size: 17, weight: .semibold)).foregroundColor(.dvInk)
                    Spacer()
                }
                .padding(.horizontal, 14).padding(.vertical, 10)
                // Its admins add or change the picture (owner 2026-12-19); everyone sees it.
                if admin {
                    Button(action: { if group.photo.isEmpty { picking = true } else { photoMenu = true } }) {
                        GroupAvatar(group.name, 100, groupId: group.id)
                            .overlay(alignment: .bottomTrailing) { CameraBadge(size: 100).offset(x: 2, y: 2) }
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(group.photo.isEmpty ? "Add group picture" : "Change group picture")
                    .padding(.top, 6)
                } else {
                    GroupAvatar(group.name, 100, groupId: group.id).padding(.top, 6)
                }
                HStack(spacing: 8) {
                    Text(group.name).font(.system(size: 24, weight: .bold)).foregroundColor(.dvInk)
                        .multilineTextAlignment(.center).lineLimit(2)
                    if admin {
                        Button(action: { newName = group.name; renaming = true }) {
                            Image(systemName: "pencil").font(.system(size: 18, weight: .semibold)).foregroundColor(.dvBlue)
                        }
                        .accessibilityLabel("Rename")
                    }
                }
                .padding(.horizontal, 24).padding(.top, 12)
                Text(group.gone ? "You're no longer in this group"
                     : "Group · \(group.members.count) \(group.members.count == 1 ? "member" : "members")")
                    .font(.system(size: 15)).foregroundColor(.dvSub).padding(.top, 4)
                // Going live to the group and adding people: its admins (owner 2026-12-06).
                if admin {
                    HStack(spacing: 10) {
                        infoButton("video.fill", "Go live", onGoLive)
                        infoButton("person.badge.plus", "Add", onAddMembers)
                    }
                    .padding(.vertical, 12)
                }
                // circles the admins hid from the row (Circles.swift): an admin brings one back here
                let hidden = group.circles.filter { $0.hidden }
                if admin && !hidden.isEmpty {
                    SectionLabel("HIDDEN CIRCLES")
                    VStack(spacing: 0) {
                        ForEach(hidden.indices, id: \.self) { i in
                            let c = hidden[i]
                            ActionRow(icon: "eye", label: "Show “\(circleLabel(c.id, group))” again") { onShowCircle(c.id) }
                            if i < hidden.count - 1 { CardDivider() }
                        }
                    }
                    .card()
                }
                SectionLabel("\(group.members.count) \(group.members.count == 1 ? "MEMBER" : "MEMBERS")")
                VStack(spacing: 0) {
                    if admin && group.members.count < GROUP_MAX_MEMBERS {
                        ActionRow(icon: "person.badge.plus", label: "Add members", onTap: onAddMembers)
                        CardDivider()
                    }
                    ForEach(ordered.indices, id: \.self) { i in
                        let m = ordered[i]
                        let mine = m.identityPub == me
                        PersonRow(name: mine ? "You" : nameOf(m), badge: group.isAdmin(m.identityPub) ? "Admin" : nil,
                                  identityPub: mine ? "" : m.identityPub)
                            // The owner (who made the group) stays: no one else can dismiss or remove them.
                            .onTapGesture { if admin && !mine && m.identityPub != group.admin { acting = m } }
                        if i < ordered.count - 1 { CardDivider(leading: 76) }
                    }
                }
                .card()
                VStack(spacing: 0) {
                    if !group.gone, let onPin {
                        ActionRow(icon: pinned ? "pin.slash" : "pin", label: pinned ? "Unpin from bottom bar" : "Pin to bottom bar") { onPin(!pinned) }
                        CardDivider()
                    }
                    if group.gone {
                        ActionRow(icon: "trash", label: "Delete group", tint: dangerRed, onTap: onDelete)
                    } else {
                        ActionRow(icon: "rectangle.portrait.and.arrow.right", label: "Leave group", tint: dangerRed) { leaving = true }
                    }
                }
                .card()
                .padding(.top, 20)
                Text("Messages here are sealed separately for each member, so only their phones can open them." +
                     (admin ? " Tap someone to make them an admin or remove them." : ""))
                    .font(.system(size: 13)).foregroundColor(.dvSub)
                    .padding(.horizontal, 32).padding(.vertical, 14)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            .padding(.bottom, 40)
        }
        .background(sheetBg.ignoresSafeArea())
        .confirmationDialog("Group picture", isPresented: $photoMenu, titleVisibility: .visible) {
            Button("Choose a new picture") {
                // one sheet at a time: the picker comes once this menu has gone
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) { picking = true }
            }
            Button("Remove picture", role: .destructive) { onSetPhoto(nil) }
            Button("Cancel", role: .cancel) {}
        }
        .photosPicker(isPresented: $picking, selection: $pickedItem, matching: .images)
        .onChange(of: pickedItem) { _, item in
            guard let item else { return }
            Task {
                if let b = await loadGroupPhoto(item) { onSetPhoto(b) } else { cantUse = true }
                pickedItem = nil
            }
        }
        .alert("That picture can't be used", isPresented: $cantUse) { Button("OK", role: .cancel) {} }
        .alert("Group name", isPresented: $renaming) {
            TextField("Group name", text: $newName)
            Button("Save") {
                let n = newName.trimmingCharacters(in: .whitespaces)
                if !n.isEmpty && n != group.name { onRename(String(n.prefix(60))) }
            }
            Button("Cancel", role: .cancel) {}
        }
        .confirmationDialog(acting.map { nameOf($0) } ?? "",
                            isPresented: Binding(get: { acting != nil }, set: { if !$0 { acting = nil } }),
                            titleVisibility: .visible) {
            if let m = acting {
                if group.isAdmin(m.identityPub) {
                    Button("Dismiss as admin") { onSetAdmin(m, false); acting = nil }
                } else {
                    Button("Make group admin") { onSetAdmin(m, true); acting = nil }
                }
                Button("Remove from group", role: .destructive) {
                    acting = nil
                    // one sheet at a time: the confirm comes once this menu has gone
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) { removing = m }
                }
            }
            Button("Cancel", role: .cancel) { acting = nil }
        }
        .alert(removing.map { "Remove \(nameOf($0))?" } ?? "",
               isPresented: Binding(get: { removing != nil }, set: { if !$0 { removing = nil } })) {
            Button("Remove", role: .destructive) { if let m = removing { onRemove(m) }; removing = nil }
            Button("Cancel", role: .cancel) { removing = nil }
        } message: {
            Text("They stop getting this group's messages.")
        }
        .alert("Leave “\(group.name)”?", isPresented: $leaving) {
            Button("Leave", role: .destructive) { onLeave() }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("You'll stop getting its messages." +
                 (group.admin == me && group.members.count > 1
                    ? (group.admins.isEmpty ? " Someone else in it becomes the admin." : " Another admin takes it over.") : ""))
        }
    }
}

// ─────────────────────────────── the Calls tab ─────────────────────────────────

/// "Recent" / "Contacts" over the Calls tab's two lists.
struct CallsHeading: View {
    let text: String
    var body: some View {
        Text(text).font(.system(size: 15, weight: .semibold)).foregroundColor(.dvSub)
            .padding(.horizontal, 16).padding(.top, 18).padding(.bottom, 6)
    }
}

/// "Outgoing · 2:31", "Missed", "You declined", "No answer", …
func callLogLine(_ e: CallEntry) -> String {
    let talk = e.secs > 0 ? " · \(callClock(e.secs))" : ""
    switch e.outcome {
    case "answered": return (e.out ? "Outgoing" : "Incoming") + talk
    case "missed": return "Missed"
    case "declined": return e.out ? "Declined" : "You declined"
    case "no_answer": return "No answer"
    case "busy": return "Busy"
    default: return e.out ? "Cancelled" : "Missed"
    }
}

/// One call: who, in or out (missed in red), when; the round button rings them back the same way.
struct CallRow: View {
    let e: CallEntry
    let onCall: () -> Void
    var body: some View {
        let bad = e.missed || (!e.out && e.outcome == "declined")
        HStack(spacing: 0) {
            Avatar(e.name, 48)
            VStack(alignment: .leading, spacing: 2) {
                Text(e.name).font(.system(size: 17, weight: .semibold)).foregroundColor(e.missed ? dangerRed : .dvInk).lineLimit(1)
                HStack(spacing: 5) {
                    Image(systemName: e.out ? "arrow.up.right" : "arrow.down.left").font(.system(size: 12, weight: .bold))
                        .foregroundColor(bad ? dangerRed : (e.outcome == "answered" ? .dvGreen : .dvSub))
                    Text(callLogLine(e)).font(.system(size: 14)).foregroundColor(.dvSub).lineLimit(1)
                }
            }
            .padding(.leading, 14)
            Spacer(minLength: 8)
            Text(chatTime(e.at)).font(.system(size: 13)).foregroundColor(.dvSub).lineLimit(1).fixedSize()
            Button(action: onCall) {
                Image(systemName: e.video ? "video" : "phone").font(.system(size: 20)).foregroundColor(.dvBlue)
                    .frame(width: 42, height: 42)
            }
            .buttonStyle(.plain)
            .accessibilityLabel(e.video ? "Video call \(e.name)" : "Call \(e.name)")
            .padding(.leading, 6)
        }
        .padding(.leading, 16).padding(.trailing, 10).padding(.vertical, 10)
        .contentShape(Rectangle())
        .onTapGesture(perform: onCall)
    }
}

/// A contact to call: a voice call, or a video call.
struct CallContactRow: View {
    let name: String
    /// Their identity: their status at the picture's corner (Presence.swift).
    var identityPub: String = ""
    let onVoice: () -> Void
    let onVideo: () -> Void
    var body: some View {
        HStack(spacing: 0) {
            StatusAvatar(name, 44, identityPub: identityPub)
            Text(name).font(.system(size: 16)).foregroundColor(.dvInk).lineLimit(1).padding(.leading, 14)
            Spacer(minLength: 8)
            Button(action: onVoice) {
                Image(systemName: "phone").font(.system(size: 20)).foregroundColor(.dvBlue).frame(width: 42, height: 42)
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Call \(name)")
            Button(action: onVideo) {
                Image(systemName: "video").font(.system(size: 20)).foregroundColor(.dvBlue).frame(width: 42, height: 42)
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Video call \(name)")
        }
        .padding(.leading, 16).padding(.trailing, 10).padding(.vertical, 8)
    }
}
