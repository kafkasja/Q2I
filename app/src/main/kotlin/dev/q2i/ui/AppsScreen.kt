package dev.q2i.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.q2i.core.AppInfo
import dev.q2i.core.AppState
import dev.q2i.core.Override
import dev.q2i.core.ProfileAction
import dev.q2i.core.Resolution
import dev.q2i.core.Source
import dev.q2i.core.formatBytes
import dev.q2i.core.relativeTime
import java.time.Duration
import java.time.Instant

enum class AppFilter(val title: String, val test: (AppInfo, UiState) -> Boolean) {
    ALL("All", { _, _ -> true }),
    CHANGED("Changed by you", { a, s -> s.override(a.pkg) != Override.FOLLOW_PROFILE }),
    META("Meta", { a, _ -> !a.isUserApp }),
    MINE("Mine", { a, _ -> a.isUserApp }),
    DISABLED("Turned off", { a, _ -> a.state == AppState.DISABLED }),
    SLEEPING("Deep sleep", { a, _ -> a.state == AppState.SLEEPING }),
    UNUSED("Unused", { a, _ ->
        val since = a.lastUsed ?: a.installedAt
        since != null && Duration.between(since, Instant.now()).toDays() >= 30
    }),
}

fun Override.color(): Color = when (this) {
    Override.FOLLOW_PROFILE -> Q2IColors.info
    Override.KEEP_ON -> Q2IColors.accent
    Override.SLEEP -> Q2IColors.sleep
    Override.OFF -> Q2IColors.danger
}

@Composable
fun AppsScreen(state: UiState, vm: MainViewModel, uninstall: (String) -> Unit) {
    var filter by rememberSaveable { mutableStateOf(AppFilter.ALL) }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    val apps = state.apps.filter { filter.test(it, state) }
    Column(Modifier.fillMaxSize()) {
        ScreenTitle("Apps", "${state.apps.size} apps. Select one to choose what Q2I does with it.")
        LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(bottom = 12.dp)) {
            items(AppFilter.entries) { f ->
                FilterChip(
                    selected = filter == f, onClick = { filter = f },
                    label = { Text("${f.title} (${state.apps.count { f.test(it, state) }})", style = MaterialTheme.typography.labelLarge) },
                    modifier = Modifier.heightIn(min = TouchTarget),
                )
            }
        }
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            LazyColumn(Modifier.weight(1.1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(apps, key = { it.pkg }) { app ->
                    AppRow(app, state.override(app.pkg), app.pkg == selected, vm.allowedOverrides(app).size <= 1) { selected = app.pkg }
                }
                if (apps.isEmpty()) item {
                    Text(
                        if (filter == AppFilter.CHANGED) "You haven't set anything yet. Select an app and choose Keep on, Deep sleep or Turn off."
                        else "No apps here.",
                        color = Q2IColors.textDim, style = MaterialTheme.typography.bodyLarge,
                    )
                }
            }
            val app = state.apps.firstOrNull { it.pkg == selected }
            Column(Modifier.weight(1f).fillMaxHeight()) {
                if (app == null) Text("Select an app to see what it does and what you can change.", color = Q2IColors.textDim, style = MaterialTheme.typography.bodyLarge)
                else AppDetail(app, state, vm, uninstall)
            }
        }
    }
}

@Composable
private fun AppRow(app: AppInfo, override: Override, selected: Boolean, locked: Boolean, onClick: () -> Unit) {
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
            val size = if (app.totalBytes > 0) ", ${formatBytes(app.totalBytes)}" else ""
            Text(used + size, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim, maxLines = 1)
        }
        if (locked) Icon(Icons.Filled.Lock, "Protected", tint = Q2IColors.textDim)
        if (override != Override.FOLLOW_PROFILE) Badge("You: ${override.title.lowercase()}", override.color())
        StateBadge(app)
    }
}

