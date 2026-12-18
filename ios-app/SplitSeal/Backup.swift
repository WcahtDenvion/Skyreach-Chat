import CommonCrypto
import CryptoKit
import Foundation
import Security
import SwiftUI
import UIKit
import UniformTypeIdentifiers

// ───────────────────────────── backup + a new phone ─────────────────────────────
//
// Mirrors android-app/.../Backup.kt (owner 2026-12-17: calls, then backup / move to a new phone).
// Everything this phone keeps (my ID, contacts, chats, groups, lists, pins, the call log, the photos,
// videos and files in the chats, meeting recordings) goes into ONE file locked with a password,
// saved wherever the person picks (iCloud Drive, On My iPhone, a computer...). On the new phone,
// Restore reads it back. Nothing goes to our servers. The password can't be reset.
//
// The file is the same layout as Android's (see Backup.kt):
//   "SKYBAK01" | u32 header length | header JSON (v, kdf, rounds, salt, nonce, chunk)
//   chunks: u32 (top bit = last; rest = length) | AES-256-GCM ciphertext + 16-byte tag
//     key = PBKDF2-HMAC-SHA256(password NFC UTF-8, salt, rounds), nonce = header nonce (8) + u32
//     chunk number, AAD = header bytes + 1 byte (1 on the last chunk)
//   inside: u8 kind (1 entry, 0 end) | u16 name length | name | u64 size | bytes
//     "manifest.json", then "prefs/defaults.plist" (this app's saved settings, binary plist), then
//     "files/<path under the app's home>".
// An iPhone restores an iPhone backup; an Android one is refused with a clear message, for now.
//
// After a restore the app closes (exit), and opens again from the icon: many parts keep what they
// read in memory, so starting again is the only clean way to read everything restored.

private let BAK_MAGIC = Data("SKYBAK01".utf8)
private let BAK_CHUNK = 1 << 20
private let BAK_ROUNDS = 600_000
private let BAK_LAST: UInt32 = 0x8000_0000
private let BAK_TAG = 16
/// The folders (under the app's home) that hold the chats' things.
private let BAK_ROOTS = ["Documents", "Library/Application Support/room-files", "Library/Application Support/meet-rec", "Library/Caches/meet"]
/// Saved settings that stay with this phone (when it last backed up; a cache).
private let BAK_KEEP_KEYS: Set<String> = ["backup_last_at", "backup_last_bytes", "wcaht_discovered_rpc_urls"]

struct BackupError: LocalizedError {
    let message: String
    var errorDescription: String? { message }
    static let notBackup = BackupError(message: "This isn't a SoonLoop backup file.")
    static let damaged = BackupError(message: "This backup file is damaged. Nothing on this phone was changed.")
    static let cutShort = BackupError(message: "This backup file is incomplete (cut short). Nothing on this phone was changed.")
    static let wrongPassword = BackupError(message: "That password doesn't open this backup.")
}

/// What a backup says about itself, once it has opened with the password.
struct BackupInfo {
    let name: String
    let made: Int64
    let platform: String
    let chats: Int
    let contacts: Int
    let files: Int
    let bytes: Int64
}

enum BackupState: Equatable {
    case idle
    case working(String, Double)
    case done(String)
    case failed(String)
    /// Restored: the app closes now, to open again with everything restored.
    case restored
}

@MainActor final class BackupModel: ObservableObject {
    static let shared = BackupModel()
    @Published var state: BackupState = .idle

    var busy: Bool {
        if case .working = state { return true }
        return false
    }

    /// When this phone last made a backup, and how big it was.
    var last: (Date, Int64)? {
        let at = UserDefaults.standard.double(forKey: "backup_last_at")
        guard at > 0 else { return nil }
        return (Date(timeIntervalSince1970: at), Int64(UserDefaults.standard.double(forKey: "backup_last_bytes")))
    }

    func progress(_ label: String, _ fraction: Double) { state = .working(label, fraction) }

    // ── making one: written to a file here first, then the person picks where it goes ──

    func make(password: String, onReady: @escaping (URL, Int64) -> Void) {
        guard !busy else { return }
        state = .working("Getting ready…", 0)
        let day: String = {
            let f = DateFormatter()
            f.locale = Locale(identifier: "en_US_POSIX")
            f.dateFormat = "yyyy-MM-dd"
            return f.string(from: Date())
        }()
        let out = FileManager.default.temporaryDirectory.appendingPathComponent("SoonLoop backup \(day).skybak")
        Task.detached(priority: .userInitiated) {
            do {
                let bytes = try BackupFile.write(to: out, password: password) { label, f in
                    Task { @MainActor in BackupModel.shared.progress(label, f) }
                }
                await MainActor.run {
                    BackupModel.shared.state = .working("Choose where to keep it…", 1)
                    onReady(out, bytes)
                }
            } catch {
                try? FileManager.default.removeItem(at: out)
                let msg = (error as? BackupError)?.message ?? "The backup couldn't be made. Check there is free space, then try again."
                await MainActor.run { BackupModel.shared.state = .failed(msg) }
            }
        }
    }

    /// The person saved it somewhere (or not).
    func saved(_ ok: Bool, file: URL, bytes: Int64) {
        try? FileManager.default.removeItem(at: file)
        if ok {
            UserDefaults.standard.set(Date().timeIntervalSince1970, forKey: "backup_last_at")
            UserDefaults.standard.set(Double(bytes), forKey: "backup_last_bytes")
            state = .done("Backup saved · \(backupSize(bytes))")
        } else {
            state = .failed("The backup wasn't saved. Tap Back up now to try again.")
        }
    }

