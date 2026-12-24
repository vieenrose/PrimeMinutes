import SwiftUI
import BackgroundTasks
#if VOX_DEV
import AVFoundation
import os
#endif

/// Queued jobs keep going when the user leaves the app: iOS grants a processing window (usually while charging) that
/// resumes the queue; a job cut short stays queued and restarts at the next launch (Android: foreground service).
enum BackgroundWork {
    static let id = "tw.com.pesi.primeminutes.queue"
    @MainActor static weak var model: Model?
    /// The processing windows iOS has open for the queue (by task id).
    @MainActor static var windows = OpenWindows()
    static func register() {
        #if VOX_DEV
        Task { @MainActor in DevProbes.start() }
        #endif
        registerRefresh()
        BGTaskScheduler.shared.register(forTaskWithIdentifier: id, using: nil) { task in
            // Handed to the main actor below; here only its expiration handler is set (BGTask is not Sendable).
            nonisolated(unsafe) let task = task
            StatusLog.add("trace background task started")
            WindowStart.run(setExpiration: { expire in
                // The next window is asked for first, and without the queue: once the task is completed the app may be
                // suspended, and one that finds nothing to do ends at once.
                task.expirationHandler = { StatusLog.add("trace background task expired"); submitWindow(); expire() }
            }, work: {
                // A background launch has no UI, so no ContentView ever built the model: use the shared one (it used to be
                // nil here, and the task ended at once with the queue untouched).
                let m = Model.shared; model = m
                windows.opened(id)
                // An attempt under way (ModelsReadyRun) only transcribes, and a queue stopping for an earlier window does
                // not start again in the background: it ends first, then the queue runs in full.
                if ModelsReadyRun.shared.attempting || m.runner.yielding { await m.runner.passEnd() }
                if windows.contains(id) { m.runner.drain() }
                // Expired: only the running job's stop is waited for, not a queue that goes on because the app is back in front.
                while windows.contains(id), m.runner.isDraining { await m.runner.passEnd() }
                await finish(task, id, expired: !windows.contains(id))
            }, expired: {
                // Out of time: checkpoint the running job and leave it queued (not parked), or iOS kills the app mid-run.
                Model.shared.runner.windowExpired(mustStop: windows.closed(id))
            }, missed: { task.setTaskCompleted(success: false) })   // over before it began: nothing was started
        }
    }
    /// Tells iOS the window is over. An expired one says so at once: the time left is iOS's, and overrunning it kills the
    /// app. `false` does not make iOS try again (BGTask.h): the queue's next window is asked for by the expiration handler.
    @MainActor private static func finish(_ task: BGTask, _ id: String, expired: Bool) async {
        windows.closed(id)
        if expired { task.setTaskCompleted(success: false) }
        await ModelsReadyRun.shared.settle()
        if !expired { task.setTaskCompleted(success: true) }
    }
    /// M4: podcast subscriptions checked while the app is not open (BGAppRefreshTask; iOS picks the time, never
    /// guaranteed, and not after the user swiped the app away). Registered at launch with the queue task.
    static let refreshId = "tw.com.pesi.primeminutes.subcheck"
    static func registerRefresh() {
        BGTaskScheduler.shared.register(forTaskWithIdentifier: refreshId, using: nil) { task in
            nonisolated(unsafe) let task = task
            StatusLog.add("trace sub refresh task started")
            let work = Task { @MainActor in await BackgroundCheck.run() }
            // Out of time: stop between two feeds (the one in flight is cancelled; nothing half-written).
            task.expirationHandler = { StatusLog.add("trace sub refresh task expired"); work.cancel() }
            Task { @MainActor in
                _ = await work.value
                scheduleRefresh()   // the next one, before saying done
                task.setTaskCompleted(success: !work.isCancelled)
            }
        }
    }
    /// Asks for the next refresh (about 6 h out) while the setting is on and a subscription is not paused; else
    /// withdraws any pending one. Called on each run, when the app goes to the background, and on changes.
    @MainActor static func scheduleRefresh() {
        guard BackgroundCheckLogic.shouldSchedule(enabled: BackgroundCheck.enabled, subs: SubscriptionStore.shared.subs) else {
            BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: refreshId); return
        }
        let r = BGAppRefreshTaskRequest(identifier: refreshId)
        r.earliestBeginDate = Date().addingTimeInterval(BackgroundCheckLogic.interval)
        do { try BGTaskScheduler.shared.submit(r) } catch { StatusLog.add("trace sub refresh schedule failed: \(error)") }
    }
    /// iOS 26: a user-started queue run keeps going when the user leaves the app, with the system's progress UI
    /// (BGContinuedProcessingTask). One is asked for per run, while the app is in front; it reports the current
    /// job's progress and ends with the queue, or once a newer one has started (`OpenWindows`). Before iOS 26 only the
    /// processing window above remains.
    static let continuedPrefix = "tw.com.pesi.primeminutes.process"
    /// Registered under the exact id, just before its submission: a handler registered under the wildcard is not
    /// found for a submitted id (NSInternalInconsistencyException); continued tasks may register after launch.
    @available(iOS 26, *) private static func registerContinued(_ id: String) -> Bool {
        BGTaskScheduler.shared.register(forTaskWithIdentifier: id, using: nil) { task in
            // Handed to the main actor below and not touched here after that (BGTask is not Sendable).
            guard let shown = task as? BGContinuedProcessingTask else { task.setTaskCompleted(success: false); return }
            nonisolated(unsafe) let task = shown
            StatusLog.add("trace continued task started")
            task.progress.totalUnitCount = 1000
            // Set before anything else uses the task.
            let expiry = ExpirySignal()
            task.expirationHandler = { StatusLog.add("trace continued task expired"); expiry.expire() }
            let follow = Task { @MainActor in
                let m = Model.shared
                windows.started(id)
                while !Task.isCancelled, windows.covers(id, draining: m.runner.isDraining) {
                    task.progress.completedUnitCount = Int64(min(max(m.runner.jobProgress, 0), 1) * 1000)
                    task.updateTitle(L("bg_task_title"), subtitle: m.screen.status)
                    try? await Task.sleep(nanoseconds: 1_000_000_000)   // cut short by the expiration
                }
                // Closed in the same step as the check above: a run cannot start in between and count on this window.
                let expired = Task.isCancelled
                let uncovered = windows.closed(id)
                // The system took the time back (user cancel, load): checkpoint the job and leave it queued, for the next window.
                if expired, uncovered { m.runner.yieldToSystem(); schedule() }
                return (expired: expired, waits: expired && uncovered)
            }
            expiry.onExpiry { follow.cancel() }
            Task { @MainActor in
                let end = await follow.value
                if end.waits { await Model.shared.runner.passEnd() }
                if !end.expired { task.progress.completedUnitCount = 1000 }
                StatusLog.add("trace continued task done")
                await finish(task, id, expired: end.expired)
            }
        }
    }
    @MainActor static func continueInBackground() {
        guard #available(iOS 26, *), Dev.env["VOX_NOCONTINUED"] == nil else { return }
        guard UIApplication.shared.applicationState != .background else { StatusLog.add("trace continued task: app in background, not submitted"); return }
        let id = "\(continuedPrefix).\(UUID().uuidString)"
        guard registerContinued(id) else { StatusLog.add("trace continued task: handler not registered"); return }
        let r = BGContinuedProcessingTaskRequest(identifier: id, title: L("bg_task_title"), subtitle: L("status_starting"))
        r.strategy = .fail   // now or not at all: a queued request could start after the run is over
        do { try BGTaskScheduler.shared.submit(r) } catch { StatusLog.add("trace continued task not submitted: \(error)") }
    }
    static func schedule() {
        Task {
            guard await Model.shared.queue.first() != nil else { return }   // a podcast item still downloading is not work for it
            submitWindow()
        }
    }
    private static func submitWindow() {
        let r = BGProcessingTaskRequest(identifier: id)
        r.requiresNetworkConnectivity = false; r.requiresExternalPower = false
        do { try BGTaskScheduler.shared.submit(r) } catch { StatusLog.add("trace background schedule failed: \(error)") }
    }
}

