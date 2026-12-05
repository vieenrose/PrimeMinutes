package studio.primeminutes.core.models

import org.json.JSONArray
import org.json.JSONObject
import studio.primeminutes.core.reader.ReaderBudget
import studio.primeminutes.core.reader.ReaderCard

/**
 * Everything model-specific the app needs to drive a reader model, read from a versioned
 * `model_cards/<name>.json` (src/main/resources; the iOS app bundles the same file): chat template,
 * sampler, budgets, the reader protocol the weights were trained on, and the plain-instruction
 * prompts (title, prose, Ask). The reader, Ask and the bench take their strings, regexes and numbers
 * from here, so new weights with another template or protocol need a new card, not new code.
 * The reader's system prompt is not in the card: it ships next to the weights.
 *
 * [mode]: [Mode.READER] (the note-taking protocol of the mobile-v1/v2 weights) or [Mode.ONE_PASS] (a v6
 * summarizer that writes the minutes of a whole part of the meeting in one reply, [onePass]). A
 * one-pass card may leave out `budget`, `reader` and `prose`: they then hold the default card's
 * values, which nothing in one-pass mode reads.
 */
data class ModelCard(
    val name: String,
    val template: ChatTemplate,
    val sampler: SamplerProfile,
    val budget: ReaderBudget,
    val reader: ReaderCard,
    val title: OneShot,
    val prose: OneShot,
    val ask: AskCard,
    /** Per meeting language (`zh`, `en`, as [studio.primeminutes.core.reader.MeetingLanguage] detects
     *  it): what the card changes for a meeting in that language. A language without an entry uses the
     *  card as it is. */
    val languages: Map<String, LanguageVariant> = emptyMap(),
    val mode: Mode = Mode.READER,
    /** The one-pass protocol; non-null exactly when [mode] is [Mode.ONE_PASS]. */
    val onePass: OnePassCard? = null,
) {
    enum class Mode { READER, ONE_PASS }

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

    /** Card fields a meeting language overrides; null = keep the card's own. */
    data class LanguageVariant(
        val directive: String? = null,
        val systemSuffix: String? = null,
        val sections: List<Pair<String, String>>? = null,
        val sectionEmpty: String? = null,
        /** The proposal guard's words in this language ([ReaderCard.proposalCue], [ReaderCard.decided]). */
        val proposalCue: Regex? = null,
        val decided: Regex? = null,
        val title: OneShot? = null,
        val prose: OneShot? = null,
    )

    /** This card for a meeting in [language] (null or a language the card does not list: unchanged). */
    fun forLanguage(language: String?): ModelCard {
        val v = languages[language ?: return this] ?: return this
        return copy(
            reader = reader.copy(
                directive = v.directive ?: reader.directive, systemSuffix = v.systemSuffix ?: reader.systemSuffix, sections = v.sections ?: reader.sections,
                sectionEmpty = v.sectionEmpty ?: reader.sectionEmpty,
                proposalCue = v.proposalCue ?: reader.proposalCue, decided = v.decided ?: reader.decided,
            ),
            title = v.title ?: title, prose = v.prose ?: prose,
        )
    }

    /** A one-shot instruction over the notes; [prompt] has a `{notes}` slot. [label] strips a label
     *  the model puts before its answer ("標題：…"), or null.
     *
     *  Segmented (the prose summary): a journal longer than [segmentAbove] tokens ([segmentTokens]
     *  when 0) is written in about total / [segmentTokens] parts, at least 2 and at most [segmentMax] of consecutive notes, each one fresh conversation with its own [maxTokens]
     *  budget, joined as paragraphs: one reply under one budget stops before the end of a long meeting.
     *  The first part reads [prompt], the next ones [segmentPrompt] (`{notes}`, `{from}`, `{to}`: the
     *  part's first and last note times), or [prompt] when there is none. [segmentTokens] 0 = one part. */
    data class OneShot(
        val prompt: String, val maxTokens: Int, val label: Regex? = null,
        val segmentTokens: Int = 0, val segmentMax: Int = 1, val segmentPrompt: String? = null, val segmentAbove: Int = 0,
    ) {
        fun render(notes: String) = prompt.replace("{notes}", notes)
        fun renderSegment(notes: String, from: String, to: String) =
            (segmentPrompt ?: prompt).replace("{notes}", notes).replace("{from}", from).replace("{to}", to)
    }

    /** Ask's answer budget and its system prompt per answer language (`zh-Hans`, `zh-Hant`, `en`).
     *  [answerIn]: per answer language, read after a question asked in another language than the system
     *  prompt's (the system prompt stays the interface language's: the conversation's cached prefix). */
    /** [speakerLine]: how a transcript excerpt's utterance reads with its speaker (`{speaker}` the name the meeting
     *  shows — the user's name, else the interface's "Speaker N" —, `{text}` the words); null: excerpts as indexed. */
    data class AskCard(val answerTokens: Int, val noExcerpts: String, val system: Map<String, String>, val answerIn: Map<String, String> = emptyMap(),
                       val speakerLine: String? = null) {
        fun system(lang: String): String = system.getValue(lang)
        /** One utterance of an excerpt as the model reads it ([speakerLine]); a line with no speaker stays bare. */
        fun line(speaker: String?, text: String): String =
            if (speakerLine == null || speaker.isNullOrBlank()) text else speakerLine.replace("{speaker}", speaker).replace("{text}", text)
    }

    companion object {
        const val SCHEMA = 1

        /** The card the shipped models use. */
        val DEFAULT: ModelCard by lazy { load("gemma4-meeting-agent-zh") }

        fun load(name: String): ModelCard = parse(resource(name))

        fun parse(text: String): ModelCard {
            val j = JSONObject(text)
            check(j.getInt("schema") == SCHEMA) { "model card schema ${j.getInt("schema")}, expected $SCHEMA" }
            val mode = when (val m = j.optString("mode", "reader")) {
                "reader" -> Mode.READER
                "one_pass" -> Mode.ONE_PASS
                else -> error("model card mode $m")
            }
            if (mode == Mode.ONE_PASS && !(j.has("budget") && j.has("reader") && j.has("prose"))) {
                // The note protocol's sections are optional here: the default card's stand in (unused).
                val base = JSONObject(defaultText)
                for (k in listOf("budget", "reader", "prose")) if (!j.has(k)) j.put(k, base.get(k))
            }
            val t = j.getJSONObject("template")
            val s = j.getJSONObject("sampler")
            val b = j.getJSONObject("budget")
            val r = j.getJSONObject("reader")
            val a = j.getJSONObject("ask")
            fun JSONArray.strings() = (0 until length()).map { getString(it) }
            fun oneShot(o: JSONObject) = OneShot(o.getString("prompt"), o.getInt("max_tokens"), o.optString("label").ifEmpty { null }?.let(::Regex),
                o.optInt("segment_tokens", 0), o.optInt("segment_max", 1), o.optString("segment_prompt").ifEmpty { null }, o.optInt("segment_above", 0))
            // A language's prompt keeps the base budget, label and segmenting unless it gives its own; a
            // segment prompt is in the language's words, so it is never inherited.
            fun oneShotOver(o: JSONObject?, base: JSONObject) = o?.let {
                OneShot(it.getString("prompt"), it.optInt("max_tokens", base.getInt("max_tokens")),
                    (it.optString("label").ifEmpty { null } ?: base.optString("label").ifEmpty { null })?.let(::Regex),
                    it.optInt("segment_tokens", base.optInt("segment_tokens", 0)), it.optInt("segment_max", base.optInt("segment_max", 1)),
                    it.optString("segment_prompt").ifEmpty { null }, it.optInt("segment_above", base.optInt("segment_above", 0)))
            }
            fun JSONArray.pairs() = (0 until length()).map { getJSONArray(it).getString(0) to getJSONArray(it).getString(1) }
            val sys = a.getJSONObject("system")
            return ModelCard(
                name = j.getString("name"),
                template = ChatTemplate(
                    bos = t.getString("bos"), bosId = t.getInt("bos_id"), system = t.getString("system"), user = t.getString("user"),
                    model = t.getString("model"), end = t.getString("end"), sep = t.getString("sep"),
                    stopIds = t.getJSONArray("stop_ids").let { ids -> (0 until ids.length()).map { ids.getInt(it) }.toSet() },
                ),
                sampler = SamplerProfile.parse(s),
                budget = ReaderBudget(b.getInt("window_tokens"), b.getInt("ctx_budget"), b.getInt("restart_budget")),
                reader = ReaderCard(
                    readMax = r.getInt("read_max"), maxNotes = r.getInt("max_notes"), segmentS = r.getInt("segment_s"),
                    stop = r.getString("stop"), primer = r.getString("primer"),
                    dupLookback = r.getInt("dup_lookback"), dupJaccard = r.getDouble("dup_jaccard"),
                    journalHeader = r.getString("journal_header"), journalEmpty = r.getString("journal_empty"),
                    windowHeaderPattern = r.getString("window_header"), omittedPattern = r.getString("omitted"),
                    act = Regex(r.getString("act")), noteAct = r.getString("note_act"), note = Regex(r.getString("note")),
                    compactPriority = r.getJSONArray("compact_priority").strings(),
                    capPriority = r.getJSONArray("cap_priority").let { g -> (0 until g.length()).map { g.getJSONArray(it).strings() } },
                    sections = r.getJSONArray("sections").pairs(),
                    sectionEmpty = r.getString("section_empty"),
                    proposalTag = r.getString("proposal_tag"), reclassifyTags = r.getJSONArray("reclassify_tags").strings(), actionTag = r.getString("action_tag"),
                    proposalCue = Regex(r.getString("proposal_cue")), decided = Regex(r.getString("decided")),
                    notesChars = r.getInt("notes_chars"),
                    guard = r.optJSONObject("guard")?.let { g ->
                        studio.primeminutes.core.reader.GuardCard(
                            knownTags = g.optJSONArray("known_tags")?.strings()?.map { it.uppercase() }?.toSet() ?: emptySet(),
                            ignoreActs = g.optJSONArray("ignore_acts")?.strings()?.toSet() ?: emptySet(),
                            maxOffProtocolRate = g.optDouble("max_off_protocol_rate", 0.2),
                            minLines = g.optInt("min_lines", 10),
                        )
                    } ?: studio.primeminutes.core.reader.GuardCard(),
                    directive = r.optString("directive").ifEmpty { null },
                    systemSuffix = r.optString("system_suffix").ifEmpty { null },
                ),
                title = oneShot(j.getJSONObject("title")),
                prose = oneShot(j.getJSONObject("prose")),
                ask = AskCard(a.getInt("answer_tokens"), a.getString("no_excerpts"), sys.keys().asSequence().associateWith { sys.getString(it) },
                    a.optJSONObject("answer_in")?.let { ai -> ai.keys().asSequence().associateWith { ai.getString(it) } } ?: emptyMap(),
                    speakerLine = a.optString("speaker_line").ifEmpty { null }),
                languages = j.optJSONObject("languages")?.let { l ->
                    l.keys().asSequence().filter { l.opt(it) is JSONObject }.associateWith { code ->
                        val v = l.getJSONObject(code)
                        LanguageVariant(
                            directive = v.optString("directive").ifEmpty { null },
                            systemSuffix = v.optString("system_suffix").ifEmpty { null },
                            sections = v.optJSONArray("sections")?.pairs(),
                            sectionEmpty = v.optString("section_empty").ifEmpty { null },
                            proposalCue = v.optString("proposal_cue").ifEmpty { null }?.let(::Regex),
                            decided = v.optString("decided").ifEmpty { null }?.let(::Regex),
                            title = oneShotOver(v.optJSONObject("title"), j.getJSONObject("title")),
                            prose = oneShotOver(v.optJSONObject("prose"), j.getJSONObject("prose")),
                        )
                    }
                } ?: emptyMap(),
                mode = mode,
                onePass = if (mode != Mode.ONE_PASS) null else j.getJSONObject("one_pass").let { o ->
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
                    )
                },
            )
        }

        private val defaultText: String by lazy { resource("gemma4-meeting-agent-zh") }

        private fun resource(name: String): String =
            checkNotNull(ModelCard::class.java.getResourceAsStream("/model_cards/$name.json")) { "no model card $name" }
                .use { it.readBytes().toString(Charsets.UTF_8) }
    }
}
