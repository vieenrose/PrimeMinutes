import UIKit
import Foundation
import AVFoundation

/// Audio coming in from outside: a shared or picked file, a Prime Minutes session file, a podcast episode. Each
/// lands in the audio directory and is queued (a session file is restored to the library instead).
@MainActor final class Imports: ObservableObject {
    private let screen: MeetingScreen
    private let library: SessionLibrary
    private let runner: JobRunner
    init(screen: MeetingScreen, library: SessionLibrary, runner: JobRunner) { self.screen = screen; self.library = library; self.runner = runner }

    /// Podcast episodes (Android ImportDownloads): picking one creates its queue item FIRST, carrying the episode's
    /// title and a `download`; the row and the item's screen show the download (percent and bytes, paused, failed with
    /// its reason). Downloads run one at a time in pick order; a done one becomes an ordinary queued job, processed
    /// like any import. A pause (network lost, app suspended) or a kill keeps the item, and it resumes from its `.part`.
    /// The job downloading now, its bytes so far and in all (total -1 when the server does not say), and whether it
    /// waits for the network to come back.
    @Published var dlId: UUID?
    @Published var dlBytes: (Int64, Int64)?
    @Published var dlPaused = false
    /// The download waits for disk space (not a network pause, not a failure): retried every minute and on Resume.
    @Published var dlNoSpace = false
    private var worker: Task<Void, Never>?
    private var itemTask: Task<Void, Error>?

