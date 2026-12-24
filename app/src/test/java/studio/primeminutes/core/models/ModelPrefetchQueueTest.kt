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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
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
    @After fun clean() = runBlocking { ModelPrefetch.resetForTest() }

    private fun fetchAll() = ModelPrefetch.start(app, DownloadPlan.Pending(100L, 200L), 480, llm)!!

    @Test fun theQueueStartsWithTheFetchAndAgainOnceTheModelsAreInBeforeTheAskModel() = runBlocking {
        withTimeout(5_000) { fetchAll().join() }
        assertEquals(listOf("queue:false", "speech", "reader", "queue:true", "ask"), log)
    }

    @Test fun aReaderThatIsGoneStillLetsTheMeetingsBeTranscribed() = runBlocking {
        ModelPrefetch.readerFetch = { _, _, _, _ -> throw ModelManager.ModelNotFound("gone") }
        withTimeout(5_000) { fetchAll().join() }
        assertEquals(listOf("queue:false", "speech", "queue:true", "ask"), log)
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
