package dev.q2i.ui

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.q2i.bridge.BridgeState
import dev.q2i.container
import dev.q2i.core.AppKind
import dev.q2i.core.CleanLaunch
import dev.q2i.core.CleanLaunchSettings
import dev.q2i.core.DiagCommand
import dev.q2i.core.DiagParsers
import dev.q2i.core.LibraryApp
import dev.q2i.core.LibraryFile
import dev.q2i.core.LibraryFilter
import dev.q2i.core.LibraryQuery
import dev.q2i.core.LibrarySort
import dev.q2i.core.LibraryView
import dev.q2i.core.GamePreset
import dev.q2i.core.GameTuning
import dev.q2i.core.PerfFile
import dev.q2i.core.PerfProfile
import dev.q2i.core.TuneItem
import dev.q2i.core.TuneLean
import dev.q2i.core.TuneUndo
import dev.q2i.core.formatBytes
import dev.q2i.data.Covers
import dev.q2i.launch.ActiveSession
import dev.q2i.launch.LaunchException
import dev.q2i.launch.LaunchOptions
import dev.q2i.launch.LaunchProblem
import dev.q2i.launch.LaunchStage
import dev.q2i.launch.PreparedLaunch
import dev.q2i.launch.ProblemKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant

data class LaunchProgress(val pkg: String, val stage: LaunchStage)

sealed interface LibraryDialog {
    data class App(val pkg: String) : LibraryDialog
    data object Options : LibraryDialog
    /** A turned-off app was pressed: offer to turn it on. */
    data class TurnOn(val pkg: String) : LibraryDialog
    /** "Tune all my games": the preview the user adjusts before confirming. */
    data object Tune : LibraryDialog
}

/** The "Tune all my games" preview: the starting rule and one line per game. */
data class TuneDraft(val lean: TuneLean, val items: List<TuneItem>)

sealed interface LibraryEvent {
    data class Start(val pkg: String, val intent: Intent) : LibraryEvent
    data class PickCover(val pkg: String) : LibraryEvent
}

/** What a clean launch would close right now (labels). null in [LibraryUiState.cleanPreview] = unknown. */
data class CleanPreview(val labels: List<String>)

data class LibraryMessage(val id: Long, val text: String, val actionLabel: String? = null, val action: (() -> Unit)? = null)

@Immutable
data class LibraryUiState(
    val loading: Boolean = true,
    val apps: List<LibraryApp> = emptyList(),
    val file: LibraryFile = LibraryFile(),
    val query: String = "",
    val view: LibraryView = LibraryView.EMPTY,
    val profiles: Map<String, PerfProfile> = emptyMap(),
    /** What the last "Tune all my games" changed (null = nothing to undo). */
    val tuneUndo: TuneUndo? = null,
    val tune: TuneDraft? = null,
    val usageAccess: Boolean = true,
    val bridgeConnected: Boolean = false,
    val launching: LaunchProgress? = null,
    val problem: LaunchProblem? = null,
    val session: ActiveSession? = null,
    val dialog: LibraryDialog? = null,
    val cleanPreview: CleanPreview? = null,
    val cleanPreviewLoading: Boolean = false,
    /** Bumped when a custom cover changes, so cards load their cover again. */
    val coverRev: Int = 0,
    val now: Instant = Instant.now(),
    val message: LibraryMessage? = null,
) {
    fun app(pkg: String): LibraryApp? = apps.firstOrNull { it.pkg == pkg }
    fun label(pkg: String): String = app(pkg)?.label ?: pkg
}

@OptIn(ExperimentalCoroutinesApi::class)
class LibraryViewModel(app: Application) : AndroidViewModel(app) {
    private val c = app.container
    private val _state = MutableStateFlow(LibraryUiState())
    val state: StateFlow<LibraryUiState> = _state
    private val _events = MutableSharedFlow<LibraryEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<LibraryEvent> = _events

