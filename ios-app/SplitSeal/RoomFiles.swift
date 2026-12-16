import Foundation

/*
 What a group's meetings leave on this phone, in the group's folder (ChatFiles.swift) next to what
 was sent in its chat (owner 2026-12-16: "this file folder should show any image or activity in the
 room"): the host's meeting recordings (MeetRecord.swift), and the photos, videos and files sent in
 the meeting's chat (MeetFiles.swift), mine and the ones I received. Mirrors Android RoomFiles.kt.

 A list of where those files are, only on this phone; nothing is sent. A meeting's chat files sit
 in Caches, which iOS may empty, so the group's copy is a hard link (no extra space) in the app's
 own folder. A file deleted (a recording deleted from its box) drops out of the folder by itself.
*/
final class RoomFiles: ObservableObject {
    static let shared = RoomFiles()
    /// Bumped on every change, so an open folder reads the list again.
    @Published private(set) var rev = 0

    private static let lock = NSLock()
    private static func defaultsKey(_ room: String) -> String { "room_files_\(room)" }
    private static let roomsKey = "room_files_rooms"

    /// A group's key, as its chat is stored (`ChatGroup.key`); "" for a meeting not started from a group.
    static func keyOf(_ group: String) -> String { group.isEmpty ? "" : "g:\(group)" }

    /// The app's own folder for a group's meeting files (not backed up, not in Files).
    static func dir(_ room: String) -> URL {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        let safe = room.replacingOccurrences(of: ":", with: "-")
        var d = base.appendingPathComponent("room-files/\(safe)", isDirectory: true)
        try? FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
        var v = URLResourceValues()
        v.isExcludedFromBackup = true
        try? d.setResourceValues(v)
        return d
    }

    private static func read(_ room: String) -> [[String: Any]] {
        guard let data = UserDefaults.standard.data(forKey: defaultsKey(room)),
              let a = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]] else { return [] }
        return a
    }

    private static func write(_ room: String, _ a: [[String: Any]]) {
        if let data = try? JSONSerialization.data(withJSONObject: a) {
            UserDefaults.standard.set(data, forKey: defaultsKey(room))
        }
        var rooms = UserDefaults.standard.stringArray(forKey: roomsKey) ?? []
        if !rooms.contains(room) {
            rooms.append(room)
            UserDefaults.standard.set(rooms, forKey: roomsKey)
        }
    }

    private static func bump() { DispatchQueue.main.async { shared.rev += 1 } }

    /// Put `f` in `room`'s folder (once per id). `keepCopy`: link it into the app's own folder first
    /// (a meeting chat file, which lives in Caches).
    static func add(_ room: String, _ f: ChatFile, keepCopy: Bool = false) {
        guard !room.isEmpty else { return }
        lock.lock()
        defer { lock.unlock() }
        var a = read(room)
        if a.contains(where: { ($0["id"] as? String) == f.id }) { return }
        var url = f.url
        if keepCopy {
            // a name of its own: each meeting numbers its files from 1
            let to = dir(room).appendingPathComponent("\(UUID().uuidString.prefix(8))-\(f.url.lastPathComponent)")
            if (try? FileManager.default.linkItem(at: f.url, to: to)) != nil
                || (try? FileManager.default.copyItem(at: f.url, to: to)) != nil {
                url = to
            }
        }
        a.append(["id": f.id, "path": url.path, "mime": f.mime, "name": f.name, "ts": f.ts,
                  "by": f.by, "file": f.asFile, "rec": f.rec])
        write(room, a)
        bump()
    }

    /// What `room`'s meetings left that is still on the phone.
    static func list(_ room: String) -> [ChatFile] {
        guard !room.isEmpty else { return [] }
        lock.lock()
        let a = read(room)
        lock.unlock()
        let fm = FileManager.default
        return a.compactMap { o in
            guard let path = o["path"] as? String, fm.fileExists(atPath: path) else { return nil }
            let url = URL(fileURLWithPath: path)
            let size = ((try? fm.attributesOfItem(atPath: path))?[.size] as? NSNumber)?.int64Value ?? 0
            let name = o["name"] as? String ?? ""
            return ChatFile(id: o["id"] as? String ?? path, url: url, mime: o["mime"] as? String ?? "",
                            name: name.isEmpty ? url.lastPathComponent : name, size: size,
                            ts: (o["ts"] as? Double) ?? 0, by: o["by"] as? String ?? "",
                            asFile: (o["file"] as? Bool) == true, rec: (o["rec"] as? Bool) == true)
        }
    }

    /// Is this file in some group's folder?
    static func has(_ path: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        for room in UserDefaults.standard.stringArray(forKey: roomsKey) ?? [] {
            if read(room).contains(where: { ($0["path"] as? String) == path }) { return true }
        }
        return false
    }

    /// A file moved (a saved recording kept for its group): every folder that had it follows.
    static func moved(from: String, to: String) {
        lock.lock()
        for room in UserDefaults.standard.stringArray(forKey: roomsKey) ?? [] {
            var a = read(room)
            var changed = false
            for i in a.indices where (a[i]["path"] as? String) == from {
                a[i]["path"] = to
                changed = true
            }
            if changed { write(room, a) }
        }
        lock.unlock()
        bump()
    }

    /// A file deleted: out of every folder.
    static func dropped(_ path: String) {
        lock.lock()
        for room in UserDefaults.standard.stringArray(forKey: roomsKey) ?? [] {
            let a = read(room)
            let keep = a.filter { ($0["path"] as? String) != path }
            if keep.count != a.count { write(room, keep) }
        }
        lock.unlock()
        bump()
    }
}
