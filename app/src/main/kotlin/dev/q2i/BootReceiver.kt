package dev.q2i

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import dev.q2i.bridge.BridgeState
import dev.q2i.core.LogBy
import dev.q2i.core.LogKind
import dev.q2i.core.SampleReason
import dev.q2i.core.UpdateCommands
import dev.q2i.core.UpdatePolicy
import dev.q2i.core.formatBytes
import dev.q2i.updates.UpdatePause
import kotlinx.coroutines.CancellationException
import dev.q2i.health.BatterySampler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * After a restart: reconnect the bridge (wireless debugging first) and check that nothing Q2I
 * changed was switched back on. Disabled packages and standby buckets survive reboots, so this
 * mostly catches OS updates.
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
            try {
                // Update now ends with a new build or after 24 h; then make sure the pause is running if it should be.
                try {
                    c.updates.settle(Build.FINGERPRINT, LogBy.boot)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    c.engine.log(LogKind.error, null, "Update pause check after restart failed: ${e.message}", LogBy.boot, false)
                }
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
                withTimeoutOrNull(50_000) { check(c) }
                    ?: c.engine.log(LogKind.info, null, "Drift check after restart timed out", LogBy.boot, false)
            } catch (e: Exception) {
                c.engine.log(LogKind.error, null, "Drift check after restart failed: ${e.message}", LogBy.boot, false)
            } finally {
                pending.finish()
            }
        }
    }

    private suspend fun check(c: AppContainer) {
        // The one place besides an explicit Reconnect where Q2I may switch wireless debugging on
        // (the user can turn that off in Settings). It needs a few seconds after unlock before it
        // is advertised.
        val enable = c.autoReconnect
        var state = c.bridge.connect(enableWireless = enable)
        repeat(2) {
            if (state is BridgeState.Connected) return@repeat
            delay(5_000)
            state = c.bridge.connect(enableWireless = enable)
        }
        if (state !is BridgeState.Connected) {
            c.engine.log(LogKind.info, null, "Bridge unavailable after restart", LogBy.boot, false)
            return
        }
        val drift = c.engine.checkDrift()
        when {
            drift.isEmpty() -> c.engine.log(LogKind.drift, null, "Checked after restart: everything is as Q2I left it", LogBy.boot, true)
            c.autoReapply -> c.engine.reapply(drift, LogBy.boot)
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
        // Game settings reset with every restart: put the all-games profile back (PerfEngine logs each prop).
        runCatching { c.perf.reapplyAtBoot() }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            c.engine.log(LogKind.error, null, "Could not put game settings back after restart: ${it.message}", LogBy.boot, false)
        }
    }
}
