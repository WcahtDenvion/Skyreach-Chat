import Foundation
import AVFoundation
import CoreImage
import CoreMedia
import UIKit
import VideoToolbox

// ───────────────────── squad live: camera → frames → screen ─────────────────────
//
// Mirrors android-app/.../LiveMedia.kt, byte for byte on the wire, so an iPhone can watch an
// Android phone's live and the other way round. What one segment carries before seal-ffi
// (live.rs) encrypts, signs and chains it:
//
//   "DLV1" | i64 wall_at_pts0_us | u16 width | u16 height | u16 sps_len | sps | u16 pps_len | pps
//          | u32 audio_rate (0 = no audio) | u8 channels | u16 asc_len | asc
//          | u32 frames | per frame: u8 track (1 video, 2 audio, 3 chat, 4 out, 5 show) | u8 flags (1 = key frame)
//                                    | i64 pts_us | u32 len | bytes
//
// A chat frame is one signed message (UTF-8 JSON, seal-ffi live.rs "comment") at the moment of
// the stream it was said, so every viewer shows it with that picture, and the segment's
// signature and chain cover it. Players that predate chat skip track 3.
//
// An "out" frame (track 4, UTF-8 JSON {"out": [identity prefix, …]}) lists who the streamer
// kicked out or banned. It rides in every segment of a public live, signed like the rest, so a
// removed viewer's app closes the live and turns them away if they come back. Older players skip it.
//
// A "show" frame (track 5, UTF-8 JSON {"show": {id, kind, mime, file, size, save, pieces}}) is in
// every segment while the streamer shows something from the live's folder (LiveShow.swift): what
// it is, and its sealed pieces on the relays. A segment without one: nothing is shown. Older
// players skip it.
//
// Little-endian. Video is H.264 baseline in ANNEX-B form (start codes, as Android's encoder
// writes it; sps/pps carry their start code too). VideoToolbox works in AVCC form (4-byte
// lengths), so this side converts both ways. Audio is AAC-LC, 44.1 kHz mono, raw packets.

/// One segment: about half a second. A key frame every second, so a new viewer starts fast.
let LIVE_SEG_MS: Int64 = 500
/// Segments per relay piece list (30 s). Small lists keep each viewer poll a few KB.
let LIVE_PART_SEGMENTS = 60
private let LIVE_FPS = 24
private let LIVE_AUDIO_RATE: Double = 44_100
/// AudioSpecificConfig of AAC-LC, 44.1 kHz, mono: what Android's encoder reports as csd-0.
private let LIVE_AAC_ASC = Data([0x12, 0x08])

struct LiveFrame {
    let track: UInt8 // 1 video, 2 audio, 3 chat
    let key: Bool
    let ptsUs: Int64
    let data: Data
}

struct LiveConfig {
    let width: Int
    let height: Int
    let sps: Data
    let pps: Data
    let audioRate: Int
    let channels: Int
    let asc: Data
    let wallAtPts0Us: Int64

    func sameVideo(_ o: LiveConfig?) -> Bool {
        guard let o else { return false }
        return o.width == width && o.height == height && o.sps == sps && o.pps == pps
    }

    func sameAudio(_ o: LiveConfig?) -> Bool {
        guard let o else { return false }
        return o.audioRate == audioRate && o.channels == channels && o.asc == asc
    }
}

private extension Data {
    mutating func appendLE<T: FixedWidthInteger>(_ v: T) {
        var le = v.littleEndian
        Swift.withUnsafeBytes(of: &le) { append(contentsOf: $0) }
    }

    mutating func appendBE32(_ v: UInt32) {
        var be = v.bigEndian
        Swift.withUnsafeBytes(of: &be) { append(contentsOf: $0) }
    }
}

private struct LEReader {
    let d: Data
    var i = 0

    init(_ d: Data) { self.d = Data(d) } // indices from 0, whatever slice came in

    mutating func bytes(_ n: Int) -> Data? {
        guard n >= 0, i + n <= d.count else { return nil }
        let out = d.subdata(in: i..<(i + n))
        i += n
        return out
    }

    mutating func int<T: FixedWidthInteger>(_: T.Type) -> T? {
        guard let b = bytes(MemoryLayout<T>.size) else { return nil }
        var v: T = 0
        _ = withUnsafeMutableBytes(of: &v) { b.copyBytes(to: $0) }
        return T(littleEndian: v)
    }
}

enum LiveFormat {
    private static let magic = Data("DLV1".utf8)

    static func write(_ c: LiveConfig, _ frames: [LiveFrame]) -> Data {
        var d = Data()
        d.reserveCapacity(48 + c.sps.count + c.pps.count + c.asc.count + frames.reduce(0) { $0 + 14 + $1.data.count })
        d.append(magic)
        d.appendLE(c.wallAtPts0Us)
        d.appendLE(UInt16(truncatingIfNeeded: c.width))
        d.appendLE(UInt16(truncatingIfNeeded: c.height))
        d.appendLE(UInt16(truncatingIfNeeded: c.sps.count))
        d.append(c.sps)
        d.appendLE(UInt16(truncatingIfNeeded: c.pps.count))
        d.append(c.pps)
        d.appendLE(UInt32(truncatingIfNeeded: c.audioRate))
        d.append(UInt8(truncatingIfNeeded: c.channels))
        d.appendLE(UInt16(truncatingIfNeeded: c.asc.count))
        d.append(c.asc)
        d.appendLE(UInt32(truncatingIfNeeded: frames.count))
        for f in frames {
            d.append(f.track)
            d.append(f.key ? 1 : 0)
            d.appendLE(f.ptsUs)
            d.appendLE(UInt32(truncatingIfNeeded: f.data.count))
            d.append(f.data)
        }
        return d
    }

