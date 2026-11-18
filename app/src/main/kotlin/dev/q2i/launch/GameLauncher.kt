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
import dev.q2i.core.PropResult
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

    private val connected: Boolean get() = bridge.state.value is BridgeState.Connected

    /** Everything up to (not including) startActivity, which needs the Activity. */
    suspend fun prepare(pkg: String, kind: AppKind, options: LaunchOptions, onStage: (LaunchStage) -> Unit): PreparedLaunch =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val intent = repo.launchIntent(pkg) ?: throw LaunchException(ProblemKind.CANNOT_START, "Q2I can't start this app.")
                val notes = mutableListOf<String>()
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
                        val at = clock.millis()
                        sessions.update(at, pkg, SessionPhase.WAITING)
                        watched = runCatching { GameSessionService.start(context, pkg, at) }
                            .onFailure { Log.w("Q2I", "Session watcher not started", it); sessions.clearIf(at) }.isSuccess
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
                    library.update { f ->
                        f.withPrefs(pkg) { p -> p.copy(lastLaunchedAt = clock.instant().toString(), launchCount = p.launchCount + 1) }
                    }
                    onStage(LaunchStage.STARTING)
                    PreparedLaunch(pkg, intent, props, cleanResult, notes)
                } catch (e: Throwable) {
                    if (watched || perf.hasPendingRestore()) withContext(NonCancellable) { failedLocked() }
                    throw e
                }
            }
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

    /** startActivity failed in the Activity: undo the props and stop watching. */
    suspend fun launchFailed(pkg: String) = withContext(Dispatchers.IO) {
        Log.i("Q2I", "Start of $pkg failed; putting the all-games settings back")
        mutex.withLock { failedLocked() }
    }

    private suspend fun failedLocked() {
        GameSessionService.stop(context)
        sessions.clear()
        runCatching { perf.restoreGlobal() }.onFailure(::rethrowCancellation)
    }

    /** MainActivity.onResume: put the all-games settings back when no session is being watched. */
    suspend fun restoreIfNoSession(): List<PropResult> = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (sessions.active.value == null && perf.hasPendingRestore()) perf.restoreGlobal() else emptyList()
        }
    }

    /** GameSessionService: the game ended or never started; puts the all-games settings back. */
    suspend fun endSession(pkg: String): List<PropResult> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val results = runCatching { perf.restoreGlobal() }.onFailure(::rethrowCancellation).getOrNull()
            if (results == null || results.any { !it.ok }) {
                // The perf.json record stays: the next resume or launch retries.
                store.log.append(
                    LogEntry(clock.instant().toString(), LogKind.info, pkg, "Couldn't put the all-games settings back after ${repo.label(pkg)}", LogBy.user, false),
                )
            }
            results.orEmpty()
        }
    }

    private fun rethrowCancellation(e: Throwable) {
        if (e is CancellationException) throw e
    }
}
