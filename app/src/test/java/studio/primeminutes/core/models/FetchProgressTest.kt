package studio.primeminutes.core.models

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FetchProgressTest {
    private val embedder = "embedder" to 1_420_000_000L
    private val main = "main.tflite" to 1_900_000_000L
    private val aux = "auxiliary.tflite" to 2_792_660L

    /** Runs a set whose [lent] files another model has; returns the fractions and what was fetched. */
    private fun run(files: List<Pair<String, Long>>, lent: Set<String> = emptySet(), planned: Long = 0L,
                    resumedAt: Float = 0f): Pair<List<Float>, List<String>> = runBlocking {
        val seen = mutableListOf<Float>()
        val fetched = mutableListOf<String>()
        provisionFiles(files.toMap(LinkedHashMap()), planned, reuse = { it in lent },
            fetch = { rel, report -> fetched += rel; listOf(resumedAt, (1f + resumedAt) / 2, 1f).forEach(report) },
            onProgress = { seen += it })
        assertTrue("never above 100 %: $seen", seen.all { it in 0f..1f })
        assertEquals("monotonic", seen.sorted(), seen)
        seen to fetched
    }

    @Test fun cleanDownloadGoesFromZeroToOne() {
        val (seen, fetched) = run(listOf(embedder, main, aux))
        assertEquals(listOf("embedder", "main.tflite", "auxiliary.tflite"), fetched)
        assertEquals(0f, seen.first(), 0f)
        assertEquals(1f, seen.last(), 0f)
    }

    @Test fun leadingReusedBytesAreNotProgress() {
        val (seen, fetched) = run(listOf(embedder, main), lent = setOf("embedder"))
        assertEquals(listOf("main.tflite"), fetched)
        assertEquals(0f, seen.first(), 0f)
        assertEquals(0.5f, seen[2], 0.001f)
        assertEquals(1f, seen.last(), 0f)
    }

    @Test fun trailingReusedBytesDoNotPinTheBarAtZero() {
        val (seen, _) = run(listOf(main, embedder, aux), lent = setOf("embedder", "auxiliary.tflite"))
        assertEquals(0f, seen.first(), 0f)
        assertEquals(0.5f, seen[2], 0.001f)
        assertEquals(1f, seen.last(), 0f)
    }

    @Test fun aPartialFileResumesWhereItStopped() {
        val (seen, _) = run(listOf(main), resumedAt = 0.6f)
        assertEquals(0.6f, seen[1], 0.001f)
        assertEquals(1f, seen.last(), 0f)
    }

    /** A retry after a pause: the finished embedder stays counted in the announced total. */
    @Test fun aRetryKeepsTheAnnouncedTotal() {
        val (seen, _) = run(listOf(main), planned = embedder.second + main.second)
        assertEquals(1.42f / 3.32f, seen.first(), 0.001f)
        assertEquals(1f, seen.last(), 0f)
    }

    /** A failed SHA-256 downloads the file again: the bar says so instead of sitting near 100 %. */
    @Test fun aRestartedFileRestartsItsBar() {
        val seen = mutableListOf<Float>()
        val p = FetchProgress(0L, 100L, seen::add)
        p.file(100L, 0.5f); p.file(100L, 0.25f); p.file(100L, 2f)
        assertEquals(listOf(0.5f, 0.25f, 1f), seen)
    }

    @Test fun aResumedDownloadStartsAtWhatIsOnDisk() = runBlocking {
        val seen = mutableListOf<Float>()
        provisionFiles(mapOf("m" to 100L), 0L, reuse = { false }, fetch = { _, _ -> }, onProgress = { seen += it },
            partial = { 60L })
        assertEquals(0.6f, seen.first(), 0.001f)
    }

    @Test fun aLateCallbackOfAnOlderRunIsDropped() {
        val gate = ProgressGate()
        val old = gate.next()
        val now = gate.next()
        val seen = mutableListOf<Int>()
        gate.ifCurrent(old) { seen += old }
        gate.ifCurrent(now) { seen += now }
        assertEquals(listOf(now), seen)
    }
}
