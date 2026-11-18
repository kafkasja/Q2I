package dev.q2i.shell

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.FeatureInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import dev.q2i.R
import dev.q2i.container
import dev.q2i.core.AppClassifier
import dev.q2i.core.AppKind
import dev.q2i.core.LogBy
import dev.q2i.core.LogKind
import dev.q2i.core.ShellDecision
import dev.q2i.core.ShellGuard
import dev.q2i.core.ShellPace
import dev.q2i.core.ShellStartReason
import dev.q2i.core.ShellWatch
import dev.q2i.footprint.FootprintPrefs

import dev.q2i.launch.EventWindow
import dev.q2i.launch.sessionEvents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Shell mode's watcher: reads app-switch events (UsageStats) and opens Q2I when Horizon Home comes back after a game.
 *
 * Battery: no wake lock and no alarm. Events are read at the user's return speed ([dev.q2i.core.ShellSpeed], by
 * default every 1 s while a game is in front and every 3 s otherwise) while the screen is on, and not at all while it
 * is off: the loop then sleeps until the screen-on broadcast (or a 15-minute safety check). Each read is one binder
 * call that returns the few events since the last read.
 *
 * Sticky: if Android ends the process, the restarted watcher only resumes watching; it never opens Q2I by itself.
 */
class ShellWatchService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private val screenOn = Channel<Unit>(Channel.CONFLATED)

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_ON) screenOn.trySend(Unit)
        }
    }

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            intent.data?.schemeSpecificPart?.let(VrPackages::forget)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        ContextCompat.registerReceiver(this, screenReceiver, IntentFilter(Intent.ACTION_SCREEN_ON), ContextCompat.RECEIVER_NOT_EXPORTED)
        ContextCompat.registerReceiver(
            this, packageReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addDataScheme("package")
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // First, always: a service started with startForegroundService must call startForeground.
        if (!startInForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (job?.isActive != true) job = scope.launch { watch() }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        front = null
        runCatching { unregisterReceiver(screenReceiver) }
        runCatching { unregisterReceiver(packageReceiver) }
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun watch() {
        try {
            loop()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Shell mode watcher failed", e)
            runCatching { applicationContext.container.engine.log(LogKind.error, null, "Shell mode watcher stopped: ${e.message}", LogBy.user, false) }
            stopSelf()
        }
    }

    private suspend fun loop() {
        val c = applicationContext.container
        // Also covers a crash of this process during a start: the restarted watcher settles it.
        if (!ShellStarter.checkGuard(this).enabled) {
            stopSelf()
            return
        }
        val usm = getSystemService(UsageStatsManager::class.java)
        val power = getSystemService(PowerManager::class.java)
        val watch = ShellWatch(packageName) { VrPackages.isImmersive(this, it) }
        val startMs = System.currentTimeMillis()
        // What is in front now, learned from the last few minutes; nothing seen here opens Q2I.
        val past = usm.sessionEvents(startMs - PRIME_MS, startMs)
        watch.prime(past)
        front = watch.lastFront
        // The first read overlaps the last few seconds; events already learned from must not be decided on again.
        val window = EventWindow(startMs).apply { past.forEach(::firstTime) }
        var nextCheckAt = SystemClock.elapsedRealtime() + CHECK_MS
        var guardDueAt: Long? = null
        Log.i(TAG, "Shell mode watcher running; in front: ${watch.lastFront}")

        while (currentCoroutineContext().isActive) {
            // Read every time, so a change in Settings applies from the next wait (a cached in-memory lookup).
            val wait = ShellPace.delayMs(power.isInteractive, watch.gameInFront, FootprintPrefs.shellSpeed(this))
            if (wait == null) {
                // Screen off: nothing can switch apps. Sleep until it comes on; no wake-ups meanwhile.
                withTimeoutOrNull(SCREEN_OFF_RECHECK_MS) { screenOn.receive() }
                continue
            }
            delay(wait)
            val now = System.currentTimeMillis()
            val events = usm.sessionEvents(window.fromMs, now).filter(window::firstTime)
            window.advance(now)
            val decision = watch.onEvents(events, now)
            front = watch.lastFront
            if (decision == ShellDecision.OPEN_Q2I) {
                Log.i(TAG, "Shell mode: ${watch.lastLeft} ended; opening Q2I")
                ShellStarter.open(this, ShellStartReason.RETURN, watch.lastLeft)
                guardDueAt = SystemClock.elapsedRealtime() + ShellGuard.READY_TIMEOUT_MS + 1_000
            }

            val t = SystemClock.elapsedRealtime()
            guardDueAt?.takeIf { t >= it }?.let {
                val config = ShellStarter.checkGuard(this)
                if (!config.enabled) {
                    stopSelf()
                    return
                }
                guardDueAt = if (ShellGuard.hasPending(config.starts)) t + 5_000 else null
            }
            if (t >= nextCheckAt) {
                nextCheckAt = t + CHECK_MS
                if (!ShellStarter.sync(this).enabled) {
                    stopSelf()
                    return
                }
                if (!c.libraryRepo.hasUsageAccess()) {
                    Log.w(TAG, "Shell mode watcher: no usage access; stopping")
                    c.engine.log(LogKind.error, null, "Shell mode can't see when a game ends: usage access is off", LogBy.user, false)
                    stopSelf()
                    return
                }
            }
        }
    }

    /** False when Android refused the foreground start (for example a restart from the background). */
    private fun startInForeground(): Boolean = runCatching {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Shell mode", NotificationManager.IMPORTANCE_MIN))
        val n = Notification.Builder(this, CHANNEL)
            .setContentTitle("Shell mode")
            .setContentText("Q2I opens when you quit a game.")
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setOngoing(true)
            .build()
        startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    }.onFailure { Log.w(TAG, "Shell mode watcher couldn't start", it) }.isSuccess

    companion object {
        private const val TAG = "Q2I"
        private const val CHANNEL = "shell"
        private const val NOTIFICATION_ID = 4

        /** How far back the watcher looks at start to learn what is in front. */
        private const val PRIME_MS = 10 * 60_000L

        /** On/off and usage access are re-checked this often while the screen is on. */
        private const val CHECK_MS = 60_000L

        /** A missed screen-on broadcast costs at most this long. */
        private const val SCREEN_OFF_RECHECK_MS = 15 * 60_000L

        /** The watcher's process-wide view of what is in front; null while it isn't running. */
        @Volatile
        var front: String? = null
            private set

        @Volatile
        var running: Boolean = false
            private set

        fun start(context: Context) {
            runCatching { context.startForegroundService(Intent(context, ShellWatchService::class.java)) }
                .onFailure { Log.w(TAG, "Shell mode watcher couldn't be started", it) }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ShellWatchService::class.java))
        }
    }
}

