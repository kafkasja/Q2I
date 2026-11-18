package dev.q2i.ui.files

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.q2i.core.Capture
import dev.q2i.core.Captures
import dev.q2i.core.formatBytes
import dev.q2i.ui.Choice
import dev.q2i.ui.EmptyState
import dev.q2i.ui.Q2IColors
import dev.q2i.ui.Space
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val monthFmt = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.UK)

fun CaptureFilter.matches(c: Capture): Boolean = when (this) {
    CaptureFilter.All -> true
    CaptureFilter.Photos -> !c.video
    CaptureFilter.Videos -> c.video
    is CaptureFilter.App -> c.pkg == pkg
}

/** Screenshots and recordings by month, with the apps they were taken in (KFM's media view, for a headset). */
@Composable
fun CapturesView(all: List<Capture>, s: FilesUiState, vm: FilesViewModel, grid: LazyGridState) {
    val zone = remember { ZoneId.systemDefault() }
    val top = remember(all) { Captures.topApps(all, 6) }
    val shown = remember(all, s.captureFilter) { all.filter { s.captureFilter.matches(it) } }
    val months = remember(shown) { Captures.byMonth(shown, zone) }
    val entries = remember(months) { months.flatMap { m -> m.second.map { it.entry } } }
    Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
        val summary = remember(all) {
            val (videos, photos) = all.partition { it.video }
            "${videos.size} videos, ${formatBytes(videos.sumOf { it.entry.bytes })}. ${photos.size} photos, ${formatBytes(photos.sumOf { it.entry.bytes })}."
        }
        Text(
            summary,
            style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
        )
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            Choice("All", s.captureFilter == CaptureFilter.All) { vm.setCaptureFilter(CaptureFilter.All) }
            Choice("Photos", s.captureFilter == CaptureFilter.Photos) { vm.setCaptureFilter(CaptureFilter.Photos) }
            Choice("Videos", s.captureFilter == CaptureFilter.Videos) { vm.setCaptureFilter(CaptureFilter.Videos) }
            top.forEach { (pkg, n) ->
                Choice("${s.label(pkg)} ($n)", s.captureFilter == CaptureFilter.App(pkg)) { vm.setCaptureFilter(CaptureFilter.App(pkg)) }
            }
        }
        if (shown.isEmpty()) {
            EmptyState("No captures here", "Press the Meta button and choose Camera to take a screenshot or start a recording.")
            return@Column
        }
        LazyVerticalGrid(
            GridCells.Adaptive(200.dp), state = grid, contentPadding = PaddingValues(bottom = Space.l),
            horizontalArrangement = Arrangement.spacedBy(Space.s), verticalArrangement = Arrangement.spacedBy(Space.s),
        ) {
            months.forEach { (month, list) ->
                item(key = "m-$month", span = { GridItemSpan(maxLineSpan) }) {
                    Text(
                        "${monthFmt.format(month)} · ${list.size}", style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(top = Space.m, bottom = Space.xs),
                    )
                }
                items(list, key = { it.entry.path }) { c -> CaptureTile(c, entries, s, vm) }
            }
        }
    }
}

@Composable
private fun CaptureTile(c: Capture, entries: List<dev.q2i.core.FileEntry>, s: FilesUiState, vm: FilesViewModel) {
    val e = c.entry
    val selected = e.path in s.selection.paths
    Column(
        Modifier.entryClick(selected, { vm.tap(e, entries) }, { vm.longPress(e) }).padding(Space.s),
        verticalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
        androidx.compose.foundation.layout.Box {
            FileThumb(e, 184.dp, square = false)
            if (s.selection.mode != SelectMode.NONE) androidx.compose.foundation.layout.Box(Modifier.padding(Space.s)) { SelectMark(selected) }
        }
        Row {
            Text(
                c.pkg?.let { s.label(it) } ?: "Unknown app", style = MaterialTheme.typography.bodyMedium, maxLines = 1,
                modifier = Modifier.weight(1f).padding(top = Space.s),
            )
            RowMenu(e, s, vm)
        }
    }
}
