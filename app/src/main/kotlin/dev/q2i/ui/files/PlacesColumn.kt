package dev.q2i.ui.files

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.q2i.core.FilePaths
import dev.q2i.core.formatBytes
import dev.q2i.ui.Q2IColors
import dev.q2i.ui.Q2IIcons
import dev.q2i.ui.Q2IType
import dev.q2i.ui.Radius
import dev.q2i.ui.Section
import dev.q2i.ui.Space
import dev.q2i.ui.selectableSurface

/** KFM desktop's navigation pane: where things are, then the free space, always visible. */
@Composable
fun PlacesColumn(s: FilesUiState, vm: FilesViewModel, modifier: Modifier = Modifier) {
    val folder = s.folder
    fun inFolder(root: String, exact: Boolean = false) = folder != null && if (exact) folder == root else FilePaths.isUnder(folder, root)
    val r = FilePaths.ROOT
    Column(modifier.width(260.dp).fillMaxHeight()) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).selectableGroup(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val insideKnown = listOf(FilePaths.DOWNLOAD, FilePaths.ANDROID_DATA, FilePaths.ANDROID_OBB).any { inFolder(it) } ||
                s.pinned.any { inFolder(it) }
            PlaceRow("Headset storage", Icons.Filled.Home, folder != null && !insideKnown) { vm.openFolder(r) }
            PlaceRow("Download", Q2IIcons.Download, inFolder(FilePaths.DOWNLOAD)) { vm.openFolder(FilePaths.DOWNLOAD) }
            PlaceRow("Captures", Q2IIcons.Image, s.place == Place.Captures) { vm.open(Place.Captures) }
            PlaceRow("Storage", Q2IIcons.Storage, s.place == Place.Storage) { vm.open(Place.Storage) }
            PlaceRow("Saved games", Q2IIcons.Restore, s.place == Place.Saves) { vm.open(Place.Saves) }
            PlaceRow("Apps' data", Q2IIcons.Folder, inFolder(FilePaths.ANDROID_DATA), locked = !s.bridgeConnected) { vm.openFolder(FilePaths.ANDROID_DATA) }
            PlaceRow("Game files", Q2IIcons.Storage, inFolder(FilePaths.ANDROID_OBB), locked = !s.bridgeConnected) { vm.openFolder(FilePaths.ANDROID_OBB) }
            if (s.pinned.isNotEmpty()) {
                Text(
                    "Pinned", style = MaterialTheme.typography.labelMedium, color = Q2IColors.textDim,
                    modifier = Modifier.padding(start = Space.l, top = Space.m, bottom = Space.xs),
                )
                s.pinned.forEach { p -> PlaceRow(FilePaths.name(p), Q2IIcons.PushPin, inFolder(p, exact = true)) { vm.openFolder(p) } }
            }
            Spacer(Modifier.height(Space.m))
            val trashBytes = (s.trash as? Section.Ready)?.value?.sumOf { it.bytes }
            PlaceRow("Trash", Icons.Filled.Delete, s.place == Place.Trash, caption = trashBytes?.takeIf { it > 0 }?.let(::formatBytes)) { vm.open(Place.Trash) }
        }
        s.space?.let { sp ->
            Column(Modifier.padding(start = Space.l, end = Space.l, top = Space.m), verticalArrangement = Arrangement.spacedBy(Space.s)) {
                val used = (sp.totalBytes - sp.freeBytes).coerceAtLeast(0)
                LinearProgressIndicator(
                    progress = { if (sp.totalBytes > 0) used.toFloat() / sp.totalBytes else 0f },
                    modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
                    color = if (sp.freeBytes < 5_000_000_000) Q2IColors.caution else Q2IColors.action,
                    trackColor = Q2IColors.outline,
                    drawStopIndicator = {},
                )
                Text("${formatBytes(sp.freeBytes)} free of ${formatBytes(sp.totalBytes)}", style = Q2IType.numberSmall, color = Q2IColors.textDim)
            }
        }
    }
}

@Composable
private fun PlaceRow(title: String, icon: ImageVector, selected: Boolean, locked: Boolean = false, caption: String? = null, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp)
            .selectableSurface(selected, RoundedCornerShape(Radius.row), if (selected) Q2IColors.action.copy(alpha = 0.16f) else Q2IColors.surface.copy(alpha = 0f), role = Role.Tab, onClick = onClick)
            .padding(horizontal = Space.l),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.m),
    ) {
        Icon(icon, null, tint = if (selected) Q2IColors.action else Q2IColors.textDim, modifier = Modifier.size(22.dp))
        Text(
            title, style = MaterialTheme.typography.bodyLarge, color = if (selected) Q2IColors.text else Q2IColors.text.copy(alpha = 0.9f),
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
        )
        if (locked) Icon(Icons.Filled.Lock, "Needs Q2I's connection", tint = Q2IColors.textDim, modifier = Modifier.size(18.dp))
        caption?.let { Text(it, style = Q2IType.numberSmall, color = Q2IColors.textDim) }
    }
}
