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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.q2i.core.LogEntry
import dev.q2i.core.describe
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val dayFormat = DateTimeFormatter.ofPattern("EEEE d MMMM yyyy")
private val timeFormat = DateTimeFormatter.ofPattern("HH:mm")

private fun LogEntry.local() = runCatching { Instant.parse(t).atZone(ZoneId.systemDefault()) }.getOrNull()

/** Plain-text export for bug reports: one line per entry, newest last. */
fun exportText(log: List<LogEntry>, label: (String) -> String): String = buildString {
    appendLine("Q2I activity log")
    log.forEach { e ->
        append(e.t).append("  ").append(e.kind).append("  ").append(e.by).append("  ")
        append(if (e.ok) "ok" else "FAILED").append("  ").append(describe(e, label))
        e.pkg?.let { append("  [").append(it).append("]") }
        appendLine()
    }
}

@Composable
fun ActivityScreen(state: UiState, vm: MainViewModel, share: (List<LogEntry>, (String) -> String) -> Unit) {
    val byDay: Map<LocalDate?, List<LogEntry>> = state.log.asReversed().groupBy { it.local()?.toLocalDate() }
    Column(Modifier.fillMaxSize()) {
        ScreenTitle("Activity", "Everything Q2I did, newest first") {
            SecondaryButton("Export", enabled = state.log.isNotEmpty()) { share(state.log, state::label) }
        }
        if (state.log.isEmpty()) Text("Nothing yet.", color = Q2IColors.textDim)
        LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            byDay.forEach { (day, entries) ->
                item {
                    Text(
                        day?.format(dayFormat) ?: "Unknown date",
                        style = MaterialTheme.typography.titleMedium, color = Q2IColors.accent,
                        modifier = Modifier.padding(top = 16.dp, bottom = 4.dp),
                    )
                }
                items(entries) { e ->
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Text(e.local()?.format(timeFormat) ?: "", color = Q2IColors.textDim, modifier = Modifier.width(56.dp))
                        Text(describe(e, state::label), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f),
                            color = if (e.ok) Q2IColors.text else Q2IColors.danger)
                        Badge(byText(e), Q2IColors.textDim)
                    }
                }
            }
        }
    }
}

private fun byText(e: LogEntry) = when (e.by.name) {
    "user" -> "You"
    "profile" -> "Profile"
    "boot" -> "After restart"
    "drift" -> "Drift check"
    else -> "Restore"
}
