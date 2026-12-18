import AVFoundation
import ImageIO
import Photos
import PhotosUI
import Security
import SwiftUI
import UniformTypeIdentifiers

// ─────────────── the live's folder: show a photo, a video or a file ───────────────
//
// Mirrors android-app/.../LiveShow.kt (same show frame, same sealed pieces: an iPhone and an
// Android phone show each other's things).
//
// While live, the streamer opens the folder on the right of the screen and picks something to
// show. Viewers see it big, with the live picture small in the corner; the streamer closes it to
// go back to just the picture. Each thing is shown either to look at only, or so viewers can
// save it (a file other than a photo or video is always shared that way: there is nothing to
// look at but its name).
//
// How it travels: the file is sealed under the live's key in pieces of up to 3 MB, each signed by
// the streamer exactly as a video segment is (seal-ffi live.rs, numbered from SHOW_N0 so a piece
// can't pass for a segment), stored on the relays and put on a piece list of its own, wiped with
// the others when the live ends. The "show" frame in every segment (LiveMedia.swift track 5) names
// the pieces; viewers fetch them, check each signature and that it is the piece named, and open
// them with the key they hold. In a live for friends someone kicked out can't open what is shown
// after: a thing shown again under a new key is sealed again. The live's fingerprint covers the
// show frames, so what was shown, and when, is part of the proof.

/// The most one thing in the folder may be: every viewer downloads it.
let SHOW_MAX_BYTES: Int64 = 50 * 1024 * 1024
/// One sealed piece (seal-ffi takes up to 4 MB a segment).
let SHOW_PIECE_BYTES = 3 * 1024 * 1024
/// A photo shown only is sent this size at most: the screen needs no more.
private let SHOW_IMAGE_SIDE: CGFloat = 2048
/// The relay piece list shown things go on: a part number no live reaches (600 parts = 5 hours).
let SHOW_PART = 1_000_000
/// Shown pieces' numbers: far above any segment's.
let SHOW_N0: Int64 = 1 << 40

enum ShowKind: String {
    case image, video, file

    static func of(_ s: String) -> ShowKind { ShowKind(rawValue: s) ?? .file }

    static func ofMime(_ mime: String) -> ShowKind {
        mime.hasPrefix("image/") ? .image : mime.hasPrefix("video/") ? .video : .file
    }
}

/// What a show frame says: the thing on screen, and its sealed pieces.
struct ShowMeta: Equatable {
    let id: String
    let kind: ShowKind
    let mime: String
    let name: String
    let size: Int64
    let save: Bool
    let pieces: [String]

    func frame() -> Data {
        let o: [String: Any] = ["show": [
            "id": id, "kind": kind.rawValue, "mime": mime, "file": name, "size": size, "save": save, "pieces": pieces,
        ] as [String: Any]]
        return (try? JSONSerialization.data(withJSONObject: o)) ?? Data()
    }

    /// A show frame from the stream (signed with its segment), or nil if it isn't a sound one.
    static func parse(_ data: Data) -> ShowMeta? {
        guard let top = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              let o = top["show"] as? [String: Any], let pieces = o["pieces"] as? [String],
              !pieces.isEmpty, pieces.count <= Int(SHOW_MAX_BYTES) / SHOW_PIECE_BYTES + 1,
              pieces.allSatisfy(isHex64) else { return nil }
        return ShowMeta(
            id: String((o["id"] as? String ?? "").prefix(32)), kind: .of(o["kind"] as? String ?? ""),
            mime: String((o["mime"] as? String ?? "").prefix(100)), name: cleanName(o["file"] as? String ?? ""),
            size: (o["size"] as? NSNumber)?.int64Value ?? 0, save: (o["save"] as? Bool) ?? false, pieces: pieces
        )
    }
}

private func isHex64(_ s: String) -> Bool {
    s.utf8.count == 64 && s.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
}

/// One thing in my live's folder: the file on this phone, and where it went sealed.
final class ShowItem: Identifiable, @unchecked Sendable {
    let id: String
    let kind: ShowKind
    let mime: String
    let name: String
    let size: Int64
    let save: Bool
    let local: URL
    private let lock = NSLock()
    private var piecesNow: [String] = []
    private var epochNow = -1

