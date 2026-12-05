import AVFoundation
import PDFKit
import Photos
import PhotosUI
import SwiftUI
import UniformTypeIdentifiers
import VisionKit

// ───────────────────── attach: the message box's + (photos, camera, documents) ─────────────────────
//
// Mirror of Android's AttachPanel / DocumentSheet (MainActivity.kt). The + opens a panel in the
// keyboard's place, under the message box (WhatsApp's way): Photos,
// Camera, Location, Contact, Document, Poll, Event, AI images (Location, Contact, Poll, Event and
// AI images aren't built yet, on Android either), "Send photos at full size", then the newest
// photos and videos, one tap to put one in the message box. Document opens a second sheet: a file
// from Files, a photo or video sent untouched as a file, or a scan (VisionKit) sent as a PDF.
// A document carries its name in front of its caption (fileCaption), as on Android, and shows as
// a document bubble on both phones.

/// Separates a document's name from its caption inside the sealed caption (Android: FILE_NAME_SEP).
let FILE_NAME_SEP: Character = "\u{0}"

/// A document's name and caption, packed into the one sealed caption.
func fileCaption(_ name: String, _ caption: String) -> String {
    caption.isEmpty ? name : "\(name)\(FILE_NAME_SEP)\(caption)"
}

/// Split what `fileCaption` packed: (name, caption).
func splitFileCaption(_ packed: String) -> (String, String) {
    guard let i = packed.firstIndex(of: FILE_NAME_SEP) else { return (packed, "") }
    return (String(packed[..<i]), String(packed[packed.index(after: i)...]))
}

/// True for anything not shown inline: a document.
func isFileMime(_ mime: String) -> Bool { !(mime.hasPrefix("image/") || mime.hasPrefix("video/")) }

/// "240 KB", "1.8 MB": under a document's name.
func sizeLabel(_ bytes: Int64) -> String {
    if bytes <= 0 { return "" }
    if bytes < 1024 { return "\(bytes) B" }
    if bytes < 1024 * 1024 { return "\(bytes / 1024) KB" }
    return String(format: "%.1f MB", Double(bytes) / 1_048_576)
}

/// A file's MIME type, from its name.
func fileMime(_ url: URL) -> String {
    UTType(filenameExtension: url.pathExtension)?.preferredMIMEType ?? "application/octet-stream"
}

/// A name safe to use inside a file name of our own.
func safeFileName(_ name: String) -> String {
    let n = name.replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: ":", with: "_")
    return n.isEmpty ? "file" : String(n.prefix(120))
}

/// A photo's bytes as JPEG: as they are when they already are, re-encoded (full size) when not,
/// so a HEIC from the library opens on any phone.
func jpegFile(_ src: URL) -> URL {
    if let h = try? FileHandle(forReadingFrom: src) {
        let head = h.readData(ofLength: 2)
        try? h.close()
        if head == Data([0xFF, 0xD8]) { return src }
    }
    guard let img = UIImage(contentsOfFile: src.path), let data = img.jpegData(compressionQuality: 0.95) else { return src }
    let out = FileManager.default.temporaryDirectory.appendingPathComponent("full-\(UUID().uuidString).jpg")
    return (try? data.write(to: out)) != nil ? out : src
}

/// A photo-library item as a file to send: a photo as JPEG, a video as its movie file.
func assetFile(_ asset: PHAsset) async -> (URL, String)? {
    let dir = FileManager.default.temporaryDirectory
    if asset.mediaType == .video {
        return await withCheckedContinuation { cont in
            let o = PHVideoRequestOptions()
            o.isNetworkAccessAllowed = true
            o.deliveryMode = .highQualityFormat
            o.version = .current
            PHImageManager.default().requestAVAsset(forVideo: asset, options: o) { av, _, _ in
                // A slow-motion clip comes as a composition, not a file: not offered here.
                guard let url = (av as? AVURLAsset)?.url else { cont.resume(returning: nil); return }
                let ext = url.pathExtension.isEmpty ? "mov" : url.pathExtension
                let dest = dir.appendingPathComponent("pick-\(UUID().uuidString).\(ext)")
                if (try? FileManager.default.copyItem(at: url, to: dest)) != nil {
                    cont.resume(returning: (dest, VideoShrinker.mimeOf(dest)))
                } else {
                    cont.resume(returning: nil)
                }
            }
        }
    }
    return await withCheckedContinuation { cont in
        let o = PHImageRequestOptions()
        o.isNetworkAccessAllowed = true
        o.deliveryMode = .highQualityFormat
        o.version = .current
        PHImageManager.default().requestImageDataAndOrientation(for: asset, options: o) { data, _, _, _ in
            guard let data else { cont.resume(returning: nil); return }
            let f = dir.appendingPathComponent("pick-\(UUID().uuidString).img")
            guard (try? data.write(to: f)) != nil else { cont.resume(returning: nil); return }
            cont.resume(returning: (jpegFile(f), "image/jpeg"))
        }
    }
}