    // ── restoring one ──

    /// Open a backup with its password and read what it says about itself (nothing changes yet).
    func peek(_ file: URL, password: String, onResult: @escaping (Result<(BackupInfo, SymmetricKey), Error>) -> Void) {
        guard !busy else { return }
        state = .working("Opening the backup…", 0)
        Task.detached(priority: .userInitiated) {
            let r = Result { try BackupFile.peek(file, password: password) }
            await MainActor.run {
                BackupModel.shared.state = .idle
                onResult(r)
            }
        }
    }

    /// Replace everything on this phone with the backup; then the app closes, to open again.
    func restore(_ file: URL, key: SymmetricKey) {
        guard !busy else { return }
        state = .working("Checking the backup…", 0)
        Task.detached(priority: .userInitiated) {
            do {
                try BackupFile.restore(file, key: key) { label, f in
                    Task { @MainActor in BackupModel.shared.progress(label, f) }
                }
                try? FileManager.default.removeItem(at: file)
                await MainActor.run { BackupModel.shared.state = .restored }
            } catch {
                let msg = (error as? BackupError)?.message ?? "The backup couldn't be restored. Nothing on this phone was changed."
                await MainActor.run { BackupModel.shared.state = .failed(msg) }
            }
        }
    }
}

/// "24 MB", "1.2 GB": a backup's size.
func backupSize(_ bytes: Int64) -> String {
    if bytes >= 1 << 30 { return String(format: "%.1f GB", Double(bytes) / Double(1 << 30)) }
    if bytes >= 1 << 20 { return String(format: "%.0f MB", Double(bytes) / Double(1 << 20)) }
    return "\(max(1, bytes / 1024)) KB"
}

/// "Thu 17 Dec 2026, 9:41 pm"
func backupWhen(_ date: Date) -> String {
    let f = DateFormatter()
    f.locale = Locale(identifier: "en_GB")
    f.dateFormat = "EEE d MMM yyyy, h:mm a"
    return f.string(from: date)
}

// ───────────────────────────── the file ───────────────────────────────────────

enum BackupFile {
    private static var home: URL { URL(fileURLWithPath: NSHomeDirectory()) }
    private static var bundleId: String { Bundle.main.bundleIdentifier ?? "" }

    static func write(to out: URL, password: String, progress: @escaping (String, Double) -> Void) throws -> Int64 {
        let fm = FileManager.default
        var prefs = UserDefaults.standard.persistentDomain(forName: bundleId) ?? [:]
        for k in BAK_KEEP_KEYS { prefs[k] = nil }
        let plist = try PropertyListSerialization.data(fromPropertyList: prefs, format: .binary, options: 0)

        // the chats' files: (path under home, its URL, size); a recording still being made is left out
        var files: [(String, URL, Int64)] = []
        for root in BAK_ROOTS {
            let dir = home.appendingPathComponent(root, isDirectory: true)
            guard let en = fm.enumerator(atPath: dir.path) else { continue }
            while let sub = en.nextObject() as? String {
                let url = dir.appendingPathComponent(sub)
                guard let a = try? fm.attributesOfItem(atPath: url.path), (a[.type] as? FileAttributeType) == .typeRegular else { continue }
                if sub.hasSuffix(".part.mp4") { continue }
                files.append(("\(root)/\(sub)", url, (a[.size] as? NSNumber)?.int64Value ?? 0))
            }
        }
        let total = max(1, files.reduce(Int64(0)) { $0 + $1.2 })

        // what the backup says about itself
        let identity = (prefs["identity"] as? String).flatMap { try? JSONSerialization.jsonObject(with: Data($0.utf8)) as? [String: Any] }
        let contacts = (prefs["contacts"] as? String).flatMap { try? JSONSerialization.jsonObject(with: Data($0.utf8)) as? [[String: Any]] } ?? []
        let contactIds = Set(contacts.compactMap { $0["identity_pub"] as? String })
        // the chats the list shows: a contact's or a group's, with something in it
        let chats = prefs.filter { k, v in
            guard k.hasPrefix("thread_"), let s = v as? String, s != "[]", !s.isEmpty else { return false }
            let peer = String(k.dropFirst("thread_".count))
            return peer.hasPrefix("g:") || contactIds.contains(peer)
        }.count
        let manifest: [String: Any] = [
            "v": 1, "platform": "ios", "made": Int64(Date().timeIntervalSince1970 * 1000), "home": NSHomeDirectory(),
            "name": identity?["name"] as? String ?? "", "chats": chats, "contacts": contacts.count,
            "files": files.count, "bytes": total,
        ]

        var salt = Data(count: 16)
        var prefix = Data(count: 8)
        guard randomBytes(&salt), randomBytes(&prefix) else { throw BackupError(message: "The phone couldn't make a key. Try again.") }
        let headerObj: [String: Any] = ["v": 1, "kdf": "pbkdf2-sha256", "rounds": BAK_ROUNDS, "salt": salt.base64EncodedString(),
                                        "nonce": prefix.base64EncodedString(), "chunk": BAK_CHUNK]
        let header = try JSONSerialization.data(withJSONObject: headerObj)
        progress("Locking with your password…", 0)
        let key = try deriveKey(password, salt, BAK_ROUNDS)

        try? fm.removeItem(at: out)
        guard fm.createFile(atPath: out.path, contents: nil) else { throw BackupError(message: "There isn't room on this phone for the backup.") }
        let h = try FileHandle(forWritingTo: out)
        defer { try? h.close() }
        var head = BAK_MAGIC
        head.append(u32(UInt32(header.count)))
        head.append(header)
        try h.write(contentsOf: head)
        let sealed = SealedWriter(out: h, key: key, prefix: prefix, header: header)
        let manifestData = try JSONSerialization.data(withJSONObject: manifest)
        try sealed.entry("manifest.json", manifestData)
        try sealed.entry("prefs/defaults.plist", plist)
        var done: Int64 = 0
        var lastPct: Int64 = -1
        for (rel, url, size) in files {
            try sealed.entryHead("files/\(rel)", size)
            let r = try FileHandle(forReadingFrom: url)
            defer { try? r.close() }
            var left = size
            while left > 0 {
                let piece = try r.read(upToCount: Int(min(Int64(1 << 16), left))) ?? Data()
                if piece.isEmpty { throw BackupError(message: "A file changed while it was being backed up. Try again.") }
                try sealed.write(piece)
                left -= Int64(piece.count)
                done += Int64(piece.count)
                let pct = done * 100 / total
                if pct != lastPct {
                    lastPct = pct
                    progress("Backing up… \(pct)%", Double(done) / Double(total))
                }
            }
        }
        try sealed.write(Data([0])) // the end
        try sealed.finish()
        try h.synchronize()
        let attrs = try? fm.attributesOfItem(atPath: out.path)
        return (attrs?[.size] as? NSNumber)?.int64Value ?? 0
    }

