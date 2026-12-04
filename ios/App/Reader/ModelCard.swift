import Foundation

/// Everything model-specific the app needs to drive a reader model (port of Android `ModelCard`), read
/// from the bundled `model_cards/<name>.json` — the same file the Android app ships: chat template,
/// sampler, budgets, the reader protocol the weights were trained on, and the title/prose/Ask prompts.
/// New weights with another template or protocol need a new card, not new code. The reader's system
/// prompt is not in the card: it ships next to the weights.
struct ModelCard {
    let name: String
    /// How the weights summarize (`mode` in the card; Android `ModelCard.mode`): `reader` = the live meeting reader writes
    /// notes window by window, then title + prose from the notes (mobile-v1/v2); `onePass` = the whole transcript (in parts
    /// of at most the context) is read in one prompt and the model writes the minutes directly (Prime6, v6). A `onePass`
    /// card has no reader protocol: `reader` and `budget` are then neutral placeholders and `onePass` holds its contract.
    var mode: Mode = .reader
    enum Mode: String { case reader, onePass = "one_pass" }
    /// The one-pass contract (prompt, part budget, min length, post-processing); nil for a `reader` card.
    var onePass: OnePassCard? = nil
    let template: ChatTemplate
    let sampler: Sampler
    let budget: ReaderBudget
    var reader: ReaderCard
    var title: OneShot
    var prose: OneShot
    let ask: AskCard
    /// Per meeting language (`zh`, `en`, as `MeetingLanguage` detects it): what the card changes for a
    /// meeting in that language. A language without an entry uses the card as it is.
    var languages: [String: LanguageVariant] = [:]

    /// Card fields a meeting language overrides; nil = keep the card's own (Android `ModelCard.LanguageVariant`).
    struct LanguageVariant {
        var directive: String?, systemSuffix: String?, sections: [(String, String)]?, sectionEmpty: String?
        /// The proposal guard's words in this language (`ReaderCard.proposalCue`, `decided`).
        var proposalCue: NSRegularExpression? = nil, decided: NSRegularExpression? = nil
        var title: OneShot?, prose: OneShot?
    }

    /// This card for a meeting in `language` (nil or a language the card does not list: unchanged).
    func forLanguage(_ language: String?) -> ModelCard {
        guard let language, let v = languages[language] else { return self }
        var c = self
        c.reader.directive = v.directive ?? reader.directive
        c.reader.systemSuffix = v.systemSuffix ?? reader.systemSuffix
        c.reader.sections = v.sections ?? reader.sections
        c.reader.sectionEmpty = v.sectionEmpty ?? reader.sectionEmpty
        c.reader.proposalCue = v.proposalCue ?? reader.proposalCue
        c.reader.decided = v.decided ?? reader.decided
        c.title = v.title ?? title
        c.prose = v.prose ?? prose
        return c
    }

    /// The sampler profile (Android `SamplerProfile`). `topK`/`topP`/`temp` are what every card has; the penalties are
    /// off unless a card sets them (mobile-v1/v2 set none, so their decoding is unchanged): repeat penalty over the last
    /// `repeatLastN` tokens, DRY (multiplier, base, allowed length, last n, sequence breakers as text), and the min-length
    /// rule lives in the one-pass card (`OnePassCard.minReplyChars`).
    struct Sampler: Equatable {
        let topK: Int, topP: Float, temp: Float
        var repeatPenalty: Float = 1, repeatLastN = 0
        var dryMultiplier: Float = 0, dryBase: Float = 1.75, dryAllowedLength = 2, dryLastN = 0
        /// DRY sequence breakers (llama.cpp's default set): a match does not extend across them. Tokenized by the session.
        var dryBreakers: [String] = []
        /// Static additive logit bias (token id → bias; −inf bans), `logit_bias` in the card.
        var logitBias: [Int: Float] = [:]
        /// Penalties also see the prompt's last tokens (llama-server accepts the prompt into its sampler). Off by
        /// default, as on Android (history = the reply only); `history_from_prompt` in the card. OPEN: which one
        /// upstream's evaluation server (lt_server.py) did.
        var historyFromPrompt = false
        /// v6 (meeting-summarizer eval/lt_server.py `chain`, Android `SamplerProfile`): min-p, the logit softcap, the chain
        /// order, the prompt tail the penalties see (`history_prompt_tail`) and the card's fixed seed.
        var minP: Float = 0, softcap: Float = 0, chain = false, historyPromptTail = 0, seed = 0
        /// Any engine-side extension beyond plain top-k / top-p / temperature (the engine's extended sampler is needed).
        var extended: Bool { repeatPenalty != 1 || dryMultiplier > 0 || !logitBias.isEmpty || chain || softcap > 0 }
    }

