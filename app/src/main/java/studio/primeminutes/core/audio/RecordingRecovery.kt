package studio.primeminutes.core.audio

import android.content.Context
import android.util.Log
import studio.primeminutes.core.library.Bookmarks
import studio.primeminutes.core.library.ProcessingQueue
import studio.primeminutes.core.library.SessionLibrary
import studio.primeminutes.core.library.writeTextAtomic
import java.io.File

/**
 * Crash recovery for live recordings. A meeting captured in the foreground service is streamed to a
 * WAV on disk and checkpointed every few seconds ([AudioRecorder] / [WavWriter.checkpoint]); this
 * tracks *which* file is currently being recorded so that if the process is killed mid-meeting (OEM
 * auto-freeze, low-memory kill, the user swiping the app away), the next launch can recover it.
 *
 * Contract:
 *  - [markStarted] adds the in-progress WAV to the marker, one path per line: a capture the library could
 *    not take (a full disk) stays in it while the next one records.
 *  - [clear] removes a capture's line once it is saved, or when it holds nothing. **Not** if the process is killed.
 *  - [pending] therefore returns only captures that a kill, or a full disk, left behind. It repairs their WAV
 *    header (the streamed data is all on disk; only the 44-byte header wasn't finalized) and hands
 *    back playable files the app can offer to finish transcribing.
 */
object RecordingRecovery {
    private const val MARKER = "recording.inprogress"
    private const val TAG = "RecordingRecovery"

    private fun marker(context: Context) = File(context.filesDir, MARKER)

    /** The captures the marker names, oldest first. */
    @Synchronized fun kept(context: Context): List<File> =
        runCatching { marker(context).takeIf { it.exists() }?.readLines() }.getOrNull().orEmpty()
            .map { it.trim() }.filter { it.isNotEmpty() }.distinct().map(::File)

    @Synchronized fun markStarted(context: Context, wav: File) {
        // Added, never rewritten: with no room left, a rewrite could lose the captures already named here.
        // The leading line break closes a line an earlier write left unfinished.
        runCatching { marker(context).appendText("\n" + wav.absolutePath + "\n") }
            .onFailure { Log.w(TAG, "could not write recovery marker", it) }
    }

    /** [wav] needs no recovery any more; the other captures keep their line. */
    @Synchronized fun clear(context: Context, wav: File) {
        val left = kept(context).filter { it != wav }
        // If the rewrite fails the line stays: [pending] drops it, as its file has moved into the library.
        runCatching {
            if (left.isEmpty()) marker(context).delete() else marker(context).writeTextAtomic(left.joinToString("\n", postfix = "\n"))
        }.onFailure { Log.w(TAG, "could not update recovery marker", it) }
    }

    /** The repaired [wav] of [pending] into the library and the queue. Null when the library could not take it (no
     *  room): the file, its marks and the marker stay, for another try. */
    fun intoLibrary(context: Context, wav: File): SessionLibrary.Entry? {
        val entry = SessionLibrary.promoteRecording(context, wav, seconds(wav)) ?: return null
        ProcessingQueue.enqueue(context, listOf(entry.id))
        clear(context, wav)
        return entry
    }

    /**
     * The recordings a process kill interrupted or the library could not take, oldest first: their headers
     * repaired, playable. Cleans up the marker (and empty/stale files) where there is nothing to recover.
     * A file with fewer than a second of audio is treated as noise and discarded.
     */
    fun pending(context: Context): List<File> = kept(context).filter { wav ->
        // A too-short capture (header only, or < 1 s of PCM) isn't worth recovering.
        val minBytes = WavIo.HEADER + WavIo.SAMPLE_RATE * 2L
        if (!wav.isFile || wav.length() < minBytes) {
            clear(context, wav)
            runCatching { if (wav.isFile) wav.delete(); Bookmarks.sidecar(wav).delete() }
            return@filter false
        }
        runCatching { patchWavHeader(wav, (wav.length() - WavIo.HEADER) / 2) }
            .onFailure { Log.w(TAG, "could not repair interrupted recording", it) }
            .isSuccess
    }

    /** Whole seconds of audio in a recovered WAV, from its on-disk length. */
    fun seconds(wav: File): Int =
        ((wav.length() - WavIo.HEADER).coerceAtLeast(0) / 2 / WavIo.SAMPLE_RATE).toInt()
}

/**
 * The same safety net for a shared / opened file: its import copy (filesDir/audio/shared_*) is the
 * only copy until the pipeline saves the decoded audio into the library, which happens when the
 * run ends. A process kill before that (swipe-away, low memory) used to lose the file silently and
 * the cold-start sweep deleted the copy. The marker names the copy and its display name; the
 * service clears it once the import is saved (or there was nothing to save).
 */
object ImportRecovery {
    private const val MARKER = "import.inprogress"

    private fun marker(context: Context) = File(context.filesDir, MARKER)

    @Synchronized fun markStarted(context: Context, copy: File, name: String) {
        runCatching { marker(context).writeText(copy.absolutePath + "\n" + name.replace('\n', ' ')) }
        forgetAsked(context, copy)
    }

    /**
     * A shared file whose import waits for an answer ("import anyway?", the model download), or for its place in
     * the library. Beside the marker, not in it: that one may name another interrupted import, which must stay on
     * offer if the answer is no. A kill meanwhile: [pending] offers this file, after the other one.
     */
    private const val ASKED = "import.asked"
    private fun asked(context: Context) = File(context.filesDir, ASKED)

    @Synchronized fun markAsked(context: Context, copy: File, name: String) {
        runCatching { asked(context).writeText(copy.absolutePath + "\n" + name.replace('\n', ' ')) }
    }

