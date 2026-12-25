package studio.primeminutes.ui

import android.app.Activity
import android.provider.Settings
import android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
import android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import studio.primeminutes.core.power.PowerState
import studio.primeminutes.service.RunRegistry.CaptureStop
import studio.primeminutes.service.RunRegistry.Jobs

@RunWith(RobolectricTestRunner::class)
class ProcessingScreenHoldTest {
    private val charging = PowerState(batteryPct = 50, charging = true)
    private val activity = Robolectric.buildActivity(Activity::class.java).setup()
    private val window = activity.get().window
    private var clock = 0L
    private val hold = ProcessingScreenHold(window, focused = { true }) { clock }
    private val brightness get() = window.attributes.screenBrightness

    @After fun close() = activity.close()

    @Test fun `on while processing, in front, on the charger`() =
        assertTrue(ProcessingScreenHold.holds(processing = true, inFront = true, charging))

    @Test fun `off when nothing is processed`() =
        assertFalse(ProcessingScreenHold.holds(processing = false, inFront = true, charging))

    @Test fun `off when the app is not in front`() =
        assertFalse(ProcessingScreenHold.holds(processing = true, inFront = false, charging))

    @Test fun `off when unplugged`() =
        assertFalse(ProcessingScreenHold.holds(processing = true, inFront = true, charging.copy(charging = false)))

    @Test fun `off when the phone is too hot`() {
        assertTrue(ProcessingScreenHold.holds(processing = true, inFront = true, charging.copy(thermalStatus = 2)))
        assertFalse(ProcessingScreenHold.holds(processing = true, inFront = true, charging.copy(thermalStatus = 3)))
    }

    @Test fun `an import, a queue item and a summary are processing`() {
        assertTrue(Jobs(pipelineActive = true).processing)
        assertTrue(Jobs(pipelineActive = true, queueDraining = true, queueItemId = "a").processing)
        assertTrue(Jobs(readerGen = 3).processing)
    }

    @Test fun `idle, or a queue waiting for its models, is not`() {
        assertFalse(Jobs().processing)
        assertFalse(Jobs(pipelineActive = true, queueDraining = true).processing)
    }

    @Test fun `a recording leaves the screen to the capture screen`() {
        val rec = Jobs(pipelineActive = true, recordingJobActive = true)
        assertFalse(rec.processing)
        assertFalse("live reader", rec.copy(recordingActive = true, readerGen = 1).processing)
        assertFalse("the microphone is still open", rec.copy(recordingActive = true, captureStop = CaptureStop(1, false)).processing)
        assertTrue("stopped, its backlog is transcribed", rec.copy(captureStop = CaptureStop(1, false)).processing)
        assertTrue("saved, the same job goes on with the queue", rec.copy(queueDraining = true, queueItemId = "a").processing)
    }

    @Test fun `dims after the delay, a touch restores the user's brightness`() {
        hold.apply(hold = true, dimAfterMs = 15_000)
        assertTrue(window.decorView.keepScreenOn)
        assertEquals(BRIGHTNESS_OVERRIDE_NONE, brightness)
        clock = 15_000
        hold.apply(hold = true, dimAfterMs = 15_000)
        assertEquals(BRIGHTNESS_OVERRIDE_OFF, brightness)
        hold.touched()
        assertEquals(BRIGHTNESS_OVERRIDE_NONE, brightness)
        hold.apply(hold = true, dimAfterMs = 15_000)
        assertEquals("the delay starts again", BRIGHTNESS_OVERRIDE_NONE, brightness)
        assertTrue(window.decorView.keepScreenOn)
    }

    @Test fun `released, the screen and its brightness are the user's again`() {
        clock = 15_000
        hold.apply(hold = true, dimAfterMs = 15_000)
        hold.apply(hold = false, dimAfterMs = 15_000)
        assertFalse(window.decorView.keepScreenOn)
        assertEquals(BRIGHTNESS_OVERRIDE_NONE, brightness)
    }

    @Test fun `the end of the processing releases the screen`() = runBlocking {
        val job = launch(start = CoroutineStart.UNDISPATCHED) { hold.run { charging } }
        val held = window.decorView.keepScreenOn
        job.cancelAndJoin()
        assertTrue(held)
        assertFalse(window.decorView.keepScreenOn)
    }

    @Test fun `dims at the phone's own timeout, within a minute`() {
        assertEquals(15_000L, ProcessingScreenHold.dimAfterMs(15_000))
        assertEquals(60_000L, ProcessingScreenHold.dimAfterMs(30 * 60_000))
        assertEquals("no timeout is no reason to dim at once", listOf(60_000L, 60_000L), listOf(0, -1).map(ProcessingScreenHold::dimAfterMs))
    }

    @Test fun `the delay starts again once a dialog or the notification shade closes`() {
        hold.apply(hold = true, dimAfterMs = 15_000)
        clock = 60_000
        hold.apply(hold = false, dimAfterMs = 15_000)
        clock = 62_000
        hold.apply(hold = true, dimAfterMs = 15_000)
        assertEquals(BRIGHTNESS_OVERRIDE_NONE, brightness)
        clock = 75_000
        hold.apply(hold = true, dimAfterMs = 15_000)
        assertEquals(BRIGHTNESS_OVERRIDE_OFF, brightness)
    }

    @Test fun `while it runs, it follows the time, the focus and the charger by itself`() = runBlocking {
        Settings.System.putInt(activity.get().contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, 15_000)
        var front = true
        var power = charging
        val h = ProcessingScreenHold(window, focused = { front }) { clock }
        val job = launch(start = CoroutineStart.UNDISPATCHED) { h.run { power } }
        suspend fun until(cond: () -> Boolean) = withTimeout(10_000) { while (!cond()) delay(20) }
        assertEquals(BRIGHTNESS_OVERRIDE_NONE, brightness)
        clock = 15_000
        until { brightness == BRIGHTNESS_OVERRIDE_OFF }
        front = false
        until { brightness == BRIGHTNESS_OVERRIDE_NONE && !window.decorView.keepScreenOn }
        front = true
        until { window.decorView.keepScreenOn }
        assertEquals("not at once", BRIGHTNESS_OVERRIDE_NONE, brightness)
        power = charging.copy(charging = false)
        until { !window.decorView.keepScreenOn }
        job.cancelAndJoin()
    }
}
