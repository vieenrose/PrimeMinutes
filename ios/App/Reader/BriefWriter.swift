import Foundation

/// The brief protocol (`ModelCard.Mode.brief`, Prime8 SUMMARY_BRIEF_500), post-hoc: the whole rendered transcript
/// (`[m:ss] S1: text` lines) goes into the card's brief prompt (after its `systemHeader`) in one user turn; the
/// reply, drawn with the brief's sampler and steered by the card's `BriefGuard` (the only call that uses it), is
/// the brief. The title (`title`) follows the card's title section (from the transcript for Prime8, sharing the
/// brief's prefix, or from an outline). Scaffolding: not wired into the reading pipeline until a brief model ships.
final class BriefWriter {
    private let llm: ReaderLlm, card: ModelCard, ctx: Int, bc: ModelCard.BriefCard

    struct Result: Equatable { let brief: String?, title: String? }

    init(llm: ReaderLlm, card: ModelCard, ctx: Int) {
        precondition(card.brief != nil, "\(card.name) has no brief section")
        self.llm = llm; self.card = card; self.ctx = ctx; self.bc = card.brief!
    }

    func write(transcript: String, withTitle: Bool) -> Result {
        let b = brief(transcript)
        let t = withTitle ? title(transcript: transcript, outline: b.map(Self.briefOutline) ?? "") : nil
        return Result(brief: b, title: t)
    }

    /// The brief, at most the card's max chars; nil when the prompt does not fit or the reply is blank.
    func brief(_ transcript: String) -> String? {
        if let op = llm as? OnePassLlm { op.hardReset() } else { llm.reset() }
        let prompt = card.withHeader(bc.prompt.replacingOccurrences(of: OnePassCard.transcript, with: transcript.trimmingCharacters(in: .whitespacesAndNewlines)))
        let toks = llm.tokenize(llm.template.userFirst, special: true) + llm.tokenize(prompt, special: false) + llm.tokenize(llm.template.p2, special: true)
        guard toks.count + bc.maxTokens + 8 <= ctx, llm.append(toks) >= 0 else { return nil }
        let sampler = bc.sampler ?? card.sampler
        let end = llm.template.end
        let g = bc.guard.map { BriefGuard($0) }
        let raw = llm.generateGuarded(maxTokens: bc.maxTokens, stop: end, sampler: sampler, ban: [], guard: g) { _ in }
        let trimmed = raw.components(separatedBy: end)[0].trimmingCharacters(in: .whitespacesAndNewlines)
        let cut = trimmed.count > bc.maxChars ? String(trimmed.prefix(bc.maxChars)).trimmingCharacters(in: .whitespacesAndNewlines) : trimmed
        return cut.isEmpty ? nil : cut
    }

    /// The card's title call, filled from `transcript` or `outline` per its source (never guarded).
    func title(transcript: String, outline: String) -> String? {
        Self.titleCall(llm: llm, card: card, ctx: ctx, transcript: transcript, outline: outline)
    }

    /// A brief as an outline (its anchors and headings dropped), for a card titling from an outline.
    static func briefOutline(_ brief: String) -> String {
        brief.split(separator: "\n", omittingEmptySubsequences: false).map { line -> String in
            var s = replace(BriefGuard.ts, String(line), "")
            s = replace(rx(#"^#+\s*"#), s, "")
            return s.trimmingCharacters(in: .whitespaces)
        }.filter { !$0.isEmpty }.joined(separator: "\n")
    }

    /// One title call (shared by the one-pass lane and the brief): the card's title prompt with `{outline}` (/`{notes}`)
    /// or `{transcript}` filled per `ModelCard.TitleCard.source`, after the card's header, temperature 0, the title
    /// grammar from the card (excluded characters banned, the reply cut by `ModelCard.TitleCard.clean`); the reply
    /// also ends at the card's `stop` string.
    static func titleCall(llm: ReaderLlm, card: ModelCard, ctx: Int, transcript: String?, outline: String) -> String? {
        let tc = card.title
        let filled: String
        switch tc.source {
        case .outline:
            guard !outline.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
            filled = tc.prompt.replacingOccurrences(of: "{outline}", with: outline).replacingOccurrences(of: "{notes}", with: outline)
        case .transcript:
            guard let transcript, !transcript.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
            filled = tc.prompt.replacingOccurrences(of: OnePassCard.transcript, with: transcript.trimmingCharacters(in: .whitespacesAndNewlines))
        }
        if tc.source == .transcript {
            llm.reset()
        } else if let op = llm as? OnePassLlm {
            op.hardReset()
        } else {
            llm.reset()
        }
        let toks = llm.tokenize(llm.template.userFirst, special: true) + llm.tokenize(card.withHeader(filled), special: false) + llm.tokenize(llm.template.p2, special: true)
        guard toks.count + tc.maxTokens + 8 <= ctx, llm.append(toks) >= 0 else { return nil }
        let ban = tc.excludeChars.isEmpty ? Set<Int>() : llm.idsContaining(tc.excludeChars).subtracting(llm.template.stopIds)
        let end = llm.template.end
        let raw: String
        if ban.isEmpty {
            raw = llm.generateContinue(maxTokens: tc.maxTokens, stop: end, temp: 0) { _ in }
        } else {
            raw = llm.generateGuarded(maxTokens: tc.maxTokens, stop: end, sampler: greedy, ban: ban, guard: nil) { _ in }
        }
        if let op = llm as? OnePassLlm { op.hardReset() } else { llm.reset() }
        var reply = raw.components(separatedBy: end)[0]
        if let s = tc.stop {
            let trimmed = String(reply.drop(while: \.isWhitespace))
            reply = trimmed.contains(s) ? trimmed.components(separatedBy: s)[0] : trimmed
        }
        return tc.clean(reply)
    }

    private static let greedy = ModelCard.Sampler(topK: 1, topP: 1, temp: 0)
}
