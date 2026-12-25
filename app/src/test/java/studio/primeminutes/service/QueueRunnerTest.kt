package studio.primeminutes.service

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.primeminutes.core.config.ConfigStore
import studio.primeminutes.core.config.TranscriptionConfig
import studio.primeminutes.core.events.TranscriptEvent
import studio.primeminutes.core.library.ProcessingQueue
import studio.primeminutes.core.library.SessionLibrary
import studio.primeminutes.core.models.DownloadFailure
import studio.primeminutes.core.models.DownloadFailureReason
import studio.primeminutes.core.models.DownloadPlan
import studio.primeminutes.core.models.LlmRegistry
import studio.primeminutes.core.models.ModelManager
import studio.primeminutes.core.models.ModelPrefetch
import java.io.File
import java.util.Collections

/**
 * The queue drain over library captures: pass 1 through the real [ImportPipeline] (scripted engine),
 * pass 2 through an inert reader whose "worker" is played by the test (it saves and dequeues each
 * task the way [ReaderWorker]'s readDone does).
 */
@RunWith(RobolectricTestRunner::class)
class QueueRunnerTest {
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

    private var n = 0
    /** A RECORDED library capture, as "Next talk" leaves it. */
    private fun capture(seconds: Double): SessionLibrary.Entry =
        SessionLibrary.promoteRecording(ctx, testWav(File(ctx.cacheDir, "cap_${n++}.wav"), seconds), seconds.toInt())!!

    private fun host(blockDelayMs: Long = 0) =
        FakePipelineHost(ctx, scope, durationSec = 2.0, nextEngine = { ScriptedEngine(blockDelayMs = blockDelayMs) })

    private fun drain(host: FakePipelineHost) =
        scope.async(RunGen(TranscriptionService.QUEUE_GEN)) { QueueRunner(host, ImportPipeline(host)).run() }

    /** Plays the AI notes worker: reads tasks in order, saves (here: clears the sidecar) and dequeues. */
    private class Worker(val read: MutableList<String>, val completesAtFirstRead: IntArray, val job: Job)
    private fun worker(host: FakePipelineHost): Worker {
        val read = Collections.synchronizedList(ArrayList<String>())
        val atFirst = intArrayOf(-1)
        val job = scope.launch {
            while (isActive) {
                val t = synchronized(host.reader.readLock) { host.reader.readTasks.firstOrNull() }
                if (t == null) { delay(10); continue }
                val e = t.entry!!
                assertEquals(TranscriptionService.QUEUE_GEN, t.gen)
                assertTrue("pass 2 gets the whole transcript", t.final.isCompleted && t.final.getCompleted().isNotEmpty())
                if (read.isEmpty()) atFirst[0] = host.of<TranscriptEvent.Complete>().size
                read += e.id
                SessionLibrary.clearPendingTranscript(e)
                ProcessingQueue.remove(ctx, e.id)
                synchronized(host.reader.readLock) { host.reader.readTasks.remove(t) }
                t.result.complete(ReaderWorker.SummaryResult("Title ${e.id}", "Summary"))
            }
        }
        return Worker(read, atFirst, job)
    }

    /** The drain ends with a QUEUE_GEN nudge so the Studio row's "Processing" chip clears. */
    private fun assertDrainNudged() {
        val snap = RunRegistry.attach()
        assertNull(snap.queueItemId)
        assertEquals(listOf<TranscriptEvent>(TranscriptEvent.Progress(0f, reset = true)), snap.queue)
    }

    @Test fun everyItemIsTranscribedBeforeAnyIsReadInQueueOrder() = runBlocking {
        val items = (0 until 3).map { capture(2.0) }
        ProcessingQueue.enqueue(ctx, items.map { it.id })
        val host = host()
        val w = worker(host)
        withTimeout(30_000) { drain(host).await() }
        w.job.cancel()
        assertEquals(items.map { it.id }, w.read)
        assertEquals("pass 1 ran over every item before pass 2 read the first", 3, w.completesAtFirstRead[0])
        assertEquals(3, host.enginesCreated)
        assertTrue(ProcessingQueue.ids(ctx).isEmpty())
        assertTrue(host.failedItems.isEmpty())
        assertDrainNudged()
    }

