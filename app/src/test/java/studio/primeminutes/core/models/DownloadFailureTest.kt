package studio.primeminutes.core.models

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

class DownloadFailureTest {
    private fun reason(e: Throwable) = DownloadFailure.of(e).reason

    @Test fun exceptionsMapToReasons() {
        assertEquals(DownloadFailureReason.NETWORK, reason(java.net.UnknownHostException("hf.co")))
        assertEquals(DownloadFailureReason.NETWORK, reason(IOException("x", java.net.SocketTimeoutException())))
        assertEquals(DownloadFailureReason.SERVER, reason(ModelManager.ServerError("HTTP 503")))
        assertEquals(DownloadFailureReason.NOT_FOUND, reason(ModelManager.ModelNotFound("HTTP 404")))
        assertEquals(DownloadFailureReason.CORRUPT, reason(ModelManager.ChecksumMismatch("a != b")))
        assertEquals(DownloadFailureReason.STORAGE, reason(IOException("write failed: ENOSPC (No space left on device)")))
        assertEquals(DownloadFailureReason.GENERIC, reason(IllegalStateException("boom")))
    }

    @Test fun insufficientStorageKeepsItsSizes() {
        val f = DownloadFailure.of(IOException("wrapped", ModelManager.InsufficientStorage(500L, 100L, "model")))
        assertEquals(DownloadFailure(DownloadFailureReason.STORAGE, "model", 500L, 100L), f)
    }
}
