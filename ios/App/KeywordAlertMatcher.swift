import Foundation

/// A transcript line as the alerts read it: when it starts (s) and what it says. `Utterance` is one.
protocol TimedLine { var start: Double { get }; var text: String { get } }

/// Name and keyword alerts while recording (#53): finds the user's words in the live transcript as its lines settle. Pure
/// (no UIKit, no model), one instance per recording, fed every snapshot. Twin of Android `KeywordAlertMatcher`.
///
/// - Only the first `stable` lines of a snapshot are read. They no longer change, so a line alerts at most once, after the
///   live speaker delay, never on a guess.
/// - Snapshots are replace-all: the lines already read are remembered (a watermark, `scannedCount`), so a stable prefix
///   repeated by every later snapshot is not read again.
/// - `end()` marks the capture over. The engine's last snapshot re-attributes the whole talk and can move line boundaries:
///   nothing in it alerts (not even the tail that was still provisional).
/// - Text is compared folded on both sides (`fold`: 繁/简 → one script, `PeopleStore.fold` in the app), ignoring case and
///   full-width forms, so 預算 finds 预算 and LUIGI finds luigi. A word that starts or ends with a Latin letter or digit
///   matches whole words only on that side ("art" is not in "start"); Chinese is written without spaces, so a Han word
///   matches anywhere.
/// - The same word does not alert again within `repeatSec` of meeting time (the lines' start times): that also keeps a line
///   the final pass re-cut from alerting twice.
final class KeywordAlertMatcher {
    /// A settled line holding one or more of the words: `keywords` as the user typed them.
    struct Hit: Equatable { let keywords: [String], index: Int, startSec: Double, text: String }

    /// The same word does not alert again within this much meeting time.
    static let repeatSec = 30.0

    /// One watched word: `key` is its folded form; `wordStart` / `wordEnd`: that edge needs a word boundary.
    private struct Term { let word: String, key: [Unicode.Scalar], wordStart: Bool, wordEnd: Bool }

    private let fold: (String) -> String
    private let repeatSec: Double
    private var input: [String] = []
    private var terms: [Term] = []
    /// Stable lines already read (the high-water mark across replace-all snapshots).
    private(set) var scannedCount = 0
    private var ended = false
    /// Folded word → start (s) of the line it last alerted on.
    private var lastAt: [[Unicode.Scalar]: Double] = [:]

    init(fold: @escaping (String) -> String = { $0 }, repeatSec: Double = KeywordAlertMatcher.repeatSec) { self.fold = fold; self.repeatSec = repeatSec }

    /// Some word is watched and the capture is still going.
    var active: Bool { !terms.isEmpty && !ended }

    /// The words to watch for (the name first), as they are in Settings now. Cheap when unchanged, so it can be called with
    /// every snapshot: an edit made mid-recording applies to the lines settling after.
    func setKeywords(_ words: [String]) {
        if words == input { return }
        input = words
        var seen = Set<[Unicode.Scalar]>(), out: [Term] = []
        for w in words {
            let word = w.trimmingCharacters(in: .whitespacesAndNewlines)
            let key = Array(Self.normalize(word, fold).unicodeScalars)
            guard let f = key.first, let l = key.last, seen.insert(key).inserted else { continue }
            out.append(Term(word: word, key: key, wordStart: Self.isWordChar(f), wordEnd: Self.isWordChar(l)))
        }
        terms = out
    }

    /// The lines of a snapshot that settled since the last call → the alerts they raise (in order).
    func scan<L: TimedLine>(_ lines: [L], stable: Int) -> [Hit] {
        if ended { return [] }
        let upTo = min(stable, lines.count)
        if upTo <= scannedCount { return [] }
        let from = scannedCount
        // Advanced even with no word set: a word added later watches the lines to come, not the past.
        scannedCount = upTo
        if terms.isEmpty { return [] }
        var out: [Hit] = []
        for i in from..<upTo {
            let u = lines[i]
            let text = Array(Self.normalize(u.text, fold).unicodeScalars)
            let found = terms.filter { Self.contains(text, $0) && rested($0, u.start) }
            if found.isEmpty { continue }
            for t in found { lastAt[t.key] = u.start }
            out.append(Hit(keywords: found.map(\.word), index: i, startSec: u.start, text: u.text))
        }
        return out
    }

    /// The capture is over: this and every later snapshot (the final re-attribution) raise nothing.
    func end() { ended = true }

    private func rested(_ t: Term, _ at: Double) -> Bool { lastAt[t.key].map { abs(at - $0) >= repeatSec } ?? true }

    private static func contains(_ text: [Unicode.Scalar], _ t: Term) -> Bool {
        let n = t.key.count
        guard n > 0, text.count >= n else { return false }
        var from = 0
        while from + n <= text.count {
            var i = from
            while i + n <= text.count, !(text[i] == t.key[0] && text[i..<(i + n)].elementsEqual(t.key)) { i += 1 }
            if i + n > text.count { return false }
            let end = i + n
            let startOk = !t.wordStart || i == 0 || !isWordChar(text[i - 1])
            let endOk = !t.wordEnd || end == text.count || !isWordChar(text[end])
            if startOk && endOk { return true }
            from = i + 1
        }
        return false
    }

