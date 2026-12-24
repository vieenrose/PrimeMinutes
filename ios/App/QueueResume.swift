import Foundation

/// One drain loop at a time, and a start asked for while it runs or unwinds is not lost: a foreground `drain()`
/// arriving before an expired job has returned used to be dropped, leaving the queue idle (PR #70 review).
@MainActor final class DrainGate {
    private(set) var running = false
    private var again = false
    private var passWaiters: [CheckedContinuation<Void, Never>] = []
    private(set) var task: Task<Void, Never>?
    private let appIsActive: @MainActor () -> Bool
    init(appIsActive: @escaping @MainActor () -> Bool) { self.appIsActive = appIsActive }

    /// The user's Stop: a start asked for before it must not restart the queue once the pass returns.
    func forgetRequest() { again = false }

    /// Returns when the pass under way has ended (at once when none is). `task` may last much longer: back in front, the
    /// queue starts again inside it.
    func passEnd() async {
        guard running else { return }
        await withCheckedContinuation { passWaiters.append($0) }
    }

    /// The stop the waiters count on is not coming (the queue goes on in front): they are let go now.
    func releaseWaiters() { let w = passWaiters; passWaiters = []; w.forEach { $0.resume() } }

    /// `pass` runs the queue once and returns true when it stopped because it yielded to the system. After a yield the
    /// queue restarts only if a start was asked for meanwhile AND the app is in front (never a spin in the background).
    func start(pass: @escaping @MainActor () async -> Bool, finished: @escaping @MainActor () -> Void) {
        if running { again = true; return }
        running = true
        task = Task {
            var yielded = false
            repeat {
                again = false; yielded = await pass()
                releaseWaiters()
            } while again && (!yielded || appIsActive())
            running = false; again = false
            finished()
        }
    }
}

/// Why the running job is being stopped. The user's Stop always wins over a system yield, whichever came first:
/// a yielded job stays queued and may restart, a stopped one is parked until resumed.
struct StopReason {
    private(set) var yielding = false
    /// The background window is over. False (nothing to do) when a stop is already under way.
    mutating func system(alreadyStopping: Bool) -> Bool {
        guard !alreadyStopping else { return false }
        yielding = true; return true
    }
    mutating func user() { yielding = false }
    /// Read once per finished job.
    mutating func take() -> Bool { defer { yielding = false }; return yielding }
    /// Read once before a job begins: a yield asked for while none was running holds it back, unless the app is in front again.
    mutating func takeBeforeJob(inBackground: Bool) -> Bool { take() && inBackground }
}

/// The models a waiting meeting needs have landed with the app in the background: what to do about it, asked when they
/// land, again when the attempt is over, and when the app is back in front.
enum ModelsReadyPlan {
    /// `attempt`: process now, on the few seconds iOS grants. `notify`: tell the user to open the app.
    /// `withdraw`: that notification has nothing left to say. `leave`: neither now.
    enum Step { case attempt, notify, withdraw, leave }
    struct State {
        var inBackground = true, modelsReady = true
        /// A queued meeting that opening the app would process (not a stopped, failed or corrupt one).
        var work = true
        var recording = false, batteryLow = false
        /// iOS already gave the queue a longer window (BGProcessingTask, or iOS 26's continued task).
        var windowOpen = false
        var tried = false
        /// Permission given earlier: it is never asked for here.
        var mayNotify = true
    }
    static func step(_ s: State) -> Step {
        guard s.inBackground, s.work else { return .withdraw }
        guard s.modelsReady, !s.recording, !s.batteryLow, !s.windowOpen else { return .leave }
        if !s.tried { return .attempt }
        return s.mayNotify ? .notify : .leave
    }
    /// The attempt stops before iOS takes the time back (the job needs a moment to reach its checkpoint), and before the
    /// processor time that gets a background app killed (80 % of one core over a minute, 48 s).
    static func mustYield(secondsLeft: Double, cpuSeconds: Double) -> Bool { secondsLeft < 10 || cpuSeconds > 35 }
    /// Whether an attempt may begin at all: the checks before it, and the file's own SHA-256, use up the same time.
    static func mayAttempt(expired: Bool, secondsLeft: Double) -> Bool { !expired && !mustYield(secondsLeft: secondsLeft, cpuSeconds: 0) }
    /// The queue may start because a download ended or the network changed. In the background it waits for the attempt, a
    /// processing window or the app itself: a full run would load the summary model with no time left.
    static func mayDrain(inBackground: Bool, windowOpen: Bool, recording: Bool) -> Bool { !inBackground || windowOpen || recording }
    /// Follows an attempt until its drain has really stopped, however long after `over`; or until it is no longer an
    /// attempt (`mine`: the app is back in front, or a processing window opened), when the queue goes on without it.
    @MainActor static func follow(draining: () -> Bool, mine: () -> Bool, over: () -> Bool, yield: () -> Void, tick: () async -> Void) async {
        while draining(), mine() {
            if over() { yield() }
            await tick()
        }
    }
}

