import SwiftUI
import CoreImage.CIFilterBuiltins
import AVFoundation
import AVKit
import PhotosUI
import UniformTypeIdentifiers
import UIKit
import Contacts
import ContactsUI
import UserNotifications

// ─────────────────────────────── palette ────────────────────────────────────
extension Color {
    init(hex: UInt) {
        self.init(.sRGB,
                  red: Double((hex >> 16) & 0xff) / 255,
                  green: Double((hex >> 8) & 0xff) / 255,
                  blue: Double(hex & 0xff) / 255,
                  opacity: 1)
    }
    static let dvBlue = Color(hex: 0x2E9BF6)
    static let dvConv = Color(hex: 0xE8F1F8)
    static let dvOut = Color(hex: 0xD3EAFB)
    static let dvInk = Color(hex: 0x101720)
    static let dvSub = Color(hex: 0x8C99A6)
    static let dvHair = Color(hex: 0xECEFF2)
    static let dvGreen = Color(hex: 0x33C15A)
    static let dvBarActive = Color(hex: 0x101720).opacity(0.10)  // pill behind the selected tab
    static let dvBarEdge = Color.white.opacity(0.60)             // hairline highlight on the glass
    static let dvBadge = Color(hex: 0xF03D3D)
}

// Bottom-bar tabs, left to right.
let TAB_CONTACTS = 0
let TAB_CALLS = 1
let TAB_CHATS = 2
let TAB_SETTINGS = 3

private let avatarColors: [Color] =
    [0x5B8DEF, 0xEF6F6C, 0x3FBF8F, 0xF0A84A, 0x9B7EDE, 0x48B0C7, 0xE07AAE].map { Color(hex: $0) }
func avatarColor(_ name: String) -> Color {
    let h = name.unicodeScalars.reduce(0) { $0 + Int($1.value) }
    return avatarColors[h % avatarColors.count]
}
private func initials(_ name: String) -> String {
    name.split(separator: " ").prefix(2).compactMap { $0.first }.map(String.init).joined().uppercased()
}
private func nowTime() -> String {
    let f = DateFormatter(); f.dateFormat = "h:mm a"; f.locale = Locale(identifier: "en_US"); return f.string(from: Date())
}

// ─────────────────────────────── models ─────────────────────────────────────
struct Chat: Identifiable {
    let id = UUID(); let name: String; let last: String; let time: String; var unread: Int = 0
    var devicePub: String = ""; var identityPub: String = ""; var isContact: Bool = false
    /// A group chat's id (Groups.swift); then identityPub is the transcript key "g:<id>".
    var group: String = ""
    /// When the last message was (unix seconds), for the order of the list (0 = never).
    var ts: Double = 0
    var fav: Bool = false
}
/// `file`: a document (Attach.swift), shown as its name and size rather than as a picture.
enum Kind { case text, image, voice, file }
enum MsgState {
    case plain, sealing, opened
    /// Received but time-locked: the gateways withhold the shares until `revealAt`, so there is
    /// nothing to render yet. The bubble shows a lock + countdown, never a hint of the content.
    case locked
}
struct Msg: Identifiable {
    let id = UUID(); var text: String; let incoming: Bool; let time: String
    var kind: Kind = .text; var state: MsgState = .plain; var read: Bool = true; var mode: String = "STRICT"
    var sealedFor: String? = nil
    var revealAt: Int64 = 0  // unix secs: timelocked to open at/after this time (0 = none)
    var destroyAt: Int64 = 0 // unix secs: self-destructs after this time (0 = none)
    var mediaPath: String = "" // decrypted file on THIS device only; never uploaded
    var mediaMime: String = ""
    /// Set on a LOCKED placeholder so the real item can replace it when the window opens.
    var lockedSealId: String = ""
    /// The seal this bubble came from, so the live poll can tell "already on screen" apart from
    /// "already in the store". Those are NOT the same: two poll loops run, and whichever gets
    /// there first consumes the store's one-shot dedup — which used to mean the message never
    /// appeared until you left the chat and came back. Dedup the UI on this, not on the store.
    var sealId: String = ""
    /// True only for the bubble that replaced a LOCKED placeholder this session — it earns the
    /// gradient halo. Not persisted: a timelock opens once, and reopening the chat later should
    /// show an ordinary photo, not a fresh celebration.
    var justRevealed: Bool = false
    /// Who sent it, in a group chat (shown above the text); "" in a 1:1 chat.
    var from: String = ""
    /// A line about the group itself ("Maya added Tef"), shown as a small centred note.
    var sys: Bool = false
    /// Self-destruct counted from when it's first seen: seconds, BURN_VIEW_ONCE, or 0
    /// (TimedMessage.swift). Its countdown, once started, is `destroyAt`.
    var burnAfter: Int64 = 0
    /// A view-once message has been seen on this phone: it goes when the chat is left.
    var viewed: Bool = false
    /// A reply: the message it answers; or a forwarded message (Respond.swift).
    var quote: ReplyHead? = nil
    /// Who sent it, in a group chat (identity), for Reply privately and Message <name>.
    var fromId: String = ""
    /// When it went or came (unix seconds): edited for 15 minutes, deleted for everyone for 60 hours (Edits.swift).
    var at: Double = Date().timeIntervalSince1970
    /// Its words were changed after it went: "Edited" by its time (Edits.swift).
    var edited: Bool = false
    /// Deleted for everyone: "This message was deleted" in its place (Edits.swift).
    var deleted: Bool = false
    /// In a group, a post to a circle (Circles.swift): SEC_ANN, an added circle's id, or SEC_SOON
    /// for an Upcoming notice; "" for an ordinary message.
    var section: String = ""
    /// The post's key: an Upcoming notice and the post it is for share it.
    var postKey: String = ""
    /// An Upcoming notice: when its post opens (unix secs), and the post's circle.
    var opensAt: Int64 = 0
    var forSection: String = ""
}

/// Give up opening a seal after this many *permanent* failures (see `openFailures`).
let MAX_OPEN_ATTEMPTS = 5

/// True only when a seal can NEVER open, so it is safe to stop retrying it.
///
/// Being wrong in the "permanent" direction silently loses a real message, so this is a
/// whitelist of transient states rather than a blacklist: anything about the timelock, missing
/// key shares, chain finality or quorum is a gate that clears on its own and must keep retrying.
/// Only failures no amount of waiting can fix count against the give-up budget.
func isPermanentOpenFailure(_ reason: String) -> Bool {
    let r = reason.lowercased()
    let transient = ["locked", "share", "final", "pending", "quorum", "not yet", "await"]
    return !transient.contains { r.contains($0) }
}

/// Short "time from now" label for a unix-seconds target, e.g. "10m", "1h", "1d".
func relLabel(_ target: Int64) -> String {
    let s = target - Int64(Date().timeIntervalSince1970)
    if s <= 0 { return "now" }
    if s < 3600 { return "\(max(1, s / 60))m" }
    if s < 86400 { return "\(s / 3600)h" }
    return "\(s / 86400)d"
}

// ─────────────────────── identity + contacts (persisted) ────────────────────
struct Contact: Identifiable { let id = UUID(); let name: String; let address: String; let devicePub: String; let identityPub: String; let phone: String }

enum Store {
    private static let d = UserDefaults.standard
    static func identity() -> [String: Any]? {
        guard let s = d.string(forKey: "identity"), let data = s.data(using: .utf8) else { return nil }
        return (try? JSONSerialization.jsonObject(with: data)) as? [String: Any]
    }
    static func saveIdentity(_ json: String) { d.set(json, forKey: "identity") }
    static func contacts() -> [[String: Any]] {
        guard let s = d.string(forKey: "contacts"), let data = s.data(using: .utf8) else { return [] }
        return ((try? JSONSerialization.jsonObject(with: data)) as? [[String: Any]]) ?? []
    }
    /// Save a contact. Someone already saved (same identity_pub) is updated in place, never added
    /// twice: one iPhone saved as both "ios" and "Tef" crashed Go live on Android (two squad chips
    /// with one key). Same as Android.
    static func addContact(_ json: String) {
        guard let data = json.data(using: .utf8),
              let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else { return }
        var a = contacts()
        let idp = obj["identity_pub"] as? String ?? ""
        if !idp.isEmpty, let i = a.firstIndex(where: { ($0["identity_pub"] as? String) == idp }) {
            a[i] = mergedContact(a[i], obj)
        } else {
            a.append(obj)
        }
        saveContacts(a)
    }
    /// The later save's fields win; a blank one doesn't wipe what we had (e.g. the phone).
    private static func mergedContact(_ old: [String: Any], _ new: [String: Any]) -> [String: Any] {
        var out = old
        for (k, v) in new {
            if let s = v as? String, s.isEmpty { continue }
            out[k] = v
        }
        return out
    }
    /// Merge people saved twice (same identity_pub), possible before addContact checked: one entry
    /// each, where the first one was, with the later save's fields. Saved back only if any were.
    static func mergeDuplicateContacts() {
        let a = contacts()
        var out: [[String: Any]] = []
        var at: [String: Int] = [:]
        for o in a {
            let idp = o["identity_pub"] as? String ?? ""
            if !idp.isEmpty, let i = at[idp] {
                out[i] = mergedContact(out[i], o)
                continue
            }
            if !idp.isEmpty { at[idp] = out.count }
            out.append(o)
        }
        if out.count != a.count { saveContacts(out) }
    }
    private static func saveContacts(_ a: [[String: Any]]) {
        if let out = try? JSONSerialization.data(withJSONObject: a), let s = String(data: out, encoding: .utf8) {
            d.set(s, forKey: "contacts")
        }
    }
    /// Add a contact parsed from a card (from an inbound message) unless one with the same
    /// identity_pub already exists. Returns true if it was newly added.
    @discardableResult
    static func addContactFromCard(_ card: [String: Any]) -> Bool {
        let idp = card["identity_pub"] as? String ?? ""
        var a = contacts()
        if !idp.isEmpty, a.contains(where: { ($0["identity_pub"] as? String) == idp }) { return false }
        a.append([
            "name": card["name"] as? String ?? "Contact",
            "address": card["address"] as? String ?? "",
            "device_pub": card["device_pub"] as? String ?? "",
            "identity_pub": idp,
        ])
        if let out = try? JSONSerialization.data(withJSONObject: a), let s = String(data: out, encoding: .utf8) {
            d.set(s, forKey: "contacts")
        }
        return true
    }
    /// Edit contact: the saved person (matched by identity_pub when present, else by the old name)
    /// becomes `c`, in the same place in the list. If `c` carries a new code that is someone already
    /// saved, that other entry goes: this edit wins. Nothing matched: `c` is added.
    static func replaceContact(oldIdentityPub: String, oldName: String, _ c: [String: Any]) {
        let newId = c["identity_pub"] as? String ?? ""
        var out: [[String: Any]] = []
        var done = false
        for o in contacts() {
            let match = !oldIdentityPub.isEmpty ? (o["identity_pub"] as? String) == oldIdentityPub : (o["name"] as? String) == oldName
            if match && !done { out.append(c); done = true; continue }
            if match { continue }
            if !newId.isEmpty, (o["identity_pub"] as? String) == newId { continue }
            out.append(o)
        }
        if !done { out.append(c) }
        saveContacts(out)
    }
    /// Remove a saved contact (match by identity_pub when present, else by name).
    static func removeContact(identityPub: String, name: String) {
        var a = contacts()
        a.removeAll { o in
            if !identityPub.isEmpty { return (o["identity_pub"] as? String) == identityPub }
            return (o["name"] as? String) == name
        }
        if let out = try? JSONSerialization.data(withJSONObject: a), let s = String(data: out, encoding: .utf8) {
            d.set(s, forKey: "contacts")
        }
    }

    // received messages, persisted + deduped per mailbox tag (all my inbound share my tag).
    static func inbox(_ tag: String) -> [[String: Any]] {
        guard let s = d.string(forKey: "inbox_\(tag)"), let data = s.data(using: .utf8) else { return [] }
        return ((try? JSONSerialization.jsonObject(with: data)) as? [[String: Any]]) ?? []
    }
    /// Append a received message (tagged with the sender's identity_pub); false if already stored.
    @discardableResult
    static func addInbox(_ tag: String, _ sealId: String, _ text: String, _ sender: String) -> Bool {
        var a = inbox(tag)
        if a.contains(where: { ($0["id"] as? String) == sealId }) { return false }
        a.append(["id": sealId, "text": text, "sender": sender, "ts": Date().timeIntervalSince1970])
        if let out = try? JSONSerialization.data(withJSONObject: a), let s = String(data: out, encoding: .utf8) {
            d.set(s, forKey: "inbox_\(tag)")
        }
        return true
    }
    /// Drop every received message from a given sender (used when deleting that conversation).
    static func clearInbox(tag: String, sender: String) {
        guard !tag.isEmpty else { return }
        var a = inbox(tag)
        a.removeAll { ($0["sender"] as? String) == sender }
        if let out = try? JSONSerialization.data(withJSONObject: a), let s = String(data: out, encoding: .utf8) {
            d.set(s, forKey: "inbox_\(tag)")
        }
    }

    // Per-conversation transcript (BOTH directions), keyed by the peer's identity_pub — the durable
    // chat history. (inbox_<tag> above is only the opened-seal dedup set for incoming.)
    static func thread(_ peer: String) -> [[String: Any]] {
        guard !peer.isEmpty, let s = d.string(forKey: "thread_\(peer)"), let data = s.data(using: .utf8) else { return [] }
        return ((try? JSONSerialization.jsonObject(with: data)) as? [[String: Any]]) ?? []
    }
    /// Append a message to a conversation (dedup by id); false if already stored.
    @discardableResult
    static func addThreadMsg(
        _ peer: String, _ id: String, _ text: String, _ incoming: Bool,
        media: String = "", // local path to the DECRYPTED file (this device only)
        mime: String = "",
        destroyAt: Int64 = 0, // persisted so a self-destruct still fires after an app restart
        // In a group chat: who sent it (identity pub) and the name to show above it.
        from: String = "",
        fromName: String = "",
        // A line about the group itself rather than a message.
        sys: Bool = false,
        // Self-destruct counted from when it's first seen (TimedMessage.swift); 0 = none.
        burnAfter: Int64 = 0,
        // Sent AS a document. Not derivable from the mime: a photo sent as a file stays a file.
        asFile: Bool = false,
        // In a group, a post to a circle (Circles.swift) and its key; an Upcoming notice, or one of
        // mine set to open later, when it opens (unix secs); a notice, its post's circle.
        section: String = "",
        postKey: String = "",
        opensAt: Int64 = 0,
        forSection: String = ""
    ) -> Bool {
        guard !peer.isEmpty else { return false }
        var a = thread(peer)
        if a.contains(where: { ($0["id"] as? String) == id }) { return false }
        // "seen" is MY reading of an incoming message (the chat list's unread count).
        var o: [String: Any] = ["id": id, "text": text, "incoming": incoming, "ts": Date().timeIntervalSince1970,
                                "media": media, "mime": mime, "destroy_at": destroyAt, "seen": !incoming]
        if !from.isEmpty { o["from"] = from; o["from_name"] = fromName }
        if sys { o["sys"] = true }
        if burnAfter != 0 { o["burn_after"] = burnAfter }
        if asFile { o["file"] = true }
        if !section.isEmpty { o["sec"] = section }
        if !postKey.isEmpty { o["ak"] = postKey }
        if opensAt > 0 { o["at"] = NSNumber(value: opensAt) }
        if !forSection.isEmpty { o["f"] = forSection }
        // "read" is the other person's receipt for one of mine (grey R, then blue).
        if !incoming { o["read"] = false }
        a.append(o)
        saveThread(peer, a)
        // an edit or a delete that came before this message (Edits.swift): applied now, so it never shows
        if incoming && !sys && hasPendingChanges(peer) { applyPendingChanges(peer) }
        return true
    }
    private static func saveThread(_ peer: String, _ a: [[String: Any]]) {
        if let out = try? JSONSerialization.data(withJSONObject: a), let s = String(data: out, encoding: .utf8) {
            d.set(s, forKey: "thread_\(peer)")
        }
    }

    /// The newest entry of a conversation and how many incoming ones I haven't seen.
    static func threadSummary(_ peer: String) -> (last: [String: Any]?, unread: Int) {
        let a = thread(peer)
        guard let last = a.last else { return (nil, 0) }
        // Messages from before unread counts existed count as seen, or every old chat would light
        // up the first time this version opens.
        let since = unreadSince()
        let unread = a.filter { o in
            (o["incoming"] as? Bool) == true && (o["seen"] as? Bool) == false && (o["sys"] as? Bool) != true &&
                ((o["ts"] as? NSNumber)?.doubleValue ?? 0) >= since
        }.count
        return (last, unread)
    }

    /// When I last looked in each circle of group chat `key` (Circles.swift): circle id -> unix secs.
    static func circleSeen(_ key: String) -> [String: Double] {
        guard let s = d.string(forKey: "circle_seen_\(key)"),
              let o = (try? JSONSerialization.jsonObject(with: Data(s.utf8))) as? [String: Any] else { return [:] }
        return o.compactMapValues { ($0 as? NSNumber)?.doubleValue }
    }

    /// I looked in `circle` of group chat `key` just now.
    static func markCircleSeen(_ key: String, _ circle: String) {
        guard !key.isEmpty, !circle.isEmpty else { return }
        var o: [String: Any] = circleSeen(key)
        o[circle] = Date().timeIntervalSince1970
        if let data = try? JSONSerialization.data(withJSONObject: o), let s = String(data: data, encoding: .utf8) {
            d.set(s, forKey: "circle_seen_\(key)")
        }
    }

    /// I opened the chat: everything in it is seen.
    static func markThreadSeen(_ peer: String) {
        guard !peer.isEmpty else { return }
        var a = thread(peer)
        var changed = false
        for i in a.indices where (a[i]["incoming"] as? Bool) == true && (a[i]["seen"] as? Bool) == false {
            a[i]["seen"] = true
            changed = true
        }
        if changed { saveThread(peer, a) }
    }

    static func unreadSince() -> Double {
        let t = d.double(forKey: "unread_since")
        if t > 0 { return t }
        let now = Date().timeIntervalSince1970
        d.set(now, forKey: "unread_since")
        return now
    }

    /// Chats starred as favourites (transcript keys).
    static func favourites() -> Set<String> { Set(d.stringArray(forKey: "favourites") ?? []) }
    static func setFavourite(_ key: String, _ on: Bool) {
        var s = favourites()
        if on { s.insert(key) } else { s.remove(key) }
        d.set(Array(s), forKey: "favourites")
    }
    /// A chat's pinned messages (Pins.swift), oldest first; ones whose time is up are left out.
    static func pins(_ key: String) -> [Pin] {
        let now = Int64(Date().timeIntervalSince1970)
        return pinsOf(d.string(forKey: "pins_\(key)")).filter { $0.until > now }
    }
    static func savePins(_ key: String, _ pins: [Pin]) { d.set(pinsJSON(pins), forKey: "pins_\(key)") }
    /// A chat's reactions (Respond.swift): one per person per message.
    static func reactions(_ key: String) -> [Reaction] { reactionsOf(d.string(forKey: "reactions_\(key)")) }
    static func saveReactions(_ key: String, _ list: [Reaction]) { d.set(reactionsJSON(list), forKey: "reactions_\(key)") }
    /// The one group pinned to the tab bar, between Chats and Settings (its id), or "". Only on this phone.
    static func pinnedGroup() -> String { d.string(forKey: "pinned_group") ?? "" }
    static func setPinnedGroup(_ id: String) { d.set(id, forKey: "pinned_group") }
    /// My own lists on the chat list (CustomList, ChatScreens.swift), in the order made. Only on this phone.
    static func customLists() -> [CustomList] {
        guard let data = d.data(forKey: "custom_lists"),
              let lists = try? JSONDecoder().decode([CustomList].self, from: data) else { return [] }
        return lists
    }
    static func saveCustomLists(_ lists: [CustomList]) {
        if let data = try? JSONEncoder().encode(lists) { d.set(data, forKey: "custom_lists") }
    }
    static func clearThread(_ peer: String) { if !peer.isEmpty { d.removeObject(forKey: "thread_\(peer)") } }

    /// Drop a self-destructed item from the durable transcript so it never comes back on reopen.
    static func removeThreadMedia(_ peer: String, _ mediaPath: String) {
        guard !peer.isEmpty, !mediaPath.isEmpty else { return }
        let keep = thread(peer).filter { ($0["media"] as? String) != mediaPath }
        if let out = try? JSONSerialization.data(withJSONObject: keep), let s = String(data: out, encoding: .utf8) {
            d.set(s, forKey: "thread_\(peer)")
        }
    }

    /// Drop one message (a burnt one) from the durable transcript, by its seal id.
    static func removeThreadMsg(_ peer: String, _ id: String) {
        guard !peer.isEmpty, !id.isEmpty else { return }
        let a = thread(peer)
        let keep = a.filter { ($0["id"] as? String) != id }
        if keep.count != a.count { saveThread(peer, keep) }
    }

    /// A self-destructing message was seen: its countdown runs to `destroyAt`, or (view once) it is `viewed`.
    static func startThreadBurn(_ peer: String, _ id: String, destroyAt: Int64, viewed: Bool) {
        guard !peer.isEmpty, !id.isEmpty else { return }
        var a = thread(peer)
        guard let i = a.firstIndex(where: { ($0["id"] as? String) == id }) else { return }
        if destroyAt > 0 { a[i]["destroy_at"] = destroyAt }
        if viewed { a[i]["viewed"] = true }
        saveThread(peer, a)
    }

    /// Messages that are gone, out of the transcript: view-once ones already seen here, and ones whose
    /// time ran out while the chat was closed (or scrolled away), which used to come back on reopen
    /// just long enough to burn again. Returns their files, to delete.
    static func dropBurnt(_ peer: String) -> [String] {
        guard !peer.isEmpty else { return [] }
        let a = thread(peer)
        var keep: [[String: Any]] = []
        var files: [String] = []
        let now = Int64(Date().timeIntervalSince1970)
        for o in a {
            let dz = (o["destroy_at"] as? NSNumber)?.int64Value ?? 0
            let onceSeen = ((o["burn_after"] as? NSNumber)?.int64Value ?? 0) == BURN_VIEW_ONCE && (o["viewed"] as? Bool) == true
            if onceSeen || (dz > 0 && dz <= now) {
                if let m = o["media"] as? String, !m.isEmpty { files.append(m) }
            } else {
                keep.append(o)
            }
        }
        if keep.count != a.count { saveThread(peer, keep) }
        return files
    }

    /// Keep a sent message under its seal id once it has one: a read receipt names the seal.
    static func renameThreadMsg(_ peer: String, _ from: String, _ to: String) {
        guard !peer.isEmpty, !from.isEmpty, !to.isEmpty else { return }
        var a = thread(peer)
        guard let i = a.firstIndex(where: { ($0["id"] as? String) == from }) else { return }
        a[i]["id"] = to
        saveThread(peer, a)
    }

    /// Mark one of MY sent messages read, because the other person told us so (mirror of
    /// Android's markThreadRead). A self-destruct counted from opening starts its countdown now.
    static func markThreadRead(_ peer: String, _ sealId: String) {
        guard !peer.isEmpty, !sealId.isEmpty else { return }
        var a = thread(peer)
        guard let i = a.firstIndex(where: { ($0["id"] as? String) == sealId && ($0["incoming"] as? Bool) != true }),
              (a[i]["read"] as? Bool) != true else { return }
        a[i]["read"] = true
        let burn = (a[i]["burn_after"] as? NSNumber)?.int64Value ?? 0
        if burn != 0 && ((a[i]["destroy_at"] as? NSNumber)?.int64Value ?? 0) == 0 {
            a[i]["destroy_at"] = burnDeadline(burn, Int64(Date().timeIntervalSince1970))
        }
        saveThread(peer, a)
    }

    /// Seals I have already sent a read receipt for. Persisted: "have I acknowledged this?" must
    /// survive the app being closed.
    static func hasReceipted(_ sealId: String) -> Bool { (d.stringArray(forKey: "receipted") ?? []).contains(sealId) }
    static func markReceipted(_ sealIds: [String]) {
        guard !sealIds.isEmpty else { return }
        var cur = Set(d.stringArray(forKey: "receipted") ?? [])
        cur.formUnion(sealIds)
        d.set(Array(cur), forKey: "receipted")
    }
    /// Incoming seal ids in this person's transcript: what opening the chat acknowledges.
    static func incomingSealIds(_ peer: String) -> [String] {
        thread(peer).compactMap { o in
            guard (o["incoming"] as? Bool) == true, let id = o["id"] as? String, !id.isEmpty else { return nil }
            return id
        }
    }
}

func loadOrCreateIdentity() -> [String: Any] {
    if let j = Store.identity() { return j }
    let json = SealCore.newIdentity("Me")
    Store.saveIdentity(json)
    return ((try? JSONSerialization.jsonObject(with: Data(json.utf8))) as? [String: Any]) ?? [:]
}
/// Parse a pasted/scanned contact code, tolerant of copy noise: strips whitespace/newlines and
/// auto-adds the "denvion:" prefix if the user copied only the card body. Returns nil if invalid.
func tryParseCard(_ code: String) -> [String: Any]? {
    let cleaned = code.components(separatedBy: .whitespacesAndNewlines).joined()
    guard !cleaned.isEmpty else { return nil }
    var candidates = cleaned.hasPrefix("denvion:") ? [cleaned] : [cleaned, "denvion:" + cleaned]
    // A shared message ("Add Tom on SoonLoop with this code: denvion:…"): just the code in it.
    if let r = code.range(of: "denvion:[1-9A-HJ-NP-Za-km-z]+", options: .regularExpression) {
        candidates.insert(String(code[r]), at: 0)
    }
    for cand in candidates {
        let res = SealCore.parseCard(cand)
        if let d = (try? JSONSerialization.jsonObject(with: Data(res.utf8))) as? [String: Any], (d["ok"] as? Bool) == true {
            return d
        }
    }
    return nil
}

func loadContacts() -> [Contact] {
    Store.mergeDuplicateContacts()
    return Store.contacts().map {
        Contact(name: $0["name"] as? String ?? "", address: $0["address"] as? String ?? "",
                devicePub: $0["device_pub"] as? String ?? "", identityPub: $0["identity_pub"] as? String ?? "",
                phone: $0["phone"] as? String ?? "")
    }
}

/// Where an opened message belongs (see `routeIncoming`).
struct Routed {
    /// Transcript key: the sender's identity pub, or "g:<id>" for a group.
    let key: String
    /// What to show: a group message without its envelope, a group change as a sentence.
    let text: String
    var from: String = ""
    var fromName: String = ""
    var sys: Bool = false
    var group: ChatGroup? = nil
    /// Self-destruct counted from when it's first seen, from the message's BurnMark; 0 = none.
    var burnAfter: Int64 = 0
    /// A group post to a circle (Circles.swift), its key; an Upcoming notice, when and for which circle.
    var section: String = ""
    var postKey: String = ""
    var opensAt: Int64 = 0
    var forSection: String = ""
}

/// A group message's notification title: the group, and the circle a post is for (Circles.swift).
func groupNotifyTitle(_ rt: Routed) -> String {
    guard let g = rt.group else { return "" }
    switch rt.section {
    case "": return g.name
    case SEC_ANN: return g.name + " · 📢 " + circleName(SEC_ANN, g)
    case SEC_SOON: return g.name + " · Coming up"
    default:
        let n = circleName(rt.section, g)
        return n.isEmpty ? g.name : g.name + " · " + n
    }
}

/// The name I know someone by: my contact name, else `fallback`.
func knownName(_ identityPub: String, _ fallback: String) -> String {
    let n = Store.contacts().first { ($0["identity_pub"] as? String) == identityPub }?["name"] as? String ?? ""
    return n.isEmpty ? fallback : n
}

/// A pin or unpin in chat `key` by `by` (named `who`; me included): onto the chat's pins (Pins.swift). A pin
/// also leaves a line in the chat, "Maya pinned a message" (its id `lineId`); returned, else nil.
@discardableResult
func applyPinOp(_ key: String, _ op: PinOp, by: String, me: String, who: String, lineId: String) -> String? {
    let targets = pinTargets(Store.thread(key), key: key, me: me)
    Store.savePins(key, pinsAfter(Store.pins(key), op, by: by, targets: targets, nowMs: Int64(Date().timeIntervalSince1970 * 1000)))
    guard op.pin else { return nil }
    let line = by == me ? "You pinned a message" : "\(who) pinned a message"
    Store.addThreadMsg(key, lineId, line, false, sys: true) // not unread: a note, like a group change
    return line
}

/// The name in a seal's sender card ("" if none).
func cardName(_ bundle: [String: Any]?) -> String {
    guard let code = bundle?["sender_card"] as? String, !code.isEmpty,
          let pj = (try? JSONSerialization.jsonObject(with: Data(SealCore.parseCard(code).utf8))) as? [String: Any],
          (pj["ok"] as? Bool) == true else { return "" }
    return pj["name"] as? String ?? ""
}

/// Route an opened message. A 1:1 message stays with its sender. A group message (Groups.swift)
/// brings the group up to date and goes to the group's transcript. nil = a group message this
/// phone must drop (not from a member).
func routeIncoming(me: String, sender: String, cardName: String, text: String) -> Routed? {
    guard let env = GroupEnvelope.parse(text) else {
        let (burn, t) = BurnMark.split(text)
        return Routed(key: sender, text: t, burnAfter: burn)
    }
    let fallback = env.group.member(sender)?.name ?? (cardName.isEmpty ? "Someone" : cardName)
    let name = knownName(sender, fallback)
    guard let up = applyGroupEnvelope(env, sender: sender, senderName: name, me: me) else {
        print("Groups: dropped a message for group \(env.group.id.prefix(8)) from \(sender.prefix(12))")
        return nil
    }
    // A message's burn time sits in front of its body, inside the envelope; a group change has none.
    let (burn, line) = up.system ? (Int64(0), up.line) : BurnMark.split(up.line)
    return Routed(key: up.group.key, text: line, from: sender, fromName: name, sys: up.system, group: up.group, burnAfter: burn,
                  section: up.section, postKey: up.key, opensAt: up.opensAt, forSection: up.forSection)
}

/// The line under a chat's name: its newest message.
func previewOf(_ o: [String: Any], group: Bool) -> String {
    if (o["sys"] as? Bool) == true { return o["text"] as? String ?? "" }
    // deleted for everyone (Edits.swift)
    if (o["deleted"] as? Bool) == true {
        return (o["incoming"] as? Bool) == true ? "🚫 This message was deleted" : "🚫 You deleted this message"
    }
    let text = ReplyMark.body(o["text"] as? String ?? "") // a reply shows as its own text
    let mime = o["mime"] as? String ?? ""
    let media = o["media"] as? String ?? ""
    var body: String
    let burn = (o["burn_after"] as? NSNumber)?.int64Value ?? 0
    if burn != 0 && (o["incoming"] as? Bool) == true {
        // Not shown in the list: it's meant to be seen in the chat, once.
        body = burn == BURN_VIEW_ONCE ? "👁 View-once message" : "💥 Disappearing message"
    } else if mime.isEmpty && media.isEmpty { body = text }
    else if (o["file"] as? Bool) == true || isFileMime(mime) { body = "📄 " + text }
    else if mime.hasPrefix("video") { body = "🎥 " + (text.isEmpty ? "Video" : text) }
    else { body = "📷 " + (text.isEmpty ? "Photo" : text) }
    body = body.components(separatedBy: "\n").first ?? body
    // an announcement (Circles.swift); an Upcoming notice says what it is itself
    let mark = (o["sec"] as? String) == SEC_ANN ? "📢 " : ""
    if (o["incoming"] as? Bool) != true { return mark + "You: " + body }
    if group {
        let who = o["from_name"] as? String ?? ""
        return mark + (who.isEmpty ? "Someone" : who) + ": " + body
    }
    return mark + body
}

/// The Chats tab: every conversation that has messages, and every group, newest first.
func buildChatRows(_ contacts: [Contact], _ groups: [ChatGroup]) -> [Chat] {
    let favs = Store.favourites()
    var rows: [Chat] = []
    var seen = Set<String>()
    for c in contacts where !c.identityPub.isEmpty && seen.insert(c.identityPub).inserted {
        let (last, unread) = Store.threadSummary(c.identityPub)
        // Someone never talked to is under New chat and Contacts, not here.
        guard let last else { continue }
        let ts = (last["ts"] as? NSNumber)?.doubleValue ?? 0
        rows.append(Chat(name: c.name, last: previewOf(last, group: false), time: chatTime(ts), unread: unread,
                         devicePub: c.devicePub, identityPub: c.identityPub, isContact: true,
                         ts: ts, fav: favs.contains(c.identityPub)))
    }
    for g in groups {
        let (last, unread) = Store.threadSummary(g.key)
        let ts = last.flatMap { ($0["ts"] as? NSNumber)?.doubleValue } ?? Double(g.version) / 1000
        rows.append(Chat(name: g.name, last: last.map { previewOf($0, group: true) } ?? "", time: chatTime(ts),
                         unread: unread, identityPub: g.key, group: g.id, ts: ts, fav: favs.contains(g.key)))
    }
    return rows.sorted { $0.ts > $1.ts }
}

/// A saved person's contact code, made again from their keys and the name I keep them under (the
/// same bytes as seal-core's ContactCard: version 1, chain 7789, identity key, device key, name;
/// base58). So the QR on Edit contact always matches what is typed above it.
func contactCode(identityPub: String, devicePub: String, name: String) -> String {
    func hex(_ s: String) -> [UInt8]? {
        guard s.count == 64 else { return nil }
        var out: [UInt8] = []; var i = s.startIndex
        while i < s.endIndex {
            let j = s.index(i, offsetBy: 2)
            guard let b = UInt8(s[i..<j], radix: 16) else { return nil }
            out.append(b); i = j
        }
        return out
    }
    guard let idp = hex(identityPub), let dvp = hex(devicePub) else { return "" }
    var bytes: [UInt8] = [1]
    var chain: UInt64 = 7789
    for _ in 0..<8 { bytes.append(UInt8(chain & 0xff)); chain >>= 8 }
    bytes += idp + dvp + Array(name.utf8)
    let alphabet = Array("123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz")
    var digits: [UInt8] = [] // base58, least significant first
    for b in bytes {
        var carry = Int(b)
        for k in digits.indices { carry += Int(digits[k]) << 8; digits[k] = UInt8(carry % 58); carry /= 58 }
        while carry > 0 { digits.append(UInt8(carry % 58)); carry /= 58 }
    }
    var out = String(repeating: "1", count: bytes.prefix { $0 == 0 }.count)
    for d in digits.reversed() { out.append(alphabet[Int(d)]) }
    return "denvion:" + out
}

func qrImage(_ text: String) -> Image? {
    let filter = CIFilter.qrCodeGenerator()
    filter.message = Data(text.utf8)
    guard let output = filter.outputImage?.transformed(by: CGAffineTransform(scaleX: 8, y: 8)),
          let cg = CIContext().createCGImage(output, from: output.extent) else { return nil }
    return Image(decorative: cg, scale: 1, orientation: .up)
}

// ── Configurable backend: relay + 3 gateways + directory all live on ONE host. ──
// Default = the live backbone (RPC1 is the "default host"). Override it in Settings — e.g.
// "127.0.0.1" for services on the simulator's own Mac. Only a hostname/IP; ports are fixed.
// The servers only ever see ciphertext + hashes, never keys or plaintext.
// (http needs an NSAppTransportSecurity / NSAllowsLocalNetworking exception in Info.plist.)
enum Server {
    static let defaultHost = "139.99.144.207" // RPC1
    /// Where the chat services ran before they moved off the validators (2026-12). A saved
    /// Settings value equal to one of these means "the default", not a machine the user pinned,
    /// so phones that saved the old default follow the move instead of losing their backend.
    static let legacyDefaultHosts: Set<String> = ["51.79.176.134", "139.99.150.23", "51.79.162.80"]
    static var host: String {
        get {
            let saved = UserDefaults.standard.string(forKey: "server_host") ?? defaultHost
            return legacyDefaultHosts.contains(saved.trimmingCharacters(in: .whitespaces)) ? defaultHost : saved
        }
        set { UserDefaults.standard.set(newValue.trimmingCharacters(in: .whitespaces), forKey: "server_host") }
    }
}

