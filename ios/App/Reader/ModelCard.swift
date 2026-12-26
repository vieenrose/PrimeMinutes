import Foundation

/// Everything model-specific the app needs to drive a summarizer or Ask model (port of Android `ModelCard`),
/// read from the bundled `model_cards/<name>.json`: chat template, sampler, the one-pass / brief protocol,
/// the title call and Ask's prompts. New weights with another template or protocol need a new card, not new code.
///
/// `mode`: `onePass` (a v6 summarizer that writes the minutes of a whole part of the meeting in one reply),
/// `brief` (Prime8 SUMMARY_BRIEF_500: the whole transcript in, a short brief out), or `reader` (a v4 Gemma
/// meeting-agent card with no `mode` key, read for its template, sampler and Ask prompts only).
struct ModelCard {
    let name: String
    var mode: Mode = .onePass
    enum Mode: String { case onePass = "one_pass", brief, reader }
    /// The one-pass contract (prompt, part budget, min length, post-processing); nil unless `mode == .onePass`.
    var onePass: OnePassCard? = nil
    /// The brief contract (`mode == .brief`).
    var brief: BriefCard? = nil
    /// Optional text put before every task prompt the app builds from this card (brief, title, Ask's system prompt).
    var systemHeader: String? = nil
    let template: ChatTemplate
    let sampler: Sampler
    var title: TitleCard
    let ask: AskCard

    /// Always false: a card asking for thinking is read without it (Prime8 locks enable_thinking=false).
    var enableThinking: Bool { false }

    /// `prompt` with the card's `systemHeader` first (unchanged without one).
    func withHeader(_ prompt: String) -> String { systemHeader.map { $0 + prompt } ?? prompt }

    /// The sampler profile (Android `SamplerProfile`). `topK`/`topP`/`temp` are what every card has; the penalties are
    /// off unless a card sets them: repeat penalty over the last `repeatLastN` tokens, DRY (multiplier, base, allowed
    /// length, last n, sequence breakers as text), min-p, logit softcap, chain order, prompt tail and fixed seed.
    struct Sampler: Equatable {
        let topK: Int, topP: Float, temp: Float
        var repeatPenalty: Float = 1, repeatLastN = 0
        var dryMultiplier: Float = 0, dryBase: Float = 1.75, dryAllowedLength = 2, dryLastN = 0
        /// DRY sequence breakers (llama.cpp's default set): a match does not extend across them. Tokenized by the session.
        var dryBreakers: [String] = []
        /// Static additive logit bias (token id → bias; −inf bans), `logit_bias` in the card.
        var logitBias: [Int: Float] = [:]
        /// Penalties also see the prompt's last tokens. Off by default, as on Android (history = the reply only).
        var historyFromPrompt = false
        /// v6 (meeting-summarizer eval/lt_server.py `chain`, Android `SamplerProfile`): min-p, the logit softcap, the chain
        /// order, the prompt tail the penalties see (`history_prompt_tail`) and the card's fixed seed.
        var minP: Float = 0, softcap: Float = 0, chain = false, historyPromptTail = 0, seed = 0
        /// SamplerProfile v2.1 (Prime6 v2 Option C, the published `sampler_profile.json`): the engine-side controls of decode_ctl.h. Nil: none.
        var v21: V21Profile? = nil
        /// Any engine-side extension beyond plain top-k / top-p / temperature (the engine's extended sampler is needed).
        var extended: Bool { repeatPenalty != 1 || dryMultiplier > 0 || !logitBias.isEmpty || chain || softcap > 0 }
    }

    /// SamplerProfile v2.1 of a published `sampler_profile.json` (Android `V21Profile`): numeric / `[m:ss]` tokens exempt from the
    /// repeat penalty, the script ban (Hangul, Cyrillic, Arabic, Thai, Devanagari; Kana too when the prompt holds fewer than
    /// `kanaBanBelow` Kana), the divider ban (`dividerIds` for the whole generation, plus the line-start guard) and the dynamic
    /// `<eos>` mask of the min-length rule (set per call by the one-pass lane). DRY breakers longer than one character (`##`)
    /// match as substrings, single characters as before.
    struct V21Profile: Equatable {
        var exemptRepeat = true, scriptBan = true, kanaBanBelow = 3
        var dividerIds: [Int] = []
        var lineGuard = true
        static let version = "v2.1"
        /// The ids file the profile names (`divider_ban.ids`), from the bundle's `sampler_profile/` or `$VOX_MODEL_CARDS/../sampler_profile/`.
        static func loadIds(_ name: String) throws -> [Int] {
            let stem = (name as NSString).deletingPathExtension, ext = (name as NSString).pathExtension
            let url = Bundle.main.url(forResource: stem, withExtension: ext, subdirectory: "sampler_profile")
                ?? ProcessInfo.processInfo.environment["VOX_MODEL_CARDS"].map { URL(fileURLWithPath: $0).deletingLastPathComponent().appendingPathComponent("sampler_profile/\(name)") }
            guard let url, let text = try? String(contentsOf: url, encoding: .utf8) else { throw ReaderError(description: "no sampler profile resource \(name)") }
            return text.split(whereSeparator: { $0 == "," || $0.isNewline }).compactMap { Int($0.trimmingCharacters(in: .whitespaces)) }
        }
    }

    /// The brief protocol (Prime8 SUMMARY_BRIEF_500): `prompt` holds the whole transcript (`{transcript}`, rendered
    /// lines `[m:ss] S1: text`) in one user turn; the reply is a brief of at most `maxChars` characters with a few
    /// `[mm:ss]` anchors, at most `maxTokens` tokens, drawn with `sampler` (nil: the card's) and steered by `guard`.
    struct BriefCard {
        let prompt: String, maxTokens: Int
        var maxChars: Int = 500
        var sampler: Sampler? = nil
        var `guard`: BriefGuardCard? = nil
        var swaSnapshots: Int = 0
    }

    /// The brief guard's settings (maintainer BriefGuardConfig; see `BriefGuard`).
    struct BriefGuardCard: Equatable {
        var rampStart: Int = 446, rampEnd: Int = 488
        var eosBoostStart: Float = 1.5, eosBoostEnd: Float = 24
        var hardCapChars: Int = 500, maxTimestamps: Int = 6
        var sentenceEnds: String = "。！？!?"
    }

    /// The title call: `prompt` (`{outline}` or `{transcript}` slot) at temperature 0, at most `maxTokens`.
    /// The title grammar (`root ::= [^\n#\[\]「」"]{minChars,maxChars}`) is applied by the app: tokens holding one
    /// of `excludeChars` are banned while sampling and the reply is cut to `maxChars` (`clean`).
    struct TitleCard {
        enum Source: String { case outline, transcript }
        let prompt: String, maxTokens: Int, label: NSRegularExpression?
        var maxChars: Int = 36, minChars: Int = 4, excludeChars: String = "\n#[]「」\""
        var source: Source = .outline
        var stop: String? = nil
        var longPrompt: String? = nil
        var maxWords: Int? = nil
        /// Ban the tokens holding a letter of a foreign script (Hangul, Kana except ・, Cyrillic, Arabic, Thai, Devanagari)
        /// while the title is written (card `script_ban`, item 245: 優화).
        var scriptBan: Bool = false
        /// The title's length controller (card `length_ctl`), nil: off.
        var lengthCtl: LengthCtl? = nil

