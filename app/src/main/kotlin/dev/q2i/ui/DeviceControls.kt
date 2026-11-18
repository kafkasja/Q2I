package dev.q2i.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.q2i.core.PowerAction

/** Settings: Restart and Power off, with what happens explained and the reason when they're unavailable. */
@Composable
fun PowerPanel(updateStaged: Boolean = false) {
    val vm: ControlsViewModel = viewModel()
    val s by vm.state.collectAsStateWithLifecycle()
    Panel {
        Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
            Text("Restart and power off", style = MaterialTheme.typography.titleLarge)
            Text(
                "Faster than Meta's power menu, which can hang for minutes on Quest 2. A restart is also the quickest way out " +
                    "of a black or frozen screen.",
                style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
            )
            if (!s.bridgeConnected) {
                Text(
                    "Needs the system connection. Without it, hold the headset's power button until the power menu appears.",
                    style = MaterialTheme.typography.bodyMedium, color = Q2IColors.caution,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Space.m), verticalAlignment = Alignment.CenterVertically) {
                SecondaryButton("Restart…", enabled = s.bridgeConnected && !s.busy) { vm.ask(PowerAction.RESTART) }
                DangerButton("Power off…", enabled = s.bridgeConnected && !s.busy) { vm.ask(PowerAction.POWER_OFF) }
                PowerProgress(s)
            }
            s.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.caution) }
        }
    }
    PowerDialog(s, vm, updateStaged)
}

/** Health: the same two actions as compact buttons for the title row. Hidden reasons live in Settings. */
@Composable
fun PowerQuickActions() {
    val vm: ControlsViewModel = viewModel()
    val s by vm.state.collectAsStateWithLifecycle()
    PowerProgress(s)
    QuietButton("Restart…", enabled = s.bridgeConnected && !s.busy) { vm.ask(PowerAction.RESTART) }
    QuietButton("Power off…", enabled = s.bridgeConnected && !s.busy, color = Q2IColors.danger) { vm.ask(PowerAction.POWER_OFF) }
    PowerDialog(s, vm, updateStaged = false)
}

@Composable
private fun PowerProgress(s: ControlsUiState) {
    when {
        s.busy -> CircularProgressIndicator(Modifier.size(20.dp), color = Q2IColors.action, strokeWidth = 3.dp)
        s.sent != null -> Text(
            if (s.sent == PowerAction.RESTART) "Restarting…" else "Powering off…",
            style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
        )
    }
}

@Composable
private fun PowerDialog(s: ControlsUiState, vm: ControlsViewModel, updateStaged: Boolean) {
    val action = s.confirm ?: return
    val lines = listOfNotNull(
        "Anything you haven't saved in a game or app is lost.",
        "If your headset has an unlock PIN or pattern, you need to enter it after the restart. Q2I can't do that for you."
            .takeIf { action == PowerAction.RESTART },
        "To turn it on again, hold the power button until the logo appears. If it has an unlock PIN or pattern, you need to enter it."
            .takeIf { action == PowerAction.POWER_OFF },
        "Q2I reconnects by itself after the headset starts again.",
        "Meta has downloaded a system update. It installs during this restart.".takeIf { updateStaged },
    )
    ConfirmDialog(
        title = if (action == PowerAction.RESTART) "Restart the headset?" else "Power off the headset?",
        summary = if (action == PowerAction.RESTART) "The headset shuts down and starts again, usually within a minute."
        else "The headset shuts down completely. It uses no battery while off.",
        lines = lines,
        confirmLabel = action.title,
        danger = action == PowerAction.POWER_OFF,
        onConfirm = vm::confirm,
        onDismiss = vm::dismiss,
    )
}

/** Settings: quiet mode switch. */
@Composable
fun QuietModeRow() {
    val vm: ControlsViewModel = viewModel()
    val s by vm.state.collectAsStateWithLifecycle()
    Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
        SwitchRow(
            "Quiet mode during games",
            "Switches Android's Do not disturb to priority only while a VR game you started from your Q2I library runs, and " +
                "puts it back as it was when the game ends. Needs the system connection when the game starts. Meta's own " +
                "pop-ups in VR may ignore this; Q2I hasn't been able to confirm that they respect it.",
            on = s.quietEnabled, set = vm::setQuiet,
        )
        if (s.quietPending) {
            Text(
                "Do not disturb is still on from your last game. Q2I switches it back when the system connection is available.",
                style = MaterialTheme.typography.bodyMedium, color = Q2IColors.caution,
            )
        }
    }
}
