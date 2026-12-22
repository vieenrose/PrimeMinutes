package studio.primeminutes.core.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.primeminutes.core.models.DownloadPlan

class RecoveryGuardTest {
    private fun resume(
        share: Boolean = false, tried: Boolean = false, busy: Boolean = false, active: Boolean = false,
        ready: Boolean = false, consent: DownloadPlan.Consent = DownloadPlan.Consent.UNSET, unmetered: Boolean = false,
    ) = RecoveryGuard.autoResume(share, tried, busy, active, ready, consent, unmetered)

    @Test fun neverDownloadsWithoutConsent() {
        assertFalse("consent dialog killed before an answer", resume(unmetered = true))
        assertFalse(resume(consent = DownloadPlan.Consent.WIFI_ONLY, unmetered = false))
        assertTrue(resume(consent = DownloadPlan.Consent.WIFI_ONLY, unmetered = true))
        assertTrue(resume(consent = DownloadPlan.Consent.ANY_NETWORK))
        assertTrue("models already there: nothing to download", resume(ready = true))
    }

    @Test fun neverStartsOverOtherWork() {
        assertFalse(resume(ready = true, share = true))
        assertFalse(resume(ready = true, tried = true))
        assertFalse(resume(ready = true, busy = true))
        assertFalse(resume(ready = true, active = true))
    }

    @Test fun aRecordingOrARunIsBusyButWatchingTheQueueIsNot() {
        fun busy(recording: Boolean = false, job: Boolean = false, asked: Boolean = false, running: Boolean = false, queue: Boolean = false) =
            RecoveryGuard.busy(recording, job, asked, running, queue)
        assertFalse(busy())
        assertTrue(busy(recording = true))
        assertTrue(busy(job = true))
        assertTrue("record shortcut on a cold start", busy(asked = true))
        assertTrue(busy(running = true))
        assertFalse(busy(running = true, queue = true))
    }
}
