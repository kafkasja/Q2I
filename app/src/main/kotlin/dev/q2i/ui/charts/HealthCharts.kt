package dev.q2i.ui.charts

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import dev.q2i.core.ControllerReading
import dev.q2i.core.TimeRange
import dev.q2i.ui.Q2IColors
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

/** Legend row: swatch + name, text in text tokens (identity is never colour alone). */
@Composable
fun ChartLegend(items: List<Pair<String, Color>>) {
    Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
        items.forEach { (name, color) ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.size(14.dp).background(color, RoundedCornerShape(3.dp)))
                Text(name, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.text)
            }
        }
    }
}

/**
 * Controller levels over time: one series per controller in fixed categorical order (Left = slot 0, Right = slot 1,
 * whatever is connected), y fixed 0–100 %. Readings are stored when they change, so the line holds its value until the
 * next reading (step). Legend above plus a direct label at each line's end; crosshair tooltip with both values.
 */
@Composable
fun ControllerLevelChart(readings: List<ControllerReading>, fromEpochS: Long, toEpochS: Long, modifier: Modifier = Modifier) {
    val tm = rememberTextMeasurer()
    var pointer by remember { mutableStateOf<Offset?>(null) }
    val zone = remember { ZoneId.systemDefault() }
    val tickFmt = remember { DateTimeFormatter.ofPattern("EEE d", Locale.ENGLISH).withZone(zone) }
    val tipFmt = remember { DateTimeFormatter.ofPattern("EEE d MMM, HH:mm", Locale.ENGLISH).withZone(zone) }
    val sides = listOf("Left", "Right").filter { s -> readings.any { it.side == s } } +
        readings.map { it.side }.distinct().filter { it != "Left" && it != "Right" }.take(3)
    val colorOf = sides.associateWith { side -> ChartColors.categorical[if (side == "Right") 1 else if (side == "Left") 0 else 2 + sides.indexOf(side).coerceAtMost(2)] }
    val bySide = sides.associateWith { s -> readings.filter { it.side == s }.sortedBy { it.epochS } }
    val span = (toEpochS - fromEpochS).coerceAtLeast(1)

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ChartLegend(sides.map { "$it controller" to (colorOf[it] ?: ChartColors.series1) })
        Canvas(Modifier.fillMaxWidth().height(200.dp).hover { pointer = it }) {
            val left = 52.dp.toPx()
            val bottom = 28.dp.toPx()
            val top = 10.dp.toPx()
            val right = 96.dp.toPx()
            val w = size.width - left - right
            val h = size.height - top - bottom
            fun x(t: Long) = left + w * ((t - fromEpochS).toFloat() / span)
            fun y(p: Int) = top + h * (1f - p / 100f)

            for (lvl in listOf(0, 50, 100)) {
                drawLine(ChartColors.grid, Offset(left, y(lvl)), Offset(left + w, y(lvl)), 1.dp.toPx())
                val l = tm.measure("$lvl %", axisStyle)
                drawText(l, topLeft = Offset(left - l.size.width - 8.dp.toPx(), y(lvl) - l.size.height / 2))
            }
            for (i in 0..3) {
                val t = fromEpochS + span * i / 3
                val l = tm.measure(tickFmt.format(Instant.ofEpochSecond(t)), axisStyle)
                drawText(l, topLeft = Offset((x(t) - l.size.width / 2).coerceIn(left - 8.dp.toPx(), left + w - l.size.width + 8.dp.toPx()), top + h + 6.dp.toPx()))
            }
            val stroke = Stroke(2.dp.toPx())
            val labels = mutableListOf<Pair<Float, String>>()
            bySide.forEach { (side, pts) ->
                val color = colorOf[side] ?: return@forEach
                val visible = pts.filter { it.epochS in fromEpochS..toEpochS }
                if (visible.isEmpty()) return@forEach
                val path = Path().apply {
                    moveTo(x(visible.first().epochS), y(visible.first().pct))
                    visible.zipWithNext().forEach { (a, b) ->
                        lineTo(x(b.epochS), y(a.pct))
                        lineTo(x(b.epochS), y(b.pct))
                    }
                }
                drawPath(path, color, style = stroke)
                val last = visible.last()
                val c = Offset(x(last.epochS), y(last.pct))
                drawCircle(Q2IColors.surface, 6.dp.toPx(), c)
                drawCircle(color, 4.dp.toPx(), c)
                labels += c.y to "$side ${last.pct} %"
            }
            // Direct labels at the right edge, nudged apart so they never overlap.
            var prevBottom = -1f
            labels.sortedBy { it.first }.forEach { (cy, text) ->
                val l = tm.measure(text, labelStyle)
                val yTop = maxOf(cy - l.size.height / 2, prevBottom + 2.dp.toPx()).coerceIn(0f, size.height - l.size.height)
                drawText(l, topLeft = Offset(left + w + 10.dp.toPx(), yTop))
                prevBottom = yTop + l.size.height
            }
            val p = pointer
            if (p != null && p.x in left..(left + w)) {
                val t = fromEpochS + ((p.x - left) / w * span).toLong()
                val all = readings.filter { it.epochS in fromEpochS..toEpochS }
                val near = all.minByOrNull { abs(it.epochS - t) } ?: return@Canvas
                drawLine(ChartColors.crosshair, Offset(x(near.epochS), top), Offset(x(near.epochS), top + h), 1.dp.toPx())
                val text = buildString {
                    append(tipFmt.format(Instant.ofEpochSecond(near.epochS)))
                    sides.forEach { s ->
                        bySide[s]?.lastOrNull { it.epochS <= near.epochS }?.let { append("\n$s ${it.pct} % (${it.status.lowercase()})") }
                    }
                }
                tooltip(tm, text, Offset(x(near.epochS), y(near.pct)))
            }
        }
    }
}

