package studio.primeminutes.core.reader

/**
 * Which script the generated summary and title are written in (issue #11). Prime6 always writes
 * Traditional Chinese, so the text is converted afterwards (OpenCC). The user's Chinese-script setting
 * ([configured], its converter) rules by default; a transcript recognised as Simplified Chinese
 * ([TranscriptLanguage.ZH_CN], from the transcript as the user sees it — before the reader's own
 * Simplified→Traditional step) gets Simplified minutes and title, so a zh-CN meeting never reads back
 * in 繁體. Conversion is idempotent (a Simplified setting already converted: `t2s` of Simplified is a no-op),
 * and `[m:ss]` citations, `##` headings and line structure contain no Han characters OpenCC changes.
 * Traditional and English transcripts always go through [configured] alone.
 */
class SummaryScriptPolicy(
    private val configured: ((String) -> String)?,
    private val simplified: () -> ((String) -> String)?,
) {
    @Volatile var language: TranscriptLanguage = TranscriptLanguage.EN

    /** [text] in the script the summary / title / part minutes are shown in. */
    fun convert(text: String): String =
        if (language == TranscriptLanguage.ZH_CN) simplified()?.invoke(text) ?: configured?.invoke(text) ?: text
        else configured?.invoke(text) ?: text

    /** Classify [utterances] (raw transcript text) once enough has been heard; below that the setting rules. */
    fun observe(utterances: Iterable<String>) {
        val d = TranscriptLanguageDetector().apply { utterances.forEach(::add) }
        language = if (d.isConfident) d.language else TranscriptLanguage.EN
    }
}
