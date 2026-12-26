import XCTest

/// The glossary, enforced on the shipped strings (the three .lproj folders are copied into the test bundle).
final class LocalizationBlacklistTests: XCTestCase {
    private func strings(_ lang: String) throws -> [String: String] {
        let url = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "Localizable", withExtension: "strings", subdirectory: "\(lang).lproj"), lang)
        return try XCTUnwrap(NSDictionary(contentsOf: url) as? [String: String], "unreadable: \(url.path)")
    }

    /// Taiwan wording, raw jargon and 「」 quotes have no place in Simplified Chinese.
    func testSimplifiedChinese() throws {
        let banned = ["逐字稿", "場次", "场次", "資料庫", "资料库", "執行緒", "記憶體", "滑桿", "Podcast", "「", "」"]
        for (key, value) in try strings("zh-Hans") {
            for word in banned { XCTAssertFalse(value.contains(word), "zh-Hans \(key) contains \(word): \(value)") }
        }
    }

    /// The Notes feature is gone: no string still offers it.
    func testNoNotesWording() throws {
        for lang in ["en", "zh-Hant", "zh-Hans"] {
            for (key, value) in try strings(lang) {
                XCTAssertFalse(value.contains("筆記") || value.contains("笔记"), "\(lang) \(key): \(value)")
            }
        }
    }

    /// The queue pauses at 5 % too (iOS reports 5 % steps): no "below 5 %".
    func testBatteryPauseWordingIncludesFivePercent() throws {
        for (lang, inclusive) in [("en", "5% or less"), ("zh-Hant", "5% 以下"), ("zh-Hans", "5% 以下")] {
            let value = try XCTUnwrap(try strings(lang)["queue_paused_battery"])
            XCTAssertTrue(value.contains(inclusive), "\(lang): \(value)")
        }
    }

    /// A meeting that waits because of the battery says so in every language, in few enough words for its pill.
    func testLowBatteryRowWording() throws {
        for (lang, battery, paused) in [("en", "battery", "Paused"), ("zh-Hant", "電量", "暫停"), ("zh-Hans", "电量", "暂停")] {
            let value = try XCTUnwrap(try strings(lang)[WaitingFor.battery.status])
            XCTAssertTrue(value.contains(battery) && value.contains(paused) && value.count <= 20, "\(lang): \(value)")
        }
    }

    /// 「應用程序」 is Mainland wording: Taiwan says 「應用程式」.
    func testTaiwanWordingForApp() throws {
        for (key, value) in try strings("zh-Hant") { XCTAssertFalse(value.contains("應用程序"), "zh-Hant \(key): \(value)") }
    }

    /// The three locales offer the same keys.
    func testLocaleKeyParity() throws {
        let en = Set(try strings("en").keys)
        for lang in ["zh-Hant", "zh-Hans"] {
            XCTAssertEqual(en.symmetricDifference(try strings(lang).keys).sorted(), [], lang)
        }
        // Removed second-LLM Ask download status string must not reappear; search-only label exists without Ask.
        for lang in ["en", "zh-Hant", "zh-Hans"] {
            let s = try strings(lang)
            XCTAssertNil(s["download_ask_p"], "\(lang) still defines download_ask_p")
            XCTAssertNil(s["reader_model_e4b_ram"], "\(lang) still defines reader_model_e4b_ram")
            XCTAssertNil(s["reader_model_hint"], "\(lang) still defines reader_model_hint")
            let searchOnly = try XCTUnwrap(s["dl_consent_search_only"], "\(lang) missing dl_consent_search_only")
            XCTAssertFalse(searchOnly.contains("Ask") || searchOnly.contains("提問") || searchOnly.contains("提问"), "\(lang) search-only mentions Ask: \(searchOnly)")
        }
    }
}