/**
 * Which packages are immersive VR apps, with the Library's rules ([AppClassifier.kind]): a launch activity with the
 * Oculus VR category, a VR mode in the manifest, or required head tracking. Asked only when an app comes to the front,
 * and remembered until that package is installed again. Q2I itself is never immersive here.
 */
object VrPackages {
    private val known = ConcurrentHashMap<String, Boolean>()

    fun forget(pkg: String) {
        known.remove(pkg)
    }

    fun isImmersive(context: Context, pkg: String): Boolean {
        if (pkg == context.packageName) return false
        known[pkg]?.let { return it }
        val kind = classify(context.packageManager, pkg) ?: return false
        return (kind == AppKind.VR).also { known[pkg] = it }
    }

    /** Null when the package can't be read (not cached, so a new install is seen). */
    private fun classify(pm: PackageManager, pkg: String): AppKind? = runCatching {
        val vr = Intent(Intent.ACTION_MAIN).addCategory(AppClassifier.CATEGORY_VR).setPackage(pkg)
        val categories = if (pm.queryIntentActivities(vr, PackageManager.ResolveInfoFlags.of(0)).isNotEmpty()) setOf(AppClassifier.CATEGORY_VR) else emptySet()
        val vrMode = pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(PackageManager.GET_META_DATA.toLong()))
            .metaData?.getString(AppClassifier.VR_MODE_META)
        val headTracking = pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(PackageManager.GET_CONFIGURATIONS.toLong()))
            .reqFeatures.orEmpty().any { it.name == AppClassifier.HEAD_TRACKING && it.flags and FeatureInfo.FLAG_REQUIRED != 0 }
        AppClassifier.kind(categories, vrMode, headTracking)
    }.getOrNull()
}
