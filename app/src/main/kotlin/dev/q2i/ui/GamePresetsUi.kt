package dev.q2i.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.q2i.core.GamePreset
import dev.q2i.core.TuneLean

/** The game's settings in one word, on cards and in the game's sheet. Nothing for Meta's default. */
@Composable
fun PresetBadge(preset: GamePreset) {
    if (preset == GamePreset.DEFAULT) return
    Badge(preset.title, if (preset == GamePreset.CUSTOM) Q2IColors.textDim else Q2IColors.action)
}

/**
 * One-tap presets plus Custom, with the chosen one's trade-off in one sentence. [onPick] gets every tap; the caller
 * decides whether it saves at once or opens the detailed controls (Custom).
 */
@Composable
fun PresetPicker(selected: GamePreset, onPick: (GamePreset) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
        FlowRow(
            Modifier.selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(Space.s),
            verticalArrangement = Arrangement.spacedBy(Space.s),
        ) {
            GamePreset.entries.forEach { p -> Choice(p.title, selected == p) { onPick(p) } }
        }
        Text(selected.summary, style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim)
    }
}

/** "Tune all my games": pick a starting rule, check or change each game, then confirm. Undo comes after. */
@Composable
fun TuneAllDialog(s: LibraryUiState, vm: LibraryViewModel) {
    val draft = s.tune ?: return
    val changes = draft.items.count { it.chosen != GamePreset.CUSTOM && it.chosen != it.current }
    AlertDialog(
        onDismissRequest = vm::dismissDialog,
        modifier = WideDialog,
        properties = WideDialogProperties,
        containerColor = Q2IColors.surfaceRaised,
        title = {
            Column {
                Text("Tune all my games", style = MaterialTheme.typography.titleLarge)
                Text(
                    "Gives every VR game a setting. Check the list, change any game, then apply. You can undo it.",
                    style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                )
            }
        },
        text = {
            LazyColumn(Modifier.heightIn(max = 580.dp), verticalArrangement = Arrangement.spacedBy(Space.m)) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
                        Text("Start from", style = MaterialTheme.typography.titleMedium)
                        Segmented(TuneLean.entries.map { it.title }, TuneLean.entries.indexOf(draft.lean)) { vm.setTuneLean(TuneLean.entries[it]) }
                        Text(draft.lean.preset.summary, style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim)
                    }
                }
                if (draft.items.isEmpty()) {
                    item {
                        Text(
                            "No VR games to tune. Games from the Store or sideloaded ones show up here.",
                            style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                        )
                    }
                }
                items(draft.items, key = { it.pkg }) { item ->
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.s)) {
                        HorizontalDivider(color = Q2IColors.outline)
                        Row(Modifier.padding(top = Space.s), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                            Text(item.label, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                            Text(
                                if (item.chosen == item.current || item.chosen == GamePreset.CUSTOM) "No change" else "Now: ${item.current.title}",
                                style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim, maxLines = 1,
                            )
                        }
                        FlowRow(
                            Modifier.selectableGroup(),
                            horizontalArrangement = Arrangement.spacedBy(Space.s),
                            verticalArrangement = Arrangement.spacedBy(Space.s),
                        ) {
                            GamePreset.ONE_TAP.forEach { p -> Choice(p.title, item.chosen == p) { vm.setTuneChoice(item.pkg, p) } }
                            // Custom can only be kept, never made here: those values come from the detailed controls.
                            if (item.current == GamePreset.CUSTOM) Choice("Keep my custom", item.chosen == GamePreset.CUSTOM) { vm.setTuneChoice(item.pkg, GamePreset.CUSTOM) }
                        }
                    }
                }
                item {
                    Text(
                        "Used when you start a game from Q2I; Q2I switches back when the game ends. Games started from Meta's library keep Meta's settings.",
                        style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                    )
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(Space.m), verticalAlignment = Alignment.CenterVertically) {
                if (s.tuneUndo != null) SecondaryButton("Undo last tune-up") { vm.undoTune() }
                PrimaryButton(if (changes == 0) "Nothing to change" else "Apply to ${if (changes == 1) "1 game" else "$changes games"}", enabled = changes > 0) {
                    vm.confirmTune()
                }
            }
        },
        dismissButton = { QuietButton("Cancel") { vm.dismissDialog() } },
    )
}
