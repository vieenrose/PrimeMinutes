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
        XCTAssertTrue(plan.next(i, now: t0 + 8).isEmpty)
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

    func testSharedNamesAndTypes() {
        XCTAssertEqual(ShareInbox.safeName("../.x/y:z", fallbackExtension: "m4a"), "y-z.m4a")
        XCTAssertEqual(ShareInbox.unique("a.m4a", taken: ["a.m4a"]), "a 2.m4a")
        XCTAssertEqual(ShareInbox.mediaType(["public.plain-text", "public.mpeg-4-audio"]), "public.mpeg-4-audio")
        XCTAssertNil(ShareInbox.mediaType(["public.plain-text"]))
    }
}
