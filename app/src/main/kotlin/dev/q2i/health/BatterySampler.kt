package dev.q2i.health

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import dev.q2i.container
import dev.q2i.core.BatteryNow
import dev.q2i.core.BatterySample
import dev.q2i.core.SampleReason
import dev.q2i.core.LogBy
import dev.q2i.core.OsUpdateMode
import dev.q2i.core.QuietMode
import dev.q2i.core.HistoryInterval
import dev.q2i.core.SampleSchedule
import dev.q2i.footprint.FootprintPrefs
import dev.q2i.footprint.OwnFootprint

import dev.q2i.bridge.BridgeState
import dev.q2i.updates.UpdateCheck
import dev.q2i.updates.UpdatePause
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * Battery history: one sample every 15 minutes by default (JobScheduler; 30 or 60 minutes or off in Settings), at
 * boot, at app start and when the level or the plug state changes while Q2I's process is alive. No wakelock, no
 * system connection, no network. Off: no samples at all (and so no standby report); the job then runs only for the
 * hourly controller check, or not at all.
 */
object BatterySampler {
    const val JOB_ID = 4201
    private const val TAG = "Q2I"

    /** Battery history is switched on (any interval). */
    fun enabled(context: Context): Boolean = FootprintPrefs.history(context) != HistoryInterval.OFF

    /**
     * Idempotent: makes the periodic job match the settings (battery history interval, controller check). Leaves a
     * job with the right period alone, replaces one with another period, and cancels it when nothing needs it.
     */
    fun schedule(context: Context) {
        val js = context.getSystemService(JobScheduler::class.java) ?: return
        val minutes = SampleSchedule.periodMinutes(FootprintPrefs.history(context), FootprintPrefs.controllerCheck(context))
        val pending = js.getPendingJob(JOB_ID)
        if (minutes == null) {
            if (pending != null) js.cancel(JOB_ID)
            return
        }
        val period = minutes * 60_000L
        if (pending != null && pending.intervalMillis == period) return
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, SampleJobService::class.java))
            .setPeriodic(period, period / 3)
            .setPersisted(true)
            .build()
        if (js.schedule(job) != JobScheduler.RESULT_SUCCESS) Log.w(TAG, "Could not schedule the battery sampler")
    }

    /** The current battery state from the sticky broadcast and BatteryManager; null when the level is unknown. */
    fun now(context: Context): BatteryNow? = runCatching {
        val sticky = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
        fromIntent(context, sticky)
    }.getOrNull()

    private fun fromIntent(context: Context, i: Intent): BatteryNow? {
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return null
        val bm = context.getSystemService(BatteryManager::class.java)
        fun prop(id: Int): Long? = bm?.getLongProperty(id)?.takeIf { it != 0L && it != Long.MIN_VALUE }
        return BatteryNow(
            levelPct = level * 100 / scale,
            plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0,
            charging = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1) == BatteryManager.BATTERY_STATUS_CHARGING,
            currentUa = bm?.let(::currentOf),
            chargeCounterUah = prop(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)?.takeIf { it > 0 },
            voltageMv = i.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1).takeIf { it > 0 },
            tempDeciC = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE },
            cycleCount = i.getIntExtra(BatteryManager.EXTRA_CYCLE_COUNT, -1).takeIf { it >= 0 },
            health = i.getIntExtra(BatteryManager.EXTRA_HEALTH, -1).takeIf { it > 0 },
        )
    }

    /**
     * Live current in µA (abs not applied), or null when the headset doesn't report it. 0 is a real reading (full,
     * trickle charging); only the "unsupported" markers count as unknown. Cheap: one binder call.
     */
    fun currentUa(context: Context): Long? = context.getSystemService(BatteryManager::class.java)?.let(::currentOf)

    private fun currentOf(bm: BatteryManager): Long? =
        runCatching { bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) }.getOrNull()
            ?.takeIf { it != Long.MIN_VALUE && it != Int.MIN_VALUE.toLong() }

    /** Android's own "full in" estimate in ms while charging, or null when it doesn't know (-1) or isn't charging. */
    fun chargeTimeRemainingMs(context: Context): Long? =
        runCatching { context.getSystemService(BatteryManager::class.java)?.computeChargeTimeRemaining() }.getOrNull()?.takeIf { it > 0 }

    /** One sample; never throws, null when the level is unknown. */
    fun read(context: Context, reason: SampleReason): BatterySample? = runCatching {
        val n = now(context) ?: return null
        sample(context, n, reason)
    }.getOrNull()

    private fun sample(context: Context, n: BatteryNow, reason: SampleReason): BatterySample {
        val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1).takeIf { it >= 0 }
        val idle = context.getSystemService(PowerManager::class.java)?.isDeviceIdleMode == true
        return BatterySample(
            epochS = System.currentTimeMillis() / 1000,
            elapsedS = SystemClock.elapsedRealtime() / 1000,
            bootCount = boot,
            levelPct = n.levelPct,
            chargeCounterUah = n.chargeCounterUah,
            currentUa = n.currentUa,
            voltageMv = n.voltageMv,
            tempDeciC = n.tempDeciC,
            plugged = n.plugged,
            deviceIdle = idle,
            reason = reason,
        )
    }

    /** Appends a sample to battery.csv on Dispatchers.IO. Failures are logged, never thrown. */
    suspend fun record(context: Context, reason: SampleReason) = withContext(Dispatchers.IO) {
        val s = read(context, reason) ?: return@withContext
        LiveReceiver.remember(s.levelPct, s.plugged)
        // History off: nothing is stored, but the charging reminder still works.
        if (enabled(context)) {
            runCatching { context.container.health.samples.append(s) }
                .onFailure { Log.e(TAG, "Could not write a battery sample", it) }
        }
        ChargeReminder.onBattery(context, s.levelPct, s.plugged)

    }

    /**
     * Registered by Q2IApp while the process lives. ACTION_BATTERY_CHANGED also fires for every temperature or
     * voltage tick; only a level or plug change is recorded.
     */
    class LiveReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_BATTERY_CHANGED) return
            val n = fromIntent(context, intent) ?: return
            val reason = when {
                lastPlugged != null && lastPlugged != n.plugged -> SampleReason.PLUG_CHANGE
                lastLevel != null && lastLevel != n.levelPct -> SampleReason.LEVEL_CHANGE
                else -> {
                    if (lastLevel == null) remember(n.levelPct, n.plugged)
                    return
                }
            }
            remember(n.levelPct, n.plugged)
            val pending = goAsync()
            val app = context.applicationContext
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                try {
                    if (enabled(app)) {
                        runCatching { app.container.health.samples.append(sample(app, n, reason)) }
                            .onFailure { Log.e(TAG, "Could not write a battery sample", it) }
                    }
                    ChargeReminder.onBattery(app, n.levelPct, n.plugged)
                } finally {
                    pending.finish()
                }
            }
        }

        companion object {
            @Volatile private var lastLevel: Int? = null
            @Volatile private var lastPlugged: Boolean? = null

            fun remember(level: Int, plugged: Boolean) {
                lastLevel = level
                lastPlugged = plugged
            }
        }
    }
}

