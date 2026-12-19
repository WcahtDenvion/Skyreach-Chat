import Foundation
import Security
import CryptoKit
import UIKit

/*
 Group chats (mirrors Android Groups.kt).

 A group is a member list kept on every member's phone. There is no group server. A message to
 the group is sealed once FOR EACH member, exactly like a 1:1 message, so every copy is
 chain-anchored and readable only by that member's device. Each copy carries the group's id, name
 and member list in front of the text, so whichever copy arrives first tells the phone everything
 it needs, even if the "created the group" message is still on its way.

 Who may change a group: its admins. The owner ("a": who made it, or who took it over when the
 owner left) is always one; the owner or another admin can make any member an admin too ("x"). A
 change is a list with a newer `version` from an admin. An admin who is not the owner cannot take
 the group from its owner: not remove them, not dismiss them. Anyone may leave.

 Wire format of a message's text (or of a photo caption):
     U+0002 {"g":id,"n":name,"a":owner,"x":[admin,...],"v":version,"m":[[name,identityPub,devicePub],...],"e":event} U+0003 body
 ("x" only when there are admins besides the owner; a build from before 2026-12-06 ignores it, so
 changes from those admins reach only phones with this version or newer.)
 Events: "msg" (body = the message), "new" (the group was made), "upd" (body = what changed,
 e.g. "added Maya"), "left" (the sender left).

 An app without groups shows such a message as raw text, so everyone in a group needs this
 version.

 The group's picture (owner 2026-12-19): every message names it, "ph" (a short hash of the picture;
 "" = none), and the changes ("new", "upd") carry the picture itself too, "p" (a small JPEG,
 base64), so a member added later gets it with the "added you". Its admins change it, as they
 rename. A phone keeps it in Documents/group-photos/<id>.jpg (backups take Documents already). A
 build from before this ignores both keys, and an admin's change from such a build (no "ph")
 leaves the picture as it was.

 Circles (owner 2026-12-19, a group chat for a company): a row across the top of the chat — Chat,
 Announcements, Upcoming, Pinned, Files, and circles its admins add ("c": [[id,name],...], on every
 message, like "ph"). A post to Announcements or to an added circle carries "s" (the circle: "ann",
 or the circle's id); only an admin's counts (anyone else's is shown as chat). A post set to open
 later also sends an open notice now, "s":"soon", with "k" (the post's key, the same on the post),
 "at" (when it opens) and "f" (its circle), so Upcoming can count down to a post no one can read
 yet. Builds from before this show such posts as ordinary messages. (Circles.swift)

 Changing circles (owner 2026-12-19): its admins give any circle a name and the company's own
 picture, and hide the built-in ones they don't use (never Chat). "c" then also lists the built-in
 circles they changed, after the added ones: [id, name ("" = its own), picture hash ("" = its icon),
 hidden 0/1], with "cv":2. The pictures ride along with a change ("new", "upd") as "cp"
 {hash: base64 JPEG}, like the group's, and a phone keeps them as group-photos/<group>-<hash>.jpg.
 The first circles build reads only the added ones (8-hex ids) and skips the rest; a change from it
 (no "cv") renames and adds, and leaves the pictures and the built-in ones as they were.
*/

let GROUP_MAX_MEMBERS = 50
/// The most a group picture may be: it rides inside each copy of a change.
let GROUP_PHOTO_MAX_BYTES = 64 * 1024

/// A group picture's name on the wire: the first 8 bytes of its SHA-256, hex.
func groupPhotoHash(_ d: Data) -> String {
    SHA256.hash(data: d).prefix(8).map { String(format: "%02x", $0) }.joined()
}

private func isPhotoHash(_ h: String) -> Bool {
    h.count == 16 && h.allSatisfy { ("0"..."9").contains($0) || ("a"..."f").contains($0) }
}

/// A circle at the top of the group chat: one its admins added (an 8-hex id; its posts gather
/// there), or a built-in one (`BUILTIN_CIRCLES`) as its admins changed it. `name`: "" = a built-in
/// one's own name. `photo`: its picture's hash (`groupPhotoHash`), "" = its icon. `hidden`: a
/// built-in one taken off the row (never Chat).
struct GroupCircle: Equatable, Hashable {
    let id: String
    var name: String
    var photo: String = ""
    var hidden: Bool = false
}

