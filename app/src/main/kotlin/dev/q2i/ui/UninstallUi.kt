package dev.q2i.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import dev.q2i.core.AppInfo
import dev.q2i.core.FilePaths
import dev.q2i.core.LeftoverItem
import dev.q2i.core.LeftoverKind
import dev.q2i.core.formatBytes
import dev.q2i.core.relativeTime
import java.time.Duration
import java.time.Instant
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

/** Games and apps you installed, not opened for 30+ days, that Q2I may uninstall. Largest first. */
fun unusedApps(state: UiState, vm: MainViewModel): List<AppInfo> {
    val now = state.data.loadedAt
    return state.apps.filter { a ->
        val since = a.lastUsed ?: a.installedAt
        a.isUserApp && since != null && Duration.between(since, now).toDays() >= 30 && vm.mayUninstall(a.pkg)
    }.sortedWith(compareByDescending<AppInfo> { it.totalBytes }.thenBy { it.label.lowercase() })
}

private fun appsWord(n: Int) = if (n == 1) "1 app" else "$n apps"

fun uninstallLabel(apps: List<AppInfo>): String {
    val bytes = apps.sumOf { it.totalBytes }
    return "Uninstall ${appsWord(apps.size)}" + if (bytes > 0) " · ${formatBytes(bytes)}" else ""
}

private fun lastOpened(a: AppInfo, now: Instant): String =
    a.lastUsed?.let { "Last opened ${relativeTime(it, now)}" } ?: "Never opened"

/** One checkbox row: icon, name, size, last opened. The whole row toggles. */
@Composable
private fun UnusedRow(app: AppInfo, checked: Boolean, now: Instant, enabled: Boolean, toggle: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp)
            .toggleableSurface(checked, RoundedCornerShape(Radius.row), enabled = enabled) { toggle() }
            .padding(horizontal = Space.m, vertical = Space.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.m),
    ) {
        Checkbox(checked, onCheckedChange = null, enabled = enabled, colors = CheckboxDefaults.colors(checkedColor = Q2IColors.action, checkmarkColor = Q2IColors.onAction))
        AppIcon(app.pkg, 40.dp)
        Column(Modifier.weight(1f)) {
            Text(app.label, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(lastOpened(app, now), style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim, maxLines = 1)
        }
        Text(
            if (app.totalBytes > 0) formatBytes(app.totalBytes) else "",
            style = Q2IType.numberSmall, color = Q2IColors.text, maxLines = 1,
        )
    }
}

/**
 * The unused-app cleanup: tick apps, then one button. [apps] from [unusedApps]. [limit] rows show before
 * "Show all"; null shows everything (the dialog scrolls instead).
 */
@Composable
fun UnusedAppsChecklist(
    apps: List<AppInfo>,
    selected: Set<String>,
    onSelected: (Set<String>) -> Unit,
    now: Instant,
    enabled: Boolean,
    limit: Int? = 6,
) {
    var all by rememberSaveable { mutableStateOf(false) }
    val shown = if (limit == null || all) apps else apps.take(limit)
    val everything = apps.isNotEmpty() && apps.all { it.pkg in selected }
    Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            ActionChip(if (everything) "Select none" else "Select all unused", enabled = enabled) {
                onSelected(if (everything) emptySet() else apps.map { it.pkg }.toSet())
            }
            Box(Modifier.weight(1f))
            if (selected.isNotEmpty()) {
                Text("${selected.size} of ${apps.size} selected", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
            }
        }
        shown.forEach { a ->
            UnusedRow(a, a.pkg in selected, now, enabled) { onSelected(if (a.pkg in selected) selected - a.pkg else selected + a.pkg) }
        }
        if (limit != null && apps.size > limit) {
            QuietButton(if (all) "Show fewer" else "Show all ${apps.size}") { all = !all }
        }
    }
}