    /** An import that holds its source only is decoded into its own meeting, which then needs that source no more. */
    @Test fun aDrainTurnsAnImportsSourceIntoItsRecording() = runBlocking {
        val item = SessionLibrary.promoteImport(ctx, testWav(File(ctx.cacheDir, "src_${n++}.wav"), 2.0), null)!!
        assertTrue(SessionLibrary.byId(ctx, item.id)!!.sourceOnly)
        ProcessingQueue.enqueue(ctx, listOf(item.id))
        val host = host()
        val w = worker(host)
        withTimeout(30_000) { drain(host).await() }
        w.job.cancel()
        val e = SessionLibrary.list(ctx).single()
        assertEquals(item.id, e.id)
        assertTrue(e.wavFile.exists())
        assertNull(SessionLibrary.importSource(e))
        assertEquals(2, e.durationSec)
        assertTrue(ProcessingQueue.ids(ctx).isEmpty() && host.failedItems.isEmpty())
    }

    /** An import shared while an item is transcribed has its copy in the same folder as the item's decoded audio:
     *  the item clears only the latter. */
    @Test fun anImportThatArrivesDuringAnItemKeepsItsCopy() = runBlocking {
        val audio = File(ctx.filesDir, "audio").apply { deleteRecursively(); mkdirs() }
        // Its source only: the item decodes it into audio/, then moves it into the entry.
        val item = SessionLibrary.promoteImport(ctx, testWav(File(ctx.cacheDir, "src_${n++}.wav"), 2.0), "M")!!
        ProcessingQueue.enqueue(ctx, listOf(item.id))
        val copy = File(audio, "shared_1")
        val own = Collections.synchronizedList(ArrayList<String>())
        val host = host()
        host.onEvent = { e ->
            if (e is TranscriptEvent.UtteranceSnapshot && own.isEmpty()) {
                own += audio.list()!!.filter { it.startsWith("decoded_") }
                testWav(copy, 2.0)
                testWav(File(audio, "decoded_1.wav"), 0.1)   // a work file this item leaves
            }
        }
        val w = worker(host)
        withTimeout(30_000) { drain(host).await() }
        assertEquals(listOf(item.id), w.read.toList())
        assertEquals("the item decoded into the folder", 1, own.size)
        assertEquals("only the import is left", listOf(copy.name), audio.list()!!.toList())
        // And it is still a source the queue can process.
        assertTrue(SupersedeRequeue.requeueUnread(ctx, android.net.Uri.fromFile(copy).toString()))
        withTimeout(30_000) { drain(host).await() }
        w.job.cancel()
        assertEquals(2, w.read.size)
        assertTrue(host.failedItems.isEmpty()); assertTrue(audio.list()!!.isEmpty())
    }

    @Test fun theDrainWaitsForThePrefetchInsteadOfFetchingTheSameModels() = runBlocking {
        val item = capture(2.0)
        ProcessingQueue.enqueue(ctx, listOf(item.id))
        val go = kotlinx.coroutines.CompletableDeferred<Unit>()
        ModelPrefetch.resetForTest()
        try {
            ModelPrefetch.startQueue = { _, _ -> }
            ModelPrefetch.askStep = { _, _ -> }
            ModelPrefetch.speechFetch = { _, _, _, _ -> go.await() }
            ModelPrefetch.start(ctx, DownloadPlan.Pending(100L, 0L), 480, LlmRegistry.byId("prime6-v2-rc2"))
            val host = host()
            val w = worker(host)
            val run = drain(host)
            delay(1_500)
            assertEquals("nothing runs before the models are in", 0, host.enginesCreated)
            assertTrue(run.isActive)
            go.complete(Unit)
            withTimeout(20_000) { run.await() }
            w.job.cancel()
            assertEquals(listOf(item.id), w.read)
        } finally { ModelPrefetch.resetForTest() }
    }

    private fun phoneWith(gib: Double) = org.robolectric.Shadows.shadowOf(ctx.getSystemService(android.app.ActivityManager::class.java))
        .setMemoryInfo(android.app.ActivityManager.MemoryInfo().apply { totalMem = (gib * (1L shl 30)).toLong() })