/// The newest photos and videos in the library, for the + sheet.
@MainActor
final class RecentPhotos: ObservableObject {
    enum Access { case notAsked, denied, granted }
    @Published var access: Access = .notAsked
    @Published var assets: [PHAsset] = []
    let images = PHCachingImageManager()

    init() { refresh(PHPhotoLibrary.authorizationStatus(for: .readWrite)) }

    /// Ask to read the library (only from a tap: Android asks the same way).
    func ask() {
        PHPhotoLibrary.requestAuthorization(for: .readWrite) { status in
            Task { @MainActor in self.refresh(status) }
        }
    }

    private func refresh(_ status: PHAuthorizationStatus) {
        switch status {
        case .authorized, .limited:
            access = .granted
            let o = PHFetchOptions()
            o.sortDescriptors = [NSSortDescriptor(key: "creationDate", ascending: false)]
            o.fetchLimit = 60
            o.predicate = NSPredicate(format: "mediaType == %d || mediaType == %d",
                                      PHAssetMediaType.image.rawValue, PHAssetMediaType.video.rawValue)
            var out: [PHAsset] = []
            PHAsset.fetchAssets(with: o).enumerateObjects { a, _, _ in out.append(a) }
            assets = out
        case .notDetermined:
            access = .notAsked
        default:
            access = .denied
        }
    }
}

/// The panel behind the message box's +. It opens in the keyboard's place, under the message box,
/// which stays on screen (WhatsApp's way, and Android's). `pickedItem` is the message box's own
/// photo picker: what is picked there goes straight into the message box.
struct AttachPanel: View {
    @Binding var pickedItem: PhotosPickerItem?
    @Binding var fullSize: Bool
    let onCamera: () -> Void
    let onDocument: () -> Void
    let onPickRecent: (URL, String) -> Void
    /// Pull the handle down to put the panel away.
    let onClose: () -> Void
    @StateObject private var roll = RecentPhotos()
    @State private var notice: String?
    @State private var loading: String?

    private let columns = Array(repeating: GridItem(.flexible(), spacing: 8), count: 4)

    var body: some View {
        VStack(spacing: 0) {
            Capsule().fill(Color(hex: 0xCFD5DC)).frame(width: 40, height: 4)
                .frame(maxWidth: .infinity).padding(.top, 10).padding(.bottom, 12)
                .contentShape(Rectangle())
                .gesture(DragGesture(minimumDistance: 8).onEnded { if $0.translation.height > 56 { onClose() } })
        // The tiles, the full-size switch and the recent photos scroll as one.
        ScrollView {
            VStack(spacing: 16) {
                LazyVGrid(columns: columns, spacing: 14) {
                    // PhotosPicker needs no photo-library permission for the items the user picks.
                    PhotosPicker(selection: $pickedItem, matching: .any(of: [.images, .videos])) {
                        tileFace("photo.on.rectangle.angled", "Photos", Color(hex: 0x2E9BF6))
                    }
                    .buttonStyle(.plain)
                    tile("camera.fill", "Camera", Color(hex: 0x4A5560), onCamera)
                    tile("mappin.and.ellipse", "Location", Color(hex: 0x16B27A)) { soon("Location") }
                    tile("person.crop.circle", "Contact", Color(hex: 0x6B7784)) { soon("Contact") }
                    tile("doc.fill", "Document", Color(hex: 0x2E9BF6), onDocument)
                    tile("chart.bar.fill", "Poll", Color(hex: 0xF0A32E)) { soon("Polls") }
                    tile("calendar", "Event", Color(hex: 0xE0403A)) { soon("Events") }
                    tile("sparkles", "AI images", Color(hex: 0x2E9BF6)) { soon("AI images") }
                }
                .padding(.horizontal, 12)

                if let notice {
                    Text(notice).font(.system(size: 13)).foregroundColor(.dvSub).transition(.opacity)
                }

                // Photos go out resized unless this is on; a document is always sent untouched.
                Button(action: { fullSize.toggle() }) {
                    HStack(spacing: 9) {
                        Image(systemName: fullSize ? "checkmark.circle.fill" : "circle")
                            .font(.system(size: 18)).foregroundColor(fullSize ? .dvBlue : .dvSub)
                        Text("Send photos at full size").font(.system(size: 14)).foregroundColor(.dvInk)
                        Spacer()
                    }
                    .padding(.horizontal, 20)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)

                recent
            }
            .padding(.top, 4)
        }
        }
        // about a keyboard's height, so the message box stays where typing left it
        .frame(height: 330)
        .background(
            UnevenRoundedRectangle(topLeadingRadius: 24, topTrailingRadius: 24)
                .fill(Color(hex: 0xF2F3F5))
                .ignoresSafeArea(edges: .bottom)
        )
        .animation(.easeInOut(duration: 0.2), value: notice)
    }

