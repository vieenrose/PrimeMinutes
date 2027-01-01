import SwiftUI
import os

/// The processing queue (Android foreground service + persistent queue): works through the queued recordings and
/// imports one at a time (ASR + diarization + reader), checkpoints them, parks a stopped or failed job, archives the
/// result. Also runs the live pipeline of a recording (`process(live:)`) on behalf of `CaptureController`.
@MainActor final class JobRunner: ObservableObject {
    let queue: JobQueue
    private let screen: MeetingScreen
    private let library: SessionLibrary
    private let downloads: ModelDownloads
    /// The recorder: its job is not for the queue yet, and a recording owns the screen.
    weak var capture: CaptureController?
    init(queue: JobQueue, screen: MeetingScreen, library: SessionLibrary, downloads: ModelDownloads) {
        self.queue = queue; self.screen = screen; self.library = library; self.downloads = downloads
    }
    private var recording: Bool { capture?.recording ?? false }
    private var recordingJob: UUID? { capture?.recordingJob }

    @Published var pending = 0
    @Published var waiting: [Job] = []
    @Published var activeJob: UUID? { didSet { RunMarker.set(RunMarker.job, activeJob != nil) } }
    /// The last launch died during a run or a recording: a dismissable notice says nothing was lost.
    @Published var recovered = RunMarker.interrupted
    /// The running job's step, 1…4 (`JobStage`).
    @Published private(set) var jobStage = 1
    private func advance(_ n: Int) { let next = JobStage.advance(jobStage, to: n); if next != jobStage { jobStage = next } }
    /// How far each unfinished job got, in percent: "paused at X%".
    @Published private(set) var reached = UserDefaults.standard.dictionary(forKey: "jobPercent") as? [String: Int] ?? [:]
    private func keepReached(_ d: [String: Int]) { reached = d; UserDefaults.standard.set(d, forKey: "jobPercent") }
    func syncQueue() async {
        waiting = await queue.all; pending = waiting.filter { MediaCheck.isWork(corrupt: $0.corrupt) }.count
        let ids = Set(waiting.map(\.id.uuidString)), kept = reached.filter { ids.contains($0.key) }
        if kept.count != reached.count { keepReached(kept) }
    }
    /// Android "stop (resumable)": the running job stops at the next chunk and stays queued, parked until resumed.
    @Published var parked: Set<UUID> = []
    func stopProcessing() { guard activeJob != nil else { return }; livePaused = false; stops.userStop(); gate.forgetRequest(); StopFlag.on = true; readerCancel?(); screen.status = L("stopping") }
    /// Cancels the running job's reader generation (Android ReaderLane.cancel): a Stop while the notes are written
    /// returns at once instead of letting the job finish and save.
    private var readerCancel: (() -> Void)?
    private let stops = QueueStops()
    @Published var hold = QueueHold()
    /// The queue is stopping because its window ended.
    var yielding: Bool { stops.windowOver }
    var cancelled: Bool { stops.cancelled }
    /// The background window is over: stop the queued job at its checkpoint; the next window or launch resumes it.
    func yieldToSystem() { windowEnded(cancel: false) }
    /// A start asked for before a Cancel must not undo it.
    func continuedEnded() { windowEnded(cancel: true); gate.forgetRequest(); BackgroundWork.schedule() }
    private func windowEnded(cancel: Bool) {
        // Between two jobs, or while one is being opened, the pass sees it before the next `process`.
        guard stops.windowEnded(cancel: cancel, draining: isDraining && liveJob == nil, hold: &hold) else { return }
        if activeJob != nil { StopFlag.on = true; readerCancel?() }
    }
    /// Asked when the app goes to the background and when a recording starts: the work that is not the recording's own stops
    /// at its checkpoint (`RecordingFirst`). Between two jobs the pass sees it before the next one.
    func protectRecording() {
        let stop = RecordingFirst.stop(recordingAway: recordingAway, active: activeJob != nil, live: liveJob != nil, own: liveJob != nil && liveJob == recordingJob)
        switch stop {
        case .none: return
        case .queued: stops.pauseStop()
        case .live: livePaused = true
        case .notes: readerAside?.set(true); StatusLog.add("trace reader waits, the recording runs in the background"); return
        }
        StatusLog.add("trace queue: \(stop) work pauses, a recording runs in the background")
        StopFlag.on = true; readerCancel?()
    }
    /// Holds the reader of the active run (`RecordingFirst.Stop.notes`).
    private var readerAside: ReaderAside?
    /// The recording's own run was stopped for the next recording: it goes back to the queue, not parked.
    private var livePaused = false
    /// A queued job that a drain would process.
    func hasWork() async -> Bool { await queue.first(excluding: parked.union(recordingJob.map { [$0] } ?? [])) != nil }
    /// PM-25: the battery or charger changed. Under 5 % unplugged the queued job stops at its checkpoint.
    /// Back on power, it starts again only where the app keeps running: in the background, in the window it asked for.
    func powerChanged() {
        if Power.mustPause { if activeJob != nil && liveJob == nil { batteryPause(); stops.pauseStop(); StopFlag.on = true; readerCancel?() } }
        else if hold.charged() {
            screen.status = QueueHold.charged(status: screen.status, battery: L("queue_paused_battery"))
            if ModelsReadyRun.shared.mayDrain { startByItself() }
        }
    }
    func resume(_ j: Job) { guard j.corrupt != true else { return }; parked.remove(j.id); failed[j.id] = nil; startQueue() }
    /// The queue bar's "Process all": stopped (parked) jobs are released, then the queue drains (no relaunch needed).
    func processAll() {
        let p = QueueResume.plan(waiting: waiting.map { ($0.id, $0.download != nil || $0.corrupt == true) }, parked: parked, failed: Set(failed.keys))
        parked.subtract(p.unpark); startQueue()
    }
    /// Jobs whose last run failed → their error, shown on the queue row with Retry.
    @Published var failed: [UUID: String] = [:]
    /// Delete a corrupt item: off the queue, and its file too unless a saved meeting plays it.
    func discard(_ j: Job) {
        guard j.id != activeJob else { return }
        failed[j.id] = nil; parked.remove(j.id)
        Task {
            await queue.remove(j.id); Checkpoint.remove(j.id)
            if !(await library.all()).contains(where: { $0.id == j.id }) { try? FileManager.default.removeItem(at: JobQueue.url(j)) }
            await syncQueue()
        }
    }
    func processNext(_ j: Job) { guard j.id != activeJob, j.corrupt != true else { return }; Task { await queue.promote(j.id); await syncQueue(); startQueue() } }
    /// Every start the user asks for (Process now / all, Resume): with models missing, the size prompt first.
    private func startQueue() {
        QueueStart.start(blocked: downloads.blocksProcessing, ask: downloads.gated) { [weak self] in self?.drain() }
    }
    func unqueue(_ j: Job) { guard j.id != activeJob else { return }; failed[j.id] = nil
        if j.download != nil { Model.shared.imports.remove(j); return }   // not downloaded yet: its download stops, its partial file goes
        Task {
        await queue.remove(j.id); resummarized[j.id] = nil
        // Android: removing from the queue keeps the recording in the library, so it can be transcribed later. What a
        // paused run had transcribed goes with it (#143).
        let url = JobQueue.url(j), audio = FileManager.default.fileExists(atPath: url.path)
        let current = await library.all().first { $0.id == j.id }
        let full = Checkpoint.load(j.id)
        let kept = await QueueRemoval.keep(existing: current?.lines, full: full, partial: Checkpoint.loadPartial(j.id)?.lines, save: { done in
            guard audio || !done.isEmpty else { return }
            let lines = TextConv().utterances(done)
            var s: Session
            if let current { s = current; s.lines = lines }
            else {
                s = Session(title: j.title ?? lines.first.map { String($0.text.prefix(20)) } ?? L("meeting"), summary: "", seconds: AudioDecode.duration(url) ?? 0, lines: lines, notes: [])
                s.id = j.id; s.date = j.date; s.audio = j.audio; s.captureStart = j.captureStart; s.bookmarks = j.bookmarks
            }
            // The whole recording was transcribed and holds no speech: as a finished run says it.
            if full != nil && !SpeechCheck.hasSpeech(lines.map(\.text)) { s.summary = L("status_no_speech") }
            try await library.store.save(s); await library.refresh()
            if !lines.isEmpty { LibraryIndexer.shared.request(s); VoiceStore.shared.request(s.id) }
        }, drop: { Checkpoint.remove(j.id) })
        if !kept { await queue.add(j); screen.status = L("session_save_failed") }
        await syncQueue()
    } }
    private func archive(lines: [Utterance], notes: [Note], title: String, summary: String, seconds: Double, job: Job? = nil, marks: [Double] = []) async {
        // No speech: still a library entry with its audio (Android keeps the entry, status_no_speech), never a silent drop.
        // Only fillers or noise tags count as no speech too (SpeechCheck): no "no notes" summary, its own status.
        let silent = !SpeechCheck.hasSpeech(lines.map(\.text))
        let summary = silent && (summary.isEmpty || summary == L("summary_no_notes")) ? L("status_no_speech") : summary
        if silent && !recording { screen.status = L("status_no_speech") }
        let fallback = lines.first.map { String($0.text.prefix(20)) } ?? L("meeting")
        var s = Session(title: silent ? L("status_no_speech") : title.isEmpty ? fallback : title, summary: summary, seconds: seconds, lines: lines, notes: silent ? [] : notes)
        if let job { s.id = job.id; s.date = job.date; s.audio = job.audio; s.captureStart = job.captureStart; if let t = job.title, !t.isEmpty { s.title = t } }
        let marked = marks.isEmpty ? job?.bookmarks ?? [] : marks
        if !marked.isEmpty { s.bookmarks = marked }
        if !summary.isEmpty && !silent { s.reader = Prefs.readerId }
        let old = resummarized.removeValue(forKey: s.id)
        // Names confirmed on the live screen during this run (Android: what the screen's speakerNames holds is what
        // persists after a run, through its edit journal). They are the user's answer, so a re-run's carried names
        // only fill a run that has none — exactly Android's carry rule (`if (s.speakerNames.isEmpty() && …)`).
        let live = screen.names, liveNamed = LiveNames.stored(live)
        // Re-summarize keeps the transcript: the stored one, read NOW — lines, speaker names or a title the user
        // edited while the reader ran were overwritten by the snapshot taken at the tap.
        if let old {
            let cur = await library.all().first { $0.id == s.id } ?? old
            s.lines = cur.lines; s.speakerNames = cur.speakerNames; s.speakerPeople = cur.speakerPeople; s.linesUserEdited = cur.linesUserEdited; s.bookmarks = cur.bookmarks
            if cur.title != old.title { s.title = cur.title }
        } else if liveNamed.isEmpty, job != nil, let prev = await library.all().first(where: { $0.id == s.id }), prev.speakerNames?.isEmpty == false, !prev.lines.isEmpty, !lines.isEmpty {
            // A re-transcribe renumbers the speakers: the names (and person links) follow the new speakers that cover
            // the same speech (SpeakerCarryOver, Android SessionReducer carry).
            let old = Dictionary(uniqueKeysWithValues: (prev.speakerNames ?? [:]).compactMap { k, v in Int(k).map { ($0, SpeakerLink(name: v, person: prev.speakerPeople?[k])) } })
            let kept = SpeakerCarryOver.carry(SpeakerCarryOver.turns(prev.lines), old, SpeakerCarryOver.turns(lines))
            PeopleStore.apply(kept, to: &s)
            if !kept.isEmpty { StatusLog.add("people: \(kept.count) speaker names kept by the re-run") }
        }
        // A title the user typed (before the run or while it ran) survives every run (TitleEdit).
        if job != nil, let stored = await library.all().first(where: { $0.id == s.id }) {
            let t = TitleEdit.merged(run: s.title, stored: stored.title, storedUserSet: stored.titleUserSet); s.title = t.title; s.titleUserSet = t.userSet
        }
        // The live names land in the meeting over what it had (a clear stays cleared; SessionView writes them the same
        // way for a finished meeting), so the saved meeting shows what the live rows showed.
        if !liveNamed.isEmpty {
            PeopleStore.apply(LiveNames.overlaid(PeopleStore.links(s), live), to: &s)
            StatusLog.add("people: \(liveNamed.count) speaker names from the live screen")
        }
        do { try await library.store.save(s) } catch { screen.status = L("session_save_failed"); Notifier.failed(s.title); return }   // Android: never claim success on a failed save
        NotificationCenter.default.post(name: .voxSessionSaved, object: s, userInfo: old.map { ["undo": $0] })
        await library.refresh(); await syncQueue()
        LibraryIndexer.shared.request(s)
        VoiceStore.shared.request(s.id)   // voice vectors (only when recognition is on)
        Notifier.done(s.title)
    }

