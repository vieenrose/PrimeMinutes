package studio.primeminutes.core.models

import android.content.res.Resources
import studio.primeminutes.R

/** Why a model download failed, as the user can act on it. */
enum class DownloadFailureReason { STORAGE, NETWORK, SERVER, NOT_FOUND, CORRUPT, GENERIC }

/** A download failure as data: the text is built from the resources of the screen (or service) that shows it,
 *  so no exception message ever reaches the user. */
data class DownloadFailure(
    val reason: DownloadFailureReason,
    val name: String = "",
    val neededBytes: Long = 0L,
    val freeBytes: Long = 0L,
) {
    fun text(res: Resources): String = when (reason) {
        DownloadFailureReason.STORAGE ->
            if (neededBytes > 0) res.getString(R.string.storage_insufficient, name, SizeFormat.bytes(neededBytes), SizeFormat.bytes(freeBytes))
            else res.getString(R.string.dl_error_storage)
        DownloadFailureReason.NETWORK -> res.getString(R.string.dl_error_network)
        DownloadFailureReason.SERVER -> res.getString(R.string.dl_error_server)
        DownloadFailureReason.NOT_FOUND -> res.getString(R.string.dl_error_not_found)
        DownloadFailureReason.CORRUPT -> res.getString(R.string.dl_error_corrupt)
        DownloadFailureReason.GENERIC -> res.getString(R.string.dl_error_generic)
    }

    companion object {
        /** The failure behind [e] (or one of its causes). */
        fun of(e: Throwable): DownloadFailure {
            var t: Throwable? = e
            while (t != null) {
                when (t) {
                    is ModelManager.DownloadFailed -> return t.failure
                    is ModelManager.InsufficientStorage ->
                        return DownloadFailure(DownloadFailureReason.STORAGE, t.name, t.neededBytes, t.freeBytes)
                    is ModelManager.ModelNotFound -> return DownloadFailure(DownloadFailureReason.NOT_FOUND)
                    is ModelManager.ChecksumMismatch -> return DownloadFailure(DownloadFailureReason.CORRUPT)
                    is ModelManager.ServerError -> return DownloadFailure(DownloadFailureReason.SERVER)
                    is java.net.UnknownHostException, is java.net.SocketException, is java.net.SocketTimeoutException,
                    is javax.net.ssl.SSLException -> return DownloadFailure(DownloadFailureReason.NETWORK)
                }
                val m = t.message.orEmpty()
                if (m.contains("ENOSPC", ignoreCase = true) || m.contains("No space", ignoreCase = true))
                    return DownloadFailure(DownloadFailureReason.STORAGE)
                t = t.cause
            }
            return DownloadFailure(DownloadFailureReason.GENERIC)
        }
    }
}

/** A model could not be had (download failed, disk full): the work that needs it waits, it did not fail. */
val Throwable.isModelUnavailable: Boolean
    get() = this is ModelManager.DownloadFailed || this is ModelManager.InsufficientStorage

/** The text of a failed run: a missing model is told as the user can act on it, never as the raw exception. */
fun failureText(e: Throwable, res: Resources): String =
    if (e.isModelUnavailable) DownloadFailure.of(e).text(res) else e.message ?: "pipeline error"
