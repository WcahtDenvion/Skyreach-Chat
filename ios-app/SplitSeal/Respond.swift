import Foundation
import SwiftUI

// ─────────────── answering a message (owner 2026-12-17: "in any chat it should have option to respond to message like this", WhatsApp's menu) ───────────────
// (mirror of android-app/.../Respond.kt: the same wire format, so reactions and replies go both ways)
//
// Press and hold a message: a row of reactions (👍 ❤️ 😂 😮 😢 🙏, + for more) over Reply, Reply
// privately and Message <name> (a group member's message), Copy, Forward and Pin.
//
// A REACTION travels like a pin (Pins.swift): an ordinary sealed message to the others, its text a
// small JSON between two U+0012 marks, naming the message the way a pin does (PinRef):
//     U+0012 {"react": ref, "e": "👍"} U+0012          ("e": "" takes my reaction away)
// Each phone keeps a chat's reactions itself (Store.reactions): one per person per message.
//
// A REPLY (and a FORWARDED message) is the message itself with a small head in front of its text,
// between two U+0013 marks, inside the seal:
//     U+0013 {"r": ref, "n": "Maya", "q": "what it said", "k": "photo"} U+0013 <the reply>
//     U+0013 {"f": 1} U+0013 <the forwarded text>
// The quote is a copy of a few words, so it shows even where the quoted message is gone. The head is
// kept in the stored text (pins and reactions match on that text) and taken off for showing.

/// The six offered at once (WhatsApp's).
let QUICK_REACTIONS = ["👍", "❤️", "😂", "😮", "😢", "🙏"]

/// Behind the +.
let MORE_REACTIONS = [
    "👍", "❤️", "😂", "😮", "😢", "🙏", "👏", "🔥",
    "🎉", "😍", "🥰", "😊", "😁", "🤣", "😅", "😉",
    "🤔", "😎", "😇", "🙌", "💪", "👌", "✌️", "🤝",
    "👀", "💯", "✅", "❌", "⭐", "💙", "💚", "💛",
    "😡", "😱", "😭", "🥺", "😴", "🤯", "🤗", "🙈",
    "🎂", "🍾", "☕", "🌹", "🚀", "⚡", "👎", "🤞",
]

private let NOTE_MARK: Character = "\u{12}"
private let HEAD_MARK: Character = "\u{13}"

/// How much of a quoted message travels in a reply.
private let SNIPPET_MAX = 160

/// At most this many reactions kept in one chat (the oldest go).
private let REACTIONS_KEPT = 2000

private func respondJSON(_ o: Any) -> String {
    (try? JSONSerialization.data(withJSONObject: o)).flatMap { String(data: $0, encoding: .utf8) } ?? "{}"
}

/// What a reply quotes (or that a message was forwarded): the head in front of its text.
struct ReplyHead: Equatable {
    /// The message answered (as pins name one); nil for a forwarded message.
    let ref: PinRef?
    /// Who wrote it, as the replier saw them (the phone showing it names them itself if it can).
    var name: String
    /// A few words of it, or what it is ("📷 Photo").
    let snippet: String
    /// "", "photo", "video", "voice" or "file".
    var kind: String = ""
    var forwarded: Bool = false
    /// A private reply to a group message: the group it was in ("board room").
    var whereFrom: String = ""

    func dict() -> [String: Any] {
        var o: [String: Any] = [:]
        if let ref { o["r"] = ref.dict() }
        if !name.isEmpty { o["n"] = String(name.prefix(80)) }
        if !snippet.isEmpty { o["q"] = String(snippet.prefix(SNIPPET_MAX)) }
        if !kind.isEmpty { o["k"] = kind }
        if forwarded { o["f"] = NSNumber(value: 1) }
        if !whereFrom.isEmpty { o["w"] = String(whereFrom.prefix(80)) }
        return o
    }

    /// It quotes a message (rather than only saying "Forwarded").
    var quotes: Bool { ref != nil || !snippet.isEmpty }

    static func of(_ o: [String: Any]) -> ReplyHead? {
        let h = ReplyHead(ref: PinRef.of(o["r"] as? [String: Any]),
                          name: String((o["n"] as? String ?? "").prefix(80)),
                          snippet: String((o["q"] as? String ?? "").prefix(SNIPPET_MAX)),
                          kind: String((o["k"] as? String ?? "").prefix(16)),
                          forwarded: (o["f"] as? NSNumber)?.intValue == 1,
                          whereFrom: String((o["w"] as? String ?? "").prefix(80)))
        return h.quotes || h.forwarded ? h : nil
    }
}

