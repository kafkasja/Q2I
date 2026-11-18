package dev.q2i.ui

import android.app.Application
import android.os.SystemClock
import androidx.compose.runtime.Immutable
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.q2i.bridge.BridgeState
import dev.q2i.container
import dev.q2i.core.KeepAwakeJournal
import dev.q2i.core.PowerGuardConfig
import dev.q2i.core.PowerSavingStatus
import dev.q2i.power.Downloads
import dev.q2i.power.PowerGuardService
import dev.q2i.power.PowerGuards
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Immutable
data class PowerUiState(
    val loaded: Boolean = false,
    val config: PowerGuardConfig = PowerGuardConfig(),
    /** null until checked. */
    val saver: PowerSavingStatus? = null,
    val saverChecking: Boolean = false,
    /** The user chose "I want battery saver on": no card until it is off and on again. */
    val saverKeptOn: Boolean = false,
    /** Q2I switched Android's battery saver off and can switch it back on. */
    val saverUndoable: Boolean = false,
    val downloads: Downloads? = null,
    val keepAwake: KeepAwakeJournal? = null,
    /** A keep-awake record with no loop running for it: Q2I couldn't confirm the headset sleeps normally again. */
    val keepAwakeStale: Boolean = false,
    /** Q2I turned Wi-Fi or Bluetooth off during sleep and they are still off while the headset is awake. */
    val radiosLeftOff: Boolean = false,
    /** adbd listens on 127.0.0.1:5555, which "Wi-Fi off while asleep" needs. null = not checked. */
    val loopbackOpen: Boolean? = null,
    val bridgeConnected: Boolean = false,
    val powerOffAt: Long? = null,
    val busy: Boolean = false,
    val message: String? = null,
    val undo: (() -> Unit)? = null,
)

