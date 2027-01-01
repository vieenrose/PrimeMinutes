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

/// UIApplication.State, same raw values (this file builds without UIKit). Inactive is not the front: the app may be on
/// its way out, or under the system's own panels.
enum AppState: Int { case active, inactive, background; var front: Bool { self == .active } }

/// How a job left the queue's hands. `stopped`: by the user, parked until resumed. `kept`: by the system or the battery,
/// it stays queued. `ended`: by itself, saved or failed.
enum JobEnd { case stopped, kept, ended }

/// What a pass through the queue does with each job; JobRunner is the real one.
@MainActor protocol QueueSteps: AnyObject {
    associatedtype QueuedJob
    associatedtype Opened
    var appState: AppState { get }
    var batteryLow: Bool { get }
    /// A recording is running and the app is in the background (`RecordingFirst`).
    var recordingAway: Bool { get }
    func nextJob() async -> QueuedJob?
    /// Work is about to be done: the moment to ask for the "meeting ready" notification.
    func askToNotify()
    /// Calls `QueueStops.jobOpened` in the same step as it shows the job as the active one.
    func openJob(_ job: QueuedJob) async -> QueueOpening<Opened>
    func runJob(_ job: QueuedJob, _ opened: Opened) async
    func isQueued(_ job: QueuedJob) async -> Bool
    /// The job is no longer the active one before the first suspension.
    func endJob(_ job: QueuedJob, _ end: JobEnd, queued: Bool) async
    func batteryPause()
    func recordingPause()
    /// The queue goes on in front: the windows that expired are not to wait for it.
    func letWindowsGo()
}
/// `skip`: this one cannot be processed, on to the next. `wait`: none can now.
enum QueueOpening<Opened> { case opened(Opened), skip, wait }

/// The reasons to stop, each kept until it is dealt with (one used to erase the other), and the pass that reads them.
/// - The user's Stop is about the active job: it is parked, and the queue goes on.
/// - The end of the window is about the pass: no job starts after it, unless the app is in front.
/// - The end of a continued task may be the user's Cancel: the same, in front too.
/// - The battery, and a recording in the background, are read before each job; here only that one of them stopped the
///   active one, which must not count as failed.
@MainActor final class QueueStops {
    private var user = false, paused = false
    /// Lasts until the queue goes on in front, or the pass ends.
    private(set) var windowOver = false
    private(set) var cancelled = false
    func userStop() { user = true }
    func pauseStop() { paused = true }
    /// True when a pass (`draining`) has to stop for it. A Cancel holds the queue in any case: it may come just after the pass
    /// has ended with meetings still waiting (a low battery), and the charger must not start them again.
    func windowEnded(cancel: Bool, draining: Bool, hold: inout QueueHold) -> Bool {
        if cancel { hold.cancel() }
        guard draining else { return false }
        windowOver = true; if cancel { cancelled = true }
        return true
    }
    /// A stop left over from another job (a live recording) is not for this one.
    func jobOpened() { user = false; paused = false }
    func reset() { user = false; paused = false; windowOver = false; cancelled = false }

