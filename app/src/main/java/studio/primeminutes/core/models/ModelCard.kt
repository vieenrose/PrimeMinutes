package studio.primeminutes.core.models

import org.json.JSONArray
import org.json.JSONObject

/**
 * Everything model-specific the app needs to drive a summarizer model, read from a versioned
 * `model_cards/<name>.json` (src/main/resources; the iOS app bundles the same file): chat template,
 * sampler, the one-pass protocol ([onePass]), the title call and Ask's prompts. New weights with
 * another template or protocol need a new card, not new code.
 *
 * [mode]: only [Mode.ONE_PASS] (a v6 summarizer that writes the minutes of a whole part of the meeting
 * in one reply). The v4 note-taking reader ("reader" cards) was removed.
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
) {
    enum class Mode { ONE_PASS }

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
    ) {
        /** The reply as a title: label off, excluded characters removed, first line, at most [maxChars]; null under [minChars]. */
        fun clean(reply: String): String? {
            var t = reply.trim().lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
            label?.let { t = it.replaceFirst(t, "") }
            t = t.filter { it !in excludeChars }.trim().take(maxChars).trim()
            return t.takeIf { it.length >= minChars }
        }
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

        fun load(name: String): ModelCard = parse(resource(name))

        fun parse(text: String): ModelCard {
            val j = JSONObject(text)
            check(j.getInt("schema") == SCHEMA) { "model card schema ${j.getInt("schema")}, expected $SCHEMA" }
            val mode = when (val m = j.optString("mode", "")) {
                "one_pass" -> Mode.ONE_PASS
                else -> error("model card mode '$m' (only one_pass is supported)")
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
                ),
                ask = AskCard(a.getInt("answer_tokens"), a.getString("no_excerpts"), sys.keys().asSequence().associateWith { sys.getString(it) },
                    a.optJSONObject("answer_in")?.let { ai -> ai.keys().asSequence().associateWith { ai.getString(it) } } ?: emptyMap(),
                    speakerLine = a.optString("speaker_line").ifEmpty { null }),
                mode = mode,
                onePass = j.getJSONObject("one_pass").let { o ->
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
                    )
                },
            )
        }

        private fun resource(name: String): String =
            checkNotNull(ModelCard::class.java.getResourceAsStream("/model_cards/$name.json")) { "no model card $name" }
                .use { it.readBytes().toString(Charsets.UTF_8) }
    }
}