    /// A one-shot instruction over the notes; `prompt` has a `{notes}` slot. `label` strips a label the
    /// model puts before its answer ("標題：…").
    ///
    /// Segmented (the prose summary, Android `ModelCard.OneShot`): a journal longer than `segmentAbove` tokens
    /// (`segmentTokens` when 0) is written in about total / `segmentTokens` parts, at least 2 and at most
    /// `segmentMax`, each one fresh conversation with its own `maxTokens` budget, joined as paragraphs. The first
    /// part reads `prompt`, the next ones `segmentPrompt` (`{notes}`, `{from}`, `{to}`: the part's first and
    /// last note times), or `prompt` when there is none. `segmentTokens` 0 = one part.
    struct OneShot {
        let prompt: String, maxTokens: Int, label: NSRegularExpression?
        var segmentTokens = 0, segmentMax = 1, segmentPrompt: String? = nil, segmentAbove = 0
        func render(_ notes: String) -> String { prompt.replacingOccurrences(of: "{notes}", with: notes) }
        func renderSegment(_ notes: String, from: String, to: String) -> String {
            (segmentPrompt ?? prompt).replacingOccurrences(of: "{notes}", with: notes)
                .replacingOccurrences(of: "{from}", with: from).replacingOccurrences(of: "{to}", with: to)
        }
    }

    /// Ask's answer budget and its system prompt per answer language (`zh-Hans`, `zh-Hant`, `en`).
    /// `answerIn`: per answer language, read after a question asked in another language than the system
    /// prompt's (the system prompt stays the interface language's: the conversation's cached prefix).
    /// `speakerLine`: how a transcript excerpt's utterance reads with its speaker (`{speaker}` the name the meeting shows —
    /// the user's name, else the interface's "Speaker N" —, `{text}` the words); nil: excerpts as indexed (Android AskCard).
    struct AskCard { let answerTokens: Int, noExcerpts: String, system: [String: String]; var answerIn: [String: String] = [:]; var speakerLine: String? = nil
        /// One utterance of an excerpt as the model reads it; a line with no speaker stays bare.
        func line(_ speaker: String?, _ text: String) -> String {
            guard let f = speakerLine, let speaker, !speaker.isEmpty else { return text }
            return f.replacingOccurrences(of: "{speaker}", with: speaker).replacingOccurrences(of: "{text}", with: text)
        }
    }

    static let schema = 1
    /// Ask, benchmarks and backend probes never open more than this context, whatever a card's summarizer uses (a 32k
    /// one-pass model would otherwise allocate a 32k KV cache and mask for a 4k conversation).
    static let askContextCap = 4096
    /// The context Ask (and any short probe) opens for this card.
    var askContext: Int { min(budget.ctxBudget, Self.askContextCap) }

    /// The card the shipped models use.
    static let `default`: ModelCard = load("gemma4-meeting-agent-zh")

    /// From the app bundle, else `$VOX_MODEL_CARDS/` (the host test runner).
    static func load(_ name: String) -> ModelCard {
        let url = Bundle.main.url(forResource: name, withExtension: "json", subdirectory: "model_cards")
            ?? ProcessInfo.processInfo.environment["VOX_MODEL_CARDS"].map { URL(fileURLWithPath: $0).appendingPathComponent("\(name).json") }
        guard let url, let data = try? Data(contentsOf: url) else { fatalError("no model card \(name)") }
        do { return try parse(data) } catch { fatalError("model card \(name): \(error)") }
    }