/// Gossip-backed WCAHT validator discovery. Bootstrap nodes are recovery roots only: every
/// refresh learns the current online validator HTTP endpoints, verifies chain 7789 and voting
/// status against each node's own `/health`, then atomically replaces the RPC read pool.
/// Skyreach gateways are deliberately not discovered here because holding a key share is a
/// separately authenticated/staked service role, not an automatic validator privilege.
actor ValidatorDiscovery {
    static let shared = ValidatorDiscovery()
    private static let bootstrap = [
        "http://139.99.150.23:8901",
        "http://51.79.176.134:8901",
        "http://51.79.162.80:8901",
    ]
    private static let cacheKey = "wcaht_discovered_rpc_urls"
    private var active: [String]
    private var lastRefresh = Date.distantPast

    private init() {
        let cached = UserDefaults.standard.stringArray(forKey: Self.cacheKey) ?? []
        active = Self.unique(cached.compactMap(Self.normalise) + Self.bootstrap)
    }

    func rpcURLs() async -> [String] {
        if Date().timeIntervalSince(lastRefresh) >= 30 { await refresh() }
        return active
    }

    private func refresh() async {
        let known = Self.unique(active + Self.bootstrap)
        var advertised: [String] = []
        var receivedMembership = false

        // A reachable member's endpoint is also retained because the cluster view omits the
        // source validator's own http_url.
        for base in known {
            guard let root = await Self.json("\(base)/api/cluster/validators"),
                  let validators = root["validators"] as? [[String: Any]] else { continue }
            advertised.append(base)
            for validator in validators where validator["is_online"] as? Bool == true {
                if let raw = validator["http_url"] as? String, let url = Self.normalise(raw) {
                    advertised.append(url)
                }
            }
            receivedMembership = true
            break
        }

        let candidates = Array(Self.unique(receivedMembership ? advertised : known).prefix(16))
        let healthy = await withTaskGroup(of: (String, Bool).self, returning: Set<String>.self) { group in
            for base in candidates {
                group.addTask { (base, await Self.isHealthyValidator(base)) }
            }
            var accepted = Set<String>()
            for await (base, ok) in group where ok { accepted.insert(base) }
            return accepted
        }
        let refreshed = candidates.filter(healthy.contains)
        if !refreshed.isEmpty {
            active = refreshed
            UserDefaults.standard.set(refreshed, forKey: Self.cacheKey)
        }
        lastRefresh = Date()
    }

    private static func isHealthyValidator(_ base: String) async -> Bool {
        guard let health = await json("\(base)/health"),
              health["status"] as? String == "ok",
              let clock = health["consensus_clock"] as? [String: Any],
              (clock["evm_chain_id"] as? NSNumber)?.int64Value == 7789,
              let node = health["node"] as? [String: Any],
              node["is_voting_validator"] as? Bool == true,
              ((health["finalized_slot"] as? NSNumber)?.int64Value ?? 0) > 0 else { return false }
        return true
    }

    private static func json(_ raw: String) async -> [String: Any]? {
        guard let url = URL(string: raw) else { return nil }
        var request = URLRequest(url: url)
        request.timeoutInterval = 2.5
        guard let (data, response) = try? await URLSession.shared.data(for: request),
              (response as? HTTPURLResponse)?.statusCode == 200 else { return nil }
        return (try? JSONSerialization.jsonObject(with: data)) as? [String: Any]
    }

    private static func normalise(_ raw: String) -> String? {
        guard var parts = URLComponents(string: raw.trimmingCharacters(in: .whitespacesAndNewlines)),
              ["http", "https"].contains(parts.scheme?.lowercased() ?? ""),
              parts.user == nil, parts.password == nil,
              let host = parts.host, !host.isEmpty,
              let port = parts.port, (1024...65535).contains(port) else { return nil }
        parts.path = ""; parts.query = nil; parts.fragment = nil
        return parts.string?.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
    }

    private static func unique(_ values: [String]) -> [String] {
        var seen = Set<String>()
        return values.filter { seen.insert($0).inserted }
    }
}

func chainRPCURLs() async -> [String] {
    if serverPinned { return ["http://\(Server.host):8901"] }
    return await ValidatorDiscovery.shared.rpcURLs()
}
// Replicated directories (gossip + persist server-side): register to ALL, look up on ANY.
var directoryURLs: [String] { nodeHosts.map { "http://\($0):9988" } }
// Sixteen fixed message shards. The shard selects the port, and rotating host ownership spreads
// active work while preserving ordered failover. Legacy :9300 remains last during migration.
func batcherURLs(for sealId: String) -> [String] {
    let shard = SealCore.batchShard(sealId)
    guard (0..<16).contains(shard) else { return [] }
    let port = 9400 + shard
    if serverPinned { return ["http://\(Server.host):\(port)", "http://\(Server.host):9300"] }
    let first = shard % nodeHosts.count
    let ordered = nodeHosts.indices.map { nodeHosts[(first + $0) % nodeHosts.count] }
    return ordered.map { "http://\($0):\(port)" } + nodeHosts.map { "http://\($0):9300" }
}

func directoryLookup(_ phone: String) async -> [String: Any]? {
    let commitJson = SealCore.phoneCommitment(phone)
    guard let cd = (try? JSONSerialization.jsonObject(with: Data(commitJson.utf8))) as? [String: Any],
          let commit = cd["phone_commitment"] as? String else { return nil }
    // try each directory node until one answers (any replica resolves — survives a node outage).
    for base in directoryURLs {
        guard let url = URL(string: "\(base)/lookup/\(commit)"),
              let (data, resp) = try? await URLSession.shared.data(from: url),
              (resp as? HTTPURLResponse)?.statusCode == 200,
              let body = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              let card = body["card"] as? String else { continue }
        let res = SealCore.parseCard(card)
        if let d = (try? JSONSerialization.jsonObject(with: Data(res.utf8))) as? [String: Any], (d["ok"] as? Bool) == true {
            return d
        }
    }
    return nil
}

/// Publish my phone → my card to every directory (server stores only the hash; they also gossip).
func directoryPublish(_ phone: String, _ card: String) async -> Bool {
    let commitJson = SealCore.phoneCommitment(phone)
    guard let cd = (try? JSONSerialization.jsonObject(with: Data(commitJson.utf8))) as? [String: Any],
          let commit = cd["phone_commitment"] as? String,
          let payload = try? JSONSerialization.data(withJSONObject: ["commitment": commit, "card": card]) else { return false }
    var ok = false
    for base in directoryURLs {
        guard let url = URL(string: "\(base)/register") else { continue }
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.httpBody = payload
        if let (_, resp) = try? await URLSession.shared.data(for: req), (resp as? HTTPURLResponse)?.statusCode == 200 {
            ok = true
        }
    }
    return ok
}

// The chat backbone runs on the two RPC servers (RPC1, RPC2), not on validators, so a chat bug
// or traffic spike can never slow block production. Either server can be down and messages
// still send and deliver.
let nodeHosts = ["139.99.144.207", "51.89.43.171"]
// 3 gateways (any 2 of 3 open a message) on two machines, so RPC1 holds two of them. The key
// shares are encrypted to the recipient's device: no gateway, and no machine holding two, can
// read a message. What two-on-one-machine weakens is only the release rule (RPC1 alone could
// release a timed message early), and opening needs RPC1 up.
private let gatewayEndpoints = [
    "http://139.99.144.207:9201",
    "http://51.89.43.171:9201",
    "http://139.99.144.207:9202",
]
/// True when Settings points us at one specific machine instead of the live backbone.
private var serverPinned: Bool { !Server.host.isEmpty && Server.host != Server.defaultHost }

// Replicated relays: ship the ciphertext to ALL, read from ALL (merge) — delivery survives any
// node outage as long as one relay that got the message is up.
// Pinned to one host (dev/self-host), everything runs on that machine instead.
var relayURLs: [String] { serverPinned ? ["http://\(Server.host):9200"] : nodeHosts.map { "http://\($0):9200" } }
// 3 gateways (t=2 of 3), see gatewayEndpoints. Pinned to one host they sit on consecutive
// ports — convenient for a local stack, but NOT independent, so dev only.
var gatewayURLs: [String] {
    serverPinned
        ? ["http://\(Server.host):9201", "http://\(Server.host):9202", "http://\(Server.host):9203"]
        : gatewayEndpoints
}

// ───────────────────────── media blob transport ─────────────────────────────
// Upload/download of encrypted pieces lives in FastMedia.swift (Pieces, PreSend, Prefetch):
// each piece goes to ONE relay (the nearest) and the relays copy it between themselves.

@discardableResult
func httpPost(_ urlStr: String, _ body: String) async -> Int {
    guard let url = URL(string: urlStr) else { return -1 }
    var req = URLRequest(url: url)
    req.httpMethod = "POST"
    req.setValue("application/json", forHTTPHeaderField: "Content-Type")
    req.httpBody = body.data(using: .utf8)
    guard let (_, resp) = try? await URLSession.shared.data(for: req) else { return -1 }
    return (resp as? HTTPURLResponse)?.statusCode ?? -1
}
/// Tell the sender we have read their message (mirror of Android's sendReadReceipts). A receipt is
/// NOT a seal: a tiny marker dropped in the sender's own mailbox saying "seal X was read", with no
/// content. Their mailbox comes from the device key in the card that came with their message.
func sendReadReceipts(_ peerDevicePub: String, _ sealIds: [String], _ myIdentityPub: String) async {
    guard !peerDevicePub.isEmpty, !sealIds.isEmpty else { return }
    let j = SealCore.mailboxTag(peerDevicePub)
    guard let d = (try? JSONSerialization.jsonObject(with: Data(j.utf8))) as? [String: Any],
          let tag = d["mailbox_tag"] as? String, !tag.isEmpty else { return }
    for sid in sealIds where !sid.isEmpty {
        // "rcpt-<seal>": unique, so the relay dedups it like any item
        let item: [String: Any] = ["seal_id": "rcpt-\(sid)", "receipt": ["read_seal": sid, "by": myIdentityPub]]
        guard let data = try? JSONSerialization.data(withJSONObject: item),
              let body = String(data: data, encoding: .utf8) else { continue }
        for r in relayURLs { await httpPost("\(r)/inbox/\(tag)", body) }
    }
}
func httpGet(_ urlStr: String) async -> String? {
    guard let url = URL(string: urlStr),
          let (data, resp) = try? await URLSession.shared.data(from: url),
          (resp as? HTTPURLResponse)?.statusCode == 200 else { return nil }
    return String(data: data, encoding: .utf8)
}
/// Mailbox poll interval while a conversation is on screen. A poll is one small GET per relay;
/// at 3 s the wait for the next poll alone added up to 3 s to every message.
let CONVERSATION_POLL_NANOS: UInt64 = 1_500_000_000
/// Mailbox poll interval on the chat list (no conversation open).
let CHAT_LIST_POLL_NANOS: UInt64 = 2_000_000_000

/// The signed leaf + sender key a gateway reads the timelock window from (`/finalize` body).
func finalizeWindow(_ bundle: [String: Any]?) -> String {
    guard let b = bundle, let leaf = b["signed_leaf"] else { return "{}" }
    let payload: [String: Any] = ["signed_leaf": leaf, "sender_id_pub": b["sender_id_pub"] as? String ?? ""]
    return (try? JSONSerialization.data(withJSONObject: payload)).flatMap { String(data: $0, encoding: .utf8) } ?? "{}"
}

/// Ship a seal; returns true only when one batcher, one relay, and a threshold of gateways accept it.
///
/// The batcher, the relays and the gateways are independent, so they are contacted at the same
/// time. Done one after another (as before) a send cost about ten WAN round trips, several of
/// them to the far server, before the message was fully out.
@discardableResult
func shipSeal(_ ship: [String: Any], leafQueued: Bool = false) async -> Bool {
    let tag = ship["mailbox_tag"] as? String ?? ""
    let sealId = ship["seal_id"] as? String ?? ""
    let bundle = ship["bundle"] as? [String: Any]
    // sealed while typing: its batch proof may already be here (see CarriedProofs)
    let carried = CarriedProofs.take(sealId).flatMap { (try? JSONSerialization.jsonObject(with: Data($0.utf8))) }
    // carry seal_id alongside the ciphertext so the recipient (who has neither) can collect shares.
    let itemJSON: String? = ship["bundle"]
        .flatMap { b -> Data? in
            var item: [String: Any] = ["seal_id": sealId, "bundle": b]
            if let carried { item["anchor_proof"] = carried }
            return try? JSONSerialization.data(withJSONObject: item)
        }
        .flatMap { String(data: $0, encoding: .utf8) }
    // The timelock travels to the gateways as the SIGNED LEAF, not as bare numbers: the
    // gateway verifies the sender signature and reads the window out of the leaf, so nobody
    // else can install a different one.
    let window = finalizeWindow(bundle)
    let shareBodies: [String] = ((ship["shares"] as? [Any]) ?? []).compactMap { sh in
        (try? JSONSerialization.data(withJSONObject: sh)).flatMap { String(data: $0, encoding: .utf8) }
    }
    let gws = gatewayURLs
    let relays = relayURLs

    // Submit once to the canonical batcher. Later entries are failovers, not extra anchors.
    // Started first: the anchor (what the recipient waits for) cannot begin before the leaf.
    // (An empty bundle has no signed leaf, which submitLeafForBatching answers with false.)
    // A message sealed while its text was being typed (PreSeal) handed its leaf over then.
    async let batchAccepted: Bool = queueLeafUnlessAlready(leafQueued, sealId, bundle ?? [:])
    // replicate to every relay so any one of them can serve the recipient.
    async let relayOk: Bool = withTaskGroup(of: Bool.self) { group in
        guard let s = itemJSON else { return false }
        for r in relays { group.addTask { (200..<300).contains(await httpPost("\(r)/inbox/\(tag)", s)) } }
        var any = false
        for await ok in group { any = any || ok }
        return any
    }
    // Per gateway the order stays deposit THEN finalize (finalize checks the leaf against the
    // held share); different gateways run side by side.
    async let depositedShares: Int = withTaskGroup(of: Bool.self) { group in
        for (i, s) in shareBodies.enumerated() where i < gws.count {
            let gw = gws[i]
            group.addTask {
                let held = (200..<300).contains(await httpPost("\(gw)/deposit", s))
                await httpPost("\(gw)/finalize/\(sealId)", window)
                return held
            }
        }
        var n = 0
        for await held in group { if held { n += 1 } }
        return n
    }
    let signedLeaf = bundle?["signed_leaf"] as? [String: Any]
    let leaf = signedLeaf?["leaf"] as? [String: Any]
    let threshold = max(1, leaf?["threshold_t"] as? Int ?? 2)
    let (b, r, d) = await (batchAccepted, relayOk, depositedShares)
    return r && b && d >= threshold
}
private func queueLeafUnlessAlready(_ queued: Bool, _ sealId: String, _ bundle: [String: Any]) async -> Bool {
    if queued { return true }
    return await submitLeafForBatching(sealId, bundle)
}
// ───────────────────────────── media send / receive ─────────────────────────
//
// The picked file is written into the app's cache so Rust can chunk-encrypt it by path, and
// ONLY the encrypted chunks are uploaded. The readable original never leaves the device.

private var cacheDir: URL { FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0] }
private var mediaDir: URL {
    let d = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0].appendingPathComponent("media")
    try? FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
    return d
}

/// A deliberately TINY thumbnail: it is sealed inside the manifest, so only the recipient ever
/// sees it — and keeping it small is what makes it a blur rather than a readable preview
/// (spec §10.3: never a readable thumbnail for a locked item).
func buildPreview(_ src: URL, isVideo: Bool) -> URL? {
    var image: UIImage?
    if isVideo {
        let asset = AVURLAsset(url: src)
        let gen = AVAssetImageGenerator(asset: asset)
        gen.appliesPreferredTrackTransform = true
        if let cg = try? gen.copyCGImage(at: .zero, actualTime: nil) { image = UIImage(cgImage: cg) }
    } else {
        image = UIImage(contentsOfFile: src.path)
    }
    guard let img = image else { return nil }
    let size = CGSize(width: 32, height: 32)
    let small = UIGraphicsImageRenderer(size: size).image { _ in img.draw(in: CGRect(origin: .zero, size: size)) }
    guard let data = small.jpegData(compressionQuality: 0.6) else { return nil }
    let out = cacheDir.appendingPathComponent("preview-\(UUID().uuidString).jpg")
    try? data.write(to: out)
    return out
}

/// Long edge, in points, of a photo as actually sent. WhatsApp uses ~1600, Telegram ~1280.
let sendMaxEdge: CGFloat = 1600
let sendJpegQuality: CGFloat = 0.8

/// Resize and re-encode a picked photo before it is sealed.
///
/// A phone camera file is 3–12 MB, and every byte of it gets encrypted, split into 1 MiB chunks,
/// and pushed to the relay — then pulled down again by the recipient. At 1600px/q80 the same
/// picture is a few hundred KB with no visible difference on a phone screen, which is most of the
/// reason a photo takes as long as it does to arrive.
///
/// Re-encoding also drops every EXIF tag, GPS coordinates included — a real win for a sealed
/// messenger. `UIImage` drawing already resolves orientation, so rotation lands in the pixels.
///
/// Returns nil when the original should be sent as-is (video, undecodable, or already smaller).
func compressForSend(_ src: URL, isVideo: Bool) -> URL? {
    if isVideo { return nil } // re-encoding video is a different job entirely; sent untouched
    guard let img = UIImage(contentsOfFile: src.path) else { return nil }
    let longEdge = max(img.size.width, img.size.height)
    let scale = longEdge > sendMaxEdge ? sendMaxEdge / longEdge : 1
    let target = CGSize(width: max(img.size.width * scale, 1), height: max(img.size.height * scale, 1))
    let resized = UIGraphicsImageRenderer(size: target).image { _ in
        img.draw(in: CGRect(origin: .zero, size: target))
    }
    guard let data = resized.jpegData(compressionQuality: sendJpegQuality) else { return nil }
    // A picture already smaller than what we would produce is left exactly as it is.
    let originalSize = (try? FileManager.default.attributesOfItem(atPath: src.path)[.size] as? Int) ?? nil
    if let orig = originalSize, data.count >= orig { return nil }
    let out = cacheDir.appendingPathComponent("send-\(UUID().uuidString).jpg")
    guard (try? data.write(to: out)) != nil else { return nil }
    return out
}

/// A video picked from the library, delivered as a FILE rather than as `Data` — a 40 MB
/// clip loaded as `Data` would sit in memory in full, and Rust wants a path anyway.
struct PickedMovie: Transferable {
    let url: URL
    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(contentType: .movie) { movie in
            SentTransferredFile(movie.url)
        } importing: { received in
            let dest = FileManager.default.temporaryDirectory.appendingPathComponent("pick-\(UUID().uuidString).mov")
            try? FileManager.default.removeItem(at: dest)
            try FileManager.default.copyItem(at: received.file, to: dest)
            return Self(url: dest)
        }
    }
}

/// Decoded thumbnails, cached by path. A bubble's body re-runs on every scroll pass, and
/// re-decoding a multi-megabyte image each time makes the list crawl.
enum MediaThumbs {
    private static let cache = NSCache<NSString, UIImage>()

    static func thumb(path: String, isVideo: Bool) -> UIImage? {
        guard !path.isEmpty else { return nil }
        if let hit = cache.object(forKey: path as NSString) { return hit }
        var image: UIImage?
        if isVideo {
            let gen = AVAssetImageGenerator(asset: AVURLAsset(url: URL(fileURLWithPath: path)))
            gen.appliesPreferredTrackTransform = true
            if let cg = try? gen.copyCGImage(at: .zero, actualTime: nil) { image = UIImage(cgImage: cg) }
        } else {
            image = UIImage(contentsOfFile: path)
        }
        if let img = image { cache.setObject(img, forKey: path as NSString) }
        return image
    }
}

/// Receive one media seal: open the manifest, fetch every chunk the relay is holding, then
/// decrypt and reassemble. Returns (localPath, mime, caption), or nil while it is still locked or the
/// chunks have not all arrived — the caller simply retries on the next poll.
/// (decrypted file, mime, caption, kind: "image" | "video" | "file" | …), or nil.
func receiveMedia(_ deviceSeed: String, _ sealId: String, _ bundle: String, _ shares: String, _ slot: Int64) async -> (String, String, String, String)? {
    let previewPath = cacheDir.appendingPathComponent("pv-\(sealId).jpg").path
    let infoStr = SealCore.openMediaInfo(deviceSeed, bundle, shares, previewPath, slot)
    guard let info = (try? JSONSerialization.jsonObject(with: Data(infoStr.utf8))) as? [String: Any],
          (info["ok"] as? Bool) == true,
          let hashes = info["chunks"] as? [String] else { return nil } // locked, or shares pending

    // With Send-before-Send the chunks are usually here already: Prefetch (FastMedia.swift)
    // pulled them into this same folder while the sender was still recording.
    let chunkDir = cacheDir.appendingPathComponent("chunks/\(sealId)")
    try? FileManager.default.createDirectory(at: chunkDir, withIntermediateDirectories: true)
    let missing = hashes.filter { !FileManager.default.fileExists(atPath: chunkDir.appendingPathComponent($0).path) }
    if !missing.isEmpty, !(await Pieces.fetchAll(chunkDir, missing)) { return nil }
    print("FastMedia: receive \(sealId.prefix(12)): \(hashes.count - missing.count) of \(hashes.count) piece(s) were already here")

    let mime = info["mime_type"] as? String ?? "application/octet-stream"
    let kind = info["kind"] as? String ?? ""
    // A document keeps its own extension (as on Android), so the app that opens it knows it. Its
    // name may sit behind a group envelope or a burn mark: take what follows the last of those.
    var packed = info["caption"] as? String ?? ""
    if let i = packed.lastIndex(where: { $0 == "\u{3}" || $0 == "\u{10}" }) { packed = String(packed[packed.index(after: i)...]) }
    let fileExt = (splitFileCaption(packed).0 as NSString).pathExtension
    let ext = kind == "file" ? (fileExt.isEmpty ? "bin" : String(fileExt.prefix(10)))
        : mime.hasPrefix("video") ? "mp4" : (mime.contains("png") ? "png" : "jpg")
    let out = mediaDir.appendingPathComponent("\(sealId).\(ext)")
    let doneStr = SealCore.openMediaFile(deviceSeed, bundle, shares, chunkDir.path, out.path, slot)
    guard let done = (try? JSONSerialization.jsonObject(with: Data(doneStr.utf8))) as? [String: Any],
          (done["ok"] as? Bool) == true else {
        // A stored chunk that is not the one the manifest names (a bad relay or a damaged file)
        // would otherwise be skipped as "already here" on every retry, forever.
        let reason = ((try? JSONSerialization.jsonObject(with: Data(doneStr.utf8))) as? [String: Any])?["reason"] as? String ?? ""
        if let r = reason.range(of: #"chunk (\d+) does not match"#, options: .regularExpression) {
            let digits = reason[r].split(separator: " ")[1]
            if let bad = Int(digits), hashes.indices.contains(bad) {
                try? FileManager.default.removeItem(at: chunkDir.appendingPathComponent(hashes[bad]))
            }
        }
        return nil
    }
    try? FileManager.default.removeItem(at: chunkDir) // plaintext assembled; ciphertext is dead weight
    return (out.path, mime, info["caption"] as? String ?? "", kind)
}

/// Every {seal_id, bundle} item for my mailbox, merged + deduped by seal_id across the relays.
/// Only what is new is downloaded (see InboxSync in FastText.swift); typing notes ride along.
func fetchInboxAll(_ tag: String, _ myDevicePub: String) async -> [[String: Any]] {
    await InboxSync.shared.fetch(tag, myDevicePub)
}
/// The chain's current finalised slot, read from a WCAHT node's /health. Sealing uses it to
/// put a chain-time floor in the leaf. 0 means "couldn't reach a node" — the seal still carries
/// its signed wall-clock window, it just has no chain floor.
func finalizedSlot() async -> Int64 {
    for rpc in await chainRPCURLs() {
        guard let body = await httpGet("\(rpc)/health"),
              let d = (try? JSONSerialization.jsonObject(with: Data(body.utf8))) as? [String: Any],
              let v = (d["finalized_slot"] as? NSNumber)?.int64Value, v > 0 else { continue }
        return v
    }
    return 0
}

/// The chain slot at which THIS seal was anchored, verified by us.
///
/// Fetches the message's Merkle proof from a batcher and the named transaction from a WCAHT
/// node, then verifies leaf -> proof -> batch root -> transaction in Rust. A batch transaction
/// commits the root, not the individual leaf hash. 0 = not provable yet; -1 = contradictory.
func verifiedAnchorSlot(_ sealId: String, _ bundle: String, carried: String? = nil) async -> Int64 {
    // The sender's app fetched the batch proof while the user was still reading over the message
    // and sent it along (see CarriedProofs). It proves nothing by itself: it is checked against
    // the chain exactly like a proof from a batcher, and only saves asking a batcher that may sit
    // on the other side of the world. A carried proof that does not check out is ignored.
    if let carried {
        let slot = await checkProof(bundle, carried)
        if slot > 0 { return slot }
    }
    // A proof may live on whichever shard host accepted the submission. Ask them all at once and
    // check each proof AS IT ARRIVES: it normally sits on one host, and waiting on the other
    // (possibly far) host first only added delay.
    let batchers = batcherURLs(for: sealId)
    let proofStream = AsyncStream<String?> { cont in
        let task = Task {
            await withTaskGroup(of: String?.self) { group in
                for b in batchers { group.addTask { await httpGet("\(b)/proof/\(sealId)") } }
                for await p in group { cont.yield(p) }
            }
            cont.finish()
        }
        cont.onTermination = { _ in task.cancel() }
    }
    for await answer in proofStream {
        guard let proofJson = answer else { continue }
        let slot = await checkProof(bundle, proofJson)
        if slot != 0 { return slot }
    }
    return 0
}

/// Check one batch proof against the chain: the anchor slot, 0 = not verifiable (yet), or -1 = a
/// contradictory proof/transaction that must never be opened.
func checkProof(_ bundle: String, _ proofJson: String) async -> Int64 {
    let permanentReasons: Set<String> = [
        "proof is for a different leaf",
        "proof/leaf seal_id mismatch",
        "proof does not reconstruct the root",
        "anchor transaction does not match proof signature",
        "anchor commits a different batch root",
        "proof slot does not match anchor transaction",
    ]
    do {
        guard let proof = (try? JSONSerialization.jsonObject(with: Data(proofJson.utf8))) as? [String: Any],
              let sig = proof["anchor_signature"] as? String, !sig.isEmpty else { return 0 }
        for rpc in await chainRPCURLs() {
            // the transaction and the node's finality are independent reads: one round trip
            async let txRequest = httpGet("\(rpc)/transaction/\(sig)")
            async let healthRequest = httpGet("\(rpc)/health")
            let (txAnswer, healthAnswer) = await (txRequest, healthRequest)
            guard let txJson = txAnswer,
                  let health = healthAnswer,
                  let healthJson = (try? JSONSerialization.jsonObject(with: Data(health.utf8))) as? [String: Any]
            else { continue }
            let finalized = (healthJson["finalized_slot"] as? NSNumber)?.int64Value ?? 0
            let r = SealCore.verifyBatchedAnchor(bundle, proofJson, txJson, finalized)
            if let v = (try? JSONSerialization.jsonObject(with: Data(r.utf8))) as? [String: Any] {
                if (v["ok"] as? Bool) == true {
                    return (v["anchor_slot"] as? NSNumber)?.int64Value ?? 0
                }
                if let reason = v["reason"] as? String, permanentReasons.contains(reason) { return -1 }
            }
        }
    }
    return 0
}

/// Hand this message's signed leaf to one batcher. The list is canonical-first and the remaining
/// entries are failovers, so a successful send creates one anchor transaction rather than three.
func submitLeafForBatching(_ sealId: String, _ bundle: [String: Any]) async -> Bool {
    guard let leaf = bundle["signed_leaf"] else { return false }
    let payload: [String: Any] = ["signed_leaf": leaf, "sender_id_pub": bundle["sender_id_pub"] as? String ?? ""]
    guard let d = try? JSONSerialization.data(withJSONObject: payload),
          let s = String(data: d, encoding: .utf8) else { return false }
    for b in batcherURLs(for: sealId) {
        // /leaf can queue while anchoring is degraded; /health decides whether to fail over
        // (checked ahead of time for a staged send, see batcherReady in FastText.swift).
        guard await batcherReady(b) else { continue }
        if (200..<300).contains(await httpPost("\(b)/leaf", s)) { return true }
        BatcherReady.forget(b)
    }
    return false
}

/// The batched proof for this seal, verified against our OWN leaf. nil while no batcher has
/// anchored it yet — a 425 pending is normal, not an error.
func fetchVerifiedProof(_ sealId: String, _ bundle: String) async -> Int64? {
    for b in batcherURLs(for: sealId) {
        guard let body = await httpGet("\(b)/proof/\(sealId)") else { continue }
        let r = SealCore.verifySealProof(bundle, body)
        if let v = (try? JSONSerialization.jsonObject(with: Data(r.utf8))) as? [String: Any],
           (v["ok"] as? Bool) == true {
            return (v["finalized_slot"] as? NSNumber)?.int64Value
        }
    }
    return nil
}

/// The shares the gateways will release right now, asked of all gateways at once. Returns as
/// soon as `threshold` are in hand, so a slow or far gateway no longer holds up a message the
/// nearer ones can already open (the remaining requests are cancelled).
func collectReleasedShares(_ sealId: String, threshold: Int) async -> [Any] {
    let gws = gatewayURLs
    // Child tasks hand back the raw body (a Sendable String); it is parsed here.
    return await withTaskGroup(of: String?.self) { group in
        for gw in gws {
            group.addTask { await httpGet("\(gw)/release/\(sealId)") }
        }
        var all: [Any] = []
        for await body in group {
            guard let body,
                  let arr = (try? JSONSerialization.jsonObject(with: Data(body.utf8))) as? [Any] else { continue }
            all.append(contentsOf: arr)
            if all.count >= threshold { group.cancelAll(); break }
        }
        return all
    }
}

/// Collect a threshold of key shares. If a first round comes up short, repeat the signed
/// `/finalize` on every gateway (a gateway that answered "wait" asks the chain again) and fetch
/// once more — the same as the Android app.
func collectShares(_ sealId: String, bundle: [String: Any]? = nil) async -> String {
    let leaf = (bundle?["signed_leaf"] as? [String: Any])?["leaf"] as? [String: Any]
    let threshold = max(1, leaf?["threshold_t"] as? Int ?? 2)
    var all = await collectReleasedShares(sealId, threshold: threshold)
    if all.count < threshold, let bundle {
        let window = finalizeWindow(bundle)
        let gws = gatewayURLs
        await withTaskGroup(of: Void.self) { group in
            for gw in gws { group.addTask { _ = await httpPost("\(gw)/finalize/\(sealId)", window) } }
        }
        all = await collectReleasedShares(sealId, threshold: threshold)
    }
    if let d = try? JSONSerialization.data(withJSONObject: all), let s = String(data: d, encoding: .utf8) { return s }
    return "[]"
}

// ── local notifications for inbound messages ──
// The delegate lets notifications show as a banner even while the app is foregrounded
// (the poller runs in-app), matching Android's heads-up behaviour.
final class NotifDelegate: NSObject, UNUserNotificationCenterDelegate {
    static let shared = NotifDelegate()
    func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification,
                                withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void) {
        // a relay's "New message" (Push.swift): the open app reads it and shows its own, with the name
        completionHandler(isWakeAlert(notification) ? [] : [.banner, .sound])
    }

    /// The incoming call's notification (Calls.swift): Answer, Decline, or a tap (the app opens on it).
    func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse,
                                withCompletionHandler completionHandler: @escaping () -> Void) {
        if let room = response.notification.request.content.userInfo["call_room"] as? String {
            let action = response.actionIdentifier
            Task { @MainActor in Calls.shared.fromNotification(room: room, action: action) }
        }
        completionHandler()
    }
}
func requestNotifs() {
    UNUserNotificationCenter.current().delegate = NotifDelegate.shared
    UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge]) { _, _ in }
    Calls.registerCategory()
}
/// `sealId`: the message's seal id, so a delete for everyone can take the notification away (Edits.swift).
func notifyMessage(_ title: String, _ body: String, sealId: String = "") {
    let c = UNMutableNotificationContent()
    c.title = title; c.body = body
    // my status is Do not disturb (Presence.swift): shown, without a sound
    c.sound = presenceQuiet() ? nil : .default
    if presenceQuiet() { c.interruptionLevel = .passive }
    UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: sealId.isEmpty ? UUID().uuidString : sealId, content: c, trigger: nil))
}

// ─────────────────────────────── root nav ───────────────────────────────────
struct ContentView: View {
    @State private var identity: [String: Any] = loadOrCreateIdentity()
    @State private var contacts: [Contact] = loadContacts()
    @State private var openChat: Chat? = nil
    @State private var tab = TAB_CHATS
    @State private var showNew = false
    @State private var showScanner = false
    @State private var scanned: [String: Any]? = nil
    /// Edit contact: the saved person (their stored entry) shown on the contact screen to change.
    @State private var editingContact: [String: Any]? = nil
    @State private var codeError = false
    @State private var seenGlobal = Set<String>()
    // ── Squad live (Live.swift) ──
    /// Picking the squad for a new live (identity pubs ticked to start with), or nil.
    @State private var liveSetup: Set<String>? = nil
    /// The live / meeting being set up came from this group (its members are the ones offered).
    @State private var liveGroup: LiveGroup? = nil
    @State private var watchingLive: LiveInvite? = nil
    @ObservedObject private var liveHost = LiveHost.shared
    /// The live (mine or one I watch) fills the screen, or floats small over the app.
    @State private var liveFull = true
    /// "Live now": every public live on right now, anyone's.
    @State private var showLiveNow = false
    // ── Meetings (Meet.swift) ──
    /// The meeting I'm in, full screen or a pill over the app; the setup screen's Meeting side.
    @ObservedObject private var meetHost = MeetHost.shared
    @ObservedObject private var meetInvites = MeetInvites.shared
    @State private var meetFull = true
    @State private var meetSetup = false
    /// A call ringing here (Calls.swift), and whether the app is on screen.
    @ObservedObject private var calls = Calls.shared
    @Environment(\.scenePhase) private var scenePhase
    /// Settings → Backup (Backup.swift); `backupRestoreFirst`: straight to picking a backup (a new phone).
    @State private var showBackup = false
    @State private var backupRestoreFirst = false
    /// Moves every 10 s, so an invite card goes away once it has rung long enough.
    @State private var ringTick = 0
    @State private var meetNote: String? = nil
    // ── Chats list + groups (ChatScreens.swift, Groups.swift) ──
    /// Bumped whenever a message or a group changes, so the chat list reads the store again.
    @State private var listTick = 0
    /// My own lists on the chat list's top row (CustomList).
    @State private var customLists = Store.customLists()
    /// The group pinned to the tab bar (PinnedTab), or "". One at a time: pinning another replaces it.
    @State private var pinnedGroup = Store.pinnedGroup()
    @State private var showNewChat = false
    /// Picking people: "new" for a new group, else the id of the group they join.
    @State private var pickingFor: String? = nil
    /// People picked for a new group, while it is being named.
    @State private var naming: [Contact]? = nil
    @State private var groupInfo: String? = nil
    /// The open chat is what's on screen, and it polls the mailbox itself. Anything drawn in its
    /// place (group info, picking members, a live's setup) leaves the always-on poll running, or
    /// a group info page showed members who had already left.
    private var chatOnScreen: Bool {
        openChat != nil && liveSetup == nil && !showLiveNow && naming == nil && pickingFor == nil && groupInfo == nil
    }

    private var myIdentityPub: String { identity["identity_pub"] as? String ?? "" }

    /// One live at a time on this phone: while I stream or I'm in a meeting, Watch does nothing.
    private func startWatching(_ inv: LiveInvite) {
        guard liveHost.current == nil, meetHost.current == nil else { return }
        watchingLive = inv
        showLiveNow = false
        liveFull = true
    }

    /// While I stream (or I'm in a meeting), Go live opens it again instead of starting another.
    private func goLive(_ picked: Set<String>) {
        if meetHost.current != nil {
            meetFull = true
        } else if liveHost.current != nil {
            liveFull = true
        } else {
            syncLiveMe()
            liveGroup = nil
            liveSetup = picked
        }
    }

    /// Go live (or start a meeting) from a group, as one of its admins: every member is offered and
    /// picked to start with, contacts or not (owner 2026-12-06).
    private func goLiveGroup(_ g: ChatGroup) {
        if meetHost.current != nil || liveHost.current != nil { goLive([]); return }
        syncLiveMe()
        let members = groupRecipients(g, myIdentityPub).map {
            LiveFriend(name: memberName($0), identityPub: $0.identityPub, devicePub: groupKeyFor($0))
        }
        liveGroup = LiveGroup(name: g.name, members: members, id: g.id)
        liveSetup = Set(members.map { $0.identityPub })
    }

    /// Join a meeting I was invited to (the card, or its circle in the top row). Watching a live stops.
    private func joinMeeting(_ inv: MeetInvite) {
        syncLiveMe()
        watchingLive = nil
        if meetHost.join(inv) == nil {
            showMeetNote("End your live first")
        } else {
            meetFull = true
        }
    }

    /// Ring a contact (their identity): a voice call or a video call. Watching a live stops.
    private func startCall(_ who: String, video: Bool) {
        syncLiveMe()
        guard let friend = LiveMe.current.friends.first(where: { $0.identityPub == who }) else {
            showMeetNote("Save them as a contact to call them")
            return
        }
        if meetHost.current != nil { showMeetNote("You're already in a call or meeting"); meetFull = true; return }
        if liveHost.current != nil { showMeetNote("End your live first"); return }
        watchingLive = nil
        if calls.start(friend, video: video) == nil { showMeetNote("The call couldn't start") } else { meetFull = true }
    }

