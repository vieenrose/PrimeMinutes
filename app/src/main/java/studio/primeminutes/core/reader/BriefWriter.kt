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
        if (withTitle && card.title.source == ModelCard.TitleCard.Source.TRANSCRIPT) {
            val trimmed = transcript.trim()
            if (trimmed.isNotEmpty()) {
                val titlePrompt = card.title.prompt.replace(ModelCard.OnePassCard.TRANSCRIPT, trimmed)
                val briefPrompt = bc.prompt.replace(ModelCard.OnePassCard.TRANSCRIPT, trimmed)
                val titleToks = promptTokens(llm, card, titlePrompt)
                val briefToks = promptTokens(llm, card, briefPrompt)
                if (titleToks.size + card.title.maxTokens + 8 <= ctx && briefToks.size + bc.maxTokens + 8 <= ctx) {
                    llm.resetCache()
                    val title = runTitle(llm, card, titleToks, resetCacheAfter = false)
                    val brief = brief(transcript, reuseCache = true)
                    return Result(brief, title)
                }
            }
        }
        val brief = brief(transcript, reuseCache = false)
        val title = if (withTitle) title(transcript = transcript, outline = brief?.let(::briefOutline) ?: "") else null
        return Result(brief, title)
    }

    /** The brief, at most the card's max chars; null when the prompt does not fit or the reply is blank. */
    fun brief(transcript: String, reuseCache: Boolean = false): String? {
        if (reuseCache) llm.reset() else llm.resetCache()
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
        /** A brief as an outline (its anchors and headings dropped, preserving single `#` like `C#`/`#1`), for a card titling from an outline. */
        fun briefOutline(brief: String): String =
            brief.lines().map {
                BriefGuard.TS.replace(it, "")
                    .replace(Regex("""^\s*#{1,6}\s*"""), "")
                    .replace(Regex("""#{2,}"""), "")
                    .trim()
            }.filter { it.isNotEmpty() }.joinToString("\n")

        private fun promptTokens(llm: ReaderLlm, card: ModelCard, filledPrompt: String): IntArray =
            llm.tokenize(llm.template.userFirst, true) + llm.tokenize(card.withHeader(filledPrompt), false) + llm.tokenize(llm.template.p2, true)

        private fun runTitle(llm: ReaderLlm, card: ModelCard, toks: IntArray, resetCacheAfter: Boolean): String? {
            val tc = card.title
            if (llm.append(toks) < 0) return null
            val ban = if (tc.excludeChars.isEmpty()) emptySet() else llm.idsContaining(tc.excludeChars) - llm.template.stopIds
            val end = llm.template.end
            val raw = if (ban.isEmpty()) llm.generateContinue(tc.maxTokens, end, 0f) {}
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

        /** The title call's sampler: greedy, no penalties (upstream T 0). */
        private val GREEDY = studio.primeminutes.core.models.SamplerProfile(topK = 1, topP = 1f, temp = 0f)
    }
}
