import Foundation

/// A received copy keeps the original's modification date: the launch sweep must count from its arrival, or an old
/// recording opened from outside is deleted before the cold-launched app imports it.
@main struct InboxSweepTests {
    static func main() throws {
        let fm = FileManager.default
        let dir = fm.temporaryDirectory.appendingPathComponent("inbox-sweep-\(UUID().uuidString)")
        try fm.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? fm.removeItem(at: dir) }
        let old = dir.appendingPathComponent("old-recording.m4a")
        try Data([1]).write(to: old)
        try fm.setAttributes([.modificationDate: Date(timeIntervalSinceNow: -30 * 86_400), .creationDate: Date(timeIntervalSinceNow: -30 * 86_400)], ofItemAtPath: old.path)

        ShareInbox.sweepReceived(dir)
        precondition(fm.fileExists(atPath: old.path), "a just received old recording must survive the launch sweep")
        ShareInbox.sweepReceived(dir, now: Date(timeIntervalSinceNow: 3_500))
        precondition(fm.fileExists(atPath: old.path), "kept within the hour after arrival")
        ShareInbox.sweepReceived(dir, now: Date(timeIntervalSinceNow: 3_700))
        precondition(!fm.fileExists(atPath: old.path), "a leftover is removed an hour after arrival")
        print("inbox sweep tests passed")
    }
}