    /// Answer the call ringing here.
    private func answerCall(_ inv: MeetInvite) {
        syncLiveMe()
        watchingLive = nil
        if calls.answer(inv) { meetFull = true } else { showMeetNote(inv.ended ? "The call has ended" : "End your live first") }
    }

    private func showMeetNote(_ text: String) {
        meetNote = text
        Task {
            try? await Task.sleep(nanoseconds: 3_000_000_000)
            if meetNote == text { meetNote = nil }
        }
    }

    /// Who I am and which contacts can share lives with me, for the live threads.
    private func syncLiveMe() {
        let id = identity
        let tag = myMailboxTag()
        // Once per person: the live screens key everything by identity.
        var seen = Set<String>()
        let friends = contacts.filter { !$0.devicePub.isEmpty && !$0.identityPub.isEmpty && seen.insert($0.identityPub).inserted }
            .map { LiveFriend(name: $0.name, identityPub: $0.identityPub, devicePub: $0.devicePub) }
        LiveMe.update { me in
            me.identitySeed = id["identity_seed"] as? String ?? ""
            me.identityPub = id["identity_pub"] as? String ?? ""
            me.deviceSeed = id["device_seed"] as? String ?? ""
            me.devicePub = id["device_pub"] as? String ?? ""
            me.name = id["name"] as? String ?? ""
            me.tag = tag
            me.friends = friends
            me.groups = GroupStore.all()
        }
    }

    /// My own inbox tag — every seal addressed to me lands here; also purged when I delete a chat.
    private func myMailboxTag() -> String {
        let dp = identity["device_pub"] as? String ?? ""
        guard !dp.isEmpty else { return "" }
        let j = SealCore.mailboxTag(dp)
        return ((try? JSONSerialization.jsonObject(with: Data(j.utf8))) as? [String: Any])?["mailbox_tag"] as? String ?? ""
    }

    /// Contacts tab: the person and the conversation go.
    /// Open a saved person on the contact screen (press and hold them, or tap their name in the chat).
    private func editContact(identityPub: String, name: String) {
        guard let o = Store.contacts().first(where: {
            !identityPub.isEmpty ? ($0["identity_pub"] as? String) == identityPub : ($0["name"] as? String) == name
        }) else { return }
        let dp = o["device_pub"] as? String ?? "", idp = o["identity_pub"] as? String ?? ""
        scanned = (!dp.isEmpty && !idp.isEmpty)
            ? ["name": o["name"] as? String ?? "", "address": o["address"] as? String ?? "", "device_pub": dp, "identity_pub": idp]
            : nil
        editingContact = o
    }

    private func deleteContact(_ c: Chat) {
        if c.isContact {
            Store.removeContact(identityPub: c.identityPub, name: c.name)
            Store.clearInbox(tag: myMailboxTag(), sender: c.identityPub)
            Store.clearThread(c.identityPub)
            contacts = loadContacts()
        }
        listTick += 1
    }

    /// Chats tab: the conversation goes; the contact stays. A group is left first.
    private func deleteChat(_ c: Chat) {
        if !c.group.isEmpty {
            if let g = GroupStore.get(c.group) { leaveGroup(g) }
            GroupStore.remove(c.group)
            Store.clearThread(c.identityPub)
            Store.setFavourite(c.identityPub, false)
            pinGroup(c.group, false)
        } else if c.isContact {
            Store.clearInbox(tag: myMailboxTag(), sender: c.identityPub)
            Store.clearThread(c.identityPub)
        } else {
            deleteContact(c)
        }
        listTick += 1
    }

    // ── Groups (Groups.swift) ──
    /// The device key to seal to: my own saved contact's (checked from their card) if I have one.
    private func groupKeyFor(_ m: GroupMember) -> String {
        contacts.first { $0.identityPub == m.identityPub && !$0.devicePub.isEmpty }?.devicePub ?? m.devicePub
    }
    private func memberName(_ m: GroupMember) -> String { knownName(m.identityPub, m.name) }
    private func groupNote(_ g: ChatGroup, _ line: String) {
        Store.addThreadMsg(g.key, "sys-\(UUID().uuidString)", line, false, sys: true)
    }
    /// Tell everyone in `g` (and `extra`) about a change. A change carries the group's picture along,
    /// and its circles' pictures.
    private func groupShout(_ g: ChatGroup, _ event: String, _ body: String, extra: [GroupMember] = []) {
        let me = myIdentityPub
        let seed = identity["identity_seed"] as? String ?? ""
        let card = identity["card"] as? String ?? ""
        let keys = Dictionary((groupRecipients(g, me) + extra).map { ($0.identityPub, groupKeyFor($0)) }, uniquingKeysWith: { a, _ in a })
        let photo = event == "new" || event == "upd" ? GroupStore.photoBytes(g) : nil
        let circlePhotos = event == "new" || event == "upd" ? GroupStore.circlePhotoBytes(g) : [:]
        Task {
            _ = await groupSendText(g, me: me, seed: seed, card: card, event: event, body: body,
                                    keyFor: { keys[$0.identityPub] ?? $0.devicePub }, extra: extra, photo: photo,
                                    circlePhotos: circlePhotos)
        }
    }
    /// An admin's new picture for `g`, or none (`bytes` nil): everyone in it gets it.
    private func setGroupPhoto(_ g: ChatGroup, _ bytes: Data?) {
        let hash = bytes.map { groupPhotoHash($0) } ?? ""
        guard hash != g.photo else { return }
        var next = g
        next.photo = hash
        next.version = nextGroupVersion(g.version)
        GroupStore.writePhoto(g.id, bytes)
        GroupStore.save(next)
        groupNote(next, bytes != nil ? "You changed the group picture" : "You removed the group picture")
        groupShout(next, "upd", bytes != nil ? "changed the group picture" : "removed the group picture")
        listTick += 1
    }
    /// An admin's new circles for `g` (Circles.swift): everyone in it gets the new row. `what`: "added the circle “Daily”".
    /// `photos`: circle pictures new on this phone, by hash.
    private func setCircles(_ g: ChatGroup, _ circles: [GroupCircle], _ what: String, _ photos: [String: Data] = [:]) {
        var next = GroupStore.get(g.id) ?? g
        guard next.isAdmin(myIdentityPub), !next.gone else { return }
        next.circles = tidyCircles(circles)
        next.version = nextGroupVersion(next.version)
        GroupStore.syncCirclePhotos(next, photos)
        GroupStore.save(next)
        groupNote(next, "You \(what)")
        groupShout(next, "upd", what)
        listTick += 1
    }
    private func createGroup(_ name: String, _ picked: [Contact], photo: Data? = nil) {
        let me = GroupMember(name: (identity["name"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? "Me",
                             identityPub: myIdentityPub, devicePub: identity["device_pub"] as? String ?? "")
        var seen = Set<String>([myIdentityPub])
        let others = picked.filter { seen.insert($0.identityPub).inserted }
            .map { GroupMember(name: $0.name, identityPub: $0.identityPub, devicePub: $0.devicePub) }
        let clean = cleanGroupText(name, 60)
        let g = ChatGroup(id: newGroupId(), name: clean.isEmpty ? "Group" : clean, admin: myIdentityPub,
                          version: nextGroupVersion(0), members: [me] + others,
                          photo: photo.map { groupPhotoHash($0) } ?? "")
        if let photo { GroupStore.writePhoto(g.id, photo) }
        GroupStore.save(g)
        groupNote(g, "You created the group “\(g.name)”")
        groupShout(g, "new", "")
        listTick += 1
        openChat = Chat(name: g.name, last: "", time: "", identityPub: g.key, group: g.id)
    }
    private func addMembers(_ g: ChatGroup, _ picked: [Contact]) {
        var seen = Set(g.members.map { $0.identityPub })
        let added = picked.filter { seen.insert($0.identityPub).inserted }
            .map { GroupMember(name: $0.name, identityPub: $0.identityPub, devicePub: $0.devicePub) }
        guard !added.isEmpty else { return }
        var next = g
        next.members = Array((g.members + added).prefix(GROUP_MAX_MEMBERS))
        next.version = nextGroupVersion(g.version)
        GroupStore.save(next)
        let names = added.map { $0.name }.joined(separator: ", ")
        groupNote(next, "You added \(names)")
        groupShout(next, "upd", "added \(names)")
        listTick += 1
    }
    private func removeMember(_ g: ChatGroup, _ m: GroupMember) {
        var next = g
        next.members = g.members.filter { $0.identityPub != m.identityPub }
        next.admins = g.admins.filter { $0 != m.identityPub }
        next.version = nextGroupVersion(g.version)
        GroupStore.save(next)
        groupNote(next, "You removed \(memberName(m))")
        // They get it too, so their phone knows they are out.
        groupShout(next, "upd", "removed \(m.name)", extra: [m])
        listTick += 1
    }
    /// Make `m` an admin of `g` too, or dismiss them as one (the owner always stays one).
    private func setAdmin(_ g: ChatGroup, _ m: GroupMember, _ on: Bool) {
        guard m.identityPub != g.admin, g.has(m.identityPub) else { return }
        var admins = g.admins.filter { $0 != m.identityPub }
        if on { admins.append(m.identityPub) }
        guard admins != g.admins else { return }
        var next = g
        next.admins = admins
        next.version = nextGroupVersion(g.version)
        GroupStore.save(next)
        groupNote(next, on ? "You made \(memberName(m)) an admin" : "You dismissed \(memberName(m)) as admin")
        groupShout(next, "upd", on ? "made \(m.name) an admin" : "dismissed \(m.name) as admin")
        listTick += 1
    }
    private func renameGroup(_ g: ChatGroup, _ name: String) {
        var next = g
        let clean = cleanGroupText(name, 60)
        next.name = clean.isEmpty ? g.name : clean
        next.version = nextGroupVersion(g.version)
        GroupStore.save(next)
        groupNote(next, "You named the group “\(next.name)”")
        groupShout(next, "upd", "named the group “\(next.name)”")
        listTick += 1
    }
    private func leaveGroup(_ g: ChatGroup) {
        guard !g.gone else { return }
        groupShout(g, "left", "") // with the group as it was: everyone takes me out of their list
        var next = withoutMember(g, myIdentityPub)
        next.gone = true
        GroupStore.save(next)
        groupNote(g, "You left")
        pinGroup(g.id, false)
        listTick += 1
    }

    // ── The group pinned to the tab bar ──
    private func pinGroup(_ id: String, _ on: Bool) {
        let next = on ? id : (pinnedGroup == id ? "" : pinnedGroup)
        pinnedGroup = next
        Store.setPinnedGroup(next)
    }
    /// Its tab: gone with the group, or once I'm no longer in it (removed by an admin).
    private var pinnedTab: PinnedTab? {
        let _ = listTick // read again whenever a message or a group changes
        guard !pinnedGroup.isEmpty, let g = GroupStore.get(pinnedGroup), !g.gone else { return nil }
        return PinnedTab(groupId: g.id, name: g.name, unread: Store.threadSummary(g.key).unread,
                         open: { openChat = Chat(name: g.name, last: "", time: "", identityPub: g.key, group: g.id) },
                         watch: { startWatching($0) },
                         meet: { inv in
                             if meetHost.current != nil { meetFull = true } // the meeting I'm in
                             else if let inv { joinMeeting(inv) }
                         })
    }

    private func saveContact(_ first: String, _ last: String, _ phone: String, _ dial: String) {
        let nm = [first, last].filter { !$0.isEmpty }.joined(separator: " ")
        let name = nm.isEmpty ? (scanned?["name"] as? String ?? "Contact") : nm
        // first / last / dial kept as typed, so Edit contact shows them as they were
        var c: [String: Any] = ["name": name, "phone": phone, "first": first, "last": last, "dial": dial]
        if let s = scanned {
            c["address"] = s["address"] ?? ""
            c["device_pub"] = s["device_pub"] ?? ""
            c["identity_pub"] = s["identity_pub"] ?? ""
        }
        if let old = editingContact {
            // Edit contact: in place of what was saved. A new code that is someone else (a new
            // SoonLoop ID) gets my hello; an open chat with them shows the new name.
            let oldId = old["identity_pub"] as? String ?? ""
            Store.replaceContact(oldIdentityPub: oldId, oldName: old["name"] as? String ?? "", c)
            contacts = loadContacts()
            let newId = c["identity_pub"] as? String ?? ""
            if !newId.isEmpty, newId != oldId, let dp = c["device_pub"] as? String, !dp.isEmpty { sendHello(to: dp) }
            if let oc = openChat, oc.identityPub == oldId {
                if newId == oldId || newId.isEmpty {
                    openChat = Chat(name: name, last: oc.last, time: oc.time, unread: oc.unread, devicePub: oc.devicePub,
                                    identityPub: oc.identityPub, isContact: oc.isContact, group: oc.group, ts: oc.ts, fav: oc.fav)
                } else { openChat = nil }
            }
            editingContact = nil; scanned = nil
            listTick += 1
            return
        }
        if let data = try? JSONSerialization.data(withJSONObject: c), let json = String(data: data, encoding: .utf8) {
            Store.addContact(json)
            contacts = loadContacts()
        }
        // tell the other side they were added (they'll get a real inbound → chat + notification)
        if let dp = scanned?["device_pub"] as? String, !dp.isEmpty { sendHello(to: dp) }
        // Straight into the chat with them.
        if let dp = scanned?["device_pub"] as? String, !dp.isEmpty,
           let idp = scanned?["identity_pub"] as? String, !idp.isEmpty {
            openChat = Chat(name: name, last: "", time: "", devicePub: dp, identityPub: idp, isContact: true)
        }
        showNew = false; scanned = nil
    }

    /// Ship a small "added you" hello so the peer's device surfaces the chat + a notification.
    private func sendHello(to devicePub: String) {
        let seed = identity["identity_seed"] as? String ?? ""
        let card = identity["card"] as? String ?? ""
        let myName = (identity["name"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? "Someone"
        Task.detached {
            let shipStr = SealCore.sealShippable(seed, card, devicePub, "👋 \(myName) added you on SoonLoop", false)
            if let ship = (try? JSONSerialization.jsonObject(with: Data(shipStr.utf8))) as? [String: Any], (ship["ok"] as? Bool) == true {
                await shipSeal(ship)
            }
        }
    }

    /// Rebuild my card under a new display name (identity_pub/address stay stable) and persist it.
    private func saveName(_ newName: String) {
        let nm = newName.trimmingCharacters(in: .whitespaces).isEmpty ? "Me" : newName.trimmingCharacters(in: .whitespaces)
        let rebuilt = SealCore.cardFor(identity["identity_seed"] as? String ?? "", identity["device_seed"] as? String ?? "", nm)
        guard let r = (try? JSONSerialization.jsonObject(with: Data(rebuilt.utf8))) as? [String: Any] else { return }
        var id = identity
        id["name"] = nm
        id["card"] = r["card"] ?? id["card"] ?? ""
        id["address"] = r["address"] ?? id["address"] ?? ""
        if let data = try? JSONSerialization.data(withJSONObject: id), let json = String(data: data, encoding: .utf8) {
            Store.saveIdentity(json)
            identity = id
        }
    }

    /// Always-on inbox poll while NOT in a conversation: receive even when the chat isn't open,
    /// auto-create the sender as a replyable contact (from the embedded card), store + notify.
    @MainActor private func globalPoll() async {
        let tag = myMailboxTag()
        guard !chatOnScreen, !tag.isEmpty else { return }
        for o in Store.inbox(tag) { if let id = o["id"] as? String { seenGlobal.insert(id) } }
        while !Task.isCancelled {
            let deviceSeed = identity["device_seed"] as? String ?? ""
            syncLiveMe()
            for item in await fetchInboxAll(tag, identity["device_pub"] as? String ?? "") {
                // A read receipt: mark MY message read on disk (no chat is open). Not a message.
                if let rc = item["receipt"] as? [String: Any] {
                    if let rid = item["seal_id"] as? String, !seenGlobal.contains(rid) {
                        seenGlobal.insert(rid)
                        Store.markThreadRead(rc["by"] as? String ?? "", rc["read_seal"] as? String ?? "")
                    }
                    continue
                }
                // A friend went live (or changed its key, or ended it): Live.swift
                if item["live"] != nil {
                    LiveInvites.shared.consider(item)
                    continue
                }
                // A meeting invite, or its end: Meet.swift
                if item["meet"] != nil {
                    MeetInvites.shared.consider(item)
                    continue
                }
                // "A video is on its way": start pulling its locked pieces down now.
                if item["prefetch"] != nil {
                    Prefetch.consider(item, myDevicePub: identity["device_pub"] as? String ?? "",
                                      contactIds: Set(contacts.map { $0.identityPub }), alreadyOpened: seenGlobal)
                    continue
                }
                guard let sealId = item["seal_id"] as? String, !sealId.isEmpty, !seenGlobal.contains(sealId),
                      let bundle = item["bundle"],
                      let bd = try? JSONSerialization.data(withJSONObject: bundle),
                      let bundleStr = String(data: bd, encoding: .utf8) else { continue }
                let shares = await collectShares(sealId, bundle: bundle as? [String: Any])
                let openStr = SealCore.openReceived(deviceSeed, bundleStr, shares)
                if let r = (try? JSONSerialization.jsonObject(with: Data(openStr.utf8))) as? [String: Any],
                   (r["ok"] as? Bool) == true, let plain = r["plaintext"] as? String {
                    seenGlobal.insert(sealId)
                    let bmap = item["bundle"] as? [String: Any]
                    let sender = bmap?["sender_id_pub"] as? String ?? ""
                    var senderName = "New message"
                    var senderCard: [String: Any]? = nil
                    if let cardCode = bmap?["sender_card"] as? String, !cardCode.isEmpty {
                        let parsed = SealCore.parseCard(cardCode)
                        if let pj = (try? JSONSerialization.jsonObject(with: Data(parsed.utf8))) as? [String: Any], (pj["ok"] as? Bool) == true {
                            if let n = pj["name"] as? String, !n.isEmpty { senderName = n }
                            senderCard = pj
                        }
                    }
                    // A group message goes to the group's transcript, without its envelope.
                    guard let rt = routeIncoming(me: myIdentityPub, sender: sender, cardName: senderName, text: plain) else { continue }
                    // Someone who messages me becomes a contact I can reply to; everyone in a
                    // group I'm in does not.
                    if rt.group == nil, let pj = senderCard, Store.addContactFromCard(pj) { contacts = loadContacts() }
                    // a pin or unpin (Pins.swift): onto the chat's pins, not a message
                    if let op = PinMark.parse(rt.text) {
                        if Store.addInbox(tag, sealId, "", rt.key) {
                            applyPinOp(rt.key, op, by: sender, me: myIdentityPub,
                                       who: rt.fromName.isEmpty ? knownName(sender, senderName) : rt.fromName, lineId: "pin-\(sealId)")
                        }
                        listTick += 1
                        continue
                    }
                    // a reaction (Respond.swift): onto the chat's reactions, not a message
                    if let op = ReactMark.parse(rt.text) {
                        if Store.addInbox(tag, sealId, "", rt.key) { applyReactOp(rt.key, op, by: sender, me: myIdentityPub) }
                        listTick += 1
                        continue
                    }
                    // an edit or a delete for everyone (Edits.swift): onto the message it names, not a message
                    if let op = ChangeMark.parse(rt.text) {
                        if Store.addInbox(tag, sealId, "", rt.key) { applyChangeOp(rt.key, op, by: sender, me: myIdentityPub) }
                        listTick += 1
                        continue
                    }
                    if Store.addInbox(tag, sealId, keptText(rt.text, rt.burnAfter, (bmap?["destroy_at"] as? NSNumber)?.int64Value ?? 0), rt.key) {
                        // Carry the destroy deadline, or a self-destructing text received while
                        // the chat is closed is persisted with destroyAt = 0 and never burns.
                        Store.addThreadMsg(rt.key, sealId, rt.text, true,
                                           destroyAt: (bmap?["destroy_at"] as? NSNumber)?.int64Value ?? 0,
                                           from: rt.from, fromName: rt.fromName, sys: rt.sys, burnAfter: rt.burnAfter,
                                           section: rt.section, postKey: rt.postKey, opensAt: rt.opensAt, forSection: rt.forSection)
                        // As stored: a delete that was waiting for it (Edits.swift) means no notification,
                        // an edit that was waiting means its new words.
                        let stored = Store.threadMsg(rt.key, sealId)
                        if (stored?["deleted"] as? Bool) != true {
                            let words = ReplyMark.body(stored?["text"] as? String ?? rt.text)
                            // A self-destructing message isn't put on the lock screen: it's for the chat.
                            let shown = rt.burnAfter == 0 ? words
                                : rt.burnAfter == BURN_VIEW_ONCE ? "👁 View-once message" : "💥 Disappearing message"
                            if rt.group != nil {
                                notifyMessage(groupNotifyTitle(rt), rt.sys ? shown : "\(rt.fromName): \(shown)", sealId: sealId)
                            } else {
                                // titled with the name I saved them under (as WhatsApp does), else the name they gave themselves
                                notifyMessage(knownName(sender, senderName), shown, sealId: sealId)
                            }
                        }
                    }
                    listTick += 1
                }
            }
            try? await Task.sleep(nanoseconds: CHAT_LIST_POLL_NANOS)
        }
    }

    var body: some View {
        // Under a full-screen live the app keeps its state but isn't drawn.
        let liveCovers = (liveFull && (liveHost.current != nil || watchingLive != nil)) || (meetFull && meetHost.current != nil)
        ZStack {
          VStack(spacing: 0) {
            // A call goes on while the app is used: its green bar on top, pushing the app down (covers nothing).
            if let call = meetHost.current, call.isCall, !meetFull {
                CallBar(session: call) { meetFull = true }
            }
            Group {
                if let setup = liveSetup, meetSetup {
                    MeetSetupView(friends: LiveMe.current.friends, preselected: setup, group: liveGroup,
                                  onCancel: { liveSetup = nil; meetSetup = false },
                                  onLive: { meetSetup = false }) { invitees, title in
                        liveSetup = nil
                        meetSetup = false
                        watchingLive = nil
                        meetFull = true
                        if meetHost.start(invitees: invitees, title: title, group: liveGroup?.id ?? "") == nil { showMeetNote("End your live first") }
                    }
                } else if let setup = liveSetup {
                    LiveSetupView(friends: LiveMe.current.friends, preselected: setup, group: liveGroup, onCancel: { liveSetup = nil },
                                  onMeeting: { meetSetup = true }) { squad, title, mode in
                        liveSetup = nil
                        watchingLive = nil
                        liveFull = true
                        liveHost.current = LiveSession(audience: squad, title: title, mode: mode, group: liveGroup?.id ?? "")
                    }
                } else if showLiveNow {
                    LiveNowView(onWatch: { startWatching($0) }, onClose: { showLiveNow = false })
                } else if showBackup {
                    BackupView(onBack: { showBackup = false; backupRestoreFirst = false }, busyElsewhere: {
                        if let m = meetHost.current { return m.isCall ? "End the call first" : "Leave the meeting first" }
                        if liveHost.current != nil { return "End your live first" }
                        return nil
                    }, startWithRestore: backupRestoreFirst)
                } else if let picked = naming {
                    NameGroupView(myName: identity["name"] as? String ?? "", members: picked,
                                  onBack: { naming = nil; pickingFor = "new" },
                                  onCreate: { name, photo in naming = nil; createGroup(name, picked, photo: photo) })
                } else if let target = pickingFor {
                    let g = target == "new" ? nil : GroupStore.get(target)
                    PickMembersView(
                        title: g.map { "Add to \($0.name)" } ?? "Add members",
                        contacts: contacts,
                        exclude: Set(g?.members.map { $0.identityPub } ?? [myIdentityPub]),
                        max: GROUP_MAX_MEMBERS - (g?.members.count ?? 1),
                        done: g == nil ? "Next" : "Add",
                        onBack: { pickingFor = nil },
                        onDone: { people in
                            pickingFor = nil
                            if let g { addMembers(g, people) } else { naming = people }
                        }
                    )
                } else if let gid = groupInfo, let g = GroupStore.get(gid) {
                    let _ = listTick // read again after a change
                    GroupInfoView(
                        group: g, me: myIdentityPub, nameOf: { memberName($0) },
                        onBack: { groupInfo = nil },
                        onAddMembers: { pickingFor = g.id },
                        onRemove: { removeMember(g, $0) },
                        onRename: { renameGroup(g, $0) },
                        onLeave: { leaveGroup(g) },
                        onDelete: {
                            deleteChat(Chat(name: g.name, last: "", time: "", identityPub: g.key, group: g.id))
                            groupInfo = nil
                            openChat = nil
                        },
                        onGoLive: {
                            groupInfo = nil
                            goLiveGroup(g)
                        },
                        onSetAdmin: { m, on in setAdmin(g, m, on) },
                        pinned: pinnedGroup == g.id,
                        onPin: { on in pinGroup(g.id, on) },
                        onSetPhoto: { setGroupPhoto(g, $0) },
                        onShowCircle: { id in
                            let now = GroupStore.get(g.id) ?? g
                            setCircles(now, now.circles.map { c in var c = c; if c.id == id { c.hidden = false }; return c },
                                       "brought back the circle “\(circleLabel(id, now))”")
                        }
                    )
                } else if let e = editingContact {
                    // Edit contact (owner 2026-12-18): above an open chat, since a chat's name opens it.
                    NewContactView(
                        editing: e,
                        scanned: scanned,
                        onScan: { showScanner = true },
                        onLookup: { phone in Task { if let card = await directoryLookup(phone) { scanned = card } } },
                        onPasteCode: { c in
                            if let d = tryParseCard(c) { scanned = d } else { codeError = true }
                        },
                        onCancel: { editingContact = nil; scanned = nil },
                        onSave: saveContact
                    )
                } else if let c = openChat {
                    ConversationView(
                        chat: c,
                        myDeviceSeed: identity["device_seed"] as? String ?? "",
                        myDevicePub: identity["device_pub"] as? String ?? "",
                        myIdentitySeed: identity["identity_seed"] as? String ?? "",
                        myCard: identity["card"] as? String ?? "",
                        onBack: { openChat = nil },
                        onGoLive: {
                            if c.group.isEmpty { goLive([c.identityPub]) }
                            else if let g = GroupStore.get(c.group) { goLiveGroup(g) }
                        },
                        onWatchLive: { startWatching($0) },
                        myIdentityPub: myIdentityPub,
                        keyFor: { groupKeyFor($0) },
                        onGroupInfo: { groupInfo = c.group },
                        onContactInfo: { editContact(identityPub: c.identityPub, name: c.name) },
                        onOpenChat: { openChat = $0 },
                        onCall: { video in startCall(c.identityPub, video: video) },
                        onCircles: { g, next, what, photos in setCircles(g, next, what, photos) }
                    )
                    .id(c.identityPub)
                } else if showNew {
                    NewContactView(
                        scanned: scanned,
                        onScan: { showScanner = true },
                        onLookup: { phone in Task { if let card = await directoryLookup(phone) { scanned = card } } },
                        onPasteCode: { c in
                            if let d = tryParseCard(c) { scanned = d } else { codeError = true }
                        },
                        onCancel: { showNew = false; scanned = nil },
                        onSave: saveContact
                    )
                } else if showNewChat {
                    NewChatView(
                        contacts: contacts,
                        onClose: { showNewChat = false },
                        onNewGroup: { showNewChat = false; pickingFor = "new" },
                        onNewContact: { showNewChat = false; scanned = nil; showNew = true },
                        onScan: { showNewChat = false; scanned = nil; showNew = true; showScanner = true },
                        onOpen: { c in
                            showNewChat = false
                            openChat = Chat(name: c.name, last: "", time: "", devicePub: c.devicePub,
                                            identityPub: c.identityPub, isContact: true)
                        }
                    )
                } else if tab == TAB_SETTINGS {
                    ProfileView(identity: identity, tab: tab, onTab: { tab = $0 }, onSaveName: { saveName($0) },
                                onBackup: { backupRestoreFirst = false; showBackup = true }, onPublish: { phone in
                        var id = identity
                        id["phone"] = phone
                        if let data = try? JSONSerialization.data(withJSONObject: id), let json = String(data: data, encoding: .utf8) {
                            Store.saveIdentity(json)
                            identity = id
                        }
                        let card = identity["card"] as? String ?? ""
                        Task { _ = await directoryPublish(phone, card) }
                    })
                } else {
                    let _ = listTick // read again whenever a message or a group changes
                    let rows = buildChatRows(contacts, GroupStore.all())
                    ChatListView(
                        myName: identity["name"] as? String ?? "",
                        chats: rows,
                        contacts: contacts,
                        tab: tab,
                        onTab: { tab = $0 },
                        onOpen: { openChat = $0 },
                        onNewChat: { showNewChat = true },
                        onNewGroup: { pickingFor = "new" },
                        onDeleteChat: { deleteChat($0) },
                        onDeleteContact: { deleteContact($0) },
                        onEditContact: { c in editContact(identityPub: c.identityPub, name: c.name) },
                        onFavourite: { c, on in Store.setFavourite(c.identityPub, on); listTick += 1 },
                        onReadAll: { for r in rows { Store.markThreadSeen(r.identityPub) }; listTick += 1 },
                        onGoLive: { goLive([]) },
                        onWatchLive: { startWatching($0) },
                        onLiveNow: { showLiveNow = true },
                        onJoinMeeting: { joinMeeting($0) },
                        lists: customLists,
                        onSaveLists: { customLists = $0; Store.saveCustomLists($0) },
                        pinnedGroup: pinnedGroup,
                        onPin: { c, on in pinGroup(c.group, on) },
                        onCall: { who, video in startCall(who, video: video) },
                        onRestoreBackup: { backupRestoreFirst = true; showBackup = true }
                    )
                }
            }
            // every tab bar in here shows the pinned group
            .environment(\.pinnedTab, pinnedTab)
            .opacity(liveCovers ? 0 : 1)
            .accessibilityHidden(liveCovers)
          }

            // The meeting, or the live, on top: full screen, or floating while the app is used underneath.
            if let meeting = meetHost.current {
                MeetView(session: meeting, full: meetFull, onMinimize: { meetFull = false }, onExpand: { meetFull = true })
                    .id(meeting.room)
            } else if let host = liveHost.current {
                LiveHostView(session: host, full: liveFull, onMinimize: { liveFull = false }, onExpand: { liveFull = true }) { summary in
                    liveHost.current = nil
                    liveFull = true
                    // The fingerprint goes out as an ordinary sealed message: the chain records it.
                    let id = identity
                    Task.detached { await sendLiveSummary(id, summary) }
                }
            } else if let watch = watchingLive {
                LiveWatchView(inv: watch, full: liveFull, onMinimize: { liveFull = false }, onExpand: { liveFull = true }) {
                    watchingLive = nil
                    liveFull = true
                }
                .id(watch.stream)
            }

            // "Maya invited you to a meeting": while I'm not in one or streaming.
            let _ = ringTick
            if meetHost.current == nil, liveHost.current == nil, let ring = meetInvites.ringing.first {
                VStack {
                    MeetInviteCard(inv: ring, onJoin: { joinMeeting(ring) }, onDismiss: { meetInvites.dismiss(ring) })
                        .padding(.top, 8)
                    Spacer()
                }
                .transition(.move(edge: .top).combined(with: .opacity))
            }
            if let note = meetNote {
                VStack {
                    Spacer()
                    Text(note).font(.system(size: 14, weight: .semibold)).foregroundColor(.white)
                        .padding(.horizontal, 16).padding(.vertical, 10)
                        .background(Color.black.opacity(0.8)).clipShape(Capsule())
                        .padding(.bottom, 110)
                }
                .allowsHitTesting(false)
            }
            // a finished meeting recording: Save to Photos / Share / Delete (in the meeting or after it)
            MeetRecordingPrompt()

            // A call ringing here: over everything (Calls.swift).
            if let inv = calls.ringing, calls.onSystem != inv.room {
                IncomingCallView(inv: inv, onAnswer: { answerCall(inv) }, onDecline: { calls.decline(inv) })
                    .transition(.opacity)
                    .zIndex(5)
            }
        }
        .fullScreenCover(isPresented: $showScanner) {
            QRScannerView(
                onFound: { code in
                    showScanner = false
                    if let d = tryParseCard(code) { scanned = d } else { codeError = true }
                },
                onClose: { showScanner = false }
            )
        }
        .alert("Not a contact code", isPresented: $codeError) {
            Button("OK", role: .cancel) {}
        } message: {
            Text("Copy the full \"denvion:…\" code from the other person's Settings (under \"Share this code\") — not their address.")
        }
        .onAppear {
            requestNotifs()
            syncLiveMe()
            PushReg.shared.refresh() // where the relays wake this phone (Push.swift)
        }
        .onChange(of: contacts.map { $0.identityPub }) { syncLiveMe() }
        // My groups, for lives started from one of them (Live.swift LiveInvites.consider).
        .onChange(of: listTick) { _, _ in
            let groups = GroupStore.all()
            LiveMe.update { $0.groups = groups }
        }
        // run the always-on inbox poll whenever we're NOT inside a conversation
        .task(id: chatOnScreen) { await globalPoll() }
        // back from a chat: the list shows what changed in it
        .onChange(of: openChat == nil) { _, closed in if closed { listTick += 1 } }
        // Public lives on the relays (anyone's): the "Live now" row and contacts' public lives.
        .task {
            while !Task.isCancelled {
                await LiveInvites.shared.pollPublic()
                try? await Task.sleep(nanoseconds: 6_000_000_000)
            }
        }
        // A meeting invite rings (the card) for two minutes: look again every 10 s.
        .task {
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 10_000_000_000)
                ringTick += 1
            }
        }
        // A new meeting (mine, or one I joined) opens full screen; a call stops a live I'm watching.
        .onChange(of: meetHost.current?.room) { _, room in
            if room != nil { meetFull = true }
            if meetHost.current?.isCall == true { watchingLive = nil }
        }
        // a call ringing while the app is away shows a notification instead (Calls.swift)
        .onChange(of: scenePhase, initial: true) { _, phase in
            calls.setAppVisible(phase == .active)
            if phase == .active { clearWakeAlerts() }
            // my status: Available on screen, Away when I leave (Presence.swift)
            Presence.shared.start()
            Presence.shared.setOnScreen(phase == .active)
        }
    }
}

/// After a live: each friend in the squad gets "Live ended · 2:31" with the stream's fingerprint
/// (the last segment's name, which every earlier segment chains to). It is an ordinary sealed
/// message, so the WCAHT chain records it: proof of exactly what was streamed, and by when.
func sendLiveSummary(_ identity: [String: Any], _ s: LiveSummary) async {
    guard s.segments > 0, !s.fingerprint.isEmpty else { return }
    let text = "🔴 Live ended · \(s.seconds / 60):\(String(format: "%02d", s.seconds % 60)) · \(s.segments) parts\n" +
        "Fingerprint \(s.fingerprint)"
    let seed = identity["identity_seed"] as? String ?? ""
    let card = identity["card"] as? String ?? ""
    for f in s.audience {
        let shipStr = SealCore.sealShippable(seed, card, f.devicePub, text, false)
        guard let ship = (try? JSONSerialization.jsonObject(with: Data(shipStr.utf8))) as? [String: Any],
              (ship["ok"] as? Bool) == true else { continue }
        let ok = await shipSeal(ship)
        Store.addThreadMsg(f.identityPub, ship["seal_id"] as? String ?? "out-\(UUID().uuidString)", text, false)
        print("Live: summary to \(f.name): \(ok ? "sent" : "not fully sent")")
    }
}

// ─────────────────────────────── chat list ──────────────────────────────────
private enum ListFilter: String, CaseIterable {
    case all = "All", unread = "Unread", favourites = "Favourites", groups = "Groups"
}

/// The home screen. Chats: every conversation and group, newest first, with filters along the
/// top; the "+" opens New chat. Contacts and Calls list the people saved.
struct ChatListView: View {
    /// My name: my picture by the title, with my status (tap it to pick one; Presence.swift).
    var myName: String = ""
    let chats: [Chat]
    let contacts: [Contact]
    let tab: Int
    let onTab: (Int) -> Void
    let onOpen: (Chat) -> Void
    let onNewChat: () -> Void
    let onNewGroup: () -> Void
    let onDeleteChat: (Chat) -> Void
    let onDeleteContact: (Chat) -> Void
    /// A saved person on the contact screen, to change (press and hold them: Edit contact).
    var onEditContact: (Chat) -> Void = { _ in }
    let onFavourite: (Chat, Bool) -> Void
    let onReadAll: () -> Void
    var onGoLive: () -> Void = {}
    var onWatchLive: (LiveInvite) -> Void = { _ in }
    var onLiveNow: () -> Void = {}
    var onJoinMeeting: (MeetInvite) -> Void = { _ in }
    /// My own lists (CustomList), and saving them all when one is made, changed or deleted.
    var lists: [CustomList] = []
    var onSaveLists: ([CustomList]) -> Void = { _ in }
    /// The group pinned to the tab bar (its id, or ""), and pinning (true) or unpinning a group.
    var pinnedGroup: String = ""
    var onPin: (Chat, Bool) -> Void = { _, _ in }
    /// Ring someone (their identity): a video call (true) or a voice call (Calls.swift).
    var onCall: (String, Bool) -> Void = { _, _ in }
    /// A new phone (no chats, no contacts): restore a backup (Backup.swift).
    var onRestoreBackup: () -> Void = {}
    @ObservedObject private var lives = LiveInvites.shared
    @ObservedObject private var callLog = CallLog.shared
    @State private var statusSheet = false
    @State private var confirmClearCalls = false
    @ObservedObject private var meets = MeetInvites.shared
    @ObservedObject private var meetHost = MeetHost.shared
    @State private var filter = ListFilter.all
    /// One of my own lists, when that is the chosen filter (then `filter` is .all).
    @State private var listId: String? = nil
    /// The list being made (id "") or changed: its screen covers the chat list.
    @State private var editing: CustomList? = nil
    /// A list was just made: the filters slide to show it (it is at the end).
    @State private var revealNew = false
    @State private var query = ""
    @State private var confirm: Chat? = nil

    private func listChip(_ label: String, _ on: Bool) -> some View {
        Text(label)
            .font(.system(size: 15, weight: on ? .semibold : .medium))
            .foregroundColor(on ? .dvBlue : Color(hex: 0x3B4650))
            .lineLimit(1)
            .padding(.horizontal, 16).padding(.vertical, 8)
            .background(on ? chipOn : Color.white)
            .clipShape(Capsule())
            .overlay(Capsule().strokeBorder(on ? chipOn : chipLine, lineWidth: 1))
    }

    private func saveList(_ saved: CustomList) {
        var made = saved
        if made.id.isEmpty {
            made.id = "l" + String(Int(Date().timeIntervalSince1970 * 1000), radix: 36)
            onSaveLists(lists + [made])
            revealNew = true
        } else {
            onSaveLists(lists.map { $0.id == made.id ? made : $0 })
        }
        // the list just made or changed is the one shown
        filter = .all
        listId = made.id
        editing = nil
    }

    private func deleteList(_ id: String) {
        onSaveLists(lists.filter { $0.id != id })
        if listId == id { listId = nil }
        editing = nil
    }

    private func emptyTitle(_ q: String) -> String {
        if !q.isEmpty { return "Nothing matches “\(q)”" }
        if tab != TAB_CHATS { return "No contacts yet" }
        if let l = lists.first(where: { $0.id == listId }) { return "No chats in “\(l.name)” yet" }
        switch filter {
        case .unread: return "No unread chats"
        case .favourites: return "No favourites yet"
        case .groups: return "No groups yet"
        case .all: return "No chats yet"
        }
    }

    var body: some View {
        let custom = lists.first(where: { $0.id == listId })
        let contactRows = contacts.sorted { $0.name.lowercased() < $1.name.lowercased() }.map { c in
            Chat(name: c.name, last: contactLine(c), time: "", devicePub: c.devicePub, identityPub: c.identityPub, isContact: true)
        }
        let base: [Chat] = {
            if tab == TAB_CONTACTS { return contactRows }
            if tab == TAB_CALLS { return contactRows }
            if let custom { return chats.filter { custom.keys.contains($0.identityPub) } }
            switch filter {
            case .all: return chats
            case .unread: return chats.filter { $0.unread > 0 }
            case .favourites: return chats.filter { $0.fav }
            case .groups: return chats.filter { !$0.group.isEmpty }
            }
        }()
        let q = query.trimmingCharacters(in: .whitespaces)
        let rows = q.isEmpty ? base : base.filter { $0.name.localizedCaseInsensitiveContains(q) || $0.last.localizedCaseInsensitiveContains(q) }
        let title = tab == TAB_CONTACTS ? "Contacts" : (tab == TAB_CALLS ? "Calls" : "Chats")
        ZStack(alignment: .bottom) {
            VStack(spacing: 0) {
                HStack(spacing: 10) {
                    Menu {
                        Button(action: onNewGroup) { Label("New group", systemImage: "person.2.badge.plus") }
                        Button(action: onReadAll) { Label("Read all", systemImage: "checkmark.circle") }
                        if tab == TAB_CALLS && !callLog.entries.isEmpty {
                            Button(role: .destructive, action: { confirmClearCalls = true }) { Label("Clear call log", systemImage: "trash") }
                        }
                        Button(action: { onTab(TAB_SETTINGS) }) { Label("Settings", systemImage: "gearshape") }
                    } label: {
                        Image(systemName: "ellipsis").font(.system(size: 18, weight: .semibold)).foregroundColor(.dvInk)
                            .frame(width: 44, height: 44).background(Color(hex: 0xF1F3F5)).clipShape(Circle())
                    }
                    .accessibilityLabel("More")
                    Spacer()
                    // Squad live: stream to the friends you pick (LiveScreens.swift)
                    Button(action: onGoLive) {
                        HStack(spacing: 6) {
                            Image(systemName: "video.fill").font(.system(size: 15))
                            Text("Go live").font(.system(size: 15, weight: .semibold))
                        }
                        .foregroundColor(.dvInk)
                        .padding(.horizontal, 14).frame(height: 44)
                        .background(Color(hex: 0xF1F3F5)).clipShape(Capsule())
                    }
                    Button(action: onNewChat) {
                        Image(systemName: "plus").font(.system(size: 22, weight: .semibold)).foregroundColor(.white)
                            .frame(width: 44, height: 44).background(Color.dvBlue).clipShape(Circle())
                    }
                    .accessibilityLabel("New chat")
                }
                .padding(.horizontal, 16).padding(.top, 6).padding(.bottom, 4)

                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 0) {
                        // my picture with my status, then the title (as in a work chat)
                        HStack(spacing: 12) {
                            MyStatusAvatar(myName.isEmpty ? "Me" : myName, 40) { hideKeyboard(); statusSheet = true }
                            Text(title).font(.system(size: 34, weight: .bold)).foregroundColor(.dvInk)
                        }
                        .padding(.horizontal, 16).padding(.top, 4).padding(.bottom, 10)
                        SearchField(query: $query, hint: tab == TAB_CHATS ? "Search chats" : "Search name or number")
                            .padding(.horizontal, 16)
                        if tab == TAB_CHATS {
                            ScrollViewReader { chips in
                                ScrollView(.horizontal, showsIndicators: false) {
                                    HStack(spacing: 8) {
                                        ForEach(ListFilter.allCases, id: \.self) { f in
                                            let on = custom == nil && filter == f
                                            listChip(f.rawValue, on)
                                                // Tapping the chosen filter again goes back to All.
                                                .onTapGesture { hideKeyboard(); filter = on ? .all : f; listId = nil }
                                        }
                                        // My own lists; press and hold one to change or delete it.
                                        ForEach(lists) { l in
                                            let on = custom?.id == l.id
                                            listChip(l.name, on)
                                                .onTapGesture { hideKeyboard(); filter = .all; listId = on ? nil : l.id }
                                                .contextMenu {
                                                    Button(action: { editing = l }) { Label("Edit list", systemImage: "pencil") }
                                                }
                                        }
                                        // + makes a new list: a name and the people and groups in it.
                                        Image(systemName: "plus")
                                            .font(.system(size: 17, weight: .medium))
                                            .foregroundColor(Color(hex: 0x3B4650))
                                            .frame(width: 34, height: 34)
                                            .background(Color.white).clipShape(Circle())
                                            .overlay(Circle().strokeBorder(chipLine, lineWidth: 1))
                                            .contentShape(Circle())
                                            .onTapGesture { hideKeyboard(); editing = CustomList(id: "", name: "", keys: []) }
                                            .accessibilityLabel("New list")
                                            .accessibilityAddTraits(.isButton)
                                            .id("new-list")
                                    }
                                    .padding(.horizontal, 16).padding(.top, 14).padding(.bottom, 6)
                                }
                                .onChange(of: revealNew) { _, go in
                                    guard go else { return }
                                    DispatchQueue.main.async {
                                        withAnimation(.easeOut(duration: 0.3)) { chips.scrollTo("new-list", anchor: .trailing) }
                                        revealNew = false
                                    }
                                }
                            }
                        }
                        // friends live right now, and you're invited; then public lives anyone can watch
                        // Who is live: one clean row of pictures (friends, then one "public" circle),
                        // not a banner each and no second bar (owner 2026-12-05).
                        LiveStrip(lives: lives.current, publicLives: lives.publicNow,
                                  onWatch: { inv in hideKeyboard(); onWatchLive(inv) },
                                  onPublic: { hideKeyboard(); onLiveNow() },
                                  // meetings I can join (not the one I'm in): first, with a blue ring
                                  meetings: meets.joinable.filter { $0.room != meetHost.current?.room },
                                  onJoinMeeting: { inv in hideKeyboard(); onJoinMeeting(inv) })
                        if tab == TAB_CALLS {
                            // Recent calls (who, in or out, missed in red, when), then everyone to call.
                            let shown = q.isEmpty ? callLog.entries : callLog.entries.filter { $0.name.localizedCaseInsensitiveContains(q) }
                            if !shown.isEmpty {
                                CallsHeading(text: "Recent")
                                ForEach(shown) { e in
                                    CallRow(e: e, onCall: { hideKeyboard(); onCall(e.peer, e.video) })
                                        .contextMenu {
                                            Button(action: { onCall(e.peer, false) }) { Label("Voice call", systemImage: "phone") }
                                            Button(action: { onCall(e.peer, true) }) { Label("Video call", systemImage: "video") }
                                            Button(role: .destructive, action: { callLog.remove(e.id) }) {
                                                Label("Remove from call log", systemImage: "trash")
                                            }
                                        }
                                }
                            } else if q.isEmpty {
                                Text("No calls yet. Call someone from their chat, or from the list below.")
                                    .font(.system(size: 14)).foregroundColor(.dvSub)
                                    .padding(.horizontal, 16).padding(.top, 14).padding(.bottom, 4)
                            }
                            if !rows.isEmpty { CallsHeading(text: "Contacts") }
                        }
                        ForEach(rows.indices, id: \.self) { i in
                            let c = rows[i]
                            if tab == TAB_CALLS {
                                CallContactRow(name: c.name, identityPub: c.identityPub, onVoice: { hideKeyboard(); onCall(c.identityPub, false) },
                                               onVideo: { hideKeyboard(); onCall(c.identityPub, true) })
                            } else {
                            // Someone on the list who is live right now shows it on their row (owner 2026-12-05).
                            let live = c.group.isEmpty && !c.identityPub.isEmpty ? lives.liveFrom(c.identityPub) : nil
                            ChatListRow(c, live: live, onWatchLive: { inv in hideKeyboard(); onWatchLive(inv) })
                                .contentShape(Rectangle())
                                .onTapGesture { hideKeyboard(); onOpen(c) }
                                .contextMenu {
                                    if tab == TAB_CHATS && (c.isContact || !c.group.isEmpty) {
                                        Button(action: { onFavourite(c, !c.fav) }) {
                                            Label(c.fav ? "Remove from favourites" : "Add to favourites", systemImage: c.fav ? "star.slash" : "star")
                                        }
                                    }
                                    // One group on the tab bar, between Chats and Settings: pinning another replaces it.
                                    if tab == TAB_CHATS && !c.group.isEmpty {
                                        let pinned = pinnedGroup == c.group
                                        Button(action: { onPin(c, !pinned) }) {
                                            Label(pinned ? "Unpin from bottom bar" : "Pin to bottom bar", systemImage: pinned ? "pin.slash" : "pin")
                                        }
                                    }
                                    // A saved person (not a group): their contact screen, to change their name, number or code.
                                    if c.isContact && c.group.isEmpty {
                                        Button(action: { onEditContact(c) }) {
                                            Label("Edit contact", systemImage: "pencil")
                                        }
                                    }
                                    Button(role: .destructive) { confirm = c } label: {
                                        Label(!c.group.isEmpty ? "Leave and delete group" : (tab != TAB_CHATS && c.isContact ? "Delete contact" : "Delete chat"),
                                              systemImage: "trash")
                                    }
                                }
                            }
                        }
                        if rows.isEmpty && tab != TAB_CALLS {
                            VStack(spacing: 8) {
                                Image(systemName: "bubble.left").font(.system(size: 40)).foregroundColor(chipLine)
                                Text(emptyTitle(q)).font(.system(size: 17, weight: .semibold)).foregroundColor(.dvInk)
                                if q.isEmpty {
                                    Text(custom != nil && tab == TAB_CHATS ? "Add the people and groups this list is for."
                                         : filter == .favourites && tab == TAB_CHATS ? "Press and hold a chat to add it."
                                         : "Tap + to message someone or start a group.")
                                        .font(.system(size: 14)).foregroundColor(.dvSub).multilineTextAlignment(.center)
                                }
                                if tab == TAB_CHATS && q.isEmpty, let custom {
                                    Button("Add chats") { editing = custom }
                                        .buttonStyle(.borderedProminent).tint(.dvBlue).padding(.top, 8)
                                }
                                if tab == TAB_CHATS && filter == .groups && custom == nil && q.isEmpty {
                                    Button("New group", action: onNewGroup).buttonStyle(.borderedProminent).tint(.dvBlue).padding(.top, 8)
                                }
                                // nothing here yet: maybe this is a new phone
                                if tab == TAB_CHATS && filter == .all && custom == nil && q.isEmpty && chats.isEmpty && contacts.isEmpty {
                                    Button("Restore from a backup", action: onRestoreBackup).buttonStyle(.borderedProminent).tint(.dvBlue).padding(.top, 8)
                                }
                            }
                            .frame(maxWidth: .infinity).padding(.horizontal, 40).padding(.vertical, 48)
                        }
                        // clear the tab bar so the last row stays tappable
                        Color.clear.frame(height: 100)
                    }
                }
                // Scrolling the list means reading it: the keyboard goes.
                .scrollDismissesKeyboard(.immediately)
            }
            BottomBar(tab: tab, onTab: onTab, chatBadge: chats.reduce(0) { $0 + $1.unread })
        }
        .background(Color.white)
        // Search belongs to the tab it was typed in, and a new tab starts without the keyboard.
        .onChange(of: tab) { _, _ in query = ""; hideKeyboard() }
        // picking my status (Presence.swift)
        .sheet(isPresented: $statusSheet) { StatusSheet(myName: myName) { statusSheet = false } }
        .alert("Clear call log?", isPresented: $confirmClearCalls) {
            Button("Clear", role: .destructive) { callLog.clear() }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("Every call is removed from this phone's list. Nothing else changes.")
        }
        .alert(confirm.map { c in !c.group.isEmpty ? "Leave “\(c.name)”?" : (tab != TAB_CHATS && c.isContact ? "Delete contact" : "Delete chat") } ?? "",
               isPresented: Binding(get: { confirm != nil }, set: { if !$0 { confirm = nil } })) {
            Button(confirm.map { !$0.group.isEmpty } == true ? "Leave" : "Delete", role: .destructive) {
                if let c = confirm {
                    if c.isContact && tab != TAB_CHATS { onDeleteContact(c) }
                    else if c.isContact || !c.group.isEmpty { onDeleteChat(c) }
                    else { onDeleteContact(c) }
                }
                confirm = nil
            }
            Button("Cancel", role: .cancel) { confirm = nil }
        } message: {
            if let c = confirm {
                Text(!c.group.isEmpty ? "You'll stop getting its messages, and the chat is removed from this phone."
                     : (tab != TAB_CHATS && c.isContact ? "Delete \(c.name) from your contacts? Your chat with them is removed from this phone too."
                        : "Delete your chat with \(c.name)? The messages are removed from this phone."))
            }
        }
        // Making or changing one of my lists: over the whole screen.
        .fullScreenCover(item: $editing) { l in
            EditListView(list: l, chats: chats, contacts: contacts,
                         onBack: { editing = nil },
                         onSave: { saveList($0) },
                         onDelete: l.id.isEmpty ? nil : { deleteList(l.id) })
        }
    }
}