    /// One run through the queue; true when the window ended (`DrainGate`: it then restarts in front only).
    func pass<S: QueueSteps>(_ s: S) async -> Bool {
        defer { reset() }   // at the end, not at the start: a stop asked for before the first job is for this pass
        while let job = await s.nextJob() {
            guard goesOn(s) else { break }
            s.askToNotify()   // from the queue itself: the published list may not be synced yet (a first file import)
            let opened: S.Opened
            switch await s.openJob(job) {
            case .skip: continue
            case .wait: return windowOver
            case .opened(let o): opened = o
            }
            // Asked for while it was being opened: running it would clear the stop.
            if user { await s.endJob(job, .stopped, queued: true); continue }
            guard goesOn(s) else { await s.endJob(job, .kept, queued: true); break }
            await s.runJob(job, opened)
            let queued = await s.isQueued(job)   // before the reasons are read: one may come in meanwhile
            await s.endJob(job, user ? .stopped : windowOver || paused ? .kept : .ended, queued: queued)
        }
        return windowOver
    }
    /// Asked before each job, and once it is open: whatever stopped the one before it is dealt with here.
    private func goesOn<S: QueueSteps>(_ s: S) -> Bool {
        if windowOver, cancelled || !s.appState.front { return false }
        if s.batteryLow { s.batteryPause(); return false }
        if s.recordingAway { s.recordingPause(); return false }
        paused = false   // charging again, or the recording is over or in front
        if windowOver { windowOver = false; s.letWindowsGo() }
        return true
    }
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
    /// The queue may start because a download or a recording ended, or the network changed. In the background it waits for
    /// the attempt, a processing window or the app itself: a full run would load the summary model with no time left. A
    /// recording keeps the app running there, but must run alone (`RecordingFirst`).
    static func mayDrain(inBackground: Bool, windowOpen: Bool, recording: Bool) -> Bool { !inBackground || (windowOpen && !recording) }
    /// The step, asked once no pass is stopping for a window that has expired (a start would be lost). In that order: the
    /// wait lasts, and a recording may begin or the last meeting be saved during it. An expiry while `step` asks is waited for too.
    @MainActor static func settled<Q: WindowedQueue>(_ q: Q, _ step: () async -> Step) async -> Step {
        while true {
            if q.yielding { await q.passEnd() }
            let now = await step()
            if !q.yielding { return now }
        }
    }
    /// Follows an attempt until its drain has really stopped, however long after `over`; or until it is no longer an
    /// attempt (`mine`: the app is back in front, or a processing window opened), when the queue goes on without it.
    @MainActor static func follow(draining: () -> Bool, mine: () -> Bool, over: () -> Bool, yield: () -> Void, tick: () async -> Void) async {
        while draining(), mine() {
            if over() { yield() }
            await tick()
        }
    }
}

/// A recording in the background runs alone. iOS kills an app that uses more than 80 % of one core over a minute there
/// (48 s; seen twice on an iPhone 17e, 49 and 51 s after leaving the app), and the recording ends with it: the transcription
/// of a queued meeting next to the recording's own is enough. The other work stops at its checkpoint, stays queued, and
/// goes on in front, or once the recording is over if a window is open. The recording's own transcription goes on; the
/// reader of its notes, which loads several cores at a time, waits for the same.
enum RecordingFirst {
    /// `queued`: the queue's job stops. `live`: the talk recorded before this one, still being finished (Next talk), does.
    /// `notes`: the recording's own run goes on, only its reader waits (`ReaderAside`).
    enum Stop { case none, queued, live, notes }
    /// `active`: a job is being processed. `live`: it is a recording's own run; `own`: of the recording under way.
    static func stop(recordingAway: Bool, active: Bool, live: Bool, own: Bool) -> Stop {
        guard recordingAway, active else { return .none }
        return own ? .notes : live ? .live : .queued
    }
    /// How a recording's own run ended. `saved`: its meeting has left the queue; a stop that came while it was being saved
    /// changes nothing. `kept`: stopped for the next recording, it goes on by itself. `parked`: the user's Stop.
    enum LiveEnd { case saved, kept, parked, failed }
    static func ended(queued: Bool, paused: Bool, stopped: Bool) -> LiveEnd {
        !queued ? .saved : paused ? .kept : stopped ? .parked : .failed
    }
}

/// What starts the queue. `begin` does nothing during a recording's own run, which starts the queue when it ends.
@MainActor protocol QueueStarts: AnyObject {
    var hold: QueueHold { get set }
    func begin()
}
extension QueueStarts {
    /// Asked for by the user, or a processing window: nothing holds the queue any more, even if it can only start later.
    func drain() { hold.started(); begin() }
    /// A start nobody asked for (the app in front, a download that ended, the charger): not after a Cancel (`QueueHold`).
    func startByItself() { if !hold.holdsAll { begin() } }
}

