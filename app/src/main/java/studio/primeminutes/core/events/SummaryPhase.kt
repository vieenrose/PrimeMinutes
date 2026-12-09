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
