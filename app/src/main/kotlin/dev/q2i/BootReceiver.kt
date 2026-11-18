package dev.q2i

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.q2i.bridge.BridgeState
import dev.q2i.core.LogBy
import dev.q2i.core.LogKind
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
        val c = context.container
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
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
        // Wireless debugging needs a few seconds after unlock before it is advertised.
        var state = c.bridge.connect()
        repeat(2) {
            if (state is BridgeState.Connected) return@repeat
            delay(5_000)
            state = c.bridge.connect()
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
    }
}
