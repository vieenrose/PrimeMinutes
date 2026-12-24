import SwiftUI
import AVFoundation
import UserNotifications
import os
import Combine
import UniformTypeIdentifiers
import WidgetKit

@main struct PrimeMinutesApp: App {
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var appDelegate
    @AppStorage("textSize") private var textSize = 0
    @Environment(\.scenePhase) private var phase
    init() { BackgroundWork.register() }
    var body: some Scene {
        WindowGroup { ContentView().hapticFeedback().modifier(TextSize(steps: Prefs.typeSizeSteps(textSize))) }
            .onChange(of: phase) { if phase == .background { BackgroundWork.schedule(); BackgroundWork.scheduleRefresh() } else if phase == .active { ModelsReadyRun.shared.opened(); PeopleStore.shared.syncContacts(); Model.shared.runner.drain() } }   // drain: jobs the system stopped in the background go on
    }
}

/// Dynamic Type steps from Settings, on top of the system size; nil follows the system.
struct TextSize: ViewModifier {
    let steps: Int?
    @Environment(\.dynamicTypeSize) private var system
    @ViewBuilder func body(content: Content) -> some View {
        if let steps, steps != 0 {
            let all = DynamicTypeSize.allCases
            let i = (all.firstIndex(of: system) ?? 3) + steps
            content.dynamicTypeSize(all[min(max(i, 0), all.count - 1)])
        } else { content }
    }
}

/// The app's state, one per process (the UI and the background task share it). It only composes the parts, each
/// owning its own state, and relays their changes so a view observing the model redraws as before.
@MainActor
final class Model: ObservableObject {
    let screen = MeetingScreen()
    let queue = JobQueue()
    let library: SessionLibrary
    let downloads: ModelDownloads
    let runner: JobRunner
    let capture: CaptureController
    let imports: Imports
    /// The CPU benchmark (Settings › Advanced): it outlives the page that started it.
    @Published var benching = false
    @Published var benchFailed = false
    /// A citation or a search passage opens this meeting at this time (consumed by the next SessionView).
    var openAt: (UUID, Double)?
    private var relays: [AnyCancellable] = []

    /// Application Support holds the meetings (audio, transcripts, search index, checkpoints) and GBs of
    /// models: none of it may go to iCloud backup ("nothing leaves the device", and App Review rejects
    /// re-downloadable data in backups). The flag on the folder covers everything below it.
    nonisolated static func excludeFromBackup() {
        var u = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        try? FileManager.default.createDirectory(at: u, withIntermediateDirectories: true)
        var v = URLResourceValues(); v.isExcludedFromBackup = true
        do { try u.setResourceValues(v) } catch { StatusLog.add("backup exclusion failed: \(error)") }
        StatusLog.add("app data excluded from backup: \((try? u.resourceValues(forKeys: [.isExcludedFromBackupKey]))?.isExcludedFromBackup ?? false)")
    }
    /// One model for the UI and the background task (a background launch builds no view).
    static let shared = Model()
    init() {
        Self.excludeFromBackup(); Theme.migrate()
        Imports.sweepInbox(); SessionFile.clearShareDir(); PeopleStore.dropMailHistory()   // received / exported copies left by a kill; the removed mail history
        library = SessionLibrary(queue: queue)
        downloads = ModelDownloads(screen: screen, library: library)
        runner = JobRunner(queue: queue, screen: screen, library: library, downloads: downloads)
        capture = CaptureController(screen: screen, runner: runner, downloads: downloads)
        imports = Imports(screen: screen, library: library, runner: runner)
        PeopleStore.shared.library = library
        runner.capture = capture
        relays = [screen.objectWillChange, library.objectWillChange, downloads.objectWillChange, runner.objectWillChange, capture.objectWillChange, imports.objectWillChange]
            .map { $0.sink { [weak self] _ in self?.objectWillChange.send() } }
        LibraryIndexer.shared.busy = { [weak self] in self.map { $0.runner.activeJob != nil || $0.capture.recording } ?? true }
        LibraryIndexer.shared.recording = { [weak self] in self?.capture.recording ?? true }
        AskEngine.shared.busy = LibraryIndexer.shared.busy; AskEngine.shared.recording = LibraryIndexer.shared.recording
        downloads.onReady = { [weak runner] in if ModelsReadyRun.shared.mayDrain { runner?.drain() } }
        for n in [UIDevice.batteryLevelDidChangeNotification, UIDevice.batteryStateDidChangeNotification] {
            relays.append(NotificationCenter.default.publisher(for: n).receive(on: DispatchQueue.main)
                .sink { [weak self] _ in MainActor.assumeIsolated { self?.runner.powerChanged() } })
        }
        relays.append(objectWillChange.throttle(for: .seconds(1), scheduler: DispatchQueue.main, latest: true)
            .sink { [weak self] _ in MainActor.assumeIsolated { if let self { LiveActivityController.shared.sync(self) } } })
    }
    func reload() { Task {
        await library.refresh(); await runner.syncQueue()
        // Names given before the people directory existed become its people (once).
        await PeopleStore.shared.migrateIfNeeded()
        PeopleStore.shared.syncContacts()   // People == Contacts: addresses edited there, deleted contacts unlinked
        if let ops = Dev.env["VOX_PEOPLE_DO"], !Dev.ranPeopleOps { Dev.ranPeopleOps = true; await PeopleStore.shared.devRun(ops) }
        VoiceStore.shared.attach()   // voice hooks + the backfill of meetings without vectors (only when recognition is on)
        if let ops = Dev.env["VOX_VOICE_DO"], !Dev.ranVoiceOps { Dev.ranVoiceOps = true; await VoiceStore.shared.devRun(ops) }
        if Dev.env["VOX_NOINDEX"] == nil { LibraryIndexer.shared.catchUp(library.sessions) }   // DEV: keep a meeting unindexed (keyword fallback checks)
    } }
}