    static func peek(_ file: URL, password: String) throws -> (BackupInfo, SymmetricKey) {
        let src = try ByteSource(file)
        let h = try readHeader(src)
        let key = try deriveKey(password, h.salt, h.rounds)
        let sealed = SealedReader(src: src, key: key, prefix: h.prefix, header: h.bytes)
        guard try sealed.byte() == 1 else { throw BackupError.damaged }
        let nameLen = Int(try sealed.u16())
        let name = String(decoding: try sealed.read(nameLen), as: UTF8.self)
        let size = try sealed.u64()
        guard name == "manifest.json", size < 1 << 20 else { throw BackupError.damaged }
        let data = try sealed.read(Int(size))
        let m = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] ?? [:]
        return (infoOf(m), key)
    }

    static func restore(_ file: URL, key: SymmetricKey, progress: @escaping (String, Double) -> Void) throws {
        let fm = FileManager.default
        let stage = fm.temporaryDirectory.appendingPathComponent("restore-stage", isDirectory: true)
        try? fm.removeItem(at: stage)
        try fm.createDirectory(at: stage, withIntermediateDirectories: true)
        defer { try? fm.removeItem(at: stage) }
        let attrs = try? fm.attributesOfItem(atPath: file.path)
        let total = max(1, (attrs?[.size] as? NSNumber)?.int64Value ?? 1)
        var lastPct: Int64 = -1

        let src = try ByteSource(file)
        let h = try readHeader(src)
        let sealed = SealedReader(src: src, key: key, prefix: h.prefix, header: h.bytes)
        var manifest: [String: Any]?
        var plist: Data?
        while true {
            let kind = try sealed.byte()
            if kind == 0 { break }
            guard kind == 1 else { throw BackupError.damaged }
            let nameLen = Int(try sealed.u16())
            let name = String(decoding: try sealed.read(nameLen), as: UTF8.self)
            let size = try sealed.u64()
            if name == "manifest.json" || name.hasPrefix("prefs/") {
                guard size < 256 << 20 else { throw BackupError.damaged }
                let data = try sealed.read(Int(size))
                if name == "manifest.json" {
                    manifest = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any]
                    let platform = manifest?["platform"] as? String ?? ""
                    if platform != "ios" {
                        throw BackupError(message: platform == "android"
                            ? "This backup was made on an Android phone. An iPhone can't restore it yet."
                            : "This backup is from another kind of phone. It can't be restored here yet.")
                    }
                } else if name == "prefs/defaults.plist" {
                    plist = data
                }
            } else if name.hasPrefix("files/") {
                let rel = String(name.dropFirst("files/".count))
                guard safePath(rel) else { throw BackupError.damaged }
                let dest = stage.appendingPathComponent("files", isDirectory: true).appendingPathComponent(rel)
                try fm.createDirectory(at: dest.deletingLastPathComponent(), withIntermediateDirectories: true)
                guard fm.createFile(atPath: dest.path, contents: nil) else { throw BackupError(message: "There isn't room on this phone for the backup.") }
                let w = try FileHandle(forWritingTo: dest)
                var left = size
                while left > 0 {
                    let piece = try sealed.read(Int(min(UInt64(1 << 16), left)))
                    try w.write(contentsOf: piece)
                    left -= UInt64(piece.count)
                    let pct = min(99, src.offset * 100 / total)
                    if pct != lastPct {
                        lastPct = pct
                        progress("Restoring… \(pct)%", Double(src.offset) / Double(total))
                    }
                }
                try w.close()
            } else {
                // something a newer app wrote
                var left = size
                while left > 0 {
                    let n = Int(min(UInt64(1 << 16), left))
                    _ = try sealed.read(n)
                    left -= UInt64(n)
                }
            }
        }
        try sealed.finish()
        guard let m = manifest, let p = plist,
              let restored = try PropertyListSerialization.propertyList(from: p, options: [], format: nil) as? [String: Any]
        else { throw BackupError.damaged }
        progress("Putting it in place…", 1)
        try commit(stage: stage, prefs: restored, oldHome: m["home"] as? String ?? "")
    }

    /// The backup has been read whole and checked: now (and only now) this phone's things are replaced.
    private static func commit(stage: URL, prefs: [String: Any], oldHome: String) throws {
        let fm = FileManager.default
        let aside = fm.temporaryDirectory.appendingPathComponent("restore-aside", isDirectory: true)
        try? fm.removeItem(at: aside)
        // the files first: what's in each folder now moves aside, the backup's comes in
        var moved: [(URL, URL)] = []
        func putBack() { for (from, to) in moved.reversed() { try? fm.moveItem(at: to, to: from) } }
        for root in BAK_ROOTS {
            let cur = home.appendingPathComponent(root, isDirectory: true)
            let away = aside.appendingPathComponent(root, isDirectory: true)
            for child in (try? fm.contentsOfDirectory(atPath: cur.path)) ?? [] {
                do {
                    try fm.createDirectory(at: away, withIntermediateDirectories: true)
                    let from = cur.appendingPathComponent(child)
                    let to = away.appendingPathComponent(child)
                    try fm.moveItem(at: from, to: to)
                    moved.append((from, to))
                } catch {
                    putBack()
                    throw BackupError(message: "This phone's files couldn't be moved aside. Nothing was changed.")
                }
            }
        }
        for root in BAK_ROOTS {
            let staged = stage.appendingPathComponent("files", isDirectory: true).appendingPathComponent(root, isDirectory: true)
            let cur = home.appendingPathComponent(root, isDirectory: true)
            try? fm.createDirectory(at: cur, withIntermediateDirectories: true)
            for child in (try? fm.contentsOfDirectory(atPath: staged.path)) ?? [] {
                let to = cur.appendingPathComponent(child)
                try? fm.removeItem(at: to)
                try fm.moveItem(at: staged.appendingPathComponent(child), to: to)
            }
        }
        try? fm.removeItem(at: aside)
        // then the saved settings: the backup's, with paths pointing at this phone's folders
        let newHome = NSHomeDirectory()
        func fix(_ v: Any) -> Any {
            if oldHome.isEmpty || oldHome == newHome { return v }
            if let s = v as? String {
                return s.replacingOccurrences(of: oldHome, with: newHome)
                    .replacingOccurrences(of: oldHome.replacingOccurrences(of: "/", with: "\\/"),
                                          with: newHome.replacingOccurrences(of: "/", with: "\\/"))
            }
            if let a = v as? [Any] { return a.map(fix) }
            if let d = v as? [String: Any] { return d.mapValues(fix) }
            return v
        }
        var next = prefs.mapValues(fix)
        let current = UserDefaults.standard.persistentDomain(forName: bundleId) ?? [:]
        for k in BAK_KEEP_KEYS { next[k] = current[k] }
        UserDefaults.standard.setPersistentDomain(next, forName: bundleId)
        UserDefaults.standard.synchronize()
    }

    // ── the layout ──

    private struct Header {
        let bytes: Data
        let prefix: Data
        let salt: Data
        let rounds: Int
    }

    private static func readHeader(_ src: ByteSource) throws -> Header {
        guard let magic = try? src.read(BAK_MAGIC.count), magic == BAK_MAGIC else { throw BackupError.notBackup }
        let len = Int(try src.u32())
        guard len > 0, len <= 4096 else { throw BackupError.notBackup }
        let bytes = try src.read(len)
        guard let h = (try? JSONSerialization.jsonObject(with: bytes)) as? [String: Any] else { throw BackupError.notBackup }
        guard (h["v"] as? Int) == 1, (h["kdf"] as? String) == "pbkdf2-sha256" else {
            throw BackupError(message: "This backup was made by a newer SoonLoop. Update the app, then restore.")
        }
        let salt = Data(base64Encoded: h["salt"] as? String ?? "") ?? Data()
        let prefix = Data(base64Encoded: h["nonce"] as? String ?? "") ?? Data()
        let rounds = h["rounds"] as? Int ?? 0
        guard salt.count >= 16, prefix.count == 8, rounds >= 100_000, rounds <= 10_000_000, (h["chunk"] as? Int) == BAK_CHUNK
        else { throw BackupError.notBackup }
        return Header(bytes: bytes, prefix: prefix, salt: salt, rounds: rounds)
    }

    private static func infoOf(_ m: [String: Any]) -> BackupInfo {
        BackupInfo(name: m["name"] as? String ?? "", made: (m["made"] as? NSNumber)?.int64Value ?? 0,
                   platform: m["platform"] as? String ?? "", chats: m["chats"] as? Int ?? 0,
                   contacts: m["contacts"] as? Int ?? 0, files: m["files"] as? Int ?? 0,
                   bytes: (m["bytes"] as? NSNumber)?.int64Value ?? 0)
    }

    private static func safePath(_ p: String) -> Bool {
        guard !p.isEmpty, p.count <= 1024, !p.hasPrefix("/"), !p.contains("\\") else { return false }
        let parts = p.split(separator: "/", omittingEmptySubsequences: false)
        guard parts.allSatisfy({ !$0.isEmpty && $0 != "." && $0 != ".." }) else { return false }
        return BAK_ROOTS.contains { p.hasPrefix($0 + "/") }
    }

    static func deriveKey(_ password: String, _ salt: Data, _ rounds: Int) throws -> SymmetricKey {
        let pw = Array(password.precomposedStringWithCanonicalMapping.utf8).map { CChar(bitPattern: $0) }
        var out = [UInt8](repeating: 0, count: 32)
        let rc = salt.withUnsafeBytes { (s: UnsafeRawBufferPointer) -> Int32 in
            CCKeyDerivationPBKDF(CCPBKDFAlgorithm(kCCPBKDF2), pw, pw.count,
                                 s.bindMemory(to: UInt8.self).baseAddress, salt.count,
                                 CCPseudoRandomAlgorithm(kCCPRFHmacAlgSHA256), UInt32(rounds), &out, out.count)
        }
        guard rc == Int32(kCCSuccess) else { throw BackupError(message: "The phone couldn't make the key. Try again.") }
        return SymmetricKey(data: out)
    }

    private static func randomBytes(_ d: inout Data) -> Bool {
        let n = d.count
        return d.withUnsafeMutableBytes { SecRandomCopyBytes(kSecRandomDefault, n, $0.baseAddress!) } == errSecSuccess
    }
}

