import SwiftUI
import UIKit
import UserNotifications

extension Utterance: TimedLine {}   // already has start and text

/// Name and keyword alerts while recording (#53), the app side: the words chosen in Settings, and where an alert goes. With the
/// capture screen in front (app active), a haptic and a chip on that screen; otherwise (another app, screen off, phone in a
/// pocket) a time-sensitive local notification that brings the capture screen up at that line. The matching itself is
/// `KeywordAlertMatcher`, run by the live recording loop through `Sink`. Twin of Android `KeywordAlerts`.
///
/// Without the notification permission the chip and the haptic still work: `canNotify` tells Settings why the alerts cannot reach
/// the user outside the capture screen. The haptic never depends on the permission.
@MainActor final class KeywordAlerts: ObservableObject {
    static let shared = KeywordAlerts()

    /// userInfo keys of an alert's notification: the recording, and the line's start (s).
    nonisolated static let runKey = "keywordAlertRun", secKey = "keywordAlertSec"
    nonisolated static let notificationId = "keyword-alert", categoryId = "keyword-alert"

    // MARK: Settings

    private nonisolated static let nameKey = "alerts.name", wordsKey = "alerts.keywords"

    /// "My name" (kept as typed) and the keyword list; both empty = alerts off.
    struct Config: Equatable {
        var name = "", keywords: [String] = []
        /// The words watched for, the name first.
        var words: [String] {
            var seen = Set<String>()
            return ([name] + keywords).map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty && seen.insert($0).inserted }
        }
    }

    @Published private(set) var config: Config
    /// The words, readable off the main actor (the recording loop reads them with every snapshot).
    private nonisolated static let snapLock = NSLock()
    private nonisolated(unsafe) static var snapshot: [String] = []   // guarded by snapLock
    nonisolated static var currentWords: [String] { snapLock.lock(); defer { snapLock.unlock() }; return snapshot }

    private init() {
        let d = UserDefaults.standard
        let c = Config(name: d.string(forKey: Self.nameKey) ?? "",
                       keywords: (d.string(forKey: Self.wordsKey) ?? "").split(separator: "\n").map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty })
        config = c
        Self.publish(c)
    }
    private nonisolated static func publish(_ c: Config) { snapLock.lock(); snapshot = c.words; snapLock.unlock() }

    /// Saves `c`; a recording in progress watches the new words from its next settled line.
    func save(_ c: Config) {
        var clean = c
        var seen = Set<String>()
        clean.keywords = c.keywords.map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty && seen.insert($0.lowercased()).inserted }
        guard clean != config else { return }
        config = clean
        Self.publish(clean)
        UserDefaults.standard.set(clean.name, forKey: Self.nameKey)
        UserDefaults.standard.set(clean.keywords.joined(separator: "\n"), forKey: Self.wordsKey)
    }

    // MARK: The recording being watched, its latest alert and the jumps to a line

    /// The recording being watched, nil = none.
    private var run: String?
    private var seq = 0

    /// An alert of recording `run`: the words heard on the line starting at `startSec`.
    struct Alert: Equatable, Identifiable { let run: String, keywords: [String], startSec: Double, text: String, id: Int }
    /// The capture screen's chip: the latest alert of the recording, until dismissed or opened.
    @Published private(set) var latest: Alert?

    /// A request to scroll the capture screen to the line starting at `sec` of recording `run`.
    struct Jump: Equatable { let run: String, sec: Double, id: Int }
    @Published private(set) var jump: Jump?

    func dismiss(_ a: Alert) { if latest == a { latest = nil } }
    func consume(_ j: Jump) { if jump == j { jump = nil } }

    /// Scroll the capture screen to that line (the chip, or the notification): false when that recording is over (its capture
    /// screen is gone).
    @discardableResult func requestJump(run: String, sec: Double) -> Bool {
        guard let cur = self.run, cur == run else { return false }
        seq += 1; jump = Jump(run: run, sec: sec, id: seq)
        return true
    }

    /// A tapped alert notification (AppDelegate): the capture screen at that line.
    @discardableResult func fromNotification(_ userInfo: [AnyHashable: Any]) -> Bool {
        guard let run = userInfo[Self.runKey] as? String else { return false }
        return requestJump(run: run, sec: (userInfo[Self.secKey] as? Double) ?? 0)
    }

    /// How many capture screens are in view (0 or 1; a count so a late disappear cannot clear a new one).
    private var shown = 0

    /// The capture screen's transcript came into view or left it. In view, the notification is redundant (its chip is there): withdrawn.
    func captureShown(_ visible: Bool) {
        if visible { shown += 1; UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: [Self.notificationId]) }
        else { shown = max(0, shown - 1) }
    }

    /// The app is in front again: the notification is redundant (the chip shows the alert).
    func withdrawNotification() { UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: [Self.notificationId]) }

    func begin(_ run: String) { self.run = run; latest = nil; jump = nil }
    func end(_ run: String) {
        guard self.run == run else { return }   // a newer recording already began
        self.run = nil; latest = nil; jump = nil
    }

    /// A hit of recording `run`: the chip always (a returning user sees what buzzed), and a haptic when the capture screen is in
    /// front with the app active, else a notification.
    func alert(_ run: String, _ hit: KeywordAlertMatcher.Hit) {
        guard self.run == run else { return }
        seq += 1
        let a = Alert(run: run, keywords: hit.keywords, startSec: hit.startSec, text: hit.text, id: seq)
        latest = a
        if shown > 0 && UIApplication.shared.applicationState == .active { Self.haptic() } else { notify(a) }
    }

    // MARK: Haptic and notification

    /// Two short pulses, felt in a pocket or a hand; whatever the notification permission says. Recording keeps haptics on
    /// (`Recorder` sets allowHapticsAndSystemSoundsDuringRecording).
    static func haptic() {
        let g = UINotificationFeedbackGenerator()
        g.prepare(); g.notificationOccurred(.warning)
    }

    /// Notification permission as the system reports it; Settings reads it on appear and on every return to the app.
    @Published private(set) var authorization: UNAuthorizationStatus = .notDetermined
    var canNotify: Bool { authorization == .authorized || authorization == .provisional || authorization == .ephemeral }

    func refreshAuthorization() async {
        authorization = await UNUserNotificationCenter.current().notificationSettings().authorizationStatus
    }

    /// Asks for the permission (once: the system remembers the answer); then reads the status again.
    func requestPermission() async {
        if !Dev.quiet { _ = try? await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound]) }
        await refreshAuthorization()
    }

    /// Settings' way to turn the notifications back on: the app's notification page in the system Settings.
    func openNotificationSettings() {
        guard let u = URL(string: UIApplication.openNotificationSettingsURLString) else { return }
        UIApplication.shared.open(u)
    }

    private func notify(_ a: Alert) {
        let center = UNUserNotificationCenter.current()
        Task {
            await refreshAuthorization()
            guard canNotify else {
                // No notification allowed: a user in the app on another screen still feels it (the chip waits on the capture screen).
                if UIApplication.shared.applicationState == .active { Self.haptic() }
                return
            }
            // The lock screen set to hide previews shows this instead of the meeting's words.
            center.setNotificationCategories([UNNotificationCategory(identifier: Self.categoryId, actions: [], intentIdentifiers: [],
                                                                    hiddenPreviewsBodyPlaceholder: L("alerts_heard_public"), options: [])])
            let c = UNMutableNotificationContent()
            c.title = L("alerts_heard", a.keywords.joined(separator: ", "), Export.mmss(a.startSec))
            c.body = a.text
            c.sound = .default
            c.categoryIdentifier = Self.categoryId
            c.threadIdentifier = Self.categoryId
            // A meeting word is the kind of thing the user asked to be told about now: Time Sensitive breaks through a Focus.
            // (The system delivers it as an ordinary alert when the app lacks the capability: nothing else changes.)
            c.interruptionLevel = .timeSensitive
            c.userInfo = [Self.runKey: a.run, Self.secKey: a.startSec]
            do { try await center.add(UNNotificationRequest(identifier: Self.notificationId, content: c, trigger: nil)) }
            catch { StatusLog.add("keyword alert notification failed: \(error)") }
        }
    }

    // MARK: The recording pipeline's way in

    /// One recording's watch: `run` identifies it in the alerts and in the notification's deep link.
    nonisolated static func watch(run: String) -> KeywordWatch { KeywordWatch(Sink(), run: run) }

    /// The live recording loop's sink. Calls come from the engine's thread: they reach the main actor in order.
    final class Sink: KeywordAlertSink, @unchecked Sendable {
        func words() -> [String] { KeywordAlerts.currentWords }
        func fold(_ text: String) -> String { PeopleStore.fold(text) }
        func begin(_ run: String) throws { DispatchQueue.main.async { MainActor.assumeIsolated { KeywordAlerts.shared.begin(run) } } }
        func alert(_ run: String, _ hit: KeywordAlertMatcher.Hit) throws { DispatchQueue.main.async { MainActor.assumeIsolated { KeywordAlerts.shared.alert(run, hit) } } }
        func end(_ run: String) { DispatchQueue.main.async { MainActor.assumeIsolated { KeywordAlerts.shared.end(run) } } }
        func failed(_ error: Error) { StatusLog.add("keyword alerts stopped for this recording: \(error)") }
    }
}
