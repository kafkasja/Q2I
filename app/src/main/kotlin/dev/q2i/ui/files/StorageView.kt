package dev.q2i.ui.files

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.q2i.core.AndroidRoot
import dev.q2i.core.FilePaths
import dev.q2i.core.formatBytes
import dev.q2i.ui.AppIcon
import dev.q2i.ui.Q2IColors
import dev.q2i.ui.Q2IType
import dev.q2i.ui.Radius
import dev.q2i.ui.SectionHeader
import dev.q2i.ui.Space
import dev.q2i.ui.clickableSurface

/** What fills the headset: categories of your files, then every app with its data and game files. */
@Composable
fun StorageView(u: StorageUi, s: FilesUiState, vm: FilesViewModel, list: LazyListState, header: @Composable () -> Unit) {
    val largest = (u.categories.map { it.bytes } + u.apps.map { it.total }).maxOrNull()?.coerceAtLeast(1) ?: 1
    LazyColumn(state = list, verticalArrangement = Arrangement.spacedBy(Space.xs), contentPadding = PaddingValues(bottom = Space.l)) {
        item(key = "header") { header() }
        item(key = "files") { SectionHeader("Your files", "Tap a row to open its folder", Modifier.padding(top = Space.s)) }
        items(u.categories, key = { "c-" + it.title }) { c ->
            UsageRow(c.title, null, c.bytes, largest, onClick = { vm.openFolder(c.path) })
        }
        item(key = "apps") {
            SectionHeader(
                "Apps",
                if (u.folderSizes) "Largest first. Data holds settings and saves; game files are the large downloads."
                else "Largest first. With the system connection, Q2I also shows each app's data and game files.",
                Modifier.padding(top = Space.l),
            )
        }
        items(u.apps, key = { "a-" + it.pkg }) { a ->
            val caption = listOfNotNull(
                a.dataBytes?.let { "Data ${formatBytes(it)}" },
                a.obbBytes?.takeIf { it > 0 }?.let { "Game files ${formatBytes(it)}" },
            ).joinToString(" · ").ifEmpty { null }
            UsageRow(a.label, caption, a.total, largest, pkg = a.pkg) {
                var open by remember { mutableStateOf(false) }
                Box {
                    IconButton({ open = true }, Modifier.size(48.dp)) { Icon(Icons.Filled.MoreVert, "More for ${a.label}", tint = Q2IColors.textDim) }
                    DropdownMenu(open, { open = false }, containerColor = Q2IColors.surfaceRaised) {
                        DropdownMenuItem({ Text("Open data folder", style = MaterialTheme.typography.bodyLarge) }, {
                            open = false; vm.openFolder(FilePaths.appRoot(AndroidRoot.DATA, a.pkg))
                        }, enabled = s.bridgeConnected && (a.dataBytes ?: 0) > 0)
                        DropdownMenuItem({ Text("Open game files", style = MaterialTheme.typography.bodyLarge) }, {
                            open = false; vm.openFolder(FilePaths.appRoot(AndroidRoot.OBB, a.pkg))
                        }, enabled = s.bridgeConnected && (a.obbBytes ?: 0) > 0)
                        DropdownMenuItem({ Text("Uninstall…", style = MaterialTheme.typography.bodyLarge) }, { open = false; vm.uninstall(a.pkg) })
                    }
                }
            }
        }
    }
}

@Composable
private fun UsageRow(
    title: String,
    caption: String?,
    bytes: Long,
    largest: Long,
    pkg: String? = null,
    onClick: (() -> Unit)? = null,
    trailing: @Composable () -> Unit = {},
) {
    val shape = RoundedCornerShape(Radius.row)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp)
            .then(if (onClick != null) Modifier.clickableSurface(shape, Q2IColors.surface, onClick = onClick) else Modifier.background(Q2IColors.surface, shape))
            .padding(horizontal = Space.l, vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.m),
    ) {
        if (pkg != null) AppIcon(pkg, 40.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(formatBytes(bytes), style = Q2IType.numberSmall, color = Q2IColors.text)
            }
            // The bar is relative to the largest row, so rows compare at a glance.
            Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(Q2IColors.outline.copy(alpha = 0.5f))) {
                Box(Modifier.fillMaxWidth((bytes.toFloat() / largest).coerceIn(0f, 1f)).height(6.dp).background(Q2IColors.action))
            }
            caption?.let { Text(it, style = Q2IType.numberSmall, color = Q2IColors.textDim) }
        }
        trailing()
    }
}
