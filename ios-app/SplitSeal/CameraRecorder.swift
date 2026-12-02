import SwiftUI
import UIKit
import AVFoundation

/// The in-app camera (mirrors android-app/.../CameraScreen.kt): tap for a photo, or switch to
/// VIDEO and record.
///
/// Video is recorded at 1280x720, and `onVideoStarted` hands the growing file to the caller the
/// moment recording begins, so its encrypted pieces upload WHILE the user is still filming
/// (Send-before-Send). When recording stops, only the last piece and the patched file header
/// are left to go.
struct CameraRecorderView: UIViewControllerRepresentable {
    let onPhoto: (URL) -> Void
    let onVideoStarted: (URL) -> Void
    let onVideoStopped: (URL, Bool) -> Void
    let onClose: () -> Void

    func makeUIViewController(context: Context) -> RecorderController {
        let vc = RecorderController()
        vc.onPhoto = onPhoto
        vc.onVideoStarted = onVideoStarted
        vc.onVideoStopped = onVideoStopped
        vc.onClose = onClose
        return vc
    }

    func updateUIViewController(_ vc: RecorderController, context: Context) {}
}

final class RecorderController: UIViewController, AVCaptureFileOutputRecordingDelegate, AVCapturePhotoCaptureDelegate {
    var onPhoto: ((URL) -> Void)?
    var onVideoStarted: ((URL) -> Void)?
    var onVideoStopped: ((URL, Bool) -> Void)?
    var onClose: (() -> Void)?

    private let session = AVCaptureSession()
    private let movieOut = AVCaptureMovieFileOutput()
    private let photoOut = AVCapturePhotoOutput()
    private let sessionQueue = DispatchQueue(label: "denvion.recorder.session")
    private var preview: AVCaptureVideoPreviewLayer?
    private let shutter = UIButton(type: .custom)
    private let shutterInner = UIView()
    private let modes = UISegmentedControl(items: ["PHOTO", "VIDEO"])
    private let closeButton = UIButton(type: .system)
    private let timerLabel = UILabel()
    private let aheadLabel = UILabel()
    private var timer: Timer?
    private var startedAt = Date()
    private var videoMode: Bool { modes.selectedSegmentIndex == 1 }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        let layer = AVCaptureVideoPreviewLayer(session: session)
        layer.videoGravity = .resizeAspectFill
        view.layer.addSublayer(layer)
        preview = layer

        closeButton.setImage(UIImage(systemName: "xmark"), for: .normal)
        closeButton.tintColor = .white
        closeButton.addTarget(self, action: #selector(closeTapped), for: .touchUpInside)
        view.addSubview(closeButton)

        timerLabel.textColor = .white
        timerLabel.font = .systemFont(ofSize: 15, weight: .semibold)
        timerLabel.backgroundColor = UIColor(red: 0.88, green: 0.25, blue: 0.23, alpha: 0.85)
        timerLabel.textAlignment = .center
        timerLabel.layer.cornerRadius = 12
        timerLabel.clipsToBounds = true
        timerLabel.isHidden = true
        view.addSubview(timerLabel)

        aheadLabel.text = "Sending ahead while you record"
        aheadLabel.textColor = .white
        aheadLabel.font = .systemFont(ofSize: 12)
        aheadLabel.textAlignment = .center
        aheadLabel.backgroundColor = UIColor(white: 0, alpha: 0.4)
        aheadLabel.layer.cornerRadius = 10
        aheadLabel.clipsToBounds = true
        aheadLabel.isHidden = true
        view.addSubview(aheadLabel)

        shutter.layer.borderColor = UIColor.white.cgColor
        shutter.layer.borderWidth = 4
        shutter.layer.cornerRadius = 38
        shutter.addTarget(self, action: #selector(shutterTapped), for: .touchUpInside)
        shutterInner.isUserInteractionEnabled = false
        shutter.addSubview(shutterInner)
        view.addSubview(shutter)

        modes.selectedSegmentIndex = 0
        modes.addTarget(self, action: #selector(modeChanged), for: .valueChanged)
        view.addSubview(modes)
        styleShutter()

        AVCaptureDevice.requestAccess(for: .video) { [weak self] granted in
            guard let self else { return }
            guard granted else {
                DispatchQueue.main.async { self.onClose?() }
                return
            }
            AVCaptureDevice.requestAccess(for: .audio) { _ in
                self.sessionQueue.async { self.configure() }
            }
        }
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        let b = view.bounds
        let safe = view.safeAreaInsets
        preview?.frame = b
        closeButton.frame = CGRect(x: 12, y: safe.top + 8, width: 44, height: 44)
        timerLabel.frame = CGRect(x: b.midX - 45, y: safe.top + 14, width: 90, height: 30)
        shutter.frame = CGRect(x: b.midX - 38, y: b.maxY - safe.bottom - 150, width: 76, height: 76)
        modes.frame = CGRect(x: b.midX - 100, y: shutter.frame.maxY + 18, width: 200, height: 32)
        aheadLabel.frame = CGRect(x: b.midX - 130, y: shutter.frame.minY - 44, width: 260, height: 28)
        styleShutter()
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        if movieOut.isRecording { movieOut.stopRecording() }
        timer?.invalidate()
        sessionQueue.async { self.session.stopRunning() }
    }

    private func configure() {
        session.beginConfiguration()
        session.sessionPreset = .hd1280x720
        if let cam = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .back),
           let input = try? AVCaptureDeviceInput(device: cam), session.canAddInput(input) {
            session.addInput(input)
        }
        if AVCaptureDevice.authorizationStatus(for: .audio) == .authorized,
           let mic = AVCaptureDevice.default(for: .audio),
           let input = try? AVCaptureDeviceInput(device: mic), session.canAddInput(input) {
            session.addInput(input)
        }
        if session.canAddOutput(movieOut) { session.addOutput(movieOut) }
        if session.canAddOutput(photoOut) { session.addOutput(photoOut) }
        session.commitConfiguration()
        // H.264 plays everywhere (HEVC would be smaller, but not every Android phone decodes it).
        if let conn = movieOut.connection(with: .video) {
            if movieOut.availableVideoCodecTypes.contains(.h264) {
                movieOut.setOutputSettings([AVVideoCodecKey: AVVideoCodecType.h264], for: conn)
            }
            if conn.isVideoRotationAngleSupported(90) { conn.videoRotationAngle = 90 }
        }
        if let conn = photoOut.connection(with: .video), conn.isVideoRotationAngleSupported(90) {
            conn.videoRotationAngle = 90
        }
        session.startRunning()
    }

    private func captureDir() -> URL {
        let d = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0].appendingPathComponent("capture")
        try? FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
        return d
    }

