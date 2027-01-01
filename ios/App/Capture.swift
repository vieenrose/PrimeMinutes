import SwiftUI
import AVFoundation

/// The microphone side: Record / Stop / Next talk, the recording's audio file and job, the elapsed time. With the
/// queue idle and the notes model on the phone the recording is processed live (`JobRunner.process(live:)`);
/// otherwise it is only transcribed for the screen and queued for the full pipeline after Stop.
@MainActor final class CaptureController: ObservableObject {
    private let screen: MeetingScreen
    private let runner: JobRunner
    private let downloads: ModelDownloads
    init(screen: MeetingScreen, runner: JobRunner, downloads: ModelDownloads) { self.screen = screen; self.runner = runner; self.downloads = downloads }

    @Published var recording = false { didSet { RunMarker.set(RunMarker.recording, recording); if !recording { micInterrupted = false; diskWatch?.cancel() } } }
    /// A call, Siri or another app holds the microphone: the recording stays open and resumes afterwards.
    @Published private(set) var micInterrupted = false { didSet { recorder?.interrupted = micInterrupted; if !micInterrupted { Notifier.micResumed() } } }
    /// The last recording was stopped because the disk was nearly full.
    @Published var diskStopped = false
    /// The last record tap was refused the microphone: the library offers Settings until one is allowed.
    @Published var micDenied = false
    private var diskWatch: Task<Void, Never>?
    /// Time the microphone was away: not part of the recording's clock.
    private var lost: TimeInterval = 0, lostSince: Date?
    private func clock(_ t0: Date) -> Int { Int(Date().timeIntervalSince(t0) - lost - (lostSince.map { Date().timeIntervalSince($0) } ?? 0)) }
    @Published var elapsed = 0
    /// Recording with no speech model on the phone yet: audio only, transcribed once the models are in.
    @Published private(set) var offline = false
    /// Next talk is restarting: no size prompt over the recording that follows.
    private var chaining = false
    /// The waveform's input (mic thread → view).
    let meter = LevelMeter()
    /// Being recorded: not for the queue yet.
    private(set) var recordingJob: UUID?
    /// 標記重點 of the running recording.
    @Published private(set) var bookmarkCount = 0
    private var marks = BookmarkSet()
    private var writer: WavWriter?
    /// Marks this moment of the recording; returns its time, nil when already marked (or nothing is recording).
    @discardableResult func mark() -> Double? {
        guard recording, let id = recordingJob, let t = writer?.seconds, marks.add(t) else { return nil }
        let times = marks.times; bookmarkCount = times.count
        Task { await runner.queue.mark(id, times) }
        return t
    }
    private var recorder: Recorder?
    private let buffer = ChunkBuffer()
    private var liveBuffer: ChunkBuffer?