let GROUP_MAX_CIRCLES = 8
let GROUP_CIRCLE_NAME_MAX = 20
/// The most a circle's picture may be: every one rides inside each copy of a change.
let CIRCLE_PHOTO_MAX_BYTES = 16 * 1024
/// The Announcements circle.
let SEC_ANN = "ann"
/// An Upcoming notice: a post in a circle opens at its "at".
let SEC_SOON = "soon"
/// The built-in circles that are not a section a post can carry.
let CIRCLE_CHAT = "chat"
let CIRCLE_PINS = "pins"
let CIRCLE_FILES = "files"
/// The circles every group has, in the row's order.
let BUILTIN_CIRCLES = [CIRCLE_CHAT, SEC_ANN, SEC_SOON, CIRCLE_PINS, CIRCLE_FILES]

private func isHex(_ s: String, _ n: Int) -> Bool {
    s.count == n && s.allSatisfy { ("0"..."9").contains($0) || ("a"..."f").contains($0) }
}
func newCircleId() -> String { String(newGroupId().prefix(8)) }
/// A circle a post may name: Announcements, or one added (an 8-hex id).
private func isSectionId(_ s: String) -> Bool { s == SEC_ANN || isHex(s, 8) }

/// Is `id` one its admins added (not a built-in one)?
func isAddedCircle(_ id: String) -> Bool { isHex(id, 8) }

/// A row of circles fit to keep and send: the added ones first (at most `GROUP_MAX_CIRCLES`; the
/// first circles build reads only the first 8 entries), then the built-in ones that differ from how
/// they come.
func tidyCircles(_ cs: [GroupCircle]) -> [GroupCircle] {
    var seen = Set<String>()
    let added = cs.filter { isHex($0.id, 8) && !$0.name.isEmpty && seen.insert($0.id).inserted }.prefix(GROUP_MAX_CIRCLES)
    let builtin = cs.filter { BUILTIN_CIRCLES.contains($0.id) && seen.insert($0.id).inserted }
        .map { c -> GroupCircle in var c = c; if c.id == CIRCLE_CHAT { c.hidden = false }; return c }
        .filter { !$0.name.isEmpty || !$0.photo.isEmpty || $0.hidden }
    return Array(added) + builtin
}

private func circlesArray(_ cs: [GroupCircle]) -> [[Any]] {
    tidyCircles(cs).map { [$0.id, $0.name, $0.photo, NSNumber(value: $0.hidden ? 1 : 0)] }
}

private func circlesFrom(_ any: Any?) -> [GroupCircle] {
    guard let a = any as? [Any] else { return [] }
    var out: [GroupCircle] = []
    for item in a.prefix(GROUP_MAX_CIRCLES + BUILTIN_CIRCLES.count + 4) {
        guard let c = item as? [Any], c.count >= 2, let id = c[0] as? String,
              BUILTIN_CIRCLES.contains(id) || isHex(id, 8) else { continue }
        let photo = c.count > 2 ? (c[2] as? String).flatMap { isPhotoHash($0) ? $0 : nil } ?? "" : ""
        let hidden = c.count > 3 ? ((c[3] as? NSNumber)?.intValue ?? 0) == 1 : false
        out.append(GroupCircle(id: id, name: cleanGroupText(c[1] as? String ?? "", GROUP_CIRCLE_NAME_MAX),
                               photo: photo, hidden: hidden))
    }
    return tidyCircles(out)
}

private let groupStart: Unicode.Scalar = "\u{02}"
private let groupEnd: Unicode.Scalar = "\u{03}"

struct GroupMember: Equatable, Hashable {
    let name: String
    let identityPub: String
    let devicePub: String
}

/// `ChatGroup`, not `Group`: SwiftUI already has a `Group`.
struct ChatGroup: Equatable, Identifiable {
    let id: String
    var name: String
    /// Its owner: who made it, or who took it over when the owner left. Always an admin.
    var admin: String
    var version: Int64
    var members: [GroupMember]
    /// I left, or an admin removed me: kept for its history; nothing more is sent.
    var gone: Bool = false
    /// Members made admins too (never the owner): they can add, remove and rename as well.
    var admins: [String] = []
    /// Its picture's hash (`groupPhotoHash`); "" = none.
    var photo: String = ""
    /// Circles its admins added to the top of the chat (after Chat, Announcements, Upcoming…).
    var circles: [GroupCircle] = []

    /// Its transcript key in the message store (a person's key is their identity pub).
    var key: String { "g:\(id)" }
    /// The circles its admins added (not the built-in ones they changed).
    var added: [GroupCircle] { circles.filter { isAddedCircle($0.id) } }
    /// `id` as its admins left it: an added circle, or a built-in one they changed; nil = as it comes.
    func circle(_ id: String) -> GroupCircle? { circles.first { $0.id == id } }

    /// The owner, or a member made an admin.
    func isAdmin(_ identityPub: String) -> Bool {
        !identityPub.isEmpty && (identityPub == admin || admins.contains(identityPub))
    }

