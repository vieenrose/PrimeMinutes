import SwiftUI
import UserNotifications
import os

/// Mic chunks arrive on the audio thread, the engine loop drains them on another.
final class ChunkBuffer: @unchecked Sendable {
    private var data: [Float] = []; private let lock = NSLock()
    func add(_ c: [Float]) { lock.lock(); data += c; lock.unlock() }
    func take() -> [Float] { lock.lock(); defer { lock.unlock() }; let d = data; data = []; return d }
    private var shut = false
    var closed: Bool { lock.lock(); defer { lock.unlock() }; return shut }
    func close() { lock.lock(); shut = true; lock.unlock() }
}

/// Local notification when a meeting is ready (Android posts one from its foreground service).
enum Notifier {
    static func requestPermission() {
        if Dev.quiet { return }   // DEV: scripted runs cannot answer the system alert (it would sit over Settings and the library)
        UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound]) { _, _ in }
    }
    static func done(_ title: String) {
        // One notification that each new meeting replaces (Android reuses one id); never an empty body (untitled meeting).
        let c = UNMutableNotificationContent(); c.title = L("notif_session_ready"); c.body = title.isEmpty ? L("meeting") : title; c.sound = .default
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: "session-ready", content: c, trigger: nil))
    }
    /// A call took the mic and the app is not in front: the recording is paused until it is reopened.
    /// Posted only with permission already given (never a prompt in the middle of a call).
    static func micPaused() {
        if Dev.quiet { return }
        UNUserNotificationCenter.current().getNotificationSettings { s in
            guard s.authorizationStatus == .authorized || s.authorizationStatus == .provisional else { return }
            let c = UNMutableNotificationContent(); c.title = L("notif_mic_paused_title"); c.body = L("notif_mic_paused_body"); c.sound = .default
            c.interruptionLevel = .timeSensitive
            UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: "mic-paused", content: c, trigger: nil))
        }
    }
    static func micResumed() { UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: ["mic-paused"]) }
    /// Permission already given. Never a prompt.
    static func authorized() async -> Bool {
        if Dev.quiet { return false }
        let s = await UNUserNotificationCenter.current().notificationSettings().authorizationStatus
        return s == .authorized || s == .provisional
    }
    /// The models a waiting meeting needs are here, but iOS did not leave the time to process it (ModelsReadyRun).
    static func modelsReady() async {
        let c = UNMutableNotificationContent(); c.title = L("notif_models_ready_title"); c.body = L("notif_models_ready_body"); c.sound = .default
        try? await UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: "models-ready", content: c, trigger: nil))
    }
    static func modelsReadyDone() {
        let n = UNUserNotificationCenter.current()
        n.removePendingNotificationRequests(withIdentifiers: ["models-ready"]); n.removeDeliveredNotifications(withIdentifiers: ["models-ready"])
    }
    /// Android: a queued item that could not be processed (it stays in the queue with Retry).
    static func failed(_ title: String) {
        let c = UNMutableNotificationContent(); c.title = L("svc_queue_item_failed", title); c.body = L("svc_queue_item_failed_hint"); c.sound = .default
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: UUID().uuidString, content: c, trigger: nil))
    }
}

/// Every status line, timestamped, in Documents/status.log (pullable with devicectl: the console is not always attached).
enum StatusLog {
    // DEV builds keep it in Documents for the device test scripts; a release keeps it in Caches, which is
    // never backed up (it carries meeting titles and progress lines).
    #if VOX_DEV
    static let url = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0].appendingPathComponent("status.log")
    #else
    static let url = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0].appendingPathComponent("status.log")
    #endif
    private static let q = DispatchQueue(label: "statuslog", qos: .utility)   // never block the app on file I/O (a stalled devicectl copy held the file)
    nonisolated(unsafe) private static var lastKey = "", lastAt = Date.distantPast
    static func add(_ s: String) {
        let now = Date()
        q.async {
            // progress lines ("轉錄中 12 / 300 秒") differ only by digits: keep one every 15 s
            let key = String(s.filter { !$0.isNumber })
            if key == lastKey && now.timeIntervalSince(lastAt) < 15 { return }
            lastKey = key; lastAt = now
            if let n = (try? FileManager.default.attributesOfItem(atPath: url.path))?[.size] as? Int, n > 1_000_000 { try? FileManager.default.removeItem(at: url) }
            guard let d = (ISO8601DateFormatter().string(from: now) + " " + s + "\n").data(using: .utf8) else { return }
            if let h = try? FileHandle(forWritingTo: url) { defer { try? h.close() }; _ = try? h.seekToEnd(); try? h.write(contentsOf: d) } else { try? d.write(to: url) }
        }
    }
}

