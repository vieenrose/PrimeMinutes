package studio.primeminutes.core.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.primeminutes.core.events.SummaryPhase
import studio.primeminutes.core.events.jobStep

class CaptureGuardTest {
    @Test fun recordingStopsUnderEightyMegabytes() {
        assertTrue(CaptureGuard.lowDisk(79L shl 20))
        assertFalse(CaptureGuard.lowDisk(80L shl 20))
        assertFalse("unknown free space never stops a recording", CaptureGuard.lowDisk(-1))
    }

    @Test fun aJobShowsFourStepsInOrder() {
        val steps = listOf(SummaryPhase.TRANSCRIBING, SummaryPhase.LOADING_MODEL, SummaryPhase.WRITING_SUMMARY, SummaryPhase.GENERATING_TITLE).map { it.jobStep }
        assertTrue(steps == listOf(1, 2, 3, 4))
    }
}
