import AVFoundation
import CoreVideo
import Foundation
import PDFKit
import QuartzCore
import UIKit
import WebRTC

// ───────────────────── presenting in a meeting: a photo, a video, a document ─────────────────────
//
// Mirror of android-app/.../MeetShare.kt. The host presents to everyone on a video track of its own
// ("share"), next to their camera, encrypted with the meeting key like every other track. The node
// names each forwarded track "<the sender's name for it>-<their id>", so the others can tell
// "share-…" from "camera-…", and says in the roster what the host presents ("photo", "video",
// "doc", "screen"): everyone then shows it on the top three quarters of the screen, with all the
// people in a row underneath.
//
// A photo or a document page is a still picture sent a few times a second (it costs next to nothing
// once encoded, and someone joining late gets it at once); a video plays on the host's phone and its
// pictures go out as it plays. Sharing the whole screen needs a broadcast extension on iPhone, which
// the app doesn't have yet: Android hosts can share their screen, iPhone hosts can't (yet).

enum MeetShareKind: String, CaseIterable, Identifiable {
    case photo, video, doc, screen
    var id: String { rawValue }

    var label: String {
        switch self {
        case .photo: return "a photo"
        case .video: return "a video"
        case .doc: return "a document"
        case .screen: return "their screen"
        }
    }
}

/// What I present: its kind and name, the page of a document, whether a video plays.
struct MeetPresenting: Equatable {
    let kind: MeetShareKind
    let name: String
    var page = 0
    var pages = 0
    var playing = true
}

/// Photos go out this big on their long side; document pages a little bigger, for small print.
let SHARE_PHOTO_SIDE: CGFloat = 1280
let SHARE_DOC_SIDE: CGFloat = 1600
/// A still picture is sent this often: enough for someone joining to get it at once.
let SHARE_STILL_FPS = 5
/// A presented video's pictures are taken this often.
let SHARE_VIDEO_FPS = 24

/// A clean picture to present (a photo, a document page) and the size it goes out at.
struct MeetPicture {
    let image: UIImage
    let w: Int
    let h: Int
}

/// The photo or document page I present, to draw on: `id` is "<presentation>-<page>" (each page keeps
/// its own drawing: MeetSession.inkItems), `paper` the clean picture, `ratio` its width / height.
struct MeetInkPage {
    let id: String
    let paper: UIImage
    let ratio: CGFloat
}

/// Width and height rounded down to a multiple of 16 (some encoders want it), at most `side` long.
func meetFit(_ w: CGFloat, _ h: CGFloat, _ side: CGFloat) -> (Int, Int) {
    let s = min(1, side / max(w, h, 1))
    return (max(16, Int(w * s) & ~15), max(16, Int(h * s) & ~15))
}

/// A picture as a pixel buffer the encoder takes: `w` x `h`, the image drawn whole and centred
/// (the right way up: UIImage keeps its orientation) on `background`, and what the host drew on it over it.
func meetPixelBuffer(_ image: UIImage, _ w: Int, _ h: Int, background: UIColor = .black, ink: [BoardItem] = []) -> CVPixelBuffer? {
    var pb: CVPixelBuffer?
    let attrs = [kCVPixelBufferIOSurfacePropertiesKey as String: [String: Any]()] as CFDictionary
    guard CVPixelBufferCreate(kCFAllocatorDefault, w, h, kCVPixelFormatType_32BGRA, attrs, &pb) == kCVReturnSuccess,
          let pb else { return nil }
    CVPixelBufferLockBaseAddress(pb, [])
    defer { CVPixelBufferUnlockBaseAddress(pb, []) }
    guard let ctx = CGContext(
        data: CVPixelBufferGetBaseAddress(pb), width: w, height: h, bitsPerComponent: 8,
        bytesPerRow: CVPixelBufferGetBytesPerRow(pb), space: CGColorSpaceCreateDeviceRGB(),
        bitmapInfo: CGImageAlphaInfo.premultipliedFirst.rawValue | CGBitmapInfo.byteOrder32Little.rawValue
    ) else { return nil }
    // UIKit draws top-down; a bitmap context counts from the bottom.
    ctx.translateBy(x: 0, y: CGFloat(h))
    ctx.scaleBy(x: 1, y: -1)
    UIGraphicsPushContext(ctx)
    defer { UIGraphicsPopContext() }
    background.setFill()
    ctx.fill(CGRect(x: 0, y: 0, width: w, height: h))
    let s = min(CGFloat(w) / max(image.size.width, 1), CGFloat(h) / max(image.size.height, 1))
    let dw = image.size.width * s, dh = image.size.height * s
    image.draw(in: CGRect(x: (CGFloat(w) - dw) / 2, y: (CGFloat(h) - dh) / 2, width: dw, height: dh))
    if !ink.isEmpty { drawBoardUIKit(CGSize(width: w, height: h), ink) }
    return pb
}

/// A picked photo, ready to present: the right way up, at most SHARE_PHOTO_SIDE on its long side.
func meetPhotoPicture(_ data: Data) -> MeetPicture? {
    guard let img = UIImage(data: data) else { return nil }
    let (w, h) = meetFit(img.size.width * img.scale, img.size.height * img.scale, SHARE_PHOTO_SIDE)
    return MeetPicture(image: img, w: w, h: h)
}

/// Sends one still picture (a photo, a document page) over and over, a few times a second. `show`
/// swaps the picture; the encoder sees the same frame again and sends almost nothing until it changes.
final class MeetStillFrames: @unchecked Sendable {
    private let source: RTCVideoSource
    private let capturer: RTCVideoCapturer
    private let q = DispatchQueue(label: "meet-still")
    // Only `q` touches these.
    private var timer: DispatchSourceTimer?
    private var picture: RTCCVPixelBuffer?
    /// When a picture last went (uptime ns), and whether this has stopped for good.
    private var lastTick: UInt64 = 0
    private var gone = false