        /// Item 245 (titles of 33-37 characters): lengths in display units (Han / fullwidth 2, else 1).
        struct LengthCtl: Equatable {
            let eosFrom: Int, hardStop: Int, boost: [Float], connectors: [String], connectorPenalty: Float
        }

        private static let quotePairs: [(Character, Character)] = [
            ("\"", "\""), ("'", "'"), ("「", "」"), ("『", "』"), ("《", "》"), ("“", "”"), ("‘", "’")
        ]
        private static let tsPattern = rx(#"[\[［]\s*\d{1,2}:\d{2}(?::\d{2})?\s*[\]］]"#)
        private static let headingPattern = rx(#"^#+\s*"#)

        private static func isEnglishTitle(_ s: String) -> Bool {
            var cjk = 0, latin = 0
            for scalar in s.unicodeScalars {
                if (0x4E00...0x9FFF).contains(scalar.value) { cjk += 1 }
                else if (0x41...0x5A).contains(scalar.value) || (0x61...0x7A).contains(scalar.value) { latin += 1 }
            }
            return cjk == 0 || latin > cjk * 3
        }

        private static func hasWrappingQuotes(_ s: String, open: Character, close: Character) -> Bool {
            guard s.count >= 2, s.first == open, s.last == close else { return false }
            if open == close {
                return !s.dropFirst().dropLast().contains(open)
            }
            var depth = 0
            let chars = Array(s)
            for (i, ch) in chars.enumerated() {
                if ch == open { depth += 1 }
                else if ch == close { depth -= 1 }
                if i < chars.count - 1 && depth <= 0 { return false }
            }
            return depth == 0
        }

        /// The reply as a title: first non-empty line, `<turn|>`/`stop` trimmed, label/timestamps/headings/wrapping quotes
        /// stripped in a loop, excluded characters removed, cut to `maxWords` (EN) or fit to `maxChars` (CJK/default, `fit`); nil under `minChars`.
        func clean(_ reply: String) -> String? {
            var raw = reply.components(separatedBy: "<turn|>")[0]
            if let stop, !stop.isEmpty {
                let trimmed = String(raw.drop(while: \.isWhitespace))
                raw = trimmed.contains(stop) ? trimmed.components(separatedBy: stop)[0] : trimmed
            }
            let lines = raw.trimmingCharacters(in: .whitespacesAndNewlines)
                .split(whereSeparator: \.isNewline)
                .map { $0.trimmingCharacters(in: .whitespaces) }
            guard var t = lines.first(where: { !$0.isEmpty }) else { return nil }
            var changed = true
            while changed && !t.isEmpty {
                changed = false
                let prev = t
                if let label { t = replace(label, t, "") }
                t = replace(Self.tsPattern, t, "")
                t = replace(Self.headingPattern, t, "").trimmingCharacters(in: .whitespaces)
                if Self.quotePairs.contains(where: { Self.hasWrappingQuotes(t, open: $0.0, close: $0.1) }) {
                    t = String(t.dropFirst().dropLast()).trimmingCharacters(in: .whitespaces)
                }
                if t != prev { changed = true }
            }
            let ex = Set(excludeChars)
            t = String(t.filter { !ex.contains($0) }).trimmingCharacters(in: .whitespaces)
            if let maxWords, maxWords > 0, Self.isEnglishTitle(t) {
                let words = t.split(whereSeparator: \.isWhitespace)
                if words.count > maxWords {
                    t = words.prefix(maxWords).joined(separator: " ")
                }
            } else {
                t = Self.fit(t, maxChars, minChars)
            }
            return t.count >= minChars ? t : nil
        }

        /// Clause separators: a title is cut just before one (and never ends on one after a cut).
        private static let sep = Set("，。！？、；：,.!?;:…—–|｜/／·".unicodeScalars.map(\.value))
        private static let open = Set("（(《〈【「『［[“‘".unicodeScalars.map(\.value))
        private static let close = Set("）)》〉】」』］]”’".unicodeScalars.map(\.value))
        /// CJK conjunctions a title may be cut before (以及 = before 以).
        private static let conn = Set("與及並和暨或".unicodeScalars.map(\.value))
        /// Words ending in a `conn` character: no cut inside them.
        private static let connBlock: Set<String> = [
            "參與", "給與", "贈與", "授與", "賦與", "参与", "给与", "赠与", "授与", "赋与",
            "涉及", "普及", "波及", "危及", "顧及", "顾及", "提及", "觸及", "触及", "論及", "论及", "遍及", "溯及", "不及", "以及",
            "溫和", "温和", "緩和", "缓和", "調和", "调和", "平和", "總和", "总和", "柔和", "謙和", "谦和", "祥和", "附和",
            "隨和", "随和", "講和", "讲和", "求和", "議和", "议和", "共和", "中和", "飽和", "饱和", "違和", "违和",
            "合並", "吞並", "兼並", "歸並", "一並", "抑或",
        ]
        /// Item 245: function words a cut title may not end on (dropped after a cut), and the words ending in one that stay.
        private static let part = Set("的之是對於对于".unicodeScalars.map(\.value))
        private static let part2: Set<String> = ["關於", "對於", "由於", "至於", "基於", "針對", "有關", "及其", "关于", "对于", "由于", "至于", "基于", "针对", "有关"]
        private static let partBlock: Set<String> = [
            "目的", "標的", "标的", "有的", "別的", "别的", "總之", "总之", "反之", "但是", "就是", "還是", "还是", "可是", "或是", "總是", "总是",
            "凡是", "於是", "于是", "正是", "真是", "也是", "都是", "只是", "不是", "面對", "面对", "絕對", "绝对", "相對", "相对", "應對", "应对",
            "核對", "核对", "比對", "比对", "配對", "配对", "反對", "反对", "等於", "等于", "終於", "终于", "屬於", "属于", "在於", "在于",
            "位於", "位于", "處於", "处于", "善於", "善于", "易於", "易于", "過於", "过于", "便於", "便于", "樂於", "乐于", "勇於", "勇于",
        ]
        private static let stopWords: Set<String> = ["and", "or", "of", "the", "for", "with", "to", "a", "an", "in", "on", "at", "by", "from", "vs"]
        /// Spaces for the cut, the same set as Android (Java's and Swift's whitespace tables differ).
        private static func isWs(_ c: UInt32) -> Bool { c == 0x20 || (0x09...0x0D).contains(c) || c == 0xA0 || c == 0x3000 }
        private static func isLatin(_ c: UInt32) -> Bool { (0x41...0x5A).contains(c) || (0x61...0x7A).contains(c) }
        private static func isHan(_ c: UInt32) -> Bool { (0x3400...0x9FFF).contains(c) || (0xF900...0xFAFF).contains(c) || (0x20000...0x2FFFF).contains(c) }
        private static func str(_ v: ArraySlice<UInt32>) -> String {
            var u = String.UnicodeScalarView(); for x in v { if let s = Unicode.Scalar(x) { u.append(s) } }; return String(u)
        }

        /// The title at most `max` Unicode scalars (Android: code points), cut at a clean place (item 243: `…並規劃搬`).
        /// Unchanged when it fits. Otherwise the longest prefix of at least `max(min, max / 3)` scalars that ends at a clause
        /// separator, a bracket, a space or a CJK/Latin letter boundary; failing that, before a CJK conjunction (與及並和暨或,
        /// not inside 參與 / 涉及 / 緩和…; 以及 before 以); failing that, the hard cut. Trailing separators, spaces, opening
        /// brackets, conjunctions and English function words (and, of, the…) are then dropped, and an unclosed bracket is cut
        /// off. Same algorithm as Android `ModelCard.TitleCard.fit`, shared vectors in `tests/golden/title_fit_vectors.json`.
        static func fit(_ t: String, _ max: Int, _ min: Int) -> String {
            let c = t.unicodeScalars.map(\.value)
            if c.count <= max || max <= 0 { return t }
            let keep = Swift.max(min, max / 3)
            func strong(_ i: Int) -> Bool {
                let a = c[i - 1], b = c[i]
                return sep.contains(b) || open.contains(b) || close.contains(a) || isWs(b) ||
                    (isLatin(a) && isHan(b)) || (isHan(a) && isLatin(b))
            }
            func weak(_ i: Int) -> Bool {
                let b = c[i]
                if b == 0x4EE5, i + 1 < c.count, c[i + 1] == 0x53CA { return true }   // 以及
                guard conn.contains(b) else { return false }
                return !connBlock.contains(str(c[(i - 1)...i]))
            }
            let range = Array(stride(from: max, through: keep, by: -1))
            let cut = range.first(where: strong) ?? range.first(where: weak)
            var out = Array(c.prefix(cut ?? max))
            if cut != nil {
                var n = out.count
                while n > 0 {
                    let x = out[n - 1]
                    let pair = n >= 2 ? str(out[(n - 2)...(n - 1)]) : ""
                    let dropConn = conn.contains(x) && (n < 2 || !connBlock.contains(pair))
                    if n >= 2 && part2.contains(pair) { n -= 2; continue }
                    let dropPart = part.contains(x) && (n < 2 || !partBlock.contains(pair))
                    if sep.contains(x) || open.contains(x) || isWs(x) || dropConn || dropPart { n -= 1 } else { break }
                }
                // An opening bracket left without its close: cut before it.
                var openAt = -1, depth = 0
                var i = n - 1
                while i >= 0 {
                    if close.contains(out[i]) { depth += 1 } else if open.contains(out[i]) { if depth == 0 { openAt = i; break } else { depth -= 1 } }
                    i -= 1
                }
                if openAt >= 0 { n = openAt; while n > 0 && (sep.contains(out[n - 1]) || isWs(out[n - 1])) { n -= 1 } }
                out = Array(out.prefix(n))
                while true {   // a trailing English function word ("budget and")
                    var e = out.count
                    while e > 0 && isWs(out[e - 1]) { e -= 1 }
                    var k = e
                    while k > 0 && isLatin(out[k - 1]) { k -= 1 }
                    if k > 0 && k < e && isWs(out[k - 1]) && stopWords.contains(str(out[k..<e]).lowercased()) {
                        var m = k
                        while m > 0 && isWs(out[m - 1]) { m -= 1 }
                        out = Array(out.prefix(m))
                    } else { break }
                }
                if out.count < min { out = Array(c.prefix(max)) }
            }
            var a = 0, e = out.count
            while a < e && isWs(out[a]) { a += 1 }
            while e > a && isWs(out[e - 1]) { e -= 1 }
            return str(out[a..<e])
        }
    }

    /// Ask's answer budget, system prompts, and optional Prime8 Ask options.
    struct AskCard {
        enum Order: String { case rank, invertedU = "inverted_u" }
        static let defaultCitation = "[[{k}]]"
        static let defaultCitationPattern = rx(#"\[{1,2}(\d{1,3})]{1,2}"#)

        let answerTokens: Int, noExcerpts: String, system: [String: String]
        var answerIn: [String: String] = [:]
        var speakerLine: String? = nil
        var maxExcerpts: Int? = nil, excerptTokens: Int? = nil
        var questionBefore: String? = nil, questionAfter: String = "{question}"
        var order: Order = .rank
        var citation: String = defaultCitation
        var citationPattern: NSRegularExpression = defaultCitationPattern
        var abstentions: [String] = []
        var sampler: Sampler? = nil

        func tag(_ k: Int) -> String { citation.replacingOccurrences(of: "{k}", with: String(k)) }
        func before(_ question: String) -> String? { questionBefore?.replacingOccurrences(of: "{question}", with: question) }
        func after(_ question: String) -> String { questionAfter.replacingOccurrences(of: "{question}", with: question) }
        /// `xs` (in rank order) in the order the prompt lists them (`[R1, R3, R5, R6, R4, R2]` for `invertedU`).
        func ordered<T>(_ xs: [T]) -> [T] {
            switch order {
            case .rank: return xs
            case .invertedU:
                let even = xs.enumerated().filter { $0.offset % 2 == 0 }.map(\.element)
                let odd = xs.enumerated().filter { $0.offset % 2 == 1 }.map(\.element).reversed()
                return even + odd
            }
        }
        func abstains(_ answer: String) -> Bool { abstentions.contains { answer.contains($0) } }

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
    var askContext: Int { min(onePass?.context ?? Self.askContextCap, Self.askContextCap) }
    /// The sampler Ask drives the model with: `ask.sampler` when set, else the card's sampler, with `"["`
    /// kept as a DRY sequence breaker so `[[k]]` citations are preserved when DRY runs.
    var askSampler: Sampler {
        var s = ask.sampler ?? sampler
        if !s.dryBreakers.contains("[") { s.dryBreakers.append("[") }
        return s
    }

    /// The primary shipped model card.
    static let `default`: ModelCard = load("prime6-3.5gb-v6")

    /// From the app bundle, else `$VOX_MODEL_CARDS/` (the host test runner).
    static func load(_ name: String) -> ModelCard {
        let url = Bundle.main.url(forResource: name, withExtension: "json", subdirectory: "model_cards")
            ?? ProcessInfo.processInfo.environment["VOX_MODEL_CARDS"].map { URL(fileURLWithPath: $0).appendingPathComponent("\(name).json") }
        guard let url, let data = try? Data(contentsOf: url) else { fatalError("no model card \(name)") }
        do { return try parse(data) } catch { fatalError("model card \(name): \(error)") }
    }

    private struct Raw: Decodable {
        struct T: Decodable { let bos: String, bos_id: Int, system: String, user: String, model: String, end: String, sep: String, stop_ids: [Int] }
        /// `min_length` as sampler_profile.json writes it: only its `restart_guard` is read here.
        struct ML: Decodable { let restart_guard: ModeEntry? }
        struct S: Decodable {
            let top_k: Int, top_p: Float
            /// `temp`, or `temperature` as sampler_profile.json names it; 0 is greedy (no division, no default). `temp` wins when both are there.
            let temp: Float?, temperature: Float?
            let restart_guard: ModeEntry?, min_length: ML?
            let repeat_penalty: RP?, repeat_last_n: Int?
            let dry_multiplier: Float?, dry_base: Float?, dry_allowed_length: Int?, dry_last_n: Int?, dry_breakers: [String]?
            /// The published `sampler_profile.json` shape: `dry {…}`, `history {prompt_tail_tokens}`, `logit_softcap`, `order`, and the v2.1 controls.
            let dry: Dry?, history: Hist?, logit_softcap: Float?, order: [String]?
            let sampler_profile_version: String?, script_ban: SB?, divider_ban: DB?, postproc: String?
            let history_from_prompt: Bool?
            let min_p: Float?, softcap: Float?, chain: Bool?, history_prompt_tail: Int?, seed: Int?
            let logit_bias: [String: Bias]?
        }
        /// `repeat_penalty`: a number (card) or `{value, last_n}` (sampler_profile.json).
        struct RP: Decodable {
            let value: Float, lastN: Int?
            private enum K: String, CodingKey { case value, last_n }
            init(from d: Decoder) throws {
                if let c = try? d.singleValueContainer(), let f = try? c.decode(Float.self) { value = f; lastN = nil; return }
                let c = try d.container(keyedBy: K.self)
                value = try c.decodeIfPresent(Float.self, forKey: .value) ?? 1; lastN = try c.decodeIfPresent(Int.self, forKey: .last_n)
            }
        }
        struct Dry: Decodable { let multiplier: Float?, base: Float?, allowed_length: Int?, last_n: Int?, sequence_breakers_contain: [String]? }
        struct Hist: Decodable { let prompt_tail_tokens: Int?, include_generated: Bool? }
        struct SB: Decodable { let hangul: Bool?, cyrillic: Bool?, arabic: Bool?, thai: Bool?, devanagari: Bool?, kana_if_prompt_kana_lt: Int? }
        struct DB: Decodable {
            let ids: [Int], file: String?, hasLineGuard: Bool
            private enum K: String, CodingKey { case ids, line_guard }
            init(from d: Decoder) throws {
                let c = try d.container(keyedBy: K.self)
                if let a = try? c.decode([Int].self, forKey: .ids) { ids = a; file = nil } else { ids = []; file = try c.decodeIfPresent(String.self, forKey: .ids) }
                hasLineGuard = c.contains(.line_guard)
            }
        }
        /// A `restart_guard` entry: the card's string, or the published profile's object (`{"mode": "v2.1", …}`).
        struct ModeEntry: Decodable {
            let mode: String?
            private enum K: String, CodingKey { case mode }
            init(from d: Decoder) throws {
                if let c = try? d.singleValueContainer(), let s = try? c.decode(String.self) { mode = s; return }
                mode = try d.container(keyedBy: K.self).decodeIfPresent(String.self, forKey: .mode)
            }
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
        struct OP: Decodable {
            let prompt: String, max_tokens: Int
            let part_tokens: Int?, slack_tokens: Int?, min_chars: Int?, min_fraction: Double?, max_topics: Int?
            let meta_cut: String?, strip_lists: Bool?
            let context: Int?, len_base: Int?, len_per_hour: Int?, len_cap: Int?, live_assumed_s: Int?
            let plan: String?, merge_join: String?, pending_max_tokens: Int?, feed_slice_tokens: Int?, swa_snapshots: Int?
            let min_rounds: Int?, ban_ids_until_min: [Int]?, ban_section_ids_after_plan: [Int]?
            let restart_guard: ModeEntry?, min_length: ML?, postproc: String?
        }
        struct BG: Decodable {
            let ramp_start: Int?, ramp_end: Int?
            let eos_boost_start: Float?, eos_boost_end: Float?
            let hard_cap_chars: Int?, max_timestamps: Int?
            let sentence_ends: String?
        }
        struct B: Decodable {
            let prompt: String, max_tokens: Int, max_chars: Int?
            let sampler: S?, `guard`: BG?, swa_snapshots: Int?
        }
        struct LC: Decodable {
            let eos_from: Int, hard_stop: Int, boost: [Float], connectors: [String], connector_penalty: Float
        }
        struct Ti: Decodable {
            let prompt: String, max_tokens: Int, label: String?
            let max_chars: Int?, min_chars: Int?, exclude_chars: String?
            let source: String?, stop: String?
            let long_prompt: String?, max_words: Int?
            let script_ban: Bool?, length_ctl: LC?
        }
        struct A: Decodable {
            let answer_tokens: Int, no_excerpts: String, system: [String: String], answer_in: [String: String]?, speaker_line: String?
            let max_excerpts: Int?, excerpt_tokens: Int?
            let question_before: String?, question_after: String?, order: String?
            let citation: String?, citation_pattern: String?, abstentions: [String]?
            let sampler: S?
        }
        let schema: Int, name: String, template: T, sampler: S, title: Ti, ask: A
        let mode: String?, system_header: String?
        let one_pass: OP?, brief: B?
        let restart_guard: ModeEntry?, min_length: ML?
    }

    /// CHAIN_ORDER of the engine (cpp/mfa/sampler.h), as sampler_profile.json writes its `order`.
    static let chainOrder = ["logit_bias", "repeat_penalty", "dry", "top_k", "top_p", "min_p", "temperature", "sample"]

    private static func parseSampler(_ s: Raw.S) throws -> Sampler {
        guard let temp = s.temp ?? s.temperature else { throw ReaderError(description: "sampler has neither temp nor temperature") }
        if let o = s.order, o != chainOrder { throw ReaderError(description: "sampler order \(o) (supported: \(chainOrder))") }
        if let h = s.history, h.include_generated == false { throw ReaderError(description: "sampler history without the generated tokens") }
        var v21: V21Profile? = nil
        if s.sampler_profile_version == V21Profile.version {
            if let sb = s.script_ban, !([sb.hangul, sb.cyrillic, sb.arabic, sb.thai, sb.devanagari].allSatisfy { $0 == true }) {
                throw ReaderError(description: "v2.1 script_ban: all five scripts are banned")
            }
            let ids = try s.divider_ban.map { $0.file != nil ? try V21Profile.loadIds($0.file!) : $0.ids } ?? []
            v21 = V21Profile(exemptRepeat: true, scriptBan: s.script_ban != nil, kanaBanBelow: s.script_ban?.kana_if_prompt_kana_lt ?? (s.script_ban != nil ? 3 : 0),
                             dividerIds: ids, lineGuard: s.divider_ban?.hasLineGuard ?? false)
        }
        return Sampler(topK: s.top_k, topP: s.top_p, temp: temp, repeatPenalty: s.repeat_penalty?.value ?? 1,
                repeatLastN: s.repeat_last_n ?? s.repeat_penalty?.lastN ?? 0,
                dryMultiplier: s.dry_multiplier ?? s.dry?.multiplier ?? 0, dryBase: s.dry_base ?? s.dry?.base ?? 1.75,
                dryAllowedLength: s.dry_allowed_length ?? s.dry?.allowed_length ?? 2,
                dryLastN: s.dry_last_n ?? s.dry?.last_n ?? 0, dryBreakers: s.dry_breakers ?? s.dry?.sequence_breakers_contain ?? [],
                logitBias: Dictionary(uniqueKeysWithValues: (s.logit_bias ?? [:]).compactMap { k, v in Int(k).map { ($0, v.v) } }),
                historyFromPrompt: s.history_from_prompt ?? false, minP: s.min_p ?? 0, softcap: s.softcap ?? s.logit_softcap ?? 0,
                chain: s.chain ?? (s.order != nil), historyPromptTail: s.history_prompt_tail ?? s.history?.prompt_tail_tokens ?? 0, seed: s.seed ?? 0,
                v21: v21)
    }

    /// The opt-in restart guard, from the most specific place that names one: `one_pass`, then the card's root, then `sampler`;
    /// in each, `"restart_guard": "v1"` or `"min_length": {"restart_guard": "v1"}`. Absent = `.none`, so a card without it reads and runs as before.
    private static func restartGuard(_ j: Raw) throws -> RestartGuard {
        let named = (j.one_pass?.restart_guard ?? j.one_pass?.min_length?.restart_guard
            ?? j.restart_guard ?? j.min_length?.restart_guard
            ?? j.sampler.restart_guard ?? j.sampler.min_length?.restart_guard).map { $0.mode ?? "none" }
        guard let g = RestartGuard.parse(named) else { throw ReaderError(description: "restart_guard \(named ?? "")") }
        return g
    }

    private static func postProc(_ v: String?) throws -> OnePassCard.PostProc {
        guard let v, !v.isEmpty else { return .standard }
        if v.hasPrefix("v2nocap") { return .v2NoCap }
        throw ReaderError(description: "postproc '\(v)' (supported: v2nocap)")
    }

    static func parse(_ data: Data) throws -> ModelCard {
        let j = try JSONDecoder().decode(Raw.self, from: data)
        guard j.schema == schema else { throw ReaderError(description: "model card schema \(j.schema), expected \(schema)") }
        let modeStr = j.mode ?? ""
        let mode: Mode
        switch modeStr {
        case "one_pass": mode = .onePass
        case "brief": mode = .brief
        case "", "reader": mode = .reader
        default: throw ReaderError(description: "model card mode \(modeStr)")
        }
        let t = j.template
        let sampler = try parseSampler(j.sampler)
        let template = ChatTemplate(bos: t.bos, bosId: t.bos_id, system: t.system, user: t.user, model: t.model, end: t.end, sep: t.sep, stopIds: Set(t.stop_ids))
        let ti = j.title
        guard let titleSrc = TitleCard.Source(rawValue: ti.source ?? "outline") else {
            throw ReaderError(description: "title source \(ti.source ?? "")")
        }
        let title = TitleCard(
            prompt: ti.prompt, maxTokens: ti.max_tokens, label: ti.label.flatMap { $0.isEmpty ? nil : rx($0) },
            maxChars: ti.max_chars ?? 36, minChars: ti.min_chars ?? 4,
            excludeChars: ti.exclude_chars ?? "\n#[]「」\"",
            source: titleSrc, stop: ti.stop.flatMap { $0.isEmpty ? nil : $0 },
            longPrompt: ti.long_prompt.flatMap { $0.isEmpty ? nil : $0 },
            maxWords: ti.max_words,
            scriptBan: ti.script_ban ?? false,
            lengthCtl: ti.length_ctl.map { TitleCard.LengthCtl(eosFrom: $0.eos_from, hardStop: $0.hard_stop, boost: $0.boost, connectors: $0.connectors, connectorPenalty: $0.connector_penalty) })
        let a = j.ask
        guard let askOrder = AskCard.Order(rawValue: a.order ?? "rank") else {
            throw ReaderError(description: "ask order \(a.order ?? "")")
        }
        let ask = AskCard(
            answerTokens: a.answer_tokens, noExcerpts: a.no_excerpts, system: a.system, answerIn: a.answer_in ?? [:],
            speakerLine: a.speaker_line.flatMap { $0.isEmpty ? nil : $0 },
            maxExcerpts: a.max_excerpts, excerptTokens: a.excerpt_tokens,
            questionBefore: a.question_before.flatMap { $0.isEmpty ? nil : $0 },
            questionAfter: a.question_after.flatMap { $0.isEmpty ? nil : $0 } ?? "{question}",
            order: askOrder,
            citation: a.citation.flatMap { $0.isEmpty ? nil : $0 } ?? AskCard.defaultCitation,
            citationPattern: a.citation_pattern.flatMap { $0.isEmpty ? nil : rx($0) } ?? AskCard.defaultCitationPattern,
            abstentions: a.abstentions ?? [],
            sampler: try a.sampler.map(parseSampler))

        var op: OnePassCard? = nil
        if let o = j.one_pass {
            guard o.prompt.contains(OnePassCard.transcript) else { throw ReaderError(description: "one_pass prompt has no \(OnePassCard.transcript) slot") }
            let ctx = o.context ?? OnePassCard.defaultContext, slack = o.slack_tokens ?? 64
            guard o.max_tokens > 0, ctx > o.max_tokens + slack else { throw ReaderError(description: "one_pass budget does not fit its context") }
            op = OnePassCard(
                prompt: o.prompt, maxTokens: o.max_tokens, context: ctx, headroom: slack, partTokens: o.part_tokens ?? 0,
                minChars: o.min_chars ?? 1500, minFraction: o.min_fraction ?? 0.07,
                lenBase: o.len_base ?? 800, lenPerHour: o.len_per_hour ?? 500, lenCap: o.len_cap ?? 2200, liveAssumedS: o.live_assumed_s ?? 3600,
                maxTopics: o.max_topics ?? 6, minRounds: o.min_rounds ?? 3, banUntilMin: Set(o.ban_ids_until_min ?? [1, 106]),
                banSectionAfterPlan: Set(o.ban_section_ids_after_plan ?? [1408, 11722]),
                plan: rx(o.plan ?? #"^\s*(# ?計畫[：:][^\n]*)\n+"#), metaGuard: o.meta_cut.flatMap { $0.isEmpty ? nil : rx($0) },
                mergeJoin: o.merge_join ?? "；", stripLists: o.strip_lists ?? true,
                pendingMaxTokens: o.pending_max_tokens ?? 2048,
                feedSliceTokens: o.feed_slice_tokens ?? 512,
                swaSnapshots: min(16, max(0, o.swa_snapshots ?? 0)),
                restartGuard: try restartGuard(j),
                postProc: try postProc(o.postproc ?? j.sampler.postproc))
            if op!.restartGuard == .v21 && j.sampler.sampler_profile_version != V21Profile.version { throw ReaderError(description: "restart_guard v2.1 needs the sampler_profile_version v2.1 sampler profile") }
        }
        if mode == .onePass && op == nil { throw ReaderError(description: "one_pass card without one_pass section") }

        var brief: BriefCard? = nil
        if let b = j.brief {
            guard b.prompt.contains(OnePassCard.transcript) else { throw ReaderError(description: "brief prompt has no \(OnePassCard.transcript) slot") }
            let g = b.guard.map {
                BriefGuardCard(
                    rampStart: $0.ramp_start ?? 446, rampEnd: $0.ramp_end ?? 488,
                    eosBoostStart: $0.eos_boost_start ?? 1.5, eosBoostEnd: $0.eos_boost_end ?? 24,
                    hardCapChars: $0.hard_cap_chars ?? 500, maxTimestamps: $0.max_timestamps ?? 6,
                    sentenceEnds: $0.sentence_ends.flatMap { $0.isEmpty ? nil : $0 } ?? "。！？!?")
            }
            brief = BriefCard(prompt: b.prompt, maxTokens: b.max_tokens, maxChars: b.max_chars ?? 500,
                              sampler: try b.sampler.map(parseSampler), guard: g,
                              swaSnapshots: min(16, max(0, b.swa_snapshots ?? 0)))
        }
        if mode == .brief && brief == nil { throw ReaderError(description: "brief card without brief section") }

        return ModelCard(
            name: j.name, mode: mode, onePass: op, brief: brief,
            systemHeader: j.system_header.flatMap { $0.isEmpty ? nil : $0 },
            template: template, sampler: sampler, title: title, ask: ask)
    }
}

/// The opt-in restart guard of a one-pass card (`"restart_guard": "v1"`); its logic is `RestartGuard.swift`. A card without the key
/// reads `.none`: nothing runs and the part is unchanged.
enum RestartGuard: Equatable {
    case none, v1
    /// `restart_guard_v2_1.py` (SamplerProfile v2.1, Prime6 v2 Option C RC2): `RestartGuardV21.swift`.
    case v21

    /// The card's value: absent / "" / "none" = off, "v1" = the guard (Android `RestartGuard.parseMode`, same spellings). Anything
    /// else is refused (a card asking for a guard this build does not have must not silently run without it).
    static func parse(_ s: String?) -> RestartGuard? {
        switch s?.trimmingCharacters(in: .whitespacesAndNewlines) {
        case nil, "", "none": return RestartGuard.none
        case "v1": return .v1
        case "v2.1", "v2_1": return .v21
        default: return nil
        }
    }
}

/// A one-pass card's contract (`one_pass` in the card; Android `OnePassCard`): the summary prompt over the transcript, the
/// part budget inside the model's context, the length rule, and the post-processing of the reply (upstream
/// `eval/onepass_summary.py --prose-rd --rd-plan`, Prime6 = v6).
struct OnePassCard {
    /// The transcript slot of `prompt` (the Android card's).
    static let transcript = "{transcript}"
    /// The context a one-pass card opens when it names none (`context`): Prime6's 32k.
    static let defaultContext = 32768
    let prompt: String
    let maxTokens: Int, context: Int, headroom: Int, partTokens: Int
    let minChars: Int, minFraction: Double
    func minReplyChars(partChars: Int) -> Int { max(0, min(minChars, Int(minFraction * Double(partChars)))) }
    let lenBase: Int, lenPerHour: Int, lenCap: Int
    let liveAssumedS: Int
    let maxTopics: Int
    let minRounds: Int, banUntilMin: Set<Int>, banSectionAfterPlan: Set<Int>
    let plan: NSRegularExpression
    let metaGuard: NSRegularExpression?
    let mergeJoin: String, stripLists: Bool
    let pendingMaxTokens: Int
    /// Live prefill granularity (tokens): settled turns are appended in slices of at least this many (default 512).
    let feedSliceTokens: Int
    /// SWA ring snapshots kept for prefix forks (title after minutes), clamped 0..16.
    let swaSnapshots: Int
    /// Opt-in (`restart_guard` in the card): cut a part at the first restart once its plan's topics are all written. Off by default.
    let restartGuard: RestartGuard
    /// The parts' post-processing: the standard chain, or the Option C `v2nocap` (`PostProcV2`: merge6, single-part bypass, flatten_lists).
    var postProc: PostProc = .standard
    enum PostProc: Equatable { case standard, v2NoCap }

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

/// Deterministic repairs of decoding slips in Chinese generated text (item 243, seen on the x86_64 emulator's RC2 output:
/// `…流程優優與預算控制；場地佈置與抽奖系統優화…`, `## 網路與伺服器移 置安排`). Applied after the post-processing, so the RC2
/// Gate A replay (raw / plan / prose) is unaffected, and before the script conversion: a stray Hangul letter makes OpenCC skip
/// the whole text (its Japanese / Korean guard). Only text that is Chinese by a wide margin is touched (no more than one Hangul
/// / Kana letter per ten Han characters). Same algorithm as Android `core/text/ZhTidy.kt`, shared vectors in
/// `tests/golden/zh_tidy_vectors.json`. Kept in this file so the host tests and the Xcode project need no new source.
enum ZhTidy {
    /// Title: stray Hangul / Kana letters out, spaces between two Han characters out, and a Han character written twice in a
    /// row once (優優 → 優) when that pair is nowhere in `minutes`, the text the title was written from (董事會會議, 學生生活 stay
    /// when the minutes have them), nor in `redup` (常常, 謝謝, 漸漸…).
    static func title(_ t: String, minutes: String) -> String { isChinese(t) ? trimTail(collapseDoubles(joinHan(stripForeign(t)), minutes)) : t }
    /// Item 247: the title ends on a clean word (`…抽賞流程優` for 優化 / 優於): a trailing first-character-of-a-word, conjunction or
    /// particle and trailing clause marks are dropped; the pairs of `tailBlock` are whole words and stay. Never below two characters.
    static func trimTail(_ t: String) -> String {
        let c = Array(t.unicodeScalars.map { $0.value })
        var n = c.count
        while n > 2 {
            let x = c[n - 1]
            let pair = str([c[n - 2], x])
            let drop = tailMarks.contains(x) || (tailDangle.contains(x) && isHan(c[n - 2]) && !tailBlock.contains(pair)) || isGap(x)
            if drop { n -= 1 } else { break }
        }
        return n == c.count ? t : str(Array(c[0..<n]))
    }
    private static let tailMarks: Set<UInt32> = Set("，、；：,;:".unicodeScalars.map { $0.value })
    private static let tailDangle: Set<UInt32> = Set("優針按依透與及並暨的之".unicodeScalars.map { $0.value })
    private static let tailBlock: Set<String> = ["最優", "擇優", "卓優", "指針", "方針", "秒針", "時針", "分針", "打針", "磁針", "參與", "給與", "涉及", "普及",
        "提及", "顧及", "波及", "目的", "標的", "有的", "別的", "總之", "反之", "之之", "的的"]
    /// Minutes: stray Hangul / Kana letters out, spaces between two Han characters out (no de-duplication). Line breaks kept.
    static func prose(_ t: String) -> String { isChinese(t) ? joinHan(stripForeign(t)) : t }

    static func isHan(_ c: UInt32) -> Bool { (0x3400...0x9FFF).contains(c) || (0xF900...0xFAFF).contains(c) || (0x20000...0x2FFFF).contains(c) }
    private static func isForeign(_ c: UInt32) -> Bool {
        (0xAC00...0xD7A3).contains(c) || (0x1100...0x11FF).contains(c) || (0x3130...0x318F).contains(c) ||
            (0x3041...0x3096).contains(c) || (0x30A1...0x30FA).contains(c)
    }
    private static func isGap(_ c: UInt32) -> Bool { c == 0x20 || c == 0x3000 }
    private static func str(_ v: [UInt32]) -> String {
        var u = String.UnicodeScalarView(); for x in v { if let s = Unicode.Scalar(x) { u.append(s) } }; return String(u)
    }

    static func isChinese(_ t: String) -> Bool {
        var han = 0, foreign = 0
        for s in t.unicodeScalars { if isHan(s.value) { han += 1 } else if isForeign(s.value) { foreign += 1 } }
        return han > 0 && foreign * 10 <= han
    }
    private static func stripForeign(_ t: String) -> String {
        let c = t.unicodeScalars.map(\.value)
        return c.contains(where: isForeign) ? str(c.filter { !isForeign($0) }) : t
    }
    /// Runs of spaces (U+0020 / U+3000) with a Han character on both sides removed.
    private static func joinHan(_ t: String) -> String {
        let c = t.unicodeScalars.map(\.value)
        var out: [UInt32] = []; out.reserveCapacity(c.count)
        var i = 0
        while i < c.count {
            if isGap(c[i]) {
                var j = i
                while j < c.count && isGap(c[j]) { j += 1 }
                if !(!out.isEmpty && isHan(out[out.count - 1]) && j < c.count && isHan(c[j])) { out.append(contentsOf: c[i..<j]) }
                i = j
            } else { out.append(c[i]); i += 1 }
        }
        return out.count == c.count ? t : str(out)
    }
    private static func collapseDoubles(_ t: String, _ minutes: String) -> String {
        let c = t.unicodeScalars.map(\.value)
        var out: [UInt32] = []; out.reserveCapacity(c.count)
        for x in c {
            if let l = out.last, l == x, isHan(x) {
                let pair = str([x, x])
                if !redup.contains(pair) && !minutes.contains(pair) { continue }
            }
            out.append(x)
        }
        return out.count == c.count ? t : str(out)
    }
    /// Han characters a title may legitimately write twice in a row (繁體 and 简体 forms). Same list as Android.
    static let redup: Set<String> = Set((
        "常常 天天 人人 謝謝 谢谢 漸漸 渐渐 慢慢 看看 試試 试试 剛剛 刚刚 往往 紛紛 纷纷 偏偏 僅僅 仅仅 個個 个个 一一 處處 处处 " +
        "時時 时时 年年 月月 日日 家家 事事 步步 層層 层层 輕輕 轻轻 好好 多多 早早 稍稍 默默 明明 大大 小小 滿滿 满满 統統 统统 " +
        "恰恰 屢屢 屡屡 頻頻 频频 種種 种种 樣樣 样样 件件 條條 条条 項項 项项 次次 點點 点点 分分 秒秒 久久 遲遲 迟迟 代代 源源 " +
        "井井 津津 堂堂 彬彬 匆匆 爸爸 媽媽 妈妈 哥哥 姐姐 弟弟 妹妹 寶寶 宝宝 星星 哈哈 嘻嘻 平平 生生 世世 節節 节节 聲聲 声声 " +
        "高高 長長 长长 深深 遠遠 远远 緩緩 缓缓 悄悄 靜靜 静静 淡淡 足足 整整 白白 區區 区区 每每 頭頭 头头 面面 洋洋 熊熊 " +
        "亭亭 楚楚 落落 濟濟 济济 赫赫 鼎鼎 蒸蒸 欣欣 勃勃 綿綿 绵绵 隆隆 重重 層層 茫茫 冉冉 翩翩 姍姍 姗姗 喃喃 嘖嘖 啧啧"
    ).split(separator: " ").map(String.init))
}

/// Deterministic repairs of the one-pass minutes after post-processing (item 245, Prime Minutes 0.59.2), twin of Android
/// `core/text/MinutesTidy.kt`. Integer-only scalar scans (no regex, no float, no locale), so Android and iOS give the same bytes;
/// shared vectors in `tests/golden/minutes_tidy_vectors.json`.
enum MinutesTidy {
    private static let jSameTs = 28
    private static let jNearTs = 40
    private static let jAny = 60
    private static let nearS = 12
    private static let minBigrams = 4

    static func isHan(_ c: UInt32) -> Bool { ZhTidy.isHan(c) }
    private static func isEnd(_ c: UInt32) -> Bool { c == 0x3002 || c == 0xFF01 || c == 0xFF1F }   // 。！？
    private static func str(_ v: ArraySlice<UInt32>) -> String {
        var u = String.UnicodeScalarView(); for x in v { if let s = Unicode.Scalar(x) { u.append(s) } }; return String(u)
    }

    /// Anchors `[d:dd]` / `[d:dd:dd]` (1-3 leading digits) as seconds, in order.
    static func anchors(_ s: String) -> [Int] {
        let c = s.unicodeScalars.map(\.value)
        var out: [Int] = []
        var i = 0
        while i < c.count {
            if c[i] == 0x5B {   // '['
                var j = i + 1, groups = 0, digits = 0, ok = true
                while j < c.count && c[j] != 0x5D {   // ']'
                    let x = c[j]
                    if x >= 0x30 && x <= 0x39 { digits += 1 }
                    else if x == 0x3A {
                        if digits == 0 || (groups == 0 && digits > 3) || (groups > 0 && digits != 2) { ok = false; break }
                        groups += 1; digits = 0
                    } else { ok = false; break }
                    j += 1
                }
                if ok && j < c.count && (groups == 1 || groups == 2) && digits == 2 {
                    var t = 0
                    for p in str(c[(i + 1)..<j]).split(separator: ":") { t = t * 60 + (Int(p) ?? 0) }
                    out.append(t); i = j + 1; continue
                }
            }
            i += 1
        }
        return out
    }

    private struct Sent { let bigrams: [UInt64]; let ts: [Int] }

    private static func bigrams(_ s: String) -> [UInt64] {
        let c = s.unicodeScalars.map(\.value)
        var set = Set<UInt64>()
        if c.count >= 2 {
            for k in 0..<(c.count - 1) where isHan(c[k]) && isHan(c[k + 1]) {
                set.insert((UInt64(c[k]) << 32) | UInt64(c[k + 1]))
            }
        }
        return set.sorted()
    }

    private static func inter(_ a: [UInt64], _ b: [UInt64]) -> Int {
        var i = 0, j = 0, n = 0
        while i < a.count && j < b.count {
            if a[i] == b[j] { n += 1; i += 1; j += 1 }
            else if a[i] < b[j] { i += 1 }
            else { j += 1 }
        }
        return n
    }

    private static func minGap(_ a: [Int], _ b: [Int]) -> Int {
        var g = Int.max
        for x in a { for y in b { let d = x > y ? x - y : y - x; if d < g { g = d } } }
        return g
    }

    private static func isDup(_ prev: Sent, _ cur: Sent, sameSection: Bool) -> Bool {
        if prev.bigrams.count < minBigrams || cur.bigrams.count < minBigrams { return false }
        let i = Int64(inter(prev.bigrams, cur.bigrams))
        let u = Int64(prev.bigrams.count + cur.bigrams.count) - i
        if u <= 0 { return false }
        if i * 100 >= Int64(jAny) * u { return true }
        if sameSection { return false }
        let gap = minGap(prev.ts, cur.ts)
        if gap == 0 && i * 100 >= Int64(jSameTs) * u { return true }
        return gap <= nearS && i * 100 >= Int64(jNearTs) * u
    }

    private static func splitSents(_ line: String) -> [String] {
        let c = line.unicodeScalars.map(\.value)
        var out: [String] = []
        var start = 0
        for k in 0..<c.count where isEnd(c[k]) { out.append(str(c[start...k])); start = k + 1 }
        if start < c.count { out.append(str(c[start..<c.count])) }
        return out
    }

    private static func blank(_ s: String) -> Bool { s.unicodeScalars.allSatisfy { $0.value == 0x20 || $0.value == 0x09 || $0.value == 0x3000 } }
    private static func isList(_ heading: String) -> Bool {
        heading.hasPrefix("決定") || heading.hasPrefix("待辦") || heading.hasPrefix("决定") || heading.hasPrefix("待办")
    }

    private final class Section {
        let heading: String?; var lines: [String]
        init(_ heading: String?, _ lines: [String]) { self.heading = heading; self.lines = lines }
    }

    private static func sections(_ text: String) -> [Section] {
        var out: [Section] = []
        var cur = Section(nil, [])
        for l in text.split(separator: "\n", omittingEmptySubsequences: false).map(String.init) {
            if l.hasPrefix("## ") { out.append(cur); cur = Section(l, []) } else { cur.lines.append(l) }
        }
        out.append(cur)
        return out
    }

    private static func sentenceCount(_ s: Section) -> Int {
        s.lines.reduce(0) { acc, l in acc + splitSents(l).filter { !blank($0) }.count }
    }

    /// Cross-section sentence dedup (integer Jaccard on Han bigrams + timestamp proximity), dropping empty headings
    /// and folding a shrunk 1-sentence section into the previous section.
    static func dedup(_ text: String) -> String {
        let secs = sections(text)
        var seen: [(Int, Sent)] = []
        var changed = false
        var shrunk = Set<Int>()
        for (si, s) in secs.enumerated() {
            if let h = s.heading, isList(String(h.dropFirst(3)).trimmingCharacters(in: .whitespaces)) { continue }
            for li in 0..<s.lines.count {
                let parts = splitSents(s.lines[li])
                var kept = ""
                var drop = false
                for p in parts {
                    if blank(p) { kept += p; continue }
                    let sent = Sent(bigrams: bigrams(p), ts: anchors(p))
                    if seen.contains(where: { isDup($0.1, sent, sameSection: $0.0 == si) }) { drop = true; continue }
                    seen.append((si, sent))
                    kept += p
                }
                if drop {
                    changed = true; shrunk.insert(si)
                    var k = kept
                    while k.hasPrefix(" ") || k.hasPrefix("\u{3000}") { k.removeFirst() }
                    s.lines[li] = k
                }
            }
        }
        if !changed { return text }
        var out: [Section] = []
        for (si, s) in secs.enumerated() {
            let n = sentenceCount(s)
            if s.heading != nil && shrunk.contains(si) && n == 0 { continue }
            if s.heading != nil && shrunk.contains(si) && n == 1,
               let prev = out.last, let ph = prev.heading,
               !isList(String(ph.dropFirst(3)).trimmingCharacters(in: .whitespaces)) {
                let body = s.lines.filter { !blank($0) }.joined()
                if let last = prev.lines.lastIndex(where: { !blank($0) }) { prev.lines[last] += body } else { prev.lines.append(body) }
                continue
            }
            out.append(s)
        }
        var joined = ""
        var first = true
        for s in out {
            if let h = s.heading { if !first { joined += "\n" }; joined += h; first = false }
            for l in s.lines { if !first { joined += "\n" }; joined += l; first = false }
        }
        var res: [String] = []
        for l in joined.split(separator: "\n", omittingEmptySubsequences: false).map(String.init) {
            if !(blank(l) && !(res.last.map { !blank($0) } ?? true)) { res.append(l) }
        }
        var r = res.joined(separator: "\n")
        while r.hasSuffix("\n") || r.hasSuffix(" ") { r.removeLast() }
        return r
    }

    /// “…” holding at least one Han character becomes 「…」 (pairs scanned left to right; an unpaired “ is left).
    static func quotes(_ text: String) -> String {
        guard text.contains("\u{201C}") else { return text }
        var c = text.unicodeScalars.map(\.value)
        var k = 0, changed = false
        while k < c.count {
            if c[k] == 0x201C {
                var e = k + 1
                while e < c.count && c[e] != 0x201D && c[e] != 0x201C && c[e] != 0x0A { e += 1 }
                if e < c.count && c[e] == 0x201D {
                    var han = false
                    for m in (k + 1)..<e where isHan(c[m]) { han = true; break }
                    if han { c[k] = 0x300C; c[e] = 0x300D; changed = true }
                    k = e + 1; continue
                }
            }
            k += 1
        }
        return changed ? str(c[...]) : text
    }

    /// High-precision Taiwan lexicon fixup run AFTER OpenCC `s2twp` on Traditional Chinese output (item 245, Carbon 3).
    /// Longest-match over `twLexiconMap` with identity guards. Twin of Android `MinutesTidy.twLexicon`.
    static func twLexicon(_ text: String) -> String {
        guard !text.isEmpty, ZhTidy.isChinese(text) else { return text }
        let c = Array(text)
        let n = c.count
        var out: String? = nil
        var i = 0
        while i < n {
            var matched = false
            let maxLen = min(twMaxKey, n - i)
            for len in stride(from: maxLen, through: 1, by: -1) {
                let key = String(c[i..<(i + len)])
                if let rep = twLexiconMap[key] {
                    if rep != key {
                        if out == nil { out = String(c[0..<i]) }
                        out! += rep
                    } else {
                        out? += key
                    }
                    i += len
                    matched = true
                    break
                }
            }
            if !matched {
                if out != nil { out!.append(c[i]) }
                i += 1
            }
        }
        return out ?? text
    }

    private static let twLexiconMap: [String: String] = [
        // Identity guards (longest-match wins)
        "集大成": "集大成",
        "積體電路": "積體電路",
        "好消息": "好消息",
        "壞消息": "壞消息",
        "最新消息": "最新消息",
        "消息人士": "消息人士",
        "質量守恆": "質量守恆",
        "優化": "優化",
        // High-precision TW conversions (observed on 0.59.1 + Carbon 3)
        "遠程程式設計": "遠端程式設計",
        "遠程控制": "遠端控制",
        "遠程辦公": "遠端辦公",
        "遠程連線": "遠端連線",
        "遠程": "遠端",
        "用戶友好": "使用者友善",
        "用戶體驗": "使用者體驗",
        "用戶介面": "使用者介面",
        "用戶界面": "使用者介面",
        "用戶": "使用者",
        "發送消息": "傳送訊息",
        "發送訊息": "傳送訊息",
        "傳遞消息": "傳遞訊息",
        "收到消息": "收到訊息",
        "即時消息": "即時訊息",
        "推播消息": "推播訊息",
        "語音消息": "語音訊息",
        "消息佇列": "訊息佇列",
        "語音識別": "語音辨識",
        "人臉識別": "人臉辨識",
        "圖像識別": "影像辨識",
        "響應速度": "回應速度",
        "響應時間": "回應時間",
        "響應": "回應",
        "集成": "整合",
        "示例": "範例",
        "圖像控制": "畫面控制",
        "丟失": "遺失",
        "默認": "預設",
        "交互": "互動",
        "反饋": "回饋",
        "質量": "品質",
    ]
    private static let twMaxKey: Int = twLexiconMap.keys.map(\.count).max() ?? 1
}
