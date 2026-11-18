package dev.q2i.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.q2i.core.AppInfo
import dev.q2i.core.AppState
import dev.q2i.core.ChangeKind
import dev.q2i.core.Allowed
import dev.q2i.core.Protection
import dev.q2i.core.formatBytes
import dev.q2i.core.relativeTime
import java.time.Duration
import java.time.Instant

enum class AppFilter(val title: String, val test: (AppInfo) -> Boolean) {
    ALL("All", { true }),
    META("Meta", { !it.isUserApp }),
    MINE("Mine", { it.isUserApp }),
    DISABLED("Turned off", { it.state == AppState.DISABLED }),
    SLEEPING("Deep sleep", { it.state == AppState.SLEEPING }),
    UNUSED("Unused", { a ->
        val since = a.lastUsed ?: a.installedAt
        since != null && Duration.between(since, Instant.now()).toDays() >= 30
    }),
}

private fun AppInfo.isLocked(): Boolean =
    if (isUserApp) Protection.isHardProtected(pkg) else Protection.isProtected(pkg, catalog)

@Composable
fun AppsScreen(state: UiState, vm: MainViewModel, uninstall: (String) -> Unit) {
    var filter by rememberSaveable { mutableStateOf(AppFilter.ALL) }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    val apps = state.apps.filter(filter.test)
    Column(Modifier.fillMaxSize()) {
        ScreenTitle("Apps", "${state.apps.size} apps · tap one for details")
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(bottom = 12.dp)) {
            AppFilter.entries.forEach { f ->
                FilterChip(
                    selected = filter == f, onClick = { filter = f },
                    label = { Text("${f.title} (${state.apps.count(f.test)})", style = MaterialTheme.typography.labelLarge) },
                    modifier = Modifier.heightIn(min = 48.dp),
                )
            }
        }
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            LazyColumn(Modifier.weight(1.2f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(apps, key = { it.pkg }) { app ->
                    AppRow(app, app.pkg == selected) { selected = app.pkg }
                }
                if (apps.isEmpty()) item { Text("No apps here.", color = Q2IColors.textDim) }
            }
            val app = state.apps.firstOrNull { it.pkg == selected }
            Column(Modifier.weight(1f).fillMaxHeight()) {
                if (app == null) Text("Select an app to see what it does and what you can change.", color = Q2IColors.textDim)
                else AppDetail(app, state, vm, uninstall)
            }
        }
    }
}

@Composable
private fun AppRow(app: AppInfo, selected: Boolean, onClick: () -> Unit) {
    val now = Instant.now()
    Row(
        Modifier.fillMaxWidth().heightIn(min = 72.dp)
            .background(if (selected) Q2IColors.surfaceHigh else Q2IColors.surface, RoundedCornerShape(14.dp))
            .clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        AppIcon(app.pkg, 44)
        Column(Modifier.weight(1f)) {
            Text(app.label, style = MaterialTheme.typography.titleMedium, maxLines = 1)
            val used = app.lastUsed?.let { "Used ${relativeTime(it, now)}" } ?: "Not used recently"
            val size = if (app.totalBytes > 0) " · ${formatBytes(app.totalBytes)}" else ""
            Text(used + size, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
        }
        if (app.isLocked()) Icon(Icons.Filled.Lock, "Protected", tint = Q2IColors.textDim)
        StateBadge(app)
    }
}

@Composable
private fun AppDetail(app: AppInfo, state: UiState, vm: MainViewModel, uninstall: (String) -> Unit) {
    val e = app.catalog
    Panel {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                AppIcon(app.pkg, 64)
                Column(Modifier.weight(1f)) {
                    Text(app.label, style = MaterialTheme.typography.titleLarge)
                    Text(app.pkg, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
                }
                StateBadge(app)
            }
            if (e != null && e.description.isNotBlank()) Text(e.description, style = MaterialTheme.typography.bodyLarge)
            if (e != null && e.breaks.isNotBlank()) {
                Text("If you turn it off", style = MaterialTheme.typography.titleMedium)
                Text(e.breaks, style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim)
            }
            Text(
                listOfNotNull(
                    "Size ${formatBytes(app.totalBytes)}".takeIf { app.totalBytes > 0 },
                    "Used ${app.foreground30d.toMinutes()} min in the last 30 days",
                    if (app.runsInBackground) "Runs in the background" else null,
                    e?.let { "Risk: ${it.risk.name.lowercase()}" },
                ).joinToString(" · "),
                style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
            )
            if (app.isLocked()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(Icons.Filled.Lock, null, tint = Q2IColors.textDim)
                    Text(
                        if (e == null && !app.isUserApp) "Not in Q2I's catalog, so Q2I leaves it alone."
                        else "Protected: the headset needs this to work properly.",
                        style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                    )
                }
                // Undo is always possible, even for protected packages.
                if (app.pkg in state.applied.disabled || app.pkg in state.applied.sleeping) {
                    SecondaryButton("Restore original state", enabled = state.canChange) { vm.restoreOne(app.pkg) }
                }
            } else {
                Actions(app, state, vm, uninstall)
                if (!state.canChange) {
                    Text("Changes need Q2I's system connection. See Settings.", color = Q2IColors.warning, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
private fun Actions(app: AppInfo, state: UiState, vm: MainViewModel, uninstall: (String) -> Unit) {
    val e = app.catalog
    val canDisable = !app.isUserApp && e != null && Allowed.DISABLE in e.allowed
    val canSleep = app.isUserApp || (e != null && Allowed.SLEEP in e.allowed)
    val on = state.canChange
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        when (app.state) {
            AppState.DISABLED -> PrimaryButton("Turn on", on) { vm.toggle(app.pkg, ChangeKind.ENABLE) }
            AppState.SLEEPING -> PrimaryButton("Wake up", on) { vm.toggle(app.pkg, ChangeKind.WAKE) }
            AppState.NORMAL -> {
                if (canSleep) PrimaryButton("Put to deep sleep", on) { vm.toggle(app.pkg, ChangeKind.SLEEP) }
                if (canDisable) SecondaryButton("Turn off", on, Q2IColors.danger) { vm.toggle(app.pkg, ChangeKind.DISABLE) }
            }
        }
        if (app.isUserApp) SecondaryButton("Uninstall", color = Q2IColors.danger) { uninstall(app.pkg) }
    }
}
