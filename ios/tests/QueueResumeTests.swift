import Foundation

// "Process all" on the queue bar resumes a job the user stopped (it used to stay parked until a relaunch).
@main struct QueueResumeTests {
    static func check(_ c: Bool, _ m: String) { if !c { print("FAIL: \(m)"); exit(1) } }
    /// Models landed while the app is in the background: attempt once, then one notification, withdrawn when it is moot.
    static func modelsReady() {
        typealias S = ModelsReadyPlan.State
        func step(_ change: (inout S) -> Void) -> ModelsReadyPlan.Step { var s = S(); change(&s); return ModelsReadyPlan.step(s) }
        check(step { _ in } == .attempt, "a waiting meeting is tried as soon as its models are here")
        check(step { $0.mayNotify = false } == .attempt, "the attempt needs no notification permission")
        check(step { $0.tried = true } == .notify, "work left after the attempt: notify")
        check(step { $0.tried = true; $0.mayNotify = false } == .leave, "no permission: nothing more")
        for tried in [false, true] {
            check(step { $0.tried = tried; $0.modelsReady = false } == .leave, "a model is still missing")
            check(step { $0.tried = tried; $0.recording = true } == .leave, "never during a recording")
            check(step { $0.tried = tried; $0.batteryLow = true } == .leave, "never on a low battery")
            check(step { $0.tried = tried; $0.windowOpen = true } == .leave, "iOS's own window is processing it")
            check(step { $0.tried = tried; $0.work = false } == .withdraw, "processed meanwhile: withdrawn")
            check(step { $0.tried = tried; $0.inBackground = false } == .withdraw, "opened: withdrawn")
            check(step { $0.tried = tried; $0.inBackground = false; $0.recording = true } == .withdraw, "opened to record: withdrawn")
        }
        check(!ModelsReadyPlan.mustYield(secondsLeft: 20, cpuSeconds: 10), "time left: go on")
        check(ModelsReadyPlan.mustYield(secondsLeft: 6, cpuSeconds: 1), "yields before iOS takes the time back")
        check(ModelsReadyPlan.mustYield(secondsLeft: 20, cpuSeconds: 40), "yields before the CPU limit")
        check(ModelsReadyPlan.mayAttempt(expired: false, secondsLeft: 20), "time left: attempt")
        check(!ModelsReadyPlan.mayAttempt(expired: true, secondsLeft: 20), "time taken back during the checks: no attempt")
        check(!ModelsReadyPlan.mayAttempt(expired: false, secondsLeft: 6), "too little time left: no attempt")
        check(!ModelsReadyPlan.mayDrain(inBackground: true, windowOpen: false, recording: false), "a finished download starts no full run in the background")
        check(ModelsReadyPlan.mayDrain(inBackground: false, windowOpen: false, recording: false), "in front the queue runs")
        check(ModelsReadyPlan.mayDrain(inBackground: true, windowOpen: true, recording: false) && ModelsReadyPlan.mayDrain(inBackground: true, windowOpen: false, recording: true), "a window or a recording keeps the app running")
        // Time taken back while the job was being opened: it does not start, and the next one is not held back by it.
        var r = StopReason()
        check(!r.takeBeforeJob(inBackground: true), "no yield asked: the job runs")
        _ = r.system(alreadyStopping: false)
        check(r.takeBeforeJob(inBackground: true) && !r.takeBeforeJob(inBackground: true), "held back once")
        _ = r.system(alreadyStopping: false)
        check(!r.takeBeforeJob(inBackground: false) && !r.yielding, "back in front: the job runs, nothing is left over")
    }
    /// The attempt lasts until its drain has stopped, and lets go when the app is back in front.
    @MainActor static func attempt() async {
        var ticks = 0, yields = 0
        await ModelsReadyPlan.follow(draining: { ticks < 3 }, mine: { true }, over: { true }, yield: { yields += 1 }, tick: { ticks += 1 })
        check(ticks == 3 && yields > 0, "time over: stops the job and stays until it has stopped (\(ticks), \(yields))")
        ticks = 0; yields = 0
        await ModelsReadyPlan.follow(draining: { ticks < 50 }, mine: { ticks < 2 }, over: { false }, yield: { yields += 1 }, tick: { ticks += 1 })
        check(ticks == 2 && yields == 0, "back in front or a window opened: lets go of a queue that goes on")
    }
    /// A window that expired waits for the job's stop only: back in front, the queue restarts within the same task.
    @MainActor static func passEnd() async {
        var passes = 0, release: [CheckedContinuation<Void, Never>] = [], ended = false
        let gate = DrainGate { true }
        func start() { gate.start(pass: { passes += 1; await withCheckedContinuation { release.append($0) }; return passes == 1 }, finished: {}) }
        func settle() async { for _ in 0..<200 { await Task.yield() } }
        await gate.passEnd()   // nothing runs: returns at once
        start(); await settle()
        Task { await gate.passEnd(); ended = true }
        await settle(); check(!ended && passes == 1, "waits for the running job")
        start(); release[0].resume(); await settle()
        check(passes == 2 && gate.running, "the queue restarted")
        check(ended, "does not wait for the restarted queue")
        release[1].resume(); await gate.task?.value
    }
    /// A stop asked for while the speech model downloads: the model is not loaded.
    static func speechLoad() async {
        for ready in [true, false] {
            var stop = false, loads = 0
            let r = await SpeechLoad<Int>.run(download: { stop = true; return ready }, stopped: { stop }, load: { loads += 1; return 1 })
            guard case .stopped = r, loads == 0 else { check(false, "stopped during the download (ready: \(ready)): nothing is loaded, no error"); return }
        }
        var loads = 0
        if case .loaded(7) = await SpeechLoad<Int>.run(download: { true }, stopped: { false }, load: { 7 }) {} else { check(false, "no stop: the model is loaded") }
        if case .failed = await SpeechLoad<Int>.run(download: { false }, stopped: { false }, load: { loads += 1; return 7 }), loads == 0 {} else { check(false, "download failed") }
        if case .failed = await SpeechLoad<Int>.run(download: { true }, stopped: { false }, load: { nil }) {} else { check(false, "load failed") }
    }
    /// The notes model: a stop starts neither the wait nor the download, and wins over a failed download.
    static func notesDownload() async {
        struct Failed: Error {}
        /// Runs with a stop asked for at `stopAt` ("start", "wait", "fetch" or never); returns the steps taken and the outcome.
        func run(_ stopAt: String, missing: Bool = true, fails: Bool = false) async -> String {
            var stop = stopAt == "start", here = !missing, steps: [String] = []
            let r = await NotesDownload.run(missing: { !here }, stopped: { stop }, wait: { steps.append("wait"); if stopAt == "wait" { stop = true } },
                                            fetch: { steps.append("fetch"); if stopAt == "fetch" { stop = true }; if fails { throw Failed() }; here = true })
            switch r { case .ready: steps.append("ready"); case .stopped: steps.append("stopped"); case .failed: steps.append("failed") }
            return steps.joined(separator: " ")
        }
        for (got, want) in [(await run("start"), "stopped"), (await run("wait"), "wait stopped"), (await run("fetch"), "wait fetch stopped"),
                            (await run("fetch", fails: true), "wait fetch stopped"), (await run("never", fails: true), "wait fetch failed"),
                            (await run("never"), "wait fetch ready"), (await run("never", missing: false), "ready"), (await run("start", missing: false), "stopped")] {
            check(got == want, "notes model: \(got), expected \(want)")
        }
    }
    /// iOS may take a window back before its work begins: the work never starts. Later, the work is told.
    @MainActor static func windowExpiry() async {
        func settle() async { for _ in 0..<200 { await Task.yield() } }
        var order: [String] = []
        // Off the main actor, as BGTaskScheduler calls it.
        await Task.detached {
            WindowStart.run(setExpiration: { $0() }, work: { order.append("work") }, expired: { order.append("expired") }, missed: { order.append("missed") })
        }.value
        for _ in 0..<200 where order.isEmpty { try? await Task.sleep(nanoseconds: 5_000_000) }
        await settle(); check(order == ["missed"], "expired before it began: only `missed` runs: \(order)")
        order = []; var expire: (@Sendable () -> Void)?
        WindowStart.run(setExpiration: { expire = $0 }, work: { order.append("work") }, expired: { order.append("expired") }, missed: { order.append("missed") })
        await settle(); expire?(); await settle()
        check(order == ["work", "expired"], "expired while it works: \(order)")
    }
    /// Which continued task is in charge, through the three cases of the PR #88 review.
    static func continuedWindows() {
        // A later pass begins in the background, or within the second the old task sleeps, or its own task is refused or
        // never starts: nothing new has started, so the old task goes on, and its expiry stops the run.
        var w = ContinuedWindows(); w.started("a")
        check(w.covers("a", draining: true), "a later pass without a task of its own is covered by the open one")
        check(w.ended("a"), "and stops when that one expires")
        // The later pass has its own task: the old one ends, and its expiry stops nothing.
        w = ContinuedWindows(); w.started("a"); w.started("b")
        check(!w.covers("a", draining: true) && w.covers("b", draining: true), "a started task takes over")
        check(!w.ended("a"), "the old one's expiry does not stop a run that has its own task")
        check(w.covers("b", draining: true) && w.ended("b"), "the new one's does")
        // The new one ends first: the old one, not closed yet, is in charge again.
        w = ContinuedWindows(); w.started("a"); w.started("b")
        check(!w.ended("b") && w.covers("a", draining: true) && w.ended("a"), "back to the one still open")
        w.started("c"); check(!w.covers("c", draining: false), "ends with the queue")
    }
    /// Back in front before the job began, the yield is dropped: an expired window is let go while the pass goes on.
    @MainActor static func releasedInFront() async {
        var release: CheckedContinuation<Void, Never>?, ended = false
        let gate = DrainGate { true }
        func settle() async { for _ in 0..<200 { await Task.yield() } }
        gate.start(pass: { await withCheckedContinuation { release = $0 }; return false }, finished: {})
        await settle(); Task { await gate.passEnd(); ended = true }
        await settle(); check(!ended, "waits for the pass")
        gate.releaseWaiters(); await settle()
        check(ended && gate.running, "let go while the queue goes on")
        release?.resume(); await gate.task?.value
    }
    static func main() async {
        let a = UUID(), b = UUID(), c = UUID(), d = UUID()
        let w = [(id: a, downloading: false), (id: b, downloading: false), (id: c, downloading: true), (id: d, downloading: false)]
        // a stopped (parked), b failed (parked with its error), c downloading, d plain queued
        let p = QueueResume.plan(waiting: w, parked: [a, b], failed: [b])
        check(p.run == [a, d], "runs the stopped and the queued job, in order: \(p.run)")
        check(p.unpark == [a], "unparks the stopped job only")
        let only = QueueResume.plan(waiting: [(id: a, downloading: false)], parked: [a], failed: [])
        check(only.run.count == 1 && only.unpark == [a], "a lone paused job: count 1 and it gets unparked (the reported bug)")
        check(QueueResume.plan(waiting: [], parked: [a], failed: []).unpark.isEmpty, "nothing waiting, nothing unparked")
        modelsReady()
        await attempt()
        await passEnd()
        await speechLoad()
        await notesDownload()
        await windowExpiry()
        continuedWindows()
        await releasedInFront()
        print("QueueResumeTests PASS")
    }
}