    func has(_ identityPub: String) -> Bool { members.contains { $0.identityPub == identityPub } }
    func member(_ identityPub: String) -> GroupMember? { members.first { $0.identityPub == identityPub } }

    func toDict() -> [String: Any] {
        ["id": id, "name": name, "admin": admin, "version": NSNumber(value: version), "gone": gone,
         "members": membersArray(members), "admins": admins, "photo": photo, "circles": circlesArray(circles)]
    }

    static func from(_ d: [String: Any]) -> ChatGroup? {
        let id = d["id"] as? String ?? ""
        guard isGroupId(id), let members = membersFrom(d["members"]) else { return nil }
        let owner = d["admin"] as? String ?? ""
        return ChatGroup(id: id, name: d["name"] as? String ?? "Group", admin: owner,
                         version: (d["version"] as? NSNumber)?.int64Value ?? 0, members: members,
                         gone: (d["gone"] as? Bool) ?? false,
                         admins: adminsFrom(d["admins"], members, owner),
                         photo: (d["photo"] as? String).flatMap { isPhotoHash($0) ? $0 : nil } ?? "",
                         circles: circlesFrom(d["circles"]))
    }
}

/// The admins besides the owner in `any`: kept only if they are members, once each.
private func adminsFrom(_ any: Any?, _ members: [GroupMember], _ owner: String) -> [String] {
    guard let a = any as? [Any] else { return [] }
    var out: [String] = []
    for item in a.prefix(GROUP_MAX_MEMBERS) {
        guard let id = item as? String, !id.isEmpty, id != owner, !out.contains(id),
              members.contains(where: { $0.identityPub == id }) else { continue }
        out.append(id)
    }
    return out
}

private func membersArray(_ ms: [GroupMember]) -> [[String]] {
    ms.map { [$0.name, $0.identityPub, $0.devicePub] }
}

private func membersFrom(_ any: Any?) -> [GroupMember]? {
    guard let a = any as? [Any], !a.isEmpty, a.count <= GROUP_MAX_MEMBERS else { return nil }
    var out: [GroupMember] = []
    for item in a {
        guard let m = item as? [Any], m.count >= 3,
              let idp = m[1] as? String, let dp = m[2] as? String,
              !idp.isEmpty, !dp.isEmpty, idp.count <= 100, dp.count <= 100 else { return nil }
        if out.contains(where: { $0.identityPub == idp }) { continue }
        let name = cleanGroupText(m[0] as? String ?? "", 60)
        out.append(GroupMember(name: name.isEmpty ? "Member" : name, identityPub: idp, devicePub: dp))
    }
    return out
}

private func isGroupId(_ id: String) -> Bool {
    id.count == 32 && id.allSatisfy { ("0"..."9").contains($0) || ("a"..."f").contains($0) }
}

/// Names travel inside other people's messages: no control characters, bounded length.
func cleanGroupText(_ s: String, _ max: Int) -> String {
    var kept = String.UnicodeScalarView()
    kept.append(contentsOf: s.unicodeScalars.filter { !CharacterSet.controlCharacters.contains($0) })
    return String(String(kept).trimmingCharacters(in: .whitespacesAndNewlines).prefix(max))
}

func newGroupId() -> String {
    var b = [UInt8](repeating: 0, count: 16)
    _ = SecRandomCopyBytes(kSecRandomDefault, b.count, &b)
    return b.map { String(format: "%02x", $0) }.joined()
}

/// A version newer than `old`: the clock in milliseconds, but never going backwards.
func nextGroupVersion(_ old: Int64) -> Int64 {
    max(Int64(Date().timeIntervalSince1970 * 1000), old + 1)
}

enum GroupEnvelope {
    struct Parsed {
        let group: ChatGroup
        let event: String
        let body: String
        /// The sender named the group's picture ("ph"), so `group.photo` is theirs to give; a build
        /// from before group pictures does not.
        var photoSaid: Bool = false
        /// The picture itself, only when it is the one named.
        var photoBytes: Data? = nil
        /// The sender named the group's circles ("c"); a build from before circles does not.
        var circlesSaid: Bool = false
        /// The circle a post is for ("s"): `SEC_ANN`, an added circle's id, or `SEC_SOON`.
        var section: String = ""
        /// A post's key ("k"), and for an Upcoming notice when it opens ("at") and its circle ("f").
        var key: String = ""
        var opensAt: Int64 = 0
        var forSection: String = ""
        /// "c" names the built-in circles and the pictures too ("cv" 2); the first circles build's does not.
        var circlesFull: Bool = false
        /// Circle pictures that came along with a change ("cp"), by hash; only the ones named.
        var circlePhotos: [String: Data] = [:]
    }

