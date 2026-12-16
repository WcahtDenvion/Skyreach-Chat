import SwiftUI
import AVKit
import UIKit

/*
 A chat's folder: every photo, video and file sent or received in it that is still on this
 phone, newest first, in two tabs (mirrors Android ChatFiles.kt). It is read from the chat's
 own stored messages: nothing is fetched, and the files are the decrypted copies already on
 the phone. A self-destructed item is gone from the phone, so it is gone from here too.
*/

/// One attachment in a chat's folder.
struct ChatFile: Identifiable {
    let id: String
    let url: URL
    let mime: String
    /// A file's name, or a photo's caption.
    let name: String
    let size: Int64
    /// When it was sent or received (unix seconds).
    let ts: Double
    /// "You", the other person, or the group member who sent it.
    let by: String
    let asFile: Bool
    /// A meeting recording (RoomFiles.swift): marked REC in the grid.
    var rec: Bool = false
    var isVideo: Bool { mime.hasPrefix("video") }
    /// In the grid (a photo or video) rather than in the list of files.
    var isMedia: Bool { !asFile && (mime.hasPrefix("image") || isVideo) }
}

/// The attachments of one stored conversation (`Store.thread`), with `fromMeetings` (what the
/// group's meetings left, RoomFiles.swift), newest first.
func chatFiles(_ thread: [[String: Any]], otherName: String, fromMeetings: [ChatFile] = []) -> [ChatFile] {
    var out: [ChatFile] = []
    for o in thread {
        guard let path = o["media"] as? String, !path.isEmpty, (o["sys"] as? Bool) != true,
              FileManager.default.fileExists(atPath: path) else { continue }
        let url = URL(fileURLWithPath: path)
        let size = ((try? FileManager.default.attributesOfItem(atPath: path))?[.size] as? NSNumber)?.int64Value ?? 0
        var ts = (o["ts"] as? Double) ?? Double(o["ts"] as? Int ?? 0)
        if ts > 100_000_000_000 { ts /= 1000 } // stored in ms
        let text = o["text"] as? String ?? ""
        let fromName = o["from_name"] as? String ?? ""
        let incoming = o["incoming"] as? Bool ?? false
        out.append(ChatFile(
            id: (o["id"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? path,
            url: url,
            mime: o["mime"] as? String ?? "",
            name: text.isEmpty ? url.lastPathComponent : text,
            size: size,
            ts: ts,
            by: !incoming ? "You" : (fromName.isEmpty ? otherName : fromName),
            asFile: (o["file"] as? Bool) == true
        ))
    }
    out += fromMeetings
    return out.sorted { $0.ts > $1.ts }
}

private func folderMonth(_ ts: Double) -> String {
    guard ts > 0 else { return "Earlier" }
    let f = DateFormatter(); f.dateFormat = "LLLL yyyy"
    return f.string(from: Date(timeIntervalSince1970: ts))
}

private func folderDay(_ ts: Double) -> String {
    guard ts > 0 else { return "" }
    let f = DateFormatter(); f.dateFormat = "d MMM yyyy"
    return f.string(from: Date(timeIntervalSince1970: ts))
}

private func folderSize(_ n: Int64) -> String {
    if n >= 1_048_576 { return String(format: "%.1f MB", Double(n) / 1_048_576) }
    if n >= 1024 { return "\(n / 1024) KB" }
    return "\(n) bytes"
}

/// Grouped by month, newest month first.
private func folderByMonth(_ files: [ChatFile]) -> [(String, [ChatFile])] {
    var out: [(String, [ChatFile])] = []
    for f in files {
        let m = folderMonth(f.ts)
        if let i = out.firstIndex(where: { $0.0 == m }) { out[i].1.append(f) } else { out.append((m, [f])) }
    }
    return out
}

/// A photo (or a video's first frame) scaled so its longer side is about `max` points.
private func folderPicture(_ f: ChatFile, max: CGFloat) -> UIImage? {
    if f.isVideo {
        let asset = AVURLAsset(url: f.url)
        let gen = AVAssetImageGenerator(asset: asset)
        gen.appliesPreferredTrackTransform = true
        gen.maximumSize = CGSize(width: max, height: max)
        // a meeting recording can open on an empty frame (before the first pictures come): its middle
        var at = CMTime.zero
        if f.rec {
            let d = asset.duration
            if d.isNumeric && d.seconds > 0 { at = CMTime(seconds: d.seconds / 2, preferredTimescale: 600) }
        }
        guard let cg = (try? gen.copyCGImage(at: at, actualTime: nil)) ?? (try? gen.copyCGImage(at: .zero, actualTime: nil)) else { return nil }
        return UIImage(cgImage: cg)
    }
    guard let img = UIImage(contentsOfFile: f.url.path) else { return nil }
    let longer = Swift.max(img.size.width, img.size.height)
    guard longer > max else { return img }
    let k = max / longer
    return img.preparingThumbnail(of: CGSize(width: img.size.width * k, height: img.size.height * k)) ?? img
}

/// The folder for one chat. A photo opens full screen, a video plays, a file goes to the share
/// sheet (open in another app, or save to Files).
struct ChatFilesView: View {
    let chatName: String
    let files: [ChatFile]
    let onBack: () -> Void
    @State private var tab: Int
    @State private var viewing: ChatFile? = nil
    @State private var playing: URL? = nil

    init(chatName: String, files: [ChatFile], onBack: @escaping () -> Void) {
        self.chatName = chatName
        self.files = files
        self.onBack = onBack
        // Open on whichever tab has something in it.
        let hasMedia = files.contains { $0.isMedia }
        _tab = State(initialValue: !hasMedia && !files.isEmpty ? 1 : 0)
    }

    private var media: [ChatFile] { files.filter { $0.isMedia } }
    private var docs: [ChatFile] { files.filter { !$0.isMedia } }

    var body: some View {
        VStack(spacing: 0) {
            // In the keyboard's place under the message box, like the + panel (pull the handle down,
            // or the ✕, to put it away), as on Android.
            // Just the handle and the tabs, like the + panel: no title and no close button (the
            // folder button, the message box or the handle put it away).
            Capsule().fill(Color(hex: 0xCFD5DC)).frame(width: 40, height: 4)
                .frame(maxWidth: .infinity).padding(.top, 10).padding(.bottom, 6)
                .contentShape(Rectangle())
                .gesture(DragGesture(minimumDistance: 8).onEnded { if $0.translation.height > 56 { onBack() } })
            // One line, like the clock's strip: the two kinds as icons (the one shown in blue, the
            // other grey), then the month the newest of them is from. Older months follow below.
            HStack(spacing: 2) {
                // thin outline symbols: a photo, a page
                kindButton("photo", "Photos and videos, \(media.count)", 0)
                kindButton("doc", "Files, \(docs.count)", 1)
                // the month, when there is something to date (an empty chat shows just the two icons)
                if let month = folderByMonth(tab == 0 ? media : docs).first?.0 {
                    Rectangle().fill(Color(hex: 0xDDE2E8)).frame(width: 1, height: 22)
                        .padding(.leading, 4).padding(.trailing, 10)
                    Text(month).font(.system(size: 13, weight: .semibold)).foregroundColor(.dvSub)
                }
                Spacer()
            }
            .padding(.leading, 8)
            .frame(height: 46)
            if tab == 0 { mediaGrid } else { fileList }
        }
        // a little more than a keyboard's height; the message box stays above it
        .frame(height: 400)
        .background(
            UnevenRoundedRectangle(topLeadingRadius: 24, topTrailingRadius: 24)
                .fill(Color(hex: 0xF2F3F5))
                .ignoresSafeArea(edges: .bottom)
        )
        .fullScreenCover(item: $viewing) { f in FolderPhotoView(file: f) { viewing = nil } }
    }

    /// One of the two kinds: blue when it is the one shown, grey when not.
    private func kindButton(_ icon: String, _ label: String, _ t: Int) -> some View {
        Button(action: { tab = t }) {
            Image(systemName: icon).font(.system(size: 20, weight: .regular))
                .foregroundColor(tab == t ? .dvBlue : Color(hex: 0xA3ADB8))
                .frame(width: 44, height: 44)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(label)
    }

    private var mediaGrid: some View {
        Group {
            if media.isEmpty {
                FolderEmpty(icon: "photo.on.rectangle", title: "No photos or videos yet",
                            sub: "Photos, videos and meeting recordings from this chat show up here.")
            } else {
                ScrollView {
                    LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 2), count: 4), spacing: 2) {
                        ForEach(Array(folderByMonth(media).enumerated()), id: \.element.0) { i, sec in
                            // the newest month is on the line above
                            Section(header: Group { if i > 0 { FolderMonthLabel(text: sec.0) } }) {
                                ForEach(sec.1) { f in
                                    ChatFolderThumb(file: f).onTapGesture {
                                        if f.isVideo { playing = f.url } else { viewing = f }
                                    }
                                }
                            }
                        }
                    }
                    .padding(.horizontal, 2).padding(.bottom, 24)
                }
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
        // Play a DECRYPTED video from this phone: nothing here touches the network.
        .fullScreenCover(item: Binding(get: { playing.map { PlayerItem(url: $0) } }, set: { if $0 == nil { playing = nil } })) { item in
            VideoPlayer(player: AVPlayer(url: item.url))
                .ignoresSafeArea()
                .overlay(alignment: .topTrailing) {
                    Button(action: { playing = nil }) {
                        Image(systemName: "xmark.circle.fill").font(.system(size: 30)).foregroundColor(.white.opacity(0.9))
                    }.padding()
                }
        }
    }

    private var fileList: some View {
        Group {
            if docs.isEmpty {
                FolderEmpty(icon: "folder", title: "No files yet", sub: "Documents sent in this chat or its meetings show up here.")
            } else {
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 0) {
                        ForEach(Array(folderByMonth(docs).enumerated()), id: \.element.0) { i, sec in
                            if i > 0 { FolderMonthLabel(text: sec.0) }
                            ForEach(sec.1) { f in FolderFileRow(file: f) }
                        }
                    }
                    .padding(.bottom, 24)
                }
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
    }
}

private struct FolderMonthLabel: View {
    let text: String
    var body: some View {
        Text(text).font(.system(size: 13, weight: .semibold)).foregroundColor(.dvSub)
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.leading, 14).padding(.top, 14).padding(.bottom, 8)
            .background(Color.white)
    }
}

private struct FolderEmpty: View {
    let icon: String
    let title: String
    let sub: String
    var body: some View {
        VStack(spacing: 8) {
            Image(systemName: icon).font(.system(size: 44)).foregroundColor(Color(hex: 0xC9D1DA))
            Text(title).font(.system(size: 17, weight: .semibold)).foregroundColor(.dvInk)
            Text(sub).font(.system(size: 14)).foregroundColor(.dvSub).multilineTextAlignment(.center)
        }
        .frame(maxWidth: .infinity).padding(.horizontal, 40).padding(.vertical, 70)
    }
}

/// A small picture of a photo or a video's first frame, made off the main thread.
private struct ChatFolderThumb: View {
    let file: ChatFile
    @State private var image: UIImage? = nil
    var body: some View {
        Color(hex: 0xE3E9EF)
            .aspectRatio(1, contentMode: .fit)
            .overlay {
                if let image { Image(uiImage: image).resizable().scaledToFill() }
            }
            .clipped()
            .overlay(alignment: .bottomLeading) {
                if file.isVideo {
                    Image(systemName: "play.fill").font(.system(size: 11)).foregroundColor(.white)
                        .frame(width: 26, height: 26).background(Color.black.opacity(0.6)).clipShape(Circle())
                        .padding(6)
                }
            }
            .overlay(alignment: .topLeading) {
                if file.rec {
                    // a meeting recording: a small red REC (whole word, never clipped)
                    HStack(spacing: 3) {
                        Circle().fill(Color(hex: 0xFF4D4F)).frame(width: 6, height: 6)
                        Text("REC").font(.system(size: 10, weight: .bold)).foregroundColor(.white)
                            .lineLimit(1).fixedSize()
                    }
                    .padding(.horizontal, 5).padding(.vertical, 2)
                    .background(Color.black.opacity(0.8)).clipShape(RoundedRectangle(cornerRadius: 6))
                    .padding(5)
                }
            }
            .contentShape(Rectangle())
            .accessibilityLabel(file.isVideo ? "Video" : file.name)
            .task(id: file.id) {
                let f = file
                image = await Task.detached { folderPicture(f, max: 360) }.value
            }
    }
}

/// A file: name, size, who sent it and when. A tap opens the share sheet.
private struct FolderFileRow: View {
    let file: ChatFile
    var body: some View {
        ShareLink(item: file.url) {
            HStack(spacing: 12) {
                Image(systemName: "doc.fill").font(.system(size: 22)).foregroundColor(.dvBlue)
                    .frame(width: 46, height: 46).background(Color(hex: 0xE3E9EF)).clipShape(RoundedRectangle(cornerRadius: 12))
                VStack(alignment: .leading, spacing: 2) {
                    Text(file.name).font(.system(size: 15)).foregroundColor(.dvInk).lineLimit(2)
                    Text([folderSize(file.size), file.by, folderDay(file.ts)].filter { !$0.isEmpty }.joined(separator: " · "))
                        .font(.system(size: 12)).foregroundColor(.dvSub).lineLimit(1)
                }
                Spacer(minLength: 0)
            }
            .padding(.horizontal, 16).padding(.vertical, 10)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }
}

/// A photo full screen, with who sent it and when; the share button saves or sends it on.
private struct FolderPhotoView: View {
    let file: ChatFile
    let onClose: () -> Void
    @State private var image: UIImage? = nil
    var body: some View {
        ZStack(alignment: .top) {
            Color.black.ignoresSafeArea()
            if let image {
                Image(uiImage: image).resizable().scaledToFit()
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
            HStack(spacing: 8) {
                Button(action: onClose) {
                    Image(systemName: "chevron.left").font(.system(size: 20, weight: .semibold)).foregroundColor(.white)
                        .frame(width: 44, height: 44)
                }
                VStack(alignment: .leading, spacing: 1) {
                    Text(file.by).font(.system(size: 16, weight: .semibold)).foregroundColor(.white)
                    Text(folderDay(file.ts)).font(.system(size: 12)).foregroundColor(.white.opacity(0.8))
                }
                Spacer()
                ShareLink(item: file.url) {
                    Image(systemName: "square.and.arrow.up").font(.system(size: 19)).foregroundColor(.white)
                        .frame(width: 44, height: 44)
                }
            }
            .padding(.horizontal, 8)
            .background(Color.black.opacity(0.4))
        }
        .task {
            let f = file
            image = await Task.detached { folderPicture(f, max: 2048) }.value
        }
    }
}