/**
 * The standby stretch as one horizontal strip: asleep in the neutral colour, awake in the series colour (with a
 * 2 dp surface gap between parts), wake-ups marked by a tick above the strip. Legend below; hover shows each part.
 */
@Composable
fun StandbyTimeline(fromEpochS: Long, toEpochS: Long, awake: List<TimeRange>, wakes: List<Long>, modifier: Modifier = Modifier) {
    val tm = rememberTextMeasurer()
    var pointer by remember { mutableStateOf<Offset?>(null) }
    val zone = remember { ZoneId.systemDefault() }
    val fmt = remember { DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH).withZone(zone) }
    val span = (toEpochS - fromEpochS).coerceAtLeast(1)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Canvas(Modifier.fillMaxWidth().height(78.dp).hover { pointer = it }) {
            val top = 14.dp.toPx()
            val barH = 28.dp.toPx()
            fun x(t: Long) = size.width * ((t - fromEpochS).toFloat() / span)
            val r = CornerRadius(4.dp.toPx())
            drawRoundRect(ChartColors.neutral, Offset(0f, top), Size(size.width, barH), r)
            val gap = 2.dp.toPx()
            awake.forEach { a ->
                val x0 = x(a.fromEpochS.coerceAtLeast(fromEpochS))
                val x1 = x(a.toEpochS.coerceAtMost(toEpochS))
                val wPx = (x1 - x0).coerceAtLeast(3.dp.toPx())
                drawRect(Q2IColors.surface, Offset((x0 - gap).coerceAtLeast(0f), top), Size(wPx + 2 * gap, barH))
                drawRoundRect(ChartColors.series1, Offset(x0, top), Size(wPx, barH), r)
            }
            wakes.forEach { t ->
                val cx = x(t)
                drawLine(Q2IColors.text, Offset(cx, 2.dp.toPx()), Offset(cx, top - 2.dp.toPx()), 2.dp.toPx())
            }
            listOf(fromEpochS, toEpochS).forEachIndexed { i, t ->
                val l = tm.measure(fmt.format(Instant.ofEpochSecond(t)), axisStyle)
                drawText(l, topLeft = Offset(if (i == 0) 0f else size.width - l.size.width, top + barH + 6.dp.toPx()))
            }
            val p = pointer
            if (p != null) {
                val t = fromEpochS + (p.x / size.width * span).toLong()
                val a = awake.firstOrNull { t in it.fromEpochS..it.toEpochS }
                val text = if (a != null) {
                    "Awake ${fmt.format(Instant.ofEpochSecond(a.fromEpochS))}–${fmt.format(Instant.ofEpochSecond(a.toEpochS))}"
                } else "Asleep at ${fmt.format(Instant.ofEpochSecond(t))}"
                tooltip(tm, text, Offset(p.x, top + barH / 2))
            }
        }
        ChartLegend(listOf("Asleep" to ChartColors.neutral, "Awake" to ChartColors.series1))
    }
}