struct ContentView: View {
    @StateObject var m = Model.shared
    @State private var picking = false
    @State private var showSettings = false
    @State private var showPodcast = false
    @State private var onlineAsk: (() -> Void)?
    @State private var videoLink = false
    @State private var showLicenses = false   // DEV: VOX_DIALOG=licenses
    @AppStorage("online_import_notice_ack") private var onlineAck = false
    @State private var showSubs = false
    @State private var subsId: String?
    @State private var showAdd = false
    @State private var path: [Route] = []
    @AppStorage("language") private var language = "system"
    @AppStorage("theme") private var theme = "auto"
    /// Podcast search / Shows: a one-time notice first (personal use; the right to download is the user's to have).
    private func gateOnline(_ go: @escaping () -> Void) {
        if onlineAck { go() } else { DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) { onlineAsk = go } }   // after the Add sheet is gone
    }
    /// A subscribed episode's item: its meeting when processed, else its queue row.
    private func openJob(_ id: UUID) {
        if let s = m.library.sessions.first(where: { $0.id == id }) { LibraryView.markSeen(s.id); path = [.session(s)] } else { path = [.job(id)] }
    }
    /// A pending outside record request: sheets closed (the recording screen is a full-screen cover on this view), then Record.
    private func startExternalRecord() {
        guard RecordEntry.take(), !m.capture.recording else { return }
        let hadSheet = showSettings || showAdd || showPodcast || showSubs || showLicenses || picking
        showSettings = false; showAdd = false; showPodcast = false; showSubs = false; showLicenses = false; picking = false
        DispatchQueue.main.asyncAfter(deadline: .now() + (hadSheet ? 0.5 : 0)) { if !m.capture.recording { m.capture.toggleRecord() } }
    }
    private func openShared() { m.imports.openShared { a in m.downloads.withModelsToImport(a) } }
    /// The Live Activity's Stop: only the running recording it names; a bare or stale link does nothing.
    private func stopFromActivity(_ u: URL) {
        if m.capture.recording, let id = m.capture.recordingJob, RecordStopLink.token(u) == id.uuidString { m.capture.toggleRecord() }
    }
    var body: some View {
        NavigationStack(path: $path) {
            LibraryView(m: m, path: $path, onAdd: { showAdd = true }, onSettings: { showSettings = true })
            .navigationTitle(L("meetings_title")).navigationBarTitleDisplayMode(.large)
            .toolbar { LibraryToolbar(onAdd: { showAdd = true }, onSettings: { showSettings = true }) }
            .navigationDestination(for: Route.self) { r in
                switch r {
                case .session(let x): SessionView(session: m.library.sessions.first { $0.id == x.id } ?? x, save: { m.library.update($0) }, rerun: { m.runner.rerun($0, transcribe: $1) }, openAt: m.openAt?.0 == x.id ? m.openAt?.1 : nil, busy: m.runner.activeJob == x.id || m.runner.waiting.contains { $0.id == x.id })
                case .job(let id): LiveJobView(m: m, id: id, path: $path)
                case .channel(let key): ChannelPage(key: key) { id in
                    if let s = m.library.sessions.first(where: { $0.id == id }) { LibraryView.markSeen(s.id); path.append(.session(s)) } else { path.append(.job(id)) } }
                case .collection(let id): UserCollectionPage(id: id) { id in
                    if let s = m.library.sessions.first(where: { $0.id == id }) { LibraryView.markSeen(s.id); path.append(.session(s)) } else { path.append(.job(id)) } }
                }
            }
            .onAppear { let first = !Dev.ranOnce; Dev.ranOnce = true; if first, Dev.env["VOX_WIPE"] != nil { for d in ["sessions", "audio", "checkpoints", "jobs.json"] { try? FileManager.default.removeItem(at: JobQueue.support.appendingPathComponent(d)) }; for d in ["sessions", "audio", "checkpoints"] { try? FileManager.default.createDirectory(at: JobQueue.support.appendingPathComponent(d), withIntermediateDirectories: true) } }; BackgroundWork.model = m; m.reload(); if first { m.downloads.start(); m.imports.restorePending() }; if let rc2mode = Dev.env["VOX_RC2PARITY"] { #if VOX_REAL_READER && VOX_DEV
 Task.detached { await Rc2Parity.run(rc2mode) }
 #endif
 }; if Dev.env["VOX_MFABENCH"] != nil { Task { let rm: ReaderModel = Dev.env["VOX_MFABENCH"] == "E4B" ? .e4b : Dev.env["VOX_MFABENCH"] == "E4B-v2" ? .e4bV2 : Dev.env["VOX_MFABENCH"] == "E2B" ? .e2b : Prefs.readerForLoad(); let d = await m.downloads.store.isComplete(rm) ? await m.downloads.store.dir(rm).path : nil; let r = await Task.detached { MfaBench.run(dir: d, main: rm.mainFile, tokenizer: rm.tokenizerFile) }.value; try? r.write(to: URL(fileURLWithPath: NSHomeDirectory() + "/Documents/mfabench-\(Dev.env["VOX_MFABENCH"] ?? "")-\(Dev.env["VOX_MFA_BACKEND"] ?? "0")-\(Dev.env["VOX_TAG"] ?? "").txt"), atomically: true, encoding: .utf8) } }; if let b = Dev.env["VOX_SET_BACKEND"] { BackendBench.chosen = b; try? "chosen=\(BackendBench.chosen) gpuGraph=\(BackendBench.gpuGraph(Prefs.reader) ?? "nil")".write(to: URL(fileURLWithPath: NSHomeDirectory() + "/Documents/setbackend-\(Dev.env["VOX_TAG"] ?? "").txt"), atomically: true, encoding: .utf8) }; if Dev.env["VOX_BACKENDTEST"] != nil { Task.detached { let rm = ReaderModel.e2b, st = ModelStore(); let dir = await st.dir(rm).path; let g = dir + "/prefill_decode_fused.gpu.tflite"; if !FileManager.default.fileExists(atPath: g) { try? FileManager.default.copyItem(atPath: NSHomeDirectory() + "/Documents/mfa-gpu.tflite", toPath: g) }; let gp = await st.gpuGraph(rm); let t0 = Date(); let r = BackendBench.run(rm, dir: dir, gpu: gp, threads: Prefs.effectiveThreads) { _ in }; BackendBench.chosen = "GPU"; let used = BackendBench.gpuGraph(rm); let t1 = Date(); let f = ReaderFactory.make(dir: dir); let out = "gpu=\(gp ?? "nil") test \(Int(t1.timeIntervalSince(t0)))s " + r.map { "\($0.key) ok=\($0.value.passed) p=\(Int($0.value.prefill)) d=\(String(format: "%.1f", $0.value.decode)) note=\($0.value.note)" }.joined(separator: "; ") + " chosen=\(BackendBench.chosen) used=\(used != nil) real=\(f.real) load \(Int(Date().timeIntervalSince(t1)))s\n" + ((try? String(contentsOf: StatusLog.url, encoding: .utf8)) ?? "").split(separator: "\n").suffix(4).joined(separator: "\n"); try? out.write(to: URL(fileURLWithPath: NSHomeDirectory() + "/Documents/backendtest-\(Dev.env["VOX_TAG"] ?? "").txt"), atomically: true, encoding: .utf8) } }; if Dev.env["VOX_BENCH"] != nil { Task { let t0 = Date(); let n = await Prefs.runBench(); try? "bench pick=\(n ?? -1) eff=\(Prefs.effectiveThreads) cores=\(Prefs.cores) \(Int(Date().timeIntervalSince(t0) * 1000))ms".write(to: URL(fileURLWithPath: NSHomeDirectory() + "/Documents/bench.txt"), atomically: true, encoding: .utf8) } }; if let th = Dev.env["VOX_THEME"] { theme = th }; if Dev.env["VOX_PDFCHECK"] != nil { PdfCheck.run() }; if Dev.env["VOX_CANCEL"] != nil { Task { try? await Task.sleep(nanoseconds: 4_000_000_000); let was = m.imports.dlId != nil; if let id = m.imports.dlId, let j = m.runner.waiting.first(where: { $0.id == id }) { m.imports.remove(j) }; try? await Task.sleep(nanoseconds: 2_000_000_000); try? "cancel was=\(was) now=\(m.imports.dlId != nil) queued=\(m.runner.waiting.count) status=\(m.screen.status)".write(to: URL(fileURLWithPath: NSHomeDirectory() + "/Documents/cancel.txt"), atomically: true, encoding: .utf8) } }; if Dev.env["VOX_OPEN"] != nil { Task { let all = await m.library.all(); let p = Dev.env["VOX_OPEN"] == "short" ? all.filter { $0.audio != nil && $0.seconds > 30 }.min { $0.seconds < $1.seconds }.map { [$0] } ?? [] : Dev.env["VOX_OPEN"]!.hasPrefix("id:") ? all.filter { $0.id.uuidString.hasPrefix(Dev.env["VOX_OPEN"]!.dropFirst(3).uppercased()) }.prefix(1).map { $0 } : Array(all.prefix(1)); if let t = Double(Dev.env["VOX_OPEN_AT"] ?? ""), let s = p.first { m.openAt = (s.id, t) }; path = p.map { .session($0) } } }; if let d = Dev.env["VOX_DOWNLOAD"] { if d == "speech" { Task { _ = await m.downloads.downloadSpeech() } } else { m.downloads.downloadReader() } }; if Dev.env["VOX_AUTORUN"] != nil { m.runner.runSample() }; if first, let r = Dev.env["VOX_RECORD"] { Task { try? await Task.sleep(nanoseconds: UInt64((Double(r) ?? 0) * 1e9)); m.capture.toggleRecord() } }; if first, let fr = Dev.env["VOX_FRAMES"] { Frames.start(Double(fr) ?? 0.5) }; if first, Dev.env["VOX_TOUR"] != nil { Task {
                // Once both meetings are fully processed (idle for 10 s), open each session in turn, then stop the frames.
                var idle = 0
                while idle < 10 { try? await Task.sleep(nanoseconds: 1_000_000_000); let busy = m.capture.recording || m.runner.activeJob != nil || !m.runner.waiting.isEmpty || m.runner.pending > 0 || m.library.sessions.count < 2 || m.library.sessions.contains { $0.summary.isEmpty || $0.seconds < 60 }; idle = busy ? 0 : idle + 1 }
                let all = await m.library.all()
                for s in all.prefix(2) { path = [.session(s)]; try? await Task.sleep(nanoseconds: 8_000_000_000); path = []; try? await Task.sleep(nanoseconds: 3_000_000_000) }
                FileManager.default.createFile(atPath: FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0].appendingPathComponent("frames/STOP").path, contents: nil)
            } }; if Dev.env["VOX_SETTINGS"] != nil { showSettings = true }; if first, let ms = Dev.env["VOX_ASRMS"].flatMap(Int.init) { Prefs.asrLatency = ms; m.downloads.maybePrefetchSpeech(); StatusLog.add("DEV asr latency \(Prefs.asrLatency) ms") }; if Dev.env["VOX_ASRCHECK"] != nil { Task.detached {
                // DEV: which recognizer runs (target / stand-in / pre-variant), fetch the target if VOX_ASRCHECK=fetch,
                // then the engine on the bundled sample, written to Documents/asrcheck.txt; no session is saved.
                func state() -> String { "target=\(Prefs.asrLatency) runnable=\(Prefs.asrRunnable?.latencyMs ?? -1) legacy=\(Prefs.legacyAsrReady) targetReady=\(ModelDownloads.speechTargetReady)" }
                var o = "before " + state() + "\n"
                if Dev.env["VOX_ASRCHECK"] == "fetch", !ModelDownloads.speechTargetReady {
                    let t0 = Date(); do { try await ModelStore().download(Prefs.asrTarget) { _, _ in }; o += "fetched \(Int(Date().timeIntervalSince(t0))) s\n" } catch { o += "fetch error \(error)\n" }; BackgroundDownloader.shared.endBridge()
                    o += "after fetch " + state() + "\n"
                }
                if let pcm = loadWav(Bundle.main.path(forResource: "sample", ofType: "wav") ?? ""), let e = ModelDownloads.nemoEngine() {
                    let t0 = Date(); for i in stride(from: 0, to: pcm.count, by: 16000) { _ = e.push(Array(pcm[i..<min(pcm.count, i + 16000)])) }
                    let u = e.finish() ?? []; e.close()
                    o += String(format: "engine %.1f s audio in %.1f s, %d lines\n", Double(pcm.count) / 16000, Date().timeIntervalSince(t0), u.count) + u.prefix(4).map { $0.text }.joined(separator: " | ") + "\n"
                } else { o += "engine nil\n" }
                o += "end " + state() + "\n" + (try? FileManager.default.contentsOfDirectory(atPath: Storage.modelsRoot.path))!.sorted().joined(separator: ",") + " nemo: " + ((try? FileManager.default.contentsOfDirectory(atPath: Storage.modelsRoot.appendingPathComponent("nemo").path)) ?? []).sorted().joined(separator: ",")
                try? o.write(to: URL(fileURLWithPath: NSHomeDirectory() + "/Documents/asrcheck.txt"), atomically: true, encoding: .utf8)
            } }; if Dev.env["VOX_EMBED_DL"] != nil, !EmbedHost.ready { m.downloads.downloadEmbed() }; if let sn = Dev.env["VOX_SNAP"] { Snap.schedule(sn) }; if Dev.env["VOX_EMBEDDIAG"] != nil { Task.detached { var o = ""; if let d = try? Data(contentsOf: URL(fileURLWithPath: NSHomeDirectory() + "/Documents/embed_ref.json")), let refs = try? JSONSerialization.jsonObject(with: d) as? [[String: Any]] { for r in refs { let text = r["text"] as? String ?? "", ref = (r["vec"] as? [Double] ?? []).map(Float.init), nt = r["tokens"] as? Int ?? 0; let t0 = Date(); let v = EmbedHost.use(threads: 2) { $0.embed(text) } ?? nil; let ms = Int(Date().timeIntervalSince(t0) * 1000); let tk = EmbedHost.use(threads: 2) { $0.tokens(text) } ?? -1; if let v = v, v.count == ref.count { var dd: Float = 0, na: Float = 0, nb: Float = 0; for i in v.indices { dd += v[i] * ref[i]; na += v[i] * v[i]; nb += ref[i] * ref[i] }; o += String(format: "cos %.4f |v| %.3f tokens %d/%d %d ms  %@\n", dd / (na.squareRoot() * nb.squareRoot()), na.squareRoot(), tk + 2, nt, ms, String(text.prefix(40))) } else { o += "embed nil for \(text.prefix(30))\n" } } } else { o += "no embed_ref.json\n" }; let ss = await MainActor.run { m.library.sessions }; for q in ["gold", "opening hours", "颱風季節的浪", "抓交替"] { if let qv = EmbedHost.use(threads: 2, { $0.embed(EmbedPrompts.query(q)) }) ?? nil { o += "Q \(q):"; for h in LibrarySearch.dense(Array(ss.prefix(1)), qv: qv, maxPassages: 6) { for p in h.passages { o += String(format: " [%@ %.3f @%.0f]", "\(p.kind)", p.score, p.timeSec) } }; o += "\n" } }; try? o.write(to: URL(fileURLWithPath: NSHomeDirectory() + "/Documents/embeddiag.txt"), atomically: true, encoding: .utf8) } }; if let y = Dev.env["VOX_YIELD"] { Task { try? await Task.sleep(nanoseconds: UInt64(Int(y) ?? 30) * 1_000_000_000); let before = m.runner.activeJob != nil; m.runner.continuedEnded(); try? await Task.sleep(nanoseconds: 20_000_000_000); try? "active before=\(before) queued=\(await m.queue.count) parked=\(m.runner.parked.count) active now=\(m.runner.activeJob != nil) partial=\((await m.queue.all).first.map { Checkpoint.loadPartial($0.id) != nil } ?? false)".write(to: URL(fileURLWithPath: NSHomeDirectory() + "/Documents/yield.txt"), atomically: true, encoding: .utf8) } }; if let st = Dev.env["VOX_STOP"] { Task { try? await Task.sleep(nanoseconds: UInt64(Int(st) ?? 30) * 1_000_000_000); let before = m.runner.activeJob != nil; m.runner.stopProcessing(); try? await Task.sleep(nanoseconds: 20_000_000_000); try? "active before=\(before) parked=\(m.runner.parked.count) active now=\(m.runner.activeJob != nil) status=\(m.screen.status)".write(to: URL(fileURLWithPath: NSHomeDirectory() + "/Documents/stop.txt"), atomically: true, encoding: .utf8) } }; if Dev.env["VOX_STATUSLOG"] != nil { Task { var lastN = -1; var peakMB = 0.0; while true { NSLog("VOXSTATUS %@", m.screen.status); do { var i = task_vm_info_data_t(); var c = mach_msg_type_number_t(MemoryLayout<task_vm_info_data_t>.size / MemoryLayout<integer_t>.size); _ = withUnsafeMutablePointer(to: &i) { $0.withMemoryRebound(to: integer_t.self, capacity: Int(c)) { task_info(mach_task_self_, task_flavor_t(TASK_VM_INFO), $0, &c) } }; peakMB = max(peakMB, Double(i.phys_footprint) / 1048576); NSLog("VOXRSS %.0f peak %.0f MB kpeak %.0f resident %.0f rpeak %.0f MB", Double(i.phys_footprint) / 1048576, peakMB, Double(i.ledger_phys_footprint_peak) / 1048576, Double(i.resident_size) / 1048576, Double(i.resident_size_peak) / 1048576) }; if m.screen.lines.count != lastN { lastN = m.screen.lines.count; for l in m.screen.lines { NSLog("VOXLINE %d %.1f-%.1f %@", l.speaker, l.start, l.end, l.text) } }; try? m.screen.status.write(to: URL(fileURLWithPath: NSHomeDirectory() + "/Documents/status.txt"), atomically: true, encoding: .utf8); try? await Task.sleep(nanoseconds: 2_000_000_000) } } }; if Dev.env["VOX_ROUNDTRIP"] != nil { Task { if let s = await m.library.all().first(where: { $0.audio != nil }), let u = await SessionFile.export(s, base: "roundtrip") { let r = SessionFile.read(u); m.screen.status = "rt \((try? FileManager.default.attributesOfItem(atPath: u.path)[.size]) ?? 0)B lines \(r?.utterances?.count ?? -1)/\(s.lines.count) title \(r?.title == s.title)"; m.imports.importAudio(u) } else { m.screen.status = "rt: export failed" }; try? m.screen.status.write(to: URL(fileURLWithPath: NSHomeDirectory() + "/Documents/rt.txt"), atomically: true, encoding: .utf8) } }; if Dev.env["VOX_ADD"] != nil { showAdd = true }; if Dev.env["VOX_DIALOG"] == "podcast" { showPodcast = true }; if Dev.env["VOX_DIALOG"] == "podcast_gated" { gateOnline { showPodcast = true } }; if Dev.env["VOX_DIALOG"] == "licenses" { showLicenses = true }; if let t = Dev.env["VOX_DROP_TITLE"] { Task { for j in await m.runner.queue.all where j.title == t { m.imports.remove(j) } } }; if first { DevJobs.run(m) }; m.runner.drain(); if let fs = Dev.env["VOX_IMPORT"] { for f in fs.split(separator: ",").map(String.init) { m.imports.open(URL(fileURLWithPath: f.hasPrefix("/") ? f : NSHomeDirectory() + "/" + f)) { a in m.downloads.withModelsToImport(a) } } }; if let qs = Dev.env["VOX_PODCAST"] { Task { for q in qs.split(separator: "|").map(String.init) { if let sr = try? await Podcast.search(q).first, let ep = try? await Podcast.episodes(sr.feedUrl, limit: 12).min(by: { FeedParser.parseDuration($0.duration) < FeedParser.parseDuration($1.duration) }) { m.imports.addEpisode(ep, seriesId: SubscriptionLogic.idOf(sr.feedUrl), channel: .init(title: sr.title, artist: sr.artist, artworkUrl: sr.artworkUrl, feedUrl: sr.feedUrl)) } else { m.screen.status = "podcast: no result" } } } }; if let u = Dev.env["VOX_LEGACY_PEERTUBE"] { m.imports.addEpisode(Episode(title: "PeerTube (legacy)", audioUrl: u, published: "", duration: "")) }; if let u = Dev.env["VOX_VIDEOLINK"], VideoLinks.isVideoLink(u) { videoLink = true } }
            .sheet(isPresented: $showAdd) { AddSourceSheet(onFile: { picking = true }, onPodcast: { gateOnline { showPodcast = true } }, onShows: { gateOnline { subsId = nil; showSubs = true } }) }
            .sheet(isPresented: $showLicenses) { NavigationStack { LicensesView() } }
            .sheet(isPresented: $showSubs) { SubscriptionsView(initialId: subsId, onOpen: { id in showSubs = false; openJob(id) }) }
            .fullScreenCover(isPresented: Binding(get: { m.capture.recording }, set: { _ in })) { CaptureView(m: m) }
            .sheet(isPresented: $showPodcast) { PodcastView(pick: { ep, ch, sid in m.downloads.withModels { m.imports.addEpisode(ep, seriesId: sid, channel: ch) } }, openShow: { id in showPodcast = false; subsId = id; Task { try? await Task.sleep(nanoseconds: 400_000_000); showSubs = true } }) }
            .onAppear { SubDev.run(m) { id in subsId = id; showSubs = true } }
            // A tapped new-episodes notification (M4): the channel page, on top of the library.
            .onReceive(NotificationRoute.shared.$channel) { id in guard let id else { return }; NotificationRoute.shared.channel = nil; showSettings = false; showSubs = false; path = [.channel(id)] }
            .overlay(alignment: .bottomLeading) { PdfCheckBadge() }
            .sheet(isPresented: $showSettings) { SettingsView(m: m, language: $language, theme: $theme) { s, t in
                // The People screen opens a meeting at the person's first line: Settings closes, the meeting opens.
                showSettings = false; LibraryView.markSeen(s.id); m.openAt = (s.id, t); path = [.session(s)]
            }.preferredColorScheme((Theme(rawValue: theme) ?? .auto).scheme) }
            // A received meeting restores at once (no model needed); plain audio asks for the models first.
            // A YouTube / PeerTube link is no longer imported (removed in 0.55): explained, never fetched.
            .onChange(of: language, initial: true) {   // widgets and the Share Extension follow the in-app language
                SharedLanguage.mirror(AppLanguage.current.rawValue)
                WidgetCenter.shared.reloadAllTimelines()
                LiveActivityController.shared.redraw()
                if #available(iOS 18.0, *) { ControlCenter.shared.reloadAllControls() }
            }
            .onOpenURL { u in if RecordEntry.isRecordURL(u) { RecordEntry.request() } else if ShareInbox.isImportURL(u) { openShared() } else if RecordStopLink.isStop(u) { stopFromActivity(u) } else if !u.isFileURL && VideoLinks.isVideoLink(u.absoluteString) { videoLink = true } else { m.imports.open(u) { a in m.downloads.withModelsToImport(a) } } }
            .fileImporter(isPresented: $picking, allowedContentTypes: [.audio, .mpeg4Audio, .movie, UTType(exportedAs: "tw.com.pesi.primeminutes.session")]) { if case .success(let u) = $0 { m.imports.open(u) { a in m.downloads.withModelsToImport(a) } } }
            // Record from outside the app (Siri / Shortcuts / Control Center / widget): the in-app Record button's own path.
            // Never a stop: a request while recording leaves the recording alone. Cold launch: taken once the screen is up.
            .onReceive(NotificationCenter.default.publisher(for: RecordEntry.notification)) { _ in startExternalRecord() }
            .task { startExternalRecord(); openShared(); LiveActivityController.shared.endOrphans(recording: m.capture.recording) }
            // Files the share extension left while the app could not be opened from it.
            .onReceive(NotificationCenter.default.publisher(for: UIApplication.didBecomeActiveNotification)) { _ in openShared() }
            .onReceive(m.imports.$openRequest) { s in guard let s else { return }; m.imports.openRequest = nil; LibraryView.markSeen(s.id); path = [.session(s)] }
            .alert(L("share_dup_title"), isPresented: Binding(get: { m.imports.duplicate != nil }, set: { if !$0 && m.imports.duplicate != nil { m.imports.resolveDuplicate(keepCopy: false) } }), presenting: m.imports.duplicate) { _ in
                Button(L("share_dup_open")) { m.imports.resolveDuplicate(keepCopy: false) }
                Button(L("share_dup_copy")) { m.imports.resolveDuplicate(keepCopy: true) }
            } message: { d in Text(L("share_dup_message", d.existing.title.isEmpty ? L("recent_untitled") : d.existing.title)) }
            .alert(m.imports.notice ?? "", isPresented: Binding(get: { m.imports.notice != nil }, set: { if !$0 { m.imports.notice = nil } })) { Button("OK") { m.imports.notice = nil } }
            .alert(L("online_notice_title"), isPresented: Binding(get: { onlineAsk != nil }, set: { if !$0 { onlineAsk = nil } })) {
                Button(L("online_notice_ok")) { onlineAck = true; let go = onlineAsk; onlineAsk = nil
                    // After the alert is gone: a sheet presented while it dismisses is dropped.
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) { go?() } }
                Button(L("cancel"), role: .cancel) { onlineAsk = nil }
            } message: { Text(L("online_notice_body")) }
            .alert(L("link_unsupported_title"), isPresented: $videoLink) { Button(L("online_notice_ok")) {} } message: { Text(L("link_unsupported_body")) }
            .modifier(DownloadConsent(downloads: m.downloads))
        }
        .preferredColorScheme((Theme(rawValue: theme) ?? .auto).scheme)
        .modifier(ThemeStyle(theme: Theme(rawValue: theme) ?? .auto))
    }
}

