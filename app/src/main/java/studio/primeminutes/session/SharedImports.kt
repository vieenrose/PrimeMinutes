package studio.primeminutes.session

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import studio.primeminutes.core.audio.ImportRecovery
import studio.primeminutes.ui.RecoveryNotice
import java.io.File

/** The app's [copy] of a shared / opened file, and the [name] it came with. */
internal data class SharedImport(val copy: File, val name: String)

/**
 * What a shared file does to the interrupted import still on offer ([offers], the screen's notices; main thread
 * only): nothing until the file is really imported, so a question answered with "no" leaves it as it was.
 */
internal class SharedImports(private val context: Context, private val offers: MutableList<RecoveryNotice>) {
    private val recovered = CompletableDeferred<Unit>()

    /** Launch recovery has read the markers and put its import offer, if any, in the list. */
    fun launchRecovered() { recovered.complete(Unit) }

    /** [file] is copied and may still need an answer. Its marker is written only once launch recovery has read
     *  the markers: read after it, this very file would be offered as an interrupted one. */
    suspend fun arrived(file: SharedImport) {
        recovered.await()
        withContext(Dispatchers.IO) { ImportRecovery.markAsked(context, file.copy, file.name) }
    }

    /** The file "import anyway?" is asked about. */
    var asking by mutableStateOf<SharedImport?>(null)
        private set

    /** Ask about [file]. A question it takes the place of can no longer be answered: that copy goes. */
    fun ask(file: SharedImport) {
        asking?.takeIf { it.copy != file.copy }?.let(::decline)
        asking = file
    }

    /** The question about [file] is over. False if it was already, or if another file's took its place. */
    fun answered(file: SharedImport): Boolean = (asking == file).also { if (it) asking = null }

    /** The user said no: the copy goes, nothing else. Never that of an import that did start. */
    fun decline(file: SharedImport) {
        if (ImportRecovery.keptPath(context) != file.copy.absolutePath) ImportRecovery.discard(context, file.copy)
    }

    /**
     * Import [file] with [launch], unless [mayStart] says no once an offer was compared. The offer to finish an
     * interrupted import of the same file goes first. No offer on screen: nothing is read, nothing is waited for.
     */
    suspend fun start(file: SharedImport, mayStart: () -> Boolean, launch: () -> Unit): Boolean {
        val same = repeated(file.copy)
        if (!mayStart()) return false
        drop(same)
        ImportRecovery.markStarted(context, file.copy, file.name)
        launch()
        return true
    }

    /** [copy] goes into the library instead (it waits for its models): the offer of the same file is over too. */
    suspend fun dropRepeated(copy: File) = drop(repeated(copy))

    private suspend fun repeated(copy: File): List<RecoveryNotice> {
        val others = offers.filter { it.copy != null && it.copy != copy }
        if (others.isEmpty()) return emptyList()
        return withContext(Dispatchers.IO) { others.filter { ImportRecovery.sameFile(it.copy!!, copy) } }
    }

    /** One taken up meanwhile (its button was tapped) is no longer listed: its copy is in use. */
    private fun drop(same: List<RecoveryNotice>) =
        same.filter { offers.remove(it) }.forEach { ImportRecovery.discard(context, it.copy!!) }
}
