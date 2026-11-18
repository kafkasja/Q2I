package dev.q2i.ui

import android.app.Application
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.SystemClock
import androidx.compose.runtime.Immutable
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.q2i.bridge.BridgeState
import dev.q2i.container
import dev.q2i.core.AppUpdateState
import dev.q2i.core.Baseline
import dev.q2i.core.LogBy
import dev.q2i.core.LogKind
import dev.q2i.core.MetaChanges
import dev.q2i.core.OptResult
import dev.q2i.core.OptimizationEngine
import dev.q2i.core.OsUpdateMode
import dev.q2i.core.PauseServiceState
import dev.q2i.core.PauseStatus
import dev.q2i.core.UpdateCommands
import dev.q2i.core.UpdatePlan
import dev.q2i.core.UpdatePlanner
import dev.q2i.core.UpdatePolicy
import dev.q2i.core.UpdatesConfig
import dev.q2i.updates.UpdateCheck
import dev.q2i.updates.UpdatePause
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

@Immutable
data class UpdatesUiState(
    val loading: Boolean = true,
    val config: UpdatesConfig = UpdatesConfig(),
    /** False when updates.json exists but can't be read. */
    val configReadable: Boolean = true,
    val status: PauseStatus = PauseStatus(),
    /** The status file says running and the VPN network really exists. */
    val tunnelUp: Boolean = false,
    val bridgeConnected: Boolean = false,
    /** Null = unknown (no bridge or unreadable). */
    val appUpdates: AppUpdateState? = null,
    /** uid 1061 bytes since the pause/Update now started; null = unknown. */
    val downloadedBytes: Long? = null,
    val osVersion: String = "",
    val securityPatch: String = "",
    val reminderDue: Boolean = false,
    val askToPause: Boolean = false,
    /** ro.vros.build.version; null when unknown. */
    val vros: Int? = null,
    /** The newest Horizon OS version a bundled catalog covers. */
    val newestCatalog: Int? = null,
    /** The version "Update when Q2I supports it" would let through ([UpdatePlanner.supportedTarget]). */
    val supportedTarget: Int? = null,
    /** Q2I has Meta's package list for the installed build, so it can show what the next update changes. */
    val listRecorded: Boolean = false,
    /** The last Horizon OS update's changes to Meta's apps. */
    val changes: MetaChanges? = null,
    /** Package -> name, for the changes list. */
    val labels: Map<String, String> = emptyMap(),
    /** Packages Q2I turned off itself (a re-enabled one is shown as such). */
    val q2iTurnedOff: Set<String> = emptySet(),
    val busy: String? = null,
    val message: String? = null,
) {
    /** Paused in updates.json, but the pause isn't running (permission, another VPN, an error). */
    val problem: Boolean get() = config.osMode == OsUpdateMode.PAUSED && !tunnelUp && !loading

    /** Meta downloaded an update that installs at the next restart, although updates are paused. */
    val downloadedAnyway: Boolean
        get() = config.osMode == OsUpdateMode.PAUSED && (downloadedBytes ?: 0) >= UpdatePolicy.STAGED_MIN_BYTES
}

sealed interface UpdatesEvent {
    /** Show Android's VPN consent dialog. */
    data class NeedVpnConsent(val intent: Intent) : UpdatesEvent
    data object OpenSoftwareUpdate : UpdatesEvent
}

/** Settings > Updates, the Overview banner and the onboarding switch. */
class UpdatesViewModel(app: Application) : AndroidViewModel(app), UpdatesActions {
    private val c = app.container
    private val _state = MutableStateFlow(UpdatesUiState())
    val state: StateFlow<UpdatesUiState> = _state
    private val _events = MutableSharedFlow<UpdatesEvent>(extraBufferCapacity = 4)
    val events: SharedFlow<UpdatesEvent> = _events

    /** A pause is waiting for the user's answer in the VPN consent dialog. */
    @Volatile private var pendingPause = false
    /** The plan to record with that pause. */
    @Volatile private var pendingPlan: UpdatePlan? = null
    @Volatile private var bridgeReadAt = 0L
    private var refreshJob: Job? = null

