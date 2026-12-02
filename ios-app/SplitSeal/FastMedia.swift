import Foundation
import AVFoundation
import Security
import SwiftUI

// ───────────────────────────── fast media ─────────────────────────────────────
//
// Send-before-Send (mirrors android-app/.../FastMedia.kt). A video's encrypted pieces travel
// BEFORE the user presses Send:
//
//   recording / shrinking ──▶ piece encrypted the moment it exists ──▶ uploaded to a relay
//                                                                    ──▶ the recipient's phone
//                                                                        pulls it down at once
//   Send ──▶ only the manifest + key shares go out (a few hundred bytes) ──▶ it opens at once
//
// The pieces are useless until Send: the key never leaves this phone until then, and it is
// only released after the chain records the send. Cancel, and nothing can ever open them.
//
// Each piece is uploaded ONCE, to the nearest relay; the relays copy pieces to each other.

/// Pieces are 1 MiB (seal-core DEFAULT_CHUNK_SIZE).
let PIECE_BYTES: Int64 = 1024 * 1024
/// Largest single item (seal-ffi MAX_STREAM_MEDIA_BYTES).
let MAX_STREAM_BYTES: Int64 = 512 * 1024 * 1024

func mbLabel(_ bytes: Int64) -> String {
    bytes < 1_000_000 ? "\(bytes / 1000) KB" : String(format: "%.1f MB", Double(bytes) / 1_000_000)
}

private var fmCacheDir: URL { FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0] }

private func randomHex32() -> String {
    var b = [UInt8](repeating: 0, count: 32)
    _ = SecRandomCopyBytes(kSecRandomDefault, b.count, &b)
    return b.map { String(format: "%02x", $0) }.joined()
}

private func jparse(_ s: String) -> [String: Any]? {
    (try? JSONSerialization.jsonObject(with: Data(s.utf8))) as? [String: Any]
}

private func jstring(_ o: Any) -> String? {
    (try? JSONSerialization.data(withJSONObject: o)).flatMap { String(data: $0, encoding: .utf8) }
}

func fileSize(_ url: URL) -> Int64 {
    ((try? FileManager.default.attributesOfItem(atPath: url.path))?[.size] as? NSNumber)?.int64Value ?? 0
}

/// Small JSON calls with a short timeout: a dead relay must not stall a send for a minute.
@discardableResult
private func fmPost(_ urlStr: String, _ body: String) async -> Int {
    guard let url = URL(string: urlStr) else { return -1 }
    var req = URLRequest(url: url)
    req.httpMethod = "POST"
    req.timeoutInterval = 6
    req.setValue("application/json", forHTTPHeaderField: "Content-Type")
    req.httpBody = Data(body.utf8)
    guard let (_, resp) = try? await URLSession.shared.data(for: req) else { return -1 }
    return (resp as? HTTPURLResponse)?.statusCode ?? -1
}

private func fmGet(_ urlStr: String) async -> String? {
    guard let url = URL(string: urlStr) else { return nil }
    var req = URLRequest(url: url)
    req.timeoutInterval = 5
    guard let (data, resp) = try? await URLSession.shared.data(for: req),
          (resp as? HTTPURLResponse)?.statusCode == 200 else { return nil }
    return String(data: data, encoding: .utf8)
}

/// Upload and download of encrypted pieces.
enum Pieces {
    private static let lock = NSLock()
    private static var ranked: [String] = []
    private static var rankedAt = Date.distantPast

