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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import dev.q2i.core.STOCK_ACTIVE_META_PROCESSES
import dev.q2i.core.Severity
import dev.q2i.core.describe
import dev.q2i.core.formatBytes
import dev.q2i.core.relativeTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.Locale
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue

/** Free and total bytes of the headset's internal storage (a fact, not a promise). */
private data class Storage(val free: Long, val total: Long)

/** Where Home's links go (other tabs and pages). */
class HomeNav(
    val openProfiles: () -> Unit,
    val openOptimize: () -> Unit,
    val openHealth: () -> Unit,
    val openActivity: () -> Unit,
)

/** One entry in Home's suggestion list: a group of insights, or a measured optimization. */
private sealed interface Suggestion {
    val key: String
    data class Insights(val g: Group) : Suggestion { override val key get() = "i:" + g.key }
    data class Card(val card: dev.q2i.core.OptimizationCard) : Suggestion { override val key get() = "opt:" + card.def.id.name }
}

/** Home shows this many suggestions before "Show all". */
private const val HOME_SUGGESTIONS = 4

/**
 * Home: one sentence about what Q2I did, the key numbers, the top suggestions (each with its own button), and the
 * latest changes with Undo. Everything else lives in Optimize and Settings.
 */
@Composable
fun OverviewScreen(
    state: UiState,
    vm: MainViewModel,
    health: HealthUiState,
    healthVm: HealthViewModel,
    updates: UpdatesUiState,
    updatesVm: UpdatesViewModel,
    nav: HomeNav,
) {
    val openHealth = nav.openHealth
    val prefs = LocalUiPrefs.current
    // Battery facts and the top optimizations come from the Health data (cached for 2 minutes).
    LaunchedEffect(Unit) { healthVm.refresh() }
    val topCards = remember(health.cards) { healthVm.topCards(health.cards) }
    val reconnect: () -> Unit = { vm.reconnect(enableWireless = true) }
    val storage by produceState<Storage?>(null, state.data.loadedAt) {
        value = withContext(Dispatchers.IO) {
            runCatching { StatFs(Environment.getDataDirectory().path).let { Storage(it.availableBytes, it.totalBytes) } }.getOrNull()
        }
    }
    val insights = state.report?.insights.orEmpty().filter { it.id != "bridge" && !prefs.isDismissed(it.id) }
    val groups = remember(insights) { group(insights) }
    val suggestions = remember(groups, topCards) { groups.map { Suggestion.Insights(it) } + topCards.map { Suggestion.Card(it) } }
    var allSuggestions by rememberSaveable { mutableStateOf(false) }
    var unusedDialog by rememberSaveable { mutableStateOf(false) }
    val shownSuggestions = if (allSuggestions) suggestions else suggestions.take(HOME_SUGGESTIONS)

    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(Space.l)) {
        item {
            ScreenTitle("Home", "What Q2I did for you, and what to do next") {
                val busy = state.busy ?: health.busy
                if (busy != null) {
                    CircularProgressIndicator(Modifier.size(24.dp), color = Q2IColors.action, strokeWidth = 3.dp)
                    Text(busy, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
                }
                ConnectionChip(state.bridge)
                IconAction(Icons.Filled.Refresh, "Refresh", size = TouchTarget) { vm.reconnect(enableWireless = false) }
            }
            ReadOnlyNotice(state.readOnly()) { vm.reconnect(enableWireless = it) }
            DamagedFilesNotice(state.damagedFiles, enabled = state.busy == null) { vm.setAsideDamaged(it) }
            if (!state.usageAccess) {
                Banner(
                    Icons.Filled.Warning,
                    "Usage access is missing, so Q2I can't tell which apps you use. Run the Q2I setup on a PC once to allow it.",
                    Q2IColors.caution,
                )
            }
        }
        state.applying?.let { p -> item { ApplyingPanel(p) } }
        item { Hero(state, health, healthVm, storage, nav) }
        if (updatesBannerCase(updates) != null) item { UpdatesBanner(updates, updatesVm) }
        health.guards?.alerts?.takeIf { it.isNotEmpty() }?.let { alerts -> item { HealthAlertsPanel(alerts, openHealth) } }
        item { PowerGuardsHomePanel(standbyAbnormal = health.guards?.standby?.abnormal == true) }

        item {
            SectionHeader("Suggestions", "Each one does what it says, right here. Measured changes can be undone in Optimize.", Modifier.padding(top = Space.l)) {
                QuietButton("All optimizations", onClick = nav.openOptimize)
            }
        }
        when {
            state.loading -> item { LoadingState("Looking at your headset…") }
            suggestions.isEmpty() -> item {
                EmptyState("Nothing to suggest", "Your headset looks tidy. Q2I checks again every time you open it.", Icons.Filled.CheckCircle)
            }
            else -> {
                items(shownSuggestions, key = { it.key }) { sug ->
                    when (sug) {
                        is Suggestion.Insights -> SuggestionGroup(sug.g, state, vm) { unusedDialog = true }
                        is Suggestion.Card -> OptimizationCardRow(sug.card, healthVm, health, reconnect, compact = true, openHealth = nav.openOptimize)
                    }
                }
                if (suggestions.size > HOME_SUGGESTIONS) item {
                    QuietButton(if (allSuggestions) "Show fewer" else "Show all ${suggestions.size} suggestions") { allSuggestions = !allSuggestions }
                }
            }
        }

        item {
            SectionHeader("Recent changes", modifier = Modifier.padding(top = Space.l)) {
                if (state.log.isNotEmpty()) QuietButton("See all", onClick = nav.openActivity)
            }
        }
        val recent = state.data.recentLog.take(4)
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
    // Cards that need a choice first (files to delete, game settings) open the same dialogs as in Optimize.
    if (unusedDialog) UnusedAppsDialog(state, vm) { unusedDialog = false }
    health.cleanup?.let { CleanupDialog(it, healthVm) }
    health.perf?.let { PerfDialog(it, healthVm, health.busy) }
}

// ---- Hero: one sentence about what Q2I did, then the facts ----

@Composable
private fun Hero(state: UiState, health: HealthUiState, healthVm: HealthViewModel, storage: Storage?, nav: HomeNav) {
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
                        QuietButton(if (state.activeProfile == null) "Choose" else "Change", onClick = nav.openProfiles)
                    }
                }
                Fact("Battery", Modifier.weight(1f)) {
                    val b = battery(health)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        Text(
                            b.value,
                            style = MaterialTheme.typography.titleMedium.merge(Q2IType.numberSmall.copy(fontSize = MaterialTheme.typography.titleMedium.fontSize)),
                            maxLines = 1, modifier = Modifier.weight(1f, fill = false),
                        )
                        QuietButton("Details", onClick = nav.openHealth)
                    }
                    b.caption?.let {
                        Text(it, style = MaterialTheme.typography.bodyMedium, color = if (b.warn) Q2IColors.caution else Q2IColors.textDim, maxLines = 2)
                    }
                }
                Fact("Free storage", Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        Text(
                            storage?.let { "${formatBytes(it.free)} of ${formatBytes(it.total)}" } ?: "—",
                            style = MaterialTheme.typography.titleMedium.merge(Q2IType.numberSmall.copy(fontSize = MaterialTheme.typography.titleMedium.fontSize)),
                            maxLines = 1, modifier = Modifier.weight(1f, fill = false),
                        )
                        QuietButton("Free up", onClick = nav.openOptimize)
                    }
                }
                Fact("Meta apps in the background", Modifier.weight(1f)) {
                    // Prefer the Health count (non-cached Meta processes, comparable with a stock headset).
                    val meta = ((health.memory as? Section.Ready)?.value)?.meta
                    val n = meta?.active ?: state.report?.summary?.metaProcesses
                    Text(
                        n?.toString() ?: if (state.canWrite) "—" else "Needs Q2I's connection",
                        style = if (n != null) MaterialTheme.typography.titleMedium.merge(Q2IType.numberSmall.copy(fontSize = MaterialTheme.typography.titleMedium.fontSize))
                        else MaterialTheme.typography.bodyLarge,
                        color = if (n != null) Q2IColors.text else Q2IColors.textDim,
                        maxLines = 1,
                    )
                    if (meta != null) {
                        Text("A stock Quest 2 runs $STOCK_ACTIVE_META_PROCESSES", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim, maxLines = 1)
                    }
                }
            }
            MetaSleepAction(healthVm, health)
        }
    }
}

