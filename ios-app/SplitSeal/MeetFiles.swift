import AVFoundation
import CryptoKit
import Foundation
import SwiftUI
import UIKit

// ─────────────── photos, videos and files in a meeting's chat ───────────────
// (mirror of android-app/.../MeetFiles.kt)
//
// The meeting's chat runs over the node's data channel, which takes short messages only. A file goes
// the way the apps' other media go: sealed in pieces of up to 3 MB (seal-ffi live.rs, the same signed
// piece a live uses for what it shows: sealed under a key made from the meeting key, signed by the
// sender's identity), each piece on the relays' blob store (named by its content hash, kept there 30
// days), and the chat message, under the meeting key as always, names the pieces. Each phone fetches
// them, checks every piece was signed by the sender the node vouched for ("from") and is the piece
// named, in order, and opens them. The relays and the node see only ciphertext. Nothing changes on
// the node or the relays.

/// The most one file may be: everyone in the meeting downloads it.
let MEET_FILE_MAX_BYTES: Int64 = 50 * 1024 * 1024
/// One sealed piece (seal-ffi takes up to 4 MB; the relays 8 MB).
private let MEET_FILE_PIECE = 3 * 1024 * 1024
private let MEET_FILE_MAX_PIECES = 20
/// A photo goes out at most this size unless "full size" is on.
private let MEET_PHOTO_SIDE: CGFloat = 2048
/// The thumbnail inside the chat message: small, the message must stay under the node's limit.
private let MEET_THUMB_BYTES = 4_000

private func mfParse(_ s: String) -> [String: Any]? {
    (try? JSONSerialization.jsonObject(with: Data(s.utf8))) as? [String: Any]
}

private func isHex64(_ s: String) -> Bool {
    s.count == 64 && s.allSatisfy { ("0"..."9").contains($0) || ("a"..."f").contains($0) }
}

private func fileLength(_ url: URL) -> Int64 {
    ((try? FileManager.default.attributesOfItem(atPath: url.path)[.size]) as? NSNumber)?.int64Value ?? 0
}

/// A file in the meeting chat: what it is, its sealed pieces, and a small picture of it.
struct MeetFile: Equatable {
    let name: String
    let mime: String
    let size: Int64
    let pieces: [String]
    /// A tiny JPEG (base64) of a photo or a video's first frame; "" for other files.
    var thumb = ""
    var w = 0
    var h = 0

    var isImage: Bool { mime.hasPrefix("image/") }
    var isVideo: Bool { mime.hasPrefix("video/") }

    /// What it is, in a word (the chat line when there's no caption).
    func label() -> String { isImage ? "📷 Photo" : (isVideo ? "🎥 Video" : "📄 \(name)") }

    func dict() -> [String: Any] {
        ["n": name, "m": mime, "s": NSNumber(value: size), "p": pieces, "t": thumb, "w": w, "h": h]
    }

    static func from(_ d: [String: Any]) -> MeetFile? {
        guard let p = d["p"] as? [String], !p.isEmpty, p.count <= MEET_FILE_MAX_PIECES, p.allSatisfy(isHex64) else { return nil }
        let size = (d["s"] as? NSNumber)?.int64Value ?? 0
        guard size > 0, size <= MEET_FILE_MAX_BYTES else { return nil }
        let mime = String((d["m"] as? String ?? "").prefix(100))
        let w = (d["w"] as? NSNumber)?.intValue ?? 0
        let h = (d["h"] as? NSNumber)?.intValue ?? 0
        return MeetFile(name: safeFileName(d["n"] as? String ?? "file"), mime: mime.isEmpty ? "application/octet-stream" : mime,
                        size: size, pieces: p, thumb: String((d["t"] as? String ?? "").prefix(MEET_THUMB_BYTES * 2)),
                        w: min(max(w, 0), 20000), h: min(max(h, 0), 20000))
    }
}

/// The key a meeting's files are sealed under: made from the meeting key, never the key itself.
func meetFileKey(_ meetingKeyHex: String) -> String {
    var bytes = [UInt8]()
    let chars = Array(meetingKeyHex.utf8)
    var i = 0
    while i + 1 < chars.count {
        bytes.append(UInt8(String(bytes: chars[i..<i + 2], encoding: .ascii) ?? "", radix: 16) ?? 0)
        i += 2
    }
    var d = SHA256()
    d.update(data: Data("DSCP-2/meet-file".utf8))
    d.update(data: Data(bytes))
    return d.finalize().map { String(format: "%02x", $0) }.joined()
}

/// Where a meeting's files are kept on this phone.
func meetFileDir(_ room: String) -> URL {
    let d = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
        .appendingPathComponent("meet/\(room.prefix(16))", isDirectory: true)
    try? FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
    return d
}

