package studio.primeminutes.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The find bar's follow state (#54): given back on close, kept paused by an alert jump (#53). */
class CaptureSearchStateTest {
    @Test fun closeReturnsTheFollowStateFromBeforeOpen() {
        val s = CaptureSearchState()
        s.open(follow = true)
        assertTrue(s.close())
        s.open(follow = false)
        assertFalse(s.close())
    }

    @Test fun anAlertJumpWhileOpenKeepsFollowingPausedOnClose() {
        val s = CaptureSearchState()
        s.open(follow = true)
        s.keepPaused()
        assertFalse(s.close())
    }
}