/// What keeps the queue from starting by itself between two passes, and what is said meanwhile.
/// - A low battery, until the charger is back.
/// - A Cancel (the end of a continued task): until the user starts the queue or a processing window opens, or until the
///   app comes back from the background. Closing Notification Center (inactive, then active) is not coming back.
///   iOS does not say whether its Stop button was tapped or it ended the task by itself: both hold.
/// - A recording that ends after a Cancel is processed all the same (it was not on the activity that was stopped), and it
///   alone: the meetings the Cancel was about still wait.
struct QueueHold {
    private(set) var battery = false, cancelled = false
    /// The queue stopped for a recording in the background; until a job opens.
    private(set) var recording = false
    /// The recordings that ended since the Cancel.
    private var recorded: Set<AnyHashable> = []
    /// The app has been in the background and is not in front again.
    private(set) var away = false
    mutating func batteryLow() { battery = true }
    mutating func recordingPause() { recording = true }
    /// True when the low battery had paused the queue.
    mutating func charged() -> Bool { defer { battery = false }; return battery }
    /// The status line once charged: the battery's text goes, even when nothing starts to write another (a Cancel holds the
    /// queue, or its last meeting was removed).
    static func charged(status: String, battery: String) -> String { status == battery ? "" : status }
    /// A job opens: whatever the battery or a recording had paused is over, even if no charger was reported.
    mutating func opened() { battery = false; recording = false }
    mutating func cancel() { cancelled = true; recorded = [] }
    mutating func recordingEnded(_ job: AnyHashable) { if cancelled { recorded.insert(job) } }
    /// Whether this queued job may run now.
    func lets(_ job: AnyHashable) -> Bool { !cancelled || recorded.contains(job) }
    /// Nothing may start by itself.
    var holdsAll: Bool { cancelled && recorded.isEmpty }
    /// The queue is started, whoever asked: nothing holds it any more.
    mutating func started() { cancelled = false }
    mutating func wentAway() { away = true }
    mutating func cameToFront() { if away { cancelled = false }; away = false }
    /// The status of a job that was stopped and stays queued.
    var keptStatus: String { battery ? "queue_paused_battery" : "status_stopped" }
    /// Whether a continued task that ends shows its bar full: not when the queue is only paused.
    func showsDone(expired: Bool) -> Bool { !expired && !battery && !recording }
}

/// What a queued meeting waits for, as its row says it. Its models first: charging would not start it.
enum WaitingFor: Equatable {
    case models, battery, turn
    /// `paused`: a low battery holds the queue (`QueueHold.battery`). `recording`: this one is still being recorded.
    static func of(models: Bool, paused: Bool, recording: Bool) -> WaitingFor { models ? .models : paused && !recording ? .battery : .turn }
    /// The row's text and its pill (shorter).
    var status: String { switch self { case .models: "waiting_models"; case .battery: "waiting_battery"; case .turn: "cd_status_queued" } }
    var pill: String { self == .models ? "pill_waiting_models" : status }
    /// The queue strip's text, for the meetings it would process: paused only when the charger would start one of them.
    static func strip(_ rows: [WaitingFor]) -> String { rows.contains(.battery) ? "queue_paused_battery" : "cd_status_queued" }
}

/// Waits for `work`, but not after a stop: nil then, and the task `work` runs in is cancelled. What must go on without the
/// waiter (a download) runs in a task of its own.
enum StopWait {
    private final class Once: @unchecked Sendable {
        private let lock = NSLock()
        private var used = false
        var taken: Bool { lock.lock(); defer { lock.unlock() }; return used }
        func take() -> Bool { lock.lock(); defer { lock.unlock() }; defer { used = true }; return !used }
    }
    static func value<T>(stopped: @escaping () -> Bool, _ work: @escaping () async -> T) async -> T? {
        await withCheckedContinuation { (c: CheckedContinuation<T?, Never>) in
            let once = Once()
            let task = Task { let v = await work(); if once.take() { c.resume(returning: v) } }
            Task {
                while !once.taken {
                    if stopped() { if once.take() { task.cancel(); c.resume(returning: nil) }; return }
                    try? await Task.sleep(nanoseconds: 200_000_000)
                }
            }
        }
    }
}

/// How far a run is, in the status line. Once a stop is asked for, the line says so until the run has ended: a transfer or
/// a reading takes a moment to hear of it, and its reports used to put the progress back.
enum RunProgress {
    static func tell(_ text: String, stopping: Bool, show: (String) -> Void) { if !stopping { show(text) } }
}