    private struct Raw: Decodable {
        struct T: Decodable { let bos: String, bos_id: Int, system: String, user: String, model: String, end: String, sep: String, stop_ids: [Int] }
        struct S: Decodable {
            let top_k: Int, top_p: Float, temp: Float
            let repeat_penalty: Float?, repeat_last_n: Int?
            let dry_multiplier: Float?, dry_base: Float?, dry_allowed_length: Int?, dry_last_n: Int?, dry_breakers: [String]?
            let history_from_prompt: Bool?
            let min_p: Float?, softcap: Float?, chain: Bool?, history_prompt_tail: Int?, seed: Int?
            let logit_bias: [String: Bias]?
        }
        /// A bias value: a number, or the string "-inf" (a ban).
        struct Bias: Decodable {
            let v: Float
            init(from d: Decoder) throws {
                let c = try d.singleValueContainer()
                if let f = try? c.decode(Float.self) { v = f } else if try c.decode(String.self) == "-inf" { v = -.infinity }
                else { throw ReaderError(description: "logit_bias value") }
            }
        }
        /// The one-pass section, same keys as the Android card (`ModelCard.OnePassCard`); the rest are iOS-optional.
        struct OP: Decodable {
            let prompt: String, max_tokens: Int
            let part_tokens: Int?, slack_tokens: Int?, min_chars: Int?, min_fraction: Double?, max_topics: Int?
            let meta_cut: String?, strip_lists: Bool?
            let context: Int?, len_base: Int?, len_per_hour: Int?, len_cap: Int?, live_assumed_s: Int?
            let plan: String?, merge_join: String?, pending_max_tokens: Int?
            let min_rounds: Int?, ban_ids_until_min: [Int]?, ban_section_ids_after_plan: [Int]?
        }
        struct B: Decodable { let window_tokens: Int, ctx_budget: Int, restart_budget: Int }
        struct R: Decodable {
            let read_max: Int, max_notes: Int, segment_s: Int, stop: String, primer: String, dup_lookback: Int, dup_jaccard: Double
            let journal_header: String, journal_empty: String, window_header: String, omitted: String
            let act: String, note_act: String, note: String, compact_priority: [String], cap_priority: [[String]]
            let sections: [[String]], section_empty: String, proposal_tag: String, reclassify_tags: [String], action_tag: String
            let proposal_cue: String, decided: String, notes_chars: Int
            let directive: String?, system_suffix: String?
            struct G: Decodable { let known_tags: [String]?, ignore_acts: [String]?, max_off_protocol_rate: Double?, min_lines: Int? }
            let guard_: G?
            enum CodingKeys: String, CodingKey {
                case read_max, max_notes, segment_s, stop, primer, dup_lookback, dup_jaccard, journal_header, journal_empty, window_header, omitted
                case act, note_act, note, compact_priority, cap_priority, sections, section_empty, proposal_tag, reclassify_tags, action_tag
                case proposal_cue, decided, notes_chars, directive, system_suffix, guard_ = "guard"
            }
        }
        struct O: Decodable { let prompt: String, max_tokens: Int, label: String?, segment_tokens: Int?, segment_max: Int?, segment_prompt: String?, segment_above: Int? }
        struct A: Decodable { let answer_tokens: Int, no_excerpts: String, system: [String: String], answer_in: [String: String]?, speaker_line: String? }
        /// A language's prompt keeps the base budget, label and segmenting unless it gives its own; a segment
        /// prompt is in the language's words, so it is never inherited.
        struct LO: Decodable { let prompt: String, max_tokens: Int?, label: String?, segment_tokens: Int?, segment_max: Int?, segment_prompt: String?, segment_above: Int? }
        struct L: Decodable {
            let directive: String?, system_suffix: String?, sections: [[String]]?, section_empty: String?
            let proposal_cue: String?, decided: String?
            let title: LO?, prose: LO?
        }
        let schema: Int, name: String, template: T, sampler: S, budget: B?, reader: R?, title: O, prose: O?, ask: A
        let languages: [String: L]?
        let mode: String?
        let one_pass: OP?
    }