    init(id: String, kind: ShowKind, mime: String, name: String, size: Int64, save: Bool, local: URL) {
        self.id = id
        self.kind = kind
        self.mime = mime
        self.name = name
        self.size = size
        self.save = save
        self.local = local
    }

    /// Its sealed pieces on the relays, and the key epoch they're sealed under (-1: not sent yet).
    var pieces: [String] {
        get { lock.withLock { piecesNow } }
        set { lock.withLock { piecesNow = newValue } }
    }

    var epoch: Int {
        get { lock.withLock { epochNow } }
        set { lock.withLock { epochNow = newValue } }
    }

    func meta() -> ShowMeta { ShowMeta(id: id, kind: kind, mime: mime, name: name, size: size, save: save, pieces: pieces) }
}

/// What the streamer shows, on a viewer's phone: the file once it's here.
struct LiveShown: Equatable {
    let meta: ShowMeta
    var file: URL?
    var progress: Double = 0
    var failed = false
}

/// A file name from someone else: no folders, nothing odd, not too long.
func cleanName(_ s: String) -> String {
    let last = s.split(separator: "/").last.map(String.init) ?? s
    let base = last.split(separator: "\\").last.map(String.init) ?? last
    let bad = Set("<>:\"|?*")
    let kept = String(base.filter { !bad.contains($0) && ($0.unicodeScalars.first?.value ?? 0) >= 32 })
    let out = String(kept.trimmingCharacters(in: .whitespaces).prefix(80))
    return out.isEmpty ? "file" : out
}

func sizeText(_ n: Int64) -> String {
    if n >= 1024 * 1024 { return String(format: "%.1f MB", Double(n) / 1_048_576) }
    if n >= 1024 { return "\(n / 1024) KB" }
    return "\(n) bytes"
}

/// The name a shown file is kept under on a viewer's phone: its own, with an extension that says
/// what it is (a player or the Photos library needs one).
func shownFileName(_ m: ShowMeta) -> String {
    let n = cleanName(m.name)
    if !(n as NSString).pathExtension.isEmpty { return n }
    let ext = UTType(mimeType: m.mime)?.preferredFilenameExtension ?? (m.kind == .image ? "jpg" : m.kind == .video ? "mp4" : "bin")
    return "\(n).\(ext)"
}

struct ShowProblem: LocalizedError {
    let message: String
    init(_ message: String) { self.message = message }
    var errorDescription: String? { message }
}

private func randomShowId() -> String {
    var b = [UInt8](repeating: 0, count: 8)
    _ = SecRandomCopyBytes(kSecRandomDefault, b.count, &b)
    return b.map { String(format: "%02x", $0) }.joined()
}

private func fileSize(_ url: URL) -> Int64 {
    ((try? FileManager.default.attributesOfItem(atPath: url.path))?[.size] as? NSNumber)?.int64Value ?? -1
}

private var liveFolderDir: URL {
    FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0].appendingPathComponent("live-folder")
}

/// Something just picked, copied in (a temporary file of this app's), waiting for "show it how".
struct PickedForShow: Identifiable {
    let id = UUID()
    let src: URL
    let name: String
    let mime: String
    var kind: ShowKind { ShowKind.ofMime(mime) }
}

/// A photo or video from the picker, copied to a temporary file (a video as a FILE: a long clip
/// loaded as Data would sit in memory in full).
func pickedFromLibrary(_ item: PhotosPickerItem) async throws -> PickedForShow {
    let stamp = { () -> String in
        let f = DateFormatter()
        f.dateFormat = "yyyyMMdd-HHmmss"
        return f.string(from: Date())
    }()
    if item.supportedContentTypes.contains(where: { $0.conforms(to: .movie) }) {
        guard let movie = try await item.loadTransferable(type: PickedMovie.self) else { throw ShowProblem("Couldn't read that video") }
        let ext = movie.url.pathExtension.isEmpty ? "mov" : movie.url.pathExtension
        return PickedForShow(src: movie.url, name: "video-\(stamp).\(ext)", mime: VideoShrinker.mimeOf(movie.url))
    }
    guard let data = try await item.loadTransferable(type: Data.self), !data.isEmpty else { throw ShowProblem("Couldn't read that photo") }
    let type = item.supportedContentTypes.first { $0.conforms(to: .image) } ?? .jpeg
    let ext = type.preferredFilenameExtension ?? "jpg"
    let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("show-pick-\(UUID().uuidString).\(ext)")
    try data.write(to: tmp)
    return PickedForShow(src: tmp, name: "photo-\(stamp).\(ext)", mime: type.preferredMIMEType ?? "image/jpeg")
}

