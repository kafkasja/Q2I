package dev.q2i

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.PersistableBundle
import android.util.Log
import dev.q2i.bridge.BridgeState
import dev.q2i.core.LogBy
import dev.q2i.core.LogKind
import dev.q2i.core.SampleReason
import dev.q2i.core.UpdateCommands
import dev.q2i.core.UpdatePolicy
import dev.q2i.core.formatBytes
import dev.q2i.health.BatterySampler
import dev.q2i.updates.UpdateCheck
import dev.q2i.updates.UpdatePause
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * After a restart: the update pause, the battery history, then reconnect the bridge (wireless debugging first) and
 * put the all-games settings back right away. The slower checks (drift, Meta's app updates, downloads while paused)
 * run in [BootCheckJobService], outside the receiver's time limit.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            // Built here, not on the main thread: the container parses the catalog and reads state files.
            val c = try {
                context.container
            } catch (e: Exception) {
                pending.finish()
                throw e
            }
            var reapplied = false
            try {
                // Update now ends with a new build or after 24 h; then make sure the pause is running if it should be.
                UpdateCheck.settle(context, LogBy.boot)
                if (UpdatePolicy.blocks(c.updates.config())) {
                    UpdatePause.sync(context).onFailure {
                        c.engine.log(LogKind.error, UpdateCommands.UPDATER, "Could not start the update pause after restart: ${it.message}", LogBy.boot, false)
                    }
                }
                // A game's props are gone after a restart (with or without the connection): a stale session record
                // must not trigger a restore of nothing.
                runCatching { c.perf.forgetSession() }.onFailure { Log.w("Q2I", "Could not clear the game session record", it) }
                BatterySampler.record(context, SampleReason.BOOT)
                BatterySampler.schedule(context)
                reapplied = withTimeoutOrNull(REAPPLY_BUDGET_MS) { BootChecks.connectAndReapply(c, attempts = 3) } == true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                c.engine.log(LogKind.error, null, "Check after restart failed: ${e.message}", LogBy.boot, false)
            } finally {
                BootCheckJobService.schedule(context, reapplied)
                pending.finish()
            }
        }
    }

    private companion object {
        /** The receiver has about 60 s in all; the rest of the checks run in the job. */
        const val REAPPLY_BUDGET_MS = 40_000L
    }
}

internal object BootChecks {
    /**
     * Connects (the one place besides an explicit Reconnect where Q2I may switch wireless debugging on; it needs a
     * few seconds after unlock before it is advertised), then puts the all-games settings back: they reset with
     * every restart. True when the settings were replayed.
     */
    suspend fun connectAndReapply(c: AppContainer, attempts: Int): Boolean {
        if (!connect(c, attempts)) return false
        // PerfEngine logs each prop.
        try {
            c.perf.reapplyAtBoot()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            c.engine.log(LogKind.error, null, "Could not put game settings back after restart: ${e.message}", LogBy.boot, false)
        }
        // Recording quality resets with every restart too.
        try {
            c.captureQuality.reapplyAtBoot()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            c.engine.log(LogKind.error, null, "Could not put recording quality back after restart: ${e.message}", LogBy.boot, false)
        }
        return true
    }

    suspend fun connect(c: AppContainer, attempts: Int): Boolean {
        val enable = c.autoReconnect
        var state = c.bridge.connect(enableWireless = enable)
        repeat(attempts - 1) {
            if (state is BridgeState.Connected) return true
            delay(5_000)
            state = c.bridge.connect(enableWireless = enable)
        }
        return state is BridgeState.Connected
    }

    /** Disabled packages and standby buckets survive restarts, so this mostly catches OS updates. */
    suspend fun driftAndUpdates(c: AppContainer) {
        val drift = c.engine.checkDrift()
        when {
            drift.isEmpty() -> c.engine.log(LogKind.drift, null, "Checked after restart: everything is as Q2I left it", LogBy.boot, true)
            c.autoReapply && c.engine.mayAutoReapply(c.vrosBuild) -> c.engine.reapply(drift, LogBy.boot)
            else -> drift.forEach {
                c.engine.log(LogKind.drift, it.pkg, "${it.label} was ${it.actual} after restart", LogBy.boot, true)
            }
        }
        // Meta's installer may switch its automatic updates back on (its own update, or an OS update).
        val appDrift = c.updates.appUpdateDrift()
        if (appDrift.isNotEmpty()) {
            if (c.autoReapply) c.updates.reapplyAppUpdates(appDrift, LogBy.boot)
            else c.engine.log(LogKind.drift, UpdateCommands.OCMS, "Meta switched automatic app updates back on after restart", LogBy.boot, true)
        }
        c.updates.downloadedWhilePaused()
            ?.takeIf { it >= UpdatePolicy.STAGED_MIN_BYTES && UpdatePolicy.blocks(c.updates.config()) }
            ?.let {
                c.engine.log(
                    LogKind.info, UpdateCommands.UPDATER,
                    "Meta downloaded a system update (${formatBytes(it)}) while updates were paused; it installs at the next restart",
                    LogBy.boot, false,
                )
            }
    }
}

/** The slow part of the after-restart check; scheduled by [BootReceiver] to run right away. */
class BootCheckJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onStartJob(params: JobParameters): Boolean {
        val reapplied = params.extras.getBoolean(EXTRA_REAPPLIED, false)
        scope.launch {
            val c = applicationContext.container
            try {
                val done = withTimeoutOrNull(BUDGET_MS) {
                    val connected = if (reapplied) BootChecks.connect(c, attempts = 3) else BootChecks.connectAndReapply(c, attempts = 3)
                    if (!connected) {
                        c.engine.log(LogKind.info, null, "Bridge unavailable after restart", LogBy.boot, false)
                    } else {
                        // Do not disturb survives a restart; a game that left it on has no session any more.
                        c.launcher.repairQuiet()
                        BootChecks.driftAndUpdates(c)
                    }
                }
                if (done == null) c.engine.log(LogKind.info, null, "Drift check after restart timed out", LogBy.boot, false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                c.engine.log(LogKind.error, null, "Drift check after restart failed: ${e.message}", LogBy.boot, false)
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

    companion object {
        const val JOB_ID = 4203
        private const val EXTRA_REAPPLIED = "reapplied"
        private const val BUDGET_MS = 5 * 60_000L

        fun schedule(context: Context, reapplied: Boolean) {
            val js = context.getSystemService(JobScheduler::class.java) ?: return
            val job = JobInfo.Builder(JOB_ID, ComponentName(context, BootCheckJobService::class.java))
                .setOverrideDeadline(5_000)
                .setExtras(PersistableBundle().apply { putBoolean(EXTRA_REAPPLIED, reapplied) })
                .build()
            val ok = runCatching { js.schedule(job) == JobScheduler.RESULT_SUCCESS }.getOrDefault(false)
            if (!ok) Log.w("Q2I", "Could not schedule the check after restart")
        }
    }
}
