import Foundation
import SwiftUI
import UserNotifications

// ─────────────── editing a message, and deleting it for everyone (owner's order 2026-12-17, item 3; as WhatsApp) ───────────────
// (mirror of android-app/.../Edits.kt: the same wire format, so edits and deletes go both ways between the apps)
//
// Press and hold a message:
//   Edit    one of my texts, for 15 minutes after it went: the message box takes its words, Send
//           puts the new words in its place, here and on the other phones, marked "Edited".
//   Delete  any message: "Delete for me" takes it off this phone only; "Delete for everyone" (mine,
//           for 60 hours after it went) leaves "This message was deleted" in its place on every
//           phone, its words and its photo or file gone, its pins and reactions too.
//
// Both travel as pins and reactions do (Pins.swift, Respond.swift): an ordinary sealed message to the
// others, its text a small JSON between two U+0012 marks, naming the message the way a pin does:
//     U+0012 {"edit": ref, "x": "the new words"} U+0012
//     U+0012 {"del": ref} U+0012
// A phone takes one only from the message's own writer (the seal says who sent the note).
//
// Kept (Store.thread): an edited message has its new words in "text" (a reply's head kept in
// front) and "edited_at"; the hash of its FIRST words stays in "h", as pins, reactions and replies
// find a message by it (Pins.swift). A deleted one keeps its id, side and time, "deleted": true, and
// what it was known by in "was" (a PinRef: a reply quoting it then says "Deleted message"); its
// words and its file are gone, and so are the words a reply quoting it carried. Neither leaves the
// old words anywhere on the phone (the opened-seal log's copy is cleared too, and its notification
// taken away).
// A note for a message not on this phone yet (a timelocked one still shut) waits
// ("pending_changes_<chat>") and is applied the moment the message comes, so it never shows.
// An app older than this shows the note as an odd message.

/// How long after sending a text can be edited (WhatsApp's 15 minutes), in seconds.
let EDIT_WINDOW_SECS: Double = 15 * 60

/// How long after sending a message can be deleted for everyone (WhatsApp's 60 hours), in seconds.
let DELETE_WINDOW_SECS: Double = 60 * 3600

private let CHANGE_MARK: Character = "\u{12}"

/// The longest new text taken.
private let EDIT_MAX = 20_000

/// Notes waiting for their message: at most this many in a chat, for at most this long (ms).
private let PENDING_KEPT = 200
private let PENDING_MS: Int64 = 30 * 24 * 3600 * 1000

private func editsJSON(_ o: Any) -> String {
    (try? JSONSerialization.data(withJSONObject: o)).flatMap { String(data: $0, encoding: .utf8) } ?? "{}"
}

/// An edit (new words `text`) or a delete, on `ref`.
struct ChangeOp {
    let ref: PinRef
    let delete: Bool
    var text: String = ""
}

enum ChangeMark {
    static func edit(_ ref: PinRef, _ text: String) -> String {
        String(CHANGE_MARK) + editsJSON(["edit": ref.dict(), "x": text]) + String(CHANGE_MARK)
    }

    static func delete(_ ref: PinRef) -> String {
        String(CHANGE_MARK) + editsJSON(["del": ref.dict()]) + String(CHANGE_MARK)
    }

    /// The edit or delete this text is, or nil for anything else.
    static func parse(_ text: String) -> ChangeOp? {
        guard text.count >= 3, text.first == CHANGE_MARK, text.last == CHANGE_MARK else { return nil }
        let inner = String(text.dropFirst().dropLast())
        guard let o = (try? JSONSerialization.jsonObject(with: Data(inner.utf8))) as? [String: Any] else { return nil }
        if let ref = PinRef.of(o["del"] as? [String: Any]) { return ChangeOp(ref: ref, delete: true) }
        guard let ref = PinRef.of(o["edit"] as? [String: Any]) else { return nil }
        let x = String((o["x"] as? String ?? "").prefix(EDIT_MAX))
        return x.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? nil : ChangeOp(ref: ref, delete: false, text: x)
    }
}

/// A stored message takes new `words` (a reply's head stays in front); it keeps being known by its first words' hash.
func markEdited(_ o: inout [String: Any], _ words: String, at: Double) {
    let text = o["text"] as? String ?? ""
    if o["h"] == nil { o["h"] = pinHash(text) }
    o["text"] = ReplyMark.wrap(ReplyMark.split(text).0, words)
    o["edited_at"] = at
}

