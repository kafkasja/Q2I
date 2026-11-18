package dev.q2i.ui

import android.os.Environment
import android.os.StatFs
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.q2i.core.ActionKind
import dev.q2i.core.AppState
import dev.q2i.core.Insight
import dev.q2i.core.LogEntry
import dev.q2i.core.Severity
import dev.q2i.core.describe
import dev.q2i.core.formatBytes
import dev.q2i.core.relativeTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue

/** Free and total bytes of the headset's internal storage (a fact, not a promise). */
private data class Storage(val free: Long, val total: Long)

@Composable
fun OverviewScreen(
    state: UiState,
    vm: MainViewModel,
    uninstall: (String) -> Unit,
    openProfiles: () -> Unit,
    openUnusedApps: () -> Unit,
    openActivity: () -> Unit,
) {
    val prefs = LocalUiPrefs.current
    val storage by produceState<Storage?>(null, state.data.loadedAt) {
        value = withContext(Dispatchers.IO) {
            runCatching { StatFs(Environment.getDataDirectory().path).let { Storage(it.availableBytes, it.totalBytes) } }.getOrNull()
        }
    }
    val insights = state.report?.insights.orEmpty().filter { it.id != "bridge" && !prefs.isDismissed(it.id) }
    val groups = remember(insights) { group(insights) }

    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(Space.l)) {
        item {
            ScreenTitle("Overview", "What Q2I did for you, and what it suggests next") {
                if (state.busy != null) {
                    CircularProgressIndicator(Modifier.size(24.dp), color = Q2IColors.action, strokeWidth = 3.dp)
                    Text(state.busy, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
                }
                ConnectionChip(state.bridge)
                IconButton(onClick = { vm.reconnect(enableWireless = false) }, modifier = Modifier.size(TouchTarget)) {
                    Icon(Icons.Filled.Refresh, "Refresh", tint = Q2IColors.text)
                }
            }
            ReadOnlyNotice(state.readOnly()) { vm.reconnect(enableWireless = it) }
            if (!state.usageAccess) {
                Banner(
                    Icons.Filled.Warning,
                    "Usage access is missing, so Q2I can't tell which apps you use. Run q2i-setup on a PC once to allow it.",
                    Q2IColors.caution,
                )
            }
        }
        item { Hero(state, storage, openProfiles) }

        item { SectionHeader("Suggestions", modifier = Modifier.padding(top = Space.l)) }
        when {
            state.loading -> item { LoadingState("Looking at your headset…") }
            groups.isEmpty() -> item {
                EmptyState("Nothing to suggest", "Your headset looks tidy. Q2I checks again every time you open it.", Icons.Filled.CheckCircle)
            }
            else -> items(groups, key = { it.key }) { g -> SuggestionGroup(g, state, vm, uninstall, openUnusedApps) }
        }

        item {
            SectionHeader("Recent changes", modifier = Modifier.padding(top = Space.l)) {
                if (state.log.isNotEmpty()) QuietButton("See all in Activity", onClick = openActivity)
            }
        }
        val recent = state.data.recentLog.take(6)
        when {
            state.loading -> Unit
            recent.isEmpty() -> item {
                EmptyState("Q2I hasn't changed anything yet", "Changes you make appear here, each with Undo.")
            }
            else -> item {
                Panel(padding = Space.s) {
                    Column {
                        recent.forEach { RecentRow(it, state, vm, state.data.loadedAt) }
                    }
                }
            }
        }
        item { Gap(Space.xl) }
    }
}

// ---- Hero: one sentence about what Q2I did, then the facts ----

