package dev.q2i.ui

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.q2i.bridge.BridgeState
import dev.q2i.container
import dev.q2i.updates.UpdatePause
import dev.q2i.core.RecordStatus
import dev.q2i.core.OptId
import dev.q2i.core.ActionKind
import dev.q2i.core.AppInfo
import dev.q2i.core.AppState
import dev.q2i.core.Applied
import dev.q2i.core.StateFileDamaged
import dev.q2i.core.UpdateStore
import dev.q2i.data.StateRepair
import dev.q2i.core.ApplyResult
import dev.q2i.core.Catalog
import dev.q2i.core.ChangeKind
import dev.q2i.core.CustomProfile
import dev.q2i.core.DriftItem
import dev.q2i.core.InsightInput
import dev.q2i.core.InsightReport
import dev.q2i.core.LogBy
import dev.q2i.core.LogEntry
import dev.q2i.core.LogKind
import dev.q2i.core.NotificationPolicy
import dev.q2i.core.NotificationState
import dev.q2i.core.NotificationStatus
import dev.q2i.core.Override
import dev.q2i.core.Parsers
import dev.q2i.core.Plan
import dev.q2i.core.Policy
import dev.q2i.core.Profile
import dev.q2i.core.ProfileAction
import dev.q2i.core.ProfileDef
import dev.q2i.core.Profiles
import dev.q2i.core.Resolution
import dev.q2i.core.ShellConfig
import dev.q2i.core.SuggestedAction
import dev.q2i.shell.ShellStarter
import dev.q2i.data.AppIcons
import dev.q2i.data.DeviceRepository.Companion.PERF
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicLong

/** One day of the action log, newest entries first. */
@Immutable
data class LogDay(val day: LocalDate?, val entries: List<LogEntry>)

/**
 * Everything read from the device and the state files. Only a refresh replaces it (plus the
 * in-memory profile edits, which are written to disk right after). The derived fields are
 * computed once per refresh, off the main thread, so screens never compute them in composition.
 */
@Immutable
data class DeviceData(
    /** Sorted by label. */
    val apps: List<AppInfo> = emptyList(),
    val report: InsightReport? = null,
    val applied: Applied = Applied(),
    /** Oldest first; the log file is capped at 2,000 entries. */
    val log: List<LogEntry> = emptyList(),
    val drift: List<DriftItem> = emptyList(),
    /** The user's per-app choices (overrides.json). */
    val overrides: Map<String, Override> = emptyMap(),
    /** The user's own profiles (profiles.json). */
    val customProfiles: List<CustomProfile> = emptyList(),
    /** The profile last applied, built-in or custom. */
    val activeProfile: ProfileDef? = null,
    val usageAccess: Boolean = true,
    /** When this was read: the "now" for relative times such as "Used 3 days ago". */
    val loadedAt: Instant = Instant.EPOCH,
    val byPkg: Map<String, AppInfo> = emptyMap(),
    /** The choices the user may make per app ([Policy.allowedOverrides]). */
    val allowed: Map<String, Set<Override>> = emptyMap(),
    /** Apps with at most one allowed choice (shown with a lock). */
    val lockedPkgs: Set<String> = emptySet(),
    /** Newest day first. */
    val logByDay: List<LogDay> = emptyList(),
    /** The newest 8 entries, newest first. */
    val recentLog: List<LogEntry> = emptyList(),
) {
    fun label(pkg: String): String = byPkg[pkg]?.label ?: pkg
    fun override(pkg: String): Override = overrides[pkg] ?: Override.FOLLOW_PROFILE
    fun isLocked(pkg: String): Boolean = pkg in lockedPkgs

    companion object {
        fun build(
            apps: List<AppInfo>,
            report: InsightReport?,
            applied: Applied,
            log: List<LogEntry>,
            drift: List<DriftItem>,
            overrides: Map<String, Override>,
            customProfiles: List<CustomProfile>,
            activeProfile: ProfileDef?,
            usageAccess: Boolean,
            now: Instant,
            catalog: Catalog?,
            zone: ZoneId = ZoneId.systemDefault(),
        ): DeviceData {
            val allowed = apps.associate { it.pkg to Policy.allowedOverrides(it.pkg, catalog, it.isUserApp) }
            val newestFirst = log.asReversed()
            return DeviceData(
                apps = apps, report = report, applied = applied, log = log, drift = drift, overrides = overrides,
                customProfiles = customProfiles, activeProfile = activeProfile, usageAccess = usageAccess, loadedAt = now,
                byPkg = apps.associateBy { it.pkg },
                allowed = allowed,
                lockedPkgs = allowed.filterValues { it.size <= 1 }.keys,
                logByDay = newestFirst.groupBy { localDate(it, zone) }.map { (day, entries) -> LogDay(day, entries) },
                recentLog = newestFirst.take(8),
            )
        }

        private fun localDate(e: LogEntry, zone: ZoneId): LocalDate? =
            runCatching { Instant.parse(e.t).atZone(zone).toLocalDate() }.getOrNull()
    }
}

/** A running plan: step [step] of [total] is being applied (step 0 = about to start). */
@Immutable
data class ApplyProgress(val title: String, val step: Int, val total: Int) {
    val text: String get() = if (step <= 0) "Starting…" else "Applying $step of $total…"
    val fraction: Float get() = if (total <= 0) 0f else step.coerceIn(0, total).toFloat() / total
}

/** Uninstalling [step] of [total] ([label]); step 0 = about to start. [system]: through Android's own dialog, one app at a time. */
@Immutable
data class UninstallProgress(val step: Int, val total: Int, val label: String, val system: Boolean = false, val action: String = "Uninstalling") {
    val text: String get() = if (step <= 0) "Starting…" else "$action $step of $total…"
}

/**
 * After an uninstall: what happened to each app, and what they left in shared storage. [selected] holds paths.
 * Shown as one dialog; the leftovers go to Q2I's trash (7 days), never deleted for good from here.
 */