enum ReplyMark {
    static func wrap(_ h: ReplyHead?, _ text: String) -> String {
        guard let h else { return text }
        return String(HEAD_MARK) + respondJSON(h.dict()) + String(HEAD_MARK) + text
    }

    /// The head (if any) and the message without it.
    static func split(_ raw: String) -> (ReplyHead?, String) {
        guard raw.count >= 3, raw.first == HEAD_MARK else { return (nil, raw) }
        let rest = raw.dropFirst()
        guard let end = rest.firstIndex(of: HEAD_MARK) else { return (nil, raw) }
        guard let o = (try? JSONSerialization.jsonObject(with: Data(String(rest[..<end]).utf8))) as? [String: Any] else { return (nil, raw) }
        return (ReplyHead.of(o), String(rest[rest.index(after: end)...]))
    }

    /// The message without its head: what is shown, copied and notified.
    static func body(_ raw: String) -> String { split(raw).1 }
}

/// A reaction as it arrives: on `ref`, `emoji` ("" = taken away).
struct ReactOp {
    let ref: PinRef
    let emoji: String
}

enum ReactMark {
    static func note(_ ref: PinRef, _ emoji: String) -> String {
        String(NOTE_MARK) + respondJSON(["react": ref.dict(), "e": emoji]) + String(NOTE_MARK)
    }

    /// The reaction this text is, or nil for anything else.
    static func parse(_ text: String) -> ReactOp? {
        guard text.count >= 3, text.first == NOTE_MARK, text.last == NOTE_MARK else { return nil }
        let inner = String(text.dropFirst().dropLast())
        guard let o = (try? JSONSerialization.jsonObject(with: Data(inner.utf8))) as? [String: Any],
              let ref = PinRef.of(o["react"] as? [String: Any]) else { return nil }
        let e = o["e"] as? String ?? ""
        // an emoji, not words
        if e.utf16.count > 16 || e.unicodeScalars.contains(where: { $0 == "\n" || CharacterSet.alphanumerics.contains($0) }) { return nil }
        return ReactOp(ref: ref, emoji: e)
    }
}

/// A reaction in a chat: `by` (identity) put `emoji` on `ref` at `at` (ms).
struct Reaction: Equatable {
    let ref: PinRef
    let by: String
    let emoji: String
    let at: Int64

    func dict() -> [String: Any] { ["r": ref.dict(), "b": by, "e": emoji, "at": NSNumber(value: at)] }

    static func of(_ o: [String: Any]?) -> Reaction? {
        guard let o, let ref = PinRef.of(o["r"] as? [String: Any]), let e = o["e"] as? String, !e.isEmpty else { return nil }
        return Reaction(ref: ref, by: o["b"] as? String ?? "", emoji: e, at: (o["at"] as? NSNumber)?.int64Value ?? 0)
    }
}

func reactionsJSON(_ list: [Reaction]) -> String { respondJSON(list.map { $0.dict() }) }

func reactionsOf(_ s: String?) -> [Reaction] {
    guard let s, let a = (try? JSONSerialization.jsonObject(with: Data(s.utf8))) as? [[String: Any]] else { return [] }
    return a.compactMap { Reaction.of($0) }
}

/// A chat's reactions after `op` from `by`: one per person per message (a new one replaces theirs).
func reactionsAfter(_ list: [Reaction], _ op: ReactOp, by: String, targets: [PinTarget], nowMs: Int64) -> [Reaction] {
    let target = resolvePin(op.ref, targets)
    let kept = list.filter { r in
        !(r.by == by && (target != nil ? resolvePin(r.ref, targets) == target : r.ref == op.ref))
    }
    guard !op.emoji.isEmpty else { return kept }
    return Array((kept + [Reaction(ref: op.ref, by: by, emoji: op.emoji, at: nowMs)]).suffix(REACTIONS_KEPT))
}

/// Reactions by the message they are on, on this phone (its seal id).
func reactionsOn(_ list: [Reaction], _ targets: [PinTarget]) -> [String: [Reaction]] {
    var out: [String: [Reaction]] = [:]
    for r in list { if let id = resolvePin(r.ref, targets) { out[id, default: []].append(r) } }
    return out
}

