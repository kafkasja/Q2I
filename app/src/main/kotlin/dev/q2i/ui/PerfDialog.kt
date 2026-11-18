package dev.q2i.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.q2i.core.GamePreset
import dev.q2i.core.PerfProfile
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue

/** Performance settings for all games or one game. Every value is validated again in core before it is set. */
@Composable
fun PerfDialog(ui: PerfUi, vm: HealthViewModel, busy: String?) {
    var tab by remember { mutableStateOf(0) }
    var global by remember(ui.global) { mutableStateOf(ui.global) }
    var game by remember { mutableStateOf(ui.choices.firstOrNull()?.pkg) }
    var gameProfile by remember(game, ui.games) { mutableStateOf(game?.let { ui.games[it] } ?: PerfProfile()) }
    val idle = busy == null
    AlertDialog(
        onDismissRequest = vm::dismissPerf,
        modifier = WideDialog,
        properties = WideDialogProperties,
        title = { Text("Game settings", style = MaterialTheme.typography.titleLarge) },
        text = {
            LazyColumn(Modifier.heightIn(max = 560.dp), verticalArrangement = Arrangement.spacedBy(Space.l)) {
                item {
                    Segmented(listOf("All games", "One game"), tab) { tab = it }
                }
                item { PowerSavingNotice() }
                if (tab == 1) {
                    item {
                        if (ui.choices.isEmpty()) {
                            Text("No games or apps you installed yourself were found.", style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim)
                        } else {
                            Text("Game", style = MaterialTheme.typography.titleMedium)
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                                items(ui.choices, key = { it.pkg }) { g -> Choice(g.label, game == g.pkg) { game = g.pkg } }
                            }
                        }
                    }
                }
                if (tab == 1 && game != null) {
                    item {
                        // One tap fills the controls below; Custom keeps whatever they hold.
                        PresetPicker(GamePreset.of(gameProfile)) { p -> if (p != GamePreset.CUSTOM) gameProfile = p.profile ?: PerfProfile() }
                    }
                }
                item {
                    val p = if (tab == 0) global else gameProfile
                    PerfControls(p) { if (tab == 0) global = it else gameProfile = it }
                }
                item {
                    Text(
                        if (tab == 0) "Q2I sets this again after every restart."
                        else "Used when you start the game from Q2I. Q2I switches back to your all-games setting when the game ends.",
                        style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                    )
                }
                if (ui.results.any { !it.ok }) {
                    item {
                        Text(
                            ui.results.filterNot { it.ok }.joinToString("\n") { "${HealthViewModel.propName(it.prop)} couldn't be set" },
                            style = MaterialTheme.typography.bodyMedium, color = Q2IColors.caution,
                        )
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                if (tab == 0) {
                    SecondaryButton("Back to default", enabled = idle) { vm.clearPerf() }
                    PrimaryButton("Apply to all games", enabled = idle) { vm.applyPerf(global) }
                } else {
                    val g = game
                    SecondaryButton("Save for this game", enabled = idle && g != null) { g?.let { vm.saveGameProfile(it, gameProfile.takeIf { p -> p != PerfProfile() }) } }
                    PrimaryButton("Play", enabled = idle && g != null) {
                        g?.let { vm.playGame(it, gameProfile.takeIf { p -> p != PerfProfile() }) }
                    }
                }
            }
        },
        dismissButton = { QuietButton("Close") { vm.dismissPerf() } },
        containerColor = Q2IColors.surfaceRaised,
    )
}

@Composable
private fun <T> OptionRow(title: String, options: List<Pair<String, T?>>, value: T?, set: (T?) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(Space.s), verticalAlignment = Alignment.CenterVertically) {
            options.forEach { (label, v) -> Choice(label, value == v) { set(v) } }
        }
    }
}

@Composable
internal fun PerfControls(p: PerfProfile, set: (PerfProfile) -> Unit) {
    var advanced by remember { mutableStateOf(p.cpuLevel != null || p.gpuLevel != null) }
    val levels = listOf<Pair<String, Int?>>("Default" to null) + (0..4).map { "$it" to it }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.l)) {
        OptionRow("Refresh rate", listOf<Pair<String, Int?>>("Default" to null) + listOf(72, 80, 90, 120).map { "$it Hz" to it }, p.refreshRate) {
            set(p.copy(refreshRate = it))
        }
        OptionRow(
            "Detail",
            listOf<Pair<String, Double?>>("Default" to null, "Lower 0.8x" to 0.8, "Sharper 1.2x" to 1.2, "Sharpest 1.4x" to 1.4),
            p.textureScale,
        ) { set(p.copy(textureScale = it)) }
        OptionRow("Foveation (sharper centre, softer edges)", levels, p.foveationLevel) { set(p.copy(foveationLevel = it)) }
        ActionChip(if (advanced) "Hide advanced" else "Advanced") { advanced = !advanced }
        if (advanced) {
            Text(
                "Higher levels make the headset warmer and can slow it down when it gets too hot.",
                style = MaterialTheme.typography.bodyMedium, color = Q2IColors.caution,
            )
            OptionRow("CPU level", levels, p.cpuLevel) { set(p.copy(cpuLevel = it)) }
            OptionRow("GPU level", levels, p.gpuLevel) { set(p.copy(gpuLevel = it)) }
        }
    }
}
