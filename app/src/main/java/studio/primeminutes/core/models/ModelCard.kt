package studio.primeminutes.core.models

import org.json.JSONArray
import org.json.JSONObject

/**
 * Everything model-specific the app needs to drive a summarizer model, read from a versioned
 * `model_cards/<name>.json` (src/main/resources; the iOS app bundles the same file): chat template,
 * sampler, the one-pass protocol ([onePass]), the title call and Ask's prompts. New weights with
 * another template or protocol need a new card, not new code.
 *
 * [mode]: [Mode.ONE_PASS] (a v6 summarizer that writes the minutes of a whole part of the meeting
 * in one reply) or [Mode.BRIEF] (Prime8 SUMMARY_BRIEF_500: the whole transcript in, a short brief out, see
 * [BriefCard]). The v4 note-taking reader ("reader" cards) was removed.
 *
 * [systemHeader]: an optional text put before every task prompt the app builds from this card (brief, title,
 * Ask's system prompt) — Prime8's non-conversational header. [enableThinking] is read and always forced false
 * (no thinking mode is supported).
 */
data class ModelCard(
    val name: String,
    val template: ChatTemplate,
    val sampler: SamplerProfile,
    val title: TitleCard,
    val ask: AskCard,
    val mode: Mode = Mode.ONE_PASS,
    /** The one-pass protocol. */
    val onePass: OnePassCard? = null,
    /** The brief protocol ([Mode.BRIEF]). */
    val brief: BriefCard? = null,
    val systemHeader: String? = null,
) {
    /** [Mode.READER]: a v4 Gemma meeting-agent card (no `mode` key), read for its template, sampler and Ask
     *  prompts only — such a model runs Ask, never a summary (its reader sections are ignored). */
    enum class Mode { ONE_PASS, BRIEF, READER }

    /** Always false: a card asking for thinking is read without it (Prime8 locks enable_thinking=false). */
    val enableThinking: Boolean get() = false

    /** [prompt] with the card's [systemHeader] first (unchanged without one). */
    fun withHeader(prompt: String): String = systemHeader?.let { it + prompt } ?: prompt

    /**
     * The brief protocol (Prime8 SUMMARY_BRIEF_500): [prompt] holds the whole transcript (`{transcript}`, rendered
     * lines `[m:ss] S1: text`) in one user turn; the reply is a brief of at most [maxChars] characters with a few
     * `[mm:ss]` anchors, at most [maxTokens] tokens, drawn with [sampler] (null: the card's) and steered by
     * [guard] (null: no guard). Only this call uses the guard.
     */
    data class BriefCard(
        val prompt: String,
        val maxTokens: Int,
        val maxChars: Int = 500,
        val sampler: SamplerProfile? = null,
        val guard: BriefGuardCard? = null,
        val swaSnapshots: Int = 0,
    ) {
        init { require(prompt.contains(OnePassCard.TRANSCRIPT)) { "brief prompt has no ${OnePassCard.TRANSCRIPT} slot" } }
    }

    /** The brief guard's settings (maintainer BriefGuardConfig; see [studio.primeminutes.core.reader.BriefGuard]). */
    data class BriefGuardCard(
        val rampStart: Int = 446, val rampEnd: Int = 488,
        val eosBoostStart: Float = 1.5f, val eosBoostEnd: Float = 24f,
        val hardCapChars: Int = 500, val maxTimestamps: Int = 6,
        val sentenceEnds: String = "。！？!?",
    )

    enum class PostProc { DEFAULT, V2_NOCAP }

    /**
     * A one-pass summarizer's protocol (v6, integration note §12): the transcript of a part (rendered
     * lines `[m:ss] S1: text`) goes into [prompt]'s `{transcript}` slot, in one user turn; the reply is
     * the part's minutes (`##` topics, a `[m:ss]` per sentence).
     *
     * [partTokens]: transcript tokens per part (0: what the context leaves after the prompt, [maxTokens]
     * and [slackTokens]); a part is cut at the last speaker change that fits. [minChars] /
     * [minFraction]: the reply's end-of-turn ids are banned until it is min([minChars], [minFraction] x
     * the part's transcript characters) long. [metaCut]: a line matching it ends the reply (self-notes
     * the model writes once it may not stop). [maxTopics]: more `##` sections are merged, adjacent and
     * shortest first (merge6).
     */
    data class OnePassCard(
        val prompt: String,
        val maxTokens: Int,
        val partTokens: Int = 0,
        val slackTokens: Int = 64,
        val minChars: Int = 1500,
        val minFraction: Double = 0.07,
        val maxTopics: Int = 6,
        /** Upstream meta guard, on the text a min-length continuation appends (§12 Q8). */
        val metaCut: Regex? = null,
        val stripLists: Boolean = true,
        /** merge6's title join (§12 Q9: `A；B`). */
        val mergeJoin: String = "；",
        /** Min-length continuation rounds (§12 Q8, ML07G): ids banned while the reply is too short, ids banned
         *  once it has as many `##` sections as plan items (`##`, `▁##`). */
        val minRounds: Int = 3,
        val banUntilMin: Set<Int> = setOf(1, 106),
        val banSectionAfterPlan: Set<Int> = setOf(1408, 11722),
        /** The prompt's `{len}` (target length in characters, upstream rd_len): lenBase + lenPerHour per hour
         *  of the part's meeting time, rounded to 100, capped at lenCap, written "l-100 至 l+100". Live,
         *  the meeting's length is unknown: [liveAssumedS] stands in (iOS does the same). */
        val lenBase: Int = 800, val lenPerHour: Int = 500, val lenCap: Int = 2200, val liveAssumedS: Int = 3600,
        /** A speaker turn longer than this many tokens is prefilled line by line (a monologue would otherwise
         *  hold the prefill back until its speaker changes; iOS `pendingMaxTokens`). */
        val pendingMaxTokens: Int = 2048,
        /** Live prefill granularity (tokens): settled turns are appended in slices of at least this many (the
         *  graph's prefill chunk), never one short turn at a time; the rest goes in at the part's close. */
        val feedSliceTokens: Int = 512,
        /** SWA ring snapshots the engine keeps so the title call can fork from the minutes' cache instead of a
         *  full re-prefill (0..16; 0 = off, the engine's `MFA_SWA_SNAPS` env then decides). */
        val swaSnapshots: Int = 0,
        /** The restart guard ([studio.primeminutes.core.reader.RestartGuard], `restart_guard` in the card's `one_pass`
         *  or `sampler` section, top level or under `min_length`): a part's reply is cut at its first restart once the
         *  plan's topics are written, in the first reply and in each min-length round, and a cut ends the part.
         *  Off by default: a card without it runs exactly as before. */
        val restartGuard: studio.primeminutes.core.reader.RestartGuard.Mode = studio.primeminutes.core.reader.RestartGuard.Mode.NONE,
        /** The parts' post-processing: [PostProc.DEFAULT] (cleanPart + merge) or the Option C chain `v2nocap`
         *  ([studio.primeminutes.core.reader.PostProcV2]: merge6, single-part bypass, flatten_lists), `postproc` in the card's
         *  `one_pass` or `sampler` section. */
        val postProc: PostProc = PostProc.DEFAULT,
    ) {
        init { require(prompt.contains(TRANSCRIPT)) { "one-pass prompt has no $TRANSCRIPT slot" } }
        /** The prompt before / after the transcript: the head is prefilled first, the tail at the end. */
        val head: String get() = prompt.substringBefore(TRANSCRIPT)
        val tail: String get() = prompt.substringAfter(TRANSCRIPT)
        /** The reply's minimum length (characters) for a part of [partChars] transcript characters. */
        fun lengthRange(seconds: Int): String {
            val raw = lenBase + lenPerHour * maxOf(0, seconds) / 3600.0
            val l = minOf(lenCap, Math.rint(raw / 100).toInt() * 100)
            return "${l - 100} 至 ${l + 100}"
        }
        fun minReplyChars(partChars: Int): Int = minOf(minChars, (minFraction * partChars).toInt()).coerceAtLeast(0)
        companion object { const val TRANSCRIPT = "{transcript}" }
    }

    /**
     * The title call: [prompt] (`{outline}` slot) at temperature 0, at most [maxTokens]. The title grammar
     * (upstream `root ::= [^\n#\[\]「」"]{minChars,maxChars}`) is applied by the app: tokens holding one of
     * [excludeChars] are banned while sampling and the reply is cut to [maxChars] ([clean]). [label] strips a
     * label the model puts first ("標題：…").
     */
    data class TitleCard(
        val prompt: String, val maxTokens: Int, val label: Regex? = null,
        val maxChars: Int = 36, val minChars: Int = 4, val excludeChars: String = "\n#[]「」\"",
        /** What fills the prompt: [Source.OUTLINE] (`{outline}`, the minutes' `- 標題：首句` lines, Prime6) or
         *  [Source.TRANSCRIPT] (`{transcript}`, the whole rendered transcript, Prime8). */
        val source: Source = Source.OUTLINE,
        /** A string that ends the title reply besides the template's end (Prime8: `\n`); null: none. */
        val stop: String? = null,
        /** Fallback prompt when `source == TRANSCRIPT` and the transcript exceeds `ctx` (Prime8 `> 32k`). */
        val longPrompt: String? = null,
        /** Optional word cap (e.g. EN `<= 10` words) applied alongside [maxChars]. */
        val maxWords: Int? = null,
        /** Ban the tokens holding a letter of a foreign script (Hangul, Kana except ・, Cyrillic, Arabic, Thai, Devanagari)
         *  while the title is written (card `script_ban`, item 245: 優화). */
        val scriptBan: Boolean = false,
        /** The title's length controller (card `length_ctl`), null: off. */
        val lengthCtl: LengthCtl? = null,
    ) {
        enum class Source { OUTLINE, TRANSCRIPT }

        /**
         * Item 245 (titles of 33-37 characters): lengths in display units, a Han / fullwidth character 2, any other 1 (so
         * [eosFrom] 18 = 18 Han characters). From [eosFrom] the stop ids get [boost] (indexed by the half-characters past
         * [eosFrom] / 2, clamped to its last entry) and the tokens starting with one of [connectors] get -[connectorPenalty]
         * (no second clause); the title ends at [hardStop].
         */
        data class LengthCtl(val eosFrom: Int, val hardStop: Int, val boost: List<Float>, val connectors: List<String>, val connectorPenalty: Float)
        /** The reply as a title: headings/timestamps/label/wrapping quotes off, excluded characters removed, first line, at most [maxWords] / [maxChars]; null under [minChars]. */
        fun clean(reply: String): String? {
            var t = reply.substringBefore("<turn|>").let { s ->
                stop?.let { st -> s.trimStart().let { tr -> if (tr.contains(st)) tr.substringBefore(st) else tr } } ?: s
            }
            t = t.trim().lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
            do {
                val prev = t
                t = HEADING_PREFIX.replace(t, "").trim()
                t = TS_REGEX.replace(t, "").trim()
                label?.let { t = it.replaceFirst(t, "").trim() }
                for ((open, close) in QUOTE_PAIRS) {
                    if (hasWrappingQuotes(t, open, close)) {
                        t = t.substring(1, t.length - 1).trim()
                        break
                    }
                }
            } while (t != prev)
            t = t.filter { it !in excludeChars }.trim()
            if (maxWords != null && maxWords > 0) {
                val cjk = t.count { it in '\u4e00'..'\u9fff' }
                val latin = t.count { it in 'A'..'Z' || it in 'a'..'z' }
                if (cjk == 0 || latin > cjk * 3) {
                    val words = t.split(WHITESPACE).filter { it.isNotEmpty() }
                    if (words.size > maxWords) t = words.take(maxWords).joinToString(" ")
                } else {
                    t = fit(t, maxChars, minChars)
                }
            } else {
                t = fit(t, maxChars, minChars)
            }
            return t.takeIf { it.length >= minChars }
        }

        companion object {
            private val HEADING_PREFIX = Regex("""^#+\s*""")
            private val TS_REGEX = Regex("""[\[［]\s*\d{1,2}:\d{2}(?::\d{2})?\s*[\]］]""")
            private val WHITESPACE = Regex("""\s+""")
            private val QUOTE_PAIRS = setOf(
                '"' to '"', '\'' to '\'', '「' to '」', '『' to '』',
                '《' to '》', '“' to '”', '‘' to '’',
            )

            private fun hasWrappingQuotes(t: String, open: Char, close: Char): Boolean {
                if (t.length < 2 || t.first() != open || t.last() != close) return false
                if (open == close) return !t.substring(1, t.length - 1).contains(open)
                var depth = 0
                for (i in 0 until t.length) {
                    when (t[i]) {
                        open -> depth++
                        close -> depth--
                    }
                    if (i < t.lastIndex && depth <= 0) return false
                }
                return depth == 0
            }

            /** Clause separators: a title is cut just before one (and never ends on one after a cut). */
            private const val SEP = "，。！？、；：,.!?;:…—–|｜/／·"
            private const val OPEN = "（(《〈【「『［[“‘"
            private const val CLOSE = "）)》〉】」』］]”’"
            /** CJK conjunctions a title may be cut before (以及 = before 以). */
            private const val CONN = "與及並和暨或"
            private val STOP = setOf("and", "or", "of", "the", "for", "with", "to", "a", "an", "in", "on", "at", "by", "from", "vs")
            /** Words ending in a [CONN] character: no cut inside them. */
            private val CONN_BLOCK = setOf(
                "參與", "給與", "贈與", "授與", "賦與", "参与", "给与", "赠与", "授与", "赋与",
                "涉及", "普及", "波及", "危及", "顧及", "顾及", "提及", "觸及", "触及", "論及", "论及", "遍及", "溯及", "不及", "以及",
                "溫和", "温和", "緩和", "缓和", "調和", "调和", "平和", "總和", "总和", "柔和", "謙和", "谦和", "祥和", "附和",
                "隨和", "随和", "講和", "讲和", "求和", "議和", "议和", "共和", "中和", "飽和", "饱和", "違和", "违和",
                "合並", "吞並", "兼並", "歸並", "一並", "抑或",
            )

            /** Item 245: function words a cut title may not end on (dropped after a cut), and the words ending in one that stay. */
            private const val PART = "的之是對於对于"
            private val PART2 = setOf("關於", "對於", "由於", "至於", "基於", "針對", "有關", "及其", "关于", "对于", "由于", "至于", "基于", "针对", "有关")
            private val PART_BLOCK = setOf(
                "目的", "標的", "标的", "有的", "別的", "别的", "總之", "总之", "反之", "但是", "就是", "還是", "还是", "可是", "或是", "總是", "总是",
                "凡是", "於是", "于是", "正是", "真是", "也是", "都是", "只是", "不是", "面對", "面对", "絕對", "绝对", "相對", "相对", "應對", "应对",
                "核對", "核对", "比對", "比对", "配對", "配对", "反對", "反对", "等於", "等于", "終於", "终于", "屬於", "属于", "在於", "在于",
                "位於", "位于", "處於", "处于", "善於", "善于", "易於", "易于", "過於", "过于", "便於", "便于", "樂於", "乐于", "勇於", "勇于",
            )

            /** Spaces for the cut, the same set on iOS (Java's and Swift's whitespace tables differ). */
            private fun isWs(c: Int) = c == 0x20 || c in 0x09..0x0D || c == 0xA0 || c == 0x3000
            private fun isLatin(c: Int) = c in 'A'.code..'Z'.code || c in 'a'.code..'z'.code
            private fun isHan(c: Int) = c in 0x3400..0x9FFF || c in 0xF900..0xFAFF || c in 0x20000..0x2FFFF
            private fun inSet(set: String, c: Int) = set.indexOf(c.toChar()) >= 0 && c < 0x10000

            /**
             * The title at most [max] code points, cut at a clean place (item 243: `…並規劃搬`). Unchanged when it fits.
             * Otherwise the longest prefix of at least `max(min, max / 3)` code points that ends at a clause separator, a
             * bracket, a space or a CJK/Latin letter boundary; failing that, before a CJK conjunction (與及並和暨或, not inside
             * 參與 / 涉及 / 緩和…; 以及 before 以); failing that, the hard cut. Trailing separators, spaces, opening brackets,
             * conjunctions and English function words (and, of, the…) are then dropped, and an unclosed bracket is cut off. Same algorithm on iOS (`ModelCard.swift`),
             * shared vectors in `title_fit_vectors.json`.
             */
            fun fit(t: String, max: Int, min: Int): String {
                val c = t.codePoints().toArray()
                if (c.size <= max || max <= 0) return t
                val keep = maxOf(min, max / 3)
                fun strong(i: Int): Boolean {   // a cut before c[i] (prefix length i)
                    val a = c[i - 1]; val b = c[i]
                    return inSet(SEP, b) || inSet(OPEN, b) || inSet(CLOSE, a) || isWs(b) ||
                        (isLatin(a) && isHan(b)) || (isHan(a) && isLatin(b))
                }
                fun weak(i: Int): Boolean {
                    val b = c[i]
                    if (b == '以'.code && i + 1 < c.size && c[i + 1] == '及'.code) return true
                    if (!inSet(CONN, b)) return false
                    return String(intArrayOf(c[i - 1], b), 0, 2) !in CONN_BLOCK
                }
                val cut = (max downTo keep).firstOrNull { strong(it) } ?: (max downTo keep).firstOrNull { weak(it) }
                var out = c.copyOf(cut ?: max)
                if (cut != null) {
                    var n = out.size
                    while (n > 0) {
                        val x = out[n - 1]
                        val pair = if (n >= 2) String(intArrayOf(out[n - 2], x), 0, 2) else ""
                        val dropConn = inSet(CONN, x) && (n < 2 || pair !in CONN_BLOCK)
                        if (n >= 2 && pair in PART2) { n -= 2; continue }
                        val dropPart = inSet(PART, x) && (n < 2 || pair !in PART_BLOCK)
                        if (inSet(SEP, x) || inSet(OPEN, x) || isWs(x) || dropConn || dropPart) n-- else break
                    }
                    // An opening bracket left without its close: cut before it.
                    var open = -1; var depth = 0
                    for (i in n - 1 downTo 0) {
                        if (inSet(CLOSE, out[i])) depth++ else if (inSet(OPEN, out[i])) { if (depth == 0) { open = i; break } else depth-- }
                    }
                    if (open >= 0) { n = open; while (n > 0 && (inSet(SEP, out[n - 1]) || isWs(out[n - 1]))) n-- }
                    out = out.copyOf(n)
                    while (true) {   // a trailing English function word ("budget and")
                        var e = out.size
                        while (e > 0 && isWs(out[e - 1])) e--
                        var k = e
                        while (k > 0 && isLatin(out[k - 1])) k--
                        if (k > 0 && k < e && isWs(out[k - 1]) &&
                            String(out, k, e - k).lowercase() in STOP) {
                            var m = k
                            while (m > 0 && isWs(out[m - 1])) m--
                            out = out.copyOf(m)
                        } else break
                    }
                    if (out.size < min) out = c.copyOf(max)
                }
                var a = 0; var e = out.size
                while (a < e && isWs(out[a])) a++
                while (e > a && isWs(out[e - 1])) e--
                return String(out, a, e - a)
            }
        }
    }

    /** Ask's answer budget and its system prompt per answer language (`zh-Hans`, `zh-Hant`, `en`).
     *  [answerIn]: per answer language, read after a question asked in another language than the system
     *  prompt's (the system prompt stays the interface language's: the conversation's cached prefix). */
    /** [speakerLine]: how a transcript excerpt's utterance reads with its speaker (`{speaker}` the name the meeting
     *  shows — the user's name, else the interface's "Speaker N" —, `{text}` the words); null: excerpts as indexed. */
    /** Optional fields (absent: today's Ask, unchanged): [maxExcerpts] / [excerptTokens] (K and the excerpt
     *  budget; null: the app's), [questionBefore] (a template with `{question}` put before the excerpts, Prime8's
     *  query sandwich), [questionAfter] (the question's template after them, default `{question}`), [order]
     *  (`rank`, or `inverted_u`: R1 first, R2 last, ...), [citation] (the tag an excerpt carries, `{k}` its number;
     *  default `[[{k}]]`) and [citationPattern] (the regex finding the model's tags, group 1 = k), [abstentions]
     *  (phrases an answer uses to say the excerpts do not answer), [sampler] (null: the card's). */
    data class AskCard(val answerTokens: Int, val noExcerpts: String, val system: Map<String, String>, val answerIn: Map<String, String> = emptyMap(),
                       val speakerLine: String? = null,
                       val maxExcerpts: Int? = null, val excerptTokens: Int? = null,
                       val questionBefore: String? = null, val questionAfter: String = "{question}",
                       val order: Order = Order.RANK,
                       val citation: String = DEFAULT_CITATION, val citationPattern: Regex = DEFAULT_CITATION_PATTERN,
                       val abstentions: List<String> = emptyList(),
                       val sampler: SamplerProfile? = null) {
        enum class Order { RANK, INVERTED_U }
        fun system(lang: String): String = system.getValue(lang)
        /** An excerpt's tag. */
        fun tag(k: Int): String = citation.replace("{k}", k.toString())
        fun before(question: String): String? = questionBefore?.replace("{question}", question)
        fun after(question: String): String = questionAfter.replace("{question}", question)
        /** [xs] (in rank order) in the order the prompt lists them. */
        fun <T> ordered(xs: List<T>): List<T> = when (order) {
            Order.RANK -> xs
            // [R1, R2, R3, R4, R5, R6] -> [R1, R3, R5, R6, R4, R2]
            Order.INVERTED_U -> xs.filterIndexed { i, _ -> i % 2 == 0 } + xs.filterIndexed { i, _ -> i % 2 == 1 }.reversed()
        }
        fun abstains(answer: String): Boolean = abstentions.any { answer.contains(it) }
        companion object {
            const val DEFAULT_CITATION = "[[{k}]]"
            val DEFAULT_CITATION_PATTERN = Regex("""\[{1,2}(\d{1,3})]{1,2}""")
        }
        /** One utterance of an excerpt as the model reads it ([speakerLine]); a line with no speaker stays bare. */
        fun line(speaker: String?, text: String): String =
            if (speakerLine == null || speaker.isNullOrBlank()) text else speakerLine.replace("{speaker}", speaker).replace("{text}", text)
    }

    companion object {
        const val SCHEMA = 1

        fun load(name: String): ModelCard = parse(resource(name))

        fun parse(text: String): ModelCard {
            val j = JSONObject(text)
            check(j.getInt("schema") == SCHEMA) { "model card schema ${j.getInt("schema")}, expected $SCHEMA" }
            val mode = when (val m = j.optString("mode", "")) {
                "one_pass" -> Mode.ONE_PASS
                "brief" -> Mode.BRIEF
                "", "reader" -> Mode.READER
                else -> error("model card mode '$m' (one_pass or brief)")
            }
            val t = j.getJSONObject("template")
            val s = j.getJSONObject("sampler")
            val a = j.getJSONObject("ask")
            val ti = j.getJSONObject("title")
            val sys = a.getJSONObject("system")
            return ModelCard(
                name = j.getString("name"),
                template = ChatTemplate(
                    bos = t.getString("bos"), bosId = t.getInt("bos_id"), system = t.getString("system"), user = t.getString("user"),
                    model = t.getString("model"), end = t.getString("end"), sep = t.getString("sep"),
                    stopIds = t.getJSONArray("stop_ids").let { ids -> (0 until ids.length()).map { ids.getInt(it) }.toSet() },
                ),
                sampler = SamplerProfile.parse(s),
                title = TitleCard(
                    ti.getString("prompt"), ti.getInt("max_tokens"), ti.optString("label").ifEmpty { null }?.let(::Regex),
                    maxChars = ti.optInt("max_chars", 36), minChars = ti.optInt("min_chars", 4),
                    excludeChars = if (ti.has("exclude_chars")) ti.getString("exclude_chars") else "\n#[]「」\"",
                    source = when (val src = ti.optString("source", "outline")) {
                        "outline" -> TitleCard.Source.OUTLINE
                        "transcript" -> TitleCard.Source.TRANSCRIPT
                        else -> error("title source '$src'")
                    },
                    stop = ti.optString("stop").ifEmpty { null },
                    longPrompt = if (!ti.isNull("long_prompt")) ti.optString("long_prompt").ifEmpty { null } else null,
                    maxWords = if (!ti.isNull("max_words")) ti.getInt("max_words") else null,
                    scriptBan = ti.optBoolean("script_ban", false),
                    lengthCtl = ti.optJSONObject("length_ctl")?.let { l ->
                        TitleCard.LengthCtl(
                            eosFrom = l.getInt("eos_from"), hardStop = l.getInt("hard_stop"),
                            boost = l.getJSONArray("boost").let { b -> (0 until b.length()).map { b.getDouble(it).toFloat() } },
                            connectors = l.getJSONArray("connectors").let { b -> (0 until b.length()).map { b.getString(it) } },
                            connectorPenalty = l.getDouble("connector_penalty").toFloat(),
                        )
                    },
                ),
                ask = AskCard(a.getInt("answer_tokens"), a.getString("no_excerpts"), sys.keys().asSequence().associateWith { sys.getString(it) },
                    a.optJSONObject("answer_in")?.let { ai -> ai.keys().asSequence().associateWith { ai.getString(it) } } ?: emptyMap(),
                    speakerLine = a.optString("speaker_line").ifEmpty { null },
                    maxExcerpts = if (a.has("max_excerpts")) a.getInt("max_excerpts") else null,
                    excerptTokens = if (a.has("excerpt_tokens")) a.getInt("excerpt_tokens") else null,
                    questionBefore = a.optString("question_before").ifEmpty { null },
                    questionAfter = a.optString("question_after").ifEmpty { "{question}" },
                    order = when (val o = a.optString("order", "rank")) {
                        "rank" -> AskCard.Order.RANK
                        "inverted_u" -> AskCard.Order.INVERTED_U
                        else -> error("ask order '$o'")
                    },
                    citation = a.optString("citation").ifEmpty { AskCard.DEFAULT_CITATION },
                    citationPattern = a.optString("citation_pattern").ifEmpty { null }?.let(::Regex) ?: AskCard.DEFAULT_CITATION_PATTERN,
                    abstentions = a.optJSONArray("abstentions")?.let { x -> (0 until x.length()).map { x.getString(it) } } ?: emptyList(),
                    sampler = a.optJSONObject("sampler")?.let(SamplerProfile::parse)),
                mode = mode,
                systemHeader = j.optString("system_header").ifEmpty { null },
                brief = j.optJSONObject("brief")?.let { b ->
                    BriefCard(
                        prompt = b.getString("prompt"), maxTokens = b.getInt("max_tokens"), maxChars = b.optInt("max_chars", 500),
                        sampler = b.optJSONObject("sampler")?.let(SamplerProfile::parse),
                        guard = b.optJSONObject("guard")?.let { g ->
                            BriefGuardCard(
                                rampStart = g.optInt("ramp_start", 446), rampEnd = g.optInt("ramp_end", 488),
                                eosBoostStart = g.optDouble("eos_boost_start", 1.5).toFloat(), eosBoostEnd = g.optDouble("eos_boost_end", 24.0).toFloat(),
                                hardCapChars = g.optInt("hard_cap_chars", 500), maxTimestamps = g.optInt("max_timestamps", 6),
                                sentenceEnds = g.optString("sentence_ends").ifEmpty { "。！？!?" },
                            )
                        },
                        swaSnapshots = b.optInt("swa_snapshots", 0).coerceIn(0, 16),
                    )
                },
                onePass = j.optJSONObject("one_pass")?.let { o ->
                    OnePassCard(
                        prompt = o.getString("prompt"), maxTokens = o.getInt("max_tokens"),
                        partTokens = o.optInt("part_tokens", 0), slackTokens = o.optInt("slack_tokens", 64),
                        minChars = o.optInt("min_chars", 1500), minFraction = o.optDouble("min_fraction", 0.07),
                        maxTopics = o.optInt("max_topics", 6),
                        metaCut = o.optString("meta_cut").ifEmpty { null }?.let { Regex(it) },
                        stripLists = o.optBoolean("strip_lists", true),
                        mergeJoin = o.optString("merge_join", "；"), minRounds = o.optInt("min_rounds", 3),
                        banUntilMin = o.optJSONArray("ban_ids_until_min")?.let { a -> (0 until a.length()).map { a.getInt(it) }.toSet() } ?: setOf(1, 106),
                        banSectionAfterPlan = o.optJSONArray("ban_section_ids_after_plan")?.let { a -> (0 until a.length()).map { a.getInt(it) }.toSet() } ?: setOf(1408, 11722),
                        lenBase = o.optInt("len_base", 800), lenPerHour = o.optInt("len_per_hour", 500),
                        lenCap = o.optInt("len_cap", 2200), liveAssumedS = o.optInt("live_assumed_s", 3600),
                        pendingMaxTokens = o.optInt("pending_max_tokens", 2048),
                        feedSliceTokens = o.optInt("feed_slice_tokens", 512),
                        swaSnapshots = o.optInt("swa_snapshots", 0).coerceIn(0, 16),
                        restartGuard = studio.primeminutes.core.reader.RestartGuard.modeOf(o)
                            ?: studio.primeminutes.core.reader.RestartGuard.modeOf(s)
                            ?: studio.primeminutes.core.reader.RestartGuard.Mode.NONE,
                        postProc = when (val v = o.optString("postproc").ifEmpty { s.optString("postproc") }) {
                            "" -> PostProc.DEFAULT
                            else -> if (v.startsWith("v2nocap")) PostProc.V2_NOCAP else error("postproc '$v' (supported: v2nocap)")
                        },
                    )
                },
            ).also { c ->
                check(c.mode != Mode.ONE_PASS || c.onePass != null) { "one_pass card without a one_pass section" }
                check(c.onePass?.restartGuard != studio.primeminutes.core.reader.RestartGuard.Mode.V2_1 || c.sampler.v21 != null) {
                    "restart_guard v2.1 needs the sampler_profile_version v2.1 sampler profile"
                }
                check(c.mode != Mode.BRIEF || c.brief != null) { "brief card without a brief section" }
            }
        }

        private fun resource(name: String): String =
            checkNotNull(ModelCard::class.java.getResourceAsStream("/model_cards/$name.json")) { "no model card $name" }
                .use { it.readBytes().toString(Charsets.UTF_8) }
    }
}
