package dev.q2i.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.q2i.container
import dev.q2i.core.AppInfo
import dev.q2i.core.AppKind
import dev.q2i.launch.LaunchException
import dev.q2i.launch.LaunchOptions
import dev.q2i.core.BatteryHealth
import dev.q2i.core.BatteryNow
import dev.q2i.core.BatterySample
import dev.q2i.core.CleanupItem
import dev.q2i.core.ControllerBattery
import dev.q2i.core.DiagCommand
import dev.q2i.core.DiagParsers
import dev.q2i.core.DiagnosticsSnapshot
import dev.q2i.core.DiskStats
import dev.q2i.core.DrainAnalyzer
import dev.q2i.core.DrainSummary
import dev.q2i.core.HealthReport
import dev.q2i.core.ReportExtras
import dev.q2i.core.UpdatePlanner
import dev.q2i.core.LogBy
import dev.q2i.core.MemoryNow
import dev.q2i.core.MetaProcessCount
import dev.q2i.core.Offender
import dev.q2i.core.OptId
import dev.q2i.core.OptResult
import dev.q2i.core.OptimizationCard
import dev.q2i.core.OptimizationEngine
import dev.q2i.core.PerfProfile
import dev.q2i.core.PropResult
import dev.q2i.core.RecordStatus
import dev.q2i.core.SourceKind
import dev.q2i.core.ThermalSnapshot
import dev.q2i.core.durationText
import dev.q2i.health.BatterySampler
import dev.q2i.health.SnapshotResult
import dev.q2i.health.ChargeReminder
import dev.q2i.health.Guards
import dev.q2i.core.WifiReport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.ZoneId
import kotlin.math.abs

enum class HistoryRange(val days: Long, val title: String) { DAY(1, "24 hours"), WEEK(7, "7 days") }

data class BatteryView(
    val now: BatteryNow,
    val health: BatteryHealth,
    val drain: DrainSummary?,
    val timeLeft: Duration?,
    val controllers: List<ControllerBattery>?,
    val autoSleepMs: Long?,
    /** Android's own time-to-full while charging (ms), or null. */
    val chargeTimeMs: Long? = null,
    /** Battery capacity used for the estimates (learned, else from the counter, else design). */
    val capacityMah: Double = 3000.0,
)

data class MemoryView(val memory: MemoryNow, val meta: MetaProcessCount?)

data class StorageView(val disk: DiskStats?, val freeBytes: Long, val totalBytes: Long, val topCaches: List<Pair<String, Long>>)

data class CleanupRequest(val id: OptId, val items: List<CleanupItem>, val selected: Set<String>)

data class GameChoice(val pkg: String, val label: String)

data class PerfUi(
    val global: PerfProfile,
    val games: Map<String, PerfProfile>,
    val choices: List<GameChoice>,
    val results: List<PropResult> = emptyList(),
)

data class HealthUiState(
    val battery: Section<BatteryView> = Section.Loading,
    val history: List<BatterySample> = emptyList(),
    val historyRange: HistoryRange = HistoryRange.DAY,
    val thermal: Section<ThermalSnapshot> = Section.Loading,
    val memory: Section<MemoryView> = Section.Loading,
    val background: Section<List<Offender>> = Section.Loading,
    val backgroundHours: Double? = null,
    val storage: Section<StorageView> = Section.Loading,
    val cards: List<OptimizationCard> = emptyList(),
    val cardsLoading: Boolean = true,
    /** Live current (abs mA) while the screen is visible, and its 5-minute average. */
    val liveCurrentMa: Double? = null,
    val liveAverageMa: Double? = null,
    /** Plugged in, as read with the live current (the battery section's value is only as new as the last refresh). */
    val livePlugged: Boolean? = null,
    val bridgeConnected: Boolean = false,
    val fileAccess: Boolean = false,
    val busy: String? = null,
    val message: String? = null,
    val cleanup: CleanupRequest? = null,
    val perf: PerfUi? = null,
    val showExperimental: Boolean = false,
    val updatedAtEpochS: Long? = null,
    /** Sleep guard, controller history, recent sessions and the Overview alerts (null until the full read). */
    val guards: Guards? = null,
    val wifi: Section<WifiReport> = Section.Loading,
    val chargeReminder: Boolean = false,
)

