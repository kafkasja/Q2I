package dev.q2i.updates

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log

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

    /**
     * Asks the service to match updates.json (start, keep, or stop the tunnel). When nothing should be paused and
     * the `:vpn` process isn't running, there is nothing to stop: the status is written here instead, so the
     * process (about 40 MB) is never started just to say "stopped".
     */
    fun sync(context: Context): Result<Unit> = runCatching {
        if (!needsService(context)) {
            val now = Instant.now().toString()
            serviceStore(context).writeStatus(PauseStatus(PauseServiceState.STOPPED, now, at = now))
            return@runCatching
        }
        context.startService(Intent(context, UpdatePauseService::class.java).setAction(ACTION_SYNC))
            ?: error("The update pause service is missing")
        Unit
    }

    /** Unreadable settings go to the service, which reports the error as before. */
    private fun needsService(context: Context): Boolean {
        val config = runCatching { serviceStore(context).readConfigOrNull() }.getOrNull() ?: return true
        return PauseRules.shouldBlock(config, Instant.now(), Build.FINGERPRINT) || vpnProcessRunning(context)
    }

    /** The `:vpn` process exists (only Q2I's own processes are listed to it). */
    fun vpnProcessRunning(context: Context): Boolean =
        context.getSystemService(ActivityManager::class.java)?.runningAppProcesses.orEmpty()
            .any { it.processName == context.packageName + VPN_PROCESS_SUFFIX }

    /**
     * In the `:vpn` process only: ends the process shortly after nothing runs in it any more (no pause service, no
     * starter, [extraIdle] true). Android would otherwise keep it cached, holding about 40 MB, until it needs memory.
     */
    fun exitWhenIdle(extraIdle: () -> Boolean = { true }) {
        if (!Application.getProcessName().endsWith(VPN_PROCESS_SUFFIX)) return
        Handler(Looper.getMainLooper()).postDelayed({
            if (!UpdatePauseService.alive && extraIdle()) {
                Log.i("Q2I", "Update pause process idle; ending it")
                Process.killProcess(Process.myPid())
            }
        }, EXIT_DELAY_MS)
    }

    /** Lets a finishing receiver or service report back to Android before the process ends. */
    private const val EXIT_DELAY_MS = 2_000L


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