    /// nil for anything malformed: a bad segment is skipped, never crashes the player.
    static func read(_ data: Data) -> (LiveConfig, [LiveFrame])? {
        var r = LEReader(data)
        guard let m = r.bytes(4), m == magic,
              let wall = r.int(Int64.self),
              let w = r.int(UInt16.self), let h = r.int(UInt16.self),
              let spsLen = r.int(UInt16.self), let sps = r.bytes(Int(spsLen)),
              let ppsLen = r.int(UInt16.self), let pps = r.bytes(Int(ppsLen)),
              let rate = r.int(UInt32.self), let ch = r.int(UInt8.self),
              let ascLen = r.int(UInt16.self), let asc = r.bytes(Int(ascLen)),
              let n = r.int(UInt32.self), n <= 10_000 else { return nil }
        var frames: [LiveFrame] = []
        frames.reserveCapacity(Int(n))
        for _ in 0..<n {
            guard let track = r.int(UInt8.self), let flags = r.int(UInt8.self),
                  let pts = r.int(Int64.self), let len = r.int(UInt32.self),
                  let bytes = r.bytes(Int(len)) else { return nil }
            frames.append(LiveFrame(track: track, key: flags & 1 == 1, ptsUs: pts, data: bytes))
        }
        let cfg = LiveConfig(width: Int(w), height: Int(h), sps: sps, pps: pps, audioRate: Int(rate),
                             channels: Int(ch), asc: asc, wallAtPts0Us: wall)
        return (cfg, frames)
    }
}

// ── H.264: Annex-B (the wire, Android) <-> AVCC (VideoToolbox) ──

/// The NAL units of an Annex-B buffer, without their start codes. No start code at all: the
/// buffer is taken as one unit.
func annexBUnits(_ d: Data) -> [Data] {
    let b = [UInt8](d)
    var starts: [(code: Int, payload: Int)] = []
    var i = 0
    while i + 3 <= b.count {
        if b[i] == 0, b[i + 1] == 0, b[i + 2] == 1 {
            starts.append((i, i + 3))
            i += 3
        } else if i + 4 <= b.count, b[i] == 0, b[i + 1] == 0, b[i + 2] == 0, b[i + 3] == 1 {
            starts.append((i, i + 4))
            i += 4
        } else {
            i += 1
        }
    }
    if starts.isEmpty { return b.isEmpty ? [] : [Data(b)] }
    var out: [Data] = []
    for (k, s) in starts.enumerated() {
        let end = k + 1 < starts.count ? starts[k + 1].code : b.count
        if end > s.payload { out.append(Data(b[s.payload..<end])) }
    }
    return out
}

/// Annex-B to AVCC (4-byte lengths) for VideoToolbox. Parameter sets and access unit
/// delimiters are left out: they travel in the segment header.
func annexBToAVCC(_ d: Data) -> Data {
    var out = Data()
    for nal in annexBUnits(d) {
        guard let first = nal.first else { continue }
        let type = first & 0x1f
        if type == 7 || type == 8 || type == 9 { continue }
        out.appendBE32(UInt32(nal.count))
        out.append(nal)
    }
    return out
}

/// AVCC (VideoToolbox) to Annex-B, as Android's encoder writes it.
func avccToAnnexB(_ d: Data) -> Data {
    let b = [UInt8](d)
    var out = Data()
    var i = 0
    while i + 4 <= b.count {
        let len = Int(b[i]) << 24 | Int(b[i + 1]) << 16 | Int(b[i + 2]) << 8 | Int(b[i + 3])
        i += 4
        guard len > 0, i + len <= b.count else { break }
        out.append(contentsOf: [0, 0, 0, 1])
        out.append(contentsOf: b[i..<(i + len)])
        i += len
    }
    return out
}

/// Host clock in microseconds since `t0`: the clock camera and microphone buffers are stamped
/// with (mach absolute time), so picture and sound line up from the moment they were captured.
private func hostUs(_ t: CMTime, since t0: UInt64) -> Int64 {
    let ns = CMTimeGetSeconds(t) * 1_000_000_000
    guard ns.isFinite, ns > Double(t0) else { return 0 }
    return Int64((ns - Double(t0)) / 1000)
}

// ─────────────────────────────── streamer ───────────────────────────────────

/// The streamer's side: camera and microphone in, half-second segments out (`onSegment`, on
/// the cutter's queue). Owns the capture session; the host screen shows `session` as its preview.
/// The chat list's live tile (Live.swift LiveThumbs): a square picture this many pixels a side, this often.
let LIVE_THUMB_SIDE = 200
private let LIVE_THUMB_EVERY_US: Int64 = 3_000_000