    private var loadGen = 0L
    private var messageId = 0L
    private var pendingCover: String? = null

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val pkg = intent.data?.schemeSpecificPart
            c.libraryRepo.invalidate()
            viewModelScope.launch {
                if (pkg != null) withContext(Dispatchers.IO) { Covers.forgetAll(getApplication(), pkg) }
                refresh()
            }
        }
    }

    private data class Inputs(val apps: List<LibraryApp>, val file: LibraryFile, val query: String, val now: Instant)

    init {
        // The view follows apps, prefs and query; the latest input wins, so a stale view never replaces a newer one.
        viewModelScope.launch {
            _state.map { Inputs(it.apps, it.file, it.query, it.now) }.distinctUntilChanged()
                .mapLatest { i -> withContext(Dispatchers.Default) { LibraryQuery.build(i.apps, i.file, i.query, i.file.filter, i.file.sort, i.now) } }
                .collect { v -> _state.update { it.copy(view = v) } }
        }
        viewModelScope.launch { c.bridge.state.collect { b -> _state.update { it.copy(bridgeConnected = b is BridgeState.Connected) } } }
        viewModelScope.launch { c.sessions.active.collect { s -> _state.update { it.copy(session = s) } } }
        viewModelScope.launch { c.sessions.problem.collect { p -> _state.update { it.copy(problem = p) } } }
        ContextCompat.registerReceiver(
            app, packageReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_CHANGED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addDataScheme("package")
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        // The first load comes from MainActivity.onResume.
    }

    override fun onCleared() {
        runCatching { getApplication<Application>().unregisterReceiver(packageReceiver) }
        super.onCleared()
    }

    // ---- Loading ----

    /** Fast load first (shown at once), then usage and sizes when they are due or [slow]. */
    fun refresh(slow: Boolean = false) {
        val gen = ++loadGen
        viewModelScope.launch {
            try {
                publish(gen, withContext(Dispatchers.IO) { readAll(slow = false) })
                if (slow || c.libraryRepo.slowDue) publish(gen, withContext(Dispatchers.IO) { readAll(slow = true) })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(loading = false) }
                message("Q2I couldn't read your apps: ${e.message}")
            }
        }
    }

    private class Loaded(val apps: List<LibraryApp>, val file: LibraryFile, val perf: PerfFile, val usage: Boolean)

    private fun readAll(slow: Boolean) = Loaded(c.libraryRepo.load(slow), c.library.read(), c.health.readPerf(), c.libraryRepo.hasUsageAccess())

    private fun publish(gen: Long, l: Loaded) {
        if (gen != loadGen) return
        _state.update {
            it.copy(loading = false, apps = l.apps, file = l.file, profiles = l.perf.games, tuneUndo = l.perf.tuneUndo, usageAccess = l.usage, now = c.clock.instant())
        }
    }

    // ---- Browsing ----

    fun setQuery(q: String) = _state.update { it.copy(query = q) }

    fun setFilter(f: LibraryFilter) = edit { it.copy(filter = f) }

    fun setSort(s: LibrarySort) = edit { it.copy(sort = s) }

    fun toggleFavourite(pkg: String) = edit { f -> f.withPrefs(pkg) { it.copy(favourite = !it.favourite) } }

    fun setHidden(pkg: String, hidden: Boolean) {
        val label = _state.value.label(pkg)
        updateFile({ f -> f.withPrefs(pkg) { it.copy(hidden = hidden) } }) {
            if (hidden) message("Hid $label. Show it again from Hidden.", "Undo") { setHidden(pkg, false) }
            else message("$label is back in your library")
        }
    }

    fun setCleanLaunch(pkg: String, value: Boolean?) = edit { f -> f.withPrefs(pkg) { it.copy(cleanLaunch = value) } }

    fun updateCleanSettings(change: (CleanLaunchSettings) -> CleanLaunchSettings) {
        updateFile({ it.copy(cleanLaunch = change(it.cleanLaunch)) }) { if (_state.value.dialog == LibraryDialog.Options) loadPreview() }
    }

    private fun edit(change: (LibraryFile) -> LibraryFile) = updateFile(change) {}

    /** Read-modify-write on IO; publishes the value its own update returned (last write wins on disk and on screen). */
    private fun updateFile(change: (LibraryFile) -> LibraryFile, then: () -> Unit) {
        viewModelScope.launch {
            try {
                val next = withContext(Dispatchers.IO) { c.library.update(change) }
                _state.update { it.copy(file = next) }
                then()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message("Q2I couldn't save that: ${e.message}")
            }
        }
    }

    // ---- Game settings ----

    fun saveGameProfile(pkg: String, profile: PerfProfile?) {
        val label = _state.value.label(pkg)
        viewModelScope.launch {
            try {
                val games = withContext(Dispatchers.IO) {
                    c.health.updatePerf { f -> f.copy(games = if (profile == null) f.games - pkg else f.games + (pkg to profile)) }.games
                }
                _state.update { it.copy(profiles = games) }
                message(if (profile == null) "Removed the game settings for $label" else "Saved the game settings for $label")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message("Q2I couldn't save that: ${e.message}")
            }
        }
    }

    /** One tap on a preset: saved at once, with Undo back to what the game had. */
    fun setPreset(pkg: String, preset: GamePreset) {
        val label = _state.value.label(pkg)
        val before = _state.value.profiles[pkg]
        val profile = preset.profile
        viewModelScope.launch {
            try {
                val games = withContext(Dispatchers.IO) {
                    profile?.props() // validated before it is saved
                    c.health.updatePerf { f -> f.copy(games = if (profile == null) f.games - pkg else f.games + (pkg to profile)) }.games
                }
                _state.update { it.copy(profiles = games) }
                message("${preset.title} for $label", "Undo") { saveGameProfile(pkg, before) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message("Q2I couldn't save that: ${e.message}")
            }
        }
    }

    // ---- Tune all my games ----

    fun openTune(lean: TuneLean = TuneLean.BALANCED) {
        val s = _state.value
        _state.update { it.copy(dialog = LibraryDialog.Tune, tune = TuneDraft(lean, GameTuning.plan(s.apps, s.profiles, lean))) }
    }

    /** A new starting rule replaces the lines (custom settings stay kept). */
    fun setTuneLean(lean: TuneLean) = openTune(lean)

    fun setTuneChoice(pkg: String, preset: GamePreset) = _state.update { s ->
        s.copy(tune = s.tune?.let { d -> d.copy(items = d.items.map { if (it.pkg == pkg) it.copy(chosen = preset) else it }) })
    }

    fun confirmTune() {
        val draft = _state.value.tune ?: return
        _state.update { it.copy(dialog = null, tune = null) }
        viewModelScope.launch {
            try {
                var changed = 0
                val file = withContext(Dispatchers.IO) {
                    c.health.updatePerf { f ->
                        val r = GameTuning.apply(f.games, draft.items, c.clock.instant().toString())
                        changed = r.changed
                        // Nothing changed: the previous tune-up stays undoable.
                        if (r.undo == null) f else f.copy(games = r.games, tuneUndo = r.undo)
                    }
                }
                _state.update { it.copy(profiles = file.games, tuneUndo = file.tuneUndo) }
                if (changed == 0) message("Your games already had these settings")
                else message("Tuned ${plural(changed, "game")}. Used when you start them from Q2I.", "Undo") { undoTune() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message("Q2I couldn't save that: ${e.message}")
            }
        }
    }

    /** Puts back the game settings from before the last tune-up (games changed by hand since then keep that change). */
    fun undoTune() {
        viewModelScope.launch {
            try {
                var restored = 0
                var kept = 0
                val file = withContext(Dispatchers.IO) {
                    c.health.updatePerf { f ->
                        val u = f.tuneUndo ?: return@updatePerf f
                        val r = GameTuning.undo(f.games, u)
                        restored = r.restored
                        kept = r.keptChanged
                        f.copy(games = r.games, tuneUndo = null)
                    }
                }
                _state.update { it.copy(profiles = file.games, tuneUndo = null, dialog = if (it.dialog == LibraryDialog.Tune) null else it.dialog) }
                message(
                    "Put back the settings of ${plural(restored, "game")}" +
                        if (kept > 0) ". ${plural(kept, "game")} you changed since kept your change." else ".",
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message("Q2I couldn't undo that: ${e.message}")
            }
        }
    }

    private fun plural(n: Int, word: String) = if (n == 1) "1 $word" else "$n ${word}s"

    // ---- Launching ----

    /** [plain] = "Play without changes": no game settings and no clean launch. */
    fun play(pkg: String, plain: Boolean = false) {
        val s = _state.value
        if (s.launching != null) return
        val app = s.app(pkg) ?: return
        if (!app.enabled) {
            _state.update { it.copy(dialog = LibraryDialog.TurnOn(pkg)) }
            return
        }
        _state.update { it.copy(launching = LaunchProgress(pkg, LaunchStage.STARTING), dialog = null) }
        viewModelScope.launch {
            try {
                val clean = !plain && withContext(Dispatchers.IO) { c.library.read() }.cleanLaunchFor(pkg)
                val p = c.launcher.prepare(pkg, app.kind, LaunchOptions(applySettings = !plain, cleanLaunch = clean)) { stage ->
                    _state.update { it.copy(launching = LaunchProgress(pkg, stage)) }
                }
                _events.emit(LibraryEvent.Start(pkg, p.intent))
                message(startedText(app, p))
                val file = withContext(Dispatchers.IO) { c.library.read() }
                _state.update { it.copy(file = file, now = c.clock.instant()) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: LaunchException) {
                c.sessions.report(LaunchProblem(pkg, e.kind))
            } catch (e: Exception) {
                message("Q2I couldn't start ${app.label}: ${e.message}")
            } finally {
                _state.update { it.copy(launching = null) }
            }
        }
    }

    private fun startedText(app: LibraryApp, p: PreparedLaunch): String = buildString {
        append("Starting ${app.label}.")
        p.clean?.freedBytes?.takeIf { it >= 50_000_000 }?.let { append(" Freed ${formatBytes(it)} of memory.") }
        p.notes.forEach { append(" ").append(it) }
    }

    /** startActivity failed in the Activity. */
    fun launchFailed(pkg: String) {
        viewModelScope.launch {
            runCatching { c.launcher.launchFailed(pkg) }.onFailure { if (it is CancellationException) throw it }
            c.sessions.report(LaunchProblem(pkg, ProblemKind.CANNOT_START))
        }
    }

    /** Q2I is back in front: put the all-games settings back unless a game is being watched. */
    fun restoreIfNoSession() {
        viewModelScope.launch {
            val ok = try {
                c.launcher.restoreIfNoSession().all { it.ok }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
            if (!ok) message("Q2I couldn't put your all-games settings back. They return after a restart.")
        }
    }

    fun dismissProblem() = c.sessions.report(null)

    // ---- Dialogs ----

    fun openApp(pkg: String) = _state.update { it.copy(dialog = LibraryDialog.App(pkg)) }

    fun openLaunchOptions() {
        _state.update { it.copy(dialog = LibraryDialog.Options) }
        loadPreview()
    }

    private fun loadPreview() {
        _state.update { it.copy(cleanPreviewLoading = true) }
        viewModelScope.launch {
            val preview = try {
                withContext(Dispatchers.IO) {
                    val lru = c.diagnostics.read(DiagCommand.LRU)?.let { DiagParsers.lru(it.stdout) }?.takeIf { it.isNotEmpty() }
                        ?: return@withContext null
                    val plan = CleanLaunch.plan(lru, "", c.library.read().cleanLaunch, c.catalog) { pkg -> isUserApp(pkg) }
                    CleanPreview(plan.stop.map { c.catalog?.get(it.pkg)?.label ?: c.libraryRepo.label(it.pkg) })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            _state.update { it.copy(cleanPreview = preview, cleanPreviewLoading = false) }
        }
    }

    private fun isUserApp(pkg: String) = _state.value.app(pkg)?.let { it.source != dev.q2i.core.AppSource.META } == true

    fun dismissDialog() = _state.update { it.copy(dialog = null, tune = null) }

    // ---- Covers ----

    fun pickCover(pkg: String) {
        pendingCover = pkg
        _events.tryEmit(LibraryEvent.PickCover(pkg))
    }

    /** null = the picker was cancelled. */
    fun coverPicked(uri: Uri?) {
        val pkg = pendingCover ?: return
        pendingCover = null
        uri ?: return
        viewModelScope.launch {
            try {
                Covers.saveCustom(getApplication(), pkg, uri)
                val next = withContext(Dispatchers.IO) { c.library.update { f -> f.withPrefs(pkg) { it.copy(customCover = true) } } }
                _state.update { it.copy(file = next, coverRev = it.coverRev + 1) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message("Q2I couldn't use that picture: ${e.message}")
            }
        }
    }

    fun resetCover(pkg: String) {
        viewModelScope.launch {
            try {
                Covers.deleteCustom(getApplication(), pkg)
                val next = withContext(Dispatchers.IO) { c.library.update { f -> f.withPrefs(pkg) { it.copy(customCover = false) } } }
                _state.update { it.copy(file = next, coverRev = it.coverRev + 1) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message("Q2I couldn't save that: ${e.message}")
            }
        }
    }

    // ---- Messages ----

    fun message(text: String, actionLabel: String? = null, action: (() -> Unit)? = null) =
        _state.update { it.copy(message = LibraryMessage(++messageId, text, actionLabel, action)) }

    fun clearMessage(id: Long) = _state.update { s -> if (s.message?.id == id) s.copy(message = null) else s }
}
