package dev.q2i.launch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import dev.q2i.R
import dev.q2i.container
import dev.q2i.core.Commands
import dev.q2i.core.SessionEvent
import dev.q2i.core.SessionEventType
import dev.q2i.core.SessionSignal
import dev.q2i.core.SessionTracker
import dev.q2i.health.SessionReporter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/**
 * Watches one game started from Q2I (UsageStats events, polled once a second) and puts the all-games settings back
 * when it ends. Runs only while a session is watched, so it costs nothing otherwise.
 *
 * Every start calls startForeground before anything else, and the service only ever stops itself (stopSelfResult
 * with its own start id), so a newer session's start is never stopped by an older one.
 */
class GameSessionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Main thread only. */
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // First, always: a service started with startForegroundService must call startForeground even when it is
        // about to stop, or Android ends the whole app.
        val foreground = startInForeground()
        val pkg = intent?.getStringExtra(EXTRA_PKG)?.takeIf(Commands::isValidPackage)
        val at = intent?.getLongExtra(EXTRA_AT, NONE) ?: NONE
        if (!foreground || pkg == null || !isWanted(at)) {
            // Not started, or the launcher stopped wanting this session before it got here.
            if (at != NONE) {
                applicationContext.container.sessions.clearIf(at)
                wanted.compareAndSet(at, NONE)
            }
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        job?.cancel()
        job = scope.launch { watch(pkg, at, startId) }
        // Not sticky: if the process dies, perf.json `session` lets the next resume or launch restore.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun watch(pkg: String, launchedAtMs: Long, startId: Int) {
        val c = applicationContext.container
        val usm = getSystemService(UsageStatsManager::class.java)
        val power = getSystemService(PowerManager::class.java)
        var tracker = SessionTracker(pkg, launchedAtMs)
        val window = EventWindow(launchedAtMs)
        c.sessions.update(launchedAtMs, pkg, tracker.phase)
        try {
            while (currentCoroutineContext().isActive) {
                if (!isWanted(launchedAtMs)) {
                    // The launch failed or a newer one replaced it; the launcher already put the settings back.
                    Log.i(TAG, "Session $pkg: no longer watched")
                    return
                }
                val now = System.currentTimeMillis()
                for (e in query(usm, window.fromMs, now)) {
                    if (!window.firstTime(e)) continue
                    if (e.pkg == pkg) Log.d(TAG, "${e.type.name} ${e.className} at ${e.atMs}")
                    tracker.onEvent(e)
                }
                window.advance(now)
                var ended = false
                for (s in tracker.tick(now, power.isInteractive)) {
                    Log.i(TAG, "Session $pkg: $s")
                    when (s) {
                        SessionSignal.STARTED -> {
                            c.sessions.report(null)
                            SessionReporter.sessionStarted(applicationContext, pkg, launchedAtMs)
                        }
                        SessionSignal.BLOCKED -> c.sessions.report(LaunchProblem(pkg, ProblemKind.BLOCKED_BY_SYSTEM_MESSAGE))
                        SessionSignal.GAVE_UP -> {
                            // The game may be in front after all (an event the polls missed): check the whole session.
                            val cls = resumedActivity(query(usm, launchedAtMs - EventWindow.OVERLAP_MS, now), pkg)
                            if (cls != null) {
                                Log.i(TAG, "Session $pkg: $cls is in front after all; still watching")
                                tracker = SessionTracker(pkg, launchedAtMs).apply { onEvent(SessionEvent(SessionEventType.RESUMED, pkg, cls, now)) }
                                tracker.tick(now, power.isInteractive)
                                c.sessions.report(null)
                                SessionReporter.sessionStarted(applicationContext, pkg, launchedAtMs)
                            } else {
                                ended = true // keeps the BLOCKED banner: the game never started and the user should know why
                            }
                        }
                        SessionSignal.ENDED -> {
                            ended = true
                            SessionReporter.sessionEnded(applicationContext, pkg, launchedAtMs)
                        }
                    }
                }
                if (ended) {
                    // Cleared first: while the watcher retries, Q2I coming to the front may restore too (serialized).
                    c.sessions.clearIf(launchedAtMs)
                    restore(pkg, launchedAtMs)
                    return
                }
                c.sessions.update(launchedAtMs, pkg, tracker.phase)
                delay(POLL_MS)
            }
        } finally {
            // Session report (close reason, heat, frame rate); a no-op when the game never started.
            SessionReporter.sessionEnded(applicationContext, pkg, launchedAtMs)
            c.sessions.clearIf(launchedAtMs)
            wanted.compareAndSet(launchedAtMs, NONE)
            // Only stops the service when no newer start arrived since this one.
            stopSelfResult(startId)
        }
    }

    /**
     * Puts the all-games settings back; while the connection is down, retries for a few minutes (the service stays
     * in the foreground meanwhile). Each try runs to its end even if the watcher is cancelled.
     */
    private suspend fun restore(pkg: String, id: Long) {
        val launcher = applicationContext.container.launcher
        var retry = 0
        while (true) {
            val wait = RestoreRetry.delayBefore(retry)
            val result = withContext(NonCancellable) { launcher.endSession(pkg, id, lastTry = wait == null) }
            if (result != EndResult.FAILED || wait == null || !isWanted(id)) return
            Log.i(TAG, "Session $pkg: settings not back yet; trying again in ${wait / 1000} s")
            delay(wait)
            retry++
        }
    }

    private fun query(usm: UsageStatsManager, fromMs: Long, toMs: Long): List<SessionEvent> {
        val out = ArrayList<SessionEvent>()
        val events = usm.queryEvents(fromMs, toMs) ?: return out
        val e = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(e)
            val type = when (e.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> SessionEventType.RESUMED
                UsageEvents.Event.ACTIVITY_PAUSED -> SessionEventType.PAUSED
                UsageEvents.Event.ACTIVITY_STOPPED -> SessionEventType.STOPPED
                else -> null
            } ?: continue
            out += SessionEvent(type, e.packageName, e.className.orEmpty(), e.timeStamp)
        }
        return out
    }

    /** False when Android refused the foreground start; the onResume restore path still works then. */
    private fun startInForeground(): Boolean = runCatching {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Game sessions", NotificationManager.IMPORTANCE_MIN))
        val n = Notification.Builder(this, CHANNEL)
            .setContentTitle("Q2I is watching your game")
            .setContentText("Your all-games settings come back when it ends.")
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setOngoing(true)
            .build()
        startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    }.onFailure { Log.w(TAG, "Session watcher couldn't start", it) }.isSuccess

    companion object {
        const val POLL_MS = 1_000L
        private const val TAG = "Q2I"
        private const val CHANNEL = "session"
        private const val NOTIFICATION_ID = 2
        private const val EXTRA_PKG = "pkg"
        private const val EXTRA_AT = "at"
        private const val NONE = Long.MIN_VALUE

        /** The session the launcher wants watched (process-wide; the service runs in the app's process). */
        private val wanted = AtomicLong(NONE)

        private fun isWanted(id: Long) = id != NONE && wanted.get() == id

        fun start(context: Context, pkg: String, atMs: Long) {
            wanted.set(atMs)
            context.startForegroundService(Intent(context, GameSessionService::class.java).putExtra(EXTRA_PKG, pkg).putExtra(EXTRA_AT, atMs))
        }

        /**
         * Stops watching session [atMs] without stopping the service from outside: the watcher (or the pending
         * start) sees it within a second and stops itself after startForeground ran.
         */
        fun stop(atMs: Long) {
            wanted.compareAndSet(atMs, NONE)
        }
    }
}