sealed interface HealthEvent {
    data class OpenSettings(val actions: List<String>) : HealthEvent
    data class Launch(val pkg: String, val intent: android.content.Intent) : HealthEvent
    data class Share(val text: String) : HealthEvent
    /** Packages changed (deep sleep / wake): the other tabs should reload. */
    data object PackagesChanged : HealthEvent
}

class HealthViewModel(app: Application) : AndroidViewModel(app) {
    private val c = app.container
    private val _state = MutableStateFlow(HealthUiState(showExperimental = c.showExperimental, chargeReminder = ChargeReminder.isOn(app)))
    val state: StateFlow<HealthUiState> = _state
    private val _events = MutableSharedFlow<HealthEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<HealthEvent> = _events

    private var last: SnapshotResult? = null
    private var lastAt = 0L
    private var apps: List<AppInfo> = emptyList()
    private var refreshJob: Job? = null
    private var liveJob: Job? = null
    private val liveWindow = ArrayDeque<Pair<Long, Double>>()
    @Volatile private var awaitingSettings = false

    private fun label(pkg: String): String = apps.firstOrNull { it.pkg == pkg }?.label ?: c.healthRepo.label(pkg)

    /** The name users know for [pkg]. */
    fun labelOf(pkg: String): String = label(pkg)

    // ---- Loading ----