    private func corrupt(_ job: Job) async {
        await queue.markCorrupt(job.id); await syncQueue()
        screen.status = L("queue_corrupt"); StatusLog.add("trace queue: \(job.id) cannot be decoded")
        Notifier.failed(job.title ?? L("meeting"))
    }

    /// Not one packet could be read: once is a failed run (the drain parks it with a Retry), twice is corrupt.
    private func firstReadFailed(_ job: Job) async {
        if await queue.openFailed(job.id) { await corrupt(job) } else { screen.status = L("queue_open_failed") }
    }

    // MARK: live recording (driven by CaptureController)
    /// The recording being fed straight into `process` (ASR + diarization + reader live); the queue waits for it.
    private(set) var liveJob: UUID?
    func beginLive(_ id: UUID) { liveJob = id; activeJob = id }
    /// The live run is over: a stopped one is parked for Resume, a failed one (still queued) parked with its error.
    func settleLive(_ id: UUID) async {
        let queued = await queue.contains(id)   // before the reasons are read: one may come in meanwhile
        defer { livePaused = false; StopFlag.on = false }
        switch RecordingFirst.ended(queued: queued, paused: livePaused, stopped: StopFlag.on) {
        case .saved: if StopFlag.on, !livePaused, !recording, screen.status == L("stopping") { screen.status = "" }
        case .kept: hold.recordingEnded(id)
        case .parked: parked.insert(id); screen.status = L("status_stopped")
        case .failed: parked.insert(id); failed[id] = screen.status
        }
    }
    func endLive() async {
        liveJob = nil; activeJob = nil
        await recordingEnded()   // whatever was queued meanwhile
    }
    /// Listed even when nothing starts; a Cancel does not hold it.
    func recordingSaved(_ job: UUID) async { hold.recordingEnded(job); await syncQueue() }
    /// A recording is over, `job` when it waits in the queue. Not a start of the whole queue: a Cancel still holds the other
    /// meetings, and in the background nothing starts outside a window (the disk was full, or the Stop link was used).
    func recordingEnded(_ job: UUID? = nil) async {
        if let job { await recordingSaved(job) } else { await syncQueue() }
        if ModelsReadyRun.shared.mayDrain { startByItself(); return }
        if screen.status == L("stopping") { screen.status = L(hold.keptStatus) }
        BackgroundWork.schedule()
    }

