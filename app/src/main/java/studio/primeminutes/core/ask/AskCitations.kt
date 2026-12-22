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

    /**
     * The passages retrieved for this answer that it does not cite, told apart by passage (meeting,
     * start time, transcript or note), never by minute.
     */
    fun uncited(excerpts: List<AskEngine.Excerpt>, cited: List<AskEngine.Excerpt>): List<AskEngine.Excerpt> {
        fun key(x: AskEngine.Excerpt) = Triple(x.entry.id, x.at, x.a)
        val used = cited.map(::key).toSet()
        return excerpts.filter { key(it) !in used }.distinctBy(::key)
    }

    /** A prompt of [promptTokens] cannot enter a cache of [context] tokens (0: no model, so not an overflow). */
    fun overflows(promptTokens: Int, context: Int): Boolean = context > 0 && promptTokens >= context

    /**
     * [text] cut at its Markdown `**` into (piece, bold) runs, [bold] being the state it starts in.
     * The markers themselves are dropped.
     */
    fun boldRuns(text: String, bold: Boolean): List<Pair<String, Boolean>> =
        text.split("**").mapIndexed { i, s -> s to (bold != (i % 2 == 1)) }

    /** [text] without a last `**` that has no partner (still streaming, or cut by the token cap). */
    fun pairedBold(text: String): String =
        if ((text.split("**").size - 1) % 2 == 0) text
        else text.lastIndexOf("**").let { text.removeRange(it, it + 2) }
}

/**
 * Time left of a running job from the progress seen since the watching started: unknown until the
 * progress moved by [MIN_DELTA] over [MIN_MS]; a fraction below the previous one (another job) starts over.
 */
class EtaEstimator {
    private var t0 = -1L
    private var p0 = 0f
    private var last = 0f

    fun add(fraction: Float, nowMs: Long): Int? {
        if (fraction <= 0f || fraction >= 1f) return null
        val restart = t0 < 0 || fraction < last
        last = fraction
        if (restart) { t0 = nowMs; p0 = fraction; return null }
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