private func u32(_ v: UInt32) -> Data { Data([UInt8(v >> 24 & 0xff), UInt8(v >> 16 & 0xff), UInt8(v >> 8 & 0xff), UInt8(v & 0xff)]) }

private func chunkNonce(_ prefix: Data, _ counter: UInt32) throws -> AES.GCM.Nonce {
    var n = prefix
    n.append(u32(counter))
    return try AES.GCM.Nonce(data: n)
}

/// The plain bytes, sealed in chunks as they come.
private final class SealedWriter {
    private let out: FileHandle
    private let key: SymmetricKey
    private let prefix: Data
    private let header: Data
    private var buf = Data()
    private var counter: UInt32 = 0

    init(out: FileHandle, key: SymmetricKey, prefix: Data, header: Data) {
        self.out = out
        self.key = key
        self.prefix = prefix
        self.header = header
        buf.reserveCapacity(BAK_CHUNK)
    }

    func write(_ d: Data) throws {
        var rest = d[...]
        while !rest.isEmpty {
            if buf.count == BAK_CHUNK { try seal(last: false) }
            let k = min(rest.count, BAK_CHUNK - buf.count)
            buf.append(rest.prefix(k))
            rest = rest.dropFirst(k)
        }
    }

    func entryHead(_ name: String, _ size: Int64) throws {
        let n = Data(name.utf8)
        var d = Data([1, UInt8(n.count >> 8 & 0xff), UInt8(n.count & 0xff)])
        d.append(n)
        let s = UInt64(size)
        for i in (0..<8).reversed() { d.append(UInt8(s >> (8 * UInt64(i)) & 0xff)) }
        try write(d)
    }