/// A reaction in chat `key` by `by` (me included): onto the chat's reactions.
func applyReactOp(_ key: String, _ op: ReactOp, by: String, me: String) {
    let targets = pinTargets(Store.thread(key), key: key, me: me)
    Store.saveReactions(key, reactionsAfter(Store.reactions(key), op, by: by, targets: targets,
                                            nowMs: Int64(Date().timeIntervalSince1970 * 1000)))
}

/// Something to put in a chat that is about to open: a private reply, or a forwarded message.
enum Handoff {
    case reply(ReplyHead)
    /// Text (`path` empty), or a photo/video/file at `path`: `text` is then a photo's caption or the file's own name.
    case forward(text: String, path: String, mime: String, asFile: Bool)
}

/// Holds one `Handoff` for the chat with key `put`'s key, until that chat opens and takes it.
@MainActor enum ComposeHandoff {
    private static var held: (key: String, h: Handoff)?
    static func put(_ key: String, _ h: Handoff) { held = (key, h) }
    static func take(_ key: String) -> Handoff? {
        guard let held, held.key == key else { return nil }
        self.held = nil
        return held.h
    }
}

/// The name to show on a quote: "You" when the quoted message was mine, else the name this phone knows
/// its writer by (`nameOf`: contacts, group members), else the name the replier sent; a private reply
/// adds the group it came from.
func quoteName(_ h: ReplyHead, me: String, nameOf: (String) -> String? = { _ in nil }) -> String {
    let author = h.ref?.author ?? ""
    let who: String
    if !author.isEmpty && author == me { who = "You" }
    else if !author.isEmpty, let n = nameOf(author), !n.isEmpty { who = n }
    else { who = h.name.isEmpty ? "Message" : h.name }
    return h.whereFrom.isEmpty ? who : "\(who) · \(h.whereFrom)"
}

// ── on the screen ──

/// What a bubble needs to show a reply's quote: who I am, the names this phone knows, where a tap goes.
struct QuoteHooks {
    var me: String = ""
    var nameOf: (String) -> String? = { _ in nil }
    var onTap: (() -> Void)? = nil
}

/// Under a message: its reactions (up to three kinds, and how many in all). Tap: who reacted.
struct ReactionChips: View {
    let list: [Reaction]
    let onTap: () -> Void
    var body: some View {
        var kinds: [String] = []
        for r in list where !kinds.contains(r.emoji) { kinds.append(r.emoji) }
        return Button(action: onTap) {
            HStack(spacing: 1) {
                ForEach(Array(kinds.prefix(3)), id: \.self) { Text($0).font(.system(size: 14)) }
                if list.count > 1 {
                    Text("\(list.count)").font(.system(size: 12)).foregroundColor(.dvSub).padding(.leading, 3)
                }
            }
            .padding(.horizontal, 7).padding(.vertical, 2)
            .background(Color.white)
            .clipShape(Capsule())
            .overlay(Capsule().stroke(Color(hex: 0xE3E7EC), lineWidth: 1))
        }
        .buttonStyle(.plain)
        .accessibilityLabel("\(list.count) reactions")
    }
}

/// All the reactions behind the +, in rows of six.
struct MoreReactionsSheet: View {
    let mine: String?
    let onPick: (String) -> Void
    let onClose: () -> Void
    var body: some View {
        NavigationStack {
            ScrollView {
                LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 4), count: 6), spacing: 6) {
                    ForEach(MORE_REACTIONS, id: \.self) { e in
                        Button { onPick(e) } label: {
                            Text(e).font(.system(size: 30))
                                .frame(width: 48, height: 48)
                                .background(e == mine ? Color(hex: 0xE3E9EF) : Color.clear)
                                .clipShape(Circle())
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(16)
            }
            .navigationTitle("React")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Cancel", action: onClose) } }
        }
        .presentationDetents([.medium, .large])
    }
}

/// Who reacted, and with what; mine first, tap it to take it away.
struct ReactorsSheet: View {
    let list: [Reaction]
    let me: String
    let nameOf: (String) -> String
    let onRemoveMine: () -> Void
    let onClose: () -> Void
    var body: some View {
        let rows = list.sorted { a, b in (a.by == me ? 0 : 1, -a.at) < (b.by == me ? 0 : 1, -b.at) }
        return NavigationStack {
            List(rows.indices, id: \.self) { i in
                let r = rows[i]
                let mine = r.by == me
                let name = mine ? "You" : nameOf(r.by)
                Button { if mine { onRemoveMine() } } label: {
                    HStack(spacing: 12) {
                        Avatar(name, 38)
                        VStack(alignment: .leading, spacing: 1) {
                            Text(name).font(.system(size: 16)).foregroundColor(.dvInk).lineLimit(1)
                            if mine { Text("Tap to remove").font(.system(size: 12)).foregroundColor(.dvSub) }
                        }
                        Spacer()
                        Text(r.emoji).font(.system(size: 24))
                    }
                }
                .buttonStyle(.plain)
            }
            .listStyle(.plain)
            .navigationTitle(list.count == 1 ? "1 reaction" : "\(list.count) reactions")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Close", action: onClose) } }
        }
        .presentationDetents([.medium, .large])
    }
}