    /// The newest photos and videos; asked for with a tap the first time.
    @ViewBuilder private var recent: some View {
        switch roll.access {
        case .notAsked:
            Button(action: { roll.ask() }) {
                HStack(spacing: 10) {
                    Image(systemName: "photo.on.rectangle").foregroundColor(.dvBlue)
                    Text("Show my recent photos here").font(.system(size: 14)).foregroundColor(.dvBlue)
                    Spacer()
                }
                .padding(.horizontal, 20).padding(.vertical, 14)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
        case .denied:
            Text("To see your recent photos here, allow Photos for this app in Settings.")
                .font(.system(size: 13)).foregroundColor(.dvSub)
                .padding(.horizontal, 20).padding(.vertical, 10)
        case .granted:
            LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 2), count: 4), spacing: 2) {
                ForEach(roll.assets, id: \.localIdentifier) { a in
                    RollThumb(asset: a, images: roll.images, busy: loading == a.localIdentifier)
                        .onTapGesture { pick(a) }
                }
            }
        }
    }

    private func pick(_ a: PHAsset) {
        guard loading == nil else { return }
        loading = a.localIdentifier
        Task {
            let got = await assetFile(a)
            await MainActor.run {
                loading = nil
                if let got { onPickRecent(got.0, got.1) } else { notice = "Couldn't read that one" }
            }
        }
    }

    private func soon(_ what: String) { notice = "\(what) isn't built yet" }

    private func tile(_ icon: String, _ label: String, _ tint: Color, _ action: @escaping () -> Void) -> some View {
        Button(action: action) { tileFace(icon, label, tint) }.buttonStyle(.plain)
    }

    private func tileFace(_ icon: String, _ label: String, _ tint: Color) -> some View {
        VStack(spacing: 7) {
            Image(systemName: icon).font(.system(size: 25, weight: .medium)).foregroundColor(tint)
                .frame(width: 62, height: 62)
                .background(Circle().fill(Color.white))
            Text(label).font(.system(size: 12)).foregroundColor(.dvInk).lineLimit(1)
        }
        .frame(maxWidth: .infinity)
        .contentShape(Rectangle())
    }
}

/// One library thumbnail; a video shows its length.
private struct RollThumb: View {
    let asset: PHAsset
    let images: PHCachingImageManager
    let busy: Bool
    @State private var image: UIImage?

    var body: some View {
        Color(hex: 0xE3E9EF)
            .aspectRatio(1, contentMode: .fit)
            .overlay {
                if let image { Image(uiImage: image).resizable().scaledToFill() }
            }
            .overlay(alignment: .bottomLeading) {
                if asset.mediaType == .video {
                    Text(length).font(.system(size: 11, weight: .semibold)).foregroundColor(.white)
                        .shadow(radius: 2).padding(5)
                }
            }
            .overlay {
                if busy { ProgressView().tint(.white) }
            }
            .clipped()
            .contentShape(Rectangle())
            .onAppear {
                let o = PHImageRequestOptions()
                o.deliveryMode = .opportunistic
                o.isNetworkAccessAllowed = true
                images.requestImage(for: asset, targetSize: CGSize(width: 240, height: 240),
                                    contentMode: .aspectFill, options: o) { img, _ in
                    if let img { image = img }
                }
            }
    }