private struct ChatListRow: View {
    let c: Chat
    /// Their live right now (a person, not a group): a ring on the picture (tap it to watch), LIVE by the name.
    let live: LiveInvite?
    let onWatchLive: (LiveInvite) -> Void
    init(_ c: Chat, live: LiveInvite? = nil, onWatchLive: @escaping (LiveInvite) -> Void = { _ in }) {
        self.c = c; self.live = live; self.onWatchLive = onWatchLive
    }
    var body: some View {
        HStack(alignment: .top, spacing: 14) {
            if !c.group.isEmpty {
                GroupAvatar(c.name, 56, groupId: c.group)
            } else if let live {
                // tapping the ringed picture watches; the rest of the row still opens the chat
                Button(action: { onWatchLive(live) }) { LiveAvatar(name: c.name, size: 56, live: true, tag: false) }
                    .buttonStyle(.plain)
            } else {
                StatusAvatar(c.name, 56, identityPub: c.identityPub)
            }
            VStack(alignment: .leading, spacing: 3) {
                HStack(spacing: 4) {
                    Text(c.name).font(.system(size: 17, weight: .semibold)).foregroundColor(.dvInk).lineLimit(1)
                    if c.fav { Image(systemName: "star.fill").font(.system(size: 12)).foregroundColor(Color(hex: 0xF5B400)) }
                    if live != nil { LiveTag().padding(.leading, 2) }
                    Spacer(minLength: 8)
                    Text(c.time).font(.system(size: 13)).foregroundColor(c.unread > 0 ? .dvBlue : .dvSub)
                }
                HStack(alignment: .top, spacing: 8) {
                    Text(c.last).font(.system(size: 15)).foregroundColor(.dvSub).lineLimit(2)
                    Spacer(minLength: 0)
                    if c.unread > 0 {
                        Text("\(c.unread)").font(.system(size: 12, weight: .bold)).foregroundColor(.white)
                            .padding(.horizontal, 6).frame(minWidth: 22, minHeight: 22)
                            .background(Color.dvBlue).clipShape(Capsule())
                    }
                }
                Rectangle().fill(Color.dvHair).frame(height: 1).padding(.top, 9)
            }
        }
        .padding(.horizontal, 16).padding(.top, 12)
    }
}

/// The tab bar, as WhatsApp's on a new iPhone (owner 12-10, with its screenshot: "see how clean"): a frosted
/// capsule floating over the bottom of the list (`.ultraThinMaterial` blurs what scrolls under it), a faint
/// edge and shadow. Each tab is a black outline symbol over its label; the open one has the filled symbol
/// and sits on a soft grey capsule that fills its slot. It overlays the content (the lists pad for it).
private struct BottomBar: View {
    let tab: Int
    let onTab: (Int) -> Void
    var chatBadge: Int = 0
    var settingsAlert: Bool = false
    @Environment(\.pinnedTab) private var pinned
    var body: some View {
        HStack(spacing: 0) {
            NavItem(icon: "person.2", label: "Contacts", active: tab == TAB_CONTACTS) { onTab(TAB_CONTACTS) }
            NavItem(icon: "phone", label: "Calls", active: tab == TAB_CALLS) { onTab(TAB_CALLS) }
            // The group pinned here opens in one tap (owner 12-11: "a company has a live feed"), in the middle
            // of the bar with Chats on its right (owner 12-11).
            if let p = pinned { PinnedNavItem(p: p) }
            NavItem(icon: "bubble.left.and.bubble.right", label: "Chats", active: tab == TAB_CHATS, badge: chatBadge) { onTab(TAB_CHATS) }
            NavItem(icon: "gearshape", label: "Settings", active: tab == TAB_SETTINGS, dot: settingsAlert) { onTab(TAB_SETTINGS) }
        }
        .padding(5)
        .background(.ultraThinMaterial, in: Capsule())
        .overlay(Capsule().strokeBorder(Color.dvInk.opacity(0.12), lineWidth: 0.5))
        // faint: the glass is see-through, so a strong shadow greys the whole bar
        .shadow(color: .black.opacity(0.08), radius: 12, y: 4)
        .padding(.horizontal, 14)
        .padding(.bottom, 4)
    }
}

/// The one group pinned to the tab bar, in its middle (owner 2026-12-11, for a company's group with
/// its live feed): its name and unread count, and opening its chat. Pinned from the group's press-and-hold menu
/// or its Group info; kept only on this phone.
struct PinnedTab {
    let groupId: String
    let name: String
    let unread: Int
    let open: () -> Void
    /// While the group is live (its admin's live, LiveInvites.ofGroup): the tab shows it, and a tap watches.
    let watch: (LiveInvite) -> Void
    /// While the group's meeting is on: a tap joins it (its invite, MeetInvites.ofGroup), or with nil opens the
    /// meeting I'm already in.
    let meet: (MeetInvite?) -> Void
}
private struct PinnedTabKey: EnvironmentKey { static let defaultValue: PinnedTab? = nil }
extension EnvironmentValues {
    var pinnedTab: PinnedTab? {
        get { self[PinnedTabKey.self] }
        set { self[PinnedTabKey.self] = newValue }
    }
}

/// The pinned group's tab (PinnedTab): the group's picture over its name and unread count; while the group is
/// live (owner 2026-12-11: "if it live it should be changing to live screen") the live's newest picture instead
/// (LiveThumbs, every 3 s, as the tiles at the top of the chats), in the live ring with LIVE on it, and a tap
/// watches it. While the group's meeting is on (owner 2026-12-11: "this icon should change to meeting icon") a
/// red MEETING tile, and a tap joins it. Otherwise a tap opens the group's chat.
private struct PinnedNavItem: View {
    let p: PinnedTab
    @ObservedObject private var lives = LiveInvites.shared
    @ObservedObject private var thumbs = LiveThumbs.shared
    @ObservedObject private var meets = MeetInvites.shared
    @ObservedObject private var meetHost = MeetHost.shared
    /// The group's meeting I'm in (I started it from the group, or joined its invite).
    private var myMeet: MeetSession? {
        guard !p.groupId.isEmpty, let m = meetHost.current, m.group == p.groupId else { return nil }
        return m
    }
    var body: some View {
        // the group's meeting (mine, or one I can join) goes before a live of the group
        let meetInvite = myMeet == nil ? meets.ofGroup(p.groupId) : nil
        let meeting = myMeet != nil || meetInvite != nil
        let live = meeting ? nil : lives.ofGroup(p.groupId)
        let pic = live.flatMap { thumbs.pics[$0.stream] }
        VStack(spacing: 2) {
            ZStack(alignment: .bottom) {
                if meeting {
                    MeetingTile()
                } else if let live {
                    Group {
                        if let pic {
                            Image(uiImage: pic).resizable().scaledToFill()
                        } else {
                            GroupAvatar(p.name, 24, groupId: p.groupId)
                        }
                    }
                    .frame(width: 24, height: 24).clipShape(Circle())
                    .padding(2.5)
                    .overlay(Circle().strokeBorder(liveRing, lineWidth: 1.5))
                    .animation(.easeInOut(duration: 0.45), value: pic)
                    .accessibilityLabel("\(p.name) live, \(live.fromName)")
                    Text("LIVE").font(.system(size: 7, weight: .bold)).foregroundColor(.white)
                        .padding(.horizontal, 4).padding(.vertical, 1)
                        .background(liveRing).clipShape(RoundedRectangle(cornerRadius: 3))
                        .padding(1).background(Color.white).clipShape(RoundedRectangle(cornerRadius: 4))
                        .offset(y: 5)
                } else {
                    GroupAvatar(p.name, 29, groupId: p.groupId)
                }
            }
            .frame(height: 30)
            .overlay(alignment: .topTrailing) {
                if !meeting && live == nil && p.unread > 0 {
                    Text(p.unread > 99 ? "99+" : "\(p.unread)")
                        .font(.system(size: 12, weight: .semibold)).foregroundColor(.white)
                        .padding(.horizontal, 5).frame(minWidth: 20, minHeight: 20)
                        .background(Color.dvBlue).clipShape(Capsule())
                        .offset(x: 14, y: -4)
                }
            }
            Text(pinnedLabel(p.name)).font(.system(size: 12.5)).lineLimit(1).truncationMode(.tail)
        }
        .foregroundColor(.dvInk)
        .frame(maxWidth: .infinity)
        .padding(.top, 6).padding(.bottom, 6)
        .contentShape(Rectangle())
        .onTapGesture {
            if meeting { p.meet(meetInvite) } else if let live { p.watch(live) } else { p.open() }
        }
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isButton)
        // the live's newest picture every 3 s while the tab shows it (not the row's look: nothing else is pruned)
        .task(id: live?.stream) {
            guard let live else { return }
            while !Task.isCancelled {
                await LiveThumbs.shared.poll([live], prune: false)
                try? await Task.sleep(nanoseconds: 3_000_000_000)
            }
        }
    }
}

/// The pinned group's tab while its meeting is on, after the owner's picture (2026-12-11): a red tile with a white
/// "● MEETING" pill. Wider than it is tall, so the word can be read at tab size; as tall as the group's picture, so
/// the name stays on the other tabs' line. Same as Android's MeetingTile.
private struct MeetingTile: View {
    var body: some View {
        HStack(spacing: 2.5) {
            Circle().fill(Color(red: 0, green: 0.773, blue: 0.239)).frame(width: 5, height: 5)
            Text("MEETING").font(.system(size: 7, weight: .bold)).kerning(0.3)
                .foregroundColor(Color(white: 0.2)).lineLimit(1).fixedSize()
        }
        .padding(.leading, 4).padding(.trailing, 5).padding(.vertical, 2)
        .background(Color.white, in: Capsule())
        .padding(.horizontal, 4.5)
        .frame(height: 29)
        .background(Color(red: 0.937, green: 0.110, blue: 0.118), in: RoundedRectangle(cornerRadius: 9, style: .continuous))
        .accessibilityLabel("Meeting on")
    }
}

/// A long group name shows its first few letters and "…" (owner 12-11: "only show a few if it too long").
func pinnedLabel(_ name: String) -> String {
    name.count <= 10 ? name : String(name.prefix(8)).trimmingCharacters(in: .whitespaces) + "…"
}

/// One tab: the whole slot is the tap target. `icon` is the outline symbol; the open tab shows its `.fill`.
private struct NavItem: View {
    let icon: String; let label: String; let active: Bool
    var badge: Int = 0
    var dot: Bool = false
    let onTap: () -> Void
    var body: some View {
        VStack(spacing: 3) {
            Image(systemName: active ? icon + ".fill" : icon).font(.system(size: 22))
                .frame(height: 28)
                .overlay(alignment: .topTrailing) {
                    if badge > 0 || dot {
                        Text(dot && badge == 0 ? "!" : (badge > 99 ? "99+" : "\(badge)"))
                            .font(.system(size: 12, weight: .semibold)).foregroundColor(.white)
                            .padding(.horizontal, 5).frame(minWidth: 20, minHeight: 20)
                            .background(dot && badge == 0 ? Color.dvBadge : Color.dvBlue).clipShape(Capsule())
                            .offset(x: 14, y: -4)
                    }
                }
            Text(label).font(.system(size: 12.5, weight: active ? .semibold : .regular)).lineLimit(1)
        }
        .foregroundColor(.dvInk)
        .frame(maxWidth: .infinity)
        .padding(.top, 7).padding(.bottom, 6)
        // the soft capsule fades in under the tab that opens
        .background(active ? Color.dvInk.opacity(0.08) : Color.clear, in: Capsule())
        .animation(.easeOut(duration: 0.18), value: active)
        .contentShape(Capsule())
        .onTapGesture(perform: onTap)
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(active ? [.isButton, .isSelected] : .isButton)
    }
}

// ───────────────────────────── profile / add ────────────────────────────────
struct ProfileView: View {
    let identity: [String: Any]
    let tab: Int
    let onTab: (Int) -> Void
    let onSaveName: (String) -> Void
    /// Backup and a new phone (Backup.swift).
    var onBackup: () -> Void = {}
    let onPublish: (String) -> Void
    @State private var myPhone: String = ""
    @State private var myName: String = ""
    @State private var host: String = Server.host
    @ObservedObject private var presence = Presence.shared
    var body: some View {
        let name = identity["name"] as? String ?? "Me"
        let address = identity["address"] as? String ?? ""
        let card = identity["card"] as? String ?? ""
        VStack(spacing: 0) {
            HStack(spacing: 8) {
                Image(systemName: "shield.fill").foregroundColor(.white).font(.system(size: 20))
                Text("My SoonLoop ID").font(.system(size: 20, weight: .bold)).foregroundColor(.white)
                Spacer()
            }
            .padding(16).frame(maxWidth: .infinity)
            .background(Color.dvBlue.ignoresSafeArea(edges: .top))

            ZStack(alignment: .bottom) {
                ScrollView {
                    VStack(spacing: 14) {
                        Avatar(name, 76)
                        Text(name).font(.system(size: 20, weight: .semibold)).foregroundColor(.dvInk)

                        VStack(spacing: 6) {
                            Text("Your display name").font(.system(size: 13)).foregroundColor(.dvSub)
                            Text("This is the name shown when others add you or get your messages.")
                                .font(.system(size: 11)).foregroundColor(.dvSub).multilineTextAlignment(.center)
                            TextField("your name", text: $myName)
                                .textInputAutocapitalization(.words).foregroundColor(.dvInk).multilineTextAlignment(.center)
                                .padding(12).background(Color(hex: 0xF1F4F7)).clipShape(RoundedRectangle(cornerRadius: 12))
                            Button(action: { onSaveName(myName) }) {
                                Text("Save name")
                                    .font(.system(size: 15, weight: .semibold)).foregroundColor(.white)
                                    .frame(maxWidth: .infinity).padding(.vertical, 14)
                                    .background(myName.trimmingCharacters(in: .whitespaces).isEmpty || myName == name ? Color(hex: 0xCBD3DA) : Color.dvBlue)
                                    .clipShape(RoundedRectangle(cornerRadius: 12))
                            }.disabled(myName.trimmingCharacters(in: .whitespaces).isEmpty || myName == name)
                        }
                        .onAppear { if myName.isEmpty { myName = name } }

                        // Backup and a new phone (Backup.swift)
                        Button(action: onBackup) {
                            HStack(spacing: 12) {
                                Image(systemName: "icloud.and.arrow.up").font(.system(size: 20)).foregroundColor(.dvBlue)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text("Backup and new phone").font(.system(size: 16, weight: .semibold)).foregroundColor(.dvInk)
                                    Text(BackupModel.shared.last.map { "Last backup \(chatTime($0.0.timeIntervalSince1970))" } ?? "No backup yet")
                                        .font(.system(size: 13)).foregroundColor(.dvSub).lineLimit(1)
                                }
                                Spacer()
                                Image(systemName: "chevron.right").font(.system(size: 14, weight: .semibold)).foregroundColor(.dvSub)
                            }
                            .padding(.horizontal, 14).padding(.vertical, 13)
                            .background(RoundedRectangle(cornerRadius: 14).fill(Color(hex: 0xF1F4F7)))
                        }
                        .buttonStyle(.plain)

                        // My status (Presence.swift): who sees it; picked by tapping my picture on Chats.
                        HStack(spacing: 12) {
                            StatusBadge(status: presence.mine, size: 24)
                            VStack(alignment: .leading, spacing: 2) {
                                Text("Share my status").font(.system(size: 16, weight: .semibold)).foregroundColor(.dvInk)
                                Text(presence.share ? "Contacts and group members see if you're available, away or in a call"
                                     : "Off: everyone sees you as offline")
                                    .font(.system(size: 13)).foregroundColor(.dvSub)
                            }
                            Spacer()
                            Toggle("", isOn: Binding(get: { presence.share }, set: { presence.setShare($0) })).labelsHidden()
                        }
                        .padding(.horizontal, 14).padding(.vertical, 10)
                        .background(RoundedRectangle(cornerRadius: 14).fill(Color(hex: 0xF1F4F7)))

                        VStack(spacing: 2) {
                            Text("WCAHT identity address").font(.system(size: 12)).foregroundColor(.dvSub)
                            Text(address).font(.system(size: 13)).foregroundColor(.dvBlue)
                                .multilineTextAlignment(.center).textSelection(.enabled)
                        }
                        if let qr = qrImage(card) {
                            qr.interpolation(.none).resizable().frame(width: 230, height: 230)
                                .clipShape(RoundedRectangle(cornerRadius: 12))
                                .overlay(RoundedRectangle(cornerRadius: 12).stroke(Color.dvHair))
                        }
                        Text("Share this code so others can add you").font(.system(size: 13)).foregroundColor(.dvSub)
                        Text(card).font(.system(size: 11)).foregroundColor(.dvInk)
                            .multilineTextAlignment(.center).textSelection(.enabled)
                            .padding(12).background(Color(hex: 0xF1F4F7)).clipShape(RoundedRectangle(cornerRadius: 10))
                        Button(action: { UIPasteboard.general.string = card }) {
                            Label("Copy my code", systemImage: "doc.on.doc")
                                .font(.system(size: 13, weight: .semibold)).foregroundColor(.white)
                                .padding(.horizontal, 18).padding(.vertical, 10)
                                .background(Color.dvBlue).clipShape(RoundedRectangle(cornerRadius: 10))
                        }

                        Divider().padding(.vertical, 8)
                        Text("Let others add you by phone number").font(.system(size: 13)).foregroundColor(.dvSub)
                        HStack {
                            Text("+855").foregroundColor(.dvInk)
                            TextField("your number", text: $myPhone).keyboardType(.numberPad).foregroundColor(.dvInk)
                        }
                        .padding(12).background(Color(hex: 0xF1F4F7)).clipShape(RoundedRectangle(cornerRadius: 12))
                        Button(action: { if !myPhone.isEmpty { onPublish(myPhone.trimmingCharacters(in: .whitespaces)) } }) {
                            Text("Publish my number to the directory")
                                .font(.system(size: 15, weight: .semibold)).foregroundColor(.white)
                                .frame(maxWidth: .infinity).padding(.vertical, 14)
                                .background(myPhone.isEmpty ? Color(hex: 0xCBD3DA) : Color.dvBlue)
                                .clipShape(RoundedRectangle(cornerRadius: 12))
                        }.disabled(myPhone.isEmpty)
                        Text("Only a hash of your number is stored — never the number itself.")
                            .font(.system(size: 11)).foregroundColor(.dvSub).multilineTextAlignment(.center)

                        Divider().padding(.vertical, 8)
                        Text("Server").font(.system(size: 13)).foregroundColor(.dvSub)
                        Text("Host running the relay + gateways + directory. Both people must point at the same one.")
                            .font(.system(size: 11)).foregroundColor(.dvSub).multilineTextAlignment(.center)
                        TextField("server IP or hostname", text: $host)
                            .textInputAutocapitalization(.never).foregroundColor(.dvInk)
                            .padding(12).background(Color(hex: 0xF1F4F7)).clipShape(RoundedRectangle(cornerRadius: 12))
                        Button(action: {
                            let h = host.trimmingCharacters(in: .whitespaces)
                            if !h.isEmpty { Server.host = h; host = h }
                        }) {
                            Text("Save server")
                                .font(.system(size: 15, weight: .semibold)).foregroundColor(.white)
                                .frame(maxWidth: .infinity).padding(.vertical, 14)
                                .background(host.isEmpty ? Color(hex: 0xCBD3DA) : Color.dvBlue)
                                .clipShape(RoundedRectangle(cornerRadius: 12))
                        }.disabled(host.isEmpty)
                        Color.clear.frame(height: 100) // clear the tab bar
                    }
                    .padding(20)
                }

                BottomBar(tab: tab, onTab: onTab)
            }
        }
        .background(Color.white)
    }
}

/// New contact, and Edit contact (owner 2026-12-18): the same screen, filled in with the saved
/// person when `editing` is set, so a name, number or a whole new code (scan or paste) can change.
/// Their QR code and code follow what is typed, with Copy and Share.
struct NewContactView: View {
    /// The saved person being changed; nil = a new contact.
    var editing: [String: Any]? = nil
    let scanned: [String: Any]?
    let onScan: () -> Void
    let onLookup: (String) -> Void
    let onPasteCode: (String) -> Void
    let onCancel: () -> Void
    /// first, last, phone, country dial code
    let onSave: (String, String, String, String) -> Void
    @State private var first = ""
    @State private var last = ""
    @State private var phone = ""
    @State private var sync = true
    @State private var country = iosCountries[0]
    @State private var showSync = false
    @State private var codeInput = ""
    @State private var loaded = false
    @State private var copied = false

    private var codeReady: Bool { !codeInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
    private var typedName: String {
        [first, last].map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }.joined(separator: " ")
    }
    /// Their code with the name as typed here, so it always matches the screen.
    private var theirCode: String {
        guard let s = scanned else { return "" }
        let n = typedName.isEmpty ? (s["name"] as? String ?? "") : typedName
        return contactCode(identityPub: s["identity_pub"] as? String ?? "", devicePub: s["device_pub"] as? String ?? "", name: n)
    }

    private func doSave() {
        onSave(first.trimmingCharacters(in: .whitespaces), last.trimmingCharacters(in: .whitespaces),
               phone.trimmingCharacters(in: .whitespaces), country.dial)
    }

    /// Fill in the saved person once, when Edit contact opens.
    private func fillFromEditing() {
        guard !loaded else { return }
        loaded = true
        guard let e = editing else { return }
        let f = e["first"] as? String, l = e["last"] as? String
        if f != nil || l != nil {
            first = f ?? ""; last = l ?? ""
        } else {
            let parts = (e["name"] as? String ?? "").split(separator: " ", maxSplits: 1).map(String.init)
            first = parts.first ?? ""; last = parts.count > 1 ? parts[1] : ""
        }
        phone = e["phone"] as? String ?? ""
        if let d = e["dial"] as? String, let c = iosCountries.first(where: { $0.dial == d }) { country = c }
        sync = false
    }

