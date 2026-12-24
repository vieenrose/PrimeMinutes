package studio.primeminutes.core.models

/**
 * Progress over the bytes that really come from the network, pure so it is unit-tested. [planned] is what was
 * missing when the whole download was announced (0 = what is missing now): a retry that finds some files already
 * complete counts them as done instead of starting a smaller bar from 0. Never above 1. It goes back only when bytes
 * are really fetched again (a checksum mismatch, a server that ignores the resume): a bar held near 100 % would lie.
 */
internal class FetchProgress(planned: Long, toFetch: Long, private val onProgress: (Float) -> Unit) {
    private val total = maxOf(planned, toFetch)
    private var done = (total - toFetch).coerceAtLeast(0L)

    /** [partial]: bytes already on disk in the `.part` files a resumed download continues. */
    fun start(partial: Long = 0L) = emit(done + partial)
    /** [fraction] of the file of [bytes] being fetched (a resumed `.part` starts above 0). */
    fun file(bytes: Long, fraction: Float) = emit(done + (fraction.coerceIn(0f, 1f) * bytes.toDouble()).toLong())
    fun fileDone(bytes: Long) { done += bytes; emit(done) }

    private fun emit(got: Long) {
        onProgress(if (total > 0) (got.toDouble() / total).toFloat().coerceIn(0f, 1f) else 1f)
    }
}

/**
 * Provisions a file set: first every file another installed model can lend ([reuse], true when copied and
 * checked), then the rest from the network ([fetch]). Copying first keeps local bytes out of the progress
 * whatever the order of the files, and a copy that fails its check is simply one more file to fetch.
 */
internal suspend fun provisionFiles(
    missing: Map<String, Long>,
    planned: Long,
    reuse: (String) -> Boolean,
    fetch: suspend (String, (Float) -> Unit) -> Unit,
    onProgress: (Float) -> Unit,
    partial: (String) -> Long = { 0L },
) {
    val network = missing.filterKeys { !reuse(it) }
    val progress = FetchProgress(planned, network.values.sum(), onProgress)
    progress.start(network.entries.sumOf { (rel, bytes) -> partial(rel).coerceIn(0L, bytes) })
    for ((rel, bytes) in network) {
        fetch(rel) { progress.file(bytes, it) }
        progress.fileDone(bytes)
    }
}

/** Which run may still publish: [next] retires every older one. */
internal class ProgressGate {
    private var run = 0
    @Synchronized fun next(): Int = ++run
    @Synchronized fun current(): Int = run
    @Synchronized fun ifCurrent(r: Int, publish: () -> Unit) { if (r == run) publish() }
}