/// The models a waiting meeting needs have just landed and the app is in the background. iOS is asked for a processing
/// window, which comes when it likes; meanwhile the meeting is transcribed for the seconds an app gets after a
/// background download. What is left stays queued, and one notification says that opening the app finishes it.
@MainActor final class ModelsReadyRun {
    static let shared = ModelsReadyRun()
    private var grace: BackgroundGrace?
    private(set) var attempting = false
    private var tried = false
    /// The attempt leaves the summary out: loading its model and writing do not fit in that time, and a reading cut short
    /// starts over, while the transcript is kept (Checkpoint).
    var transcribesOnly: Bool { attempting && BackgroundWork.windows.isEmpty && inBackground }
    private var inBackground: Bool { UIApplication.shared.applicationState == .background }

    /// Awaited while the download still holds its background time, so the app is not suspended in between.
    func landed() async {
        guard grace == nil, inBackground else { return }
        let runner = Model.shared.runner
        let g = BackgroundGrace("models ready") { if ModelsReadyRun.shared.transcribesOnly { runner.yieldToSystem() } }
        grace = g; tried = false
        let step = await step()
        // Asked after the awaits: the time may have run out during them.
        let may = ModelsReadyPlan.mayAttempt(expired: g.expired, secondsLeft: Self.secondsLeft)
        StatusLog.add("trace models ready in the background: \(step)\(may ? "" : ", no time left")")
        tried = true
        guard step == .attempt else { g.end(); grace = nil; return }
        BackgroundWork.schedule()
        // No time for an attempt. A job already open and waiting for these files is still an attempt: it has to be stopped.
        guard may || runner.isDraining else { await settle(); g.end(); grace = nil; return }
        attempting = true
        if may { runner.drain() } else { runner.yieldToSystem() }
        Task {
            let cpu = Self.cpuSeconds()
            var over = !may
            // Polled rather than awaited on the drain: back in front, the queue goes on and must not hold this up.
            await ModelsReadyPlan.follow(draining: { runner.isDraining }, mine: { transcribesOnly }, over: {
                let left = Self.secondsLeft, used = Self.cpuSeconds() - cpu
                if !over, g.expired || ModelsReadyPlan.mustYield(secondsLeft: left, cpuSeconds: used) {
                    over = true
                    StatusLog.add("trace models ready attempt over: \(Int(left)) s left, \(Int(used)) s of CPU")
                }
                return over
            }, yield: { runner.yieldToSystem() }, tick: { try? await Task.sleep(nanoseconds: 250_000_000) })
            await settle()
            attempting = false; g.end(); grace = nil
        }
    }