    /// The relays, nearest first. The two relays are on opposite sides of the world (Sydney and
    /// Europe): a 1 MiB piece takes a quarter of a second to the near one and several seconds to
    /// the far one. Each phone talks to its nearest relay; the relays copy pieces between
    /// themselves. Measured with one small request to each, remembered for ten minutes.
    static func relays() async -> [String] {
        let all = relayURLs
        let (cached, at) = lock.withLock { (ranked, rankedAt) }
        if cached.count == all.count, Set(cached) == Set(all), Date().timeIntervalSince(at) < 600 { return cached }
        let times: [String: Double] = await withTaskGroup(of: (String, Double).self) { group in
            for r in all {
                group.addTask {
                    let t0 = Date()
                    let ok = await fmGet("\(r)/stats") != nil
                    return (r, ok ? Date().timeIntervalSince(t0) : Double.infinity)
                }
            }
            var out = [String: Double]()
            for await (r, t) in group { out[r] = t }
            return out
        }
        let order = all.sorted { (times[$0] ?? .infinity) < (times[$1] ?? .infinity) }
        lock.withLock {
            ranked = order
            rankedAt = Date()
        }
        let described: [String] = order.map { r in
            guard let t = times[r], t.isFinite else { return "\(r) unreachable" }
            return "\(r) \(Int(t * 1000)) ms"
        }
        print("FastMedia: relays by distance: \(described.joined(separator: ", "))")
        return order
    }

    /// Upload one piece to ONE relay, the nearest that takes it. The relays copy it onward.
    static func upload(_ hash: String, _ file: URL) async -> Bool {
        guard let bytes = try? Data(contentsOf: file) else { return false }
        for r in await relays() {
            guard let url = URL(string: "\(r)/blob/\(hash)") else { continue }
            var req = URLRequest(url: url)
            req.httpMethod = "PUT"
            req.timeoutInterval = 60
            req.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
            if let (_, resp) = try? await URLSession.shared.upload(for: req, from: bytes),
               (200..<300).contains((resp as? HTTPURLResponse)?.statusCode ?? -1) { return true }
        }
        return false
    }

    /// Download one piece into `dir/<hash>`. Written under a temporary name and moved into
    /// place, so a reader (the opener, or a second downloader) never sees half a piece.
    static func fetchInto(_ dir: URL, _ hash: String) async -> Bool {
        let dest = dir.appendingPathComponent(hash)
        if FileManager.default.fileExists(atPath: dest.path) { return true }
        for r in await relays() {
            guard let url = URL(string: "\(r)/blob/\(hash)") else { continue }
            var req = URLRequest(url: url)
            req.timeoutInterval = 60
            guard let (data, resp) = try? await URLSession.shared.data(for: req),
                  (resp as? HTTPURLResponse)?.statusCode == 200 else { continue }
            // the item was opened (or cancelled) meanwhile
            guard FileManager.default.fileExists(atPath: dir.path) else { return false }
            let tmp = dir.appendingPathComponent("\(hash).part-\(UUID().uuidString)")
            do {
                try data.write(to: tmp)
                try FileManager.default.moveItem(at: tmp, to: dest)
            } catch {
                try? FileManager.default.removeItem(at: tmp)
            }
            return FileManager.default.fileExists(atPath: dest.path)
        }
        return false
    }

    /// Download several pieces at once (`parallel` at a time). True when all are on disk.
    static func fetchAll(_ dir: URL, _ hashes: [String], parallel: Int = 4) async -> Bool {
        var all = true
        var i = 0
        while i < hashes.count {
            let batch = Array(hashes[i..<min(i + parallel, hashes.count)])
            let ok: Bool = await withTaskGroup(of: Bool.self) { group in
                for h in batch { group.addTask { await fetchInto(dir, h) } }
                var every = true
                for await got in group { every = every && got }
                return every
            }
            all = all && ok
            i += parallel
        }
        return all
    }
}

/// What a staged item is doing right now, for the composer. Updated on the main thread.
final class PreSendStatus: ObservableObject, @unchecked Sendable {
    @Published var text: String = "Preparing…"
    func set(_ s: String) {
        DispatchQueue.main.async { self.text = s }
    }
}