final class LiveEncoder: NSObject, AVCaptureVideoDataOutputSampleBufferDelegate,
    AVCaptureAudioDataOutputSampleBufferDelegate, @unchecked Sendable {
    let session = AVCaptureSession()
    private let sessionQueue = DispatchQueue(label: "denvion.live.session")
    private let videoQueue = DispatchQueue(label: "denvion.live.video")
    private let audioQueue = DispatchQueue(label: "denvion.live.audio")
    private let cutQueue = DispatchQueue(label: "denvion.live.cut")
    private let lock = NSLock()
    private let onSegment: (Data) -> Void
    private let t0 = DispatchTime.now().uptimeNanoseconds
    private func nowUs() -> Int64 { Int64((DispatchTime.now().uptimeNanoseconds &- t0) / 1000) }

    // guarded by lock
    private var running = true
    /// Gets a small square JPEG of the camera every few seconds (the chat list's live tile); nil: none.
    private var thumbSink: ((Data) -> Void)?
    private var pending: [LiveFrame] = []
    private var sps: Data?
    private var pps: Data?
    private var vw = 0
    private var vh = 0
    private var needKey = true
    private var forceKey = false
    private var audioOn = false
    private var mutedFlag = false
    private var camerasFound = -1
    private var encLatencyUs: Int64 = 0
    private var outFrame: Data?
    private var showData: Data?

    // video queue only
    private var compression: VTCompressionSession?
    private var lastFrameUs: Int64 = -1_000_000
    private var bitrate = 0

    // audio queue only
    private var aac: AVAudioConverter?
    private var aacFormat: AVAudioFormat?
    private var aacInput: AVAudioFormat?
    private var audioStartUs: Int64 = -1
    private var audioPackets: Int64 = 0

    // session queue only
    private var videoInput: AVCaptureDeviceInput?
    private var front = true

    /// The microphone, apart from the camera: iOS stops the camera when I leave the app, but with
    /// the audio background mode the microphone (and so the live) carries on.
    private let mic = AVAudioEngine()
    private var micOn = false

    private var cutTimer: DispatchSourceTimer?
    private var cuts = 0

    init(onSegment: @escaping (Data) -> Void) {
        self.onSegment = onSegment
        super.init()
    }

    var muted: Bool {
        get { lock.withLock { mutedFlag } }
        set { lock.withLock { mutedFlag = newValue } }
    }

    /// The signed "out" list (track 4) put into every segment; nil while nobody is out.
    var outList: Data? {
        get { lock.withLock { outFrame } }
        set { lock.withLock { outFrame = newValue } }
    }

    /// What the streamer shows from the folder (track 5) in every segment; nil while nothing is.
    var showFrame: Data? {
        get { lock.withLock { showData } }
        set { lock.withLock { showData = newValue } }
    }

    /// Cameras on this phone (-1 until the camera has started). With one, there is nothing to flip.
    var cameras: Int { lock.withLock { camerasFound } }

    private var isRunning: Bool { lock.withLock { running } }

    /// Start the camera (front first, or the only one there is) and, with `mic`, the microphone.
    func start(mic useMic: Bool) {
        if useMic, AVCaptureDevice.authorizationStatus(for: .audio) == .authorized { startMic() }
        sessionQueue.async { [self] in
            // The microphone runs on its own (startMic): the capture session must not take over the app's audio.
            session.automaticallyConfiguresApplicationAudioSession = false
            session.beginConfiguration()
            session.sessionPreset = .hd1280x720
            let frontCam = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .front)
            let backCam = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .back)
            lock.withLock { camerasFound = (frontCam != nil ? 1 : 0) + (backCam != nil ? 1 : 0) }
            front = frontCam != nil
            if let cam = frontCam ?? backCam, let input = try? AVCaptureDeviceInput(device: cam), session.canAddInput(input) {
                session.addInput(input)
                videoInput = input
            }
            let vout = AVCaptureVideoDataOutput()
            vout.videoSettings = [kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange]
            vout.alwaysDiscardsLateVideoFrames = true
            vout.setSampleBufferDelegate(self, queue: videoQueue)
            if session.canAddOutput(vout) { session.addOutput(vout) }
            session.commitConfiguration()
            upright()
            session.startRunning()
        }
        let t = DispatchSource.makeTimerSource(queue: cutQueue)
        t.schedule(deadline: .now() + .milliseconds(Int(LIVE_SEG_MS)), repeating: .milliseconds(Int(LIVE_SEG_MS)))
        t.setEventHandler { [weak self] in self?.cut() }
        t.resume()
        cutTimer = t
    }

    /// Upright frames (portrait): viewers need no rotation. Not mirrored: they see what the camera sees.
    private func upright() {
        for o in session.outputs {
            if let c = o.connection(with: .video), c.isVideoRotationAngleSupported(90) { c.videoRotationAngle = 90 }
        }
    }

    func flip() {
        sessionQueue.async { [self] in
            guard cameras > 1, let current = videoInput else { return }
            let want: AVCaptureDevice.Position = front ? .back : .front
            guard let cam = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: want),
                  let input = try? AVCaptureDeviceInput(device: cam) else { return }
            session.beginConfiguration()
            session.removeInput(current)
            if session.canAddInput(input) {
                session.addInput(input)
                videoInput = input
                front.toggle()
            } else {
                session.addInput(current)
            }
            session.commitConfiguration()
            upright()
            requestKeyFrame()
        }
    }

    /// A new viewer, or the key just changed: start a fresh picture now instead of within 1 s.
    func requestKeyFrame() { lock.withLock { forceKey = true } }

    /// Uploads falling behind: spend fewer bits (and back up again when they catch up).
    func scaleBitrate(_ factor: Double) {
        videoQueue.async { [self] in
            guard let c = compression, bitrate > 0 else { return }
            let target = max(250_000, Int(Double(bitrate) * factor))
            VTSessionSetProperty(c, key: kVTCompressionPropertyKey_AverageBitRate, value: NSNumber(value: target))
        }
    }

    /// The microphone through AVAudioEngine: keeps recording in the background (UIBackgroundModes
    /// audio), which keeps the app, and the live, running while I'm in another app.
    private func startMic() {
        do {
            let audio = AVAudioSession.sharedInstance()
            try audio.setCategory(.playAndRecord, mode: .default, options: [.defaultToSpeaker, .allowBluetooth, .mixWithOthers])
            try audio.setActive(true)
            let input = mic.inputNode
            let format = input.outputFormat(forBus: 0)
            guard format.sampleRate > 0, format.channelCount > 0 else {
                print("Live: audio off (no microphone input)")
                return
            }
            input.installTap(onBus: 0, bufferSize: 4096, format: format) { [weak self] buf, when in
                guard let self, let copy = AVAudioPCMBuffer(pcmFormat: buf.format, frameCapacity: buf.frameLength) else { return }
                copy.frameLength = buf.frameLength
                let src = UnsafeMutableAudioBufferListPointer(UnsafeMutablePointer(mutating: buf.audioBufferList))
                let dst = UnsafeMutableAudioBufferListPointer(copy.mutableAudioBufferList)
                for (s, d) in zip(src, dst) {
                    if let sp = s.mData, let dp = d.mData { memcpy(dp, sp, Int(min(s.mDataByteSize, d.mDataByteSize))) }
                }
                let firstUs: Int64
                if when.isHostTimeValid {
                    firstUs = Int64(AVAudioTime.seconds(forHostTime: when.hostTime) * 1_000_000) - Int64(self.t0 / 1000)
                } else {
                    firstUs = self.nowUs()
                }
                self.audioQueue.async { self.encodePCM(copy, firstUs: firstUs) }
            }
            try mic.start()
            micOn = true
        } catch {
            print("Live: audio off (\(error.localizedDescription))")
        }
    }

    func stop() {
        lock.withLock { running = false }
        if micOn {
            mic.inputNode.removeTap(onBus: 0)
            mic.stop()
            micOn = false
            try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
        }
        cutTimer?.cancel()
        cutTimer = nil
        sessionQueue.async { [self] in session.stopRunning() }
        videoQueue.async { [self] in
            if let c = compression { VTCompressionSessionInvalidate(c) }
            compression = nil
        }
    }

    // ── video ──

    /// Who gets the camera's small square picture every 3 s (the chat list's live tile); nil: nobody.
    var onThumb: ((Data) -> Void)? {
        get { lock.withLock { thumbSink } }
        set { lock.withLock { thumbSink = newValue } }
    }
    // on the video queue
    private var thumbAtUs: Int64 = -LIVE_THUMB_EVERY_US
    private lazy var thumbContext = CIContext()

    /// The middle of a camera frame (upright, as viewers see it), LIVE_THUMB_SIDE square, as a JPEG.
    private func thumbJPEG(_ px: CVPixelBuffer) -> Data? {
        let img = CIImage(cvPixelBuffer: px)
        let e = img.extent
        let side = min(e.width, e.height)
        guard side > 0 else { return nil }
        let crop = img.cropped(to: CGRect(x: e.midX - side / 2, y: e.midY - side / 2, width: side, height: side))
        let s = CGFloat(LIVE_THUMB_SIDE) / side
        let small = crop
            .transformed(by: CGAffineTransform(translationX: -crop.extent.minX, y: -crop.extent.minY))
            .transformed(by: CGAffineTransform(scaleX: s, y: s))
        let out = CGRect(x: 0, y: 0, width: LIVE_THUMB_SIDE, height: LIVE_THUMB_SIDE)
        guard let cg = thumbContext.createCGImage(small, from: out) else { return nil }
        return UIImage(cgImage: cg).jpegData(compressionQuality: 0.72)
    }

    func captureOutput(_ output: AVCaptureOutput, didOutput sb: CMSampleBuffer, from connection: AVCaptureConnection) {
        if output is AVCaptureAudioDataOutput {
            onAudio(sb)
            return
        }
        guard isRunning, let px = CMSampleBufferGetImageBuffer(sb) else { return }
        let t = hostUs(CMSampleBufferGetPresentationTimeStamp(sb), since: t0)
        if t - lastFrameUs < 1_000_000 / Int64(LIVE_FPS) - 8_000 { return } // keep to ~24 fps
        if let give = onThumb, t - thumbAtUs >= LIVE_THUMB_EVERY_US {
            thumbAtUs = t
            if let jpg = thumbJPEG(px) { give(jpg) }
        }
        let w = CVPixelBufferGetWidth(px) & ~1
        let h = CVPixelBufferGetHeight(px) & ~1
        let size = lock.withLock { (vw, vh) }
        if compression == nil || w != size.0 || h != size.1 { startVideo(w, h) } // first frame, or the camera flipped
        guard let cs = compression else { return }
        let force = lock.withLock { () -> Bool in
            let f = forceKey
            forceKey = false
            return f
        }
        let props: CFDictionary? = force ? [kVTEncodeFrameOptionKey_ForceKeyFrame as String: true] as CFDictionary : nil
        let status = VTCompressionSessionEncodeFrame(
            cs, imageBuffer: px, presentationTimeStamp: CMTime(value: t, timescale: 1_000_000),
            duration: .invalid, frameProperties: props, infoFlagsOut: nil
        ) { [weak self] status, _, sample in
            guard status == noErr, let sample, let self else { return }
            self.encoded(sample)
        }
        if status == noErr {
            lastFrameUs = t
        } else if status == kVTInvalidSessionErr {
            // iOS dropped the encoder while I was in another app: a new one with the next frame.
            compression = nil
            print("Live: video encoder reset after the background")
        }
    }

    private func startVideo(_ w: Int, _ h: Int) {
        if let old = compression {
            VTCompressionSessionCompleteFrames(old, untilPresentationTimeStamp: .invalid)
            VTCompressionSessionInvalidate(old)
        }
        compression = nil
        lock.withLock {
            vw = w; vh = h
            sps = nil; pps = nil
            needKey = true
        }
        bitrate = min(2_500_000, max(500_000, Int(Double(w * h) * 1.6))) // 720x1280 ≈ 1.5 Mbit/s
        var made: VTCompressionSession?
        let st = VTCompressionSessionCreate(
            allocator: nil, width: Int32(w), height: Int32(h), codecType: kCMVideoCodecType_H264,
            encoderSpecification: nil, imageBufferAttributes: nil, compressedDataAllocator: nil,
            outputCallback: nil, refcon: nil, compressionSessionOut: &made
        )
        guard st == noErr, let s = made else {
            print("Live: no video encoder (\(st))")
            return
        }
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_RealTime, value: kCFBooleanTrue)
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_ProfileLevel, value: kVTProfileLevel_H264_Baseline_AutoLevel)
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_AllowFrameReordering, value: kCFBooleanFalse)
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_MaxKeyFrameIntervalDuration, value: NSNumber(value: 1))
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_MaxKeyFrameInterval, value: NSNumber(value: LIVE_FPS))
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_ExpectedFrameRate, value: NSNumber(value: LIVE_FPS))
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_AverageBitRate, value: NSNumber(value: bitrate))
        VTCompressionSessionPrepareToEncodeFrames(s)
        compression = s
        print("Live: video encoder H.264 \(w)x\(h) at \(bitrate / 1000) kbit/s")
    }

    private func encoded(_ sample: CMSampleBuffer) {
        var key = true
        if let arr = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: false) as? [[CFString: Any]],
           let first = arr.first {
            key = !((first[kCMSampleAttachmentKey_NotSync] as? Bool) ?? false)
        }
        if key, let fmt = CMSampleBufferGetFormatDescription(sample) { readParameterSets(fmt) }
        guard let block = CMSampleBufferGetDataBuffer(sample) else { return }
        let length = CMBlockBufferGetDataLength(block)
        guard length > 0 else { return }
        var avcc = Data(count: length)
        let copied = avcc.withUnsafeMutableBytes { buf -> OSStatus in
            guard let base = buf.baseAddress else { return -1 }
            return CMBlockBufferCopyDataBytes(block, atOffset: 0, dataLength: length, destination: base)
        }
        guard copied == noErr else { return }
        let pts = CMSampleBufferGetPresentationTimeStamp(sample)
        let ptsUs = pts.timescale == 1_000_000 ? pts.value : Int64(CMTimeGetSeconds(pts) * 1_000_000)
        lock.withLock { encLatencyUs = nowUs() - ptsUs }
        add(LiveFrame(track: 1, key: key, ptsUs: ptsUs, data: avccToAnnexB(avcc)))
    }

    /// SPS and PPS from the encoder's format, with start codes (Annex-B, as on the wire).
    private func readParameterSets(_ fmt: CMFormatDescription) {
        var count = 0
        guard CMVideoFormatDescriptionGetH264ParameterSetAtIndex(
            fmt, parameterSetIndex: 0, parameterSetPointerOut: nil, parameterSetSizeOut: nil,
            parameterSetCountOut: &count, nalUnitHeaderLengthOut: nil
        ) == noErr, count >= 2 else { return }
        var sets: [Data] = []
        for i in 0..<2 {
            var p: UnsafePointer<UInt8>?
            var size = 0
            guard CMVideoFormatDescriptionGetH264ParameterSetAtIndex(
                fmt, parameterSetIndex: i, parameterSetPointerOut: &p, parameterSetSizeOut: &size,
                parameterSetCountOut: nil, nalUnitHeaderLengthOut: nil
            ) == noErr, let p else { return }
            sets.append(Data([0, 0, 0, 1]) + Data(bytes: p, count: size))
        }
        lock.withLock {
            sps = sets[0]
            pps = sets[1]
        }
    }

    // ── audio ──

    private func onAudio(_ sb: CMSampleBuffer) {
        guard isRunning, let desc = CMSampleBufferGetFormatDescription(sb),
              let asbd = CMAudioFormatDescriptionGetStreamBasicDescription(desc),
              let inFormat = AVAudioFormat(streamDescription: asbd) else { return }
        let frames = AVAudioFrameCount(CMSampleBufferGetNumSamples(sb))
        guard frames > 0, let pcm = AVAudioPCMBuffer(pcmFormat: inFormat, frameCapacity: frames) else { return }
        pcm.frameLength = frames
        guard CMSampleBufferCopyPCMDataIntoAudioBufferList(sb, at: 0, frameCount: Int32(frames), into: pcm.mutableAudioBufferList) == noErr else { return }
        encodePCM(pcm, firstUs: hostUs(CMSampleBufferGetPresentationTimeStamp(sb), since: t0))
    }

    /// Microphone sound (any PCM format) to AAC packets on the live's clock. Audio queue only.
    private func encodePCM(_ pcm: AVAudioPCMBuffer, firstUs: Int64) {
        guard isRunning else { return }
        let inFormat = pcm.format
        if muted {
            for buf in UnsafeMutableAudioBufferListPointer(pcm.mutableAudioBufferList) {
                if let p = buf.mData { memset(p, 0, Int(buf.mDataByteSize)) }
            }
        }
        if aac == nil || aacInput != inFormat {
            var out = AudioStreamBasicDescription(
                mSampleRate: LIVE_AUDIO_RATE, mFormatID: kAudioFormatMPEG4AAC,
                mFormatFlags: AudioFormatFlags(MPEG4ObjectID.AAC_LC.rawValue), mBytesPerPacket: 0,
                mFramesPerPacket: 1024, mBytesPerFrame: 0, mChannelsPerFrame: 1, mBitsPerChannel: 0, mReserved: 0
            )
            guard let outFormat = AVAudioFormat(streamDescription: &out),
                  let conv = AVAudioConverter(from: inFormat, to: outFormat) else {
                print("Live: audio off (no AAC encoder for \(inFormat))")
                return
            }
            conv.bitRate = 64_000
            aac = conv
            aacFormat = outFormat
            aacInput = inFormat
        }
        if audioStartUs < 0 { audioStartUs = firstUs }
        guard let conv = aac, let outFormat = aacFormat else { return }
        var given = false
        while true {
            let out = AVAudioCompressedBuffer(format: outFormat, packetCapacity: 8, maximumPacketSize: max(conv.maximumOutputPacketSize, 1536))
            var err: NSError?
            let status = conv.convert(to: out, error: &err) { _, inStatus in
                if given {
                    inStatus.pointee = .noDataNow
                    return nil
                }
                given = true
                inStatus.pointee = .haveData
                return pcm
            }
            for i in 0..<Int(out.packetCount) {
                guard let d = out.packetDescriptions?[i], d.mDataByteSize > 0 else { continue }
                let bytes = Data(bytes: out.data.advanced(by: Int(d.mStartOffset)), count: Int(d.mDataByteSize))
                // AAC packets are 1024 samples each: their times follow from the first one.
                let pts = audioStartUs + audioPackets * 1024 * 1_000_000 / Int64(LIVE_AUDIO_RATE)
                audioPackets += 1
                lock.withLock { audioOn = true }
                add(LiveFrame(track: 2, key: true, ptsUs: pts, data: bytes))
            }
            if status != .haveData { break } // input used up: wait for the next buffer
        }
    }

    // ── segments ──

    /// A signed chat message (live.rs comment JSON): into the segment being filled now.
    func addChat(_ comment: String) {
        let f = LiveFrame(track: 3, key: false, ptsUs: nowUs(), data: Data(comment.utf8))
        lock.withLock { pending.append(f) }
    }

    private func add(_ f: LiveFrame) {
        lock.withLock {
            if f.track == 1 {
                if needKey && !f.key { return } // a viewer can only start from a key frame
                if f.key { needKey = false }
            } else if sps == nil || needKey {
                return // no picture yet: start the stream with one
            }
            pending.append(f)
        }
    }

    private func cut() {
        let taken = lock.withLock { () -> (frames: [LiveFrame], sps: Data?, pps: Data?, w: Int, h: Int, audio: Bool, enc: Int64, out: Data?, show: Data?) in
            // no picture yet: keep what is waiting (a chat message, say) for the first segment
            guard sps != nil, pps != nil else { return ([], nil, nil, 0, 0, false, 0, nil, nil) }
            let f = pending.sorted { $0.ptsUs < $1.ptsUs }
            pending.removeAll()
            return (f, sps, pps, vw, vh, audioOn, encLatencyUs, outFrame, showData)
        }
        guard !taken.frames.isEmpty, let s = taken.sps, let p = taken.pps else { return }
        let cfg = LiveConfig(
            width: taken.w, height: taken.h, sps: s, pps: p,
            audioRate: taken.audio ? Int(LIVE_AUDIO_RATE) : 0, channels: taken.audio ? 1 : 0,
            asc: taken.audio ? LIVE_AAC_ASC : Data(),
            wallAtPts0Us: Int64(Date().timeIntervalSince1970 * 1_000_000) - nowUs()
        )
        var kept = taken.audio ? taken.frames : taken.frames.filter { $0.track != 2 }
        if let last = kept.last {
            if let out = taken.out { kept.append(LiveFrame(track: 4, key: false, ptsUs: last.ptsUs, data: out)) }
            if let show = taken.show { kept.append(LiveFrame(track: 5, key: false, ptsUs: last.ptsUs, data: show)) }
        }
        if !kept.isEmpty { onSegment(LiveFormat.write(cfg, kept)) }
        if cuts % 20 == 0, let newest = taken.frames.last(where: { $0.track == 1 })?.ptsUs {
            print("Live: cut \(kept.count) frames, newest picture \((nowUs() - newest) / 1000) ms old, encoder \(taken.enc / 1000) ms")
        }
        cuts += 1
    }
}