    private static let events: Set<String> = ["msg", "new", "upd", "left"]

    /// `photo`: the picture's bytes, sent along with a change ("new", "upd"). `section`: the circle a
    /// post is for, with its `key`; an Upcoming notice also says when it opens (`at`) and for which
    /// circle (`forSection`).
    static func wrap(_ g: ChatGroup, _ event: String, _ body: String, photo: Data? = nil,
                     section: String = "", key: String = "", at: Int64 = 0, forSection: String = "",
                     circlePhotos: [String: Data] = [:]) -> String {
        var head: [String: Any] = ["g": g.id, "n": g.name, "a": g.admin, "v": NSNumber(value: g.version),
                                   "m": membersArray(g.members), "e": event, "ph": g.photo,
                                   "c": circlesArray(g.circles), "cv": NSNumber(value: 2)]
        if (event == "new" || event == "upd") && !circlePhotos.isEmpty {
            var cp: [String: String] = [:]
            for c in tidyCircles(g.circles) where !c.photo.isEmpty && cp[c.photo] == nil {
                if let b = circlePhotos[c.photo], b.count <= CIRCLE_PHOTO_MAX_BYTES { cp[c.photo] = b.base64EncodedString() }
            }
            if !cp.isEmpty { head["cp"] = cp }
        }
        if !section.isEmpty { head["s"] = section }
        if !key.isEmpty { head["k"] = key }
        if at > 0 { head["at"] = NSNumber(value: at) }
        if !forSection.isEmpty { head["f"] = forSection }
        if !g.admins.isEmpty { head["x"] = g.admins }
        if let photo, !g.photo.isEmpty, event == "new" || event == "upd", photo.count <= GROUP_PHOTO_MAX_BYTES {
            head["p"] = photo.base64EncodedString()
        }
        guard let data = try? JSONSerialization.data(withJSONObject: head),
              let json = String(data: data, encoding: .utf8) else { return body }
        return String(Character(groupStart)) + json + String(Character(groupEnd)) + body
    }

    static func parse(_ text: String) -> Parsed? {
        let scalars = text.unicodeScalars
        guard scalars.first == groupStart, let end = scalars.firstIndex(of: groupEnd) else { return nil }
        var headView = String.UnicodeScalarView()
        headView.append(contentsOf: scalars[scalars.index(after: scalars.startIndex)..<end])
        var bodyView = String.UnicodeScalarView()
        bodyView.append(contentsOf: scalars[scalars.index(after: end)...])
        guard let head = (try? JSONSerialization.jsonObject(with: Data(String(headView).utf8))) as? [String: Any] else { return nil }
        let id = head["g"] as? String ?? ""
        let event = head["e"] as? String ?? ""
        guard isGroupId(id), events.contains(event), let members = membersFrom(head["m"]) else { return nil }
        let name = cleanGroupText(head["n"] as? String ?? "", 80)
        let owner = head["a"] as? String ?? ""
        let photoSaid = head["ph"] != nil
        let photo = (head["ph"] as? String).flatMap { isPhotoHash($0) ? $0 : nil } ?? ""
        // the picture itself: kept only if it is the one named
        var bytes: Data? = nil
        if !photo.isEmpty, let p = head["p"] as? String, p.count <= GROUP_PHOTO_MAX_BYTES * 4 / 3 + 8,
           let d = Data(base64Encoded: p), d.count <= GROUP_PHOTO_MAX_BYTES, groupPhotoHash(d) == photo {
            bytes = d
        }
        let g = ChatGroup(id: id, name: name.isEmpty ? "Group" : name, admin: owner,
                          version: (head["v"] as? NSNumber)?.int64Value ?? 0, members: members,
                          admins: adminsFrom(head["x"], members, owner), photo: photo,
                          circles: circlesFrom(head["c"]))
        // the circles' pictures: each kept only if it is one a circle names
        var circlePhotos: [String: Data] = [:]
        if let cp = head["cp"] as? [String: Any] {
            for c in g.circles where !c.photo.isEmpty && circlePhotos[c.photo] == nil {
                guard let b64 = cp[c.photo] as? String, b64.count <= CIRCLE_PHOTO_MAX_BYTES * 4 / 3 + 8,
                      let b = Data(base64Encoded: b64), b.count <= CIRCLE_PHOTO_MAX_BYTES, groupPhotoHash(b) == c.photo else { continue }
                circlePhotos[c.photo] = b
            }
        }
        let s = head["s"] as? String ?? ""
        let section = (s == SEC_SOON || isSectionId(s)) ? s : ""
        let k = head["k"] as? String ?? ""
        let f = head["f"] as? String ?? ""
        return Parsed(group: g, event: event, body: String(bodyView), photoSaid: photoSaid, photoBytes: bytes,
                      circlesSaid: head["c"] != nil, section: section,
                      key: isHex(k, 16) ? k : "",
                      opensAt: section == SEC_SOON ? max(0, (head["at"] as? NSNumber)?.int64Value ?? 0) : 0,
                      forSection: isSectionId(f) ? f : "",
                      circlesFull: ((head["cv"] as? NSNumber)?.intValue ?? 0) >= 2,
                      circlePhotos: circlePhotos)
    }
}

