import Foundation

// "Process all" on the queue bar resumes a job the user stopped (it used to stay parked until a relaunch).
@main struct QueueResumeTests {
    /// #143: "Remove from queue" keeps the transcript already done.
    @MainActor static func removedFromQueue() async {
        struct DiskFull: Error {}
        func run(existing: [String]? = nil, full: [String]? = nil, partial: [String]? = nil, fails: Bool = false) async -> (log: [String], ok: Bool) {
            var log: [String] = []
            let ok = await QueueRemoval.keep(existing: existing, full: full, partial: partial,
                                             save: { if fails { throw DiskFull() }; log.append("save " + $0.joined(separator: "|")) }, drop: { log.append("drop") })
            return (log, ok)
        }
        var r = await run(full: ["a", "b"])
        check(r.log == ["save a|b", "drop"], "#143 paused after transcription: the transcript is saved, then the checkpoint goes (\(r.log))")
        r = await run(partial: ["a"])
        check(r.log == ["save a", "drop"], "paused during transcription: the transcribed part is saved (\(r.log))")
        r = await run()
        check(r.log == ["save ", "drop"], "removed before transcription: the recording is listed, with no lines (\(r.log))")
        r = await run(full: ["a", "b"], partial: ["a"])
        check(r.log == ["save a|b", "drop"], "the complete transcript wins over the partial one (\(r.log))")
        r = await run(existing: ["old"], full: ["new"])
        check(r.log == ["drop"], "a re-run taken off the queue leaves the saved meeting as it was (\(r.log))")
        r = await run(existing: [], partial: ["a"])
        check(r.log == ["save a", "drop"], "a saved meeting with no lines yet takes the transcript (\(r.log))")
        r = await run(existing: [])
        check(r.log == ["drop"], "nothing transcribed: the saved meeting is left alone (\(r.log))")
        r = await run(full: ["a"], fails: true)
        check(r.log.isEmpty && !r.ok, "a failed save keeps the checkpoint (\(r.log))")
    }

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
        check(ModelsReadyPlan.mayDrain(inBackground: true, windowOpen: true, recording: false) && !ModelsReadyPlan.mayDrain(inBackground: true, windowOpen: false, recording: true), "a window keeps the app running; a recording does too, but runs alone")
        check(!ModelsReadyPlan.mayDrain(inBackground: true, windowOpen: true, recording: true) && ModelsReadyPlan.mayDrain(inBackground: false, windowOpen: false, recording: true), "nothing starts next to a recording in the background, even in a window")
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
    /// Cancel on the system's bar in the second it stays after the queue has stopped by itself: the queue does not start again
    /// by itself (the charger is back), only when the user asks.
    @MainActor static func cancelledOnceStopped() async {
        for app in [AppState.active, .background] {
            let b = Bench(.running, app, pace: 1) { await $0.stop(.battery) }
            b.drain()
            let bar = Task { await b.windows.follow("c", b) { try? await Task.sleep(nanoseconds: 10_000_000_000) } }
            var got = await b.result0()
            check(got == "1 cut paused", "the battery stopped the queue: \(got)")
            bar.cancel()
            let expired = await bar.value
            check(expired && b.asked == 1, "cancelled")
            await b.stop(.charged); b.start(byItself: true); got = await b.result()
            check(got == "1 cut paused | waits 1 2 3 4", "the Cancel holds: \(got)")
            b.drain(); got = await b.result()
            check(got == "1 cut paused 1 2 3 4", "started by the user: \(got)")
        }
    }
    /// Models landed while the queue stops for an expired window: what to do is asked once it has stopped, not before.
    @MainActor static func askedOnceStopped() async {
        func state(_ b: Bench) -> ModelsReadyPlan.Step { ModelsReadyPlan.step(.init(inBackground: !b.appState.front, work: b.queue.contains { !b.parked.contains($0) }, recording: b.log.contains("recording"), windowOpen: !b.windows.isEmpty)) }
        for pace in paces {
            // The last meeting is saved while its window ends.
            var asked = 0
            let saved = Bench(.ending, .background, pace: pace) { await $0.expire("p") }
            saved.queue = [1]; saved.process("p")
            for _ in 0..<100_000 where !saved.yielding { await Task.yield() }
            var step = await ModelsReadyPlan.settled(saved) { asked += 1; return state(saved) }
            check(step == .withdraw && asked == 1 && !saved.gate.running, "saved meanwhile, nothing to attempt: \(step), pace \(pace)")
            // A recording begins meanwhile.
            let b = Bench(.running, .background, pace: pace) { b in await b.expire("p"); b.log.append("recording") }
            b.process("p")
            for _ in 0..<100_000 where !b.yielding { await Task.yield() }
            step = await ModelsReadyPlan.settled(b) { state(b) }
            check(step == .leave, "never during a recording: \(step), pace \(pace)")
            // The window expires while the question is being asked: asked again.
            let c = Bench(.running, .background, pace: pace) { b in for _ in 0..<100_000 where b.asked == 0 { await Task.yield() } }
            c.process("p")
            for _ in 0..<100_000 where c.active == nil { await Task.yield() }
            step = await ModelsReadyPlan.settled(c) { c.asked += 1; if c.asked == 1 { await c.expire("p") }; return state(c) }
            check(c.asked == 2 && !c.yielding && !c.gate.running, "expired meanwhile: asked again once the queue has stopped (\(c.asked)), pace \(pace)")
            check(step == .attempt, "the window that expired is no longer open: \(step), pace \(pace)")
            // The same with a continued task, and with a window still open.
            for (other, want) in [(false, ModelsReadyPlan.Step.attempt), (true, .leave)] {
                let e = Bench(.running, .background, pace: pace) { b in for _ in 0..<100_000 where !b.yielding { await Task.yield() } }
                e.drain(); e.follow("c")
                for _ in 0..<100_000 where e.active == nil || e.windows.isEmpty { await Task.yield() }
                e.followers["c"]?.cancel(); e.expiredAt["c"] = e.runs
                for _ in 0..<100_000 where !e.yielding { await Task.yield() }
                if other { e.process("q") }
                for _ in 0..<100_000 where other && e.windows.isEmpty { await Task.yield() }
                step = await ModelsReadyPlan.settled(e) { state(e) }
                check(step == want, "a continued task expired, another window open: \(other): \(step), pace \(pace)")
            }
            // Nothing is stopping: asked at once.
            let d = Bench(.running, .background, pace: pace) { _ in }
            step = await ModelsReadyPlan.settled(d) { state(d) }
            check(step == .attempt, "a meeting waits: \(step)")
        }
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
    /// The notes model: a stop does not start the download, and wins over a failed download.
    static func notesDownload() async {
        struct Failed: Error {}
        /// Runs with a stop asked for at `stopAt` ("start", "fetch" or never); returns the steps taken and the outcome.
        func run(_ stopAt: String, missing: Bool = true, fails: Bool = false) async -> String {
            var stop = stopAt == "start", here = !missing, steps: [String] = []
            let r = await NotesDownload.run(missing: { !here }, stopped: { stop },
                                            fetch: { steps.append("fetch"); if stopAt == "fetch" { stop = true }; if fails { throw Failed() }; here = true })
            switch r { case .ready: steps.append("ready"); case .stopped: steps.append("stopped"); case .failed: steps.append("failed") }
            return steps.joined(separator: " ")
        }
        for (got, want) in [(await run("start"), "stopped"), (await run("fetch"), "fetch stopped"),
                            (await run("fetch", fails: true), "fetch stopped"), (await run("never", fails: true), "fetch failed"),
                            (await run("never"), "fetch ready"), (await run("never", missing: false), "ready"), (await run("start", missing: false), "stopped")] {
            check(got == want, "notes model: \(got), expected \(want)")
        }
        // The error and the stop come together: whichever is seen first, it is a stop.
        for _ in 0..<200 { let got = await run("fetch", fails: true); check(got == "fetch stopped", "notes model, error with a stop: \(got)") }
    }
    /// A stop does not wait for the end of a download, which goes on: the next run joins it, and only a run that waits
    /// shows its progress.
    @MainActor static func stopDuringDownload() async {
        struct Failed: Error {}
        final class Transfer: @unchecked Sendable { var starts = 0, ended = 0, cancelled = false, go = false, fails = false }
        let x = Transfer(), runs = SharedDownloads()
        @Sendable func transfer() async throws {
            x.starts += 1
            for _ in 0..<1000 where !x.go { do { try await Task.sleep(nanoseconds: 5_000_000) } catch { x.cancelled = true; break } }
            if x.cancelled { await Task.detached { try? await Task.sleep(nanoseconds: 50_000_000) }.value }   // letting go of the file takes a moment
            x.ended += 1
            if x.fails { throw Failed() }
        }
        var shown: [String: Int64] = [:], all: SharedDownloads.Report?
        func join(_ key: String, keep: Bool = true, as who: String = "run") async throws {
            try await runs.join(key, keep: keep, .init(progress: { d, _ in shown[who] = d }, paused: { _ in })) { report in
                await MainActor.run { all = report }
                try await transfer()
            }
        }
        /// Who hears of the transfer now.
        func heard() -> [String] { shown = [:]; all?.progress(1, 2); return shown.keys.sorted() }
        func until(_ what: String, _ ok: () -> Bool) async { for _ in 0..<600 where !ok() { try? await Task.sleep(nanoseconds: 5_000_000) }; check(ok(), what) }
        var stop = false
        // The speech model, then the notes model: stopped while the transfer is under way.
        let speech = Task { await SpeechLoad<Int>.run(download: { do { try await join("m"); return true } catch { return false } }, stopped: { stop }, load: { 1 }) }
        await until("the download starts") { x.starts == 1 }
        check(heard() == ["run"], "a run waits: progress is shown")
        stop = true
        if case .stopped = await speech.value {} else { check(false, "speech: stopped") }
        check(x.ended == 0, "speech: the stop does not wait for the download")
        await until("speech: nobody waits any more, no progress is shown") { heard() == [] }
        stop = false
        func notes() -> Task<NotesDownload, Never> {
            Task { await NotesDownload.run(missing: { x.ended == 0 }, stopped: { stop }, fetch: { try await join("m") }) }
        }
        var n = notes()
        await until("the next run waits for the same download") { heard() == ["run"] }
        stop = true
        if case .stopped = await n.value {} else { check(false, "notes: stopped") }
        check(x.ended == 0 && !x.cancelled, "notes: the stop neither waits for the download nor cancels it")
        stop = false; n = notes()
        await until("a third run waits") { heard() == ["run"] }
        x.go = true
        if case .ready = await n.value {} else { check(false, "the download that went on serves the next run") }
        check(x.starts == 1 && x.ended == 1 && !x.cancelled, "one transfer in all: \(x.starts) started")
        check(heard() == [], "over: nothing to show")
        // A run that needs what the prefetch fetches: it shows the progress, and Cancel on the card leaves it the transfer.
        stop = false; x.starts = 0; x.ended = 0; x.go = false
        let ahead = Task { try? await join("m", keep: false, as: "prefetch") }
        await until("the prefetch downloads") { heard() == ["prefetch"] }
        n = notes()
        await until("the run shows the prefetch's progress") { heard() == ["prefetch", "run"] }
        ahead.cancel(); await ahead.value
        check(heard() == ["run"] && !x.cancelled, "cancelled on the card: the run keeps the transfer")
        x.go = true
        if case .ready = await n.value {} else { check(false, "the transfer of the prefetch serves the run") }
        check(x.starts == 1 && x.ended == 1, "one transfer: \(x.starts)")
        // What waited is told, so that it starts nothing afterwards.
        var told: Bool?
        stop = true; let gate = Task { try? await Task.sleep(nanoseconds: 300_000_000) }
        _ = await StopWait.value(stopped: { stop }) { await gate.value; told = Task.isCancelled }
        await until("the waiter is told") { told != nil }
        check(told == true, "the waiter is cancelled by the stop")
        // Stop: the status line says "stopping" until the run has ended, whatever the transfer still reports.
        stop = false; x.go = false
        var line = "", reports = 0
        let halted = Task { await NotesDownload.run(missing: { true }, stopped: { stop }, fetch: {
            try await runs.join("s", keep: true, .init(progress: { d, _ in reports += 1; RunProgress.tell("\(d) MB", stopping: stop) { line = $0 } },
                                                       paused: { _ in reports += 1; RunProgress.tell("paused", stopping: stop) { line = $0 } })) { report in
                await MainActor.run { all = report }
                try await transfer()
            }
        }) }
        await until("the transfer reports") { all?.progress(1, 2); return line == "1 MB" }
        stop = true; line = "stopping"; reports = 0
        all?.progress(2, 2); all?.paused(true)
        check(reports == 2 && line == "stopping", "the run is still told, the line stays: \(reports), \(line)")
        if case .stopped = await halted.value {} else { check(false, "stopped") }
        check(line == "stopping", "until the end: \(line)")
        x.go = true
        // A failed download is over: the next run starts another.
        x.fails = true; x.starts = 0
        for _ in 0..<2 { do { try await join("m"); check(false, "the error is lost") } catch {} }
        check(x.starts == 2, "a failed download is not joined: \(x.starts)")
        // A caller that is cancelled returns at once, with a cancel: the failure that comes later is not its own.
        x.starts = 0; x.ended = 0; x.go = false
        var ends: [String: String] = [:]
        func caller(_ who: String, keep: Bool) -> Task<Void, Never> {
            Task { do { try await join("m", keep: keep, as: who); ends[who] = "done" } catch { ends[who] = error is CancellationError ? "cancelled" : "failed" } }
        }
        let run = caller("run", keep: true), prefetch2 = caller("prefetch", keep: false)
        await until("the prefetch joins the run's download") { heard() == ["prefetch", "run"] }
        run.cancel()
        await until("the stopped run returns") { ends["run"] != nil }
        check(ends["run"] == "cancelled" && x.ended == 0 && heard() == ["prefetch"], "before the end of the download: \(ends)")
        x.go = true; await prefetch2.value
        check(ends == ["run": "cancelled", "prefetch": "failed"] && x.starts == 1, "one transfer, and its failure is told to who waits: \(ends), \(x.starts)")
        // Cancel on the prefetch card: the transfer goes on for the run that waits, and ends when nobody does.
        x.fails = false; x.starts = 0; x.ended = 0; x.go = false; ends = [:]
        var card = caller("prefetch", keep: false); let waiting = caller("run", keep: true)
        await until("both wait") { heard() == ["prefetch", "run"] }
        card.cancel(); await card.value
        check(!x.cancelled && heard() == ["run"], "the run still waits for it")
        waiting.cancel(); await waiting.value
        check(!x.cancelled, "a stop never cancels it")
        card = caller("prefetch", keep: false)
        await until("shown again") { heard() == ["prefetch"] }
        card.cancel(); let next = caller("next", keep: true)
        await until("cancelled: another one starts") { x.starts == 2 }
        check(x.cancelled && x.ended == 1, "only once the first has let go of the file: \(x.ended)")
        x.go = true; await next.value
        check(ends == ["run": "cancelled", "prefetch": "cancelled", "next": "done"], "\(ends)")
    }
    /// Who joins a transfer under way is told at once where it stands: how far it is, and that it is paused.
    @MainActor static func joinedLate() async {
        let runs = SharedDownloads()
        var all: SharedDownloads.Report?, end: CheckedContinuation<Void, Never>?, told: [String: [String]] = [:]
        func join(_ who: String) -> Task<Void, Never> {
            Task { try? await runs.join("m", keep: true, .init(progress: { d, n in told[who, default: []].append("\(d)/\(n)") }, paused: { told[who, default: []].append($0 ? "paused" : "goes on") })) { report in
                await withCheckedContinuation { c in Task { @MainActor in all = report; end = c } }
            } }
        }
        func settle() async { for _ in 0..<600 where end == nil { try? await Task.sleep(nanoseconds: 5_000_000) }; for _ in 0..<200 { await Task.yield() } }
        let a = join("a"); await settle()
        check(told["a"] == nil, "nothing has happened yet: \(told)")
        all?.progress(3, 10)
        let b = join("b"); await settle()
        check(told["b"] == ["3/10"], "how far it is: \(told)")
        all?.paused(true)
        let c = join("c"); await settle()
        check(told["c"] == ["3/10", "paused"], "and that it is paused: \(told)")
        all?.progress(4, 10)
        let d = join("d"); await settle()
        check(told["d"] == ["4/10"], "it goes on: not paused any more: \(told)")
        all?.progress(5, 10)
        check(told["a"] == ["3/10", "paused", "goes on", "4/10", "5/10"], "told once each: \(told)")
        end?.resume(); end = nil
        for t in [a, b, c, d] { await t.value }
        // The next transfer of the same model starts from nothing.
        let e = join("e"); await settle()
        check(told["e"] == nil, "what the one before had reached is not told: \(told)")
        end?.resume(); await e.value
    }
    /// A report of an attempt that has failed does not come after the pause; the next attempt is heard.
    @MainActor static func lateProgress() async {
        var told: [String] = [], late: (@Sendable (Int64, Int64) -> Void)?
        func settle() async { for _ in 0..<200 { await Task.yield() } }
        func attempt(_ work: (@escaping @Sendable (Int64, Int64) -> Void) async throws -> Void) async {
            do { try await TransferAttempt.run({ d, n in told.append("\(d)/\(n)") }, work) } catch { told.append("paused") }
        }
        await attempt { p in p(3, 10); await settle(); late = p; throw CancellationError() }
        late?(4, 10); await settle()
        check(told == ["3/10", "paused"], "nothing after the pause: \(told)")
        await attempt { p in p(5, 10); await settle() }
        check(told == ["3/10", "paused", "5/10"], "the next attempt is heard: \(told)")
    }
    /// What holds the queue back between two passes.
    @MainActor static func queueHold() {
        var h = QueueHold()
        h.cancel(); h.cameToFront(); check(h.cancelled, "Notification Center closed: the Cancel holds")
        h.wentAway(); check(h.cancelled, "leaving the app is not coming back")
        h.cameToFront(); check(!h.cancelled, "back from the background: the queue goes on")
        h.cancel(); h.cameToFront(); check(h.cancelled, "the next Cancel holds as the first did")
        h.started(); check(!h.cancelled, "started by the user")
        h.wentAway(); h.cancel(); h.cameToFront(); check(!h.cancelled, "cancelled in the background, then opened: goes on")
        check(h.keptStatus == "status_stopped" && h.showsDone(expired: false) && !h.showsDone(expired: true), "stopped, not by the battery")
        check(!h.charged(), "the battery had paused nothing: nothing to start")
        h.batteryLow(); h.opened()
        check(h.keptStatus == "status_stopped" && !h.charged(), "a job runs: the battery holds nothing any more")
        // Models missing, on mobile data: Process all, then "Wi-Fi only". The queue starts once Wi-Fi is there.
        h.cancel()
        var request: (action: () -> Void, keeps: Bool)?
        QueueStart.start(blocked: true, ask: { request = ($0, $1) }, drain: { h.started() })
        check(h.cancelled, "not answered yet (Later leaves the queue as it was)")
        QueueStart.answered(waitsForWifi: true, keepsAction: request!.keeps, prefetch: { check(false, "no download on mobile data") }, action: request!.action, ready: {})
        check(!h.cancelled, "asked for by the user: the Cancel no longer holds")
        h.batteryLow()
        check(h.keptStatus == "queue_paused_battery", "the job the battery stopped says so")
        check(!h.showsDone(expired: false), "paused by the battery: not 100 %")
        check(h.charged() && !h.charged(), "the charger starts the queue once")
        check(QueueHold.charged(status: "low", battery: "low") == "" && QueueHold.charged(status: "other", battery: "low") == "other", "charged: only the battery's text goes")
        check(h.keptStatus == "status_stopped" && h.showsDone(expired: false), "charged")
    }
    /// What a waiting meeting's row says.
    static func waitingFor() {
        var h = QueueHold()
        func row(models: Bool = false, recording: Bool = false) -> WaitingFor { .of(models: models, paused: h.battery, recording: recording) }
        check(row() == .turn && row().status == "cd_status_queued" && row().pill == "cd_status_queued", "queued")
        h.batteryLow()
        check(row() == .battery && row().status == "waiting_battery" && row().pill == "waiting_battery", "a low battery: the row says so")
        check(row(models: true) == .models && row(models: true).pill == "pill_waiting_models", "no models: charging would not start it")
        check(row(recording: true) == .turn, "the meeting being recorded is not paused")
        check(WaitingFor.strip([row(models: true), row()]) == "queue_paused_battery", "the strip: one of them waits for the charger")
        check(WaitingFor.strip([row(models: true), row(recording: true)]) == "cd_status_queued" && WaitingFor.strip([]) == "cd_status_queued", "the strip: none of them does")
        _ = h.charged(); check(row() == .turn, "charged: queued again")
        h.batteryLow(); h.opened(); check(row() == .turn, "a job runs: queued")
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
    /// The first job that opens with the app not in the background asks for the pass's continued task.
    static func continuedAsk() {
        var a = ContinuedAsk()
        check(!a.take(.background), "iOS takes no request from the background")
        check(a.take(.inactive) && !a.take(.active), "the first job opened later asks, once")
        a.reset(); check(a.take(.active), "and once more in the next pass")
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
    /// The real pass, gate and windows over queued jobs. `act` happens once, at a given moment of the first job; nothing
    /// waits for what it sets off, and every step takes `pace` turns of the main actor: a waiter gets no time to register late.
    @MainActor final class Bench: QueueSteps, WindowedQueue, QueueStarts {
        var notifyAsks = 0
        func askToNotify() { notifyAsks += 1 }
        enum Moment: CaseIterable { case opening, running, ending, afterLast, leaving }
        /// `window`: the processing window "p" expires. `cancel`: the continued task "c" does.
        enum Stop { case user, window, cancel, battery, charged }
        var at: Moment, fired = false
        let pace: Int, act: (Bench) async -> Void
        var appState: AppState, batteryLow = false, recording = false, live = false, onPass: (Bench) -> Void = { _ in }
        let reasons = QueueStops(), windows = OpenWindows()
        var hold = QueueHold()
        lazy var gate = DrainGate { [unowned self] in self.appState.front }
        var queue: [Int], failing: Set<Int> = [], parked: Set<Int> = [], failed: Set<Int> = [], active: Int?, flag = false
        var log: [String] = [], passes = 0, runs = 0, asked = 0
        /// The windows open now: what cancels a continued one, and the runs that had ended when each expired.
        var open: Set<String> = [], followers: [String: Task<Void, Never>] = [:], expiredAt: [String: Int] = [:], closed: [String] = []
        init(_ at: Moment, _ app: AppState, pace: Int, _ act: @escaping (Bench) async -> Void) {
            self.at = at; appState = app; self.pace = pace; self.act = act; queue = at == .afterLast || at == .leaving ? [1] : [1, 2]
        }
        func turns() async { for _ in 0..<pace { await Task.yield() } }
        // As JobRunner.
        var isDraining: Bool { gate.running }
        var yielding: Bool { reasons.windowOver }
        var cancelled: Bool { reasons.cancelled }
        var recordingAway: Bool { recording && (hold.away || appState == .background) }
        func recordingPause() { hold.recordingPause(); log.append("aside") }
        func protectRecording() { if RecordingFirst.stop(recordingAway: recordingAway, active: active != nil, live: live, own: false) == .queued { reasons.pauseStop(); flag = true } }
        func leave() { appState = .background; hold.wentAway(); protectRecording() }
        func comeBack() { appState = .active; hold.cameToFront(); startByItself() }
        func begin() { guard !live else { return }; gate.start(pass: { self.passes += 1; self.onPass(self); return await self.reasons.pass(self) }, finished: { self.reasons.reset() }) }
        func passEnd() async { await gate.passEnd() }
        func letWindowsGo() { gate.releaseWaiters() }
        func yieldToSystem() { end(cancel: false) }
        func continuedEnded() { end(cancel: true); gate.forgetRequest(); asked += 1 }
        func end(cancel: Bool) { if reasons.windowEnded(cancel: cancel, draining: isDraining, hold: &hold), active != nil { flag = true } }
        // As BackgroundWork.
        func process(_ id: String) { open.insert(id); Task { self.done(id, await self.windows.process(id, self, attempting: false)) } }
        func follow(_ id: String) { open.insert(id); followers[id] = Task { self.done(id, await self.windows.follow(id, self) { await Task.yield() }) } }
        func done(_ id: String, _ expired: Bool) {
            open.remove(id); closed.append(expired ? "\(id) expired" : id)
            check(expired == (expiredAt[id] != nil), "\(id) knows whether it expired")
            // The run it cut may end first, never another one: iOS kills an app that overruns.
            if let n = expiredAt[id] { check(runs - n <= 1, "\(id) expired \(at) and was held for \(runs - n) runs") }
        }
        func expire(_ id: String) async {
            expiredAt[id] = runs
            guard let f = followers[id] else { windows.processingExpired(id, self); return }
            f.cancel()
            let alone = followers.keys.filter { open.contains($0) } == [id]
            for _ in 0..<1000 where alone && gate.running && !reasons.cancelled { await Task.yield() }   // not one turn more
        }
        func stop(_ s: Stop) async {
            switch s {
            case .user: if active != nil { reasons.userStop(); gate.forgetRequest(); flag = true }
            case .window: await expire("p")
            case .cancel: await expire("c")
            case .battery: batteryLow = true; if active != nil { reasons.pauseStop(); flag = true }
            case .charged: batteryLow = false
            }
        }
        /// The user's, or by itself: a download that lands, Notification Center closed.
        func start(byItself: Bool = false) { queue += [3, 4]; if byItself { startByItself() } else { drain() } }
        /// A recording is over and saved as job `j`.
        func recordingEnded(_ j: Int) {
            queue.append(j); hold.recordingEnded(j)
            if ModelsReadyPlan.mayDrain(inBackground: appState == .background, windowOpen: !windows.isEmpty, recording: recording) { startByItself() }
        }

        func moment(_ m: Moment) async { if m == at, !fired { fired = true; await act(self) } }
        func nextJob() async -> Int? {
            await turns()
            let next = queue.first { !parked.contains($0) && hold.lets($0) }
            if next == nil { await moment(.leaving) }   // the queue was found empty
            return next
        }
        func openJob(_ j: Int) async -> QueueOpening<Int> { hold.opened(); active = j; reasons.jobOpened(); await moment(.opening); return .opened(j) }
        func runJob(_ j: Int, _ o: Int) async {
            flag = false; log.append("\(j)"); await moment(.running); await turns()
            // A window let go comes back through the thread pool, which a busy Mac delays, while these jobs last microseconds:
            // it gets 50 ms before a second run counts. One that is really held is still there after them.
            for _ in 0..<50 where expiredAt.contains(where: { open.contains($0.key) && runs > $0.value }) { try? await Task.sleep(nanoseconds: 1_000_000) }
            runs += 1
            if flag { log.append("cut") } else if !failing.contains(j) { queue.removeAll { $0 == j } }   // else saved
        }
        func isQueued(_ j: Int) async -> Bool { let q = queue.contains(j); await moment(.ending); return q }
        func endJob(_ j: Int, _ end: JobEnd, queued: Bool) async {
            flag = false
            if queued { if end == .stopped { parked.insert(j) } else if end == .ended { parked.insert(j); failed.insert(j) } }
            active = nil; await moment(.afterLast); await turns()
        }
        func batteryPause() { log.append("paused") }
        /// What ran, once the pass is over; a window may still be open.
        func result0() async -> String { for _ in 0..<100_000 where gate.running { await Task.yield() }; return log.joined(separator: " ") }
        /// What ran, then what is parked and what still waits.
        func result() async -> String {
            var n = 0
            while gate.running || !open.isEmpty { n += 1; check(n < 100_000, "\(at): never ends, open: \(open)"); await Task.yield() }
            for _ in 0..<50 { await Task.yield() }
            check(!gate.running && !reasons.windowOver && !reasons.cancelled && windows.isEmpty, "nothing is left over")
            check(failed.isSubset(of: failing), "a stop never counts as a failure: \(failed)")
            let waits = queue.filter { !parked.contains($0) }
            return (log + (parked.isEmpty ? [] : ["| parked"] + parked.sorted().map(String.init)) + (waits.isEmpty ? [] : ["| waits"] + waits.map(String.init))).joined(separator: " ")
        }
    }
    static let paces = [1, 2, 3, 50]
    /// Every reason to stop, at every moment, in every state of the app. "1 cut | waits 1 2": job 1 ran and was cut short,
    /// both jobs are still queued. That each expired window completes in time is checked by the bench.
    @MainActor static func stopTable() async {
        typealias M = Bench.Moment; typealias S = Bench.Stop
        enum Start { case none, before, after, byItself }
        func row(_ m: M, _ s: [S], active: String, else other: String, start: Start = .none) async {
            for app in [AppState.active, .inactive, .background] { for pace in paces {
                let b = Bench(m, app, pace: pace) { b in
                    if start == .before { b.start() }
                    for x in s { await b.stop(x) }
                    if start == .after { b.start() } else if start == .byItself { b.start(byItself: true) }
                }
                if s.contains(.window) { b.process("p") } else { b.drain() }
                if s.contains(.cancel) { b.follow("c") }
                let got = await b.result(), want = app == .active ? active : other
                check(got == want, "\(s) \(m) \(app), start \(start), pace \(pace): \(got), expected \(want)")
                if s.contains(.window) || s.contains(.cancel), app != .active { check(b.passes == 1, "\(s) \(m) \(app): no other pass after the window: \(b.passes)") }
                check(b.asked == (s.contains(.cancel) ? 1 : 0), "a continued task that expired asks for the next window")
            } }
        }
        func row(_ m: M, _ s: [S], _ all: String, start: Start = .none) async { await row(m, s, active: all, else: all, start: start) }
        // The user: the job is parked, the queue goes on. Nothing to park once it is saved.
        await row(.opening, [.user], "2 | parked 1")
        await row(.running, [.user], "1 cut 2 | parked 1")
        await row(.ending, [.user], "1 2")
        await row(.afterLast, [.user], "1")
        // The processing window: nothing starts after it; in front it goes and the queue does not notice.
        await row(.opening, [.window], active: "1 2", else: "| waits 1 2")
        await row(.running, [.window], active: "1 2", else: "1 cut | waits 1 2")
        await row(.ending, [.window], active: "1 2", else: "1 | waits 2")
        await row(.afterLast, [.window], "1")
        // The continued task, perhaps cancelled by the user: the queue stops, in front too.
        await row(.opening, [.cancel], "| waits 1 2")
        await row(.running, [.cancel], "1 cut | waits 1 2")
        await row(.ending, [.cancel], "1 | waits 2")
        await row(.afterLast, [.cancel], "1")
        // The battery: the same everywhere.
        await row(.opening, [.battery], "paused | waits 1 2")
        await row(.running, [.battery], "1 cut paused | waits 1 2")
        await row(.ending, [.battery], "1 paused | waits 2")
        await row(.afterLast, [.battery], "1")
        // Two reasons: neither erases the other, whichever came first.
        for s in [[S.user, .window], [.window, .user]] {
            await row(.opening, s, active: "2 | parked 1", else: "| parked 1 | waits 2")
            await row(.running, s, active: "1 cut 2 | parked 1", else: "1 cut | parked 1 | waits 2")
        }
        for s in [[S.user, .cancel], [.cancel, .user]] {
            await row(.opening, s, "| parked 1 | waits 2")
            await row(.running, s, "1 cut | parked 1 | waits 2")
        }
        for s in [[S.user, .battery], [.battery, .user]] {
            await row(.opening, s, "paused | parked 1 | waits 2")
            await row(.running, s, "1 cut paused | parked 1 | waits 2")
        }
        for s in [[S.window, .battery], [.battery, .window]] {
            await row(.opening, s, active: "paused | waits 1 2", else: "| waits 1 2")
            await row(.running, s, active: "1 cut paused | waits 1 2", else: "1 cut | waits 1 2")
        }
        for s in [[S.cancel, .battery], [.battery, .cancel]] {
            await row(.opening, s, "| waits 1 2")
            await row(.running, s, "1 cut | waits 1 2")
        }
        // Charging again before the job has stopped: it is not a failure, and the job goes on.
        await row(.running, [.battery, .charged], "1 cut 1 2")
        // A start asked for after the window (jobs 3 and 4) is kept, in front.
        await row(.opening, [.window], active: "1 2 3 4", else: "| waits 1 2 3 4", start: .after)
        await row(.running, [.window], active: "1 2 3 4", else: "1 cut | waits 1 2 3 4", start: .after)
        await row(.afterLast, [.window], active: "1 3 4", else: "1 | waits 3 4", start: .after)
        await row(.leaving, [.window], active: "1 3 4", else: "1 | waits 3 4", start: .after)
        await row(.opening, [.cancel], active: "1 2 3 4", else: "| waits 1 2 3 4", start: .after)
        await row(.running, [.cancel], active: "1 cut 1 2 3 4", else: "1 cut | waits 1 2 3 4", start: .after)
        await row(.afterLast, [.cancel], active: "1 3 4", else: "1 | waits 3 4", start: .after)
        await row(.leaving, [.cancel], active: "1 3 4", else: "1 | waits 3 4", start: .after)
        // One nobody asked for: only after the processing window. After a Cancel the queue waits for the user.
        await row(.running, [.window], active: "1 2 3 4", else: "1 cut | waits 1 2 3 4", start: .byItself)
        await row(.opening, [.cancel], "| waits 1 2 3 4", start: .byItself)
        await row(.running, [.cancel], "1 cut | waits 1 2 3 4", start: .byItself)
        await row(.afterLast, [.cancel], "1 | waits 3 4", start: .byItself)
        // One asked for before the Cancel does not undo it.
        await row(.running, [.cancel], active: "1 cut | waits 1 2 3 4", else: "1 cut | waits 1 2 3 4", start: .before)
    }
    /// Where a window, the pass and the next pass meet.
    @MainActor static func windowEdges() async {
        typealias B = Bench
        func run(_ name: String, _ at: B.Moment, _ app: AppState, _ want: String, closed: Set<String> = [], open: (B) -> Void, _ act: @escaping (B) async -> Void) async {
            for pace in paces {
                let b = B(at, app, pace: pace, act); open(b)
                let got = await b.result()
                check(got == want, "\(name), pace \(pace): \(got), expected \(want)")
                check(Set(b.closed) == closed, "\(name), pace \(pace): windows \(b.closed), expected \(closed)")
            }
        }
        let p: (B) -> Void = { $0.process("p") }, c: (B) -> Void = { $0.drain(); $0.follow("c") }
        // Back in front while the job is still stopping: the queue goes on. After a Cancel only if a start is asked for.
        await run("window, back in front", .running, .background, "1 cut 1 2", closed: ["p expired"], open: p) { await $0.expire("p"); $0.appState = .active }
        await run("Cancel, back in front", .running, .background, "1 cut | waits 1 2", closed: ["c expired"], open: c) { await $0.expire("c"); $0.appState = .active }
        await run("Cancel, back in front with a start", .running, .background, "1 cut 1 2", closed: ["c expired"], open: c) { await $0.expire("c"); $0.appState = .active; $0.drain() }
        // A window that opens while the queue is stopping for another one.
        await run("a second window", .running, .background, "1 cut 1 2", closed: ["p expired", "p2"], open: p) { await $0.expire("p"); $0.process("p2") }
        await run("a second window, expired too", .running, .background, "1 cut | waits 1 2", closed: ["p expired", "p2 expired"], open: p) { b in
            await b.expire("p"); b.process("p2"); Task { await b.expire("p2") }
        }
        // It expires while the queue is still stopping for the first: the continued task that waits for that stop is not woken
        // before it, or its start is lost and the queue stays idle in an open window.
        await run("a second window, expired under a new continued task", .running, .background, "1 cut 1 2", closed: ["p expired", "p2 expired", "c"], open: p) { b in
            await b.expire("p"); b.follow("c"); b.process("p2"); await Task.yield(); await Task.yield(); await b.expire("p2")
        }
        await run("a window after a Cancel", .running, .background, "1 cut 1 2", closed: ["c expired", "p"], open: c) { await $0.expire("c"); $0.process("p") }
        await run("a continued task", .running, .background, "1 cut 1 2", closed: ["p expired", "c"], open: p) { await $0.expire("p"); $0.follow("c") }
        await run("a continued task after a Cancel", .running, .background, "1 cut | waits 1 2", closed: ["c expired", "c2"], open: c) { await $0.expire("c"); $0.follow("c2") }
        // The next pass has nothing to do with the window of the one before, even if the app has left the front since.
        await run("a second pass", .leaving, .background, "1 3 4", closed: ["p expired", "p2"], open: { b in
            b.process("p"); b.onPass = { if $0.passes == 2 { $0.appState = .inactive } }
        }) { await $0.expire("p"); $0.appState = .active; $0.start(); $0.process("p2") }
        // Asked for between the start and the first job: for this pass.
        for pace in paces {
            let b = B(.leaving, .background, pace: pace) { _ in }; b.drain(); b.yieldToSystem()
            let got = await b.result(); check(got == "| waits 1", "the window ends before the pass begins: \(got)")
        }
        // The processing window with a continued task: its end leaves the queue to that one, not the other way round.
        await run("covered window", .running, .background, "1 2", closed: ["p expired", "c"], open: { $0.process("p"); $0.follow("c") }) { await $0.expire("p") }
        await run("Cancel with a window open", .running, .background, "1 cut | waits 1 2", closed: ["p", "c expired"], open: { $0.process("p"); $0.follow("c") }) { await $0.expire("c") }
        // Continued tasks: one that has started takes over; one that never started (refused, failed) changes nothing.
        await run("handed over", .running, .background, "1 2", closed: ["c", "c2"], open: c) { b in b.follow("c2"); while b.open.contains("c") { await Task.yield() } }
        await run("handed over, the new one cancelled", .running, .background, "1 cut | waits 1 2", closed: ["c", "c2 expired"], open: c) { b in
            b.follow("c2"); while b.open.contains("c") { await Task.yield() }; await b.expire("c2")
        }
        // A second pass without a task of its own (begun in the background) is covered by the open one, and stops with it.
        await run("a second pass, cancelled", .leaving, .active, "1 3 cut | waits 3 4", closed: ["c expired"], open: c) { b in
            if b.passes == 1 { b.start(); b.at = .running; b.fired = false } else { await b.expire("c") }
        }
        // A low battery for a moment while the job is being opened: a job that then fails is parked with its error, not run again.
        await run("battery, charged, failure", .opening, .active, "1 2 | parked 1", open: { $0.failing = [1]; $0.drain() }) { await $0.stop(.battery); await $0.stop(.charged) }
        // The window goes while the job's outcome is being read: still queued, the job waits for the next window.
        await run("window, outcome being read", .ending, .background, "1 | waits 1 2", closed: ["p expired"], open: { $0.failing = [1]; $0.process("p") }) { await $0.expire("p") }
        // A stop left from a live recording is not for the next job.
        await run("a live recording's stop", .afterLast, .active, "1", open: { $0.reasons.userStop(); $0.drain() }) { _ in }
    }
    /// A recording started over a queued job: the job's progress still moves, and only the text is left to the recording.
    @MainActor static func progressUnderRecording() {
        for (live, recording, want) in [(false, false, "count paint"), (false, true, "count"), (true, true, "paint"), (true, false, "paint")] {
            var got: [String] = []
            JobReport.transcribed(live: live, recording: recording, count: { got.append("count") }, paint: { got.append("paint") })
            check(got.joined(separator: " ") == want, "live \(live), recording \(recording): \(got), expected \(want)")
        }
    }
    static func continuedText() {
        check(ContinuedText.running(step: 1, progress: 0) == .starting && ContinuedText.running(step: 1, progress: 0).percent == nil, "models loading: no percent")
        let t = ContinuedText.running(step: 1, progress: 0.499)
        check(t.key == "queue_stage_1" && t.percent == 49, "transcribing: \(t)")
        check(ContinuedText.running(step: 9, progress: 7) == .step(4, percent: 100), "out of range")
        check(ContinuedText.ended(stopped: true, waiting: true)?.key == "bg_task_paused", "ended by iOS or its Stop button, or paused for a recording: paused, kept")
        check(ContinuedText.ended(stopped: true, waiting: false) == nil && ContinuedText.ended(stopped: false, waiting: true) == nil, "nothing waits, or not stopped")
    }
    /// iOS ends the continued task with the app in the background: opening the app is enough, the job goes on by itself.
    @MainActor static func resumesAfterExpiry() async {
        for pace in paces {
            let b = Bench(.running, .background, pace: pace) { await $0.expire("c") }
            b.drain(); b.follow("c"); b.hold.wentAway()
            var got = await b.result()
            check(got == "1 cut | waits 1 2", "stopped, still queued, not failed: \(got)")
            b.start(byItself: true); got = await b.result()
            check(got == "1 cut | waits 1 2 3 4", "not in the background: \(got)")
            b.appState = .active; b.hold.cameToFront(); b.start(byItself: true); got = await b.result()
            check(got == "1 cut 1 2 3 4", "opened: goes on by itself: \(got)")
        }
    }
    /// A Cancel, then a recording that ends: the recording is processed, the meetings that were cancelled wait for the user.
    @MainActor static func recordingAfterCancel() async {
        for app in [AppState.active, .inactive, .background] { for pace in paces {
            let b = Bench(.running, app, pace: pace) { await $0.expire("c") }
            b.drain(); b.follow("c")
            var got = await b.result()
            check(got == "1 cut | waits 1 2", "cancelled during the recording: \(got)")
            b.recordingEnded(5); got = await b.result()
            let before = app == .background ? "1 cut" : "1 cut 5", rest = app == .background ? "1 2 5" : "1 2"
            check(got == "\(before) | waits \(rest)", "recording ended, \(app), pace \(pace): \(got), expected \(before) | waits \(rest)")
            b.startByItself(); got = await b.result()   // the charger, a download
            check(got == "1 cut 5 | waits 1 2", "nobody asked for the others, \(app): \(got)")
            b.drain(); got = await b.result()
            check(got == "1 cut 5 1 2", "started by the user: the others go on: \(got)")
        } }
        // The recording ends while the cancelled job is still on its way to its checkpoint.
        for pace in paces {
            let b = Bench(.running, .active, pace: pace) { await $0.expire("c"); $0.recordingEnded(5) }
            b.drain(); b.follow("c")
            let got = await b.result(); check(got == "1 cut 5 | waits 1 2", "ended during the stop, pace \(pace): \(got)")
        }
        // Cancelled while the recording itself is processed: it is held as well.
        let b = Bench(.afterLast, .active, pace: 1) { _ in }
        b.hold.cancel(); b.at = .running; b.fired = false; b.recordingEnded(5); b.follow("c")
        let hit = Bench(.running, .active, pace: 1) { await $0.expire("c") }
        hit.hold.cancel(); hit.recordingEnded(5); hit.follow("c")
        var got = await hit.result(); check(got == "5 cut | waits 1 2 5", "the recording's own processing cancelled: \(got)")
        got = await b.result(); check(got == "5 | waits 1", "only the recording: \(got)")
        // No Cancel: in front everything goes on, as before; in the background nothing starts without a window.
        for app in [AppState.active, .background] {
            let b = Bench(.leaving, app, pace: 1) { _ in }; b.recordingEnded(5)
            let got = await b.result(); check(got == (app == .active ? "1 5" : "| waits 1 5"), "no Cancel, \(app): \(got)")
        }
    }
    /// A recording and the app in the background: the queue stops at its checkpoint, whatever the moment and with the continued
    /// task still open, and goes on by itself in front or once the recording is over.
    @MainActor static func recordingFirst() async {
        typealias R = RecordingFirst
        check(R.stop(recordingAway: true, active: true, live: false, own: false) == .queued, "a queued meeting stops")
        check(R.stop(recordingAway: true, active: true, live: true, own: false) == .live, "the talk before this one stops")
        check(R.stop(recordingAway: true, active: true, live: true, own: true) == .notes, "the recording's own run goes on, its reader waits")
        check(R.stop(recordingAway: false, active: true, live: false, own: false) == .none && R.stop(recordingAway: true, active: false, live: false, own: false) == .none, "in front, or nothing runs")
        // The run of a recording ends: how, whatever was asked while its meeting was being saved.
        for paused in [false, true] { for stopped in [false, true] {
            check(R.ended(queued: false, paused: paused, stopped: stopped) == .saved, "a saved meeting is never parked (\(paused), \(stopped))")
        } }
        check(R.ended(queued: true, paused: true, stopped: true) == .kept && R.ended(queued: true, paused: true, stopped: false) == .kept, "stopped for the next recording: goes on by itself")
        check(R.ended(queued: true, paused: false, stopped: true) == .parked && R.ended(queued: true, paused: false, stopped: false) == .failed, "the user's Stop, a failure")
        for pace in paces {
            for (m, want) in [(Bench.Moment.opening, "aside | waits 1 2"), (.running, "1 cut aside | waits 1 2"), (.ending, "1 aside | waits 2")] {
                let b = Bench(m, .active, pace: pace) { $0.leave() }; b.recording = true
                b.drain(); b.follow("c")
                var got = await b.result(); check(got == want, "left while recording, \(m), pace \(pace): \(got), expected \(want)")
                check(b.closed == ["c"] && !b.hold.showsDone(expired: false) && !b.hold.cancelled, "the continued task ends, not at 100 % and not as a Cancel")
                b.startByItself(); b.process("p"); got = await b.result()   // a download, a processing window
                check(!got.dropFirst(want.count).contains("cut") && got.hasSuffix(m == .ending ? "| waits 2" : "| waits 1 2"), "nothing runs next to the recording: \(got)")
                let runs = b.runs; b.comeBack(); got = await b.result()
                check(got.hasSuffix(m == .ending ? "aside 2" : "aside 1 2") && b.runs == runs + (m == .ending ? 1 : 2), "in front, still recording: goes on by itself: \(got)")
                check(b.hold.showsDone(expired: false), "nothing is paused any more")
            }
            // Back in front, or the recording over, while the job is still on its way to its checkpoint.
            let quick = Bench(.running, .active, pace: pace) { $0.leave(); $0.comeBack() }; quick.recording = true; quick.drain()
            var got = await quick.result(); check(got == "1 cut 1 2", "a short look at another app: \(got)")
            let short = Bench(.running, .active, pace: pace) { $0.leave(); $0.recording = false; $0.recordingEnded(5) }; short.recording = true
            short.drain(); short.follow("c")
            got = await short.result(); check(got == "1 cut 1 2 5", "stopped from outside, the continued task still open: \(got)")
            // Over with the app away and no window: the queue waits for one.
            let b = Bench(.running, .active, pace: pace) { $0.leave() }; b.recording = true; b.drain(); _ = await b.result()
            b.recording = false; b.recordingEnded(5); got = await b.result(); check(got == "1 cut aside | waits 1 2 5", "no window: \(got)")
            b.process("p"); got = await b.result(); check(got == "1 cut aside 1 2 5", "a processing window: \(got)")
            // Without a recording, or with the app in front, nothing changes.
            let off = Bench(.running, .active, pace: pace) { $0.leave() }; off.drain(); off.follow("c")
            got = await off.result(); check(got == "1 2", "no recording: \(got)")
            let front = Bench(.running, .active, pace: pace) { $0.protectRecording() }; front.recording = true; front.drain()
            got = await front.result(); check(got == "1 2", "recording in front: \(got)")
        }
    }
    /// The user starts the queue while a recording is still being finished: a Cancel from before does not hold it afterwards.
    @MainActor static func startedDuringLiveRun() async {
        for asked in [false, true] {
            let b = Bench(.leaving, .active, pace: 1) { _ in }; b.hold.cancel(); b.live = true
            if asked { b.drain() }
            var got = await b.result(); check(got == "| waits 1", "the recording's own run first: \(got)")
            b.live = false; b.startByItself()   // JobRunner.endLive
            got = await b.result(); check(got == (asked ? "1" : "| waits 1"), "started by the user \(asked): \(got)")
        }
    }
    /// A report still on its way when the run is over must not move the progress, of this meeting or of the next one.
    @MainActor static func lateJobProgress() {
        let first = RunReports(), second = RunReports(); var progress = 0.0
        first.tell { progress = 0.4 }; check(progress == 0.4, "counted while it runs")
        first.finished = true; progress = 1; first.tell { progress = 0.65 }
        check(progress == 1, "the finished run is not put back: \(progress)")
        progress = 0; first.tell { progress = 0.65 }; check(progress == 0, "nor the next one put forward: \(progress)")
        second.tell { progress = 0.1 }; check(progress == 0.1, "the next one counts its own")
    }
    /// A first file import: the job is in the queue and nothing else was told about it. The pass asks for the notification.
    @MainActor static func notifyAsked() async {
        let b = Bench(.running, .active, pace: 0) { _ in }
        b.queue = []; b.drain(); await b.passEnd()
        check(b.notifyAsks == 0, "empty queue: no notification prompt")
        b.queue = [1]; b.drain(); await b.passEnd()
        check(b.notifyAsks == 1, "the first queued job asks for the notification: \(b.notifyAsks)")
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
        await notifyAsked()
        await speechLoad()
        await notesDownload()
        await stopDuringDownload()
        await joinedLate()
        await lateProgress()
        queueHold()
        progressUnderRecording()
        continuedText()
        await resumesAfterExpiry()
        await recordingAfterCancel()
        await recordingFirst()
        await startedDuringLiveRun()
        lateJobProgress()
        waitingFor()
        await windowExpiry()
        continuedAsk()
        await releasedInFront()
        await stopTable()
        await windowEdges()
        await askedOnceStopped()
        await cancelledOnceStopped()
        await removedFromQueue()
        print("QueueResumeTests PASS")
    }
}
