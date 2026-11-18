package dev.q2i.ui.charts

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import dev.q2i.core.DayPlay
import dev.q2i.core.Playtime
import dev.q2i.core.WeekPlay
import dev.q2i.ui.Q2IColors
import java.time.format.DateTimeFormatter
import java.util.Locale

/** A stack part in the day chart: a game (by package) or "Other" (null). */
data class PlaySeries(val pkg: String?, val name: String, val color: Color)

/**
 * The games shown by name in the day chart: the [max] most played over [days], in fixed categorical order (by time,
 * then package), the rest folded into "Other" in the neutral colour. Colour follows the game for the whole chart.
 */
fun playSeries(days: List<DayPlay>, label: (String) -> String, max: Int = 4): List<PlaySeries> {
    val totals = mutableMapOf<String, Long>()
    days.forEach { d -> d.byPkg.forEach { (p, s) -> totals.merge(p, s, Long::plus) } }
    val ranked = totals.filterValues { it > 0 }.toList().sortedWith(compareByDescending<Pair<String, Long>> { it.second }.thenBy { it.first })
    val named = ranked.take(max).mapIndexed { i, (p, _) -> PlaySeries(p, label(p), ChartColors.categorical[i]) }
    return if (ranked.size > max) named + PlaySeries(null, "Other", ChartColors.neutral) else named
}

/** Minutes between gridlines so the tallest bar gets 2–4 lines. */
private fun stepMinutes(maxS: Long): Long {
    val m = maxS / 60
    return listOf(15L, 30L, 60L, 120L, 180L, 240L, 360L, 480L).firstOrNull { m <= it * 4 } ?: 480L
}

private fun DrawScope.yAxis(tm: TextMeasurer, left: Float, top: Float, w: Float, h: Float, topS: Long, stepS: Long) {
    var v = 0L
    while (v <= topS) {
        val y = top + h * (1f - v.toFloat() / topS)
        drawLine(ChartColors.grid, Offset(left, y), Offset(left + w, y), 1.dp.toPx())
        val l = tm.measure(Playtime.short(v), axisStyle)
        drawText(l, topLeft = Offset(left - l.size.width - 8.dp.toPx(), y - l.size.height / 2))
        v += stepS
    }
}

/** A bar segment; [roundTop] for the top of the stack (4 dp radius, square at the baseline side). */
private fun DrawScope.segment(color: Color, x: Float, yTop: Float, w: Float, h: Float, roundTop: Boolean) {
    if (h <= 0f) return
    if (!roundTop) {
        drawRect(color, Offset(x, yTop), Size(w, h))
        return
    }
    val r = 4.dp.toPx()
    drawRoundRect(color, Offset(x, yTop), Size(w, h), CornerRadius(r))
    val sq = minOf(h, r)
    drawRect(color, Offset(x, yTop + h - sq), Size(w, sq))
}

/**
 * Play time per day (the last 7 or 14 days), stacked by game ([series], legend above). y starts at 0 with gridlines every
 * 15 min to 8 h depending on the tallest day; today's total is labelled directly; hover a day for its breakdown.
 */