    /// What the user typed in Settings → words: one per line, or separated by commas or semicolons (ASCII, full-width, or the
    /// ideographic 、). Trimmed, blanks and repeats dropped.
    static func parse(_ text: String) -> [String] {
        var seen = Set<String>(), out: [String] = []
        for p in text.split(whereSeparator: { $0.isNewline || ",，、;；".contains($0) }) {
            let w = p.trimmingCharacters(in: .whitespacesAndNewlines)
            if !w.isEmpty, seen.insert(w).inserted { out.append(w) }
        }
        return out
    }

    /// Index of the line a jump to `sec` (a line's start) lands on: the last line starting at or before it; -1 when there is none yet.
    static func lineAt<L: TimedLine>(_ lines: [L], _ sec: Double) -> Int {
        var best = -1
        for i in lines.indices { if lines[i].start <= sec + 1e-3 { best = i } else { break } }
        return best < 0 && !lines.isEmpty ? 0 : best
    }

    /// Compatibility forms (full-width Latin) → plain, `fold` (繁/简), lower case, runs of spaces as one, and no space between
    /// two CJK characters (the recognizer may space them; Chinese is not).
    static func normalize(_ s: String, _ fold: (String) -> String) -> String {
        let n = fold(s.precomposedStringWithCompatibilityMapping).lowercased()
        var sb = String.UnicodeScalarView(), space = false
        for c in n.unicodeScalars {
            if c.properties.isWhitespace { if !sb.isEmpty { space = true }; continue }
            if space, !(sb.last.map(isCjk) == true && isCjk(c)) { sb.append(" ") }
            space = false
            sb.append(c)
        }
        return String(sb)
    }

    /// A letter or digit of a script written with spaces between words.
    static func isWordChar(_ c: Unicode.Scalar) -> Bool {
        !isCjk(c) && (CharacterSet.letters.contains(c) || CharacterSet.decimalDigits.contains(c))
    }

    /// Han, Hiragana, Katakana and Hangul: scripts written without spaces between words.
    static func isCjk(_ c: Unicode.Scalar) -> Bool {
        switch c.value {
        case 0x2E80...0x2FDF, 0x3005...0x3007, 0x3021...0x3029, 0x3038...0x303B, 0x3400...0x4DBF, 0x4E00...0x9FFF, 0xF900...0xFAFF,
             0x20000...0x2FA1F, 0x30000...0x323AF,   // Han
             0x3040...0x309F, 0x30A0...0x30FF, 0x31F0...0x31FF, 0xFF66...0xFF9F,   // Hiragana, Katakana
             0x1100...0x11FF, 0x3130...0x318F, 0xA960...0xA97F, 0xAC00...0xD7FF:   // Hangul
            return true
        default: return false
        }
    }
}

/// What a recording's name and keyword watch needs from the app, and where its alerts go (#53). The app's is
/// `KeywordAlerts.Sink` (the capture screen, else a notification); tests record.
protocol KeywordAlertSink: AnyObject {
    /// The words to watch for now, the name first; empty = alerts off. Read with every snapshot (a Settings edit applies
    /// mid-recording), so keep it cheap.
    func words() -> [String]
    /// 繁/简 → one script for comparing (`PeopleStore.fold` in the app).
    func fold(_ text: String) -> String
    /// Recording `run` started.
    func begin(_ run: String) throws
    func alert(_ run: String, _ hit: KeywordAlertMatcher.Hit) throws
    /// Recording `run` is over (stopped, cancelled or failed).
    func end(_ run: String)
    /// The watch hit an error and stopped for this recording (the recording itself goes on).
    func failed(_ error: Error)
}

/// One live recording's name and keyword watch (#53), fed by the live recording loop with every snapshot, so it works
/// without the screen and without the reader. It never throws into the recording: an alert must not cost a recording.
/// `run` identifies the recording in the alerts it raises. Snapshots arrive from the engine's thread, one at a time.
final class KeywordWatch: @unchecked Sendable {
    private let sink: KeywordAlertSink, run: String
    private let matcher: KeywordAlertMatcher
    private let lock = NSLock()
    private var broken = false, closed = false

    init(_ sink: KeywordAlertSink, run: String) {
        self.sink = sink; self.run = run
        matcher = KeywordAlertMatcher(fold: { sink.fold($0) })
        // Words set now, at the start of the recording: the 繁/简 fold loads here, while the speech engine loads, rather than on the first snapshot.
        guarded { matcher.setKeywords(sink.words()); try sink.begin(run) }
    }

    /// A snapshot of the live transcript. `captureOver`: the capture has ended, so this snapshot (and any later one) is the
    /// engine draining or its final re-attribution: they raise nothing.
    func onSnapshot<L: TimedLine>(_ lines: [L], stable: Int, captureOver: Bool) {
        guarded {
            if captureOver { matcher.end(); return }
            matcher.setKeywords(sink.words())
            for hit in matcher.scan(lines, stable: stable) { try sink.alert(run, hit) }
        }
    }

    /// Stable lines read so far.
    var scannedCount: Int { lock.withLock { matcher.scannedCount } }

    /// The recording is over, however it ended.
    func close() {
        lock.lock(); matcher.end(); let first = !closed; closed = true; lock.unlock()
        if first { sink.end(run) }
    }

    private func guarded(_ body: () throws -> Void) {
        lock.lock(); defer { lock.unlock() }
        if broken || closed { return }
        do { try body() } catch { broken = true; sink.failed(error) }
    }
}