    func entry(_ name: String, _ data: Data) throws {
        try entryHead(name, Int64(data.count))
        try write(data)
    }

    private func seal(last: Bool) throws {
        var aad = header
        aad.append(last ? 1 : 0)
        let box = try AES.GCM.seal(buf, using: key, nonce: try chunkNonce(prefix, counter), authenticating: aad)
        counter += 1
        var d = u32(UInt32(box.ciphertext.count + BAK_TAG) | (last ? BAK_LAST : 0))
        d.append(box.ciphertext)
        d.append(box.tag)
        try out.write(contentsOf: d)
        buf.removeAll(keepingCapacity: true)
    }

    /// The last chunk (it may be empty): without it the file reads as cut short.
    func finish() throws { try seal(last: true) }
}

/// A file read from the start, in pieces.
private final class ByteSource {
    private let h: FileHandle
    /// Read ahead (always starting at index 0); `pos` is how much of it is used.
    private var buf = Data()
    private var pos = 0
    private(set) var offset: Int64 = 0

    init(_ url: URL) throws {
        do { h = try FileHandle(forReadingFrom: url) } catch { throw BackupError(message: "That file can't be opened.") }
    }

    deinit { try? h.close() }

    /// Exactly `n` bytes, or an error if the file ends first.
    func read(_ n: Int) throws -> Data {
        while buf.count - pos < n {
            let more = try h.read(upToCount: max(1 << 16, n - (buf.count - pos))) ?? Data()
            if more.isEmpty { throw BackupError.cutShort }
            if pos > 0 {
                buf = buf.subdata(in: pos..<buf.count)
                pos = 0
            }
            buf.append(more)
        }
        let out = buf.subdata(in: pos..<(pos + n))
        pos += n
        if pos == buf.count {
            buf = Data()
            pos = 0
        }
        offset += Int64(n)
        return out
    }

    func u32() throws -> UInt32 {
        let b = [UInt8](try read(4))
        return UInt32(b[0]) << 24 | UInt32(b[1]) << 16 | UInt32(b[2]) << 8 | UInt32(b[3])
    }

    var atEnd: Bool {
        if buf.count > pos { return false }
        guard let more = (try? h.read(upToCount: 1)) ?? nil, !more.isEmpty else { return true }
        buf = more
        pos = 0
        return false
    }
}

/// The plain bytes back, a chunk at a time, each checked before any of it is used.
private final class SealedReader {
    private let src: ByteSource
    private let key: SymmetricKey
    private let prefix: Data
    private let header: Data
    /// What has been opened (always starting at index 0); `pos` is how much of it is used.
    private var buf = Data()
    private var pos = 0
    private var counter: UInt32 = 0
    private var ended = false

    init(src: ByteSource, key: SymmetricKey, prefix: Data, header: Data) {
        self.src = src
        self.key = key
        self.prefix = prefix
        self.header = header
    }

