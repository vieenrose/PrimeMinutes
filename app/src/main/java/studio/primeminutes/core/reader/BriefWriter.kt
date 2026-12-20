package studio.primeminutes.core.reader

import studio.primeminutes.core.events.SummaryPhase
import studio.primeminutes.core.models.ModelCard

/**
 * The brief protocol ([ModelCard.Mode.BRIEF], Prime8 SUMMARY_BRIEF_500), post-hoc: the whole rendered transcript
 * (`[m:ss] S1: text` lines) goes into the card's brief prompt (after its `system_header`) in one user turn; the
 * reply, drawn with the brief's sampler and steered by the card's [BriefGuard] (the only call that uses it), is
 * the brief. The title ([title]) follows the card's title section (from the transcript for Prime8, sharing the
 * brief's prefix, or from an outline). Scaffolding: not wired into the reading pipeline until a brief model ships
 * (docs/design/prime8-scaffold.md).
 */
class BriefWriter(
    private val llm: ReaderLlm,
    private val card: ModelCard,
    private val ctx: Int,
    private val speakerRefs: Map<Int, String> = emptyMap(),
    private val convertSimplified: ((String) -> String)? = null,
    private val isEink: Boolean = false,
    private val onPhase: (SummaryPhase) -> Unit = {},
    private val onTitleReady: (String) -> Unit = {},
    private val onPartialBlock: (Int, List<String>, String, Int) -> Unit = { _, _, _, _ -> },
    private val onPartCompleted: (Int, Int, String) -> Unit = { _, _, _ -> },
) {
    private val bc = checkNotNull(card.brief) { "${card.name} has no brief section" }

    data class Result(val brief: String?, val title: String?)

    fun write(transcript: String, withTitle: Boolean): Result {
        val trimmed = transcript.trim()
        val briefToks = if (trimmed.isNotEmpty()) {
            promptTokens(llm, card, bc.prompt.replace(ModelCard.OnePassCard.TRANSCRIPT, trimmed))
        } else {
            IntArray(0)
        }
        val briefFits = trimmed.isNotEmpty() && briefToks.size + bc.maxTokens + 8 <= ctx
        if (withTitle && card.title.source == ModelCard.TitleCard.Source.TRANSCRIPT && briefFits) {
            val titleToks = promptTokens(llm, card, card.title.prompt.replace(ModelCard.OnePassCard.TRANSCRIPT, trimmed))
            if (titleToks.size + card.title.maxTokens + 8 <= ctx) {
                llm.resetCache()
                try {
                    onPhase(SummaryPhase.GENERATING_TITLE)
                    val title = runTitle(llm, card, titleToks, resetCacheAfter = false)
                    if (!title.isNullOrBlank()) onTitleReady(title)
                    onPhase(SummaryPhase.WRITING_SUMMARY)
                    val brief = briefWithTokens(briefToks, reuseCache = true)
                    return Result(brief, title)
                } finally {
                    llm.resetCache()
                }
            }
        }
        val brief = if (briefFits) {
            onPhase(SummaryPhase.WRITING_SUMMARY)
            briefWithTokens(briefToks, reuseCache = false)
        } else null
        val title = if (withTitle && brief != null) {
            onPhase(SummaryPhase.GENERATING_TITLE)
            title(transcript = trimmed, outline = briefOutline(brief))?.also { t ->
                if (t.isNotBlank()) onTitleReady(t)
            }
        } else null
        if (brief != null && title == null) llm.resetCache()
        return Result(brief, title)
    }

    /** The brief, at most the card's max chars; null when the prompt does not fit or the reply is blank. */
    fun brief(transcript: String, reuseCache: Boolean = false): String? {
        val trimmed = transcript.trim()
        if (trimmed.isEmpty()) return null
        val toks = promptTokens(llm, card, bc.prompt.replace(ModelCard.OnePassCard.TRANSCRIPT, trimmed))
        if (toks.size + bc.maxTokens + 8 > ctx) return null
        return briefWithTokens(toks, reuseCache)
    }

    private fun briefWithTokens(toks: IntArray, reuseCache: Boolean): String? {
        if (reuseCache) llm.reset() else llm.resetCache()
        if (llm.append(toks) < 0) return null
        val sampler = bc.sampler ?: card.sampler
        val end = llm.template.end
        val sanitizer = SummaryStreamSanitizer(
            partIndex = 1,
            totalPartsEst = 1,
            speakerRefs = speakerRefs,
            convertSimplified = convertSimplified,
            isEink = isEink,
            stopToken = end,
            onPhase = onPhase,
            onPartialBlock = onPartialBlock,
        )
        val raw = bc.guard?.let {
            llm.generateGuarded(bc.maxTokens, end, sampler, BriefGuard(it)) { piece -> sanitizer.onToken(piece) }
        } ?: llm.generateWith(bc.maxTokens, end, sampler) { piece -> sanitizer.onToken(piece) }.substringBefore(end)
        sanitizer.flush()
        val cleaned = raw.trim().take(bc.maxChars).trim().ifBlank { null }
        if (cleaned != null) onPartCompleted(1, 1, cleaned)
        return cleaned
    }

    /** The card's title call, filled from [transcript] or [outline] per its source (never guarded). */
    fun title(transcript: String, outline: String): String? = titleCall(llm, card, ctx, transcript, outline)

    companion object {
        private val OUTLINE_HEADING = Regex("""^\s*(?:#{2,6}\s*|#\s+)""")
        private val OUTLINE_HASH_RUN = Regex("""#{2,}""")

        /** A brief as an outline (its anchors and headings dropped, preserving `#1` and `C#`), for a card titling from an outline. */
        fun briefOutline(brief: String): String =
            brief.lines().map {
                BriefGuard.TS.replace(it, "")
                    .replace(OUTLINE_HEADING, "")
                    .replace(OUTLINE_HASH_RUN, "")
                    .trim()
            }.filter { it.isNotEmpty() }.joinToString("\n")

        private fun promptTokens(llm: ReaderLlm, card: ModelCard, filledPrompt: String): IntArray =
            llm.tokenize(llm.template.userFirst, true) + llm.tokenize(card.withHeader(filledPrompt), false) + llm.tokenize(llm.template.p2, true)

        private fun runTitle(llm: ReaderLlm, card: ModelCard, toks: IntArray, resetCacheAfter: Boolean): String? {
            val tc = card.title
            if (llm.append(toks) < 0) return null
            var ban = if (tc.excludeChars.isEmpty()) emptySet() else llm.idsContaining(tc.excludeChars) - llm.template.stopIds
            if (tc.scriptBan) ban = ban + llm.idsWhere("title-script", TitleLength::hasForeign)
            val end = llm.template.end
            val lc = tc.lengthCtl
            val raw = if (lc != null) lengthControlled(llm, tc, lc, ban)
                else if (ban.isEmpty()) llm.generateContinue(tc.maxTokens, end, 0f) {}
                else llm.generateWith(tc.maxTokens, end, GREEDY, ban) {}
            if (resetCacheAfter) llm.resetCache()
            var reply = raw.substringBefore(end)
            tc.stop?.let { s -> reply.trimStart().let { t -> reply = if (t.contains(s)) t.substringBefore(s) else t } }
            return tc.clean(reply)
        }

        /**
         * One title call (shared by the one-pass lane and the brief): the card's title prompt with `{outline}` (/`{notes}`)
         * or `{transcript}` filled per [ModelCard.TitleCard.source], after the card's header, temperature 0, the title
         * grammar from the card (excluded characters banned, the reply cut by [ModelCard.TitleCard.clean]); the reply
         * also ends at the card's `stop` string. When `source == TRANSCRIPT` and the transcript prompt exceeds [ctx],
         * falls back to [ModelCard.TitleCard.longPrompt] filled with [outline].
         */
        fun titleCall(llm: ReaderLlm, card: ModelCard, ctx: Int, transcript: String?, outline: String): String? {
            val tc = card.title
            when (tc.source) {
                ModelCard.TitleCard.Source.OUTLINE -> {
                    if (outline.isBlank()) return null
                    val filled = tc.prompt.replace("{outline}", outline).replace("{notes}", outline)
                    llm.resetCache()
                    val toks = promptTokens(llm, card, filled)
                    if (toks.size + tc.maxTokens + 8 > ctx) return null
                    return runTitle(llm, card, toks, resetCacheAfter = true)
                }
                ModelCard.TitleCard.Source.TRANSCRIPT -> {
                    val trimmed = transcript?.trim().orEmpty()
                    if (trimmed.isNotEmpty()) {
                        val filled = tc.prompt.replace(ModelCard.OnePassCard.TRANSCRIPT, trimmed)
                        val toks = promptTokens(llm, card, filled)
                        if (toks.size + tc.maxTokens + 8 <= ctx) {
                            llm.reset()
                            return runTitle(llm, card, toks, resetCacheAfter = true)
                        }
                    }
                    val lp = tc.longPrompt ?: return null
                    if (outline.isBlank()) return null
                    val filled = lp.replace("{outline}", outline).replace("{notes}", outline)
                    llm.resetCache()
                    val toks = promptTokens(llm, card, filled)
                    if (toks.size + tc.maxTokens + 8 > ctx) return null
                    return runTitle(llm, card, toks, resetCacheAfter = true)
                }
            }
        }

        /**
         * Item 245: the title in two greedy phases on the same sequence. Phase 1 as before up to `eosFrom` display units (or its
         * end); phase 2 continues with the tokens starting with a connector (與 及 並 以及 、 ，…) at -penalty and the stop ids
         * boosted by the card's ramp ([TitleLength]), ending at `hardStop`. Returns the reply (end-of-turn piece included when
         * the model wrote it).
         */
        private fun lengthControlled(llm: ReaderLlm, tc: ModelCard.TitleCard, lc: ModelCard.TitleCard.LengthCtl, ban: Set<Int>): String {
            val end = llm.template.end
            val g1 = TitleLength.UpTo(lc)
            val first = llm.generateControlled(tc.maxTokens, end, GREEDY, studio.primeminutes.core.llm.DecodeControls(), ban, g1) {}
            val used = llm.lastTokens.size
            if (!g1.reached || first.contains(end) || llm.lastStop || used >= tc.maxTokens) return first
            val conn = llm.idsWhere("title-conn:" + lc.connectors.joinToString("|")) { TitleLength.startsWithConnector(it, lc.connectors) } - ban
            val sp = GREEDY.copy(logitBias = conn.associateWith { -lc.connectorPenalty })
            val second = llm.generateControlled(tc.maxTokens - used, end, sp, studio.primeminutes.core.llm.DecodeControls(), ban, TitleLength.Ramp(lc, first)) {}
            return first + second
        }

        /** The title call's sampler: greedy, no penalties (upstream T 0). */
        private val GREEDY = studio.primeminutes.core.models.SamplerProfile(topK = 1, topP = 1f, temp = 0f)
    }
}