/// One media item on its way out: encrypted and uploaded while it is still being made, sealed
/// and shipped when the user presses Send (`finish`), or forgotten (`cancel`).
actor PreSend {
    private struct Piece {
        let index: Int64
        let hash: String
        let file: URL
    }
    private enum SourceState { case pending, ready, failed }

    let sealId: String
    let status = PreSendStatus()
    private let stream: String
    private let peerDevicePub: String
    private let myIdentitySeed: String
    /// Proves to the relays that this phone created the pending list (and may cancel it).
    private let token = randomHex32()
    private let outDir: URL
    private let createdAt = Date()
    private var source: URL?
    private(set) var mime = "application/octet-stream"
    private var sourceState = SourceState.pending
    private var queue: [Piece] = []
    private var queueClosed = false
    private var uploaded = Set<String>()
    private var uploadedBytes: Int64 = 0
    private var announceTask: Task<Void, Never>?
    private var pumpTask: Task<Void, Never>?
    private var warmTask: Task<Void, Never>?
    private var workers: [Task<Void, Never>] = []
    private var cancelled = false
    private var onCancel: (() -> Void)?
    /// Why it failed, if it did ("too_big", "upload", "shrink", ...).
    private(set) var failure: String?

    init(peerDevicePub: String, myIdentitySeed: String) {
        let begun = jparse(SealCore.mediaStreamBegin()) ?? [:]
        let st = begun["stream"] as? String ?? ""
        stream = st
        sealId = begun["seal_id"] as? String ?? ""
        self.peerDevicePub = peerDevicePub
        self.myIdentitySeed = myIdentitySeed
        outDir = fmCacheDir.appendingPathComponent("presend-\(st.isEmpty ? UUID().uuidString : st)")
    }

    var ok: Bool { !stream.isEmpty && !sealId.isEmpty }

    /// Tell the recipient's phone a send has begun, and start the upload workers.
    func start() {
        guard ok else {
            failure = "start"
            return
        }
        try? FileManager.default.createDirectory(at: outDir, withIntermediateDirectories: true)
        announceTask = Task { await self.announce() }
        // Keep this send's batcher checked while the user composes, so Send only hands over the
        // leaf. Ends with the send (finish/cancel stop it); 30 min at most.
        let sid = sealId
        warmTask = Task.detached {
            for _ in 0..<180 {
                if Task.isCancelled { return }
                await warmBatcherFor(sid)
                try? await Task.sleep(nanoseconds: 10_000_000_000)
            }
        }
        for _ in 0..<3 {
            workers.append(Task { await self.workLoop() })
        }
        print("FastMedia: presend \(sealId.prefix(12)): started")
    }

    /// The pending list goes up FIRST: a relay only lets a cancel delete pieces stored after the
    /// list existed. Then the signed note, so the recipient's phone starts following the list.
    private func announce() async {
        let body = jstring(["token": token, "add": [String]()]) ?? "{}"
        for r in relayURLs { await fmPost("\(r)/pending/\(sealId)", body) }
        guard let note = jparse(SealCore.prefetchNote(myIdentitySeed, sealId, peerDevicePub)),
              (note["ok"] as? Bool) == true,
              let n = note["note"],
              let tag = note["mailbox_tag"] as? String,
              let item = jstring(["seal_id": "pre-\(sealId)", "prefetch": n]) else { return }
        for r in relayURLs { await fmPost("\(r)/inbox/\(tag)", item) }
    }

    func setOnCancel(_ f: @escaping () -> Void) { onCancel = f }

    /// The file being made. It may still be growing; pieces are taken as soon as they exist.
    func attach(_ file: URL, mime m: String) {
        guard !cancelled, source == nil else { return }
        source = file
        mime = m
        pumpTask = Task { await self.pump(file) }
    }

    func sourceReady() {
        if sourceState == .pending { sourceState = .ready }
    }

    func sourceFailed(_ why: String) {
        if failure == nil { failure = why }
        if sourceState == .pending { sourceState = .failed }
    }

    /// The final file, once there is one.
    func awaitSource() async -> URL? {
        while sourceState == .pending { try? await Task.sleep(nanoseconds: 100_000_000) }
        return sourceState == .ready ? source : nil
    }

    private func pump(_ file: URL) async {
        var next: Int64 = 0
        while !cancelled {
            let finalNow = sourceState != .pending
            while fileSize(file) >= (next + 1) * PIECE_BYTES {
                if (next + 1) * PIECE_BYTES > MAX_STREAM_BYTES {
                    sourceFailed("too_big")
                    return
                }
                guard let r = jparse(SealCore.mediaStreamChunk(stream, file.path, next, outDir.path)),
                      (r["ok"] as? Bool) == true else { break } // not complete yet: next round
                if (r["unchanged"] as? Bool) != true, let h = r["hash"] as? String, let p = r["path"] as? String {
                    queue.append(Piece(index: next, hash: h, file: URL(fileURLWithPath: p)))
                }
                next += 1
            }
            if finalNow {
                // The file is complete: its last, short piece goes ahead too. A photo is usually
                // ONE such piece, so without this nothing of it left before Send.
                if sourceState == .ready, fileSize(file) > next * PIECE_BYTES,
                   let r = jparse(SealCore.mediaStreamChunk(stream, file.path, next, outDir.path, last: true)),
                   (r["ok"] as? Bool) == true, (r["unchanged"] as? Bool) != true,
                   let h = r["hash"] as? String, let p = r["path"] as? String {
                    queue.append(Piece(index: next, hash: h, file: URL(fileURLWithPath: p)))
                }
                return
            }
            try? await Task.sleep(nanoseconds: 150_000_000)
        }
    }

    private func takePiece() async -> Piece? {
        while true {
            if cancelled { return nil }
            if !queue.isEmpty { return queue.removeFirst() }
            if queueClosed { return nil }
            try? await Task.sleep(nanoseconds: 100_000_000)
        }
    }

    private func workLoop() async {
        await announceTask?.value
        while let p = await takePiece() { await uploadOne(p) }
    }

    private func uploadOne(_ p: Piece) async {
        for attempt in 0..<3 {
            if cancelled { return }
            let size = fileSize(p.file)
            if await Pieces.upload(p.hash, p.file) {
                uploaded.insert(p.hash)
                uploadedBytes += size
                try? FileManager.default.removeItem(at: p.file)
                let h = p.hash
                Task { await self.addToPending([h]) }
                status.set("Sending ahead · \(mbLabel(uploadedBytes))")
                return
            }
            try? await Task.sleep(nanoseconds: UInt64(attempt + 1) * 1_000_000_000)
        }
        // Left on disk: finish() tries it once more.
    }

    private func addToPending(_ hashes: [String], done: Bool = false) async {
        var body: [String: Any] = ["token": token, "add": hashes]
        if done { body["done"] = true }
        guard let s = jstring(body) else { return }
        for r in relayURLs { await fmPost("\(r)/pending/\(sealId)", s) }
    }

    /// Send: wait for the file and the pieces already on their way, redo only the pieces that
    /// changed (a movie writer patches its header at the end), seal, and ship. Returns the
    /// sealed JSON, or nil (see `failure`).
    func finish(myCard: String, kind: String, caption: String, previewPath: String,
                fast: Bool, revealAt: Int64, destroyAt: Int64, slot: Int64) async -> [String: Any]? {
        let pressed = Date()
        guard let src = await awaitSource(), !cancelled else { return fail() }
        await pumpTask?.value
        if failure != nil { return fail() }
        queueClosed = true
        for w in workers { await w.value }
        let ahead = uploadedBytes
        guard let sealed = jparse(SealCore.mediaStreamFinish(
            stream, myIdentitySeed, myCard, peerDevicePub, src.path, mime, kind, caption,
            previewPath, outDir.path, fast, revealAt, destroyAt, slot
        )), (sealed["ok"] as? Bool) == true else {
            failure = failure ?? "seal"
            return fail()
        }
        let chunks = sealed["chunks"] as? [[String: Any]] ?? []
        let todo: [String] = chunks.compactMap { $0["hash"] as? String }.filter { !uploaded.contains($0) }
        status.set("Sending…")
        let dir = outDir
        var sentAll = true
        var i = 0
        while i < todo.count {
            let batch = Array(todo[i..<min(i + 4, todo.count)])
            let results: [(String, Bool)] = await withTaskGroup(of: (String, Bool).self) { group in
                for h in batch {
                    group.addTask {
                        let f = dir.appendingPathComponent(h)
                        var up = false
                        if FileManager.default.fileExists(atPath: f.path) { up = await Pieces.upload(h, f) }
                        if up { try? FileManager.default.removeItem(at: f) }
                        return (h, up)
                    }
                }
                var out = [(String, Bool)]()
                for await r in group { out.append(r) }
                return out
            }
            for (h, up) in results {
                if up { uploaded.insert(h) } else { sentAll = false }
            }
            i += 4
        }
        guard sentAll else {
            failure = "upload"
            return fail()
        }
        let piecesDone = Date()
        // "All pieces are in" goes to the relays alongside the message, not before it: posting
        // it to the far relay first held every Send up by a third of a second.
        let doneHashes = todo
        Task { await self.addToPending(doneHashes, done: true) }
        warmTask?.cancel()
        guard await shipSeal(sealed) else {
            failure = "ship"
            return fail()
        }
        let end = Date()
        let ms = { (a: Date, b: Date) in Int(b.timeIntervalSince(a) * 1000) }
        print("FastMedia: presend \(sealId.prefix(12)): SENT \(fileSize(src) / 1024) KB; \(mbLabel(ahead)) went ahead " +
              "before Send; after Send: \(todo.count) piece(s) in \(ms(pressed, piecesDone)) ms, ship " +
              "\(ms(piecesDone, end)) ms, total \(ms(pressed, end)) ms (item life \(ms(createdAt, end)) ms)")
        try? FileManager.default.removeItem(at: outDir)
        return sealed
    }

    private func fail() -> [String: Any]? {
        print("FastMedia: presend \(sealId.prefix(12)): failed (\(failure ?? "cancelled"))")
        cancel(keepSource: true)
        return nil
    }

    /// Forget the item: the key is wiped, the relays drop its pieces, the recipient stops.
    func cancel(keepSource: Bool = false) {
        if cancelled { return }
        cancelled = true
        warmTask?.cancel()
        onCancel?()
        if sourceState == .pending { sourceState = .failed }
        pumpTask?.cancel()
        for w in workers { w.cancel() }
        if !stream.isEmpty { _ = SealCore.mediaStreamAbort(stream) }
        let src = source, dir = outDir, sid = sealId, tok = token
        Task.detached {
            if !sid.isEmpty, let body = jstring(["token": tok, "cancel": true]) {
                for r in relayURLs { await fmPost("\(r)/pending/\(sid)", body) }
            }
            try? FileManager.default.removeItem(at: dir)
            if !keepSource, let s = src { try? FileManager.default.removeItem(at: s) }
        }
        print("FastMedia: presend \(sealId.prefix(12)): cancelled")
    }

    /// After a successful send: move the source to `dest` (the sender's own copy).
    func keepSource(as dest: URL) -> Bool {
        guard let src = source else { return false }
        try? FileManager.default.removeItem(at: dest)
        if (try? FileManager.default.moveItem(at: src, to: dest)) != nil { return true }
        return (try? FileManager.default.copyItem(at: src, to: dest)) != nil
    }
}