private data class BatteryFact(val value: String, val caption: String?, val warn: Boolean = false)

/** "78 %" with "0.30 %/h when idle · health 91 %"; heat or a low level comes first when it matters. */
private fun battery(h: HealthUiState): BatteryFact {
    val b = when (val s = h.battery) {
        is Section.Ready -> s.value
        Section.Loading -> return BatteryFact("—", "Reading the battery…")
        is Section.Unavailable -> return BatteryFact("—", s.reason)
        is Section.Failed -> return BatteryFact("—", "Couldn't read the battery")
    }
    val n = b.now
    val status = (h.thermal as? Section.Ready)?.value?.status ?: -1
    val heat = when {
        status >= 4 -> "Hot"
        status >= 2 -> "Slowing down to cool"
        else -> null
    }
    val drain = b.drain?.idle?.let { "${fmt2(it.pctPerHour)} %/h when idle" }
        ?: b.drain?.overall?.let { "${fmt2(it.pctPerHour)} %/h on battery" }
    val low = !n.plugged && n.levelPct <= 15
    val parts = listOfNotNull(
        heat,
        when {
            n.charging -> "Charging"
            n.plugged -> "Plugged in"
            low -> "Low"
            else -> null
        },
        drain ?: if (!n.plugged) "Measuring drain" else null,
        b.health.healthPct?.let { "health $it %" },
    )
    return BatteryFact("${n.levelPct} %", parts.joinToString(" · ").ifEmpty { null }, warn = heat != null || low)
}

private fun fmt2(v: Double) = String.format(Locale.US, "%.2f", v)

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
private fun SuggestionGroup(g: Group, state: UiState, vm: MainViewModel, chooseUnused: () -> Unit) {
    val prefs = LocalUiPrefs.current
    when (g.kind) {
        Kind.WARNING, Kind.OTHER -> Panel(accent = if (g.kind == Kind.WARNING) Q2IColors.caution else null) {
            InsightRow(g.items.first(), state, vm, big = true)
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
                            "Your games and apps, not Meta's. Pick which to uninstall; you can reinstall from your library.",
                            style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                        )
                    }
                    QuietButton("Not now") { g.items.forEach { prefs.dismiss(it.id) } }
                    PrimaryButton("Choose apps to uninstall", enabled = state.idle, onClick = chooseUnused)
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
                            InsightRow(i, state, vm, big = false)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InsightRow(i: Insight, state: UiState, vm: MainViewModel, big: Boolean) {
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
                ActionKind.UNINSTALL -> SecondaryButton(a.label, enabled = state.idle) { vm.perform(a) }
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