/** The 45 fps check, keep-awake for downloads and the sleep guard (activity-scoped, shared by Home, Library, Settings). */
class PowerGuardsViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx: Application get() = getApplication()
    private val _state = MutableStateFlow(PowerUiState())
    val state: StateFlow<PowerUiState> = _state

    private var lastRefreshMs = 0L
    private var lastDeepMs = 0L
    /** The user went to Meta's settings to switch Power Saving off: say so when it worked. */
    private var awaitingMeta = false

    init {
        viewModelScope.launch {
            c().bridge.state.collect { b ->
                val was = _state.value.bridgeConnected
                _state.update { it.copy(bridgeConnected = b is BridgeState.Connected) }
                // Meta's mode can only be read with the connection: check as soon as it is there.
                if (!was && b is BridgeState.Connected) refresh(force = true)
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            guard { PowerGuards.repair(ctx) }
            refresh(force = true)
        }
    }

    private fun c() = ctx.container

    /** On resume, Home refresh and before a game: cheap (one bridge command, one PackageInstaller call). */
    fun refresh(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastRefreshMs < MIN_INTERVAL_MS) return
        lastRefreshMs = now
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(saverChecking = true) }
            guard {
                val bridgeUp = c().bridge.isConnected
                val status = PowerGuards.powerSaving(ctx).check(bridgeUp)
                if (!status.capped && status.meta != null && PowerGuards.saverKeptOn(ctx)) PowerGuards.setSaverKeptOn(ctx, false)
                val deep = bridgeUp && SystemClock.elapsedRealtime() - lastDeepMs > DEEP_INTERVAL_MS
                if (deep) lastDeepMs = SystemClock.elapsedRealtime()
                val downloads = PowerGuards.downloads(ctx, deep)
                val s = PowerGuards.store(ctx).read()
                val loopback = if (s.config.wifiOff) c().bridge.loopbackOpen() else null
                if (awaitingMeta && status.meta == false) {
                    awaitingMeta = false
                    message("Power Saving is off. Games can run at full frame rate again.")
                }
                _state.update {
                    it.copy(
                        loaded = true, config = s.config, saver = status, saverKeptOn = PowerGuards.saverKeptOn(ctx),
                        saverUndoable = s.saver != null, downloads = downloads, keepAwake = s.keepAwake, keepAwakeStale = PowerGuards.keepAwakeStale(ctx),
                        radiosLeftOff = s.sleep?.pending == true && PowerGuards.interactive(ctx),
                        loopbackOpen = loopback, powerOffAt = PowerGuards.powerOffAt(ctx),
                    )
                }
            }
            _state.update { it.copy(saverChecking = false) }
        }
    }

    private fun reloadLocal() {
        viewModelScope.launch(Dispatchers.IO) {
            val s = PowerGuards.store(ctx).read()
            val loopback = if (s.config.wifiOff) c().bridge.loopbackOpen() else null
            _state.update {
                it.copy(
                    config = s.config, keepAwake = s.keepAwake, keepAwakeStale = PowerGuards.keepAwakeStale(ctx), saverUndoable = s.saver != null, loopbackOpen = loopback,
                    radiosLeftOff = s.sleep?.pending == true && PowerGuards.interactive(ctx), powerOffAt = PowerGuards.powerOffAt(ctx),
                )
            }
        }
    }

    // ---- 45 fps

    fun turnOffAndroidSaver() = work {
        val r = PowerGuards.powerSaving(ctx).turnOffAndroid()
        message(r.message, if (r.ok) ({ undoAndroidSaver() }) else null)
        refresh(force = true)
    }

    fun undoAndroidSaver() = work {
        val r = PowerGuards.powerSaving(ctx).undo()
        message(r.message)
        refresh(force = true)
    }

    fun keepSaverOn() {
        viewModelScope.launch(Dispatchers.IO) { PowerGuards.setSaverKeptOn(ctx, true) }
        _state.update { it.copy(saverKeptOn = true) }
    }

    /** Called right before Meta's settings open; the check on return says whether it worked. */
    fun openedMetaSettings() {
        awaitingMeta = true
    }

    // ---- keep awake

    fun keepAwakeNow() {
        try {
            PowerGuardService.keepAwake(ctx)
            message("Keeping the headset awake until downloads finish. The screen stays on, so plug in if you can.")
        } catch (e: Exception) {
            message("Q2I couldn't start this: ${e.message ?: e::class.simpleName}")
        }
        later()
    }

    /** The stale keep-awake card: read the real state, undo if still on. */
    fun retryKeepAwakeStop() = work {
        PowerGuards.retryStop(ctx, 1)
        val left = PowerGuards.store(ctx).read().keepAwake != null
        message(if (left) "Still not confirmed. Q2I keeps trying; restarting the headset also helps." else "The headset can sleep normally again.")
        reloadLocal()
    }

    fun stopKeepAwake() {
        runCatching { PowerGuardService.stopKeepAwake(ctx) }.onFailure { message("Q2I couldn't stop it: ${it.message}") }
        later()
    }

    private fun later() {
        viewModelScope.launch {
            delay(3_000)
            refresh(force = true)
        }
    }

    // ---- settings

    fun setConfig(change: (PowerGuardConfig) -> PowerGuardConfig) {
        viewModelScope.launch(Dispatchers.IO) {
            guard { PowerGuards.setConfig(ctx, change) }
            reloadLocal()
        }
    }

    fun retryRadios() = work {
        PowerGuards.wake(ctx)
        val left = PowerGuards.store(ctx).read().sleep?.pending == true
        message(if (left) "Still off. Turn Wi-Fi or Bluetooth on in the headset's quick settings." else "Wi-Fi and Bluetooth are back as they were.")
        reloadLocal()
    }

    fun message(text: String, undo: (() -> Unit)? = null) = _state.update { it.copy(message = text, undo = undo) }

    fun clearMessage() = _state.update { it.copy(message = null, undo = null) }

    private fun work(block: suspend () -> Unit) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true) }
        viewModelScope.launch(Dispatchers.IO) {
            guard(block)
            _state.update { it.copy(busy = false) }
        }
    }

    private suspend fun guard(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            withContext(Dispatchers.Main) { message("Something went wrong: ${e.message ?: e::class.simpleName}") }
        }
    }

    private companion object {
        const val MIN_INTERVAL_MS = 15_000L
        /** The package dump fallback for downloads runs at most this often from screens. */
        const val DEEP_INTERVAL_MS = 2 * 60_000L
    }
}
