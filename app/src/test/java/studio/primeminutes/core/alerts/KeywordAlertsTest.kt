package studio.primeminutes.core.alerts

import android.Manifest
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.Vibrator
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowVibrator
import studio.primeminutes.service.stringlessContext

/**
 * Where an alert goes (#53): the capture screen in front → vibration + chip, no notification; anywhere
 * else → a high-importance notification that opens that line; notifications denied → the chip only.
 */
@RunWith(RobolectricTestRunner::class)
class KeywordAlertsTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private lateinit var ctx: Context
    private val nm get() = app.getSystemService(NotificationManager::class.java)
    private val hit = KeywordAlertMatcher.Hit(listOf("Luigi"), index = 7, startSec = 754.2, text = "Luigi, can you take it?")

    @Before fun setUp() {
        ctx = stringlessContext(app)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(app.getSystemService(PowerManager::class.java)).turnScreenOn(true)
        ShadowVibrator.reset()
        KeywordAlerts.begin(RUN)
    }

    @After fun tearDown() {
        KeywordAlerts.captureShown(ctx, false)
        KeywordAlerts.end(RUN)
    }

    private fun vibrated() = shadowOf(app.getSystemService(Vibrator::class.java)).isVibrating

    @Test fun onTheCaptureScreenItVibratesAndShowsTheChip() {
        KeywordAlerts.captureShown(ctx, true)
        KeywordAlerts.alert(ctx, RUN, hit)
        assertTrue("vibrated", vibrated())
        assertEquals(0, shadowOf(nm).size())
        val chip = KeywordAlerts.latest.value!!
        assertEquals(listOf("Luigi"), chip.keywords)
        assertEquals(754.2, chip.startSec, 0.0)
    }

    @Test fun elsewhereItPostsAHighImportanceNotificationOpeningThatLine() {
        KeywordAlerts.alert(ctx, RUN, hit)
        assertFalse(vibrated())
        val n = shadowOf(nm).getNotification(KeywordAlerts.NOTIFICATION_ID)
        assertNotNull(n)
        assertEquals(KeywordAlerts.CHANNEL_ID, n.channelId)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, nm.getNotificationChannel(KeywordAlerts.CHANNEL_ID).importance)
        val open = shadowOf(n.contentIntent).savedIntent
        assertEquals(RUN, open.getLongExtra(KeywordAlerts.EXTRA_RUN, 0L))
        assertEquals(754.2, open.getDoubleExtra(KeywordAlerts.EXTRA_SEC, 0.0), 0.0)
        // The chip is kept too: back on the capture screen, the user sees what buzzed.
        assertNotNull(KeywordAlerts.latest.value)
    }

    @Test fun withTheScreenOffItNotifiesEvenIfTheCaptureScreenIsUp() {
        KeywordAlerts.captureShown(ctx, true)
        shadowOf(app.getSystemService(PowerManager::class.java)).turnScreenOn(false)
        KeywordAlerts.alert(ctx, RUN, hit)
        assertNotNull(shadowOf(nm).getNotification(KeywordAlerts.NOTIFICATION_ID))
    }

    @Test fun notificationsDeniedTheChipStillWorks() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(KeywordAlerts.canNotify(ctx))
        KeywordAlerts.alert(ctx, RUN, hit)
        assertEquals(0, shadowOf(nm).size())
        assertNotNull(KeywordAlerts.latest.value)
        // And on the capture screen it vibrates as usual.
        KeywordAlerts.captureShown(ctx, true)
        KeywordAlerts.alert(ctx, RUN, hit.copy(startSec = 800.0))
        assertTrue(vibrated())
    }

    @Test fun notificationsSwitchedOffOrChannelBlockedCountAsDenied() {
        assertTrue(KeywordAlerts.canNotify(ctx))
        shadowOf(nm).setNotificationsEnabled(false)
        assertFalse(KeywordAlerts.canNotify(ctx))
        shadowOf(nm).setNotificationsEnabled(true)
        // The user blocked only this channel in the system settings.
        nm.createNotificationChannel(NotificationChannel(KeywordAlerts.CHANNEL_ID, "alerts", NotificationManager.IMPORTANCE_NONE))
        assertFalse(KeywordAlerts.canNotify(ctx))
        KeywordAlerts.alert(ctx, RUN, hit)
        assertEquals(0, shadowOf(nm).size())
        assertNotNull("the chip still shows it", KeywordAlerts.latest.value)
    }

    @Test fun showingTheCaptureScreenWithdrawsTheNotification() {
        KeywordAlerts.alert(ctx, RUN, hit)
        assertEquals(1, shadowOf(nm).size())
        KeywordAlerts.captureShown(ctx, true)
        assertEquals(0, shadowOf(nm).size())
    }

    @Test fun anotherRecordingsAlertsAndJumpsAreIgnored() {
        KeywordAlerts.alert(ctx, RUN + 1, hit)
        assertNull(KeywordAlerts.latest.value)
        assertFalse(KeywordAlerts.requestJump(RUN + 1, 3.0))
        assertTrue(KeywordAlerts.requestJump(RUN, 3.0))
        KeywordAlerts.end(RUN)
        assertNull("the recording is over: no jump left", KeywordAlerts.jump.value)
        assertFalse(KeywordAlerts.requestJump(RUN, 3.0))
    }

    @Test fun theNotificationsIntentAsksForTheJumpOnce() {
        val i = Intent().putExtra(KeywordAlerts.EXTRA_RUN, RUN).putExtra(KeywordAlerts.EXTRA_SEC, 754.2)
        assertTrue(KeywordAlerts.fromIntent(i))
        val j = KeywordAlerts.jump.value!!
        assertEquals(754.2, j.sec, 0.0)
        KeywordAlerts.consumeJump(j)
        assertNull(KeywordAlerts.jump.value)
        assertFalse("consumed: a recreation does not replay it", KeywordAlerts.fromIntent(i))
        assertFalse(KeywordAlerts.fromIntent(Intent()))
        assertFalse(KeywordAlerts.fromIntent(null))
    }

    @Test fun settingsKeepTheNameAndAListWithoutBlanksOrRepeats() {
        KeywordAlerts.save(ctx, KeywordAlerts.Config(name = "Luigi ", keywords = listOf("budget", " ", "budget ", "預算")))
        val c = KeywordAlerts.config(ctx).value
        assertEquals("Luigi ", c.name)   // kept as typed (the field is mid-edit)
        assertEquals(listOf("budget", "預算"), c.keywords)
        assertEquals(listOf("Luigi", "budget", "預算"), c.words)
        val p = app.getSharedPreferences("primeminutes_alerts", Context.MODE_PRIVATE)
        assertEquals("budget\n預算", p.getString("keywords", null))
        KeywordAlerts.save(ctx, KeywordAlerts.Config())
        assertTrue("both empty: off", KeywordAlerts.config(ctx).value.words.isEmpty())
    }

    private companion object { const val RUN = 1_765_000_000_000L }
}