    private var interruptObs: NSObjectProtocol?, activeObs: NSObjectProtocol?, backgroundObs: NSObjectProtocol?
    /// Set from the tap until the recorder exists: a second tap during the permission prompt or the
    /// model download started a second recorder and a second job.
    private(set) var startingRecord = false
    func toggleRecord() {
        watchInterruptions()
        if recording { recorder?.stop(); recorder = nil; liveBuffer?.close(); liveBuffer = nil; recording = false; screen.status = L("stopping"); return }
        guard !startingRecord else { return }
        guard !DiskGuard.mustStop(free: DiskGuard.free()) else { diskStopped = true; screen.status = L("rec_disk_full"); return }
        startingRecord = true
        diskStopped = false; lost = 0; lostSince = nil
        Task {
            defer { startingRecord = false }   // early returns; cleared as soon as the recorder exists
            guard await Recorder.requestPermission() else { micDenied = true; screen.status = L("mic_permission_required"); return }
            micDenied = false
            // Recording never waits for a download: with no recognizer yet the audio is kept and queued.
            offline = Dev.env["VOX_BASE"] == nil && !ModelDownloads.speechRunnable
            if offline { downloads.maybePrefetchSpeech() } else { guard await downloads.downloadSpeech() else { return } }
            screen.status = offline ? "" : L("loading_models"); screen.clear()
            elapsed = 0; meter.reset()
            let r = Recorder(); r.onLost = { [weak self] in Task { @MainActor in self?.micLost() } }; recorder = r; recording = true; startingRecord = false; UIApplication.shared.isIdleTimerDisabled = true
            var job = Job(audio: UUID().uuidString + ".wav")
            job.captureStart = job.date.timeIntervalSince1970   // the mail's meeting time: the recording's start
            guard let wav = try? WavWriter(JobQueue.url(job)) else { recording = false; return }
            marks = BookmarkSet(); bookmarkCount = 0; writer = wav
            recordingJob = job.id
            runner.protectRecording()   // started from the background
            watchDisk()
            await runner.queue.add(job)       // on the list before the first sample: a kill mid-recording keeps the audio
            // Android: the reader takes notes while the meeting is recorded, so the summary is ready moments after Stop. One
            // engine pair at a time: with the queue at work (or the previous talk still being read), record only; it is processed after.
            let readerReady = Dev.env["VOX_READER_DIR"] != nil ? true : await downloads.store.isComplete(Prefs.reader)
            if !offline && runner.liveJob == nil && runner.activeJob == nil && readerReady && Dev.env["VOX_LEGACYREC"] == nil { await recordLive(job, wav, r); return }
            let runId = job.id.uuidString
            let audioOnly = offline
            Task.detached { [weak self] in
                guard let self else { return }
                let agc = LiveAgc()
                // The microphone first, the engine after: the first words are not lost to a model load.
                do { try r.start { [buffer = self.buffer, meter = self.meter] c in var c = c; agc.process(&c); wav.append(c); buffer.add(c); meter.add(c) } }
                catch { await MainActor.run { self.screen.status = L("mic_error", "\(error)"); self.recording = false; self.recordingJob = nil; UIApplication.shared.isIdleTimerDisabled = false }; return }
                let t0 = Date()
                // One transcription at a time in the background: the job that was just stopped still finishes its last step.
                while !audioOnly, await MainActor.run(body: { self.recording && self.runner.recordingAway && self.runner.activeJob != nil }) { try? await Task.sleep(nanoseconds: 200_000_000) }
                let stillOn = await MainActor.run(body: { self.recording })
                let eng = (audioOnly || !stillOn) ? nil : ModelDownloads.nemoEngine()
                if !audioOnly && stillOn && eng == nil { await MainActor.run { self.screen.status = L("models_missing") } }   // the audio is still kept
                var frozen: [Utterance] = []; let conv = TextConv()
                let watch = KeywordAlerts.watch(run: runId)   // name and keyword alerts (#53) on this record-only path too
                while await MainActor.run(body: { self.recording }) {
                    try? await Task.sleep(nanoseconds: 500_000_000)
                    let chunk = self.buffer.take()
                    guard let eng else { await MainActor.run { self.elapsed = self.clock(t0) }; continue }
                    if !chunk.isEmpty { _ = eng.push(chunk) }
                    let (fresh, tail) = eng.live(); frozen += fresh   // the engine returns only the newly frozen lines
                    watch.onSnapshot(frozen + tail, stable: frozen.count, captureOver: false)
                    await MainActor.run { [frozen] in self.screen.lines = conv.utterances(frozen + tail); self.elapsed = Int(eng.fedSeconds); self.screen.status = L("recording_s", Int(eng.fedSeconds)) }
                }
                watch.close()
                wav.finish()
                await MainActor.run { self.recordingJob = nil; self.processQueued(job.id) }   // full pipeline (diarization settled + notes) from the saved audio
            }
        }
    }
    /// A call, Siri or another app taking the mic: keep the recording open, say so, and take the mic back when it is
    /// free. iOS does not always send `.ended`, so coming back to the app tries again.
    private func watchInterruptions() {
        guard interruptObs == nil else { return }
        interruptObs = NotificationCenter.default.addObserver(forName: AVAudioSession.interruptionNotification, object: nil, queue: .main) { [weak self] n in
            let type = (n.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt).flatMap(AVAudioSession.InterruptionType.init)
            Task { @MainActor in
                guard let self, self.recording else { return }
                if type == .began { self.micInterrupted = true; if self.lostSince == nil { self.lostSince = Date() }; StatusLog.add("trace mic interrupted"); if UIApplication.shared.applicationState != .active { Notifier.micPaused() } }
                else if type == .ended { self.resumeMic() }
            }
        }
        // Interrupted in front, then left behind: nothing would say the recording is still paused.
        backgroundObs = NotificationCenter.default.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: .main) { [weak self] _ in
            Task { @MainActor in if let self, self.recording, self.micInterrupted { Notifier.micPaused() } }
        }
        activeObs = NotificationCenter.default.addObserver(forName: UIApplication.didBecomeActiveNotification, object: nil, queue: .main) { [weak self] _ in
            Task { @MainActor in self?.resumeMic() }
        }
    }
    /// The route change restart failed with no interruption to end: say the mic is gone (banner, notification) and try
    /// a few times while the route settles; coming back to the app tries again.
    private func micLost() {
        guard recording, !micInterrupted else { return }
        micInterrupted = true; if lostSince == nil { lostSince = Date() }
        if UIApplication.shared.applicationState != .active { Notifier.micPaused() }
        Task { await MicTap.retry(stillLost: { self.recording && self.micInterrupted }, resume: { self.resumeMic() }) }
    }
    private func resumeMic() {
        guard recording, micInterrupted, let recorder else { return }
        do {
            try recorder.resume()
            micInterrupted = false
            if let t = lostSince { lost += Date().timeIntervalSince(t); lostSince = nil }
            StatusLog.add("trace mic resumed")
        } catch { StatusLog.add("trace mic resume failed: \(error)") }
    }
    private func watchDisk() {
        diskWatch?.cancel()
        diskWatch = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 5_000_000_000)
                guard let self, self.recording, !Task.isCancelled else { return }
                if DiskGuard.mustStop(free: DiskGuard.free()) {
                    self.toggleRecord(); self.diskStopped = true; self.screen.status = L("rec_disk_full"); return
                }
            }
        }
    }
    /// After a Stop: the queue runs at once when its models are in (or agreed to), else the size prompt asks.
    private func processQueued(_ id: UUID) {
        if chaining || !downloads.blocksProcessing { Task { await runner.recordingEnded(id) }; return }
        screen.status = L("waiting_models")
        Task {
            await runner.recordingSaved(id)   // no drain on this path: without this the saved recording is not listed
            try? await Task.sleep(nanoseconds: 700_000_000)   // after the recording screen closed
            downloads.withModels { Task { await self.runner.recordingEnded(id) } }
        }
    }
    /// The recording fed straight into `process` (ASR + diarization + reader live), archived at the end like a queued job.
    private func recordLive(_ job: Job, _ wav: WavWriter, _ r: Recorder) async {
        let buf = ChunkBuffer(), agc = LiveAgc()
        do { try r.start { [meter] c in var c = c; agc.process(&c); wav.append(c); buf.add(c); meter.add(c) } }
        catch { screen.status = L("mic_error", "\(error)"); recording = false; recordingJob = nil; return }
        liveBuffer = buf; runner.beginLive(job.id)
        let t0 = Date()   // the timer runs on the clock, not on what the recognizer has caught up with (models still loading)
        Task { while self.recording, self.runner.liveJob == job.id { self.elapsed = self.clock(t0); try? await Task.sleep(nanoseconds: 500_000_000) } }
        await runner.process(seconds: 0, job: job, live: true, marks: marks) { [weak self] sink in
            while true {
                // Half-second blocks, as the record-only loop: the live diarizer settles speakers on what it is pushed.
                Thread.sleep(forTimeInterval: 0.5)
                let done = buf.closed, c = buf.take()
                if !c.isEmpty, !sink(c) { break }
                if done { break }
            }
            wav.finish()
            Task { @MainActor in self?.recordingJob = nil }   // the audio is complete: Next talk may start the next one
        }
        // The run ended while this talk is still being recorded (models failed to load, or Stop processing): stop the
        // mic, the audio stays queued. After Next talk the mic belongs to the next recording (another Recorder), which
        // must keep going. Not `recordingJob == job.id`: the feed clears it as it returns, so after a Stop the check
        // failed and the mic ran on for good (recording shown, nothing saved past the stop, the live screen frozen).
        if recording, recorder === r { toggleRecord() }
        await runner.settleLive(job.id)
        // After Next talk, recordingJob is the next recording: clearing it would let the queue take that talk while
        // it is still being recorded (processed from its first seconds, the rest of the audio lost).
        if recordingJob == job.id { recordingJob = nil }
        await runner.endLive()
    }
    /// Android "Next talk": save this recording (it is queued like any stop) and start the next one straight away.
    func nextTalk() {
        guard recording else { return }
        chaining = true
        toggleRecord()
        Task { while recordingJob != nil || recording { try? await Task.sleep(nanoseconds: 100_000_000) }; chaining = false; toggleRecord() }
    }
}
