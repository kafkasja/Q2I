package dev.q2i.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.q2i.container
import dev.q2i.core.Playtime
import dev.q2i.core.PlaytimeReport
import dev.q2i.footprint.FootprintPrefs
import dev.q2i.playtime.PlaytimeData
import dev.q2i.ui.charts.BarList
import dev.q2i.ui.charts.BarRow
import dev.q2i.ui.charts.ChartTable
import dev.q2i.ui.charts.PlayDaysChart
import dev.q2i.ui.charts.PlayWeeksChart
import dev.q2i.ui.charts.playSeries
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val dayFmt = DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH)
private val longFmt = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH)

private enum class TopRange(val title: String) { WEEK("This week"), DAYS28("Last 4 weeks"), ALL("All saved") }

/**
 * Library → Play time: how long each game was played, today, this week and over the last weeks. Counts every app in
 * the Library, also when started from Meta's menu. [onPlay] / [onOpen] start a game or open its options.
 */
@Composable
fun PlaytimeScreen(onPlay: (String) -> Unit, onOpen: (String) -> Unit, vm: PlaytimeViewModel = viewModel()) {
    val s by vm.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.refresh() }
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(Space.l)) {
        item {
            ScreenTitle("Play time", "How long you played each game. Games started from Meta's menu count too.") {
                SecondaryButton("Refresh", enabled = !s.loading) { vm.refresh() }
            }
        }
        val r = s.report
        when {
            s.loading && r == null -> item { LoadingState("Adding up your play time…") }
            r == null -> item { EmptyState("Q2I couldn't read your play time", s.error) }
            else -> {
                if (!s.usageAccess) item {
                    Banner(
                        Icons.Filled.Info,
                        "Q2I needs usage access to see what you play. Run the PC setup again to allow it. Saved history is still shown.",
                        Q2IColors.caution,
                    )
                }
                item { Tiles(r) }
                item { DaysPanel(r, s) }
                item { WeeksPanel(r) }
                item { TopPanel(r, s, onPlay, onOpen) }
                item { GoalPanel(s, vm) }
                item {
                    Text(
                        r.historyFrom?.let { "History saved since ${longFmt.format(it)}. " }.orEmpty() +
                            "The headset keeps detailed records for about a week; Q2I saves daily totals so your history keeps growing. " +
                            "Time with the headset off your head isn't counted.",
                        style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                    )
                }
                item { Gap(Space.xl) }
            }
        }
    }
}

@Composable
private fun Tiles(r: PlaytimeReport) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.l)) {
        Tile(Playtime.format(r.todayS), "Today", Modifier.weight(1f))
        Tile(Playtime.format(r.weekS), "This week (since ${dayFmt.format(r.weekStart)})", Modifier.weight(1f))
        Tile(Playtime.format(r.avg7S), "A day on average, last 7 days", Modifier.weight(1f))
    }
}

@Composable
private fun DaysPanel(r: PlaytimeReport, s: PlaytimeUiState) {
    var table by rememberSaveable { mutableStateOf(false) }
    Panel {
        Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
            SectionHeader("Last 7 days", "Each bar is one day, split by game. Point at a day for details.") {
                QuietButton(if (table) "Show as chart" else "Show as table") { table = !table }
            }
            val series = remember(r, s.labels) { playSeries(r.last7, s::label) }
            when {
                r.last7.all { it.totalS == 0L } -> Text("No play time in the last 7 days.", style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim)
                table -> ChartTable(
                    listOf("Day", "Total", "Most played"),
                    r.last7.reversed().map { d ->
                        listOf(
                            if (d.date == r.today) "Today" else dayFmt.format(d.date),
                            Playtime.format(d.totalS),
                            d.byPkg.maxByOrNull { it.value }?.let { "${s.label(it.key)} (${Playtime.format(it.value)})" } ?: "-",
                        )
                    },
                )
                else -> PlayDaysChart(r.last7, series, s::label)
            }
        }
    }
}

@Composable
private fun WeeksPanel(r: PlaytimeReport) {
    Panel {
        Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
            SectionHeader("Last 4 weeks", "Total play time per week.")
            if (r.weeks.all { it.totalS == 0L }) {
                Text("No play time saved for these weeks yet.", style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim)
            } else {
                PlayWeeksChart(r.weeks)
            }
        }
    }
}

