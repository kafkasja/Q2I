package dev.q2i.ui

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import android.os.Environment
import android.os.StatFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.q2i.core.DrainAnalyzer
import dev.q2i.core.MemoryPressure
import dev.q2i.core.Playtime
import dev.q2i.core.STOCK_ACTIVE_META_PROCESSES
import dev.q2i.core.SensorKind
import dev.q2i.core.formatBytes
import java.time.Duration
import java.util.Locale
import kotlin.math.roundToInt

/** Where the at-a-glance tiles lead. */
class GlanceNav(
    val openHealth: () -> Unit,
    val openStorage: () -> Unit,
    val openPlaytime: () -> Unit,
    val openSettings: () -> Unit,
)

/**
 * Home's first section: the headset's state in two rows of tiles (battery, controllers, storage, memory, heat, Wi-Fi,
 * play time, system). Every tile opens the page with the full details. Values come from the Health read Home already
 * starts, the play-time history and Android itself; a value that needs Q2I's connection says so instead of guessing.
 */
@Composable
fun GlanceGrid(
    state: UiState,
    health: HealthUiState,
    updates: UpdatesUiState,
    nav: GlanceNav,
    play: PlaytimeUiState,
) {
    // Android's own free/total, read off the main thread: shown while the Health storage read isn't ready.
    val disk by produceState<Pair<Long, Long>?>(null, state.data.loadedAt) {
        value = withContext(Dispatchers.IO) {
            runCatching { StatFs(Environment.getDataDirectory().path).let { it.availableBytes to it.totalBytes } }.getOrNull()
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(Space.l)) {
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(Space.l)) {
            BatteryTile(health, Modifier.weight(1f), nav.openHealth)
            ControllersTile(health, Modifier.weight(1f), nav.openHealth)
            StorageTile(health, disk, Modifier.weight(1f), nav.openStorage)
            MemoryTile(state, health, Modifier.weight(1f), nav.openHealth)
        }
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(Space.l)) {
            HeatTile(health, Modifier.weight(1f), nav.openHealth)
            WifiTile(health, Modifier.weight(1f), nav.openHealth)
            PlayTile(play, Modifier.weight(1f), nav.openPlaytime)
            SystemTile(state, updates, Modifier.weight(1f), nav.openSettings)
        }
    }
}

/** One fact: label on top, a big value, then up to three short detail lines. [fill] draws a level bar (0..1). */
@Composable
private fun GlanceTile(
    label: String,
    value: String,
    modifier: Modifier,
    lines: List<String> = emptyList(),
    valueColor: Color = Q2IColors.text,
    fill: Float? = null,
    fillColor: Color = Q2IColors.action,
    warn: String? = null,
    onClick: () -> Unit,
) {
    Column(
        modifier
            .fillMaxHeight()
            .clickableSurface(RoundedCornerShape(Radius.panel), Q2IColors.surface, onClick = onClick)
            .padding(horizontal = Space.l + 2.dp, vertical = Space.l)
            .heightIn(min = 150.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(value, style = Q2IType.number, color = valueColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
        fill?.let { f ->
            Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(Q2IColors.outline)) {
                Box(Modifier.fillMaxWidth(f.coerceIn(0f, 1f)).height(6.dp).clip(RoundedCornerShape(3.dp)).background(fillColor))
            }
        }
        warn?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.caution, maxLines = 2) }
        lines.forEach { Text(it, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim, maxLines = 2, overflow = TextOverflow.Ellipsis) }
    }
}

/** A section that isn't ready: the value is a dash, and the line says why. */
private fun <T> Section<T>.why(): String? = when (this) {
    Section.Loading -> "Reading…"
    is Section.Unavailable -> reason
    is Section.Failed -> "Couldn't read it"
    is Section.Ready -> null
}

private fun fmt1(v: Double) = String.format(Locale.US, "%.1f", v)
private fun fmt2(v: Double) = String.format(Locale.US, "%.2f", v)

@Composable
private fun BatteryTile(h: HealthUiState, modifier: Modifier, onClick: () -> Unit) {
    val s = h.battery
    val b = (s as? Section.Ready)?.value
    if (b == null) {
        GlanceTile("Headset battery", "—", modifier, listOfNotNull(s.why()), onClick = onClick)
        return
    }
    val n = b.now
    val low = !n.plugged && n.levelPct <= 15
    val time = when {
        n.plugged && n.levelPct >= 100 -> "Full"
        n.plugged -> b.chargeTimeMs?.let { "Full in ${durationShort(Duration.ofMillis(it))}" } ?: if (n.charging) "Charging" else "Plugged in"
        else -> (b.timeLeft ?: DrainAnalyzer.quickTimeLeft(n.levelPct, n.chargeCounterUah, b.capacityMah, null))
            ?.let { "${durationShort(it).replaceFirstChar(Char::uppercase)} left" } ?: "On battery"
    }
    val drain = (b.drain?.idle ?: b.drain?.overall)?.let { "Drain ${fmt2(it.pctPerHour)} %/h${if (b.drain?.idle != null) " when idle" else ""}" }
    val details = listOfNotNull(
        n.tempDeciC?.let { "${fmt1(it / 10.0)} °C" },
        b.health.healthPct?.let { "health $it %" },
        b.health.cycleCount?.let { "$it cycles" },
    ).joinToString(" · ").ifEmpty { null }
    GlanceTile(
        "Headset battery", "${n.levelPct} %", modifier,
        listOfNotNull(time, drain, details),
        valueColor = if (low) Q2IColors.caution else Q2IColors.text,
        fill = n.levelPct / 100f,
        fillColor = when {
            low -> Q2IColors.caution
            n.plugged -> Q2IColors.stateOn
            else -> Q2IColors.action
        },
        onClick = onClick,
    )
}

