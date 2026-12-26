package studio.primeminutes.service

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineStart
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import studio.primeminutes.core.events.TranscriptEvent
import studio.primeminutes.core.library.ProcessingQueue
import studio.primeminutes.core.library.SessionLibrary
import studio.primeminutes.core.models.ChatTemplate
import studio.primeminutes.core.models.LlmRegistry
import studio.primeminutes.core.reader.AgentEvent
import studio.primeminutes.core.reader.ReaderLlm
import studio.primeminutes.core.text.OpenCcConverter
import java.io.File
import java.lang.reflect.Modifier
import java.util.Collections

/** What the reader still does once its meeting was stopped, and what it says while a file is transcribed. */
@RunWith(RobolectricTestRunner::class)
class ReaderWorkerStopTest {
    private val ctx: Context by lazy { stringlessContext(RuntimeEnvironment.getApplication()) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Before fun clean() { SessionLibrary.root(ctx).deleteRecursively(); ProcessingQueue.clear(ctx) }
    @After fun stop() { scope.cancel(); clean(); forgetConverters() }

    /** The app's assets are not here, so the converters a reading asked for were built, and cached, without a
     *  dictionary: the next test in this process must build its own. */
    private fun forgetConverters() = OpenCcConverter::class.java.declaredFields
        .filter { Modifier.isStatic(it.modifiers) && Modifier.isVolatile(it.modifiers) }
        .also { assertTrue(it.isNotEmpty()) }
        .forEach { it.isAccessible = true; it.set(null, null) }

    /** A model that writes one short section, and runs [midReply] after its first pieces. */
    private class Llm(private val midReply: () -> Unit = {}) : ReaderLlm {
        override val template: ChatTemplate = LlmRegistry.byId(LlmRegistry.RC2_ID).template
        private var len = 0
        override fun tokenize(text: String, special: Boolean) = IntArray(text.length) { text[it].code }
        override fun append(tokens: IntArray): Int { len += tokens.size; return len }
        override fun generateContinue(maxTokens: Int, stop: String, temp: Float, onToken: (String) -> Unit): String {
            val reply = "## 專案進度 [0:10]\n\n" + "後端的介面已經完成，前端還需要時間聯調。\n\n".repeat(12)
            reply.chunked(7).forEachIndexed { i, p -> onToken(p); if (i == 3) midReply() }
            return reply + stop
        }
        override fun seqLength() = len
        override fun reset() { len = 0 }
    }

    private val talk = (0 until 6).map { TranscriptEvent.Utterance(it, "今天我們討論第${it}項的進度", it * 10.0, it * 10.0 + 9, it % 2) }

    private fun until(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 30_000
        while (!cond()) { assertTrue("timed out: $what", System.currentTimeMillis() < end); Thread.sleep(10) }
    }

    private fun worker(llm: Llm, onEvent: (TranscriptEvent) -> Unit = {}): ReaderWorker {
        val inert = inertReaderHost(ctx)
        return ReaderWorker(object : ReaderWorker.Host by inert {
            override val scope = this@ReaderWorkerStopTest.scope
            override suspend fun emitEvent(e: TranscriptEvent) = onEvent(e)
        }, llm)
    }

    /** The events of run [gen], as the screen receives them. */
    private fun eventsOf(gen: Int): MutableList<TranscriptEvent> {
        val seen = Collections.synchronizedList(ArrayList<TranscriptEvent>())
        scope.launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) { RunRegistry.events.collect { if (it.gen == gen) seen += it.event } }
        return seen
    }

    @Test fun aReadingStoppedAsItEndsIsNotSavedAndStaysQueued() {
        val wav = File(ctx.cacheDir, "decoded_1.wav").apply { writeBytes(ByteArray(44 + 32_000)) }
        val e = SessionLibrary.promoteRecording(ctx, wav, 1)!!
        ProcessingQueue.enqueue(ctx, listOf(e.id))
        var ended = false
        lateinit var task: ReaderWorker.ReadTask
        lateinit var w: ReaderWorker
        w = worker(Llm()) { if (it is TranscriptEvent.SummaryComplete) { ended = true; w.abortRead(task) } }
        task = w.ReadTask(TranscriptionService.QUEUE_GEN, null, true, e, fromRecording = false)
        task.complete(talk)
        w.submitRead(task)
        until("the reading ends") { ended && !w.readerBusy() }
        assertEquals(listOf(e.id), ProcessingQueue.ids(ctx))
        assertEquals(e.status, SessionLibrary.byId(ctx, e.id)!!.status)
    }

    @Test fun nothingIsSaidOfAReadingAfterItsStop() {
        val gen = 7001
        val seen = eventsOf(gen)
        var atStop = -1
        lateinit var task: ReaderWorker.ReadTask
        val w = worker(Llm { if (atStop < 0) { task.aborted = true; Thread.sleep(200); atStop = seen.size } })
        task = w.ReadTask(gen, null, true, fromRecording = false)
        task.complete(talk)
        w.submitRead(task)
        until("the reading ends") { atStop >= 0 && !w.readerBusy() }
        Thread.sleep(200)
        assertTrue("the reading had started", atStop > 0)
        assertEquals(emptyList<TranscriptEvent>(), seen.drop(atStop))
    }

