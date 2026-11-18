package dev.q2i.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import dev.q2i.core.CloseReason
import dev.q2i.core.ControllerAlertKind
import dev.q2i.core.ControllerAnalyzer
import dev.q2i.core.HealthAlert
import dev.q2i.core.HealthAlertKind
import dev.q2i.core.SessionReport
import dev.q2i.core.StandbyAnalyzer
import dev.q2i.core.StandbyFinding
import dev.q2i.core.StandbyReport
import dev.q2i.core.WifiBand
import dev.q2i.core.WifiCheck
import dev.q2i.core.WifiVerdict
import dev.q2i.health.ChargeReminder
import dev.q2i.ui.charts.ChartTable
import dev.q2i.ui.charts.ControllerLevelChart
import dev.q2i.ui.charts.StandbyTimeline
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private fun pct1(v: Double) = String.format(Locale.US, "%.1f", v)
private val clock = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)
private val dayClock = DateTimeFormatter.ofPattern("EEE d MMM, HH:mm", Locale.ENGLISH)
private fun local(epochS: Long) = Instant.ofEpochSecond(epochS).atZone(ZoneId.systemDefault())

/** The optional charging reminder, under the battery tiles. Asks for the notification permission when switched on. */
@Composable
fun ChargeReminderRow(vm: HealthViewModel, state: HealthUiState) {
    val context = LocalContext.current
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { vm.setChargeReminder(true) }
    SwitchRow(
        "Remind me to unplug at ${ChargeReminder.LEVEL_PCT} %",
        "Keeping the battery below full most of the time slows its wear. Q2I shows a notification; it can't stop charging itself.",
        state.chargeReminder,
    ) { on ->
        val granted = context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (on && !granted) ask.launch(Manifest.permission.POST_NOTIFICATIONS) else vm.setChargeReminder(on)
    }
}

/** Sleep guard: the newest stretch the headset spent put away, split into asleep and awake. */
@Composable
fun StandbySection(vm: HealthViewModel, state: HealthUiState) {
    val g = state.guards
    Panel(accent = if (g?.standby?.abnormal == true) Q2IColors.caution else null) {
        Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
            SectionHeader(
                "While put away",
                "Battery used while the headset lay unused on battery for 3 hours or more, in the last day and a half.",
            ) {
                g?.standby?.let { r ->
                    if (r.abnormal) StatusBadge("Drains more than it should", Q2IColors.caution, Icons.Filled.Warning)
                    else StatusBadge("Normal", Q2IColors.stateOn, Icons.Filled.CheckCircle)
                }
            }
            when {
                g == null -> LoadingState("Reading battery history…")
                g.standby == null -> Text(
                    "Nothing to report yet. After the headset spends a few hours unused and unplugged (overnight, for example), Q2I explains here where the battery went.",
                    style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                )
                else -> StandbyBody(vm, g.standby, state)
            }
        }
    }
}