/// A file from the Files picker (security-scoped): copied to a temporary file of this app's.
func pickedFromFiles(_ url: URL) throws -> PickedForShow {
    let scoped = url.startAccessingSecurityScopedResource()
    defer { if scoped { url.stopAccessingSecurityScopedResource() } }
    let size = fileSize(url)
    if size > SHOW_MAX_BYTES { throw ShowProblem("It's \(sizeText(size)): a live can show \(sizeText(SHOW_MAX_BYTES)) at most") }
    let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("show-pick-\(UUID().uuidString)")
    try FileManager.default.copyItem(at: url, to: tmp)
    let mime = UTType(filenameExtension: url.pathExtension)?.preferredMIMEType ?? "application/octet-stream"
    return PickedForShow(src: tmp, name: url.lastPathComponent, mime: mime)
}

/// A picked photo, video or file, moved into the live's folder. A photo shown only goes out
/// smaller (and upright); one viewers may save goes out as it is. Off the main thread.
func prepareShowItem(_ p: PickedForShow, save: Bool) throws -> ShowItem {
    defer { try? FileManager.default.removeItem(at: p.src) }
    let size = fileSize(p.src)
    if size == 0 { throw ShowProblem("It's empty") }
    if size > SHOW_MAX_BYTES { throw ShowProblem("It's \(sizeText(size)): a live can show \(sizeText(SHOW_MAX_BYTES)) at most") }
    try FileManager.default.createDirectory(at: liveFolderDir, withIntermediateDirectories: true)
    let id = randomShowId()
    let kind = p.kind
    // Kept with an extension that says what it is: AVFoundation won't play a video without one.
    var ext = (cleanName(p.name) as NSString).pathExtension
    if ext.isEmpty { ext = UTType(mimeType: p.mime)?.preferredFilenameExtension ?? "" }
    if kind == .image && !save { ext = "jpg" }
    let local = liveFolderDir.appendingPathComponent(ext.isEmpty ? id : "\(id).\(ext)")
    if kind == .image && !save {
        guard let img = showImage(p.src, maxSide: SHOW_IMAGE_SIDE), let jpeg = img.jpegData(compressionQuality: 0.85) else {
            throw ShowProblem("Not a picture this phone can open")
        }
        try jpeg.write(to: local)
        let base = (cleanName(p.name) as NSString).deletingPathExtension
        return ShowItem(id: id, kind: .image, mime: "image/jpeg", name: "\(base).jpg", size: Int64(jpeg.count), save: false, local: local)
    }
    try FileManager.default.copyItem(at: p.src, to: local)
    // A file that isn't a photo or video has only its name to show: it's there to be saved.
    return ShowItem(id: id, kind: kind, mime: p.mime, name: cleanName(p.name), size: fileSize(local), save: save || kind == .file, local: local)
}

/// A photo at no more than `maxSide` pixels, upright (as the camera held it). Nil if it can't be opened.
func showImage(_ url: URL, maxSide: CGFloat) -> UIImage? {
    guard let src = CGImageSourceCreateWithURL(url as CFURL, nil) else { return nil }
    let opts: [CFString: Any] = [
        kCGImageSourceCreateThumbnailFromImageAlways: true,
        kCGImageSourceCreateThumbnailWithTransform: true, // EXIF: upright
        kCGImageSourceThumbnailMaxPixelSize: maxSide,
        kCGImageSourceShouldCacheImmediately: true,
    ]
    guard let cg = CGImageSourceCreateThumbnailAtIndex(src, 0, opts as CFDictionary) else { return nil }
    return UIImage(cgImage: cg)
}