@Composable
private fun ControllersTile(h: HealthUiState, modifier: Modifier, onClick: () -> Unit) {
    val b = (h.battery as? Section.Ready)?.value
    val list = b?.controllers
    when {
        b == null -> GlanceTile("Controllers", "—", modifier, listOfNotNull(h.battery.why()), onClick = onClick)
        list == null -> GlanceTile("Controllers", "—", modifier, listOf("Needs Q2I's connection"), onClick = onClick)
        list.isEmpty() -> GlanceTile("Controllers", "Off", modifier, listOf("Not connected right now"), onClick = onClick)
        else -> {
            val lowest = list.minOf { it.pct }
            GlanceTile(
                "Controllers",
                list.sortedBy { it.side }.joinToString("  ") { "${it.side.take(1).uppercase()} ${it.pct}" } + " %",
                modifier,
                list.sortedBy { it.side }.map { c ->
                    "${c.side.replaceFirstChar(Char::uppercase)}: ${c.pct} %" +
                        (c.status.takeIf { it.isNotBlank() && !it.equals("unknown", true) }?.let { " · ${it.lowercase().replace('_', ' ')}" } ?: "")
                },
                fill = lowest / 100f,
                fillColor = if (lowest <= 15) Q2IColors.caution else Q2IColors.action,
                warn = if (lowest <= 15) "Change the battery soon" else null,
                onClick = onClick,
            )
        }
    }
}

@Composable
private fun StorageTile(h: HealthUiState, disk: Pair<Long, Long>?, modifier: Modifier, onClick: () -> Unit) {
    val v = (h.storage as? Section.Ready)?.value
    // Free/total come from Android itself, so they show even when the breakdown needs the connection.
    val (free, total) = v?.let { it.freeBytes to it.totalBytes } ?: disk ?: (0L to 0L)
    if (total <= 0L) {
        GlanceTile("Storage", "—", modifier, listOfNotNull(h.storage.why()), onClick = onClick)
        return
    }
    val usedFrac = 1f - free.toFloat() / total
    val d = v?.disk
    val breakdown = d?.let {
        listOf(
            "Games & apps ${formatBytes(it.appBytes + it.appDataBytes + it.appCacheBytes)}",
            "Videos ${formatBytes(it.videosBytes)} · Photos ${formatBytes(it.photosBytes)}",
        )
    } ?: listOf(if (h.storage is Section.Loading) "Reading…" else "Breakdown needs Q2I's connection")
    GlanceTile(
        "Storage", "${formatBytes(free)} free", modifier,
        listOf("of ${formatBytes(total)} · ${(usedFrac * 100).roundToInt()} % used") + breakdown,
        fill = usedFrac,
        fillColor = if (free < 5_000_000_000L) Q2IColors.caution else Q2IColors.action,
        warn = if (free < 5_000_000_000L) "Almost full: games may fail to update" else null,
        onClick = onClick,
    )
}

@Composable
private fun MemoryTile(state: UiState, h: HealthUiState, modifier: Modifier, onClick: () -> Unit) {
    val v = (h.memory as? Section.Ready)?.value
    val metaN = v?.meta?.active ?: state.report?.summary?.metaProcesses
    val metaLine = metaN?.let { "$it Meta apps running (stock: $STOCK_ACTIVE_META_PROCESSES)" }
    if (v == null) {
        GlanceTile("Memory", "—", modifier, listOfNotNull(h.memory.why(), metaLine), onClick = onClick)
        return
    }
    val m = v.memory
    val (word, color) = when (m.pressure) {
        MemoryPressure.OK -> "Plenty free" to Q2IColors.action
        MemoryPressure.GETTING_LOW -> "Getting low" to Q2IColors.caution
        MemoryPressure.LOW -> "Low: games may stutter" to Q2IColors.caution
    }
    GlanceTile(
        "Memory", "${formatBytes(m.availableBytes)} free", modifier,
        listOfNotNull("of ${formatBytes(m.totalBytes)} · $word", metaLine),
        fill = 1f - m.availableBytes.toFloat() / m.totalBytes.coerceAtLeast(1),
        fillColor = color,
        onClick = onClick,
    )
}

