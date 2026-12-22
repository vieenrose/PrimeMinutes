import XCTest

/// WCAG 2.2 AA (4.5:1) for every text/surface pair the app draws, light and dark (App/VoxPalette.swift as it ships).
/// Runs on the simulator alone, without the app.
final class WcagContrastTests: XCTestCase {
    private typealias P = VoxPalette

    private func rgb(_ h: UInt32) -> [Double] { [16, 8, 0].map { Double((h >> $0) & 0xFF) / 255 } }
    private func luminance(_ c: [Double]) -> Double {
        let l = c.map { $0 <= 0.04045 ? $0 / 12.92 : pow(($0 + 0.055) / 1.055, 2.4) }
        return 0.2126 * l[0] + 0.7152 * l[1] + 0.0722 * l[2]
    }
    private func ratio(_ a: [Double], _ b: [Double]) -> Double {
        let x = luminance(a), y = luminance(b)
        return (max(x, y) + 0.05) / (min(x, y) + 0.05)
    }
    private func check(_ text: P.Pair, _ surface: P.Pair, _ name: String) {
        for (mode, t, s) in [("light", text.light, surface.light), ("dark", text.dark, surface.dark)] {
            XCTAssertGreaterThanOrEqual(ratio(rgb(t), rgb(s)), 4.5, "\(name), \(mode)")
        }
    }

    func testTextOnSurfaces() {
        let pages = [("bg", P.bg), ("raised", P.raised)]
        let all = pages + [("fill", P.fill), ("accentWash", P.accentWash), ("recordWash", P.recordWash)]
        for (n, s) in all { check(P.ink, s, "ink on \(n)"); check(P.ink2, s, "ink2 on \(n)") }
        // ink3 is meta text on the page and on cards / sheets only (it reads 4.48:1 on fill in light).
        for (n, s) in pages {
            check(P.ink3, s, "ink3 on \(n)")
            check(P.success, s, "success on \(n)"); check(P.warning, s, "warning on \(n)")
        }
        for (n, s) in pages + [("fill", P.fill), ("accentWash", P.accentWash)] { check(P.accent, s, "accent on \(n)") }
        for (n, s) in pages + [("recordWash", P.recordWash)] { check(P.record, s, "record on \(n)") }
        check(P.onAccent, P.accent, "onAccent on accent")
        check(P.onAccent, P.record, "onAccent on record")
    }

    /// The Live Activity's lock-screen card.
    func testLiveActivityCard() {
        for (n, c) in [("text", LiveColors.text), ("secondary", LiveColors.secondary), ("dot", LiveColors.dot)] {
            XCTAssertGreaterThanOrEqual(ratio(rgb(UInt32(c)), rgb(UInt32(LiveColors.card))), 4.5, n)
        }
        XCTAssertGreaterThanOrEqual(ratio(rgb(UInt32(LiveColors.stopText)), rgb(UInt32(LiveColors.dot))), 4.5, "Stop")
    }

    /// The status pills (`VoxPill`): each colour it takes, on its wash over the opaque `raised` backing.
    func testPills() {
        for (n, c) in [("waiting / paused", P.warning), ("failed", P.record), ("processing", P.accent), ("queued", P.ink2)] {
            for (mode, text, base) in [("light", c.light, P.raised.light), ("dark", c.dark, P.raised.dark)] {
                XCTAssertGreaterThanOrEqual(ratio(rgb(text), mix(rgb(text), rgb(base), P.pillWash)), 4.5, "\(n) pill, \(mode)")
            }
        }
    }

    /// The playing / cited row is washed with 12 % accent. A speaker tag keeps an opaque `bg` under its own wash
    /// (`transcriptSpeaker`), so the row behind does not enter the pair; the row's time and text sit on the wash.
    func testHighlightedRow() {
        for (mode, dark) in [("light", false), ("dark", true)] {
            func v(_ p: P.Pair) -> [Double] { rgb(dark ? p.dark : p.light) }
            for (i, c) in P.speakers.enumerated() {
                XCTAssertGreaterThanOrEqual(ratio(v(c), mix(v(c), v(P.bg), 0.12)), 4.5, "speaker \(i + 1) tag on a highlighted row, \(mode)")
            }
            let row = mix(v(P.accent), v(P.bg), 0.12)
            XCTAssertGreaterThanOrEqual(ratio(v(P.ink), row), 4.5, "ink on highlighted row, \(mode)")
            XCTAssertGreaterThanOrEqual(ratio(v(P.ink2), row), 4.5, "ink2 on highlighted row, \(mode)")
        }
    }

    /// The prominent button's label (`VoxProminentStyle`): onAccent on the accent fill; the system's white fails in dark.
    func testProminentButtonLabel() {
        check(P.onAccent, P.accent, "prominent label")
        XCTAssertLessThan(ratio(rgb(0xFFFFFF), rgb(P.accent.dark)), 4.5, "white on the dark accent is why the style exists")
    }

    /// Wave 2: starter chips (accent on the tint), the accent wash, the warning notice and the edit pencil on a card.
    func testWave2Pairs() {
        for (mode, dark) in [("light", false), ("dark", true)] {
            func v(_ p: P.Pair) -> [Double] { rgb(dark ? p.dark : p.light) }
            XCTAssertGreaterThanOrEqual(ratio(v(P.accent), v(P.accentWash)), 4.5, "accent on the accent tint, \(mode)")
            XCTAssertGreaterThanOrEqual(ratio(v(P.ink3), v(P.raised)), 4.5, "edit pencil on a card, \(mode)")
            for (n, s) in [("bg", P.bg), ("raised", P.raised)] {
                XCTAssertGreaterThanOrEqual(ratio(v(P.accent), mix(v(P.accent), v(s), 0.12)), 4.5, "accent on a 12% wash over \(n), \(mode)")
                XCTAssertGreaterThanOrEqual(ratio(v(P.ink), mix(v(P.warning), v(s), 0.12)), 4.5, "ink on a warning notice over \(n), \(mode)")
            }
        }
    }

    private func mix(_ top: [Double], _ under: [Double], _ a: Double) -> [Double] { zip(top, under).map { $0 * a + $1 * (1 - a) } }

    /// A speaker's name on its own 12 % wash, over the page and over a card.
    func testSpeakerTags() {
        XCTAssertEqual(P.speakers.count, 8)
        for (i, c) in P.speakers.enumerated() {
            for (n, s) in [("bg", P.bg), ("raised", P.raised)] {
                for (mode, text, under) in [("light", c.light, s.light), ("dark", c.dark, s.dark)] {
                    let wash = zip(rgb(text), rgb(under)).map { $0 * 0.12 + $1 * 0.88 }
                    XCTAssertGreaterThanOrEqual(ratio(rgb(text), wash), 4.5, "speaker \(i + 1) on \(n), \(mode)")
                }
            }
        }
    }

    /// Speaker filter chips, picked or not: full-strength text on the chip's own wash (a picked one adds a mark and a border).
    func testSpeakerFilterChips() {
        for (i, c) in P.speakers.enumerated() {
            for (mode, t, s) in [("light", c.light, P.raised.light), ("dark", c.dark, P.raised.dark)] {
                let wash = zip(rgb(t), rgb(s)).map { $0 * P.chipWash + $1 * (1 - P.chipWash) }
                XCTAssertGreaterThanOrEqual(ratio(rgb(t), wash), 4.5, "speaker chip \(i + 1), \(mode)")
            }
        }
    }
}