    /// After an attempt or a processing window: the notification when a meeting still waits, its removal when none does.
    func settle() async {
        switch await step() {
        case .notify:
            tried = false   // once per landing
            StatusLog.add("trace models ready: notified")
            await Notifier.modelsReady()
            if !inBackground { Notifier.modelsReadyDone() }   // opened meanwhile
        case .withdraw: opened()
        case .attempt, .leave: break
        }
    }
    /// The app is back in front (its queue runs by itself).
    func opened() { tried = false; Notifier.modelsReadyDone() }

    private func step() async -> ModelsReadyPlan.Step {
        let m = Model.shared, may = await Notifier.authorized(), work = await m.runner.hasWork()
        return ModelsReadyPlan.step(.init(inBackground: inBackground, modelsReady: m.downloads.pending.blocking == 0, work: work,
                                          recording: m.capture.recording || m.capture.startingRecord || m.capture.recordingJob != nil || m.runner.liveJob != nil,
                                          batteryLow: Power.mustPause, windowOpen: !BackgroundWork.windows.isEmpty, tried: tried, mayNotify: may))
    }
    /// For the starts nobody tapped (a finished download, a network change).
    var mayDrain: Bool {
        let m = Model.shared
        return ModelsReadyPlan.mayDrain(inBackground: inBackground, windowOpen: !BackgroundWork.windows.isEmpty, recording: m.capture.recording || m.runner.liveJob != nil)
    }
    private static var secondsLeft: Double { min(UIApplication.shared.backgroundTimeRemaining, 999) }
    private static func cpuSeconds() -> Double {
        var u = rusage(); getrusage(RUSAGE_SELF, &u)
        return Double(u.ru_utime.tv_sec + u.ru_stime.tv_sec) + Double(u.ru_utime.tv_usec + u.ru_stime.tv_usec) / 1e6
    }
}

