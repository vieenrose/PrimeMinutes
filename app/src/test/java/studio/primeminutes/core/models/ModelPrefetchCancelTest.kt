package studio.primeminutes.core.models

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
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

/** The prefetch job and the standalone Ask fetch: Cancel, and which of them owns the download card. */
@RunWith(RobolectricTestRunner::class)   // android.util.Log
class ModelPrefetchCancelTest {
    private val app = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val llm = LlmRegistry.byId("prime6-v2-rc2")

    @Before fun reset() = runBlocking { ModelPrefetch.resetForTest() }
    @After fun clean() = runBlocking { ModelPrefetch.resetForTest() }

    private fun pending(speech: Long, reader: Long) = DownloadPlan.Pending(speech, reader)

    /** A standalone Ask fetch that stays in flight until cancelled. */
    private fun startWaitingAsk(started: CompletableDeferred<Unit>, atEnd: () -> Unit = {}) =
        ModelPrefetch.startAsk { run ->
            ModelPrefetch.fetchAsk(100L, run) { _ ->
                try { started.complete(Unit); awaitCancellation() } finally { atEnd() }
            }
        }!!

    @Test fun cancelStopsTheAskFetchAndItsLateErrorIsDropped() = runBlocking {
        val started = CompletableDeferred<Unit>()
        // A blocking read that fails while being cancelled ends in an IOException, not a cancellation.
        val job = startWaitingAsk(started) { throw java.io.IOException("late") }
        withTimeout(5_000) { started.await() }
        assertTrue(ModelPrefetch.status.value != null)
        ModelPrefetch.cancel()
        withTimeout(5_000) { job.join() }
        assertNull(ModelPrefetch.status.value)
        assertNull(ModelPrefetch.error.value)
    }

    @Test fun aCancelThatCameWhilePendingWasReadStopsTheStart() = runBlocking {
        ModelPrefetch.speechFetch = { _, _, _, _ -> awaitCancellation() }
        ModelPrefetch.cancel()
        assertNull(ModelPrefetch.start(app, pending(100L, 0L), 480, llm))
        assertNull(ModelPrefetch.startAsk { awaitCancellation() })
    }

    @Test fun theAskFetchChainedAfterTheModelsOwnsTheCardAlone() = runBlocking {
        val started = CompletableDeferred<Unit>()
        ModelPrefetch.speechFetch = { _, _, _, _ -> }
        ModelPrefetch.readerFetch = { _, _, _, _ -> }
        ModelPrefetch.askStep = { _, run -> ModelPrefetch.fetchAsk(50L, run) { _ -> started.complete(Unit); awaitCancellation() } }
        assertNotNull(ModelPrefetch.start(app, pending(100L, 200L), 480, llm))
        withTimeout(5_000) { started.await() }
        val status = ModelPrefetch.status.value!!
        assertEquals(listOf("ask"), status.parts.map { it.kind })
        assertEquals(50L, status.totalBytes)
    }

    @Test fun aPrefetchStopsTheStandaloneAskFetchAndKeepsTheCard() = runBlocking {
        val asking = CompletableDeferred<Unit>()
        val fetching = CompletableDeferred<Unit>()
        val ask = startWaitingAsk(asking)
        withTimeout(5_000) { asking.await() }
        ModelPrefetch.speechFetch = { _, _, _, _ -> fetching.complete(Unit); awaitCancellation() }
        ModelPrefetch.start(app, pending(100L, 0L), 480, llm)
        assertTrue(ask.isCancelled)
        withTimeout(5_000) { fetching.await(); ask.join() }
        assertEquals(listOf("asr"), ModelPrefetch.status.value!!.parts.map { it.kind })
        // While it runs, no standalone Ask fetch starts beside it.
        assertNull(ModelPrefetch.startAsk { })
    }

    @Test fun aSupersededAskFetchCannotTouchTheCard() = runBlocking {
        var first = 0
        ModelPrefetch.startAsk { run -> first = run }!!.join()
        val fetching = CompletableDeferred<Unit>()
        ModelPrefetch.speechFetch = { _, _, _, _ -> fetching.complete(Unit); awaitCancellation() }
        ModelPrefetch.start(app, pending(100L, 0L), 480, llm)
        withTimeout(5_000) { fetching.await() }
        ModelPrefetch.fetchAsk(50L, first) { progress -> progress(0.5f) }
        assertEquals(100L, ModelPrefetch.status.value!!.totalBytes)
        assertEquals(listOf("asr"), ModelPrefetch.status.value!!.parts.map { it.kind })
    }

    @Test fun anAskRetryDoesNotShowTheLastFailureWhileItDownloads() = runBlocking {
        ModelPrefetch.startAsk { run -> ModelPrefetch.fetchAsk(50L, run) { _ -> throw java.io.IOException("drop") } }!!.join()
        assertNotNull(ModelPrefetch.error.value)
        val started = CompletableDeferred<Unit>()
        startWaitingAsk(started)
        withTimeout(5_000) { started.await() }
        assertNull(ModelPrefetch.error.value)
    }

    @Test fun aPermanentFailureStillChainsTheAskFetchItCancelled() = runBlocking {
        ModelPrefetch.speechFetch = { _, _, _, _ -> throw ModelManager.ModelNotFound("gone") }
        ModelPrefetch.askStep = { _, run -> ModelPrefetch.fetchAsk(50L, run) { _ -> throw java.io.IOException("ask") } }
        var chained = false
        val step = ModelPrefetch.askStep
        ModelPrefetch.askStep = { c, r -> chained = true; step(c, r) }
        val job = ModelPrefetch.start(app, pending(100L, 0L), 480, llm)!!
        withTimeout(5_000) { job.join() }
        assertTrue(chained)
        // The prefetch's own failure stays on screen, not the Ask one that followed it.
        assertEquals(DownloadFailure.of(ModelManager.ModelNotFound("gone")), ModelPrefetch.error.value)
    }
}