// ─────────────────────────────── viewer ─────────────────────────────────────

/// The viewer's side: segments in, picture and sound out. Same clock as the Android player:
/// the picture is held to a clock that starts BUFFER behind the newest frame, sound follows the
/// same clock; falling far behind jumps to the newest key frame. Pictures are decoded and shown
/// by an AVSampleBufferDisplayLayer, each one handed over at its time on that clock.
final class LivePlayer: @unchecked Sendable {
    /// Put this layer on screen (LiveWatchView).
    let layer = AVSampleBufferDisplayLayer()

    private let lock = NSLock()
    private var running = true
    private var vq: [LiveFrame] = []
    private var aq: [LiveFrame] = []
    /// Chat messages, handed to `onChat` when the picture reaches their moment.
    private var cq: [LiveFrame] = []
    private var chatHandler: ((String) -> Void)?
    private var cfg: LiveConfig?
    private var holdingFlag = false
    // clock: media time = clockPts + (now - clockWall); all under lock
    private var clockPts = Int64.min
    private var clockWall: Int64 = 0
    private var newestPts = Int64.min
    private var newestAt: Int64 = 0
    private var shownPts = Int64.min
    private var dropBefore = Int64.min
    private var sizeSeen: (Int, Int)?

    // video thread only
    private var videoFormat: CMVideoFormatDescription?
    private var videoCfg: LiveConfig?

