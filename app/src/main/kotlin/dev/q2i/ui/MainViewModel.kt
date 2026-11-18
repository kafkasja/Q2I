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
import dev.q2i.core.ChangeKind
import dev.q2i.core.DriftItem
import dev.q2i.core.InsightInput
import dev.q2i.core.InsightReport
import dev.q2i.core.LogBy
import dev.q2i.core.LogEntry
import dev.q2i.core.LogKind
import dev.q2i.core.Parsers
import dev.q2i.core.Plan
import dev.q2i.core.Profile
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
    val busy: String? = null,
    val message: String? = null,
    val autoReapply: Boolean = true,
) {
    val canChange: Boolean get() = bridge is BridgeState.Connected && catalogFound && busy == null
    fun label(pkg: String): String = apps.firstOrNull { it.pkg == pkg }?.label ?: pkg
}

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val c = app.container
    private val _state = MutableStateFlow(UiState(catalogFound = c.catalog != null, osBuild = c.osBuild))
    val state: StateFlow<UiState> = _state

    init {
        viewModelScope.launch { c.bridge.state.collect { b -> _state.update { it.copy(bridge = b) } } }
        reconnect()
    }

    fun reconnect() = viewModelScope.launch {
        c.bridge.connect()
        refresh()
    }

    fun refresh() = viewModelScope.launch {
        val s = withContext(Dispatchers.IO) { load() }
        _state.value = s
    }

    private suspend fun load(): UiState {
        val applied = c.store.readApplied()
        val connected = c.bridge.isConnected
        val drift = if (connected) runCatching { c.engine.checkDrift() }.getOrDefault(emptyList()) else emptyList()
        val processes = if (connected) c.engine.processes() else null
        val running = processes.orEmpty().map(Parsers::processPackage).toSet()
        val apps = c.device.loadApps(c.catalog, applied, running)
        val log = c.store.log.readAll()
        val profile = Profile.fromId(applied.profile)
        val report = c.insights.evaluate(
            InsightInput(
                apps, log, drift, connected, profile, processes?.let(Parsers::metaProcessCount),
                catalogVrosBuild = c.catalog?.file?.vrosBuild, deviceVrosBuild = c.vrosBuild,
            ),
        )
        return _state.value.copy(
            loading = false, usageAccess = c.device.hasUsageAccess(), apps = apps, report = report,
            applied = applied, log = log, drift = drift, autoReapply = c.autoReapply,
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

    fun previewProfile(profile: Profile) {
        val installed = _state.value.apps.map { it.pkg }.toSet()
        _state.update { it.copy(plan = c.engine.planProfile(profile, installed)) }
    }

    fun dismissPlan() = _state.update { it.copy(plan = null) }

    fun applyPlan() {
        val plan = _state.value.plan ?: return
        _state.update { it.copy(plan = null) }
        run("Applying ${plan.profile?.title ?: "changes"}…") { report(c.engine.apply(plan, LogBy.profile)) }
    }

    fun setAutoReapply(on: Boolean) {
        c.autoReapply = on
        _state.update { it.copy(autoReapply = on) }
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
