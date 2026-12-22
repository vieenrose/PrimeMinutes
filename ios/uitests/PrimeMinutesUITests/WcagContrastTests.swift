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
}