/// Sender identity -> bytes of their in-progress send already here (for the chat header).
final class PrefetchState: ObservableObject, @unchecked Sendable {
    static let shared = PrefetchState()
    @Published var incoming: [String: Int64] = [:]
}

/// The recipient's half of Send-before-Send: on an "on its way" note from a contact, follow
/// the sender's pending list and pull every piece down as soon as it lands on a relay. When
/// the message itself arrives, its pieces are already here (`receiveMedia` uses the same
/// `chunks/<sealId>` folder).
enum Prefetch {
    private static let lock = NSLock()
    private static var handled = Set<String>()
    private static var swept = false

    /// Look at one mailbox item. Only a note that is signed, addressed to this device, fresh,
    /// and from someone in my contacts starts a download.
    static func consider(_ item: [String: Any], myDevicePub: String, contactIds: Set<String>, alreadyOpened: Set<String>) {
        guard let id = item["seal_id"] as? String, !id.isEmpty else { return }
        let (fresh, sweep): (Bool, Bool) = lock.withLock {
            let f = handled.insert(id).inserted
            let s = !swept
            swept = true
            return (f, s)
        }
        if sweep { Task.detached { sweepOld() } }
        guard fresh, let note = item["prefetch"], let noteStr = jstring(note),
              let v = jparse(SealCore.verifyPrefetchNote(noteStr, myDevicePub)), (v["ok"] as? Bool) == true,
              let from = v["from"] as? String, let seal = v["seal"] as? String else { return }
        guard contactIds.contains(from) else {
            print("FastMedia: prefetch \(seal.prefix(12)): ignored, sender is not a contact")
            return
        }
        if alreadyOpened.contains(seal) { return }
        Task.detached { await follow(seal: seal, from: from) }
    }

