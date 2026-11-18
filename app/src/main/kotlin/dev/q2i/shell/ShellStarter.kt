package dev.q2i.shell

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import dev.q2i.MainActivity
import dev.q2i.R
import dev.q2i.container
import dev.q2i.core.Commands
import dev.q2i.core.LogBy
import dev.q2i.core.LogKind
import dev.q2i.core.ShellConfig
import dev.q2i.core.ShellGuard
import dev.q2i.core.ShellStart
import dev.q2i.core.ShellStartOutcome
import dev.q2i.core.ShellStartReason
import dev.q2i.core.ShellSwitch
import dev.q2i.core.ShellSync
import dev.q2i.core.ShellTarget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

/**
 * Shell mode: opening Q2I after a restart and when a game ends, the crash guard, and the on/off switch.
 *
 * Every function reads or writes shell.json, so none of them may run on the main thread. The starter component
 * ([ShellStarterReceiver]) is the on/off switch the PC restore script can reach with one `pm disable`; shell.json and
 * the component must agree, and when they don't, Shell mode is off.
 */
object ShellStarter {
    /** Long extra on the start intent: the [ShellStart.id] the target reports back with [markReady]. */
    const val EXTRA_SHELL_START = "shell_start"

    private const val TAG = "Q2I"

    /** How long a plain start may take to show Q2I before the system connection starts it instead. */
    private const val FALLBACK_AFTER_MS = 3_000L

    private const val ALERT_CHANNEL = "shell_alerts"
    private const val ALERT_ID = 5

    /** The newest start id marked ready in this process (the panel runs in the main process, like this code). */
    private val lastReady = MutableStateFlow(0L)

    private fun component(context: Context) = ComponentName(context, ShellStarterReceiver::class.java)

    /** The manifest leaves the component disabled, so only an explicit "enabled" counts. */
    fun componentEnabled(context: Context): Boolean =
        context.packageManager.getComponentEnabledSetting(component(context)) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED

    private fun setComponent(context: Context, on: Boolean) {
        context.packageManager.setComponentEnabledSetting(
            component(context),
            if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP,
        )
    }

    /**
     * shell.json, made to agree with the starter component: switched off from a PC (component disabled) turns
     * Shell mode off; a component left on after Q2I stopped mid-switch is disabled.
     */
    fun sync(context: Context): ShellConfig {
        val c = context.container
        val config = c.shell.read()
        return when (ShellSwitch.sync(config.enabled, componentEnabled(context))) {
            ShellSync.ON, ShellSync.OFF -> config
            ShellSync.SWITCHED_OFF_FROM_PC -> c.shell.update { it.copy(enabled = false) }.also {
                ShellWatchService.stop(context)
                log(context, LogKind.info, "Shell mode was switched off from a PC", LogBy.restore)
            }
            ShellSync.COMPONENT_LEFT_ON -> config.also { setComponent(context, false) }
        }
    }

    /** Settings switch. On: clears the guard, enables the component, starts the watcher. Off: the reverse. */
    fun setEnabled(context: Context, on: Boolean) {
        val c = context.container
        if (on) {
            // Component first, file second: a stop in between leaves "component on, file off", which sync() turns off.
            setComponent(context, true)
            c.shell.update { it.copy(enabled = true, guardTrippedAt = null, starts = emptyList()) }
            ShellWatchService.start(context)
            log(context, LogKind.info, "Shell mode on: Q2I opens after a restart and when you quit a game", LogBy.user)
        } else {
            // File first, component second, for the same reason.
            c.shell.update { it.copy(enabled = false) }
            setComponent(context, false)
            ShellWatchService.stop(context)
            log(context, LogKind.info, "Shell mode off: Horizon Home works as usual", LogBy.user)
        }
    }

    /** Starts the watcher when Shell mode is on and it isn't running (after an app update or a process restart). */
    fun ensureWatching(context: Context) {
        if (ShellWatchService.running) return
        if (sync(context).enabled && context.container.libraryRepo.hasUsageAccess()) ShellWatchService.start(context)
    }

    /**
     * Opens Q2I's Shell mode target. Never throws. Returns false when nothing was started. Suspends up to about
     * 3 s while it waits for Q2I to show (then the system connection starts it instead).
     */
    suspend fun open(context: Context, reason: ShellStartReason, from: String? = null): Boolean {
        val c = context.container
        val id: Long
        try {
            val config = checkGuard(context)
            if (!config.enabled) return false
            if (reason != ShellStartReason.USER && ShellWatchService.front == context.packageName) return false
            val now = c.clock.millis()
            if (!ShellGuard.mayStart(config.starts, now)) {
                Log.i(TAG, "Shell mode: not opening again within ${ShellGuard.MIN_GAP_MS} ms")
                return false
            }
            // The only target this build has. Recorded before the start, so a crash during the start still counts.
            val start = ShellStart(now, reason, ShellTarget.PANEL, ShellStartOutcome.PENDING, from?.takeIf(Commands::isValidPackage))
            val written = c.shell.update { cur ->
                if (cur.enabled && ShellGuard.mayStart(cur.starts, now)) cur.copy(starts = ShellGuard.record(cur.starts, start)) else cur
            }
            if (written.starts.none { it.id == now }) return false
            id = now
        } catch (e: Exception) {
            Log.e(TAG, "Shell mode: could not record the start", e)
            return false
        }

        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            .putExtra(EXTRA_SHELL_START, id)
        val started = runCatching { context.startActivity(intent) }
            .onFailure { Log.w(TAG, "Shell mode: start refused", it) }
            .isSuccess
        // Android can drop a start from the background without an error, so "started" only counts once Q2I shows.
        if (started && withTimeoutOrNull(FALLBACK_AFTER_MS) { lastReady.first { it == id } } != null) return true

        // Fallback: the shell may start activities from the background. Fixed component; the id is a number.
        val cmd = "am start -n ${Commands.requireValid(context.packageName)}/${MainActivity::class.java.name} " +
            "--activity-reorder-to-front --el $EXTRA_SHELL_START $id"
        val r = runCatching { c.bridge.run(cmd) }.getOrNull()
        if (r != null && r.ok && !r.stdout.contains("Error")) {
            Log.i(TAG, "Shell mode: opened through the system connection")
            return true
        }
        Log.w(TAG, "Shell mode: fallback start failed: ${r?.message}")
        runCatching {
            c.shell.update { it.copy(starts = ShellGuard.mark(it.starts, id, ShellStartOutcome.FAILED)) }
            log(context, LogKind.error, "Q2I couldn't open by itself (${reasonText(reason, from, context)})", logBy(reason), ok = false)
            checkGuard(context)
        }.onFailure { Log.e(TAG, "Shell mode: could not record the failed start", it) }
        return false
    }

