package dev.q2i.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.q2i.core.CpuSpan
import dev.q2i.core.HistoryInterval
import dev.q2i.core.ShellSpeed
import dev.q2i.core.WirelessMode
import dev.q2i.core.WirelessOwner
import dev.q2i.footprint.CpuSource
import dev.q2i.footprint.OwnFootprintReading
import dev.q2i.footprint.ProcessMemory

/**
 * Settings → "Q2I's own battery and memory use": what Q2I itself costs (measured) and the controls that make its
 * background work lighter. Self-contained: place it anywhere in a scrolling column.
 */
@Composable
fun FootprintSection(modifier: Modifier = Modifier, vm: FootprintViewModel = viewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.l)) {
        SectionHeader(
            "Q2I's own battery and memory use",
            "What Q2I itself costs, measured on this headset, and how to make it lighter.",
        ) {
            SecondaryButton(if (state.measuring) "Measuring…" else "Measure again", enabled = !state.measuring) { vm.measure() }
        }
        state.error?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.caution) }
        Measured(state.reading, state.measuring)
        if (!state.loaded) return@Column

        Control(
            "Shell mode return speed",
            shellCost(state.shellSpeed, state.shellOn),
        ) {
            val speeds = listOf(ShellSpeed.FAST, ShellSpeed.BALANCED, ShellSpeed.SAVER)
            Segmented(listOf("Fast", "Balanced", "Battery saver"), speeds.indexOf(state.shellSpeed)) { vm.setShellSpeed(speeds[it]) }
        }
        Control("Battery history", historyCost(state.history)) {
            val options = listOf(HistoryInterval.M15, HistoryInterval.M30, HistoryInterval.M60, HistoryInterval.OFF)
            Segmented(listOf("15 min", "30 min", "60 min", "Off"), options.indexOf(state.history)) { vm.setHistory(options[it]) }
        }
        SwitchRow(
            "Controller battery check",
            if (state.controllerCheck) {
                "Reads the controller levels once an hour while the headset is awake (one short system query). Feeds the controller history."
            } else {
                "Off: no hourly reading. Health still shows the levels whenever you open it; the controller history only grows then."
            },
            state.controllerCheck, vm::setControllerCheck,
        )
        SwitchRow(
            "Frame-rate report during games",
            if (state.frameReport) {
                "While a game started from Q2I runs, Q2I reads the system log every 4 minutes for its frame rate. Shows " +
                    "stutter in the session report."
            } else {
                "Off: nothing is read during games. Session reports still show why a game closed and how warm the headset got."
            },
            state.frameReport, vm::setFrameReport,
        )
        Control("Wireless debugging", wirelessCost(state)) {
            val modes = listOf(WirelessMode.WHEN_NEEDED, WirelessMode.ALWAYS_ON)
            Segmented(listOf("Only when needed", "Always on"), modes.indexOf(state.wirelessMode)) { vm.setWirelessMode(modes[it]) }
        }
    }
}

@Composable
private fun Control(title: String, body: String, control: @Composable () -> Unit) {
    Panel {
        Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
            Column {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(body, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
            }
            control()
        }
    }
}

@Composable
private fun Measured(r: OwnFootprintReading?, measuring: Boolean) {
    if (r == null) {
        LoadingState(if (measuring) "Measuring Q2I…" else "Not measured yet")
        return
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.l)) {
        Tile(
            r.lastDay?.let { cpuText(it.cpuMs) } ?: "—",
            "CPU time, last 24 h",
            Modifier.weight(1f),
            caption = r.lastDay?.let { perHour(it) } ?: "Shown once Q2I has a reading from a day ago (same charge)",
        )
        Tile(
            r.cpu?.let { cpuText(it.totalMs) } ?: "—",
            "CPU time since the last full charge",
            Modifier.weight(1f),
            caption = when {
                r.cpu == null -> "Needs Q2I's connection"
                r.cpu.totalMs == 0L -> "None recorded on battery yet"
                else -> null
            },
        )
        Tile(
            if (r.memory.isEmpty()) "—" else mbText(r.memory.sumOf { it.pssKb }),
            "Memory now",
            Modifier.weight(1f),
            caption = r.memory.joinToString("\n") { "${processLabel(it)}: ${mbText(it.pssKb)}" }.ifEmpty { null },
        )
    }
    Panel {
        Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
            Text("Background tasks running now", style = MaterialTheme.typography.titleMedium)
            if (r.tasks.isEmpty()) {
                Text("None. Q2I isn't doing anything in the background.", style = MaterialTheme.typography.bodyLarge)
            } else {
                r.tasks.forEach { Text("•  $it", style = MaterialTheme.typography.bodyLarge) }
            }
            Text(
                "CPU time counts only while the headset runs on battery (Android's battery statistics" +
                    (if (r.cpuSource == CpuSource.BATTERY_STATS) ", read through Q2I's connection" else "") +
                    "). Memory is what each Q2I process uses right now.",
                style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
            )
        }
    }
}

