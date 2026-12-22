package studio.primeminutes.core.power

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager

/** What the phone allows the summarizer to do right now (PM-25). [batteryPct] null = unknown. */
data class PowerState(val thermalStatus: Int = 0, val batteryPct: Int? = null, val charging: Boolean = false)

/** The summary stopped between two stages to save the battery: the meeting stays queued, nothing failed. */
class PowerPause : Exception("paused: battery low")

object PowerPolicy {
    /** PowerManager.THERMAL_STATUS_SEVERE. */
    const val SEVERE = 3
    const val THROTTLE_PCT = 15
    const val PAUSE_PCT = 5
    private const val THROTTLED_THREADS = 2

    /** The LLM's thread count: capped when the phone is hot, or low on battery and unplugged. */
    fun llmThreads(base: Int, s: PowerState): Int =
        if (s.thermalStatus >= SEVERE || unpluggedBelow(s, THROTTLE_PCT)) minOf(base, THROTTLED_THREADS) else base

    fun shouldPause(s: PowerState): Boolean = unpluggedBelow(s, PAUSE_PCT)

    private fun unpluggedBelow(s: PowerState, pct: Int) = !s.charging && s.batteryPct != null && s.batteryPct < pct

    /** The phone's state now; anything unreadable counts as unrestricted. */
    fun read(context: Context): PowerState = runCatching {
        val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.currentThermalStatus ?: 0
        } else 0
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        PowerState(
            thermalStatus = thermal,
            batteryPct = if (level >= 0 && scale > 0) level * 100 / scale else null,
            charging = (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0,
        )
    }.getOrDefault(PowerState())
}
