package studio.primeminutes.service

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import studio.primeminutes.core.library.ProcessingQueue

/** Starting the queue without the UI: when it asks, what it says when Android refuses, never twice. */
@RunWith(RobolectricTestRunner::class)
class QueueStarterTest {
    private lateinit var ctx: Context
    private val started = ArrayList<Intent>()

    @Before fun setUp() {
        ctx = stringlessContext(ApplicationProvider.getApplicationContext())
        RunRegistry.resetForTest()
        ProcessingQueue.clear(ctx)
        QueueStarter.startService = { _, i -> started += i }
    }
    @After fun tearDown() {
        QueueStarter.startService = QueueStarter.defaultStartService
        ProcessingQueue.clear(ctx)
        RunRegistry.resetForTest()
    }

    private fun notices() = shadowOf(ctx.getSystemService(NotificationManager::class.java)).allNotifications.size

    @Test fun aWaitingMeetingStartsTheDrain() {
        ProcessingQueue.enqueue(ctx, listOf("a"))
        QueueStarter.start(ctx, modelsIn = true)
        assertEquals(TranscriptionService.ACTION_PROCESS_QUEUE, started.single().action)
        assertTrue(started.single().getBooleanExtra(TranscriptionService.EXTRA_ONLY_IF_IDLE, false))
        assertEquals(0, notices())
    }

    @Test fun nothingStartsWithAnEmptyQueueOrBesideARun() {
        QueueStarter.start(ctx, modelsIn = true)
        ProcessingQueue.enqueue(ctx, listOf("a"))
        RunRegistry.runStarting(recording = true, queue = false)
        RunRegistry.pipelineStarted(RunRegistry.Run(RunRegistry.Kind.RECORDING, 3, null, 1L))
        QueueStarter.start(ctx, modelsIn = true)
        assertTrue(started.isEmpty())
    }

    @Test fun aRefusedStartAsksToOpenTheAppOnlyOnceTheModelsAreIn() {
        ProcessingQueue.enqueue(ctx, listOf("a"))
        QueueStarter.startService = { _, _ -> throw IllegalStateException("startForegroundService() not allowed") }
        QueueStarter.start(ctx, modelsIn = false)
        assertEquals(0, notices())
        QueueStarter.start(ctx, modelsIn = true)
        assertEquals(1, notices())
        QueueStarter.clearNotice(ctx)
        assertEquals(0, notices())
        QueueStarter.startService = { _, _ -> throw SecurityException("no") }
        QueueStarter.start(ctx, modelsIn = true)
        assertEquals(1, notices())
    }

    @Test fun aStartAskedForBesideARunIsKeptForItsTeardown() {
        ProcessingQueue.enqueue(ctx, listOf("a"))
        RunRegistry.runStarting(recording = false, queue = true)
        RunRegistry.pipelineStarted(RunRegistry.Run(RunRegistry.Kind.QUEUE, TranscriptionService.QUEUE_GEN, null, 1L))
        QueueStarter.start(ctx, modelsIn = true)
        assertTrue(started.isEmpty())
        QueueStarter.start(ctx, modelsIn = false)
        assertEquals("still \"the models are in\"", RunRegistry.QueueWanted.MODELS_IN, RunRegistry.takeQueueWanted())
        assertEquals(RunRegistry.QueueWanted.NO, RunRegistry.takeQueueWanted())
    }

    /** A request that no teardown took (its run ended first) rides on the next start. */
    @Test fun aRememberedModelsInRidesOnTheNextStart() {
        ProcessingQueue.enqueue(ctx, listOf("a"))
        RunRegistry.wantQueue(modelsIn = true)
        QueueStarter.start(ctx, modelsIn = false)
        assertTrue(started.single().getBooleanExtra(TranscriptionService.EXTRA_MODELS_IN, false))
    }

    @Test fun modelsArrivingDoNotRestartAQueueTheUserStopped() {
        ProcessingQueue.enqueue(ctx, listOf("a"))
        RunRegistry.queueStopped = true
        QueueStarter.start(ctx, modelsIn = true)
        assertTrue(started.isEmpty())
    }

    /** The app reopened (or an import begun) between the check above and the service's main thread. */
    @Test fun theServiceIgnoresTheStartWhileAnImportRuns() {
        val c = Robolectric.buildService(TranscriptionService::class.java).create()
        val field = TranscriptionService::class.java.getDeclaredField("pipelineJob").apply { isAccessible = true }
        val running = Job()
        field.set(c.get(), running)
        RunRegistry.runStarting(recording = false, queue = false)
        RunRegistry.pipelineStarted(RunRegistry.Run(RunRegistry.Kind.IMPORT, 5, "content://x/a.mp3", 1L))
        runCatching {   // no merged string resources here: the foreground notification may throw
            c.get().onStartCommand(Intent(ctx, TranscriptionService::class.java)
                .setAction(TranscriptionService.ACTION_PROCESS_QUEUE)
                .putExtra(TranscriptionService.EXTRA_ONLY_IF_IDLE, true), 0, 2)
        }
        assertSame(running, field.get(c.get()))
        assertTrue(running.isActive)
        assertEquals(RunRegistry.Kind.IMPORT, RunRegistry.jobs.value.pipeline?.kind)
        assertTrue(!RunRegistry.queueDraining)
    }
}