private fun processLabel(p: ProcessMemory): String = when {
    p.name.endsWith(":vpn") -> "Update pause"
    p.name.contains(':') -> p.name.substringAfter(':')
    else -> "Q2I"
}

private fun shellCost(s: ShellSpeed, shellOn: Boolean): String {
    val what = when (s) {
        ShellSpeed.FAST -> "Q2I opens about half a second after you quit a game. Checks twice a second during games."
        ShellSpeed.BALANCED -> "Q2I opens about a second after you quit a game. Checks once a second during games, every 3 s otherwise."
        ShellSpeed.SAVER -> "Q2I opens up to 3 seconds after you quit a game. Checks every 3 s during games, every 5 s otherwise."
    }
    val off = if (shellOn) "" else " Shell mode is off, so this costs nothing now."
    return "$what Nothing runs while the screen is off.$off"
}

private fun historyCost(h: HistoryInterval): String = when (h) {
    HistoryInterval.OFF ->
        "Off: no battery readings, so no battery history chart and no standby report (overnight drain). The hourly " +
            "controller check still runs if it is on."
    else ->
        "One short reading every ${h.minutes} min, also while the headset sleeps (no wake lock). Feeds the battery " +
            "chart and the standby report." + (if (h != HistoryInterval.M15) " Fewer readings make the chart coarser." else "") +
            " Once a day it also saves your play time totals (a few milliseconds)."
}

private fun wirelessCost(s: FootprintUiState): String {
    val now = when {
        !s.wirelessOn && s.wirelessOwner == WirelessOwner.OFF_BY_Q2I -> "Now: off (resting); Q2I switches it on when it needs it."
        !s.wirelessOn -> "Now: off."
        s.wirelessOwner == WirelessOwner.ON_BY_Q2I -> "Now: on (switched on by Q2I)."
        else -> "Now: on (switched on by you or a computer, so Q2I leaves it on)."
    }
    val mode = when (s.wirelessMode) {
        WirelessMode.WHEN_NEEDED ->
            "Q2I switches it on after a restart, while Q2I is open and during games that need their settings put back, " +
                "and off again 2 minutes after its last use. It never switches off what you or a computer switched on, " +
                "and never while a computer is connected. While it is off, a computer can't connect over Wi-Fi: open " +
                "Q2I first (it switches it back on), or connect by USB and run the Q2I setup with its reconnect option."

        WirelessMode.ALWAYS_ON ->
            "Stays on so Q2I and your computer can always connect. Its network port stays open and listening all the time."
    }
    return "$mode $now"
}

private fun cpuText(ms: Long): String = when {
    ms < 1_000 -> "$ms ms"
    ms < 60_000 -> "%.1f s".format(ms / 1000.0)
    ms < 3_600_000 -> "${ms / 60_000} min ${(ms % 60_000) / 1000} s"
    else -> "${ms / 3_600_000} h ${(ms % 3_600_000) / 60_000} min"
}

private fun perHour(span: CpuSpan): String {
    val hours = span.spanMs / 3_600_000.0
    if (hours <= 0) return ""
    return "About ${cpuText((span.cpuMs / hours).toLong())} per hour over ${"%.0f".format(hours)} h"
}

private fun mbText(kb: Int): String = if (kb < 1024) "$kb KB" else "%.0f MB".format(kb / 1024.0)
