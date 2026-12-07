import Foundation

/// The brief guard (Prime8 SUMMARY_BRIEF_500, maintainer `BriefGuardConfig`, `mfa_guards.h`), configured from the
/// card's `brief.guard` and used ONLY by the brief call (never the title or Ask):
/// - from `rampStart` characters on, right after a sentence end (optionally followed by a `[mm:ss]` anchor),
///   the stop ids get a boost rising linearly from `eosBoostStart` to `eosBoostEnd` at `rampEnd` (held beyond);
///   mid-sentence the boost is 0;
/// - the reply ends once it reaches `hardCapChars` or holds more than `maxTimestamps` anchors;
/// - `finish` cuts it before the anchor past `maxTimestamps`, to `hardCapChars`, then back to its last sentence
///   end (when it has one).
final class BriefGuard: GenerationGuard {
    let c: ModelCard.BriefGuardCard
    init(_ c: ModelCard.BriefGuardCard = ModelCard.BriefGuardCard()) { self.c = c }

    func step(_ text: String) -> GenerationGuardStep {
        let n = text.count
        if n >= c.hardCapChars || Self.tsMatches(in: text).count > c.maxTimestamps {
            return GenerationGuardStep(eosBoost: 0, stop: true)
        }
        return GenerationGuardStep(eosBoost: boost(text), stop: false)
    }

    /// The stop ids' boost after `text`.
    func boost(_ text: String) -> Float {
        let n = text.count
        guard n >= c.rampStart, atSentenceEnd(text) else { return 0 }
        let f: Float = c.rampEnd <= c.rampStart ? 1 : min(1, max(0, Float(n - c.rampStart) / Float(c.rampEnd - c.rampStart)))
        return c.eosBoostStart + (c.eosBoostEnd - c.eosBoostStart) * f
    }

    func atSentenceEnd(_ text: String) -> Bool {
        var t = text.trimmingCharacters(in: .whitespacesAndNewlines)
        t = replace(Self.tsTail, t, "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard let last = t.last else { return false }
        return c.sentenceEnds.contains(last)
    }

    func finish(_ text: String) -> String {
        var t = text.trimmingCharacters(in: .whitespacesAndNewlines)
        let matches = Self.tsMatches(in: t)
        if matches.count > c.maxTimestamps {
            if c.maxTimestamps <= 0 {
                t = replace(Self.ts, t, "")
            } else {
                let keep = matches[c.maxTimestamps - 1]
                let endIdx = Range(keep.range, in: t)!.upperBound
                t = String(t[..<endIdx])
            }
        }
        if t.count > c.hardCapChars { t = String(t.prefix(c.hardCapChars)) }
        if !atSentenceEnd(t) {
            if let cut = t.lastIndex(where: { c.sentenceEnds.contains($0) }) {
                var end = t.index(after: cut)
                let tail = String(t[end...])
                if let m = Self.tsHead.firstMatch(in: tail, range: NSRange(tail.startIndex..., in: tail)),
                   m.range.location == 0,
                   let r = Range(m.range, in: tail) {
                    end = t.index(end, offsetBy: tail.distance(from: tail.startIndex, to: r.upperBound))
                }
                t = String(t[..<end])
            }
        }
        return t.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    /// A `[mm:ss]` / `[h:mm:ss]` anchor (full-width brackets too).
    static let ts = rx(#"[\[［]\s*\d{1,2}:\d{2}(?::\d{2})?\s*[\]］]"#)
    private static let tsTail = rx(#"[\[［]\s*\d{1,2}:\d{2}(?::\d{2})?\s*[\]］]\s*$"#)
    private static let tsHead = rx(#"^\s*[\[［]\s*\d{1,2}:\d{2}(?::\d{2})?\s*[\]］]"#)

    private static func tsMatches(in s: String) -> [NSTextCheckingResult] {
        ts.matches(in: s, range: NSRange(s.startIndex..., in: s))
    }
}
