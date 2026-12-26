package studio.primeminutes.core.models

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The prefetch job: Cancel, and download card ownership / error reporting. */
@RunWith(RobolectricTestRunner::class)   // android.util.Log
class ModelPrefetchCancelTest {
    private val app = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val llm = LlmRegistry.byId("prime6-v2-rc2")

    @Before fun reset() = runBlocking { ModelPrefetch.resetForTest() }
    @After fun clean() = runBlocking { ModelPrefetch.resetForTest() }

    private fun pending(speech: Long, reader: Long) = DownloadPlan.Pending(speech, reader)

    @Test fun cancelStopsThePrefetchAndDropsLateError() = runBlocking {
        val started = CompletableDeferred<Unit>()
        ModelPrefetch.speechFetch = { _, _, _, _ ->
            try { started.complete(Unit); awaitCancellation() } finally { throw java.io.IOException("late") }
        }
        val job = ModelPrefetch.start(app, pending(100L, 0L), 480, llm)!!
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
    }

    @Test fun aPermanentFailureSurfacesThePrefetchError() = runBlocking {
        ModelPrefetch.speechFetch = { _, _, _, _ -> throw ModelManager.ModelNotFound("gone") }
        val job = ModelPrefetch.start(app, pending(100L, 0L), 480, llm)!!
        withTimeout(5_000) { job.join() }
        assertEquals(DownloadFailure.of(ModelManager.ModelNotFound("gone")), ModelPrefetch.error.value)
    }
}
