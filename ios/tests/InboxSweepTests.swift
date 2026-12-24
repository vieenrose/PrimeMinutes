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

        // As the app really receives files: a copy, which keeps a backdated or a future modification date.
        let src = dir.appendingPathComponent("sources"), inbox = dir.appendingPathComponent("received"), claimed = dir.appendingPathComponent("claimed")
        for d in [src, inbox, claimed.appendingPathComponent("batch")] { try fm.createDirectory(at: d, withIntermediateDirectories: true) }
        for (name, days) in [("backdated.m4a", -30.0), ("future.m4a", 30.0)] {
            let from = src.appendingPathComponent(name)
            try Data([1]).write(to: from)
            try fm.setAttributes([.modificationDate: Date(timeIntervalSinceNow: days * 86_400)], ofItemAtPath: from.path)
            for to in [inbox, claimed.appendingPathComponent("batch")] { try fm.copyItem(at: from, to: to.appendingPathComponent(name)) }
        }
        ShareInbox.sweepReceived(inbox, now: Date(timeIntervalSinceNow: 3_500))
        let kept = try fm.contentsOfDirectory(atPath: inbox.path)
        precondition(kept.count == 2, "both copies kept within the hour after arrival")
        ShareInbox.sweepReceived(inbox, now: Date(timeIntervalSinceNow: 3_700))
        let left = try fm.contentsOfDirectory(atPath: inbox.path)
        precondition(left.isEmpty, "a future date does not outlive the hour")
        // A claimed batch gets its 7 days from the claim.
        try fm.setAttributes([.modificationDate: Date(timeIntervalSinceNow: -30 * 86_400)], ofItemAtPath: claimed.appendingPathComponent("batch").path)
        ShareInbox.sweep(claimed, now: Date(timeIntervalSinceNow: 6 * 86_400))
        precondition(fm.fileExists(atPath: claimed.appendingPathComponent("batch/backdated.m4a").path), "kept for 7 days from the claim")
        ShareInbox.sweep(claimed, now: Date(timeIntervalSinceNow: 8 * 86_400))
        precondition(!fm.fileExists(atPath: claimed.appendingPathComponent("batch").path), "removed after 7 days")
        // The in-app language reaches the widgets and the Share Extension: that table, else the phone's.
        let lproj = dir.appendingPathComponent("B.bundle/en.lproj")
        try fm.createDirectory(at: lproj, withIntermediateDirectories: true)
        let main = Bundle(path: lproj.deletingLastPathComponent().path)!, suite = "inbox-sweep-language", d = UserDefaults(suiteName: suite)!
        defer { d.removePersistentDomain(forName: suite) }
        precondition(SharedLanguage.bundle(in: main, defaults: d) == main, "nothing mirrored")
        SharedLanguage.mirror("en", to: d)
        precondition(SharedLanguage.bundle(in: main, defaults: d).bundleURL.lastPathComponent == "en.lproj", "chosen language")
        SharedLanguage.mirror("system", to: d)
        precondition(SharedLanguage.bundle(in: main, defaults: d) == main, "system follows the phone")
        print("inbox sweep tests passed")
    }
}
