package dev.q2i.ui

import android.app.Application
import androidx.compose.runtime.Immutable
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.q2i.bridge.BridgeState
import dev.q2i.container
import dev.q2i.core.LogBy
import dev.q2i.core.LogEntry
import dev.q2i.core.LogKind
import dev.q2i.core.PowerAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant

@Immutable
data class ControlsUiState(
    val bridgeConnected: Boolean = false,
    val quietEnabled: Boolean = false,
    /** Do not disturb is still on from a game and waits to be put back. */
    val quietPending: Boolean = false,
    /** The confirm dialog for this action is open. */
    val confirm: PowerAction? = null,
    /** Restart or power off was sent; the headset goes down in a moment. */
    val sent: PowerAction? = null,
    val busy: Boolean = false,
    val message: String? = null,
)

/** Restart / Power off and Quiet mode. Shared by Settings and Health (activity-scoped). */
class ControlsViewModel(app: Application) : AndroidViewModel(app) {
    private val c = app.container
    private val _state = MutableStateFlow(ControlsUiState())
    val state: StateFlow<ControlsUiState> = _state

    init {
        viewModelScope.launch {
            c.bridge.state.collect { b -> _state.update { it.copy(bridgeConnected = b is BridgeState.Connected) } }
        }
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            val q = withContext(Dispatchers.IO) { c.launcher.quiet.read() }
            _state.update { it.copy(quietEnabled = q.enabled, quietPending = q.journal != null) }
        }
    }

    // ---- Power ----

    fun ask(action: PowerAction) {
        if (!c.bridge.isConnected) {
            message("${action.title} needs the system connection. Use the power button on the headset instead.")
            return
        }
        _state.update { it.copy(confirm = action) }
    }

    fun dismiss() = _state.update { it.copy(confirm = null) }

    /** Runs the confirmed action. The activity log entry is written first: the headset may go down before the shell answers. */
    fun confirm() {
        val action = _state.value.confirm ?: return
        if (_state.value.busy) return
        _state.update { it.copy(confirm = null, busy = true) }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (!c.bridge.isConnected) {
                        message("The system connection dropped, so nothing happened. Reconnect in Settings and try again.")
                        return@withContext
                    }
                    c.store.log.append(LogEntry(Instant.now().toString(), LogKind.info, null, "${action.title} from Q2I", LogBy.user, true))
                    val r = c.bridge.run(action.command, 10_000)
                    // svc power never returns once the system starts going down; a dropped link means it worked.
                    val refused = r.exitCode > 0 || r.stdout.contains("Exception") || r.stdout.contains("Error")
                    if (refused) {
                        c.engine.log(LogKind.error, null, "${action.title} was refused: ${r.message}", LogBy.user, false)
                        message("The headset refused: ${r.message.ifBlank { "unknown reason" }}. Use the power button instead.")
                    } else {
                        _state.update { it.copy(sent = action) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message("${action.title} failed: ${e.message ?: e::class.simpleName}")
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    // ---- Quiet mode ----

    fun setQuiet(on: Boolean) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { c.launcher.quiet.setEnabled(on) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message("Q2I couldn't save this: ${e.message ?: e::class.simpleName}")
            }
            refresh()
        }
    }

    fun message(text: String) = _state.update { it.copy(message = text) }

    fun clearMessage() = _state.update { it.copy(message = null) }
}