    static func parse(_ data: Data) throws -> ModelCard {
        let j = try JSONDecoder().decode(Raw.self, from: data)
        guard j.schema == schema else { throw ReaderError(description: "model card schema \(j.schema), expected \(schema)") }
        guard let mode = Mode(rawValue: j.mode ?? "reader") else { throw ReaderError(description: "model card mode \(j.mode ?? "")") }
        func one(_ o: Raw.O) -> OneShot {
            OneShot(prompt: o.prompt, maxTokens: o.max_tokens, label: o.label.map(rx), segmentTokens: o.segment_tokens ?? 0,
                    segmentMax: o.segment_max ?? 1, segmentPrompt: o.segment_prompt.flatMap { $0.isEmpty ? nil : $0 }, segmentAbove: o.segment_above ?? 0)
        }
        func over(_ o: Raw.LO?, _ base: Raw.O) -> OneShot? {
            o.map { OneShot(prompt: $0.prompt, maxTokens: $0.max_tokens ?? base.max_tokens, label: ($0.label ?? base.label).map(rx),
                            segmentTokens: $0.segment_tokens ?? base.segment_tokens ?? 0, segmentMax: $0.segment_max ?? base.segment_max ?? 1,
                            segmentPrompt: $0.segment_prompt.flatMap { $0.isEmpty ? nil : $0 },
                            segmentAbove: $0.segment_above ?? base.segment_above ?? 0) }
        }
        let t = j.template, s = j.sampler
        let sampler = Sampler(topK: s.top_k, topP: s.top_p, temp: s.temp, repeatPenalty: s.repeat_penalty ?? 1, repeatLastN: s.repeat_last_n ?? 0,
                              dryMultiplier: s.dry_multiplier ?? 0, dryBase: s.dry_base ?? 1.75, dryAllowedLength: s.dry_allowed_length ?? 2,
                              dryLastN: s.dry_last_n ?? 0, dryBreakers: s.dry_breakers ?? [],
                              logitBias: Dictionary(uniqueKeysWithValues: (s.logit_bias ?? [:]).compactMap { k, v in Int(k).map { ($0, v.v) } }),
                              historyFromPrompt: s.history_from_prompt ?? false, minP: s.min_p ?? 0, softcap: s.softcap ?? 0,
                              chain: s.chain ?? false, historyPromptTail: s.history_prompt_tail ?? 0, seed: s.seed ?? 0)
        let template = ChatTemplate(bos: t.bos, bosId: t.bos_id, system: t.system, user: t.user, model: t.model, end: t.end, sep: t.sep, stopIds: Set(t.stop_ids))
        let ask = AskCard(answerTokens: j.ask.answer_tokens, noExcerpts: j.ask.no_excerpts, system: j.ask.system, answerIn: j.ask.answer_in ?? [:], speakerLine: j.ask.speaker_line)
        if mode == .onePass {
            // One pass: no reader protocol, no notes, no prose-from-notes; the card's `one_pass` section is the contract.
            guard let o = j.one_pass else { throw ReaderError(description: "one_pass card without one_pass section") }
            guard o.prompt.contains(OnePassCard.transcript) else { throw ReaderError(description: "one_pass prompt has no \(OnePassCard.transcript) slot") }
            let ctx = o.context ?? OnePassCard.defaultContext, slack = o.slack_tokens ?? 64
            guard o.max_tokens > 0, ctx > o.max_tokens + slack else { throw ReaderError(description: "one_pass budget does not fit its context") }
            let op = OnePassCard(prompt: o.prompt, maxTokens: o.max_tokens, context: ctx, headroom: slack, partTokens: o.part_tokens ?? 0,
                                 minChars: o.min_chars ?? 1500, minFraction: o.min_fraction ?? 0.07,
                                 lenBase: o.len_base ?? 800, lenPerHour: o.len_per_hour ?? 500, lenCap: o.len_cap ?? 2200, liveAssumedS: o.live_assumed_s ?? 3600,
                                 maxTopics: o.max_topics ?? 6, minRounds: o.min_rounds ?? 3, banUntilMin: Set(o.ban_ids_until_min ?? [1, 106]),
                                 banSectionAfterPlan: Set(o.ban_section_ids_after_plan ?? [1408, 11722]),
                                 plan: rx(o.plan ?? #"^\s*(# ?計畫[：:][^\n]*)\n+"#), metaGuard: o.meta_cut.flatMap { $0.isEmpty ? nil : rx($0) },
                                 mergeJoin: o.merge_join ?? "；", stripLists: o.strip_lists ?? true, pendingMaxTokens: o.pending_max_tokens ?? 2048)
            return ModelCard(name: j.name, mode: .onePass, onePass: op, template: template, sampler: sampler,
                             budget: ReaderBudget(windowTokens: 0, ctxBudget: ctx, restartBudget: 0), reader: .unused,
                             title: one(j.title), prose: j.prose.map(one) ?? one(j.title), ask: ask)
        }
        guard let r = j.reader, let b = j.budget, let prose = j.prose else { throw ReaderError(description: "reader card needs reader, budget and prose") }
        return ModelCard(
            name: j.name,
            template: template,
            sampler: sampler,
            budget: ReaderBudget(windowTokens: b.window_tokens, ctxBudget: b.ctx_budget, restartBudget: b.restart_budget),
            reader: ReaderCard(
                readMax: r.read_max, maxNotes: r.max_notes, segmentS: r.segment_s, stop: r.stop, primer: r.primer,
                dupLookback: r.dup_lookback, dupJaccard: r.dup_jaccard, journalHeader: r.journal_header, journalEmpty: r.journal_empty,
                windowHeaderPattern: r.window_header, omittedPattern: r.omitted, act: rx(r.act), noteAct: r.note_act, note: rx(r.note),
                compactPriority: r.compact_priority, capPriority: r.cap_priority, sections: r.sections.map { ($0[0], $0[1]) },
                sectionEmpty: r.section_empty, proposalTag: r.proposal_tag, reclassifyTags: r.reclassify_tags, actionTag: r.action_tag,
                proposalCue: rx(r.proposal_cue), decided: rx(r.decided), notesChars: r.notes_chars,
                guardrail: r.guard_.map { g in GuardCard(knownTags: Set((g.known_tags ?? []).map { $0.uppercased() }), ignoreActs: Set(g.ignore_acts ?? []),
                                                     maxOffProtocolRate: g.max_off_protocol_rate ?? 0.2, minLines: g.min_lines ?? 10) } ?? GuardCard(),
                directive: r.directive, systemSuffix: r.system_suffix),
            title: one(j.title), prose: one(prose),
            ask: ask,
            languages: (j.languages ?? [:]).mapValues { v in
                LanguageVariant(directive: v.directive, systemSuffix: v.system_suffix, sections: v.sections?.map { ($0[0], $0[1]) }, sectionEmpty: v.section_empty,
                                proposalCue: v.proposal_cue.map(rx), decided: v.decided.map(rx),
                                title: over(v.title, j.title), prose: over(v.prose, prose))
            })
    }
}

/// The reader protocol the weights were fine-tuned on (Android `ReaderCard`): headers, the reply
/// grammar, caps, the minutes' sections and the proposal guard. The shipped card's values are the
/// port of vieenrose/meeting-summarizer (`eval/phone_live.py`): change one only against a re-measurement.
struct ReaderCard {
    let readMax: Int
    var maxNotes: Int   // var: tests pin upstream's 6
    let segmentS: Int
    /// Ends a reading turn; `primer` is the model's reply in the primed prefix.
    let stop: String, primer: String
    let dupLookback: Int, dupJaccard: Double
    let journalHeader: String, journalEmpty: String
    /// `{k}` = window number; `{n}` = notes left out.
    let windowHeaderPattern: String, omittedPattern: String
    /// A reply line (group 1 = act, 2 = argument); the act that writes a note; a note (ts, tag, text).
    let act: NSRegularExpression, noteAct: String, note: NSRegularExpression
    /// Which tags a compacted journal keeps first; which the per-window cap keeps first, by group.
    let compactPriority: [String], capPriority: [[String]]
    /// The minutes: (header, tag) in order, and the line under an empty section.
    var sections: [(String, String)], sectionEmpty: String
    /// A `reclassifyTags` note worded as a suggestion (`proposalCue`) with none of the `decided` words is a proposal.
    let proposalTag: String, reclassifyTags: [String], actionTag: String
    var proposalCue: NSRegularExpression, decided: NSRegularExpression
    /// Title and prose read the journal compacted to this many characters (0 = all of it).
    let notesChars: Int
    /// What counts as off-protocol output, and how much of it is too much (ReaderGuard).
    var guardrail: GuardCard = GuardCard()
    /// Appended verbatim after each window's transcript, just before the model's reading turn (nil = none,
    /// upstream's protocol). A card sets it per meeting language (`ModelCard.forLanguage`).
    var directive: String? = nil
    /// Appended to the reader's system prompt (the one shipped with the weights), or nil.
    var systemSuffix: String? = nil

