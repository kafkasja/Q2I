package dev.q2i.ui

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import dev.q2i.core.EffectState
import dev.q2i.core.Metric
import dev.q2i.core.OptId
import dev.q2i.core.OptStatus
import dev.q2i.core.OptimizationCard
import dev.q2i.core.Risk
import dev.q2i.ui.charts.BeforeAfterBars
import androidx.compose.ui.unit.dp

@Composable
fun OptimizeSection(vm: HealthViewModel, state: HealthUiState, reconnect: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        SectionHeader("Optimize", "Each change shows its measured effect. Nothing changes without your OK.")
        if (state.cardsLoading) {
            Text("Checking what can be improved…", style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim)
        }
        state.cards.forEach { card -> OptimizationCardRow(card, vm, state, reconnect) }
        ExperimentalSwitch(state.showExperimental) { vm.setShowExperimental(it) }
    }
}

private fun statusBadge(s: OptStatus): Triple<String, Color, androidx.compose.ui.graphics.vector.ImageVector>? = when (s) {
    OptStatus.AVAILABLE -> null
    OptStatus.APPLIED -> Triple("Done", Q2IColors.accent, Icons.Filled.CheckCircle)
    OptStatus.MEASURING -> Triple("Measuring", Q2IColors.info, Icons.Filled.Info)
    OptStatus.NOT_NEEDED -> Triple("Nothing to do", Q2IColors.textDim, Icons.Filled.CheckCircle)
    OptStatus.NEEDS_BRIDGE -> Triple("Needs the system connection", Q2IColors.warning, Icons.Filled.Info)
    OptStatus.NEEDS_PERMISSION -> Triple("Needs file access", Q2IColors.warning, Icons.Filled.Info)
    OptStatus.UNKNOWN -> Triple("Not checked", Q2IColors.textDim, Icons.Filled.Info)
}

/** One optimization. [compact] = the Overview variant: headline, one-line body, primary button, link to Health. */
@Composable
fun OptimizationCardRow(
    card: OptimizationCard,
    vm: HealthViewModel,
    state: HealthUiState,
    reconnect: () -> Unit,
    compact: Boolean = false,
    openHealth: (() -> Unit)? = null,
) {
    val accent = when {
        card.def.id == OptId.PROXIMITY_WARNING -> Q2IColors.warning
        card.status == OptStatus.AVAILABLE -> Q2IColors.info
        else -> null
    }
    val idle = state.busy == null
    Panel(accent = accent) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(card.headline, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                if (card.def.experimental) Badge("Experimental", Q2IColors.sleep)
                if (card.def.risk == Risk.MEDIUM) Badge("Medium risk", Q2IColors.warning)
                statusBadge(card.status)?.let { (t, c, i) -> StatusBadge(t, c, i) }
            }
            val body = if (card.def.id == OptId.CLEAN_LEFTOVERS && card.status == OptStatus.UNKNOWN && state.bridgeConnected) {
                "Q2I can measure the folders of apps you removed. This takes up to 2 minutes."
            } else card.body
            Text(
                body, style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                maxLines = if (compact) 1 else Int.MAX_VALUE,
            )
            if (!compact) {
                card.estimate?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.text) }
                card.effect?.let { e ->
                    Text(e.text, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.text)
                    val b = e.before
                    val a = e.after
                    if (e.state == EffectState.READY && b != null && a != null && e.metric != Metric.FREED_BYTES) {
                        BeforeAfterBars(b, a, e.unit, lowerIsBetter = e.metric != Metric.ASLEEP_SHARE, modifier = Modifier.padding(top = 4.dp))
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                val needsBridge = card.status == OptStatus.NEEDS_BRIDGE
                card.primaryLabel?.let { label ->
                    val enabled = idle && !needsBridge && card.status != OptStatus.NEEDS_PERMISSION &&
                        (!card.def.needsBridge || state.bridgeConnected)
                    PrimaryButton(label, enabled = enabled) { vm.applyCard(card) }
                }
                if (!compact) {
                    card.undoLabel?.let { SecondaryButton(it, enabled = idle && (!card.def.needsBridge || state.bridgeConnected)) { vm.undoCard(card) } }
                    if (card.def.id == OptId.CLEAN_LEFTOVERS && card.items.isEmpty() && state.bridgeConnected) {
                        SecondaryButton("Look for leftovers", enabled = idle) { vm.scanLeftovers() }
                    }
                    if (card.def.id == OptId.CLEAN_FILES && state.fileAccess) {
                        SecondaryButton("Find duplicate APKs", enabled = idle) { vm.findDuplicates() }
                    }
                    if (needsBridge) SecondaryButton("Reconnect", onClick = reconnect)
                }
                if (compact && openHealth != null) SecondaryButton("More in Health", onClick = openHealth)
            }
        }
    }
}

@Composable
private fun ExperimentalSwitch(on: Boolean, set: (Boolean) -> Unit) {
    val src = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(12.dp)
    Row(
        Modifier.fillMaxWidth()
            .focusFeedback(src, shape)
            .toggleable(on, interactionSource = src, indication = null, role = Role.Switch, onValueChange = set)
            .heightIn(min = TouchTarget)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("Show experimental optimizations", style = MaterialTheme.typography.bodyLarge)
            Text("Changes that are not fully tested on Quest 2 yet. Each one can be undone.", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
        }
        Switch(on, onCheckedChange = null)
    }
}