    private func next() throws -> Bool {
        if ended { return false }
        let word = try src.u32()
        let last = word & BAK_LAST != 0
        let len = Int(word & ~BAK_LAST)
        guard len >= BAK_TAG, len <= BAK_CHUNK + BAK_TAG else { throw BackupError.damaged }
        let ct = try src.read(len)
        var aad = header
        aad.append(last ? 1 : 0)
        do {
            let box = try AES.GCM.SealedBox(nonce: try chunkNonce(prefix, counter), ciphertext: ct.prefix(len - BAK_TAG), tag: ct.suffix(BAK_TAG))
            let plain = try AES.GCM.open(box, using: key, authenticating: aad)
            if pos > 0 {
                buf = buf.subdata(in: pos..<buf.count)
                pos = 0
            }
            buf.append(plain)
        } catch {
            throw counter == 0 ? BackupError.wrongPassword : BackupError.damaged
        }
        counter += 1
        if last { ended = true }
        return true
    }

    func read(_ n: Int) throws -> Data {
        while buf.count - pos < n {
            if !(try next()) { throw BackupError.cutShort }
        }
        let out = buf.subdata(in: pos..<(pos + n))
        pos += n
        if pos == buf.count {
            buf = Data()
            pos = 0
        }
        return out
    }

    func byte() throws -> UInt8 { try read(1)[0] }

    func u16() throws -> UInt16 {
        let b = [UInt8](try read(2))
        return UInt16(b[0]) << 8 | UInt16(b[1])
    }

    func u64() throws -> UInt64 {
        var v: UInt64 = 0
        for x in try read(8) { v = v << 8 | UInt64(x) }
        guard v < 1 << 62 else { throw BackupError.damaged }
        return v
    }

    /// After the end entry: the last chunk must have come, with nothing after it.
    func finish() throws {
        while !ended && buf.count == pos { if !(try next()) { break } }
        guard ended, buf.count == pos, src.atEnd else { throw BackupError.damaged }
    }
}

// ───────────────────────────── the screen ─────────────────────────────────────

/// Settings → Backup: make a backup, or restore one (a new phone).
struct BackupView: View {
    let onBack: () -> Void
    /// Why it can't start now (a call, a meeting, a live), or nil.
    let busyElsewhere: () -> String?
    /// From "Restore from a backup" on a new phone's empty chat list: straight to picking the file.
    var startWithRestore = false
    @ObservedObject private var model = BackupModel.shared
    @State private var askNewPassword = false
    /// A backup made and waiting for the person to pick where it goes.
    @State private var exporting: (URL, Int64)?
    @State private var picking = false
    @State private var restoreFrom: URL?
    @State private var askOpenPassword = false
    /// The backup opened; its question comes once the password sheet has gone.
    @State private var openedPending = false
    @State private var openError: String?
    @State private var opened: (BackupInfo, SymmetricKey)?
    @State private var note: String?

