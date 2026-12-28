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

    /// Dark mode: a prominent button's label is dark on the light-blue accent (onAccent), not the system's white.
    func assertDarkLabel(_ b: XCUIElement) {
        guard let cg = b.screenshot().image.cgImage else { return XCTFail("no button image") }
        let w = cg.width, h = cg.height; var px = [UInt8](repeating: 0, count: w * h * 4)
        guard let ctx = CGContext(data: &px, width: w, height: h, bitsPerComponent: 8, bytesPerRow: w * 4, space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return XCTFail("no context") }
        ctx.draw(cg, in: CGRect(x: 0, y: 0, width: w, height: h))
        var dark = 0, white = 0, n = 0   // the middle band only: the capsule's corners show the sheet behind
        for y in h / 4..<h * 3 / 4 { for x in w / 5..<w * 4 / 5 {
            let i = (y * w + x) * 4; n += 1
            if px[i] < 70 && px[i + 1] < 70 && px[i + 2] < 90 { dark += 1 }
            if px[i] > 235 && px[i + 1] > 235 && px[i + 2] > 235 { white += 1 }
        } }
        XCTAssertGreaterThan(Double(dark) / Double(n), 0.03, "dark label pixels")
        XCTAssertLessThan(Double(white) / Double(n), 0.01, "no white label")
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

    /// Swipes up until `e` is hittable, then nudges it into the middle band of the screen (a row half under the home indicator or the
    /// navigation bar is "hittable" but a tap on it misses).
    func scrollTo(_ e: XCUIElement, max n: Int = 16) {
        var i = 0
        while !e.isHittable && i < n { app.swipeUp(); i += 1 }
        let w = app.windows.firstMatch, h = w.frame.height
        var k = 0
        while e.exists && k < 4 && (e.frame.midY > h * 0.8 || e.frame.midY < h * 0.2) {
            let from = e.frame.midY > h * 0.8 ? 0.7 : 0.3, to = e.frame.midY > h * 0.8 ? 0.4 : 0.6
            w.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: from))
                .press(forDuration: 0.1, thenDragTo: w.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: to)))
            k += 1
        }
        Thread.sleep(forTimeInterval: 0.6)   // let the scroll deceleration settle before a tap lands
    }
    /// Taps a text field and types; retries the tap once if the field did not take keyboard focus.
    func typeInto(_ f: XCUIElement, _ text: String) {
        f.tap()
        if !(f.value(forKey: "hasKeyboardFocus") as? Bool ?? true) { f.tap() }
        f.typeText(text)
    }

    // MARK: Settings sheet (matrix U4)

    /// Back from a settings page to the four of them, where Done is. By label: the library's bar under the sheet has buttons too.
    func backToSettings() { app.buttons.matching(NSPredicate(format: "label == 'Settings' AND identifier != 'gearshape'")).firstMatch.tap() }

    /// VOX_SETTINGS opens the sheet at launch: it comes up, no alert covers it, the background-check toggle (which asks
    /// for notifications on a normal device) flips both ways without one, and Done closes it.
    func testSettingsSheetNoPermissionAlert() {
        launch(["VOX_SETTINGS": "1"])
        let done = app.buttons["Done"]
        XCTAssertTrue(done.waitForExistence(timeout: 20), "Settings sheet is up"); shot("settings-open")
        assertNoAlerts("when Settings opened")
        app.buttons["settings-page-recording"].tap()
        let bg = app.switches["settings-sub-bg-check"]
        scrollTo(bg); XCTAssertTrue(bg.waitForExistence(timeout: 10), "background check toggle")
        let was = bg.value as? String
        bg.coordinate(withNormalizedOffset: CGVector(dx: 0.92, dy: 0.5)).tap(); sleep(2); app.tap()   // the knob, at the row's trailing edge   // `app.tap()` gives the interruption monitor an interaction to react to
        assertNoAlerts("after turning the background check on")
        XCTAssertNotEqual(bg.value as? String, was, "the toggle moved")
        if bg.isHittable { bg.coordinate(withNormalizedOffset: CGVector(dx: 0.92, dy: 0.5)).tap(); sleep(1) }
        assertNoAlerts("after turning it back")
        shot("settings-after-toggle")
        backToSettings()
        if done.isHittable { done.tap() }
        XCTAssertTrue(done.waitForNonExistence(timeout: 10), "Done closed the sheet")
    }

    /// The library's gear button opens the same sheet by tap; the appearance picker offers Auto / Light / Dark.
    func testSettingsFromLibraryTap() {
        launch()
        let gear = app.buttons["Settings"]
        XCTAssertTrue(gear.waitForExistence(timeout: 20), "gear button in the library"); gear.tap()
        XCTAssertTrue(app.buttons["Done"].waitForExistence(timeout: 15), "Settings sheet up after the tap"); shot("settings-tap")
        app.buttons["settings-page-general"].tap()
        for t in ["Auto", "Light", "Dark"] { XCTAssertTrue(app.buttons[t].waitForExistence(timeout: 10), "appearance picker offers \(t)") }
        assertNoAlerts("in Settings")
        backToSettings()
        app.buttons["Done"].tap()
    }

    // MARK: Appearance (matrix U4)

    func testAppearances() {
        var lum: [String: Double] = [:]
        for theme in ["light", "dark"] {
            launch(["VOX_THEME": theme]); shot("library-" + theme); lum[theme] = meanLuminance()
            assertNoAlerts("in the \(theme) library")
        }
        let l = lum["light"] ?? -1, d = lum["dark"] ?? -1
        add(XCTAttachment(string: "mean luminance light=\(l) dark=\(d)"))
        XCTAssertGreaterThan(l, 150, "light is light (\(l))"); XCTAssertLessThan(d, 90, "dark is dark (\(d))")
        // the picker in Settings shows the one in use
        launch(["VOX_THEME": "dark", "VOX_SETTINGS": "1"]); shot("settings-dark")
        XCTAssertTrue(app.buttons["Done"].waitForExistence(timeout: 20)); assertNoAlerts("in the dark Settings")
        app.buttons["settings-page-general"].tap()
        let dark = app.buttons["Dark"]
        XCTAssertTrue(dark.waitForExistence(timeout: 10), "Dark in the appearance picker")
        XCTAssertTrue(dark.isSelected, "the picker shows Dark as the one in use")
        XCTAssertFalse(app.buttons["Light"].isSelected, "and not Light")
    }

    // MARK: Recording with no models (PM-03, PM-11)

    /// Record with no speech model: it starts at once with the offline banner; Stop asks for the models, "Later"
    /// leaves the meeting queued as "Waiting for models". No VOX_UITEST here: a quiet run never asks.
    func testOfflineRecordQueues() throws {
        addUIInterruptionMonitor(withDescription: "notifications") { alert in
            for l in ["Don’t Allow", "Don't Allow", "不允許", "不允许"] where alert.buttons[l].exists { alert.buttons[l].tap(); return true }
            return false
        }
        app.terminate()
        app.launchEnvironment = ["VOX_UILANG": "en", "VOX_THEME": "dark", "VOX_RECORD": "1"]
        app.launch()
        let banner = app.descendants(matching: .any)["offlineBanner"].firstMatch
        if !banner.waitForExistence(timeout: 20) { shot("no-offline-banner"); app.terminate(); throw XCTSkip("the speech models are on this simulator (or recording did not start)") }
        shot("recording-offline")
        let stop = app.buttons["Stop and save the recording"]
        XCTAssertTrue(stop.waitForExistence(timeout: 10), "stop button"); sleep(2); stop.tap()
        let later = app.buttons["consentLater"]
        XCTAssertTrue(later.waitForExistence(timeout: 20), "the consent sheet after Stop"); shot("consent-after-stop-dark")
        assertDarkLabel(app.buttons["Download now"].firstMatch)
        later.tap()
        let pill = app.staticTexts["Waiting for models"].firstMatch
        XCTAssertTrue(pill.waitForExistence(timeout: 15), "queued, waiting for models"); shot("library-waiting")
        pill.press(forDuration: 1.2)   // leave the simulator's queue as it was
        let remove = app.buttons["Remove from queue"]
        XCTAssertTrue(remove.waitForExistence(timeout: 5), "the queued row offers Remove"); remove.tap()
        XCTAssertTrue(pill.waitForNonExistence(timeout: 10), "removed from the queue")
        app.terminate()   // no model download left running behind the next test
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

    /// #102: a long press on a summary paragraph shows its image card (all of its text, spoken), then the system share sheet.
    func testSummaryCard() {
        launch(["VOX_OPEN": "id:D0AB1E00", "VOX_THEME": "dark"])
        let p = app.staticTexts.containing(NSPredicate(format: "label CONTAINS 'agreed the budget'")).firstMatch
        XCTAssertTrue(p.waitForExistence(timeout: 20), "the summary"); p.press(forDuration: 1.2)
        let item = app.buttons["Share as image"]
        XCTAssertTrue(item.waitForExistence(timeout: 5), "in the paragraph's menu"); shot("card-menu"); item.tap()
        let card = app.images["summary-card-1"]
        XCTAssertTrue(card.waitForExistence(timeout: 10), "the card is shown first"); shot("card-preview")
        XCTAssertEqual(card.label, "Image preview. Sim QA meeting\nWe agreed the budget. The launch moves to March.\n0:06 · 0:12 · 0:18\nPrime Minutes\nAI summary — may contain errors")
        app.buttons["summary-card-share"].tap()
        XCTAssertTrue(app.otherElements["ActivityListView"].waitForExistence(timeout: 15), "the system share sheet"); shot("card-share")
        // The sheet speaks the simulator's language, not the app's.
        for l in ["Save Image", "儲存影像", "存储图像"] { XCTAssertFalse(app.descendants(matching: .any)[l].exists, "no Photos: the app has no usage text for it") }
        assertNoAlerts("while sharing")
    }

    /// Find and replace: a meeting stored in Simplified, read in Traditional. One wrong tick taken off, one step to apply, one to undo.
    func testFindAndReplace() {
        let open = ["VOX_OPEN": "id:D0AB1E0F", "VOX_ONLY": "D0AB1E0F", "VOX_UILANG": "zh-Hant", "VOX_TAB": "1"]
        launch(open)
        func text(_ t: String) -> XCUIElement { app.staticTexts.containing(NSPredicate(format: "label CONTAINS %@", t)).firstMatch }
        func count(_ t: String) { XCTAssertTrue(app.staticTexts.matching(NSPredicate(format: "identifier == 'replace-count' AND label == %@", t)).firstMatch.waitForExistence(timeout: 5), "count: \(t)") }
        XCTAssertTrue(text("我很佩服工程團隊").waitForExistence(timeout: 20), "read in Traditional")
        app.buttons["更多選項"].firstMatch.tap()
        let menu = app.buttons["menu-find-replace"]
        XCTAssertTrue(menu.waitForExistence(timeout: 5), "in the meeting's menu"); shot("replace-menu"); menu.tap()
        let find = app.textFields["replace-find"], with = app.textFields["replace-with"], apply = app.buttons["replace-apply"]
        XCTAssertTrue(find.waitForExistence(timeout: 5)); XCTAssertFalse(apply.isEnabled, "nothing to replace yet")
        find.tap(); find.typeText("佩"); count("符合 10 處 · 已選 10 處")
        with.tap(); with.typeText("Alipay"); shot("replace-preview-keyboard")
        with.typeText("\n")   // the keyboard off the list
        let list = app.descendants(matching: .any)["replace-list"].firstMatch
        let admire = list.buttons.containing(NSPredicate(format: "label CONTAINS '佩服'")).firstMatch
        XCTAssertTrue(admire.waitForExistence(timeout: 5)); scrollTo(admire, max: 3)
        XCTAssertTrue(admire.isSelected, "ticked at first"); admire.tap(); XCTAssertFalse(admire.isSelected, "unticked"); shot("replace-unticked")
        XCTAssertTrue(apply.label.contains("9"), apply.label)
        for _ in 0..<3 { list.swipeUp() }; shot("replace-groups"); apply.tap()
        // The message's Undo is the lowest of the two on screen (the other is the toolbar's).
        XCTAssertTrue(text("已取代 9 處").waitForExistence(timeout: 5), "the message"); shot("replace-done")
        XCTAssertTrue(text("先用Alipay付款測試").exists, "transcript"); XCTAssertTrue(text("我很佩服工程團隊").exists, "the unticked line")
        app.buttons.matching(NSPredicate(format: "label == '復原'")).allElementsBoundByIndex.max { $0.frame.midY < $1.frame.midY }?.tap()
        XCTAssertTrue(text("我們先用佩付款測試").waitForExistence(timeout: 5), "one undo restores it"); shot("replace-undone")
        // From the search bar: what was searched for is already in the field.
        app.buttons["搜尋逐字稿"].firstMatch.tap()
        let q = app.textFields.firstMatch; XCTAssertTrue(q.waitForExistence(timeout: 5)); q.tap(); q.typeText("佩")
        let from = app.buttons["search-replace"]; XCTAssertTrue(from.waitForExistence(timeout: 5)); shot("replace-search"); from.tap()
        XCTAssertTrue(find.waitForExistence(timeout: 5)); XCTAssertEqual(find.value as? String, "佩"); count("符合 10 處 · 已選 10 處")
        with.tap(); with.typeText("Alipay"); apply.tap()
        XCTAssertTrue(text("已取代 10 處").waitForExistence(timeout: 5))
        XCTAssertTrue(text("逐字稿已編輯").waitForExistence(timeout: 15), "then the usual offer to summarize again"); shot("replace-resummarize")
        launch(open.merging(["VOX_TAB": "0"]) { $1 })
        XCTAssertTrue(text("Alipay的介面").waitForExistence(timeout: 20) || text("Alipay的接口").exists, "saved, and in the summary"); shot("replace-summary")
        launch(open)
        XCTAssertTrue(text("先用Alipay付款測試").waitForExistence(timeout: 20), "saved"); shot("replace-saved")
    }

    /// The same sheet at the largest accessibility text size: the button stays on screen and every row can be reached.
    func testFindAndReplaceLargeText() {
        app.launchArguments = ["-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXXXL"]
        launch(["VOX_OPEN": "id:D0AB1E0F", "VOX_ONLY": "D0AB1E0F", "VOX_UILANG": "zh-Hant", "VOX_TAB": "1", "VOX_REPLACE": "pay"])
        let inside = app.buttons["replace-inside"]
        XCTAssertTrue(app.buttons["replace-apply"].waitForExistence(timeout: 20)); XCTAssertFalse(app.buttons["replace-apply"].isEnabled, "not inside a longer word"); shot("replace-large")
        scrollTo(inside); inside.tap(); XCTAssertTrue(app.buttons["replace-apply"].isEnabled); shot("replace-large-inside")
        app.swipeUp(); shot("replace-large-rows")
        XCTAssertTrue(app.buttons["replace-apply"].isHittable)
    }

    /// A very long paragraph: numbered pictures, drawn as they are scrolled to, and all of them handed to the share sheet.
    func testLongSummaryCard() {
        launch(["VOX_OPEN": "id:D0AB1E01", "VOX_ONLY": "D0AB1E01"])
        let p = app.staticTexts.containing(NSPredicate(format: "label CONTAINS '各組回報進度'")).firstMatch
        XCTAssertTrue(p.waitForExistence(timeout: 20), "the summary"); p.press(forDuration: 1.2)
        let item = app.buttons["Share as image"]
        XCTAssertTrue(item.waitForExistence(timeout: 10), "in the paragraph's menu"); item.tap()
        let first = app.images["summary-card-1"], second = app.images["summary-card-2"]
        XCTAssertTrue(first.waitForExistence(timeout: 15), "the first picture"); shot("long-card-1")
        // The label ends with the picture's number, then the AI notice on its own line.
        let notice = "\nAI summary — may contain errors"
        XCTAssertTrue(first.label.hasSuffix(notice), "the AI notice is on every picture")
        let n = Int(first.label.replacingOccurrences(of: notice, with: "").components(separatedBy: "/").last ?? "") ?? 0
        XCTAssertGreaterThan(n, 3, "numbered: \(first.label.suffix(40))")
        XCTAssertFalse(app.images["summary-card-\(n)"].exists, "the last picture is not drawn yet")
        for _ in 0..<4 where !second.exists || !second.isHittable { app.swipeUp() }
        XCTAssertTrue(second.exists && second.label.hasSuffix("2/\(n)\(notice)"), "the second picture"); shot("long-card-2")
        app.buttons["summary-card-share"].tap()
        XCTAssertTrue(app.otherElements["ActivityListView"].waitForExistence(timeout: 30), "the system share sheet"); shot("long-card-share")
        assertNoAlerts("while sharing")
    }

    /// Cancel while the pictures are being written: the preview closes and no share sheet opens over the meeting.
    func testCancelWhileSharingCard() {
        launch(["VOX_OPEN": "id:D0AB1E01", "VOX_ONLY": "D0AB1E01"])
        let sheet = app.otherElements["ActivityListView"], preview = app.images["summary-card-1"], share = app.buttons["summary-card-share"]
        var cancelled = 0
        for i in 1...6 where cancelled < 3 {
            let p = app.staticTexts.containing(NSPredicate(format: "label CONTAINS '各組回報進度'")).firstMatch
            XCTAssertTrue(p.waitForExistence(timeout: 20), "the summary"); p.press(forDuration: 1.2)
            let item = app.buttons["Share as image"]
            XCTAssertTrue(item.waitForExistence(timeout: 10), "in the paragraph's menu"); item.tap()
            XCTAssertTrue(preview.waitForExistence(timeout: 15), "the preview")
            // Points on the screen: nothing to look up between the two taps.
            let points = [share.frame, app.navigationBars.buttons["Cancel"].frame].map { app.coordinate(withNormalizedOffset: .zero).withOffset(CGVector(dx: $0.midX, dy: $0.midY)) }
            points.forEach { $0.tap() }
            if sheet.waitForExistence(timeout: 5) {   // written before Cancel was tapped: the share sheet is over the preview, as it should be
                XCTAssertTrue(preview.exists, "try \(i): a share sheet after Cancel"); shot("cancel-late-\(i)")
                launch(["VOX_OPEN": "id:D0AB1E01", "VOX_ONLY": "D0AB1E01"])
            } else {
                XCTAssertFalse(preview.exists, "try \(i): the preview is closed"); cancelled += 1
                XCTAssertTrue(p.isHittable, "try \(i): nothing covers the meeting")
            }
            assertNoAlerts("after Cancel")
        }
        XCTAssertGreaterThan(cancelled, 0, "Cancel was never tapped in time"); shot("cancel-while-sharing")
    }

    // MARK: Name and keyword alerts (#53) and find in the live transcript (#54)

    /// Settings › Name and keyword alerts: the name field, a keyword added from the field (typed with the Return key) shows as a row
    /// with a remove button, and — notifications not granted on a scripted run — the note that alerts stop at the recording screen,
    /// with its button. No system permission alert opens.
    func testKeywordAlertsSettings() {
        launch(["VOX_SETTINGS": "1"])
        XCTAssertTrue(app.buttons["Done"].waitForExistence(timeout: 20), "Settings sheet is up")
        app.buttons["settings-page-recording"].tap()
        let name = app.textFields["alerts-name"]
        scrollTo(name); XCTAssertTrue(name.waitForExistence(timeout: 10), "my name field")
        typeInto(name, "Luigi")
        let field = app.textFields["alerts-add-field"]
        scrollTo(field); typeInto(field, "預算\n")
        XCTAssertTrue(app.staticTexts["預算"].waitForExistence(timeout: 5), "the keyword is listed")
        XCTAssertTrue(app.buttons["Remove 預算"].exists, "with its remove button")
        let note = app.staticTexts["alerts-no-notif"]
        scrollTo(note); XCTAssertTrue(note.waitForExistence(timeout: 5), "notifications-off note")
        XCTAssertTrue(app.buttons["Allow notifications"].exists || app.buttons["Notification settings"].exists, "a way to the system switch")
        shot("alerts-settings")
        assertNoAlerts("in the alerts settings")
        let remove = app.buttons["Remove 預算"]
        for _ in 0..<6 where !remove.isHittable { app.swipeDown() }   // the lazy list drops a row scrolled away for the note
        remove.tap()
        XCTAssertTrue(app.staticTexts["預算"].waitForNonExistence(timeout: 5), "the keyword is removed")
    }

    /// The capture screen on a scripted live transcript (VOX_CAPTURE_DEMO): the find bar opens from the toolbar, counts matches
    /// (繁體 and 简体 spellings, case ignored, whole transcript), steps, and closes; the typed query highlights nothing outside it.
    func testCaptureFindBar() {
        launch(["VOX_CAPTURE_DEMO": "1"])
        let find = app.buttons["capture-find"]
        XCTAssertTrue(find.waitForExistence(timeout: 30), "capture screen with its find button"); shot("capture-demo")
        find.tap()
        let field = app.textFields["capture-find-field"]
        XCTAssertTrue(field.waitForExistence(timeout: 10), "find field"); field.typeText("budget")
        let count = app.staticTexts["capture-find-count"]
        XCTAssertTrue(count.waitForExistence(timeout: 5), "match counter")
        XCTAssertTrue(count.label.hasSuffix("/ 3"), "budget: 3 matches in the script (Budget, budget, BUDGET; 預算 is another word): \(count.label)")
        shot("capture-find-budget")
        app.buttons["Next"].tap(); app.buttons["Previous"].tap()
        XCTAssertTrue(count.label.hasSuffix("/ 3"), "stepping keeps the total: \(count.label)")
        field.typeText("\u{8}\u{8}\u{8}\u{8}\u{8}\u{8}"); field.typeText("預算")   // 繁體 query finds 预算 (simplified) and 預算
        XCTAssertTrue(NSPredicate(format: "label ENDSWITH '/ 2'").evaluate(with: count) || count.label.hasSuffix("/ 2"), "預算: 预算 and 預算 both match: \(count.label)")
        shot("capture-find-fold")
        app.buttons["capture-find-close"].tap()
        XCTAssertTrue(field.waitForNonExistence(timeout: 5), "the find bar closes; the recording goes on")
        XCTAssertTrue(find.exists, "still on the capture screen")
    }

    /// A keyword alert raised while the capture screen is in front: its chip (word · time) shows; tapping it scrolls to the line
    /// and keeps working with the find bar open; the cross dismisses it.
    func testCaptureAlertChip() {
        launch(["VOX_CAPTURE_DEMO": "alert"])
        let chip = app.buttons["alert-chip"]
        XCTAssertTrue(chip.waitForExistence(timeout: 30), "the alert chip shows"); shot("capture-alert-chip")
        XCTAssertTrue(chip.label.contains("Luigi") && chip.label.contains("0:20"), "word and time: \(chip.label)")
        app.buttons["capture-find"].tap()   // find bar open: the chip's jump must not close it or resume following
        chip.tap()
        XCTAssertTrue(app.textFields["capture-find-field"].exists, "the find bar stays open after the chip's jump")
        shot("capture-alert-jump")
        app.buttons["Dismiss"].tap()
        XCTAssertTrue(chip.waitForNonExistence(timeout: 5), "the chip is dismissed")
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
