import Foundation
import Security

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
*/

let GROUP_MAX_MEMBERS = 50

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

    /// Its transcript key in the message store (a person's key is their identity pub).
    var key: String { "g:\(id)" }

    /// The owner, or a member made an admin.
    func isAdmin(_ identityPub: String) -> Bool {
        !identityPub.isEmpty && (identityPub == admin || admins.contains(identityPub))
    }

    func has(_ identityPub: String) -> Bool { members.contains { $0.identityPub == identityPub } }
    func member(_ identityPub: String) -> GroupMember? { members.first { $0.identityPub == identityPub } }

    func toDict() -> [String: Any] {
        ["id": id, "name": name, "admin": admin, "version": NSNumber(value: version), "gone": gone,
         "members": membersArray(members), "admins": admins]
    }

    static func from(_ d: [String: Any]) -> ChatGroup? {
        let id = d["id"] as? String ?? ""
        guard isGroupId(id), let members = membersFrom(d["members"]) else { return nil }
        let owner = d["admin"] as? String ?? ""
        return ChatGroup(id: id, name: d["name"] as? String ?? "Group", admin: owner,
                         version: (d["version"] as? NSNumber)?.int64Value ?? 0, members: members,
                         gone: (d["gone"] as? Bool) ?? false,
                         admins: adminsFrom(d["admins"], members, owner))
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
    }

    private static let events: Set<String> = ["msg", "new", "upd", "left"]

    static func wrap(_ g: ChatGroup, _ event: String, _ body: String) -> String {
        var head: [String: Any] = ["g": g.id, "n": g.name, "a": g.admin, "v": NSNumber(value: g.version),
                                   "m": membersArray(g.members), "e": event]
        if !g.admins.isEmpty { head["x"] = g.admins }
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
        let g = ChatGroup(id: id, name: name.isEmpty ? "Group" : name, admin: owner,
                          version: (head["v"] as? NSNumber)?.int64Value ?? 0, members: members,
                          admins: adminsFrom(head["x"], members, owner))
        return Parsed(group: g, event: event, body: String(bodyView))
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

/// What an incoming group message did: the group as it stands now, and the line to show.
struct GroupUpdate {
    let group: ChatGroup
    let line: String
    let system: Bool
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
    return GroupUpdate(group: g, line: line, system: env.event != "msg")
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
                   extra: [GroupMember] = []) async -> [String] {
    let text = GroupEnvelope.wrap(g, event, body)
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
                    keyFor: (GroupMember) -> String = { $0.devicePub }) async -> (URL?, [String], String) {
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
    let wrapped = GroupEnvelope.wrap(g, "msg", caption)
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