/// A reply quoting a message now deleted: the quoted words come out of it (it still says whom it
/// answered, and shows "Deleted message"); it keeps being known by its own first words' hash.
func unquote(_ o: inout [String: Any]) {
    let text = o["text"] as? String ?? ""
    let (head, body) = ReplyMark.split(text)
    guard let head, !head.snippet.isEmpty else { return }
    if o["h"] == nil { o["h"] = pinHash(text) }
    let bare = ReplyHead(ref: head.ref, name: head.name, snippet: "", kind: "", forwarded: head.forwarded, whereFrom: head.whereFrom)
    o["text"] = ReplyMark.wrap(bare, body)
}

/// A stored message becomes "deleted": what it said and showed goes, what it was known by stays in "was".
func tombstone(_ o: inout [String: Any], was: PinRef) {
    o["deleted"] = true
    o["was"] = was.dict()
    o["text"] = ""; o["media"] = ""; o["mime"] = ""
    o["file"] = false; o["seen"] = true; o["destroy_at"] = 0
    for k in ["h", "edited_at", "burn_after", "viewed"] { o.removeValue(forKey: k) }
}

/// The deleted messages of a transcript, as pins knew them (for a reply quoting one).
func deletedTargets(_ thread: [[String: Any]]) -> [PinTarget] {
    thread.compactMap { o -> PinTarget? in
        guard (o["deleted"] as? Bool) == true, let w = PinRef.of(o["was"] as? [String: Any]) else { return nil }
        return PinTarget(id: o["id"] as? String ?? "", author: w.author, hash: w.hash, mime: w.mime, size: w.size, ts: w.ts)
    }
}

/// What a reply's quote of a deleted message shows instead of its words.
let DELETED_QUOTE = "🚫 Deleted message"

/// Does a reply's `ref` name a message deleted here (`live`: the messages, `gone`: deleted ones)?
func quotesDeleted(_ ref: PinRef?, live: [PinTarget], gone: [PinTarget]) -> Bool {
    guard let ref, !gone.isEmpty, let id = resolvePin(ref, live + gone) else { return false }
    return gone.contains { $0.id == id }
}

/// A note that came before its message: `op` by `by`, at `at` (ms).
struct PendingChange {
    let op: ChangeOp
    let by: String
    let at: Int64

    func dict() -> [String: Any] {
        ["r": op.ref.dict(), "d": op.delete, "x": op.text, "b": by, "at": NSNumber(value: at)]
    }

    static func of(_ o: [String: Any]?) -> PendingChange? {
        guard let o, let ref = PinRef.of(o["r"] as? [String: Any]), let by = o["b"] as? String, !by.isEmpty else { return nil }
        return PendingChange(op: ChangeOp(ref: ref, delete: (o["d"] as? Bool) == true, text: String((o["x"] as? String ?? "").prefix(EDIT_MAX))),
                             by: by, at: (o["at"] as? NSNumber)?.int64Value ?? 0)
    }
}

func pendingChangesOf(_ s: String?) -> [PendingChange] {
    guard let s, let a = (try? JSONSerialization.jsonObject(with: Data(s.utf8))) as? [[String: Any]] else { return [] }
    return a.compactMap { PendingChange.of($0) }
}

/// Those still worth keeping, as stored text.
func pendingChangesJSON(_ list: [PendingChange], nowMs: Int64) -> String {
    editsJSON(Array(list.filter { nowMs - $0.at < PENDING_MS }.suffix(PENDING_KEPT)).map { $0.dict() })
}

// ── on this phone ──

extension Store {
    /// One stored message of a conversation, by its id; nil if it isn't there.
    static func threadMsg(_ peer: String, _ id: String) -> [String: Any]? {
        guard !peer.isEmpty, !id.isEmpty else { return nil }
        return thread(peer).first { ($0["id"] as? String) == id }
    }

    /// Change one stored message in place; false if it isn't there.
    @discardableResult
    static func changeThreadMsg(_ peer: String, _ id: String, _ change: (inout [String: Any]) -> Void) -> Bool {
        guard !peer.isEmpty, !id.isEmpty else { return false }
        var a = thread(peer)
        guard let i = a.firstIndex(where: { ($0["id"] as? String) == id }) else { return false }
        change(&a[i])
        if let out = try? JSONSerialization.data(withJSONObject: a), let s = String(data: out, encoding: .utf8) {
            UserDefaults.standard.set(s, forKey: "thread_\(peer)")
        }
        return true
    }

