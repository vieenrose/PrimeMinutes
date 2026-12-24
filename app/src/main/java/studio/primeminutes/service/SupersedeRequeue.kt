package studio.primeminutes.service

import android.content.Context
import android.net.Uri
import android.util.Log
import studio.primeminutes.core.audio.ImportRecovery
import studio.primeminutes.core.audio.MediaDate
import studio.primeminutes.core.audio.RecordingRecovery
import studio.primeminutes.core.library.ProcessingQueue
import studio.primeminutes.core.library.SessionLibrary
import java.io.File

/**
 * A meeting being processed in the foreground (an import, a Resume) when a new file is imported:
 * the new import supersedes it (one pipeline at a time), its audio and frozen transcript are banked
 * into its library entry as before, and the entry goes back to the HEAD of the [ProcessingQueue].
 * The superseded run does it itself once it has unwound ([PipelineRun.superseded]).
 * The service resumes the queue after the new import ends, so the interrupted meeting is processed
 * next, automatically — it used to stay "not processed" until the user noticed. The queue is the
 * persistent one, so the requeue also survives a process kill.
 *
 * Interrupt-and-requeue rather than queueing the new import behind the current one: a shared file is
 * only a transient copy with a live session screen waiting on it, while the interrupted meeting is
 * already durable in the library — the queue is built for exactly that kind of item.
 */
internal object SupersedeRequeue {
    /** Requeue [entry] at the head of the queue unless it is finished or gone; true when queued. */
    fun requeue(context: Context, entry: SessionLibrary.Entry?): Boolean {
        val e = entry?.let { SessionLibrary.byId(context, it.id) } ?: return false
        if (e.status == SessionLibrary.Status.DONE || (!e.wavFile.exists() && SessionLibrary.importSource(e) == null)) return false
        ProcessingQueue.enqueueFront(context, e.id)
        Log.i(STOP_TAG, "superseded run: ${e.id} back at the head of the queue")
        return true
    }

    /** The meeting whose own file (its recording or its kept source) [uri] is, or null. */
    private fun meetingId(uri: String?): String? = uri?.let(Uri::parse)?.takeIf { it.scheme == "file" }?.path?.let(::File)
        ?.takeIf { it.name == SessionLibrary.WAV_NAME || it.name == SessionLibrary.IMPORT_SOURCE }?.parentFile?.name

    /**
     * The import of [uri] was superseded by a run on [newer] (null: not on a file): queue what it leaves, unless
     * that newer run is about the same meeting. [unfinished] is the entry its audio is in; without one, [unread]
     * says that nothing of the source was kept, so the source itself is.
     */
    fun superseded(context: Context, uri: String?, unfinished: SessionLibrary.Entry?, unread: Boolean, newer: String?) {
        val newerMeeting = meetingId(newer)
        if (unfinished != null) {
            if (newerMeeting != unfinished.id) requeue(context, unfinished)
        } else if (unread && uri != newer && (newerMeeting == null || newerMeeting != meetingId(uri))) requeueUnread(context, uri)
    }

    /**
     * An import superseded before it kept anything of its source [uri] (it was waiting for the run before it, or
     * for the models, or had decoded no more than a second): the meeting it is about is requeued, or the import copy joins the library and waits there.
     */
    fun requeueUnread(context: Context, uri: String?): Boolean {
        val src = uri?.let(Uri::parse)?.takeIf { it.scheme == "file" }?.path?.let(::File)?.takeIf(File::isFile) ?: return false
        if (src.name == SessionLibrary.WAV_NAME || src.name == SessionLibrary.IMPORT_SOURCE)
            return requeue(context, src.parentFile?.let { SessionLibrary.byId(context, it.name) })
        if (src.parentFile != File(context.filesDir, "audio")) return false
        // A recovered capture that could not join the library then is a recording, dated by its name, not a file.
        val e = (if (src.name.startsWith("recording_")) SessionLibrary.promoteRecording(context, src, RecordingRecovery.seconds(src))
            else SessionLibrary.promoteImport(context, src, title = null,
                captureStart = MediaDate.captureStartMs(context, Uri.fromFile(src)) ?: SessionLibrary.UNKNOWN_START)) ?: return false
        if (ImportRecovery.keptPath(context) == src.absolutePath) ImportRecovery.clear(context)
        return requeue(context, e)
    }
}