    /// The person's link: their address, their QR code and code (with the name typed above), Copy and Share.
    @ViewBuilder private func linkedCard(_ s: [String: Any]) -> some View {
        VStack(spacing: 10) {
            VStack(alignment: .leading, spacing: 4) {
                HStack {
                    Image(systemName: "checkmark.circle.fill").foregroundColor(.dvGreen)
                    Text("Linked to WCAHT address").font(.system(size: 14, weight: .semibold)).foregroundColor(.dvInk)
                }
                Text(s["address"] as? String ?? "").font(.system(size: 12)).foregroundColor(.dvBlue)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            let code = theirCode
            if !code.isEmpty {
                if let qr = qrImage(code) {
                    qr.interpolation(.none).resizable().frame(width: 200, height: 200)
                        .padding(14).background(Color.white).clipShape(RoundedRectangle(cornerRadius: 14))
                }
                Text(code).font(.system(size: 11)).foregroundColor(.dvInk)
                    .multilineTextAlignment(.center).textSelection(.enabled)
                HStack(spacing: 10) {
                    Button(action: {
                        UIPasteboard.general.string = code
                        copied = true
                        DispatchQueue.main.asyncAfter(deadline: .now() + 1.5) { copied = false }
                    }) {
                        Label(copied ? "Copied" : "Copy code", systemImage: copied ? "checkmark" : "doc.on.doc")
                            .font(.system(size: 15, weight: .semibold)).foregroundColor(.dvBlue)
                            .frame(maxWidth: .infinity).padding(.vertical, 12)
                            .background(Color.white)
                            .overlay(RoundedRectangle(cornerRadius: 12).stroke(Color.dvBlue))
                            .clipShape(RoundedRectangle(cornerRadius: 12))
                    }
                    let who = typedName.isEmpty ? (s["name"] as? String ?? "this person") : typedName
                    ShareLink(item: "Add \(who) on SoonLoop with this code:\n\(code)") {
                        Label("Share", systemImage: "square.and.arrow.up")
                            .font(.system(size: 15, weight: .semibold)).foregroundColor(.dvBlue)
                            .frame(maxWidth: .infinity).padding(.vertical, 12)
                            .background(Color.white)
                            .overlay(RoundedRectangle(cornerRadius: 12).stroke(Color.dvBlue))
                            .clipShape(RoundedRectangle(cornerRadius: 12))
                    }
                }
            }
        }
        .padding(16).background(Color(hex: 0xE9F7EE)).clipShape(RoundedRectangle(cornerRadius: 14))
    }

    var body: some View {
        let canSave = !first.trimmingCharacters(in: .whitespaces).isEmpty || scanned != nil
        VStack(spacing: 0) {
            HStack {
                Button(action: onCancel) {
                    Image(systemName: "xmark").foregroundColor(.dvInk)
                        .frame(width: 36, height: 36).background(Color.white).clipShape(Circle())
                }
                Spacer()
                Text(editing == nil ? "New Contact" : "Edit Contact").font(.system(size: 17, weight: .semibold)).foregroundColor(.dvInk)
                Spacer()
                Button(action: {
                    guard canSave else { return }
                    let n = [first, last].map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }.joined(separator: " ")
                    if sync && (!n.isEmpty || !phone.isEmpty) { showSync = true } else { doSave() }
                }) {
                    Image(systemName: "checkmark").foregroundColor(.white)
                        .frame(width: 36, height: 36).background(canSave ? Color.dvBlue : Color(hex: 0xCBD3DA)).clipShape(Circle())
                }.disabled(!canSave)
            }
            .padding(.horizontal, 14).padding(.vertical, 12)

            ScrollView {
                VStack(spacing: 18) {
                    VStack(spacing: 0) {
                        TextField("First Name", text: $first).foregroundColor(.dvInk).padding(16)
                        Divider().padding(.leading, 16)
                        TextField("Last Name", text: $last).foregroundColor(.dvInk).padding(16)
                    }
                    .background(Color.white).clipShape(RoundedRectangle(cornerRadius: 14))

                    VStack(spacing: 0) {
                        Menu {
                            ForEach(iosCountries) { c in
                                Button("\(c.flag)  \(c.name)  +\(c.dial)") { country = c }
                            }
                        } label: {
                            HStack {
                                Text("\(country.flag)  \(country.name)").foregroundColor(.dvInk)
                                Spacer()
                                Text("+\(country.dial)").foregroundColor(.dvSub)
                                Image(systemName: "chevron.down").foregroundColor(.dvSub)
                            }.padding(16)
                        }
                        Divider().padding(.leading, 16)
                        HStack {
                            Text("+\(country.dial)").foregroundColor(.dvInk)
                            Spacer().frame(width: 16)
                            TextField("00 000 0000", text: $phone).keyboardType(.numberPad).foregroundColor(.dvInk)
                        }.padding(16)
                    }
                    .background(Color.white).clipShape(RoundedRectangle(cornerRadius: 14))

                    HStack {
                        Text("Sync Contact to Phone").foregroundColor(.dvInk)
                        Spacer()
                        Toggle("", isOn: $sync).labelsHidden()
                    }
                    .padding(16).background(Color.white).clipShape(RoundedRectangle(cornerRadius: 14))

                    // Edit contact: who they are now, before the ways to change it.
                    if editing != nil, let s = scanned { linkedCard(s) }

                    Button(action: onScan) {
                        HStack {
                            Image(systemName: "qrcode")
                            Text(editing == nil ? "Add via QR Code" : "Scan a new QR code")
                            Spacer()
                        }.foregroundColor(.dvBlue).padding(16)
                    }
                    .background(Color.white).clipShape(RoundedRectangle(cornerRadius: 14))

                    // Add by the denvion: contact code. The field is EDITABLE so a code can be
                    // typed, or pasted with the keyboard's own long-press ▸ Paste.
                    //
                    // The clipboard button is SwiftUI's `PasteButton`, not a plain button reading
                    // UIPasteboard: since iOS 16 a programmatic `UIPasteboard.general.string` read
                    // pops an "Allow Paste?" prompt and returns nil unless the user confirms it,
                    // which surfaced here as "Not a contact code" for a perfectly good code.
                    // PasteButton is granted access without any prompt.
                    VStack(alignment: .leading, spacing: 8) {
                        Text(editing == nil ? "Or add by contact code" : "Or paste a new contact code").font(.system(size: 13)).foregroundColor(.dvSub)
                        Text("On the other phone: Settings ▸ Copy my code. Paste or type it here.")
                            .font(.system(size: 11)).foregroundColor(.dvSub)

                        TextField("denvion:…", text: $codeInput, axis: .vertical)
                            .lineLimit(1...3)
                            .font(.system(size: 12, design: .monospaced))
                            .foregroundColor(.dvInk)
                            .autocorrectionDisabled()
                            .textInputAutocapitalization(.never)
                            .padding(12)
                            .background(Color(hex: 0xF1F4F7))
                            .clipShape(RoundedRectangle(cornerRadius: 10))

                        HStack(spacing: 10) {
                            PasteButton(payloadType: String.self) { items in
                                if let s = items.first { codeInput = s }
                            }
                            .labelStyle(.titleAndIcon)
                            .tint(.dvBlue)

                            Button(action: { onPasteCode(codeInput) }) {
                                Text("Use this code")
                                    .font(.system(size: 15, weight: .semibold)).foregroundColor(.white)
                                    .frame(maxWidth: .infinity).padding(.vertical, 12)
                                    .background(codeReady ? Color.dvBlue : Color(hex: 0xCBD3DA))
                                    .clipShape(RoundedRectangle(cornerRadius: 10))
                            }.disabled(!codeReady)
                        }
                    }
                    .padding(16).background(Color.white).clipShape(RoundedRectangle(cornerRadius: 14))

                    if !phone.isEmpty && scanned == nil {
                        Button(action: { onLookup(phone) }) {
                            HStack {
                                Image(systemName: "magnifyingglass")
                                Text("Look up this number on the directory")
                                Spacer()
                            }.foregroundColor(.dvBlue).padding(16)
                        }
                        .background(Color.white).clipShape(RoundedRectangle(cornerRadius: 14))
                    }

                    if editing == nil, let s = scanned { linkedCard(s) }
                }
                .padding(16)
            }
        }
        .background(Color(hex: 0xF2F3F5).ignoresSafeArea())
        .onAppear { fillFromEditing() }
        .onChange(of: (scanned?["address"] as? String) ?? "") { addr in
            if !addr.isEmpty, first.isEmpty, last.isEmpty, let n = scanned?["name"] as? String { first = n }
        }
        .sheet(isPresented: $showSync, onDismiss: { doSave() }) {
            AddToContactsSheet(
                name: [first, last].map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }.joined(separator: " "),
                phone: phone.isEmpty ? "" : "+\(country.dial)\(phone.filter { $0.isNumber })",
                onDone: { showSync = false }
            )
        }
    }
}

struct IOSCountry: Identifiable {
    let id = UUID(); let flag: String; let name: String; let dial: String
}
let iosCountries: [IOSCountry] = [
    IOSCountry(flag: "🇰🇭", name: "Cambodia", dial: "855"),
    IOSCountry(flag: "🇺🇸", name: "United States", dial: "1"),
    IOSCountry(flag: "🇬🇧", name: "United Kingdom", dial: "44"),
    IOSCountry(flag: "🇻🇳", name: "Vietnam", dial: "84"),
    IOSCountry(flag: "🇹🇭", name: "Thailand", dial: "66"),
    IOSCountry(flag: "🇸🇬", name: "Singapore", dial: "65"),
    IOSCountry(flag: "🇮🇳", name: "India", dial: "91"),
    IOSCountry(flag: "🇦🇺", name: "Australia", dial: "61"),
    IOSCountry(flag: "🇯🇵", name: "Japan", dial: "81"),
    IOSCountry(flag: "🇨🇳", name: "China", dial: "86"),
]

/// Presents the system "new contact" editor pre-filled (mirrors Android's ACTION_INSERT).
/// Presenting needs no permission; the user taps Done to save into their contacts.
struct AddToContactsSheet: UIViewControllerRepresentable {
    let name: String
    let phone: String
    let onDone: () -> Void

    func makeCoordinator() -> Coordinator { Coordinator(onDone: onDone) }

    func makeUIViewController(context: Context) -> UINavigationController {
        let c = CNMutableContact()
        let parts = name.split(separator: " ", maxSplits: 1).map(String.init)
        c.givenName = parts.first ?? name
        if parts.count > 1 { c.familyName = parts[1] }
        if !phone.isEmpty {
            c.phoneNumbers = [CNLabeledValue(label: CNLabelPhoneNumberMobile, value: CNPhoneNumber(stringValue: phone))]
        }
        let vc = CNContactViewController(forNewContact: c)
        vc.delegate = context.coordinator
        return UINavigationController(rootViewController: vc)
    }

    func updateUIViewController(_ vc: UINavigationController, context: Context) {}

    final class Coordinator: NSObject, CNContactViewControllerDelegate {
        let onDone: () -> Void
        init(onDone: @escaping () -> Void) { self.onDone = onDone }
        func contactViewController(_ vc: CNContactViewController, didCompleteWith contact: CNContact?) {
            onDone()
        }
    }
}

// ────────────────────────────── conversation ────────────────────────────────
struct ConversationView: View {
    let chat: Chat
    let myDeviceSeed: String
    let myDevicePub: String
    let myIdentitySeed: String
    let myCard: String
    let onBack: () -> Void
    var onGoLive: () -> Void = {}
    var onWatchLive: (LiveInvite) -> Void = { _ in }
    /// Groups (Groups.swift): who I am, the device key a member's copy is sealed to, and the
    /// group info screen.
    var myIdentityPub: String = ""
    var keyFor: (GroupMember) -> String = { $0.devicePub }
    var onGroupInfo: () -> Void = {}
    /// A saved person's chat: tap their name for their contact (Edit contact).
    var onContactInfo: () -> Void = {}
    /// Open another chat (Reply privately, Message <name>, Forward: Respond.swift).
    var onOpenChat: (Chat) -> Void = { _ in }
    /// Ring this contact: a video call (true) or a voice call (Calls.swift).
    var onCall: (Bool) -> Void = { _ in }
    /// An admin changed the group's circles (Circles.swift): the new list, and what happened ("added the circle …").
    var onCircles: (ChatGroup, [GroupCircle], String, [String: Data]) -> Void = { _, _, _, _ in }
    @ObservedObject private var lives = LiveInvites.shared
    /// What the group's meetings left for its folder (RoomFiles.swift): an open folder reads it again.
    @ObservedObject private var roomFiles = RoomFiles.shared
    /// A group chat: `chat.identityPub` is its transcript key "g:<id>".
    @State private var group: ChatGroup? = nil
    @State private var messages: [Msg] = []
    @State private var draft = ""
    @State private var fastMode = false
    @State private var seen = Set<String>()
    /// How many times each seal has been tried and failed to open. Only a SUCCESSFUL open used to
    /// mark a seal `seen`, so a seal that can never open (sealed to a device key we no longer
    /// hold) was retried on every poll forever at ~15 HTTP calls each — starving the loop so newer
    /// messages were never reached. The inbox looked frozen while the app was in fact busy.
    @State private var openFailures: [String: Int] = [:]
    @State private var polling = false
    @State private var myTag = ""
    // The clock in the message box (TimedMessage.swift): opens later or self-destruct, for the
    // NEXT message only, and whether its panel is up.
    @State private var timed = TimedState()
    @State private var timerOpen = false
    /// The chat's folder: every photo, video and file in it (ChatFiles.swift).
    @State private var showFiles = false
    @State private var pickedItem: PhotosPickerItem?
    // The message box's + (Attach.swift): its sheet, the Document sheet behind it, and what that opens.
    @State private var showAttach = false
    /// The message box has the keyboard. Opening the + panel puts the keyboard away, and typing
    /// puts the panel away.
    @FocusState private var typing: Bool
    @State private var showDocSheet = false
    @State private var pickingFile = false
    @State private var pickingDocMedia = false
    @State private var docMediaItem: PhotosPickerItem?
    @State private var scanning = false
    /// "Send photos at full size": a photo isn't resized, a video isn't shrunk.
    @State private var fullSize = false
    @State private var mediaError: String?
    @State private var playing: URL?
    /// A picked photo/video waiting in the composer. It is NOT sent until the user taps send,
    /// so a caption can be typed alongside it.
    @State private var pending: (url: URL, mime: String)?
    // ── Send-before-Send (FastMedia.swift) ──
    // A staged video starts going out the moment it is picked, or while it is being recorded:
    // its encrypted pieces upload, and the recipient's phone pulls them down, before Send.
    // Send then only seals what is already on its way.
    @State private var pendingPre: PreSend?
    @State private var recordingPre: PreSend?
    @State private var showRecorder = false
    @State private var discardRecording = false
    /// Sends in progress from contacts (their pieces landing here), for the header line.
    @ObservedObject private var prefetchState = PrefetchState.shared
    @ObservedObject private var presence = Presence.shared
    // ── Send while you type (FastText.swift) ──
    @ObservedObject private var typingState = TypingState.shared
    @State private var preseal = PreSeal()
    @State private var presealTask: Task<Void, Never>?
    @State private var typingNoteAt = Date.distantPast
    /// Seals whose anchor is not provable yet and that were already in the mailbox at startup
    /// (say, one whose anchor never landed): retried with a growing pause, not on every poll.
    @State private var anchorRetry: [String: (attempts: Int, at: Date)] = [:]
    /// Wall-clock seconds, ticking once a second: drives reveal countdowns and destroy deadlines.
    @State private var nowSecs: Int64 = Int64(Date().timeIntervalSince1970)
    // Pinned messages (Pins.swift): the messages pinned here (their seal ids, newest pin first), the
    // message being asked about, the one just gone to, which pin the bar shows, where to scroll.
    @State private var pinnedIds: [String] = []
    @State private var pinAsk: Msg?
    @State private var flash = ""
    @State private var pinShown = 0
    @State private var scrollTo: UUID?
    // Answering a message (Respond.swift): this chat's reactions (and by message here), the message
    // being replied to, and the message whose full reaction list, reactors or forward picker is up.
    @State private var reactions: [Reaction] = []
    @State private var reactionsByMsg: [String: [Reaction]] = [:]
    @State private var replyTo: ReplyHead?
    @State private var moreFor: Msg?
    @State private var reactorsFor: Msg?
    @State private var forwardFor: Msg?
    // Editing one of my messages, and the message whose "Delete message?" is up (Edits.swift);
    // changeTick: a message here was edited or deleted.
    @State private var editing: Msg?
    @State private var deleteAsk: Msg?
    @State private var changeTick = 0
    // Circles (Circles.swift): the circle shown, when I last looked at each, and the circle being
    // added or changed (its picture, its name, Hide or Remove: an admin pressed and held it).
    @State private var circle = CIRCLE_CHAT
    @State private var circleSeen: [String: Double] = [:]
    @State private var circleSheet: CircleSheetTarget?
    @State private var circleToast = ""
    private let tick = Timer.publish(every: 1, on: .main, in: .common).autoconnect()

    private var isGroup: Bool { !chat.group.isEmpty }
    /// I run this group: I post in its circles and add them.
    private var amAdmin: Bool { isGroup && (group ?? GroupStore.get(chat.group))?.isAdmin(myIdentityPub) == true }
    /// Where the message box writes: Chat for everyone; Announcements, Upcoming and the added
    /// circles for admins; never Pinned.
    private var canPostHere: Bool {
        !isGroup || circle == CIRCLE_CHAT || (amAdmin && circle != CIRCLE_PINS && circle != CIRCLE_FILES)
    }
    /// The section a post from here carries: Upcoming is an announcement that opens later.
    private var postSection: String {
        guard isGroup, amAdmin, circle != CIRCLE_CHAT, circle != CIRCLE_PINS, circle != CIRCLE_FILES else { return "" }
        return circle == SEC_SOON ? SEC_ANN : circle
    }
    /// The message box's grey words for this circle.
    private var composerHint: String {
        if pending != nil { return "Add a caption…" }
        guard isGroup else { return "Message" }
        switch circle {
        case SEC_ANN:
            let n = circleLabel(SEC_ANN, group)
            return n == builtinCircleLabel(SEC_ANN) ? "Announcement…" : "Post in \(n)…"
        case SEC_SOON: return "Set for later…"
        case CIRCLE_CHAT, CIRCLE_PINS, CIRCLE_FILES: return "Message"
        default:
            let n = circleName(circle, group)
            return n.isEmpty ? "Message" : "Post in \(n)…"
        }
    }
    /// Keys of posts that have come (or that I sent), so their Upcoming notice is done.
    private var openedKeys: Set<String> {
        Set(messages.filter { !$0.postKey.isEmpty && $0.section != SEC_SOON }.map { $0.postKey })
    }
    /// A notice whose post hasn't opened yet.
    private func unopenedNotice(_ m: Msg, _ opened: Set<String>) -> Bool {
        m.section == SEC_SOON && !m.deleted && !opened.contains(m.postKey)
    }
    /// The circle's new posts since I last looked (Upcoming: what is still to open).
    private func circleUnread(_ id: String) -> Int {
        let opened = openedKeys
        if id == SEC_SOON {
            return messages.filter { $0.incoming && unopenedNotice($0, opened) && $0.opensAt > nowSecs }.count
        }
        let seenAt = circleSeen[id] ?? 0
        return messages.filter {
            $0.incoming && !$0.sys && !$0.deleted && $0.section == id && $0.at > seenAt
        }.count
    }
    /// What the list shows in this circle.
    private var shownMessages: [Msg] {
        let opened = openedKeys
        switch circle {
        case CIRCLE_CHAT, CIRCLE_FILES: return messages
        case CIRCLE_PINS: return messages.filter { !$0.sealId.isEmpty && pinnedIds.contains($0.sealId) }
        case SEC_SOON:
            return messages.filter {
                (unopenedNotice($0, opened) && $0.opensAt + SOON_GRACE_SECS > nowSecs)
                    || (!$0.incoming && !$0.section.isEmpty && $0.section != SEC_SOON && $0.revealAt > nowSecs)
            }.sorted { ($0.section == SEC_SOON ? $0.opensAt : $0.revealAt) < ($1.section == SEC_SOON ? $1.opensAt : $1.revealAt) }
        default:
            return messages.filter { $0.section == circle && ($0.incoming || $0.revealAt <= nowSecs) }
        }
    }
    /// In place of the message box, where I only read.
    private var readOnlyLine: String {
        if circle == CIRCLE_PINS { return "Pinned messages from the chat. Tap Chat to write." }
        let n = circleLabel(circle == SEC_SOON ? SEC_ANN : circle, group)
        return "Only admins post in \(n.isEmpty ? "this circle" : n). You can react, or reply privately."
    }
    /// The circle's name over a post, where posts from every circle show together (Chat, Pinned).
    private func bubbleTag(_ m: Msg) -> String {
        circle == CIRCLE_CHAT || circle == CIRCLE_PINS || circle == CIRCLE_FILES ? circleName(m.section, group) : ""
    }
    /// Upcoming with no time chosen: open the clock first.
    private func needsOpenTime(_ rv: Int64) -> Bool {
        guard isGroup, circle == SEC_SOON, rv <= Int64(Date().timeIntervalSince1970) else { return false }
        timed = TimedState()
        timerOpen = true
        typing = false
        circleToast = "Choose when it opens"
        DispatchQueue.main.asyncAfter(deadline: .now() + 2.5) { if circleToast == "Choose when it opens" { circleToast = "" } }
        return true
    }
    /// A post set for later in a circle: everyone gets a notice now, with when it opens.
    private func sendSoonNotice(_ g: ChatGroup, _ section: String, _ key: String, _ at: Int64) async {
        guard !section.isEmpty, at > Int64(Date().timeIntervalSince1970) else { return }
        let me = myIdentityPub
        let keys = Dictionary(groupRecipients(g, me).map { ($0.identityPub, keyFor($0)) }, uniquingKeysWith: { a, _ in a })
        let body = soonNoticeText(section, g, at: at, now: Int64(Date().timeIntervalSince1970))
        let ids = await groupSendText(g, me: me, seed: myIdentitySeed, card: myCard, event: "msg", body: body,
                                      keyFor: { keys[$0.identityPub] ?? $0.devicePub },
                                      section: SEC_SOON, key: key, at: at, forSection: section)
        if let sid = ids.first {
            Store.addThreadMsg(chat.identityPub, sid, body, false, section: SEC_SOON, postKey: key, opensAt: at, forSection: section)
            await MainActor.run {
                messages.append(Msg(text: body, incoming: false, time: nowTime(), state: .opened, sealId: sid,
                                    section: SEC_SOON, postKey: key, opensAt: at, forSection: section))
            }
        }
    }
    /// I looked in `c` just now: its count clears.
    private func markCircle(_ c: String) {
        Store.markCircleSeen(chat.identityPub, c)
        circleSeen = Store.circleSeen(chat.identityPub)
    }
    /// An admin's change to the circles: everyone in the group gets the new row. `photos`: circle
    /// pictures new on this phone, by hash.
    private func changeCircles(_ next: [GroupCircle], _ what: String, _ photos: [String: Data] = [:]) {
        guard let g = group ?? GroupStore.get(chat.group) else { return }
        onCircles(g, next, what, photos)
        group = GroupStore.get(chat.group) ?? g
        messages.append(Msg(text: "You \(what)", incoming: false, time: nowTime(), state: .opened, sys: true))
    }
    private func circleNameTaken(_ n: String) {
        circleToast = "There's already a circle called \(n)"
        DispatchQueue.main.asyncAfter(deadline: .now() + 2.5) { circleToast = "" }
    }
    /// The sheet for a new circle, or for the one an admin held.
    @ViewBuilder private func circleSheetView(_ target: CircleSheetTarget) -> some View {
        if target.id == NEW_CIRCLE_SHEET {
            CircleEditSheet(
                title: "New circle", initialName: "", defaultName: "", icon: nil, photo: nil,
                canHide: false, canRemove: false,
                onSave: { name, bytes, _ in
                    circleSheet = nil
                    guard !name.isEmpty, let g = group ?? GroupStore.get(chat.group) else { return }
                    if g.added.contains(where: { $0.name.lowercased() == name.lowercased() }) { circleNameTaken(name); return }
                    guard g.added.count < GROUP_MAX_CIRCLES else { return }
                    let c = GroupCircle(id: newCircleId(), name: name, photo: bytes.map { groupPhotoHash($0) } ?? "")
                    changeCircles(g.circles + [c], "added the circle “\(name)”", bytes.map { [c.photo: $0] } ?? [:])
                    circle = c.id
                },
                onHide: {}, onRemove: {},
                onDismiss: { circleSheet = nil })
        } else if let g = group ?? GroupStore.get(chat.group),
                  let c = g.circle(target.id) ?? (BUILTIN_CIRCLES.contains(target.id) ? GroupCircle(id: target.id, name: "") : nil) {
            let id = target.id
            let builtin = BUILTIN_CIRCLES.contains(id)
            let label = circleLabel(id, g)
            // `c` as it is now, in the group's list (a built-in one not changed before goes in now)
            let withCircle: (GroupCircle) -> [GroupCircle] = { next in
                g.circle(id) != nil ? g.circles.map { $0.id == id ? next : $0 } : g.circles + [next]
            }
            CircleEditSheet(
                title: "Edit circle", initialName: label, defaultName: builtin ? builtinCircleLabel(id) : "",
                icon: builtinCircleIcon(id), photo: GroupPhotoCache.shared.circleImage(g.id, c.photo),
                canHide: builtin && id != CIRCLE_CHAT, canRemove: !builtin,
                onSave: { typed, bytes, photoRemoved in
                    circleSheet = nil
                    // a built-in one given its own name back keeps no name of its own
                    let name = builtin && (typed.isEmpty || typed == builtinCircleLabel(id)) ? "" : typed
                    if !builtin && name.isEmpty { return }
                    if !builtin && g.added.contains(where: { $0.id != id && $0.name.lowercased() == name.lowercased() }) {
                        circleNameTaken(name); return
                    }
                    let photo = bytes.map { groupPhotoHash($0) } ?? (photoRemoved ? "" : c.photo)
                    if name == c.name && photo == c.photo { return }
                    let newLabel = name.isEmpty ? builtinCircleLabel(id) : name
                    let what = newLabel != label ? "renamed the circle “\(label)” to “\(newLabel)”"
                        : !photo.isEmpty ? "changed the picture of the circle “\(newLabel)”"
                        : "removed the picture of the circle “\(newLabel)”"
                    var next = c; next.name = name; next.photo = photo
                    changeCircles(withCircle(next), what, bytes.map { [photo: $0] } ?? [:])
                },
                onHide: {
                    circleSheet = nil
                    var next = c; next.hidden = true
                    changeCircles(withCircle(next), "hid the circle “\(label)”")
                    if circle == id { circle = CIRCLE_CHAT }
                },
                onRemove: {
                    circleSheet = nil
                    changeCircles(g.circles.filter { $0.id != id }, "removed the circle “\(label)”")
                    if circle == id { circle = CIRCLE_CHAT }
                },
                onDismiss: { circleSheet = nil })
        } else {
            // the group or the circle is gone meanwhile: nothing to change
            Color.clear.onAppear { circleSheet = nil }
        }
    }
    /// The row of circles under a group's header.
    @ViewBuilder private var circlesBar: some View {
        if isGroup && !leftGroup, let g = group ?? GroupStore.get(chat.group) {
            CirclesRow(items: circleItems(g, unread: { circleUnread($0) }), selected: showFiles ? CIRCLE_FILES : circle,
                       canAdd: amAdmin && !g.gone, groupId: g.id,
                       onPick: { id in
                           if id == CIRCLE_FILES {
                               withAnimation(.spring(response: 0.32, dampingFraction: 0.88)) {
                                   if showFiles { showFiles = false }
                                   else {
                                       // the folder sits where the message box is: from a circle I only read, back to Chat under it
                                       if !canPostHere { circle = CIRCLE_CHAT }
                                       typing = false; showAttach = false; timerOpen = false; showFiles = true
                                   }
                               }
                           } else {
                               showFiles = false
                               circle = id
                           }
                       },
                       onHold: { id in circleSheet = CircleSheetTarget(id: id) },
                       onAdd: { circleSheet = CircleSheetTarget(id: NEW_CIRCLE_SHEET) })
            Rectangle().fill(Color.dvHair).frame(height: 1)
        }
    }
    // A "real" conversation is linked to a contact's device key or is a group (vs. the demo threads).
    private var real: Bool { !chat.devicePub.isEmpty || isGroup }
    /// A group I have left or was removed from: no message box, no going live to it.
    private var leftGroup: Bool {
        guard isGroup, let g = group ?? GroupStore.get(chat.group) else { return isGroup }
        return g.gone
    }
    /// Is the other person typing to us? Drives the header line and the "…" bubble at the end of
    /// the chat. nowSecs ticks every second, so both also go away on their own.
    @MainActor private var peerTyping: Bool {
        typingState.isTyping(chat.identityPub, at: Date(timeIntervalSince1970: TimeInterval(nowSecs)))
    }
    /// The end of the chat is on screen: only then does the typing bubble scroll into view.
    @State private var atBottom = true