    init {
        // The bridge parts (installer state, download counter) appear as soon as the system connection is up.
        viewModelScope.launch {
            c.bridge.state.map { it is BridgeState.Connected }.distinctUntilChanged().drop(1).collect { refresh(force = true) }
        }
    }

    // ---- Reading ----

    /** Cheap parts every time; the bridge parts (installer dump, download counter) at most every 15 minutes unless [force]. */
    fun refresh(force: Boolean = false) {
        if (!force && refreshJob?.isActive == true) return
        refreshJob = viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { read(force) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message("Could not read the update state: ${e.message ?: e::class.simpleName}")
            } finally {
                _state.update { it.copy(loading = false) }
            }
        }
    }

    private suspend fun read(force: Boolean) {
        val app = getApplication<Application>()
        if (c.updates.settle(Build.FINGERPRINT, LogBy.user) != null) {
            UpdatePause.sync(app).onFailure { message("Could not pause system updates again: ${it.message}") }
        }
        val target = UpdatePlanner.supportedTarget(catalogVersions(), c.vrosBuild)
        if (c.updates.followPlan(Build.FINGERPRINT, c.vrosBuild, target, LogBy.user)) letUpdateThrough(app, auto = true)
        val config = c.updateStore.readConfigOrNull()
        val cfg = config ?: UpdatesConfig()
        var status = UpdatePause.serviceStore(app).readStatus()
        var tunnelUp = status.state == PauseServiceState.RUNNING && UpdatePause.isTunnelUp(app)
        // Self-heal a stale or killed pause; never retry a refusal (permission, another VPN, an error) by itself.
        if (UpdatePolicy.blocks(cfg) && !tunnelUp && (status.state == PauseServiceState.RUNNING || status.state == PauseServiceState.STOPPED)) {
            val asked = Instant.now()
            UpdatePause.sync(app).onSuccess {
                status = UpdatePause.await(app, ANSWERS, asked, timeoutMs = 3_000)
                tunnelUp = status.state == PauseServiceState.RUNNING && UpdatePause.isTunnelUp(app)
            }
        }
        val bridge = c.bridge.isConnected
        val due = force || SystemClock.elapsedRealtime() - bridgeReadAt > BRIDGE_EVERY_MS || bridgeReadAt == 0L
        val prev = _state.value
        val appUpdates = when {
            !bridge -> null
            due -> c.updates.readAppUpdates()
            else -> prev.appUpdates
        }
        val downloaded = when {
            !bridge -> null
            due -> c.updates.downloadedWhilePaused()
            else -> prev.downloadedBytes
        }
        if (bridge && due) {
            bridgeReadAt = SystemClock.elapsedRealtime()
            // Keeps Meta's package list current for this build; after an update, finds what Meta changed.
            c.updates.trackBuild(Build.FINGERPRINT, c.vrosBuild, fresh = true)?.let {
                message("Horizon OS was updated. Settings > Updates shows what Meta changed.")
            }
        }
        val history = c.updateStore.readHistory()
        val changes = history.lastChanges
        val labels = changes?.let { ch ->
            (ch.added + ch.removed + ch.reEnabled + ch.turnedOff).associateWith { p -> c.catalog?.get(p)?.label ?: p }
        }.orEmpty()
        val turnedOff = runCatching { c.store.readApplied().disabled.toSet() }.getOrDefault(emptySet())
        val now = Instant.now()
        _state.update {
            it.copy(
                config = cfg,
                configReadable = config != null,
                status = status,
                tunnelUp = tunnelUp,
                bridgeConnected = bridge,
                appUpdates = appUpdates,
                downloadedBytes = downloaded,
                osVersion = c.vrosBuild?.let { v -> "v$v" } ?: Build.DISPLAY,
                securityPatch = patchDate(Build.VERSION.SECURITY_PATCH),
                reminderDue = UpdatePolicy.reminderDue(cfg, now),
                askToPause = config != null && cfg.osMode == OsUpdateMode.OFF && !c.updatesAsked,
                vros = c.vrosBuild,
                newestCatalog = catalogVersions().maxOrNull(),
                supportedTarget = target,
                listRecorded = history.snapshot?.build == Build.FINGERPRINT,
                changes = changes,
                labels = labels,
                q2iTurnedOff = turnedOff,
            )
        }
    }

    // ---- Actions ----

    /** Pause updates / Allow automatic updates. */
    override fun setOsPaused(paused: Boolean) {
        if (paused) pause() else run("Allowing updates…") {
            val r = c.updates.resumeOs()
            if (!r.ok) return@run report(r)
            val asked = Instant.now()
            UpdatePause.sync(getApplication()).onFailure { return@run message("Could not stop the pause: ${it.message}") }
            UpdatePause.await(getApplication(), setOf(PauseServiceState.STOPPED), asked)
            report(r)
        }
    }

    /**
     * Stay / when supported / always. Stay and when-supported need the pause (VPN consent may come first); always
     * allows updates. Changing between the first two while paused only records the plan.
     */
    override fun setPlan(plan: UpdatePlan) {
        val mode = _state.value.config.osMode
        when {
            plan == UpdatePlan.ALWAYS -> setOsPaused(false)
            mode == OsUpdateMode.OFF -> pause(plan)
            plan == UpdatePlan.STAY && mode == OsUpdateMode.UPDATING -> run("Pausing system updates…") {
                val r = c.updates.pauseNow()
                if (!r.ok) return@run report(r)
                c.updates.choosePlan(plan)
                startPauseAndReport("Staying on this version. System updates are paused.")
            }
            else -> run("Saving…") {
                report(c.updates.choosePlan(plan))
                val target = UpdatePlanner.supportedTarget(catalogVersions(), c.vrosBuild)
                if (c.updates.followPlan(Build.FINGERPRINT, c.vrosBuild, target, LogBy.user)) letUpdateThrough(getApplication(), auto = true)
            }
        }
    }

    override fun dismissChanges() = run("Saving…") { c.updates.dismissChanges() }

    private fun pause(plan: UpdatePlan? = null) = run("Pausing system updates…") {
        val app = getApplication<Application>()
        var consent = VpnService.prepare(app)
        if (consent != null && c.bridge.isConnected) {
            // The system connection can give Q2I the VPN permission, so no dialog appears.
            val r = runCatching { c.bridge.run(UpdateCommands.ALLOW_VPN, 10_000) }
                .onFailure { if (it is CancellationException) throw it }
            if (r.getOrNull()?.ok != true) {
                c.engine.log(
                    LogKind.error, null,
                    "Could not allow the update pause through the system connection: ${r.getOrNull()?.message ?: r.exceptionOrNull()?.message}",
                    LogBy.user, false,
                )
            }
            consent = VpnService.prepare(app)
        }
        if (consent != null) {
            pendingPause = true
            pendingPlan = plan
            _events.emit(UpdatesEvent.NeedVpnConsent(consent))
            return@run
        }
        val r = c.updates.pauseOs(baseline(), plan)
        c.updatesAsked = true
        if (!r.ok) return@run report(r)
        startPauseAndReport("System updates are paused")
        if (plan == UpdatePlan.WHEN_SUPPORTED) {
            val target = UpdatePlanner.supportedTarget(catalogVersions(), c.vrosBuild)
            if (c.updates.followPlan(Build.FINGERPRINT, c.vrosBuild, target, LogBy.user)) letUpdateThrough(app, auto = true)
        }
    }

    /** After the consent dialog. Refused: nothing changes (updates.json stays as it was). */
    fun vpnConsentResult(granted: Boolean) {
        val wanted = pendingPause
        val plan = pendingPlan
        pendingPause = false
        pendingPlan = null
        when {
            !wanted -> Unit
            granted -> pause(plan)
            else -> message("Q2I can't pause updates without your OK")
        }
    }

    /** Lets one update through: stop the tunnel, ask Meta's updater to check (bridge), open Software update. */
    override fun updateNow() = run("Allowing this update…") {
        val app = getApplication<Application>()
        val r = c.updates.updateNow(Build.FINGERPRINT, c.vrosBuild)
        if (!r.ok) return@run report(r)
        // The pause comes back by itself when the window ends, even if Q2I isn't opened again.
        UpdatePolicy.windowEndsAt(c.updates.config())?.let { UpdateCheck.scheduleWindowEnd(app, it) }
        val asked = Instant.now()
        UpdatePause.sync(app).onFailure { message("Could not stop the pause: ${it.message}") }
        val s = UpdatePause.await(app, setOf(PauseServiceState.STOPPED), asked)
        if (s.state != PauseServiceState.STOPPED) {
            message("The pause is still stopping; Meta's page may say it can't check for a few seconds")
        }
        if (c.bridge.isConnected) report(c.updates.requestCheck()) else report(r)
        _events.emit(UpdatesEvent.OpenSoftwareUpdate)
    }

    /** Ends the Update now window early. */
    override fun pauseNow() = run("Pausing system updates…") {
        val r = c.updates.pauseNow()
        if (!r.ok) return@run report(r)
        startPauseAndReport(r.message)
    }

    override fun snoozeReminder() = run("Saving…") { report(c.updates.snoozeReminder()) }

    /** Meta's automatic app updates on ([automatic]) or paused. Needs the system connection. */
    override fun setAppAutoUpdates(automatic: Boolean) {
        if (automatic) run("Turning app updates back on…") { report(c.updates.resumeAppUpdates()) }
        else run("Pausing app updates…") { report(c.updates.pauseAppUpdates(baseline())) }
    }

    /** "Not now" on the first-run question, or onboarding finished with the switch off. */
    override fun dismissAsk() {
        c.updatesAsked = true
        _state.update { it.copy(askToPause = false) }
    }

    override fun openSoftwareUpdate() {
        _events.tryEmit(UpdatesEvent.OpenSoftwareUpdate)
    }

    fun clearMessage() = _state.update { it.copy(message = null) }

    fun message(text: String) = _state.update { it.copy(message = text) }

    // ---- Helpers ----

    /** Horizon OS versions the bundled catalogs cover, for this device. */
    private fun catalogVersions(): List<Int> =
        c.catalogs.filter { it.file.device.isEmpty() || it.file.device == Build.DEVICE }.mapNotNull { it.file.vrosBuild }

    /** The plan opened an update window: stop the pause and ask Meta's updater to check (bridge). */
    private suspend fun letUpdateThrough(app: Application, auto: Boolean) {
        val asked = Instant.now()
        UpdatePause.sync(app).onFailure { return message("Could not stop the pause: ${it.message}") }
        UpdatePause.await(app, setOf(PauseServiceState.STOPPED), asked)
        if (c.bridge.isConnected) c.updates.requestCheck()
        if (auto) message("Q2I is ready for the next Horizon OS version, so system updates are allowed until it is installed.")
    }

    private suspend fun startPauseAndReport(okText: String) {
        val app = getApplication<Application>()
        val asked = Instant.now()
        UpdatePause.sync(app).onFailure { return message("Could not start the pause: ${it.message}") }
        val s = UpdatePause.await(app, ANSWERS, asked)
        message(
            when {
                s.state == PauseServiceState.RUNNING && (s.at?.let(UpdatePolicy::instant)?.isBefore(asked) == false) -> okText
                s.error != null -> s.error ?: okText
                else -> "The pause hasn't started yet. Settings > Updates shows its state."
            },
        )
    }

    /** The measurement baseline stored with a record; empty when diagnostics can't be read. */
    private suspend fun baseline(): Baseline = try {
        val snap = c.healthRepo.snapshot(showExperimental = false, apps = emptyList())
        c.optimizer.baseline(
            snap.snapshot,
            c.health.samples.readSince(snap.snapshot.takenAtEpochS - OptimizationEngine.BEFORE_WINDOW_S),
            snap.activity,
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Baseline()
    }

    private fun report(r: OptResult) = message(r.message)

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

    private companion object {
        val ANSWERS = setOf(PauseServiceState.RUNNING, PauseServiceState.NEEDS_PERMISSION, PauseServiceState.ERROR, PauseServiceState.REVOKED)
        const val BRIDGE_EVERY_MS = 15 * 60_000L
        val PATCH: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)

        fun patchDate(raw: String): String =
            runCatching { LocalDate.parse(raw).format(PATCH) }.getOrDefault(raw)
    }
}