/// A picked photo, video or file, copied in and ready to seal.
struct MeetOutgoing {
    let file: URL
    let mime: String
    let name: String
    let thumb: String
    let w: Int
    let h: Int
    func meta(_ pieces: [String]) -> MeetFile {
        MeetFile(name: name, mime: mime, size: fileLength(file), pieces: pieces, thumb: thumb, w: w, h: h)
    }
}

/// Copy a picked thing in. A photo goes out at most MEET_PHOTO_SIDE (upright) unless `fullSize`.
/// The ready file, or why not. Blocking: off the main thread.
func prepareMeetFile(_ src: URL, mime: String, name: String, room: String, fullSize: Bool) -> (MeetOutgoing?, String?) {
    let size = fileLength(src)
    if size <= 0 { return (nil, "It's empty") }
    if size > MEET_FILE_MAX_BYTES { return (nil, "It's \(sizeLabel(size)): a meeting takes \(sizeLabel(MEET_FILE_MAX_BYTES)) at most") }
    let dir = meetFileDir(room)
    let clean = safeFileName(name.isEmpty ? src.lastPathComponent : name)
    let out = dir.appendingPathComponent("out-\(UUID().uuidString)-\(clean)")
    do { try FileManager.default.copyItem(at: src, to: out) } catch { return (nil, "Couldn't open it") }
    if mime.hasPrefix("image/") {
        guard let img = UIImage(contentsOfFile: out.path) else { return (MeetOutgoing(file: out, mime: mime, name: clean, thumb: "", w: 0, h: 0), nil) }
        // drawn at the size it goes out at: upright, and the thumbnail and the shape come from it too
        let long = max(img.size.width, img.size.height)
        let scale = long > MEET_PHOTO_SIDE ? MEET_PHOTO_SIDE / long : 1
        let target = CGSize(width: max(1, (img.size.width * scale).rounded()), height: max(1, (img.size.height * scale).rounded()))
        let fmt = UIGraphicsImageRendererFormat()
        fmt.scale = 1
        let shown = UIGraphicsImageRenderer(size: target, format: fmt).image { _ in img.draw(in: CGRect(origin: .zero, size: target)) }
        var file = out
        var outMime = mime
        var outName = clean
        if !fullSize, let data = shown.jpegData(compressionQuality: 0.85) {
            let small = dir.appendingPathComponent("out-\(UUID().uuidString).jpg")
            if (try? data.write(to: small)) != nil {
                try? FileManager.default.removeItem(at: out)
                file = small
                outMime = "image/jpeg"
                outName = safeFileName((clean as NSString).deletingPathExtension + ".jpg")
            }
        }
        return (MeetOutgoing(file: file, mime: outMime, name: outName, thumb: thumbOf(shown), w: Int(target.width), h: Int(target.height)), nil)
    }
    if mime.hasPrefix("video/") {
        let gen = AVAssetImageGenerator(asset: AVURLAsset(url: out))
        gen.appliesPreferredTrackTransform = true
        if let cg = try? gen.copyCGImage(at: .zero, actualTime: nil) {
            let frame = UIImage(cgImage: cg)
            return (MeetOutgoing(file: out, mime: mime, name: clean, thumb: thumbOf(frame), w: cg.width, h: cg.height), nil)
        }
        return (MeetOutgoing(file: out, mime: mime, name: clean, thumb: "", w: 0, h: 0), nil)
    }
    return (MeetOutgoing(file: out, mime: mime, name: clean, thumb: "", w: 0, h: 0), nil)
}

/// A tiny JPEG of `img` for the chat message, under MEET_THUMB_BYTES.
private func thumbOf(_ img: UIImage) -> String {
    for side: CGFloat in [160, 120, 90] {
        let long = max(img.size.width, img.size.height)
        let scale = long > side ? side / long : 1
        let target = CGSize(width: max(1, (img.size.width * scale).rounded()), height: max(1, (img.size.height * scale).rounded()))
        let fmt = UIGraphicsImageRendererFormat()
        fmt.scale = 1
        let t = UIGraphicsImageRenderer(size: target, format: fmt).image { _ in img.draw(in: CGRect(origin: .zero, size: target)) }
        for q: CGFloat in [0.6, 0.45, 0.3] {
            if let d = t.jpegData(compressionQuality: q), d.count <= MEET_THUMB_BYTES { return d.base64EncodedString() }
        }
    }
    return ""
}