/// A video's first picture, small, for the folder.
private func videoThumb(_ url: URL) async -> UIImage? {
    let gen = AVAssetImageGenerator(asset: AVURLAsset(url: url))
    gen.appliesPreferredTrackTransform = true
    gen.maximumSize = CGSize(width: 128, height: 128)
    guard let cg = try? await gen.image(at: .zero).image else { return nil }
    return UIImage(cgImage: cg)
}

/// Save a shown photo or video to the Photos library (add-only access). Nil, or why it couldn't.
func saveShownToPhotos(_ file: URL, _ m: ShowMeta) async -> String? {
    let status = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
    guard status == .authorized || status == .limited else { return "Saving needs access to add to your photos (Settings → SoonLoop → Photos)" }
    do {
        try await PHPhotoLibrary.shared().performChanges {
            let req = PHAssetCreationRequest.forAsset()
            let opts = PHAssetResourceCreationOptions()
            opts.originalFilename = m.name
            req.addResource(with: m.kind == .video ? .video : .photo, fileURL: file, options: opts)
        }
        return nil
    } catch {
        return "Couldn't save it: \(error.localizedDescription)"
    }
}

// ───────────────────────────── on screen ─────────────────────────────

private let showBack = Color(red: 0.043, green: 0.067, blue: 0.094)
private let showBlue = Color(red: 0.18, green: 0.55, blue: 0.94)

/// What's shown, filling the space behind the controls: a photo, a video (looping, sound off until
/// tapped on) or a file's name. `file` nil: still on its way.
struct ShownContentView: View {
    let kind: ShowKind
    let name: String
    let size: Int64
    let file: URL?
    let progress: Double
    let failed: Bool
    @State private var image: UIImage?
    @State private var muted = true

    init(kind: ShowKind, name: String, size: Int64, file: URL?, progress: Double = 1, failed: Bool = false) {
        self.kind = kind
        self.name = name
        self.size = size
        self.file = file
        self.progress = progress
        self.failed = failed
    }

    var body: some View {
        ZStack {
            showBack
            if failed {
                Text("Couldn't get \(name)").font(.system(size: 15)).foregroundColor(.white)
                    .multilineTextAlignment(.center).padding(24)
            } else if let file {
                switch kind {
                case .image:
                    if let image { Image(uiImage: image).resizable().scaledToFit() }
                case .video:
                    ZStack(alignment: .leading) {
                        LoopingVideo(url: file, muted: muted).id(file.path)
                        Button(action: { muted.toggle() }) {
                            Image(systemName: muted ? "speaker.slash.fill" : "speaker.wave.2.fill")
                                .font(.system(size: 17)).foregroundColor(.white)
                                .frame(width: 40, height: 40).background(Color.black.opacity(0.4)).clipShape(Circle())
                        }
                        .padding(.leading, 12)
                        .accessibilityLabel(muted ? "Sound on" : "Sound off")
                    }
                case .file:
                    VStack(spacing: 6) {
                        Image(systemName: "doc.fill").font(.system(size: 44)).foregroundColor(.white)
                        Text(name).font(.system(size: 16, weight: .semibold)).foregroundColor(.white)
                            .multilineTextAlignment(.center).lineLimit(3)
                        Text(sizeText(size)).font(.system(size: 13)).foregroundColor(.white.opacity(0.8))
                    }
                    .padding(.horizontal, 28).padding(.vertical, 22)
                    .background(Color.white.opacity(0.2)).clipShape(RoundedRectangle(cornerRadius: 16))
                    .padding(32)
                }
            } else {
                VStack(spacing: 12) {
                    ProgressView().tint(.white).scaleEffect(1.3)
                    Text("Loading \(name)" + (progress > 0 ? " · \(Int(progress * 100))%" : "…"))
                        .font(.system(size: 14)).foregroundColor(.white.opacity(0.8)).lineLimit(1).padding(.horizontal, 24)
                }
            }
        }
        .task(id: kind == .image ? file : nil) {
            guard kind == .image, let file else { return }
            image = await Task.detached { showImage(file, maxSide: SHOW_IMAGE_SIDE) }.value
        }
    }
}

