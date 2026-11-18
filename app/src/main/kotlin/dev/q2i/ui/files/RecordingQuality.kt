package dev.q2i.ui.files

import android.app.Application
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.q2i.container
import dev.q2i.core.CapturePreset
import dev.q2i.core.LogBy
import dev.q2i.ui.Panel
import dev.q2i.ui.PrimaryButton
import dev.q2i.ui.Q2IColors
import dev.q2i.ui.QuietButton
import dev.q2i.ui.Radius
import dev.q2i.ui.ReadOnly
import dev.q2i.ui.ReadOnlyNotice
import dev.q2i.ui.SecondaryButton
import dev.q2i.ui.Space
import dev.q2i.ui.TouchTarget
import dev.q2i.ui.selectableSurface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Immutable
data class RecordingUiState(
    val loaded: Boolean = false,
    /** Null: the values Q2I set match no preset (changed by an older or newer Q2I). */
    val current: CapturePreset? = CapturePreset.DEFAULT,
    val busy: Boolean = false,
    val connected: Boolean = false,
    val dialog: Boolean = false,
    /** The last change, with the preset to go back to. */
    val message: String? = null,
    val undoTo: CapturePreset? = null,
)

/** Files → Captures: recording quality presets (Meta's capture properties, set through Q2I's connection). */
class RecordingViewModel(app: Application) : AndroidViewModel(app) {
    private val c = app.container
    private val _state = MutableStateFlow(RecordingUiState())
    val state: StateFlow<RecordingUiState> = _state

    fun reload() {
        viewModelScope.launch {
            val current = withContext(Dispatchers.IO) { runCatching { c.captureQuality.current() }.getOrDefault(CapturePreset.DEFAULT) }
            _state.update { it.copy(loaded = true, current = current, connected = c.bridge.isConnected) }
        }
    }

    fun open() = _state.update { it.copy(dialog = true, connected = c.bridge.isConnected) }
    fun close() = _state.update { it.copy(dialog = false) }
    fun dismissMessage() = _state.update { it.copy(message = null, undoTo = null) }

    fun choose(preset: CapturePreset, undo: Boolean = false) {
        if (_state.value.busy) return
        val before = _state.value.current
        _state.update { it.copy(busy = true, dialog = false) }
        viewModelScope.launch {
            val (results, now) = try {
                withContext(Dispatchers.IO) {
                    c.captureQuality.apply(preset, LogBy.user) to c.captureQuality.current()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(busy = false, message = "Couldn't change the recording quality: ${e.message}", undoTo = null) }
                return@launch
            }
            val ok = results.all { it.ok }
            val text = when {
                !ok -> "Recording quality: ${results.count { !it.ok }} of ${results.size} settings didn't take. See Settings > Activity."
                undo -> "Recording quality is back to ${preset.title}."
                else -> "Recording quality: ${preset.title}. New recordings use it; Q2I sets it again after each restart."
            }
            _state.update {
                it.copy(busy = false, current = now, connected = c.bridge.isConnected, message = text, undoTo = if (undo || before == null || before == preset) null else before)
            }
        }
    }
}

/** One row above the captures: the current recording quality and a way to change it. */
@Composable
fun RecordingQualityRow(readOnly: ReadOnly?, onReconnect: (Boolean) -> Unit, vm: RecordingViewModel = viewModel()) {
    val s by vm.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.reload() }
    Panel(Modifier.padding(bottom = Space.m), padding = Space.l) {
        Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                Column(Modifier.weight(1f)) {
                    Text("Recording quality: ${s.current?.title ?: "Custom"}", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        s.current?.summary ?: "Set by another version of Q2I. Choose a quality to replace it.",
                        style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                    )
                }
                SecondaryButton(if (s.busy) "Changing…" else "Change…", enabled = s.loaded && !s.busy) { vm.open() }
            }
            s.message?.let { m ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                    Text(m, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    s.undoTo?.let { to -> SecondaryButton("Undo", enabled = !s.busy) { vm.choose(to, undo = true) } }
                    QuietButton("Dismiss") { vm.dismissMessage() }
                }
            }
        }
    }
    if (s.dialog) RecordingQualityDialog(s, vm, readOnly, onReconnect)
}

@Composable
private fun RecordingQualityDialog(s: RecordingUiState, vm: RecordingViewModel, readOnly: ReadOnly?, onReconnect: (Boolean) -> Unit) {
    var picked by remember { mutableStateOf(s.current ?: CapturePreset.DEFAULT) }
    val canChange = readOnly == null && s.connected
    AlertDialog(
        onDismissRequest = vm::close,
        containerColor = Q2IColors.surfaceRaised,
        modifier = Modifier.heightIn(max = 720.dp),
        title = { Text("Recording quality", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
                Text(
                    "For screen recordings you start from the Meta menu (Camera → Record video). Higher quality makes bigger files.",
                    style = MaterialTheme.typography.bodyLarge,
                )
                if (!canChange) ReadOnlyNotice(readOnly ?: ReadOnly("Changing the quality needs Q2I's connection.", "Reconnect", true), onReconnect)
                Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                    CapturePreset.entries.forEach { p ->
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = TouchTarget)
                                .selectableSurface(p == picked, RoundedCornerShape(Radius.row), role = Role.RadioButton) { picked = p }
                                .padding(horizontal = Space.m, vertical = Space.s),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Space.m),
                        ) {
                            RadioButton(p == picked, onClick = null, colors = RadioButtonDefaults.colors(selectedColor = Q2IColors.action))
                            Column(Modifier.weight(1f)) {
                                Text(p.title, style = MaterialTheme.typography.titleMedium)
                                Text(p.summary, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
                            }
                        }
                    }
                }
                Text(
                    "Details: sets Meta's capture properties (debug.oculus.capture.*). They reset when the headset restarts; Q2I " +
                        "sets them again right after. Choose Default (Meta) or Undo everything in Settings to go back.",
                    style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                )
            }
        },
        confirmButton = {
            PrimaryButton("Use ${picked.title}", enabled = canChange && picked != s.current) { vm.choose(picked) }
        },
        dismissButton = { QuietButton("Cancel") { vm.close() } },
    )
}
