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
    /// iOS may take a window back before its work begins: the work never starts, and the task is completed at once, without
    /// the main actor. Later, the work is told. The handler is set before the work can complete the task.
    @MainActor static func windowExpiry() async {
        func settle() async { for _ in 0..<200 { await Task.yield() } }
        final class Log: @unchecked Sendable { let lock = NSLock(); var all: [String] = []; func add(_ s: String) { lock.lock(); all.append(s); lock.unlock() } }
        let early = Log(); var seen: [String] = []
        // Called without leaving the main actor, which is therefore busy: whatever `missed` needs, it is not that.
        WindowStart.run(setExpiration: { $0(); seen = early.all }, work: { early.add("work") }, expired: { early.add("expired") }, missed: { early.add("missed") })
        check(seen == ["missed"], "expired before it began: told within the handler: \(seen)")
        await settle(); check(early.all == ["missed"], "and nothing else runs: \(early.all)")
        let late = Log(); var expire: (@Sendable () -> Void)?
        // As BGTaskScheduler does it, off the main actor, which is idle: the work must not get ahead of the handler.
        await Task.detached {
            WindowStart.run(setExpiration: { e in Thread.sleep(forTimeInterval: 0.05); late.add("set"); Task { @MainActor in expire = e } },
                            work: { late.add("work") }, expired: { late.add("expired") }, missed: { late.add("missed") })
        }.value
        for _ in 0..<200 where late.all.count < 2 || expire == nil { try? await Task.sleep(nanoseconds: 5_000_000) }
        expire?(); await settle()
        check(late.all == ["set", "work", "expired"], "expired while it works: \(late.all)")
        // The continued task's: the handler first, what it cancels after.
        var cancelled = 0
        let a = ExpirySignal(); a.expire(); a.onExpiry { cancelled += 1 }
        check(cancelled == 1, "an expiry before the follower exists is not lost")
        let b = ExpirySignal(); b.onExpiry { cancelled += 1 }; check(cancelled == 1, "nothing expired"); b.expire()
        check(cancelled == 2, "a later one cancels it")
    }
    /// Which continued task is in charge, through the three cases of the PR #88 review.
    static func continuedWindows() {
        // A later pass begins in the background, or within the second the old task sleeps, or its own task is refused or
        // never starts: nothing new has started, so the old task goes on, and its expiry stops the run.
        var w = OpenWindows(); w.started("a")
        check(w.covers("a", draining: true), "a later pass without a task of its own is covered by the open one")
        check(w.closed("a"), "and stops when that one expires")
        // The later pass has its own task: the old one ends, and its expiry stops nothing.
        w = OpenWindows(); w.started("a"); w.started("b")
        check(!w.covers("a", draining: true) && w.covers("b", draining: true), "a started task takes over")
        check(!w.closed("a"), "the old one's expiry does not stop a run that has its own task")
        check(w.covers("b", draining: true) && w.closed("b"), "the new one's does")
        // The new one ends first: the old one, not closed yet, is in charge again.
        w = OpenWindows(); w.started("a"); w.started("b")
        check(!w.closed("b") && w.covers("a", draining: true) && w.closed("a"), "back to the one still open")
        w.started("c"); check(!w.covers("c", draining: false), "ends with the queue")
        // The processing window with a continued task: its expiry leaves the queue to that one, not the other way round.
        w = OpenWindows(); w.opened("p"); w.started("c")
        check(!w.closed("p") && !w.contains("p") && w.contains("c"), "the processing window's expiry does not stop a run a continued task covers")
        check(w.closed("c") && w.isEmpty, "that one's then does")
        w = OpenWindows(); w.opened("p"); w.started("c")
        check(w.closed("c") && w.contains("p"), "a continued task may have been cancelled by the user: it stops the run")
        w = OpenWindows(); w.opened("p"); check(w.closed("p"), "the processing window alone")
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
    /// The real pass and gate over two queued jobs, with stops asked for at a given moment of the first one.
    @MainActor final class Bench: QueueSteps {
        enum Moment: CaseIterable { case opening, running, ending, afterLast, leaving }
        enum Stop { case user, window, battery, charged }
        let at: Moment, stops: [Stop], startAsked: Bool
        var appState: AppState, batteryLow = false
        let reasons = QueueStops()
        lazy var gate = DrainGate { [unowned self] in self.appState.front }
        var queue: [Int], parked: Set<Int> = [], failed: Set<Int> = [], active: Int?, flag = false, log: [String] = [], fired = false, passes = 0
        init(_ at: Moment, _ stops: [Stop], _ app: AppState, startAsked: Bool) {
            self.at = at; self.stops = stops; appState = app; self.startAsked = startAsked; queue = at == .afterLast || at == .leaving ? [1] : [1, 2]
        }
        func settle() async { for _ in 0..<50 { await Task.yield() } }
        func drain() { gate.start(pass: { self.passes += 1; return await self.reasons.pass(self) }, finished: { self.reasons.reset() }) }
        /// As JobRunner's stopProcessing, yieldToSystem and powerChanged.
        func moment(_ m: Moment) async {
            guard m == at, !fired else { return }
            fired = true
            for s in stops {
                switch s {
                case .user: if active != nil { reasons.userStop(); gate.forgetRequest(); flag = true }
                case .window:
                    reasons.windowEnded(); if active != nil { flag = true }
                    Task { await self.gate.passEnd(); self.log.append("free") }   // the expired window waits for the stop
                case .battery: batteryLow = true; if active != nil { reasons.batteryStop(); flag = true }
                case .charged: batteryLow = false
                }
            }
            if startAsked { drain(); queue.append(3) }
            await settle()
        }
        func nextJob() async -> Int? {
            await Task.yield()
            let next = queue.first { !parked.contains($0) }
            if next == nil { await moment(.leaving) }   // the queue was found empty
            return next
        }
        func openJob(_ j: Int) async -> QueueOpening<Int> { active = j; reasons.jobOpened(); await moment(.opening); return .opened(j) }
        func runJob(_ j: Int, _ o: Int) async {
            flag = false; log.append("\(j)"); await moment(.running); await settle()
            if flag { log.append("cut") } else { queue.removeAll { $0 == j } }   // else saved
        }
        func isQueued(_ j: Int) async -> Bool { await moment(.ending); return queue.contains(j) }
        func endJob(_ j: Int, _ end: JobEnd, queued: Bool) async {
            flag = false
            if queued { if end == .stopped { parked.insert(j) } else if end == .ended { parked.insert(j); failed.insert(j) } }
            active = nil; await moment(.afterLast); await Task.yield()
        }
        func batteryPause() { log.append("paused") }
        func letWindowsGo() { log.append("go"); gate.releaseWaiters() }
        /// What ran and when the expired window was let go, then what is parked and what still waits.
        func result() async -> String {
            drain(); await gate.task?.value; await settle()
            check(failed.isEmpty, "a stop never counts as a failure: \(failed)")
            check(!reasons.windowOver && !gate.running, "nothing is left over")
            if stops.contains(.window), !appState.front { check(passes == 1, "\(at): no other pass after the window: \(passes)") }
            let waits = queue.filter { !parked.contains($0) }
            return (log + (parked.isEmpty ? [] : ["| parked"] + parked.sorted().map(String.init)) + (waits.isEmpty ? [] : ["| waits"] + waits.map(String.init))).joined(separator: " ")
        }
    }
    /// Every reason to stop, at every moment, in every state of the app. "1 cut free | waits 1 2": job 1 ran and was cut
    /// short, the expired window completed, both jobs are still queued. "go": the queue goes on without that window.
    @MainActor static func stopTable() async {
        typealias M = Bench.Moment; typealias S = Bench.Stop
        func row(_ m: M, _ s: [S], active: String, inactive: String, background: String, start: Bool = false) async {
            for (app, want) in [(AppState.active, active), (.inactive, inactive), (.background, background)] {
                let got = await Bench(m, s, app, startAsked: start).result()
                check(got == want, "\(s) \(m) \(app)\(start ? ", start asked" : ""): \(got), expected \(want)")
            }
        }
        func row(_ m: M, _ s: [S], _ all: String, start: Bool = false) async { await row(m, s, active: all, inactive: all, background: all, start: start) }
        // The user: the job is parked, the queue goes on. Nothing to park once it is saved.
        await row(.opening, [.user], "2 | parked 1")
        await row(.running, [.user], "1 cut 2 | parked 1")
        await row(.ending, [.user], "1 2")
        await row(.afterLast, [.user], "1")
        // The window: nothing starts after it, except in front when no job was running.
        await row(.opening, [.window], active: "go 1 free 2", inactive: "free | waits 1 2", background: "free | waits 1 2")
        await row(.running, [.window], "1 cut free | waits 1 2")
        await row(.ending, [.window], "1 free | waits 2")
        await row(.afterLast, [.window], "1 free")
        // The battery: the same everywhere.
        await row(.opening, [.battery], "paused | waits 1 2")
        await row(.running, [.battery], "1 cut paused | waits 1 2")
        await row(.ending, [.battery], "1 paused | waits 2")
        await row(.afterLast, [.battery], "1")
        // Two reasons: neither erases the other, whichever came first.
        for s in [[S.user, .window], [.window, .user]] {
            await row(.opening, s, active: "go 2 free | parked 1", inactive: "free | parked 1 | waits 2", background: "free | parked 1 | waits 2")
            await row(.running, s, active: "1 cut go 2 free | parked 1", inactive: "1 cut free | parked 1 | waits 2", background: "1 cut free | parked 1 | waits 2")
        }
        for s in [[S.user, .battery], [.battery, .user]] {
            await row(.opening, s, "paused | parked 1 | waits 2")
            await row(.running, s, "1 cut paused | parked 1 | waits 2")
        }
        for s in [[S.window, .battery], [.battery, .window]] {
            await row(.opening, s, active: "paused free | waits 1 2", inactive: "free | waits 1 2", background: "free | waits 1 2")
            await row(.running, s, "1 cut free | waits 1 2")
        }
        // Charging again before the job has stopped: it is not a failure, and the job goes on.
        await row(.running, [.battery, .charged], "1 cut 1 2")
        // A start asked for in the meantime (a download that lands, the app back in front) adds job 3.
        await row(.opening, [.window], active: "go 1 free 2 3", inactive: "free | waits 1 2 3", background: "free | waits 1 2 3", start: true)
        await row(.running, [.window], active: "1 cut free go 1 2 3", inactive: "1 cut free | waits 1 2 3", background: "1 cut free | waits 1 2 3", start: true)
        await row(.afterLast, [.window], active: "1 go 3 free", inactive: "1 free | waits 3", background: "1 free | waits 3", start: true)
        await row(.leaving, [.window], active: "1 free go 3", inactive: "1 free | waits 3", background: "1 free | waits 3", start: true)
        // The review's case: Stop, and the window ends while the job is still stopping.
        for app in [AppState.active, .inactive, .background] {
            let b = Bench(.running, [.user], app, startAsked: false)
            let late = Task { @MainActor in
                while !b.flag { await Task.yield() }
                b.reasons.windowEnded(); Task { await b.gate.passEnd(); b.log.append("free") }
            }
            let got = await b.result(); await late.value
            check(got == (app.front ? "1 cut go 2 free | parked 1" : "1 cut free | parked 1 | waits 2"), "Stop, then the window ends, \(app): \(got)")
        }
        // A stop left from a live recording is not for the next job; a job that fails by itself still does.
        let b = Bench(.afterLast, [], .active, startAsked: false); b.reasons.userStop(); let clean = await b.result()
        check(clean == "1", "a live recording's stop: \(clean)")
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
        await stopTable()
        print("QueueResumeTests PASS")
    }
}
