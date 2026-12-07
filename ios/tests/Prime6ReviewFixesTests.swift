import XCTest
@testable import PrimeMinutes

final class Prime6ReviewFixesTests: XCTestCase {
    func testPrime6SmallPinnedAndOfferedBelow7GiB() {
        XCTAssertTrue(ReaderModel.prime6Small.pinned)
        XCTAssertEqual(ReaderModel.prime6Small.rev, "c740721fddc6dfc27e44af031b9f7e4c3ab9f11e")
        let fourGiB: UInt64 = 4 << 30
        let offered4 = ReaderModel.offered(physical: fourGiB)
        XCTAssertEqual(offered4.map(\.id), [ReaderModel.prime6SmallId])
        let eightGiB: UInt64 = 8 << 30
        let offered8 = ReaderModel.offered(physical: eightGiB)
        XCTAssertEqual(offered8.map(\.id), [ReaderModel.prime6Id])
    }

    func testE2bAndE4bCardNotDefault() {
        XCTAssertEqual(ReaderModel.e2b.card.name, "gemma4-meeting-agent-zh")
        XCTAssertEqual(ReaderModel.e4b.card.name, "gemma4-meeting-agent-zh")
        XCTAssertEqual(ReaderModel.e4bV2.card.name, "gemma4-meeting-agent-zh")
        XCTAssertEqual(ReaderModel.prime6.card.name, "prime6-3.5gb-v6")
        XCTAssertEqual(ReaderModel.prime6Small.card.name, "prime6-2gb-v6")
    }

    func testBriefWriterPreservesKvBeforeTranscriptTitle() {
        final class MockOnePassLlm: OnePassLlm {
            var template: ChatTemplate { ModelCard.default.template }
            var seqLength: Int = 0
            var resetCount = 0
            var hardResetCount = 0
            var resetBeforeAppend: Int?
            var hardResetBeforeAppend: Int?

            func tokenize(_ text: String, special: Bool) -> [Int] { Array(repeating: 1, count: max(1, text.count / 4)) }
            func append(_ tokens: [Int]) -> Int {
                if resetBeforeAppend == nil { resetBeforeAppend = resetCount }
                if hardResetBeforeAppend == nil { hardResetBeforeAppend = hardResetCount }
                seqLength += tokens.count
                return seqLength
            }
            func generateContinue(maxTokens: Int, stop: String, temp: Float, onToken: (String) -> Void) -> String { "Test Title" }
            func generateGuarded(maxTokens: Int, stop: String, sampler: ModelCard.Sampler, ban: Set<Int>, guard: GenerationGuard?, onToken: (String) -> Void) -> String { "Test Title" }
            func idsContaining(_ chars: String) -> Set<Int> { [] }
            func reset() { resetCount += 1; seqLength = 0 }
            func hardReset() { hardResetCount += 1; seqLength = 0 }
            func cancel() {}
        }

        let llm = MockOnePassLlm()
        let base = ModelCard.load("prime6-2gb-v6")
        let titleCard = ModelCard.TitleCard(prompt: "Title: {transcript}", maxTokens: 16, source: .transcript, excludeChars: "", stop: nil, stripPrefix: nil, maxChars: 60)
        let card = ModelCard(name: base.name, mode: base.mode, template: base.template, sampler: base.sampler, systemHeader: base.systemHeader, onePass: base.onePass, brief: base.brief, title: titleCard, ask: base.ask, prose: base.prose)
        let title = BriefWriter.titleCall(llm: llm, card: card, ctx: 4096, transcript: "Hello world", outline: "")
        XCTAssertEqual(title, "Test Title")
        XCTAssertEqual(llm.resetBeforeAppend, 1)
        XCTAssertEqual(llm.hardResetBeforeAppend, 0)
        XCTAssertEqual(llm.hardResetCount, 1)
    }
}
