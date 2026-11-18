package dev.q2i.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Pages inside the Optimize tab. */
enum class OptimizePage(val title: String) { IMPROVE("Clean up & speed up"), PROFILES("Profiles"), APPS("Each app") }

/** Pages inside the Library tab. */
enum class LibraryPage(val title: String) { GAMES("Games & apps"), FILES("Files"), PLAYTIME("Play time") }

/** Settings and its two detail pages. */
enum class SettingsPage { MAIN, HEALTH, ACTIVITY }

/** The page switch at the top of a tab: one row, one focus stop per page. */
@Composable
fun SubTabs(options: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    Box(Modifier.padding(bottom = Space.l)) { Segmented(options, selected, onSelect = onSelect) }
}

/** "Back to Settings" above a sub-page. */
@Composable
fun BackRow(to: String, onBack: () -> Unit) {
    Row(Modifier.padding(bottom = Space.s), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.clickableSurface(androidx.compose.foundation.shape.RoundedCornerShape(Radius.chip), onClick = onBack)
                .padding(horizontal = Space.m, vertical = Space.s),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.s),
        ) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, null, tint = Q2IColors.action, modifier = Modifier.size(22.dp))
            Text("Back to $to", style = MaterialTheme.typography.labelLarge, color = Q2IColors.action)
        }
    }
}

/**
 * Optimize > Clean up & speed up: the unused-app cleanup first (the biggest win, and what people ask for), then
 * every measured optimization with its own button and Undo.
 */
@Composable
fun ImproveScreen(state: UiState, vm: MainViewModel, health: HealthUiState, healthVm: HealthViewModel) {
    LaunchedEffect(Unit) { healthVm.refresh() }
    val reconnect: () -> Unit = { vm.reconnect(enableWireless = true) }
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(Space.l)) {
        item {
            ScreenTitle("Optimize", "Free up space and save battery. Each change shows what it did and can be undone.") {
                val busy = state.busy ?: health.busy
                if (busy != null) {
                    CircularProgressIndicator(Modifier.size(24.dp), color = Q2IColors.action, strokeWidth = 3.dp)
                    Text(busy, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
                }
            }
            ReadOnlyNotice(state.readOnly()) { vm.reconnect(enableWireless = it) }
        }
        item { UnusedAppsPanel(state, vm) }
        item { Box(Modifier.fillMaxWidth().padding(top = Space.l)) { OptimizeSection(healthVm, health, reconnect) } }
        item { Gap(Space.xl) }
    }
    health.cleanup?.let { CleanupDialog(it, healthVm) }
    health.perf?.let { PerfDialog(it, healthVm, health.busy) }
}

/** The Optimize tab: page switch, then the page. */
@Composable
fun OptimizeTab(
    page: OptimizePage,
    onPage: (OptimizePage) -> Unit,
    content: @Composable (OptimizePage) -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        SubTabs(OptimizePage.entries.map { it.title }, page.ordinal) { onPage(OptimizePage.entries[it]) }
        Box(Modifier.weight(1f)) { content(page) }
    }
}