/// A video file, playing on a loop.
private struct LoopingVideo: UIViewRepresentable {
    let url: URL
    let muted: Bool

    final class Surface: UIView {
        override class var layerClass: AnyClass { AVPlayerLayer.self }
        var player: AVQueuePlayer?
        var looper: AVPlayerLooper?
    }

    func makeUIView(context: Context) -> Surface {
        let v = Surface()
        let p = AVQueuePlayer()
        v.looper = AVPlayerLooper(player: p, templateItem: AVPlayerItem(url: url))
        if let layer = v.layer as? AVPlayerLayer {
            layer.player = p
            layer.videoGravity = .resizeAspect
        }
        p.isMuted = muted
        p.play()
        v.player = p
        return v
    }

    func updateUIView(_ v: Surface, context: Context) { v.player?.isMuted = muted }

    static func dismantleUIView(_ v: Surface, coordinator: ()) {
        v.looper?.disableLooping()
        v.player?.pause()
        v.player = nil
        v.looper = nil
    }
}

/// The folder button, on the right of my live.
struct LiveFolderButton: View {
    let count: Int
    let onOpen: () -> Void

    var body: some View {
        Button(action: onOpen) {
            Image(systemName: "folder.fill").font(.system(size: 20)).foregroundColor(.white)
                .frame(width: 48, height: 48).background(Color.black.opacity(0.6)).clipShape(Circle())
                .overlay(alignment: .topTrailing) {
                    if count > 0 {
                        Text("\(count)").font(.system(size: 11, weight: .bold)).foregroundColor(.white)
                            .padding(.horizontal, 6).padding(.vertical, 1).background(showBlue).clipShape(Capsule())
                    }
                }
        }
        .accessibilityLabel("Show something to viewers")
    }
}

