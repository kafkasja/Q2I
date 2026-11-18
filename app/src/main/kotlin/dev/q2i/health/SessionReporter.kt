package dev.q2i.health

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.PowerManager
import android.util.Log
import dev.q2i.container
import dev.q2i.core.CloseReason
import dev.q2i.core.Commands
import dev.q2i.core.DiagCommand
import dev.q2i.core.DiagParsers
import dev.q2i.core.ExitReasons
import dev.q2i.core.ExitRecord
import dev.q2i.core.FrameLine
import dev.q2i.core.LogBy
import dev.q2i.core.LogEntry
import dev.q2i.core.LogKind
import dev.q2i.core.SessionReport
import dev.q2i.core.VrApiLog
import dev.q2i.footprint.FootprintPrefs

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

/**
 * "Why did my game close or stutter": a short report after each game started from Q2I.
 *
 * While the game runs: Android's thermal status listener (callbacks only on a change) and, with the system
 * connection, VrApi's once-a-second performance line read from logcat every few minutes (the log buffer only holds
 * about 9 minutes). After it ends: the exit reason (ApplicationExitInfo, readable with DUMP; else the dump through the
 * system connection). Stored in session-reports.json and written to Activity.
 */
object SessionReporter {
    private const val TAG = "Q2I"
    /** logcat holds about 9 minutes of VrApi lines on the test headset; read well before they roll over. */
    private const val POLL_MS = 4 * 60_000L
    /** An exit record can arrive a moment after the session watcher sees the game leave. */
    private const val EXIT_SETTLE_MS = 4_000L
    private const val MAX_LINES = 4 * 3600

    private class Live(val pkg: String, val startedAtMs: Long, val cleanLaunch: Boolean?, val listener: PowerManager.OnThermalStatusChangedListener) {
        @Volatile var maxThermal: Int = -1
        val frames = ArrayList<FrameLine>()
        var readUpToMs: Long = startedAtMs
        var poller: Job? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val live = ConcurrentHashMap<Long, Live>()

    /** GameSessionService: session [id] of [pkg] is now in front. Idempotent. */
    fun sessionStarted(context: Context, pkg: String, id: Long) {
        if (live.containsKey(id)) return
        val app = context.applicationContext
        val power = app.getSystemService(PowerManager::class.java) ?: return
        val clean = runCatching { app.container.library.read().cleanLaunchFor(pkg) }.getOrNull()
        lateinit var s: Live
        val listener = PowerManager.OnThermalStatusChangedListener { status -> if (status > s.maxThermal) s.maxThermal = status }
        s = Live(pkg, System.currentTimeMillis(), clean, listener)
        s.maxThermal = power.currentThermalStatus
        if (live.putIfAbsent(id, s) != null) return
        runCatching { power.addThermalStatusListener(app.mainExecutor, listener) }.onFailure { Log.w(TAG, "No thermal listener", it) }
        // Frame-rate report (Settings): reading the log every few minutes is the only regular work during a game.
        if (FootprintPrefs.frameReport(app)) {
            s.poller = scope.launch {
                while (isActive) {
                    delay(POLL_MS)
                    readFrames(app, s)
                }
            }
        }
    }

    /** GameSessionService: session [id] ended (the game left the front). Builds the report in the background. */
    fun sessionEnded(context: Context, pkg: String, id: Long) {
        val s = live.remove(id) ?: return
        val app = context.applicationContext
        val endedAt = System.currentTimeMillis()
        s.poller?.cancel()
        runCatching { app.getSystemService(PowerManager::class.java)?.removeThermalStatusListener(s.listener) }
        scope.launch {
            try {
                delay(EXIT_SETTLE_MS)
                if (s.poller != null) readFrames(app, s)
                val report = build(app, s, pkg, endedAt)
                HealthFiles.sessions(app).append(report)
                app.container.store.log.append(
                    LogEntry(
                        Instant.ofEpochMilli(endedAt).toString(),
                        if (report.problem) LogKind.error else LogKind.info,
                        pkg,
                        "Played ${app.container.healthRepo.label(pkg)} for ${minutes(report.durationS)}: ${report.summary().replaceFirstChar { it.lowercase() }}",
                        LogBy.user,
                        true,
                    ),
                )
                // Free controller reading while we're at it.
                app.container.diagnostics.read(DiagCommand.CONTROLLERS)?.let { ControllerSampler.record(app, DiagParsers.controllers(it.stdout)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Session report for $pkg failed", e)
            }
        }
    }

    private fun minutes(s: Long) = if (s < 60) "under a minute" else "${s / 60} min"

    private suspend fun readFrames(context: Context, s: Live) {
        val bridge = context.container.bridge
        if (!bridge.isConnected) return
        val zone = ZoneId.systemDefault()
        val r = runCatching { bridge.run(VrApiLog.command(s.readUpToMs, zone), 20_000) }.getOrNull() ?: return
        if (r.exitCode != 0) return
        val year = Instant.ofEpochMilli(s.readUpToMs).atZone(zone).year
        val lines = VrApiLog.parse(r.stdout, year, zone).filter { it.epochMs >= s.readUpToMs }
        synchronized(s.frames) {
            s.frames.addAll(lines)
            if (s.frames.size > MAX_LINES) s.frames.subList(0, s.frames.size - MAX_LINES).clear()
        }
        lines.maxOfOrNull { it.epochMs }?.let { s.readUpToMs = it + 1 }
    }

    private suspend fun build(context: Context, s: Live, pkg: String, endedAt: Long): SessionReport {
        val exit = exitFor(context, pkg, s.startedAtMs, endedAt)
        val close = exit?.let(ExitReasons::classify) ?: CloseReason.STILL_OPEN
        val frames = synchronized(s.frames) { VrApiLog.summarize(s.frames.toList(), s.startedAtMs, endedAt) }
        return SessionReport(
            pkg = pkg,
            startedAt = Instant.ofEpochMilli(s.startedAtMs).toString(),
            endedAt = Instant.ofEpochMilli(endedAt).toString(),
            durationS = (endedAt - s.startedAtMs) / 1000,
            close = close,
            exitDetail = exit?.description?.take(160),
            maxThermalStatus = s.maxThermal.takeIf { it >= 0 },
            frames = frames,
            cleanLaunch = s.cleanLaunch,
        )
    }

    /** ApplicationExitInfo needs DUMP for another app's records; without it, the dump through Q2I's connection. */
    private suspend fun exitFor(context: Context, pkg: String, fromMs: Long, toMs: Long): ExitRecord? {
        val am = context.getSystemService(ActivityManager::class.java)
        val viaApi = runCatching { am.getHistoricalProcessExitReasons(pkg, 0, 10).map(::record) }
            .onFailure { Log.i(TAG, "Exit reasons not readable in-app (${it.message}); trying Q2I's connection") }
            .getOrNull()
        val records = viaApi ?: run {
            val bridge = context.container.bridge
            if (!bridge.isConnected) return null
            val r = runCatching { bridge.run("dumpsys activity exit-info ${Commands.requireValid(pkg)}", 15_000) }.getOrNull() ?: return null
            if (r.exitCode != 0) return null
            ExitReasons.parseDump(r.stdout, ZoneId.systemDefault())
        }
        return ExitReasons.forSession(records, pkg, fromMs, toMs)
    }

    private fun record(e: ApplicationExitInfo) = ExitRecord(
        epochMs = e.timestamp, pid = e.pid, process = e.processName, reason = e.reason, subReason = 0,
        status = e.status, description = e.description, importance = e.importance,
    )
}
