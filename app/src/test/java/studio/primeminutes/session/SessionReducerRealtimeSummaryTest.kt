package studio.primeminutes.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.primeminutes.core.config.TranscriptionConfig
import studio.primeminutes.core.events.SummaryPhase
import studio.primeminutes.core.events.TranscriptEvent

class SessionReducerRealtimeSummaryTest {

    private val strings = object : SessionStrings {
        override fun str(id: Int, vararg args: Any) = "#$id"
        override fun plural(id: Int, n: Int, vararg args: Any) = "#$id:$n"
    }
    private val env = SessionEnv(strings, java.io.File("/tmp"))

    @Test
    fun `progress is strictly monotonic and caps at 0_99 until SummaryComplete`() {
        var s = SessionState(config = TranscriptionConfig(), running = true, progress = 0.80f, sessionGen = 1)
        s = SessionReducer.onEvent(s, env, 1, TranscriptEvent.Progress(0.50f), null).state
        assertEquals(0.80f, s.progress, 1e-4f)

        s = SessionReducer.onEvent(s, env, 1, TranscriptEvent.Progress(1.0f), null).state
        assertEquals(0.99f, s.progress, 1e-4f)

        s = SessionReducer.onEvent(
            s, env, 1,
            TranscriptEvent.SummaryComplete("Done summary", elapsedMs = 12_000L, partsCount = 2, modelLabel = "Prime6-3.5GB"),
            null,
        ).state
        assertEquals(1.0f, s.progress, 1e-4f)
        assertFalse(s.running)
        assertEquals(SummaryPhase.DONE, s.summaryPhase)
        assertEquals(2, s.summaryRunMeta?.partsCount)
        assertEquals(12_000L, s.summaryRunMeta?.elapsedMs)
    }

    @Test
    fun `titleReady updates title while running remains true`() {
        var s = SessionState(config = TranscriptionConfig(), running = true, sessionGen = 1, title = null)
        s = SessionReducer.onEvent(s, env, 1, TranscriptEvent.TitleReady("Q4 Roadmap"), null).state
        assertEquals("Q4 Roadmap", s.title)
        assertTrue(s.running)
    }

    @Test
    fun `partCompleted appends completedParts and clears active streaming tail`() {
        var s = SessionState(
            config = TranscriptionConfig(),
            running = true,
            sessionGen = 1,
            streamingSettledBlocks = listOf("Block 1"),
            streamingTail = "Tail",
        )
        s = SessionReducer.onEvent(s, env, 1, TranscriptEvent.PartCompleted(1, 2, "Part 1 clean"), null).state
        assertEquals(listOf("Part 1 clean"), s.completedParts)
        assertTrue(s.streamingSettledBlocks.isEmpty())
        assertEquals("", s.streamingTail)
    }

    @Test
    fun `option A resummarize rollback restores prior summary on failure`() {
        var s = SessionState(
            config = TranscriptionConfig(),
            running = true,
            sessionGen = 1,
            summary = null,
            priorSummarySnapshot = "Original summary",
            priorTitleSnapshot = "Original title",
            streamingTail = "Partial new",
        )
        s = SessionReducer.onEvent(s, env, 1, TranscriptEvent.Failed("OOM"), null).state
        assertEquals("Original summary", s.summary)
        assertEquals("Original title", s.title)
        assertNull(s.priorSummarySnapshot)
        assertEquals(SummaryPhase.FAILED, s.summaryPhase)
    }

    @Test
    fun `progress reset=true resets monotonic progress`() {
        var s = SessionState(config = TranscriptionConfig(), running = true, progress = 0.85f, sessionGen = 1)
        s = SessionReducer.onEvent(s, env, 1, TranscriptEvent.Progress(0f, reset = true), null).state
        assertEquals(0.0f, s.progress, 1e-4f)
    }

    @Test
    fun `agent panel step states never mark steps green on FAILED or CANCELLED`() {
        val failedSteps = studio.primeminutes.ui.computeRunInfoStepStates(SummaryPhase.FAILED, isDone = false, isPrime8 = false)
        assertFalse(failedSteps.asrDone)
        assertFalse(failedSteps.prefillDone)
        assertFalse(failedSteps.writeDone)
        assertFalse(failedSteps.titleDone)

        val cancelledSteps = studio.primeminutes.ui.computeRunInfoStepStates(SummaryPhase.CANCELLED, isDone = false, isPrime8 = true)
        assertFalse(cancelledSteps.asrDone)
        assertFalse(cancelledSteps.prefillDone)
    }

    @Test
    fun `titleReady during in-flight resummarize does not mark sessionDirty`() {
        var s = SessionState(
            config = TranscriptionConfig(),
            running = true,
            sessionGen = 1,
            libraryDir = java.io.File("/tmp/session1"),
            priorSummarySnapshot = "Old summary",
            sessionDirty = false,
        )
        s = SessionReducer.onEvent(s, env, 1, TranscriptEvent.TitleReady("New Title"), null).state
        assertEquals("New Title", s.title)
        assertFalse(s.sessionDirty)
    }

    @Test
    fun `failed restores full resummaryUndo including notes and null title`() {
        val undo = ResummaryUndo(
            summary = "Old summary",
            notes = null,
            title = null,
            titleEdited = false,
            journal = null,
            summaryEdited = true,
        )
        var s = SessionState(
            config = TranscriptionConfig(),
            running = true,
            sessionGen = 1,
            title = "Partial Title",
            resummaryUndo = undo,
            priorSummarySnapshot = "Old summary",
            priorTitleSnapshot = null,
        )
        s = SessionReducer.onEvent(s, env, 1, TranscriptEvent.Failed("Err"), null).state
        assertEquals("Old summary", s.summary)
        assertNull(s.title)
        assertTrue(s.summaryEdited)
        assertNull(s.resummaryUndo)
        assertNull(s.priorSummarySnapshot)
        assertEquals(SummaryPhase.FAILED, s.summaryPhase)
    }
}
