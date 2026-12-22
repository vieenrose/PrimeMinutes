package studio.primeminutes.core.events

/**
 * Canonical user-facing summarization phase shared across UI surfaces.
 */
enum class SummaryPhase {
    IDLE,
    TRANSCRIBING,
    DEFERRED_LOW_RAM,
    LOADING_MODEL,
    LISTENING_LIVE,
    PREFILLING,
    STRUCTURING,
    WRITING_SUMMARY,
    GENERATING_TITLE,
    FINALIZING,
    DONE,
    FAILED,
    CANCELLED,
}

/** The step (1..4) of the four a processing job shows: speech, the model reading, the summary, title and index. */
val SummaryPhase.jobStep: Int
    get() = when (this) {
        SummaryPhase.LOADING_MODEL, SummaryPhase.LISTENING_LIVE, SummaryPhase.PREFILLING -> 2
        SummaryPhase.STRUCTURING, SummaryPhase.WRITING_SUMMARY -> 3
        SummaryPhase.GENERATING_TITLE, SummaryPhase.FINALIZING, SummaryPhase.DONE -> 4
        else -> 1
    }

/**
 * Engine flavor driving phase ordering (Prime6: decode -> title; Prime8: title -> brief decode).
 */
enum class SummaryEngineFlavor {
    PRIME6,
    PRIME8,
}

/**
 * Per-phase timing entry recorded during a summarization run.
 */
data class PhaseTiming(
    val phase: SummaryPhase,
    val startedAtMs: Long,
    val endedAtMs: Long? = null,
) {
    val elapsedMs: Long
        get() = ((endedAtMs ?: startedAtMs) - startedAtMs).coerceAtLeast(0L)
}

/**
 * Factual metadata about an active or completed summarization run.
 */
data class SummaryRunMeta(
    val engineFlavor: SummaryEngineFlavor = SummaryEngineFlavor.PRIME6,
    val modelLabel: String = "",
    val partsCount: Int = 1,
    val elapsedMs: Long = 0L,
    val prefillTokens: Int = 0,
    val readerDeferred: Boolean = false,
    val phaseTimings: List<PhaseTiming> = emptyList(),
)
