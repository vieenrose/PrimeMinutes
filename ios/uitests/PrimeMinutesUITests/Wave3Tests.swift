import XCTest

final class Wave3Tests: XCTestCase {
    // MARK: Wave 2 follow-ups

    /// P2-A: an English question over Chinese passages still keeps the passage holding its Latin name.
    func testLatinAnchorKeepsItsPassage() {
        let holds = AskCite.holdsLatinAnchor("How fast is LiteRT on the phone?", fold: { $0 })
        XCTAssertTrue(holds("我們用 LiteRT 跑模型"))
        XCTAssertFalse(holds("我們用 LiteRTLM 跑模型"))
        XCTAssertFalse(holds("預算下週討論"))
        XCTAssertFalse(AskCite.holdsLatinAnchor("預算多少？", fold: { $0 })("預算"))
    }

    /// P2-B and P2-C: a corrupt file is not work; one failed open is not yet corrupt.
    func testCorruptJobsAndRetry() {
        XCTAssertFalse(MediaCheck.isWork(corrupt: true))
        XCTAssertTrue(MediaCheck.isWork(corrupt: nil))
        XCTAssertFalse(MediaCheck.isPermanent(failedOpens: 1))
        XCTAssertTrue(MediaCheck.isPermanent(failedOpens: 2))
    }

    /// Finding B: the summary-note cap is a first pass; skipped notes take what the budget has left.
    func testCappedNotesBackfillTheBudget() {
        let notes = (0..<4).map { AskSelect.Item(meeting: "A", sec: $0, at: Double($0), text: "note \($0)", score: 1) }
        var p = AskSelect.Retrieval(); p.noteShare = 0.15; p.budgetTokens = 800
        XCTAssertEqual(AskSelect.select(notes, p, tokens: { _ in 100 }, src: nil).count, 4)
        p.budgetTokens = 250
        XCTAssertEqual(AskSelect.select(notes, p, tokens: { _ in 100 }, src: nil).count, 2)
    }

    // MARK: Skip silence, soft connector, bookmarks

    func testSkipSilence() {
        let gaps = SkipSilence.gaps([(10, 12), (0, 2), (2.5, 4), (3, 3.5)])
        XCTAssertEqual(gaps.count, 1)
        XCTAssertEqual(gaps[0].lowerBound, 4.3, accuracy: 1e-9)
        XCTAssertEqual(gaps[0].upperBound, 9.7, accuracy: 1e-9)
        XCTAssertEqual(SkipSilence.jump(at: 5, in: gaps), gaps[0].upperBound)
        XCTAssertNil(SkipSilence.jump(at: 4, in: gaps))
        XCTAssertNil(SkipSilence.jump(at: 9.7, in: gaps))
        XCTAssertTrue(SkipSilence.gaps([(0, 1), (2.1, 3)]).isEmpty)   // 1.1 s is not a silence
    }

    func testSoftConnector() {
        XCTAssertTrue(SoftConnector.continues("我們下週要", end: 3, nextStart: 3.1))
        XCTAssertTrue(SoftConnector.continues("and then we ", end: 3, nextStart: 3.0))
        XCTAssertFalse(SoftConnector.continues("好。", end: 3, nextStart: 3.1))
        XCTAssertFalse(SoftConnector.continues("我們下週要", end: 3, nextStart: 3.3))
        XCTAssertFalse(SoftConnector.continues("", end: 3, nextStart: 3))
    }

    func testBookmarks() {
        let set = BookmarkSet()
        XCTAssertTrue(set.add(30)); XCTAssertFalse(set.add(31)); XCTAssertTrue(set.add(5))
        XCTAssertEqual(set.times, [5, 30])
        XCTAssertEqual(Bookmarks.line(30, starts: [0, 28, 40]), 1)
        XCTAssertEqual(Bookmarks.line(1, starts: [3, 8]), 0)
        XCTAssertNil(Bookmarks.line(1, starts: []))
        XCTAssertNil(Bookmarks.promptNote(times: [], lineStarts: [0, 10], format: { "\($0)" }))
        let note = Bookmarks.promptNote(times: [12, 13.9, 25], lineStarts: [0, 10, 20], format: { "\($0)" })
        XCTAssertEqual(note, "\n\n使用者標記的重點時刻（摘要時請務必涵蓋）：[10]、[20]")
    }

