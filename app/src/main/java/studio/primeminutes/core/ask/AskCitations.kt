package studio.primeminutes.core.ask

/** What the Ask sheet shows of an answer's citations (pure, so it is tested off the device). */
object AskCitations {
    /** `[[entryId@sec]]` as AskEngine publishes the model's `[[k]]` tags (and a tolerant `[[id@sec]`/`[id@sec]`). */
    val TAG = Regex("""\[{1,2}([A-Za-z0-9_\-]+)@(\d+)]{1,2}""")
    private val NUMBER = Regex("""\[{1,2}[ \t]*(\d{1,3})[ \t]*]{1,2}""")

    /** A numbered tag that names no excerpt (`[[4]]`, `[[4]`, `[4]]`) reads `[4]`. */
    fun normalize(text: String): String = NUMBER.replace(text) { "[${it.groupValues[1]}]" }

    /** The passages [answer] cites, in order of first citation: a chip's number is its place here + 1. */
    fun cited(answer: String, pool: List<AskEngine.Excerpt>): List<AskEngine.Excerpt> =
        TAG.findAll(answer)
            .mapNotNull { AskEngine.cite(it.groupValues[1], it.groupValues[2].toIntOrNull() ?: 0, pool) }
            .distinctBy { it.entry.id to it.sec }
            .toList()

    /** The passages retrieved for this answer that it does not cite (one per meeting and minute). */
    fun uncited(excerpts: List<AskEngine.Excerpt>, cited: List<AskEngine.Excerpt>): List<AskEngine.Excerpt> {
        val used = cited.map { it.entry.id to it.sec / 60 }.toSet()
        return excerpts.map { it to (it.entry.id to it.sec / 60) }.filter { it.second !in used }.distinctBy { it.second }.map { it.first }
    }

    private val TOO_LONG = Regex("does not fit|too long|context", RegexOption.IGNORE_CASE)

    /** True when the engine's (English, technical) message says the question did not fit the model's memory. */
    fun tooLong(error: String): Boolean = TOO_LONG.containsMatchIn(error)
}

/**
 * Time left of a running job from the progress seen since the watching started: unknown until the
 * progress moved by [MIN_DELTA] over [MIN_MS]; a fraction going back (another job) starts over.
 */
class EtaEstimator {
    private var t0 = -1L
    private var p0 = 0f

    fun add(fraction: Float, nowMs: Long): Int? {
        if (fraction <= 0f || fraction >= 1f) return null
        if (t0 < 0 || fraction < p0) { t0 = nowMs; p0 = fraction; return null }
        val dp = fraction - p0
        val dt = nowMs - t0
        if (dp < MIN_DELTA || dt < MIN_MS) return null
        return (((1f - fraction) * dt / dp) / 1000f).toInt().coerceAtLeast(1)
    }

    private companion object {
        const val MIN_DELTA = 0.02f
        const val MIN_MS = 5_000L
    }
}
