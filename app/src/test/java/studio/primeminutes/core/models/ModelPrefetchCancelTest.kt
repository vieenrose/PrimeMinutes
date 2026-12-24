package studio.primeminutes.core.models

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Cancel on the download card reaches the Ask model fetch that runs outside the prefetch job. */
@RunWith(RobolectricTestRunner::class)   // android.util.Log
class ModelPrefetchCancelTest {
    @Test fun cancelStopsTheAskFetchAndItsLateErrorIsDropped() = runBlocking {
        ModelPrefetch.dismissError()
        val started = CompletableDeferred<Unit>()
        val job = ModelPrefetch.startAsk {
            ModelPrefetch.fetchAsk(100L) { _ ->
                // A blocking read that fails while being cancelled ends in an IOException, not a cancellation.
                try { started.complete(Unit); awaitCancellation() } finally { throw java.io.IOException("late") }
            }
        }
        try {
            withTimeout(5_000) { started.await() }
            assertTrue(ModelPrefetch.status.value != null)
            ModelPrefetch.cancel()
            withTimeout(5_000) { job.join() }
            assertNull(ModelPrefetch.status.value)
            assertNull(ModelPrefetch.error.value)
        } finally {
            job.cancel()
        }
    }
}