/// The speech model, once its files are here. A stop asked for during the download wins: nothing is loaded for a run
/// that ends at its first chunk.
enum SpeechLoad<Engine> {
    case loaded(Engine), failed, stopped
    static func run(download: () async -> Bool, stopped: () -> Bool, load: () -> Engine?) async -> Self {
        let ready = await download()
        if stopped() { return .stopped }
        guard ready, let engine = load() else { return .failed }
        return .loaded(engine)
    }
}

/// The notes model's files, waited for or downloaded when missing. A stop starts neither, and wins over a failed download.
enum NotesDownload {
    case ready, stopped, failed(Error)
    static func run(missing: () async -> Bool, stopped: () -> Bool, wait: () async -> Void, fetch: () async throws -> Void) async -> Self {
        if await missing(), !stopped() { await wait() }
        if await missing(), !stopped() {
            do { try await fetch() } catch { return stopped() ? .stopped : .failed(error) }
        }
        return stopped() ? .stopped : .ready
    }
}

/// A processing window's work and its expiration, both on the main actor. iOS may take the window back before the work
/// begins: the work is then skipped for good, and only `missed` runs.
enum WindowStart {
    private final class Gate: @unchecked Sendable {
        private let lock = NSLock()
        private var begun = false, over = false
        /// False when the window is already over.
        func begin() -> Bool { lock.lock(); defer { lock.unlock() }; begun = !over; return begun }
        /// True when the work had begun.
        func expire() -> Bool { lock.lock(); defer { lock.unlock() }; over = true; return begun }
    }
    static func run(setExpiration: (@escaping @Sendable () -> Void) -> Void, work: @escaping @MainActor @Sendable () async -> Void,
                    expired: @escaping @MainActor @Sendable () -> Void, missed: @escaping @MainActor @Sendable () async -> Void) {
        let gate = Gate()
        Task { @MainActor in if gate.begin() { await work() } else { await missed() } }
        setExpiration { if gate.expire() { Task { @MainActor in expired() } } }
    }
}

/// The iOS 26 continued tasks that have started and not ended, oldest first. The newest is in charge of the queue,
/// whichever pass it was asked for: a task that was refused, failed or never started is not here, so the one before it
/// stays in charge (a later pass, begun in the background, has no task of its own).
struct ContinuedWindows {
    private var open: [String] = []
    mutating func started(_ id: String) { open.append(id) }
    /// Whether this task goes on: the queue runs and no newer task has taken over.
    func covers(_ id: String, draining: Bool) -> Bool { draining && open.last == id }
    /// Returns true when no task is left: if this one expired, the running job must stop.
    mutating func ended(_ id: String) -> Bool { open.removeAll { $0 == id }; return open.isEmpty }
}

/// A start the user asked for, and what the size prompt's answer runs.
enum QueueStart {
    /// Models missing: the prompt first, with the drain as what agreeing runs.
    @MainActor static func start(blocked: Bool, ask: (@escaping () -> Void) -> Void, drain: @escaping () -> Void) {
        if blocked { ask(drain) } else { drain() }
    }
    /// After "Download now" / "Wi-Fi only": the download starts, then the waiting run or else the queue. Waiting for
    /// Wi-Fi runs nothing: the network watch starts the queue once it is there. `keepsAction` (a file import): the
    /// action only puts the file on the queue, so it runs even while waiting.
    @MainActor static func answered(waitsForWifi: Bool, keepsAction: Bool = false, prefetch: () -> Void, action: (() -> Void)?, ready: () -> Void) {
        guard !waitsForWifi else { if keepsAction { action?() }; return }
        prefetch()
        if let action { action() } else { ready() }
    }
}