/// Inside a reply's bubble: the message it answers (tap: go to it), or "Forwarded".
struct QuoteBlock: View {
    let h: ReplyHead
    let me: String
    let incoming: Bool
    var nameOf: (String) -> String? = { _ in nil }
    var onTap: (() -> Void)? = nil
    var body: some View {
        if !h.quotes {
            HStack(spacing: 4) {
                Image(systemName: "arrowshape.turn.up.right.fill").font(.system(size: 11))
                Text("Forwarded").font(.system(size: 12)).italic()
            }
            .foregroundColor(.dvSub)
            .padding(.bottom, 2)
        } else {
            let name = quoteName(h, me: me, nameOf: nameOf)
            let mine = !me.isEmpty && h.ref?.author == me
            let tint = mine ? Color.dvBlue : avatarColor(name.components(separatedBy: " · ").first ?? name)
            // the coloured bar as an overlay: it takes the quote's whole height
            VStack(alignment: .leading, spacing: 1) {
                Text(name).font(.system(size: 13, weight: .semibold)).foregroundColor(tint).lineLimit(1)
                Text(h.snippet.isEmpty ? "Message" : h.snippet).font(.system(size: 13)).foregroundColor(.dvSub).lineLimit(2)
            }
            .padding(.leading, 12).padding(.trailing, 8).padding(.vertical, 5)
            .frame(minWidth: 120, alignment: .leading)
            .background(Color.black.opacity(incoming ? 0.05 : 0.07))
            .overlay(alignment: .leading) { Rectangle().fill(tint).frame(width: 4) }
            .clipShape(RoundedRectangle(cornerRadius: 8))
            .contentShape(Rectangle())
            .onTapGesture { onTap?() }
            .padding(.bottom, 3)
        }
    }
}

/// Over the message box while replying: who and what, and ✕ to stop.
struct ReplyingBar: View {
    let h: ReplyHead
    let me: String
    var nameOf: (String) -> String? = { _ in nil }
    let onClose: () -> Void
    var body: some View {
        HStack(spacing: 4) {
            VStack(alignment: .leading, spacing: 1) {
                Text("Replying to \(quoteName(h, me: me, nameOf: nameOf))")
                    .font(.system(size: 13, weight: .semibold)).foregroundColor(.dvBlue).lineLimit(1)
                Text(h.snippet.isEmpty ? "Message" : h.snippet).font(.system(size: 13)).foregroundColor(.dvSub).lineLimit(1)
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
            .accessibilityLabel("Stop replying")
        }
        .padding(.leading, 12).padding(.trailing, 4).padding(.top, 6).padding(.bottom, 2)
        .background(Color.white)
    }
}

/// Where to forward a message: my chats and groups.
struct ForwardSheet: View {
    let chats: [Chat]
    let onPick: (Chat) -> Void
    let onClose: () -> Void
    var body: some View {
        NavigationStack {
            Group {
                if chats.isEmpty {
                    Text("No other chats yet").foregroundColor(.dvSub).frame(maxWidth: .infinity, maxHeight: .infinity)
                } else {
                    List(chats) { c in
                        Button { onPick(c) } label: {
                            HStack(spacing: 12) {
                                if c.group.isEmpty {
                                    Avatar(c.name, 40)
                                } else {
                                    Circle().fill(Color(hex: 0xFDE2E4)).frame(width: 40, height: 40)
                                        .overlay(Image(systemName: "person.3.fill").font(.system(size: 15)).foregroundColor(Color(hex: 0xE8707E)))
                                }
                                Text(c.name).font(.system(size: 16)).foregroundColor(.dvInk).lineLimit(1)
                                Spacer()
                            }
                        }
                        .buttonStyle(.plain)
                    }
                    .listStyle(.plain)
                }
            }
            .navigationTitle("Forward to…")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Cancel", action: onClose) } }
        }
        .presentationDetents([.medium, .large])
    }
}