    // audio thread only
    private let engine = AVAudioEngine()
    private let node = AVAudioPlayerNode()
    private var aacDecoder: AVAudioConverter?
    private var aacFormat: AVAudioFormat?
    private var pcmFormat: AVAudioFormat?
    private var audioCfg: LiveConfig?

    private static let JITTER_US: Int64 = 300_000
    private static let LATE_US: Int64 = 250_000
    private static let BUFFER_US: Int64 = LIVE_SEG_MS * 1000 + JITTER_US
    private static let MAX_BEHIND_US: Int64 = BUFFER_US + 900_000
    private static let AUDIO_LEAD_US: Int64 = 60_000

    init() {
        layer.videoGravity = .resizeAspect
        layer.backgroundColor = UIColor.black.cgColor
        let v = Thread { [weak self] in self?.runVideo() }
        v.name = "live-vdec"
        v.start()
        let a = Thread { [weak self] in self?.runAudio() }
        a.name = "live-adec"
        a.start()
    }

    private func wallUs() -> Int64 { Int64(DispatchTime.now().uptimeNanoseconds / 1000) }
    private var isRunning: Bool { lock.withLock { running } }

    /// Under lock.
    private func clockLocked() -> Int64 {
        clockPts == Int64.min ? Int64.min : clockPts + (wallUs() - clockWall)
    }

