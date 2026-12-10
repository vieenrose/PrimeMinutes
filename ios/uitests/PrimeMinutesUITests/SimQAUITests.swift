import XCTest

/// Simulator-only QA of the DEV app (bundle tw.com.pesi.primeminutes, built with ios/native/build_app.sh, DEV=1): the Settings
/// sheet, the four appearances and the library → meeting flow, with no system permission alert in the way.
/// Never runs on a phone: setUp skips unless the target is the simulator (UI Automation on a physical device needs the owner).
/// Run: zsh ios/uitests/sim.zsh   (boots the simulator, seeds the demo meeting, runs this class, checks status.log).
///
/// Why the alerts are gone: a scripted run sets VOX_UITEST=1, which makes `Dev.quiet` true, so the app never calls
/// UNUserNotificationCenter.requestAuthorization / CNContactStore.requestAccess on its own (notifications cannot be
/// granted with `simctl privacy`). The interruption monitor and the SpringBoard probe below are the safety net: a
/// system alert that still appears is dismissed so the run goes on, and `assertNoAlerts` fails the test that saw it.
final class SimQAUITests: XCTestCase {
    let app = XCUIApplication(bundleIdentifier: "tw.com.pesi.primeminutes")
    let springboard = XCUIApplication(bundleIdentifier: "com.apple.springboard")
    var alertsSeen: [String] = []

    override func setUpWithError() throws {
        #if !targetEnvironment(simulator)
        throw XCTSkip("simulator only")
        #endif
        continueAfterFailure = true
        alertsSeen = []
        addUIInterruptionMonitor(withDescription: "system permission alert") { [weak self] alert in
            self?.alertsSeen.append(alert.label)
            for l in ["Don’t Allow", "Don't Allow", "Not Now", "Cancel", "OK"] where alert.buttons[l].exists { alert.buttons[l].tap(); return true }
            return false
        }
    }

    func launch(_ extra: [String: String] = [:]) {
        app.terminate()
        app.launchEnvironment = ["VOX_DEV": "1", "VOX_UITEST": "1", "VOX_ONLY": "D0AB1E00", "VOX_UILANG": "en", "VOX_THEME": "light"].merging(extra) { $1 }
        app.launch()
        XCTAssertTrue(app.wait(for: .runningForeground, timeout: 30), "app in the foreground")
        sleep(3)
        let later = app.buttons["Later"]; if later.exists { later.tap(); sleep(1) }   // the model-download prompt (not shown while VOX_UITEST is set; kept for a run without it)
    }

    func shot(_ name: String) {
        let a = XCTAttachment(screenshot: XCUIScreen.main.screenshot()); a.name = name; a.lifetime = .keepAlways; add(a)
    }

    /// Alerts from SpringBoard (notifications, contacts, microphone, …) currently on screen.
    func systemAlerts() -> [String] { springboard.alerts.allElementsBoundByIndex.map(\.label) }
    func assertNoAlerts(_ when: String, file: StaticString = #filePath, line: UInt = #line) {
        let now = systemAlerts() + alertsSeen
        if !now.isEmpty { shot("alert-" + when) }
        XCTAssertTrue(now.isEmpty, "a system permission alert opened \(when): \(now)", file: file, line: line)
        for a in springboard.alerts.allElementsBoundByIndex { for l in ["Don’t Allow", "Don't Allow", "Not Now", "OK"] where a.buttons[l].exists { a.buttons[l].tap(); break } }
        alertsSeen.removeAll()   // one alert fails the check that saw it, not every check after it
    }

    /// Mean luminance (0…255) of the screen: the light, e-ink and dark appearances are told apart by it.
    func meanLuminance() -> Double {
        guard let cg = XCUIScreen.main.screenshot().image.cgImage else { return -1 }
        let w = 16, h = 16; var px = [UInt8](repeating: 0, count: w * h * 4)
        guard let ctx = CGContext(data: &px, width: w, height: h, bitsPerComponent: 8, bytesPerRow: w * 4, space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return -1 }
        ctx.interpolationQuality = .medium; ctx.draw(cg, in: CGRect(x: 0, y: 0, width: w, height: h))
        var sum = 0.0; for i in 0..<w * h { sum += 0.299 * Double(px[i * 4]) + 0.587 * Double(px[i * 4 + 1]) + 0.114 * Double(px[i * 4 + 2]) }
        return sum / Double(w * h)
    }

    func scrollTo(_ e: XCUIElement, max n: Int = 8) { var i = 0; while !e.isHittable && i < n { app.swipeUp(); i += 1 } }

    // MARK: Settings sheet (matrix U4)

