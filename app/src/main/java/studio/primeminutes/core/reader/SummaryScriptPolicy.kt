package studio.primeminutes.core.reader

import studio.primeminutes.core.config.AppLanguage
import studio.primeminutes.core.events.TranscriptEvent
import studio.primeminutes.core.text.ChineseScript

/**
 * Which script the generated summary and title are written in (issue #11). Prime6 always writes
 * Traditional Chinese, so the text is converted afterwards (OpenCC). The user's Chinese-script setting
 * ([configured], its converter) rules by default.
 *
 * Contract — which transcripts can be [TranscriptLanguage.ZH_CN] here:
 *  - A transcript the app captured from AUDIO never is under a Traditional setting: X-ASR always emits
 *    Simplified, and `SnapshotConverter` (RecordingPipeline / ImportPipeline) re-spells it to the
 *    setting's script BEFORE the reader sees it. That conversion is kept on purpose; classifying raw X-ASR
 *    output would call every Taiwanese recording Simplified. Under a Simplified setting the converter is
 *    already `t2s`-direction, so this policy changes nothing.
 *  - A transcript that keeps its own Simplified script reaches the reader as ZH_CN: a received / shared
 *    session, a pasted or edited transcript re-summarized from text, an opened Simplified session (the
 *    UI keeps those Simplified unless the user explicitly chose 繁體中文, see [scriptFor]). Such a
 *    meeting gets Simplified minutes and title, so a zh-CN meeting never reads back in 繁體.
 * The detection runs on the transcript before the reader's own Simplified→Traditional step (the model's
 * prompt is Traditional). Traditional and English transcripts always go through [configured] alone.
 *
 * "Simplified" here is `OpenCcConverter.get(ctx, SIMPLIFIED)`: the two-stage `tw2sp` (Taiwan vocabulary
 * reversed with the TWLexicon / TWVariants dictionaries, then `t2s`), so Taiwan wording such as 介面 becomes 界面. Conversion is idempotent, and `[m:ss]` / `[h:mm:ss]` / `[[k]]` citations and `##` headings
 * hold no characters OpenCC changes. Scope: only the output SCRIPT; an English transcript is not given an
 * English prompt (the v6 cards still prompt in Traditional Chinese), so issue #11 stays open for English.
 *
 * The language is observed incrementally ([observeLive] keeps the stable prefix counted once) and read
 * through [convert]; [OnePassLane] snapshots the converter once per part, so a part is never half
 * Traditional, half Simplified.
 */
class SummaryScriptPolicy(
    private val configured: ((String) -> String)?,
    private val simplified: () -> ((String) -> String)?,
) {
    @Volatile var language: TranscriptLanguage = TranscriptLanguage.EN
        private set

    // Live state, touched by the reader's feed loop only.
    private var stableDetector = TranscriptLanguageDetector()
    private var stableCount = 0
    private var lastKey: Triple<Int, Int, Int>? = null

    /** [text] in the script the summary / title / part minutes are shown in. */
    fun convert(text: String): String = converter()(text)

    /** The converter in force now: [OnePassLane] takes it once at the start of a part. */
    fun converter(): (String) -> String =
        if (language == TranscriptLanguage.ZH_CN) simplified() ?: configured ?: IDENTITY else configured ?: IDENTITY

    /** Classify a complete transcript ([utterances]: raw texts, lines or whole text) once enough has been heard. */
    fun observe(utterances: Iterable<String>) {
        stableDetector = TranscriptLanguageDetector(); stableCount = 0; lastKey = null
        publish(TranscriptLanguageDetector().apply { utterances.forEach(::add) })
    }

    /**
     * Classify a live snapshot (replace-all: the utterances up to [TranscriptEvent.UtteranceSnapshot.stable] are
     * final). The stable prefix is counted once and kept; only the tail is rescanned, and only when the snapshot
     * changed — its size, its stable index or the length of the growing last utterance.
     */
    fun observeLive(snap: TranscriptEvent.UtteranceSnapshot) {
        val u = snap.utterances
        val st = snap.stable.coerceIn(0, u.size)
        val key = Triple(u.size, st, u.lastOrNull()?.text?.length ?: 0)
        if (key == lastKey) return
        lastKey = key
        if (st < stableCount) { stableDetector = TranscriptLanguageDetector(); stableCount = 0 }
        for (i in stableCount until st) stableDetector.add(u[i].text)
        stableCount = st
        val d = stableDetector.copy()
        for (i in st until u.size) d.add(u[i].text)
        publish(d)
    }

    private fun publish(d: TranscriptLanguageDetector) {
        language = if (d.isConfident) d.language else TranscriptLanguage.EN
    }

    companion object {
        private val IDENTITY: (String) -> String = { it }

        /**
         * The script a stored session (opened, received, listed) is shown in. The setting ([configured]) rules,
         * except that a Simplified-Chinese session ([detected] ZH_CN) is NOT rewritten to Traditional unless the
         * user explicitly chose 繁體中文 in Settings › Language ([uiLanguage] = [AppLanguage.ZH_TW]); under
         * "auto" or English the setting is only the device default, not a choice about this meeting. Choosing a
         * language afterwards still converts the open session (SessionReducer.configChanged).
         */
        fun scriptFor(configured: ChineseScript, uiLanguage: String, detected: TranscriptLanguage): ChineseScript =
            if (configured == ChineseScript.TRADITIONAL && detected == TranscriptLanguage.ZH_CN && uiLanguage != AppLanguage.ZH_TW)
                ChineseScript.SIMPLIFIED
            else configured
    }
}