    /// While true nothing starts playing: the viewer is still loading the segments it joins with.
    var holding: Bool {
        get { lock.withLock { holdingFlag } }
        set { lock.withLock { holdingFlag = newValue } }
    }

    /// Picture size once known (for the screen's aspect ratio).
    var size: (Int, Int)? { lock.withLock { sizeSeen } }

    /// A chat message (signed JSON) whose moment of the stream is on screen now. Video thread.
    var onChat: ((String) -> Void)? {
        get { lock.withLock { chatHandler } }
        set { lock.withLock { chatHandler = newValue } }
    }

    private func chatUpTo(_ pts: Int64) {
        let (due, handler) = lock.withLock { () -> ([LiveFrame], ((String) -> Void)?) in
            var out: [LiveFrame] = []
            while let f = cq.first, f.ptsUs <= pts { out.append(cq.removeFirst()) }
            return (out, chatHandler)
        }
        guard let handler else { return }
        for f in due { handler(String(decoding: f.data, as: UTF8.self)) }
    }

    /// Camera to screen, in ms, from the streamer's wall clock (phones keep network time).
    func delayMs() -> Int64 {
        lock.withLock {
            guard let c = cfg, shownPts != Int64.min else { return -1 }
            return (Int64(Date().timeIntervalSince1970 * 1_000_000) - (c.wallAtPts0Us + shownPts)) / 1000
        }
    }