    /// The channel an episode belongs to, snapshotted at import (LibrarySources): the library groups and draws it
    /// offline, and it survives an unsubscribe.
    struct Channel { var title = "", artist = "", artworkUrl = "", feedUrl = "" }
    @discardableResult func addEpisode(_ ep: Episode, seriesId: String? = nil, guid: String? = nil, channel: Channel? = nil, published: Int64? = nil, durationSec: Int? = nil) -> UUID {
        var j = Job(audio: UUID().uuidString + "." + Podcast.ext(ep.audioUrl), title: ep.title)
        j.captureStart = -1   // a podcast episode: no meeting time to show
        j.download = JobDownload(url: ep.audioUrl)
        StatusLog.add("podcast item \(j.id): \(ep.title)")
        // Provenance (outlives the job: the session keeps the job's id), so a subscribed episode is known as imported.
        let pub = published ?? { let p = FeedParser.parseDate(ep.published); return p > 0 ? p : nil }()
        let dur = durationSec ?? { let d = FeedParser.parseDuration(ep.duration); return d > 0 ? d : nil }()
        EpisodeSources.add(.init(jobId: j.id.uuidString, sourceUrl: ep.audioUrl, guid: guid, seriesId: seriesId, kind: SourceKind.podcast.rawValue,
                                 channelTitle: channel?.title, channelArtist: channel?.artist, artworkUrl: channel?.artworkUrl.isEmpty == false ? channel?.artworkUrl : nil,
                                 episodeTitle: ep.title, published: pub, durationSec: dur, feedUrl: channel?.feedUrl.isEmpty == false ? channel?.feedUrl : nil))
        if let a = channel?.artworkUrl, !a.isEmpty { ArtworkCache.shared.prefetch(seriesId: seriesId, url: a) }
        Task { await runner.queue.add(j); await runner.syncQueue(); kick() }
        return j.id
    }
    /// At launch: items whose download a kill cut carry on (the pre-item UserDefaults record is dropped).
    func restorePending() {
        UserDefaults.standard.removeObject(forKey: "pendingEpisode"); kick()
        Task { let live = Set((await runner.queue.all).compactMap { $0.download.map { Podcast.partURL($0.url).lastPathComponent } }); Self.sweepStaleParts(keep: live) }
    }
    /// Podcast `.part` files older than 24 h that no queued item downloads (Android sweepStaleParts). Only the
    /// audio directory's `podcast_*.part`: model parts belong to the background downloader.
    nonisolated static func sweepStaleParts(keep: Set<String>, maxAge: TimeInterval = 24 * 3600) {
        let fm = FileManager.default
        for f in (try? fm.contentsOfDirectory(at: JobQueue.audioDir, includingPropertiesForKeys: [.contentModificationDateKey])) ?? []
        where f.lastPathComponent.hasPrefix("podcast_") && f.pathExtension == "part" && !keep.contains(f.lastPathComponent) {
            let m = (try? f.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? Date()
            if Date().timeIntervalSince(m) > maxAge { try? fm.removeItem(at: f); StatusLog.add("swept stale part \(f.lastPathComponent)") }
        }
    }
    /// Resume now (the paused item's button); it also resumes by itself when the app is back in front and online.
    func resumeDownload() { DownloadResumer.shared.kick() }
    /// A failed item downloads again (from its `.part`).
    func retry(_ j: Job) {
        guard var d = j.download else { return }
        d.error = nil
        Task { var n = j; n.download = d; await runner.queue.update(n); await runner.syncQueue(); kick() }
    }
    /// Delete a not-yet-downloaded item: its download stops and its partial file goes with it.
    func remove(_ j: Job) {
        Task {
            await runner.queue.remove(j.id); await runner.syncQueue()   // first: the worker then sees it gone
            if dlId == j.id { itemTask?.cancel() }
            Self.dropFiles(j)
        }
    }
    /// DEV probes: delete the item downloading now.
    func removeCurrent() { if let id = dlId { Task { if let j = await runner.queue.job(id) { remove(j) } } } }
    nonisolated static func dropFiles(_ j: Job) {
        if let d = j.download { try? FileManager.default.removeItem(at: Podcast.partURL(d.url)) }
        try? FileManager.default.removeItem(at: JobQueue.url(j))
    }
    func kick() {
        if worker != nil { DownloadResumer.shared.kick(); return }
        worker = Task { await work(); worker = nil }
    }
    private func work() async {
        while let j = await runner.queue.all.first(where: { $0.download != nil && $0.download?.error == nil }), let d = j.download {
            // A PeerTube video queued by an older version: PeerTube import was removed (0.55). It fails for good with
            // the reason on its row (Delete removes it); nothing is fetched.
            if VideoLinks.isPeerTubeFile(d.url) {
                var now = j; now.download?.error = L("import_video_unsupported")
                StatusLog.add("podcast item \(j.id) failed: PeerTube import removed")
                await runner.queue.update(now); await runner.syncQueue(); continue
            }
            dlId = j.id; dlBytes = nil; dlPaused = false
            let ep = Episode(title: j.title ?? "", audioUrl: d.url, published: "", duration: "")
            let t = Task<Void, Error> {
                // Paused until bytes flow again: the resumer reports the end of a pause only when the attempt ends.
                try await DownloadResumer.shared.run("podcast", onPause: { on in self.dlPaused = on }) {
                    _ = try await Podcast.download(ep, name: j.audio) { got, total in Task { @MainActor in if self.dlId == j.id { self.dlBytes = (got, total); self.dlPaused = false }  } }
                }
            }
            itemTask = t
            let r = await t.result
            itemTask = nil; dlId = nil; dlBytes = nil; dlPaused = false
            guard var now = await runner.queue.job(j.id) else { Self.dropFiles(j); continue }   // deleted meanwhile
            switch r {
            case .success:
                now.download = nil
                StatusLog.add("podcast item \(j.id) downloaded")
                // DEV (library check on a shared phone): keep the downloaded episode unprocessed, no model run.
                if Dev.env["VOX_UNQUEUE_DL"] != nil { runner.unqueue(now); continue }
                await runner.queue.update(now); await runner.syncQueue(); runner.drain()
            case .failure(let e):
                // A cancel without a delete (cannot happen today) leaves it to resume at the next launch.
                if e is CancellationError { await runner.syncQueue(); return }
                if SubscriptionLogic.isNoSpace(e) {
                    // Disk full: wait for space (the .part stays), then try again; never "failed".
                    StatusLog.add("podcast item \(j.id) waits for space: \(e)")
                    dlId = j.id; dlNoSpace = true; dlPaused = true
                    await DownloadResumer.shared.waitKick(seconds: 60)
                    dlNoSpace = false; dlPaused = false; dlId = nil
                    continue
                }
                now.download?.error = (e as NSError).localizedDescription
                StatusLog.add("podcast item \(j.id) failed: \(e)")
                await runner.queue.update(now); await runner.syncQueue()
            }
        }
    }

    // MARK: received files (AirDrop, Files, Open in…; docs: SessionFileCore "sharing")
    /// A received meeting already in the library (same session id): the user picks Open existing / Keep a copy.
    struct Duplicate: Identifiable { let id = UUID(); let incoming: Session; let existing: Session; let source: URL }
    @Published var duplicate: Duplicate?
    /// Several shared at once: asked one after the other.
    private var waitingDuplicates: [Duplicate] = []
    private var nextDuplicateDue = false
    /// Shared files this process is already importing (ShareInbox keys).
    private var offered: Set<String> = []
    private let serial = SerialImports()
    /// A one-off message for an alert (a file from a newer app).
    @Published var notice: String?
    /// A meeting to show now (a restored one, or the existing one of a duplicate).
    @Published var openRequest: Session?

    /// A file handed to the app. A Prime Minutes meeting restores at once, models or not; plain audio (or a
    /// meeting from a newer app, imported as audio after a notice) goes through `gate`, the model download consent.
    /// Files opens a document in place (Info.plist LSSupportsOpeningDocumentsInPlace): the URL is the user's own file,
    /// security-scoped, maybe not yet downloaded (iCloud Drive), so it is read off the main thread under a coordinated read.
    func open(_ url: URL, gate: @escaping (@escaping () -> Void) -> Void) {
        StatusLog.add("import: open \(Self.isInbox(url) ? "inbox" : "in place") \(url.path)")
        Task {
            let man = await Task.detached { Self.reading(url) { SessionFile.read($0) } ?? nil }.value
            if let man, SessionFile.supported(man) { importAudio(url); return }
            if man != nil { notice = L("share_too_new"); StatusLog.add("import: newer manifest \(man?.primeminutes_version ?? 0), as audio") }
            gate { self.importAudio(url, plain: true) }
        }
    }

    /// `body` on a readable `url`: inside its security scope (a file opened in place, a picked file) and a coordinated
    /// read (a cloud file is downloaded first). nil when the file cannot be read.
    nonisolated static func reading<T>(_ url: URL, _ body: (URL) -> T) -> T? {
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        var out: T?, err: NSError?
        NSFileCoordinator().coordinate(readingItemAt: url, options: [], error: &err) { out = body($0) }
        return out
    }

    /// AirDrop and Open in… hand over a copy in Documents/Inbox: ours is in the audio directory once copied.
    nonisolated static func isInbox(_ url: URL) -> Bool {
        let inbox = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0].appendingPathComponent("Inbox").standardizedFileURL.path
        return url.standardizedFileURL.path.hasPrefix(inbox + "/") || ShareInbox.isClaimed(url)
    }
    /// Inbox copies left behind (an import declined at the download prompt, a kill): removed after an hour.
    nonisolated static func sweepInbox(maxAge: TimeInterval = 3600) {
        let fm = FileManager.default
        let inbox = fm.urls(for: .documentDirectory, in: .userDomainMask)[0].appendingPathComponent("Inbox")
        ShareInbox.sweepReceived(inbox, maxAge: maxAge)
        ShareInbox.sweep()   // shared batches (PM-18)
        ImportStaging.clear()
    }