@Composable
private fun AppDetail(app: AppInfo, state: UiState, vm: MainViewModel, uninstall: (String) -> Unit) {
    val e = app.catalog
    val allowed = vm.allowedOverrides(app)
    val locked = allowed.size <= 1
    val res = vm.resolution(app, state)
    Panel {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                AppIcon(app.pkg, 64)
                Column(Modifier.weight(1f)) {
                    Text(app.label, style = MaterialTheme.typography.titleLarge)
                    Text(app.pkg, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
                }
                StateBadge(app)
            }
            if (e != null && e.description.isNotBlank()) Text(e.description, style = MaterialTheme.typography.bodyLarge)
            Text(
                listOfNotNull(
                    "Size ${formatBytes(app.totalBytes)}".takeIf { app.totalBytes > 0 },
                    "Used ${app.foreground30d.toMinutes()} min in the last 30 days",
                    if (app.runsInBackground) "Runs in the background" else null,
                    e?.let { "Risk: ${it.risk.name.lowercase()}" },
                ).joinToString(", "),
                style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
            )

            EffectiveState(app, res)

            if (locked) {
                Row(
                    Modifier.fillMaxWidth().background(Q2IColors.surfaceHigh, RoundedCornerShape(14.dp)).padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(Icons.Filled.Lock, null, tint = Q2IColors.textDim)
                    Text(
                        when {
                            app.isUserApp -> "Q2I can't change this app."
                            e == null -> "Not in Q2I's catalog, so Q2I leaves it alone."
                            else -> "Protected: the headset needs this to work properly, so it always stays on."
                        },
                        style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                    )
                }
                // Undo is always possible, even for protected packages.
                if (app.pkg in state.applied.disabled || app.pkg in state.applied.sleeping) {
                    SecondaryButton("Restore original state", enabled = state.canChange) { vm.restoreOne(app.pkg) }
                }
            } else {
                Text("What Q2I does with this app", style = MaterialTheme.typography.titleMedium)
                OverrideControl(
                    current = state.override(app.pkg),
                    allowed = allowed,
                    enabled = state.canChange,
                    profileName = state.activeProfile?.title ?: "Stock",
                    breaks = e?.breaks.orEmpty(),
                    onSelect = { vm.setOverride(app.pkg, it) },
                )
                if (!state.canChange) {
                    Text("Changes need Q2I's system connection. See Settings.", color = Q2IColors.warning, style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (app.isUserApp) SecondaryButton("Uninstall", color = Q2IColors.danger) { uninstall(app.pkg) }
        }
    }
}

private fun AppState.matches(a: ProfileAction) = when (this) {
    AppState.NORMAL -> a == ProfileAction.KEEP
    AppState.SLEEPING -> a == ProfileAction.SLEEP
    AppState.DISABLED -> a == ProfileAction.DISABLE
}

private fun AppState.word() = when (this) {
    AppState.NORMAL -> "On"
    AppState.SLEEPING -> "In deep sleep"
    AppState.DISABLED -> "Off"
}

/** One line: what state the app is in and who decided it. */
@Composable
private fun EffectiveState(app: AppInfo, res: Resolution) {
    val color = when (res.action) {
        ProfileAction.KEEP -> Q2IColors.accent
        ProfileAction.SLEEP -> Q2IColors.sleep
        ProfileAction.DISABLE -> Q2IColors.danger
    }
    val text = if (app.state.matches(res.action)) res.describe()
    else "${app.state.word()} right now. Planned: ${res.describe().replaceFirstChar { it.lowercase() }}."
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(12.dp).background(color, CircleShape))
        Text(
            text, style = MaterialTheme.typography.titleMedium,
            color = if (res.source == Source.USER) Q2IColors.text else Q2IColors.textDim,
        )
    }
}

/**
 * Four stacked choices, sized for a controller ray. The chosen one is filled with its state
 * colour; unavailable ones stay visible with the reason, so nothing is a mystery.
 */
@Composable
fun OverrideControl(
    current: Override,
    allowed: Set<Override>,
    enabled: Boolean,
    profileName: String,
    breaks: String,
    onSelect: (Override) -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().background(Q2IColors.background, RoundedCornerShape(16.dp)).padding(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Override.entries.forEach { o ->
            val ok = o in allowed
            val caption = when (o) {
                Override.FOLLOW_PROFILE -> "Do what the $profileName profile says."
                Override.KEEP_ON -> "Always on. Profiles and suggestions leave it alone."
                Override.SLEEP ->
                    if (ok) "Can't run in the background. It still opens when you start it."
                    else "Not available: Q2I's catalog doesn't allow deep sleep for this app."
                Override.OFF ->
                    if (!ok) "Not available: Q2I's catalog doesn't allow turning this app off."
                    else if (breaks.isNotBlank()) "Switched off completely. Stops working: $breaks"
                    else "Switched off completely until you choose another option."
            }
            ChoiceRow(o.title, caption, selected = current == o, enabled = enabled && ok, color = o.color()) { onSelect(o) }
        }
    }
}

@Composable
fun ChoiceRow(title: String, caption: String, selected: Boolean, enabled: Boolean, color: Color, onClick: () -> Unit) {
    val alpha = if (enabled || selected) 1f else 0.45f
    Row(
        Modifier.fillMaxWidth().heightIn(min = 68.dp)
            .background(if (selected) color.copy(alpha = 0.16f) else Color.Transparent, RoundedCornerShape(12.dp))
            .clickable(enabled = enabled && !selected, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            Modifier.size(22.dp).background(if (selected) color else Q2IColors.surfaceHigh, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) Box(Modifier.size(8.dp).background(Q2IColors.background, CircleShape))
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = (if (selected) color else Q2IColors.text).copy(alpha = alpha))
            Text(caption, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim.copy(alpha = alpha))
        }
    }
}
