package dev.q2i.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.q2i.bridge.BridgeState
import dev.q2i.core.ActionKind
import dev.q2i.core.Insight
import dev.q2i.core.LogEntry
import dev.q2i.core.Severity
import dev.q2i.core.describe
import dev.q2i.core.formatBytes
import dev.q2i.core.relativeTime
import java.time.Instant

@Composable
fun OverviewScreen(state: UiState, vm: MainViewModel, uninstall: (String) -> Unit) {
    val report = state.report
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            ScreenTitle("Overview", "Everything Q2I has done, and what it suggests next") {
                if (state.busy != null) CircularProgressIndicator(Modifier.heightIn(max = 32.dp))
                IconButton(onClick = { vm.reconnect(enableWireless = false) }, modifier = Modifier.heightIn(min = TouchTarget)) {
                    Icon(Icons.Filled.Refresh, "Refresh")
                }
            }
        }
        item { StatusHeader(state) }
        if (!state.usageAccess) item {
            Banner(Icons.Filled.Warning, "Usage access is missing, so Q2I can't tell which apps you use. Run the setup on a PC to grant it.", Q2IColors.warning)
        }
        if (!state.catalogFound) item {
            Banner(Icons.Filled.Info, "This OS build (${state.osBuild}) isn't in Q2I's catalog yet. Q2I shows information only and won't change anything.", Q2IColors.info)
        }

        item { SectionTitle("Suggestions") }
        val insights = report?.insights.orEmpty()
        if (state.loading) item { Text("Looking at your headset…", color = Q2IColors.textDim) }
        else if (insights.isEmpty()) item { Text("Nothing to suggest. Your headset looks tidy.", color = Q2IColors.textDim) }
        items(insights, key = { it.id }) { InsightCard(it, state, vm, uninstall) }

        item { SectionTitle("Recent changes") }
        val recent = state.log.asReversed().take(8)
        if (recent.isEmpty()) item { Text("Q2I hasn't changed anything yet.", color = Q2IColors.textDim) }
        items(recent) { RecentRow(it, state, vm) }
    }
}

@Composable
private fun StatusHeader(state: UiState) {
    val s = state.report?.summary
    val (bridge, bridgeColor) = bridgeText(state.bridge)
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Stat(if (state.bridge is BridgeState.Connected) "Connected" else "Read-only", "System connection", Modifier.weight(1f), bridgeColor)
            Stat(state.activeProfile?.title ?: "None", "Profile", Modifier.weight(1f))
            Stat("${s?.disabled ?: 0}", "Turned off", Modifier.weight(1f), Q2IColors.danger)
            Stat("${s?.sleeping ?: 0}", "In deep sleep", Modifier.weight(1f), Q2IColors.sleep)
            Stat(s?.let { formatBytes(it.reclaimableBytes) } ?: "-", "Could be freed", Modifier.weight(1f))
            Stat(
                s?.metaProcesses?.toString() ?: "-",
                "Meta processes (was ${s?.baselineMetaProcesses ?: 27})",
                Modifier.weight(1f),
                if ((s?.metaProcesses ?: Int.MAX_VALUE) < (s?.baselineMetaProcesses ?: 0)) Q2IColors.accent else Q2IColors.text,
            )
        }
        if (state.bridge !is BridgeState.Connected) Text(bridge, color = bridgeColor, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun SectionTitle(text: String) =
    Text(text, style = MaterialTheme.typography.titleLarge, modifier = Modifier.fillMaxWidth().padding(top = 12.dp))

@Composable
private fun InsightCard(i: Insight, state: UiState, vm: MainViewModel, uninstall: (String) -> Unit) {
    val color = when (i.severity) {
        Severity.WARNING -> Q2IColors.warning
        Severity.SUGGESTION -> Q2IColors.accent
        Severity.INFO -> Q2IColors.info
    }
    Panel(accent = color) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            i.pkg?.let { AppIcon(it) }
            Column(Modifier.weight(1f)) {
                Text(i.title, style = MaterialTheme.typography.titleMedium)
                Text(i.body, style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim)
            }
            i.secondary?.let { a ->
                SecondaryButton(a.label, enabled = state.canChange) { vm.perform(a) }
            }
            i.action?.let { a ->
                val needsBridge = a.kind != ActionKind.UNINSTALL && a.kind != ActionKind.RECONNECT_BRIDGE
                PrimaryButton(a.label, enabled = !needsBridge || state.canChange) {
                    if (a.kind == ActionKind.UNINSTALL) a.pkg?.let(uninstall) else vm.perform(a)
                }
            }
        }
    }
}

@Composable
private fun RecentRow(e: LogEntry, state: UiState, vm: MainViewModel) {
    val now = Instant.now()
    val ago = runCatching { relativeTime(Instant.parse(e.t), now) }.getOrDefault(e.t)
    Row(
        Modifier.fillMaxWidth().heightIn(min = TouchTarget),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        e.pkg?.let { AppIcon(it, 36) }
        Text(
            "${describe(e, state::label)} · $ago",
            style = MaterialTheme.typography.bodyLarge,
            color = if (e.ok) Q2IColors.text else Q2IColors.danger,
            modifier = Modifier.weight(1f),
        )
        if (vm.canUndo(e, state.applied)) {
            TextButton(onClick = { vm.undo(e) }, enabled = state.canChange, modifier = Modifier.heightIn(min = TouchTarget)) { Text("Undo") }
        }
    }
}