@Immutable
data class UninstallReview(
    val results: List<dev.q2i.core.UninstallOutcome>,
    val leftovers: List<dev.q2i.core.LeftoverItem>,
    val selected: Set<String>,
    /** No "Access all files": Q2I couldn't look for leftovers. */
    val noFileAccess: Boolean = false,
    val freedBytes: Long = 0,
)

sealed interface MainEvent {
    /** No system connection: uninstall these through Android's dialog, one after the other. */
    data class SystemUninstall(val pkgs: List<String>) : MainEvent
    /** Apps were removed: the library and health should read again. */
    data object PackagesRemoved : MainEvent
}

/** A snackbar message. Shown one at a time, oldest first, and removed by [id] once shown. */
data class UserMessage(val id: Long, val text: String, val actionLabel: String? = null, val action: (() -> Unit)? = null)

@Immutable
data class UiState(
    val loading: Boolean = true,
    val bridge: BridgeState = BridgeState.Connecting,
    val catalogFound: Boolean = true,
    val osBuild: String = "",
    val autoReapply: Boolean = true,
    val autoReconnect: Boolean = true,
    /** Device data: only a refresh writes it. */
    val data: DeviceData = DeviceData(),
    // UI-owned: only user actions write these.
    val plan: Plan? = null,
    /** Packages the user unticked in the plan preview. */
    val planExcluded: Set<String> = emptySet(),
    val busy: String? = null,
    /** Set while a profile plan is being applied, for "Applying 7 of 23…". */
    val applying: ApplyProgress? = null,
    val messages: List<UserMessage> = emptyList(),
    /** State files that can't be read, even from their backup: Q2I changes nothing until they are set aside. */
    val damagedFiles: List<String> = emptyList(),
    /** Shell mode (shell.json, made to agree with the starter component), read with every load. */
    val shell: ShellConfig = ShellConfig(),
    /** Apps waiting for the user's OK to uninstall (the confirm dialog). */
    val uninstallAsk: List<String>? = null,
    val uninstalling: UninstallProgress? = null,
    val uninstallReview: UninstallReview? = null,
    /** Save backup choice in the uninstall confirm dialog. */
    val uninstallSaves: UninstallSaves? = null,
    /** A save backup failed: uninstall anyway? */
    val saveProblem: SaveBackupProblem? = null,
) {
    val canChange: Boolean get() = bridge is BridgeState.Connected && catalogFound && busy == null && damagedFiles.isEmpty()

    // Shortcuts to [data], so screens can keep reading state.apps etc.
    val apps: List<AppInfo> get() = data.apps
    val report: InsightReport? get() = data.report
    val applied: Applied get() = data.applied
    val log: List<LogEntry> get() = data.log
    val drift: List<DriftItem> get() = data.drift
    val overrides: Map<String, Override> get() = data.overrides
    val customProfiles: List<CustomProfile> get() = data.customProfiles
    val activeProfile: ProfileDef? get() = data.activeProfile
    val usageAccess: Boolean get() = data.usageAccess
    fun label(pkg: String): String = data.label(pkg)
    fun override(pkg: String): Override = data.override(pkg)
}

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val c = app.container
    private val _state = MutableStateFlow(
        UiState(catalogFound = c.catalog != null, osBuild = c.osBuild, autoReapply = c.autoReapply, autoReconnect = c.autoReconnect),
    )
    val state: StateFlow<UiState> = _state

    // ---- Refresh bookkeeping (main thread only) ----
    private val loadMutex = Mutex()
    private var requestedGen = 0L
    private var landedGen = 0L
    private var pendingSlow = false
    private var pendingDrift = false
    /** Bumped by every in-memory profile edit, so a load that read profiles.json before the edit doesn't undo it. */
    private var profilesVersion = 0L
    private val profileWrites = Mutex()

    // ---- Owned by the load (guarded by loadMutex) ----
    private var lastDriftAt = 0L
    private var lastDrift: List<DriftItem> = emptyList()

    private val messageIds = AtomicLong(1)

    /** Installs, updates and removals: labels and sizes must be read again. */
    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            intent.data?.schemeSpecificPart?.let(AppIcons::forget)
            c.device.invalidate()
            refresh()
        }
    }

    init {
        viewModelScope.launch { c.bridge.state.collect { b -> _state.update { it.copy(bridge = b) } } }
        ContextCompat.registerReceiver(
            app,
            packageReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_CHANGED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addDataScheme("package")
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        // Opening Q2I never switches wireless debugging on, except before Q2I has ever connected (first-run setup).
        reconnect(enableWireless = c.bridge.isFirstRun)
    }

    override fun onCleared() {
        runCatching { getApplication<Application>().unregisterReceiver(packageReceiver) }
        super.onCleared()
    }

    /** Q2I has never connected on this install: the setup (in the headset or on a PC) hasn't been done yet. */
    val neverConnected: Boolean get() = c.bridge.isFirstRun

    /** [enableWireless]: an explicit Reconnect / Turn on press, which may switch wireless debugging on. */
    fun reconnect(enableWireless: Boolean = true): Job = viewModelScope.launch {
        c.bridge.connect(enableWireless = enableWireless)
        reload(slow = false, drift = true)
    }

    /**
     * On resume. Fast: state files, enabled flags and processes. Usage, sizes and labels are
     * re-read only when older than 5 minutes or after a package change; drift at most every 10 minutes.
     */
    fun refresh(): Job = viewModelScope.launch { reload(slow = false, drift = false) }

    /** An explicit refresh: re-reads everything now. */
    fun refreshAll(): Job = viewModelScope.launch { reload(slow = true, drift = true) }

    /**
     * Single-flight: loads never overlap, and requests made while a load runs are served by one
     * more load afterwards. A load result never replaces a newer one, and it only replaces
     * [UiState.data] (plus a re-planned preview): busy, messages and the plan stay as the user left them.
     */
    private suspend fun reload(slow: Boolean, drift: Boolean) {
        val gen = ++requestedGen
        if (slow) pendingSlow = true
        if (drift) pendingDrift = true
        loadMutex.withLock {
            if (landedGen >= gen) return // a load that started after this request already landed
            val upTo = requestedGen
            val wantSlow = pendingSlow
            val wantDrift = pendingDrift
            pendingSlow = false
            pendingDrift = false
            val profilesAt = profilesVersion
            val planBefore = _state.value.plan
            try {
                val (d, replanned) = withContext(Dispatchers.IO) {
                    val d = load(wantSlow, wantDrift)
                    d to planBefore?.let { replan(it, d) }
                }
                val damaged = withContext(Dispatchers.IO) { damagedFiles() }
                val shell = withContext(Dispatchers.IO) { readShell() }
                landedGen = upTo
                _state.update { s ->
                    val data = if (profilesVersion == profilesAt) d else d.withProfiles(s.data.customProfiles)
                    s.copy(
                        loading = false,
                        damagedFiles = damaged,
                        shell = shell ?: s.shell,
                        data = data,
                        plan = if (s.plan === planBefore) replanned else s.plan?.let { replan(it, data) },
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                landedGen = upTo
                Log.e(PERF, "Refresh failed", e)
                val damaged = withContext(Dispatchers.IO) { damagedFiles() }
                _state.update { it.copy(loading = false, damagedFiles = damaged) }
                message("Could not read the headset's state: ${e.message ?: e::class.simpleName}")
            }
        }
    }

    private suspend fun load(slow: Boolean, forceDrift: Boolean): DeviceData {
        val t0 = SystemClock.elapsedRealtime()
        // A damaged applied.json shows as nothing applied; the damaged-file notice says why and changes stay paused.
        val applied = readAppliedOrEmpty()
        val connected = c.bridge.isConnected
        val driftDue = forceDrift || t0 - lastDriftAt > DRIFT_MS || lastDriftAt == 0L
        var bridgeMs = 0L
        var appsMs = 0L
        // The bridge reads (drift, processes) and the local reads (package manager, usage) don't
        // depend on each other, so they run side by side.
        val (bridgeRead, appsRead) = coroutineScope {
            val b = async {
                val drift = when {
                    !connected -> emptyList()
                    driftDue -> runCatching { c.engine.checkDrift() }
                        .onFailure { if (it is CancellationException) throw it else Log.w(PERF, "Drift check failed", it) }
                        .getOrNull()
                        ?.also { lastDrift = it; lastDriftAt = SystemClock.elapsedRealtime() }
                        ?: lastDrift
                    else -> lastDrift
                }
                val processes = if (connected) c.engine.processes() else null
                bridgeMs = SystemClock.elapsedRealtime() - t0
                drift to processes
            }
            val a = async {
                c.device.loadApps(c.catalog, applied, emptySet(), slow).also { appsMs = SystemClock.elapsedRealtime() - t0 }
            }
            b.await() to a.await()
        }
        val (drift, processes) = bridgeRead
        val running = processes.orEmpty().map(Parsers::processPackage).toSet()
        // checkDrift may have dropped kept-on packages from applied.json.
        val appliedNow = if (connected && driftDue) readAppliedOrEmpty() else applied
        val apps = appsRead.map { a ->
            val asleep = a.state == AppState.SLEEPING && a.pkg !in appliedNow.sleeping
            if (a.pkg !in running && !asleep) a
            else a.copy(runningNow = a.pkg in running, state = if (asleep) AppState.NORMAL else a.state)
        }
        val t1 = SystemClock.elapsedRealtime()
        val log = c.store.log.readAll()
        val overrides = c.store.readOverrides()
        val custom = c.store.readProfiles()
        val profile = Profiles.resolve(appliedNow.profile, custom)
        val wifiOff = c.bridge.state.value as? BridgeState.WirelessDebuggingOff
        val report = c.insights.evaluate(
            InsightInput(
                apps, log, drift, connected, profile, processes?.let(Parsers::metaProcessCount),
                catalogVrosBuild = c.catalog?.file?.vrosBuild, deviceVrosBuild = c.vrosBuild,
                overrides = overrides,
                wirelessDebuggingOff = wifiOff != null,
                wirelessTurnedOffSinceQ2i = wifiOff?.sinceQ2iTurnedItOn == true,
            ),
        )
        val data = DeviceData.build(
            apps, report, appliedNow, log, drift, overrides, custom, profile, c.device.hasUsageAccess(), c.clock.instant(), c.catalog,
        )
        Log.d(
            PERF, "load: total ${SystemClock.elapsedRealtime() - t0} ms (bridge ${bridgeMs} ms with drift ${if (connected && driftDue) "run" else "skipped"}, " +
                "apps ${appsMs} ms in parallel, files+insights ${SystemClock.elapsedRealtime() - t1} ms), " +
                "${log.size} log entries, bridge ${if (connected) "on" else "off"}",
        )
        return data
    }

    /** [plan] made again against [d]; null when its custom profile no longer exists. */
    private fun replan(plan: Plan, d: DeviceData): Plan? {
        val p = plan.profile ?: return plan
        val def = if (p is CustomProfile) d.customProfiles.firstOrNull { it.id == p.id } ?: return null else p
        return c.engine.planProfile(def, d.byPkg.keys, d.applied, d.overrides)
    }

    private fun DeviceData.withProfiles(custom: List<CustomProfile>): DeviceData =
        copy(customProfiles = custom, activeProfile = Profiles.resolve(applied.profile, custom))

    // ---- Actions ----

    fun perform(action: SuggestedAction) {
        val pkg = action.pkg
        when (action.kind) {
            ActionKind.SLEEP -> pkg?.let { toggle(it, ChangeKind.SLEEP) }
            ActionKind.DISABLE -> pkg?.let { toggle(it, ChangeKind.DISABLE) }
            ActionKind.WAKE -> pkg?.let { toggle(it, ChangeKind.WAKE) }
            ActionKind.ENABLE -> pkg?.let { toggle(it, ChangeKind.ENABLE) }
            ActionKind.RESTORE -> pkg?.let(::restoreOne)
            ActionKind.REAPPLY -> reapply(pkg)
            ActionKind.KEEP_ON -> pkg?.let { setOverride(it, Override.KEEP_ON) }
            ActionKind.RECONNECT_BRIDGE -> reconnect()
            ActionKind.UNINSTALL -> pkg?.let { askUninstall(listOf(it)) }
        }
    }

    /** [undoable]: the success message offers Undo (the reverse toggle). */
    fun toggle(pkg: String, kind: ChangeKind, undoable: Boolean = true) {
        val d = _state.value.data
        val userApp = d.byPkg[pkg]?.isUserApp == true
        run("Working…") {
            val plan = c.engine.planToggle(pkg, kind, userApp)
            if (plan.isEmpty) message(plan.skipped.firstOrNull()?.reason ?: "Nothing to do")
            else report(
                c.engine.apply(plan, LogBy.user), toggleText(kind, d.label(pkg)),
                if (undoable) ({ toggle(pkg, kind.reverse(), undoable = false) }) else null,
            )
        }
    }

    private fun ChangeKind.reverse() = when (this) {
        ChangeKind.DISABLE -> ChangeKind.ENABLE
        ChangeKind.ENABLE -> ChangeKind.DISABLE
        ChangeKind.SLEEP -> ChangeKind.WAKE
        ChangeKind.WAKE -> ChangeKind.SLEEP
    }

    private fun toggleText(kind: ChangeKind, name: String) = when (kind) {
        ChangeKind.DISABLE -> "Turned off $name"
        ChangeKind.ENABLE -> "Turned $name back on"
        ChangeKind.SLEEP -> "Put $name to deep sleep"
        ChangeKind.WAKE -> "Woke $name"
    }

    /** Undo for a log entry: wake what was slept, enable what was disabled. */
    fun undo(entry: LogEntry) {
        val pkg = entry.pkg ?: return
        when (entry.kind) {
            LogKind.sleep -> toggle(pkg, ChangeKind.WAKE, undoable = false)
            LogKind.disable -> toggle(pkg, ChangeKind.ENABLE, undoable = false)
            else -> Unit
        }
    }

    fun canUndo(entry: LogEntry, applied: Applied): Boolean = entry.ok && entry.pkg != null && when (entry.kind) {
        LogKind.sleep -> entry.pkg in applied.sleeping
        LogKind.disable -> entry.pkg in applied.disabled
        else -> false
    }

    fun restoreOne(pkg: String) = run("Restoring…") {
        val r = c.engine.restoreOne(pkg)
        message(if (r.ok) "${r.change.label} is back to how it was" else "Could not restore: ${r.message}")
    }

    fun restoreAll() = run("Restoring everything…") {
        // Under the launch lock: game settings and Do not disturb can't change under a game starting or ending.
        val results = c.launcher.restoreEverything {
            c.engine.restoreAll(c.perf).also { runCatching { c.captureQuality.reset(LogBy.restore) }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it } }
        }
        val updates = c.updates.restoreAll()
        val notifs = c.notifications.restoreAll()
        // Private DNS filter: back to exactly what the headset had (including "not set").
        val dns = c.privateDns.restore()
        UpdatePause.sync(getApplication()).onFailure { message("Could not stop the update pause: ${it.message}") }
        // Shell mode: Horizon Home is the headset's home again.
        val shellLeftOn = runCatching { if (c.shell.read().enabled) ShellStarter.setEnabled(getApplication(), false) }.isFailure
        // Experimental "Let the headset sleep": Meta's installer goes back on the battery-saver exemption list.
        val doze = if (c.health.readOptimizations().current(OptId.DOZE_ALLOWLIST_OCMS)?.status == RecordStatus.APPLIED) {
            c.optimizer.revertDozeRemoval()
        } else {
            null
        }
        // Keep-awake, Wi-Fi/Bluetooth left off by the sleep guard, Android's battery saver; the options switch off.
        val powerLeft = dev.q2i.power.PowerGuards.restoreAll(getApplication())
        val failed = results.count { !it.ok }
        // Game settings that couldn't be cleared stay listed in applied.json.
        val propsLeft = readAppliedOrEmpty().props.keys
        val props = if (propsLeft.isEmpty()) "" else " ${propsLeft.size} game ${if (propsLeft.size == 1) "setting" else "settings"} couldn't be cleared; they reset at the next restart."
        val quietLeft = c.launcher.quiet.pending
        _notifications.value = emptyMap()
        message(
            when {
                failed > 0 -> "$failed apps could not be restored.$props See Settings > Activity."
                shellLeftOn -> "Apps are back.$props Shell mode couldn't be switched off; switch it off in Settings."
                dns.outcome == dev.q2i.core.DnsOutcome.FAILED -> "Apps are back.$props Private DNS: ${dns.message}"
                notifs.any { !it.ok } -> "Apps are back.$props Notifications for ${notifs.count { !it.ok }} apps couldn't be put back. See Settings > Activity."
                !updates.ok -> "Apps are back.$props Update settings: ${updates.message}"
                doze?.ok == false -> "Apps are back.$props Meta's installer: ${doze.message}"
                powerLeft.isNotEmpty() -> "Apps are back.$props Couldn't put back: ${powerLeft.joinToString()}. See Settings > Activity."
                quietLeft ->"Apps are back.$props Do not disturb is still on; switch it off in the headset's quick settings."
                propsLeft.isNotEmpty() -> "Apps are back.$props"
                else -> "Everything is back to how it was before Q2I"
            },
        )
    }

    /**
     * "Set aside and start fresh": renames a damaged state file (and its backup) to *.damaged-<time>; never deletes.
     * Q2I then starts that file from empty and changes are possible again.
     */
    fun setAsideDamaged(name: String) = run("Setting the damaged file aside…") {
        val dir = if (name == UpdateStore.CONFIG) c.updateStore.dir else c.store.dir
        val moved = StateRepair.setAside(dir, name, c.clock.instant())
        runCatching {
            c.engine.log(LogKind.info, null, "Set aside damaged $name as ${moved.joinToString { it.name }}", LogBy.user, true)
        }
        message("$name was set aside as ${moved.firstOrNull()?.name ?: name}. Q2I starts it fresh.")
    }

    private fun readAppliedOrEmpty(): Applied = try {
        c.store.readApplied()
    } catch (e: StateFileDamaged) {
        Applied()
    }

    /** Never throws: an unreadable file counts as damaged, not as an error. */
    private fun damagedFiles(): List<String> = runCatching {
        c.store.damagedFiles() + listOfNotNull(UpdateStore.CONFIG.takeIf { c.updateStore.readConfigOrNull() == null })
    }.getOrDefault(emptyList())

    fun reapply(pkg: String?) {
        val items = _state.value.data.drift.filter { pkg == null || it.pkg == pkg }
        run("Re-applying…") { report(c.engine.reapply(items, LogBy.user)) }
    }

    // ---- Per-app choices ----

    /** Where [app] ends up and why, given the active profile and the user's choice. */
    fun resolution(app: AppInfo, state: UiState = _state.value): Resolution =
        Policy.resolve(app.pkg, c.catalog, state.data.activeProfile, state.data.override(app.pkg), app.isUserApp)

    /** Precomputed per refresh; prefer [DeviceData.allowed] / [DeviceData.lockedPkgs] in lists. */
    fun allowedOverrides(app: AppInfo): Set<Override> =
        _state.value.data.allowed[app.pkg] ?: Policy.allowedOverrides(app.pkg, c.catalog, app.isUserApp)

    /** Saves the user's choice for one app and brings the app to that state right away. */
    fun setOverride(pkg: String, o: Override, undoable: Boolean = true) {
        val d = _state.value.data
        val app = d.byPkg[pkg]
        val userApp = app?.isUserApp == true
        val previous = d.override(pkg)
        val undo: (() -> Unit)? = if (undoable && previous != o) ({ setOverride(pkg, previous, undoable = false) }) else null
        run("Working…") {
            c.engine.setOverride(pkg, o, userApp)?.let { message(it); return@run }
            val plan = c.engine.planPackage(
                pkg, d.activeProfile, o,
                disabled = app?.state == AppState.DISABLED,
                sleeping = app?.state == AppState.SLEEPING || pkg in d.applied.sleeping,
                userApp = userApp,
            )
            val text = overrideText(o, d.label(pkg))
            if (plan.isEmpty) message(text, undo?.let { "Undo" }, undo)
            else report(c.engine.apply(plan, LogBy.user), text, undo)
        }
    }

    private fun overrideText(o: Override, name: String) = when (o) {
        Override.FOLLOW_PROFILE -> "$name follows the profile again"
        Override.KEEP_ON -> "$name stays on"
        Override.SLEEP -> "Put $name to deep sleep"
        Override.OFF -> "Turned off $name"
    }

    // ---- Notifications ----

    private val _notifications = MutableStateFlow<Map<String, NotificationStatus>>(emptyMap())

    /** POST_NOTIFICATIONS state per package, read when its detail pane opens (needs Q2I's connection). */
    val notifications: StateFlow<Map<String, NotificationStatus>> = _notifications

    private fun mayBlockNotifications(pkg: String): Boolean {
        val app = _state.value.data.byPkg[pkg]
        return NotificationPolicy.mayBlock(pkg, c.catalog?.get(pkg), app?.isUserApp == true)
    }

    /** Reads [pkg]'s notification state; quietly does nothing without Q2I's connection. */
    fun loadNotifications(pkg: String) {
        if (_state.value.bridge !is BridgeState.Connected) return
        viewModelScope.launch(Dispatchers.IO) {
            val st = c.notifications.status(pkg, mayBlockNotifications(pkg)) ?: return@launch
            _notifications.update { it + (pkg to st) }
        }
    }

    /** Blocks [pkg]'s notifications ([blocked]) or puts back what it had before Q2I blocked them. */
    fun setNotificationsBlocked(pkg: String, blocked: Boolean, undoable: Boolean = true) {
        val d = _state.value.data
        val app = d.byPkg[pkg]
        run(if (blocked) "Blocking notifications…" else "Allowing notifications…") {
            val r = if (blocked) c.notifications.block(pkg, c.catalog?.get(pkg), app?.isUserApp == true) else c.notifications.restore(pkg)
            val st = r.status
            if (st == null) {
                loadNotifications(pkg)
            } else {
                // The core answers as if blocking were allowed; the policy decides for this app.
                val shown = if (st.state == NotificationState.ALLOWED) st.copy(mayChange = mayBlockNotifications(pkg)) else st
                _notifications.update { it + (pkg to shown) }
            }
            val name = d.label(pkg)
            val undo: (() -> Unit)? = if (undoable && r.ok) ({ setNotificationsBlocked(pkg, !blocked, undoable = false) }) else null
            message(
                if (!r.ok) r.message
                else if (blocked) "Blocked notifications from $name"
                else "Notifications from $name are back to how they were",
                undo?.let { "Undo" }, undo,
            )
        }
    }

    /** Undo for a profile apply: each changed package back to its original state, and the previous profile name. */
    private fun restorePackages(pkgs: List<String>, profile: String?) = run("Undoing…") {
        val results = pkgs.map { c.engine.restoreOne(it) }
        c.store.updateApplied { it.copy(profile = profile) }
        val failed = results.count { !it.ok }
        message(
            if (failed == 0) "Restored ${pkgs.size} ${if (pkgs.size == 1) "app" else "apps"}"
            else "$failed of ${pkgs.size} apps could not be restored. See Settings > Activity.",
        )
    }

    // ---- Profiles ----

    fun previewProfile(profile: ProfileDef) {
        val d = _state.value.data
        val plan = c.engine.planProfile(profile, d.byPkg.keys, d.applied, d.overrides)
        _state.update { it.copy(plan = plan, planExcluded = emptySet()) }
    }

    /** Ticks or unticks every change to [pkg] in the plan preview. */
    fun togglePlanLine(pkg: String) = _state.update {
        it.copy(planExcluded = if (pkg in it.planExcluded) it.planExcluded - pkg else it.planExcluded + pkg)
    }

    fun setAllPlanLines(included: Boolean) = _state.update {
        it.copy(planExcluded = if (included) emptySet() else it.plan?.packages.orEmpty().toSet())
    }

    fun dismissPlan() = _state.update { it.copy(plan = null, planExcluded = emptySet()) }

    fun applyPlan() {
        val s = _state.value
        val plan = s.plan?.excluding(s.planExcluded) ?: return
        if (plan.isEmpty || s.busy != null) return
        val title = plan.profile?.title ?: "changes"
        val previousProfile = s.data.applied.profile
        val total = plan.changes.size
        val applied = run("Applying $title…") {
            _state.update { it.copy(applying = ApplyProgress(title, 0, total)) }
            val r = try {
                c.engine.apply(plan, LogBy.profile) { step, n ->
                    val p = ApplyProgress(title, step, n)
                    _state.update { it.copy(busy = p.text, applying = p) }
                }
            } finally {
                _state.update { it.copy(busy = "Checking the result…", applying = null) }
            }
            val changed = r.steps.filter { it.ok }.map { it.change.pkg }.distinct()
            report(
                r, "Applied $title: ${r.steps.size} ${if (r.steps.size == 1) "change" else "changes"}",
                if (changed.isNotEmpty()) ({ restorePackages(changed, previousProfile) }) else null,
            )
        }
        if (applied) {
            _state.update { it.copy(plan = null, planExcluded = emptySet()) }
        }
    }

    /** Creates a custom profile from [base] and returns its id. */
    fun createCustomProfile(name: String, base: Profile): String {
        val existing = _state.value.data.customProfiles
        val p = CustomProfile(Profiles.newId(existing), name.trim().ifBlank { "My ${base.title.lowercase()} profile" }, base.id)
        editProfiles { it + p }
        return p.id
    }

    fun renameCustomProfile(id: String, name: String) {
        if (name.isBlank()) return
        editProfiles { ps -> ps.map { if (it.id == id) it.copy(name = name.trim()) else it } }
    }

    fun deleteCustomProfile(id: String) {
        editProfiles { ps -> ps.filterNot { it.id == id } }
    }

    /** Sets what a custom profile does to one app; null goes back to what the base profile does. */
    fun setCustomAction(id: String, pkg: String, action: ProfileAction?) = editProfiles { ps ->
        ps.map { p ->
            if (p.id != id) p
            else p.copy(actions = if (action == null) p.actions - pkg else p.actions + (pkg to action))
        }
    }

    /**
     * Applies [change] to the profiles in memory now (the preview is re-planned, or dropped when its
     * profile was deleted), then writes profiles.json on IO. Writes run in call order.
     */
    private fun editProfiles(change: (List<CustomProfile>) -> List<CustomProfile>) {
        profilesVersion++
        _state.update { s ->
            val data = s.data.withProfiles(change(s.data.customProfiles))
            val plan = s.plan?.let { replan(it, data) }
            s.copy(data = data, plan = plan, planExcluded = if (plan == null) emptySet() else s.planExcluded)
        }
        viewModelScope.launch {
            profileWrites.withLock {
                try {
                    withContext(Dispatchers.IO) { c.store.updateProfiles(change) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    message("Could not save your profile: ${e.message ?: e::class.simpleName}")
                    refresh()
                }
            }
        }
    }

    fun setAutoReapply(on: Boolean) {
        c.autoReapply = on
        _state.update { it.copy(autoReapply = on) }
    }

    /** Shell mode switch. Errors are shown, never swallowed; the state is read back either way. */
    fun setShellEnabled(on: Boolean): Job = viewModelScope.launch {
        val app = getApplication<Application>()
        val result = withContext(Dispatchers.IO) {
            runCatching { ShellStarter.setEnabled(app, on) }.also { readShell()?.let { s -> _state.update { it.copy(shell = s) } } }
        }
        result.onSuccess {
            message(
                if (on) "Shell mode is on. Q2I opens after a restart and when you quit a game."
                else "Shell mode is off. Horizon Home works as usual.",
            )
        }.onFailure {
            if (it is CancellationException) throw it
            message("Could not switch Shell mode ${if (on) "on" else "off"}: ${it.message ?: it::class.simpleName}")
        }
    }

    /** Null when shell.json couldn't be read (the screen keeps what it showed). Not on the main thread. */
    private fun readShell(): ShellConfig? = runCatching { ShellStarter.sync(getApplication()) }
        .onFailure { Log.w(PERF, "Could not read Shell mode", it) }
        .getOrNull()

    fun setAutoReconnect(on: Boolean) {
        c.autoReconnect = on
        _state.update { it.copy(autoReconnect = on) }
    }

    // ---- Uninstall ----

    private val _events = kotlinx.coroutines.flow.MutableSharedFlow<MainEvent>(extraBufferCapacity = 8)
    val events: kotlinx.coroutines.flow.SharedFlow<MainEvent> = _events

    /** Why Q2I won't uninstall [pkg] (Meta, protected, catalog-listed, system, Q2I itself); null when it may. */
    fun uninstallRefusal(pkg: String): String? =
        dev.q2i.core.UninstallPolicy.refusal(pkg, c.catalog, _state.value.data.byPkg[pkg]?.isUserApp == true)

    fun mayUninstall(pkg: String) = uninstallRefusal(pkg) == null

    /** Opens the confirm dialog for [pkgs]; apps Q2I may not uninstall are left out, with the reason when none is left. */
    fun askUninstall(pkgs: List<String>) {
        val ok = pkgs.distinct().filter(::mayUninstall)
        if (ok.isEmpty()) {
            message(pkgs.firstOrNull()?.let(::uninstallRefusal) ?: "Nothing to uninstall")
            return
        }
        _state.update { it.copy(uninstallAsk = ok) }
        scanSaves(ok)
    }

    fun cancelUninstall() = _state.update { it.copy(uninstallAsk = null, uninstallSaves = null) }

    /** Looks for each app's saves while the confirm dialog is open (needs Q2I's connection). */
    private fun scanSaves(pkgs: List<String>) {
        if (_state.value.bridge !is BridgeState.Connected) {
            _state.update { it.copy(uninstallSaves = UninstallSaves(scanning = false, unavailable = true)) }
            return
        }
        _state.update { it.copy(uninstallSaves = UninstallSaves()) }
        viewModelScope.launch(Dispatchers.IO) {
            val plans = pkgs.mapNotNull { p -> runCatching { c.saves.scan(p) }.getOrNull()?.let { p to it } }.toMap()
            _state.update { s ->
                if (s.uninstallAsk != pkgs) s
                else s.copy(uninstallSaves = UninstallSaves(scanning = false, plans = plans, keep = plans.values.any { it.hasSaves }, unavailable = plans.size < pkgs.size))
            }
        }
    }

    fun setKeepSaves(on: Boolean) = _state.update { s -> s.copy(uninstallSaves = s.uninstallSaves?.copy(keep = on)) }

    /** The user said yes: through Q2I's connection one by one, else Android's dialog per app. */
    fun confirmUninstall() {
        val pkgs = _state.value.uninstallAsk ?: return
        val saves = _state.value.uninstallSaves
        _state.update { it.copy(uninstallAsk = null, uninstallSaves = null) }
        if (_state.value.bridge !is BridgeState.Connected) {
            _events.tryEmit(MainEvent.SystemUninstall(pkgs))
            return
        }
        val toBackUp = if (saves?.keep == true) pkgs.mapNotNull { p -> saves.plans[p]?.takeIf { it.hasSaves } } else emptyList()
        if (toBackUp.isEmpty()) run("Uninstalling…") { uninstallNow(pkgs, emptyMap()) }
        else run("Backing up saves…") { backupThenUninstall(pkgs, toBackUp) }
    }

    /** Backs up saves first; if any backup isn't complete, asks before uninstalling anything. */
    private suspend fun backupThenUninstall(pkgs: List<String>, plans: List<dev.q2i.core.SavePlan>) {
        val d = _state.value.data
        val backups = mutableMapOf<String, dev.q2i.core.SaveResult>()
        try {
            plans.forEachIndexed { i, plan ->
                val p = UninstallProgress(i + 1, plans.size, d.label(plan.pkg), action = "Backing up saves")
                _state.update { it.copy(busy = p.text, uninstalling = p) }
                backups[plan.pkg] = c.saves.backup(d.label(plan.pkg), plan)
            }
        } finally {
            _state.update { it.copy(uninstalling = null) }
        }
        val problems = backups.filterValues { !it.ok }
        if (problems.isEmpty()) return uninstallNow(pkgs, backups)
        _state.update {
            it.copy(
                saveProblem = SaveBackupProblem(
                    pkgs, backups, problems.map { (p, r) -> d.label(p) to r.message }, problems.values.any { r -> r.noSpace },
                ),
            )
        }
    }

    /** "Uninstall anyway" after a save backup problem. */
    fun continueAfterSaveProblem() {
        val p = _state.value.saveProblem ?: return
        _state.update { it.copy(saveProblem = null) }
        run("Uninstalling…") { uninstallNow(p.pkgs, p.backups) }
    }

    /** "Keep the apps" after a save backup problem: nothing is uninstalled; backups that were made stay. */
    fun cancelAfterSaveProblem() {
        val p = _state.value.saveProblem ?: return
        _state.update { it.copy(saveProblem = null) }
        val made = p.backups.values.count { it.path != null }
        message("Nothing was uninstalled." + if (made > 0) " The backups Q2I made are in Library > Files > Saved games." else "")
    }

    private suspend fun uninstallNow(pkgs: List<String>, backups: Map<String, dev.q2i.core.SaveResult>) {
        val d = _state.value.data
        val apps = pkgs.mapNotNull { d.byPkg[it] }
        val results = mutableListOf<dev.q2i.core.UninstallOutcome>()
        try {
            apps.forEachIndexed { i, app ->
                val p = UninstallProgress(i + 1, apps.size, app.label)
                _state.update { it.copy(busy = p.text, uninstalling = p) }
                results += c.uninstaller.uninstall(app.pkg, app.label, c.catalog, app.isUserApp)
            }
        } finally {
            _state.update { it.copy(busy = "Looking for leftovers…", uninstalling = null) }
            packagesRemoved(results.filter { it.ok }.map { it.pkg })
        }
        val withSaves = results.map { o -> savesNote(backups[o.pkg])?.let { o.copy(message = "${o.message} $it") } ?: o }
        finishUninstall(withSaves, apps, backups.values.filter { it.path != null }.sumOf { it.bytes })
    }

    private fun savesNote(r: dev.q2i.core.SaveResult?): String? = when (r?.outcome) {
        dev.q2i.core.SaveOutcome.DONE -> "Saves backed up (${dev.q2i.core.formatBytes(r.bytes)})."
        dev.q2i.core.SaveOutcome.PARTIAL -> "Saves partly backed up (${dev.q2i.core.formatBytes(r.bytes)})."
        else -> null
    }

    /** Android's dialog ran for [pkgs]: what's gone now counts as uninstalled (the dialog's answer isn't reliable). */
    fun systemUninstallFinished(pkgs: List<String>) {
        val d = _state.value.data
        val apps = pkgs.mapNotNull { d.byPkg[it] }
        _state.update { it.copy(uninstalling = null) }
        run("Looking for leftovers…") {
            val pm = getApplication<Application>().packageManager
            val results = apps.map { app ->
                val gone = runCatching { pm.getPackageInfo(app.pkg, 0) }.isFailure
                if (gone) c.engine.log(LogKind.info, app.pkg, "Uninstalled ${app.label} (Android's uninstall dialog)", LogBy.user, true)
                dev.q2i.core.UninstallOutcome(app.pkg, app.label, gone, if (gone) "Uninstalled" else "Kept: the uninstall was cancelled")
            }
            packagesRemoved(results.filter { it.ok }.map { it.pkg })
            finishUninstall(results, apps)
        }
    }

    fun systemUninstallProgress(step: Int, total: Int, pkg: String) =
        _state.update { it.copy(uninstalling = UninstallProgress(step, total, it.data.label(pkg), system = true)) }

    private fun packagesRemoved(pkgs: List<String>) {
        if (pkgs.isEmpty()) return
        pkgs.forEach(AppIcons::forget)
        c.device.invalidate()
        _events.tryEmit(MainEvent.PackagesRemoved)
    }

    /** Leftovers for the apps that are gone, then one result: a message when all is clear, else the review dialog. */
    private fun finishUninstall(results: List<dev.q2i.core.UninstallOutcome>, apps: List<AppInfo>, savedBytes: Long = 0) {
        val gone = results.filter { it.ok }
        val freed = apps.filter { a -> gone.any { it.pkg == a.pkg } }.sumOf { it.totalBytes }
        val others = _state.value.data.apps.filter { a -> gone.none { it.pkg == a.pkg } }.map { it.label }
        var noAccess = false
        val leftovers = gone.flatMap { r ->
            val found = runCatching { c.leftoverFinder.find(r.pkg, r.label, others) }
                .onFailure { Log.w(PERF, "Leftover search failed for ${r.pkg}", it) }.getOrDefault(emptyList())
            if (found == null) noAccess = true
            found.orEmpty()
        }.distinctBy { it.path }
        val failed = results.filter { !it.ok }
        if (failed.isEmpty() && leftovers.isEmpty()) {
            message(
                (if (gone.size == 1) "Uninstalled ${gone[0].label}" else "Uninstalled ${gone.size} apps") +
                    (if (freed > 0) ", ${dev.q2i.core.formatBytes(freed)} freed." else ".") +
                    (if (savedBytes > 0) " Saves backed up (${dev.q2i.core.formatBytes(savedBytes)}) in Library > Files > Saved games." else "") +
                    (if (noAccess) " Allow file access in Files to also find what they left behind." else ""),
            )
            return
        }
        _state.update {
            it.copy(
                uninstallReview = UninstallReview(
                    results, leftovers, leftovers.filter { l -> l.preselected }.map { l -> l.path }.toSet(), noAccess, freed,
                ),
            )
        }
    }

    fun toggleLeftover(path: String) = _state.update { s ->
        val r = s.uninstallReview ?: return@update s
        s.copy(uninstallReview = r.copy(selected = if (path in r.selected) r.selected - path else r.selected + path))
    }

    fun setAllLeftovers(on: Boolean) = _state.update { s ->
        val r = s.uninstallReview ?: return@update s
        s.copy(uninstallReview = r.copy(selected = if (on) r.leftovers.map { it.path }.toSet() else emptySet()))
    }

    fun dismissUninstallReview() = _state.update { it.copy(uninstallReview = null) }

    /** Moves the ticked leftovers to Q2I's trash (kept 7 days); the message offers Undo. */
    fun trashLeftovers() {
        val r = _state.value.uninstallReview ?: return
        val items = r.leftovers.filter { it.path in r.selected }
        _state.update { it.copy(uninstallReview = null) }
        if (items.isEmpty()) return
        run("Moving to Trash…") {
            val res = c.files.toTrash(items.map { it.path })
            val moved = items.filter { i -> res.done.any { it.first == i.path } }
            moved.forEach { c.files.log(it.pkg, "Moved ${dev.q2i.core.FilePaths.relative(it.path)} to Trash (left by an uninstalled app)") }
            res.failed.forEach { (p, f) -> c.files.log(null, "Could not move ${dev.q2i.core.FilePaths.relative(p)} to Trash: ${f.detail.ifBlank { f.failure.name }}", ok = false) }
            val ids = res.done.map { it.second }
            val bytes = moved.sumOf { it.bytes }
            val text = buildString {
                append(if (moved.size == 1) "Moved 1 item" else "Moved ${moved.size} items")
                append(" (${dev.q2i.core.formatBytes(bytes)}) to Trash. It's kept for 7 days.")
                if (res.failed.isNotEmpty()) append(" ${res.failed.size} couldn't be moved; see Settings > Activity.")
            }
            message(text, if (ids.isNotEmpty()) "Undo" else null, if (ids.isNotEmpty()) ({ restoreTrash(ids) }) else null)
        }
    }

    private fun restoreTrash(ids: List<String>) = run("Putting back…") {
        val r = c.files.restore(ids)
        message(if (r.failed.isEmpty()) "Put back ${if (r.done.size == 1) "1 item" else "${r.done.size} items"}" else "${r.failed.size} items couldn't be put back. They are in Files > Trash.")
    }

    // ---- Messages ----

    /** Queues a snackbar message. Safe from any thread. */
    fun message(text: String, actionLabel: String? = null, action: (() -> Unit)? = null) {
        val m = UserMessage(messageIds.getAndIncrement(), text, actionLabel, action)
        _state.update { it.copy(messages = it.messages + m) }
    }

    /** The snackbar for [id] was shown and dismissed. */
    fun messageShown(id: Long) = _state.update { s -> s.copy(messages = s.messages.filterNot { it.id == id }) }

    /** [okText] replaces "Done"; [undo] is offered whenever at least one step worked. */
    private fun report(r: ApplyResult, okText: String? = null, undo: (() -> Unit)? = null) {
        val failed = r.steps.filter { !it.ok }
        val someWorked = r.steps.any { it.ok }
        val text = r.error ?: when {
            failed.isEmpty() -> okText ?: if (r.steps.size == 1) "Done" else "Done: ${r.steps.size} changes applied"
            else -> "${failed.size} of ${r.steps.size} changes failed: ${failed.first().message}. See Settings > Activity."
        }
        val action = undo?.takeIf { someWorked }
        message(text, action?.let { "Undo" }, action)
    }

    /**
     * Runs [block] on IO unless another action is running. Busy is claimed atomically, so a
     * second tap is ignored; it is cleared only after the refresh that follows has landed, so the
     * screen never shows pre-action data with the buttons enabled. Returns false when busy.
     */
    private fun run(busy: String, block: suspend () -> Unit): Boolean {
        while (true) {
            val cur = _state.value
            if (cur.busy != null) return false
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
                try {
                    reload(slow = false, drift = true)
                } finally {
                    _state.update { it.copy(busy = null, applying = null) }
                }
            }
        }
        return true
    }

    private companion object {
        /** On resume, the drift check runs at most this often (it always runs after an action). */
        const val DRIFT_MS = 10 * 60_000L
    }
}