    /// Transcribe + read a source of 16 kHz mono chunks (a file, the bundled sample). `feed` pushes chunks until done or false.
    func process(seconds: Double, job: Job? = nil, skipper: SilenceSkipper? = nil, resume: Checkpoint.Partial? = nil, offset: Double = 0, enroll: SeamEnrollment? = nil, live: Bool = false, marks: BookmarkSet? = nil, feed: @escaping @Sendable (([Float]) -> Bool) throws -> Void) async {
        screen.status = L("loading_models"); screen.clear(); StopFlag.on = false; jobStage = 1
        // A job starting mid-answer cancels Ask: the pipeline wins (Android AskEngine). Its engine stays loaded but idle.
        if AskEngine.shared.phase.working { AskEngine.shared.cancel() }
        let marks = marks ?? BookmarkSet(job?.bookmarks ?? []), runGuard = RunReports()
        await Task.detached {
            let cached = resume != nil ? nil : job.flatMap { Checkpoint.load($0.id) }   // transcript done by an earlier attempt: only the reader is left
            let eng: NemoEngine?
            if cached != nil { eng = nil } else {
                switch await SpeechLoad.run(download: { await self.downloads.downloadSpeech() }, stopped: { StopFlag.on }, load: { ModelDownloads.nemoEngine() }) {
                case .loaded(let e): eng = e
                case .failed: await MainActor.run { self.screen.status = L("load_failed") }; return
                case .stopped: StatusLog.add("trace stop: before the speech model was loaded"); return   // `drainPass` parks or keeps the job
                }
            }
            let rm = Prefs.readerForLoad()
            // Prime6 v2 is the only summarizer, from the 6 GB class (owner decision 2026-12-20, no smaller fallback): below it the
            // meeting is transcribed only — nothing is downloaded nor loaded, a no-op session stands in for the lane.
            let summarize = Prefs.summarizerSupported
            // Like Android: the notes model downloads on first use. The prefetch's transfer is joined, not waited for: this run
            // shows its progress, and Cancel on the card leaves it running.
            switch await NotesDownload.run(missing: {
                guard summarize, Dev.env["VOX_READER_DIR"] == nil else { return false }
                return !(await self.downloads.store.isComplete(rm))
            }, stopped: { StopFlag.on }, fetch: {
                try await self.downloads.fetchForRun(rm)
            }) {
            case .ready: break
            case .failed(let error): await MainActor.run { self.screen.status = L("download_failed", (error as? ModelStoreError)?.description ?? error.localizedDescription) }; return
            case .stopped: StatusLog.add("trace stop: before the notes model was loaded"); return
            }
            // On the few seconds after a background download, the transcript only (ModelsReadyRun): the job yields once it is saved.
            // So does a recording whose app left before the summary model was loaded: loading it takes several cores, and the
            // transcription cannot wait for the app to come back. The queue writes the summary afterwards.
            let away: @Sendable () async -> Bool = { await MainActor.run { live && summarize && (self.hold.away || self.appState == .background) } }
            var transcriptOnly = await MainActor.run { summarize && job != nil && !live && ModelsReadyRun.shared.transcribesOnly }
            if transcriptOnly && cached != nil { await MainActor.run { self.yieldToSystem() }; return }
            let complete = summarize ? await self.downloads.store.isComplete(rm) : false
            let stored = complete ? await self.downloads.store.dir(rm).path : nil
            let readerDir = Dev.env["VOX_READER_DIR"].map { $0.hasPrefix("/") ? $0 : NSHomeDirectory() + "/" + $0 } ?? stored
            guard readerDir != nil || !summarize else { await MainActor.run { self.screen.status = L("load_failed") }; return }
            // A hot or nearly empty phone reads on two threads (fixed at load: the engine has no way to change them later).
            let threads = await MainActor.run { () -> Int in if case .run(let n) = Power.action(threads: Prefs.effectiveThreads) { return n }; return 2 }
            if StopFlag.on { StatusLog.add("trace stop: before the notes model was loaded"); return }
            if await away() { transcriptOnly = true }
            var r: (llm: ReaderLlm, systemPrompt: String, real: Bool) = summarize && !transcriptOnly ? ReaderFactory.make(dir: readerDir, model: rm, threads: threads) : (NoSummaryLlm(), "", false)
            if StopFlag.on { StatusLog.add("trace stop: the notes model was just loaded"); return }
            if !transcriptOnly, await away() { transcriptOnly = true; r = (NoSummaryLlm(), "", false) }
            if live && transcriptOnly { StatusLog.add("trace recording in the background: transcript only, the summary is left for the queue") }
            let agentUi = self.screen.agent
            guard let onePassLlm = r.llm as? OnePassLlm else {
                await MainActor.run { self.screen.status = L("reader_error", "one-pass session required") }; return
            }
            let lowRam = ReaderGate.readsAfterTranscription(physical: ProcessInfo.processInfo.physicalMemory, liveMinPhysical: rm.liveMinPhysicalBytes)
            let entryPath: JobProgressAllocator.EntryPath = cached != nil ? .resummarize : (live ? .postStopLive : (lowRam ? .importLowRam : .importNormal))
            let isPrime8 = rm.card.mode == .brief
            let runStartedAt = Date()
            let allocator = await MainActor.run { JobProgressAllocator(entryPath: entryPath, isPrime8: isPrime8) }
            let isResummarize = cached != nil
            var existingSession: Session? = nil
            if isResummarize, let jobId = job?.id {
                if let r = await MainActor.run(body: { self.resummarized[jobId] }) {
                    existingSession = r
                } else {
                    existingSession = await self.library.all().first { $0.id == jobId }
                }
            }
            let existingToBackup = existingSession
            await MainActor.run {
                if isResummarize, let existing = existingToBackup, !existing.summary.isEmpty {
                    agentUi.beginResummarize(summary: existing.summary, title: existing.title)
                } else {
                    agentUi.reset()
                }
                agentUi.apply(.runStarted(isPrime8: isPrime8))
            }
            let conv = TextConv(), s2t = TextConv(.traditional)
            let isSimplified = AppLanguage.current.script == .simplified
            let aside = ReaderAside()
            let onePass = OnePassLane(llm: onePassLlm, card: rm.card, expectedSeconds: live ? nil : Int(seconds), events: { e in
                Task { @MainActor in
                    guard !runGuard.finished else { return }
                    agentUi.apply(e)
                    switch e {
                    case .phase(let p, let part, let total, _, _, _, _):
                        switch p {
                        case .structuring: self.advance(2)
                        case .writingSummary: self.advance(3)
                        case .generatingTitle, .finalizing: self.advance(4)
                        default: break
                        }
                        // Counted before the guard: a recording on the screen hides the text, not the work done.
                        if p == .generatingTitle { self.jobProgress = allocator.updateTitle(fraction: 0.2) }
                        if p == .finalizing { self.jobProgress = allocator.markFinalizing() }
                        guard JobReport.paints(live: live, recording: self.recording) else { return }
                        let pct = Int((self.jobProgress * 100).rounded())
                        switch p {
                        case .structuring:
                            self.screen.progress(L("top_status_structuring", pct))
                        case .writingSummary:
                            if isPrime8 { self.screen.progress(L("top_status_writing_brief", pct)) }
                            else if total > 1 { self.screen.progress(L("top_status_writing_part", part, total, pct)) }
                            else { self.screen.progress(L("top_status_writing_single", pct)) }
                        case .generatingTitle:
                            self.screen.progress(L("top_status_generating_title", pct))
                        case .finalizing:
                            self.screen.progress(L("top_status_finalizing"))
                        default: break
                        }
                    case .streamUpdate(let part, _, _, let decodedChars):
                        self.advance(3)
                        self.jobProgress = allocator.updateDecode(partIndex: part, decodedChars: decodedChars)
                        guard live || !self.recording else { return }
                        let pct = Int((self.jobProgress * 100).rounded())
                        if isPrime8 { self.screen.progress(L("top_status_writing_brief", pct)) }
                        else if agentUi.totalPartsEst > 1 { self.screen.progress(L("top_status_writing_part", part, agentUi.totalPartsEst, pct)) }
                        else { self.screen.progress(L("top_status_writing_single", pct)) }
                    case .titleReady:
                        self.advance(4)
                        self.jobProgress = allocator.updateTitle(fraction: 1.0)
                    default: break
                    }
                }
            }, sanitizerFactory: {
                SummaryStreamSanitizer(
                    resolveSpeakers: { $0 },
                    convertToSimplified: isSimplified ? { conv.text($0) } : nil,
                    stopToken: rm.card.template.end
                )
            }, postProcessPart: isSimplified ? { conv.text($0) } : { $0 })
            onePass.bookmarks = { marks.times }
            onePass.hold = { aside.wait() }
            let llm = r.llm; await MainActor.run { self.readerCancel = { llm.cancel(); aside.end() } }   // aside.end() wakes a worker blocked in aside.wait()
            do { try onePass.start() } catch {
                if !StopFlag.on { Prefs.reportReadFailure() }
                await MainActor.run {
                    runGuard.finished = true
                    if let backup = agentUi.rollbackResummarize() {
                        self.screen.summary = backup.summary
                        self.screen.title = backup.title
                    }
                    if StopFlag.on { agentUi.apply(.phase(.cancelled)); return }   // cancelled, not broken
                    agentUi.failureReason = "\(error)"
                    agentUi.apply(.phase(.failed))
                    if live || !self.recording { self.screen.status = L("reader_error", "\(error)") }
                }
                return
            }
            if summarize && !transcriptOnly { Storage.reclaimReplaced() }   // the chosen model loads: a model it replaced (kept during a migration) can go
            // Only 3 GB phones cannot hold ASR + diarizer + E2B at once; a model with its own live gate (Prime6) adds it.
            // The v6 prompt and training data are Traditional Chinese: convert Simplified transcripts before feeding
            // the model (`s2t`); the minutes go back to the user's script via `conv` at the end.
            func readerLine(_ u: Utterance) -> Line? {
                guard let t = s2t.utterances([u]).first else { return nil }
                return ReaderProtocol.toLine(start: t.start, speaker: t.speaker, text: t.text)
            }
            if lowRam && cached == nil {
                await MainActor.run { agentUi.apply(.phase(.deferredLowRam, readerDeferred: true)) }
            }
            let worker = ReaderWorker(onePass, paused: lowRam && cached == nil, aside: aside)
            defer { llm.cancel(); worker.stop() }   // in that order: a line in progress ends at once
            if live { await MainActor.run { self.readerAside = aside; self.protectRecording() } }   // the app may have left while the models loaded
            let sk = skipper ?? SilenceSkipper()   // nothing skipped → identity
            // Resume: the saved prefix goes to the reader first; fresh lines are mapped to original-audio time (offset + skipped
            // silence) and stitched onto it, so the reader sees original times and nothing is restored twice.
            let prior = resume?.lines ?? [], seam = resume?.seam ?? 0
            let en = enroll ?? .none(offset)
            func full(_ fresh: [Utterance], stable: Int) -> ([Utterance], Int) {
                SeamStitcher.stitch(prior, seam: seam, sk.restore(fresh).map { var u = $0; (u.start, u.end) = en.toOriginal(u.start, u.end); return u }, stable: stable)
            }
            var kept: [Utterance] = prior, snapshot: [Utterance] = prior, offered = 0, frozen: [Utterance] = [], savedAt = 0.0
            var fedUntil = prior.last?.end ?? -1   // end of the last line handed to the reader: finish() feeds what follows
            if resume != nil { for u in prior { if let l = readerLine(u) { worker.offer(l) } }; offered = prior.count; StatusLog.add("trace resume at \(Int(seam)) s, \(prior.count) utterances kept") }
            // Name and keyword alerts (#53): a live recording reads each snapshot's settled lines; the final pass never alerts.
            let watch = live ? KeywordAlerts.watch(run: job?.id.uuidString ?? UUID().uuidString) : nil
            do {
                if cached == nil && !live && !lowRam {
                await MainActor.run { agentUi.apply(.phase(.transcribing)) }
            }
            if cached == nil, let eng { try feed { chunk in
                    if StopFlag.on { return false }
                    _ = Stage.watchdog; Stage.set("push")
                    if !eng.push(chunk) { StatusLog.add("trace push failed at \(Int(eng.fedSeconds)) s") }
                    let (fresh, tail) = eng.live(); frozen += fresh   // the engine returns only the newly frozen lines
                    let (all, stable) = full(frozen + tail, stable: frozen.count); kept = Array(all.prefix(stable))
                    watch?.onSnapshot(all, stable: stable, captureOver: false)
                    let edge = all.last?.end ?? 0; snapshot = all.filter { $0.end <= edge - 10 }   // resume point: everything clear of the live edge
                    for u in kept.dropFirst(offered) { if let l = readerLine(u) { worker.offer(l) }; fedUntil = max(fedUntil, u.end) }
                    offered = max(offered, kept.count)
                    let fed = eng.fedSeconds
                    // Every minute, the same resume point a Stop leaves: a kill (swipe-away, jetsam) then resumes after it
                    // instead of transcribing the whole file again.
                    if let job, fed - savedAt >= 60, snapshot.count > prior.count, let last = snapshot.last {
                        Checkpoint.savePartial(.init(lines: snapshot, seam: last.end), job.id); savedAt = fed
                    }
                    Task { @MainActor in
                        let done = max(0, fed - en.length) + offset
                        // A recording started while this queued job runs owns the screen (it streams its own lines):
                        // the job keeps going and archives, it just stops painting over it. Its progress is still
                        // counted: iOS ends a continued task that shows none.
                        runGuard.tell { JobReport.transcribed(live: live, recording: self.recording, count: {
                            self.jobProgress = allocator.updateAsr(fraction: min(1, done / max(seconds, 1)))
                        }, paint: {
                            self.screen.lines = conv.utterances(all)
                            if !live { self.screen.progress(L("transcribing_s", Int(done), Int(seconds))) }
                            else if self.recording { self.screen.progress(L("recording_s", Int(fed))) }
                        }) }
                    }
                    Stage.set("idle")
                    return true
                } }
            } catch {
                watch?.close()
                if error is AudioDecode.Undecodable, let job { await self.firstReadFailed(job) }
                else if !StopFlag.on { await MainActor.run { self.screen.status = L("audio_error", error.localizedDescription) } }
                return
            }
            if cached == nil, !live, let job { await self.queue.opened(job.id) }
            watch?.close()   // the capture is over: everything after (the engine's final re-attribution) alerts nothing
            // Stopped before the end: keep the frozen prefix (the tail is re-attributed) so Resume continues from there (Android saveProgress).
            if StopFlag.on {
                // A file run has no live lines (diarization settles at finish): close the engine on what was fed, and drop the
                // last line, cut mid-sentence by the stop.
                if snapshot.count <= prior.count, let eng, let f = eng.finish(), !f.isEmpty { snapshot = Array(full(f, stable: f.count).0.dropLast()) }
                StatusLog.add("trace stop: \(snapshot.count) utterances kept for resume"); if let job, cached == nil, let last = snapshot.last { Checkpoint.savePartial(.init(lines: snapshot, seam: last.end), job.id) }; return }
            Stage.set("finish")
            let final: [Utterance]
            if let cached {
                final = cached; StatusLog.add("trace transcript restored from checkpoint, \(cached.count) utterances")
                if SpeechCheck.hasSpeech(cached.map(\.text)) { for u in cached { if let l = readerLine(u) { worker.offer(l) } } }
            } else {
                let fresh = eng?.finish() ?? []
                final = full(fresh, stable: fresh.count).0
                // The live view only ever fed frozen lines: the last segment and the settle window are in the
                // final transcript only, and the meeting's closing decisions with them (Android: ReaderLane.finish).
                var tail = 0
                if SpeechCheck.hasSpeech(final.map(\.text)) { for u in final where u.start >= fedUntil - 0.01 { if let l = readerLine(u) { worker.offer(l); tail += 1 } } }
                StatusLog.add("trace finish: \(tail) closing lines to the reader")
                if let job { Checkpoint.save(final, job.id) }
                if transcriptOnly { StatusLog.add("trace models ready attempt: transcript saved, the summary is left for later"); await MainActor.run { if live { if !StopFlag.on { self.livePaused = true } } else { self.yieldToSystem() } }; return }
                if live, summarize, await MainActor.run(body: {
                    guard self.hold.away || self.appState == .background else { return false }
                    if !StopFlag.on { self.livePaused = true }
                    return true
                }) { StatusLog.add("trace app away at finish: the summary is left for the queue"); return }
                if lowRam { eng?.close(); StatusLog.add("trace models freed, reader starts (\(os_proc_available_memory() / 1_048_576) MB free)"); worker.resume() }
            }
            // The notes phase shows the whole transcript: a file run paints no live lines (diarization settles at
            // finish) and a checkpointed/resumed run skips the feed entirely, so without this the transcript pane
            // would sit on "listening" until the summary is written.
            let shown = conv.utterances(final)
            await MainActor.run { self.jobStage = max(self.jobStage, 2) }
            await MainActor.run { guard live || !self.recording else { return }; self.screen.lines = shown }
            // No speech (silence, fillers, noise tags): the AI notes model is not run on it (Android SpeechCheck).
            let silent = !SpeechCheck.hasSpeech(final.map(\.text))
            if silent { llm.cancel(); worker.stop(); StatusLog.add("trace no speech: AI notes model not run") }
            else { worker.drain { d, t in Task { @MainActor in guard !runGuard.finished else { return }; self.jobProgress = allocator.updatePrefill(fraction: Double(d) / Double(max(t, 1))); agentUi.apply(.phase(.prefilling, part: 1, totalPartsEst: max(1, onePass.estimatedParts))); guard live || !self.recording else { return }; let pct = Int((self.jobProgress * 100).rounded()); self.screen.progress(L("top_status_prefilling", pct)) } } }
            // Stopped while reading: no title, prose or archive; the complete transcript checkpoint stays, so Resume
            // runs the reader alone (ResumePlan.readerOnly). Its session is cancelled and dropped with this run.
            func stoppedReading() async -> Bool {
                guard StopFlag.on else { return false }
                StatusLog.add("trace stop while reading: transcript kept, the reader reruns on resume")
                await MainActor.run {
                    runGuard.finished = true
                    if let backup = agentUi.rollbackResummarize() {
                        self.screen.summary = backup.summary
                        self.screen.title = backup.title
                    }
                    agentUi.apply(.phase(.cancelled))
                }
                return true
            }
            if await stoppedReading() { return }
            var readError = worker.failure
            var onePassOut: OnePassResult? = nil
            if readError == nil && !silent && summarize {
                let totalChars = final.reduce(0) { $0 + $1.text.count }
                let estParts = JobProgressAllocator.estimateParts(totalTokens: max(1, max(totalChars / 2, onePassLlm.seqLength)), partBudget: max(1, onePass.partLimit))
                onePass.estimatedParts = estParts
                await MainActor.run { allocator.updateEstimatedParts(estParts) }
                do { onePassOut = try onePass.finish(); StatusLog.add("trace one-pass: \(onePassOut!.parts) part(s), \(onePass.dropped) stale line(s) dropped") }
                catch { readError = error; StatusLog.add("trace reader.finish error: \(error)") }
            }
            if await stoppedReading() { return }
            let t = readError == nil ? onePassOut?.title : nil
            let prose = readError == nil ? onePassOut.flatMap { $0.minutes.isEmpty ? nil : $0.minutes } : nil
            // ZhTidy + cross-section dedup after post-processing (Gate A unaffected), OpenCC, then TW lexicon + 「」 quotes (item 243/245).
            let polishTw: (String) -> String = { s in isSimplified ? s : MinutesTidy.quotes(MinutesTidy.twLexicon(s)) }
            let fl = conv.utterances(final)
            let ft = polishTw(conv.text(t.map { ZhTidy.title($0, minutes: prose ?? "") } ?? ""))
            let fp = prose.map { polishTw(conv.text(MinutesTidy.dedup(ZhTidy.prose($0)))) } ?? ""
            let summaryText = !summarize ? "" : fp.isEmpty && !fl.isEmpty && readError == nil ? L("summary_no_notes") : fp
            let why = readError.map { String(String(describing: $0).split(separator: "\n").first ?? "").prefix(120) }
            let (finalTitle, finalSummary): (String, String) = await MainActor.run {
                runGuard.finished = true
                var resTitle = ft
                var resSummary = summaryText
                if why != nil, let backup = agentUi.rollbackResummarize() {
                    resSummary = backup.summary
                    resTitle = backup.title
                }
                guard live || !self.recording else { return (resTitle, resSummary) }
                self.screen.lines = fl; self.screen.notes = []; self.screen.title = resTitle; self.screen.summary = resSummary
                let ns = Set(fl.map(\.speaker)).count
                self.screen.status = !summarize ? L("summary_unsupported") : why.map { L("summary_failed") + " [\($0)]" } ?? (ns > 1 ? L("status_transcript_lines_speakers", fl.count, ns) : L(fl.count == 1 ? "status_transcript_lines_one" : "status_transcript_lines", fl.count))
                self.screen.agent.apply(.state(.done, notes: 0))
                return (resTitle, resSummary)
            }
            await self.archive(lines: fl, notes: [], title: finalTitle, summary: finalSummary, seconds: live ? (eng?.fedSeconds ?? 0) : seconds, job: job, marks: marks.times)
            let partsCount = onePassOut?.parts ?? 1
            await MainActor.run {
                self.jobProgress = 1.0
                let elapsedMs = Int(Date().timeIntervalSince(runStartedAt) * 1000)
                if let why {
                    agentUi.apply(.phase(.failed))
                    agentUi.failureReason = String(why)
                } else if silent || !summarize {
                    agentUi.apply(.phase(.idle))
                } else {
                    agentUi.apply(.runCompleted(elapsedMs: elapsedMs, partsCount: partsCount, modelLabel: rm.card.name, isPrime8: isPrime8))
                }
            }
            if let job { Checkpoint.remove(job.id); await self.queue.remove(job.id) }
            Stage.set("idle")
        }.value
        runGuard.finished = true   // whichever way it ended
        readerCancel = nil; readerAside = nil
    }