    var body: some View {
        let working: (String, Double)? = { if case .working(let l, let f) = model.state { return (l, f) }; return nil }()
        ZStack {
            VStack(spacing: 0) {
                HStack(spacing: 4) {
                    Button(action: onBack) {
                        Image(systemName: "chevron.left").font(.system(size: 20, weight: .semibold))
                            .foregroundColor(working == nil ? .dvInk : .dvSub).frame(width: 44, height: 44)
                    }
                    .disabled(working != nil)
                    .accessibilityLabel("Back")
                    Text("Backup").font(.system(size: 20, weight: .semibold)).foregroundColor(.dvInk)
                    Spacer()
                }
                .padding(.horizontal, 6).padding(.vertical, 4)
                ScrollView {
                    VStack(spacing: 0) {
                        Image(systemName: "icloud.and.arrow.up").font(.system(size: 34)).foregroundColor(.dvBlue)
                            .frame(width: 76, height: 76).background(Circle().fill(Color(hex: 0xE8F3FE)))
                            .padding(.top, 12)
                        Text("Keep your chats safe").font(.system(size: 22, weight: .semibold)).foregroundColor(.dvInk)
                            .multilineTextAlignment(.center).padding(.top, 16)
                        Text("One file with everything on this phone: your ID, contacts, chats, groups, photos, videos and files. It is locked with a password you choose. Keep it in iCloud Drive, on a computer, or anywhere safe.")
                            .font(.system(size: 15)).foregroundColor(.dvSub).multilineTextAlignment(.center).padding(.top, 8)
                        VStack(alignment: .leading, spacing: 3) {
                            Text("Last backup").font(.system(size: 13)).foregroundColor(.dvSub)
                            Text(model.last.map { "\(backupWhen($0.0)) · \(backupSize($0.1))" } ?? "No backup made on this phone yet")
                                .font(.system(size: 16)).foregroundColor(.dvInk)
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(16).background(RoundedRectangle(cornerRadius: 16).fill(Color(hex: 0xF4F6F8)))
                        .padding(.top, 20)

                        if let w = working {
                            VStack(spacing: 10) {
                                Text(w.0).font(.system(size: 15)).foregroundColor(.dvInk)
                                if w.1 > 0 { ProgressView(value: w.1).tint(.dvBlue) } else { ProgressView().tint(.dvBlue) }
                                Text("Keep SoonLoop open until it finishes.").font(.system(size: 13)).foregroundColor(.dvSub)
                            }
                            .padding(.top, 18)
                        } else {
                            VStack(spacing: 10) {
                                if case .done(let m) = model.state {
                                    Text(m).font(.system(size: 15, weight: .semibold)).foregroundColor(.dvGreen).multilineTextAlignment(.center)
                                }
                                if case .failed(let m) = model.state {
                                    Text(m).font(.system(size: 15)).foregroundColor(dangerRed).multilineTextAlignment(.center)
                                }
                                if let note {
                                    Text(note).font(.system(size: 15)).foregroundColor(dangerRed).multilineTextAlignment(.center)
                                }
                                BigBackupButton(label: "Back up now", icon: "icloud.and.arrow.up", filled: true) {
                                    if let why = busyElsewhere() { note = why; return }
                                    note = nil
                                    model.state = .idle
                                    askNewPassword = true
                                }
                                BigBackupButton(label: "Restore from a backup", icon: "clock.arrow.circlepath", filled: false) { startRestore() }
                            }
                            .padding(.top, 18)
                        }
                        VStack(spacing: 14) {
                            BackupNote(icon: "iphone", title: "Moving to a new phone",
                                       text: "Back up here, install SoonLoop on the new phone, then tap Restore there and pick this file. Use your ID on one phone at a time.")
                            BackupNote(icon: "lock", title: "Only your password opens it",
                                       text: "The password can't be reset or recovered. Without it nobody can open the backup, not even us.")
                        }
                        .padding(.top, 26).padding(.bottom, 40)
                    }
                    .padding(.horizontal, 22)
                }
            }
            .background(Color.white)

            if model.state == .restored { RestoredCover() }
        }
        .onAppear {
            if startWithRestore { DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) { startRestore() } }
        }
        .sheet(isPresented: $askNewPassword) {
            NewBackupPasswordSheet(onCancel: { askNewPassword = false }) { pw in
                askNewPassword = false
                model.make(password: pw) { file, bytes in
                    // after the password sheet has gone: one sheet at a time
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.6) { exporting = (file, bytes) }
                }
            }
            .presentationDetents([.medium])
        }
        .sheet(isPresented: Binding(get: { exporting != nil }, set: { if !$0, let e = exporting { exporting = nil; model.saved(false, file: e.0, bytes: e.1) } })) {
            if let e = exporting {
                DocPicker(exportFile: e.0) { ok in
                    exporting = nil
                    model.saved(ok, file: e.0, bytes: e.1)
                }
                .ignoresSafeArea()
            }
        }
        .sheet(isPresented: $picking) {
            DocPicker(exportFile: nil) { _ in picking = false } onPicked: { url in
                picking = false
                openError = nil
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.6) {
                    restoreFrom = url
                    askOpenPassword = true
                }
            }
            .ignoresSafeArea()
        }
        .sheet(isPresented: $askOpenPassword, onDismiss: { if opened == nil && !openedPending { restoreFrom = nil } }) {
            if let file = restoreFrom {
                OpenBackupPasswordSheet(error: openError, busy: working != nil, onCancel: { askOpenPassword = false; openError = nil }) { pw in
                    openError = nil
                    model.peek(file, password: pw) { r in
                        switch r {
                        case .success(let o):
                            // the sheet goes first, then the question
                            openedPending = true
                            askOpenPassword = false
                            DispatchQueue.main.asyncAfter(deadline: .now() + 0.6) {
                                openedPending = false
                                opened = o
                            }
                        case .failure(let e):
                            openError = (e as? BackupError)?.message ?? "This file can't be opened."
                        }
                    }
                }
                .presentationDetents([.medium])
            }
        }
        .alert(opened.map { $0.0.platform == "ios" ? "Restore this backup?" : "Can't restore this backup" } ?? "",
               isPresented: Binding(get: { opened != nil }, set: { if !$0 { opened = nil; restoreFrom = nil } })) {
            if let o = opened, o.0.platform == "ios", let file = restoreFrom {
                Button("Restore", role: .destructive) {
                    opened = nil
                    restoreFrom = nil
                    model.restore(file, key: o.1)
                }
                Button("Cancel", role: .cancel) { opened = nil; restoreFrom = nil }
            } else {
                Button("OK", role: .cancel) { opened = nil; restoreFrom = nil }
            }
        } message: {
            if let info = opened?.0 {
                if info.platform == "ios" {
                    Text("\(info.name.isEmpty ? "Your ID" : info.name) · \(backupWhen(Date(timeIntervalSince1970: Double(info.made) / 1000)))\n\(info.chats) chats · \(info.contacts) contacts · \(info.files) files (\(backupSize(info.bytes)))\n\nEverything on this phone is replaced by the backup, including the ID it has now. SoonLoop closes when it's done: open it again.")
                } else {
                    Text(info.platform == "android" ? "It was made on an Android phone. An iPhone can't restore it yet." : "It was made on another kind of phone.")
                }
            }
        }
    }

    private func startRestore() {
        if let why = busyElsewhere() { note = why; return }
        note = nil
        model.state = .idle
        picking = true
    }
}

private struct BigBackupButton: View {
    let label: String
    let icon: String
    let filled: Bool
    let action: () -> Void
    var body: some View {
        Button(action: action) {
            HStack(spacing: 8) {
                Image(systemName: icon).font(.system(size: 17, weight: .semibold))
                Text(label).font(.system(size: 16, weight: .semibold))
            }
            .foregroundColor(filled ? .white : .dvBlue)
            .frame(maxWidth: .infinity).padding(.vertical, 15)
            .background(RoundedRectangle(cornerRadius: 14).fill(filled ? Color.dvBlue : Color.white))
            .overlay(RoundedRectangle(cornerRadius: 14).strokeBorder(filled ? Color.dvBlue : chipLine, lineWidth: 1))
        }
        .buttonStyle(.plain)
    }
}

private struct BackupNote: View {
    let icon: String
    let title: String
    let text: String
    var body: some View {
        HStack(alignment: .top, spacing: 12) {
            Image(systemName: icon).font(.system(size: 19)).foregroundColor(.dvSub).frame(width: 24)
            VStack(alignment: .leading, spacing: 2) {
                Text(title).font(.system(size: 15, weight: .semibold)).foregroundColor(.dvInk)
                Text(text).font(.system(size: 14)).foregroundColor(.dvSub).fixedSize(horizontal: false, vertical: true)
            }
            Spacer(minLength: 0)
        }
    }
}

