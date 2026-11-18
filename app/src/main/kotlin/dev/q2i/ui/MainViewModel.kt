package dev.q2i.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.q2i.bridge.BridgeState
import dev.q2i.container
import dev.q2i.core.ActionKind
import dev.q2i.core.AppInfo
import dev.q2i.core.Applied
import dev.q2i.core.ApplyResult
import dev.q2i.core.AppState
import dev.q2i.core.ChangeKind
import dev.q2i.core.CustomProfile
import dev.q2i.core.DriftItem
import dev.q2i.core.InsightInput
import dev.q2i.core.InsightReport
import dev.q2i.core.LogBy
import dev.q2i.core.LogEntry
import dev.q2i.core.LogKind
import dev.q2i.core.Override
import dev.q2i.core.Parsers
import dev.q2i.core.Plan
import dev.q2i.core.Policy
import dev.q2i.core.Profile
import dev.q2i.core.ProfileAction
import dev.q2i.core.ProfileDef
import dev.q2i.core.Profiles
import dev.q2i.core.Resolution
import dev.q2i.core.SuggestedAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class UiState(
    val loading: Boolean = true,
    val bridge: BridgeState = BridgeState.Connecting,
    val usageAccess: Boolean = true,
    val catalogFound: Boolean = true,
    val osBuild: String = "",
    val apps: List<AppInfo> = emptyList(),
    val report: InsightReport? = null,
    val applied: Applied = Applied(),
    val log: List<LogEntry> = emptyList(),
    val drift: List<DriftItem> = emptyList(),
    val plan: Plan? = null,
    /** Packages the user unticked in the plan preview. */
    val planExcluded: Set<String> = emptySet(),
    /** The user's per-app choices (overrides.json). */
    val overrides: Map<String, Override> = emptyMap(),
    /** The user's own profiles (profiles.json). */
    val customProfiles: List<CustomProfile> = emptyList(),
    /** The profile last applied, built-in or custom. */
    val activeProfile: ProfileDef? = null,
    val busy: String? = null,
    val message: String? = null,
    val autoReapply: Boolean = true,
    val autoReconnect: Boolean = true,
) {
    val canChange: Boolean get() = bridge is BridgeState.Connected && catalogFound && busy == null
    fun label(pkg: String): String = apps.firstOrNull { it.pkg == pkg }?.label ?: pkg
    fun override(pkg: String): Override = overrides[pkg] ?: Override.FOLLOW_PROFILE
}

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val c = app.container
    private val _state = MutableStateFlow(UiState(catalogFound = c.catalog != null, osBuild = c.osBuild))
    val state: StateFlow<UiState> = _state

    init {
        viewModelScope.launch { c.bridge.state.collect { b -> _state.update { it.copy(bridge = b) } } }
        // Opening Q2I never switches wireless debugging on (except during first-run setup).
        reconnect(enableWireless = false)
    }

    /** [enableWireless]: an explicit Reconnect / Turn on press, which may switch wireless debugging on. */
    fun reconnect(enableWireless: Boolean = true) = viewModelScope.launch {
        c.bridge.connect(enableWireless = enableWireless)
        refresh()
    }

    fun refresh() = viewModelScope.launch {
        val s = withContext(Dispatchers.IO) { load() }
        // load() copies a snapshot taken off the main thread; the bridge may have connected since.
        _state.value = s.copy(bridge = c.bridge.state.value)
    }

    private suspend fun load(): UiState {
        val applied = c.store.readApplied()
        val connected = c.bridge.isConnected
        val drift = if (connected) runCatching { c.engine.checkDrift() }.getOrDefault(emptyList()) else emptyList()
        val processes = if (connected) c.engine.processes() else null
        val running = processes.orEmpty().map(Parsers::processPackage).toSet()
        val apps = c.device.loadApps(c.catalog, applied, running)
        val log = c.store.log.readAll()
        val overrides = c.store.readOverrides()
        val custom = c.store.readProfiles()
        val profile = Profiles.resolve(applied.profile, custom)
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
        return _state.value.copy(
            loading = false, usageAccess = c.device.hasUsageAccess(), apps = apps, report = report,
            applied = applied, log = log, drift = drift, autoReapply = c.autoReapply, autoReconnect = c.autoReconnect,
            overrides = overrides, customProfiles = custom, activeProfile = profile,
        )
    }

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
            ActionKind.UNINSTALL -> Unit // handled by the UI (system uninstall dialog)
        }
    }

    fun toggle(pkg: String, kind: ChangeKind) {
        val userApp = _state.value.apps.firstOrNull { it.pkg == pkg }?.isUserApp == true
        val plan = c.engine.planToggle(pkg, kind, userApp)
        if (plan.isEmpty) {
            message(plan.skipped.firstOrNull()?.reason ?: "Nothing to do")
            return
        }
        run("Working…") { report(c.engine.apply(plan, LogBy.user)) }
    }

    /** Undo for a log entry: wake what was slept, enable what was disabled. */
    fun undo(entry: LogEntry) {
        val pkg = entry.pkg ?: return
        when (entry.kind) {
            LogKind.sleep -> toggle(pkg, ChangeKind.WAKE)
            LogKind.disable -> toggle(pkg, ChangeKind.ENABLE)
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
        val results = c.engine.restoreAll()
        val failed = results.count { !it.ok }
        message(if (failed == 0) "Everything is back to how it was before Q2I" else "$failed packages could not be restored. See Activity.")
    }

    fun reapply(pkg: String?) = run("Re-applying…") {
        val items = _state.value.drift.filter { pkg == null || it.pkg == pkg }
        report(c.engine.reapply(items, LogBy.user))
    }

    // ---- Per-app choices ----

    /** Where [app] ends up and why, given the active profile and the user's choice. */
    fun resolution(app: AppInfo, state: UiState = _state.value): Resolution =
        Policy.resolve(app.pkg, c.catalog, state.activeProfile, state.override(app.pkg), app.isUserApp)

    fun allowedOverrides(app: AppInfo): Set<Override> = Policy.allowedOverrides(app.pkg, c.catalog, app.isUserApp)

    /** Saves the user's choice for one app and brings the app to that state right away. */
    fun setOverride(pkg: String, o: Override) {
        val app = _state.value.apps.firstOrNull { it.pkg == pkg }
        val userApp = app?.isUserApp == true
        run("Working…") {
            c.engine.setOverride(pkg, o, userApp)?.let { message(it); return@run }
            val s = _state.value
            val plan = c.engine.planPackage(
                pkg, s.activeProfile, o,
                disabled = app?.state == AppState.DISABLED,
                sleeping = app?.state == AppState.SLEEPING || pkg in s.applied.sleeping,
                userApp = userApp,
            )
            if (plan.isEmpty) message(if (o == Override.FOLLOW_PROFILE) "${s.label(pkg)} follows the profile again" else "Saved: ${o.title}")
            else report(c.engine.apply(plan, LogBy.user))
        }
    }

    // ---- Profiles ----

    fun previewProfile(profile: ProfileDef) {
        val installed = _state.value.apps.map { it.pkg }.toSet()
        _state.update { it.copy(plan = c.engine.planProfile(profile, installed), planExcluded = emptySet()) }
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
        if (plan.isEmpty) return
        _state.update { it.copy(plan = null, planExcluded = emptySet()) }
        run("Applying ${plan.profile?.title ?: "changes"}…") { report(c.engine.apply(plan, LogBy.profile)) }
    }

    /** Creates a custom profile from [base] and returns its id. */
    fun createCustomProfile(name: String, base: Profile): String {
        val existing = c.store.readProfiles()
        val p = CustomProfile(Profiles.newId(existing), name.trim().ifBlank { "My ${base.title.lowercase()} profile" }, base.id)
        c.store.updateProfiles { it + p }
        reloadProfiles()
        return p.id
    }

    fun renameCustomProfile(id: String, name: String) {
        if (name.isBlank()) return
        c.store.updateProfiles { ps -> ps.map { if (it.id == id) it.copy(name = name.trim()) else it } }
        reloadProfiles()
    }

    fun deleteCustomProfile(id: String) {
        c.store.updateProfiles { ps -> ps.filterNot { it.id == id } }
        if (_state.value.plan?.profile?.id == id) dismissPlan()
        reloadProfiles()
    }

    /** Sets what a custom profile does to one app; null goes back to what the base profile does. */
    fun setCustomAction(id: String, pkg: String, action: ProfileAction?) {
        c.store.updateProfiles { ps ->
            ps.map { p ->
                if (p.id != id) p
                else p.copy(actions = if (action == null) p.actions - pkg else p.actions + (pkg to action))
            }
        }
        reloadProfiles()
    }

    private fun reloadProfiles() {
        val custom = c.store.readProfiles()
        _state.update { s ->
            val plan = s.plan?.profile?.id?.let { id -> custom.firstOrNull { it.id == id } }
                ?.let { c.engine.planProfile(it, s.apps.map { a -> a.pkg }.toSet()) } ?: s.plan
            s.copy(customProfiles = custom, activeProfile = Profiles.resolve(s.applied.profile, custom), plan = plan)
        }
    }

    fun setAutoReapply(on: Boolean) {
        c.autoReapply = on
        _state.update { it.copy(autoReapply = on) }
    }

    fun setAutoReconnect(on: Boolean) {
        c.autoReconnect = on
        _state.update { it.copy(autoReconnect = on) }
    }

    fun clearMessage() = _state.update { it.copy(message = null) }

    fun message(text: String) = _state.update { it.copy(message = text) }

    private fun report(r: ApplyResult) {
        val failed = r.steps.filter { !it.ok }
        message(
            when {
                r.error != null -> r.error!!
                failed.isEmpty() -> if (r.steps.size == 1) "Done" else "Done: ${r.steps.size} changes applied"
                else -> "${failed.size} of ${r.steps.size} changes failed: ${failed.first().message}"
            },
        )
    }

    private fun run(busy: String, block: suspend () -> Unit) {
        if (_state.value.busy != null) return
        _state.update { it.copy(busy = busy) }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: Exception) {
                message("Something went wrong: ${e.message}")
            } finally {
                val s = withContext(Dispatchers.IO) { load() }
                _state.value = s.copy(busy = null, message = _state.value.message)
            }
        }
    }
}