    func windowHeader(_ k: Int) -> String { windowHeaderPattern.replacingOccurrences(of: "{k}", with: String(k)) }
    func omitted(_ n: Int) -> String { omittedPattern.replacingOccurrences(of: "{n}", with: String(n)) }

    private func compactRank(_ n: Note) -> Int { compactPriority.firstIndex(of: n.tag?.uppercased() ?? "") ?? compactPriority.count }
    /// The cap's rank of a tag: its group in `capPriority`, the rest last.
    func capRank(_ tag: String?) -> Int { capPriority.firstIndex { $0.contains(tag?.uppercased() ?? "") } ?? capPriority.count }
    private func order(_ notes: [Note]) -> [Int] {
        notes.indices.sorted { (compactRank(notes[$0]), -$0) < (compactRank(notes[$1]), -$1) }
    }

    /// conversion_prompts.compact_notes (title/prose input for a small context).
    func compactNotes(_ notes: [Note], budgetChars: Int) -> [Note] {
        var chosen = Set<Int>(), used = 0
        for i in order(notes) {
            let t = notes[i].text.utf16.count + 24
            if used + t <= budgetChars { chosen.insert(i); used += t }
        }
        return chosen.sorted().map { notes[$0] }
    }

    /// phone_live.compact: the journal that fits `budget` tokens after a restart.
    func compact(_ journal: [Note], count: (String) -> Int, budget: Int) -> String {
        var chosen = Set<Int>(), used = 0
        for i in order(journal) {
            let t = count(ReaderProtocol.render(journal[i]))
            if used + t <= budget { chosen.insert(i); used += t }
        }
        let rest = journal.count - chosen.count
        let text = chosen.sorted().map { ReaderProtocol.render(journal[$0]) }.joined(separator: "\n") + (rest > 0 ? omitted(rest) : "")
        return text.isEmpty ? journalEmpty : text
    }

