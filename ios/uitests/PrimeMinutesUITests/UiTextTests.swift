import XCTest

/// Display rules (App/UiText.swift as it ships) and the foreground queue restart.
final class UiTextTests: XCTestCase {
    private let taipei = TimeZone(identifier: "Asia/Taipei")!
    private let when = Date(timeIntervalSince1970: 1_797_919_200) // 2026-12-22 14:00 +08

    /// An English interface must not read a Chinese date, whatever the device's region is.
    func testDateFollowsAppLanguage() {
        let en = UiText.dateTime(when, locale: Locale(identifier: "en_US"), timeZone: taipei)
        XCTAssertTrue(en.contains("Dec 22, 2026"), en)
        XCTAssertFalse(UiText.hasHan(en), en)
        XCTAssertTrue(UiText.dateTime(when, locale: Locale(identifier: "zh-Hant-TW"), timeZone: taipei).contains("2026年12月22日"))
    }

    func testHanSpaces() {
        XCTAssertEqual(UiText.stripHanSpaces("他們要搬 家了"), "他們要搬家了")
        XCTAssertEqual(UiText.stripHanSpaces("使用 Wi-Fi 下載 the model"), "使用 Wi-Fi 下載 the model")
    }

    func testRepeatedCitations() {
        XCTAssertEqual(UiText.dedupCites("甲 [1:27]。乙 [1:27]。丙 [2:00]。"), "甲 [1:27]。乙。丙 [2:00]。")
    }

    func testMostlyEnglish() {
        XCTAssertTrue(UiText.mostlyEnglish(["We will ship on Friday.", "好"]))
        XCTAssertFalse(UiText.mostlyEnglish(["我們週五出貨，用 Wi-Fi 更新。"]))
        XCTAssertFalse(UiText.mostlyEnglish([String]()))
    }

    /// A job the system stopped in the background goes on when the app comes back (BGContinuedProcessingTask expiry
    /// cannot be provoked on a simulator, so this guards the call itself).
    func testForegroundDrainsTheQueue() throws {
        let url = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "App", withExtension: "swift"))
        let app = try String(contentsOf: url, encoding: .utf8)
        let line = try XCTUnwrap(app.components(separatedBy: "\n").first { $0.contains(".onChange(of: phase)") })
        let active = try XCTUnwrap(line.components(separatedBy: "phase == .active").last)
        XCTAssertTrue(active.contains("runner.cameToFront()"), line)
    }

    func testAnswerBoldHasNoRawMarkers() {
        let out = UiText.emphasized(AttributedString("結論：**下週出貨**，負責人 **A**。2 ** 3、**沒收尾"))
        XCTAssertEqual(String(out.characters), "結論：下週出貨，負責人 A。2 ** 3、**沒收尾")
        let bold = out.runs.filter { $0.inlinePresentationIntent == .stronglyEmphasized }.map { String(out[$0.range].characters) }
        XCTAssertEqual(bold, ["下週出貨", "A"])
        XCTAssertEqual(String(UiText.emphasized(AttributedString("**a\nb**")).characters), "**a\nb**")
    }
}