/// Who hears of a run's progress. A queued job shares the screen with a recording started over it: the recording owns the
/// text, but the job's progress is counted all the same (the queue strip, and iOS, which ends a continued task without any).
@MainActor enum JobReport {
    static func paints(live: Bool, recording: Bool) -> Bool { live || !recording }
    /// `count`: the job's progress; a live run has none. `paint`: the shared screen.
    static func transcribed(live: Bool, recording: Bool, count: () -> Void, paint: () -> Void) {
        if !live { count() }
        if paints(live: live, recording: recording) { paint() }
    }
}

/// The reports of one run. Each is a task of its own: one that comes after the run has ended says nothing, or it would put
/// the progress of a finished meeting back, or give the next one a progress it has not made.
@MainActor final class RunReports {
    var finished = false
    func tell(_ report: () -> Void) { if !finished { report() } }
}

/// The subtitle of the iOS 26 progress display: the queued job's own, never the screen's status line, which may be about a
/// recording. A key, and the percent it takes.
enum ContinuedText: Equatable {
    case starting, step(Int, percent: Int), paused
    /// No percent before there is progress (the models load first).
    static func running(step: Int, progress: Double) -> Self {
        let p = Int((min(max(progress, 0), 1) * 100).rounded(.down))
        return p == 0 ? .starting : .step(min(max(step, 1), 4), percent: p)
    }
    /// After an expiry or a pause for a recording, once the job is at its checkpoint. iOS uses the same handler for its
    /// Stop button and for its own decision, so the text is true of all three. nil: nothing waits, nothing to say.
    static func ended(stopped: Bool, waiting: Bool) -> Self? { stopped && waiting ? .paused : nil }
    var key: String {
        switch self { case .starting: "status_starting"; case .step(let n, _): "queue_stage_\(n)"; case .paused: "bg_task_paused" }
    }
    var percent: Int? { if case .step(_, let p) = self { p } else { nil } }
}

/// One transfer per model, whoever asks for it: a second caller joins the one under way, since two would write the same
/// partial file. Each caller waits for itself: cancelled, it returns at once and hears no more of the transfer.
@MainActor final class SharedDownloads {
    struct Report: Sendable {
        let progress: @MainActor @Sendable (Int64, Int64) -> Void, paused: @MainActor @Sendable (Bool) -> Void
    }
    @MainActor private final class Transfer {
        var waiters: [UUID: (report: Report, end: CheckedContinuation<Void, Error>)] = [:], task: Task<Void, Never>?, dropped = false
        /// How far it is and whether it is paused, told to whoever joins it: the next report may be a minute away.
        var last: (done: Int64, total: Int64)?, paused = false
    }
    private var running: [String: Transfer] = [:]
    /// `keep`: the transfer goes on without this caller (a run that stops: cancelled, it loses what it has not handed over
    /// yet). Otherwise it is cancelled with its last caller. `work` tells the callers through the report it is given.
    func join(_ key: String, keep: Bool, _ report: Report, _ work: @escaping @Sendable (Report) async throws -> Void) async throws {
        while let old = running[key], old.dropped { await old.task?.value }   // being cancelled: it leaves the file first
        try Task.checkCancellation()
        let t = running[key] ?? start(key, work), me = UUID()
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation {
                t.waiters[me] = (report, $0)
                if let p = t.last { report.progress(p.done, p.total) }
                if t.paused { report.paused(true) }   // last: a status line must end on it
            }
        } onCancel: { Task { @MainActor in self.leave(t, me, keep) } }
    }
    private func start(_ key: String, _ work: @escaping @Sendable (Report) async throws -> Void) -> Transfer {
        let t = Transfer()
        running[key] = t
        let all = Report(progress: { d, n in
            t.last = (d, n)
            if t.paused { t.paused = false; t.waiters.values.forEach { $0.report.paused(false) } }   // bytes come: it goes on
            t.waiters.values.forEach { $0.report.progress(d, n) }
        },
                         paused: { p in t.paused = p; t.waiters.values.forEach { $0.report.paused(p) } })
        t.task = Task {
            let end: Result<Void, Error>
            do { try await work(all); end = .success(()) } catch { end = .failure(error) }
            running[key] = nil
            let w = t.waiters; t.waiters = [:]
            w.values.forEach { $0.end.resume(with: end) }
        }
        return t
    }
    private func leave(_ t: Transfer, _ who: UUID, _ keep: Bool) {
        guard let w = t.waiters.removeValue(forKey: who) else { return }   // it ended first
        if !keep, t.waiters.isEmpty { t.dropped = true; t.task?.cancel() }
        w.end.resume(throwing: CancellationError())
    }
}