/**
 * Periodic job: one sample, then done. Target: well under 50 ms CPU per run. Also ends an Update now window that is
 * over (only reads updates.json unless one is open), so the pause returns without a restart or Q2I being opened.
 */
class SampleJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onStartJob(params: JobParameters): Boolean {
        scope.launch {
            try {
                BatterySampler.record(applicationContext, SampleReason.PERIODIC)
                ControllerSampler.maybeSample(applicationContext)
                // One binder call: lets Settings show Q2I's own CPU time over the last 24 hours.
                OwnFootprint.snapshot(applicationContext)
                // Once a day: save play time totals (and, with a daily goal, check today's). Usually just one file read.
                runCatching { dev.q2i.playtime.PlaytimeData.onPeriodicJob(applicationContext) }
                    .onFailure { if (it is CancellationException) throw it else Log.w("Q2I", "Play time save failed", it) }
                val updating = runCatching { UpdatePause.serviceStore(applicationContext).readConfig().osMode == OsUpdateMode.UPDATING }
                    .getOrDefault(false)
                if (updating) UpdateCheck.settle(applicationContext, LogBy.drift)
                // Do not disturb left on by a game whose session is gone (Q2I stopped mid-game): put it back.
                if (QuietMode.pendingIn(File(applicationContext.filesDir, "state"))) {
                    val c = applicationContext.container
                    if (c.bridge.state.value !is BridgeState.Connected) {
                        withTimeoutOrNull(QUIET_CONNECT_MS) { c.bridge.connect(enableWireless = false) }
                    }
                    c.launcher.repairQuiet()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("Q2I", "Periodic job failed", e)
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = false

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val QUIET_CONNECT_MS = 30_000L
    }
}
