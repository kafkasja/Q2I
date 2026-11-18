package dev.q2i.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.q2i.core.MemoryPressure
import dev.q2i.core.SensorKind
import dev.q2i.core.SourceKind
import dev.q2i.core.ThermalSnapshot
import dev.q2i.core.durationText
import dev.q2i.core.formatBytes
import dev.q2i.ui.charts.BarList
import dev.q2i.ui.charts.BarPart
import dev.q2i.ui.charts.BarRow
import dev.q2i.ui.charts.BatteryLevelChart
import dev.q2i.ui.charts.ChartColors
import dev.q2i.ui.charts.ChartTable
import dev.q2i.ui.charts.StackedBar
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** Focus and hover feedback for custom clickable surfaces: a 3 dp ring when focused, a soft layer on hover. */
@Composable
fun Modifier.focusFeedback(interaction: MutableInteractionSource, shape: RoundedCornerShape = RoundedCornerShape(12.dp)): Modifier {
    val focused by interaction.collectIsFocusedAsState()
    val hovered by interaction.collectIsHoveredAsState()
    return this
        .border(if (focused) 3.dp else 0.dp, if (focused) Q2IColors.info else Color.Transparent, shape)
        .background(if (hovered || focused) Q2IColors.text.copy(alpha = 0.06f) else Color.Transparent, shape)
}

@Composable
fun HealthScreen(vm: HealthViewModel, state: HealthUiState, reconnect: () -> Unit) {
    // Live current only while this screen is visible and the app is in front.
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_RESUME -> { vm.startLive(); vm.refresh() }
                Lifecycle.Event.ON_PAUSE -> vm.stopLive()
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(obs)
        if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) { vm.startLive(); vm.refresh() }
        onDispose { owner.lifecycle.removeObserver(obs); vm.stopLive() }
    }

    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(28.dp)) {
        item {
            ScreenTitle("Health", "Battery, heat, memory and storage, measured on this headset") {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    state.busy?.let {
                        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 3.dp)
                        Text(it, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
                    }
                    SecondaryButton("Export report", enabled = !state.cardsLoading) { vm.exportReport() }
                    SecondaryButton("Refresh", enabled = state.busy == null) { vm.refresh(force = true) }
                }
            }
            if (!state.bridgeConnected && !state.cardsLoading) {
                Banner(
                    Icons.Filled.Info,
                    "Read-only: some details need the system connection. Battery, memory and history still work.",
                    Q2IColors.warning,
                ) { SecondaryButton("Reconnect", onClick = reconnect) }
            }
        }
        item { BatterySection(vm, state) }
        item { HistorySection(vm, state) }
        item { ThermalSection(state.thermal, reconnect) }
        item { MemorySection(state) }
        item { BackgroundSection(vm, state, reconnect) }
        item { StorageSection(state, reconnect) }
        item { OptimizeSection(vm, state, reconnect) }
    }
    state.cleanup?.let { CleanupDialog(it, vm) }
    state.perf?.let { PerfDialog(it, vm, state.busy) }
}

@Composable
fun SectionHeader(title: String, caption: String? = null, trailing: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            if (caption != null) Text(caption, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
        }
        trailing()
    }
}

fun sourceCaption(s: SourceKind): String = when (s) {
    SourceKind.APP -> "Read by Q2I"
    SourceKind.APP_DUMP -> "Read by Q2I from system statistics"
    SourceKind.BRIDGE -> "Read through the system connection"
}

/** A headline value. [caption] explains an unknown value. */
@Composable
fun Tile(value: String, label: String, modifier: Modifier = Modifier, caption: String? = null, badge: (@Composable () -> Unit)? = null) {
    Column(
        modifier.background(Q2IColors.surface, RoundedCornerShape(16.dp)).padding(18.dp).heightIn(min = 104.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(value, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, maxLines = 1)
        Text(label, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
        caption?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim) }
        badge?.let { Row(Modifier.padding(top = 6.dp)) { it() } }
    }
}

@Composable
private fun LoadingLine(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        Text(text, style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim)
    }
}

/** Loading / unavailable / failed in one consistent place; [ready] only for Ready. */
@Composable
private fun <T> SectionBody(s: Section<T>, loading: String, reconnect: () -> Unit, retry: (() -> Unit)? = null, ready: @Composable (T, SourceKind) -> Unit) {
    when (s) {
        Section.Loading -> LoadingLine(loading)
        is Section.Unavailable -> Banner(Icons.Filled.Info, s.reason, Q2IColors.warning) { SecondaryButton("Reconnect", onClick = reconnect) }
        is Section.Failed -> Banner(Icons.Filled.Warning, s.message, Q2IColors.danger) { retry?.let { SecondaryButton("Try again", onClick = it) } }
        is Section.Ready -> ready(s.value, s.source)
    }
}