@Composable
private fun HeatTile(h: HealthUiState, modifier: Modifier, onClick: () -> Unit) {
    val t = (h.thermal as? Section.Ready)?.value
    if (t == null) {
        GlanceTile("Heat", "—", modifier, listOfNotNull(h.thermal.why()), onClick = onClick)
        return
    }
    val st = thermalStatus(t.status)
    val front = t.frontPanel ?: t.max(SensorKind.SKIN)
    val cpu = t.max(SensorKind.CPU)
    val gpu = t.max(SensorKind.GPU)
    GlanceTile(
        "Heat", front?.let { "${fmt1(it)} °C" } ?: st.text, modifier,
        listOfNotNull(
            if (front != null) st.text else null,
            if (front != null) "Front of the headset" else null,
            listOfNotNull(cpu?.let { "Processor ${it.roundToInt()} °C" }, gpu?.let { "graphics ${it.roundToInt()} °C" })
                .joinToString(" · ").ifEmpty { if (t.readings.isEmpty()) "Temperatures need Q2I's connection" else null },
        ),
        valueColor = if (t.status >= 2) st.color else Q2IColors.text,
        onClick = onClick,
    )
}

@Composable
private fun WifiTile(h: HealthUiState, modifier: Modifier, onClick: () -> Unit) {
    val r = (h.wifi as? Section.Ready)?.value
    if (r == null) {
        GlanceTile("Wi-Fi", "—", modifier, listOfNotNull(h.wifi.why()), onClick = onClick)
        return
    }
    val n = r.now
    if (!n.connected) {
        GlanceTile("Wi-Fi", "Off", modifier, listOf("Not connected", "Online games and Q2I's connection need Wi-Fi"), onClick = onClick)
        return
    }
    val band = when (r.band) {
        dev.q2i.core.WifiBand.GHZ_2_4 -> "2.4 GHz"
        dev.q2i.core.WifiBand.GHZ_5 -> "5 GHz"
        dev.q2i.core.WifiBand.GHZ_6 -> "6 GHz"
        null -> null
    }
    val signal = n.rssiDbm?.let {
        when {
            it >= -55 -> "Strong"
            it >= -67 -> "Good"
            it >= -75 -> "Weak"
            else -> "Very weak"
        }
    }
    GlanceTile(
        "Wi-Fi", signal ?: "Connected", modifier,
        listOfNotNull(
            listOfNotNull(band, r.standardName, n.rssiDbm?.let { "$it dBm" }).joinToString(" · ").ifEmpty { null },
            n.linkMbps?.let { "Link speed $it Mbps" },
            r.disconnects24h?.let { if (it == 0) "No drops in 24 h" else "$it ${if (it == 1) "drop" else "drops"} in 24 h" },
        ),
        valueColor = if (signal == "Weak" || signal == "Very weak") Q2IColors.caution else Q2IColors.text,
        onClick = onClick,
    )
}

@Composable
private fun PlayTile(s: PlaytimeUiState, modifier: Modifier, onClick: () -> Unit) {
    val r = s.report
    when {
        !s.usageAccess -> GlanceTile("Play time today", "—", modifier, listOf("Needs usage access (Q2I's setup gives it)"), onClick = onClick)
        r == null -> GlanceTile("Play time today", "—", modifier, listOf(if (s.loading) "Reading…" else s.error ?: "No play time yet"), onClick = onClick)
        else -> {
            val top = r.topWeek.firstOrNull()
            GlanceTile(
                "Play time today", Playtime.format(r.todayS), modifier,
                listOfNotNull(
                    "This week ${Playtime.format(r.weekS)}",
                    "Last 2 weeks ${Playtime.format(r.days14S)}",
                    top?.let { (pkg, sec) -> "Most played: ${s.label(pkg)} (${Playtime.format(sec)})" },
                ),
                fill = s.goalMinutes?.let { g -> (r.todayS / 60f) / g.coerceAtLeast(1) },
                fillColor = Q2IColors.stateSleep,
                onClick = onClick,
            )
        }
    }
}

@Composable
private fun SystemTile(state: UiState, u: UpdatesUiState, modifier: Modifier, onClick: () -> Unit) {
    val up = Duration.ofMillis(SystemClock.elapsedRealtime())
    val upText = if (up.toDays() >= 1) "${up.toDays()} d ${up.toHoursPart()} h" else "${up.toHours()} h ${up.toMinutesPart()} min"
    val (conn, _) = bridgeText(state.bridge)
    GlanceTile(
        "System", u.vros?.let { "Horizon OS v$it" } ?: "Horizon OS", modifier,
        listOfNotNull(
            if (u.loading) null else when (u.config.osMode) {
                dev.q2i.core.OsUpdateMode.PAUSED -> "System updates paused by Q2I"
                dev.q2i.core.OsUpdateMode.UPDATING -> "Updating now"
                dev.q2i.core.OsUpdateMode.OFF -> "System updates allowed"
            },
            u.securityPatch.takeIf { it.isNotBlank() }?.let { "Security patch $it" },
            "On for $upText · Q2I: ${conn.replaceFirstChar(Char::lowercase)}",
        ),
        onClick = onClick,
    )
}
