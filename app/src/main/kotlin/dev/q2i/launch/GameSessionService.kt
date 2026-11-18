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

/**
 * Watches one game started from Q2I (UsageStats events, polled once a second) and puts the all-games settings back
 * when it ends. Runs only while a session is watched, so it costs nothing otherwise.
 */
class GameSessionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val pkg = intent?.getStringExtra(EXTRA_PKG)?.takeIf(Commands::isValidPackage)
        if (!startInForeground() || pkg == null) {
            if (pkg != null) applicationContext.container.sessions.clear()
            stopSelf()
            return START_NOT_STICKY
        }
        job?.cancel()
        val at = intent.getLongExtra(EXTRA_AT, System.currentTimeMillis())
        job = scope.launch { watch(pkg, at) }
        // Not sticky: if the process dies, perf.json `session` lets the next resume or launch restore.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun watch(pkg: String, launchedAtMs: Long) {
        val c = applicationContext.container
        val usm = getSystemService(UsageStatsManager::class.java)
        val power = getSystemService(PowerManager::class.java)
        val tracker = SessionTracker(pkg, launchedAtMs)
        var from = launchedAtMs - 2_000
        c.sessions.update(launchedAtMs, pkg, tracker.phase)
        try {
            while (currentCoroutineContext().isActive) {
                val now = System.currentTimeMillis()
                val events = usm.queryEvents(from, now)
                from = now
                val e = UsageEvents.Event()
                while (events.hasNextEvent()) {
                    events.getNextEvent(e)
                    val type = when (e.eventType) {
                        UsageEvents.Event.ACTIVITY_RESUMED -> SessionEventType.RESUMED
                        UsageEvents.Event.ACTIVITY_PAUSED -> SessionEventType.PAUSED
                        UsageEvents.Event.ACTIVITY_STOPPED -> SessionEventType.STOPPED
                        else -> null
                    } ?: continue
                    if (e.packageName == pkg) Log.d(TAG, "${type.name} ${e.className} at ${e.timeStamp}")
                    tracker.onEvent(SessionEvent(type, e.packageName, e.className.orEmpty(), e.timeStamp))
                }
                for (s in tracker.tick(now, power.isInteractive)) {
                    Log.i(TAG, "Session $pkg: $s")
                    when (s) {
                        SessionSignal.STARTED -> c.sessions.report(null)
                        SessionSignal.BLOCKED -> c.sessions.report(LaunchProblem(pkg, ProblemKind.BLOCKED_BY_SYSTEM_MESSAGE))
                        SessionSignal.ENDED, SessionSignal.GAVE_UP -> {
                            // GAVE_UP keeps the BLOCKED banner: the game never started and the user should know why.
                            withContext(NonCancellable) { c.launcher.endSession(pkg) }
                            c.sessions.clearIf(launchedAtMs)
                            stopSelf()
                            return
                        }
                    }
                }
                c.sessions.update(launchedAtMs, pkg, tracker.phase)
                delay(POLL_MS)
            }
        } finally {
            c.sessions.clearIf(launchedAtMs)
        }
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

        fun start(context: Context, pkg: String, atMs: Long) {
            context.startForegroundService(Intent(context, GameSessionService::class.java).putExtra(EXTRA_PKG, pkg).putExtra(EXTRA_AT, atMs))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, GameSessionService::class.java))
        }
    }
}
