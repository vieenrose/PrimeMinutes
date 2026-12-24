package studio.primeminutes.service

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import studio.primeminutes.R
import studio.primeminutes.core.library.ProcessingQueue

/**
 * Starts the queue drain when nobody asked for it on screen: the models its meetings wait for are being
 * fetched or have arrived, or the app opens with meetings still queued. Never after the user stopped it. The drain itself keeps every guard (consent, Wi-Fi only, battery, heat).
 *
 * Android 12+ refuses a foreground service started from the background, unless the app is exempt from
 * battery optimisation (or was on screen seconds ago). Hence two tries: when the fetch begins, usually with
 * the app on screen (the drain then waits for the models inside the service), and when it ends. If that
 * one is refused, a notification asks to open the app, which starts the queue.
 */
internal object QueueStarter {
    private const val TAG = "primeminutes-queue"
    private const val NOTICE_ID = 4211

    fun start(context: Context, modelsIn: Boolean) {
        if (RunRegistry.queueStopped || ProcessingQueue.size(context) == 0) return
        // Asked first, checked after: a run that is ending either still counts as active here, and its teardown
        // takes the request, or it is over and the request is ours. Never lost, never started twice.
        RunRegistry.wantQueue(modelsIn)
        if (RunRegistry.pipelineActive) return
        val taken = RunRegistry.takeQueueWanted()
        if (taken == RunRegistry.QueueWanted.NO) return
        startNow(context, modelsIn = taken == RunRegistry.QueueWanted.MODELS_IN)
    }

    private fun startNow(context: Context, modelsIn: Boolean) {
        try {
            startService(context, Intent(context, TranscriptionService::class.java)
                .setAction(TranscriptionService.ACTION_PROCESS_QUEUE)
                .putExtra(TranscriptionService.EXTRA_ONLY_IF_IDLE, true)
                .putExtra(TranscriptionService.EXTRA_MODELS_IN, modelsIn))
            Log.i(TAG, "queue started by itself (models in: $modelsIn)")
        } catch (e: IllegalStateException) {   // ForegroundServiceStartNotAllowedException (API 31+)
            refused(context, modelsIn)
        } catch (e: SecurityException) {
            refused(context, modelsIn)
        }
    }

    /** Android refused the start, here or once in the service: the meetings stay queued. */
    fun refused(context: Context, modelsIn: Boolean) {
        Log.w(TAG, "queue start refused (models in: $modelsIn)")
        if (modelsIn) postOpenAppNotice(context, NOTICE_ID, context.getString(R.string.svc_models_ready_open))
    }

    /** The queue runs: the "open the app" notification has nothing left to say. */
    fun clearNotice(context: Context) {
        runCatching { context.getSystemService(NotificationManager::class.java).cancel(NOTICE_ID) }
    }

    // Test seam: the system's answer to a background start.
    internal val defaultStartService: (Context, Intent) -> Unit = { c, i -> ContextCompat.startForegroundService(c, i) }
    internal var startService = defaultStartService
}