    /** Stopped once the model is done, as its title goes out: no summary and no end follow. */
    @Test fun aReadingStoppedAtItsTitleSaysNothingMore() {
        val gen = 7004
        val seen = eventsOf(gen)
        val heard = Collections.synchronizedList(ArrayList<TranscriptEvent>())
        lateinit var task: ReaderWorker.ReadTask
        lateinit var w: ReaderWorker
        w = worker(Llm()) { heard += it; if (it is TranscriptEvent.TitleReady) w.abortRead(task) }
        task = w.ReadTask(gen, null, true, fromRecording = false)
        task.complete(talk)
        w.submitRead(task)
        until("the reading ends") { heard.any { it is TranscriptEvent.TitleReady } && !w.readerBusy() }
        Thread.sleep(200)
        assertTrue("${heard.last()}", heard.last() is TranscriptEvent.TitleReady)
        assertTrue(seen.toList().none { it is TranscriptEvent.Agent && (it.event as? AgentEvent.State)?.state == studio.primeminutes.core.reader.AgentState.DONE })
    }

    /** Stop comes from the main thread while the model writes on its own: whoever waits is released, nothing more is said. */
    @Test fun aStopFromAnotherThreadReleasesTheWaiterAndSilencesTheReading() {
        val gen = 7005
        val seen = eventsOf(gen)
        val writing = java.util.concurrent.CountDownLatch(1); val go = java.util.concurrent.CountDownLatch(1)
        val heard = Collections.synchronizedList(ArrayList<TranscriptEvent>())
        val w = worker(Llm { writing.countDown(); go.await() }) { heard += it }
        val task = w.ReadTask(gen, null, true, fromRecording = false)
        task.complete(talk)
        w.submitRead(task)
        assertTrue(writing.await(30, java.util.concurrent.TimeUnit.SECONDS))
        w.abortRead(task)
        assertTrue("released before the model lets go", task.result.isCancelled)
        Thread.sleep(200)
        val said = seen.size; val told = heard.size
        go.countDown()
        until("the reading ends") { !w.readerBusy() }
        Thread.sleep(200)
        assertEquals(emptyList<TranscriptEvent>(), seen.drop(said))
        assertEquals(emptyList<TranscriptEvent>(), heard.drop(told))
    }

    /** Stopped while its model downloads, or while the weight cache is built: the status line stays the Stop's. */
    @Test fun nothingIsSaidOfADownloadAfterItsStop() {
        val gen = 7006
        val said = Collections.synchronizedList(ArrayList<String>())
        val seen = eventsOf(gen)
        val inert = inertReaderHost(ctx)
        val w = ReaderWorker(object : ReaderWorker.Host by inert {
            override suspend fun emitDownloadStatus(text: String) { said += "status" }
            override fun reportDownload(gen: Int, key: String, msgRes: Int, frac: Float) { said += "$frac" }
            override fun dlEnd(key: String) { said += "end" }
            override fun downloadsDone(gen: Int) { said += "back to work" }
            override fun releaseDownloadLine() { said += "released" }
        })
        val spec = LlmRegistry.byId(LlmRegistry.RC2_ID)
        val cache = File(ctx.cacheDir, "weights.test").apply { delete() }
        fun task() = w.ReadTask(gen, null, true, fromRecording = false)
        kotlinx.coroutines.runBlocking(RunGen(gen)) {
            val t = task()
            w.fetchModel(t, spec, 10) { report -> report(0.1f); w.abortRead(t); report(0.2f) }
            assertEquals(listOf("status", "0.1", "end", "released"), said.toList())
            assertEquals(emptyList<TranscriptEvent>(), seen.toList())
            said.clear(); w.prepareWeights(t, spec, cache) {}
            assertEquals("already stopped", listOf("released"), said.toList())
            val u = task()
            said.clear(); w.prepareWeights(u, spec, cache) { w.abortRead(u) }
            assertEquals("stopped during the build", listOf("status", "released"), said.toList())
            // Not stopped: as before.
            said.clear(); w.fetchModel(task(), spec, 10) { report -> report(0.5f) }; w.prepareWeights(task(), spec, cache) {}
            assertEquals(listOf("status", "0.5", "end", "back to work", "status", "back to work"), said.toList())
        }
    }

    /** Stopped while the model loads: the model's cancel is lifted for the next reading, this one must not run. */
    @Test fun aReSummarizeStoppedBeforeItStartsNeverRunsTheModel() {
        var ran = false
        val w = worker(Llm { ran = true })
        val task = w.ReadTask(7002, null, true, text = "[0:01] S1: 今天我們討論進度", fromRecording = false)
        task.final.complete(emptyList())
        task.aborted = true
        val r = runCatching { kotlinx.coroutines.runBlocking { w.readOnce(task) } }
        assertTrue(r.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertEquals(false, ran)
    }

    /** The reader loads beside the transcription: its share of the bar only starts once the transcript is complete. */
    @Test fun theReaderDoesNotMoveTheBarWhileTheFileIsStillTranscribed() {
        val gen = 7003
        val seen = eventsOf(gen)
        val w = worker(Llm())
        val task = w.ReadTask(gen, null, true, fromRecording = false)
        val read = scope.launch { w.readOnce(task) }
        w.feedLive(task, TranscriptEvent.UtteranceSnapshot(talk, stable = 3))
        until("the reader listens") { seen.toList().any { it is TranscriptEvent.Agent && it.event is AgentEvent.Fed } }
        assertEquals(emptyList<TranscriptEvent>(), seen.toList().filterIsInstance<TranscriptEvent.Progress>())
        task.complete(talk)
        until("the reading ends") { read.isCompleted }
        until("the bar ends") { seen.toList().filterIsInstance<TranscriptEvent.Progress>().any { it.fraction >= 0.99f } }
    }
}
