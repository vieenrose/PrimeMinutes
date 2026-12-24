package studio.primeminutes.service

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.primeminutes.core.events.TranscriptEvent
import studio.primeminutes.core.library.Bookmarks
import studio.primeminutes.core.library.ProcessingQueue
import studio.primeminutes.core.library.SessionLibrary
import java.io.File

/** An import superseded by a new import goes back to the head of the processing queue. */
@RunWith(RobolectricTestRunner::class)
class SupersedeRequeueTest {
    private lateinit var ctx: Context
    private lateinit var scope: CoroutineScope

    @Before fun setUp() {
        ctx = stringlessContext(ApplicationProvider.getApplicationContext())
        SessionLibrary.root(ctx).deleteRecursively()
        ProcessingQueue.clear(ctx)
        RunRegistry.resetForTest()
        TranscriptionService.resumeRequested = false
        TranscriptionService.importResumeRequested = false
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
    @After fun tearDown() { scope.cancel(); ProcessingQueue.clear(ctx); SessionLibrary.root(ctx).deleteRecursively() }

    private fun importCopy(seconds: Double) =
        testWav(File(File(ctx.filesDir, "audio"), "shared_${System.nanoTime()}"), seconds)

    @Test fun enqueueFrontPutsTheItemFirstOnce() {
        ProcessingQueue.enqueue(ctx, listOf("b", "c", "a"))
        ProcessingQueue.enqueueFront(ctx, "a")
        assertEquals(listOf("a", "b", "c"), ProcessingQueue.ids(ctx))
    }

    @Test fun aFinishedOrDeletedEntryIsNotRequeued() {
        assertFalse(SupersedeRequeue.requeue(ctx, null))
        val e = SessionLibrary.promoteRecording(ctx, testWav(File(ctx.cacheDir, "c.wav"), 2.0), 2)!!
        e.dir.deleteRecursively()
        assertFalse("deleted meanwhile", SupersedeRequeue.requeue(ctx, e))
        assertTrue(ProcessingQueue.ids(ctx).isEmpty())
    }

    /** Superseded before it read anything: a copy joins the library, a library meeting is just requeued. */
    @Test fun anImportThatNeverReadItsSourceIsQueued() {
        val copy = importCopy(2.0)
        assertTrue(SupersedeRequeue.requeueUnread(ctx, Uri.fromFile(copy).toString()))
        assertFalse(copy.exists())
        val waiting = SessionLibrary.list(ctx).single()
        assertNotNull(SessionLibrary.importSource(waiting))
        assertTrue(SupersedeRequeue.requeueUnread(ctx, Uri.fromFile(SessionLibrary.importSource(waiting)!!).toString()))
        assertEquals("no second meeting", listOf(waiting.id), SessionLibrary.list(ctx).map { it.id })
        assertEquals(listOf(waiting.id), ProcessingQueue.ids(ctx))
        assertFalse("gone meanwhile", SupersedeRequeue.requeueUnread(ctx, Uri.fromFile(copy).toString()))
        assertFalse(SupersedeRequeue.requeueUnread(ctx, null))
    }

    /** A capture recovered after a kill that could not join the library, then superseded: still a recording, of its day. */
    @Test fun aRecoveredCaptureIsQueuedAsTheRecordingItIs() {
        val began = 1_760_000_000_000L
        val wav = testWav(File(File(ctx.filesDir, "audio"), "recording_$began.wav"), 3.0)
        Bookmarks.save(Bookmarks.sidecar(wav), listOf(1.5))
        assertTrue(SupersedeRequeue.requeueUnread(ctx, Uri.fromFile(wav).toString()))
        assertFalse(wav.exists())
        val e = SessionLibrary.list(ctx).single()
        assertEquals(began, e.captureStart)
        assertEquals(studio.primeminutes.core.library.Provenance.RECORDING, e.source?.kind)
        assertEquals(3, e.durationSec)
        assertEquals("its marks came along", listOf(1.5), Bookmarks.of(e.dir))
        assertTrue("its audio needs no decoding", e.wavFile.exists())
        assertEquals(listOf(e.id), ProcessingQueue.ids(ctx))
    }

    /**
     * Field bug (A53, 2026-10-30): import B while import A transcribes → A was banked "not processed"
     * and never resumed. Superseded (cancelled without a Stop), A's entry is now the run's
     * [ImportPipeline.unfinished] and goes back to the head of the queue, ahead of what was queued.
     */
    @Test fun aSupersededImportIsRequeuedAtTheHead() = runBlocking {
        ProcessingQueue.enqueue(ctx, listOf("older"))
        val host = FakePipelineHost(ctx, scope, ScriptedEngine(blockDelayMs = 30), durationSec = 6.0)
        val p = ImportPipeline(host)
        val src = importCopy(6.0)
        val a = scope.async(RunGen(3)) { p.run(Uri.fromFile(src).toString()) }
        withTimeout(20_000) { while (host.of<TranscriptEvent.UtteranceSnapshot>().size < 3) delay(10) }
        a.cancel()   // superseded by the new import: no ACTION_STOP bank
        withTimeout(20_000) { runCatching { a.await() } }
        val banked = SessionLibrary.list(ctx).single()
        assertEquals(banked.id, p.unfinished?.id)
        assertTrue(SupersedeRequeue.requeue(ctx, p.unfinished))
        assertEquals(listOf(banked.id, "older"), ProcessingQueue.ids(ctx))
    }

    @Test fun aFinishedImportLeavesNoImportCopy() = runBlocking {
        val host = FakePipelineHost(ctx, scope, ScriptedEngine(), durationSec = 3.0)
        val p = ImportPipeline(host)
        val src = importCopy(3.0)
        val a = scope.async(RunGen(3)) { p.run(Uri.fromFile(src).toString()) }
        val task = withTimeout(20_000) {
            while (host.reader.readTasks.firstOrNull()?.final?.isCompleted != true) delay(20)
            host.reader.readTasks.single()
        }
        task.result.complete(ReaderWorker.SummaryResult("Title", "Summary"))
        assertNotNull(withTimeout(20_000) { a.await() })
        assertFalse("the import copy is gone once the meeting is banked", src.exists())
        assertTrue(SessionLibrary.list(ctx).single().wavFile.exists())
    }
}