    private static func follow(seal: String, from: String) async {
        let dir = fmCacheDir.appendingPathComponent("chunks/\(seal)")
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let t0 = Date()
        var lastNews = t0
        var bytes: Int64 = 0
        print("FastMedia: prefetch \(seal.prefix(12)): following a send from \(from.prefix(12))")
        while Date().timeIntervalSince(lastNews) < 600, Date().timeIntervalSince(t0) < 3600 {
            if !FileManager.default.fileExists(atPath: dir.path) { break } // the message opened
            guard let list = await pendingList(seal) else {
                try? await Task.sleep(nanoseconds: 1_000_000_000)
                continue
            }
            if (list["cancelled"] as? Bool) == true {
                try? FileManager.default.removeItem(at: dir)
                print("FastMedia: prefetch \(seal.prefix(12)): sender cancelled")
                break
            }
            let hashes = list["hashes"] as? [String] ?? []
            let todo = hashes.filter { !FileManager.default.fileExists(atPath: dir.appendingPathComponent($0).path) }
            if !todo.isEmpty {
                lastNews = Date()
                _ = await Pieces.fetchAll(dir, todo)
                bytes = dirSize(dir)
                let b = bytes
                DispatchQueue.main.async { PrefetchState.shared.incoming[from] = b }
            } else if (list["done"] as? Bool) == true {
                break
            }
            try? await Task.sleep(nanoseconds: 400_000_000)
        }
        DispatchQueue.main.async { PrefetchState.shared.incoming[from] = nil }
        print("FastMedia: prefetch \(seal.prefix(12)): \(mbLabel(bytes)) here before the message, " +
              "\(Int(Date().timeIntervalSince(t0) * 1000)) ms")
    }