    var body: some View {
        VStack(spacing: 0) {
            // back, who it is, then round grey buttons and the red LIVE pill (owner's design 2026-12-06)
            HStack(spacing: 6) {
                Button(action: onBack) {
                    Image(systemName: "chevron.left").font(.system(size: 20, weight: .medium)).foregroundColor(.dvInk)
                        .frame(width: 28, height: 40).contentShape(Rectangle())
                }
                .accessibilityLabel("Back")
                if isGroup {
                    // A group: its name, how many are in it and who; tap for group info.
                    Button(action: onGroupInfo) {
                        HStack(spacing: 10) {
                            GroupAvatar(group?.name ?? chat.name, 44, groupId: chat.group)
                            VStack(alignment: .leading, spacing: 2) {
                                Text(group?.name ?? chat.name).font(.system(size: 17, weight: .bold)).foregroundColor(.dvInk).lineLimit(1)
                                groupSubline
                            }
                            Spacer(minLength: 0)
                        }
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                } else {
                    // A saved person: tap their name or picture for their contact (Edit contact, owner 2026-12-18).
                    Button(action: onContactInfo) {
                        HStack(spacing: 10) {
                            StatusAvatar(chat.name, 44, identityPub: real ? chat.identityPub : "")
                            VStack(alignment: .leading, spacing: 2) {
                                Text(chat.name).font(.system(size: 17, weight: .bold)).foregroundColor(.dvInk).lineLimit(1)
                                // Send-before-Send, receiving end: their video is already landing here.
                                if let coming = prefetchState.incoming[chat.identityPub] {
                                    Text("Sending you something · \(mbLabel(coming)) here")
                                        .font(.system(size: 13, weight: .semibold)).foregroundColor(.dvGreen).lineLimit(1)
                                } else if peerTyping {
                                    Text("typing…")
                                        .font(.system(size: 13, weight: .semibold)).foregroundColor(.dvGreen).lineLimit(1)
                                } else if let st = real ? shownStatus(presence.peers[chat.identityPub], presence.clock) : nil {
                                    // their status (Presence.swift); nothing when they send none (an older app)
                                    Text(statusLabel(st))
                                        .font(.system(size: 13, weight: .semibold)).foregroundColor(statusTextColor(st)).lineLimit(1)
                                }
                            }
                            Spacer(minLength: 0)
                        }
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .disabled(!(real && chat.isContact))
                }
                // The chat's folder: every photo, video and file in it (ChatFiles.swift). It opens in
                // the keyboard's place under the message box, as the + panel does. A group has it in
                // its circles row (Files) instead, unless its admins hid Files there.
                if real && (!isGroup || leftGroup || group?.circle(CIRCLE_FILES)?.hidden == true) {
                    headerCircle("folder", "Media and files") {
                        withAnimation(.spring(response: 0.32, dampingFraction: 0.88)) {
                            if showFiles {
                                showFiles = false
                            } else {
                                typing = false
                                showAttach = false
                                timerOpen = false
                                showFiles = true
                            }
                        }
                    }
                }
                // seal mode: StrictSeal (lock) or FastSeal (bolt)
                headerCircle(fastMode ? "bolt" : "lock", fastMode ? "FastSeal" : "StrictSeal") { fastMode.toggle() }
                // Squad live: start one with this friend (or this group's members) already picked
                // (LiveScreens.swift). In a group only its admins can (owner 2026-12-06).
                if real && !leftGroup && (!isGroup || group?.isAdmin(myIdentityPub) == true) { GoLiveButton(action: onGoLive) }
                // Call: a voice call or a video call (Calls.swift)
                if !isGroup {
                    Menu {
                        Button(action: { onCall(false) }) { Label("Voice call", systemImage: "phone") }
                        Button(action: { onCall(true) }) { Label("Video call", systemImage: "video") }
                    } label: {
                        Image(systemName: "phone").font(.system(size: 17, weight: .regular)).foregroundColor(Color(hex: 0x334155))
                            .frame(width: 40, height: 40).background(Circle().fill(Color(hex: 0xF1F3F5)))
                    }
                    .accessibilityLabel("Call")
                }
            }
            .padding(.leading, 6).padding(.trailing, 8).padding(.vertical, 8)
            .frame(maxWidth: .infinity)
            .background(Color.white.ignoresSafeArea(edges: .top))            .padding(.horizontal, 12).padding(.vertical, 8)
            .frame(maxWidth: .infinity)
            .background(Color.white.ignoresSafeArea(edges: .top))
            Rectangle().fill(Color.dvHair).frame(height: 1)
            // a group's circles: Chat, Announcements, Upcoming, Pinned, Files and the admins' own (Circles.swift)
            circlesBar
            // they're live right now, and I'm invited
            if let inv = lives.liveFrom(chat.identityPub) { LiveBanner(inv: inv) { onWatchLive(inv) } }
            // Pinned messages (Pins.swift): tap to go to one; with several, each tap goes on to the next.
            let pinnedMsgs = pinnedIds.compactMap { id in messages.first { $0.sealId == id } }
            if !pinnedMsgs.isEmpty && circle == CIRCLE_CHAT {
                let at = pinShown % pinnedMsgs.count
                PinnedBar(msgs: pinnedMsgs, at: at, group: isGroup,
                          onTap: {
                              let target = pinnedMsgs[at]
                              scrollTo = target.id
                              flash = target.sealId
                              pinShown = (at + 1) % pinnedMsgs.count
                              DispatchQueue.main.asyncAfter(deadline: .now() + 1.6) { if flash == target.sealId { flash = "" } }
                          },
                          onUnpin: { pinMessage(pinnedMsgs[at], nil) })
            }

            ScrollViewReader { proxy in
                ScrollView {
                    LazyVStack(spacing: 0) {
                        let inChat = circle == CIRCLE_CHAT || circle == CIRCLE_FILES
                        let list = shownMessages
                        let opened = openedKeys
                        if inChat { DateChip("Today") }
                        if list.isEmpty && !inChat {
                            CircleEmpty(circle: circle, name: circleLabel(circle, group), admin: amAdmin)
                        }
                        ForEach(list) { m in
                            if m.sys {
                                // "Maya added Tef": a note about the group, not a message
                                DateChip(m.text).id(m.id)
                            } else if m.section == SEC_SOON {
                                // an Upcoming notice: a card counting down until its post opens; once
                                // the post is here, nothing (Chat keeps its place for pins and replies)
                                if unopenedNotice(m, opened) && m.opensAt + SOON_GRACE_SECS > nowSecs {
                                    UpcomingCard(from: m.incoming ? (m.from.isEmpty ? "Admin" : m.from) : "You",
                                                 circle: circleName(m.forSection, group), opensAt: m.opensAt, now: nowSecs)
                                        .id(m.id)
                                } else {
                                    Color.clear.frame(height: 0).id(m.id)
                                }
                            } else if circle == SEC_SOON {
                                // my own post set for later: its words (I wrote them) and when it opens
                                UpcomingCard(from: "You", circle: circleName(m.section, group), opensAt: m.revealAt,
                                             now: nowSecs, preview: m.kind == .text ? m.text : "📎 " + m.text)
                                    .id(m.id)
                            } else {
                            VStack(spacing: 0) {
                            Bubble(m, now: nowSecs, pinned: !m.sealId.isEmpty && pinnedIds.contains(m.sealId),
                                   quote: QuoteHooks(me: myIdentityPub, nameOf: { localName($0) }, onTap: quoteTap(m)),
                                   tag: bubbleTag(m), announcement: m.section == SEC_ANN) { burnt(m) } // burn finished: gone for good
                            // press and hold (Respond.swift, as WhatsApp): reactions, then Reply, Reply
                            // privately, Message <name>, Copy, Forward and Pin / Unpin (Pins.swift)
                            .contextMenu {
                                if canAnswer(m) {
                                    ControlGroup {
                                        ForEach(QUICK_REACTIONS, id: \.self) { e in
                                            Button { react(m, e) } label: { Text(e) }
                                        }
                                        Button { moreFor = m } label: { Label("More reactions", systemImage: "plus") }
                                    }
                                    .controlGroupStyle(.palette)
                                    // from a circle I can't write in, the reply goes in Chat (Circles.swift)
                                    Button { if !canPostHere { circle = CIRCLE_CHAT }; replyTo = headFor(m); if replyTo != nil { focusSoon() } } label: {
                                        Label("Reply", systemImage: "arrowshape.turn.up.left")
                                    }
                                    if hasMember(m) {
                                        Button { replyPrivately(m) } label: { Label("Reply privately", systemImage: "person") }
                                        Button { if let c = memberChat(m) { onOpenChat(c) } } label: {
                                            Label("Message \(m.from.isEmpty ? "them" : m.from)", systemImage: "message")
                                        }
                                    }
                                }
                                if m.kind == .text && m.state == .opened && !m.deleted {
                                    Button { UIPasteboard.general.string = m.text } label: { Label("Copy", systemImage: "doc.on.doc") }
                                }
                                if canForward(m) {
                                    Button { forwardFor = m } label: { Label("Forward", systemImage: "arrowshape.turn.up.right") }
                                }
                                // Edit, Delete (Edits.swift)
                                if canEdit(m) {
                                    Button { startEdit(m) } label: { Label("Edit", systemImage: "pencil") }
                                }
                                if canPin(m) {
                                    let pinned = pinnedIds.contains(m.sealId)
                                    Button { if pinned { pinMessage(m, nil) } else { pinAsk = m } } label: {
                                        Label(pinned ? "Unpin" : "Pin", systemImage: pinned ? "pin.slash" : "pin")
                                    }
                                }
                                if !m.sys && (m.state == .opened || m.state == .plain) {
                                    Button(role: .destructive) { deleteAsk = m } label: { Label("Delete", systemImage: "trash") }
                                }
                            }
                            // its reactions, just under it (tap: who reacted)
                            if let list = reactionsByMsg[m.sealId], !list.isEmpty {
                                HStack {
                                    if !m.incoming { Spacer() }
                                    ReactionChips(list: list, onTap: { reactorsFor = m })
                                    if m.incoming { Spacer() }
                                }
                                .padding(.horizontal, 10)
                                .offset(y: -4)
                            }
                            }
                            .background(flash.isEmpty || m.sealId != flash ? Color.clear : Color.dvBlue.opacity(0.15))
                            .animation(.easeInOut(duration: 0.3), value: flash)
                            .id(m.id)
                            // Self-destruct after opening: on screen for the first time (or just
                            // sent, in a group), so its countdown starts now.
                            .onAppear { startBurn(m.id) }
                            .onChange(of: m.state) { _, _ in startBurn(m.id) }
                            }
                        }
                        // their message is on its way: "…" until it lands (typingState.stop) or they stop
                        if peerTyping { TypingBubble().id("typing") }
                        // marks the end of the chat: is the reader at the bottom?
                        Color.clear.frame(height: 1)
                            .onAppear { atBottom = true }
                            .onDisappear { atBottom = false }
                    }
                    .padding(.horizontal, 12).padding(.vertical, 8)
                }
                .onChange(of: messages.count) { _ in
                    if let last = shownMessages.last { withAnimation { proxy.scrollTo(last.id, anchor: .bottom) } }
                    if circle != CIRCLE_CHAT && circle != CIRCLE_FILES { markCircle(circle) } // looking at it: seen
                    refreshPinned()
                    refreshReactions()
                }
                // another circle (Circles.swift): seen now, and shown from its newest
                .onChange(of: circle) { _, c in
                    if c != CIRCLE_CHAT && c != CIRCLE_FILES { markCircle(c) }
                    DispatchQueue.main.async { if let last = shownMessages.last { proxy.scrollTo(last.id, anchor: .bottom) } }
                }
                // an admin removed or hid the circle I was in: back to Chat
                .onChange(of: group?.circles) { _, _ in
                    guard let g = group else { return }
                    if !circleItems(g, unread: { _ in 0 }).contains(where: { $0.id == circle }) { circle = CIRCLE_CHAT }
                    if showFiles && g.circle(CIRCLE_FILES)?.hidden == true { showFiles = false }
                }
                // the pinned bar was tapped: go to that message
                .onChange(of: scrollTo) { _, target in
                    if let target { withAnimation { proxy.scrollTo(target, anchor: .center) } }
                    scrollTo = nil
                }
                .onChange(of: messages.last?.sealId) { _, _ in refreshPinned(); refreshReactions() }
                .onChange(of: reactions) { _, _ in refreshReactions() }
                .onChange(of: nowSecs / 30) { _, _ in refreshPinned() } // a pin whose time is up goes
                // a message here edited or deleted (Edits.swift): the newest one kept whole in view
                // for someone reading at the bottom
                .onChange(of: changeTick) { _, _ in
                    if atBottom, let last = messages.last { withAnimation { proxy.scrollTo(last.id, anchor: .bottom) } }
                }
                // "Delete message?" (Edits.swift), as WhatsApp asks
                .confirmationDialog("Delete message?",
                                    isPresented: Binding(get: { deleteAsk != nil }, set: { if !$0 { deleteAsk = nil } }),
                                    titleVisibility: .visible, presenting: deleteAsk) { m in
                    if canDeleteForEveryone(m) {
                        Button("Delete for everyone", role: .destructive) { deleteForEveryone(m) }
                    }
                    Button("Delete for me", role: .destructive) { deleteForMe(m) }
                    Button("Cancel", role: .cancel) {}
                } message: { m in
                    Text(verbatim: deleteQuestion(m))
                }
                .confirmationDialog("Choose how long your pin lasts",
                                    isPresented: Binding(get: { pinAsk != nil }, set: { if !$0 { pinAsk = nil } }),
                                    titleVisibility: .visible, presenting: pinAsk) { m in
                    ForEach(PIN_DURATIONS.indices, id: \.self) { i in
                        Button(PIN_DURATIONS[i].label) { pinMessage(m, PIN_DURATIONS[i].seconds) }
                    }
                    Button("Cancel", role: .cancel) {}
                } message: { _ in
                    Text("You can unpin at any time.")
                }
                // answering a message (Respond.swift): every reaction, who reacted, where to forward
                .sheet(item: $moreFor) { m in
                    MoreReactionsSheet(mine: reactionsByMsg[m.sealId]?.first(where: { $0.by == myIdentityPub })?.emoji,
                                       onPick: { e in moreFor = nil; react(m, e) },
                                       onClose: { moreFor = nil })
                }
                .sheet(item: $reactorsFor) { m in
                    let list = reactionsByMsg[m.sealId] ?? []
                    ReactorsSheet(list: list, me: myIdentityPub, nameOf: { localName($0) ?? "Someone" },
                                  onRemoveMine: {
                                      reactorsFor = nil
                                      if let mine = list.first(where: { $0.by == myIdentityPub }) { react(m, mine.emoji) } // the same again: taken away
                                  },
                                  onClose: { reactorsFor = nil })
                }
                .sheet(item: $forwardFor) { m in
                    ForwardSheet(chats: forwardTargets(), onPick: { c in forwardFor = nil; forward(m, to: c) },
                                 onClose: { forwardFor = nil })
                }
                // Bring the bubble into view, but only for a reader already at the bottom: never
                // pull someone away from older messages they scrolled up to read.
                .onChange(of: peerTyping) { _, typing in
                    if typing && atBottom { withAnimation { proxy.scrollTo("typing", anchor: .bottom) } }
                }
            }
            .background(Color.dvConv)

            // editing (Edits.swift): the message being changed, over the message box
            if !leftGroup, let e = editing {
                EditingBar(was: e.text, onClose: { editing = nil; draft = "" })
            } else if !leftGroup, let h = replyTo, h.quotes {
                // replying (Respond.swift): the message answered, over the message box
                ReplyingBar(h: h, me: myIdentityPub, nameOf: { localName($0) }, onClose: { replyTo = nil })
            }
            if leftGroup {
                // Left or removed: no message box, as other messengers do.
                Text("You can't send messages to this group because you're no longer a member.")
                    .font(.system(size: 13)).foregroundColor(.dvSub).multilineTextAlignment(.center)
                    .padding(.horizontal, 28).padding(.vertical, 18)
                    .frame(maxWidth: .infinity).background(Color.white)
            } else if !canPostHere {
                // a circle only admins post in, or Pinned (Circles.swift)
                CircleReadOnlyBar(text: readOnlyLine)
            } else {
                composer
            }
        }
        .background(Color.dvConv)
        .navigationBarHidden(true)
        // a short note over the message box (Circles.swift)
        .overlay(alignment: .bottom) {
            if !circleToast.isEmpty {
                Text(circleToast).font(.system(size: 14)).foregroundColor(.white)
                    .padding(.horizontal, 16).padding(.vertical, 10)
                    .background(Capsule().fill(Color.black.opacity(0.78)))
                    .padding(.bottom, 96)
                    .transition(.opacity)
                    .allowsHitTesting(false)
            }
        }
        // a new circle, or one an admin held: its picture, its name, Hide or Remove (Circles.swift)
        .sheet(item: $circleSheet) { t in circleSheetView(t) }
        // Load the picked item's raw bytes and seal them. Videos come back as a movie
        // transferable; images as Data.
        .onReceive(tick) { _ in
            nowSecs = Int64(Date().timeIntervalSince1970)
            // Only a bubble on screen plays its burn. One whose time ran out while scrolled away (or
            // under the clock's panel) goes here instead, once the burn would have finished.
            for m in messages where m.destroyAt > 0 && nowSecs >= m.destroyAt + BURN_SWEEP_SECS { burnt(m) }
        }
        .onChange(of: draft) { _, value in draftChanged(value) }
        .onChange(of: replyTo) { _, _ in draftChanged(draft) } // a reply is sealed ahead with its quote
        .onChange(of: pickedItem) { _, item in
            guard let item else { return }
            showAttach = false // picked from the + sheet's Photos
            Task {
                let isVideo = item.supportedContentTypes.contains { $0.conforms(to: .movie) }
                var src: URL?
                if isVideo {
                    // as a FILE: a long clip loaded as Data would sit in memory in full
                    src = (try? await item.loadTransferable(type: PickedMovie.self))?.url
                } else if let data = try? await item.loadTransferable(type: Data.self) {
                    let f = cacheDir.appendingPathComponent("pick-\(UUID().uuidString).jpg")
                    try? data.write(to: f)
                    src = f
                }
                await MainActor.run {
                    if let src { stageMedia(src, isVideo ? VideoShrinker.mimeOf(src) : "image/jpeg") }
                    else { mediaError = "Couldn't read that item" }
                    pickedItem = nil
                }
            }
        }
        // Leaving the chat abandons whatever was staged but never sent.
        .onDisappear {
            if real { Store.markThreadSeen(chat.identityPub) } // open = seen: the list's count clears
            presealTask?.cancel()
            preseal.reset()
            if let p = pendingPre { Task { await p.cancel() } }
            if let p = recordingPre { Task { await p.cancel() } }
            pendingPre = nil
            recordingPre = nil
        }
        .alert("Media", isPresented: Binding(get: { mediaError != nil }, set: { if !$0 { mediaError = nil } })) {
            Button("OK", role: .cancel) { mediaError = nil }
        } message: { Text(mediaError ?? "") }
        // Play a DECRYPTED video from local storage — nothing here touches the network.
        .fullScreenCover(item: Binding(get: { playing.map { PlayerItem(url: $0) } }, set: { if $0 == nil { playing = nil } })) { item in
            VideoPlayer(player: AVPlayer(url: item.url))
                .ignoresSafeArea()
                .overlay(alignment: .topTrailing) {
                    Button(action: { playing = nil }) {
                        Image(systemName: "xmark.circle.fill").font(.system(size: 30)).foregroundColor(.white.opacity(0.9))
                    }.padding()
                }
        }
        .environment(\.playVideo, { url in playing = url })
        .task {
            // one-time: compute my inbox tag + restore persisted history, then live-poll
            if myTag.isEmpty, !myDevicePub.isEmpty {
                let j = SealCore.mailboxTag(myDevicePub)
                if let d = (try? JSONSerialization.jsonObject(with: Data(j.utf8))) as? [String: Any] {
                    myTag = d["mailbox_tag"] as? String ?? ""
                }
            }
            if isGroup {
                group = GroupStore.get(chat.group)
                circleSeen = Store.circleSeen(chat.identityPub)
            }
            if real {
                Store.markThreadSeen(chat.identityPub)
                if messages.isEmpty {
                    // seed `seen` with every opened-seal id so poll skips them...
                    for o in Store.inbox(myTag) { if let id = o["id"] as? String { seen.insert(id) } }
                    // Gone since last time: view-once messages seen, and ones whose time ran out.
                    for f in Store.dropBurnt(chat.identityPub) { try? FileManager.default.removeItem(atPath: f) }
                    // ...then restore the durable transcript for THIS peer (both directions, in order).
                    let stored = Store.thread(chat.identityPub)
                    for o in stored {
                        let media = o["media"] as? String ?? ""
                        let isSys = (o["sys"] as? Bool) == true
                        // a reply's head comes off its text and shows as a quote (Respond.swift)
                        let (head, body): (ReplyHead?, String) = media.isEmpty && !isSys
                            ? ReplyMark.split(o["text"] as? String ?? "") : (nil, o["text"] as? String ?? "")
                        let incomingMsg = (o["incoming"] as? Bool) ?? false
                        let sec = o["sec"] as? String ?? ""
                        let atSecs = (o["at"] as? NSNumber)?.int64Value ?? 0
                        // my own post set for later (Circles.swift): still sealed until its time
                        let nowLoad = Int64(Date().timeIntervalSince1970)
                        messages.append(Msg(
                            text: body,
                            incoming: (o["incoming"] as? Bool) ?? false, time: "",
                            kind: media.isEmpty ? .text
                                : ((o["file"] as? Bool) == true || isFileMime(o["mime"] as? String ?? "") ? .file : .image),
                            state: .opened,
                            // older entries have no "read": shown as read, as before
                            read: (o["read"] as? Bool) ?? true,
                            revealAt: !incomingMsg && sec != SEC_SOON && atSecs > nowLoad ? atSecs : 0,
                            destroyAt: (o["destroy_at"] as? NSNumber)?.int64Value ?? 0,
                            mediaPath: media, mediaMime: o["mime"] as? String ?? "",
                            sealId: o["id"] as? String ?? "",
                            from: o["from"] != nil ? ((o["from_name"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? "Someone") : "",
                            sys: isSys,
                            burnAfter: (o["burn_after"] as? NSNumber)?.int64Value ?? 0,
                            quote: head,
                            fromId: (o["incoming"] as? Bool) == true ? (o["from"] as? String ?? "") : "",
                            // edited or deleted for everyone (Edits.swift)
                            at: (o["ts"] as? NSNumber)?.doubleValue ?? 0,
                            edited: o["edited_at"] != nil,
                            deleted: (o["deleted"] as? Bool) == true,
                            // a post to a circle, or an Upcoming notice (Circles.swift)
                            section: sec,
                            postKey: o["ak"] as? String ?? "",
                            opensAt: sec == SEC_SOON ? atSecs : 0,
                            forSection: o["f"] as? String ?? ""
                        ))
                    }
                    _ = markDeletedQuotes(stored)
                }
                // this chat's reactions, and a private reply or forward waiting for it (Respond.swift)
                reactions = Store.reactions(chat.identityPub)
                refreshReactions()
                takeHandoff()
                // Opening the chat acknowledges everything in it, as on Android: a message stored by
                // the chat-list poll was never acknowledged, so the sender's R never turned blue (and
                // a self-destruct on their side never started).
                if !isGroup, !chat.devicePub.isEmpty, !myIdentityPub.isEmpty {
                    let unacked = Store.incomingSealIds(chat.identityPub).filter { !Store.hasReceipted($0) }
                    if !unacked.isEmpty {
                        Store.markReceipted(unacked)
                        let peer = chat.devicePub, me = myIdentityPub
                        Task.detached { await sendReadReceipts(peer, unacked, me) }
                    }
                }
                // every 1.5 s, every 0.4 s while the other person is typing to us
                while !Task.isCancelled {
                    await poll()
                    try? await Task.sleep(nanoseconds: typingState.isHot(chat.identityPub) ? HOT_POLL_NANOS : CONVERSATION_POLL_NANOS)
                }
            }
        }
        // View once: seen, and now the chat is left — gone, on this phone.
        .onDisappear {
            if real { for f in Store.dropBurnt(chat.identityPub) { try? FileManager.default.removeItem(atPath: f) } }
        }
        // The + panel's Document sheet (Attach.swift), and what it opens.
        .sheet(isPresented: $showDocSheet) {
            DocumentSheet(onFiles: { showDocSheet = false; afterSheet { pickingFile = true } },
                          onPhotoVideo: { showDocSheet = false; afterSheet { pickingDocMedia = true } },
                          onScan: { showDocSheet = false; afterSheet { scanning = true } },
                          onClose: { showDocSheet = false })
        }
        .fileImporter(isPresented: $pickingFile, allowedContentTypes: [.item]) { result in
            guard case .success(let url) = result else { return }
            // A file from Files is only lent: copy it out while access is granted.
            let ok = url.startAccessingSecurityScopedResource()
            defer { if ok { url.stopAccessingSecurityScopedResource() } }
            let copy = FileManager.default.temporaryDirectory
                .appendingPathComponent("doc-\(UUID().uuidString)-\(safeFileName(url.lastPathComponent))")
            if (try? FileManager.default.copyItem(at: url, to: copy)) != nil {
                sendFile(copy, name: url.lastPathComponent, mime: fileMime(url))
            } else {
                mediaError = "Couldn't read that file"
            }
        }
        // "Choose photo or video" under Document: sent as a FILE, original bytes, no resize.
        .photosPicker(isPresented: $pickingDocMedia, selection: $docMediaItem, matching: .any(of: [.images, .videos]))
        .onChange(of: docMediaItem) { _, item in
            guard let item else { return }
            docMediaItem = nil
            Task {
                let isVideo = item.supportedContentTypes.contains { $0.conforms(to: .movie) }
                var src: URL?
                if isVideo {
                    src = (try? await item.loadTransferable(type: PickedMovie.self))?.url
                } else if let data = try? await item.loadTransferable(type: Data.self) {
                    let ext = item.supportedContentTypes.first?.preferredFilenameExtension ?? "jpg"
                    let f = FileManager.default.temporaryDirectory.appendingPathComponent("doc-\(UUID().uuidString).\(ext)")
                    if (try? data.write(to: f)) != nil { src = f }
                }
                await MainActor.run {
                    guard let src else { mediaError = "Couldn't read that item"; return }
                    let stamp = DateFormatter()
                    stamp.dateFormat = "yyyy-MM-dd HH.mm.ss"
                    let name = "\(isVideo ? "Video" : "Photo") \(stamp.string(from: Date())).\(src.pathExtension)"
                    sendFile(src, name: name, mime: fileMime(src))
                }
            }
        }
        .fullScreenCover(isPresented: $scanning) {
            DocScanner { url in
                scanning = false
                if let url { sendFile(url, name: url.lastPathComponent, mime: "application/pdf") }
            }
            .ignoresSafeArea()
        }
    }

    private var composer: some View {
        VStack(spacing: 0) {
            // The clock's panel (TimedMessage.swift) slides up above the message box, which
            // becomes the bottom of a sheet.
            if timerOpen {
                VStack(spacing: 0) {
                    TimedPanel(state: $timed, now: nowSecs)
                    Color.clear.frame(height: 4)
                }
                .transition(.move(edge: .bottom).combined(with: .opacity))
            }
            // A staged photo/video slides up into the composer and waits there. Whatever is
            // typed becomes its caption, sealed inside the manifest, and both go in ONE item.
            if let p = pending {
                HStack(spacing: 12) {
                    ZStack(alignment: .topTrailing) {
                        Group {
                            if let img = MediaThumbs.thumb(path: p.url.path, isVideo: p.mime.hasPrefix("video")) {
                                Image(uiImage: img).resizable().aspectRatio(contentMode: .fill)
                            } else {
                                Color.dvHair
                            }
                        }
                        .frame(width: 64, height: 64).clipped()
                        .clipShape(RoundedRectangle(cornerRadius: 10))
                        Button(action: {
                            if let pre = pendingPre { Task { await pre.cancel() } }
                            pendingPre = nil
                            withAnimation(.easeInOut(duration: 0.2)) { pending = nil }
                        }) {
                            Image(systemName: "xmark").font(.system(size: 10, weight: .bold))
                                .foregroundColor(.white).frame(width: 22, height: 22)
                                .background(Color.dvInk.opacity(0.75)).clipShape(Circle())
                        }
                        .offset(x: 7, y: -7)
                    }
                    VStack(alignment: .leading, spacing: 2) {
                        Text("Ready to seal").font(.system(size: 13, weight: .semibold)).foregroundColor(.dvInk)
                        if let pre = pendingPre {
                            PreSendNote(status: pre.status) // "Sending ahead · 4.2 MB · add a caption…"
                        } else {
                            Text("Add a caption, then send").font(.system(size: 11)).foregroundColor(.dvSub)
                        }
                    }
                    Spacer()
                }
                .padding(.horizontal, 14).padding(.top, 10)
                .transition(.move(edge: .bottom).combined(with: .opacity))
            }
            if let label = timed.label(nowSecs), !timerOpen {
                HStack(spacing: 6) {
                    Text((timed.selfDestruct ? "💥 " : "🔒 ") + label)
                        .font(.system(size: 12, weight: .semibold)).foregroundColor(.dvBlue)
                        .padding(.horizontal, 10).padding(.vertical, 5)
                        .background(Color(hex: 0xEAF3FF)).clipShape(RoundedRectangle(cornerRadius: 12))
                    Button(action: { timed = timed.cleared() }) {
                        Image(systemName: "xmark").font(.system(size: 12)).foregroundColor(.dvSub)
                    }
                    Spacer()
                }.padding(.horizontal, 14).padding(.top, 8)
            }
            HStack(spacing: 8) {
                Button(action: {
                    withAnimation(.spring(response: 0.34, dampingFraction: 0.86)) {
                        timerOpen.toggle()
                        if timerOpen { showAttach = false; showFiles = false }
                    }
                }) {
                    Image(systemName: "clock").font(.system(size: 21))
                        .foregroundColor(timed.armed || timerOpen ? .dvBlue : .dvSub)
                        // a dot while the next message is set to open later or self-destruct
                        .overlay(alignment: .topTrailing) {
                            if timed.armed {
                                Circle().fill(Color(hex: 0xE5483B)).frame(width: 9, height: 9)
                                    .overlay(Circle().stroke(Color.white, lineWidth: 1.5))
                                    .offset(x: 3, y: -2)
                            }
                        }
                }
                .accessibilityLabel("Timed message")
                // + opens everything that can be attached (Attach.swift) in the keyboard's place, as
                // WhatsApp and Android do, so the message box stays; while it is open the + is a
                // keyboard: back to typing.
                Button(action: {
                    withAnimation(.spring(response: 0.32, dampingFraction: 0.88)) {
                        if showAttach {
                            showAttach = false
                            typing = true
                        } else {
                            typing = false
                            timerOpen = false
                            showFiles = false
                            showAttach = true
                        }
                    }
                }) {
                    Image(systemName: showAttach ? "keyboard" : "plus")
                        .font(.system(size: showAttach ? 20 : 23)).foregroundColor(showAttach ? .dvBlue : .dvSub)
                }
                .accessibilityLabel(showAttach ? "Keyboard" : "Attach")
                // In-app camera: tap for a photo; record a video and it uploads while you film.
                Button(action: { discardRecording = false; showRecorder = true }) {
                    Image(systemName: "camera.fill").font(.system(size: 20)).foregroundColor(.dvSub)
                }
                .fullScreenCover(isPresented: $showRecorder) {
                    CameraRecorderView(
                        onPhoto: { url in
                            showRecorder = false
                            stageMedia(url, "image/jpeg")
                        },
                        onVideoStarted: { url in
                            if let old = recordingPre { Task { await old.cancel() } }
                            recordingPre = nil
                            guard real, !isGroup else { return } // a group's video goes to each member at Send
                            let pre = PreSend(peerDevicePub: chat.devicePub, myIdentitySeed: myIdentitySeed)
                            recordingPre = pre
                            pre.status.set("Sending ahead while you record…")
                            Task {
                                await pre.start()
                                await pre.attach(url, mime: VideoShrinker.mimeOf(url))
                            }
                        },
                        onVideoStopped: { url, ok in
                            let pre = recordingPre
                            recordingPre = nil
                            showRecorder = false
                            if !ok || discardRecording {
                                if let pre { Task { await pre.cancel() } }
                                try? FileManager.default.removeItem(at: url)
                                if !ok { mediaError = "The recording didn't save" }
                                return
                            }
                            if let old = pendingPre { Task { await old.cancel() } }
                            pending = (url, VideoShrinker.mimeOf(url))
                            pendingPre = pre
                            if let pre {
                                pre.status.set("Ready")
                                Task { await pre.sourceReady() }
                            }
                        },
                        onClose: { discardRecording = true; showRecorder = false }
                    )
                    .ignoresSafeArea()
                }
                HStack(spacing: 8) {
                    Image(systemName: "face.smiling").foregroundColor(.dvSub).font(.system(size: 20))
                    TextField(composerHint, text: $draft, axis: .vertical)
                        .lineLimit(1...4).font(.system(size: 15)).foregroundColor(.dvInk)
                        .focused($typing)
                }
                .padding(.horizontal, 12).padding(.vertical, 10)
                .background(Color(hex: 0xF1F4F7)).clipShape(RoundedRectangle(cornerRadius: 22))

                let active = !draft.trimmingCharacters(in: .whitespaces).isEmpty || pending != nil
                Button(action: send) {
                    Image(systemName: active ? "paperplane.fill" : "mic.fill").foregroundColor(.white).font(.system(size: 19))
                        .frame(width: 46, height: 46).background(Color.dvBlue).clipShape(Circle())
                }.disabled(!active)
            }
            .padding(.horizontal, 10).padding(.vertical, 8)
            if showAttach {
                AttachPanel(pickedItem: $pickedItem, fullSize: $fullSize,
                            onCamera: { showAttach = false; discardRecording = false; showRecorder = true },
                            onDocument: { showAttach = false; showDocSheet = true },
                            onPickRecent: { url, mime in showAttach = false; stageMedia(url, mime) },
                            onClose: { withAnimation(.spring(response: 0.32, dampingFraction: 0.88)) { showAttach = false } })
                    .transition(.move(edge: .bottom))
            }
            // The chat's folder (ChatFiles.swift), in the same place.
            if showFiles {
                ChatFilesView(chatName: group?.name ?? chat.name,
                              files: chatFiles(Store.thread(chat.identityPub), otherName: chat.name,
                                               fromMeetings: isGroup ? RoomFiles.list(chat.identityPub) : []),
                              onBack: { withAnimation(.spring(response: 0.32, dampingFraction: 0.88)) { showFiles = false } })
                    .transition(.move(edge: .bottom))
            }
        }
        // Tapping the message box while the + panel or the folder is open brings the keyboard instead.
        .onChange(of: typing) { _, focused in
            if focused && (showAttach || showFiles) { withAnimation(.spring(response: 0.32, dampingFraction: 0.88)) { showAttach = false; showFiles = false } }
        }
        .background(
            UnevenRoundedRectangle(topLeadingRadius: timerOpen ? 22 : 0, topTrailingRadius: timerOpen ? 22 : 0)
                .fill(Color.white)
                .shadow(color: .black.opacity(timerOpen ? 0.12 : 0), radius: 14, y: -4)
                .ignoresSafeArea(edges: .bottom)
        )
        .animation(.easeInOut(duration: 0.22), value: pending?.url)
        .animation(.spring(response: 0.34, dampingFraction: 0.86), value: timerOpen)
    }

    /// A burnt message: off the screen and out of the transcript for good, its file deleted.
    private func burnt(_ m: Msg) {
        messages.removeAll { $0.id == m.id }
        if real {
            // by seal id: a burnt TEXT used to stay stored and burn again on every reopen
            if !m.sealId.isEmpty { Store.removeThreadMsg(chat.identityPub, m.sealId) }
            else { Store.removeThreadMedia(chat.identityPub, m.mediaPath) }
        }
        if !m.mediaPath.isEmpty { try? FileManager.default.removeItem(atPath: m.mediaPath) }
    }

    /// A self-destructing message is on screen for the first time: start its countdown (view once:
    /// mark it seen). In a group my own copy counts from here too: there are no receipts there.
    private func startBurn(_ id: UUID) {
        guard let i = messages.firstIndex(where: { $0.id == id }) else { return }
        let m = messages[i]
        guard m.burnAfter != 0, m.destroyAt == 0, !m.viewed, m.state == .opened, m.incoming || isGroup else { return }
        if m.burnAfter == BURN_VIEW_ONCE { messages[i].viewed = true }
        else { messages[i].destroyAt = burnDeadline(m.burnAfter, Int64(Date().timeIntervalSince1970)) }
        if real && !m.sealId.isEmpty {
            Store.startThreadBurn(chat.identityPub, m.sealId, destroyAt: messages[i].destroyAt, viewed: messages[i].viewed)
        }
    }

    /// I have this person's message on screen: tell them (their R turns blue; a self-destruct on
    /// their side starts). 1:1 only, and once per seal.
    private func acknowledge(_ sealId: String, from sender: String, group: ChatGroup?) {
        guard real, group == nil, sender == chat.identityPub, !chat.devicePub.isEmpty, !myIdentityPub.isEmpty,
              !Store.hasReceipted(sealId) else { return }
        Store.markReceipted([sealId])
        let peer = chat.devicePub, me = myIdentityPub
        Task.detached { await sendReadReceipts(peer, [sealId], me) }
    }

    // Poll my inbox: fetch delivered ciphertext, collect released shares, open, show. One at a time.
    @MainActor private func poll() async {
        guard real, !myTag.isEmpty, !polling else { return }
        polling = true
        defer { polling = false }
        let inbox = await fetchInboxAll(myTag, myDevicePub)
        // (The chain slot used to be read once per pass and handed to the open calls. It is no
        // longer passed — a slot behind the seal's finality floor made the open fail outright,
        // see the note below — so the read is dropped rather than left as dead work.)
        for item in inbox {
            // A read receipt from the other person: mark MY message read, on screen and on disk.
            // A self-destruct counted from opening starts its countdown now.
            if let rc = item["receipt"] as? [String: Any] {
                if let rid = item["seal_id"] as? String, !seen.contains(rid) {
                    seen.insert(rid)
                    let readSeal = rc["read_seal"] as? String ?? ""
                    if !readSeal.isEmpty {
                        Store.markThreadRead(rc["by"] as? String ?? "", readSeal)
                        if let i = messages.firstIndex(where: { $0.sealId == readSeal && !$0.incoming }) {
                            messages[i].read = true
                            if messages[i].burnAfter != 0 && messages[i].destroyAt == 0 {
                                messages[i].destroyAt = burnDeadline(messages[i].burnAfter, Int64(Date().timeIntervalSince1970))
                            }
                        }
                    }
                }
                continue
            }
            // A friend went live (or changed its key, or ended it): Live.swift
            if item["live"] != nil {
                LiveInvites.shared.consider(item)
                continue
            }
            // A meeting invite, or its end: Meet.swift
            if item["meet"] != nil {
                MeetInvites.shared.consider(item)
                continue
            }
            // "A video is on its way": start pulling its locked pieces down now.
            if item["prefetch"] != nil {
                Prefetch.consider(item, myDevicePub: myDevicePub,
                                  contactIds: Set(loadContacts().map { $0.identityPub }), alreadyOpened: seen)
                continue
            }
            guard let sealId = item["seal_id"] as? String, !sealId.isEmpty, !seen.contains(sealId),
                  let bundle = item["bundle"],
                  let bd = try? JSONSerialization.data(withJSONObject: bundle),
                  let bundleStr = String(data: bd, encoding: .utf8) else { continue }
            let sender = (item["bundle"] as? [String: Any])?["sender_id_pub"] as? String ?? ""
            if let r = anchorRetry[sealId], Date() < r.at { continue }
            let carried = item["anchor_proof"].flatMap { try? JSONSerialization.data(withJSONObject: $0) }
                .flatMap { String(data: $0, encoding: .utf8) }
            let anchorSlot = await verifiedAnchorSlot(sealId, bundleStr, carried: carried)
            if anchorSlot < 0 { seen.insert(sealId); continue }
            if anchorSlot == 0 {
                // proof/transaction still pending. A message that just arrived is retried on the
                // next pass; one that was already here at startup backs off (3 s … 30 s).
                if !InboxSync.shared.arrivedWithin(sealId, 60) {
                    let n = (anchorRetry[sealId]?.attempts ?? 0) + 1
                    let pause = min(30.0, 3.0 * pow(2.0, Double(min(4, max(0, n - 3)))))
                    anchorRetry[sealId] = (n, Date().addingTimeInterval(pause))
                }
                continue
            }
            anchorRetry[sealId] = nil
            let shares = await collectShares(sealId, bundle: item["bundle"] as? [String: Any])

            // Media arrives as a manifest, not as bytes: open the manifest, pull the chunks
            // the relay is holding, then decrypt and reassemble locally.
            let leaf = ((item["bundle"] as? [String: Any])?["signed_leaf"] as? [String: Any])?["leaf"] as? [String: Any]
            if (leaf?["content_type"] as? String) == "Media" {
                // Time-locked? Show a locked placeholder with a countdown rather than nothing at
                // all, and keep polling — it opens by itself at revealAt.
                // no currentSlot — same reason as the text path below: a lagging chain slot makes
                // this refuse a photo the chat-list poll would open fine.
                let gateStr = SealCore.openMediaInfo(myDeviceSeed, bundleStr, shares, "")
                if let gate = (try? JSONSerialization.jsonObject(with: Data(gateStr.utf8))) as? [String: Any],
                   (gate["ok"] as? Bool) != true {
                    let reason = gate["reason"] as? String ?? ""
                    if reason == "destroyed" { seen.insert(sealId); continue } // gone before ever opened
                    if reason == "locked" {
                        let revealAt = (gate["reveal_at"] as? NSNumber)?.int64Value ?? 0
                        if sender == chat.identityPub, !messages.contains(where: { $0.lockedSealId == sealId }) {
                            messages.append(Msg(text: "Photo", incoming: true, time: nowTime(), kind: .image,
                                                state: .locked, revealAt: revealAt, lockedSealId: sealId))
                        }
                        continue // NOT marked seen: the next poll opens it once the window does
                    }
                }
                if let got = await receiveMedia(myDeviceSeed, sealId, bundleStr, shares, 0) {
                    seen.insert(sealId)
                    typingState.stop(sender)
                    // A group's photo carries the group in front of its caption (Groups.swift).
                    guard let rt = routeIncoming(me: myIdentityPub, sender: sender,
                                                 cardName: cardName(item["bundle"] as? [String: Any]), text: got.2) else {
                        try? FileManager.default.removeItem(atPath: got.0)
                        continue
                    }
                    // A document shows its sender's file name (packed in front of its caption).
                    let asFile = got.3 == "file" || isFileMime(got.1)
                    let label = asFile ? splitFileCaption(rt.text).0
                        : (rt.text.isEmpty ? (got.1.hasPrefix("video") ? "Video" : "Photo") : rt.text)
                    // carry the destroy deadline across: the recipient's copy must burn too,
                    // otherwise "self-destruct" only ever removed the sender's side.
                    let dz = ((item["bundle"] as? [String: Any])?["destroy_at"] as? NSNumber)?.int64Value ?? 0
                    // Was this photo sitting behind a countdown a moment ago? Has to be read
                    // BEFORE the placeholder is dropped, and it is what earns the reveal halo.
                    let cameOutOfLock = messages.contains { $0.lockedSealId == sealId }
                    messages.removeAll { $0.lockedSealId == sealId } // replace the locked placeholder
                    // persist once …
                    if Store.addInbox(myTag, sealId, keptText(label, rt.burnAfter, dz), rt.key) {
                        Store.addThreadMsg(rt.key, sealId, label, true, media: got.0, mime: got.1, destroyAt: dz,
                                           from: rt.from, fromName: rt.fromName, burnAfter: rt.burnAfter, asFile: asFile,
                                           section: rt.section, postKey: rt.postKey)
                    }
                    acknowledge(sealId, from: sender, group: rt.group)
                    // … and append independently of that dedup, or a photo the chat-list poll
                    // persisted first never shows up live.
                    if rt.key == chat.identityPub, !messages.contains(where: { $0.sealId == sealId }) {
                        if let g = rt.group { group = g }
                        let fresh = Msg(text: label, incoming: true, time: nowTime(),
                                        kind: asFile ? .file : .image, state: .opened, destroyAt: dz,
                                        mediaPath: got.0, mediaMime: got.1, sealId: sealId,
                                        justRevealed: cameOutOfLock,
                                        from: rt.group != nil ? rt.fromName : "", burnAfter: rt.burnAfter,
                                        fromId: rt.group != nil ? rt.from : "",
                                        section: rt.section, postKey: rt.postKey)
                        // as stored: a delete that was waiting for it (Edits.swift) leaves a gap
                        messages.append(fresh.asStored(Store.threadMsg(rt.key, sealId)) ?? fresh)
                        Store.markThreadSeen(chat.identityPub)
                    }
                } else {
                    // Media that did not open. A timelocked item returned "locked" above and
                    // already continued, so reaching here means the open genuinely failed.
                    // Count only permanent reasons — a photo still gathering chunks must retry.
                    let why = ((try? JSONSerialization.jsonObject(with: Data(gateStr.utf8))) as? [String: Any])?["reason"] as? String ?? "no result"
                    if isPermanentOpenFailure(why) {
                        let n = (openFailures[sealId] ?? 0) + 1
                        openFailures[sealId] = n
                        if n >= MAX_OPEN_ATTEMPTS { seen.insert(sealId) }
                    }
                }
                continue // still gathering chunks → retry on the next poll
            }

            // NOTE: no currentSlot, deliberately — matching the chat-list poll (~line 736).
            // Passing a slot makes the core enforce the seal's finality floor against THAT slot.
            // Chain finality routinely runs a minute or more behind wall clock, so the slot we
            // just read is older than the floor and the open is refused — while the chat-list
            // poll, which passes none, opens the same message fine. That poll is paused while a
            // chat is open, so the message only appeared after leaving the chat and returning.
            // The gateways withholding shares are the primary release gate (the FFI calls this
            // check "defense-in-depth"), so the two paths agreeing matters more than one being
            // selectively stricter. Found and fixed on Android first — see SKYREACH_DOC §9b.
            let openStr = SealCore.openReceived(myDeviceSeed, bundleStr, shares)
            if let r = (try? JSONSerialization.jsonObject(with: Data(openStr.utf8))) as? [String: Any],
               (r["ok"] as? Bool) == true, let opened = r["plaintext"] as? String {
                seen.insert(sealId)
                typingState.stop(sender) // their message is here: no longer "typing…"
                // A group message goes to the group's transcript, without its envelope.
                guard let rt = routeIncoming(me: myIdentityPub, sender: sender,
                                             cardName: cardName(item["bundle"] as? [String: Any]), text: opened) else { continue }
                // a pin or unpin (Pins.swift): onto the chat's pins, not a message
                if let op = PinMark.parse(rt.text) {
                    let card = cardName(item["bundle"] as? [String: Any])
                    let who = rt.fromName.isEmpty ? knownName(sender, card.isEmpty ? "Someone" : card) : rt.fromName
                    let line = Store.addInbox(myTag, sealId, "", rt.key)
                        ? applyPinOp(rt.key, op, by: sender, me: myIdentityPub, who: who, lineId: "pin-\(sealId)") : nil
                    if rt.key == chat.identityPub {
                        if let line { messages.append(Msg(text: line, incoming: false, time: nowTime(), state: .opened, sys: true)) }
                        refreshPinned()
                    }
                    continue
                }
                // a reaction (Respond.swift): onto the chat's reactions, not a message
                if let op = ReactMark.parse(rt.text) {
                    if Store.addInbox(myTag, sealId, "", rt.key) { applyReactOp(rt.key, op, by: sender, me: myIdentityPub) }
                    if rt.key == chat.identityPub { reactions = Store.reactions(chat.identityPub) }
                    continue
                }
                // an edit or a delete for everyone (Edits.swift): onto the message it names, not a message
                if let op = ChangeMark.parse(rt.text) {
                    if Store.addInbox(myTag, sealId, "", rt.key) { applyChangeOp(rt.key, op, by: sender, me: myIdentityPub) }
                    if rt.key == chat.identityPub { syncChanges() }
                    continue
                }
                let plain = rt.text
                // Carry the destroy deadline across, exactly as the media path above does.
                // Without it the recipient's copy of a self-destructing TEXT lands with
                // destroyAt = 0 and never burns — the countdown only ever ran on the sender.
                let dz = ((item["bundle"] as? [String: Any])?["destroy_at"] as? NSNumber)?.int64Value ?? 0
                // Persist once (addInbox is a one-shot dedup) …
                if Store.addInbox(myTag, sealId, keptText(plain, rt.burnAfter, dz), rt.key) {
                    Store.addThreadMsg(rt.key, sealId, plain, true, destroyAt: dz, from: rt.from, fromName: rt.fromName,
                                       sys: rt.sys, burnAfter: rt.burnAfter,
                                       section: rt.section, postKey: rt.postKey, opensAt: rt.opensAt, forSection: rt.forSection)
                }
                acknowledge(sealId, from: sender, group: rt.group)
                // … but decide the on-screen append SEPARATELY. The chat-list poll and this one
                // both run, and if the list persists the message first it eats the dedup — so
                // gating the UI on addInbox() meant the bubble never appeared until the user
                // left the chat and came back.
                // a timelocked text put a sealed placeholder on screen — swap it for the real
                // message now the window has opened, rather than leaving both.
                messages.removeAll { $0.lockedSealId == sealId }
                if rt.key == chat.identityPub, !messages.contains(where: { $0.sealId == sealId }) {
                    if let g = rt.group { group = g }
                    // a reply carries its head in front of its text (Respond.swift): shown as a quote
                    let (head, body): (ReplyHead?, String) = rt.sys ? (nil, plain) : ReplyMark.split(plain)
                    let fresh = Msg(text: body, incoming: true, time: nowTime(), state: .opened,
                                    destroyAt: dz, sealId: sealId,
                                    from: rt.group != nil && !rt.sys ? rt.fromName : "", sys: rt.sys,
                                    burnAfter: rt.burnAfter, quote: head,
                                    fromId: rt.group != nil ? rt.from : "",
                                    section: rt.section, postKey: rt.postKey, opensAt: rt.opensAt, forSection: rt.forSection)
                    // as stored: an edit or a delete that was waiting for it (Edits.swift) shows at once
                    messages.append(fresh.asStored(Store.threadMsg(rt.key, sealId)) ?? fresh)
                    Store.markThreadSeen(chat.identityPub)
                }
            } else if let r = (try? JSONSerialization.jsonObject(with: Data(openStr.utf8))) as? [String: Any],
                      (r["reason"] as? String) == "destroyed" {
                seen.insert(sealId) // self-destructed before it was opened → stop retrying, never shows
            } else if let r = (try? JSONSerialization.jsonObject(with: Data(openStr.utf8))) as? [String: Any],
                      (r["reason"] as? String) == "locked" {
                // Timelocked text: show the same sealed card a locked photo gets, so the
                // recipient sees SOMETHING is waiting and when it opens. Previously a
                // timed-reveal text rendered nothing at all until the window passed, so it
                // looked like the message had never arrived.
                // NOT marked seen — the next poll opens it once the window does.
                let rv = (r["reveal_at"] as? NSNumber)?.int64Value ?? 0
                if sender == chat.identityPub, !messages.contains(where: { $0.lockedSealId == sealId }) {
                    messages.append(Msg(text: "Message", incoming: true, time: nowTime(),
                                        state: .locked, revealAt: rv, lockedSealId: sealId))
                }
            } else {
                // Not opened. Count only failures that can NEVER clear; a seal waiting on the
                // timelock, on shares or on finality must keep retrying untouched.
                let why = ((try? JSONSerialization.jsonObject(with: Data(openStr.utf8))) as? [String: Any])?["reason"] as? String ?? "no result"
                if isPermanentOpenFailure(why) {
                    let n = (openFailures[sealId] ?? 0) + 1
                    openFailures[sealId] = n
                    if n >= MAX_OPEN_ATTEMPTS { seen.insert(sealId) }
                }
            }
        }
    }

    /// Stage a picked photo/video in the composer. It starts going out right away, while the
    /// caption is typed: the other phone has the locked pieces before Send.
    private func stageMedia(_ url: URL, _ mime: String) {
        if let old = pendingPre { Task { await old.cancel() } }
        pendingPre = nil
        pending = (url, mime)
        // A group's item is sent to each member at Send (groupShip), not ahead.
        guard real, !isGroup else { return }
        let pre = PreSend(peerDevicePub: chat.devicePub, myIdentitySeed: myIdentitySeed)
        pendingPre = pre
        let isVideo = mime.hasPrefix("video")
        let full = fullSize
        Task {
            await pre.start()
            // the composer still shows `url`, so a staged photo keeps its source file
            if isVideo { VideoShrinker.feed(url, pre, original: full) } else { await feedPhoto(url, mime, pre, keepSource: true, full: full) }
        }
    }

    /// Resize a photo and hand it to `pre`. What is attached is what gets sealed, previewed and
    /// kept, so both ends hold the same picture.
    private func feedPhoto(_ src: URL, _ mime: String, _ pre: PreSend, keepSource: Bool, full: Bool = false) async {
        // "Send photos at full size": no resize; only made into a JPEG if it isn't one.
        if full {
            await pre.attach(jpegFile(src), mime: "image/jpeg")
            await pre.sourceReady()
            return
        }
        if let shrunk = compressForSend(src, isVideo: false) {
            if !keepSource { try? FileManager.default.removeItem(at: src) }
            await pre.attach(shrunk, mime: "image/jpeg") // a re-encoded photo ships as JPEG
        } else {
            await pre.attach(src, mime: mime)
        }
        await pre.sourceReady()
    }

    /// The draft changed: tell the other phone we are typing, and after a pause seal the draft
    /// so its chain record is made before Send (FastText.swift).
    private func draftChanged(_ value: String) {
        presealTask?.cancel()
        let text = value.trimmingCharacters(in: .whitespacesAndNewlines)
        // No typing notes or sealing ahead in a group: each member gets their own copy at Send. Nor
        // while editing (Edits.swift): Send then changes a message, it sends none.
        guard real, !isGroup, !text.isEmpty, editing == nil else { return }
        let seed = myIdentitySeed, card = myCard, peer = chat.devicePub
        if Date().timeIntervalSince(typingNoteAt) > TYPING_NOTE_EVERY {
            typingNoteAt = Date()
            Task.detached { await sendTypingNote(seed, peer) }
        }
        // A caption travels inside the photo/video; a timelocked message needs the chain slot
        // at Send. Neither is sealed ahead.
        guard pending == nil, timed.revealAt(0) == 0 else { return }
        // Sealed as it will go: with its burn time and any reply in front (Send seals again if either changed).
        let fast = fastMode, sealText = BurnMark.wrap(timed.burn, ReplyMark.wrap(replyTo, text))
        let pre = preseal
        presealTask = Task { @MainActor in
            try? await Task.sleep(nanoseconds: PRESEAL_PAUSE_NANOS) // restarted by every keystroke
            if Task.isCancelled { return }
            let wait = pre.waitBeforeNext()
            if wait > 0 { try? await Task.sleep(nanoseconds: UInt64(wait * 1_000_000_000)) }
            if Task.isCancelled { return }
            pre.prepare(sealText, fast: fast, destroyAt: 0) { await presealText(seed, card, peer, sealText, fast, 0) }
        }
    }

    /// Seal and ship a photo/video through a `PreSend`. A staged video arrives with its
    /// `PreSend` already uploading; anything else gets one here. Photos are resized first (see
    /// compressForSend), videos shrunk to 720p (see VideoShrinker). ONLY encrypted pieces are
    /// uploaded; our own copy stays local so the sent bubble can render it.
    private func sendMedia(_ src: URL, _ mime: String, _ caption: String, staged: PreSend? = nil) {
        guard real else {
            if let s = staged { Task { await s.cancel() } }
            return
        }
        let isVideo = mime.hasPrefix("video")
        let label = caption.isEmpty ? (isVideo ? "Video" : "Photo") : caption
        if isGroup {
            if let s = staged { Task { await s.cancel() } }
            groupShip(src, mime, caption, label: label, kind: isVideo ? "video" : "image")
            return
        }
        let fast = fastMode
        let rv = timed.revealAt(Int64(Date().timeIntervalSince1970)), burn = timed.burn
        messages.append(Msg(text: label, incoming: false, time: nowTime(), kind: .image,
                            state: .sealing, read: false, mode: fast ? "FAST" : "STRICT",
                            revealAt: rv, burnAfter: burn))
        let mid = messages[messages.count - 1].id // its own id: a message above may go meanwhile (Edits.swift)
        timed = timed.cleared(); timerOpen = false
        // Self-destruct after opening travels sealed in front of the caption (TimedMessage.swift).
        let sealCaption = BurnMark.wrap(burn, caption)
        let peer = chat.devicePub, seed = myIdentitySeed
        let full = fullSize
        let first: PreSend
        if let s = staged {
            first = s
        } else {
            first = PreSend(peerDevicePub: peer, myIdentitySeed: seed)
            Task {
                await first.start()
                if isVideo {
                    VideoShrinker.feed(src, first, original: full)
                } else {
                    await feedPhoto(src, mime, first, keepSource: false, full: full)
                }
            }
        }
        Task {
            var item = first
            var result: (path: String, sealId: String, mime: String)?
            for _ in 0..<2 {
                result = await shipStreamed(item, kind: isVideo ? "video" : "image", caption: sealCaption, fast: fast, rv: rv, dz: 0)
                if result != nil { break }
                // Shrinking failed: send the untouched original instead (it is still on disk).
                guard isVideo, await item.failure == "shrink", FileManager.default.fileExists(atPath: src.path) else { break }
                let fresh = PreSend(peerDevicePub: peer, myIdentitySeed: seed)
                await fresh.start()
                await VideoShrinker.sendAsIs(src, fresh)
                item = fresh
            }
            let why = await item.failure
            await MainActor.run {
                guard let idx = messages.firstIndex(where: { $0.id == mid }) else { return }
                guard let r = result else {
                    messages.remove(at: idx)
                    mediaError = why == "too_big" ? "\(label) is over the 512 MB limit for one item"
                        : "Couldn't send \(label) — check the server"
                    return
                }
                messages[idx].state = .opened
                messages[idx].sealedFor = chat.name
                messages[idx].mediaPath = r.path
                messages[idx].mediaMime = r.mime
                messages[idx].sealId = r.sealId
                Store.addThreadMsg(chat.identityPub, r.sealId, label, false, media: r.path, mime: r.mime, burnAfter: burn)
            }
        }
    }

    /// "You, Maya, Tef" under a group's name.
    /// Under a group's name: how many are in it, a dot, then who (or that I left).
    @ViewBuilder private var groupSubline: some View {
        if let g = group, !g.gone {
            HStack(spacing: 6) {
                Text(g.members.count == 1 ? "1 member" : "\(g.members.count) members")
                    .font(.system(size: 13, weight: .semibold)).foregroundColor(.dvBlue).lineLimit(1).fixedSize()
                Circle().fill(Color(hex: 0xB8C0CA)).frame(width: 3, height: 3)
                Text(groupLine).font(.system(size: 13)).foregroundColor(.dvSub).lineLimit(1)
            }
        } else {
            Text(groupLine).font(.system(size: 13)).foregroundColor(.dvSub).lineLimit(1)
        }
    }

    /// A round grey button in the top bar (owner's design 2026-12-06).
    private func headerCircle(_ icon: String, _ label: String, _ action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: icon).font(.system(size: 17, weight: .regular)).foregroundColor(Color(hex: 0x334155))
                .frame(width: 40, height: 40).background(Circle().fill(Color(hex: 0xF1F3F5)))
        }
        .buttonStyle(.plain)
        .accessibilityLabel(label)
    }

    private var groupLine: String {
        guard let g = group, !g.gone else { return group == nil ? "" : "You're no longer in this group" }
        return (["You"] + g.members.filter { $0.identityPub != myIdentityPub }.map { knownName($0.identityPub, $0.name) })
            .joined(separator: ", ")
    }

    /// A photo or video to everyone in the group. The first member's send is fed by the photo
    /// resizer or the video shrinker; every other member's send then takes the finished file.
    /// A photo, video ("image" / "video") or document ("file") to everyone in the group.
    private func groupShip(_ src: URL, _ mime: String, _ caption: String, label: String, kind: String) {
        let isVideo = kind == "video", asFile = kind == "file"
        guard let g = group, !g.gone else { mediaError = "You're no longer in this group"; return }
        let to = groupRecipients(g, myIdentityPub)
        guard let first = to.first else { mediaError = "No one else is in this group yet"; return }
        let fast = fastMode
        let rv = timed.revealAt(Int64(Date().timeIntervalSince1970)), burn = timed.burn
        if needsOpenTime(rv) { return } // Upcoming: when it opens comes first (Circles.swift)
        // a post to a circle (Circles.swift), and its key for an Upcoming notice
        let sec = postSection, key = sec.isEmpty ? "" : newPostKey()
        messages.append(Msg(text: label, incoming: false, time: nowTime(), kind: asFile ? .file : .image,
                            state: .sealing, mode: fast ? "FAST" : "STRICT", revealAt: rv, burnAfter: burn,
                            section: sec, postKey: key))
        let mid = messages[messages.count - 1].id // its own id: a message above may go meanwhile (Edits.swift)
        timed = timed.cleared(); timerOpen = false
        let full = fullSize
        let sealCaption = BurnMark.wrap(burn, caption) // inside the group envelope, in front of the caption
        let seed = myIdentitySeed, card = myCard, me = myIdentityPub
        let keys = Dictionary(to.map { ($0.identityPub, keyFor($0)) }, uniquingKeysWith: { a, _ in a })
        let firstKey = keys[first.identityPub] ?? first.devicePub
        Task {
            var pre = PreSend(peerDevicePub: firstKey, myIdentitySeed: seed)
            await pre.start()
            if isVideo {
                VideoShrinker.feed(src, pre, original: full)
            } else if asFile {
                await pre.attach(src, mime: mime) // a document goes as it is
                await pre.sourceReady()
            } else {
                await feedPhoto(src, mime, pre, keepSource: true, full: full)
            }
            var sent: (URL?, [String], String) = (nil, [], "")
            for _ in 0..<2 {
                let slot: Int64 = rv > 0 ? await finalizedSlot() : 0 // only needed for a reveal floor
                sent = await groupSendMedia(g, me: me, seed: seed, card: card, first: first, primary: pre,
                                            kind: kind, caption: sealCaption,
                                            makePreview: { asFile ? nil : buildPreview($0, isVideo: isVideo) },
                                            fast: fast, revealAt: rv, destroyAt: 0, slot: slot,
                                            keyFor: { keys[$0.identityPub] ?? $0.devicePub },
                                            section: sec, key: key)
                // Shrinking failed: send the untouched original instead (it is still on disk).
                guard sent.0 == nil, isVideo, await pre.failure == "shrink", FileManager.default.fileExists(atPath: src.path) else { break }
                pre = PreSend(peerDevicePub: firstKey, myIdentitySeed: seed)
                await pre.start()
                await VideoShrinker.sendAsIs(src, pre)
            }
            let why = await pre.failure
            let (file, ids, m) = sent
            // keep OUR readable copy so the sent bubble can open it
            var mine = ""
            if let file, let sid = ids.first {
                let dest = mediaDir.appendingPathComponent(
                    asFile ? "sent-\(sid)-\(safeFileName(label))" : "sent-\(sid).\(isVideo ? "mp4" : "jpg")")
                try? FileManager.default.removeItem(at: dest)
                if (try? FileManager.default.copyItem(at: file, to: dest)) != nil { mine = dest.path }
            }
            if let file, file != src { try? FileManager.default.removeItem(at: file) }
            try? FileManager.default.removeItem(at: src)
            await MainActor.run {
                guard let idx = messages.firstIndex(where: { $0.id == mid }) else { return }
                guard let sid = ids.first else {
                    messages.remove(at: idx)
                    mediaError = why == "too_big" ? "\(label) is over the 512 MB limit for one item"
                        : "Couldn't send \(label) — check the server"
                    return
                }
                messages[idx].state = .opened
                messages[idx].sealedFor = ids.count == 1 ? "1 person" : "\(ids.count) people"
                messages[idx].mediaPath = mine
                messages[idx].mediaMime = m
                messages[idx].sealId = sid
                Store.addThreadMsg(chat.identityPub, sid, label, false, media: mine, mime: m, burnAfter: burn, asFile: asFile,
                                   section: sec, postKey: key, opensAt: rv)
                if ids.count < to.count { mediaError = "\(label) went to \(ids.count) of \(to.count) people" }
            }
            if !ids.isEmpty { await sendSoonNotice(g, sec, key, rv) }
        }
    }

    /// Seal one `PreSend` (waiting for its file and its pieces), ship it, and keep our copy.
    /// `kind`: "image", "video" or "file" (a document, kept under its `name`).
    private func shipStreamed(_ pre: PreSend, kind: String, caption: String, fast: Bool, rv: Int64, dz: Int64,
                              name: String = "") async
        -> (path: String, sealId: String, mime: String)? {
        guard let src = await pre.awaitSource() else { return nil }
        let slot: Int64 = rv > 0 ? await finalizedSlot() : 0 // only needed for a reveal floor
        let isVideo = kind == "video"
        let preview = kind == "file" ? nil : buildPreview(src, isVideo: isVideo) // a document is no picture
        let sealed = await pre.finish(myCard: myCard, kind: kind, caption: caption,
                                      previewPath: preview?.path ?? "", fast: fast, revealAt: rv, destroyAt: dz, slot: slot)
        if let p = preview { try? FileManager.default.removeItem(at: p) }
        guard let sealed, let sid = sealed["seal_id"] as? String else { return nil }
        let mine = mediaDir.appendingPathComponent(
            kind == "file" ? "sent-\(sid)-\(safeFileName(name))" : "sent-\(sid).\(isVideo ? "mp4" : "jpg")")
        let kept = await pre.keepSource(as: mine)
        let m = await pre.mime
        return (kept ? mine.path : "", sid, m)
    }

    /// Present something once the sheet that asked for it has gone: two can't be up at once.
    private func afterSheet(_ f: @escaping () -> Void) {
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.45, execute: f)
    }

    /// Seal and send a document byte for byte, no resize, no re-encode (Android: sendFile). It goes
    /// out at once; its name travels packed in front of its caption (fileCaption, Attach.swift).
    private func sendFile(_ src: URL, name: String, mime: String) {
        guard real else { mediaError = "Add this person as a contact first"; return }
        let size = ((try? FileManager.default.attributesOfItem(atPath: src.path))?[.size] as? NSNumber)?.int64Value ?? 0
        guard size <= MAX_STREAM_BYTES else {
            mediaError = "\(name) is over the \(MAX_STREAM_BYTES / (1024 * 1024)) MB limit for one item"
            return
        }
        if isGroup {
            groupShip(src, mime, fileCaption(name, ""), label: name, kind: "file")
            return
        }
        let fast = fastMode
        let rv = timed.revealAt(Int64(Date().timeIntervalSince1970)), burn = timed.burn
        messages.append(Msg(text: name, incoming: false, time: nowTime(), kind: .file,
                            state: .sealing, read: false, mode: fast ? "FAST" : "STRICT",
                            revealAt: rv, burnAfter: burn))
        let mid = messages[messages.count - 1].id // its own id: a message above may go meanwhile (Edits.swift)
        timed = timed.cleared(); timerOpen = false
        let sealCaption = BurnMark.wrap(burn, fileCaption(name, ""))
        let pre = PreSend(peerDevicePub: chat.devicePub, myIdentitySeed: myIdentitySeed)
        Task {
            await pre.start()
            await pre.attach(src, mime: mime)
            await pre.sourceReady()
            let result = await shipStreamed(pre, kind: "file", caption: sealCaption, fast: fast, rv: rv, dz: 0, name: name)
            let why = await pre.failure
            try? FileManager.default.removeItem(at: src)
            await MainActor.run {
                guard let idx = messages.firstIndex(where: { $0.id == mid }) else { return }
                guard let r = result else {
                    messages.remove(at: idx)
                    mediaError = why == "too_big" ? "\(name) is over the 512 MB limit for one item"
                        : "Couldn't send \(name) — check the server"
                    return
                }
                messages[idx].state = .opened
                messages[idx].sealedFor = chat.name
                messages[idx].mediaPath = r.path
                messages[idx].mediaMime = r.mime
                messages[idx].sealId = r.sealId
                Store.addThreadMsg(chat.identityPub, r.sealId, name, false, media: r.path, mime: r.mime,
                                   burnAfter: burn, asFile: true)
            }
        }
    }

    /// One sealed copy of `text` for each member, each chain-anchored on its own.
    /// Can `m` be pinned: a message that has gone or come (it has its seal id), not timed or going.
    private func canPin(_ m: Msg) -> Bool {
        real && !leftGroup && !m.sys && !m.deleted && !m.sealId.isEmpty && m.state == .opened && m.burnAfter == 0 && m.destroyAt == 0 && m.revealAt == 0
    }

    /// The pinned messages here, newest pin first (a pin on one not here yet waits); its time up, gone.
    private func refreshPinned() {
        guard real else { return }
        let live = Store.pins(chat.identityPub)
        guard !live.isEmpty else {
            if !pinnedIds.isEmpty { pinnedIds = [] }
            return
        }
        let targets = pinTargets(Store.thread(chat.identityPub), key: chat.identityPub, me: myIdentityPub)
        var ids: [String] = []
        for p in live.sorted(by: { $0.at > $1.at }) {
            if let id = resolvePin(p.ref, targets), !ids.contains(id) { ids.append(id) }
        }
        if ids != pinnedIds { pinnedIds = ids }
    }

    // ── answering a message (Respond.swift) ──

    /// Reactions, Reply: a message here, opened, in a chat I can still write to.
    private func canAnswer(_ m: Msg) -> Bool {
        real && !leftGroup && !m.sys && !m.deleted && !m.sealId.isEmpty && m.state == .opened
    }

    /// Forward: as Reply, not a timed message (it was meant to go), not a voice note, and its file still here.
    private func canForward(_ m: Msg) -> Bool {
        canAnswer(m) && m.burnAfter == 0 && m.destroyAt == 0 && m.revealAt == 0 && m.kind != .voice &&
            (m.kind == .text || (!m.mediaPath.isEmpty && FileManager.default.fileExists(atPath: m.mediaPath)))
    }

    private var myName: String {
        guard let pj = (try? JSONSerialization.jsonObject(with: Data(SealCore.parseCard(myCard).utf8))) as? [String: Any],
              (pj["ok"] as? Bool) == true else { return "" }
        return pj["name"] as? String ?? ""
    }

    /// The name this phone knows someone by: a group member, the person in this chat, a contact.
    private func localName(_ id: String) -> String? {
        if id.isEmpty { return nil }
        if id == myIdentityPub { let n = myName; return n.isEmpty ? nil : n }
        if isGroup, let member = (group ?? GroupStore.get(chat.group))?.member(id) { return knownName(id, member.name) }
        if !isGroup && id == chat.identityPub { return chat.name }
        let n = knownName(id, "")
        return n.isEmpty ? nil : n
    }

    /// A group member's message (not mine), from someone still in the group: Reply privately, Message <name>.
    private func hasMember(_ m: Msg) -> Bool {
        isGroup && m.incoming && !m.fromId.isEmpty && m.fromId != myIdentityPub && group?.member(m.fromId) != nil
    }

    /// That member's own chat with me.
    private func memberChat(_ m: Msg) -> Chat? {
        guard hasMember(m), let member = group?.member(m.fromId) else { return nil }
        let device = keyFor(member)
        guard !device.isEmpty else { return nil }
        let isContact = Store.contacts().contains { ($0["identity_pub"] as? String) == member.identityPub }
        return Chat(name: knownName(member.identityPub, member.name), last: "", time: "",
                    devicePub: device, identityPub: member.identityPub, isContact: isContact)
    }

    /// How a message is named in a reply: as pins name it, a few words of it, and what kind it is.
    private func headFor(_ m: Msg) -> ReplyHead? {
        let key = chat.identityPub
        guard let t = pinTargets(Store.thread(key), key: key, me: myIdentityPub).first(where: { $0.id == m.sealId }) else { return nil }
        let caption = m.text == "Photo" || m.text == "Video" ? "" : m.text
        var snippet = "", kind = ""
        if m.burnAfter != 0 {
            snippet = "💥 Disappearing message"
        } else {
            switch m.kind {
            case .file: snippet = "📄 " + splitFileCaption(m.text).0; kind = "file"
            case .image where m.mediaMime.hasPrefix("video"): snippet = "🎥 " + (caption.isEmpty ? "Video" : caption); kind = "video"
            case .image: snippet = "📷 " + (caption.isEmpty ? "Photo" : caption); kind = "photo"
            case .voice: snippet = "🎤 Voice message"; kind = "voice"
            case .text: snippet = m.text.components(separatedBy: "\n").first ?? ""
            }
        }
        let me = myName
        let name = !m.incoming ? (me.isEmpty ? "Me" : me) : isGroup ? (m.from.isEmpty ? "Someone" : m.from) : chat.name
        return ReplyHead(ref: t.ref(), name: name, snippet: snippet, kind: kind)
    }

    /// React to `m` with `emoji`; the same one again takes mine away. Here at once, then to the others.
    private func react(_ m: Msg, _ emoji: String) {
        guard real, !m.sealId.isEmpty else { return }
        let key = chat.identityPub
        let targets = pinTargets(Store.thread(key), key: key, me: myIdentityPub)
        guard let t = targets.first(where: { $0.id == m.sealId }) else { return }
        let mine = reactionsOn(reactions, targets)[m.sealId]?.first(where: { $0.by == myIdentityPub })?.emoji
        let op = ReactOp(ref: t.ref(), emoji: emoji == mine ? "" : emoji)
        applyReactOp(key, op, by: myIdentityPub, me: myIdentityPub)
        reactions = Store.reactions(key)
        sendNote(ReactMark.note(op.ref, op.emoji))
    }

    /// The reactions here, by the message they are on.
    private func refreshReactions() {
        guard real, !reactions.isEmpty else {
            if !reactionsByMsg.isEmpty { reactionsByMsg = [:] }
            return
        }
        reactionsByMsg = reactionsOn(reactions, pinTargets(Store.thread(chat.identityPub), key: chat.identityPub, me: myIdentityPub))
    }

    /// The cursor into the message box, keyboard up, once the menu (or the chat opening) is done.
    private func focusSoon() {
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) { typing = true }
    }