@Composable
private fun StandbyBody(vm: HealthViewModel, r: StandbyReport, state: HealthUiState) {
    val autoSleep = (state.battery as? Section.Ready)?.value?.autoSleepMs
    val from = local(r.fromEpochS)
    val to = local(r.toEpochS)
    Text(StandbyAnalyzer.headline(r), style = MaterialTheme.typography.titleMedium)
    Text(
        "${from.format(dayClock)} to ${if (r.ongoing) "now" else to.format(dayClock)}: ${r.startLevel} % to ${r.endLevel} %.",
        style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
    )
    if (r.splitKnown) StandbyTimeline(r.fromEpochS, r.toEpochS, r.awakeSpans, r.wakes.map { it.atEpochS })
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.l)) {
        Tile(
            StandbyAnalyzer.hoursText(r.asleepS), "Asleep", Modifier.weight(1f),
            caption = r.asleepPctPerHour?.let { "${pct1(it)} %/h (normal: under 1 %/h)" } ?: "Rate needs 2 h asleep",
        )
        Tile(
            if (r.splitKnown) StandbyAnalyzer.hoursText(r.awakeS) else "—", "Awake off your face", Modifier.weight(1f),
            caption = when {
                !r.splitKnown -> "Needs usage access"
                r.awakePctPerHour != null -> "${pct1(r.awakePctPerHour ?: 0.0)} %/h"
                else -> null
            },
        )
        Tile(
            if (r.splitKnown) r.wakes.size.toString() else "—", "Woke up by itself", Modifier.weight(1f),
            caption = r.wakes.takeIf { it.isNotEmpty() }?.joinToString(", ") { w ->
                local(w.atEpochS).format(clock) + " for " + StandbyAnalyzer.hoursText(w.awakeS)
            },
        )
        if (r.offS > 0) Tile(StandbyAnalyzer.hoursText(r.offS), "Switched off", Modifier.weight(1f))
    }
    val advice = StandbyAnalyzer.advice(r, autoSleep)
    if (advice.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
            Text("What helps", style = MaterialTheme.typography.titleMedium)
            advice.forEach { Text("• $it", style = MaterialTheme.typography.bodyLarge) }
        }
        if (StandbyFinding.AWAKE_LONG in r.findings || StandbyFinding.WOKE_UP in r.findings) {
            Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                SecondaryButton("Open Power settings") { vm.openPowerSettings() }
            }
        }
    }
}

/** Controller battery over the last 7 days, with the warnings. */
@Composable
fun ControllersSection(state: HealthUiState) {
    var table by rememberSaveable { mutableStateOf(false) }
    val g = state.guards
    Panel {
        Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
            SectionHeader("Controller batteries", "Last 7 days. Q2I notes the level whenever it changes while the headset is awake.") {
                if (g != null && g.controllerHistory.isNotEmpty()) ActionChip(if (table) "Show chart" else "Show as table") { table = !table }
            }
            when {
                g == null -> LoadingState("Reading controller history…")
                g.controllerHistory.isEmpty() -> Text(
                    if (state.bridgeConnected) "No readings yet. Turn the controllers on while the headset is awake."
                    else "No readings yet. Q2I reads the controllers through system statistics or the system connection.",
                    style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                )
                else -> {
                    g.controllerAlerts.forEach { a ->
                        val (title, body) = ControllerAnalyzer.text(a)
                        Banner(Icons.Filled.Warning, "$title. $body", if (a.kind == ControllerAlertKind.LOW) Q2IColors.caution else Q2IColors.caution)
                    }
                    // Fixed per history so the 5-second live updates on this screen don't redraw the chart.
                    val now = remember(g.controllerHistory) { Instant.now().epochSecond }
                    if (table) {
                        ChartTable(
                            listOf("Time", "Controller", "Level", "Status"),
                            g.controllerHistory.takeLast(40).reversed().map {
                                listOf(local(it.epochS).format(dayClock), it.side, "${it.pct} %", it.status.lowercase())
                            },
                        )
                    } else {
                        ControllerLevelChart(g.controllerHistory, now - 7 * 86_400, now)
                    }
                }
            }
        }
    }
}

