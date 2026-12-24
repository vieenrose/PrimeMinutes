package studio.primeminutes.core.models

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.primeminutes.core.config.ConfigStore
import java.util.Collections

/** The prefetch starts the waiting meetings itself: no screen has to be there when the models arrive. */
@RunWith(RobolectricTestRunner::class)
class ModelPrefetchQueueTest {
    private val app = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val llm = LlmRegistry.byId("prime6-v2-rc2")
    private val log = Collections.synchronizedList(ArrayList<String>())

    @Before fun setUp() = runBlocking {
        ModelPrefetch.resetForTest()
        ModelPrefetch.speechFetch = { _, _, _, _ -> log += "speech" }
        ModelPrefetch.readerFetch = { _, _, _, _ -> log += "reader" }
        ModelPrefetch.askStep = { _, _ -> log += "ask" }
        ModelPrefetch.startQueue = { _, modelsIn -> log += "queue:$modelsIn" }
    }
    @After fun clean() = runBlocking {
        ModelPrefetch.resetForTest()
        ModelPrefetch.setConsent(app, DownloadPlan.Consent.UNSET)
    }

    private fun fetchAll() = ModelPrefetch.start(app, DownloadPlan.Pending(100L, 200L), ConfigStore.load(app).asrLatencyMs, llm)!!

    @Test fun theQueueStartsWithTheFetchAndAgainOnceTheModelsAreInBeforeTheAskModel() = runBlocking {
        withTimeout(5_000) { fetchAll().join() }
        assertEquals(listOf("queue:false", "speech", "reader", "queue:true", "ask"), log)
    }

    /** The transcripts are kept for later, but the models are not "ready". */
    @Test fun aReaderThatIsGoneStillLetsTheMeetingsBeTranscribedWithoutSayingTheModelsAreIn() = runBlocking {
        ModelPrefetch.readerFetch = { _, _, _, _ -> throw ModelManager.ModelNotFound("gone") }
        withTimeout(5_000) { fetchAll().join() }
        assertEquals(listOf("queue:false", "speech", "queue:false", "ask"), log)
        assertFalse("no second download by the queue", withTimeout(5_000) { ModelPrefetch.awaitModels(app) { false } })
        assertTrue("what is there is used", ModelPrefetch.awaitModels(app) { true })
    }

    private fun readerGone() = runBlocking {
        wifiWithConsent(app)
        ModelPrefetch.readerFetch = { _, _, _, _ -> throw ModelManager.ModelNotFound("gone") }
        withTimeout(5_000) { ModelPrefetch.start(app, DownloadPlan.Pending(100L, 200L), ConfigStore.load(app).asrLatencyMs, llm)!!.join() }
        ModelPrefetch.readerFetch = { _, _, _, _ -> log += "reader" }
        log.clear()
        assertFalse(withTimeout(5_000) { ModelPrefetch.awaitModels(app) { false } })
        assertTrue("not fetched again by itself", log.isEmpty())
    }

    /** Space was freed, the file is back: Process now tries again. */
    @Test fun processNowTriesAFailedDownloadAgain() = runBlocking {
        readerGone()
        ModelPrefetch.retryFailed()
        assertNotNull("the card stays until the new try", ModelPrefetch.error.value)
        assertTrue(withTimeout(5_000) { ModelPrefetch.awaitModels(app) { false } })
        assertTrue("reader" in log)
        assertNull(ModelPrefetch.error.value)
    }

    @Test fun anotherModelIsNotHeldBackByAnOldFailure() = runBlocking {
        val before = ConfigStore.load(app)
        try {
            readerGone()
            ConfigStore.save(app, before.copy(asrLatencyMs = if (before.asrLatencyMs == 480) 960 else 480))
            assertTrue(withTimeout(5_000) { ModelPrefetch.awaitModels(app) { false } })
            assertTrue("reader" in log)
        } finally { ConfigStore.save(app, before) }
    }

    /** Download and Resume are the user's; the network and the app coming back are not. */
    @Test fun askingForTheModelsLiftsAStopOfTheQueue() = runBlocking {
        val registry = studio.primeminutes.service.RunRegistry
        try {
            registry.queueStopped = true
            ModelPrefetch.resumeNow(); ModelPrefetch.maybeStart(app)?.join()
            assertTrue(registry.queueStopped)
            ModelPrefetch.resumeNow(userAsked = true)
            assertFalse(registry.queueStopped)
            registry.queueStopped = true
            ModelPrefetch.maybeStart(app, userAsked = true)?.join()
            assertFalse(registry.queueStopped)
        } finally { registry.queueStopped = false }
    }

