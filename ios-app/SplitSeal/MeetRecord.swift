import AVFoundation
import CoreImage
import Foundation
import SwiftUI
import UIKit
import WebRTC

// Recording a meeting on the host's phone (owner 2026-12-15: "no option to record? add option to
// record and save option too"). The same as the Android app's MeetRecord.kt:
//
// The phone records the meeting itself, not its screen: everyone's video laid out as on the
// meeting's screen (what is presented big on top, the people underneath), names on the pictures,
// and the meeting's sound (everyone else as the phone plays it, mixed with my microphone while
// it's on, after echo cancelling). No buttons, chat or sheets. Pictures come from the WebRTC
// tracks the screen shows (a renderer of our own on each), put together with Core Image; sound
// from WebRTC's audio processing (its two custom-processing hooks, MeetSoundTap). Nothing leaves
// the phone and nothing changes on the meeting node. Everyone in the meeting is told while it
// records (Meet.swift "rec").
//
// The file is made in the app's own storage and waits there (MeetRecordings) until the person
// saves it to Photos, shares it or deletes it.

/// One picture in the recording: whose (`key`), the name on it, their video (nil: off).
struct RecTile {
    let key: String
    let name: String
    let track: RTCVideoTrack?
    let hand: Bool
}

/// What the recording shows at one moment (made on the main thread).
struct RecScene {
    let tiles: [RecTile]
    let stage: RecTile?
    let pip: Bool
}

/// Meeting recordings on this phone that wait for Save / Share / Delete.
@MainActor
final class MeetRecordings: ObservableObject {
    static let shared = MeetRecordings()
    /// Finished recordings not yet saved to Photos or deleted, oldest first.
    @Published private(set) var waiting: [URL] = []

    static let partSuffix = ".part.mp4"

    /// The app's own folder (not backed up, not in Files).
    nonisolated static func dir() -> URL {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        var d = base.appendingPathComponent("meet-rec", isDirectory: true)
        try? FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
        var v = URLResourceValues()
        v.isExcludedFromBackup = true
        try? d.setResourceValues(v)
        return d
    }

    /// A new recording's name: the meeting's title and the time ("Meeting 2026-12-15 20.13.05.mp4").
    nonisolated static func newFile(title: String) -> URL {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "yyyy-MM-dd HH.mm.ss"
        let bad = CharacterSet(charactersIn: "\\/:*?\"<>|").union(.controlCharacters)
        var name = String(title.components(separatedBy: bad).joined(separator: " ")
            .trimmingCharacters(in: .whitespaces).prefix(40))
        if name.isEmpty || name.hasSuffix(".part") { name = "Meeting" }
        return dir().appendingPathComponent("\(name) \(f.string(from: Date())).mp4")
    }