    private static func pendingList(_ seal: String) async -> [String: Any]? {
        for r in await Pieces.relays() {
            if let body = await fmGet("\(r)/pending/\(seal)") { return jparse(body) }
        }
        return nil
    }

    private static func dirSize(_ dir: URL) -> Int64 {
        let files = (try? FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil)) ?? []
        return files.filter { !$0.lastPathComponent.contains(".part-") }.reduce(Int64(0)) { $0 + fileSize($1) }
    }

    /// Pieces of sends that never arrived (cancelled offline, or the sender's phone died).
    private static func sweepOld() {
        let cutoff = Date().addingTimeInterval(-24 * 3600)
        let fm = FileManager.default
        for parent in [fmCacheDir.appendingPathComponent("chunks"), fmCacheDir] {
            let items = (try? fm.contentsOfDirectory(at: parent, includingPropertiesForKeys: [.contentModificationDateKey])) ?? []
            for d in items {
                let name = d.lastPathComponent
                if parent == fmCacheDir && !name.hasPrefix("presend-") { continue }
                let modified = (try? d.resourceValues(forKeys: [.contentModificationDateKey]))?.contentModificationDate
                if let m = modified, m < cutoff { try? fm.removeItem(at: d) }
            }
        }
    }
}

/// Shrink a picked video to 720p before (and while) it is sent, writing into a file the
/// `PreSend` reads WHILE it is being written, so pieces upload during the shrink.
///
/// AVAssetExportSession's 1280x720 preset picks its own bit rate (higher than Android's
/// 2 Mbit/s target); an AVAssetWriter with an explicit rate is the follow-up if sizes matter.
enum VideoShrinker {
    static func mimeOf(_ url: URL) -> String {
        url.pathExtension.lowercased() == "mov" ? "video/quicktime" : "video/mp4"
    }

