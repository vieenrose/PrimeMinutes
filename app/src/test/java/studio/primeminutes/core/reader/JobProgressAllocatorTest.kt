package studio.primeminutes.core.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.primeminutes.core.events.SummaryEngineFlavor

class JobProgressAllocatorTest {

    @Test
    fun `import normal prime6 is monotonic and caps at 0_99 until done`() {
        val alloc = JobProgressAllocator(
            entryPath = JobProgressAllocator.EntryPath.IMPORT_NORMAL,
            engineFlavor = SummaryEngineFlavor.PRIME6,
            totalTokens = 1000,
            partBudget = 1000,
            targetReplyChars = 750,
        )
        assertEquals(0.0f, alloc.onAsrProgress(0f), 1e-4f)
        assertEquals(0.65f, alloc.onAsrProgress(1f), 1e-4f)
        assertEquals(0.75f, alloc.onPrefillProgress(100, 100), 1e-4f)

        val d1 = alloc.onDecodeProgress(1, 200)
        val d2 = alloc.onDecodeProgress(1, 600)
        val d3 = alloc.onDecodeProgress(1, 5000)
        assertTrue(d1 > 0.75f)
        assertTrue(d2 > d1)
        assertTrue(d3 > d2)
        assertTrue(d3 <= 0.94f)

        val t1 = alloc.onTitleProgress(0.5f)
        assertTrue(t1 in 0.94f..0.99f)
        assertEquals(0.99f, alloc.onFinalizing(), 1e-4f)
        assertEquals(1.0f, alloc.onDone(), 1e-4f)
    }

    @Test
    fun `import low ram weights match spec`() {
        val alloc = JobProgressAllocator(
            entryPath = JobProgressAllocator.EntryPath.IMPORT_LOW_RAM,
            engineFlavor = SummaryEngineFlavor.PRIME6,
        )
        assertEquals(0.55f, alloc.onAsrProgress(1f), 1e-4f)
        assertEquals(0.60f, alloc.onModelWarm(1f), 1e-4f)
        assertEquals(0.75f, alloc.onPrefillProgress(1, 1), 1e-4f)
    }

    @Test
    fun `post stop live prime8 orders title before decode`() {
        val alloc = JobProgressAllocator(
            entryPath = JobProgressAllocator.EntryPath.POST_STOP_LIVE,
            engineFlavor = SummaryEngineFlavor.PRIME8,
        )
        assertEquals(0.15f, alloc.onAsrProgress(1f), 1e-4f)
        assertEquals(0.40f, alloc.onPrefillProgress(1, 1), 1e-4f)
        assertEquals(0.50f, alloc.onTitleProgress(1f), 1e-4f)
        val d = alloc.onDecodeProgress(1, 450)
        assertTrue(d > 0.50f && d < 0.99f)
    }

    @Test
    fun `resummarize skips asr and warms model`() {
        val alloc = JobProgressAllocator(
            entryPath = JobProgressAllocator.EntryPath.RESUMMARIZE,
            engineFlavor = SummaryEngineFlavor.PRIME6,
        )
        assertEquals(0.08f, alloc.onModelWarm(1f), 1e-4f)
        assertEquals(0.30f, alloc.onPrefillProgress(1, 1), 1e-4f)
    }

    @Test
    fun `multi-part kv reset never regresses progress`() {
        val alloc = JobProgressAllocator(
            entryPath = JobProgressAllocator.EntryPath.POST_STOP_LIVE,
            engineFlavor = SummaryEngineFlavor.PRIME6,
            totalTokens = 3000,
            partBudget = 1000,
        )
        assertEquals(3, alloc.estimatedParts)
        alloc.onPrefillProgress(1, 1)
        val p1End = alloc.onPartCompleted(1)
        val p2Start = alloc.onDecodeProgress(2, 0)
        assertTrue(p2Start >= p1End)
    }
}
