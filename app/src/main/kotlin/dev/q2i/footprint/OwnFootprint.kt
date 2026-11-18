package dev.q2i.footprint

import android.app.ActivityManager
import android.app.job.JobScheduler
import android.content.Context
import android.os.Process
import android.os.health.HealthStats
import android.os.health.ProcessHealthStats
import android.os.health.SystemHealthManager
import android.os.health.UidHealthStats
import android.util.Log
import dev.q2i.BootCheckJobService
import dev.q2i.container
import dev.q2i.core.CpuSnapshot
import dev.q2i.core.CpuSpan
import dev.q2i.core.CpuWindow
import dev.q2i.core.OwnCpu
import dev.q2i.core.OwnUsage
import dev.q2i.core.ProcessCpu
import dev.q2i.core.SampleSchedule
import dev.q2i.health.BatterySampler
import dev.q2i.launch.GameSessionService
import dev.q2i.shell.ShellWatchService
import dev.q2i.updates.UpdateCheck
import dev.q2i.updates.UpdatePause
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Memory of one of Q2I's processes (PSS, the share of RAM it really uses). */
data class ProcessMemory(val name: String, val pssKb: Int)

/** Where the CPU figure came from: Android's health stats API (no connection needed) or the battery stats dump. */
enum class CpuSource { HEALTH_STATS, BATTERY_STATS }

data class OwnFootprintReading(
    /** CPU time on battery since the last full charge; null when neither source answered. */
    val cpu: OwnCpu?,
    val cpuSource: CpuSource?,
    /** CPU time in about the last 24 hours (needs a reading from about a day ago in the same charge). */
    val lastDay: CpuSpan?,
    val memory: List<ProcessMemory>,
    /** Plain-language list of Q2I's background work running or scheduled right now. */
    val tasks: List<String>,
)

/**
 * Measures Q2I itself: CPU time from Android's battery statistics (the health stats API for its own uid, else
 * `dumpsys batterystats -c dev.q2i` through the system connection) and memory per process (ActivityManager).
 * Read only when Settings shows it, plus one cheap CPU reading per periodic job for the 24-hour figure.
 */
object OwnFootprint {
    private const val TAG = "Q2I"
    private const val PREFS = "q2i"
    private const val KEY_SNAPS = "ownCpuSnapshots"

