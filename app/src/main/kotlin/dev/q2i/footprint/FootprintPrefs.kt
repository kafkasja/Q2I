package dev.q2i.footprint

import android.content.Context
import android.content.SharedPreferences
import dev.q2i.core.HistoryInterval
import dev.q2i.core.ShellSpeed
import dev.q2i.core.WirelessMode
import dev.q2i.health.BatterySampler

/**
 * The user's controls over Q2I's own background work (Settings → Q2I's own battery and memory use). Stored in the
 * app's preferences; each setter applies the change right away (no restart, no reopening).
 */
object FootprintPrefs {
    private const val PREFS = "q2i"
    private const val KEY_SHELL_SPEED = "shellSpeed"
    private const val KEY_HISTORY = "historyInterval"
    private const val KEY_CONTROLLERS = "controllerCheck"
    private const val KEY_FRAMES = "frameReport"
    private const val KEY_WIRELESS = "wirelessMode"

    private fun prefs(context: Context): SharedPreferences = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Read by the Shell mode watcher before every wait, so a change applies from the next read on. */
    fun shellSpeed(context: Context): ShellSpeed = ShellSpeed.of(prefs(context).getString(KEY_SHELL_SPEED, null))

    fun setShellSpeed(context: Context, v: ShellSpeed) {
        prefs(context).edit().putString(KEY_SHELL_SPEED, v.key).apply()
    }

    fun history(context: Context): HistoryInterval = HistoryInterval.of(prefs(context).getString(KEY_HISTORY, null))

    /** Reschedules (or cancels) the periodic job. Call off the main thread. */
    fun setHistory(context: Context, v: HistoryInterval) {
        prefs(context).edit().putString(KEY_HISTORY, v.key).apply()
        BatterySampler.schedule(context)
    }

    fun controllerCheck(context: Context): Boolean = prefs(context).getBoolean(KEY_CONTROLLERS, true)

    /** Call off the main thread. */
    fun setControllerCheck(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_CONTROLLERS, on).apply()
        BatterySampler.schedule(context)
    }

    /** Frame-rate report during games started from Q2I (reads the system log every 4 minutes). */
    fun frameReport(context: Context): Boolean = prefs(context).getBoolean(KEY_FRAMES, true)

    fun setFrameReport(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_FRAMES, on).apply()
    }

    fun wirelessMode(context: Context): WirelessMode = WirelessMode.of(prefs(context).getString(KEY_WIRELESS, null))

    /** Call off the main thread. */
    fun setWirelessMode(context: Context, v: WirelessMode) {
        prefs(context).edit().putString(KEY_WIRELESS, v.key).apply()
        WirelessKeeper.modeChanged(context)
    }
}