/// The folder, open on the right: add a photo, video or file; tap one to show it; delete.
struct LiveFolderPanel: View {
    let items: [ShowItem]
    let showing: ShowItem?
    let sending: [String: Double]
    let busy: Bool
    let onAddMedia: () -> Void
    let onAddFile: () -> Void
    let onShow: (ShowItem) -> Void
    let onStop: () -> Void
    let onDelete: (ShowItem) -> Void
    let onClose: () -> Void
    /// A whiteboard or a note is on show now (LiveBoard.swift).
    var extraOn = false
    var onBoard: () -> Void = {}
    var onNote: () -> Void = {}

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack {
                Text("Show to viewers").font(.system(size: 17, weight: .semibold)).foregroundColor(.white)
                Spacer()
                Button(action: onClose) {
                    Image(systemName: "xmark").font(.system(size: 15, weight: .semibold)).foregroundColor(.white).frame(width: 32, height: 32)
                }
                .accessibilityLabel("Close the folder")
            }
            Text("They see it big, with you small in the corner.").font(.system(size: 12)).foregroundColor(.white.opacity(0.67))
            HStack(spacing: 8) {
                action("Gallery", "photo.on.rectangle", onAddMedia)
                action("File", "doc", onAddFile)
            }
            .padding(.top, 10)
            HStack(spacing: 8) {
                action("Whiteboard", "pencil.and.scribble", onBoard)
                action("Note", "note.text", onNote)
            }
            .padding(.top, 8)
            if busy {
                HStack(spacing: 8) {
                    ProgressView().tint(.white).scaleEffect(0.8)
                    Text("Getting it ready…").font(.system(size: 13)).foregroundColor(.white.opacity(0.8))
                }
                .padding(.top, 10)
            }
            if showing != nil || extraOn {
                Button(action: onStop) {
                    Text("Stop showing").font(.system(size: 14, weight: .semibold)).foregroundColor(.white)
                        .frame(maxWidth: .infinity).padding(.vertical, 9)
                        .background(Color(red: 0.89, green: 0.22, blue: 0.21)).clipShape(RoundedRectangle(cornerRadius: 12))
                }
                .padding(.top, 10)
            }
            if items.isEmpty {
                Text("Nothing in the folder yet.").font(.system(size: 13)).foregroundColor(.white.opacity(0.6))
                    .frame(maxWidth: .infinity).padding(.vertical, 14)
            } else {
                ScrollView {
                    VStack(spacing: 6) {
                        ForEach(items.reversed()) { item in row(item) }
                    }
                }
                .padding(.top, 8)
            }
        }
        .padding(14)
        .frame(width: 290)
        .frame(maxHeight: 470)
        .fixedSize(horizontal: false, vertical: true)
        .background(Color(red: 0.067, green: 0.094, blue: 0.153).opacity(0.94))
        .clipShape(RoundedRectangle(cornerRadius: 18))
    }

    private func action(_ title: String, _ icon: String, _ tap: @escaping () -> Void) -> some View {
        Button(action: tap) {
            HStack(spacing: 6) {
                Image(systemName: icon).font(.system(size: 14))
                Text(title).font(.system(size: 13, weight: .semibold)).lineLimit(1)
            }
            .foregroundColor(Color.dvInk)
            .frame(maxWidth: .infinity).padding(.vertical, 9)
            .background(Color.white).clipShape(RoundedRectangle(cornerRadius: 12))
        }
    }

    private func status(_ item: ShowItem, on: Bool, sent: Double?) -> String {
        if let sent { return "Sending · \(Int(sent * 100))%" }
        if on { return "Showing now" }
        return sizeText(item.size) + (item.save ? " · they can save it" : " · show only")
    }

    private func row(_ item: ShowItem) -> some View {
        let on = showing === item
        let sent = sending[item.id]
        let lit = on || sent != nil
        let tint: Color = lit ? Color(red: 0.49, green: 0.77, blue: 1) : Color.white.opacity(0.6)
        return HStack(spacing: 10) {
            FolderThumb(item: item)
            VStack(alignment: .leading, spacing: 1) {
                Text(item.name).font(.system(size: 14)).foregroundColor(.white).lineLimit(1)
                Text(status(item, on: on, sent: sent)).font(.system(size: 12)).foregroundColor(tint).lineLimit(1)
            }
            Spacer(minLength: 0)
            Button(action: { onDelete(item) }) {
                Image(systemName: "trash").font(.system(size: 15)).foregroundColor(.white.opacity(0.8)).frame(width: 34, height: 34)
            }
            .accessibilityLabel("Delete \(item.name)")
        }
        .padding(8)
        .background(on ? showBlue.opacity(0.33) : Color.white.opacity(0.13))
        .clipShape(RoundedRectangle(cornerRadius: 12))
        .contentShape(Rectangle())
        .onTapGesture { onShow(item) }
    }
}

private struct FolderThumb: View {
    let item: ShowItem
    @State private var thumb: UIImage?

    var body: some View {
        ZStack {
            Color.white.opacity(0.2)
            if let thumb {
                Image(uiImage: thumb).resizable().scaledToFill()
            } else {
                Image(systemName: item.kind == .image ? "photo" : item.kind == .video ? "film" : "doc.fill")
                    .font(.system(size: 18)).foregroundColor(.white)
            }
        }
        .frame(width: 44, height: 44)
        .clipShape(RoundedRectangle(cornerRadius: 8))
        .task(id: item.id) {
            let i = item
            switch i.kind {
            case .image: thumb = await Task.detached { showImage(i.local, maxSide: 128) }.value
            case .video: thumb = await videoThumb(i.local)
            case .file: break
            }
        }
    }
}

/// The text under "Show to your viewers?" once something is picked.
func showPickedMessage(_ p: PickedForShow) -> String {
    if p.kind == .file { return "\(p.name)\n\nShare it: viewers see its name and can save it to their phone." }
    return "\(p.name)\n\nJust show it: they see it during the live; their app doesn't keep it (a screenshot still could).\n\n" +
        "Show it and let them save it: they can save the original to their phone (\(sizeText(SHOW_MAX_BYTES)) at most)."
}
