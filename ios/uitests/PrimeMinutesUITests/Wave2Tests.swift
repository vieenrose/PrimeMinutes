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

    // MARK: - PR #72 review

    /// A call holds the input (0 Hz, installTap would raise) and a route change during it leaves the tap alone.
    func testNoTapOnADeadInput() {
        XCTAssertFalse(MicTap.usable(sampleRate: 0, channels: 1))
        XCTAssertFalse(MicTap.usable(sampleRate: 48_000, channels: 0))
        XCTAssertTrue(MicTap.usable(sampleRate: 48_000, channels: 1))
        XCTAssertFalse(MicTap.retapsOnRouteChange(interrupted: true))
        XCTAssertTrue(MicTap.retapsOnRouteChange(interrupted: false))
    }

    /// The shipped starters and ordinary questions name nothing: they reorder nothing.
    func testGenericQuestionsHaveNoAnchors() throws {
        var questions = ["預算是誰負責的？", "最近做了哪些決定？", "What topics keep coming up?"]
        for lang in ["en", "zh-Hant", "zh-Hans"] {
            let url = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "Localizable", withExtension: "strings", subdirectory: "\(lang).lproj"))
            let all = try XCTUnwrap(NSDictionary(contentsOf: url) as? [String: String])
            let starters = all.filter { $0.key.hasPrefix("ask_starter_") }
            XCTAssertEqual(starters.count, 6, lang)
            questions += starters.values
        }
        let passages = ["天氣很好", "交通車八點出發", "決議：預算由財務組負責，下週定案", "最近的話題很多，還有哪些問題", "the topics keep coming up, what was decided"]
        for q in questions {
            XCTAssertEqual(AskCite.anchors(q, fold: { $0 }), [], q)
            XCTAssertEqual(AskCite.anchored(passages, question: q, fold: { $0 }, text: { $0 }), passages, q)
        }
        XCTAssertTrue(AskCite.anchors("轟趴館租一天大約要多少錢？", fold: { $0 }).contains("轟趴館"))
    }

    func testLatinAnchorsAreWholeWords() {
        let xs = ["nice weather", "the party was long", "we bought modern art"]
        XCTAssertEqual(AskCite.anchored(xs, question: "Cart?", fold: { $0 }, text: { $0 }), xs)
        XCTAssertEqual(AskCite.anchored(["a startling fact", "the star joined"], question: "Who is Star?", fold: { $0 }, text: { $0 }).first, "the star joined")
    }

    /// The routed meetings are reordered among themselves: an unrouted passage stays behind them.
    func testAnUnroutedPassageNeverJumpsTheRoutedOnes() {
        let xs = ["routed one", "routed Kingfisher", "other", "other Kingfisher"]
        XCTAssertEqual(AskCite.anchored(xs, question: "Kingfisher?", fold: { $0 }, text: { $0 }, routed: { $0.hasPrefix("routed") }),
                       ["routed Kingfisher", "routed one", "other Kingfisher", "other"])
    }

    /// iPhone 17e Q4 / Q6: an English question on a Chinese meeting.
    func testEnglishQuestionOnEnglishAndChinesePassages() {
        let en = ["the leaders give speeches", "the venue is booked"], zh = ["建議由總經理致詞", "股票與保本的比例", "OK"]
        XCTAssertEqual(AskCite.noteShare(questionIsEnglish: true), 0.15)
        XCTAssertNil(AskCite.noteShare(questionIsEnglish: false))
        XCTAssertTrue(AskCite.usesKeywords(questionIsEnglish: true, densePassages: en))
        XCTAssertFalse(AskCite.usesKeywords(questionIsEnglish: true, densePassages: zh))
        XCTAssertTrue(AskCite.usesKeywords(questionIsEnglish: true, densePassages: []))   // not indexed: keywords are all there is
        XCTAssertTrue(AskCite.usesKeywords(questionIsEnglish: false, densePassages: zh))
        XCTAssertTrue(AskCite.systemPrompt("Base.", answerKey: "en").contains("answer in English"))
        XCTAssertEqual(AskCite.systemPrompt("Base.", answerKey: "zh-Hant"), "Base.")
    }

    func testOnlyAnOverflowIsAQuestionTooLong() {
        for m in ["prompt does not fit", "Input token ids are too long", "exceeds the context window"] { XCTAssertTrue(AskCite.isContextError(m), m) }
        for m in ["one-pass prefill failed (-1)", "prefill cancelled: does not fit", "failed to create context", "timeout exceeded"] { XCTAssertFalse(AskCite.isContextError(m), m) }
    }

    /// A note and a transcript line at the same second: citing the note keeps the line listed (by position, not id).
    func testUncitedIsByPosition() {
        XCTAssertEqual(AskCite.uncited(excerpts: 2, pool: 2, cited: [0]), [1])
        XCTAssertEqual(AskCite.uncited(excerpts: 2, pool: 5, cited: [0, 4]), [0])
    }

    func testBothCitationLinksHaveASecond() {
        XCTAssertEqual(AskCite.seconds(of: URL(string: "vox://75")!), 75)
        XCTAssertEqual(AskCite.seconds(of: URL(string: "voxask://\(UUID().uuidString)/90")!), 90)
        XCTAssertNil(AskCite.seconds(of: URL(string: "https://example.com/3")!))
    }

    func testACorruptFileIsPermanentOnTheSecondOpenAndThenNotWork() {
        XCTAssertFalse(MediaCheck.isPermanent(failedOpens: 1))
        XCTAssertTrue(MediaCheck.isPermanent(failedOpens: 2))
        XCTAssertTrue(MediaCheck.isWork(corrupt: nil))
        XCTAssertFalse(MediaCheck.isWork(corrupt: true))
    }

    func testRetiredGemmaFoldersCleanedUnconditionally() throws {
        let fm = FileManager.default
        let tmp = fm.temporaryDirectory.appendingPathComponent("pm-retire-\(UUID().uuidString)")
        defer { try? fm.removeItem(at: tmp) }
        // No prime6-v2-rc2 folder present (e.g. 4 GB iPhone or tight-storage 6 GB iPhone before downloading Prime6 v2)
        for d in ["E2B", "E4B", "E4B-v2", "prime6-2gb", "nemo", "embed-gemma2-270m"] {
            let dir = tmp.appendingPathComponent(d)
            try fm.createDirectory(at: dir, withIntermediateDirectories: true)
            try Data("cache".utf8).write(to: dir.appendingPathComponent("weights.xnnpack_cache"))
        }
        let removed = ReaderChoice.reclaimRetired(in: tmp)
        XCTAssertEqual(Set(removed), Set(["E2B", "E4B", "E4B-v2"]))
        for d in ["E2B", "E4B", "E4B-v2"] {
            XCTAssertFalse(fm.fileExists(atPath: tmp.appendingPathComponent(d).path), d)
        }
        for d in ["prime6-2gb", "nemo", "embed-gemma2-270m"] {
            XCTAssertTrue(fm.fileExists(atPath: tmp.appendingPathComponent(d).path), d)
        }
    }

    func testSearchAskPackCountsOnlyEmbedHostAndRoutesToRc2() {
        let embedBytes: Int64 = 70_257_800 + 89_540_120 + 4_689_013
        XCTAssertEqual(DownloadPlan.searchPackBytes(embedReady: false, embedBytes: embedBytes), embedBytes)
        XCTAssertEqual(SizeFormat.bytes(DownloadPlan.searchPackBytes(embedReady: false, embedBytes: embedBytes)), "164 MB")
        XCTAssertEqual(DownloadPlan.searchPackBytes(embedReady: true, embedBytes: embedBytes), 0)
        XCTAssertEqual(DownloadPlan.searchPackLabelKey(summarizerSupported: true), "dl_consent_search_pack")
        XCTAssertEqual(DownloadPlan.searchPackLabelKey(summarizerSupported: false), "dl_consent_search_only")
        XCTAssertEqual(ReaderChoiceGate.base, "prime6-v2-rc2")
        XCTAssertEqual(ReaderChoiceGate.resolve("E2B", offered: ["prime6-v2-rc2"]), "prime6-v2-rc2")
        XCTAssertEqual(ReaderChoiceGate.resolve("E4B-v2", offered: ["prime6-v2-rc2"]), "prime6-v2-rc2")
    }
}
