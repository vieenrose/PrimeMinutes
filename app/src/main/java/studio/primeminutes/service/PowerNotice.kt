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
    private const val CHANNEL = "primeminutes_power"
    private const val ID = 4210

    fun post(context: Context) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.app_name), NotificationManager.IMPORTANCE_DEFAULT))
            val open = PendingIntent.getActivity(
                context, ID, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val text = context.getString(R.string.svc_paused_battery)
            nm.notify(ID, Notification.Builder(context, CHANNEL)
                .setContentTitle(context.getString(R.string.app_name))
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setSmallIcon(R.drawable.ic_stat_primeminutes)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build())
        }
    }
}