    /** One queued meeting, transcribed; [duringAsr] is what the prefetch does meanwhile. */
    private fun drainWhile(duringAsr: () -> Unit): Pair<SessionLibrary.Entry, List<String>> = runBlocking {
        val item = capture(2.0)
        ProcessingQueue.enqueue(ctx, listOf(item.id))
        ModelPrefetch.resetForTest()
        try {
            ModelPrefetch.startQueue = { _, _ -> }
            ModelPrefetch.askStep = { _, _ -> }
            val host = host()
            host.onEnsureModels = duringAsr
            val w = worker(host)
            withTimeout(20_000) { drain(host).await() }
            w.job.cancel()
            item to w.read.toList()
        } finally { ModelPrefetch.resetForTest() }
    }

    /** Below the RAM gate there is no reader: pass 2 (which saves the transcript) waits for no download. */
    @Test fun aPhoneWithoutTheSummarizerWaitsForNoReader() {
        phoneWith(4.0)
        val (item, read) = drainWhile {
            ModelPrefetch.speechFetch = { _, _, _, _ -> kotlinx.coroutines.awaitCancellation() }
            ModelPrefetch.start(ctx, DownloadPlan.Pending(100L, 0L), 480, LlmRegistry.byId("prime6-v2-rc2"))
        }
        assertEquals(listOf(item.id), read)
    }

    /** Pass 1 can last hours: what was chosen meanwhile counts for the notes, even with no download to wait for. */
    @Test fun settingsChangedDuringPassOneCountWithoutAnyWait() {
        phoneWith(4.0)
        val before = ConfigStore.load(ctx)
        try {
            val (item, read) = drainWhile { ConfigStore.save(ctx, before.copy(speakerDelaySec = 27)) }
            assertEquals(listOf(item.id), read)
            assertEquals(27, TranscriptionConfig.Holder.config.speakerDelaySec)
        } finally { ConfigStore.save(ctx, before) }
    }

    /** Only the speech model could be had: the transcript is kept, the meeting waits for its notes. */
    @Test fun aReaderThatIsGoneKeepsTheTranscriptAndTheMeetingQueued() {
        phoneWith(8.0)
        val (item, read) = drainWhile {
            ModelPrefetch.readerFetch = { _, _, _, _ -> throw ModelManager.ModelNotFound("gone") }
            runBlocking { ModelPrefetch.start(ctx, DownloadPlan.Pending(0L, 100L), ConfigStore.load(ctx).asrLatencyMs, LlmRegistry.byId("prime6-v2-rc2"))!!.join() }
        }
        assertTrue("no second download by the queue", read.isEmpty())
        assertEquals(listOf(item.id), ProcessingQueue.ids(ctx))
        assertNotNull(SessionLibrary.peekPendingTranscript(item))
    }

    @Test fun settingsChangedDuringTheWaitCountAndTheNoticeGoes() = runBlocking {
        val item = capture(2.0)
        ProcessingQueue.enqueue(ctx, listOf(item.id))
        val before = ConfigStore.load(ctx)
        val go = kotlinx.coroutines.CompletableDeferred<Unit>()
        QueueStarter.refused(ctx, modelsIn = true)
        val shade = org.robolectric.Shadows.shadowOf(ctx.getSystemService(android.app.NotificationManager::class.java))
        assertNotNull(shade.getNotification(4211))
        ModelPrefetch.resetForTest()
        try {
            ModelPrefetch.startQueue = { _, _ -> }
            ModelPrefetch.askStep = { _, _ -> }
            ModelPrefetch.speechFetch = { _, _, _, _ -> go.await() }
            ModelPrefetch.start(ctx, DownloadPlan.Pending(100L, 0L), 480, LlmRegistry.byId("prime6-v2-rc2"))
            val host = host()
            val w = worker(host)
            val run = drain(host)
            delay(500)
            assertNull(shade.getNotification(4211))
            ConfigStore.save(ctx, before.copy(speakerDelaySec = 27))
            go.complete(Unit)
            withTimeout(20_000) { run.await() }
            w.job.cancel()
            assertEquals(27, TranscriptionConfig.Holder.config.speakerDelaySec)
        } finally { ModelPrefetch.resetForTest(); ConfigStore.save(ctx, before) }
    }