    /// DEV (VOX_AUTORUN): the bundled sample through the whole pipeline, not queued.
    func runSample() {
        guard let pcm = loadWav(Bundle.main.path(forResource: "sample", ofType: "wav") ?? "\(Dev.env["VOX_BASE"] ?? "")/clips/diar_ref_2spk_123s.wav") else { screen.status = L("sample_missing"); return }
        Task { await process(seconds: Double(pcm.count) / 16000) { sink in
            for s in stride(from: 0, to: pcm.count, by: 16000) { if !sink(Array(pcm[s..<min(pcm.count, s + 16000)])) { return } }
        } }
    }

    // MARK: processing queue
    private let gate = DrainGate { JobRunner.appState.front }
    private var continuedAsk = ContinuedAsk()
    /// Sessions being re-summarized, as they were: names carried over, and Android's "New summary ready · Undo".
    private var resummarized: [UUID: Session] = [:]
    /// Android re-transcribe / re-summarize: re-queues the session's saved audio under the same id (summarize reuses the stored transcript, so only the reader runs).
    func rerun(_ s: Session, transcribe: Bool) {
        guard let a = s.audio else { StatusLog.add("trace rerun: no audio"); return }
        var j = Job(id: s.id, date: s.date, audio: a, title: s.titleUserSet == true ? s.title : RerunTitle.kept(s.title, placeholders: [L("meeting"), L("status_no_speech")], firstLine: s.lines.first?.text))
        j.captureStart = s.captureStart; j.bookmarks = s.bookmarks
        guard FileManager.default.fileExists(atPath: JobQueue.url(j).path) else { StatusLog.add("trace rerun: audio file missing"); return }
        Task { guard !(await queue.contains(s.id)) else { return }   // already queued (double tap): one row, one run
        if transcribe { Checkpoint.remove(s.id); resummarized[s.id] = nil } else { Checkpoint.save(s.lines, s.id); resummarized[s.id] = s }
        screen.status = L("status_starting")   // Android: shown until the first model line
        await queue.add(j); await syncQueue(); drain() }
    }
    /// The queue is being worked through (the background task lasts as long).
    var isDraining: Bool { gate.running }
    /// Returns once the running job has stopped or the queue is done (`DrainGate.passEnd`).
    func passEnd() async { await gate.passEnd() }
    /// The running job's progress, 0…1: transcription up to 0.8, then the reading.
    @Published var jobProgress = 0.0 {
        didSet {
            let p = Int((jobProgress * 100).rounded())
            guard p > 0, let id = activeJob?.uuidString, reached[id] != p else { return }
            var d = reached; d[id] = p; keepReached(d)
        }
    }
    func wentAway() { hold.wentAway(); protectRecording() }
    /// Jobs the system stopped in the background go on.
    func cameToFront() { hold.cameToFront(); readerAside?.set(false); startByItself() }
    /// Processes every queued job in order (also at launch: recordings cut short by a kill are picked up here). The recording's
    /// own run comes first; `endLive` starts the queue after it.
    func begin() {
        guard liveJob == nil else { return }
        gate.start(pass: { [weak self] in await self?.drainPass() ?? false }, finished: { [weak self] in
            self?.stops.reset()
            UIApplication.shared.isIdleTimerDisabled = self?.capture?.recording == true
        })
    }
    /// One run through the queue; true when it stopped because the system took the background time back.
    private func drainPass() async -> Bool {
        guard liveJob == nil else { return false }
        continuedAsk.reset()
        UIApplication.shared.isIdleTimerDisabled = true   // iOS suspends a locked app: stay awake while the queue works (Android: wake lock)
        return await stops.pass(self)
    }
}