#if VOX_DEV
/// DEV device-test probes (status.log): app lifecycle, audio session events, a resource monitor, and timed
/// interruption / route-change / record-stop / resume triggers. Times are seconds after launch.
@MainActor enum DevProbes {
    static func start() {
        let env = Dev.env, nc = NotificationCenter.default
        let t0 = Date()
        func after(_ key: String, _ f: @escaping @MainActor () -> Void) {
            guard let v = env[key].flatMap(Double.init) else { return }
            Task { @MainActor in try? await Task.sleep(nanoseconds: UInt64(v * 1e9)); f() }
        }
        for (n, label) in [(UIApplication.didEnterBackgroundNotification, "background"), (UIApplication.willEnterForegroundNotification, "foreground"), (UIApplication.willTerminateNotification, "terminate"), (UIApplication.didReceiveMemoryWarningNotification, "memory warning")] {
            nc.addObserver(forName: n, object: nil, queue: .main) { _ in StatusLog.add("trace probe app \(label) t=\(Int(Date().timeIntervalSince(t0)))") }
        }
        nc.addObserver(forName: ProcessInfo.thermalStateDidChangeNotification, object: nil, queue: nil) { _ in StatusLog.add("trace probe thermal \(ProcessInfo.processInfo.thermalState.rawValue)") }
        nc.addObserver(forName: AVAudioSession.interruptionNotification, object: nil, queue: nil) { n in
            let ty = n.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt ?? 99, op = n.userInfo?[AVAudioSessionInterruptionOptionKey] as? UInt ?? 0
            let why = n.userInfo?[AVAudioSessionInterruptionReasonKey] as? UInt ?? 99
            StatusLog.add("trace probe audio interruption type=\(ty) options=\(op) reason=\(why) synthetic=\(n.userInfo?["vox"] != nil)")
        }
        nc.addObserver(forName: AVAudioSession.routeChangeNotification, object: nil, queue: nil) { n in
            let r = n.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt ?? 99
            let ins = AVAudioSession.sharedInstance().currentRoute.inputs.map { "\($0.portName)/\($0.selectedDataSource?.dataSourceName ?? "-")" }
            StatusLog.add("trace probe route change reason=\(r) inputs=\(ins)")
        }
        nc.addObserver(forName: AVAudioSession.mediaServicesWereResetNotification, object: nil, queue: nil) { _ in StatusLog.add("trace probe media services reset") }
        // VOX_MON=s: footprint, thermal state, recording / queue state every s seconds.
        if let s = env["VOX_MON"].flatMap(Double.init) {
            Task { @MainActor in
                var peak = 0.0
                while true {
                    var i = task_vm_info_data_t(); var c = mach_msg_type_number_t(MemoryLayout<task_vm_info_data_t>.size / MemoryLayout<integer_t>.size)
                    _ = withUnsafeMutablePointer(to: &i) { $0.withMemoryRebound(to: integer_t.self, capacity: Int(c)) { task_info(mach_task_self_, task_flavor_t(TASK_VM_INFO), $0, &c) } }
                    let fp = Double(i.phys_footprint) / 1048576; peak = max(peak, fp)
                    let m = Model.shared
                    StatusLog.add(String(format: "trace mon t=%d fp=%.0f peak=%.0f kpeak=%.0f avail=%d thermal=%d app=%d rec=%d active=%d parked=%d queued=%d prog=%.3f", Int(Date().timeIntervalSince(t0)), fp, peak, Double(i.ledger_phys_footprint_peak) / 1048576, Int(os_proc_available_memory() / 1048576), ProcessInfo.processInfo.thermalState.rawValue, UIApplication.shared.applicationState.rawValue, m.capture.recording ? 1 : 0, m.runner.activeJob != nil ? 1 : 0, m.runner.parked.count, m.runner.pending, m.runner.jobProgress))
                    try? await Task.sleep(nanoseconds: UInt64(s * 1e9))
                }
            }
        }
        // VOX_INTERRUPT=s: a synthetic "interruption began" (what a call or another app taking audio posts).
        after("VOX_INTERRUPT") { NotificationCenter.default.post(name: AVAudioSession.interruptionNotification, object: AVAudioSession.sharedInstance(), userInfo: [AVAudioSessionInterruptionTypeKey: AVAudioSession.InterruptionType.began.rawValue, "vox": 1]) }
        // VOX_ROUTE=s: a real route change: the built-in mic moves to another of its data sources (front / back / bottom).
        after("VOX_ROUTE") {
            let s = AVAudioSession.sharedInstance()
            guard let mic = s.availableInputs?.first(where: { $0.portType == .builtInMic }) else { StatusLog.add("trace probe route: no built-in mic"); return }
            let cur = s.currentRoute.inputs.first?.selectedDataSource?.dataSourceID
            let next = mic.dataSources?.first { $0.dataSourceID != cur }
            do { try s.setPreferredInput(mic); if let next { try mic.setPreferredDataSource(next) }; StatusLog.add("trace probe route: asked \(next?.dataSourceName ?? "none") of \(mic.dataSources?.map(\.dataSourceName) ?? [])") }
            catch { StatusLog.add("trace probe route failed: \(error)") }
        }
        // VOX_RECSTOP=s: tap Stop on the recording.
        after("VOX_RECSTOP") { if Model.shared.capture.recording { Model.shared.capture.toggleRecord() } else { StatusLog.add("trace probe recstop: not recording") } }
        // VOX_BGDL=e2b|speech: download that model into a scratch folder (Caches/bgdl-test, never the user's models) on
        // the background session, logging progress with the app state, to check it goes on with the screen locked.
        if let which = env["VOX_BGDL"] { Task.detached {
            let root = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0].appendingPathComponent("bgdl-test")
            if env["VOX_BGDL_KEEP"] == nil { try? FileManager.default.removeItem(at: root) }
            let m = which == "speech" ? ReaderModel.speech : ReaderModel.e2b, t0 = Date()
            let step = Counter10()
            StatusLog.add("trace bgdl start \(m.id)")
            do {
                try await DownloadResumer.shared.run("bgdl", onPause: { StatusLog.add("trace bgdl paused=\($0)") }) {
                    try await ModelStore(root: root).download(m) { d, t in
                        let pct = Int(d * 100 / max(1, t))
                        if step.pass(pct) { Task { @MainActor in StatusLog.add("trace bgdl \(pct)% \(d)/\(t) state=\(UIApplication.shared.applicationState.rawValue) t=\(Int(Date().timeIntervalSince(t0)))s") } }
                    }
                }
                await MainActor.run { StatusLog.add("trace bgdl done in \(Int(Date().timeIntervalSince(t0)))s state=\(UIApplication.shared.applicationState.rawValue)") }
            } catch { StatusLog.add("trace bgdl failed: \(error)") }
        } }
        // VOX_DLCANCEL=s: Delete the podcast item downloading now (its partial file goes with it).
        after("VOX_DLCANCEL") { let i = Model.shared.imports; StatusLog.add("trace probe delete download item \(i.dlId?.uuidString ?? "-") at \(i.dlBytes.map { "\($0.0)/\($0.1)" } ?? "-")"); i.removeCurrent() }
        // VOX_DLCANCEL_PCT=p: the same once it has passed p percent.
        if let p = env["VOX_DLCANCEL_PCT"].flatMap(Double.init) { Task { @MainActor in
            let i = Model.shared.imports
            @MainActor func pct() -> Double { i.dlBytes.map { $0.1 > 0 ? Double($0.0) * 100 / Double($0.1) : 0 } ?? 0 }
            while pct() < p { try? await Task.sleep(nanoseconds: 100_000_000) }
            StatusLog.add("trace probe delete download item at \(Int(pct())) %"); i.removeCurrent() } }
        // VOX_CLEARQ=s: Stop the running job and take every job off the queue (each stays in the library, unprocessed).
        after("VOX_CLEARQ") { let r = Model.shared.runner; Task { @MainActor in
            await r.syncQueue()
            // The waiting jobs first (the drain would move on to them after the stop), then the running one.
            for j in r.waiting where j.id != r.activeJob { r.unqueue(j) }
            r.stopProcessing()
            while r.activeJob != nil { try? await Task.sleep(nanoseconds: 500_000_000) }
            await r.syncQueue(); StatusLog.add("trace probe clear queue: \(r.waiting.count) left to remove"); for j in r.waiting { r.unqueue(j) } } }
        // VOX_RESUME=s: Resume every parked job.
        after("VOX_RESUME") { let r = Model.shared.runner; StatusLog.add("trace probe resume \(r.parked.count) parked"); for j in r.waiting where r.parked.contains(j.id) { r.resume(j) } }
        // VOX_LIBLOG=s: write every meeting's id, listed length and audio length to status.log (stop/resume checks).
        after("VOX_LIBLOG") { Task { @MainActor in for x in await Model.shared.library.all() { StatusLog.add("trace probe lib \(x.id.uuidString.prefix(8)) \(Int(x.seconds)) s audio \(x.audio.flatMap { AudioDecode.duration(JobQueue.audioDir.appendingPathComponent($0)) }.map { Int($0) } ?? -1) s lines \(x.lines.count) end \(Int(x.lines.last?.end ?? 0)) \(x.title.prefix(20))") } } }
        // VOX_DELETE=<id prefix>: delete the meetings whose id starts with it (removing test meetings from a real library).
        if let pre = env["VOX_DELETE"]?.uppercased(), pre.count >= 6 { Task { @MainActor in
            try? await Task.sleep(nanoseconds: 3_000_000_000)
            for x in await Model.shared.library.all() where x.id.uuidString.hasPrefix(pre) { StatusLog.add("trace probe delete \(x.id.uuidString.prefix(8))"); Model.shared.library.remove(x) } } }
        // VOX_PRIME=a.mp3,b.m4a: decode-vs-player offset of imported files (status.log). For each: decode length,
        // AVAudioPlayer length, measured priming, and burst onsets on both timelines (test files carry 50 ms tones
        // at 1/10/20/29 s, so aligned onsets must land on those times; raw onsets land priming later).
        if let spec = env["VOX_PRIME"] { Task { @MainActor in
            for name in spec.split(separator: ",") where !name.isEmpty {
                let url = JobQueue.audioDir.appendingPathComponent(String(name))
                guard let f = try? AVAudioFile(forReading: url) else { StatusLog.add("prime: \(name) unreadable"); continue }
                let rate = f.processingFormat.sampleRate
                let dec = Double(f.length) / rate
                let pr = AudioDecode.priming(url)
                let player = (try? AVAudioPlayer(contentsOf: url))?.duration ?? -1
                let raw = Self.burstOnsets(f).map { String(format: "%.3f", $0) }.joined(separator: "/")
                let al = Self.burstOnsets(url, aligned: true).map { String(format: "%.3f", $0) }.joined(separator: "/")
                StatusLog.add(String(format: "prime: %@ rate=%.0f decode=%.3f player=%.3f priming=%.5f ms=%.0f raw=[%@] aligned=[%@]",
                    String(name), rate, dec, player, pr, pr * 1000, raw, al))
            }
        } }
    }

    /// 50 ms tone-burst onsets of a file's 16 kHz mono stream: 10 ms blocks with RMS > 0.08 after ≥ 8 silent
    /// blocks. From the raw decode zero (AVAudioFile, the pre-fix timeline) or from the player-aligned stream
    /// the app now feeds the ASR — their difference is the priming the fix removes.
    private static func burstOnsets(_ source: Any, aligned: Bool = false) -> [Double] {
        var res: [Double] = [], block: [Float] = [], blockStart: Double = 0, quiet = 99
        func feed(_ c: [Float]) -> Bool {
            for x in c {
                block.append(x)
                if block.count == 160 {
                    var s: Float = 0
                    for y in block { s += y * y }
                    let loud = sqrt(s / 160) > 0.08
                    if loud, quiet >= 8 { res.append(blockStart) }
                    quiet = loud ? 0 : quiet + 1
                    blockStart += 0.01
                    block.removeAll(keepingCapacity: true)
                }
            }
            return res.count < 32
        }
        if aligned, let url = source as? URL {
            try? AudioDecode.stream(url) { c in feed(c) }
            return res
        }
        guard let f = source as? AVAudioFile else { return [] }
        let inFmt = f.processingFormat
        guard let o = AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: 16000, channels: 1, interleaved: false),
              let conv = AVAudioConverter(from: inFmt, to: o) else { return [] }
        while f.framePosition < f.length {
            guard let ib = AVAudioPCMBuffer(pcmFormat: inFmt, frameCapacity: 16384) else { break }
            do { try f.read(into: ib, frameCount: 16384) } catch { break }
            if ib.frameLength == 0 { break }
            let cap = AVAudioFrameCount(Double(ib.frameLength) * 16000 / inFmt.sampleRate) + 32
            guard let ob = AVAudioPCMBuffer(pcmFormat: o, frameCapacity: cap) else { break }
            try? conv.convert(ib, to: ob, then: .noDataNow)
            if ob.frameLength == 0 { break }
            if !feed(Array(UnsafeBufferPointer(start: ob.floatChannelData?[0], count: Int(ob.frameLength)))) { break }
        }
        return res
    }
}
#endif

/// DEV: lets a progress line through every 5 percent.
final class Counter10: @unchecked Sendable {
    private let l = NSLock(); private var last = -5
    func pass(_ pct: Int) -> Bool { l.lock(); defer { l.unlock() }; if pct >= last + 5 { last = pct; return true }; return false }
}