    /// What tapping `m`'s quote does (nil: it quotes nothing to go to).
    private func quoteTap(_ m: Msg) -> (() -> Void)? {
        guard let ref = m.quote?.ref else { return nil }
        return { goToQuoted(ref) }
    }

    /// A reply's quote tapped: go to the message it answers, if it is here.
    private func goToQuoted(_ ref: PinRef) {
        guard let id = resolvePin(ref, pinTargets(Store.thread(chat.identityPub), key: chat.identityPub, me: myIdentityPub)),
              let target = messages.first(where: { $0.sealId == id }) else { return }
        // not in the circle shown (Circles.swift): it is in Chat
        if !shownMessages.contains(where: { $0.id == target.id }) {
            circle = CIRCLE_CHAT
            showFiles = false
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) { scrollTo = target.id }
        } else {
            scrollTo = target.id
        }
        flash = id
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.6) { if flash == id { flash = "" } }
    }

    /// Reply privately: the member's own chat opens with the reply waiting in the message box.
    private func replyPrivately(_ m: Msg) {
        guard let c = memberChat(m) else { return }
        if var h = headFor(m) {
            h.whereFrom = group?.name ?? chat.name
            ComposeHandoff.put(c.identityPub, .reply(h))
        }
        onOpenChat(c)
    }

    /// Where a message can be forwarded: my other chats, newest first.
    private func forwardTargets() -> [Chat] {
        var out: [(ts: Double, chat: Chat)] = []
        for o in Store.contacts() {
            let id = o["identity_pub"] as? String ?? "", dev = o["device_pub"] as? String ?? ""
            if id.isEmpty || dev.isEmpty || id == chat.identityPub || id == myIdentityPub || out.contains(where: { $0.chat.identityPub == id }) { continue }
            let ts = (Store.threadSummary(id).last?["ts"] as? NSNumber)?.doubleValue ?? 0
            out.append((ts, Chat(name: o["name"] as? String ?? "", last: "", time: "", devicePub: dev, identityPub: id, isContact: true)))
        }
        for g in GroupStore.all() where !g.gone && g.key != chat.identityPub {
            let ts = (Store.threadSummary(g.key).last?["ts"] as? NSNumber)?.doubleValue ?? 0
            out.append((ts, Chat(name: g.name, last: "", time: "", identityPub: g.key, group: g.id)))
        }
        return out.sorted { $0.ts > $1.ts }.map { $0.chat }
    }

    /// Forward `m` to `c`: that chat opens and sends it, as a message sent there would go.
    private func forward(_ m: Msg, to c: Chat) {
        switch m.kind {
        case .text: ComposeHandoff.put(c.identityPub, .forward(text: m.text, path: "", mime: "", asFile: false))
        case .file: ComposeHandoff.put(c.identityPub, .forward(text: splitFileCaption(m.text).0, path: m.mediaPath, mime: m.mediaMime, asFile: true))
        default:
            let caption = m.text == "Photo" || m.text == "Video" ? "" : m.text // a photo's caption goes with it
            ComposeHandoff.put(c.identityPub, .forward(text: caption, path: m.mediaPath, mime: m.mediaMime, asFile: false))
        }
        onOpenChat(c)
    }

    /// Opened for a private reply or to forward something: the reply waits in the message box; a
    /// forwarded message goes at once.
    private func takeHandoff() {
        guard let h = ComposeHandoff.take(chat.identityPub) else { return }
        switch h {
        case .reply(let head):
            replyTo = head
            focusSoon()
        case .forward(let text, let path, let mime, let asFile):
            guard real, !leftGroup else { return }
            if path.isEmpty {
                draft = text
                replyTo = ReplyHead(ref: nil, name: "", snippet: "", forwarded: true)
                send()
                return
            }
            // sending uses up the file it is given: send a copy, never the one kept in the other chat
            let src = URL(fileURLWithPath: path)
            let copy = FileManager.default.temporaryDirectory
                .appendingPathComponent("fwd-\(UUID().uuidString)-\(safeFileName(src.lastPathComponent))")
            guard (try? FileManager.default.copyItem(at: src, to: copy)) != nil else {
                mediaError = "That's no longer on this phone"
                return
            }
            if asFile { sendFile(copy, name: text.isEmpty ? src.lastPathComponent : text, mime: mime) }
            else { sendMedia(copy, mime, text) }
        }
    }

    /// Pin `m` for `secs` seconds, or unpin it (nil) (Pins.swift): here at once, with the line "You pinned a
    /// message", then to the others in the chat as a sealed note, as a message goes.
    private func pinMessage(_ m: Msg, _ secs: Int64?) {
        guard real, !m.sealId.isEmpty else { return }
        let key = chat.identityPub
        guard let target = pinTargets(Store.thread(key), key: key, me: myIdentityPub).first(where: { $0.id == m.sealId }) else { return }
        let ref = target.ref()
        let op = secs.map { PinOp(pin: true, ref: ref, until: Int64(Date().timeIntervalSince1970) + $0) } ?? PinOp(pin: false, ref: ref, until: 0)
        if let line = applyPinOp(key, op, by: myIdentityPub, me: myIdentityPub, who: "You", lineId: "pin-\(UUID().uuidString)") {
            messages.append(Msg(text: line, incoming: false, time: nowTime(), state: .opened, sys: true))
        }
        refreshPinned()
        sendNote(op.pin ? PinMark.pin(ref, until: op.until) : PinMark.unpin(ref))
    }

    /// A pin, unpin, reaction, edit or delete to the others in the chat, as a sealed note (Pins.swift,
    /// Respond.swift, Edits.swift). `failed`: what to say if it can't go; `onDone`: whether it went.
    private func sendNote(_ note: String, failed: String = "Couldn't reach the server: the others don't see this yet",
                          onDone: @escaping (Bool) -> Void = { _ in }) {
        let seed = myIdentitySeed, card = myCard, me = myIdentityPub, devicePub = chat.devicePub
        if isGroup {
            guard let g = group, !g.gone else { onDone(false); return }
            let to = groupRecipients(g, me)
            let keys = Dictionary(to.map { ($0.identityPub, keyFor($0)) }, uniquingKeysWith: { a, _ in a })
            Task { @MainActor in
                let ids = await groupSendText(g, me: me, seed: seed, card: card, event: "msg", body: note,
                                              fast: true, revealAt: 0, destroyAt: 0, slot: 0,
                                              keyFor: { keys[$0.identityPub] ?? $0.devicePub })
                if ids.isEmpty { mediaError = failed }
                onDone(!ids.isEmpty)
            }
        } else {
            Task { @MainActor in
                var ok = false
                let shipStr = SealCore.sealShippable(seed, card, devicePub, note, true, 0, 0, 0)
                if let ship = (try? JSONSerialization.jsonObject(with: Data(shipStr.utf8))) as? [String: Any],
                   (ship["ok"] as? Bool) == true {
                    ok = await shipSeal(ship)
                }
                if !ok { mediaError = failed }
                onDone(ok)
            }
        }
    }

    // ── editing and deleting (Edits.swift) ──

    /// One of mine that went to the others (and is still there): it may be changed or taken back.
    private func sentByMe(_ m: Msg) -> Bool {
        real && !leftGroup && !m.incoming && !m.sys && !m.deleted && m.state == .opened && !m.sealId.isEmpty
    }

    /// One of my texts, sent less than 15 minutes ago: its words can be changed.
    private func canEdit(_ m: Msg) -> Bool {
        guard sentByMe(m), m.kind == .text, m.burnAfter == 0, m.destroyAt == 0, m.revealAt == 0 else { return false }
        if m.quote?.forwarded == true { return false }
        return Date().timeIntervalSince1970 - m.at < EDIT_WINDOW_SECS
    }

    /// One of mine that went less than 60 hours ago: it can go from every phone.
    private func canDeleteForEveryone(_ m: Msg) -> Bool {
        sentByMe(m) && Date().timeIntervalSince1970 - m.at < DELETE_WINDOW_SECS
    }

    /// The words under "Delete message?".
    private func deleteQuestion(_ m: Msg) -> String {
        if canDeleteForEveryone(m) { return "Delete for everyone takes it off their phones too. They'll see \"This message was deleted\"." }
        if sentByMe(m) { return "It's too late to delete this for everyone. It goes from this phone only." }
        return "It goes from this phone only."
    }

    /// Edit: the message box takes its words (Send puts the new ones in its place).
    private func startEdit(_ m: Msg) {
        replyTo = nil
        if pending != nil {
            if let p = pendingPre { Task { await p.cancel() } }
            pendingPre = nil
            pending = nil
        }
        timed = timed.cleared(); timerOpen = false
        presealTask?.cancel()
        preseal.reset()
        editing = m
        draft = m.text
        focusSoon()
    }

    /// The new words for `m`: here at once, marked "Edited", then to the others.
    private func saveEdit(_ m: Msg, _ words: String) {
        editing = nil
        draft = ""
        guard !words.isEmpty, words != m.text else { return }
        guard Date().timeIntervalSince1970 - m.at < EDIT_WINDOW_SECS else {
            mediaError = "A message can be edited for 15 minutes after it's sent"
            return
        }
        let key = chat.identityPub
        guard let target = pinTargets(Store.thread(key), key: key, me: myIdentityPub).first(where: { $0.id == m.sealId }) else { return }
        Store.changeThreadMsg(key, m.sealId) { markEdited(&$0, words, at: Date().timeIntervalSince1970) }
        syncChanges()
        sendNote(ChangeMark.edit(target.ref(), words), failed: "Couldn't reach the server: the others still see the old words")
    }

    /// Delete for everyone: to the others first, then here (so it never looks gone when it isn't).
    private func deleteForEveryone(_ m: Msg) {
        let key = chat.identityPub, me = myIdentityPub
        guard let target = pinTargets(Store.thread(key), key: key, me: me).first(where: { $0.id == m.sealId }) else { return }
        let op = ChangeOp(ref: target.ref(), delete: true)
        sendNote(ChangeMark.delete(op.ref), failed: "Couldn't reach the server: it isn't deleted for everyone yet") { ok in
            guard ok else { return }
            applyChangeOp(key, op, by: me, me: me)
            syncChanges()
        }
    }

    /// Delete for me: off this phone only (its file too, unless something else shows it).
    private func deleteForMe(_ m: Msg) {
        messages.removeAll { $0.id == m.id }
        if editing?.id == m.id { editing = nil; draft = "" }
        if real {
            if !m.sealId.isEmpty { Store.removeThreadMsg(chat.identityPub, m.sealId) }
            else if !m.mediaPath.isEmpty { Store.removeThreadMedia(chat.identityPub, m.mediaPath) }
            Store.forgetInboxText(m.sealId)
            Store.dropFile(m.mediaPath)
            refreshPinned()
            refreshReactions()
        }
        changeTick += 1
    }

    /// Edits and deletes onto the messages on screen, as the store has them now.
    private func syncChanges() {
        guard real else { return }
        let t = Store.thread(chat.identityPub)
        var byId: [String: [String: Any]] = [:]
        for o in t { if let id = o["id"] as? String, !id.isEmpty { byId[id] = o } }
        var changed = false
        for i in messages.indices where !messages[i].sealId.isEmpty {
            guard let upd = messages[i].asStored(byId[messages[i].sealId]) else { continue }
            if upd.deleted && editing?.id == messages[i].id { editing = nil; draft = "" }
            messages[i] = upd
            changed = true
        }
        if markDeletedQuotes(t) { changed = true }
        if changed {
            refreshPinned()
            reactions = Store.reactions(chat.identityPub)
            refreshReactions()
            changeTick += 1
        }
    }

    /// A reply quoting a message deleted here says so, not what it said. True if any changed.
    private func markDeletedQuotes(_ t: [[String: Any]]) -> Bool {
        let gone = deletedTargets(t)
        guard !gone.isEmpty else { return false }
        let live = pinTargets(t, key: chat.identityPub, me: myIdentityPub)
        var changed = false
        for i in messages.indices {
            guard let q = messages[i].quote, q.snippet != DELETED_QUOTE, quotesDeleted(q.ref, live: live, gone: gone) else { continue }
            messages[i].quote = ReplyHead(ref: q.ref, name: q.name, snippet: DELETED_QUOTE, kind: "",
                                          forwarded: q.forwarded, whereFrom: q.whereFrom)
            changed = true
        }
        return changed
    }

    private func sendToGroup(_ text: String, head: ReplyHead? = nil) {
        guard let g = group, !g.gone else { mediaError = "You're no longer in this group"; return }
        let raw = ReplyMark.wrap(head, text) // a reply carries its head in front of its text (Respond.swift)
        let to = groupRecipients(g, myIdentityPub)
        guard !to.isEmpty else { mediaError = "No one else is in this group yet"; return }
        let fast = fastMode
        let rv = timed.revealAt(Int64(Date().timeIntervalSince1970)), burn = timed.burn
        // a post to a circle (Circles.swift), and its key for an Upcoming notice
        let sec = postSection, key = sec.isEmpty ? "" : newPostKey()
        messages.append(Msg(text: text, incoming: false, time: nowTime(), state: .sealing, mode: fast ? "FAST" : "STRICT",
                            revealAt: rv, burnAfter: burn, quote: head, section: sec, postKey: key))
        let mid = messages[messages.count - 1].id // its own id: a message above may go meanwhile (Edits.swift)
        draft = ""; timed = timed.cleared(); timerOpen = false
        let seed = myIdentitySeed, card = myCard, me = myIdentityPub
        let keys = Dictionary(to.map { ($0.identityPub, keyFor($0)) }, uniquingKeysWith: { a, _ in a })
        Task { @MainActor in
            let slot: Int64 = rv > 0 ? await finalizedSlot() : 0 // only needed for a reveal floor
            let ids = await groupSendText(g, me: me, seed: seed, card: card, event: "msg", body: BurnMark.wrap(burn, raw),
                                          fast: fast, revealAt: rv, destroyAt: 0, slot: slot,
                                          keyFor: { keys[$0.identityPub] ?? $0.devicePub },
                                          section: sec, key: key)
            if let sid = ids.first {
                Store.addThreadMsg(chat.identityPub, sid, raw, false, burnAfter: burn, section: sec, postKey: key, opensAt: rv)
            }
            if let idx = messages.firstIndex(where: { $0.id == mid }) {
                messages[idx].state = ids.isEmpty ? .sealing : .opened
                messages[idx].sealedFor = ids.count == 1 ? "1 person" : "\(ids.count) people"
                messages[idx].sealId = ids.first ?? ""
            }
            if ids.isEmpty { mediaError = "Couldn't reach the server — message not sent" }
            else if ids.count < to.count { mediaError = "Sent to \(ids.count) of \(to.count) people" }
            if !ids.isEmpty { await sendSoonNotice(g, sec, key, rv) }
        }
    }

    private func send() {
        // Editing (Edits.swift): Send puts the new words in the message's place.
        if let e = editing {
            saveEdit(e, draft.trimmingCharacters(in: .whitespacesAndNewlines))
            return
        }
        // Upcoming (Circles.swift): choose when it opens first; what was typed or picked stays
        if needsOpenTime(timed.revealAt(Int64(Date().timeIntervalSince1970))) { return }
        // An attached photo/video takes the typed text as its (sealed) caption, so the two
        // travel as ONE item rather than a picture followed by a stray message.
        if let p = pending {
            let caption = draft.trimmingCharacters(in: .whitespacesAndNewlines)
            let staged = pendingPre // already uploading (Send-before-Send); handed over, not cancelled
            draft = ""
            pending = nil
            pendingPre = nil
            sendMedia(p.url, p.mime, caption, staged: staged)
            return
        }
        let text = draft.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return }
        // a reply (or a forwarded text) carries its head in front of the text (Respond.swift)
        let head = replyTo
        replyTo = nil
        let raw = ReplyMark.wrap(head, text)
        if isGroup {
            sendToGroup(text, head: head)
            return
        }
        let fast = fastMode
        // capture the one-shot clock for THIS message; a burn time travels sealed in front of the text
        let rv = timed.revealAt(Int64(Date().timeIntervalSince1970)), burn = timed.burn
        let sealText = BurnMark.wrap(burn, raw)
        // Sealed during a pause in typing? Then its chain record is already being made.
        presealTask?.cancel()
        var early: (task: Task<String?, Never>, aheadMs: Int)?
        if rv == 0 { early = preseal.take(sealText, fast: fast, destroyAt: 0) } else { preseal.reset() }
        messages.append(Msg(text: text, incoming: false, time: nowTime(), state: .sealing, read: false,
                            mode: fast ? "FAST" : "STRICT", revealAt: rv, burnAfter: burn, quote: head))
        // persist the outgoing message immediately so it survives leaving/reopening the chat; it is
        // filed under its seal id once sealed (a read receipt names the seal).
        let localId = "out-\(UUID().uuidString)"
        if real { Store.addThreadMsg(chat.identityPub, localId, raw, false, burnAfter: burn) }
        let mid = messages[messages.count - 1].id // its own id: a message above may go meanwhile (Edits.swift)
        draft = ""; timed = timed.cleared(); timerOpen = false // the clock is for one message
        Task { @MainActor in
            if real {
                // seal + SHIP over the relay + gateways; the recipient's device polls + opens.
                // `ok` now means the RELAY actually accepted the ciphertext (real delivery signal).
                var ok = false
                var ship: [String: Any]?
                var queued = false
                if let e = early, let s = await e.task.value,
                   let pre = (try? JSONSerialization.jsonObject(with: Data(s.utf8))) as? [String: Any],
                   (pre["ok"] as? Bool) == true {
                    ship = pre
                    queued = (pre["leaf_queued"] as? Bool) == true
                    print("FastText: SENT text \((pre["seal_id"] as? String ?? "").prefix(12)): sealed \(e.aheadMs) ms before Send, chain record started=\(queued)")
                } else {
                    let slot: Int64 = rv > 0 ? await finalizedSlot() : 0 // only needed for a reveal floor
                    let shipStr = SealCore.sealShippable(myIdentitySeed, myCard, chat.devicePub, sealText, fast, rv, 0, slot)
                    ship = (try? JSONSerialization.jsonObject(with: Data(shipStr.utf8))) as? [String: Any]
                }
                var sentSealId = ""
                if let ship, (ship["ok"] as? Bool) == true {
                    ok = await shipSeal(ship, leafQueued: queued)
                    if let sid = ship["seal_id"] as? String, !sid.isEmpty {
                        sentSealId = sid
                        Store.renameThreadMsg(chat.identityPub, localId, sid)
                    }
                }
                try? await Task.sleep(nanoseconds: fast ? 400_000_000 : 800_000_000)
                if let idx = messages.firstIndex(where: { $0.id == mid }) {
                    messages[idx].state = ok ? .opened : .sealing
                    messages[idx].sealedFor = chat.name
                    messages[idx].sealId = sentSealId
                }
                await poll() // pick up a self-loopback / any pending inbound right away
            } else {
                let json = fast ? SealCore.runFastDemo() : SealCore.runDemo()
                try? await Task.sleep(nanoseconds: fast ? 550_000_000 : 1_150_000_000)
                let opened = json.contains("OPENED")
                if let idx = messages.firstIndex(where: { $0.id == mid }) { messages[idx].state = opened ? .opened : .sealing }
            }
        }
    }
}