@Composable
fun PlayDaysChart(days: List<DayPlay>, series: List<PlaySeries>, label: (String) -> String, modifier: Modifier = Modifier) {
    val tm = rememberTextMeasurer()
    var pointer by remember { mutableStateOf<Offset?>(null) }
    val dayFmt = remember(days.size) { DateTimeFormatter.ofPattern(if (days.size > 7) "d/M" else "EEE", Locale.ENGLISH) }
    val tipFmt = remember { DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH) }
    val named = series.mapNotNull { it.pkg }.toSet()
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (series.size > 1) ChartLegend(series.map { it.name to it.color })
        Canvas(Modifier.fillMaxWidth().height(240.dp).hover { pointer = it }) {
            val left = 64.dp.toPx()
            val top = 28.dp.toPx()
            val bottom = 30.dp.toPx()
            val w = size.width - left - 8.dp.toPx()
            val h = size.height - top - bottom
            val maxS = days.maxOfOrNull { it.totalS } ?: 0L
            val stepS = stepMinutes(maxS) * 60
            val topS = (((maxS + stepS - 1) / stepS).coerceAtLeast(1)) * stepS
            yAxis(tm, left, top, w, h, topS, stepS)
            val slot = w / days.size.coerceAtLeast(1)
            val barW = minOf(slot * 0.56f, 72.dp.toPx())
            val gap = 2.dp.toPx()
            fun yOf(s: Long) = h * (s.toFloat() / topS)
            val hoverIndex = pointer?.let { p -> if (p.x >= left) ((p.x - left) / slot).toInt().takeIf { it in days.indices } else null }
            days.forEachIndexed { i, d ->
                val x = left + slot * i + (slot - barW) / 2
                if (i == hoverIndex) drawRect(Q2IColors.text.copy(alpha = 0.06f), Offset(left + slot * i, top), Size(slot, h))
                val parts = series.map { s ->
                    s.color to if (s.pkg != null) d.byPkg[s.pkg] ?: 0L else d.byPkg.filterKeys { it !in named }.values.sum()
                }.filter { it.second > 0 }
                var base = top + h
                parts.forEachIndexed { j, (color, secs) ->
                    val segH = yOf(secs)
                    val shown = if (j < parts.lastIndex) (segH - gap).coerceAtLeast(1.dp.toPx()) else segH.coerceAtLeast(2.dp.toPx())
                    segment(color, x, base - shown, barW, shown, roundTop = j == parts.lastIndex)
                    base -= segH
                }
                val isToday = i == days.lastIndex
                val dl = tm.measure(if (isToday) "Today" else dayFmt.format(d.date), if (isToday) labelStyle else axisStyle)
                drawText(dl, topLeft = Offset(left + slot * i + (slot - dl.size.width) / 2, top + h + 6.dp.toPx()))
                if (isToday && d.totalS > 0) {
                    val l = tm.measure(Playtime.short(d.totalS), labelStyle)
                    drawText(l, topLeft = Offset(left + slot * i + (slot - l.size.width) / 2, (top + h - yOf(d.totalS) - l.size.height - 4.dp.toPx()).coerceAtLeast(0f)))
                }
            }
            hoverIndex?.let { i ->
                val d = days[i]
                val text = buildString {
                    append(tipFmt.format(d.date)).append("\nTotal ").append(Playtime.format(d.totalS))
                    d.byPkg.toList().sortedByDescending { it.second }.take(5).forEach { (p, s) ->
                        append("\n").append(label(p)).append(": ").append(Playtime.format(s))
                    }
                    if (d.byPkg.size > 5) append("\n…and ${d.byPkg.size - 5} more")
                }
                tooltip(tm, text, Offset(left + slot * i + slot / 2, top + h / 2))
            }
        }
    }
}

/** Total play time per calendar week, the last 4 weeks (one series, no legend). Each bar is labelled with its total. */
@Composable
fun PlayWeeksChart(weeks: List<WeekPlay>, modifier: Modifier = Modifier) {
    val tm = rememberTextMeasurer()
    var pointer by remember { mutableStateOf<Offset?>(null) }
    val fmt = remember { DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH) }
    Canvas(modifier.fillMaxWidth().height(200.dp).hover { pointer = it }) {
        val left = 64.dp.toPx()
        val top = 28.dp.toPx()
        val bottom = 30.dp.toPx()
        val w = size.width - left - 8.dp.toPx()
        val h = size.height - top - bottom
        val maxS = weeks.maxOfOrNull { it.totalS } ?: 0L
        val stepS = stepMinutes(maxS / 2) * 60 * 2
        val topS = (((maxS + stepS - 1) / stepS).coerceAtLeast(1)) * stepS
        yAxis(tm, left, top, w, h, topS, stepS)
        val slot = w / weeks.size.coerceAtLeast(1)
        val barW = minOf(slot * 0.5f, 96.dp.toPx())
        val hoverIndex = pointer?.let { p -> if (p.x >= left) ((p.x - left) / slot).toInt().takeIf { it in weeks.indices } else null }
        weeks.forEachIndexed { i, wk ->
            if (i == hoverIndex) drawRect(Q2IColors.text.copy(alpha = 0.06f), Offset(left + slot * i, top), Size(slot, h))
            val bh = h * (wk.totalS.toFloat() / topS)
            val x = left + slot * i + (slot - barW) / 2
            if (wk.totalS > 0) segment(ChartColors.series1, x, top + h - bh.coerceAtLeast(2.dp.toPx()), barW, bh.coerceAtLeast(2.dp.toPx()), true)
            val name = when (i) {
                weeks.lastIndex -> "This week"
                weeks.lastIndex - 1 -> "Last week"
                else -> "From ${fmt.format(wk.start)}"
            }
            val dl = tm.measure(name, axisStyle)
            drawText(dl, topLeft = Offset(left + slot * i + (slot - dl.size.width) / 2, top + h + 6.dp.toPx()))
            val l = tm.measure(Playtime.short(wk.totalS), labelStyle)
            drawText(l, topLeft = Offset(left + slot * i + (slot - l.size.width) / 2, (top + h - bh - l.size.height - 4.dp.toPx()).coerceAtLeast(0f)))
        }
        hoverIndex?.let { i ->
            val wk = weeks[i]
            tooltip(tm, "Week from ${fmt.format(wk.start)}\n${Playtime.format(wk.totalS)}\nAbout ${Playtime.format(wk.totalS / 7)} a day", Offset(left + slot * i + slot / 2, top + h / 2))
        }
    }
}