private fun fmt1(v: Double) = String.format(Locale.US, "%.1f", v)
private fun fmt2(v: Double) = String.format(Locale.US, "%.2f", v)

fun durationShort(d: java.time.Duration): String {
    val h = d.toHours()
    val m = d.toMinutesPart()
    return when {
        h >= 48 -> "about ${d.toDays()} days"
        h > 0 -> "about $h h $m min"
        else -> "about $m min"
    }
}

@Composable
private fun BatterySection(vm: HealthViewModel, state: HealthUiState) {
    Column {
        SectionHeader("Battery", (state.battery as? Section.Ready)?.let { sourceCaption(it.source) })
        SectionBody(state.battery, "Reading the battery…", {}, retry = { vm.refresh(force = true) }) { b, _ ->
            val n = b.now
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Tile(
                    "${n.levelPct} %", if (n.charging) "Charging" else if (n.plugged) "Plugged in" else "On battery",
                    Modifier.weight(1f),
                    badge = if (n.levelPct <= 15 && !n.plugged) ({ Badge("Low", Q2IColors.danger) }) else null,
                )
                val live = state.liveCurrentMa
                Tile(
                    live?.let { "${it.roundToInt()} mA" } ?: n.currentUa?.let { "${abs(it) / 1000} mA" } ?: "—",
                    if (n.plugged) "Charging current" else "Draining now",
                    Modifier.weight(1f),
                    caption = state.liveAverageMa?.let { "5-min average ${it.roundToInt()} mA" }
                        ?: if (live == null && n.currentUa == null) "The headset doesn't report it" else "Updates every 5 seconds",
                )
                Tile(
                    b.timeLeft?.let(::durationShort) ?: "—", "Time left",
                    Modifier.weight(1f),
                    caption = when {
                        n.plugged -> "Plugged in"
                        b.timeLeft == null -> "Needs a few hours of history"
                        else -> "At your recent drain"
                    },
                )
                val idle = b.drain?.idle ?: b.drain?.overall
                Tile(
                    idle?.let { "${fmt2(it.pctPerHour)} %/h" } ?: "—",
                    if (b.drain?.idle != null) "Drain while not in use" else "Drain on battery",
                    Modifier.weight(1f),
                    caption = idle?.let { "About ${(it.pctPerHour * 24).roundToInt()} % a day" } ?: "Measuring: needs history while unplugged",
                )
                Tile(
                    b.health.healthPct?.let { "$it %" } ?: "—", "Battery health",
                    Modifier.weight(1f),
                    caption = listOfNotNull(
                        b.health.cycleCount?.let { "$it charge cycles" },
                        if (b.health.healthPct == null) "Capacity needs the system connection" else null,
                    ).joinToString(" · ").ifEmpty { null },
                )
                Tile(
                    b.controllers?.takeIf { it.isNotEmpty() }?.joinToString("  ") { "${it.side.take(1)} ${it.pct} %" } ?: "—",
                    "Controllers",
                    Modifier.weight(1f),
                    caption = if (b.controllers == null) "Needs the system connection" else if (b.controllers.isEmpty()) "Not connected" else null,
                )
            }
            b.autoSleepMs?.let {
                Text(
                    "Auto sleep: the headset sleeps ${durationText(it)} after you take it off.",
                    style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim, modifier = Modifier.padding(top = 12.dp),
                )
            }
        }
    }
}

@Composable
private fun HistorySection(vm: HealthViewModel, state: HealthUiState) {
    var table by rememberSaveable { mutableStateOf(false) }
    Panel {
        Column {
            SectionHeader("Battery history", "Level over the last ${state.historyRange.title}. Shaded: plugged in.") {
                Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HistoryRange.entries.forEach { r -> Choice(r.title, state.historyRange == r) { vm.setRange(r) } }
                    Choice(if (table) "Show chart" else "Show as table", false) { table = !table }
                }
            }
            val now = Instant.now().epochSecond
            val from = now - state.historyRange.days * 86_400
            val pts = state.history.filter { it.epochS >= from }
            when {
                pts.size < 2 -> Text(
                    "Q2I is collecting battery history. New points arrive every 15 minutes and whenever the level changes.",
                    style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                )
                table -> {
                    val f = DateTimeFormatter.ofPattern("EEE d MMM, HH:mm", Locale.ENGLISH).withZone(ZoneId.systemDefault())
                    ChartTable(
                        listOf("Time", "Level", "State", "Current"),
                        pts.takeLast(48).reversed().map { s ->
                            listOf(f.format(Instant.ofEpochSecond(s.epochS)), "${s.levelPct} %", if (s.plugged) "Plugged in" else "On battery", s.currentUa?.let { "${abs(it) / 1000} mA" } ?: "—")
                        },
                    )
                }
                else -> BatteryLevelChart(pts, from, now)
            }
        }
    }
}