    /// Look again: after a recording is finished, and when the app starts. A recording an app never
    /// finished (closed mid-recording) can't be played (an MP4's index is written at the end): it goes.
    func scan() {
        let fm = FileManager.default
        let busy = MeetRecorder.writing
        let all = (try? fm.contentsOfDirectory(at: Self.dir(), includingPropertiesForKeys: [.contentModificationDateKey])) ?? []
        for u in all where u.lastPathComponent.hasSuffix(Self.partSuffix) && u.path != busy?.path {
            try? fm.removeItem(at: u)
        }
        func date(_ u: URL) -> Date { (try? u.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast }
        waiting = all.filter { $0.pathExtension == "mp4" && !$0.lastPathComponent.hasSuffix(Self.partSuffix) && fm.fileExists(atPath: $0.path) }
            .sorted { date($0) < date($1) }
    }

    /// Deleted: the app's own copy goes, and out of the group's folder.
    func forget(_ u: URL) {
        try? FileManager.default.removeItem(at: u)
        RoomFiles.dropped(u.path)
        scan()
    }

    /// Saved to Photos. A recording from a group's meeting stays in the group's folder
    /// (RoomFiles.swift): it moves out of the waiting ones into kept/ (the box doesn't come back).
    /// Any other has nowhere to show in the app, so the app's copy goes.
    func saved(_ u: URL) {
        guard RoomFiles.has(u.path) else { return forget(u) }
        let kept = Self.dir().appendingPathComponent("kept", isDirectory: true)
        try? FileManager.default.createDirectory(at: kept, withIntermediateDirectories: true)
        let to = kept.appendingPathComponent(u.lastPathComponent)
        if (try? FileManager.default.moveItem(at: u, to: to)) != nil {
            RoomFiles.moved(from: u.path, to: to.path)
        } else {
            try? FileManager.default.removeItem(at: u)
        }
        scan()
    }

    /// "2:31 · 18 MB".
    nonisolated static func describe(_ u: URL) async -> String {
        let secs = (try? await AVURLAsset(url: u).load(.duration)).map { Int(CMTimeGetSeconds($0)) }
        let bytes = (try? u.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0
        let mb = Double(bytes) / 1_000_000
        let size = mb >= 10 ? String(format: "%.0f MB", mb) : String(format: "%.1f MB", mb)
        guard let s = secs, s >= 0 else { return size }
        let time = s >= 3600 ? String(format: "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) : String(format: "%d:%02d", s / 60, s % 60)
        return "\(time) · \(size)"
    }
}

/// One of WebRTC's two sound hooks for a recording: the microphone after echo cancelling
/// (capture post-processing), or what the phone plays (render pre-processing). Lives as long as
/// the meeting (WebRTC holds it weakly); hands each 10 ms to the recorder while one runs.
final class MeetSoundTap: NSObject, RTCAudioCustomProcessingDelegate, @unchecked Sendable {
    private let lock = NSLock()
    private var rate = 48_000
    private var target: MeetRecorder?
    private var open = true
    private let isMic: Bool

    init(mic: Bool) {
        isMic = mic
    }

    /// The recorder to feed, or nil.
    func feed(_ r: MeetRecorder?) { lock.withLock { target = r } }
    /// The microphone counts only while it's on (WebRTC still hears it when muted).
    func setOpen(_ on: Bool) { lock.withLock { open = on } }

    func audioProcessingInitialize(sampleRate sampleRateHz: Int, channels: Int) {
        lock.withLock { rate = sampleRateHz }
    }

    func audioProcessingProcess(audioBuffer: RTCAudioBuffer) {
        let (r, hz, on) = lock.withLock { (target, rate, open) }
        guard let r, on, audioBuffer.channels > 0, audioBuffer.frames > 0 else { return }
        r.sound(mic: isMic, audioBuffer.rawBuffer(forChannel: 0), Int(audioBuffer.frames), hz)
    }

    func audioProcessingRelease() {}
}

/// One recording. `begin`, then `show` a few times a second (main thread) with who and what to
/// record, then `stop` once. Everything else runs on the recording's own queue.
final class MeetRecorder: @unchecked Sendable {
    /// The recording being written now (its unfinished file), or nil.
    private static let writingLock = NSLock()
    private static var writingNow: URL?
    static var writing: URL? { writingLock.withLock { writingNow } }
    private static func setWriting(_ u: URL?) { writingLock.withLock { writingNow = u } }

    let out: URL
    private let part: URL
    let startedAt = Date()

    private let q = DispatchQueue(label: "meet-rec", qos: .userInitiated)
    private var timer: DispatchSourceTimer?
    private var writer: AVAssetWriter?
    private var vIn: AVAssetWriterInput?
    private var aIn: AVAssetWriterInput?
    private var adaptor: AVAssetWriterInputPixelBufferAdaptor?
    private var pcmFormat: CMAudioFormatDescription?
    private let ci = CIContext(options: [.cacheIntermediates: false])
    private var t0: UInt64 = 0
    private var nextFrame: UInt64 = 0
    private var written: Int64 = 0
    private var frames = 0
    private var texts: [String: (img: CIImage, used: Int)] = [:]
    private var nextSpaceCheck = Date()
    private var trouble: ((String) -> Void)?

    private let lock = NSLock()
    private var stopping = false
    private var scene: Shot?
    /// track -> its feed (main thread only).
    private var feeds: [ObjectIdentifier: (track: RTCVideoTrack, feed: Feed)] = [:]

    private let mic = Pcm()
    private let played = Pcm()

    init(out: URL) {
        self.out = out
        part = out.deletingPathExtension().appendingPathExtension("part.mp4")
    }

    /// Start. Nil when recording, otherwise why not. `onTrouble`: it had to stop by itself (once).
    func begin(onTrouble: @escaping (String) -> Void) -> String? {
        trouble = onTrouble
        let free = (try? MeetRecordings.dir().resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey])
            .volumeAvailableCapacityForImportantUsage) ?? 0
        if free < Self.minFreeStart { return "There isn't enough space on this phone to record (\(free / 1_000_000) MB free)" }
        do {
            Self.setWriting(part)
            try? FileManager.default.removeItem(at: part)
            let w = try AVAssetWriter(outputURL: part, fileType: .mp4)
            let v = AVAssetWriterInput(mediaType: .video, outputSettings: [
                AVVideoCodecKey: AVVideoCodecType.h264,
                AVVideoWidthKey: Self.W,
                AVVideoHeightKey: Self.H,
                AVVideoCompressionPropertiesKey: [
                    AVVideoAverageBitRateKey: 1_600_000,
                    AVVideoExpectedSourceFrameRateKey: Self.fps,
                    AVVideoMaxKeyFrameIntervalKey: Self.fps * 2,
                ],
            ])
            v.expectsMediaDataInRealTime = true
            let ad = AVAssetWriterInputPixelBufferAdaptor(assetWriterInput: v, sourcePixelBufferAttributes: [
                kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
                kCVPixelBufferWidthKey as String: Self.W,
                kCVPixelBufferHeightKey as String: Self.H,
                kCVPixelBufferIOSurfacePropertiesKey as String: [String: Any](),
            ])
            let a = AVAssetWriterInput(mediaType: .audio, outputSettings: [
                AVFormatIDKey: kAudioFormatMPEG4AAC,
                AVSampleRateKey: Self.rate,
                AVNumberOfChannelsKey: 1,
                AVEncoderBitRateKey: 96_000,
            ])
            a.expectsMediaDataInRealTime = true
            guard w.canAdd(v), w.canAdd(a) else { throw RecError.why("the video file can't be made") }
            w.add(v)
            w.add(a)
            var asbd = AudioStreamBasicDescription(
                mSampleRate: Float64(Self.rate), mFormatID: kAudioFormatLinearPCM,
                mFormatFlags: kLinearPCMFormatFlagIsSignedInteger | kLinearPCMFormatFlagIsPacked,
                mBytesPerPacket: 2, mFramesPerPacket: 1, mBytesPerFrame: 2, mChannelsPerFrame: 1, mBitsPerChannel: 16, mReserved: 0)
            var fmt: CMAudioFormatDescription?
            CMAudioFormatDescriptionCreate(allocator: kCFAllocatorDefault, asbd: &asbd, layoutSize: 0, layout: nil,
                                           magicCookieSize: 0, magicCookie: nil, extensions: nil, formatDescriptionOut: &fmt)
            guard w.startWriting() else { throw RecError.why(w.error?.localizedDescription ?? "the video file can't be written") }
            w.startSession(atSourceTime: .zero)
            writer = w
            vIn = v
            aIn = a
            adaptor = ad
            pcmFormat = fmt
            t0 = DispatchTime.now().uptimeNanoseconds
            nextFrame = 0
            let t = DispatchSource.makeTimerSource(queue: q)
            t.schedule(deadline: .now(), repeating: .milliseconds(10), leeway: .milliseconds(2))
            t.setEventHandler { [weak self] in self?.tick() }
            timer = t
            t.resume()
            print("MeetRec: recording \(Self.W)x\(Self.H) to \(out.lastPathComponent)")
            return nil
        } catch {
            Self.setWriting(nil)
            try? FileManager.default.removeItem(at: part)
            return "This phone couldn't start recording: \(error.localizedDescription)"
        }
    }

    private enum RecError: LocalizedError {
        case why(String)
        var errorDescription: String? { if case .why(let s) = self { return s } else { return nil } }
    }

    // ── what to record (main thread) ──

    /// Who and what to record now. Puts a renderer of this recording on new videos, takes it off gone ones.
    func show(_ s: RecScene) {
        if lock.withLock({ stopping }) { return }
        var want: [ObjectIdentifier: RTCVideoTrack] = [:]
        for t in s.tiles { if let v = t.track { want[ObjectIdentifier(v)] = v } }
        if let v = s.stage?.track { want[ObjectIdentifier(v)] = v }
        for (id, e) in feeds where want[id] == nil {
            e.track.remove(e.feed)
            feeds[id] = nil
        }
        for (id, v) in want where feeds[id] == nil {
            let f = Feed()
            v.add(f)
            feeds[id] = (v, f)
        }
        func tile(_ t: RecTile) -> Tile { Tile(key: t.key, name: t.name, feed: t.track.flatMap { feeds[ObjectIdentifier($0)]?.feed }, hand: t.hand) }
        let sc = Shot(tiles: s.tiles.map(tile), stage: s.stage.map(tile), pip: s.pip)
        lock.withLock { scene = sc }
    }

    /// The meeting's sound (WebRTC's audio thread): 10 ms of one source, as floats on the 16-bit scale.
    func sound(mic isMic: Bool, _ p: UnsafePointer<Float>, _ n: Int, _ hz: Int) {
        if lock.withLock({ stopping }) { return }
        (isMic ? mic : played).put(p, n, hz)
    }

    /// Finish the file; `done` then gets it (main thread), or nil if nothing usable came of it. Once.
    func stop(_ done: @escaping (URL?) -> Void) {
        let first = lock.withLock { () -> Bool in
            if stopping { return false }
            stopping = true
            return true
        }
        guard first else { return }
        // off every video (main thread)
        let all = feeds.values
        feeds = [:]
        for e in all { e.track.remove(e.feed) }
        q.async { [self] in
            timer?.cancel()
            timer = nil
            guard let w = writer, w.status == .writing, frames > 0 else {
                writer?.cancelWriting()
                finish(nil, done)
                return
            }
            vIn?.markAsFinished()
            aIn?.markAsFinished()
            w.finishWriting { [self] in
                finish(w.status == .completed ? part : nil, done)
            }
        }
    }

    private func finish(_ file: URL?, _ done: @escaping (URL?) -> Void) {
        var result: URL?
        if let file {
            try? FileManager.default.removeItem(at: out)
            if (try? FileManager.default.moveItem(at: file, to: out)) != nil { result = out }
        }
        if result == nil { try? FileManager.default.removeItem(at: part) }
        Self.setWriting(nil)
        print("MeetRec: recording \(out.lastPathComponent): \(result != nil ? "kept" : "nothing kept"); sound in: mic \(mic.about()), played \(played.about())")
        DispatchQueue.main.async { done(result) }
    }

    // ── every 10 ms on `q`: the sound due, and a picture when one is due ──

    private func tick() {
        guard let w = writer, w.status == .writing else { return }
        let now = DispatchTime.now().uptimeNanoseconds
        let elapsed = now - t0
        // sound, in time with the clock the pictures use
        var due = Int64(elapsed / 1000) * Int64(Self.rate) / 1_000_000 - written
        var mix = [Int32](repeating: 0, count: Self.chunk)
        while due > 0 {
            let n = Int(min(due, Int64(Self.chunk)))
            for i in 0..<n { mix[i] = 0 }
            mic.mixInto(&mix, n)
            played.mixInto(&mix, n)
            let pcm = (0..<n).map { Int16(clamping: mix[$0]) }
            append(pcm, at: written)
            written += Int64(n)
            due -= Int64(n)
        }
        // a picture: FPS a second; the sound is mixed CUSHION late (Pcm), so pictures are stamped as late
        if elapsed >= nextFrame {
            nextFrame = (elapsed / Self.frameNs + 1) * Self.frameNs
            draw(pts: Int64(elapsed) + Self.cushionNs)
        }
        if Date() > nextSpaceCheck {
            nextSpaceCheck = Date().addingTimeInterval(5)
            let free = (try? MeetRecordings.dir().resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey])
                .volumeAvailableCapacityForImportantUsage) ?? Int64.max
            if free < Self.minFreeRun, let t = trouble {
                trouble = nil
                t("Recording stopped: this phone is nearly out of space")
            }
        }
    }

    private func append(_ s: [Int16], at frame: Int64) {
        guard let a = aIn, a.isReadyForMoreMediaData, let fmt = pcmFormat, !s.isEmpty else { return }
        let bytes = s.count * 2
        var block: CMBlockBuffer?
        guard CMBlockBufferCreateWithMemoryBlock(allocator: kCFAllocatorDefault, memoryBlock: nil, blockLength: bytes,
                                                 blockAllocator: kCFAllocatorDefault, customBlockSource: nil, offsetToData: 0,
                                                 dataLength: bytes, flags: 0, blockBufferOut: &block) == kCMBlockBufferNoErr,
              let block else { return }
        let ok = s.withUnsafeBytes { raw -> Bool in
            guard let base = raw.baseAddress else { return false }
            return CMBlockBufferReplaceDataBytes(with: base, blockBuffer: block, offsetIntoDestination: 0, dataLength: bytes) == kCMBlockBufferNoErr
        }
        guard ok else { return }
        var sb: CMSampleBuffer?
        CMAudioSampleBufferCreateReadyWithPacketDescriptions(allocator: kCFAllocatorDefault, dataBuffer: block, formatDescription: fmt,
                                                             sampleCount: s.count, presentationTimeStamp: CMTime(value: frame, timescale: CMTimeScale(Self.rate)),
                                                             packetDescriptions: nil, sampleBufferOut: &sb)
        if let sb { a.append(sb) }
    }

    // ── pictures ──

    private struct Tile {
        let key: String
        let name: String
        let feed: Feed?
        let hand: Bool
    }

    private struct Shot {
        let tiles: [Tile]
        let stage: Tile?
        let pip: Bool
    }

    private struct Placed {
        let tile: Tile
        let r: CGRect // top-left coordinates, as on screen
        var stage = false
        var small = false
    }

    /// One video: its newest picture, kept as it comes (WebRTC's thread).
    private final class Feed: NSObject, RTCVideoRenderer {
        private let lock = NSLock()
        private var pic: CIImage?
        var latest: CIImage? { lock.withLock { pic } }

        func setSize(_ size: CGSize) {}

        func renderFrame(_ frame: RTCVideoFrame?) {
            guard let frame, let img = Feed.image(frame) else { return }
            lock.withLock { pic = img }
        }

        static func image(_ f: RTCVideoFrame) -> CIImage? {
            var img: CIImage
            if let b = f.buffer as? RTCCVPixelBuffer {
                img = CIImage(cvPixelBuffer: b.pixelBuffer)
                let bw = CVPixelBufferGetWidth(b.pixelBuffer)
                let bh = CVPixelBufferGetHeight(b.pixelBuffer)
                if b.cropWidth > 0, b.cropHeight > 0, Int(b.cropWidth) != bw || Int(b.cropHeight) != bh {
                    // the crop is given from the top; Core Image counts from the bottom
                    img = img.cropped(to: CGRect(x: Int(b.cropX), y: bh - Int(b.cropY) - Int(b.cropHeight),
                                                 width: Int(b.cropWidth), height: Int(b.cropHeight)))
                }
            } else {
                // a software decoder's picture (the Simulator): planes into a pixel buffer of our own
                guard let pb = pixelBuffer(f.buffer.toI420()) else { return nil }
                img = CIImage(cvPixelBuffer: pb)
            }
            switch f.rotation {
            case ._90: img = img.oriented(.right)
            case ._180: img = img.oriented(.down)
            case ._270: img = img.oriented(.left)
            default: break
            }
            return img.transformed(by: CGAffineTransform(translationX: -img.extent.minX, y: -img.extent.minY))
        }

        private static func pixelBuffer(_ i: RTCI420Buffer) -> CVPixelBuffer? {
            let w = Int(i.width)
            let h = Int(i.height)
            guard w > 1, h > 1 else { return nil }
            var pb: CVPixelBuffer?
            let attrs = [kCVPixelBufferIOSurfacePropertiesKey as String: [String: Any]()] as CFDictionary
            guard CVPixelBufferCreate(kCFAllocatorDefault, w, h, kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange, attrs, &pb) == kCVReturnSuccess,
                  let pb else { return nil }
            CVPixelBufferLockBaseAddress(pb, [])
            defer { CVPixelBufferUnlockBaseAddress(pb, []) }
            guard let y = CVPixelBufferGetBaseAddressOfPlane(pb, 0)?.assumingMemoryBound(to: UInt8.self),
                  let uv = CVPixelBufferGetBaseAddressOfPlane(pb, 1)?.assumingMemoryBound(to: UInt8.self) else { return nil }
            let yStride = CVPixelBufferGetBytesPerRowOfPlane(pb, 0)
            let uvStride = CVPixelBufferGetBytesPerRowOfPlane(pb, 1)
            for row in 0..<h {
                memcpy(y + row * yStride, i.dataY + row * Int(i.strideY), w)
            }
            let cw = Int(i.chromaWidth)
            let ch = Int(i.chromaHeight)
            for row in 0..<ch {
                let d = uv + row * uvStride
                let u = i.dataU + row * Int(i.strideU)
                let v = i.dataV + row * Int(i.strideV)
                for c in 0..<cw {
                    d[2 * c] = u[c]
                    d[2 * c + 1] = v[c]
                }
            }
            return pb
        }
    }

    private func draw(pts: Int64) {
        guard let v = vIn, v.isReadyForMoreMediaData, let ad = adaptor, let pool = ad.pixelBufferPool else { return }
        var pb: CVPixelBuffer?
        CVPixelBufferPoolCreatePixelBuffer(nil, pool, &pb)
        guard let pb else { return }
        let full = CGRect(x: 0, y: 0, width: Self.W, height: Self.H)
        ci.render(compose().cropped(to: full), to: pb, bounds: full, colorSpace: CGColorSpaceCreateDeviceRGB())
        if ad.append(pb, withPresentationTime: CMTime(value: pts, timescale: 1_000_000_000)) { frames += 1 }
        if frames % 100 == 0 { texts = texts.filter { frames - $0.value.used < 100 } }
    }

    private func compose() -> CIImage {
        let W = CGFloat(Self.W)
        let H = CGFloat(Self.H)
        var img = CIImage(color: CIColor(red: 0.059, green: 0.075, blue: 0.094)).cropped(to: CGRect(x: 0, y: 0, width: W, height: H))
        guard let s = lock.withLock({ scene }) else { return img }
        for p in layout(s) {
            let r = flip(p.r)
            if p.stage {
                img = CIImage(color: CIColor(red: 0.039, green: 0.051, blue: 0.067)).cropped(to: r).composited(over: img)
                if let pic = p.tile.feed?.latest, pic.extent.width > 0, pic.extent.height > 0 {
                    img = place(pic, in: r, fill: false).composited(over: img)
                } else {
                    let t = label(p.tile.name, size: 28, maxW: r.width - 40)
                    img = at(t, x: r.midX - t.extent.width / 2, y: r.midY - t.extent.height / 2).composited(over: img)
                }
                continue
            }
            img = CIImage(color: CIColor(red: 0.118, green: 0.141, blue: 0.173)).cropped(to: r).composited(over: img)
            if let pic = p.tile.feed?.latest, pic.extent.width > 0, pic.extent.height > 0 {
                img = place(pic, in: r, fill: true).composited(over: img)
            } else {
                let d = min(220, min(r.width, r.height) * (p.small ? 0.42 : 0.34))
                let a = avatar(p.tile.name, d)
                img = at(a, x: r.midX - a.extent.width / 2, y: r.midY - a.extent.height / 2).composited(over: img)
            }
            let inset: CGFloat = p.small ? 8 : 14
            let words = (p.tile.hand ? "✋ " : "") + p.tile.name
            let avail = r.width - 2 * inset
            if avail > 40 {
                let t = label(words, size: p.small ? 19 : 26, maxW: avail)
                // bottom-left of the tile (Core Image counts up from the bottom)
                img = at(t, x: r.minX + inset, y: r.minY + inset).composited(over: img)
            }
        }
        return img
    }

    /// Top-left rectangle -> Core Image's (from the bottom).
    private func flip(_ r: CGRect) -> CGRect {
        CGRect(x: r.minX, y: CGFloat(Self.H) - r.maxY, width: r.width, height: r.height)
    }

    /// A video filling `r` with its middle kept (`fill`), or all of it inside `r` (what is presented).
    private func place(_ pic: CIImage, in r: CGRect, fill: Bool) -> CIImage {
        let e = pic.extent
        let s = fill ? max(r.width / e.width, r.height / e.height) : min(r.width / e.width, r.height / e.height)
        let w = e.width * s
        let h = e.height * s
        let t = CGAffineTransform(translationX: -e.minX, y: -e.minY)
            .concatenating(CGAffineTransform(scaleX: s, y: s))
            .concatenating(CGAffineTransform(translationX: r.midX - w / 2, y: r.midY - h / 2))
        return pic.transformed(by: t).cropped(to: r)
    }

    private func at(_ img: CIImage, x: CGFloat, y: CGFloat) -> CIImage {
        img.transformed(by: CGAffineTransform(translationX: x - img.extent.minX, y: y - img.extent.minY))
    }

    private func text(_ key: String, _ make: () -> CIImage) -> CIImage {
        if var e = texts[key] {
            e.used = frames
            texts[key] = e
            return e.img
        }
        let img = make()
        texts[key] = (img, frames)
        return img
    }

    /// A name on a dark rounded label.
    private func label(_ words: String, size: CGFloat, maxW: CGFloat) -> CIImage {
        text("L|\(words)|\(size)|\(Int(maxW))") {
            let font = UIFont.systemFont(ofSize: size, weight: .bold)
            let padH = size * 0.5
            let padV = size * 0.28
            let para = NSMutableParagraphStyle()
            para.lineBreakMode = .byTruncatingTail
            let attrs: [NSAttributedString.Key: Any] = [.font: font, .foregroundColor: UIColor.white, .paragraphStyle: para]
            let textW = min(ceil((words as NSString).size(withAttributes: attrs).width), max(10, maxW - 2 * padH))
            let box = CGSize(width: textW + 2 * padH, height: ceil(font.lineHeight + 2 * padV))
            let fmt = UIGraphicsImageRendererFormat()
            fmt.scale = 1
            fmt.opaque = false
            let ui = UIGraphicsImageRenderer(size: box, format: fmt).image { _ in
                UIColor.black.withAlphaComponent(0.6).setFill()
                UIBezierPath(roundedRect: CGRect(origin: .zero, size: box), cornerRadius: font.pointSize * 0.4).fill()
                (words as NSString).draw(with: CGRect(x: padH, y: padV, width: textW, height: font.lineHeight),
                                         options: [.usesLineFragmentOrigin, .truncatesLastVisibleLine], attributes: attrs, context: nil)
            }
            return ui.cgImage.map { CIImage(cgImage: $0) } ?? CIImage.empty()
        }
    }

    /// Camera off: the person's initials on their colour, as on the screen's tiles.
    private func avatar(_ name: String, _ d: CGFloat) -> CIImage {
        text("A|\(name)|\(Int(d))") {
            let fmt = UIGraphicsImageRendererFormat()
            fmt.scale = 1
            fmt.opaque = false
            let size = CGSize(width: d, height: d)
            let ui = UIGraphicsImageRenderer(size: size, format: fmt).image { _ in
                UIColor(avatarColor(name)).setFill()
                UIBezierPath(ovalIn: CGRect(origin: .zero, size: size)).fill()
                let letters = name.split(separator: " ").prefix(2).compactMap { $0.first }.map(String.init).joined().uppercased()
                let attrs: [NSAttributedString.Key: Any] = [.font: UIFont.systemFont(ofSize: d / 2.6, weight: .bold), .foregroundColor: UIColor.white]
                let s = (letters.isEmpty ? "?" : letters) as NSString
                let ts = s.size(withAttributes: attrs)
                s.draw(at: CGPoint(x: (d - ts.width) / 2, y: (d - ts.height) / 2), withAttributes: attrs)
            }
            return ui.cgImage.map { CIImage(cgImage: $0) } ?? CIImage.empty()
        }
    }

    /// As the meeting's screen lays them out (MeetViews.swift MeetFullView), without its buttons.
    private func layout(_ s: Shot) -> [Placed] {
        var out: [Placed] = []
        let pad = CGFloat(Self.pad)
        let gap = CGFloat(Self.gap)
        let x0 = pad
        let y0 = pad
        let cw = CGFloat(Self.W) - 2 * pad
        let ch = CGFloat(Self.H) - 2 * pad
        if let stage = s.stage {
            let sh = (ch * Self.stageShare).rounded(.down)
            out.append(Placed(tile: stage, r: CGRect(x: x0, y: y0, width: cw, height: sh), stage: true))
            let rowY = y0 + sh + gap
            let rowH = ch - sh - gap
            let tw = (rowH * 0.8).rounded(.down)
            var x = x0
            for t in s.tiles {
                if x + tw > x0 + cw { break }
                out.append(Placed(tile: t, r: CGRect(x: x, y: rowY, width: tw, height: rowH), small: true))
                x += tw + gap
            }
            return out
        }
        let n = s.tiles.count
        if n == 1 {
            out.append(Placed(tile: s.tiles[0], r: CGRect(x: x0, y: y0, width: cw, height: ch)))
        } else if s.pip && n == 2 {
            out.append(Placed(tile: s.tiles[0], r: CGRect(x: x0, y: y0, width: cw, height: ch)))
            let pw = (CGFloat(Self.W) * 0.27).rounded(.down)
            let ph = (pw * 1.5).rounded(.down)
            out.append(Placed(tile: s.tiles[1], r: CGRect(x: x0 + cw - pw - gap, y: y0 + ch - ph - gap, width: pw, height: ph), small: true))
        } else if n > 1 {
            let cols = n <= 2 ? 1 : 2
            let rows = stride(from: 0, to: n, by: cols).map { Array(s.tiles[$0..<min($0 + cols, n)]) }
            let cellH = ((ch - CGFloat(rows.count - 1) * gap) / CGFloat(rows.count)).rounded(.down)
            for (ri, row) in rows.enumerated() {
                let cellW = ((cw - CGFloat(row.count - 1) * gap) / CGFloat(row.count)).rounded(.down)
                for (c, t) in row.enumerated() {
                    out.append(Placed(tile: t, r: CGRect(x: x0 + CGFloat(c) * (cellW + gap), y: y0 + CGFloat(ri) * (cellH + gap),
                                                         width: cellW, height: cellH)))
                }
            }
        }
        return out
    }

    // ── sound ──

    /// 48 kHz mono sound from one source, waiting to be mixed. It is let out only once `cushion`
    /// has gathered (again after a gap, say a mute), so 10 ms pieces arriving a little unevenly
    /// never leave holes; a backlog past `backlog` (the two clocks drifting) is cut back.
    private final class Pcm: @unchecked Sendable {
        private let lock = NSLock()
        private var ring = [Int16](repeating: 0, count: MeetRecorder.rate * 2)
        private var head = 0
        private var size = 0
        private var primed = false
        private var pos = 0.0
        private var last: Float = 0
        private var total: Int64 = 0
        private var peak: Int = 0

        func put(_ p: UnsafePointer<Float>, _ n: Int, _ hz: Int) {
            guard n > 0, hz > 0 else { return }
            lock.lock()
            defer { lock.unlock() }
            if hz == MeetRecorder.rate {
                for i in 0..<n { push(p[i]) }
                return
            }
            // straight lines between the samples; index -1 is the previous piece's last
            let step = Double(hz) / Double(MeetRecorder.rate)
            while pos < Double(n - 1) {
                let i = Int(pos.rounded(.down))
                let f = Float(pos - Double(i))
                let a = i < 0 ? last : p[i]
                let b = p[i + 1]
                push(a + (b - a) * f)
                pos += step
            }
            pos -= Double(n)
            last = p[n - 1]
        }

        private func push(_ v: Float) {
            let s: Int16 = v.isFinite ? Int16(max(-32768, min(32767, v.rounded()))) : 0
            total += 1
            peak = max(peak, abs(Int(s)))
            if size == ring.count {
                head = (head + 1) % ring.count
                size -= 1
            }
            ring[(head + size) % ring.count] = s
            size += 1
        }

        func mixInto(_ out: inout [Int32], _ n: Int) {
            lock.lock()
            defer { lock.unlock() }
            if size > MeetRecorder.backlog {
                let cut = size - MeetRecorder.cushion
                head = (head + cut) % ring.count
                size -= cut
            }
            if !primed {
                if size < MeetRecorder.cushion { return }
                primed = true
            }
            let k = min(n, size)
            for i in 0..<k { out[i] += Int32(ring[(head + i) % ring.count]) }
            head = (head + k) % ring.count
            size -= k
            if k < n { primed = false }
        }

        func about() -> String {
            lock.withLock { String(format: "%.1f s, peak %d", Double(total) / Double(MeetRecorder.rate), peak) }
        }
    }

    /// Portrait, as the meeting is on the phone.
    static let W = 720
    static let H = 1280
    static let fps = 20
    private static let frameNs = UInt64(1_000_000_000 / fps)
    static let rate = 48_000
    private static let chunk = 1024
    fileprivate static let cushion = rate / 10 // 100 ms
    private static let cushionNs: Int64 = 100_000_000
    fileprivate static let backlog = rate * 3 / 10 // 300 ms
    private static let minFreeStart: Int64 = 300_000_000
    private static let minFreeRun: Int64 = 120_000_000
    private static let pad = 16
    private static let gap = 10
    /// As the screen (MeetViews.swift's stage share).
    private static let stageShare: CGFloat = 0.825
}
