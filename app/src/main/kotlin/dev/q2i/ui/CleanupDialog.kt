package dev.q2i.ui

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.q2i.core.CleanupItem
import dev.q2i.core.CleanupKind
import dev.q2i.core.OptId
import dev.q2i.core.formatBytes
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Lists every file or folder with size and date; only what the user ticks is deleted. */
@Composable
fun CleanupDialog(req: CleanupRequest, vm: HealthViewModel) {
    val chosen = req.items.filter { it.id in req.selected }
    val bytes = chosen.sumOf { it.bytes }
    AlertDialog(
        onDismissRequest = vm::dismissCleanup,
        title = { Text(if (req.id == OptId.CLEAN_LEFTOVERS) "Delete leftover folders?" else "Delete files?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Tick what to delete. Deleted ${if (req.id == OptId.CLEAN_LEFTOVERS) "folders" else "files"} can't be brought back.",
                    style = MaterialTheme.typography.bodyLarge,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Choice("Select all", false) { vm.setAllCleanupItems(true) }
                    Choice("Select none", false) { vm.setAllCleanupItems(false) }
                }
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(req.items, key = { it.id }) { item -> CleanupRow(item, item.id in req.selected) { vm.toggleCleanupItem(item.id) } }
                }
            }
        },
        confirmButton = {
            PrimaryButton(if (chosen.isEmpty()) "Delete" else "Delete ${chosen.size} (${formatBytes(bytes)})", enabled = chosen.isNotEmpty()) { vm.confirmCleanup() }
        },
        dismissButton = { SecondaryButton("Cancel") { vm.dismissCleanup() } },
        containerColor = Q2IColors.surface,
    )
}

private val dateFmt = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH).withZone(ZoneId.systemDefault())

private fun kindText(k: CleanupKind) = when (k) {
    CleanupKind.RECORDING -> "Recording"
    CleanupKind.SCREENSHOT -> "Screenshot"
    CleanupKind.DUPLICATE_APK -> "Duplicate copy"
    CleanupKind.OLD_BACKUP -> "App backup"
    CleanupKind.LEFTOVER -> "Leftover folder"
}

@Composable
private fun CleanupRow(item: CleanupItem, selected: Boolean, toggle: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(12.dp)
    Row(
        Modifier.fillMaxWidth()
            .focusFeedback(src, shape)
            .toggleable(selected, interactionSource = src, indication = null, role = Role.Checkbox, onValueChange = { toggle() })
            .heightIn(min = TouchTarget)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Checkbox(selected, onCheckedChange = null)
        Column(Modifier.weight(1f)) {
            Text(item.title, style = MaterialTheme.typography.bodyLarge)
            Text(
                listOfNotNull(kindText(item.kind), item.modifiedEpochS?.let { dateFmt.format(Instant.ofEpochSecond(it)) }).joinToString(", "),
                style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
            )
        }
        Text(formatBytes(item.bytes), style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim)
    }
}