enum GroupStore {
    private static let d = UserDefaults.standard

    static func all() -> [ChatGroup] {
        guard let s = d.string(forKey: "groups"),
              let a = (try? JSONSerialization.jsonObject(with: Data(s.utf8))) as? [[String: Any]] else { return [] }
        return a.compactMap(ChatGroup.from)
    }

    static func get(_ id: String) -> ChatGroup? { all().first { $0.id == id } }

    static func save(_ g: ChatGroup) {
        write(all().filter { $0.id != g.id } + [g])
    }

    /// Forget a group. Its id and version stay behind: copies of its old messages can still be on
    /// the relays, and must not bring it back. Only the admin adding me again (a newer list) does.
    static func remove(_ id: String) {
        if let g = get(id) { d.set(NSNumber(value: g.version), forKey: "group_deleted_\(id)") }
        write(all().filter { $0.id != id })
    }

    /// Where group pictures are kept: in Documents, so a backup takes them along.
    static var photoDir: URL {
        FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0].appendingPathComponent("group-photos")
    }
    static func photoURL(_ id: String) -> URL { photoDir.appendingPathComponent("\(id).jpg") }
    /// The group's picture on this phone, if it has it.
    static func photoBytes(_ g: ChatGroup) -> Data? {
        g.photo.isEmpty ? nil : try? Data(contentsOf: photoURL(g.id))
    }
    /// Keep `bytes` as `id`'s picture (nil = none).
    static func writePhoto(_ id: String, _ bytes: Data?) {
        let url = photoURL(id)
        if let bytes {
            try? FileManager.default.createDirectory(at: photoDir, withIntermediateDirectories: true)
            try? bytes.write(to: url, options: .atomic)
        } else {
            try? FileManager.default.removeItem(at: url)
        }
        GroupPhotoCache.shared.changed()
    }
    /// The picture file after `g` changed (it was `before`): `bytes` when they are the one `g` names;
    /// none when `g` has none; and an old one is not shown as the new one while the new one is on its way.
    static func syncPhoto(_ g: ChatGroup, before: String?, bytes: Data?) {
        if g.photo.isEmpty { if before != "" { writePhoto(g.id, nil) }; return }
        let current = try? Data(contentsOf: photoURL(g.id))
        if let bytes {
            if before != g.photo || current.map({ groupPhotoHash($0) != g.photo }) ?? true { writePhoto(g.id, bytes) }
            return
        }
        if before != g.photo, let current, groupPhotoHash(current) != g.photo { writePhoto(g.id, nil) }
    }

    /// A circle's picture on this phone (group `groupId`, picture `hash`).
    static func circlePhotoURL(_ groupId: String, _ hash: String) -> URL { photoDir.appendingPathComponent("\(groupId)-\(hash).jpg") }
    /// Keep `bytes` as the circle picture `hash` of group `groupId`.
    static func writeCirclePhoto(_ groupId: String, _ hash: String, _ bytes: Data) {
        let url = circlePhotoURL(groupId, hash)
        guard !hash.isEmpty, !FileManager.default.fileExists(atPath: url.path) else { return }
        try? FileManager.default.createDirectory(at: photoDir, withIntermediateDirectories: true)
        try? bytes.write(to: url, options: .atomic)
        GroupPhotoCache.shared.changed()
    }
    /// Every circle picture `g` names that this phone has: sent along with a change.
    static func circlePhotoBytes(_ g: ChatGroup) -> [String: Data] {
        var out: [String: Data] = [:]
        for c in g.circles where !c.photo.isEmpty {
            if let b = try? Data(contentsOf: circlePhotoURL(g.id, c.photo)) { out[c.photo] = b }
        }
        return out
    }
    /// After `g` changed: the circle pictures it names are kept (`bytes`: ones new here), the rest go.
    static func syncCirclePhotos(_ g: ChatGroup, _ bytes: [String: Data]) {
        let wanted = Set(g.circles.map { $0.photo }.filter { !$0.isEmpty })
        for h in wanted { if let b = bytes[h] { writeCirclePhoto(g.id, h, b) } }
        let files = (try? FileManager.default.contentsOfDirectory(atPath: photoDir.path)) ?? []
        var gone = false
        for name in files where name.hasPrefix("\(g.id)-") && name.hasSuffix(".jpg") {
            let h = String(name.dropFirst(g.id.count + 1).dropLast(4))
            if !wanted.contains(h) { try? FileManager.default.removeItem(at: photoDir.appendingPathComponent(name)); gone = true }
        }
        if gone { GroupPhotoCache.shared.changed() }
    }

    /// The version a deleted group had, or -1 if it was never deleted here.
    static func deletedAt(_ id: String) -> Int64 {
        (d.object(forKey: "group_deleted_\(id)") as? NSNumber)?.int64Value ?? -1
    }

    private static func write(_ list: [ChatGroup]) {
        if let data = try? JSONSerialization.data(withJSONObject: list.map { $0.toDict() }),
           let s = String(data: data, encoding: .utf8) {
            d.set(s, forKey: "groups")
        }
    }
}