    @Test fun aFailedItemIsDroppedAndTheQueueGoesOn() = runBlocking {
        val items = (0 until 3).map { capture(2.0) }
        ProcessingQueue.enqueue(ctx, items.map { it.id })
        val host = host()
        var runs = 0
        host.onEnsureModels = { if (++runs == 2) throw IllegalStateException("corrupt model") }
        val w = worker(host)
        withTimeout(30_000) { drain(host).await() }
        w.job.cancel()
        assertEquals(listOf(items[0].id, items[2].id), w.read)
        assertEquals(listOf(SessionLibrary.defaultTitle(ctx, items[1].createdAt)), host.failedItems)
        assertTrue(ProcessingQueue.ids(ctx).isEmpty())
        // Its capture stays in the library, RECORDED, for a manual retry.
        assertEquals(SessionLibrary.Status.RECORDED, SessionLibrary.byId(ctx, items[1].id)!!.status)
        assertDrainNudged()
    }

    @Test fun stopMidQueueKeepsEveryItemQueued() = runBlocking {
        val items = (0 until 2).map { capture(4.0) }
        ProcessingQueue.enqueue(ctx, items.map { it.id })
        val host = host(blockDelayMs = 20)
        val run = drain(host)
        withTimeout(20_000) {
            while (RunRegistry.currentQueueItemId == null || host.of<TranscriptEvent.UtteranceSnapshot>().size < 2) delay(10)
        }
        assertEquals(items[0].id, RunRegistry.currentQueueItemId)
        run.cancelAndJoin()
        assertEquals("a cancelled drain dequeues nothing", items.map { it.id }, ProcessingQueue.ids(ctx))
        assertNull(SessionLibrary.loadPendingTranscript(items[0], FakePipelineHost.FP))
        assertTrue(host.failedItems.isEmpty())
        assertTrue(host.reader.readTasks.isEmpty())
        assertDrainNudged()
        // The next drain picks them all up.
        val host2 = host()
        val w = worker(host2)
        withTimeout(30_000) { drain(host2).await() }
        w.job.cancel()
        assertEquals(items.map { it.id }, w.read)
        assertTrue(ProcessingQueue.ids(ctx).isEmpty())
    }

    @Test fun aPersistedQueueResumesAfterAKill() = runBlocking {
        val a = capture(2.0)
        val b = capture(2.0)
        // Killed between the passes for a: its transcript is in the sidecar, the queue file is on disk.
        val kept = listOf(TranscriptEvent.Utterance(0, "kept", 0.0, 1.0, 0))
        SessionLibrary.savePendingTranscript(a, kept, FakePipelineHost.FP)
        File(ctx.filesDir, "process_queue.json").writeText("""{"ids":["gone","${a.id}","${b.id}"]}""")
        val host = host()
        val w = worker(host)
        withTimeout(30_000) { drain(host).await() }
        w.job.cancel()
        assertEquals(listOf(a.id, b.id), w.read)
        assertEquals("a's ASR is not redone", 1, host.enginesCreated)
        assertTrue(ProcessingQueue.ids(ctx).isEmpty())
        assertNotNull(SessionLibrary.byId(ctx, a.id))
        assertDrainNudged()
    }

    /** A new process finds the queue on disk, with meetings left in every state a run can leave them in. */
    @Test fun aColdStartTakesEveryMeetingAsItWasLeft() = runBlocking {
        fun copy() = testWav(File(File(ctx.filesDir, "audio"), "shared_${n++}"), 4.0)
        val source = SessionLibrary.promoteImport(ctx, copy(), "source only")!!
        val partial = capture(2.0).also { SessionLibrary.keepImportSource(it, copy()) }
        val whole = capture(4.0)
        val nothing = capture(2.0).also { it.wavFile.delete() }
        val all = listOf(source, partial, nothing, whole)
        File(ctx.filesDir, "process_queue.json").writeText(all.joinToString(",", """{"ids":[""", "]}") { "\"${it.id}\"" })
        val host = host()
        val w = worker(host)
        withTimeout(30_000) { drain(host).await() }
        w.job.cancel()
        assertEquals("nothing to read: dropped", listOf(source.id, partial.id, whole.id), w.read)
        assertTrue(ProcessingQueue.ids(ctx).isEmpty())
        assertEquals("no meeting more or less", all.map { it.id }.toSet(), SessionLibrary.list(ctx).map { it.id }.toSet())
        for (e in listOf(source, partial, whole)) {
            assertEquals("the whole audio", 4.0, (e.wavFile.length() - 44) / 32_000.0, 0.01)
            assertNull(SessionLibrary.importSource(e))
        }
    }

