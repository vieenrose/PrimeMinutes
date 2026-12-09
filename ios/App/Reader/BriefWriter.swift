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
        if withTitle && card.title.source == .transcript
            && Self.transcriptTitleFits(llm: llm, card: card, ctx: ctx, transcript: transcript)
            && briefFits(transcript) {
            let t = Self.titleCall(llm: llm, card: card, ctx: ctx, transcript: transcript, outline: "", hardResetBefore: true, hardResetAfter: false)
            let b = brief(transcript, hardResetBefore: false)
            return Result(brief: b, title: t)
        }
        let b = brief(transcript, hardResetBefore: true)
        let t = withTitle ? title(transcript: transcript, outline: b.map(Self.briefOutline) ?? "") : nil
        return Result(brief: b, title: t)
    }

    private func briefFits(_ transcript: String) -> Bool {
        let prompt = card.withHeader(bc.prompt.replacingOccurrences(of: OnePassCard.transcript, with: transcript.trimmingCharacters(in: .whitespacesAndNewlines)))
        let toks = llm.tokenize(llm.template.userFirst, special: true) + llm.tokenize(prompt, special: false) + llm.tokenize(llm.template.p2, special: true)
        return toks.count + bc.maxTokens + 8 <= ctx
    }

    /// The brief, at most the card's max chars; nil when the prompt does not fit or the reply is blank.
    func brief(_ transcript: String, hardResetBefore: Bool = true) -> String? {
        if hardResetBefore, let op = llm as? OnePassLlm { op.hardReset() } else { llm.reset() }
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
            s = replace(rx(#"^\s*#{1,6}\s*"#), s, "")
            s = replace(rx(#"#{2,}"#), s, "")
            return s.trimmingCharacters(in: .whitespaces)
        }.filter { !$0.isEmpty }.joined(separator: "\n")
    }

    static func transcriptTitleFits(llm: ReaderLlm, card: ModelCard, ctx: Int, transcript: String) -> Bool {
        let trimmed = transcript.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return false }
        let filled = card.title.prompt.replacingOccurrences(of: OnePassCard.transcript, with: trimmed)
        let toks = llm.tokenize(llm.template.userFirst, special: true) + llm.tokenize(card.withHeader(filled), special: false) + llm.tokenize(llm.template.p2, special: true)
        return toks.count + card.title.maxTokens + 8 <= ctx
    }

    /// One title call (shared by the one-pass lane and the brief): the card's title prompt with `{outline}` (/`{notes}`)
    /// or `{transcript}` filled per `ModelCard.TitleCard.source`, after the card's header, temperature 0, the title
    /// grammar from the card (excluded characters banned, the reply cut by `ModelCard.TitleCard.clean`); the reply
    /// also ends at the card's `stop` string. When `source == .transcript` exceeds `ctx`, falls back to `longPrompt`
    /// (or `prompt`) filled with `outline`.
    static func titleCall(llm: ReaderLlm, card: ModelCard, ctx: Int, transcript: String?, outline: String, hardResetBefore: Bool = false, hardResetAfter: Bool = true) -> String? {
        let tc = card.title
        let filled: String
        var usedTranscript = false
        switch tc.source {
        case .outline:
            guard !outline.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
            filled = tc.prompt.replacingOccurrences(of: "{outline}", with: outline).replacingOccurrences(of: "{notes}", with: outline)
        case .transcript:
            let tx = transcript?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            let txFilled = tc.prompt.replacingOccurrences(of: OnePassCard.transcript, with: tx)
            let txToks = tx.isEmpty ? [] : llm.tokenize(llm.template.userFirst, special: true) + llm.tokenize(card.withHeader(txFilled), special: false) + llm.tokenize(llm.template.p2, special: true)
            if !tx.isEmpty && txToks.count + tc.maxTokens + 8 <= ctx {
                filled = txFilled
                usedTranscript = true
            } else {
                let cleanOutline = outline.trimmingCharacters(in: .whitespacesAndNewlines)
                guard !cleanOutline.isEmpty else { return nil }
                let fallback = tc.longPrompt ?? tc.prompt
                filled = fallback.replacingOccurrences(of: "{outline}", with: cleanOutline).replacingOccurrences(of: "{notes}", with: cleanOutline)
            }
        }
        if hardResetBefore, let op = llm as? OnePassLlm {
            op.hardReset()
        } else if usedTranscript {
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
        if hardResetAfter, let op = llm as? OnePassLlm { op.hardReset() } else { llm.reset() }
        var reply = raw.components(separatedBy: end)[0]
        if let s = tc.stop {
            let trimmed = String(reply.drop(while: \.isWhitespace))
            reply = trimmed.contains(s) ? trimmed.components(separatedBy: s)[0] : trimmed
        }
        return tc.clean(reply)
    }

    private static let greedy = ModelCard.Sampler(topK: 1, topP: 1, temp: 0)
}