/// What an incoming group message did: the group as it stands now, and the line to show. A post to
/// a circle: `section` (only an admin's), with its `key`; an Upcoming notice (`SEC_SOON`) also
/// `opensAt` and `forSection`.
struct GroupUpdate {
    let group: ChatGroup
    let line: String
    let system: Bool
    var section: String = ""
    var key: String = ""
    var opensAt: Int64 = 0
    var forSection: String = ""
}

/// The group after `who` left (or was removed). The owner leaving: the first admin left takes the
/// group over, or else the first member.
func withoutMember(_ g: ChatGroup, _ who: String) -> ChatGroup {
    var out = g
    let rest = g.members.filter { $0.identityPub != who }
    out.members = rest
    var admins = g.admins.filter { a in a != who && rest.contains { $0.identityPub == a } }
    if g.admin == who { out.admin = admins.first ?? rest.first?.identityPub ?? "" }
    admins.removeAll { $0 == out.admin }
    out.admins = admins
    return out
}

/// Apply a group message from `sender` (whose seal the chain and the signature already proved) to
/// what this phone knows. nil = drop it: not from a member, or a group I am not in.
func applyGroupEnvelope(_ env: GroupEnvelope.Parsed, sender: String, senderName: String, me: String) -> GroupUpdate? {
    let sent = env.group
    let known = GroupStore.get(sent.id)
    var g: ChatGroup
    if let known {
        g = known
        // A newer list from one of the admins this phone knows of. An admin who is not the owner
        // cannot take the group from its owner: their list must keep the owner, as the owner.
        let fromAdmin = known.isAdmin(sender) &&
            (sender == known.admin || (sent.admin == known.admin && sent.has(known.admin)))
        if fromAdmin && sent.version > known.version {
            // An admin's newer list: names, members, admins, and (on leaving) a new owner.
            g.name = sent.name
            g.admin = sent.admin
            g.version = sent.version
            g.members = sent.members
            g.admins = sent.admins
            g.gone = !sent.has(me)
            // a build from before group pictures says nothing of it: the picture stays
            if env.photoSaid { g.photo = sent.photo }
            // nor of circles: they stay
            if env.circlesSaid {
                if env.circlesFull {
                    g.circles = sent.circles
                } else {
                    // the first circles build names only the added ones: pictures and built-in ones stay
                    g.circles = tidyCircles(sent.added.map { s -> GroupCircle in
                        var s = s; s.photo = known.circle(s.id)?.photo ?? ""; return s
                    } + known.circles.filter { BUILTIN_CIRCLES.contains($0.id) })
                }
            }
        } else if !known.has(sender) {
            // Not in my list. Someone the admin added a moment ago (a newer list than mine, same
            // admin) is let through; anyone else, e.g. a removed member, is not.
            guard sent.version > known.version, sent.admin == known.admin, sent.has(sender) else { return nil }
        }
    } else {
        // First word of this group on this phone: it must name me, and the sender in it.
        guard sent.has(me), sent.has(sender) else { return nil }
        // A group I deleted comes back only with a newer list from an admin (added again).
        let deleted = GroupStore.deletedAt(sent.id)
        if deleted >= 0 && (sent.version <= deleted || !sent.isAdmin(sender)) { return nil }
        g = sent
    }
    if env.event == "left" && g.has(sender) { g = withoutMember(g, sender) }
    // Out of the group (left, or removed earlier): nothing more is shown, until the admin adds me
    // again. Being removed by THIS message is still shown, once.
    if g.gone && (known == nil || known?.gone == true) { return nil }
    GroupStore.syncPhoto(g, before: known?.photo, bytes: env.photoBytes)
    GroupStore.syncCirclePhotos(g, env.circlePhotos)
    GroupStore.save(g)
    let name = senderName.isEmpty ? "Someone" : senderName
    let line: String
    switch env.event {
    case "msg": line = env.body
    case "new": line = "\(name) created the group “\(g.name)”"
    case "left": line = "\(name) left"
    default:
        if known == nil { line = "\(name) added you" }
        else if known?.gone == false && g.gone { line = "\(name) removed you" }
        else if known?.gone == true && !g.gone { line = "\(name) added you" }
        else if let known, !known.isAdmin(me) && g.isAdmin(me) { line = "\(name) made you an admin" }
        else if let known, known.isAdmin(me) && !g.isAdmin(me) && g.has(me) { line = "\(name) dismissed you as admin" }
        else { line = "\(name) \(cleanGroupText(env.body, 200))" }
    }
    // A post to a circle counts from an admin only, and to a circle the group has; anyone else's is
    // an ordinary message in the chat.
    let s = env.section
    let section = (env.event == "msg" && !s.isEmpty && g.isAdmin(sender) &&
        (s == SEC_ANN || s == SEC_SOON || g.circles.contains { $0.id == s })) ? s : ""
    return GroupUpdate(group: g, line: line, system: env.event != "msg", section: section,
                       key: section.isEmpty ? "" : env.key,
                       opensAt: section == SEC_SOON ? env.opensAt : 0,
                       forSection: section == SEC_SOON ? env.forSection : "")
}