    /// realtime_agent.reclassify_proposals.
    func reclassify(_ n: Note) -> Note {
        guard reclassifyTags.contains(n.tag?.uppercased() ?? ""), find(proposalCue, n.text), !find(decided, n.text) else { return n }
        var m = n; m.tag = proposalTag; return m
    }

    /// The checked notes grouped by type; every item keeps its `[ts]`.
    func minutes(_ journal: [Note]) -> String {
        let notes = journal.map(reclassify)
        var out: [String] = []
        for (title, tag) in sections {
            let items = notes.filter { $0.tag?.uppercased() == tag }
            out.append("【\(title)】")
            out += items.isEmpty ? [sectionEmpty] : items.map { n in
                var t = n.text; while t.hasSuffix("。") { t.removeLast() }
                return "- \(t) [\(n.ts)]"
            }
        }
        return out.joined(separator: "\n")
    }

    func actions(_ journal: [Note]) -> [Note] { journal.map(reclassify).filter { $0.tag?.uppercased() == actionTag } }
}

/// The model card's guardrail settings (reader.guard, Android `GuardCard`). Absent from a card: no tag check, 20 %, 10 lines.
struct GuardCard: Equatable {
    /// The tags the model was trained to write; empty = any tag is fine.
    var knownTags: Set<String> = []
    /// Acts that end a turn rather than say something (NEXT).
    var ignoreActs: Set<String> = []
    var maxOffProtocolRate: Double = 0.2
    var minLines: Int = 10
    func known(_ tag: String?) -> Bool { tag == nil || knownTags.isEmpty || knownTags.contains(tag!.uppercased()) }
}

/// Model guardrail (Android `ReaderGuard`): how much of what the reader wrote in one job was off the
/// protocol its card describes, per non-blank reply line (the card's `ignoreActs` are not counted):
/// `nonNote` a line that is not a NOTE (never used); `malformed` a NOTE whose argument does not parse
/// (dropped); `unknownTag` a NOTE with a tag the card does not list (kept, but counted: the first sign of
/// a drifting model). Logged per job, a warning above the card's threshold, saved with the meeting, shown
/// in the AI notes panel (DEV).
struct ReaderGuard: Codable, Equatable {
    var lines = 0, notes = 0, nonNote = 0, unknownTag = 0, malformed = 0
    var offProtocol: Int { nonNote + unknownTag + malformed }
    var rate: Double { lines == 0 ? 0 : Double(offProtocol) / Double(lines) }
    /// Above the card's threshold, once there are enough lines for a rate to mean something.
    func exceeds(_ card: GuardCard) -> Bool { lines >= card.minLines && rate > card.maxOffProtocolRate }
    var summary: String { "lines=\(lines) notes=\(notes) nonNote=\(nonNote) unknownTag=\(unknownTag) malformed=\(malformed) rate=" + String(format: "%.2f", rate) }
}

/// A one-pass card's contract (`one_pass` in the card; Android `OnePassCard`): the summary prompt over the transcript, the
/// part budget inside the model's context, the length rule, and the post-processing of the reply (upstream
/// `eval/onepass_summary.py --prose-rd --rd-plan`, Prime6 = v6).
struct OnePassCard {
    /// The transcript slot of `prompt` (the Android card's).
    static let transcript = "{transcript}"
    /// The context a one-pass card opens when it names none (`context`): Prime6's 32k.
    static let defaultContext = 32768
    /// The user turn: `{transcript}` = the part's transcript lines (`[m:ss] S1: text`), `{len}` = the target length
    /// range. Everything before `{transcript}` is the prompt head, prefilled before the first line; everything after it
    /// is the tail, appended when the part is summarized.
    let prompt: String
    /// Reply budget per part (tokens), the model's context, and the slack kept free beyond the tail + reply
    /// (`slack_tokens`); `partTokens` > 0 caps a part's transcript tokens below what the context leaves.
    let maxTokens: Int, context: Int, headroom: Int, partTokens: Int
    /// The min-length rule: the end-of-turn ids are banned until the reply holds min(minChars, minFraction × the
    /// part's transcript characters) characters (Android `OnePassCard.minReplyChars`).
    let minChars: Int, minFraction: Double
    func minReplyChars(partChars: Int) -> Int { max(0, min(minChars, Int(minFraction * Double(partChars)))) }
    /// Target length (`rd_len`): base + perHour × hours, rounded to 100, capped; written as "L−100 至 L+100".
    let lenBase: Int, lenPerHour: Int, lenCap: Int
    /// A live part's head is prefilled before its length is known: it assumes this many seconds (kept for the whole part,
    /// so the cached prefix stays valid).
    let liveAssumedS: Int
    /// `##` sections a part keeps after `merge6`.
    let maxTopics: Int
    /// Min-length continuation rounds (§12 Q8, ML07G): ids banned while the reply is too short, and ids (`##`, `▁##`)
    /// banned once it has as many sections as plan items.
    let minRounds: Int, banUntilMin: Set<Int>, banSectionAfterPlan: Set<Int>
    /// The plan line the model writes first (`split_plan`): removed from the minutes. Group 1 = the line.
    let plan: NSRegularExpression
    /// Upstream meta guard (`meta_cut`), on the text a min-length continuation appends: a self-note ends the reply there.
    let metaGuard: NSRegularExpression?
    /// How two merged sections' titles are joined (§12 Q9: `A；B`); whether list markers are taken out.
    let mergeJoin: String, stripLists: Bool
    /// A speaker turn longer than this many tokens is prefilled line by line (a monologue would otherwise hold the
    /// prefill back until its speaker changes).
    let pendingMaxTokens: Int