/** Optimize: the unused-app cleanup as a panel. */
@Composable
fun UnusedAppsPanel(state: UiState, vm: MainViewModel) {
    val apps = remember(state.data) { unusedApps(state, vm) }
    var selected by rememberSaveable { mutableStateOf(emptySet<String>()) }
    val chosen = apps.filter { it.pkg in selected }
    Panel {
        Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.l)) {
                Column(Modifier.weight(1f)) {
                    Text("Unused games and apps", style = MaterialTheme.typography.titleLarge)
                    Text(
                        when {
                            state.loading -> "Looking at what you've opened lately…"
                            apps.isEmpty() -> "Everything you installed was opened in the last 30 days."
                            else -> "${appsWord(apps.size)} you haven't opened in 30+ days ${if (apps.size == 1) "uses" else "use"} ${formatBytes(apps.sumOf { it.totalBytes })}. Your own installs only, never Meta's."
                        },
                        style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                    )
                }
                if (chosen.isNotEmpty()) DangerButton(uninstallLabel(chosen), enabled = state.idle) { vm.askUninstall(chosen.map { it.pkg }) }
            }
            if (apps.isNotEmpty()) {
                UnusedAppsChecklist(apps, selected.intersect(apps.map { it.pkg }.toSet()), { selected = it }, state.data.loadedAt, enabled = state.idle)
            }
        }
    }
}

/** Home: the same list in a dialog, opened from the unused-apps suggestion. */
@Composable
fun UnusedAppsDialog(state: UiState, vm: MainViewModel, onDismiss: () -> Unit) {
    val apps = remember(state.data) { unusedApps(state, vm) }
    var selected by rememberSaveable { mutableStateOf(emptySet<String>()) }
    val chosen = apps.filter { it.pkg in selected }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = WideDialog,
        properties = WideDialogProperties,
        containerColor = Q2IColors.surfaceRaised,
        title = { Text("Unused games and apps", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
                Text(
                    "Not opened in 30+ days, largest first. Tick what to uninstall; you'll see the list once more before anything happens.",
                    style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                )
                Box(Modifier.heightIn(max = 460.dp)) {
                    LazyColumn {
                        item { UnusedAppsChecklist(apps, selected, { selected = it }, state.data.loadedAt, enabled = state.idle, limit = null) }
                    }
                }
            }
        },
        confirmButton = {
            DangerButton(if (chosen.isEmpty()) "Uninstall" else uninstallLabel(chosen), enabled = chosen.isNotEmpty() && state.idle) {
                onDismiss()
                vm.askUninstall(chosen.map { it.pkg })
            }
        },
        dismissButton = { QuietButton("Close", onClick = onDismiss) },
    )
}

/** The confirm, progress and result dialogs of every uninstall, wherever it started. Shown once, by the activity. */
@Composable
fun UninstallHost(state: UiState, vm: MainViewModel) {
    state.uninstallAsk?.let { pkgs ->
        val apps = pkgs.mapNotNull { state.data.byPkg[it] }
        val bytes = apps.sumOf { it.totalBytes }
        val viaSystem = !state.canWrite
        ConfirmDialog(
            title = if (apps.size == 1) "Uninstall ${apps[0].label}?" else "Uninstall ${apps.size} apps?",
            summary = listOfNotNull(
                if (bytes > 0) "Frees about ${formatBytes(bytes)}." else null,
                "Game saves and progress stored on the headset are deleted; cloud saves and purchases are kept. You can reinstall from your library.",
                if (viaSystem) "Without Q2I's connection, Android asks you to confirm each app." else null,
            ).joinToString(" "),
            lines = apps.map { a -> if (a.totalBytes > 0) "${a.label} · ${formatBytes(a.totalBytes)}" else a.label },
            confirmLabel = if (apps.size == 1) "Uninstall" else "Uninstall ${apps.size} apps",
            danger = true,
            onConfirm = vm::confirmUninstall,
            onDismiss = vm::cancelUninstall,
        )
    }
    state.uninstalling?.let { p -> UninstallProgressDialog(p) }
    state.uninstallReview?.let { r -> UninstallReviewDialog(r, state, vm) }
}

@Composable
private fun UninstallProgressDialog(p: UninstallProgress) {
    AlertDialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
        containerColor = Q2IColors.surfaceRaised,
        title = { Text(p.text, style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
                Text(p.label, style = MaterialTheme.typography.bodyLarge)
                LinearProgressIndicator(
                    progress = { if (p.total <= 0) 0f else (p.step - 1).coerceAtLeast(0).toFloat() / p.total },
                    modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
                    color = Q2IColors.action, trackColor = Q2IColors.outline, drawStopIndicator = {},
                )
                if (p.system) Text("Confirm in Android's dialog. Cancel there to keep the app.", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
            }
        },
        confirmButton = {},
    )
}