/// Everyone a group message goes to: the members but me.
func groupRecipients(_ g: ChatGroup, _ me: String) -> [GroupMember] {
    g.members.filter { $0.identityPub != me }
}

private func inChunks<T>(_ a: [T], _ n: Int) -> [[T]] {
    stride(from: 0, to: a.count, by: n).map { Array(a[$0..<min($0 + n, a.count)]) }
}

/// Seal `body` once for each member of `g` (plus `extra`, e.g. someone just removed, so they learn
/// it) and ship every copy. Returns the seal ids that went out.
func groupSendText(_ g: ChatGroup, me: String, seed: String, card: String, event: String, body: String,
                   fast: Bool = false, revealAt: Int64 = 0, destroyAt: Int64 = 0, slot: Int64 = 0,
                   keyFor: (GroupMember) -> String = { $0.devicePub },
                   extra: [GroupMember] = [], photo: Data? = nil,
                   section: String = "", key: String = "", at: Int64 = 0, forSection: String = "",
                   circlePhotos: [String: Data] = [:]) async -> [String] {
    let text = GroupEnvelope.wrap(g, event, body, photo: photo, section: section, key: key, at: at, forSection: forSection,
                                  circlePhotos: circlePhotos)
    var picked = Set<String>()
    let to = (groupRecipients(g, me) + extra).filter { $0.identityPub != me && picked.insert($0.identityPub).inserted }
    let keys = to.map { keyFor($0) }
    var ids: [String] = []
    for chunk in inChunks(keys, 4) {
        let got = await withTaskGroup(of: String?.self, returning: [String].self) { tg in
            for dp in chunk {
                tg.addTask {
                    let shipStr = SealCore.sealShippable(seed, card, dp, text, fast, revealAt, destroyAt, slot)
                    guard let ship = (try? JSONSerialization.jsonObject(with: Data(shipStr.utf8))) as? [String: Any],
                          (ship["ok"] as? Bool) == true else { return nil }
                    return await shipSeal(ship) ? (ship["seal_id"] as? String) : nil
                }
            }
            var out: [String] = []
            for await r in tg { if let r { out.append(r) } }
            return out
        }
        ids += got
    }
    print("Groups: group \(g.id.prefix(8)) \(event): \(ids.count)/\(to.count) sent")
    return ids
}

