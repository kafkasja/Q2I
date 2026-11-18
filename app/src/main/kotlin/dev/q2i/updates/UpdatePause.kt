package dev.q2i.updates

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Process
import android.os.SystemClock
import dev.q2i.core.PauseServiceState
import dev.q2i.core.PauseStatus
import dev.q2i.core.UpdatePolicy
import dev.q2i.core.UpdateStore
import kotlinx.coroutines.delay
import java.io.File
import java.time.Instant

/** Shared helpers for the system update pause (main process and the `:vpn` process). */
object UpdatePause {
    const val ACTION_SYNC = "dev.q2i.action.UPDATE_PAUSE_SYNC"
    const val VPN_PROCESS_SUFFIX = ":vpn"

    /** Device-protected `files/state`, readable before the user unlocks after a restart. */
    fun dir(context: Context): File = File(context.createDeviceProtectedStorageContext().filesDir, "state")

    /** The pause service's own store (it never writes updates.json, so no mirror). */
    fun serviceStore(context: Context): UpdateStore = UpdateStore(dir(context))

    /** Asks the service to match updates.json (start, keep, or stop the tunnel). */
    fun sync(context: Context): Result<Unit> = runCatching {
        context.startService(Intent(context, UpdatePauseService::class.java).setAction(ACTION_SYNC))
            ?: error("The update pause service is missing")
        Unit
    }

    /** True when a VPN network owned by Q2I exists (the status file can be stale after a crash). */
    fun isTunnelUp(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        @Suppress("DEPRECATION")
        return cm.allNetworks.any { n ->
            cm.getNetworkCapabilities(n)?.let {
                it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && it.ownerUid == Process.myUid()
            } == true
        }
    }

    /**
     * Polls the status file until the service wrote a state in [want] at or after [after], or [timeoutMs] passes;
     * returns the last status read (possibly an older one when the service didn't answer in time).
     */
    suspend fun await(context: Context, want: Set<PauseServiceState>, after: Instant, timeoutMs: Long = 5_000): PauseStatus {
        val store = serviceStore(context)
        val end = SystemClock.elapsedRealtime() + timeoutMs
        fun fresh(s: PauseStatus) = s.state in want && s.at?.let(UpdatePolicy::instant)?.let { !it.isBefore(after) } == true
        var s = store.readStatus()
        while (!fresh(s) && SystemClock.elapsedRealtime() < end) {
            delay(250)
            s = store.readStatus()
        }
        return s
    }
}