    /** A pass 2 whose first read fails with [error], handled the way [ReaderWorker]'s loop does it. */
    private fun drainWithFailingRead(error: Throwable): Pair<List<SessionLibrary.Entry>, List<String>> = runBlocking {
        val items = (0 until 2).map { capture(2.0) }
        ProcessingQueue.enqueue(ctx, items.map { it.id })
        val host = host()
        val read = Collections.synchronizedList(ArrayList<String>())
        val job = scope.launch {
            while (isActive) {
                val t = synchronized(host.reader.readLock) { host.reader.readTasks.firstOrNull() }
                if (t == null) { delay(10); continue }
                read += t.entry!!.id
                host.reader.readFailed(t, error)
                synchronized(host.reader.readLock) { host.reader.readTasks.remove(t) }
                t.result.completeExceptionally(error)
            }
        }
        withTimeout(30_000) { drain(host).await() }
        job.cancel()
        items to read.toList()
    }

    private fun assertMeetingsWaitForTheModel(error: Throwable) {
        val (items, read) = drainWithFailingRead(error)
        assertEquals("pass 2 stops at the first read", listOf(items[0].id), read)
        assertEquals(items.map { it.id }, ProcessingQueue.ids(ctx))
        for (e in items) assertNotNull("the transcript is kept for the retry", SessionLibrary.peekPendingTranscript(e))
        assertDrainNudged()
    }

    @Test fun aFullDiskInPass2KeepsTheMeetingsQueued() =
        assertMeetingsWaitForTheModel(ModelManager.InsufficientStorage(2_000_000_000L, 1_000L, "summary model"))

    @Test fun aFailedModelDownloadInPass2KeepsTheMeetingsQueued() = assertMeetingsWaitForTheModel(
        ModelManager.DownloadFailed(DownloadFailure(DownloadFailureReason.NETWORK), "no network", java.io.IOException("reset")))

    @Test fun aReadThatFailsOnItsOwnIsStillDropped() {
        val (items, read) = drainWithFailingRead(IllegalStateException("engine"))
        assertEquals(items.map { it.id }, read)
        assertTrue(ProcessingQueue.ids(ctx).isEmpty())
    }

    /** The model takes seconds to let go of a stopped reading, which stays listed until then: a new run over the same
     *  meeting waits for a reading of its own, not for the stopped one. */
    @Test fun aDrainStartedWhileTheStoppedReadingUnwindsReadsTheMeeting() = runBlocking {
        val item = capture(2.0)
        ProcessingQueue.enqueue(ctx, listOf(item.id))
        val host = host()
        val stopped = host.reader.ReadTask(TranscriptionService.QUEUE_GEN, null, withTitle = true, entry = item)
        host.reader.submitRead(stopped)
        host.reader.readCurrent = stopped
        host.reader.abortQueueRead()
        val run = drain(host)
        withTimeout(20_000) { while (run.isActive && host.reader.readTasks.size < 2) delay(10) }
        assertTrue("the new run waits for its own reading", run.isActive)
        synchronized(host.reader.readLock) { host.reader.readCurrent = null; host.reader.readTasks.remove(stopped) }
        val w = worker(host)
        withTimeout(20_000) { run.await() }
        w.job.cancel()
        assertEquals(listOf(item.id), w.read.toList())
        assertTrue(ProcessingQueue.ids(ctx).isEmpty())
    }

    /** One reading per meeting while it is live. */
    @Test fun aMeetingAlreadyWaitingToBeReadIsNotReadTwice() {
        val item = capture(2.0)
        val reader = host().reader
        fun task() = reader.ReadTask(TranscriptionService.QUEUE_GEN, null, withTitle = true, entry = item)
        val first = reader.submitRead(task())
        org.junit.Assert.assertSame(first, reader.submitRead(task()))
        assertEquals(listOf(first), reader.readTasks.toList())
    }
}