/** A small selectable chip with focus/hover feedback. */
@Composable
fun Choice(text: String, selected: Boolean, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(12.dp)
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = if (selected) Q2IColors.background else Q2IColors.text,
        modifier = Modifier
            .heightIn(min = 48.dp)
            .background(if (selected) Q2IColors.info else Q2IColors.surfaceHigh, shape)
            .focusFeedback(src, shape)
            .selectable(selected, interactionSource = src, indication = null, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
    )
}

private data class ThermalStatusView(val text: String, val color: Color, val icon: ImageVector)

private fun thermalStatus(status: Int): ThermalStatusView = when {
    status < 0 -> ThermalStatusView("Unknown", Q2IColors.textDim, Icons.Filled.Info)
    status <= 1 -> ThermalStatusView(if (status == 0) "Normal" else "Warm", Q2IColors.accent, Icons.Filled.CheckCircle)
    status <= 3 -> ThermalStatusView("Slowing down to cool", Q2IColors.warning, Icons.Filled.Warning)
    else -> ThermalStatusView("Hot", Q2IColors.danger, Icons.Filled.Warning)
}

@Composable
fun StatusBadge(text: String, color: Color, icon: ImageVector) {
    Row(
        Modifier.background(color.copy(alpha = 0.15f), RoundedCornerShape(8.dp)).padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(icon, null, tint = color, modifier = Modifier.size(18.dp))
        Text(text, style = MaterialTheme.typography.labelLarge, color = color)
    }
}

@Composable
private fun ThermalSection(s: Section<ThermalSnapshot>, reconnect: () -> Unit) {
    Column {
        SectionHeader("Heat", (s as? Section.Ready)?.let { sourceCaption(it.source) }) {
            (s as? Section.Ready)?.value?.let { t -> thermalStatus(t.status).let { StatusBadge(it.text, it.color, it.icon) } }
        }
        SectionBody(s, "Reading temperatures…", reconnect) { t, _ ->
            fun temp(v: Double?) = v?.let { "${fmt1(it)} °C" } ?: "—"
            val none = t.readings.isEmpty()
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                val cap = if (none) "Needs the system connection" else null
                Tile(temp(t.max(SensorKind.CPU)), "Processor", Modifier.weight(1f), caption = cap)
                Tile(temp(t.max(SensorKind.GPU)), "Graphics", Modifier.weight(1f), caption = cap)
                Tile(temp(t.max(SensorKind.BATTERY)), "Battery", Modifier.weight(1f), caption = cap)
                Tile(temp(t.frontPanel ?: t.max(SensorKind.SKIN)), "Front of the headset", Modifier.weight(1f), caption = cap)
            }
        }
    }
}

@Composable
private fun MemorySection(state: HealthUiState) {
    val s = state.memory
    Column {
        SectionHeader("Memory", (s as? Section.Ready)?.let { sourceCaption(it.source) }) {
            (s as? Section.Ready)?.value?.memory?.pressure?.let { p ->
                when (p) {
                    MemoryPressure.OK -> StatusBadge("Plenty free", Q2IColors.accent, Icons.Filled.CheckCircle)
                    MemoryPressure.GETTING_LOW -> StatusBadge("Getting low", Q2IColors.warning, Icons.Filled.Warning)
                    MemoryPressure.LOW -> StatusBadge("Low", Q2IColors.danger, Icons.Filled.Warning)
                }
            }
        }
        SectionBody(s, "Reading memory…", {}) { m, _ ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Tile("${fmt1(m.memory.availableBytes / 1e9)} GB", "Free memory of ${fmt1(m.memory.totalBytes / 1e9)} GB", Modifier.weight(1f))
                Tile(
                    m.meta?.active?.toString() ?: "—", "Meta apps running",
                    Modifier.weight(1f),
                    caption = m.meta?.let { "${it.cached} more waiting in memory · stock: ${dev.q2i.core.STOCK_ACTIVE_META_PROCESSES}" } ?: "Needs the system connection",
                )
            }
        }
    }
}

