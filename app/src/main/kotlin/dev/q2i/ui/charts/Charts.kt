package dev.q2i.ui.charts

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.q2i.core.BatterySample
import dev.q2i.core.formatBytes
import dev.q2i.ui.Q2IColors
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

data class BarRow(val id: String, val label: String, val value: Double, val detail: String)

data class BarPart(val label: String, val bytes: Long, val color: Color)

private val axisStyle = TextStyle(fontSize = 15.sp, color = Q2IColors.textDim)
private val tipStyle = TextStyle(fontSize = 16.sp, color = Q2IColors.text, lineHeight = 22.sp)
private val labelStyle = TextStyle(fontSize = 16.sp, color = Q2IColors.text, fontWeight = FontWeight.SemiBold)

/** Tracks the pointer (controller rays send hover as Move events) inside a chart. */
private fun Modifier.hover(key: Any? = Unit, onMove: (Offset?) -> Unit) = pointerInput(key) {
    awaitPointerEventScope {
        while (true) {
            val e = awaitPointerEvent()
            when (e.type) {
                PointerEventType.Exit -> onMove(null)
                else -> onMove(e.changes.firstOrNull()?.position)
            }
        }
    }
}

private fun DrawScope.tooltip(tm: TextMeasurer, text: String, anchor: Offset) {
    val layout = tm.measure(text, tipStyle)
    val pad = 10.dp.toPx()
    val w = layout.size.width + pad * 2
    val h = layout.size.height + pad * 2
    val x = (anchor.x + 12.dp.toPx()).let { if (it + w > size.width) anchor.x - 12.dp.toPx() - w else it }.coerceAtLeast(0f)
    val y = (anchor.y - h / 2).coerceIn(0f, (size.height - h).coerceAtLeast(0f))
    drawRoundRect(Q2IColors.background, Offset(x, y), Size(w, h), CornerRadius(8.dp.toPx()))
    drawRoundRect(Q2IColors.textDim.copy(alpha = 0.4f), Offset(x, y), Size(w, h), CornerRadius(8.dp.toPx()), style = Stroke(1.dp.toPx()))
    drawText(layout, topLeft = Offset(x + pad, y + pad))
}

/**
 * Battery level over time: one series (no legend; the title names it), y fixed 0–100 % with gridlines at 0/50/100,
 * plugged-in time as a shaded band, a break where samples are more than 3 h apart or the headset restarted.
 */