    suspend fun read(context: Context): OwnFootprintReading = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val viaApi = healthStatsCpu(app)
        val cpu = viaApi ?: bridgeCpu(app)
        val source = when {
            viaApi != null -> CpuSource.HEALTH_STATS
            cpu != null -> CpuSource.BATTERY_STATS
            else -> null
        }
        val lastDay = cpu?.let { remember(app, it.totalMs) }
        OwnFootprintReading(cpu, source, lastDay, memory(app), tasks(app))
    }

    /** Stores one reading for the 24-hour figure (the periodic job). Never throws. */
    fun snapshot(context: Context) {
        runCatching { healthStatsCpu(context)?.let { remember(context, it.totalMs) } }
            .onFailure { Log.w(TAG, "Own CPU reading failed", it) }
    }

    /** Adds the reading and returns the last-24-hours span, if one can be worked out. */
    private fun remember(context: Context, cpuMs: Long): CpuSpan? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val before = CpuWindow.decode(prefs.getString(KEY_SNAPS, null))
        val span = CpuWindow.last(before, now, cpuMs)
        val after = CpuWindow.add(before, CpuSnapshot(now, cpuMs))
        if (after != before) prefs.edit().putString(KEY_SNAPS, CpuWindow.encode(after)).apply()
        return span
    }

    /** Own uid only: no permission and no connection needed. Null when the API isn't available. */
    private fun healthStatsCpu(context: Context): OwnCpu? = runCatching {
        val h = context.getSystemService(SystemHealthManager::class.java)?.takeMyUidSnapshot() ?: return null
        fun HealthStats.ms(key: Int): Long = if (hasMeasurement(key)) getMeasurement(key) else 0L
        val procs = if (h.hasStats(UidHealthStats.STATS_PROCESSES)) {
            h.getStats(UidHealthStats.STATS_PROCESSES).map { (name, p) ->
                ProcessCpu(
                    name,
                    p.ms(ProcessHealthStats.MEASUREMENT_USER_TIME_MS),
                    p.ms(ProcessHealthStats.MEASUREMENT_SYSTEM_TIME_MS),
                    p.ms(ProcessHealthStats.MEASUREMENT_STARTS_COUNT).toInt(),
                )
            }.sortedByDescending { it.totalMs }
        } else {
            emptyList()
        }
        val total = h.ms(UidHealthStats.MEASUREMENT_USER_CPU_TIME_MS) + h.ms(UidHealthStats.MEASUREMENT_SYSTEM_CPU_TIME_MS)
        OwnCpu(total, procs)
    }.onFailure { Log.i(TAG, "Health stats unavailable: ${it.message}") }.getOrNull()

    private suspend fun bridgeCpu(context: Context): OwnCpu? {
        val bridge = context.container.bridge
        if (!bridge.isConnected) return null
        val r = bridge.run(OwnUsage.command(context.packageName), 30_000)
        return if (r.exitCode == 0) OwnUsage.parseCheckin(r.stdout, Process.myUid()) else null
    }

    /** Q2I's own processes only (Android lists no others to an app); PSS per process. */
    private fun memory(context: Context): List<ProcessMemory> = runCatching {
        val am = context.getSystemService(ActivityManager::class.java) ?: return emptyList()
        val procs = am.runningAppProcesses.orEmpty().filter { it.uid == Process.myUid() }
        if (procs.isEmpty()) return emptyList()
        val info = am.getProcessMemoryInfo(procs.map { it.pid }.toIntArray())
        procs.mapIndexed { i, p -> ProcessMemory(p.processName, info.getOrNull(i)?.totalPss ?: 0) }
    }.onFailure { Log.w(TAG, "Memory info failed", it) }.getOrDefault(emptyList())

    private fun tasks(context: Context): List<String> {
        val out = mutableListOf<String>()
        if (ShellWatchService.running) {
            val s = FootprintPrefs.shellSpeed(context)
            out += "Shell mode watcher: checks every ${seconds(s.gameMs)} during a game, every ${seconds(s.idleMs)} otherwise, nothing while the screen is off"
        }
        WirelessKeeper.activeHolds().forEach { name ->
            out += when (name) {
                GAME_HOLD -> "Game watcher: once a second while a game started from Q2I runs"
                else -> "$name: keeps Q2I's connection ready"
            }
        }
        if (UpdatePause.vpnProcessRunning(context)) out += "System update pause (its own small process)"
        out += dev.q2i.power.PowerGuards.footprintLines(context)
        val jobs = runCatching { context.getSystemService(JobScheduler::class.java)?.allPendingJobs.orEmpty() }.getOrDefault(emptyList())
        for (j in jobs) {
            out += when (j.id) {
                BatterySampler.JOB_ID -> {
                    val min = j.intervalMillis / 60_000
                    if (BatterySampler.enabled(context)) "Battery history: one reading every $min min"
                    else "Controller check: once every ${SampleSchedule.CONTROLLERS_ONLY_MINUTES} min while the headset is awake"
                }
                UpdateCheck.WINDOW_JOB_ID -> "One check when the update window ends"
                BootCheckJobService.JOB_ID -> "Checks after restart (runs once)"
                WirelessKeeper.JOB_ID -> "Switch wireless debugging off when idle (runs once)"
                in dev.q2i.power.SleepGuardJobService.JOB_IDS -> "Sleep guard: one short step (runs once)"
                else -> "Scheduled job ${j.id}"
            }
        }
        return out
    }

    /** The hold name GameSessionService uses. */
    const val GAME_HOLD = "Game session"

    private fun seconds(ms: Long): String = if (ms % 1000 == 0L) "${ms / 1000} s" else "${ms / 1000.0} s"
}