    // MARK: Power and toasts

    func testPowerPolicy() {
        func d(_ t: ProcessInfo.ThermalState, _ b: Float, _ plugged: Bool) -> PowerPolicy.Action {
            PowerPolicy.decide(threads: 4, thermal: t, battery: b, plugged: plugged)
        }
        XCTAssertEqual(d(.nominal, 0.8, false), .run(threads: 4))
        XCTAssertEqual(d(.serious, 0.8, true), .run(threads: 2))
        XCTAssertEqual(d(.critical, 0.8, false), .run(threads: 2))
        XCTAssertEqual(d(.nominal, 0.10, false), .run(threads: 2))
        XCTAssertEqual(d(.nominal, 0.04, false), .pause)
        XCTAssertEqual(d(.nominal, 0.04, true), .run(threads: 4))
        XCTAssertEqual(d(.nominal, -1, false), .run(threads: 4))
        XCTAssertEqual(PowerPolicy.decide(threads: 1, thermal: .serious, battery: 1, plugged: true), .run(threads: 1))
    }

    /// iOS 17+ reports the battery in 5 % steps.
    func testPowerPolicyOnBatterySteps() {
        func d(_ b: Float) -> PowerPolicy.Action { PowerPolicy.decide(threads: 4, thermal: .nominal, battery: b, plugged: false) }
        XCTAssertEqual(d(0), .pause)
        XCTAssertEqual(d(0.05), .pause)
        XCTAssertEqual(d(0.10), .run(threads: 2))
        XCTAssertEqual(d(0.15), .run(threads: 2))
        XCTAssertEqual(d(0.20), .run(threads: 4))
    }

    @MainActor func testRouteChangeRetryStopsWhenTheMicIsBack() async {
        var lost = true, tries = 0
        await MicTap.retry(delay: 1, stillLost: { lost }, resume: { tries += 1; if tries == 3 { lost = false } })
        XCTAssertEqual(tries, 3)
        lost = true; tries = 0
        await MicTap.retry(delay: 1, stillLost: { lost }, resume: { tries += 1 })
        XCTAssertEqual(tries, 5)
    }

    func testToastsShowOneAtATimeInOrder() {
        var q = ToastQueue()
        q.push(ToastItem(key: "a", message: "1"))
        q.push(ToastItem(key: "b", message: "2"))
        q.push(ToastItem(key: "c", message: "3"))
        q.push(ToastItem(key: "b", message: "2b"))   // same kind: replaced, not stacked
        XCTAssertEqual(q.current?.message, "1")
        XCTAssertEqual(q.waiting.map(\.message), ["2b", "3"])
        q.dismiss(key: "a")
        XCTAssertEqual(q.current?.message, "2b")
        q.dismiss(key: "c")
        q.dismiss(key: "b")
        XCTAssertNil(q.current)
    }

    // MARK: Live Activity

    func testActivityFollowsStateNotTheClock() {
        var plan = ActivityPlan()
        let job = UUID(), t0 = Date(timeIntervalSince1970: 1000)
        var i = ActivityPlan.Input(recording: job)
        guard case .start(let id, _)? = plan.next(i, now: t0).first else { return XCTFail("start") }
        XCTAssertEqual(id, job)
        i.elapsed = 5
        XCTAssertTrue(plan.next(i, now: t0 + 5).isEmpty)
        i = ActivityPlan.Input(active: job, step: 3, progress: 0.52)
        guard case .update(let s)? = plan.next(i, now: t0 + 6).first else { return XCTFail("processing") }
        XCTAssertEqual(s.phase, .processing); XCTAssertEqual(s.step, 3); XCTAssertEqual(s.percent, 50)
        i.saved = true
        guard case .end(let done?)? = plan.next(i, now: t0 + 7).first else { return XCTFail("end") }
        XCTAssertEqual(done.phase, .done)
        XCTAssertFalse(done.summary)   // no summarizer: "Transcribing", then "Recording saved"
        XCTAssertFalse(s.summary)
        XCTAssertTrue(plan.next(i, now: t0 + 8).isEmpty)
    }

