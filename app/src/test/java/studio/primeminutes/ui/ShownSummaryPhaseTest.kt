package studio.primeminutes.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.primeminutes.core.events.SummaryPhase

class ShownSummaryPhaseTest {
    @Test fun aReopenedMeetingWithASummaryShowsEveryStepDone() {
        val phase = shownSummaryPhase(running = false, hasSummary = true, phase = SummaryPhase.IDLE)
        assertEquals(SummaryPhase.DONE, phase)
        val steps = computeRunInfoStepStates(phase, isDone = false, isPrime8 = false)
        assertTrue(steps.asrDone && steps.prefillDone && steps.writeDone && steps.titleDone)
    }

    @Test fun aRunningOrUnsummarisedMeetingKeepsItsPhase() {
        assertEquals(SummaryPhase.IDLE, shownSummaryPhase(running = false, hasSummary = false, phase = SummaryPhase.IDLE))
        assertEquals(SummaryPhase.PREFILLING, shownSummaryPhase(running = true, hasSummary = true, phase = SummaryPhase.PREFILLING))
    }
}
