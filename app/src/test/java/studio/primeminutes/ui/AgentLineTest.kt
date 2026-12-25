package studio.primeminutes.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.primeminutes.core.events.SummaryPhase
import studio.primeminutes.showsAgentLine

class AgentLineTest {
    @Test fun aRunStoppedBeforeItsSummaryIsNotSaidDone() {
        assertFalse(showsAgentLine(running = false, hasSummary = false, phase = SummaryPhase.CANCELLED))
        assertFalse(showsAgentLine(running = false, hasSummary = false, phase = SummaryPhase.IDLE))
    }

    @Test fun theLineStaysForAReadingASummaryAndAFailure() {
        assertTrue(showsAgentLine(running = true, hasSummary = false, phase = SummaryPhase.TRANSCRIBING))
        assertTrue(showsAgentLine(running = false, hasSummary = true, phase = SummaryPhase.CANCELLED))
        assertTrue(showsAgentLine(running = false, hasSummary = false, phase = SummaryPhase.FAILED))
    }
}