    init(source: RTCVideoSource) {
        self.source = source
        capturer = RTCVideoCapturer(delegate: source)
    }

    /// Show this picture from now on (at once, not up to 200 ms later).
    func show(_ pb: CVPixelBuffer) {
        q.async { [self] in
            if gone { return } // a drawing that came after presenting stopped
            picture = RTCCVPixelBuffer(pixelBuffer: pb)
            tick()
        }
    }

    func start() {
        q.async { [self] in
            if timer != nil { return }
            let t = DispatchSource.makeTimerSource(queue: q)
            t.schedule(deadline: .now(), repeating: .milliseconds(1000 / SHARE_STILL_FPS))
            t.setEventHandler { [weak self] in self?.tick(again: true) }
            t.resume()
            timer = t
        }
    }

    func stop() {
        q.sync {
            timer?.cancel()
            timer = nil
            gone = true
        }
    }

    /// Send the picture. `again`: the timer's repeat, skipped while drawing sends new ones anyway.
    private func tick(again: Bool = false) {
        guard !gone, let p = picture else { return }
        let now = DispatchTime.now().uptimeNanoseconds
        if again && now &- lastTick < 150_000_000 { return }
        lastTick = now
        let ts = Int64(now)
        source.capturer(capturer, didCapture: RTCVideoFrame(buffer: p, rotation: ._0, timeStampNs: ts))
    }
}

/// A picked PDF, a page at a time.
final class MeetDoc {
    private let pdf: PDFDocument
    let pages: Int

    init?(url: URL) {
        guard let d = PDFDocument(url: url), d.pageCount > 0 else { return nil }
        pdf = d
        pages = d.pageCount
    }

    /// Page `i` (from 0), at most SHARE_DOC_SIDE on its long side (it goes out on white).
    func page(_ i: Int) -> MeetPicture? {
        guard let pg = pdf.page(at: i) else { return nil }
        var size = pg.bounds(for: .mediaBox).size
        if pg.rotation % 180 != 0 { size = CGSize(width: size.height, height: size.width) }
        // points are small: draw it big, then fit
        let (w, h) = meetFit(size.width * 4, size.height * 4, SHARE_DOC_SIDE)
        return MeetPicture(image: pg.thumbnail(of: CGSize(width: w, height: h), for: .mediaBox), w: w, h: h)
    }
}

/// Which way up a video is watched: a phone's upright video is stored on its side.
func meetVideoRotation(_ url: URL) async -> RTCVideoRotation {
    guard let track = try? await AVURLAsset(url: url).loadTracks(withMediaType: .video).first,
          let t = try? await track.load(.preferredTransform) else { return ._0 }
    let deg = Int((atan2(t.b, t.a) * 180 / .pi).rounded())
    switch (deg + 360) % 360 {
    case 90: return ._90
    case 180: return ._180
    case 270: return ._270
    default: return ._0
    }
}

/// A picked video, played on the host's phone (its sound too, from the loudspeaker) with its
/// pictures going into the meeting as it plays. Loops until the host stops presenting.
final class MeetVideoFile: @unchecked Sendable {
    private let source: RTCVideoSource
    private let capturer: RTCVideoCapturer
    private let player: AVPlayer
    private let output: AVPlayerItemVideoOutput
    private let rotation: RTCVideoRotation
    private let q = DispatchQueue(label: "meet-share-video")
    // Only `q` touches this.
    private var timer: DispatchSourceTimer?
    private var looper: NSObjectProtocol?

    init(source: RTCVideoSource, url: URL, rotation: RTCVideoRotation) {
        self.source = source
        capturer = RTCVideoCapturer(delegate: source)
        self.rotation = rotation
        let item = AVPlayerItem(url: url)
        output = AVPlayerItemVideoOutput(pixelBufferAttributes: [
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
            kCVPixelBufferIOSurfacePropertiesKey as String: [String: Any](),
        ])
        item.add(output)
        let p = AVPlayer(playerItem: item)
        p.actionAtItemEnd = .none
        player = p
        looper = NotificationCenter.default.addObserver(forName: .AVPlayerItemDidPlayToEndTime, object: item, queue: .main) { [weak p] _ in
            p?.seek(to: .zero)
            p?.play()
        }
    }

    func start() {
        player.play()
        q.async { [self] in
            if timer != nil { return }
            let t = DispatchSource.makeTimerSource(queue: q)
            t.schedule(deadline: .now(), repeating: .milliseconds(1000 / SHARE_VIDEO_FPS))
            t.setEventHandler { [weak self] in self?.tick() }
            t.resume()
            timer = t
        }
    }

    /// Pause or carry on.
    func setPlaying(_ on: Bool) {
        if on { player.play() } else { player.pause() }
    }

    func stop() {
        q.sync {
            timer?.cancel()
            timer = nil
        }
        player.pause()
        player.replaceCurrentItem(with: nil)
        if let looper { NotificationCenter.default.removeObserver(looper) }
        looper = nil
    }

    private func tick() {
        let t = output.itemTime(forHostTime: CACurrentMediaTime())
        guard output.hasNewPixelBuffer(forItemTime: t),
              let pb = output.copyPixelBuffer(forItemTime: t, itemTimeForDisplay: nil) else { return }
        let ts = Int64(DispatchTime.now().uptimeNanoseconds)
        source.capturer(capturer, didCapture: RTCVideoFrame(buffer: RTCCVPixelBuffer(pixelBuffer: pb), rotation: rotation, timeStampNs: ts))
    }
}