    func push(_ c: LiveConfig, _ frames: [LiveFrame]) {
        lock.withLock {
            cfg = c
            sizeSeen = (c.width, c.height)
            for f in frames {
                if f.track == 1 {
                    vq.append(f)
                } else if f.track == 2 && c.audioRate > 0 {
                    aq.append(f)
                } else if f.track == 3 {
                    cq.append(f)
                }
                if f.track == 1 && f.ptsUs > newestPts {
                    newestPts = f.ptsUs
                    newestAt = wallUs()
                }
            }
            // Fell far behind (a stall, or late frames that pushed the clock back): skip to the
            // newest key frame. The restart lands BUFFER_US behind again.
            let now = clockLocked()
            if now != Int64.min, newestPts - now > LivePlayer.MAX_BEHIND_US,
               let lastKey = vq.lastIndex(where: { $0.key }), lastKey > 0 {
                let keyPts = vq[lastKey].ptsUs
                vq.removeFirst(lastKey)
                while let a = aq.first, a.ptsUs < keyPts { aq.removeFirst() }
                clockPts = Int64.min
                print("Live: behind live, skipped ahead to the newest key frame")
            }
        }
    }

    func release() {
        lock.withLock {
            running = false
            vq.removeAll()
            aq.removeAll()
            cq.removeAll()
            chatHandler = nil
        }
        layer.sampleBufferRenderer.flush(removingDisplayedImage: true, completionHandler: nil)
    }

    // ── video ──

    private func runVideo() {
        while isRunning {
            let state = lock.withLock { (cfg, holdingFlag) }
            guard let c = state.0, !state.1 else {
                Thread.sleep(forTimeInterval: 0.01)
                continue
            }
            if videoFormat == nil || !c.sameVideo(videoCfg) {
                // first segment, or the streamer's camera changed size: a new format, from a key frame
                let empty = lock.withLock { () -> Bool in
                    while let f = vq.first, !f.key { vq.removeFirst() }
                    return vq.isEmpty
                }
                if empty {
                    Thread.sleep(forTimeInterval: 0.01)
                    continue
                }
                guard let fmt = makeFormat(c) else {
                    lock.withLock { if !vq.isEmpty { vq.removeFirst() } }
                    continue
                }
                layer.sampleBufferRenderer.flush()
                videoFormat = fmt
                videoCfg = c
            }
            guard let fmt = videoFormat, let f = lock.withLock({ vq.first }) else {
                Thread.sleep(forTimeInterval: 0.005)
                continue
            }
            var show = true
            lock.withLock {
                if clockPts == Int64.min {
                    // Start near live: BUFFER_US behind the newest frame as of when it arrived,
                    // however far back the key frame we start decoding from, and however long
                    // loading took since (never past the edge).
                    let rawSince = wallUs() - newestAt
                    let since = min(max(rawSince, 0), LivePlayer.BUFFER_US - LivePlayer.JITTER_US)
                    let start = max(f.ptsUs - LivePlayer.JITTER_US, newestPts - LivePlayer.BUFFER_US + since)
                    clockPts = start
                    clockWall = wallUs()
                    dropBefore = start
                    print("Live: play from \((newestPts - start) / 1000) ms behind the newest frame (it came \(rawSince / 1000) ms ago)")
                }
                if f.ptsUs < dropBefore {
                    show = false // decoded (later frames need it), not shown
                } else {
                    // A frame that is already late after a stall: restart the clock there.
                    let late = clockLocked() - f.ptsUs
                    if late > LivePlayer.LATE_US {
                        clockPts = f.ptsUs - LivePlayer.JITTER_US / 2
                        clockWall = wallUs()
                        print("Live: frame \(late / 1000) ms late, clock moved back")
                    }
                }
            }
            if show {
                while isRunning {
                    let wait = lock.withLock { () -> Int64 in
                        let now = clockLocked()
                        return now == Int64.min ? 0 : f.ptsUs - now
                    }
                    if wait <= 0 { break }
                    Thread.sleep(forTimeInterval: Double(min(wait, 20_000)) / 1_000_000)
                }
            }
            let renderer = layer.sampleBufferRenderer
            if renderer.status == .failed || renderer.requiresFlushToResumeDecoding {
                renderer.flush()
                videoFormat = nil // restart from the next key frame
                lock.withLock { if !vq.isEmpty { vq.removeFirst() } }
                continue
            }
            if let sb = sampleBuffer(f, fmt, show: show) { renderer.enqueue(sb) }
            lock.withLock {
                if !vq.isEmpty { vq.removeFirst() }
                if show { shownPts = f.ptsUs }
            }
            chatUpTo(f.ptsUs) // said before I joined (not shown) comes at once, the rest with its picture
        }
    }

    private func makeFormat(_ c: LiveConfig) -> CMVideoFormatDescription? {
        guard let sps = annexBUnits(c.sps).first, let pps = annexBUnits(c.pps).first else { return nil }
        var fmt: CMVideoFormatDescription?
        let status = sps.withUnsafeBytes { s -> OSStatus in
            pps.withUnsafeBytes { p -> OSStatus in
                guard let sp = s.bindMemory(to: UInt8.self).baseAddress,
                      let pp = p.bindMemory(to: UInt8.self).baseAddress else { return -1 }
                let pointers: [UnsafePointer<UInt8>] = [sp, pp]
                let sizes: [Int] = [sps.count, pps.count]
                return CMVideoFormatDescriptionCreateFromH264ParameterSets(
                    allocator: kCFAllocatorDefault, parameterSetCount: 2, parameterSetPointers: pointers,
                    parameterSetSizes: sizes, nalUnitHeaderLength: 4, formatDescriptionOut: &fmt
                )
            }
        }
        return status == noErr ? fmt : nil
    }

