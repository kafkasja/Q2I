package dev.q2i.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.q2i.core.SavePlan
import dev.q2i.core.SaveResult
import dev.q2i.core.formatBytes

/**
 * The save backup part of the uninstall confirm dialog. [scanning] while Q2I looks; [plans] per package that could be
 * looked at; [unavailable] when some (or all) couldn't be looked at (no connection). [keep]: the tick box.
 */
@Immutable
data class UninstallSaves(
    val scanning: Boolean = true,
    val plans: Map<String, SavePlan> = emptyMap(),
    val keep: Boolean = false,
    val unavailable: Boolean = false,
) {
    val withSaves: List<SavePlan> get() = plans.values.filter { it.hasSaves }
    val bytes: Long get() = withSaves.sumOf { it.bytes }
}

/** A save backup wasn't complete; nothing was uninstalled yet. [failed]: app name to what went wrong. */
@Immutable
data class SaveBackupProblem(
    val pkgs: List<String>,
    val backups: Map<String, SaveResult>,
    val failed: List<Pair<String, String>>,
    val noSpace: Boolean,
)

/** The uninstall confirm dialog, with "Keep a copy of my saves". */
@Composable
fun UninstallConfirmDialog(pkgs: List<String>, state: UiState, vm: MainViewModel) {
    val apps = pkgs.mapNotNull { state.data.byPkg[it] }
    val bytes = apps.sumOf { it.totalBytes }
    val saves = state.uninstallSaves
    val viaSystem = !state.canWrite
    val keeping = saves?.keep == true && saves.withSaves.isNotEmpty()
    AlertDialog(
        onDismissRequest = vm::cancelUninstall,
        containerColor = Q2IColors.surfaceRaised,
        modifier = Modifier.widthIn(max = 760.dp),
        title = { Text(if (apps.size == 1) "Uninstall ${apps[0].label}?" else "Uninstall ${apps.size} apps?", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
                Text(
                    listOfNotNull(
                        if (bytes > 0) "Frees about ${formatBytes(bytes)}." else null,
                        if (keeping) "Q2I copies your saves first, then uninstalls. Purchases are kept; you can reinstall from your library."
                        else "Game saves and progress stored on the headset are deleted. Purchases are kept; you can reinstall from your library.",
                        if (viaSystem) "Without Q2I's connection, Android asks you to confirm each app." else null,
                    ).joinToString(" "),
                    style = MaterialTheme.typography.bodyLarge,
                )
                LazyColumn(
                    Modifier.heightIn(max = 240.dp).fillMaxWidth().clip(RoundedCornerShape(Radius.row)).background(Q2IColors.bg)
                        .padding(horizontal = Space.l, vertical = Space.s),
                ) {
                    items(apps, key = { it.pkg }) { a ->
                        val plan = saves?.plans?.get(a.pkg)
                        val savesText = when {
                            plan == null -> null
                            plan.hasSaves -> "saves ${formatBytes(plan.bytes)}"
                            else -> "no saves found"
                        }
                        Text(
                            listOfNotNull(a.label, a.totalBytes.takeIf { it > 0 }?.let(::formatBytes), savesText).joinToString(" · "),
                            style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(vertical = Space.xs),
                        )
                    }
                }
                SavesChoice(saves, enabled = state.idle, onKeep = vm::setKeepSaves)
            }
        },
        confirmButton = {
            DangerButton(
                if (apps.size == 1) "Uninstall" else "Uninstall ${apps.size} apps",
                enabled = saves?.scanning != true,
            ) { vm.confirmUninstall() }
        },
        dismissButton = { QuietButton("Cancel") { vm.cancelUninstall() } },
    )
}

@Composable
private fun SavesChoice(saves: UninstallSaves?, enabled: Boolean, onKeep: (Boolean) -> Unit) {
    val dim = MaterialTheme.typography.bodyMedium
    when {
        saves == null -> Unit
        saves.scanning -> LoadingState("Looking for saved games…")
        saves.plans.isEmpty() && saves.unavailable -> Text(
            "Q2I can't copy saves first without its connection (Settings > Connection). Games that use Meta's cloud backup keep their saves online.",
            style = dim, color = Q2IColors.caution,
        )
        saves.withSaves.isEmpty() -> Text(
            "Q2I found no saved games on the headset for ${if (saves.plans.size == 1) "this app" else "these apps"}. " +
                "Some games keep saves inside the app or only in Meta's cloud backup, where Q2I can't see them.",
            style = dim, color = Q2IColors.textDim,
        )
        else -> Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = TouchTarget)
                    .toggleableSurface(saves.keep, RoundedCornerShape(Radius.row), enabled = enabled, role = Role.Checkbox) { onKeep(!saves.keep) }
                    .padding(horizontal = Space.s),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.m),
            ) {
                Checkbox(saves.keep, onCheckedChange = null, enabled = enabled, colors = CheckboxDefaults.colors(checkedColor = Q2IColors.action, checkmarkColor = Q2IColors.onAction))
                Column(Modifier.weight(1f)) {
                    Text("Keep a copy of my saves · ${formatBytes(saves.bytes)}", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Copied to Q2I/Saves. Put them back from Library > Files > Saved games after you reinstall. " +
                            "Caches, logs and downloaded game content are left out.",
                        style = dim, color = Q2IColors.textDim,
                    )
                }
            }
            Text(
                "Games that use Meta's cloud backup may also have their saves online; Q2I can't see or change those." +
                    if (saves.unavailable) " Q2I couldn't look at every app, so some saves may not be copied." else "",
                style = dim, color = if (saves.unavailable) Q2IColors.caution else Q2IColors.textDim,
            )
        }
    }
}

/** A save backup failed or was incomplete: uninstall anyway, or keep the apps. Nothing was uninstalled yet. */
@Composable
fun SaveProblemDialog(p: SaveBackupProblem, vm: MainViewModel) {
    AlertDialog(
        onDismissRequest = vm::cancelAfterSaveProblem,
        containerColor = Q2IColors.surfaceRaised,
        modifier = Modifier.widthIn(max = 720.dp),
        title = { Text("Saves weren't fully backed up", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
                p.failed.forEach { (label, why) -> Text("$label: $why", style = MaterialTheme.typography.bodyLarge, color = Q2IColors.caution) }
                Text(
                    "Nothing has been uninstalled yet. If you uninstall anyway, saves that weren't copied are lost" +
                        (if (p.backups.values.any { it.path != null }) "; the copies Q2I did make stay in Library > Files > Saved games." else ".") +
                        if (p.noSpace) " Free up some space (Library > Files > Storage) and try again to keep everything." else "",
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
        },
        confirmButton = { DangerButton("Uninstall anyway") { vm.continueAfterSaveProblem() } },
        dismissButton = { QuietButton("Keep the apps") { vm.cancelAfterSaveProblem() } },
    )
}