/** Wi-Fi and streaming check. */
@Composable
fun WifiSection(state: HealthUiState, retry: () -> Unit) {
    val s = state.wifi
    Column {
        SectionHeader("Wi-Fi and streaming", (s as? Section.Ready)?.let { sourceCaption(it.source) }) {
            (s as? Section.Ready)?.value?.let { r ->
                when (r.verdict) {
                    WifiVerdict.GOOD -> StatusBadge("Good", Q2IColors.stateOn, Icons.Filled.CheckCircle)
                    WifiVerdict.OK -> StatusBadge("Fair", Q2IColors.caution, Icons.Filled.Info)
                    WifiVerdict.POOR -> StatusBadge("Poor for streaming", Q2IColors.caution, Icons.Filled.Warning)
                    WifiVerdict.OFFLINE -> StatusBadge("Not connected", Q2IColors.textDim, Icons.Filled.Info)
                }
            }
        }
        when (s) {
            Section.Loading -> LoadingState("Checking Wi-Fi…")
            is Section.Unavailable -> Banner(Icons.Filled.Info, s.reason, Q2IColors.caution)
            is Section.Failed -> Banner(Icons.Filled.Warning, s.message, Q2IColors.danger) { SecondaryButton("Try again", onClick = retry) }
            is Section.Ready -> {
                val r = s.value
                Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
                    Text(r.headline, style = MaterialTheme.typography.titleMedium)
                    if (r.now.connected) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.l)) {
                            Tile(r.band?.let(WifiCheck::bandName) ?: "—", "Band", Modifier.weight(1f), caption = if (r.band == WifiBand.GHZ_2_4) "Slow and crowded" else null)
                            Tile(r.now.rssiDbm?.let { "$it dBm" } ?: "—", "Signal", Modifier.weight(1f), caption = r.now.rssiDbm?.let { signalWords(it) })
                            Tile(r.now.linkMbps?.let { "$it Mbps" } ?: "—", "Link speed", Modifier.weight(1f))
                            Tile(r.standardName ?: "—", "Wi-Fi standard", Modifier.weight(1f))
                            Tile(
                                r.disconnects24h?.toString() ?: "—", "Disconnects in 24 h", Modifier.weight(1f),
                                caption = if (r.disconnects24h == null) "Needs the system connection" else r.disconnectsPerDay?.let { "${pct1(it)} a day on average" },
                            )
                        }
                    }
                    r.advice.forEach { Text("• $it", style = MaterialTheme.typography.bodyLarge) }
                }
            }
        }
    }
}

private fun signalWords(dbm: Int) = when {
    dbm >= -55 -> "Excellent"
    dbm >= -60 -> "Good"
    dbm >= -70 -> "Fair"
    else -> "Weak"
}

/** Overview: Health findings worth acting on (abnormal standby drain, controllers, a game that crashed). */
@Composable
fun HealthAlertsPanel(alerts: List<HealthAlert>, openHealth: () -> Unit) {
    val prefs = LocalUiPrefs.current
    val shown = alerts.filter { !prefs.isDismissed(it.id) }
    if (shown.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
        shown.forEach { a ->
            Panel(accent = Q2IColors.caution) {
                Row(horizontalArrangement = Arrangement.spacedBy(Space.l), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    a.pkg?.let { AppIcon(it) }
                    Column(Modifier.weight(1f)) {
                        Text(a.title, style = MaterialTheme.typography.titleMedium)
                        Text(a.body, style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim)
                    }
                    QuietButton("Not now", color = Q2IColors.textDim) { prefs.dismiss(a.id) }
                    if (a.kind != HealthAlertKind.SESSION) PrimaryButton("See in Health", onClick = openHealth)
                }
            }
        }
    }
}

/** Library app dialog: the newest session reports for one game. */
@Composable
fun SessionReportList(reports: List<SessionReport>, cleanLaunchOn: Boolean, turnOnCleanLaunch: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
        Text("Recent sessions", style = MaterialTheme.typography.titleMedium)
        if (reports.isEmpty()) {
            Text(
                "After you play this game from Q2I, a short report appears here: how it closed, frame rate and heat.",
                style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
            )
            return@Column
        }
        reports.forEach { r ->
            val start = runCatching { Instant.parse(r.startedAt).atZone(ZoneId.systemDefault()).format(dayClock) }.getOrDefault("")
            Row(Modifier.fillMaxWidth().padding(vertical = Space.xs), horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                Text(start, style = Q2IType.numberSmall, color = Q2IColors.textDim)
                Text(
                    "${StandbyAnalyzer.hoursText(r.durationS.coerceAtLeast(60))}: ${r.summary()}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (r.problem) Q2IColors.caution else Q2IColors.text,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        if (reports.firstOrNull()?.close == CloseReason.LOW_MEMORY && !cleanLaunchOn) {
            Banner(Icons.Filled.Info, "The headset ran out of memory. Clean launch closes apps you don't need before the game starts.", Q2IColors.caution) {
                SecondaryButton("Always clean launch", onClick = turnOnCleanLaunch)
            }
        }
    }
}