private fun leftoverKind(i: LeftoverItem): String = when (i.kind) {
    LeftoverKind.APK_COPY -> "Installer copy (.apk)"
    LeftoverKind.OBB_COPY -> "Copy of the game files (.obb)"
    LeftoverKind.MOD_FILES -> "Mod files for this game"
    LeftoverKind.APP_FOLDER -> if (i.bytes == 0L) "Empty folder named after the app" else "Folder named after the app"
    LeftoverKind.CAPTURE -> "Screenshot or recording"
}

@Composable
private fun UninstallReviewDialog(r: UninstallReview, state: UiState, vm: MainViewModel) {
    val chosen = r.leftovers.filter { it.path in r.selected }
    val bytes = chosen.sumOf { it.bytes }
    val gone = r.results.count { it.ok }
    AlertDialog(
        onDismissRequest = vm::dismissUninstallReview,
        modifier = WideDialog,
        properties = WideDialogProperties,
        containerColor = Q2IColors.surfaceRaised,
        title = {
            Text(
                when {
                    gone == 0 -> "Nothing was uninstalled"
                    r.leftovers.isEmpty() -> "Uninstalled ${appsWord(gone)}"
                    else -> "Uninstalled ${appsWord(gone)}. Clean up what they left?"
                },
                style = MaterialTheme.typography.titleLarge,
            )
        },
        text = {
            LazyColumn(Modifier.heightIn(max = 520.dp), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                items(r.results, key = { "r:" + it.pkg }) { o ->
                    Row(Modifier.fillMaxWidth().padding(vertical = Space.xs), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                        Icon(
                            if (o.ok) Icons.Filled.CheckCircle else Icons.Filled.Warning, null,
                            tint = if (o.ok) Q2IColors.stateOn else Q2IColors.caution, modifier = Modifier.size(22.dp),
                        )
                        Text(o.label, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(0.4f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(o.message, style = MaterialTheme.typography.bodyMedium, color = if (o.ok) Q2IColors.textDim else Q2IColors.caution, modifier = Modifier.weight(0.6f))
                    }
                }
                if (r.leftovers.isNotEmpty()) {
                    item(key = "h") {
                        Column(Modifier.padding(top = Space.l), verticalArrangement = Arrangement.spacedBy(Space.s)) {
                            Text("Left behind", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "Files that clearly belong to these apps. Ticked: copies and mod files you won't need. Screenshots and recordings stay unticked. " +
                                    "Everything goes to Trash for 7 days, so you can put it back.",
                                style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                                ActionChip("Select all") { vm.setAllLeftovers(true) }
                                ActionChip("Select none") { vm.setAllLeftovers(false) }
                            }
                        }
                    }
                    items(r.leftovers, key = { "l:" + it.path }) { item ->
                        val on = item.path in r.selected
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = TouchTarget)
                                .toggleableSurface(on, RoundedCornerShape(Radius.row)) { vm.toggleLeftover(item.path) }
                                .padding(horizontal = Space.s, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Space.m),
                        ) {
                            Checkbox(on, onCheckedChange = null, colors = CheckboxDefaults.colors(checkedColor = Q2IColors.action, checkmarkColor = Q2IColors.onAction))
                            AppIcon(item.pkg, 32.dp)
                            Column(Modifier.weight(1f)) {
                                Text(item.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "${leftoverKind(item)}, in ${FilePaths.relative(FilePaths.parent(item.path) ?: FilePaths.ROOT).ifEmpty { "Headset storage" }}",
                                    style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(formatBytes(item.bytes), style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim)
                        }
                    }
                }
                if (r.noFileAccess && gone > 0) {
                    item(key = "access") {
                        Text(
                            "Q2I can't look for files these apps left behind: allow \"Access all files\" in Library > Files.",
                            style = MaterialTheme.typography.bodyMedium, color = Q2IColors.caution, modifier = Modifier.padding(top = Space.m),
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (r.leftovers.isNotEmpty()) {
                PrimaryButton(
                    if (chosen.isEmpty()) "Move to Trash" else "Move ${if (chosen.size == 1) "1 item" else "${chosen.size} items"} · ${formatBytes(bytes)} to Trash",
                    enabled = chosen.isNotEmpty() && state.idle,
                ) { vm.trashLeftovers() }
            } else {
                PrimaryButton("Done") { vm.dismissUninstallReview() }
            }
        },
        dismissButton = { if (r.leftovers.isNotEmpty()) QuietButton("Keep them") { vm.dismissUninstallReview() } },
    )
}
