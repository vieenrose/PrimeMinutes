package studio.primeminutes.core.alerts

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.os.Build
import android.os.PowerManager
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import studio.primeminutes.R
import studio.primeminutes.core.people.PeopleStore
import studio.primeminutes.core.reader.ReaderProtocol
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Name and keyword alerts while recording (#53), the app side: the words chosen in Settings, and where
 * an alert goes. With the capture screen in front (and the screen on), a vibration and a chip on that
 * screen; otherwise (another screen or app, screen off, phone in a pocket) a high-importance
 * notification that opens the capture screen at that line. The matching itself is
 * [KeywordAlertMatcher], run by the recording pipeline through [Sink].
 *
 * Without the notification permission the chip still works: [canNotify] tells Settings why the
 * alerts cannot reach the user outside the capture screen.
 */
object KeywordAlerts {
    private const val TAG = "primeminutes-alerts"
    const val CHANNEL_ID = "keyword_alerts"
    const val NOTIFICATION_ID = 5301
    /** MainActivity extras of an alert's notification: the recording, and the line's start (s). */
    const val EXTRA_RUN = "studio.primeminutes.ALERT_RUN"
    const val EXTRA_SEC = "studio.primeminutes.ALERT_SEC"
    /** Two short pulses, felt in a pocket: the in-app vibration and the channel's. */
    val VIBRATION = longArrayOf(0, 90, 110, 90)

    // --- Settings ---------------------------------------------------------------------------------

    private const val PREFS = "primeminutes_alerts"
    private const val KEY_NAME = "name"
    private const val KEY_WORDS = "keywords"

    /** "My name" (kept as typed) and the keyword list; both empty = alerts off. */
    data class Config(val name: String = "", val keywords: List<String> = emptyList()) {
        /** The words watched for, the name first. */
        val words: List<String> get() = (listOf(name) + keywords).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    }

    private val _config = MutableStateFlow(Config())
    @Volatile private var loaded = false

    /** The words in Settings (read once per process from its own preferences file). */
    fun config(ctx: Context): StateFlow<Config> {
        if (!loaded) synchronized(this) {
            if (!loaded) {
                val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                _config.value = Config(
                    p.getString(KEY_NAME, null).orEmpty(),
                    p.getString(KEY_WORDS, null).orEmpty().split('\n').map { it.trim() }.filter { it.isNotEmpty() },
                )
                loaded = true
            }
        }
        return _config.asStateFlow()
    }

    /** Saves [c]; a recording in progress watches the new words from its next settled line. */
    fun save(ctx: Context, c: Config) {
        config(ctx)
        val clean = c.copy(keywords = c.keywords.map { it.trim() }.filter { it.isNotEmpty() }.distinct())
        _config.value = clean
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_NAME, clean.name).putString(KEY_WORDS, clean.keywords.joinToString("\n")).apply()
    }

    // --- The recording being watched, its latest alert and the jumps to a line ----------------------

    /** The recording being watched (its start time), 0 = none. */
    @Volatile private var run = 0L
    private val seq = AtomicLong()

    /** An alert of recording [run]: the words heard on the line starting at [startSec]. */
    data class Alert(val run: Long, val keywords: List<String>, val startSec: Double, val text: String, val seq: Long)

    private val _latest = MutableStateFlow<Alert?>(null)
    /** The capture screen's chip: the latest alert of the recording, until dismissed or opened. */
    val latest: StateFlow<Alert?> = _latest.asStateFlow()

    fun dismiss(a: Alert) { _latest.compareAndSet(a, null) }

    /** A request to scroll the capture screen to the line starting at [sec] of recording [run]. */
    data class Jump(val run: Long, val sec: Double, val seq: Long)

    private val _jump = MutableStateFlow<Jump?>(null)
    val jump: StateFlow<Jump?> = _jump.asStateFlow()

    /** Scroll the capture screen to that line (the chip, or the notification): false when that
     *  recording is over (its capture screen is gone). */
    fun requestJump(run: Long, sec: Double): Boolean {
        if (run == 0L || run != this.run) return false
        _jump.value = Jump(run, sec, seq.incrementAndGet())
        return true
    }

    fun consumeJump(j: Jump) { _jump.compareAndSet(j, null) }

    /** How many capture screens are in view (0 or 1; a count so a late dispose cannot clear a new one). */
    private val shown = AtomicInteger()

    /** The capture screen's transcript came into view (activity started) or left it. In view, the
     *  notification is redundant (its chip is there): it is withdrawn. */
    fun captureShown(ctx: Context, visible: Boolean) {
        if (visible) {
            shown.incrementAndGet()
            cancelNotification(ctx)
        } else {
            shown.updateAndGet { maxOf(0, it - 1) }
        }
    }

    fun begin(run: Long) {
        this.run = run
        _latest.value = null
        _jump.value = null
    }

    fun end(run: Long) {
        if (this.run != run) return   // a newer recording already began
        this.run = 0L
        _latest.value = null
        _jump.value = null
    }

    /** A hit of recording [run]: the chip always (a returning user sees what buzzed), and a vibration
     *  when the capture screen is in front, else a notification. */
    fun alert(ctx: Context, run: Long, hit: KeywordAlertMatcher.Hit) {
        if (run != this.run) return
        val a = Alert(run, hit.keywords, hit.startSec, hit.text, seq.incrementAndGet())
        _latest.value = a
        if (shown.get() > 0 && interactive(ctx)) vibrate(ctx) else notify(ctx, a)
    }

    /** MainActivity: an alert's notification was tapped → the capture screen at that line. */
    fun fromIntent(intent: Intent?): Boolean {
        if (intent == null) return false
        val run = intent.getLongExtra(EXTRA_RUN, 0L)
        if (run == 0L) return false
        val sec = intent.getDoubleExtra(EXTRA_SEC, 0.0)
        // Consumed once: a recreation replays the same intent.
        intent.removeExtra(EXTRA_RUN)
        intent.removeExtra(EXTRA_SEC)
        requestJump(run, sec)
        return true
    }

    // --- Vibration and notification ------------------------------------------------------------------

    private fun interactive(ctx: Context): Boolean =
        runCatching { ctx.getSystemService(PowerManager::class.java)?.isInteractive }.getOrNull() != false

    @Suppress("DEPRECATION")   // vibrate(effect, AudioAttributes) is the API 26–32 way to say "notification"
    private fun vibrate(ctx: Context) {
        runCatching {
            val v = (if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(VibratorManager::class.java)?.defaultVibrator
                else ctx.getSystemService(Vibrator::class.java)) ?: return
            if (!v.hasVibrator()) return
            val effect = VibrationEffect.createWaveform(VIBRATION, -1)
            // As a notification would (the user's notification-vibration setting applies) — unless the
            // app may not notify: the system then drops a notification-usage vibration (Note10+,
            // Android 12: "Vibrator Cancel, notifications are disabled") and the capture screen's
            // alert must still buzz, so it is a plain in-app vibration.
            if (!canNotify(ctx)) {
                v.vibrate(effect)
            } else if (Build.VERSION.SDK_INT >= 33) {
                v.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_NOTIFICATION))
            } else {
                v.vibrate(effect, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            }
        }.onFailure { Log.w(TAG, "vibration failed", it) }
    }

    /** The app may post the alerts' notification (permission, app switch, and this channel not blocked). */
    fun canNotify(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        if (!NotificationManagerCompat.from(ctx).areNotificationsEnabled()) return false
        return !channelBlocked(ctx)
    }

    private fun channelBlocked(ctx: Context): Boolean =
        ctx.getSystemService(NotificationManager::class.java)?.getNotificationChannel(CHANNEL_ID)
            ?.importance == NotificationManager.IMPORTANCE_NONE

    /** Settings' way to turn them back on: the alerts' channel when only it is blocked, else the app's page. */
    fun openNotificationSettings(ctx: Context) {
        val appOn = NotificationManagerCompat.from(ctx).areNotificationsEnabled()
        val i = if (appOn && channelBlocked(ctx)) {
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_CHANNEL_ID, CHANNEL_ID)
        } else {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        }
        runCatching { ctx.startActivity(i.putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { Log.w(TAG, "no notification settings screen", it) }
    }

    /** High importance (heads-up, wakes a locked phone's notification vibration), silent: a ringing
     *  phone in a meeting would be worse than the miss. The user can add a sound in system settings. */
    private fun ensureChannel(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, ctx.getString(R.string.alerts_title), NotificationManager.IMPORTANCE_HIGH).apply {
                description = ctx.getString(R.string.alerts_channel_desc)
                enableVibration(true)
                vibrationPattern = VIBRATION
                setSound(null, null)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            },
        )
    }

    private fun notify(ctx: Context, a: Alert) {
        if (!canNotify(ctx)) return
        runCatching {
            ensureChannel(ctx)
            val title = ctx.getString(R.string.alerts_heard, a.keywords.joinToString(", "), ReaderProtocol.formatTs(a.startSec.toInt()))
            val open = Intent(ctx, studio.primeminutes.MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_RUN, a.run).putExtra(EXTRA_SEC, a.startSec)
            val pi = PendingIntent.getActivity(ctx, NOTIFICATION_ID, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            // A secure lock screen set to hide sensitive content shows this instead of the meeting's words.
            val public = NotificationCompat.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_primeminutes)
                .setContentTitle(ctx.getString(R.string.alerts_heard_public))
                .build()
            val n = NotificationCompat.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_primeminutes)
                .setContentTitle(title)
                .setContentText(a.text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(a.text))
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setVibrate(VIBRATION)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(public)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            @Suppress("MissingPermission")   // canNotify above
            NotificationManagerCompat.from(ctx).notify(NOTIFICATION_ID, n)
        }.onFailure { Log.w(TAG, "alert notification failed", it) }
    }

    fun cancelNotification(ctx: Context) {
        runCatching { NotificationManagerCompat.from(ctx).cancel(NOTIFICATION_ID) }
    }

    /**
     * The recording pipeline's way in (PipelineHost.keywordAlerts). [ctx] is the service: its strings
     * follow the language chosen in Settings. Nothing here touches [ctx] before the first recording.
     */
    class Sink(private val ctx: Context) : KeywordAlertSink {
        private val folder by lazy { PeopleStore.fold(ctx) }
        override fun words() = KeywordAlerts.config(ctx).value.words
        override fun fold(text: String) = folder(text)
        override fun begin(run: Long) = KeywordAlerts.begin(run)
        override fun alert(run: Long, hit: KeywordAlertMatcher.Hit) = KeywordAlerts.alert(ctx, run, hit)
        override fun end(run: Long) = KeywordAlerts.end(run)
        override fun failed(t: Throwable) { Log.w(TAG, "keyword alerts stopped for this recording", t) }
    }
}