    var head: String { prompt.components(separatedBy: Self.transcript)[0] }
    var tail: String { prompt.components(separatedBy: Self.transcript).dropFirst().joined(separator: Self.transcript) }

    /// `rd_len` for a transcript spanning `seconds`.
    func lengthRange(seconds: Int) -> String {
        let raw = Double(lenBase) + Double(lenPerHour) * Double(max(0, seconds)) / 3600
        let l = min(lenCap, Int((raw / 100).rounded(.toNearestOrEven)) * 100)
        return "\(l - 100) 至 \(l + 100)"
    }
    func render(_ part: String, len: String) -> String { prompt.replacingOccurrences(of: "{len}", with: len).replacingOccurrences(of: Self.transcript, with: part) }
}

extension ReaderCard {
    /// The reader protocol of a card that has none (one pass): never read; every value neutral.
    static let unused = ReaderCard(
        readMax: 0, maxNotes: 0, segmentS: 0, stop: "", primer: "", dupLookback: 0, dupJaccard: 1, journalHeader: "", journalEmpty: "",
        windowHeaderPattern: "", omittedPattern: "", act: rx("$^"), noteAct: "", note: rx("$^"), compactPriority: [], capPriority: [],
        sections: [], sectionEmpty: "", proposalTag: "", reclassifyTags: [], actionTag: "", proposalCue: rx("$^"), decided: rx("$^"), notesChars: 0)
}
