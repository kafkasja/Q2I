package dev.q2i.launch

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.q2i.bridge.Bridge
import dev.q2i.bridge.BridgeState
import dev.q2i.core.AppKind
import dev.q2i.core.Catalog
import dev.q2i.core.CleanLaunch
import dev.q2i.core.CleanLaunchEngine
import dev.q2i.core.CleanLaunchRecord
import dev.q2i.core.CleanLaunchResult
import dev.q2i.core.DiagCommand
import dev.q2i.core.DiagParsers
import dev.q2i.core.DiagnosticsReader
import dev.q2i.core.HealthStore
import dev.q2i.core.LibraryStore
import dev.q2i.core.LogBy
import dev.q2i.core.LogEntry
import dev.q2i.core.LogKind
import dev.q2i.core.PerfEngine
import dev.q2i.core.PerfProfile
import dev.q2i.core.PropResult
import dev.q2i.core.QuietMode
import dev.q2i.core.QuietOutcome
import dev.q2i.core.SessionPhase
import dev.q2i.core.StateStore
import dev.q2i.data.LibraryRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Clock

enum class LaunchStage(val text: String) {
    CLEANING("Closing background apps…"),
    SETTINGS("Applying game settings…"),
    STARTING("Starting…"),
}

/** [applySettings]: the game's own settings (VR only). [cleanLaunch]: close background apps first (VR only). */
data class LaunchOptions(val applySettings: Boolean = true, val cleanLaunch: Boolean)

data class PreparedLaunch(
    val pkg: String,
    val intent: Intent,
    val props: List<PropResult>,
    val clean: CleanLaunchResult?,
    /** Plain notes for the snackbar ("Started without game settings: Q2I isn't connected."). */
    val notes: List<String>,
)

enum class ProblemKind { CANNOT_START, BLOCKED_BY_SYSTEM_MESSAGE }

class LaunchException(val kind: ProblemKind, message: String) : Exception(message)

/**
 * The only code that starts an app with settings: clean launch, the game's own settings, the session watcher and
 * putting the all-games settings back. Every call that touches game props runs under one mutex, so two applies or
 * restores never interleave.
 */