@Composable
private fun Hero(state: UiState, storage: Storage?, openProfiles: () -> Unit) {
    val byPkg = state.data.byPkg
    // Only what Q2I did and is still in place; stock-disabled packages don't count.
    val off = state.applied.disabled.count { byPkg[it]?.state == AppState.DISABLED }
    val asleep = state.applied.sleeping.count { byPkg[it]?.state == AppState.SLEEPING }
    Panel(padding = Space.xxl) {
        Column(verticalArrangement = Arrangement.spacedBy(Space.l)) {
            Text("What Q2I did for you", style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim)
            if (state.loading) {
                LoadingState("Reading your headset…")
            } else if (off == 0 && asleep == 0) {
                Text("Nothing yet. Your headset runs as Meta set it up.", style = MaterialTheme.typography.displaySmall)
            } else {
                Text(
                    buildAnnotatedString {
                        if (off > 0) {
                            withStyle(SpanStyle(color = Q2IColors.stateOff)) { append("$off") }
                            append(if (off == 1) " app turned off" else " apps turned off")
                        }
                        if (off > 0 && asleep > 0) append(", ")
                        if (asleep > 0) {
                            withStyle(SpanStyle(color = Q2IColors.stateSleep)) { append("$asleep") }
                            append(if (off > 0) " in deep sleep" else if (asleep == 1) " app in deep sleep" else " apps in deep sleep")
                        }
                    },
                    style = MaterialTheme.typography.displaySmall.merge(Q2IType.number.copy(fontSize = MaterialTheme.typography.displaySmall.fontSize)),
                )
            }
            HorizontalDivider(color = Q2IColors.outline)
            Row(horizontalArrangement = Arrangement.spacedBy(Space.xxl), verticalAlignment = Alignment.Top) {
                Fact("Profile", Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        Text(
                            state.activeProfile?.title ?: "Stock (no profile yet)",
                            style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        QuietButton(if (state.activeProfile == null) "Choose" else "Change", onClick = openProfiles)
                    }
                }
                Fact("Free storage", Modifier.weight(1f)) {
                    Text(
                        storage?.let { "${formatBytes(it.free)} of ${formatBytes(it.total)}" } ?: "—",
                        style = MaterialTheme.typography.titleMedium.merge(Q2IType.numberSmall.copy(fontSize = MaterialTheme.typography.titleMedium.fontSize)),
                        maxLines = 1,
                    )
                }
                Fact("Meta apps running in the background", Modifier.weight(1f)) {
                    val n = state.report?.summary?.metaProcesses
                    Text(
                        n?.toString() ?: if (state.canWrite) "—" else "Needs the system connection",
                        style = if (n != null) MaterialTheme.typography.titleMedium.merge(Q2IType.numberSmall.copy(fontSize = MaterialTheme.typography.titleMedium.fontSize))
                        else MaterialTheme.typography.bodyLarge,
                        color = if (n != null) Q2IColors.text else Q2IColors.textDim,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun Fact(label: String, modifier: Modifier, value: @Composable () -> Unit) {
    Column(modifier.heightIn(min = TouchTarget), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
        value()
    }
}

// ---- Suggestions, grouped by kind ----

private enum class Kind { WARNING, UNUSED, BACKGROUND, OTHER }

private data class Group(val key: String, val kind: Kind, val items: List<Insight>)

private fun kindOf(i: Insight): Kind = when {
    i.severity == Severity.WARNING -> Kind.WARNING
    i.id.startsWith("unused:") -> Kind.UNUSED
    i.id.startsWith("meta-bg:") || i.id.startsWith("sleep-unused:") -> Kind.BACKGROUND
    else -> Kind.OTHER
}

/** Warnings first and one card each; similar suggestions share one card with a count. */
private fun group(insights: List<Insight>): List<Group> {
    val byKind = insights.groupBy(::kindOf)
    val out = mutableListOf<Group>()
    byKind[Kind.WARNING].orEmpty().forEach { out += Group(it.id, Kind.WARNING, listOf(it)) }
    byKind[Kind.UNUSED]?.let { out += Group("unused", Kind.UNUSED, it) }
    byKind[Kind.BACKGROUND]?.let { out += if (it.size == 1) Group(it[0].id, Kind.OTHER, it) else Group("background", Kind.BACKGROUND, it) }
    byKind[Kind.OTHER].orEmpty().forEach { out += Group(it.id, Kind.OTHER, listOf(it)) }
    return out
}

@Composable
private fun SuggestionGroup(g: Group, state: UiState, vm: MainViewModel, uninstall: (String) -> Unit, openUnusedApps: () -> Unit) {
    val prefs = LocalUiPrefs.current
    when (g.kind) {
        Kind.WARNING, Kind.OTHER -> Panel(accent = if (g.kind == Kind.WARNING) Q2IColors.caution else null) {
            InsightRow(g.items.first(), state, vm, uninstall, big = true)
        }
        Kind.UNUSED -> {
            val bytes = g.items.sumOf { i -> i.pkg?.let { state.data.byPkg[it]?.totalBytes } ?: 0L }
            val n = g.items.size
            Panel {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.l)) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "${if (n == 1) "1 app" else "$n apps"} you haven't opened in 30+ days ${if (n == 1) "uses" else "use"} ${formatBytes(bytes)}",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            "Your games and apps, not Meta's. Uninstalling is up to you; you can reinstall from your library.",
                            style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                        )
                    }
                    QuietButton("Not now") { g.items.forEach { prefs.dismiss(it.id) } }
                    PrimaryButton("Review", onClick = openUnusedApps)
                }
            }
        }
        Kind.BACKGROUND -> {
            var open by rememberSaveable(g.key) { mutableStateOf(false) }
            val shown = if (open) g.items else g.items.take(2)
            Panel {
                Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("${g.items.size} apps run in the background", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "Deep sleep stops that. They still open normally when you start them.",
                                style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                            )
                        }
                        if (g.items.size > 2) QuietButton(if (open) "Show fewer" else "Show all ${g.items.size}") { open = !open }
                    }
                    shown.forEach { i ->
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.row)).background(Q2IColors.bg).padding(Space.l)) {
                            InsightRow(i, state, vm, uninstall, big = false)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InsightRow(i: Insight, state: UiState, vm: MainViewModel, uninstall: (String) -> Unit, big: Boolean) {
    val prefs = LocalUiPrefs.current
    var more by rememberSaveable(i.id) { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.l)) {
        i.pkg?.let { AppIcon(it, if (big) 48.dp else 40.dp) }
        Column(Modifier.weight(1f)) {
            Text(i.title, style = MaterialTheme.typography.titleMedium)
            val body = plain(i.body)
            Text(
                body, style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                maxLines = if (more) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis,
            )
            if (body.length > 140) QuietButton(if (more) "Less" else "More", modifier = Modifier.heightIn(min = SmallTarget)) { more = !more }
        }
        if (i.severity != Severity.WARNING) QuietButton("Not now", color = Q2IColors.textDim) { prefs.dismiss(i.id) }
        i.secondary?.let { a -> SecondaryButton(a.label, enabled = state.canWrite && state.idle) { vm.perform(a) } }
        i.action?.let { a ->
            when (a.kind) {
                ActionKind.UNINSTALL -> SecondaryButton(a.label) { a.pkg?.let(uninstall) }
                ActionKind.RECONNECT_BRIDGE -> PrimaryButton(a.label) { vm.perform(a) }
                else -> PrimaryButton(a.label, enabled = state.canWrite && state.idle) { vm.perform(a) }
            }
        }
    }
}

@Composable
private fun RecentRow(e: LogEntry, state: UiState, vm: MainViewModel, now: Instant) {
    val ago = runCatching { relativeTime(Instant.parse(e.t), now) }.getOrDefault("")
    Row(
        Modifier.fillMaxWidth().heightIn(min = TouchTarget).padding(horizontal = Space.l, vertical = Space.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.m),
    ) {
        e.pkg?.let { AppIcon(it, 36.dp) } ?: StateDot(if (e.ok) Q2IColors.textDim else Q2IColors.caution)
        Text(
            plain(describe(e, state::label)),
            style = MaterialTheme.typography.bodyLarge,
            color = if (e.ok) Q2IColors.text else Q2IColors.caution,
            modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
        Text(ago, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim, maxLines = 1)
        if (vm.canUndo(e, state.applied)) {
            QuietButton("Undo", enabled = state.canWrite && state.idle) { vm.undo(e) }
        }
    }
}