    /// VOX_SETTINGS opens the sheet at launch: it comes up, no alert covers it, the background-check toggle (which asks
    /// for notifications on a normal device) flips both ways without one, and Done closes it.
    func testSettingsSheetNoPermissionAlert() {
        launch(["VOX_SETTINGS": "1"])
        let done = app.buttons["Done"]
        XCTAssertTrue(done.waitForExistence(timeout: 20), "Settings sheet is up"); shot("settings-open")
        assertNoAlerts("when Settings opened")
        let bg = app.switches["settings-sub-bg-check"]
        scrollTo(bg); XCTAssertTrue(bg.waitForExistence(timeout: 10), "background check toggle")
        let was = bg.value as? String
        bg.coordinate(withNormalizedOffset: CGVector(dx: 0.92, dy: 0.5)).tap(); sleep(2); app.tap()   // the knob, at the row's trailing edge   // `app.tap()` gives the interruption monitor an interaction to react to
        assertNoAlerts("after turning the background check on")
        XCTAssertNotEqual(bg.value as? String, was, "the toggle moved")
        if bg.isHittable { bg.coordinate(withNormalizedOffset: CGVector(dx: 0.92, dy: 0.5)).tap(); sleep(1) }
        assertNoAlerts("after turning it back")
        shot("settings-after-toggle")
        app.swipeDown(); app.swipeDown(); app.swipeDown()
        if done.isHittable { done.tap() }
        XCTAssertTrue(done.waitForNonExistence(timeout: 10), "Done closed the sheet")
    }

    /// The library's gear button opens the same sheet by tap; the appearance picker offers Auto / Light / Dark / E-ink.
    func testSettingsFromLibraryTap() {
        launch()
        let gear = app.buttons["Settings"]
        XCTAssertTrue(gear.waitForExistence(timeout: 20), "gear button in the library"); gear.tap()
        XCTAssertTrue(app.buttons["Done"].waitForExistence(timeout: 15), "Settings sheet up after the tap"); shot("settings-tap")
        for t in ["Auto", "Light", "Dark", "E-ink"] { XCTAssertTrue(app.buttons[t].waitForExistence(timeout: 10), "appearance picker offers \(t)") }
        assertNoAlerts("in Settings")
        app.buttons["Done"].tap()
    }

    // MARK: Appearance (matrix U4)

    func testAppearances() {
        var lum: [String: Double] = [:]
        for theme in ["light", "dark", "eink"] {
            launch(["VOX_THEME": theme]); shot("library-" + theme); lum[theme] = meanLuminance()
            assertNoAlerts("in the \(theme) library")
        }
        let l = lum["light"] ?? -1, d = lum["dark"] ?? -1, e = lum["eink"] ?? -1
        add(XCTAttachment(string: "mean luminance light=\(l) dark=\(d) eink=\(e)"))
        XCTAssertGreaterThan(l, 150, "light is light (\(l))"); XCTAssertLessThan(d, 90, "dark is dark (\(d))"); XCTAssertGreaterThan(e, 150, "e-ink is a light theme (\(e))")
        // the picker in Settings shows the one in use
        launch(["VOX_THEME": "eink", "VOX_SETTINGS": "1"]); shot("settings-eink")
        XCTAssertTrue(app.buttons["Done"].waitForExistence(timeout: 20)); assertNoAlerts("in the e-ink Settings")
        let einkButton = app.buttons["E-ink"]
        XCTAssertTrue(einkButton.waitForExistence(timeout: 10), "E-ink in the appearance picker")
        XCTAssertTrue(einkButton.isSelected, "the picker shows E-ink as the one in use")
        XCTAssertFalse(app.buttons["Light"].isSelected, "and not Light")
    }

    // MARK: Library → meeting (demo meeting seeded by sim.zsh)

    func testLibraryOpensSeededMeeting() {
        launch()
        let row = app.staticTexts["Sim QA meeting"].firstMatch
        XCTAssertTrue(row.waitForExistence(timeout: 20), "seeded meeting listed"); shot("library-seeded")
        row.tap()
        XCTAssertTrue(app.staticTexts.containing(NSPredicate(format: "label CONTAINS %@", "budget")).firstMatch.waitForExistence(timeout: 15), "meeting opens with its text"); shot("meeting-open")
        assertNoAlerts("in the meeting")
        if app.navigationBars.buttons.firstMatch.exists { app.navigationBars.buttons.firstMatch.tap() }
        XCTAssertTrue(app.staticTexts["Sim QA meeting"].firstMatch.waitForExistence(timeout: 10), "back in the library")
    }

    // MARK: PDF (F9): VOX_PDFCHECK renders the PDF and inspects it with PDFKit; sim.zsh reads the verdict from status.log.
    func testPdfCheckHook() {
        launch(["VOX_PDFCHECK": "1"])
        let v = app.staticTexts["vox-pdfcheck"]
        XCTAssertTrue(v.waitForExistence(timeout: 30), "PdfCheck published its verdict"); shot("pdfcheck")
        XCTAssertTrue(v.label.hasPrefix("PASS"), "PDF links: \(v.label)")
        assertNoAlerts("during the PDF check")
    }
}