private let MIN_BACKUP_PASSWORD = 8

/// A new backup's password, typed twice.
private struct NewBackupPasswordSheet: View {
    let onCancel: () -> Void
    let onDone: (String) -> Void
    @State private var a = ""
    @State private var b = ""
    var body: some View {
        let ok = a.count >= MIN_BACKUP_PASSWORD && a == b
        VStack(alignment: .leading, spacing: 12) {
            Text("Choose a password").font(.system(size: 22, weight: .semibold)).foregroundColor(.dvInk)
            Text("At least \(MIN_BACKUP_PASSWORD) characters. You'll need it to restore. It can't be reset.")
                .font(.system(size: 14)).foregroundColor(.dvSub)
            SecureField("Password", text: $a).textContentType(.newPassword)
                .padding(12).background(RoundedRectangle(cornerRadius: 12).fill(Color(hex: 0xF1F4F7)))
            SecureField("Type it again", text: $b).textContentType(.newPassword)
                .padding(12).background(RoundedRectangle(cornerRadius: 12).fill(Color(hex: 0xF1F4F7)))
            if !b.isEmpty && a != b {
                Text("The two don't match yet.").font(.system(size: 13)).foregroundColor(dangerRed)
            }
            HStack {
                Spacer()
                Button("Cancel", action: onCancel).foregroundColor(.dvSub).padding(.trailing, 18)
                Button("Next") { onDone(a) }.font(.system(size: 17, weight: .semibold))
                    .foregroundColor(ok ? .dvBlue : .dvSub).disabled(!ok)
            }
            .padding(.top, 6)
            Spacer()
        }
        .padding(24)
    }
}

/// The password of the backup being restored.
private struct OpenBackupPasswordSheet: View {
    let error: String?
    let busy: Bool
    let onCancel: () -> Void
    let onDone: (String) -> Void
    @State private var pw = ""
    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Backup password").font(.system(size: 22, weight: .semibold)).foregroundColor(.dvInk)
            Text("The password chosen when this backup was made.").font(.system(size: 14)).foregroundColor(.dvSub)
            SecureField("Password", text: $pw).textContentType(.password)
                .padding(12).background(RoundedRectangle(cornerRadius: 12).fill(Color(hex: 0xF1F4F7)))
            if busy { Text("Opening…").font(.system(size: 13)).foregroundColor(.dvSub) }
            if let error { Text(error).font(.system(size: 13)).foregroundColor(dangerRed) }
            HStack {
                Spacer()
                Button("Cancel", action: onCancel).foregroundColor(.dvSub).padding(.trailing, 18).disabled(busy)
                Button("Open") { onDone(pw) }.font(.system(size: 17, weight: .semibold))
                    .foregroundColor(!pw.isEmpty && !busy ? .dvBlue : .dvSub).disabled(pw.isEmpty || busy)
            }
            .padding(.top, 6)
            Spacer()
        }
        .padding(24)
        .interactiveDismissDisabled(busy)
    }
}

/// Restored: the app closes, and opens again from its icon with everything restored.
private struct RestoredCover: View {
    var body: some View {
        VStack(spacing: 14) {
            Image(systemName: "checkmark.circle.fill").font(.system(size: 56)).foregroundColor(.dvGreen)
            Text("Restored").font(.system(size: 24, weight: .semibold)).foregroundColor(.dvInk)
            Text("SoonLoop closes now. Open it again to finish.").font(.system(size: 15)).foregroundColor(.dvSub)
                .multilineTextAlignment(.center)
            Button(action: { exit(0) }) {
                Text("Close SoonLoop").font(.system(size: 16, weight: .semibold)).foregroundColor(.white)
                    .padding(.horizontal, 32).padding(.vertical, 13).background(Capsule().fill(Color.dvBlue))
            }
            .padding(.top, 8)
        }
        .padding(32)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Color.white.ignoresSafeArea())
        .task {
            // a moment to read it, then the app closes by itself
            try? await Task.sleep(nanoseconds: 4_000_000_000)
            exit(0)
        }
    }
}

/// The system's file picker: save a copy of `exportFile` somewhere, or (nil) pick a backup to open.
/// Opening takes a copy into the app, so a file in iCloud Drive is downloaded first.
private struct DocPicker: UIViewControllerRepresentable {
    let exportFile: URL?
    let onDone: (Bool) -> Void
    var onPicked: (URL) -> Void = { _ in }

    func makeCoordinator() -> Coordinator { Coordinator(self) }

    func makeUIViewController(context: Context) -> UIDocumentPickerViewController {
        let vc: UIDocumentPickerViewController
        if let exportFile {
            vc = UIDocumentPickerViewController(forExporting: [exportFile], asCopy: true)
        } else {
            vc = UIDocumentPickerViewController(forOpeningContentTypes: [.item], asCopy: true)
            vc.allowsMultipleSelection = false
        }
        vc.delegate = context.coordinator
        return vc
    }

    func updateUIViewController(_ vc: UIDocumentPickerViewController, context: Context) {}

    final class Coordinator: NSObject, UIDocumentPickerDelegate {
        let parent: DocPicker
        init(_ parent: DocPicker) { self.parent = parent }

        func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
            if parent.exportFile == nil, let u = urls.first { parent.onPicked(u) } else { parent.onDone(true) }
        }

        func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) { parent.onDone(false) }
    }
}