private func DateChip(_ text: String) -> some View {
    HStack {
        Spacer()
        Text(text).font(.system(size: 12)).foregroundColor(.dvSub)
            .padding(.horizontal, 12).padding(.vertical, 4).background(Color.white).clipShape(Capsule())
        Spacer()
    }.padding(.vertical, 8)
}

// ─────────────────────────────── bubble ─────────────────────────────────────
/// Wraps a local file URL so it can drive a `fullScreenCover(item:)`.
struct PlayerItem: Identifiable {
    let url: URL
    var id: String { url.path }
}

/// Lets a deeply-nested bubble ask the conversation view to play a decrypted video,
/// without threading a binding through every intermediate view.
private struct PlayVideoKey: EnvironmentKey {
    static let defaultValue: (URL) -> Void = { _ in }
}
extension EnvironmentValues {
    var playVideo: (URL) -> Void {
        get { self[PlayVideoKey.self] }
        set { self[PlayVideoKey.self] = newValue }
    }
}

/// mm:ss for a countdown; falls back to h/d for long windows.
func countdownLabel(_ secondsLeft: Int64) -> String {
    let s = max(0, secondsLeft)
    if s >= 86400 { return "\(s / 86400)d \((s % 86400) / 3600)h" }
    if s >= 3600 { return "\(s / 3600)h \((s % 3600) / 60)m" }
    return String(format: "%d:%02d", s / 60, s % 60)
}

/// Burns the content away: it shrinks and fades while puffs of smoke rise off it, then
/// `onFinished` fires so the caller can drop the message for good.
private struct SmokeDestroy<Content: View>: View {
    let onFinished: () -> Void
    @ViewBuilder var content: Content
    @State private var p: Double = 0

    var body: some View {
        ZStack {
            content
                .opacity(max(0, 1 - p * 1.35))
                .scaleEffect(1 - 0.14 * p)
            Canvas { ctx, size in
                for i in 0..<14 {
                    let seed = i * 7919
                    let fx = Double(seed % 100) / 100.0
                    let drift = Double((seed / 100) % 100) / 100.0 - 0.5
                    let delay = Double(i % 5) * 0.08
                    let local = max(0, min(1, (p - delay) / (1 - delay)))
                    if local <= 0 { continue }
                    let r = min(size.width, size.height) * (0.06 + 0.16 * local)
                    let cx = size.width * fx + drift * size.width * 0.35 * local
                    let cy = size.height * (0.85 - 1.05 * local)
                    let rect = CGRect(x: cx - r, y: cy - r, width: r * 2, height: r * 2)
                    ctx.fill(Path(ellipseIn: rect),
                             with: .color(Color(hex: 0x9AA5B1).opacity(max(0, 0.42 * (1 - local)))))
                }
            }
            .allowsHitTesting(false)
        }
        .onAppear {
            withAnimation(.linear(duration: 1.5)) { p = 1 }
            DispatchQueue.main.asyncAfter(deadline: .now() + 1.55) { onFinished() }
        }
    }
}

/// How long the reveal halo runs before fading out.
private let revealGlowSeconds: Double = 9

/// A band of colour that travels behind a photo for a few seconds after its timelock opens.
///
/// A gradient three times the picture's width is slid sideways and clipped back to its footprint,
/// then blurred — so what shows is a moving coloured shadow rather than a hard edge. The colours
/// repeat across the run, which is what makes the travel read as continuous instead of looping.
private struct RevealHalo: View {
    let width: CGFloat
    let height: CGFloat
    @State private var travel: CGFloat = -1
    @State private var lit = true

    var body: some View {
        LinearGradient(
            colors: [Color(hex: 0x2E9BF6), Color(hex: 0x7B61FF), Color(hex: 0xFF6FB5),
                     Color(hex: 0xFFC46B), Color(hex: 0x2E9BF6), Color(hex: 0x7B61FF),
                     Color(hex: 0xFF6FB5)],
            startPoint: .leading, endPoint: .trailing
        )
        .frame(width: width * 3, height: height)
        .offset(x: travel * width)
        .frame(width: width, height: height)
        .clipShape(RoundedRectangle(cornerRadius: 18))
        .blur(radius: 14)
        .opacity(lit ? 0.85 : 0)
        .onAppear {
            withAnimation(.linear(duration: 2.6).repeatForever(autoreverses: false)) { travel = 0 }
            withAnimation(.easeOut(duration: 1.4).delay(revealGlowSeconds)) { lit = false }
        }
    }
}

/// The other person is typing to us: three dots rising in turn, in an incoming bubble.
private struct TypingBubble: View {
    var body: some View {
        HStack {
            TimelineView(.animation) { ctx in
                // 0..3 over 1.2 s: dot i is lifted while the phase is between i and i + 1
                let phase = ctx.date.timeIntervalSinceReferenceDate.truncatingRemainder(dividingBy: 1.2) / 0.4
                HStack(spacing: 5) {
                    ForEach(0..<3, id: \.self) { i in
                        let d = (phase - Double(i) + 3).truncatingRemainder(dividingBy: 3)
                        let lift = d < 1 ? sin(d * .pi) : 0
                        Circle()
                            .fill(Color.dvSub.opacity(0.45 + 0.55 * lift))
                            .frame(width: 8, height: 8)
                            .offset(y: -3 * lift)
                    }
                }
            }
            .padding(.horizontal, 14).padding(.vertical, 14)
            .background(Color.white)
            .clipShape(RoundedRectangle(cornerRadius: 18))
            .accessibilityLabel("typing")
            Spacer(minLength: 40)
        }.padding(.vertical, 3)
    }
}

/// A pinned message in the bar: who (in a group, or me) and its first line, or what it is.
private func pinLine(_ m: Msg, group: Bool) -> String {
    let what: String
    switch m.kind {
    case .image: what = m.mediaMime.hasPrefix("video") ? "🎥 " + (m.text.isEmpty ? "Video" : m.text) : "📷 " + (m.text.isEmpty ? "Photo" : m.text)
    case .file: what = "📄 " + m.text
    case .voice: what = "🎤 Voice message"
    default: what = m.text
    }
    let first = what.split(separator: "\n", omittingEmptySubsequences: false).first.map(String.init) ?? ""
    let who = !m.incoming ? "You: " : (group && !m.from.isEmpty ? "\(m.from): " : "")
    return who + first
}

/// The pinned messages bar under a chat's header (Pins.swift): the one at `at` of `msgs`, newest pin first;
/// with several, a small bar for each on the left, the one shown lit. Tap: go to it. Press and hold: go
/// to it, or unpin it. (Mirror of Android's PinnedBar.)
private struct PinnedBar: View {
    let msgs: [Msg]
    let at: Int
    let group: Bool
    let onTap: () -> Void
    let onUnpin: () -> Void
    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 10) {
                if msgs.count > 1 {
                    VStack(spacing: 2) {
                        ForEach(msgs.indices, id: \.self) { i in
                            RoundedRectangle(cornerRadius: 2).fill(i == at ? Color.dvBlue : Color.dvHair)
                        }
                    }
                    .frame(width: 3, height: 32)
                }
                Image(systemName: "pin.fill").font(.system(size: 14)).foregroundColor(.dvSub)
                VStack(alignment: .leading, spacing: 1) {
                    Text(msgs.count > 1 ? "Pinned message \(at + 1) of \(msgs.count)" : "Pinned message")
                        .font(.system(size: 12, weight: .semibold)).foregroundColor(.dvBlue)
                    Text(pinLine(msgs[at], group: group)).font(.system(size: 14)).foregroundColor(.dvInk).lineLimit(1)
                }
                Spacer(minLength: 0)
            }
            .padding(.horizontal, 14).padding(.vertical, 8)
            .background(Color.white)
            .contentShape(Rectangle())
            .onTapGesture(perform: onTap)
            .contextMenu {
                Button(action: onTap) { Label("Go to message", systemImage: "arrow.down.circle") }
                Button(action: onUnpin) { Label("Unpin", systemImage: "pin.slash") }
            }
            Rectangle().fill(Color.dvHair).frame(height: 1)
        }
    }
}

private struct Bubble: View {
    let m: Msg
    var now: Int64 = 0
    /// Pinned in this chat (Pins.swift).
    var pinned = false
    var onDestroyed: () -> Void = {}
    /// A reply's quote: who I am, the names this phone knows, and where a tap goes (Respond.swift).
    var quote = QuoteHooks()
    /// A post to a circle, shown in the chat (Circles.swift): the circle's name over it, and a blue edge.
    var tag = ""
    var announcement = false
    @Environment(\.playVideo) private var playVideo
    init(_ m: Msg, now: Int64 = 0, pinned: Bool = false, quote: QuoteHooks = QuoteHooks(),
         tag: String = "", announcement: Bool = false, onDestroyed: @escaping () -> Void = {}) {
        self.m = m; self.now = now; self.pinned = pinned; self.quote = quote
        self.tag = tag; self.announcement = announcement; self.onDestroyed = onDestroyed
    }
    var body: some View {
        // Self-destruct: the burn plays on both sides. The countdown shows on mine, and on theirs too
        // when it counts from opening (TimedMessage.swift): they should see it is going.
        let destroying = m.destroyAt > 0 && now > 0 && now >= m.destroyAt
        let showDestroyClock = (!m.incoming || m.burnAfter != 0) && m.destroyAt > 0 && now > 0 && !destroying
        // Mine, not opened yet: it goes this long after they open it.
        let burnWaiting = !m.incoming && m.burnAfter != 0 && m.destroyAt == 0 && !m.viewed && m.state == .opened
        // View once, seen: here until the chat is left.
        let onceSeen = m.viewed && m.burnAfter == BURN_VIEW_ONCE
        let burnLine: String = onceSeen ? "View once · gone when you leave this chat"
            : m.burnAfter == BURN_VIEW_ONCE ? "View once · gone after it's opened"
            : "Disappears \(burnShort(m.burnAfter)) after it's opened"
        // The SENDER's own copy of an "opens later" item: they own the picture, but it must not
        // look like an ordinary sent photo — it is sealed shut for the recipient until revealAt.
        let stillSealed = !m.incoming && m.revealAt > 0 && now > 0 && now < m.revealAt
        return HStack {
            if !m.incoming { Spacer(minLength: 40) }
            VStack(alignment: m.incoming ? .leading : .trailing, spacing: 3) {
                Group {
                    if destroying {
                        SmokeDestroy(onFinished: onDestroyed) { bubbleBody }
                    } else {
                        bubbleBody
                    }
                }
                if pinned {
                    HStack(spacing: 3) {
                        Image(systemName: "pin.fill").font(.system(size: 10))
                        Text("Pinned").font(.system(size: 11))
                    }.foregroundColor(.dvSub)
                }
                if m.state == .sealing {
                    HStack(spacing: 4) {
                        Image(systemName: "arrow.triangle.2.circlepath").font(.system(size: 11))
                        Text(m.mode == "FAST" ? "Pre-confirming…" : "Sealing…").font(.system(size: 11))
                    }.foregroundColor(.dvSub)
                }
                if stillSealed {
                    HStack(spacing: 4) {
                        Image(systemName: "lock.fill").font(.system(size: 11))
                        Text("Sealed · opens in \(countdownLabel(m.revealAt - now))").font(.system(size: 11))
                    }.foregroundColor(.dvBlue)
                }
                if showDestroyClock {
                    HStack(spacing: 4) {
                        BurstIcon().frame(width: 12, height: 12)
                        Text("Disappears in \(countdownLabel(m.destroyAt - now))").font(.system(size: 11))
                    }.foregroundColor(Color(hex: 0xE0703A))
                }
                if burnWaiting || onceSeen {
                    HStack(spacing: 4) {
                        BurstIcon().frame(width: 12, height: 12)
                        Text(burnLine).font(.system(size: 11))
                    }.foregroundColor(Color(hex: 0xE0703A))
                }
            }
            if m.incoming { Spacer(minLength: 40) }
        }.padding(.vertical, 3)
    }

    private var bubbleBody: some View {
        VStack(alignment: .leading, spacing: 3) {
            // a post to a circle: "📢 ANNOUNCEMENT", "DAILY" (Circles.swift)
            if !tag.isEmpty { PostTag(name: tag, announcement: announcement) }
            // In a group: who sent it, in their own colour.
            if m.incoming && !m.from.isEmpty {
                Text(m.from).font(.system(size: 13, weight: .semibold)).foregroundColor(avatarColor(m.from)).lineLimit(1)
            }
            // a reply: the message it answers; a forwarded message: "Forwarded" (Respond.swift)
            if m.kind == .text, let q = m.quote {
                QuoteBlock(h: q, me: quote.me, incoming: m.incoming, nameOf: quote.nameOf, onTap: quote.onTap)
            }
            content
        }
            .padding(10)
            .background(m.incoming ? Color.white : Color.dvOut)
            .clipShape(RoundedRectangle(cornerRadius: 18))
            .overlay(RoundedRectangle(cornerRadius: 18).stroke(Color.dvBlue.opacity(tag.isEmpty ? 0 : 0.45), lineWidth: 1.5))
            .frame(maxWidth: 300, alignment: m.incoming ? .leading : .trailing)
    }

    /// The locked card: a lock and a live countdown, and deliberately NO hint of the content —
    /// the preview is sealed inside the manifest, which cannot be opened before the window.
    private var lockedContent: some View {
        VStack(alignment: .leading, spacing: 6) {
            VStack(spacing: 6) {
                Image(systemName: "lock.fill").font(.system(size: 26)).foregroundColor(.dvSub)
                Text(countdownLabel(m.revealAt - now))
                    .font(.system(size: 26, weight: .bold)).foregroundColor(.dvInk)
                // A timelocked TEXT gets the same sealed card as a photo — the recipient sees
                // that something is waiting and when it opens, but never a hint of what it says.
                Text(m.kind == .image ? "Photo · opens in" : "Message · opens in")
                    .font(.system(size: 12)).foregroundColor(.dvSub)
            }
            .frame(width: 220, height: 160)
            .background(Color(hex: 0xE3E9EF))
            .clipShape(RoundedRectangle(cornerRadius: 12))
            // the sender's own caption stays readable — they wrote it; only the picture is sealed
            if !m.text.isEmpty, m.text != "Photo", m.text != "Video" {
                Text(m.text).font(.system(size: 15)).foregroundColor(.dvInk)
                    .frame(maxWidth: 220, alignment: .leading)
            }
        }
    }

    @ViewBuilder private var content: some View {
        if m.deleted {
            DeletedContent(incoming: m.incoming, time: m.time) // deleted for everyone (Edits.swift)
        } else {
        switch m.state {
        case .sealing: sealing
        case .locked: lockedContent
        // Sealed and not yet open: show the lock card on the SENDER's side too. A translucent
        // scrim still let the picture read straight through it.
        case _ where sealedNow && m.kind == .image: lockedContent
        default:
            switch m.kind {
            case .image: imageContent
            case .voice: voiceContent
            case .text: textContent
            case .file: fileContent
            }
        }
        }
    }

    private var textContent: some View {
        // One paragraph, not a stack: concatenated Text runs let the timestamp and read marker
        // sit at the end of the last line when there is room, and wrap onto their own line only
        // when there isn't. It also means the bubble hugs the content — the old version held a
        // leading Spacer() that expanded to the full 300pt proposal, so a five-letter message
        // got the same slab as a paragraph.
        (Text(m.text).font(.system(size: 15)).foregroundColor(.dvInk) + Text("  ") + metaText)
            .fixedSize(horizontal: false, vertical: true)
    }

    /// A document: its icon, name and size. Tap to open it in another app, save it or send it on.
    private var fileContent: some View {
        VStack(alignment: .trailing, spacing: 4) {
            if m.mediaPath.isEmpty {
                fileCard
            } else {
                ShareLink(item: URL(fileURLWithPath: m.mediaPath)) { fileCard }.buttonStyle(.plain)
            }
            metaText
        }
    }

    private var fileCard: some View {
        HStack(spacing: 10) {
            Image(systemName: "doc.fill").font(.system(size: 19)).foregroundColor(.dvBlue)
                .frame(width: 38, height: 38)
                .background(RoundedRectangle(cornerRadius: 10).fill(Color(hex: 0xE3E9EF)))
            VStack(alignment: .leading, spacing: 2) {
                Text(m.text).font(.system(size: 14)).foregroundColor(.dvInk).lineLimit(2)
                let size = sizeLabel(((try? FileManager.default.attributesOfItem(atPath: m.mediaPath))?[.size] as? NSNumber)?.int64Value ?? 0)
                if !size.isEmpty { Text(size).font(.system(size: 11)).foregroundColor(.dvSub) }
            }
        }
        .frame(maxWidth: 240, alignment: .leading)
    }

    private var sealing: some View {
        VStack(alignment: .trailing, spacing: 4) {
            HStack(spacing: 8) {
                Image(systemName: "lock.fill").font(.system(size: 14)).foregroundColor(.dvSub)
                Text(m.mode == "FAST" ? "Waiting for pre-confirms" : "Waiting for finality")
                    .font(.system(size: 14)).foregroundColor(.dvSub)
            }
            Text(m.time).font(.system(size: 11)).foregroundColor(.dvSub)
        }
    }

    private var imageContent: some View {
        VStack(alignment: .leading, spacing: 6) {
            imageOnly
            // the caption travelled sealed inside the manifest, so it is as private as the pixels
            if !m.text.isEmpty, m.text != "Photo", m.text != "Video" {
                Text(m.text).font(.system(size: 15)).foregroundColor(.dvInk).frame(maxWidth: 220, alignment: .leading)
            }
        }
    }

    /// True while THIS bubble is the sender's copy of an item still inside its reveal window.
    private var sealedNow: Bool { !m.incoming && m.revealAt > 0 && now > 0 && now < m.revealAt }

    /// True while this photo should wear the reveal halo.
    private var showRevealGlow: Bool {
        if m.justRevealed { return true }
        // The sender watches the same countdown, so their own copy earns the halo the moment it
        // opens. Derived from the clock rather than a flag — there is no locked placeholder to
        // replace on this side, the bubble simply stops being sealed.
        guard !m.incoming, m.revealAt > 0, now > 0 else { return false }
        let since = now - m.revealAt
        return since >= 0 && since < Int64(revealGlowSeconds)
    }

    private var imageOnly: some View {
        // Renders the DECRYPTED local file. By this point the bytes exist in readable form
        // only on this device — nothing here touches the network.
        let isVideo = m.mediaMime.hasPrefix("video")
        return ZStack {
        // The halo sits BEHIND the picture and slightly proud of it, so what you see is colour
        // moving around the edges rather than a tint laid over the photo itself.
        if showRevealGlow { RevealHalo(width: 238, height: 178) }
        ZStack(alignment: .bottomTrailing) {
            Group {
                if let img = decodedMedia {
                    Image(uiImage: img).resizable().aspectRatio(contentMode: .fill)
                } else {
                    LinearGradient(colors: [Color(hex: 0xF6B26B), Color(hex: 0x6FA8DC), Color(hex: 0x2E5B8A)],
                                   startPoint: .top, endPoint: .bottom)
                }
            }
            .frame(width: 220, height: 160).clipped().clipShape(RoundedRectangle(cornerRadius: 12))

            if isVideo {
                Image(systemName: "play.circle.fill")
                    .font(.system(size: 44)).foregroundColor(.white.opacity(0.85))
                    .frame(width: 220, height: 160)
            }
            HStack(spacing: 3) {
                Text(m.time).font(.system(size: 11)).foregroundColor(.white)
                // Photos overlay their own status corner rather than using the meta run, so the
                // read indicator has to be repeated here — otherwise a sent photo keeps showing
                // the green "sealed" badge and never reports read, unlike every text message.
                if !m.incoming {
                    Text("R").font(.system(size: 12, weight: .bold))
                        .foregroundColor(m.read ? .dvBlue : .white)
                } else {
                    sealBadge
                }
            }.padding(6)
        }
        }
        .contentShape(Rectangle())
        .onTapGesture {
            if isVideo, !m.mediaPath.isEmpty { playVideo(URL(fileURLWithPath: m.mediaPath)) }
        }
    }

    /// First frame for a video, or the image itself — cached, since a bubble's body re-runs
    /// on every scroll pass.
    private var decodedMedia: UIImage? {
        MediaThumbs.thumb(path: m.mediaPath, isVideo: m.mediaMime.hasPrefix("video"))
    }

    private var voiceContent: some View {
        HStack(spacing: 6) {
            Image(systemName: "play.fill").font(.system(size: 20)).foregroundColor(.dvBlue)
            HStack(spacing: 2) {
                ForEach([8, 16, 11, 20, 13, 22, 9, 17, 12, 7, 15, 10], id: \.self) { h in
                    Capsule().fill(Color.dvBlue).frame(width: 3, height: CGFloat(h))
                }
            }
            Text("0:18").font(.system(size: 12)).foregroundColor(.dvSub)
            Text(m.time).font(.system(size: 11)).foregroundColor(.dvSub)
            sealBadge
        }
    }

    /// The trailing run: badges, timestamp, read marker. A `Text` rather than a `View` so it can
    /// be concatenated onto the message body — that is what makes it flow at the end of the last
    /// line instead of claiming a row of its own.
    private var metaText: Text {
        var t = Text("")
        if m.revealAt > Int64(Date().timeIntervalSince1970) {
            t = t + Text(Image(systemName: "clock")).font(.system(size: 10)).foregroundColor(.dvBlue)
                  + Text(" Opens in \(relLabel(m.revealAt))  ").font(.system(size: 10)).foregroundColor(.dvBlue)
        } else if m.destroyAt > 0 {
            t = t + Text("💥 \(relLabel(m.destroyAt))  ").font(.system(size: 10)).foregroundColor(Color(hex: 0xE0403A))
        }
        if let who = m.sealedFor {
            t = t + Text(Image(systemName: "lock.fill")).font(.system(size: 10)).foregroundColor(.dvBlue)
                  + Text(" Sealed for \(who)  ").font(.system(size: 10)).foregroundColor(.dvBlue)
        }
        // its words changed after it went (Edits.swift)
        if m.edited { t = t + Text("Edited  ").font(.system(size: 11)).foregroundColor(.dvSub) }
        t = t + Text(m.time).font(.system(size: 11)).foregroundColor(.dvSub)
        // Read status on our own messages: grey R once delivered, blue once the recipient has
        // opened it. An R rather than ticks, because ticks read as "delivered" everywhere else
        // and this is specifically about being READ.
        if !m.incoming {
            t = t + Text(" R").font(.system(size: 12, weight: .bold)).foregroundColor(m.read ? .dvBlue : .dvSub)
        }
        return t
    }

    private var sealBadge: some View {
        Image(systemName: "checkmark").font(.system(size: 9, weight: .bold)).foregroundColor(.white)
            .frame(width: 16, height: 16).background(Color.dvGreen).clipShape(Circle())
    }
}

// ─────────────────────────────── avatar ─────────────────────────────────────
struct Avatar: View {
    let name: String; let size: CGFloat
    init(_ name: String, _ size: CGFloat) { self.name = name; self.size = size }
    var body: some View {
        Circle().fill(avatarColor(name)).frame(width: size, height: size)
            .overlay(Text(initials(name)).foregroundColor(.white).font(.system(size: size / 2.6, weight: .semibold)))
    }
}

// ─────────────────────────── camera QR scanner ──────────────────────────────
// Requires NSCameraUsageDescription in Info.plist (e.g. "Scan a contact's QR code").
struct QRScannerView: UIViewControllerRepresentable {
    let onFound: (String) -> Void
    let onClose: () -> Void
    func makeUIViewController(context: Context) -> ScannerVC {
        let vc = ScannerVC()
        vc.onFound = onFound
        vc.onClose = onClose
        return vc
    }
    func updateUIViewController(_ uiViewController: ScannerVC, context: Context) {}
}

final class ScannerVC: UIViewController, AVCaptureMetadataOutputObjectsDelegate {
    var onFound: ((String) -> Void)?
    var onClose: (() -> Void)?
    private let session = AVCaptureSession()
    private var handled = false

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        guard let device = AVCaptureDevice.default(for: .video),
              let input = try? AVCaptureDeviceInput(device: device),
              session.canAddInput(input) else { return }
        session.addInput(input)
        let output = AVCaptureMetadataOutput()
        guard session.canAddOutput(output) else { return }
        session.addOutput(output)
        output.setMetadataObjectsDelegate(self, queue: .main)
        output.metadataObjectTypes = [.qr]

        let preview = AVCaptureVideoPreviewLayer(session: session)
        preview.frame = view.layer.bounds
        preview.videoGravity = .resizeAspectFill
        view.layer.addSublayer(preview)

        let cancel = UIButton(type: .system)
        cancel.setTitle("Cancel", for: .normal)
        cancel.setTitleColor(.white, for: .normal)
        cancel.titleLabel?.font = .systemFont(ofSize: 17, weight: .semibold)
        cancel.frame = CGRect(x: 20, y: 56, width: 90, height: 40)
        cancel.addTarget(self, action: #selector(closeTapped), for: .touchUpInside)
        view.addSubview(cancel)

        DispatchQueue.global(qos: .userInitiated).async { [weak self] in self?.session.startRunning() }
    }

    @objc private func closeTapped() {
        session.stopRunning()
        onClose?()
    }

    func metadataOutput(_ output: AVCaptureMetadataOutput, didOutput metadataObjects: [AVMetadataObject], from connection: AVCaptureConnection) {
        guard !handled,
              let obj = metadataObjects.first as? AVMetadataMachineReadableCodeObject,
              let value = obj.stringValue else { return }
        handled = true
        session.stopRunning()
        onFound?(value)
    }
}