@Composable
private fun TopPanel(r: PlaytimeReport, s: PlaytimeUiState, onPlay: (String) -> Unit, onOpen: (String) -> Unit) {
    var range by rememberSaveable { mutableStateOf(TopRange.WEEK) }
    val list = when (range) {
        TopRange.WEEK -> r.topWeek
        TopRange.DAYS28 -> r.top28
        TopRange.ALL -> r.topAll
    }
    Panel {
        Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
            SectionHeader("Most played") {
                Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    TopRange.entries.forEach { t -> Choice(t.title, range == t) { range = t } }
                }
            }
            if (list.isEmpty()) {
                Text("Nothing played in this time.", style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim)
            } else {
                val total = list.sumOf { it.second }.coerceAtLeast(1)
                val rows = list.take(10).map { (p, sec) ->
                    BarRow(p, s.label(p), sec / 3600.0, "${Playtime.format(sec)} · ${sec * 100 / total} % of your play time")
                }
                BarList(rows, "h") { row ->
                    if (row.id in s.installed) {
                        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                            QuietButton("Options") { onOpen(row.id) }
                            SecondaryButton("Play") { onPlay(row.id) }
                        }
                    } else {
                        Text("Not installed", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
                    }
                }
                if (list.size > 10) Text("And ${list.size - 10} more.", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
            }
        }
    }
}

@Composable
private fun GoalPanel(s: PlaytimeUiState, vm: PlaytimeViewModel) {
    val context = LocalContext.current
    var pending by remember { mutableStateOf<Int?>(null) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { vm.setGoal(pending ?: Playtime.GOAL_CHOICES[1]) }
    fun choose(min: Int?) {
        val granted = context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (min != null && !granted) {
            pending = min
            ask.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            vm.setGoal(min)
        }
    }
    Panel {
        Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
            SectionHeader("Daily play time goal", "Optional. Q2I shows a gentle reminder once a day when you reach it. Off unless you set one.")
            Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                Choice("Off", s.goalMinutes == null) { choose(null) }
                Playtime.GOAL_CHOICES.forEach { m -> Choice(Playtime.format(m * 60L), s.goalMinutes == m) { choose(m) } }
            }
            val goal = s.goalMinutes
            if (goal != null) {
                val today = s.report?.todayS ?: 0L
                val left = goal * 60L - today
                Text(
                    if (left > 0) "${Playtime.format(today)} played today, ${Playtime.format(left)} to go."
                    else "Goal reached today (${Playtime.format(today)}).",
                    style = MaterialTheme.typography.bodyLarge,
                )
                val period by produceState<Int?>(null) {
                    value = withContext(Dispatchers.IO) {
                        dev.q2i.core.SampleSchedule.periodMinutes(FootprintPrefs.history(context), FootprintPrefs.controllerCheck(context))
                    }
                }
                val note = when {
                    !PlaytimeData.canNotify(context) -> "Notifications for Q2I are off, so the reminder can't show. Allow them in the headset's settings."
                    !s.jobOn -> "The reminder needs Q2I's battery history or controller check (Settings → Q2I's own battery use); both are off."
                    else -> "Q2I checks along with its battery reading, so the reminder can come up to ${period ?: 15} minutes after you reach the goal."
                }
                Text(note, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
            }
        }
    }
}

/** One line for a game's options in the Library: "Played 3 h 20 min this week". Brings the saved totals up to date first. */
@Composable
fun PlaytimeLine(pkg: String) {
    val context = LocalContext.current
    val text by produceState<String?>(null, pkg) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val saved = PlaytimeData.store(context).read()
                val f = PlaytimeData.sync(context, saved.labels + (pkg to (saved.labels[pkg] ?: context.container.libraryRepo.label(pkg))))
                val today = LocalDate.now(ZoneId.systemDefault())
                val week = Playtime.weekFor(f, pkg, today, PlaytimeViewModel.firstDayOfWeek())
                val todayS = f.day(today)[pkg] ?: 0L
                val all = f.days.values.sumOf { it[pkg] ?: 0L }
                when {
                    f.syncedAt == null -> null
                    all == 0L -> "Not played since Q2I started counting."
                    else -> "Played ${Playtime.format(week)} this week" +
                        (if (todayS > 0) ", ${Playtime.format(todayS)} today" else "") + ". ${Playtime.format(all)} in all."
                }
            }.getOrNull()
        }
    }
    text?.let { Text(it, style = MaterialTheme.typography.bodyLarge, color = Q2IColors.text) }
}