    private var length: String {
        let s = Int(asset.duration.rounded())
        return String(format: "%d:%02d", s / 60, s % 60)
    }
}

/// The second sheet, behind Document. The limit is the real one the core keeps (MAX_STREAM_BYTES).
struct DocumentSheet: View {
    let onFiles: () -> Void
    let onPhotoVideo: () -> Void
    let onScan: () -> Void
    let onClose: () -> Void

    var body: some View {
        VStack(spacing: 20) {
            ZStack(alignment: .topTrailing) {
                VStack(spacing: 5) {
                    Text("Choose document").font(.system(size: 21, weight: .bold)).foregroundColor(.dvInk)
                    Text("Send original files up to \(MAX_STREAM_BYTES / (1024 * 1024)) MB.")
                        .font(.system(size: 15)).foregroundColor(.dvSub)
                }
                .frame(maxWidth: .infinity)
                Button(action: onClose) {
                    Image(systemName: "xmark").font(.system(size: 15, weight: .semibold)).foregroundColor(.dvInk)
                        .frame(width: 36, height: 36).background(Circle().fill(Color(hex: 0xE4E6E9)))
                }
                .accessibilityLabel("Close")
            }
            VStack(spacing: 0) {
                row("doc", "Choose from files", onFiles)
                Divider().padding(.leading, 58)
                row("photo", "Choose photo or video", onPhotoVideo)
                if VNDocumentCameraViewController.isSupported {
                    Divider().padding(.leading, 58)
                    row("doc.viewfinder", "Scan document", onScan)
                }
            }
            .background(Color.white)
            .clipShape(RoundedRectangle(cornerRadius: 20))
            Spacer(minLength: 0)
        }
        .padding(.horizontal, 14).padding(.top, 22)
        .background(Color(hex: 0xF2F3F5))
        .presentationDetents([.height(340)])
    }

    private func row(_ icon: String, _ label: String, _ action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 16) {
                Image(systemName: icon).font(.system(size: 21)).foregroundColor(.dvInk).frame(width: 26)
                Text(label).font(.system(size: 17)).foregroundColor(.dvInk)
                Spacer()
            }
            .padding(.horizontal, 18).padding(.vertical, 16)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }
}

/// "Scan document": the system's document camera; the pages come back as one PDF (nil: cancelled).
struct DocScanner: UIViewControllerRepresentable {
    let onDone: (URL?) -> Void

    func makeCoordinator() -> Coordinator { Coordinator(onDone) }

    func makeUIViewController(context: Context) -> VNDocumentCameraViewController {
        let vc = VNDocumentCameraViewController()
        vc.delegate = context.coordinator
        return vc
    }

    func updateUIViewController(_ vc: VNDocumentCameraViewController, context: Context) {}

    final class Coordinator: NSObject, VNDocumentCameraViewControllerDelegate {
        let onDone: (URL?) -> Void
        init(_ onDone: @escaping (URL?) -> Void) { self.onDone = onDone }

        func documentCameraViewController(_ controller: VNDocumentCameraViewController, didFinishWith scan: VNDocumentCameraScan) {
            let pdf = PDFDocument()
            for i in 0..<scan.pageCount {
                if let page = PDFPage(image: scan.imageOfPage(at: i)) { pdf.insert(page, at: pdf.pageCount) }
            }
            let stamp = DateFormatter()
            stamp.dateFormat = "yyyy-MM-dd HH.mm"
            let f = FileManager.default.temporaryDirectory.appendingPathComponent("Scan \(stamp.string(from: Date())).pdf")
            onDone(pdf.pageCount > 0 && pdf.write(to: f) ? f : nil)
        }

        func documentCameraViewControllerDidCancel(_ controller: VNDocumentCameraViewController) { onDone(nil) }

        func documentCameraViewController(_ controller: VNDocumentCameraViewController, didFailWithError error: Error) {
            onDone(nil)
        }
    }
}
