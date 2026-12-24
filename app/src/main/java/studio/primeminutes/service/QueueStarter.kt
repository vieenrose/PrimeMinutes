package studio.primeminutes.service

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import studio.primeminutes.R
import studio.primeminutes.core.library.ProcessingQueue

/**
 * Starts the queue drain without the UI, when the models its meetings wait for are being fetched or have
 * arrived. The drain itself keeps every guard (consent, Wi-Fi only, battery, heat).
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
        // Whatever runs goes on with the queue at its end; the service checks again on its main thread.
        if (RunRegistry.pipelineActive || ProcessingQueue.size(context) == 0) return
        try {
            startService(context, Intent(context, TranscriptionService::class.java)
                .setAction(TranscriptionService.ACTION_PROCESS_QUEUE)
                .putExtra(TranscriptionService.EXTRA_ONLY_IF_IDLE, true))
            Log.i(TAG, "queue started without the UI (models in: $modelsIn)")
        } catch (e: IllegalStateException) {   // ForegroundServiceStartNotAllowedException (API 31+)
            Log.w(TAG, "queue start refused from the background (models in: $modelsIn)")
            if (modelsIn) postOpenAppNotice(context, NOTICE_ID, context.getString(R.string.svc_models_ready_open))
        }
    }

    /** The queue runs: the "open the app" notification has nothing left to say. */
    fun clearNotice(context: Context) {
        runCatching { context.getSystemService(NotificationManager::class.java).cancel(NOTICE_ID) }
    }

    // Test seam: the system's answer to a background start.
    internal val defaultStartService: (Context, Intent) -> Unit = { c, i -> ContextCompat.startForegroundService(c, i) }
    internal var startService = defaultStartService
}