    private fun lines(marker: File): List<String>? = runCatching { marker.takeIf { it.exists() }?.readLines()?.map { it.trim() } }.getOrNull()

    @Synchronized private fun forgetAsked(context: Context, copy: File?) {
        if (askedPath(context) == copy?.absolutePath) asked(context).delete()
    }

    /** The copy of a shared file that waits for an answer, if any. */
    fun askedPath(context: Context): String? = lines(asked(context))?.firstOrNull()

    @Synchronized fun clear(context: Context) {
        runCatching { marker(context).delete() }
        runCatching { progressFile(context).delete() }
    }

    /** The import of [copy] is over: its marker goes, never that of an import started since. */
    @Synchronized fun clearOwn(context: Context, copy: File?) {
        val kept = keptPath(context)
        if (kept == null || kept == copy?.absolutePath) clear(context)
        forgetAsked(context, copy)
    }

    /** [a] and [b] hold the same audio file: the same one, imported twice. Reads them: off the main thread. */
    fun sameFile(a: File, b: File): Boolean = runCatching {
        a.isFile && a.length() == b.length() && a.inputStream().use { x ->
            b.inputStream().use { y ->
                val p = ByteArray(1 shl 16); val q = ByteArray(1 shl 16)
                generateSequence { x.readNBytesCompat(p) to y.readNBytesCompat(q) }
                    .takeWhile { it.first > 0 || it.second > 0 }
                    .all { (n, m) -> n == m && p.contentEquals(q) }   // past a short last read, both hold the same earlier bytes
            }
        }
    }.getOrDefault(false)

    /** Fill [into] as far as the stream goes (a read can return less); InputStream.readNBytes needs API 33. */
    private fun java.io.InputStream.readNBytesCompat(into: ByteArray): Int {
        var n = 0
        while (n < into.size) { val r = read(into, n, into.size - n); if (r < 0) break; n += r }
        return n
    }

    /** The user drops an interrupted import's [copy]; the marker goes only when it is still this import's. */
    @Synchronized fun discard(context: Context, copy: File) {
        if (keptPath(context) == copy.absolutePath) clear(context)
        forgetAsked(context, copy)
        copy.delete()
    }

    /**
     * The frozen transcript of the in-flight import, refreshed about once a minute of audio while it is
     * transcribed: a kill then resumes after it ("finish the interrupted import") instead of redoing the
     * whole file. Tied to [copy]; [clear] drops it with the marker.
     */
    private const val PROGRESS = "import.progress.json"
    private fun progressFile(context: Context) = File(context.filesDir, PROGRESS)

    fun saveProgress(context: Context, copy: File, p: studio.primeminutes.core.library.SessionLibrary.Progress) {
        runCatching {
            val arr = org.json.JSONArray()
            p.utterances.forEach { arr.put(studio.primeminutes.core.session.PrimeMinutesSession.utteranceToJson(it)) }
            val o = org.json.JSONObject().put("copy", copy.absolutePath).put("fingerprint", p.fingerprint)
                .put("utterances", arr).put("asrDoneSec", p.asrDoneSec)
            val tmp = File(context.filesDir, "$PROGRESS.tmp")
            tmp.writeText(o.toString())
            if (!tmp.renameTo(progressFile(context))) { progressFile(context).delete(); tmp.renameTo(progressFile(context)) }
        }.onFailure { Log.w("ImportRecovery", "could not persist import progress", it) }
    }

    /** The saved progress of [copy]'s import, or null (none, another file, unreadable). */
    fun loadProgress(context: Context, copy: File): studio.primeminutes.core.library.SessionLibrary.Progress? = runCatching {
        val f = progressFile(context).takeIf { it.exists() } ?: return null
        val o = org.json.JSONObject(f.readText())
        if (o.optString("copy") != copy.absolutePath) return null
        val arr = o.getJSONArray("utterances")
        studio.primeminutes.core.library.SessionLibrary.Progress(
            o.optString("fingerprint"),
            List(arr.length()) { i -> studio.primeminutes.core.session.PrimeMinutesSession.utteranceFromJson(arr.getJSONObject(i), fallbackIndex = i) },
            o.optDouble("asrDoneSec", 0.0), false, "",
        )
    }.getOrNull()

    /** The import copy the sweep must keep, if any. */
    fun keptPath(context: Context): String? =
        lines(marker(context))?.firstOrNull()

    /** The name [copy] was shared with, or null when the markers name other imports. */
    fun nameOf(context: Context, copy: File): String? = listOf(marker(context), asked(context)).firstNotNullOfOrNull { m ->
        lines(m)?.takeIf { it.firstOrNull() == copy.absolutePath }?.getOrNull(1)?.ifEmpty { null }
    }

    /** An import a kill interrupted: its copy and display name; null (marker cleared) otherwise. A file that was
     *  still waiting for an answer comes once no interrupted one is left. Reads files: off the main thread. */
    fun pending(context: Context): Pair<File, String>? {
        val waiting = askedPath(context)?.let(::File)
        named(marker(context))?.let { found ->
            // The interrupted file itself, shared again: one offer is enough.
            if (waiting != null && waiting != found.first && sameFile(waiting, found.first)) discard(context, waiting)
            return found
        }
        if (marker(context).exists()) clear(context)
        val next = named(asked(context))
        if (next == null) forgetAsked(context, waiting) else markStarted(context, next.first, next.second)
        return next
    }

    private fun named(marker: File): Pair<File, String>? {
        val l = lines(marker) ?: return null
        val copy = l.firstOrNull()?.let(::File)?.takeIf { it.length() > 0L } ?: return null
        return copy to (l.getOrNull(1)?.takeIf { it.isNotBlank() } ?: copy.name)
    }
}