    /// The share extension's batches, each file opened like a received one.
    func openShared(gate: @escaping (@escaping () -> Void) -> Void) {
        ShareInbox.claim(root: ShareInbox.root)
        let files = ShareInbox.pending(excluding: offered)
        offered.formUnion(files.map(ShareInbox.key))
        if !files.isEmpty { StatusLog.add("import: \(files.count) shared") }
        for f in files { open(f, gate: gate) }
    }

    /// Our own copy of a received file, once the import is durable.
    private func discard(_ url: URL) { if Self.isInbox(url) { try? FileManager.default.removeItem(at: url) } }
    /// The staged audio moves in and its meeting is saved; the source goes only once it is on disk.
    private func add(_ s: Session, from source: URL) async -> Bool {
        let store = library.store
        guard await ImportStaging.commit(s.audio, to: JobQueue.audioDir, save: { try await store.save(s) }) else {
            StatusLog.add("import: save failed \(s.id)"); screen.status = L("import_failed"); return false
        }
        library.update(s); discard(source)
        return true
    }

    /// Duplicate answered: open the meeting already here (the received copy goes), or keep the received one too.
    func resolveDuplicate(keepCopy: Bool) {
        guard let d = duplicate else { return }
        duplicate = nil
        nextDuplicateDue = true   // one arriving while this one is settled waits its turn
        Task {
            var shown: Session? = d.existing
            if keepCopy {
                var s = d.incoming; s.id = UUID()
                shown = await add(s, from: d.source) ? s : nil   // failed: nothing opens, the status says why
            } else {
                if let a = d.incoming.audio { ImportStaging.discard(a) }
                discard(d.source)
            }
            guard !waitingDuplicates.isEmpty else { nextDuplicateDue = false; if let shown { openRequest = shown }; return }
            // After the alert is gone: one presented while it dismisses is dropped (or answered by its binding).
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) { [weak self] in
                guard let self, !self.waitingDuplicates.isEmpty else { return }
                self.nextDuplicateDue = false; self.present(self.waitingDuplicates.removeFirst())
            }
        }
    }

    private func present(_ d: Duplicate) {
        duplicate = d
        if Dev.env["VOX_DUPCOPY"] != nil { resolveDuplicate(keepCopy: true) }
    }

    func importAudio(_ url: URL, plain: Bool = false) {
        let j = Job(audio: UUID().uuidString + "." + SessionFile.storedExtension(url.pathExtension))
        let before = screen.status; screen.status = L("status_importing")   // Android: a long share (big file, cloud provider) shows progress
        Task {
            // The copy and the extraction of a long video go on for the time iOS grants after the user leaves the app.
            var grace = BackgroundGrace("import")
            defer { grace.end() }
            let staged: Job? = await MediaImport.retrying(
                interrupted: { grace.expired || UIApplication.shared.applicationState == .background },
                foreground: {
                    StatusLog.add("import interrupted in the background: tried again in front")
                    grace.end()
                    while UIApplication.shared.applicationState == .background { try? await Task.sleep(nanoseconds: 500_000_000) }
                    grace = BackgroundGrace("import")
                }) { await Self.stage(url, j, plain: plain) }
            if screen.status == L("status_importing") { screen.status = before }
            guard let job = staged else { screen.status = L("import_failed"); return }
            await serial.run { await self.imported(url, job, plain: plain) }
        }
    }
    /// A copy of `url` in ImportStaging, a video reduced to its audio. nil leaves nothing staged, and the source where
    /// it was: it can be tried again.
    private static func stage(_ url: URL, _ j: Job, plain: Bool) async -> Job? {
        var j = j
        let name = j.audio
        let copied = await Task.detached {
            ImportStaging.prepare()
            return Self.reading(url) { (try? FileManager.default.copyItem(at: $0, to: ImportStaging.url(name))) != nil } ?? false
        }.value
        guard copied else { ImportStaging.discard(name); return nil }
        guard plain else { return j }
        guard let media = await MediaImport.prepare(name, in: ImportStaging.dir) else { ImportStaging.discard(name); return nil }
        j.audio = media.audio; j.captureStart = media.captureStart?.timeIntervalSince1970 ?? -1
        return j
    }
    private func imported(_ url: URL, _ j: Job, plain: Bool) async {
        let staged = ImportStaging.url(j.audio)
        if !plain, let man0 = SessionFile.read(staged), SessionFile.supported(man0) {   // a Prime Minutes meeting: restore it, no model needed
            // The receiver's script (span-gated OpenCC: text already in it is left alone).
            let sc = AppLanguage.current.script, gen = OpenCC.generated(sc), tr = OpenCC.transcript(sc)
            let man = SessionFile.converted(man0, generated: gen.convert, transcript: tr.convert)
            var s = SessionFile.session(man, audio: j.audio)
            if s.title.isEmpty { s.title = url.deletingPathExtension().lastPathComponent }
            if let t = AVURLAsset(url: staged).duration.seconds as Double?, t.isFinite, t > s.seconds { s.seconds = t }
            StatusLog.add("import: meeting \(s.id) v\(man0.primeminutes_version ?? 1), \(s.lines.count) lines")
            if man0.session_id != nil, let old = await ImportStaging.existing(s.id, persisted: { await self.library.all() }) {
                let d = Duplicate(incoming: s, existing: old, source: url)
                if duplicate == nil && !nextDuplicateDue { present(d) } else { waitingDuplicates.append(d) }
                return
            }
            if await add(s, from: url) { openRequest = s }
            return
        }
        // When the meeting took place: the file's own creation date, never the import time (none: the time is left out).
        // Read before the move, so nothing slow sits between the audio landing in the folder and the job that names it.
        var j = j
        if j.captureStart == nil { j.captureStart = MediaDate.captureStart(staged)?.timeIntervalSince1970 ?? -1 }
        guard ImportStaging.commit(j.audio, to: JobQueue.audioDir) else { screen.status = L("import_failed"); return }
        await runner.queue.add(j); discard(url); runner.drain()
    }
}