/// The queue's steps; `QueueStops.pass` decides what runs, stops and stays queued.
extension JobRunner: QueueSteps, WindowedQueue, QueueStarts {
    /// Stands down in scripted runs (Dev.quiet): no permission prompt over the UI.
    func askToNotify() { if appState != .background, !Model.shared.downloads.blocksProcessing { Notifier.requestPermission() } }
    static var appState: AppState { AppState(rawValue: UIApplication.shared.applicationState.rawValue) ?? .background }
    var appState: AppState { Self.appState }
    var batteryLow: Bool { Power.mustPause }
    var recordingAway: Bool { recording && (hold.away || appState == .background) }
    /// The end of the recording, or the app in front, starts the queue again.
    func recordingPause() { hold.recordingPause() }
    /// PM-25: stays queued, charging drains again. Suspended by then, the app needs a window to be woken.
    func batteryPause() { hold.batteryLow(); screen.status = L(hold.keptStatus); if !appState.front { BackgroundWork.schedule() } }
    func letWindowsGo() { gate.releaseWaiters() }
    func nextJob() async -> Job? {
        let held = await queue.all.map(\.id).filter { !hold.lets($0) }
        return await queue.first(excluding: parked.union(held).union(recordingJob.map { [$0] } ?? []))
    }
    /// Its file can be read (`Opened`: how long it is), and it is shown as the active one.
    func openJob(_ job: Job) async -> QueueOpening<Double> {
        if downloads.blocksProcessing && job.download == nil { screen.status = L("waiting_models"); return .wait }   // stays queued (onReady drains again)
        hold.opened()
        let url = JobQueue.url(job)
        WavWriter.repair(url)
        let length = AudioDecode.duration(url)
        guard let secs = length, !MediaCheck.isCorrupt(seconds: length) else {
            if await queue.openFailed(job.id) { await corrupt(job) }
            else { parked.insert(job.id); failed[job.id] = L("queue_open_failed"); screen.status = L("queue_open_failed"); await syncQueue() }
            return .skip
        }
        let left = await queue.workCount
        pending = left; activeJob = job.id; stops.jobOpened(); jobProgress = 0; await syncQueue()
        if continuedAsk.take(appState) { BackgroundWork.continueInBackground() }
        if left > 1 { screen.status = L("queue_n", left) }
        return .opened(secs)
    }
    /// No suspension before `process`, which clears StopFlag.
    func runJob(_ job: Job, _ secs: Double) async {
        let url = JobQueue.url(job), skipper = SilenceSkipper()
        // A complete transcript (ASR had ended, killed while reading) means the reader alone (process() restores it);
        // else a partial left by a Stop, or saved every minute (a kill): continue after its seam.
        let plan = ResumePlan.decide(full: Checkpoint.load(job.id), partial: Checkpoint.loadPartial(job.id))
        if case .readerOnly = plan { StatusLog.add("trace resume: transcript complete, reader only") }
        let partial = plan.partial
        let from = partial.map { max(0, $0.seam - SeamStitcher.preroll) } ?? 0
        let enroll = partial.map { SeamEnrollment.plan($0.lines, offset: from) } ?? .none(from)
        if !enroll.clips.isEmpty { StatusLog.add("trace resume enrollment: \(enroll.clips.count) clips, \(Int(enroll.length)) s") }
        await process(seconds: secs, job: job, skipper: skipper, resume: partial, offset: from, enroll: enroll) { sink in try AudioPrep.stream(url, skipper: skipper, from: from, clips: enroll.clips, onChunk: sink) }
    }
    /// A saved job has left the queue; one found corrupt keeps its own state.
    func isQueued(_ job: Job) async -> Bool { await queue.job(job.id).map { $0.corrupt != true } ?? false }
    func endJob(_ job: Job, _ end: JobEnd, queued: Bool) async {
        StopFlag.on = false
        switch end {
        case .stopped: if queued { parked.insert(job.id); screen.status = L("status_stopped") }
        case .kept:
            if queued, !recording { screen.status = L(hold.keptStatus) }   // not its last progress; a job that starts now shows its own
            StatusLog.add("trace queue stopped by the system or the battery: \(job.id) \(queued ? "stays queued" : "saved")")
        // Failed run (still queued: a saved one leaves the queue): parked with its error and a Retry (Android), never
        // looped on — whatever sits ahead of it (a parked job, a promoted one).
        case .ended: if queued { parked.insert(job.id); failed[job.id] = screen.status; Notifier.failed(job.title ?? L("meeting")) }
        }
        activeJob = nil; await syncQueue()
    }
}

/// The lane's session on a phone with no summarizer (below Prime6 v2's RAM class): nothing is loaded; the lines the transcript
/// hands over are dropped and `OnePassLane.finish` is never called (JobRunner.process).
final class NoSummaryLlm: OnePassLlm {
    func tokenize(_ text: String, special: Bool) -> [Int] { [] }
    func append(_ tokens: [Int]) -> Int { 0 }
    func generateContinue(maxTokens: Int, stop: String, temp: Float, onToken: (String) -> Void) -> String { "" }
    var seqLength: Int { 0 }
    func reset() {}
    func cancel() {}
    func generateProfiled(maxTokens: Int, sampler: ModelCard.Sampler, ban: Set<Int>, seed: Int, onToken: (String) -> Void) -> String { "" }
    func generateProfiled(maxTokens: Int, sampler: ModelCard.Sampler, ban: Set<Int>, seed: Int, guard g: GenerationGuard, onToken: (String) -> Void) -> String { "" }
    var lastStop: Bool { true }
    func hardReset() {}
    var lastTokens: [Int] { [] }
    var lastCtl: CtlInfo? { nil }
    func replaceReply(keep: Int, text: String) {}
}
