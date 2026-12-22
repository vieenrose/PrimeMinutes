import Foundation

/// One drain loop at a time, and a start asked for while it runs or unwinds is not lost: a foreground `drain()`
/// arriving before an expired job has returned used to be dropped, leaving the queue idle (PR #70 review).
@MainActor final class DrainGate {
    private(set) var running = false
    private var again = false
    private(set) var task: Task<Void, Never>?
    private let appIsActive: @MainActor () -> Bool
    init(appIsActive: @escaping @MainActor () -> Bool) { self.appIsActive = appIsActive }

    /// `pass` runs the queue once and returns true when it stopped because it yielded to the system. After a yield the
    /// queue restarts only if a start was asked for meanwhile AND the app is in front (never a spin in the background).
    func start(pass: @escaping @MainActor () async -> Bool, finished: @escaping @MainActor () -> Void) {
        if running { again = true; return }
        running = true
        task = Task {
            var yielded = false
            repeat { again = false; yielded = await pass() } while again && (!yielded || appIsActive())
            running = false; again = false
            finished()
        }
    }
}

/// A start the user asked for, and what the size prompt's answer runs.
enum QueueStart {
    /// Models missing: the prompt first, with the drain as what agreeing runs.
    @MainActor static func start(blocked: Bool, ask: (@escaping () -> Void) -> Void, drain: @escaping () -> Void) {
        if blocked { ask(drain) } else { drain() }
    }
    /// After "Download now" / "Wi-Fi only": the download starts, then the waiting run or else the queue. Waiting for
    /// Wi-Fi runs nothing: the network watch starts the queue once it is there.
    @MainActor static func answered(waitsForWifi: Bool, prefetch: () -> Void, action: (() -> Void)?, ready: () -> Void) {
        guard !waitsForWifi else { return }
        prefetch()
        if let action { action() } else { ready() }
    }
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