/// One attempt at a transfer (`DownloadResumer` makes several). Its progress comes from another thread, each report in a task
/// of its own: one that lands once the attempt has failed is dropped, as it would hide the pause told meanwhile.
enum TransferAttempt {
    @MainActor private final class Life { var over = false; nonisolated init() {} }
    static func run(_ told: @escaping @MainActor @Sendable (Int64, Int64) -> Void,
                    _ work: (@escaping @Sendable (Int64, Int64) -> Void) async throws -> Void) async throws {
        let life = Life()
        do { try await work { d, n in Task { @MainActor in if !life.over { told(d, n) } } } }
        catch { await MainActor.run { life.over = true }; throw error }
    }
}

/// The speech model, once its files are here. A stop asked for during the download wins, without waiting for its end:
/// nothing is loaded for a run that ends at its first chunk.
enum SpeechLoad<Engine> {
    case loaded(Engine), failed, stopped
    static func run(download: @escaping () async -> Bool, stopped: @escaping () -> Bool, load: () -> Engine?) async -> Self {
        let ready = await StopWait.value(stopped: stopped, download) ?? false
        if stopped() { return .stopped }
        guard ready, let engine = load() else { return .failed }
        return .loaded(engine)
    }
}

/// The notes model's files, downloaded when missing (`fetch` joins a transfer under way: `SharedDownloads`). A stop does
/// not start it nor wait for its end, and wins over a failed download.
enum NotesDownload {
    case ready, stopped, failed(Error)
    static func run(missing: () async -> Bool, stopped: @escaping () -> Bool, fetch: @escaping () async throws -> Void) async -> Self {
        if await missing(), !stopped() {
            let failure = await StopWait.value(stopped: stopped) { () -> Error? in do { try await fetch(); return nil } catch { return error } }
            if let error = failure ?? nil { return stopped() ? .stopped : .failed(error) }
        }
        return stopped() ? .stopped : .ready
    }
}

/// A processing window's work, and its expiration. iOS may take the window back before the work begins: the work is then
/// skipped for good and `missed` runs at once, where the handler was called (the main actor may be busy launching).
/// `expired` always comes after the work's first steps.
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
                    expired: @escaping @MainActor @Sendable () -> Void, missed: @escaping @Sendable () -> Void) {
        let gate = Gate()
        // First: the work may complete the task, and nothing must be set on it by then.
        setExpiration { if gate.expire() { Task { @MainActor in expired() } } else { missed() } }
        Task { @MainActor in if gate.begin() { await work() } }
    }
}

/// Cancels a task that is made after the handler which cancels it is set.
final class ExpirySignal: @unchecked Sendable {
    private let lock = NSLock()
    private var over = false, cancel: (() -> Void)?
    func expire() { lock.lock(); over = true; let c = cancel; lock.unlock(); c?() }
    func onExpiry(_ c: @escaping () -> Void) { lock.lock(); cancel = c; let o = over; lock.unlock(); if o { c() } }
}

/// What the windows need of the queue; JobRunner is the real one.
@MainActor protocol WindowedQueue: AnyObject {
    var appState: AppState { get }
    var isDraining: Bool { get }
    /// Stopping because a window ended; `cancelled`: a continued task, perhaps by the user.
    var yielding: Bool { get }
    var cancelled: Bool { get }
    func drain()
    /// A start nobody asked for: a Cancel still holds (`QueueHold`).
    func startByItself()
    func passEnd() async
    func letWindowsGo()
    func yieldToSystem()
    /// Stops the queue in front too, and asks for the next processing window.
    func continuedEnded()
}

/// The windows iOS has open for the queue: the processing one, and the iOS 26 continued tasks that have started and not
/// ended, oldest first. The newest continued task is in charge, whichever pass it was asked for: one that was refused,
/// failed or never started is not here, so the one before it stays in charge (a later pass, begun in the background,
/// has no task of its own).
@MainActor final class OpenWindows {
    private var processing: Set<String> = [], continued: [String] = []
    var isEmpty: Bool { processing.isEmpty && continued.isEmpty }