/// First-use download prompt (Android DownloadConsentDialog), a half-height sheet at every text size: the total and
/// each model's size, the free space, a mobile-data warning off Wi-Fi, and Download now / Wi-Fi only / Later.
struct DownloadConsent: ViewModifier {
    @ObservedObject var downloads: ModelDownloads
    @Environment(\.dynamicTypeSize) private var size
    func body(content: Content) -> some View {
        // Dismissing counts as Later: a no-op setter let a re-render (the network monitor publishing) see the
        // request still set mid-dismissal and bring the prompt back.
        let shown = Binding(get: { downloads.consentRequest != nil }, set: { if !$0 { downloads.dismissPrompt() } })
        content.sheet(isPresented: shown) {
            if let r = downloads.consentRequest {
                ConsentSheet(r: r, downloads: downloads).presentationDetents(size.isAccessibilitySize ? [.large] : [.medium, .large])
            }
        }
    }
}

/// The size prompt: the text scrolls, the three choices follow it, Later included.
struct ConsentSheet: View {
    let r: ModelDownloads.ConsentRequest
    @ObservedObject var downloads: ModelDownloads
    @AppStorage("wantSearchPack") private var searchPack = false
    private var free: Int64? { (try? JobQueue.support.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]))?.volumeAvailableCapacityForImportantUsage }
    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 12) {
                Text(L("dl_consent_title")).font(.title2.bold()).accessibilityAddTraits(.isHeader)
                Text(L("dl_consent_total", SizeFormat.bytes(r.pending.total))).font(.headline)
                VStack(alignment: .leading, spacing: 4) {
                    if r.pending.speechBytes > 0 { Text(L("dl_consent_speech", SizeFormat.bytes(r.pending.speechBytes))) }
                    if r.pending.readerBytes > 0 { Text(L("dl_consent_reader", SizeFormat.bytes(r.pending.readerBytes))) }
                    if let free { Text(L("dl_consent_free", SizeFormat.bytes(free))).foregroundStyle(Vox.ink2) }
                }
                if !EmbedHost.ready {
                    Toggle(L("dl_consent_search_pack", SizeFormat.bytes(ReaderModel.embed.totalBytes)), isOn: $searchPack).accessibilityIdentifier("searchPackToggle")
                }
                Text(L(Prefs.summarizerSupported ? "dl_consent_body" : "dl_consent_body_speech")).font(.footnote).foregroundStyle(Vox.ink2)
                if !r.unmetered {
                    // On mobile data the safe choice comes first.
                    Label(L("dl_consent_metered"), systemImage: "antenna.radiowaves.left.and.right").font(.footnote.weight(.semibold)).foregroundStyle(Vox.warning.color)
                    choice("dl_consent_wifi_auto", .wifiOnly, primary: true)
                    choice("dl_consent_now", .anyNetwork, primary: false)
                } else {
                    choice("dl_consent_now", .anyNetwork, primary: true)
                    choice("dl_consent_wifi_only", .wifiOnly, primary: false)
                }
                Button { searchPack = false; downloads.answer(r, nil) } label: { Text(L("dl_consent_later")).frame(maxWidth: .infinity, minHeight: 32) }
                    .accessibilityIdentifier("consentLater")
            }.padding(Vox.gutterWide)
        }
    }
    @ViewBuilder private func choice(_ key: String, _ c: DownloadPlan.Consent, primary: Bool) -> some View {
        let b = Button { downloads.answer(r, c) } label: { Text(L(key)).frame(maxWidth: .infinity, minHeight: 32) }
        if primary { b.buttonStyle(.voxProminent) } else { b.buttonStyle(.bordered) }
    }
}

/// What the library pushes: a saved meeting, or a queued / processing job's live view (Android: the meeting screen
/// watching the run, transcript and notes as they come, the audio playable meanwhile).
enum Route: Hashable { case session(Session), job(UUID), channel(String), collection(String) }

extension Notification.Name { static let voxSessionSaved = Notification.Name("voxSessionSaved"); static let voxToast = Notification.Name("voxToast") }