    /** Called by the target when it shows (MainActivity.onResume with [EXTRA_SHELL_START]). */
    fun markReady(context: Context, id: Long) {
        lastReady.value = id
        val c = context.container
        val start = c.shell.read().starts.firstOrNull { it.id == id } ?: return
        if (start.outcome != ShellStartOutcome.PENDING) return
        c.shell.update { it.copy(starts = ShellGuard.mark(it.starts, id, ShellStartOutcome.READY)) }
        if (start.reason == ShellStartReason.USER) return
        val seconds = (c.clock.millis() - id).coerceAtLeast(0) / 1000.0
        log(
            context, LogKind.info,
            "Opened Q2I ${reasonText(start.reason, start.from, context)} (${String.format(Locale.ROOT, "%.1f", seconds)} s)",
            logBy(start.reason),
        )
    }

    /**
     * Settles pending starts (timeout, or a crash of Q2I's process after the start) and trips the guard when 3 failed
     * within 2 minutes. Called before every open, when the watcher starts and after a start's timeout.
     */
    fun checkGuard(context: Context): ShellConfig {
        val c = context.container
        val synced = sync(context)
        if (!ShellGuard.hasPending(synced.starts) && !(synced.enabled && ShellGuard.shouldTrip(synced.starts, c.clock.millis()))) return synced
        val now = c.clock.millis()
        val crashes = crashTimes(context)
        var tripped = false
        val next = c.shell.update { cur ->
            val settled = ShellGuard.settle(ShellGuard.failCrashed(cur.starts, crashes), now)
            if (cur.enabled && ShellGuard.shouldTrip(settled, now)) {
                tripped = true
                cur.copy(enabled = false, starts = settled, guardTrippedAt = c.clock.instant().toString())
            } else {
                cur.copy(starts = settled)
            }
        }
        if (tripped) {
            runCatching { setComponent(context, false) }.onFailure { Log.e(TAG, "Shell mode: could not disable the starter", it) }
            ShellWatchService.stop(context)
            notifyTripped(context)
            log(context, LogKind.error, "Shell mode turned itself off: Q2I couldn't open 3 times in 2 minutes", LogBy.boot, ok = false)
        }
        return next
    }

    /** Times of crashes and freezes of Q2I's main process (the panel's process), newest five exits. */
    private fun crashTimes(context: Context): List<Long> = runCatching {
        val am = context.getSystemService(ActivityManager::class.java)
        am.getHistoricalProcessExitReasons(context.packageName, 0, 5)
            .filter {
                it.processName == context.packageName && it.reason in setOf(
                    ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_ANR,
                )
            }
            .map { it.timestamp }
    }.getOrDefault(emptyList())

    private fun notifyTripped(context: Context) = runCatching {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return@runCatching
        nm.createNotificationChannel(NotificationChannel(ALERT_CHANNEL, "Shell mode problems", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE,
        )
        val text = "Q2I couldn't open 3 times in 2 minutes. Horizon Home works as usual. You can switch Shell mode on again in Settings."
        val n = Notification.Builder(context, ALERT_CHANNEL)
            .setContentTitle("Shell mode is off")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        nm.notify(ALERT_ID, n)
    }.onFailure { Log.w(TAG, "Shell mode: notification not shown", it) }

    private fun reasonText(reason: ShellStartReason, from: String?, context: Context): String = when (reason) {
        ShellStartReason.BOOT -> "after restart"
        ShellStartReason.RETURN -> from?.let { "after you quit ${runCatching { context.container.libraryRepo.label(it) }.getOrDefault(it)}" }
            ?: "after you quit a game"
        ShellStartReason.USER -> "when you asked"
    }

    private fun logBy(reason: ShellStartReason) = if (reason == ShellStartReason.BOOT) LogBy.boot else LogBy.user

    private fun log(context: Context, kind: LogKind, detail: String, by: LogBy, ok: Boolean = true) {
        runCatching { context.container.engine.log(kind, null, detail, by, ok) }
            .onFailure { Log.w(TAG, "Shell mode: could not write the log", it) }
    }
}