    /// Feed `pre` with the video at `src`: shrunk while uploading when it is big, otherwise
    /// the original. `original` = the user asked for full size.
    static func feed(_ src: URL, _ pre: PreSend, original: Bool) {
        Task.detached {
            let asset = AVURLAsset(url: src)
            var w: CGFloat = 0
            var h: CGFloat = 0
            var rate: Float = 0
            if let track = try? await asset.loadTracks(withMediaType: .video).first {
                if let size = try? await track.load(.naturalSize), let t = try? await track.load(.preferredTransform) {
                    let r = CGRect(origin: .zero, size: size).applying(t)
                    w = abs(r.width)
                    h = abs(r.height)
                }
                rate = (try? await track.load(.estimatedDataRate)) ?? 0
            }
            let small = w > 0 && min(w, h) <= 720 && rate > 0 && rate <= 3_500_000
            guard !original, w > 0, !small,
                  let session = AVAssetExportSession(asset: asset, presetName: AVAssetExportPreset1280x720) else {
                await sendAsIs(src, pre)
                return
            }
            let out = fmCacheDir.appendingPathComponent("shrink-\(UUID().uuidString).mp4")
            session.outputURL = out
            session.outputFileType = .mp4
            session.shouldOptimizeForNetworkUse = false
            await pre.setOnCancel {
                session.cancelExport()
                try? FileManager.default.removeItem(at: out)
            }
            pre.status.set("Shrinking video…")
            await pre.attach(out, mime: "video/mp4") // pieces upload while the shrink is still writing
            let started = Date()
            let ticker = Task {
                while !Task.isCancelled {
                    pre.status.set("Shrinking video · \(Int(session.progress * 100))%")
                    try? await Task.sleep(nanoseconds: 400_000_000)
                }
            }
            await withCheckedContinuation { (c: CheckedContinuation<Void, Never>) in
                session.exportAsynchronously { c.resume() }
            }
            ticker.cancel()
            if session.status == .completed {
                print("FastMedia: shrunk \(Int(w))x\(Int(h)) -> \(mbLabel(fileSize(out))) in " +
                      "\(Int(Date().timeIntervalSince(started) * 1000)) ms")
                pre.status.set("Ready")
                await pre.sourceReady()
                try? FileManager.default.removeItem(at: src) // the shrunk copy is what goes out
            } else {
                print("FastMedia: shrink failed: \(session.error?.localizedDescription ?? "unknown")")
                await pre.sourceFailed("shrink")
            }
        }
    }

    /// Send the file untouched.
    static func sendAsIs(_ src: URL, _ pre: PreSend) async {
        let size = fileSize(src)
        if size == 0 {
            await pre.sourceFailed("unreadable")
            return
        }
        if size > MAX_STREAM_BYTES {
            await pre.sourceFailed("too_big")
            return
        }
        await pre.attach(src, mime: mimeOf(src))
        pre.status.set("Ready")
        await pre.sourceReady()
    }
}

/// The status line under a staged item in the composer.
struct PreSendNote: View {
    @ObservedObject var status: PreSendStatus
    var body: some View {
        Text("\(status.text) · add a caption, then send").font(.system(size: 11)).foregroundColor(.dvSub)
    }
}