    /// Edits and deletes waiting for their message.
    static func pendingChanges(_ peer: String) -> [PendingChange] {
        pendingChangesOf(UserDefaults.standard.string(forKey: "pending_changes_\(peer)"))
    }

    static func savePendingChanges(_ peer: String, _ list: [PendingChange]) {
        if list.isEmpty { UserDefaults.standard.removeObject(forKey: "pending_changes_\(peer)") }
        else {
            UserDefaults.standard.set(pendingChangesJSON(list, nowMs: Int64(Date().timeIntervalSince1970 * 1000)),
                                      forKey: "pending_changes_\(peer)")
        }
    }

    static func hasPendingChanges(_ peer: String) -> Bool {
        UserDefaults.standard.object(forKey: "pending_changes_\(peer)") != nil
    }

    /// Delete a message's file from this phone, unless something else still shows it (another
    /// message, here or in another chat, or a group's folder) or it isn't the app's own.
    static func dropFile(_ path: String) {
        guard !path.isEmpty else { return }
        let home = URL(fileURLWithPath: NSHomeDirectory()).standardizedFileURL.path + "/"
        guard URL(fileURLWithPath: path).standardizedFileURL.path.hasPrefix(home) else { return }
        // the transcripts are JSON: a "/" may be stored as "\/"
        let escaped = path.replacingOccurrences(of: "/", with: "\\/")
        for (k, v) in UserDefaults.standard.dictionaryRepresentation() where k.hasPrefix("thread_") {
            if let s = v as? String, s.contains(path) || s.contains(escaped) { return }
        }
        if RoomFiles.has(path) { return }
        try? FileManager.default.removeItem(atPath: path)
    }

    /// The opened-seal log keeps each message's text: an edited or deleted one's goes.
    static func forgetInboxText(_ sealId: String) {
        guard !sealId.isEmpty else { return }
        let d = UserDefaults.standard
        for (k, v) in d.dictionaryRepresentation() where k.hasPrefix("inbox_") {
            guard let s = v as? String, s.contains(sealId),
                  var a = (try? JSONSerialization.jsonObject(with: Data(s.utf8))) as? [[String: Any]] else { continue }
            for i in a.indices where (a[i]["id"] as? String) == sealId { a[i]["text"] = "" }
            if let out = try? JSONSerialization.data(withJSONObject: a), let t = String(data: out, encoding: .utf8) { d.set(t, forKey: k) }
        }
    }

    /// A message deleted for everyone: its notification goes too (posted under its seal id).
    static func cancelNotification(_ sealId: String) {
        guard !sealId.isEmpty else { return }
        UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: [sealId])
        UNUserNotificationCenter.current().removePendingNotificationRequests(withIdentifiers: [sealId])
    }
}

/// An edit or a delete in chat `key` from `by` (me included). Only the message's own writer can
/// change it. One for a message not here yet waits for it. Returns the message's id when something changed.
@discardableResult
func applyChangeOp(_ key: String, _ op: ChangeOp, by: String, me: String) -> String? {
    let targets = pinTargets(Store.thread(key), key: key, me: me)
    guard let id = resolvePin(op.ref, targets), let target = targets.first(where: { $0.id == id }) else {
        // not here (yet): a timelocked message still shut, or one still on its way
        if by != me {
            Store.savePendingChanges(key, Store.pendingChanges(key) + [PendingChange(op: op, by: by, at: Int64(Date().timeIntervalSince1970 * 1000))])
        }
        return nil
    }
    if target.author != by {
        print("Edits: refused a change to \(target.id.prefix(12)): not its writer")
        return nil
    }
    if op.delete {
        deleteStored(key, target, targets)
        return target.id
    }
    if target.hash.isEmpty { return nil } // a photo or a file: only words are edited
    Store.changeThreadMsg(key, target.id) { markEdited(&$0, op.text, at: Date().timeIntervalSince1970) }
    Store.forgetInboxText(target.id)
    return target.id
}