    fun refresh(force: Boolean = false) {
        val fresh = System.currentTimeMillis() - lastAt < CACHE_MS && last != null
        if (!force && fresh) return
        if (refreshJob?.isActive == true) return
        refreshJob = viewModelScope.launch {
            try {
                // Phase 1: app APIs only, shown within a moment.
                val quick = withContext(Dispatchers.IO) { c.healthRepo.quick(_state.value.showExperimental) }
                publishQuick(quick)
                // Phase 2: everything, including Q2I's connection.
                apps = withContext(Dispatchers.IO) {
                    runCatching { c.device.loadApps(c.catalog, c.store.readApplied(), emptySet()) }.getOrDefault(apps)
                }
                val full = c.healthRepo.snapshot(_state.value.showExperimental, apps)
                val cards = withContext(Dispatchers.IO) {
                    val samples = c.health.samples.readSince(full.snapshot.takenAtEpochS - 35 * 86_400)
                    c.optimizer.evaluate(full.snapshot, samples, full.activity, ::label)
                }
                last = full
                lastAt = System.currentTimeMillis()
                publishFull(full, cards)
                // Health guards: from files Q2I already keeps, plus one filtered Wi-Fi dump.
                val guards = withContext(Dispatchers.IO) { runCatching { c.healthRepo.guards(full.snapshot, full.activity) }.getOrNull() }
                _state.update { it.copy(guards = guards) }
                val wifi = runCatching { c.healthRepo.wifi() }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                _state.update {
                    it.copy(wifi = wifi?.let { (r, src) -> Section.Ready(r, src) } ?: Section.Failed("Q2I can't read Wi-Fi right now."))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        cardsLoading = false,
                        message = "Could not read the headset's health: ${e.message ?: e::class.simpleName}",
                        background = if (it.background is Section.Loading) Section.Failed("Could not read this") else it.background,
                    )
                }
            }
        }
    }

    private fun historyFor(range: HistoryRange): List<BatterySample> {
        val now = System.currentTimeMillis() / 1000
        return runCatching { c.health.samples.readSince(now - range.days * 86_400) }.getOrDefault(emptyList())
    }

    private suspend fun publishQuick(s: DiagnosticsSnapshot) {
        val history = withContext(Dispatchers.IO) { historyFor(_state.value.historyRange) }
        val total = withContext(Dispatchers.IO) { runCatching { c.healthRepo.totalBytes() }.getOrNull() }
        _state.update { st ->
            st.copy(
                battery = batterySection(s, SourceKind.APP),
                history = history,
                thermal = s.thermal?.let { Section.Ready(it, SourceKind.APP) } ?: st.thermal,
                memory = s.memory?.let { Section.Ready(MemoryView(it, null), SourceKind.APP) } ?: Section.Failed("Q2I can't read memory right now."),
                storage = if (s.freeBytes != null && total != null) Section.Ready(StorageView(null, s.freeBytes ?: 0, total, emptyList()), SourceKind.APP) else st.storage,
                bridgeConnected = s.bridgeConnected,
                fileAccess = c.healthRepo.hasFileAccess(),
                updatedAtEpochS = s.takenAtEpochS,
            )
        }
    }

    private fun batterySection(s: DiagnosticsSnapshot, source: SourceKind): Section<BatteryView> {
        val b = s.battery ?: return Section.Failed("Q2I can't read the battery right now.")
        val health = BatteryHealth(b.cycleCount, s.checkin?.learnedMah, s.designMah)
        val view = BatteryView(
            now = b,
            health = health,
            drain = s.drain,
            timeLeft = if (b.plugged) null else DrainAnalyzer.timeLeft(b.levelPct, s.drain?.overall?.pctPerHour),
            controllers = s.controllers,
            autoSleepMs = s.vrPower?.autoSleepMs,
            chargeTimeMs = if (b.plugged) BatterySampler.chargeTimeRemainingMs(getApplication()) else null,
            capacityMah = DrainAnalyzer.capacityMah(s.checkin?.learnedMah, b, s.designMah),
        )
        return Section.Ready(view, source)
    }

    private suspend fun publishFull(r: SnapshotResult, cards: List<OptimizationCard>) {
        val s = r.snapshot
        val src = r.sources
        val history = withContext(Dispatchers.IO) { historyFor(_state.value.historyRange) }
        val total = withContext(Dispatchers.IO) { runCatching { c.healthRepo.totalBytes() }.getOrNull() }
        val needs = "Needs Q2I's connection"
        _state.update { st ->
            st.copy(
                battery = batterySection(s, SourceKind.APP),
                history = history,
                thermal = s.thermal?.let { Section.Ready(it, src[DiagCommand.THERMAL] ?: SourceKind.APP) }
                    ?: Section.Failed("Q2I can't read the temperature right now."),
                memory = s.memory?.let { Section.Ready(MemoryView(it, s.meta), src[DiagCommand.LRU] ?: SourceKind.APP) }
                    ?: Section.Failed("Q2I can't read memory right now."),
                background = when {
                    s.offenders != null -> Section.Ready(s.offenders.orEmpty(), src[DiagCommand.BATTERYSTATS] ?: SourceKind.BRIDGE)
                    !s.bridgeConnected -> Section.Unavailable(needs)
                    else -> Section.Failed("Q2I couldn't read the battery statistics.")
                },
                backgroundHours = s.checkin?.batteryHours,
                storage = if (total != null && s.freeBytes != null) Section.Ready(
                    StorageView(
                        disk = s.disk,
                        freeBytes = s.freeBytes ?: 0,
                        totalBytes = total,
                        topCaches = s.disk?.cacheByPackage.orEmpty().entries.sortedByDescending { it.value }.take(5).map { label(it.key) to it.value },
                    ),
                    src[DiagCommand.DISKSTATS] ?: SourceKind.APP,
                ) else Section.Failed("Q2I can't read storage right now."),
                cards = cards,
                cardsLoading = false,
                bridgeConnected = s.bridgeConnected,
                fileAccess = c.healthRepo.hasFileAccess(),
                updatedAtEpochS = s.takenAtEpochS,
            )
        }
    }

    fun setRange(r: HistoryRange) {
        _state.update { it.copy(historyRange = r) }
        viewModelScope.launch {
            val h = withContext(Dispatchers.IO) { historyFor(r) }
            _state.update { it.copy(history = h) }
        }
    }

    // ---- Live current ----

    fun startLive() {
        if (liveJob?.isActive == true) return
        liveJob = viewModelScope.launch {
            var lastGoodAt = 0L
            var plugged: Boolean? = null
            while (isActive) {
                val (ua, nowPlugged) = withContext(Dispatchers.IO) {
                    BatterySampler.currentUa(getApplication()) to BatterySampler.now(getApplication())?.plugged
                }
                val now = System.currentTimeMillis()
                // Charging and draining don't mix in one average: plugging in or out starts it again.
                if (nowPlugged != null && plugged != null && nowPlugged != plugged) liveWindow.clear()
                if (nowPlugged != null) plugged = nowPlugged
                if (ua != null) {
                    lastGoodAt = now
                    val ma = abs(ua) / 1000.0
                    liveWindow.addLast(now to ma)
                    while (liveWindow.isNotEmpty() && now - liveWindow.first().first > 5 * 60_000) liveWindow.removeFirst()
                    val avg = liveWindow.map { it.second }.average()
                    _state.update { it.copy(liveCurrentMa = ma, liveAverageMa = if (liveWindow.size >= 3) avg else null, livePlugged = plugged) }
                } else if (now - lastGoodAt > LIVE_STALE_MS) {
                    // One failed read keeps the last good value; only a lasting failure shows "unknown".
                    _state.update { it.copy(liveCurrentMa = null, livePlugged = plugged) }
                }
                delay(LIVE_MS)
            }
        }
    }

    fun stopLive() {
        liveJob?.cancel()
        liveJob = null
    }

    // ---- Actions ----

    private fun run(busy: String, block: suspend () -> Unit) {
        while (true) {
            val cur = _state.value
            if (cur.busy != null) return
            if (_state.compareAndSet(cur, cur.copy(busy = busy))) break
        }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message("Something went wrong: ${e.message ?: e::class.simpleName}")
            } finally {
                _state.update { it.copy(busy = null) }
                refresh(force = true)
            }
        }
    }

    private fun report(r: OptResult) = message(r.message)

    private fun baseline() = last?.let { c.optimizer.baseline(it.snapshot, c.health.samples.readSince(it.snapshot.takenAtEpochS - OptimizationEngine.BEFORE_WINDOW_S), it.activity) }
        ?: dev.q2i.core.Baseline()

    private fun userApps(): Set<String> = apps.filter { it.isUserApp }.map { it.pkg }.toSet()

    fun applyCard(card: OptimizationCard) {
        when (card.def.id) {
            OptId.AUTO_SLEEP -> run("Opening Power settings…") {
                val current = last?.snapshot?.vrPower?.autoSleepMs?.toString()
                c.optimizer.startGuided(OptId.AUTO_SLEEP, current, baseline())
                awaitingSettings = true
                _events.emit(HealthEvent.OpenSettings(listOf(BATTERY_SAVER_SETTINGS, android.provider.Settings.ACTION_SETTINGS)))
            }
            OptId.AUTO_UPDATE_APPS -> if (state.value.bridgeConnected) {
                run("Pausing app updates…") { report(c.updates.pauseAppUpdates(baseline())) }
            } else {
                run("Saving…") {
                    c.optimizer.startGuided(OptId.AUTO_UPDATE_APPS, null, baseline())
                    message("Thanks. Q2I will measure the difference over the next days.")
                }
            }
            OptId.SLEEP_BACKGROUND -> sleep(card.offenders.mapNotNull { it.sleepablePkg })
            OptId.CLEAR_CACHES -> run("Clearing caches…") { report(c.optimizer.clearCaches { c.healthRepo.freeBytes() }) }
            OptId.CLEAN_FILES, OptId.CLEAN_LEFTOVERS -> openCleanup(card.def.id)
            OptId.PERF_PROFILE -> openPerf()
            OptId.DOZE_ALLOWLIST_OCMS -> run("Working…") { report(c.optimizer.applyDozeRemoval(baseline())) }
            OptId.PROXIMITY_WARNING, OptId.PAUSE_OS_UPDATES -> Unit
        }
    }

    /** Deep sleep from the background list (one row) or the card (several). Refused packages never reach the shell. */
    fun sleep(pkgs: List<String>) {
        if (pkgs.isEmpty()) return
        run("Putting apps to sleep…") {
            val r = c.optimizer.sleepBackground(pkgs, userApps(), baseline())
            report(r)
            if (r.record != null) _events.emit(HealthEvent.PackagesChanged)
        }
    }

    fun undoCard(card: OptimizationCard) {
        when (card.def.id) {
            OptId.SLEEP_BACKGROUND -> run("Waking apps up…") {
                val r = c.optimizer.undoSleepBackground()
                report(r)
                _events.emit(HealthEvent.PackagesChanged)
            }
            OptId.DOZE_ALLOWLIST_OCMS -> run("Undoing…") { report(c.optimizer.revertDozeRemoval()) }
            OptId.PERF_PROFILE -> clearPerf()
            OptId.AUTO_SLEEP -> run("Saving…") {
                c.optimizer.markReverted(card.def.id)
                message("Noted. ${card.def.revertText}")
            }
            OptId.AUTO_UPDATE_APPS -> run("Saving…") {
                if (c.health.readOptimizations().current(OptId.AUTO_UPDATE_APPS)?.status == RecordStatus.APPLIED) {
                    report(c.updates.resumeAppUpdates())
                } else {
                    c.optimizer.markReverted(OptId.AUTO_UPDATE_APPS)
                    message("Noted. ${card.def.revertText}")
                }
            }
            OptId.PAUSE_OS_UPDATES -> Unit
            else -> Unit
        }
    }

    /** Back from Settings: re-read Auto sleep and confirm the new value. */
    fun onReturnFromSettings() {
        if (!awaitingSettings) return
        awaitingSettings = false
        run("Checking Auto sleep…") {
            val out = c.diagnostics.read(DiagCommand.VRPOWER)
            val vr = out?.let { DiagParsers.vrPower(it.stdout) }
            val snap = last?.snapshot ?: c.healthRepo.quick(_state.value.showExperimental)
            val live = vr?.autoSleepMs
            when {
                live == null -> message("Q2I can't read Auto sleep right now. It will check again on the next refresh.")
                c.optimizer.verifyGuided(OptId.AUTO_SLEEP, snap.copy(vrPower = vr)) != null ->
                    message("Auto sleep is now ${durationText(live)}. Q2I will measure the difference over the next days.")
                // The card offers the guide again (its Retry) while the value is above the limit.
                live > OptimizationEngine.AUTO_SLEEP_LIMIT_MS -> message("Auto sleep is still ${durationText(live)}.")
                else -> message("Auto sleep is ${durationText(live)}.")
            }
        }
    }

    // ---- Storage cleanup ----

    fun openCleanup(id: OptId) {
        val card = _state.value.cards.firstOrNull { it.def.id == id } ?: return
        if (card.items.isEmpty()) return
        _state.update { it.copy(cleanup = CleanupRequest(id, card.items, card.items.filter { i -> i.preselected }.map { i -> i.id }.toSet())) }
    }

    fun toggleCleanupItem(itemId: String) = _state.update { s ->
        val r = s.cleanup ?: return@update s
        s.copy(cleanup = r.copy(selected = if (itemId in r.selected) r.selected - itemId else r.selected + itemId))
    }

    fun setAllCleanupItems(selected: Boolean) = _state.update { s ->
        val r = s.cleanup ?: return@update s
        s.copy(cleanup = r.copy(selected = if (selected) r.items.map { it.id }.toSet() else emptySet()))
    }

    fun dismissCleanup() = _state.update { it.copy(cleanup = null) }

    fun confirmCleanup() {
        val req = _state.value.cleanup ?: return
        val items = req.items.filter { it.id in req.selected }
        _state.update { it.copy(cleanup = null) }
        if (items.isEmpty()) return
        when (req.id) {
            OptId.CLEAN_FILES -> run("Deleting files…") {
                val r = c.healthRepo.deleteSharedFiles(items)
                if (r.deleted.isNotEmpty()) c.optimizer.recordFilesDeleted(r.deleted, r.freedBytes)
                message(
                    listOfNotNull(
                        "Deleted ${r.deleted.size} of ${items.size} files" + (r.freedBytes?.let { " (${dev.q2i.core.formatBytes(it)} freed)" } ?: ""),
                        r.failed.takeIf { it.isNotEmpty() }?.let { f -> "Not deleted: " + f.joinToString("; ") { "${it.first.title} (${it.second})" } },
                    ).joinToString(". "),
                )
            }
            OptId.CLEAN_LEFTOVERS -> run("Deleting folders…") {
                val r = c.optimizer.deleteLeftovers(items, c.healthRepo.installedPackages()) { c.healthRepo.freeBytes() }
                val deleted = r.record?.packages.orEmpty().toSet()
                c.healthRepo.dropLeftovers(items.filter { i -> i.leftover?.let { "${it.root.dir}/${it.pkg}" } in deleted }.map { it.id }.toSet())
                report(r)
            }
            else -> Unit
        }
    }

    fun findDuplicates() = run("Looking for duplicate installers (.apk)…") {
        val found = c.healthRepo.findDuplicates()
        message(if (found.isEmpty()) "No duplicate installers (.apk) in Download." else "Found ${found.size} duplicate installers (.apk).")
    }

    fun scanLeftovers() = run("Measuring folders…") {
        val found = c.healthRepo.scanLeftovers()
        message(
            when {
                found == null -> "Q2I needs Q2I's connection to measure folders."
                found.isEmpty() -> "No leftovers from removed apps."
                else -> "Found ${found.size} leftover folders."
            },
        )
    }

    // ---- Performance ----

    fun openPerf() {
        viewModelScope.launch {
            val ui = withContext(Dispatchers.IO) { perfUi() }
            _state.update { it.copy(perf = ui) }
        }
    }

    private fun perfUi(results: List<PropResult> = emptyList()): PerfUi {
        val g = c.perf.globalProps()
        val global = PerfProfile(
            refreshRate = g[dev.q2i.core.PerfProp.REFRESH_RATE],
            cpuLevel = g[dev.q2i.core.PerfProp.CPU_LEVEL],
            gpuLevel = g[dev.q2i.core.PerfProp.GPU_LEVEL],
            foveationLevel = g[dev.q2i.core.PerfProp.FOVEATION_LEVEL],
            textureScale = g[dev.q2i.core.PerfProp.TEXTURE_WIDTH]?.let { w ->
                PerfProfile.TEXTURE_SCALES.firstOrNull { PerfProfile.textureSize(PerfProfile.DEFAULT_TEXTURE_WIDTH, it) == w }
            },
        )
        return PerfUi(
            global = global,
            games = c.health.readPerf().games,
            choices = apps.filter { it.isUserApp }.map { GameChoice(it.pkg, it.label) }.sortedBy { it.label.lowercase() },
            results = results,
        )
    }

    fun dismissPerf() = _state.update { it.copy(perf = null) }

    private fun perfMessage(results: List<PropResult>, okText: String) {
        val failed = results.filterNot { it.ok }
        message(if (failed.isEmpty()) okText else failed.joinToString("; ") { "${propName(it.prop)} couldn't be set" })
        _state.update { s -> s.copy(perf = s.perf?.copy(results = results)) }
    }

    fun applyPerf(profile: PerfProfile) = run("Applying game settings…") {
        perfMessage(c.launcher.applyGlobal(profile), "Game settings applied and verified")
        _state.update { it.copy(perf = perfUi(it.perf?.results.orEmpty())) }
    }

    fun clearPerf() = run("Clearing game settings…") {
        perfMessage(c.launcher.clearGlobal(), "Back to the headset's own settings")
        _state.update { s -> s.copy(perf = s.perf?.let { perfUi(it.results) }) }
    }

    fun saveGameProfile(pkg: String, profile: PerfProfile?) {
        run("Saving…") {
            c.health.updatePerf { f -> f.copy(games = if (profile == null) f.games - pkg else f.games + (pkg to profile)) }
            message(if (profile == null) "Removed the settings for ${label(pkg)}" else "Saved the settings for ${label(pkg)}")
            _state.update { s -> s.copy(perf = s.perf?.let { perfUi(it.results) }) }
        }
    }

    /**
     * Saves [profile] for the game, then starts it through the Library's launcher (same settings, clean launch and
     * session watcher as a Play in the Library), and asks MainActivity to start the activity.
     */
    fun playGame(pkg: String, profile: PerfProfile?) {
        run("Starting…") {
            c.health.updatePerf { f -> f.copy(games = if (profile == null) f.games - pkg else f.games + (pkg to profile)) }
            // The real kind: a 2D app gets neither game settings nor a clean launch, like a Play in the Library.
            val kind = c.libraryRepo.kindOf(pkg)
            if (kind == null) {
                message("Q2I can't start this app; start it from your library.")
                return@run
            }
            val prepared = try {
                c.launcher.prepare(pkg, kind, LaunchOptions(applySettings = true, cleanLaunch = c.library.read().cleanLaunchFor(pkg))) {}
            } catch (e: LaunchException) {
                message("Q2I can't start this app; start it from your library.")
                return@run
            }
            if (prepared.props.any { !it.ok }) perfMessage(prepared.props, "")
            prepared.notes.firstOrNull()?.let { message(it) }
            if (kind != AppKind.VR && profile != null) message("Saved. Game settings apply to VR games only, so ${label(pkg)} starts as usual.")
            _events.emit(HealthEvent.Launch(pkg, prepared.intent))
        }
    }

    // ---- Misc ----

    /** The charging reminder switch; the screen asks for the notification permission first. */
    fun setChargeReminder(on: Boolean) {
        ChargeReminder.setOn(getApplication(), on)
        _state.update { it.copy(chargeReminder = on) }
        if (on) {
            val canNotify = ChargeReminder.canNotify(getApplication())
            message(
                if (canNotify) "Q2I will remind you at ${ChargeReminder.LEVEL_PCT} % while charging."
                else "Q2I isn't allowed to show notifications, so the reminder can't appear. Allow notifications for Q2I in Settings > Apps.",
            )
            viewModelScope.launch(Dispatchers.IO) {
                BatterySampler.now(getApplication())?.let { ChargeReminder.onBattery(getApplication(), it.levelPct, it.plugged) }
            }
        }
    }

    /** Opens Meta's Power settings (Auto sleep, Auto Wake). */
    fun openPowerSettings() {
        _events.tryEmit(HealthEvent.OpenSettings(listOf(BATTERY_SAVER_SETTINGS, android.provider.Settings.ACTION_SETTINGS)))
    }

    fun setShowExperimental(on: Boolean) {
        c.showExperimental = on
        _state.update { it.copy(showExperimental = on) }
        refresh(force = true)
    }

    /** Top optimizations for the Overview. */
    fun topCards(cards: List<OptimizationCard> = _state.value.cards): List<OptimizationCard> = c.optimizer.top(cards, 3)

    fun exportReport() {
        val snap = last?.snapshot
        if (snap == null) {
            message("Wait until the health check has finished.")
            return
        }
        val st = _state.value
        viewModelScope.launch {
            val text = withContext(Dispatchers.IO) {
                val guards = st.guards
                val extras = ReportExtras(
                    standby = guards?.standby,
                    controllerHistory = guards?.controllerHistory.orEmpty(),
                    controllerAlerts = guards?.controllerAlerts.orEmpty(),
                    sessions = guards?.sessions.orEmpty(),
                    wifi = when (val w = st.wifi) {
                        is Section.Ready -> w.value
                        else -> null
                    },
                    updates = runCatching { c.updateStore.readConfigOrNull() }.getOrNull(),
                    vros = c.vrosBuild,
                    supportedTarget = UpdatePlanner.supportedTarget(
                        c.catalogs.filter { it.file.device.isEmpty() || it.file.device == android.os.Build.DEVICE }.mapNotNull { it.file.vrosBuild },
                        c.vrosBuild,
                    ),
                    quiet = runCatching { c.launcher.quiet.read() }.getOrNull(),
                    zone = ZoneId.systemDefault(),
                )
                HealthReport.text(snap, st.cards, ::label, c.clock.instant(), extras)
            }
            _events.emit(HealthEvent.Share(text))
        }
    }

    fun message(text: String) = _state.update { it.copy(message = text) }

    fun clearMessage() = _state.update { it.copy(message = null) }

    companion object {
        private const val CACHE_MS = 2 * 60_000L
        private const val LIVE_MS = 5_000L
        private const val LIVE_STALE_MS = 30_000L
        const val BATTERY_SAVER_SETTINGS = "android.settings.BATTERY_SAVER_SETTINGS"

        fun propName(p: dev.q2i.core.PerfProp) = when (p) {
            dev.q2i.core.PerfProp.REFRESH_RATE -> "Refresh rate"
            dev.q2i.core.PerfProp.CPU_LEVEL -> "CPU level"
            dev.q2i.core.PerfProp.GPU_LEVEL -> "GPU level"
            dev.q2i.core.PerfProp.FOVEATION_LEVEL, dev.q2i.core.PerfProp.FOVEATION_DYNAMIC -> "Foveation"
            dev.q2i.core.PerfProp.TEXTURE_WIDTH, dev.q2i.core.PerfProp.TEXTURE_HEIGHT -> "Detail"
        }
    }
}