/// A queued file nothing can be decoded from is corrupt: a permanent state, not a failed run to retry.
enum MediaCheck {
    static func isCorrupt(seconds: Double?) -> Bool {
        guard let s = seconds else { return true }
        return !(s.isFinite && s > 0)
    }
    /// One failed open may be transient (the job is parked with a Retry); the second is permanent.
    static func isPermanent(failedOpens: Int) -> Bool { failedOpens >= 2 }
    /// A permanently corrupt file is not work: no background task, no place in the queue's count.
    static func isWork(corrupt: Bool?) -> Bool { corrupt != true }
}

/// What the queue bar's "Process all" does with the waiting jobs. A job stopped by the user is parked (kept queued,
/// skipped by the drain) until resumed; parked used to live only in memory, so "Process all" counted it but the drain
/// skipped it and the tap did nothing until a relaunch. "Process all" is an explicit action: it unparks the stopped
/// jobs. A failed one keeps its error and its own Retry (never looped on), a downloading one waits for its file.
enum QueueResume {
    /// The jobs "Process all" will run (in queue order) and the parked ones it must release first.
    static func plan(waiting: [(id: UUID, downloading: Bool)], parked: Set<UUID>, failed: Set<UUID>) -> (run: [UUID], unpark: Set<UUID>) {
        let run = waiting.filter { !$0.downloading && !failed.contains($0.id) }.map(\.id)
        return (run, parked.intersection(run))
    }
}

/// The queue strip's four steps: 1 transcription, 2 the AI reading, 3 writing the summary, 4 title and index. The
/// reader also takes notes while the audio is still transcribed, so its events count only once step 2 is reached.
enum JobStage {
    static func advance(_ now: Int, to n: Int) -> Int { now >= 2 && n > now ? n : now }
}

/// Marks left on disk while a run or a recording is going: one still there at launch means the app died in the middle.
enum RunMarker {
    static let job = "activeRun", recording = "activeRecording"
    /// Read once, before this launch writes its own marks (`set` reads it first).
    static let interrupted = take(.standard)
    static func take(_ d: UserDefaults) -> Bool {
        let hit = d.bool(forKey: job) || d.bool(forKey: recording)
        d.removeObject(forKey: job); d.removeObject(forKey: recording)
        return hit
    }
    static func set(_ key: String, _ on: Bool) {
        _ = interrupted
        if on { UserDefaults.standard.set(true, forKey: key) } else { UserDefaults.standard.removeObject(forKey: key) }
    }
}

/// A recording stops by itself, its audio saved, before the disk is full.
enum DiskGuard {
    static let floor: Int64 = 80_000_000
    /// nil or 0: the system could not tell; keep recording.
    static func mustStop(free: Int64?) -> Bool { guard let free, free > 0 else { return false }; return free < floor }
    static func free() -> Int64? {
        try? URL(fileURLWithPath: NSHomeDirectory()).resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]).volumeAvailableCapacityForImportantUsage
    }
}

/// installTap raises an Objective-C exception (uncatchable from Swift) on a 0 Hz format: a call holds the input.
enum MicTap {
    static func usable(sampleRate: Double, channels: UInt32) -> Bool { sampleRate > 0 && channels > 0 }
    /// A route change re-taps a live mic only; an interrupted one is re-tapped when the mic is taken back.
    static func retapsOnRouteChange(interrupted: Bool) -> Bool { !interrupted }
    /// After a failed re-tap: a few tries while the route settles, until the mic is back or the recording over.
    @MainActor static func retry(attempts: Int = 5, delay: UInt64 = 2_000_000_000, stillLost: () -> Bool, resume: () -> Void) async {
        for _ in 0..<attempts {
            try? await Task.sleep(nanoseconds: delay)
            guard stillLost() else { return }
            resume()
        }
    }
}