/// A message deleted for everyone: its pins, reactions and file go, a gap stays in its place.
func deleteStored(_ key: String, _ target: PinTarget, _ targets: [PinTarget]) {
    Store.savePins(key, Store.pins(key).filter { resolvePin($0.ref, targets) != target.id })
    Store.saveReactions(key, Store.reactions(key).filter { resolvePin($0.ref, targets) != target.id })
    var file = ""
    Store.changeThreadMsg(key, target.id) { o in
        file = o["media"] as? String ?? ""
        tombstone(&o, was: target.ref())
    }
    Store.dropFile(file)
    Store.forgetInboxText(target.id)
    Store.cancelNotification(target.id)
    // replies quoting it: its words come out of their quotes too
    for o in Store.thread(key) {
        if (o["deleted"] as? Bool) == true || (o["sys"] as? Bool) == true || !((o["media"] as? String ?? "").isEmpty) { continue }
        guard let head = ReplyMark.split(o["text"] as? String ?? "").0, let ref = head.ref,
              !head.snippet.isEmpty, resolvePin(ref, targets) == target.id, let id = o["id"] as? String else { continue }
        Store.changeThreadMsg(key, id) { unquote(&$0) }
        Store.forgetInboxText(id)
    }
}

/// A message came: any edit or delete that was waiting for it now applies.
func applyPendingChanges(_ key: String) {
    let waiting = Store.pendingChanges(key)
    if waiting.isEmpty { return }
    // only someone else's message can have a change waiting: whose mine are doesn't matter here
    let targets = pinTargets(Store.thread(key), key: key, me: "")
    var left: [PendingChange] = []
    for w in waiting {
        guard let id = resolvePin(w.op.ref, targets), let target = targets.first(where: { $0.id == id }) else {
            left.append(w)
            continue
        }
        if target.author != w.by { continue } // not its writer: dropped
        if w.op.delete {
            deleteStored(key, target, targets)
        } else if !target.hash.isEmpty {
            Store.changeThreadMsg(key, target.id) { markEdited(&$0, w.op.text, at: Double(w.at) / 1000) }
            Store.forgetInboxText(target.id)
        }
    }
    Store.savePendingChanges(key, left)
}

// ── on the screen ──

extension Msg {
    /// This message as the store has it now (`o`): its new words if edited, a gap if deleted; nil if unchanged.
    func asStored(_ o: [String: Any]?) -> Msg? {
        guard let o else { return nil }
        var m = self
        if (o["deleted"] as? Bool) == true {
            if deleted { return nil }
            m.deleted = true; m.edited = false
            m.text = ""; m.kind = .text; m.mediaPath = ""; m.mediaMime = ""; m.quote = nil
            m.burnAfter = 0; m.destroyAt = 0; m.viewed = false
            m.revealAt = 0; m.justRevealed = false // no "opens in" under a gap
            return m
        }
        guard o["edited_at"] != nil else { return nil }
        let x = ReplyMark.body(o["text"] as? String ?? "")
        if edited && text == x { return nil }
        m.text = x; m.edited = true
        return m
    }
}

/// Over the message box while editing: what is being edited, and ✕ to stop.
struct EditingBar: View {
    let was: String
    let onClose: () -> Void
    var body: some View {
        HStack(spacing: 4) {
            HStack(spacing: 8) {
                Image(systemName: "pencil").font(.system(size: 14, weight: .semibold)).foregroundColor(.dvBlue)
                VStack(alignment: .leading, spacing: 1) {
                    Text("Edit message").font(.system(size: 13, weight: .semibold)).foregroundColor(.dvBlue).lineLimit(1)
                    Text(was).font(.system(size: 13)).foregroundColor(.dvSub).lineLimit(1)
                }
            }
            .padding(.leading, 14).padding(.trailing, 10).padding(.vertical, 6)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Color(hex: 0xF0F2F5))
            .overlay(alignment: .leading) { Rectangle().fill(Color.dvBlue).frame(width: 4) }
            .clipShape(RoundedRectangle(cornerRadius: 8))
            Button(action: onClose) {
                Image(systemName: "xmark").font(.system(size: 15, weight: .semibold)).foregroundColor(.dvSub)
                    .frame(width: 40, height: 40)
            }
            .accessibilityLabel("Stop editing")
        }
        .padding(.leading, 12).padding(.trailing, 4).padding(.top, 6).padding(.bottom, 2)
        .background(Color.white)
    }
}

/// In a deleted message's place.
struct DeletedContent: View {
    let incoming: Bool
    let time: String
    var body: some View {
        HStack(spacing: 6) {
            Image(systemName: "nosign").font(.system(size: 13)).foregroundColor(.dvSub)
            (Text(incoming ? "This message was deleted" : "You deleted this message").italic()
                .font(.system(size: 15)).foregroundColor(.dvSub)
             + Text("  ") + Text(time).font(.system(size: 11)).foregroundColor(.dvSub))
                .fixedSize(horizontal: false, vertical: true)
        }
    }
}
