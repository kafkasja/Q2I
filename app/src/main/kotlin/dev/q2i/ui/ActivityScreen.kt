package dev.q2i.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.q2i.core.LogBy
import dev.q2i.core.LogEntry
import dev.q2i.core.LogKind
import dev.q2i.core.describe
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue

private val dayFormat = DateTimeFormatter.ofPattern("EEEE d MMMM yyyy", Locale.ENGLISH)
private val timeFormat = DateTimeFormatter.ofPattern("HH:mm")

private fun LogEntry.local() = runCatching { Instant.parse(t).atZone(ZoneId.systemDefault()) }.getOrNull()

/** Plain-text export for bug reports: one line per entry, newest last. Keeps the technical detail. */
fun exportText(log: List<LogEntry>, label: (String) -> String): String = buildString {
    appendLine("Q2I activity log")
    log.forEach { e ->
        append(e.t).append("  ").append(e.kind).append("  ").append(e.by).append("  ")
        append(if (e.ok) "ok" else "FAILED").append("  ").append(describe(e, label))
        e.pkg?.let { append("  [").append(it).append("]") }
        appendLine()
    }
}

private fun LogEntry.isProblem() = !ok || kind == LogKind.error || kind == LogKind.drift

@Composable
fun ActivityScreen(state: UiState, vm: MainViewModel, share: (List<LogEntry>, (String) -> String) -> Unit) {
    var onlyProblems by rememberSaveable { mutableStateOf(false) }
    val data = state.data
    val label: (String) -> String = data::label
    val byDay: List<LogDay> = remember(data.logByDay, onlyProblems) {
        if (!onlyProblems) data.logByDay
        else data.logByDay.map { LogDay(it.day, it.entries.filter { e -> e.isProblem() }) }.filter { it.entries.isNotEmpty() }
    }
    Column(Modifier.fillMaxSize()) {
        ScreenTitle("Activity", "Everything Q2I did, newest first") {
            SecondaryButton("Export", enabled = state.log.isNotEmpty()) { share(state.log, label) }
        }
        Row(Modifier.selectableGroup().padding(bottom = Space.m), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            Choice("Everything", !onlyProblems) { onlyProblems = false }
            Choice("Only problems", onlyProblems) { onlyProblems = true }
        }
        when {
            state.loading -> LoadingState("Reading the activity log…")
            state.log.isEmpty() -> EmptyState(
                "Q2I hasn't changed anything yet",
                "Changes you make appear here, with Undo. Apply a profile or choose an app in Optimize.",
            )
            byDay.isEmpty() -> EmptyState("No problems", "Every change Q2I made worked.", Icons.Filled.CheckCircle)
            else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                byDay.forEach { (day, entries) ->
                    item(key = "day:$day") {
                        Column(Modifier.padding(top = Space.xl, bottom = Space.xs)) {
                            Text(day?.format(dayFormat) ?: "Unknown date", style = MaterialTheme.typography.titleMedium)
                            HorizontalDivider(Modifier.padding(top = Space.s), color = Q2IColors.outline)
                        }
                    }
                    items(entries) { e -> LogRow(e, state, vm, label) }
                }
                item { Gap(Space.xl) }
            }
        }
    }
}

@Composable
private fun LogRow(e: LogEntry, state: UiState, vm: MainViewModel, label: (String) -> String) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = TouchTarget),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.l),
    ) {
        Text(e.local()?.format(timeFormat) ?: "", style = Q2IType.numberSmall, color = Q2IColors.textDim, modifier = Modifier.width(56.dp))
        e.pkg?.let { AppIcon(it, 32.dp) }
        Text(
            plain(describe(e, label)), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f),
            color = if (e.isProblem()) Q2IColors.caution else Q2IColors.text,
        )
        Badge(byText(e.by), Q2IColors.textDim, outlined = true)
        if (vm.canUndo(e, state.applied)) QuietButton("Undo", enabled = state.canWrite && state.idle) { vm.undo(e) }
    }
}

private fun byText(by: LogBy) = when (by) {
    LogBy.user -> "You"
    LogBy.profile -> "Profile"
    LogBy.boot -> "After restart"
    LogBy.drift -> "Checked after update"
    LogBy.restore -> "Restore"
    LogBy.auto -> "Automatic"
}
