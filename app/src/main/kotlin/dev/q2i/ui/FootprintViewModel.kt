package dev.q2i.ui

import android.app.Application
import androidx.compose.runtime.Immutable
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.q2i.container
import dev.q2i.core.HistoryInterval
import dev.q2i.core.ShellSpeed
import dev.q2i.core.WirelessMode
import dev.q2i.core.WirelessOwner
import dev.q2i.footprint.FootprintPrefs
import dev.q2i.footprint.OwnFootprint
import dev.q2i.footprint.OwnFootprintReading
import dev.q2i.footprint.WirelessKeeper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Immutable
data class FootprintUiState(
    val loaded: Boolean = false,
    val shellSpeed: ShellSpeed = ShellSpeed.DEFAULT,
    val history: HistoryInterval = HistoryInterval.DEFAULT,
    val controllerCheck: Boolean = true,
    val frameReport: Boolean = true,
    val wirelessMode: WirelessMode = WirelessMode.DEFAULT,
    /** Shell mode is switched on (its watcher is the main background cost). */
    val shellOn: Boolean = false,
    val wirelessOn: Boolean = false,
    val wirelessOwner: WirelessOwner = WirelessOwner.NONE,
    val reading: OwnFootprintReading? = null,
    val measuring: Boolean = false,
    val error: String? = null,
)

/** Settings → Q2I's own battery and memory use: the user's controls (applied at once) and the measured footprint. */
class FootprintViewModel(app: Application) : AndroidViewModel(app) {
    private val c = app.container
    private val _state = MutableStateFlow(FootprintUiState())
    val state: StateFlow<FootprintUiState> = _state

    init {
        reload()
        measure()
    }

    private fun reload() {
        viewModelScope.launch {
            val app = getApplication<Application>()
            val s = withContext(Dispatchers.IO) {
                FootprintUiState(
                    loaded = true,
                    shellSpeed = FootprintPrefs.shellSpeed(app),
                    history = FootprintPrefs.history(app),
                    controllerCheck = FootprintPrefs.controllerCheck(app),
                    frameReport = FootprintPrefs.frameReport(app),
                    wirelessMode = FootprintPrefs.wirelessMode(app),
                    shellOn = runCatching { c.shell.read().enabled }.getOrDefault(false),
                    wirelessOn = WirelessKeeper.settingOn(app),
                    wirelessOwner = WirelessKeeper.record(app).owner,
                )
            }
            _state.update { s.copy(reading = it.reading, measuring = it.measuring, error = it.error) }
        }
    }

    /** Measures CPU, memory and what runs now. Cheap without the connection; one filtered dump with it. */
    fun measure() {
        if (_state.value.measuring) return
        _state.update { it.copy(measuring = true, error = null) }
        viewModelScope.launch {
            try {
                val r = OwnFootprint.read(getApplication())
                _state.update { it.copy(reading = r, measuring = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(measuring = false, error = "Couldn't measure: ${e.message ?: e::class.simpleName}") }
            }
        }
    }

    private fun set(block: (Application) -> Unit) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { block(getApplication()) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(error = "Couldn't save the setting: ${e.message ?: e::class.simpleName}") }
            }
            reload()
            measure()
        }
    }

    fun setShellSpeed(v: ShellSpeed) {
        _state.update { it.copy(shellSpeed = v) }
        set { FootprintPrefs.setShellSpeed(it, v) }
    }

    fun setHistory(v: HistoryInterval) {
        _state.update { it.copy(history = v) }
        set { FootprintPrefs.setHistory(it, v) }
    }

    fun setControllerCheck(on: Boolean) {
        _state.update { it.copy(controllerCheck = on) }
        set { FootprintPrefs.setControllerCheck(it, on) }
    }

    fun setFrameReport(on: Boolean) {
        _state.update { it.copy(frameReport = on) }
        set { FootprintPrefs.setFrameReport(it, on) }
    }

    fun setWirelessMode(v: WirelessMode) {
        _state.update { it.copy(wirelessMode = v) }
        set { FootprintPrefs.setWirelessMode(it, v) }
    }
}