@Composable
private fun BackgroundSection(vm: HealthViewModel, state: HealthUiState, reconnect: () -> Unit) {
    var table by rememberSaveable { mutableStateOf(false) }
    Panel {
        Column {
            SectionHeader(
                "Working in the background",
                state.backgroundHours?.let { "Since the last charge (${it.roundToInt()} h on battery), per day. Your own games are left out." },
            ) {
                if (state.background is Section.Ready) Choice(if (table) "Show chart" else "Show as table", false) { table = !table }
            }
            SectionBody(state.background, "Reading battery statistics…", reconnect, retry = { vm.refresh(force = true) }) { list, _ ->
                // Under a minute a day is noise: summarized in one line instead of empty bars.
                val shown = list.filter { it.score >= 1.0 }
                val quiet = list.size - shown.size
                if (shown.isEmpty()) {
                    Text("No app worked noticeably in the background.", style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim)
                    return@SectionBody
                }
                val rows = shown.map { o ->
                    val name = o.packages.firstOrNull()?.let { vm.labelOf(it) } ?: "uid ${o.uid}"
                    BarRow(
                        o.uid.toString(),
                        if (o.packages.size > 1) "$name and ${o.packages.size - 1} more" else name,
                        o.score,
                        "CPU ${o.cpuMinPerDay.roundToInt()} min · kept awake ${o.awakeMinPerDay.roundToInt()} min a day",
                    )
                }
                if (table) {
                    ChartTable(
                        listOf("App", "CPU min/day", "Awake min/day", "Alarms/day"),
                        shown.zip(rows).map { (o, r) -> listOf(r.label, fmt1(o.cpuMinPerDay), fmt1(o.awakeMinPerDay), fmt1(o.alarmsPerDay)) },
                    )
                } else {
                    BarList(rows, "min a day") { r ->
                        val o = shown.first { it.uid.toString() == r.id }
                        val pkg = o.sleepablePkg
                        if (pkg != null) {
                            SecondaryButton("Deep sleep", enabled = state.busy == null && state.bridgeConnected) { vm.sleep(listOf(pkg)) }
                        } else {
                            Text(o.whyNot.orEmpty(), style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim, modifier = Modifier.fillMaxWidth(0.3f))
                        }
                    }
                }
                if (quiet > 0) {
                    Text(
                        "$quiet more ${if (quiet == 1) "app" else "apps"} worked less than a minute a day.",
                        style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim, modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun StorageSection(state: HealthUiState, reconnect: () -> Unit) {
    Column {
        SectionHeader("Storage", (state.storage as? Section.Ready)?.let { sourceCaption(it.source) })
        SectionBody(state.storage, "Measuring storage…", reconnect) { st, _ ->
            val d = st.disk
            Panel {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        "${formatBytes(st.freeBytes)} free of ${formatBytes(st.totalBytes)}",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    if (d != null) {
                        val c = ChartColors.categorical
                        val known = d.appBytes + d.appDataBytes + d.appCacheBytes + d.videosBytes
                        val used = (st.totalBytes - st.freeBytes).coerceAtLeast(known)
                        StackedBar(
                            listOf(
                                BarPart("Apps", d.appBytes, c[0]),
                                BarPart("App data", d.appDataBytes, c[1]),
                                BarPart("Temporary files", d.appCacheBytes, c[2]),
                                BarPart("Videos", d.videosBytes, c[3]),
                                BarPart("Other", (used - known).coerceAtLeast(0), c[4]),
                                BarPart("Free", st.freeBytes, ChartColors.neutral),
                            ).filter { it.bytes > 0 },
                        )
                        if (st.topCaches.isNotEmpty()) {
                            Text("Largest temporary files", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp))
                            st.topCaches.forEach { (name, bytes) ->
                                Row(Modifier.fillMaxWidth()) {
                                    Text(name, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                                    Text(formatBytes(bytes), style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim)
                                }
                            }
                        }
                    } else {
                        Banner(Icons.Filled.Info, "The breakdown by apps, data and temporary files needs the system connection.", Q2IColors.warning) {
                            SecondaryButton("Reconnect", onClick = reconnect)
                        }
                    }
                }
            }
        }
    }
}