/// Debug watchdog: logs the engine stage when it has not changed for 60 s (a hung call shows up in status.log).
enum Stage {
    nonisolated(unsafe) static var name = "idle"; nonisolated(unsafe) static var since = Date()
    static func set(_ n: String) { name = n; since = Date() }
    static let watchdog: Void = { Thread.detachNewThread { while true { Thread.sleep(forTimeInterval: 60)
        let d = Int(Date().timeIntervalSince(since)); if name != "idle" && d >= 60 { StatusLog.add("trace stage \(name) stuck \(d) s, \(os_proc_available_memory() / 1_048_576) MB free") } } } }()
}

/// Test hooks (VOX_* environment variables, the Sample button) exist only in builds made with DEV=1.
/// DEV: VOX_SNAP="3,8" writes the screen to Documents/snap1.png, snap2.png… at those seconds after launch, so a
/// device run can be checked without Xcode (pulled with devicectl). Not compiled into release builds.
enum Snap {
    @MainActor static func schedule(_ spec: String) {
        for (i, t) in spec.split(separator: ",").compactMap({ Double($0) }).enumerated() {
            DispatchQueue.main.asyncAfter(deadline: .now() + t) {
                guard let w = UIApplication.shared.connectedScenes.compactMap({ ($0 as? UIWindowScene)?.keyWindow }).first else { return }
                let img = UIGraphicsImageRenderer(bounds: w.bounds).image { _ in w.drawHierarchy(in: w.bounds, afterScreenUpdates: true) }
                try? img.pngData()?.write(to: FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0].appendingPathComponent("snap\(i + 1).png"))
            }
        }
    }
}

/// DEV: VOX_FRAMES=<seconds> writes the screen every <seconds> to Documents/frames/f00001.jpg… (point size, scale 1)
/// until Documents/frames/STOP exists; real-device stand-in for a screen recorder, for the README demo.
enum Frames {
    @MainActor static func start(_ every: Double) {
        let dir = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0].appendingPathComponent("frames")
        try? FileManager.default.removeItem(at: dir); try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let c = Capture(dir)
        Timer.scheduledTimer(withTimeInterval: every, repeats: true) { t in
            if !MainActor.assumeIsolated({ c.frame() }) { t.invalidate() }   // a main run loop timer
        }
    }
    /// The frame counter and render format, main actor only.
    @MainActor private final class Capture {
        let dir: URL, fmt = UIGraphicsImageRendererFormat(); var n = 0
        init(_ dir: URL) { self.dir = dir; fmt.scale = 1 }
        /// False once Documents/frames/STOP exists.
        func frame() -> Bool {
            if FileManager.default.fileExists(atPath: dir.appendingPathComponent("STOP").path) { return false }
            guard let w = UIApplication.shared.connectedScenes.compactMap({ ($0 as? UIWindowScene)?.keyWindow }).first else { return true }
            let img = UIGraphicsImageRenderer(bounds: w.bounds, format: fmt).image { _ in w.drawHierarchy(in: w.bounds, afterScreenUpdates: false) }
            n += 1; try? img.jpegData(compressionQuality: 0.8)?.write(to: dir.appendingPathComponent(String(format: "f%05d.jpg", n)))
            return true
        }
    }
}