@Composable
fun BatteryLevelChart(samples: List<BatterySample>, fromEpochS: Long, toEpochS: Long, modifier: Modifier = Modifier) {
    val tm = rememberTextMeasurer()
    var pointer by remember { mutableStateOf<Offset?>(null) }
    val zone = remember { ZoneId.systemDefault() }
    val span = toEpochS - fromEpochS
    val tickFmt = remember(span) {
        DateTimeFormatter.ofPattern(if (span > 2 * 86_400) "EEE d" else "HH:mm", Locale.ENGLISH).withZone(zone)
    }
    val tipFmt = remember { DateTimeFormatter.ofPattern("EEE d MMM, HH:mm", Locale.ENGLISH).withZone(zone) }
    val pts = samples.filter { it.epochS in fromEpochS..toEpochS }.sortedBy { it.epochS }

    Canvas(modifier.fillMaxWidth().height(220.dp).hover { pointer = it }) {
        val left = 52.dp.toPx()
        val bottom = 28.dp.toPx()
        val top = 10.dp.toPx()
        val right = 56.dp.toPx()
        val w = size.width - left - right
        val h = size.height - top - bottom
        fun x(t: Long) = left + w * ((t - fromEpochS).toFloat() / span.coerceAtLeast(1))
        fun y(level: Int) = top + h * (1f - level / 100f)

        // Plugged-in bands.
        pts.zipWithNext().forEach { (a, b) ->
            if (a.plugged && b.plugged && b.epochS - a.epochS <= GAP_S) {
                drawRect(ChartColors.pluggedBand, Offset(x(a.epochS), top), Size(x(b.epochS) - x(a.epochS), h))
            }
        }
        // Grid + y labels.
        for (lvl in listOf(0, 50, 100)) {
            drawLine(ChartColors.grid, Offset(left, y(lvl)), Offset(left + w, y(lvl)), 1.dp.toPx())
            val l = tm.measure("$lvl %", axisStyle)
            drawText(l, topLeft = Offset(left - l.size.width - 8.dp.toPx(), y(lvl) - l.size.height / 2))
        }
        // X ticks.
        for (i in 0..3) {
            val t = fromEpochS + span * i / 3
            val l = tm.measure(tickFmt.format(Instant.ofEpochSecond(t)), axisStyle)
            val cx = x(t) - l.size.width / 2
            drawText(l, topLeft = Offset(cx.coerceIn(left - 8.dp.toPx(), left + w - l.size.width + 8.dp.toPx()), top + h + 6.dp.toPx()))
        }
        // Line, broken at gaps and restarts.
        val stroke = Stroke(2.dp.toPx())
        var path = Path()
        var started = false
        pts.forEachIndexed { i, s ->
            val prev = pts.getOrNull(i - 1)
            val brk = prev == null || s.epochS - prev.epochS > GAP_S ||
                (prev.bootCount != null && s.bootCount != null && prev.bootCount != s.bootCount) || s.elapsedS < prev.elapsedS
            if (brk) {
                if (started) drawPath(path, ChartColors.series1, style = stroke)
                path = Path().apply { moveTo(x(s.epochS), y(s.levelPct)) }
                started = true
            } else {
                path.lineTo(x(s.epochS), y(s.levelPct))
            }
        }
        if (started) drawPath(path, ChartColors.series1, style = stroke)

        // Latest value: marker with a surface ring + direct label.
        pts.lastOrNull()?.let { s ->
            val c = Offset(x(s.epochS), y(s.levelPct))
            drawCircle(Q2IColors.surface, 6.dp.toPx(), c)
            drawCircle(ChartColors.series1, 4.dp.toPx(), c)
            val l = tm.measure("${s.levelPct} %", labelStyle)
            drawText(l, topLeft = Offset(c.x + 10.dp.toPx(), (c.y - l.size.height / 2).coerceIn(0f, size.height - l.size.height)))
        }

        // Crosshair + tooltip on the nearest sample.
        val p = pointer
        if (p != null && pts.isNotEmpty() && p.x in left..(left + w)) {
            val near = pts.minBy { abs(x(it.epochS) - p.x) }
            val c = Offset(x(near.epochS), y(near.levelPct))
            drawLine(ChartColors.crosshair, Offset(c.x, top), Offset(c.x, top + h), 1.dp.toPx())
            drawCircle(Q2IColors.surface, 6.dp.toPx(), c)
            drawCircle(ChartColors.series1, 4.dp.toPx(), c)
            val text = buildString {
                append(tipFmt.format(Instant.ofEpochSecond(near.epochS)))
                append("\n${near.levelPct} % · ").append(if (near.plugged) "charging" else "on battery")
                near.currentUa?.let { append("\n${abs(it) / 1000} mA") }
            }
            tooltip(tm, text, c)
        }
    }
}

private const val GAP_S = 3 * 3600L

/** Ranking as horizontal bars, largest first. The row label and detail are text; the bar is the magnitude. */
@Composable
fun BarList(rows: List<BarRow>, unit: String, modifier: Modifier = Modifier, trailing: @Composable (BarRow) -> Unit = {}) {
    val max = rows.maxOfOrNull { it.value }?.takeIf { it > 0 } ?: 1.0
    var hovered by remember { mutableStateOf<String?>(null) }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        rows.forEach { r ->
            val isHover = hovered == r.id
            Row(
                Modifier.fillMaxWidth()
                    .background(if (isHover) Q2IColors.text.copy(alpha = 0.06f) else Color.Transparent, RoundedCornerShape(12.dp))
                    .hover(r.id) { hovered = if (it != null) r.id else if (hovered == r.id) null else hovered }
                    .heightIn(min = 64.dp)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(r.label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                        if (isHover) Text("${fmtValue(r.value)} $unit", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.text)
                    }
                    Canvas(Modifier.fillMaxWidth().height(12.dp).padding(vertical = 2.dp)) {
                        val bw = (size.width * (r.value / max)).toFloat().coerceAtLeast(4.dp.toPx())
                        drawRoundRect(ChartColors.series1, Offset.Zero, Size(bw, size.height), CornerRadius(4.dp.toPx()))
                        // Square start: the bar is anchored to the baseline.
                        drawRect(ChartColors.series1, Offset.Zero, Size(minOf(bw, 4.dp.toPx()), size.height))
                    }
                    Text(r.detail, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
                }
                trailing(r)
            }
        }
    }
}

