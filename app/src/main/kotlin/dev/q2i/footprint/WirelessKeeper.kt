package dev.q2i.footprint

import android.app.Activity
import android.app.Application
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import dev.q2i.container
import dev.q2i.core.TurnOff
import dev.q2i.core.WirelessOwner
import dev.q2i.core.WirelessPolicy
import dev.q2i.core.WirelessRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Wireless debugging "Only when needed" ([dev.q2i.core.WirelessMode.WHEN_NEEDED]): tracks what uses the system
 * connection in this process (open Q2I screens, game sessions that need their settings put back, commands and
 * connects in flight) and, once nothing has used it for [WirelessPolicy.GRACE_MS], schedules a one-off job that
 * switches wireless debugging off, but only if Q2I switched it on itself and no PC is connected ([WirelessPolicy]).
 * The bridge switches it back on by itself when Q2I needs it again (only after Q2I's own switch-off).
 *
 * A job rather than a timer: a cached process is frozen by Android, and a timer in it would not run on time.
 * If the process dies, the setting stays as it is (on), which is the safe side.
 */
object WirelessKeeper {
    private const val TAG = "Q2I.Wireless"
    const val JOB_ID = 4204
    private const val ADB_WIFI_ENABLED = "adb_wifi_enabled"
    private const val PREFS = "q2i_bridge"
    private const val KEY_OWNER = "wifiAdbOwner"
    private const val KEY_OWNER_BOOT = "wifiAdbOwnerBoot"
    /** Slack the system may add to the job; it still runs within a minute of the grace period. */
    private const val DEADLINE_SLACK_MS = 60_000L

    private val holdCount = AtomicInteger()
    private val busy = AtomicInteger()
    private val holdNames = ConcurrentHashMap<String, Int>()
    private val scheduled = AtomicBoolean(false)

    @Volatile private var lastUseMs = 0L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun interface Lease {
        fun release()
    }

    /** Keeps wireless debugging on (if Q2I turned it on) until released. [name] shows in "running now". */
    fun hold(context: Context, name: String): Lease {
        holdCount.incrementAndGet()
        holdNames.merge(name, 1, Int::plus)
        touch()
        val released = AtomicBoolean(false)
        return Lease {
            if (!released.compareAndSet(false, true)) return@Lease
            holdNames.computeIfPresent(name) { _, n -> (n - 1).takeIf { it > 0 } }
            holdCount.decrementAndGet()
            touch()
            idleCheck(context.applicationContext)
        }
    }

    /** What keeps the connection in use right now (for "Background tasks running now"). */
    fun activeHolds(): List<String> = holdNames.keys.sorted()

    /** Bridge: a command or connect started / ended. */
    fun useStarted() {
        busy.incrementAndGet()
        touch()
    }

    fun useEnded(context: Context) {
        busy.decrementAndGet()
        touch()
        idleCheck(context.applicationContext)
    }

    private fun touch() {
        lastUseMs = SystemClock.elapsedRealtime()
    }

    fun settingOn(context: Context): Boolean = Settings.Global.getInt(context.contentResolver, ADB_WIFI_ENABLED, 0) == 1

    private fun bootCount(context: Context): Int = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Ownership after comparing it with the real setting (any change Q2I didn't make ends it). */
    fun record(context: Context): WirelessRecord {
        val p = prefs(context)
        val stored = WirelessRecord(WirelessOwner.of(p.getString(KEY_OWNER, null)), p.getInt(KEY_OWNER_BOOT, -1))
        val now = WirelessPolicy.reconcile(stored, settingOn(context), bootCount(context))
        if (now != stored) write(context, now.owner)
        return now
    }

    private fun write(context: Context, owner: WirelessOwner) {
        prefs(context).edit().putString(KEY_OWNER, owner.key).putInt(KEY_OWNER_BOOT, bootCount(context)).apply()
    }

    /** The bridge may switch wireless debugging on without being asked: only to undo Q2I's own switch-off. */
    fun mayAutoEnable(context: Context): Boolean = WirelessPolicy.mayAutoEnable(record(context), settingOn(context))

    fun onQ2iEnabled(context: Context) {
        write(context, WirelessOwner.ON_BY_Q2I)
        idleCheck(context.applicationContext)
    }

    fun onQ2iDisabled(context: Context) = write(context, WirelessOwner.OFF_BY_Q2I)

    /** Q2I switched it on but it flipped back off (prompt declined, new network): never retry that by itself. */
    fun onEnableRejected(context: Context) = write(context, WirelessOwner.NONE)

    fun decision(context: Context): TurnOff = WirelessPolicy.turnOff(
        FootprintPrefs.wirelessMode(context), record(context), settingOn(context),
        holdCount.get(), busy.get(), lastUseMs, SystemClock.elapsedRealtime(),
    )

    /** Schedules the switch-off check when nothing is in use any more (one pending job at most). */
    private fun idleCheck(context: Context) {
        if (holdCount.get() > 0 || busy.get() > 0 || scheduled.get()) return
        val d = runCatching { decision(context) }.getOrElse { return }
        val delay = when (d) {
            is TurnOff.Wait -> d.atMs - SystemClock.elapsedRealtime()
            TurnOff.Now -> 0L
            else -> return
        }
        schedule(context, delay.coerceAtLeast(0))
    }

    private fun schedule(context: Context, delayMs: Long) {
        if (!scheduled.compareAndSet(false, true)) return
        val js = context.getSystemService(JobScheduler::class.java)
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, WirelessIdleJobService::class.java))
            .setMinimumLatency(delayMs)
            .setOverrideDeadline(delayMs + DEADLINE_SLACK_MS)
            .build()
        if (js?.schedule(job) != JobScheduler.RESULT_SUCCESS) {
            scheduled.set(false)
            Log.w(TAG, "Could not schedule the wireless debugging check")
        }
    }

    /** The job: switch off now if still due, or check again when the grace period really ends. */
    suspend fun runIdleCheck(context: Context) {
        scheduled.set(false)
        when (val d = decision(context)) {
            is TurnOff.Wait -> schedule(context, (d.atMs - SystemClock.elapsedRealtime()).coerceAtLeast(0))
            TurnOff.Now -> {
                val off = context.container.bridge.restWireless()
                // A PC was connected (or Q2I couldn't tell): look again later rather than never.
                if (!off && decision(context) == TurnOff.Now) schedule(context, WirelessPolicy.GRACE_MS)
            }
            else -> Unit
        }
    }

    /** Settings changed the mode: apply it now (switch back on when leaving "Only when needed", or start the countdown). */
    fun modeChanged(context: Context) {
        val app = context.applicationContext
        if (mayAutoEnable(app)) {
            scope.launch { runCatching { app.container.bridge.connect() }.onFailure { Log.w(TAG, "Reconnect failed", it) } }
        } else {
            idleCheck(app)
        }
    }

    /**
     * Counts started activities: while any Q2I screen is visible the connection is in use. When one opens after Q2I
     * switched wireless debugging off, it reconnects right away so the screens can write again.
     */
    class UiTracker(private val app: Application) : Application.ActivityLifecycleCallbacks {
        private var started = 0
        private var lease: Lease? = null

        override fun onActivityStarted(activity: Activity) {
            if (started++ == 0) {
                lease = hold(app, "Q2I is open")
                scope.launch {
                    try {
                        val bridge = app.container.bridge
                        if (!bridge.isConnected && mayAutoEnable(app)) bridge.connect()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Reconnect on open failed", e)
                    }
                }
            }
        }

        override fun onActivityStopped(activity: Activity) {
            if (started > 0 && --started == 0) {
                lease?.release()
                lease = null
            }
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }
}

/** One-off: switches wireless debugging off after the grace period if it is still idle ([WirelessKeeper]). */
class WirelessIdleJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onStartJob(params: JobParameters): Boolean {
        scope.launch {
            try {
                WirelessKeeper.runIdleCheck(applicationContext)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("Q2I.Wireless", "Wireless debugging check failed", e)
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
}