    private func styleShutter() {
        let recording = movieOut.isRecording
        let side: CGFloat = recording ? 30 : 58
        shutterInner.frame = CGRect(x: (76 - side) / 2, y: (76 - side) / 2, width: side, height: side)
        shutterInner.layer.cornerRadius = recording ? 6 : side / 2
        shutterInner.backgroundColor = videoMode || recording ? UIColor(red: 0.88, green: 0.25, blue: 0.23, alpha: 1) : .white
    }

    @objc private func modeChanged() {
        if movieOut.isRecording { modes.selectedSegmentIndex = 1 } // no switching mid-recording
        styleShutter()
    }

    @objc private func closeTapped() {
        if movieOut.isRecording { movieOut.stopRecording() }
        onClose?()
    }

    @objc private func shutterTapped() {
        if videoMode {
            if movieOut.isRecording {
                movieOut.stopRecording()
                return
            }
            let url = captureDir().appendingPathComponent("rec-\(UUID().uuidString).mov")
            movieOut.startRecording(to: url, recordingDelegate: self)
        } else {
            photoOut.capturePhoto(with: AVCapturePhotoSettings(), delegate: self)
        }
    }

    // MARK: recording

    func fileOutput(_ output: AVCaptureFileOutput, didStartRecordingTo fileURL: URL, from connections: [AVCaptureConnection]) {
        DispatchQueue.main.async {
            self.startedAt = Date()
            self.timerLabel.isHidden = false
            self.aheadLabel.isHidden = false
            self.timerLabel.text = "● 0:00"
            self.timer = Timer.scheduledTimer(withTimeInterval: 0.5, repeats: true) { [weak self] _ in
                guard let self else { return }
                let s = Int(Date().timeIntervalSince(self.startedAt))
                self.timerLabel.text = String(format: "● %d:%02d", s / 60, s % 60)
            }
            self.styleShutter()
            self.onVideoStarted?(fileURL)
        }
    }

    func fileOutput(_ output: AVCaptureFileOutput, didFinishRecordingTo outputFileURL: URL,
                    from connections: [AVCaptureConnection], error: Error?) {
        var ok = error == nil
        // A recording stopped by a limit or an interruption can still be complete.
        if let e = error as NSError?, let finished = e.userInfo[AVErrorRecordingSuccessfullyFinishedKey] as? Bool {
            ok = finished
        }
        DispatchQueue.main.async {
            self.timer?.invalidate()
            self.timerLabel.isHidden = true
            self.aheadLabel.isHidden = true
            self.styleShutter()
            self.onVideoStopped?(outputFileURL, ok)
        }
    }

    // MARK: photo

    func photoOutput(_ output: AVCapturePhotoOutput, didFinishProcessingPhoto photo: AVCapturePhoto, error: Error?) {
        guard error == nil, let data = photo.fileDataRepresentation() else { return }
        let url = captureDir().appendingPathComponent("cam-\(UUID().uuidString).jpg")
        guard (try? data.write(to: url)) != nil else { return }
        DispatchQueue.main.async { self.onPhoto?(url) }
    }
}
