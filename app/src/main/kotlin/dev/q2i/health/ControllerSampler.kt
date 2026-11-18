package dev.q2i.health

import android.content.Context
import android.os.PowerManager
import android.util.Log
import dev.q2i.container
import dev.q2i.core.ControllerAnalyzer
import dev.q2i.core.ControllerBattery
import dev.q2i.core.DiagCommand
import dev.q2i.core.DiagParsers
import dev.q2i.footprint.FootprintPrefs

import kotlinx.coroutines.CancellationException

/**
 * Controller battery history. Reads `dumpsys OVRRemoteService` from the periodic job at most once an hour and only
 * while the headset is awake (asleep, the controllers aren't connected and the value can't change), plus for free
 * whenever Health or a game session reads it anyway. Readings are stored only when they change.
 */
object ControllerSampler {
    private const val MIN_INTERVAL_MS = 60 * 60_000L
    private const val KEY_AT = "controllersReadAt"

    suspend fun maybeSample(context: Context) {
        try {
            if (!FootprintPrefs.controllerCheck(context)) return
            val power = context.getSystemService(PowerManager::class.java)
            if (power?.isInteractive != true) return
            val prefs = context.getSharedPreferences("q2i", Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            if (now - prefs.getLong(KEY_AT, 0L) < MIN_INTERVAL_MS) return
            prefs.edit().putLong(KEY_AT, now).apply()
            val out = context.container.diagnostics.read(DiagCommand.CONTROLLERS) ?: return
            record(context, DiagParsers.controllers(out.stdout))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Q2I", "Controller sample failed", e)
        }
    }

    /** Stores readings taken elsewhere (Health refresh, session end). Never throws. */
    fun record(context: Context, controllers: List<ControllerBattery>) {
        if (controllers.isEmpty()) return
        runCatching { HealthFiles.controllers(context).record(ControllerAnalyzer.readings(controllers, System.currentTimeMillis() / 1000)) }
            .onFailure { Log.w("Q2I", "Could not store controller levels", it) }
    }
}
