package studio.primeminutes.service

import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import studio.primeminutes.core.library.ProcessingQueue
import studio.primeminutes.core.models.DownloadPlan
import studio.primeminutes.core.models.LlmRegistry
import studio.primeminutes.core.models.ModelPrefetch
import studio.primeminutes.core.models.wifiWithConsent

/** The real service around the queue: a refused startForeground, a start asked for while a run ends, a Stop. */
@RunWith(RobolectricTestRunner::class)
class QueueServiceStartTest {
    private lateinit var ctx: Context
    private lateinit var c: ServiceController<TranscriptionService>
    private val service get() = c.get()

    @Before fun setUp() = runBlocking {
        ctx = stringlessContext(ApplicationProvider.getApplicationContext())
        RunRegistry.resetForTest()
        ProcessingQueue.clear(ctx)
        ModelPrefetch.resetForTest()
        ModelPrefetch.startQueue = { _, _ -> }
        ModelPrefetch.askStep = { _, _ -> }
        c = Robolectric.buildService(TranscriptionService::class.java)
        ContextWrapper::class.java.getDeclaredField("mBase").apply { isAccessible = true }.set(service, ctx)
        c.create()
        Unit
    }
    @After fun tearDown() = runBlocking {
        c.destroy()
        QueueStarter.startService = QueueStarter.defaultStartService
        ModelPrefetch.resetForTest()
        ModelPrefetch.setConsent(ctx, DownloadPlan.Consent.UNSET)
        ProcessingQueue.clear(ctx)
        RunRegistry.resetForTest()
    }

    private fun queueStart(modelsIn: Boolean = false) = Intent(ctx, TranscriptionService::class.java)
        .setAction(TranscriptionService.ACTION_PROCESS_QUEUE)
        .putExtra(TranscriptionService.EXTRA_ONLY_IF_IDLE, true)
        .putExtra(TranscriptionService.EXTRA_MODELS_IN, modelsIn)
    private fun field(name: String) = TranscriptionService::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun until(what: String, done: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!done()) {
            assertTrue("timed out: $what", System.currentTimeMillis() < end)
            shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10)
        }
    }
    private fun wakeLockHeld() = org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock()?.isHeld == true

    @Test fun aRefusedForegroundLeavesTheMeetingQueuedAndSaysSo() {
        ProcessingQueue.enqueue(ctx, listOf("a"))
        shadowOf(service).setThrowInStartForeground(IllegalStateException("Time limit already exhausted"))
        service.onStartCommand(queueStart(modelsIn = true), 0, 1)
        assertNull(field("pipelineJob").get(service))
        assertFalse(RunRegistry.pipelineActive); assertFalse(RunRegistry.queueDraining)
        assertEquals(listOf("a"), ProcessingQueue.ids(ctx))
        assertNotNull(shadowOf(ctx.getSystemService(NotificationManager::class.java)).getNotification(4211))
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertFalse(wakeLockHeld())
    }

    @Test fun aRefusedRecordingDoesNotLeaveTheServiceAsAMicrophoneOne() {
        shadowOf(service).setThrowInStartForeground(SecurityException("microphone"))
        service.onStartCommand(Intent(ctx, TranscriptionService::class.java).setAction(TranscriptionService.ACTION_RECORD), 0, 1)
        assertEquals(false, field("notifRecording").get(service))
        assertFalse(RunRegistry.pipelineActive); assertFalse(RunRegistry.recordingJobActive)
    }

    @Test fun aRunThatEndsHandsTheMicrophoneBack() {
        // The drain ends at once (empty queue); the flag is what a recording cut short left.
        service.onStartCommand(queueStart(), 0, 1)
        field("notifRecording").set(service, true)
        until("the drain ends") { !RunRegistry.pipelineActive }
        assertEquals(false, field("notifRecording").get(service))
    }

    /** A drain that waits for the download, then ends with the meeting still queued. */
    private fun drainThatWaits() {
        wifiWithConsent(ctx)
        ModelPrefetch.speechFetch = { _, _, _, _ -> awaitCancellation() }
        ModelPrefetch.start(ctx, DownloadPlan.Pending(100L, 0L), 480, LlmRegistry.byId("prime6-v2-rc2"))
        ProcessingQueue.enqueue(ctx, listOf("a"))   // no such meeting: a drain that goes on drops it
        QueueStarter.startService = { _, i -> service.onStartCommand(i, 0, 2) }
        QueueStarter.start(ctx, modelsIn = false)
        assertTrue(RunRegistry.queueDraining)
        Thread.sleep(300)
        assertEquals(listOf("a"), ProcessingQueue.ids(ctx))
    }

    @Test fun aStartAskedForWhileTheDrainEndsIsNotLost() {
        drainThatWaits()
        QueueStarter.start(ctx, modelsIn = true)
        ModelPrefetch.cancel()   // the wait ends without the models: that drain gives up
        until("a second drain takes the queue") { ProcessingQueue.size(ctx) == 0 }
        until("and ends") { !RunRegistry.pipelineActive }
    }

    @Test fun aStopOnTheQueueWinsOverAStartAskedFor() {
        drainThatWaits()
        QueueStarter.start(ctx, modelsIn = true)
        service.onStartCommand(Intent(ctx, TranscriptionService::class.java).setAction(TranscriptionService.ACTION_STOP), 0, 3)
        until("the drain ends") { !RunRegistry.pipelineActive }
        QueueStarter.start(ctx, modelsIn = true)
        service.onStartCommand(queueStart(modelsIn = true), 0, 4)   // one already on its way
        repeat(30) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
        assertFalse(RunRegistry.pipelineActive)
        assertEquals(listOf("a"), ProcessingQueue.ids(ctx))
        // "Process now" lifts it.
        service.onStartCommand(Intent(ctx, TranscriptionService::class.java).setAction(TranscriptionService.ACTION_PROCESS_QUEUE), 0, 5)
        assertFalse(RunRegistry.queueStopped)
        assertTrue(RunRegistry.queueDraining)
    }

    /** Android 15's dataSync budget runs out during the wait. */
    @Test fun aTimeoutDuringTheWaitEndsCleanlyAndKeepsTheMeeting() {
        drainThatWaits()
        QueueStarter.start(ctx, modelsIn = false)
        service.onTimeout(1, 1)
        repeat(30) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
        assertFalse(RunRegistry.pipelineActive); assertFalse(RunRegistry.queueDraining)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertEquals(listOf("a"), ProcessingQueue.ids(ctx))
    }
}