    /// A processing window's work: the queue. Returns, closed, when the queue is done or this window expired (true).
    func process<Q: WindowedQueue>(_ id: String, _ q: Q, attempting: Bool) async -> Bool {
        processing.insert(id)
        // An attempt under way (ModelsReadyRun) only transcribes, and a queue stopping for an earlier window does not start
        // again in the background: it ends first, then the queue runs in full.
        if attempting || q.yielding { await q.passEnd() }
        if processing.contains(id) { q.drain() }
        // Expired: only the running job's stop is waited for, not a queue that goes on because the app is back in front.
        while processing.contains(id), q.isDraining { await q.passEnd() }
        return processing.remove(id) == nil
    }
    /// Its expiry stops the queue, unless a continued task covers it or the app is in front: this window then goes alone.
    /// With the queue already stopping it goes when that is done, like the others waiting for it: let go now, they would
    /// ask for a start too early to be heard.
    func processingExpired<Q: WindowedQueue>(_ id: String, _ q: Q) {
        processing.remove(id)
        if continued.isEmpty, !q.appState.front { q.yieldToSystem() } else if !q.yielding { q.letWindowsGo() }
    }
    /// A continued task's: follows the queue until it is done, a newer task has started, or this one expired (true), which
    /// cancels the Swift task this runs in. `tick` shows the progress and waits.
    func follow<Q: WindowedQueue>(_ id: String, _ q: Q, tick: () async -> Void) async -> Bool {
        continued.append(id)
        // It opened while the queue was stopping for a window before it: the queue goes on in this one. Not after a Cancel.
        if q.yielding, !q.cancelled { await q.passEnd(); if !Task.isCancelled { q.startByItself() } }
        while !Task.isCancelled, q.isDraining, continued.last == id { await tick() }
        // Closed in the same step as the check above: a run cannot start in between and count on this window.
        let expired = Task.isCancelled
        continued.removeAll { $0 == id }
        // Another continued task covers the queue; the processing window does not make up for this one, which the user may
        // have cancelled. Waiting begins in the same step as the stop: a pass that ends or goes on lets this one go.
        if expired, continued.isEmpty { q.continuedEnded(); await q.passEnd() }
        return expired
    }
}

/// One continued task per pass, asked for by the first job that opens while iOS takes the request (not in the background).
struct ContinuedAsk {
    private var asked = false
    mutating func take(_ s: AppState) -> Bool { guard !asked, s != .background else { return false }; asked = true; return true }
    mutating func reset() { asked = false }
}

/// A start the user asked for, and what the size prompt's answer runs.
enum QueueStart {
    /// Models missing: the prompt first, with the drain as what agreeing runs. "Wi-Fi only" runs it too (`keepsAction`):
    /// the jobs only wait for their models, but the start asked for ends the hold a Cancel had left (`QueueHold`).
    @MainActor static func start(blocked: Bool, ask: (_ action: @escaping () -> Void, _ keepsAction: Bool) -> Void, drain: @escaping () -> Void) {
        if blocked { ask(drain, true) } else { drain() }
    }
    /// After "Download now" / "Wi-Fi only": the download starts, then the waiting run or else the queue. Waiting for
    /// Wi-Fi runs nothing: the network watch starts the queue once it is there. `keepsAction` (a file import, a start of
    /// the queue): the action downloads nothing by itself, so it runs even while waiting.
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

/// "Remove from queue": the meeting stays in the library with the transcript the run had done (#143).
enum QueueRemoval {
    /// `existing`: the saved meeting's lines (nil: none saved yet); `full`, `partial`: the job's checkpoint. False: the
    /// save failed, the checkpoint stays.
    @MainActor static func keep<Line>(existing: [Line]?, full: [Line]?, partial: [Line]?, save: ([Line]) async throws -> Void, drop: () -> Void) async -> Bool {
        let done = full ?? partial ?? []
        if existing.map({ $0.isEmpty && !done.isEmpty }) ?? true {
            do { try await save(done) } catch { return false }
        }
        drop(); return true
    }
}
