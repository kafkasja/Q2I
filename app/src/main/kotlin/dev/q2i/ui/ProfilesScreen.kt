package dev.q2i.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.q2i.core.Change
import dev.q2i.core.ChangeKind
import dev.q2i.core.Profile
import dev.q2i.core.Risk

private val profileText = mapOf(
    Profile.MINIMAL to "Everything optional is off: Store, social, Horizon Worlds, Explore, promotions, telemetry, assistant and ads.",
    Profile.BALANCED to "Promotions, Explore, Horizon Worlds, telemetry and ads are off. Store, social, browser and TV stay on.",
    Profile.STOCK to "Nothing is changed. Choosing this undoes the changes a profile made.",
)

@Composable
fun ProfilesScreen(state: UiState, vm: MainViewModel) {
    var confirmRestore by remember { mutableStateOf(false) }
    val active = Profile.fromId(state.applied.profile)
    val plan = state.plan
    Column(Modifier.fillMaxSize()) {
        ScreenTitle("Profiles", "Pick one to see exactly what it would change. Nothing happens until you press Apply.")
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Profile.entries.forEach { p ->
                val selected = plan?.profile == p
                Card(
                    onClick = { vm.previewProfile(p) },
                    modifier = Modifier.weight(1f).heightIn(min = 150.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = if (selected) Q2IColors.surfaceHigh else Q2IColors.surface),
                    border = if (selected) BorderStroke(2.dp, Q2IColors.accent) else null,
                ) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(p.title, style = MaterialTheme.typography.titleLarge)
                            if (active == p) Badge("Active", Q2IColors.accent)
                        }
                        Text(profileText.getValue(p), style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
                    }
                }
            }
        }
        Gap()
        if (plan == null) {
            Text("Choose a profile above to preview it.", color = Q2IColors.textDim, modifier = Modifier.weight(1f))
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    if (plan.isEmpty) "${plan.profile?.title}: nothing to change." else "${plan.profile?.title}: ${plan.changes.size} changes",
                    style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f),
                )
                SecondaryButton("Cancel") { vm.dismissPlan() }
                PrimaryButton("Apply", enabled = !plan.isEmpty && state.canChange) { vm.applyPlan() }
            }
            if (!state.canChange && !plan.isEmpty) {
                Text("Applying needs Q2I's system connection. See Settings.", color = Q2IColors.warning)
            }
            LazyColumn(Modifier.weight(1f).padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(plan.changes) { ChangeRow(it) }
                if (plan.skipped.isNotEmpty()) {
                    item { Text("Left alone", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp)) }
                    items(plan.skipped) { Text("${it.label}: ${it.reason}", color = Q2IColors.textDim) }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Restore everything puts every package back exactly as it was before Q2I changed anything.",
                color = Q2IColors.textDim, modifier = Modifier.weight(1f),
            )
            SecondaryButton("Restore everything", enabled = state.canChange, color = Q2IColors.danger) { confirmRestore = true }
        }
    }
    if (confirmRestore) {
        AlertDialog(
            onDismissRequest = { confirmRestore = false },
            title = { Text("Restore everything?") },
            text = { Text("Every app Q2I turned off or put to sleep goes back to how it was.") },
            confirmButton = { TextButton({ confirmRestore = false; vm.restoreAll() }) { Text("Restore") } },
            dismissButton = { TextButton({ confirmRestore = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun ChangeRow(c: Change) {
    val (verb, color) = when (c.kind) {
        ChangeKind.DISABLE -> "Turn off" to Q2IColors.danger
        ChangeKind.SLEEP -> "Deep sleep" to Q2IColors.sleep
        ChangeKind.ENABLE -> "Turn on" to Q2IColors.accent
        ChangeKind.WAKE -> "Wake up" to Q2IColors.accent
    }
    Panel {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            AppIcon(c.pkg, 40)
            Column(Modifier.weight(1f)) {
                Text(c.label, style = MaterialTheme.typography.titleMedium)
                Text(c.reason, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
                if (c.breaks.isNotBlank() && (c.kind == ChangeKind.DISABLE || c.kind == ChangeKind.SLEEP)) {
                    Text("Stops working: ${c.breaks}", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.warning)
                }
            }
            if (c.risk >= Risk.MEDIUM) Badge("Risk: ${c.risk.name.lowercase()}", Q2IColors.warning)
            Badge(verb, color)
        }
    }
}
