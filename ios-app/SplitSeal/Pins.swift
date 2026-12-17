import CryptoKit
import Foundation

// ─────────────── pinned messages (owner 2026-12-15: "pin the message and for how long, same as WhatsApp") ───────────────
// (mirror of android-app/.../Pins.kt: the same wire format, so pins go both ways between the apps)
//
// Anyone in a chat (both people in a 1:1, every member of a group) can pin a message for 24 hours, 7
// days or 30 days, and unpin it at any time. A chat has at most 3 pins: a fourth pushes out the oldest.
// The pins show in a bar under the chat's header (tap: go to the message; with several, each tap goes to
// the next), the message carries "Pinned", and the chat gets a line "Maya pinned a message". A pin ends
// by itself when its time is up.
//
// A pin travels as an ordinary sealed message to the others (to the person, or to each member of the
// group, as any group message does), its text a small JSON between two U+0012 marks:
//     U+0012 {"pin": ref, "u": until} U+0012      or      U+0012 {"unpin": ref} U+0012
// Each phone keeps a chat's pins itself (Store.pins), never showing the mark as a message.
//
// Which message: the phones don't share one id for it (a group member's copy is sealed for them alone,
// under its own seal id), so a pin names the message as the pinner's phone has it:
//     ref = {"a": who wrote it, "s": its seal id there, "h": a hash of its text (text messages),
//            "m": its type, "z": its size (photos, files), "t": when it came there (ms)}
// Each phone finds its own copy: the same seal id (a 1:1 chat: both phones have it), else the message
// by the same writer with the same text (or the same type and size), nearest in time.

/// At most this many pins in a chat (WhatsApp's 3): a new one pushes out the oldest.
let PIN_MAX = 3

/// How long a pin lasts, as WhatsApp offers it.
let PIN_DURATIONS: [(seconds: Int64, label: String)] = [(24 * 3600, "24 hours"), (7 * 24 * 3600, "7 days"), (30 * 24 * 3600, "30 days")]

private let PIN_MARK: Character = "\u{12}"

/// Which message a pin is on, as the pinner's phone has it (see above).
struct PinRef: Equatable {
    let author: String
    let seal: String
    let hash: String
    let mime: String
    let size: Int64
    let ts: Int64 // ms

    func dict() -> [String: Any] {
        ["a": author, "s": seal, "h": hash, "m": mime, "z": NSNumber(value: size), "t": NSNumber(value: ts)]
    }

    static func of(_ o: [String: Any]?) -> PinRef? {
        guard let o, let author = o["a"] as? String, !author.isEmpty else { return nil }
        func num(_ k: String) -> Int64 { (o[k] as? NSNumber)?.int64Value ?? 0 }
        return PinRef(author: String(author.prefix(128)), seal: String((o["s"] as? String ?? "").prefix(128)),
                      hash: String((o["h"] as? String ?? "").prefix(64)), mime: String((o["m"] as? String ?? "").prefix(100)),
                      size: max(0, num("z")), ts: num("t"))
    }
}

/// A pin in a chat: on `ref`, until `until` (unix seconds), put by `by` (identity) at `at` (ms).
struct Pin: Equatable {
    let ref: PinRef
    let until: Int64
    let by: String
    let at: Int64

    func dict() -> [String: Any] {
        ["r": ref.dict(), "u": NSNumber(value: until), "b": by, "at": NSNumber(value: at)]
    }

    static func of(_ o: [String: Any]?) -> Pin? {
        guard let o, let ref = PinRef.of(o["r"] as? [String: Any]) else { return nil }
        return Pin(ref: ref, until: (o["u"] as? NSNumber)?.int64Value ?? 0, by: o["b"] as? String ?? "",
                   at: (o["at"] as? NSNumber)?.int64Value ?? 0)
    }
}

/// A pin or an unpin, as it arrives.
struct PinOp {
    let pin: Bool
    let ref: PinRef
    let until: Int64
}

private func pinJSON(_ o: Any) -> String {
    (try? JSONSerialization.data(withJSONObject: o)).flatMap { String(data: $0, encoding: .utf8) } ?? "{}"
}

/// A pin or unpin as message text, and back.
enum PinMark {
    static func pin(_ ref: PinRef, until: Int64) -> String {
        String(PIN_MARK) + pinJSON(["pin": ref.dict(), "u": NSNumber(value: until)]) + String(PIN_MARK)
    }

    static func unpin(_ ref: PinRef) -> String {
        String(PIN_MARK) + pinJSON(["unpin": ref.dict()]) + String(PIN_MARK)
    }