    func testActivityNamesASummaryOnlyWhenThereIsOne() {
        var plan = ActivityPlan()
        let job = UUID(), t0 = Date(timeIntervalSince1970: 1000)
        _ = plan.next(ActivityPlan.Input(recording: job), now: t0)
        var i = ActivityPlan.Input(active: job, summarizes: true)
        guard case .update(let s)? = plan.next(i, now: t0 + 1).first else { return XCTFail("processing") }
        XCTAssertTrue(s.summary)
        i.saved = true; i.summarized = true
        guard case .end(let done?)? = plan.next(i, now: t0 + 2).first else { return XCTFail("end") }
        XCTAssertTrue(done.summary)
    }

    func testStopLinkNamesItsRecording() {
        let u = RecordStopLink.url("abc")
        XCTAssertTrue(RecordStopLink.isStop(u))
        XCTAssertEqual(RecordStopLink.token(u), "abc")
        XCTAssertNil(RecordStopLink.token(URL(string: "primeminutes://stop")!))
        XCTAssertNil(RecordStopLink.token(URL(string: "primeminutes://import?t=abc")!))
    }

    // MARK: Share extension

    func testSharedFilesAreClaimedOnceComplete() throws {
        let fm = FileManager.default
        let base = fm.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? fm.removeItem(at: base) }
        let root = base.appendingPathComponent("inbox"), into = base.appendingPathComponent("claimed")
        let batch = root.appendingPathComponent("one")
        try fm.createDirectory(at: batch, withIntermediateDirectories: true)
        try Data([1]).write(to: batch.appendingPathComponent("a.m4a"))
        XCTAssertTrue(ShareInbox.claim(root: root, into: into).isEmpty)   // no manifest yet: still being copied
        try ShareInbox.writeManifest(["a.m4a"], in: batch)
        XCTAssertEqual(ShareInbox.claim(root: root, into: into).map(\.lastPathComponent), ["a.m4a"])
        XCTAssertTrue(ShareInbox.claim(root: root, into: into).isEmpty)
    }

    /// Killed after the claim (or "Later" at the model prompt): the file is offered again until imported.
    func testClaimedFilesSurviveAKill() throws {
        let fm = FileManager.default
        let base = fm.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? fm.removeItem(at: base) }
        let root = base.appendingPathComponent("inbox"), into = base.appendingPathComponent("claimed")
        let batch = root.appendingPathComponent("one")
        try fm.createDirectory(at: batch, withIntermediateDirectories: true)
        try Data([1]).write(to: batch.appendingPathComponent("a.m4a"))
        try ShareInbox.writeManifest(["a.m4a"], in: batch)
        ShareInbox.claim(root: root, into: into)
        let left = ShareInbox.pending(in: into)
        XCTAssertEqual(left.map(ShareInbox.key), ["one/a.m4a"])
        XCTAssertTrue(ShareInbox.pending(in: into, excluding: ["one/a.m4a"]).isEmpty)   // already importing
        ShareInbox.sweep(into)
        XCTAssertEqual(ShareInbox.pending(in: into).count, 1)
        try fm.removeItem(at: left[0])   // imported
        XCTAssertTrue(ShareInbox.pending(in: into).isEmpty)
        ShareInbox.sweep(into)
        XCTAssertFalse(fm.fileExists(atPath: into.appendingPathComponent("one").path))
    }

    /// A kill at the duplicate prompt: the copy never reached the audio folder and goes at the next launch.
    func testImportedAudioIsStagedUntilWanted() throws {
        let fm = FileManager.default
        let base = fm.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? fm.removeItem(at: base) }
        let staging = base.appendingPathComponent("staging"), audio = base.appendingPathComponent("audio")
        try fm.createDirectory(at: audio, withIntermediateDirectories: true)
        ImportStaging.prepare(staging)
        try Data([1]).write(to: ImportStaging.url("kept.m4a", in: staging))
        try Data([2]).write(to: ImportStaging.url("asked.m4a", in: staging))
        XCTAssertTrue(ImportStaging.commit("kept.m4a", from: staging, to: audio))
        XCTAssertEqual(try fm.contentsOfDirectory(atPath: audio.path), ["kept.m4a"])
        ImportStaging.clear(staging)
        XCTAssertFalse(fm.fileExists(atPath: staging.path))
        XCTAssertFalse(ImportStaging.commit("asked.m4a", from: staging, to: audio))
        XCTAssertEqual(try fm.contentsOfDirectory(atPath: audio.path), ["kept.m4a"])
    }

    private struct Stored: Codable, Identifiable { let id: Int; var title = "" }
    private func stored(in dir: URL) -> [Stored] {
        ((try? FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil)) ?? [])
            .filter { $0.pathExtension == "json" }.compactMap { try? JSONDecoder().decode(Stored.self, from: Data(contentsOf: $0)) }
    }
    private func write(_ s: Stored, in dir: URL) throws { try JSONEncoder().encode(s).write(to: dir.appendingPathComponent("\(s.id).json"), options: .atomic) }
    private func scratch(_ names: String...) throws -> [URL] {
        let base = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        addTeardownBlock { try? FileManager.default.removeItem(at: base) }
        return try names.map { let u = base.appendingPathComponent($0, isDirectory: true); try FileManager.default.createDirectory(at: u, withIntermediateDirectories: true); return u }
    }

    @MainActor func testDuplicateIsLookedUpOnDisk() async throws {
        let store = try scratch("store")[0]
        let before = await ImportStaging.existing(2, persisted: { self.stored(in: store) })
        XCTAssertNil(before)
        try write(Stored(id: 2, title: "on disk"), in: store)
        let found = await ImportStaging.existing(2, persisted: { self.stored(in: store) })
        XCTAssertEqual(found?.title, "on disk")
    }

    @MainActor func testFailedSaveLeavesNoAudio() async throws {
        let dirs = try scratch("staging", "audio"), staging = dirs[0], audio = dirs[1]
        try Data([1]).write(to: ImportStaging.url("a.m4a", in: staging))
        let saved = await ImportStaging.commit("a.m4a", from: staging, to: audio, save: { throw CocoaError(.fileWriteOutOfSpace) })
        XCTAssertFalse(saved)
        XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: audio.path), [])
        let moved = await ImportStaging.commit("gone.m4a", from: staging, to: audio, save: { XCTFail("saved without its audio") })
        XCTAssertFalse(moved)
    }

    @MainActor func testTwoCopiesInOneBatchAreSeen() async throws {
        let store = try scratch("store")[0], serial = SerialImports()
        var duplicates = 0
        let one: @MainActor () async -> Void = {
            if await ImportStaging.existing(7, persisted: { self.stored(in: store) }) != nil { duplicates += 1; return }
            try? await Task.sleep(nanoseconds: 50_000_000)   // the save takes a while
            try? self.write(Stored(id: 7), in: store)
        }
        async let first: Void = serial.run(one)
        async let second: Void = serial.run(one)
        _ = await (first, second)
        XCTAssertEqual(duplicates, 1)
    }

    func testSharedNamesAndTypes() {
        XCTAssertEqual(ShareInbox.safeName("../.x/y:z", fallbackExtension: "m4a"), "y-z.m4a")
        XCTAssertEqual(ShareInbox.unique("a.m4a", taken: ["a.m4a"]), "a 2.m4a")
        XCTAssertEqual(ShareInbox.mediaType(["public.plain-text", "public.mpeg-4-audio"]), "public.mpeg-4-audio")
        XCTAssertNil(ShareInbox.mediaType(["public.plain-text"]))
        XCTAssertTrue(ShareInbox.claim(root: nil).isEmpty)   // no App Group entitlement
    }
}
