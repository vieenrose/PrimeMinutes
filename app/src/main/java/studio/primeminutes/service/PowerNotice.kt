package studio.primeminutes.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import studio.primeminutes.MainActivity
import studio.primeminutes.R

/** The dismissible "paused to save battery" heads-up (PM-25). */
internal object PowerNotice {
    private const val ID = 4210

    fun post(context: Context) = postOpenAppNotice(context, ID, context.getString(R.string.svc_paused_battery))
}

private const val NOTICE_CHANNEL = "primeminutes_power"

/** A dismissible notification about the queue; a tap opens the app. */
internal fun postOpenAppNotice(context: Context, id: Int, text: String) {
    runCatching {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(NOTICE_CHANNEL, context.getString(R.string.app_name), NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(
            context, id, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        nm.notify(id, Notification.Builder(context, NOTICE_CHANNEL)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setSmallIcon(R.drawable.ic_stat_primeminutes)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build())
    }
}
