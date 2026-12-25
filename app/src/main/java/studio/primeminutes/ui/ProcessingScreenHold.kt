package studio.primeminutes.ui

import android.provider.Settings
import android.view.Window
import android.view.WindowManager.LayoutParams
import kotlinx.coroutines.delay
import studio.primeminutes.core.power.PowerPolicy
import studio.primeminutes.core.power.PowerState

/**
 * Keeps the screen on, dimmed, while a meeting is processed: with the screen off Android moves the
 * app to the small cores and the same work takes 2 to 4 times longer. Only in front and on the charger;
 * in every other case the screen follows the phone's own timeout. Same mechanism as the capture screen
 * ([android.view.View.setKeepScreenOn]), on the decor view: the two requests do not undo each other.
 */
internal class ProcessingScreenHold(
    private val window: Window,
    private val focused: () -> Boolean = { window.decorView.hasWindowFocus() },
    private val now: () -> Long,
) {
    private var touchedAt = now()

    /** Applies the rule until cancelled, then gives the screen back. Runs while the app is in front. */
    suspend fun run(power: () -> PowerState) {
        try {
            while (true) {
                // No window focus: another app of a split screen, the notification shade, a dialog of
                // ours (its touches do not reach the Activity, so nothing would undo the dimming).
                val hold = holds(processing = true, inFront = focused(), power())
                apply(hold, dimAfterMs())
                delay(CHECK_MS)
            }
        } finally {
            apply(hold = false, dimAfterMs = 0)
        }
    }

    /** The user touched the screen or a key: back to their own brightness. */
    fun touched() {
        touchedAt = now()
        setBrightness(LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
    }

    fun apply(hold: Boolean, dimAfterMs: Long) {
        window.decorView.keepScreenOn = hold
        // While released (a dialog, the notification shade) the user may be reading: the delay starts afterwards.
        if (!hold) touchedAt = now()
        val dim = hold && now() - touchedAt >= dimAfterMs
        setBrightness(if (dim) LayoutParams.BRIGHTNESS_OVERRIDE_OFF else LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
    }

    private fun setBrightness(value: Float) {
        if (window.attributes.screenBrightness != value) window.attributes = window.attributes.apply { screenBrightness = value }
    }

    /** Dims when the phone would have turned the screen off, within a minute at most. */
    private fun dimAfterMs(): Long =
        dimAfterMs(Settings.System.getInt(window.context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, MAX_BRIGHT_MS.toInt()))

    companion object {
        private const val CHECK_MS = 2_000L
        private const val MAX_BRIGHT_MS = 60_000L

        /** Whether the screen is kept on. A phone that is too hot turns it off as usual. */
        fun holds(processing: Boolean, inFront: Boolean, power: PowerState): Boolean =
            processing && inFront && power.charging && power.thermalStatus < PowerPolicy.SEVERE

        fun dimAfterMs(screenTimeoutMs: Int): Long =
            if (screenTimeoutMs <= 0) MAX_BRIGHT_MS else screenTimeoutMs.toLong().coerceAtMost(MAX_BRIGHT_MS)
    }
}