    /** The network may well be up: the server is not. The drain (and its wake lock) must not stay for that. */
    @Test fun aPausedDownloadEndsTheWaitWhateverTheNetworkSays() = runBlocking {
        wifiWithConsent(app)
        ModelPrefetch.speechFetch = { _, _, _, _ -> throw java.io.IOException("reset") }
        fetchAll()
        withTimeout(5_000) { while (ModelPrefetch.status.value?.paused != true) delay(5) }
        assertFalse(withTimeout(1_500) { ModelPrefetch.awaitModels(app) { false } })
    }

    @Test fun aResumedDownloadStartsTheQueueOnceBytesMoveNotAtTheNewTry() = runBlocking {
        wifiWithConsent(app)
        val bytes = CompletableDeferred<Unit>()
        val tries = java.util.concurrent.atomic.AtomicInteger()
        ModelPrefetch.speechFetch = { _, _, _, progress ->
            if (tries.incrementAndGet() == 1) throw java.io.IOException("reset")
            progress(0.3f)   // what is on disk
            bytes.await()
            progress(0.4f); progress(0.5f)
            awaitCancellation()
        }
        fetchAll()
        withTimeout(10_000) { while (tries.get() < 2) { ModelPrefetch.resumeNow(); delay(20) } }
        delay(200)
        assertEquals(listOf("queue:false"), log)
        bytes.complete(Unit)
        withTimeout(5_000) { while (log.size < 2) delay(5) }
        delay(100)
        assertEquals(listOf("queue:false", "queue:false"), log)
    }

    @Test fun aQueueThatCannotStartDoesNotStopTheDownload() = runBlocking {
        ModelPrefetch.startQueue = { _, modelsIn -> log += "queue:$modelsIn"; throw IllegalStateException("refused") }
        withTimeout(5_000) { fetchAll().join() }
        assertEquals(listOf("queue:false", "speech", "reader", "queue:true", "ask"), log)
        assertTrue(withTimeout(5_000) { ModelPrefetch.awaitModels(app) { false } })
    }

    /** At app start the queue can come first: it waits for the prefetch it finds undecided. */
    @Test fun theDrainLetsThePrefetchDecideFirst() = runBlocking {
        wifiWithConsent(app)
        val go = CompletableDeferred<Unit>()
        ModelPrefetch.speechFetch = { _, _, _, _ -> log += "speech"; go.await() }
        val wait = async { ModelPrefetch.awaitModels(app) { false } }
        withTimeout(5_000) { while ("speech" !in log) delay(5) }
        delay(200)
        assertFalse(wait.isCompleted)
        go.complete(Unit)
        assertTrue(withTimeout(5_000) { wait.await() })
    }

    @Test fun aSpeechModelThatIsGoneStartsNothing() = runBlocking {
        ModelPrefetch.speechFetch = { _, _, _, _ -> throw ModelManager.ModelNotFound("gone") }
        withTimeout(5_000) { fetchAll().join() }
        assertEquals(listOf("queue:false", "ask"), log)
    }

    @Test fun theDrainWaitsForTheModelsNotForTheAskModel() = runBlocking {
        val go = CompletableDeferred<Unit>()
        ModelPrefetch.readerFetch = { _, _, _, _ -> go.await() }
        ModelPrefetch.askStep = { _, _ -> awaitCancellation() }
        fetchAll()
        val wait = async { ModelPrefetch.awaitModels(app) { false } }
        delay(200)
        assertFalse(wait.isCompleted)
        go.complete(Unit)
        assertTrue(withTimeout(5_000) { wait.await() })
    }

    @Test fun aCancelledFetchEndsTheWaitWithoutTheModels() = runBlocking {
        ModelPrefetch.speechFetch = { _, _, _, _ -> awaitCancellation() }
        fetchAll()
        val wait = async { ModelPrefetch.awaitModels(app) { false } }
        delay(200)
        ModelPrefetch.cancel()
        assertFalse(withTimeout(5_000) { wait.await() })
    }
}