    /// The pin or unpin this text is, or nil for an ordinary message.
    static func parse(_ text: String) -> PinOp? {
        guard text.count >= 3, text.first == PIN_MARK, text.last == PIN_MARK else { return nil }
        let inner = String(text.dropFirst().dropLast())
        guard let o = (try? JSONSerialization.jsonObject(with: Data(inner.utf8))) as? [String: Any] else { return nil }
        if let r = o["pin"] as? [String: Any] {
            guard let ref = PinRef.of(r) else { return nil }
            let until = (o["u"] as? NSNumber)?.int64Value ?? 0
            return until > 0 ? PinOp(pin: true, ref: ref, until: until) : nil
        }
        return PinRef.of(o["unpin"] as? [String: Any]).map { PinOp(pin: false, ref: $0, until: 0) }
    }
}

func pinsJSON(_ pins: [Pin]) -> String { pinJSON(pins.map { $0.dict() }) }

func pinsOf(_ s: String?) -> [Pin] {
    guard let s, let a = (try? JSONSerialization.jsonObject(with: Data(s.utf8))) as? [[String: Any]] else { return [] }
    return a.compactMap { Pin.of($0) }
}

/// A message as pins see it: its id in the transcript (its seal id), its writer, and what tells it apart.
struct PinTarget {
    let id: String
    let author: String
    let hash: String
    let mime: String
    let size: Int64
    let ts: Int64 // ms

    func ref() -> PinRef { PinRef(author: author, seal: id, hash: hash, mime: mime, size: size, ts: ts) }
}

func pinHash(_ text: String) -> String {
    SHA256.hash(data: Data(text.utf8)).prefix(8).map { String(format: "%02x", $0) }.joined()
}

/// The messages of a transcript (Store.thread) that can be pinned. `key` is the chat's key (a person's
/// identity, or "g:<id>" for a group), `me` my identity.
func pinTargets(_ thread: [[String: Any]], key: String, me: String) -> [PinTarget] {
    var out: [PinTarget] = []
    for o in thread {
        // a deleted message (Edits.swift) is pinned, reacted to and replied to no more
        if (o["sys"] as? Bool) == true || (o["deleted"] as? Bool) == true { continue }
        guard let id = o["id"] as? String, !id.isEmpty else { continue }
        let incoming = (o["incoming"] as? Bool) ?? false
        let author = !incoming ? me : (key.hasPrefix("g:") ? (o["from"] as? String ?? "") : key)
        // the transcript keeps seconds here; a pin speaks milliseconds (as Android's does)
        let ts = Int64(((o["ts"] as? NSNumber)?.doubleValue ?? 0) * 1000)
        let media = o["media"] as? String ?? ""
        if media.isEmpty {
            // an edited message is still known by its first words (Edits.swift keeps their hash in "h")
            let h = (o["h"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? pinHash(o["text"] as? String ?? "")
            out.append(PinTarget(id: id, author: author, hash: h, mime: "", size: 0, ts: ts))
        } else {
            let size = ((try? FileManager.default.attributesOfItem(atPath: media)[.size]) as? NSNumber)?.int64Value ?? 0
            out.append(PinTarget(id: id, author: author, hash: "", mime: o["mime"] as? String ?? "", size: size, ts: ts))
        }
    }
    return out
}

/// The message a pin is on, on this phone (its id), or nil if this phone doesn't have it.
func resolvePin(_ ref: PinRef, _ targets: [PinTarget]) -> String? {
    // the same seal: the same message (in a 1:1 chat both phones know it by it)
    if !ref.seal.isEmpty, let t = targets.first(where: { $0.id == ref.seal }) { return t.id }
    let kind = ref.mime.split(separator: "/").first.map(String.init) ?? ""
    let same = targets.filter {
        $0.author == ref.author && (ref.hash.isEmpty
            ? ($0.hash.isEmpty && ($0.mime.split(separator: "/").first.map(String.init) ?? "") == kind)
            : $0.hash == ref.hash)
    }
    if same.isEmpty { return nil }
    let sized = ref.size > 0 ? same.filter { $0.size == ref.size } : []
    let pool = sized.isEmpty ? same : sized
    return pool.min(by: { abs($0.ts - ref.ts) < abs($1.ts - ref.ts) })?.id
}

/// A chat's pins after `op` from `by`: those whose time is up go, a message is pinned once, and at most
/// PIN_MAX stay (a new one pushes out the oldest). A pin on a message this phone doesn't have (yet) is
/// kept: it shows once the message is here.
func pinsAfter(_ pins: [Pin], _ op: PinOp, by: String, targets: [PinTarget], nowMs: Int64) -> [Pin] {
    let nowS = nowMs / 1000
    let target = resolvePin(op.ref, targets)
    let kept = pins.filter { p in
        p.until > nowS && !(target != nil ? resolvePin(p.ref, targets) == target : p.ref == op.ref)
    }
    guard op.pin else { return kept }
    return Array((kept + [Pin(ref: op.ref, until: op.until, by: by, at: nowMs)]).sorted { $0.at < $1.at }.suffix(PIN_MAX))
}
