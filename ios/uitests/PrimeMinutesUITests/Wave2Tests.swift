import XCTest

/// UI/UX wave 2's pure logic (App/AskCite.swift, App/QueueResume.swift): no app, no models.
final class Wave2Tests: XCTestCase {
    /// iPhone 17e Q5: `[[4]]` written while the turn has one excerpt.
    func testMalformedCitationIsRepaired() {
        XCTAssertEqual(AskCite.normalize("預算 [[4]]。", known: [1], current: [1]), "預算 [[1]]。")
        XCTAssertEqual(AskCite.normalize("【4】", known: [1], current: [1]), "[[1]]")
        XCTAssertEqual(AskCite.normalize("a [[1, 2]] b", known: [1, 2], current: [1, 2]), "a [[1]][[2]] b")
        XCTAssertEqual(AskCite.normalize("[[1]]", known: [1], current: [1]), "[[1]]")
        // A plain "[3]" in the text, and an unknown tag with two excerpts, are not guesses to make.
        XCTAssertEqual(AskCite.normalize("item [3]", known: [1], current: [1]), "item [3]")
        XCTAssertEqual(AskCite.normalize("[[4]]", known: [1, 2], current: [1, 2]), "[[4]]")
    }

    /// iPhone 17e Q2: the one passage naming 轟趴館 survives the budget, in Chinese and in English.
    func testRareWordPassageLeads() {
        let zh = ["預算下週討論", "天氣很好", "交通車八點出發", "午餐訂便當", "那家轟趴館一天八千到一萬", "散會"]
        XCTAssertEqual(AskCite.anchored(zh, question: "轟趴館租一天大約要多少錢？", fold: { $0 }, text: { $0 }).first, zh[4])
        let en = ["the budget is next week", "nice weather", "the Kingfisher venue costs ten thousand"]
        XCTAssertEqual(AskCite.anchored(en, question: "How much is Kingfisher?", fold: { $0 }, text: { $0 }).first, en[2])
        XCTAssertEqual(AskCite.anchored(zh, question: "多少？", fold: { $0 }, text: { $0 }), zh)
    }

    func testStepsOnlyAdvanceOnceTheTranscriptIsDone() {
        XCTAssertEqual(JobStage.advance(1, to: 3), 1)   // the reader's notes during transcription
        XCTAssertEqual(JobStage.advance(2, to: 3), 3)
        XCTAssertEqual(JobStage.advance(4, to: 3), 4)
    }

    func testARunMarkLeftBehindIsReportedOnce() {
        let d = UserDefaults(suiteName: "wave2")!
        defer { d.removePersistentDomain(forName: "wave2") }
        XCTAssertFalse(RunMarker.take(d))
        d.set(true, forKey: RunMarker.recording)
        XCTAssertTrue(RunMarker.take(d)); XCTAssertFalse(RunMarker.take(d))
    }

    func testRecordingStopsUnder80MB() {
        XCTAssertTrue(DiskGuard.mustStop(free: 79_999_999))
        for ok in [nil, 0, 80_000_000] as [Int64?] { XCTAssertFalse(DiskGuard.mustStop(free: ok), "\(String(describing: ok))") }
    }
}