private fun fmtValue(v: Double) = if (v >= 10) String.format(Locale.US, "%.0f", v) else String.format(Locale.US, "%.1f", v)

/** Part-to-whole as one bar with 2 dp gaps, plus a legend (identity is never colour alone). */
@Composable
fun StackedBar(parts: List<BarPart>, modifier: Modifier = Modifier) {
    val total = parts.sumOf { it.bytes }.coerceAtLeast(1)
    val tm = rememberTextMeasurer()
    var pointer by remember { mutableStateOf<Offset?>(null) }
    Column(modifier.fillMaxWidth()) {
        Canvas(Modifier.fillMaxWidth().height(72.dp).hover { pointer = it }) {
            val barH = 28.dp.toPx()
            val gap = 2.dp.toPx()
            val usable = size.width - gap * (parts.size - 1).coerceAtLeast(0)
            var x = 0f
            var hit: Pair<BarPart, Offset>? = null
            parts.forEachIndexed { i, p ->
                val w = usable * (p.bytes.toFloat() / total)
                if (w > 0f) {
                    val r = CornerRadius(4.dp.toPx())
                    when {
                        parts.size == 1 -> drawRoundRect(p.color, Offset(x, 0f), Size(w, barH), r)
                        i == 0 || i == parts.lastIndex -> {
                            drawRoundRect(p.color, Offset(x, 0f), Size(w, barH), r)
                            val sq = minOf(w, 4.dp.toPx())
                            drawRect(p.color, Offset(if (i == 0) x + w - sq else x, 0f), Size(sq, barH))
                        }
                        else -> drawRect(p.color, Offset(x, 0f), Size(w, barH))
                    }
                    pointer?.let { pt -> if (pt.x in x..(x + w) && pt.y <= barH + 8.dp.toPx()) hit = p to Offset(pt.x, barH / 2) }
                }
                x += w + gap
            }
            hit?.let { (p, at) ->
                tooltip(tm, "${p.label}: ${formatBytes(p.bytes)} (${(p.bytes * 100 / total)} %)", at.copy(y = barH + 20.dp.toPx()))
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            parts.forEach { p ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.size(14.dp).background(p.color, RoundedCornerShape(3.dp)))
                    Column {
                        Text(p.label, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.text)
                        Text(formatBytes(p.bytes), style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
                    }
                }
            }
        }
    }
}

/** Before vs after: "Before" neutral, "After" series colour, both labelled with value + unit. */
@Composable
fun BeforeAfterBars(before: Double, after: Double, unit: String, lowerIsBetter: Boolean, modifier: Modifier = Modifier) {
    val max = maxOf(before, after).takeIf { it > 0 } ?: 1.0
    val better = if (lowerIsBetter) after < before else after > before
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(Triple("Before", before, ChartColors.neutral), Triple("After", after, ChartColors.series1)).forEach { (name, v, color) ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(name, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim, modifier = Modifier.width(64.dp))
                Canvas(Modifier.weight(1f).height(16.dp)) {
                    val bw = (size.width * (v / max)).toFloat().coerceAtLeast(4.dp.toPx())
                    drawRoundRect(color, Offset.Zero, Size(bw, size.height), CornerRadius(4.dp.toPx()))
                    drawRect(color, Offset.Zero, Size(minOf(bw, 4.dp.toPx()), size.height))
                }
                Text("${fmtValue(v)} $unit", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.text, modifier = Modifier.width(150.dp))
            }
        }
        Text(
            if (better) "Better than before" else if (before == after) "No change yet" else "Not better yet",
            style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
        )
    }
}

/** The "Show as table" view of a chart. */
@Composable
fun ChartTable(headers: List<String>, rows: List<List<String>>) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
            headers.forEach { Text(it, style = MaterialTheme.typography.labelLarge, color = Q2IColors.textDim, modifier = Modifier.weight(1f)) }
        }
        rows.forEach { r ->
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                r.forEach { Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)) }
            }
        }
    }
}
