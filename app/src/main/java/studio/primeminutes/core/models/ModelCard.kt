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
    ) {
        enum class Source { OUTLINE, TRANSCRIPT }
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
                    t = takeCodePoints(t, maxChars).trim()
                }
            } else {
                t = takeCodePoints(t, maxChars).trim()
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

            private fun takeCodePoints(s: String, maxCodePoints: Int): String {
                if (maxCodePoints <= 0) return ""
                if (s.codePointCount(0, s.length) <= maxCodePoints) return s
                return s.substring(0, s.offsetByCodePoints(0, maxCodePoints))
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
