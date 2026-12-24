import Foundation
import Network

/// Model files on the device: the speech models (first recording), the notes model and the search model, with the
/// download progress the UI shows.
@MainActor final class ModelDownloads: ObservableObject {
    let store = ModelStore()
    private let screen: MeetingScreen
    private let library: SessionLibrary
    init(screen: MeetingScreen, library: SessionLibrary) { self.screen = screen; self.library = library }

    /// Dev override (VOX_BASE, simulator only) else the downloaded copy in Application Support.
    nonisolated static func nemoPath(_ n: String) -> String {
        if let b = Dev.env["VOX_BASE"] { return "\(b)/models/\(n)" }
        return FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0].appendingPathComponent("models/nemo/\(n)").path
    }
    /// The speech engine (ASR + diarizer) on the downloaded models; nil when they cannot be loaded. The recognizer is the
    /// chosen latency once installed, else the closest installed variant, else the pre-variant 480 ms pair.
    nonisolated static func nemoEngine() -> NemoEngine? {
        let diar = nemoPath("diar_host.bin"), diarT = diarGraph ?? nemoPath(ReaderModel.standInDiarTflite), th = Prefs.effectiveThreads, settle = Double(Prefs.speakerDelay)
        let e: NemoEngine?
        if Dev.env["VOX_BASE"] == nil, let v = Prefs.asrRunnable {
            let d = Storage.modelsRoot.appendingPathComponent(v.id)
            e = NemoEngine(xasr: d.appendingPathComponent(AsrRegistry.hostFile).path, diar: diar, xasrTflite: d.appendingPathComponent(v.tfliteFile).path,
                           diarTflite: diarT, threads: th, settle: settle, tokenOffsetMs: v.tokenOffsetMs)
            if AsrRegistry.reclaimsOthers(loaded: v, ok: e != nil, target: Prefs.asrLatency) { Storage.reclaimOtherAsr(v) }   // the chosen one loads: the others go
        } else {
            e = NemoEngine(xasr: nemoPath(ReaderModel.legacyXasrHost), diar: diar, xasrTflite: nemoPath(ReaderModel.legacyXasrTflite), diarTflite: diarT,
                           threads: th, settle: settle, tokenOffsetMs: 300)
        }
        if e != nil, Dev.env["VOX_BASE"] == nil, diarT == nemoPath(ReaderModel.diarTflite) { Storage.reclaimStandInDiar() }   // the f380 diarizer loads: f190 goes
        return e
    }
    /// The diarizer graph the engine loads: the f380 one once installed, else the f190 stand-in of an earlier install; nil
    /// when the diarizer cannot run yet.
    nonisolated static var diarGraph: String? {
        if Storage.ready(.speech) { return nemoPath(ReaderModel.diarTflite) }
        func size(_ n: String) -> Int64? { try? FileManager.default.attributesOfItem(atPath: nemoPath(n))[.size] as? Int64 }
        let host = ReaderModel.speech.files[0]
        return size(host.name) == host.size && size(ReaderModel.standInDiarTflite) == ReaderModel.standInDiarBytes ? nemoPath(ReaderModel.standInDiarTflite) : nil
    }
    /// Right after the chosen recognizer's download (a latency switch): load it once, so a successful load deletes the
    /// other variants now rather than at the next recording or import (Android ModelManager.warmLitertCache). A stand-in
    /// still running keeps its open files: unlinking them does not disturb it.
    nonisolated static func warmChosenAsr() {
        guard Dev.env["VOX_BASE"] == nil, speechTargetReady else { return }
        StatusLog.add("warm load of the chosen recognizer")
        _ = nemoEngine()
    }
    /// The speech engine can run now (diarizer + some recognizer), and the chosen recognizer itself is installed.
    nonisolated static var speechRunnable: Bool { diarGraph != nil && (Prefs.asrRunnable != nil || Prefs.legacyAsrReady) }
    nonisolated static var speechTargetReady: Bool { Storage.ready(.speech) && Storage.ready(Prefs.asrTarget) }
    nonisolated static var speechBytes: Int64 { Storage.downloadBytes(.speech) + Storage.downloadBytes(Prefs.asrTarget) }

    // MARK: first-use downloads with the user's say (Android ModelPrefetch / DownloadConsentDialog)

    /// A size prompt waiting for the user: what is missing, whether the phone is on Wi-Fi, and the run
    /// (a recording, an import) to start once they agree — nil at first launch.
    struct ConsentRequest: Identifiable {
        let id = UUID(); let pending: DownloadPlan.Pending; let unmetered: Bool; let action: (() -> Void)?
        /// The action only queues a file: it runs even when the answer is to wait for Wi-Fi.
        var keepsAction = false
    }
    @Published var consentRequest: ConsentRequest?
    /// Fraction of the background prefetch while it runs.
    @Published var prefetchProgress: Double?
    /// Bytes the running prefetch fetches in all (the card shows "so far / total").
    @Published private(set) var prefetchTotal: Int64 = 0
    /// The speech part of the running prefetch (the card draws one bar per model: speech, then notes).
    @Published private(set) var prefetchSpeechBytes: Int64 = 0
    /// The prefetch is waiting to resume (suspended app, lost network): the card says Paused, with Resume.
    @Published var prefetchPaused = false
    /// Cancel on the progress card: no automatic restart (network change) until the app restarts or the user
    /// agrees again; a recording or an import still fetches what it needs (Android ModelPrefetch.cancel).
    private var cancelledThisRun = false
    /// "Later" at first launch: not asked again until the app restarts (a run that needs the models still asks).
    private var gate = DownloadPlan.PromptGate()
    private var prefetchTask: Task<Void, Never>?
    private var prefetchSpeech: Task<Bool, Never>?
    private var askTask: Task<Void, Never>?
    private let monitor = NWPathMonitor()
    @Published private var network = DownloadPlan.Network()
    /// On an unmetered network; nil until the network watch first answers.
    private var unmetered: Bool? { network.unmetered }

    var consent: DownloadPlan.Consent {
        get { DownloadPlan.Consent(rawValue: UserDefaults.standard.string(forKey: "dlConsent") ?? "") ?? .unset }
        set { UserDefaults.standard.set(newValue.rawValue, forKey: "dlConsent") }
    }
    /// What the speech engine and the chosen AI notes model still need (sizes from the registry).
    var pending: DownloadPlan.Pending {
        if Dev.env["VOX_BASE"] != nil { return DownloadPlan.Pending(speechBytes: 0, readerBytes: 0) }
        // Below RC2's RAM class there is no summarizer to fetch (owner decision 2026-12-20): only the speech engine.
        let target = Prefs.readerTarget, ready = !Prefs.summarizerSupported || Storage.ready(target)
        // A replaced model still installed (E4B mobile-v1 while mobile-v2 is fetched) keeps the reader working.
        return DownloadPlan.pending(speechReady: Self.speechTargetReady, speechBytes: Self.speechBytes,
                                    readerReady: ready, readerBytes: Storage.downloadBytes(target), replacedReady: !ready && Prefs.reader.id != target.id,
                                    speechStandIn: Self.speechRunnable)
    }

    /// Queued jobs wait: a model they need is missing and fetching it has not been agreed to for this network.
    var blocksProcessing: Bool {
        !Dev.quiet && Dev.env["VOX_BASE"] == nil && Dev.env["VOX_READER_DIR"] == nil && DownloadPlan.decide(consent, unmetered: unmetered, pending) == .ask
    }
    /// A download that stopped on an error: what happened, and the same request again (the library's Retry row).
    @Published var failure: (text: String, retry: () -> Void)?
    /// `resolved`: what makes the error stale (by default, the speech and notes models are all here).
    private func failed(_ text: String, _ e: Error, resolved: (@MainActor () -> Bool)? = nil, retry: @escaping @MainActor () -> Void) {
        guard !(e is CancellationError), (e as? URLError)?.code != .cancelled else { return }
        let text = L(text, (e as? ModelStoreError)?.description ?? e.localizedDescription)
        screen.status = text
        failureResolved = resolved
        failure = (text, { [weak self] in self?.failure = nil; self?.cancelledThisRun = false; retry() })
    }
    private var failureResolved: (@MainActor () -> Bool)?
    private var askInstalled = false
    /// An old error row has nothing left to retry once what it was fetching is installed.
    private func clearResolvedFailure() {
        if failure != nil, failureResolved?() ?? !pending.any { failure = nil }
    }
    /// The optional Search / Ask pack ticked on the size prompt: fetched as soon as the network agreed to allows.
    private func maybeFetchSearchPack() {
        if EmbedHost.ready { UserDefaults.standard.removeObject(forKey: "wantSearchPack"); return }   // installed: deleting it later stays deleted
        guard UserDefaults.standard.bool(forKey: "wantSearchPack"), embedProgress == nil, failure == nil,
              DownloadPlan.allows(consent, unmetered: unmetered) else { return }
        downloadEmbed()
    }
    /// The queue may have something to do again (a download finished, consent or the network changed).
    var onReady: (() -> Void)?

    /// Started by the first screen, or without one when iOS relaunches the app for a finished transfer.
    private(set) var started = false
    /// Network watch + the first-launch prompt (or the prefetch the user already agreed to).
    func start() {
        guard !started else { return }
        started = true
        Storage.reclaimReplaced()   // a migration that finished (the new model already loads): the old files go
        monitor.pathUpdateHandler = { [weak self] path in
            let un = path.status == .satisfied && !path.isExpensive && !path.isConstrained
            Task { @MainActor in guard let self else { return }
                self.network.update(un).forEach { $0() }   // first answer: the prompts that waited for it
                self.maybePrefetch(); self.onReady?()
            }
        }
        monitor.start(queue: DispatchQueue(label: "net"))
        // DEV: VOX_DLGATE=metered|wifi shows the prompt with the full sizes, models present or not.
        if let g = Dev.env["VOX_DLGATE"] {
            consentRequest = ConsentRequest(pending: DownloadPlan.pending(speechReady: false, speechBytes: ReaderModel.speech.totalBytes + Prefs.asrTarget.totalBytes, readerReady: false, readerBytes: Prefs.reader.totalBytes), unmetered: g == "wifi", action: nil)
            return
        }
        if let c = Dev.env["VOX_DLCONSENT"] { consent = c == "wifi" ? .wifiOnly : .anyNetwork }   // DEV: a scripted run answers the size prompt itself
        // The first-launch prompt waits for the network it describes; so does "Wi-Fi only" (the watch above starts it).
        network.hold { [weak self] in
            guard let self else { return }
            let p = self.pending   // scripted runs (Dev.quiet) never get the size prompt over the screen under test: VOX_DLGATE is the way to show it
            if !Dev.quiet, self.gate.mayAutoPrompt(self.consent, p) { self.consentRequest = ConsentRequest(pending: p, unmetered: self.unmetered == true, action: nil) }
        }
        maybePrefetch()
    }

    /// Runs `action` (a recording, an import) at once when nothing needs downloading or the user agreed for
    /// this network; else asks first with the size.
    func withModels(_ action: @escaping () -> Void) { gated(action, keepsAction: false) }
    /// A file import: "Wi-Fi only" on mobile data still queues the file (it is processed once Wi-Fi is there);
    /// only "Later" declines it.
    func withModelsToImport(_ action: @escaping () -> Void) { gated(action, keepsAction: true) }
    private func gated(_ action: @escaping () -> Void, keepsAction: Bool) {
        let p = pending
        if DownloadPlan.decide(consent, unmetered: unmetered, p) == .proceed { action(); return }
        guard let unmetered else { network.hold { [weak self] in self?.gated(action, keepsAction: keepsAction) }; return }
        gate.explicitPrompt()
        // Several files shared at once: one prompt, and every file waits behind it.
        var action = action
        if keepsAction, let old = consentRequest, old.keepsAction, let first = old.action {
            let next = action
            action = { first(); next() }
        }
        consentRequest = ConsentRequest(pending: p, unmetered: unmetered, action: action, keepsAction: keepsAction)
    }

    func answer(_ r: ConsentRequest, _ c: DownloadPlan.Consent?) {
        if consentRequest?.id == r.id { consentRequest = nil }
        guard let c else { gate.dismissed(); StatusLog.add("download prompt: later"); return }   // Later
        gate.answered()
        consent = c
        cancelledThisRun = false
        let waits = c == .wifiOnly && unmetered != true   // the network now, not when the prompt opened
        if waits { screen.status = L("dl_consent_waiting_wifi") }
        // A run waiting behind the prompt awaits these files (JobRunner / downloadSpeech): no file is fetched twice.
        QueueStart.answered(waitsForWifi: waits, keepsAction: r.keepsAction, prefetch: { maybePrefetch() }, action: r.action, ready: { onReady?() })
    }

    /// The prompt went away without a button (an alert torn down by a re-render, a sheet swiped down): the
    /// same as Later, so a network change or the next re-render never brings it back by itself.
    func dismissPrompt() {
        guard let r = consentRequest else { return }
        answer(r, nil)
    }

    /// A latency switch: fetch the new recognizer in the background (Android SessionViewModel SaveConfig → prefetch).
    func maybePrefetchSpeech() { maybePrefetch() }
    private func maybePrefetch() {
        let p = pending
        clearResolvedFailure()
        guard !cancelledThisRun else { return }
        maybeFetchSearchPack()
        guard prefetchTask == nil else { return }
        guard DownloadPlan.mayPrefetch(consent, unmetered: unmetered, p) else {
            maybeFetchAsk()
            return
        }
        prefetchProgress = 0; prefetchTotal = p.total; prefetchSpeechBytes = p.speechBytes
        let reader = Prefs.readerTarget
        let asr = Prefs.asrTarget, base = Storage.downloadBytes(.speech), more = Storage.downloadBytes(asr)
        prefetchParts = [(0, .init(planned: base)), (base, .init(planned: more)), (p.speechBytes, .init(planned: p.readerBytes))]
        StatusLog.add("prefetch \(SizeFormat.bytes(p.total))")
        // Speech first, on its own task: a recording started meanwhile waits for these files only, never
        // for the notes model (two downloads of one file would race on its .part).
        let speech: Task<Bool, Never> = Task.detached { [store] in
            guard p.speechBytes > 0 else { return true }
            do {
                try await self.fetch(.speech, "prefetch speech", onPause: { self.prefetchPaused = $0 }) { d, t in Task { @MainActor in self.prefetched(0, d, of: t) } }
                try await self.fetch(asr, "prefetch recognizer", onPause: { self.prefetchPaused = $0 }) { d, t in Task { @MainActor in self.prefetched(1, d, of: t) } }
                Self.warmChosenAsr()
                return true
            }
            catch { StatusLog.add("prefetch stopped: \(error)"); await MainActor.run { self.failed("download_failed", error) { self.maybePrefetch() } }; return false }   // Cancel or a permanent error: a run fetches what it needs itself
        }
        prefetchSpeech = speech
        prefetchTask = Task.detached { [store] in
            if await speech.value, p.readerBytes > 0 {
                do { try await self.fetch(reader, "prefetch reader", onPause: { self.prefetchPaused = $0 }) { d, t in Task { @MainActor in self.prefetched(2, d, of: t) } }; StatusLog.add("prefetch done") }
                catch { StatusLog.add("prefetch stopped: \(error)"); await MainActor.run { self.failed("download_failed", error) { self.maybePrefetch() } } }
            }
            await MainActor.run {
                self.prefetchProgress = nil; self.prefetchPaused = false; self.prefetchTask = nil; self.prefetchSpeech = nil
                self.clearResolvedFailure()
                self.maybeFetchAsk()
                self.onReady?()
            }
        }
    }
    /// A progress hop that arrives after the prefetch ended or was cancelled away is dropped.
    private func prefetched(_ part: Int, _ done: Int64, of remaining: Int64) {
        guard prefetchTask != nil else { return }
        let got = prefetchParts[part].before + prefetchParts[part].run.at(done, of: remaining)
        prefetchProgress = max(prefetchProgress ?? 0, Double(got) / Double(max(1, prefetchTotal)))   // never back
    }
    /// Speech, recognizer, notes model: the planned bytes before each, and where it stands.
    private var prefetchParts: [(before: Int64, run: DownloadPlan.RunProgress)] = []
    /// Ask keeps the Gemma meeting agent (mirroring Android ModelPrefetch.maybeFetchAsk): fetch it in the
    /// background when Ask is on (`!askOnV6`), on Wi-Fi (or any network if allowed), once the summarizer is in.
    func maybeFetchAsk() {
        guard askTask == nil, !cancelledThisRun, Prefs.askEnabled, !Prefs.askOnV6 else { return }
        guard DownloadPlan.allows(consent, unmetered: unmetered) else { return }
        let ask = Prefs.askModel, reader = Prefs.readerTarget
        askTask = Task.detached { [store] in
            guard !(await store.isComplete(ask)), await store.isComplete(reader) else { await MainActor.run { self.askTask = nil }; return }
            StatusLog.add("fetching Ask model \(ask.id)")
            // Item 247: the Ask model shows its progress in the status line and a failure reaches the UI.
            do {
                try await self.fetch(ask, "prefetch ask", onPause: { _ in }) { d, t in Task { @MainActor in self.askProgress(d, of: t) } }
                await MainActor.run { self.askEnded(); self.askInstalled = true; self.clearResolvedFailure() }
            }
            catch { StatusLog.add("ask model fetch: \(error)"); await MainActor.run { self.askEnded(); self.failed("download_failed", error, resolved: { self.askInstalled }) { self.maybeFetchAsk() } } }
        }
    }
    /// The status line this download wrote, cleared when it ends however it ends.
    private var askStatus: String?
    private func askProgress(_ got: Int64, of total: Int64) {
        guard let task = askTask, !task.isCancelled else { return }   // a late or cancelled hop is dropped
        let s = L("download_ask_p", SizeFormat.bytes(got), SizeFormat.bytes(total))
        askStatus = s; screen.status = s
    }
    private func askEnded() {
        if screen.status == askStatus { screen.status = "" }
        askStatus = nil; askTask = nil
    }
    /// Cancel button on the progress card: stops both parts of the prefetch (the partial file stays for a resume).
    func cancelPrefetch() {
        if let askTask { askTask.cancel(); DownloadResumer.shared.kick() }
        guard prefetchTask != nil else { return }
        cancelledThisRun = true
        StatusLog.add("prefetch cancelled")
        prefetchSpeech?.cancel(); prefetchTask?.cancel()
        DownloadResumer.shared.kick()   // a paused prefetch wakes up to see the cancel
    }
    /// One model download that pauses through a suspension or a lost network and resumes from its `.part`
    /// (DownloadResumer); throws only for a cancel or a permanent error.
    nonisolated func fetch(_ m: ReaderModel, _ name: String, onPause: @escaping @MainActor (Bool) -> Void, progress: @escaping @Sendable (Int64, Int64) -> Void) async throws {
        // However this ends, and after `landed`: the background time a finished file brought (a throw used to keep it).
        defer { BackgroundDownloader.shared.endBridge() }
        let store = self.store, blocked = await pending.blocking > 0
        try await DownloadResumer.shared.run(name, onPause: onPause) { try await store.download(m, progress: progress) }
        // The last file a waiting meeting needed.
        if blocked, await pending.blocking == 0 { await ModelsReadyRun.shared.landed() }
    }
    /// Run downloads (a recording, an import, the notes model) say "Paused" in the status line while they wait.
    func pausedStatus(_ on: Bool) { if on { screen.status = L("download_paused") } }
    /// Lets a run's own download start only once the prefetch left those files (speech: just its part).
    func awaitPrefetch(speechOnly: Bool) async {
        if speechOnly { _ = await prefetchSpeech?.value } else { await prefetchTask?.value }
    }

    /// What runs download for themselves, when the prefetch did not. `cancelPrefetch` does not touch it, nor a Stop.
    private let runDownloads = RunDownloads()
    /// Only while a run waits: after a Stop the status line is not this download's.
    private func runStatus(_ key: String, _ text: String?) { if let text, runDownloads.watched(key) { screen.status = text } }
    /// The notes model, for the run that needs it now.
    func fetchForRun(_ m: ReaderModel) async throws {
        try await runDownloads.join(m.id) {
            try await self.fetch(m, "reader", onPause: { self.runStatus(m.id, $0 ? L("download_paused") : nil) }) { d, t in
                Task { @MainActor in self.runStatus(m.id, L("download_reader_p", SizeFormat.bytes(d), SizeFormat.bytes(t))) }
            }
        }
    }

    func downloadSpeech() async -> Bool {
        if Dev.env["VOX_BASE"] != nil { return true }
        // A stand-in (another latency, the pre-variant recognizer, the f190 diarizer) runs while the chosen files are
        // fetched in the background: a recording never waits for a latency switch or a model update.
        if Self.speechRunnable { if !Self.speechTargetReady { maybePrefetch() }; return true }
        await awaitPrefetch(speechOnly: true)
        if Self.speechRunnable { return true }
        guard !Task.isCancelled else { return false }   // the run stopped during the prefetch: it starts no download
        do {
            let asr = Prefs.asrTarget, key = "speech \(asr.id)"
            try await runDownloads.join(key) {
                for (m, name) in [(ReaderModel.speech, "speech"), (asr, "recognizer")] {
                    try await self.fetch(m, name, onPause: { self.runStatus(key, $0 ? L("download_paused") : nil) }) { d, t in
                        Task { @MainActor in self.runStatus(key, L("download_speech", SizeFormat.bytes(d), SizeFormat.bytes(t))) }
                    }
                }
            }
            return true
        } catch { failed("download_failed", error) { Task { if await self.downloadSpeech() { self.onReady?() } } }; return false }
    }
    /// Search model (semantic search + Ask): percent while it downloads, nil otherwise.
    @Published var embedProgress: Int?
    func downloadEmbed() {
        guard embedProgress == nil else { return }
        embedProgress = 0
        Task.detached {
            do {
                try await self.fetch(.embed, "search model", onPause: { _ in }) { d, t in Task { @MainActor in if self.embedProgress != nil { self.embedProgress = Int(d * 100 / max(1, t)) } } }
                await MainActor.run { StatusLog.add("search model downloaded"); self.embedProgress = nil; UserDefaults.standard.removeObject(forKey: "wantSearchPack"); self.clearResolvedFailure(); LibraryIndexer.shared.catchUp(self.library.sessions) }
            } catch { await MainActor.run { StatusLog.add("search model download failed: \(error)"); self.embedProgress = nil; self.failed("search_model_download_failed", error, resolved: { EmbedHost.ready }) { self.downloadEmbed() } } }
        }
    }
    func downloadReader() {
        screen.status = L("download_reader")
        Task.detached {
            await self.awaitPrefetch(speechOnly: false)
            do {
                try await self.fetch(Prefs.readerTarget, "reader", onPause: { self.pausedStatus($0) }) { d, t in Task { @MainActor in self.screen.status = L("download_reader_p", SizeFormat.bytes(d), SizeFormat.bytes(t)) } }
                await MainActor.run { self.screen.status = L("reader_ready") }
            } catch { await MainActor.run { self.failed("download_failed", error) { self.downloadReader() } } }
        }
    }
}