/// Seal `file` in pieces (signed by me, under `fileKey`) and put each on the relays. The piece names in
/// order, or nil if any didn't go.
func sealAndUploadMeetFile(_ file: URL, room: String, identitySeed: String, fileKey: String,
                           onProgress: (Double) -> Void) async -> [String]? {
    let total = fileLength(file)
    let count = Int((total + Int64(MEET_FILE_PIECE) - 1) / Int64(MEET_FILE_PIECE))
    guard count > 0, count <= MEET_FILE_MAX_PIECES, let h = try? FileHandle(forReadingFrom: file) else { return nil }
    defer { try? h.close() }
    let work = file.deletingLastPathComponent().appendingPathComponent("seal-\(UUID().uuidString)", isDirectory: true)
    try? FileManager.default.createDirectory(at: work, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: work) }
    var names: [String] = []
    var prev = ""
    for i in 0..<count {
        guard let data = try? h.read(upToCount: MEET_FILE_PIECE), !data.isEmpty else { return nil }
        let plain = work.appendingPathComponent("p\(i)")
        let sealed = work.appendingPathComponent("s\(i)")
        guard (try? data.write(to: plain)) != nil else { return nil }
        let r = mfParse(SealCore.liveSealSegment(identitySeed, room, 0, Int64(i), prev, fileKey, plain.path, sealed.path))
        try? FileManager.default.removeItem(at: plain)
        guard (r?["ok"] as? Bool) == true, let name = r?["name"] as? String else { return nil }
        guard await Pieces.upload(name, sealed) else { return nil }
        try? FileManager.default.removeItem(at: sealed)
        names.append(name)
        prev = name
        onProgress(Double(i + 1) / Double(count))
    }
    return names
}

/// Fetch `f`'s pieces, check each was signed by `from` and is the piece named (in order), open them
/// into `out`. True when the whole file is there.
func fetchMeetFile(_ f: MeetFile, room: String, from: String, fileKey: String, out: URL,
                   onProgress: (Double) -> Void) async -> Bool {
    let fm = FileManager.default
    let work = out.deletingLastPathComponent().appendingPathComponent("open-\(UUID().uuidString)", isDirectory: true)
    try? fm.createDirectory(at: work, withIntermediateDirectories: true)
    defer { try? fm.removeItem(at: work) }
    let part = URL(fileURLWithPath: out.path + ".part")
    try? fm.removeItem(at: part)
    guard fm.createFile(atPath: part.path, contents: nil), let w = try? FileHandle(forWritingTo: part) else { return false }
    var whole = false
    defer {
        try? w.close()
        if !whole { try? fm.removeItem(at: part) }
    }
    let keys = "{\"0\":\"\(fileKey)\"}"
    var prev = String(repeating: "0", count: 64)
    for (i, name) in f.pieces.enumerated() {
        guard await Pieces.fetchInto(work, name) else { return false }
        let sealed = work.appendingPathComponent(name)
        let plain = work.appendingPathComponent("p\(i)")
        let r = mfParse(SealCore.liveOpenSegment(room, from, keys, sealed.path, plain.path))
        try? fm.removeItem(at: sealed)
        guard (r?["ok"] as? Bool) == true, (r?["n"] as? NSNumber)?.int64Value == Int64(i),
              (r?["prev"] as? String) == prev, (r?["name"] as? String) == name,
              let data = try? Data(contentsOf: plain) else {
            try? fm.removeItem(at: plain)
            return false
        }
        w.write(data)
        try? fm.removeItem(at: plain)
        prev = name
        onProgress(Double(i + 1) / Double(f.pieces.count))
    }
    try? w.close()
    guard fileLength(part) == f.size else { return false }
    try? fm.removeItem(at: out)
    guard (try? fm.moveItem(at: part, to: out)) != nil else { return false }
    whole = true
    return true
}

/// The phone's camera app for one photo (the meeting's own camera pauses meanwhile).
struct MeetCameraShot: UIViewControllerRepresentable {
    let onDone: (UIImage?) -> Void

    func makeUIViewController(context: Context) -> UIImagePickerController {
        let p = UIImagePickerController()
        p.sourceType = .camera
        p.delegate = context.coordinator
        return p
    }

    func updateUIViewController(_ uiViewController: UIImagePickerController, context: Context) {}

    func makeCoordinator() -> Coordinator { Coordinator(onDone) }

    final class Coordinator: NSObject, UIImagePickerControllerDelegate, UINavigationControllerDelegate {
        let onDone: (UIImage?) -> Void
        init(_ onDone: @escaping (UIImage?) -> Void) { self.onDone = onDone }
        func imagePickerController(_ picker: UIImagePickerController, didFinishPickingMediaWithInfo info: [UIImagePickerController.InfoKey: Any]) {
            onDone(info[.originalImage] as? UIImage)
        }
        func imagePickerControllerDidCancel(_ picker: UIImagePickerController) { onDone(nil) }
    }
}