/// Send one photo or video to every member: `primary` (the first member's send, already being fed
/// by the photo resizer or the video shrinker) gives the finished file, which the other members'
/// sends then take as it is. Each member still gets their own sealed copy. Returns the finished
/// file (still on disk: the caller keeps its own copy and deletes it), the seal ids that went
/// out, and the file's type.
func groupSendMedia(_ g: ChatGroup, me: String, seed: String, card: String,
                    first: GroupMember, primary: PreSend, kind: String, caption: String,
                    makePreview: (URL) -> URL?, fast: Bool, revealAt: Int64, destroyAt: Int64, slot: Int64,
                    keyFor: (GroupMember) -> String = { $0.devicePub },
                    section: String = "", key: String = "") async -> (URL?, [String], String) {
    guard let src = await primary.awaitSource() else {
        await primary.cancel()
        return (nil, [], "")
    }
    let mime = await primary.mime
    let preview = makePreview(src)
    let others = groupRecipients(g, me).filter { $0.identityPub != first.identityPub }
    var sends: [PreSend] = [primary]
    for m in others {
        let p = PreSend(peerDevicePub: keyFor(m), myIdentitySeed: seed)
        await p.start()
        if await p.ok {
            await p.attach(src, mime: mime)
            await p.sourceReady()
        }
        sends.append(p)
    }
    let wrapped = GroupEnvelope.wrap(g, "msg", caption, section: section, key: key)
    let previewPath = preview?.path ?? ""
    var ids: [String] = []
    for chunk in inChunks(sends, 3) {
        let got = await withTaskGroup(of: String?.self, returning: [String].self) { tg in
            for p in chunk {
                tg.addTask {
                    guard await p.ok else { return nil }
                    let sealed = await p.finish(myCard: card, kind: kind, caption: wrapped, previewPath: previewPath,
                                                fast: fast, revealAt: revealAt, destroyAt: destroyAt, slot: slot)
                    return sealed?["seal_id"] as? String
                }
            }
            var out: [String] = []
            for await r in tg { if let r { out.append(r) } }
            return out
        }
        ids += got
    }
    if let preview { try? FileManager.default.removeItem(at: preview) }
    print("Groups: group \(g.id.prefix(8)) \(kind): \(ids.count)/\(sends.count) sent")
    return (src, ids, mime)
}

/// Decoded group pictures, by group, and a counter that goes up when one is written or taken off,
/// so every group picture on screen draws again.
final class GroupPhotoCache: ObservableObject {
    static let shared = GroupPhotoCache()
    @Published private(set) var stamp = 0
    private var images: [String: (Date, UIImage)] = [:]
    private let lock = NSLock()

    func changed() {
        lock.lock(); images.removeAll(); lock.unlock()
        if Thread.isMainThread { stamp += 1 } else { DispatchQueue.main.async { self.stamp += 1 } }
    }

    /// A circle's picture (Circles.swift), kept by group and picture hash.
    func circleImage(_ groupId: String, _ hash: String) -> UIImage? {
        guard !groupId.isEmpty, !hash.isEmpty else { return nil }
        let key = "\(groupId)-\(hash)"
        lock.lock(); defer { lock.unlock() }
        if let hit = images[key] { return hit.1 }
        guard let img = UIImage(contentsOfFile: GroupStore.circlePhotoURL(groupId, hash).path) else { return nil }
        images[key] = (Date.distantPast, img)
        return img
    }

    func image(_ groupId: String) -> UIImage? {
        guard !groupId.isEmpty else { return nil }
        let url = GroupStore.photoURL(groupId)
        guard let when = (try? FileManager.default.attributesOfItem(atPath: url.path))?[.modificationDate] as? Date else { return nil }
        lock.lock(); defer { lock.unlock() }
        if let hit = images[groupId], hit.0 == when { return hit.1 }
        guard let img = UIImage(contentsOfFile: url.path) else { return nil }
        images[groupId] = (when, img)
        return img
    }
}

/// A picked photo made into a circle's picture (Circles.swift): as a group picture, but 160 px.
func circlePhotoFrom(_ data: Data) -> Data? {
    groupPhotoFrom(data, target: 160, aim: 10 * 1024, limit: CIRCLE_PHOTO_MAX_BYTES)
}

/// A picked photo made into a group picture: upright, cut square from its middle, 320 px (`target`),
/// JPEG, small enough to ride inside the group's messages (`aim` if it can, never over `limit`).
/// nil = not a picture this phone can read.
func groupPhotoFrom(_ data: Data, target: CGFloat = 320, aim: Int = 40 * 1024, limit: Int = GROUP_PHOTO_MAX_BYTES) -> Data? {
    guard let img = UIImage(data: data), img.size.width > 0, img.size.height > 0 else { return nil }
    let side = min(img.size.width, img.size.height)
    let scale = target / side
    let fmt = UIGraphicsImageRendererFormat()
    fmt.scale = 1
    // draw(in:) honours the photo's orientation, so the result is upright
    let square = UIGraphicsImageRenderer(size: CGSize(width: target, height: target), format: fmt).image { _ in
        let w = img.size.width * scale, h = img.size.height * scale
        img.draw(in: CGRect(x: (target - w) / 2, y: (target - h) / 2, width: w, height: h))
    }
    var q: CGFloat = 0.85
    var out = square.jpegData(compressionQuality: q)
    while let o = out, o.count > aim, q >= 0.35 {
        q -= 0.1
        out = square.jpegData(compressionQuality: q)
    }
    guard let o = out, o.count <= limit else { return nil }
    return o
}
