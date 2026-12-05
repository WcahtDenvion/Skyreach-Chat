import CoreVideo
import Foundation
import UIKit
import WebRTC

// ───────────────────── a test picture in place of the Simulator's camera ─────────────────────
//
// The iOS Simulator has no camera, and Android Studio's emulators all film the same virtual room, so
// in a test meeting you can't tell whose video is whose. On the Simulator (MeetRtc.onSimulator) the
// meeting sends this instead: the device's own colour, its name, the Denvion name and a running
// clock, so it's plain at a glance who is on screen and that the video is live. Real iPhones always
// use their camera. Same on Android (MeetTestPicture.kt, on emulators).

/// Distinct, bright enough for white text. Each device picks one from its name (same list as Android).
private let TEST_COLOURS: [(CGFloat, CGFloat, CGFloat)] = [
    (0x1E, 0x6F, 0xD9), // blue
    (0xE0, 0x70, 0x1A), // orange
    (0x2E, 0x9E, 0x4F), // green
    (0x9B, 0x3F, 0xD1), // purple
    (0xD1, 0x3F, 0x5B), // red
    (0x13, 0x8A, 0x8A), // teal
]

/// Portrait, as a phone held upright sends: it fills the tall tiles without cutting the words off.
private let TEST_W = 360
private let TEST_H = 640
private let TEST_FPS = 15

final class MeetTestPicture: @unchecked Sendable {
    private let source: RTCVideoSource
    private let capturer: RTCVideoCapturer
    private let denvionName: String
    /// The Simulator's device name ("iPhone 16"), else the phone's name.
    private let device: String
    private let colour: UIColor
    private let q = DispatchQueue(label: "meet-test-picture")
    // Only `q` touches these.
    private var timer: DispatchSourceTimer?
    private var n = 0
    private let clock: DateFormatter = {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "HH:mm:ss.S"
        return f
    }()

    init(source: RTCVideoSource, denvionName: String) {
        self.source = source
        capturer = RTCVideoCapturer(delegate: source)
        self.denvionName = denvionName
        let env = ProcessInfo.processInfo.environment
        device = env["SIMULATOR_DEVICE_NAME"] ?? "iPhone"
        // A stable pick (Swift's hashValue changes every launch): two Simulators of the same model
        // still differ by their UDID.
        let seed = (env["SIMULATOR_UDID"] ?? device).unicodeScalars.reduce(0) { $0 &+ Int($1.value) }
        let c = TEST_COLOURS[seed % TEST_COLOURS.count]
        colour = UIColor(red: c.0 / 255, green: c.1 / 255, blue: c.2 / 255, alpha: 1)
    }

    func start() {
        q.async { [self] in
            if timer != nil { return }
            let t = DispatchSource.makeTimerSource(queue: q)
            t.schedule(deadline: .now(), repeating: .milliseconds(1000 / TEST_FPS))
            t.setEventHandler { [weak self] in self?.frame() }
            t.resume()
            timer = t
        }
    }

    func stop() {
        q.sync {
            timer?.cancel()
            timer = nil
        }
    }

    private func frame() {
        var pb: CVPixelBuffer?
        let attrs = [kCVPixelBufferIOSurfacePropertiesKey as String: [String: Any]()] as CFDictionary
        guard CVPixelBufferCreate(kCFAllocatorDefault, TEST_W, TEST_H, kCVPixelFormatType_32BGRA, attrs, &pb) == kCVReturnSuccess,
              let pb else { return }
        CVPixelBufferLockBaseAddress(pb, [])
        defer { CVPixelBufferUnlockBaseAddress(pb, []) }
        guard let ctx = CGContext(
            data: CVPixelBufferGetBaseAddress(pb), width: TEST_W, height: TEST_H, bitsPerComponent: 8,
            bytesPerRow: CVPixelBufferGetBytesPerRow(pb), space: CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGImageAlphaInfo.premultipliedFirst.rawValue | CGBitmapInfo.byteOrder32Little.rawValue
        ) else { return }
        // UIKit draws top-down; a bitmap context counts from the bottom.
        ctx.translateBy(x: 0, y: CGFloat(TEST_H))
        ctx.scaleBy(x: 1, y: -1)
        UIGraphicsPushContext(ctx)
        defer { UIGraphicsPopContext() }

        colour.setFill()
        ctx.fill(CGRect(x: 0, y: 0, width: TEST_W, height: TEST_H))
        line("TEST PICTURE · SIMULATOR", y: 52, .boldSystemFont(ofSize: 20), alpha: 0.8)
        line(device, y: 236, .boldSystemFont(ofSize: 40))
        line(denvionName.isEmpty ? "(no name)" : denvionName, y: 296, .systemFont(ofSize: 26))
        line(clock.string(from: Date()), y: 366, .monospacedDigitSystemFont(ofSize: 34, weight: .bold))
        // A bar sliding to and fro: movement you can see at a glance, even if the clock is too small.
        let period = TEST_FPS * 3
        let step = n % (2 * period)
        n += 1
        let x = 30 + CGFloat(TEST_W - 120) * CGFloat(step < period ? step : 2 * period - step) / CGFloat(period)
        UIColor.white.setFill()
        UIBezierPath(roundedRect: CGRect(x: x, y: 520, width: 60, height: 20), cornerRadius: 10).fill()

        let ts = Int64(DispatchTime.now().uptimeNanoseconds)
        let f = RTCVideoFrame(buffer: RTCCVPixelBuffer(pixelBuffer: pb), rotation: ._0, timeStampNs: ts)
        source.capturer(capturer, didCapture: f)
    }

    /// One line of white text, centred, its top at `y`.
    private func line(_ s: String, y: CGFloat, _ font: UIFont, alpha: CGFloat = 1) {
        let p = NSMutableParagraphStyle()
        p.alignment = .center
        let a: [NSAttributedString.Key: Any] = [
            .font: font, .foregroundColor: UIColor.white.withAlphaComponent(alpha), .paragraphStyle: p,
        ]
        (s as NSString).draw(in: CGRect(x: 0, y: y, width: CGFloat(TEST_W), height: font.lineHeight + 4), withAttributes: a)
    }
}