class GameLauncher(
    private val context: Context,
    private val bridge: Bridge,
    private val perf: PerfEngine,
    private val clean: CleanLaunchEngine,
    private val diagnostics: DiagnosticsReader,
    private val library: LibraryStore,
    private val repo: LibraryRepository,
    private val sessions: GameSessions,
    private val health: HealthStore,
    private val store: StateStore,
    private val catalog: Catalog?,
    private val isUserApp: (String) -> Boolean,
    private val clock: Clock,
) {
    private val mutex = Mutex()

    /** Do not disturb while a game started here runs (Settings > Quiet mode); put back when its session ends. */
    val quiet = QuietMode(bridge, store.dir, store.log, clock, store.mirrorDir)

    private data class Launch(val id: Long, val pkg: String)

    /** The most recent prepare (set under [mutex]). Its id is the session id the watcher reports back with. */
    @Volatile private var latest: Launch? = null

    private val connected: Boolean get() = bridge.state.value is BridgeState.Connected

    /** Everything up to (not including) startActivity, which needs the Activity. */
    suspend fun prepare(pkg: String, kind: AppKind, options: LaunchOptions, onStage: (LaunchStage) -> Unit): PreparedLaunch =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val intent = repo.launchIntent(pkg) ?: throw LaunchException(ProblemKind.CANNOT_START, "Q2I can't start this app.")
                val notes = mutableListOf<String>()
                // Strictly increasing, so an older watcher can always tell it was replaced.
                val at = maxOf(clock.millis(), (latest?.id ?: 0L) + 1)
                // This launch puts the previous game's settings back itself: its watcher has nothing left to do.
                latest?.let { GameSessionService.stop(it.id); sessions.clearIf(it.id) }
                latest = Launch(at, pkg)
                sessions.report(null)
                // An earlier game's props must not leak into this one.
                if (perf.hasPendingRestore()) {
                    val r = runCatching { perf.restoreGlobal() }.onFailure(::rethrowCancellation).getOrNull()
                    if (r == null || r.any { !it.ok }) notes += "Your previous game's settings are still set; they go back after a restart."
                }
                val vr = kind == AppKind.VR
                var watched = false
                try {
                    if (vr && repo.hasUsageAccess()) {
                        // Before the clean launch: a foreground service keeps Q2I out of `am kill-all`.
                        sessions.update(at, pkg, SessionPhase.WAITING)
                        watched = runCatching { GameSessionService.start(context, pkg, at) }
                            .onFailure {
                                Log.w("Q2I", "Session watcher not started", it)
                                GameSessionService.stop(at)
                                sessions.clearIf(at)
                            }.isSuccess
                    }
                    val cleanResult = if (options.cleanLaunch && vr) cleanLaunch(pkg, notes, onStage) else null
                    var props = emptyList<PropResult>()
                    if (options.applySettings && vr && health.readPerf().games[pkg] != null) {
                        if (connected) {
                            onStage(LaunchStage.SETTINGS)
                            props = perf.applyForGame(pkg)
                            if (props.any { !it.ok }) notes += "Some game settings couldn't be set."
                        } else {
                            notes += "Started without game settings: Q2I isn't connected."
                        }
                    }
                    if (vr && !watched && props.isNotEmpty()) notes += "Q2I puts your settings back when you return to it."
                    // Quiet mode only for a watched session: nothing else would notice the game ending and put Do not
                    // disturb back. A level left on by an earlier game that this launch doesn't take over goes back now.
                    val quietTakesOver = vr && watched && quietStart(at, pkg, notes)
                    if (vr && !watched && quiet.enabled) notes += "Quiet mode is off for this game: Q2I needs usage access to see when it ends."
                    if (!quietTakesOver && quiet.pending) quiet.end(null)
                    library.update { f ->
                        f.withPrefs(pkg) { p -> p.copy(lastLaunchedAt = clock.instant().toString(), launchCount = p.launchCount + 1) }
                    }
                    onStage(LaunchStage.STARTING)
                    PreparedLaunch(pkg, intent, props, cleanResult, notes)
                } catch (e: Throwable) {
                    if (watched || perf.hasPendingRestore()) withContext(NonCancellable) { failedLocked(at) }
                    throw e
                }
            }
        }

    /** True when session [id] now owns the Do not disturb journal (it puts the level back when it ends). */
    private suspend fun quietStart(id: Long, pkg: String, notes: MutableList<String>): Boolean {
        if (!quiet.enabled) return false
        if (!connected) {
            notes += "Quiet mode is off for this game: Q2I isn't connected."
            return false
        }
        val r = quiet.start(id, pkg)
        if (r.outcome == QuietOutcome.FAILED) notes += r.message + "."
        return quiet.read().journal?.sessionId == id
    }

    private suspend fun cleanLaunch(pkg: String, notes: MutableList<String>, onStage: (LaunchStage) -> Unit): CleanLaunchResult? {
        onStage(LaunchStage.CLEANING)
        val lru = runCatching { diagnostics.read(DiagCommand.LRU) }.onFailure(::rethrowCancellation).getOrNull()
            ?.let { DiagParsers.lru(it.stdout) }
        if (lru.isNullOrEmpty()) {
            notes += "Clean launch skipped: Q2I couldn't see which apps are running."
            return null
        }
        val plan = CleanLaunch.plan(lru, pkg, library.read().cleanLaunch, catalog, isUserApp)
        val result = if (connected) {
            clean.run(plan, pkg, ::memAvailable)
        } else {
            // Without the connection Android only lets an app close other apps' cached processes.
            val am = context.getSystemService(ActivityManager::class.java)
            val before = memAvailable()
            for (item in plan.stop) if (CleanLaunch.mayStop(item.pkg, pkg)) runCatching { am.killBackgroundProcesses(item.pkg) }
            if (plan.stop.isNotEmpty()) delay(1_000)
            notes += "Without the connection Q2I can only close idle apps."
            CleanLaunchResult(emptyList(), emptyList(), true, before, memAvailable()).also {
                store.log.append(LogEntry(clock.instant().toString(), LogKind.info, pkg, CleanLaunchEngine.describe(it), LogBy.user, true))
            }
        }
        library.update {
            it.copy(
                lastCleanLaunch = CleanLaunchRecord(
                    clock.instant().toString(), pkg, result.stopped, result.failed, result.idleClosed, result.memBeforeBytes, result.memAfterBytes,
                ),
            )
        }
        return result
    }

    private fun memAvailable(): Long? = runCatching {
        val am = context.getSystemService(ActivityManager::class.java)
        ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.availMem
    }.getOrNull()

    /** startActivity failed in the Activity: undo the props and stop watching (unless another app was prepared since). */
    suspend fun launchFailed(pkg: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val l = latest
            if (l == null || l.pkg != pkg) {
                Log.i("Q2I", "Start of $pkg failed after a newer launch; nothing to undo")
                return@withLock
            }
            Log.i("Q2I", "Start of $pkg failed; putting the all-games settings back")
            failedLocked(l.id)
        }
    }

    /**
     * Never stops the watcher service directly: a service started with startForegroundService must reach
     * startForeground first. The watcher sees it is no longer wanted and stops itself.
     */
    private suspend fun failedLocked(id: Long) {
        GameSessionService.stop(id)
        sessions.clearIf(id)
        runCatching { perf.restoreGlobal() }.onFailure(::rethrowCancellation)
        quiet.end(id, latest?.id)
    }

    /** MainActivity.onResume: put the all-games settings back when no session is being watched. */
    suspend fun restoreIfNoSession(): List<PropResult> = withContext(Dispatchers.IO) {
        mutex.withLock {
            // Also repairs Do not disturb after a crash or a lost connection (quiet.json keeps the level to put back).
            if (sessions.active.value == null && quiet.pending) quiet.end(null)
            if (sessions.active.value == null && perf.hasPendingRestore()) perf.restoreGlobal() else emptyList()
        }
    }

    /**
     * Periodic job and the check after a restart: puts Do not disturb back when a game left it on and no session is
     * watched any more (Q2I was stopped mid-game, or the headset restarted). Needs the connection; otherwise the
     * journal stays for the next try.
     */
    suspend fun repairQuiet() = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (sessions.active.value == null && quiet.pending && connected) quiet.end(null)
        }
    }

    /**
     * Settings > Restore everything: runs [restore] under the launch lock, so it can't interleave with a game
     * starting or ending, then puts Do not disturb back and switches quiet mode off.
     */
    suspend fun <T> restoreEverything(restore: suspend () -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock {
            val r = restore()
            if (quiet.pending) quiet.end(null)
            quiet.setEnabled(false)
            r
        }
    }

    /**
     * GameSessionService: session [id] of [pkg] ended or never started; puts the all-games settings back. A no-op
     * when another app was prepared since: that launch put this game's settings back itself and may have set its own.
     * [lastTry]: the watcher stops retrying after this call, so a failure is logged.
     */
    suspend fun endSession(pkg: String, id: Long, lastTry: Boolean): EndResult = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (latest?.id != id) {
                Log.i("Q2I", "Session $id of $pkg ended after a newer launch; leaving the settings alone")
                return@withLock EndResult.SUPERSEDED
            }
            val quietOk = quiet.end(id, latest?.id).outcome != QuietOutcome.FAILED
            val results = runCatching { perf.restoreGlobal() }.onFailure(::rethrowCancellation).getOrNull()
            if (results != null && results.all { it.ok } && quietOk) return@withLock EndResult.DONE
            if (lastTry) {
                // The perf.json record stays: the next resume or launch retries.
                store.log.append(
                    LogEntry(clock.instant().toString(), LogKind.info, pkg, "Couldn't put the all-games settings back after ${repo.label(pkg)}", LogBy.user, false),
                )
            }
            EndResult.FAILED
        }
    }

    /** Health > Performance: a new all-games profile. Serialized with launches and restores. */
    suspend fun applyGlobal(profile: PerfProfile): List<PropResult> = withContext(Dispatchers.IO) {
        mutex.withLock { replaceGlobal { perf.applyGlobal(profile, LogBy.user) } }
    }

    /** Health > Performance: back to the headset's own settings. Serialized with launches and restores. */
    suspend fun clearGlobal(): List<PropResult> = withContext(Dispatchers.IO) {
        mutex.withLock { replaceGlobal { perf.clearGlobal(LogBy.user) } }
    }

    /**
     * A game's props may still be set on top of the global profile, and changing the global profile forgets that
     * record: put the game's props back first. If that fails, the record is kept so a later restore still covers them.
     */
    private suspend fun replaceGlobal(change: suspend () -> List<PropResult>): List<PropResult> {
        val record = health.readPerf().session
        val restoreFailed = perf.hasPendingRestore() &&
            runCatching { perf.restoreGlobal() }.onFailure(::rethrowCancellation).getOrNull()?.all { it.ok } != true
        val results = change()
        if (restoreFailed && record != null && health.readPerf().session == null) {
            health.updatePerf { it.copy(session = record) }
        }
        return results
    }

    private fun rethrowCancellation(e: Throwable) {
        if (e is CancellationException) throw e
    }
}