enum Dev {
    /// The root view's onAppear runs again when a cover closes; the launch hooks must run once.
    @MainActor static var ranOnce = false
    @MainActor static var ranPeopleOps = false
    @MainActor static var ranVoiceOps = false
    #if VOX_DEV
    static let on = true
    static let env = ProcessInfo.processInfo.environment
    #else
    static let on = false
    static let env: [String: String] = [:]
    #endif
    /// A scripted run (README shots, XCUITest, `simctl launch` over ssh) that nobody can answer a system permission
    /// alert for: every permission request the app makes on its own (notifications, contacts) and the download-size prompt
    /// stand down, so no alert opens over the screen under test. VOX_NONOTIF / VOX_SHOTS were the two older switches; VOX_UITEST is the test target's.
    /// Item 247: on the Simulator these switches are read from the process environment even in a build without VOX_DEV (the
    /// release-configuration simulator app a scripted run installs): there the `env` above is empty, the notification alert
    /// stayed up and no import started. A device build never reads them (the Simulator is not a place a user installs from).
    static var quiet: Bool {
        #if targetEnvironment(simulator)
        let e = ProcessInfo.processInfo.environment
        #else
        let e = env
        #endif
        return e["VOX_UITEST"] != nil || e["VOX_SHOTS"] != nil || e["VOX_NONOTIF"] != nil
    }
}

/// Set on the main actor, polled by the run's thread.
enum StopFlag {
    private static let flag = OSAllocatedUnfairLock(initialState: false)
    static var on: Bool { get { flag.withLock { $0 } } set { flag.withLock { $0 = newValue } } }
}

/// Touch confirmation at the moments the app answers the user: on the result of a long task, not on the tap.
/// Callable from any thread (queue callbacks, DispatchQueue closures): each call bumps a main-actor bus that the
/// root view observes with `.sensoryFeedback` (`hapticFeedback()` on ContentView), so SwiftUI owns and prepares
/// the generators instead of a fresh, unprepared UIKit generator per call.
enum Haptics {
    /// A long task ended: a meeting was saved, an answer finished, an export is ready.
    nonisolated static func success() { post(.success) }
    /// A destructive step completed (meetings deleted).
    nonisolated static func destructive() { post(.impact(weight: .heavy)) }
    /// A momentary switch flipped (recording started / stopped).
    nonisolated static func toggle(_ on: Bool) { post(.impact(weight: on ? .medium : .light)) }
    private nonisolated static func post(_ f: SensoryFeedback) {
        // No shared closure: a local one is not Sendable, and handing it to the main queue was a strict-concurrency warning.
        if Thread.isMainThread { MainActor.assumeIsolated { HapticBus.shared.send(f) } }
        else { DispatchQueue.main.async { HapticBus.shared.send(f) } }
    }
}

/// The pending haptic: `tick` changes on every send so equal feedbacks in a row still fire.
@MainActor @Observable final class HapticBus {
    static let shared = HapticBus()
    private(set) var tick = 0
    private(set) var feedback: SensoryFeedback = .success
    func send(_ f: SensoryFeedback) {
        feedback = f; tick &+= 1
        log.debug("haptic \(String(describing: f), privacy: .public) #\(self.tick)")
        #if VOX_DEV
        StatusLog.add("haptic \(f) #\(tick)")   // device checks read status.log
        #endif
    }
    private let log = Logger(subsystem: "studio.primeminutes", category: "haptics")
}

extension View {
    /// Plays every `Haptics` call through SwiftUI's sensory feedback; apply once, at the root.
    func hapticFeedback() -> some View {
        sensoryFeedback(trigger: HapticBus.shared.tick) { _, _ in HapticBus.shared.feedback }
    }
}

extension View {
    /// At least 44x44 pt of hit area (HIG): grows the control's frame, its drawing is untouched.
    func tapTarget(_ side: CGFloat = 44) -> some View {
        frame(minWidth: side, minHeight: side).contentShape(Rectangle())
    }
    /// The 44 pt height only: for controls packed in a dense row, where the width must stay intrinsic.
    func tapHeight(_ h: CGFloat = 44) -> some View {
        frame(minHeight: h).contentShape(Rectangle())
    }
}
