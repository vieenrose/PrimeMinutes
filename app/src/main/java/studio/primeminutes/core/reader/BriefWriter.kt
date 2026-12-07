package studio.primeminutes.core.reader

import studio.primeminutes.core.models.ModelCard

/**
 * The brief protocol ([ModelCard.Mode.BRIEF], Prime8 SUMMARY_BRIEF_500), post-hoc: the whole rendered transcript
 * (`[m:ss] S1: text` lines) goes into the card's brief prompt (after its `system_header`) in one user turn; the
 * reply, drawn with the brief's sampler and steered by the card's [BriefGuard] (the only call that uses it), is
 * the brief. The title ([title]) follows the card's title section (from the transcript for Prime8, sharing the
 * brief's prefix, or from an outline). Scaffolding: not wired into the reading pipeline until a brief model ships
 * (docs/design/prime8-scaffold.md).
 */
class BriefWriter(private val llm: ReaderLlm, private val card: ModelCard, private val ctx: Int) {
    private val bc = checkNotNull(card.brief) { "${card.name} has no brief section" }

    data class Result(val brief: String?, val title: String?)

    fun write(transcript: String, withTitle: Boolean): Result {
        val brief = brief(transcript)
        val title = if (withTitle) title(transcript = transcript, outline = brief?.let(::briefOutline) ?: "") else null
        return Result(brief, title)
    }

    /** The brief, at most the card's max chars; null when the prompt does not fit or the reply is blank. */
    fun brief(transcript: String): String? {
        llm.resetCache()
        val prompt = card.withHeader(bc.prompt.replace(ModelCard.OnePassCard.TRANSCRIPT, transcript.trim()))
        val toks = llm.tokenize(llm.template.userFirst, true) + llm.tokenize(prompt, false) + llm.tokenize(llm.template.p2, true)
        if (toks.size + bc.maxTokens + 8 > ctx || llm.append(toks) < 0) return null
        val sampler = bc.sampler ?: card.sampler
        val end = llm.template.end
        val raw = bc.guard?.let { llm.generateGuarded(bc.maxTokens, end, sampler, BriefGuard(it)) {} }
            ?: llm.generateWith(bc.maxTokens, end, sampler) {}.substringBefore(end)
        return raw.trim().take(bc.maxChars).trim().ifBlank { null }
    }

    /** The card's title call, filled from [transcript] or [outline] per its source (never guarded). */
    fun title(transcript: String, outline: String): String? = titleCall(llm, card, ctx, transcript, outline)

    companion object {
        /** A brief as an outline (its anchors and headings dropped), for a card titling from an outline. */
        fun briefOutline(brief: String): String =
            brief.lines().map { BriefGuard.TS.replace(it, "").replace(Regex("^#+\\s*"), "").trim() }.filter { it.isNotEmpty() }.joinToString("\n")

        /**
         * One title call (shared by the one-pass lane and the brief): the card's title prompt with `{outline}` (/`{notes}`)
         * or `{transcript}` filled per [ModelCard.TitleCard.source], after the card's header, temperature 0, the title
         * grammar from the card (excluded characters banned, the reply cut by [ModelCard.TitleCard.clean]); the reply
         * also ends at the card's `stop` string.
         */
        fun titleCall(llm: ReaderLlm, card: ModelCard, ctx: Int, transcript: String?, outline: String): String? {
            val tc = card.title
            val filled = when (tc.source) {
                ModelCard.TitleCard.Source.OUTLINE -> {
                    if (outline.isBlank()) return null
                    tc.prompt.replace("{outline}", outline).replace("{notes}", outline)
                }
                ModelCard.TitleCard.Source.TRANSCRIPT -> {
                    if (transcript.isNullOrBlank()) return null
                    tc.prompt.replace(ModelCard.OnePassCard.TRANSCRIPT, transcript.trim())
                }
            }
            if (tc.source == ModelCard.TitleCard.Source.TRANSCRIPT) llm.reset() else llm.resetCache()
            val toks = llm.tokenize(llm.template.userFirst, true) + llm.tokenize(card.withHeader(filled), false) + llm.tokenize(llm.template.p2, true)
            if (toks.size + tc.maxTokens + 8 > ctx || llm.append(toks) < 0) return null
            val ban = if (tc.excludeChars.isEmpty()) emptySet() else llm.idsContaining(tc.excludeChars) - llm.template.stopIds
            val end = llm.template.end
            val raw = if (ban.isEmpty()) llm.generateContinue(tc.maxTokens, end, 0f) {}
                else llm.generateWith(tc.maxTokens, end, GREEDY, ban) {}
            llm.resetCache()
            var reply = raw.substringBefore(end)
            tc.stop?.let { s -> reply.trimStart().let { t -> reply = if (t.contains(s)) t.substringBefore(s) else t } }
            return tc.clean(reply)
        }

        /** The title call's sampler: greedy, no penalties (upstream T 0). */
        private val GREEDY = studio.primeminutes.core.models.SamplerProfile(topK = 1, topP = 1f, temp = 0f)
    }
}