    private func sampleBuffer(_ f: LiveFrame, _ fmt: CMVideoFormatDescription, show: Bool) -> CMSampleBuffer? {
        let avcc = annexBToAVCC(f.data)
        let len = avcc.count
        guard len > 0 else { return nil }
        var block: CMBlockBuffer?
        guard CMBlockBufferCreateWithMemoryBlock(
            allocator: kCFAllocatorDefault, memoryBlock: nil, blockLength: len, blockAllocator: kCFAllocatorDefault,
            customBlockSource: nil, offsetToData: 0, dataLength: len, flags: 0, blockBufferOut: &block
        ) == noErr, let block else { return nil }
        let copied = avcc.withUnsafeBytes { b -> OSStatus in
            guard let base = b.baseAddress else { return -1 }
            return CMBlockBufferReplaceDataBytes(with: base, blockBuffer: block, offsetIntoDestination: 0, dataLength: len)
        }
        guard copied == noErr else { return nil }
        var timing = CMSampleTimingInfo(duration: .invalid,
                                        presentationTimeStamp: CMTime(value: f.ptsUs, timescale: 1_000_000),
                                        decodeTimeStamp: .invalid)
        var sizeArray = [len]
        var sb: CMSampleBuffer?
        guard CMSampleBufferCreateReady(
            allocator: kCFAllocatorDefault, dataBuffer: block, formatDescription: fmt, sampleCount: 1,
            sampleTimingEntryCount: 1, sampleTimingArray: &timing, sampleSizeEntryCount: 1,
            sampleSizeArray: &sizeArray, sampleBufferOut: &sb
        ) == noErr, let sb else { return nil }
        // Timing is ours (the clock above): show each frame the moment it is handed over.
        if let arr = CMSampleBufferGetSampleAttachmentsArray(sb, createIfNecessary: true), CFArrayGetCount(arr) > 0 {
            let dict = unsafeBitCast(CFArrayGetValueAtIndex(arr, 0), to: CFMutableDictionary.self)
            func set(_ key: CFString) {
                CFDictionarySetValue(dict, Unmanaged.passUnretained(key).toOpaque(),
                                     Unmanaged.passUnretained(kCFBooleanTrue).toOpaque())
            }
            set(kCMSampleAttachmentKey_DisplayImmediately)
            if !show { set(kCMSampleAttachmentKey_DoNotDisplay) }
            if !f.key { set(kCMSampleAttachmentKey_NotSync) }
        }
        return sb
    }

    // ── audio ──

    private func runAudio() {
        defer {
            node.stop()
            engine.stop()
        }
        while isRunning {
            let state = lock.withLock { (cfg, clockLocked(), dropBefore) }
            guard let c = state.0, c.audioRate > 0, state.1 != Int64.min else {
                Thread.sleep(forTimeInterval: 0.01)
                continue
            }
            if aacDecoder == nil || !c.sameAudio(audioCfg) {
                if !startAudio(c) {
                    audioCfg = c // don't retry on every pass; a new config tries again
                    Thread.sleep(forTimeInterval: 0.2)
                    continue
                }
            }
            guard let dec = aacDecoder, let inFmt = aacFormat, let outFmt = pcmFormat else {
                Thread.sleep(forTimeInterval: 0.05)
                continue
            }
            let now = state.1
            guard let f = lock.withLock({ aq.first }) else {
                Thread.sleep(forTimeInterval: 0.005)
                continue
            }
            if f.ptsUs < max(now - 400_000, state.2) { // stale: drop
                lock.withLock { if !aq.isEmpty { aq.removeFirst() } }
                continue
            }
            if f.ptsUs > now + LivePlayer.AUDIO_LEAD_US { // not yet
                Thread.sleep(forTimeInterval: 0.005)
                continue
            }
            lock.withLock { if !aq.isEmpty { aq.removeFirst() } }
            if let pcm = decode(f, dec, inFmt, outFmt) { node.scheduleBuffer(pcm, completionHandler: nil) }
        }
    }

    private func startAudio(_ c: LiveConfig) -> Bool {
        let ch = AVAudioChannelCount(max(1, c.channels))
        var asbd = AudioStreamBasicDescription(
            mSampleRate: Float64(c.audioRate), mFormatID: kAudioFormatMPEG4AAC,
            mFormatFlags: AudioFormatFlags(MPEG4ObjectID.AAC_LC.rawValue), mBytesPerPacket: 0,
            mFramesPerPacket: 1024, mBytesPerFrame: 0, mChannelsPerFrame: ch, mBitsPerChannel: 0, mReserved: 0
        )
        guard let inFmt = AVAudioFormat(streamDescription: &asbd),
              let outFmt = AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: Double(c.audioRate),
                                         channels: ch, interleaved: false),
              let dec = AVAudioConverter(from: inFmt, to: outFmt) else { return false }
        engine.stop()
        if node.engine == nil { engine.attach(node) }
        engine.disconnectNodeOutput(node)
        engine.connect(node, to: engine.mainMixerNode, format: outFmt)
        do {
            try AVAudioSession.sharedInstance().setCategory(.playback, mode: .moviePlayback)
            try AVAudioSession.sharedInstance().setActive(true)
            try engine.start()
        } catch {
            print("Live: sound off (\(error.localizedDescription))")
            return false
        }
        node.play()
        aacDecoder = dec
        aacFormat = inFmt
        pcmFormat = outFmt
        audioCfg = c
        return true
    }

    private func decode(_ f: LiveFrame, _ dec: AVAudioConverter, _ inFmt: AVAudioFormat, _ outFmt: AVAudioFormat) -> AVAudioPCMBuffer? {
        guard !f.data.isEmpty else { return nil }
        let cb = AVAudioCompressedBuffer(format: inFmt, packetCapacity: 1, maximumPacketSize: f.data.count)
        f.data.withUnsafeBytes { b in
            if let base = b.baseAddress { cb.data.copyMemory(from: base, byteCount: f.data.count) }
        }
        cb.packetDescriptions?.pointee = AudioStreamPacketDescription(mStartOffset: 0, mVariableFramesInPacket: 0,
                                                                       mDataByteSize: UInt32(f.data.count))
        cb.packetCount = 1
        cb.byteLength = UInt32(f.data.count)
        guard let out = AVAudioPCMBuffer(pcmFormat: outFmt, frameCapacity: 2048) else { return nil }
        var given = false
        var err: NSError?
        _ = dec.convert(to: out, error: &err) { _, st in
            if given {
                st.pointee = .noDataNow
                return nil
            }
            given = true
            st.pointee = .haveData
            return cb
        }
        return out.frameLength > 0 ? out : nil
    }
}
