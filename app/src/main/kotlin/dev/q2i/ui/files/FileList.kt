package dev.q2i.ui.files

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.q2i.container
import dev.q2i.core.FileEntry
import dev.q2i.core.FileKind
import dev.q2i.core.FilePaths
import dev.q2i.core.Trash
import dev.q2i.core.TrashEntry
import dev.q2i.core.formatBytes
import dev.q2i.ui.AppIcon
import dev.q2i.ui.DangerButton
import dev.q2i.ui.PrimaryButton
import dev.q2i.ui.Q2IColors
import dev.q2i.ui.Q2IIcons
import dev.q2i.ui.Q2IType
import dev.q2i.ui.QuietButton
import dev.q2i.ui.Radius
import dev.q2i.ui.Space
import dev.q2i.ui.pointerSurface
import java.time.Duration
import java.time.Instant

fun kindIcon(e: FileEntry): ImageVector = when (e.kind) {
    FileKind.FOLDER -> Q2IIcons.Folder
    FileKind.IMAGE -> Q2IIcons.Image
    FileKind.VIDEO -> Q2IIcons.Movie
    FileKind.AUDIO -> Q2IIcons.MusicNote
    FileKind.APK, FileKind.SPLIT_APK -> Q2IIcons.Android
    FileKind.OBB -> Q2IIcons.Storage
    FileKind.ARCHIVE -> Q2IIcons.Archive
    FileKind.TEXT, FileKind.OTHER -> Q2IIcons.Description
}

/** Thumbnail for pictures, videos and APKs in shared storage; the app's icon for its own folder; else the kind icon. */
@Composable
fun FileThumb(e: FileEntry, size: Dp, square: Boolean = true) {
    val pkg = appRootPackage(e)
    if (pkg != null) return AppIcon(pkg, size)
    val context = LocalContext.current
    val thumbs = context.container.thumbnails
    val wants = !e.isDir && (e.kind == FileKind.IMAGE || e.kind == FileKind.VIDEO || e.kind == FileKind.APK)
    val bmp by produceState<ImageBitmap?>(if (wants) thumbs.cached(e) else null, e.path, e.modifiedEpochS) {
        if (wants && value == null) value = thumbs.thumbnail(e)
    }
    val shape = RoundedCornerShape(if (size > 60.dp) Radius.row else 10.dp)
    val m = if (square) Modifier.size(size) else Modifier.fillMaxWidth().aspectRatio(1f)
    Box(m.clip(shape).background(Q2IColors.surfaceRaised), contentAlignment = Alignment.Center) {
        val b = bmp
        if (b != null) {
            Image(b, null, Modifier.fillMaxSize(), contentScale = if (e.kind == FileKind.APK) ContentScale.Fit else ContentScale.Crop)
            if (e.kind == FileKind.VIDEO) {
                Icon(Icons.Filled.PlayArrow, null, tint = Q2IColors.text, modifier = Modifier.size(size / 3).background(Q2IColors.bg.copy(alpha = 0.6f), CircleShape))
            }
        } else {
            Icon(kindIcon(e), null, tint = if (e.isDir) Q2IColors.action else Q2IColors.textDim, modifier = Modifier.size(size * 0.55f))
        }
    }
}

/** The package of an `Android/data/<pkg>` or `Android/obb/<pkg>` folder itself, else null. */
fun appRootPackage(e: FileEntry): String? =
    FilePaths.appFolder(e.path)?.takeIf { e.isDir && FilePaths.appRoot(it.first, it.second) == e.path }?.second

fun entryCaption(e: FileEntry, label: String?): String = when {
    e.isLink -> "Link"
    e.isDir && label != null -> label
    e.isDir -> "Folder · ${shortDate(e.modifiedEpochS)}"
    else -> "${formatBytes(e.bytes)} · ${shortDate(e.modifiedEpochS)}"
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun Modifier.entryClick(selected: Boolean, onClick: () -> Unit, onLongClick: () -> Unit): Modifier {
    val src = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(Radius.row)
    return pointerSurface(shape, src, if (selected) Q2IColors.action.copy(alpha = 0.16f) else Q2IColors.surface)
        .combinedClickable(interactionSource = src, indication = ripple(), role = Role.Button, onClick = onClick, onLongClick = onLongClick)
}

@Composable
fun FileRows(entries: List<FileEntry>, s: FilesUiState, vm: FilesViewModel, list: LazyListState, showParent: Boolean) {
    LazyColumn(state = list, verticalArrangement = Arrangement.spacedBy(Space.xs), contentPadding = PaddingValues(bottom = Space.l)) {
        items(entries, key = { it.path }) { e ->
            val selected = e.path in s.selection.paths
            val pkg = appRootPackage(e)
            Row(
                Modifier.fillMaxWidth().heightIn(min = 64.dp).entryClick(selected, { vm.tap(e, entries) }, { vm.longPress(e) })
                    .padding(start = Space.m, end = Space.xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.m),
            ) {
                if (s.selection.mode != dev.q2i.ui.files.SelectMode.NONE) SelectMark(selected)
                FileThumb(e, 40.dp)
                Column(Modifier.weight(1f).padding(vertical = Space.s)) {
                    Text(e.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                    Text(
                        if (showParent) FilesViewModel.placeName(FilePaths.parent(e.path) ?: FilePaths.ROOT) else entryCaption(e, pkg?.let { s.labels[it] }),
                        style = Q2IType.numberSmall, color = Q2IColors.textDim, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!FilePaths.mayModify(e.path) && e.isDir && FilePaths.zone(e.path) == dev.q2i.core.FileZone.APP_DATA) {
                    Icon(Icons.Filled.Lock, "Kept unchanged", tint = Q2IColors.textDim, modifier = Modifier.size(20.dp))
                }
                RowMenu(e, s, vm)
            }
        }
    }
}

@Composable
fun FileGrid(entries: List<FileEntry>, s: FilesUiState, vm: FilesViewModel, grid: LazyGridState) {
    LazyVerticalGrid(
        GridCells.Adaptive(160.dp), state = grid, contentPadding = PaddingValues(bottom = Space.l),
        horizontalArrangement = Arrangement.spacedBy(Space.s), verticalArrangement = Arrangement.spacedBy(Space.s),
    ) {
        items(entries, key = { it.path }) { e ->
            val selected = e.path in s.selection.paths
            Column(
                Modifier.entryClick(selected, { vm.tap(e, entries) }, { vm.longPress(e) }).padding(Space.s),
                verticalArrangement = Arrangement.spacedBy(Space.xs),
            ) {
                Box {
                    FileThumb(e, 144.dp, square = false)
                    if (s.selection.mode != SelectMode.NONE) Box(Modifier.padding(Space.s)) { SelectMark(selected) }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(e.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.MiddleEllipsis, modifier = Modifier.weight(1f))
                    RowMenu(e, s, vm)
                }
            }
        }
    }
}

@Composable
fun SelectMark(selected: Boolean) {
    Box(
        Modifier.size(28.dp).clip(CircleShape)
            .background(if (selected) Q2IColors.action else Q2IColors.bg.copy(alpha = 0.7f))
            .then(if (selected) Modifier else Modifier.padding(2.dp).clip(CircleShape).background(Q2IColors.surfaceRaised)),
        contentAlignment = Alignment.Center,
    ) { if (selected) Icon(Icons.Filled.Check, "Selected", tint = Q2IColors.onAction, modifier = Modifier.size(20.dp)) }
}

/** KFM's ⋮ menu order: Open, Rename, Duplicate, Copy to, Move to, Move to trash, Pin, Details. Unavailable items say why. */
@Composable
fun RowMenu(e: FileEntry, s: FilesUiState, vm: FilesViewModel) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton({ open = true }, Modifier.size(48.dp)) { Icon(Icons.Filled.MoreVert, "More for ${e.name}", tint = Q2IColors.textDim) }
        DropdownMenu(open, { open = false }, containerColor = Q2IColors.surfaceRaised) {
            val modify = FilePaths.modifyRefusal(e.path)
            val parent = FilePaths.parent(e.path)
            val create = if (parent == null) "Q2I keeps this folder in place" else FilePaths.createRefusal(parent)
            fun item(label: String, why: String? = null, action: () -> Unit) = @Composable {
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(label, style = MaterialTheme.typography.bodyLarge)
                            if (why != null) Text(why, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
                        }
                    },
                    enabled = why == null && s.busy == null,
                    onClick = { open = false; action() },
                    modifier = Modifier.heightIn(min = 52.dp),
                )
            }
            item("Open") { vm.openEntry(e) }()
            if (s.folder == null || s.query.isNotEmpty()) item("Show in folder") { FilePaths.parent(e.path)?.let(vm::openFolder) }()
            item("Rename", modify) { vm.askRename(e.path) }()
            item("Duplicate", if (e.isLink) "Links are not copied" else create) { vm.duplicate(e.path) }()
            item("Copy to…", if (e.isLink) "Links are not copied" else null) { vm.pickDestination(listOf(e.path), move = false) }()
            item("Move to…", modify) { vm.pickDestination(listOf(e.path), move = true) }()
            item("Move to trash", modify) { vm.askTrash(listOf(e.path)) }()
            if (e.isDir) item(if (e.path in s.pinned) "Unpin folder" else "Pin folder") { vm.togglePin(e.path) }()
            item("Details") { vm.details(e) }()
        }
    }
}

// ---- Trash ----

@Composable
fun TrashList(items: List<TrashEntry>, vm: FilesViewModel, busy: Boolean) {
    val now = Instant.now()
    LazyColumn(verticalArrangement = Arrangement.spacedBy(Space.xs), contentPadding = PaddingValues(bottom = Space.l)) {
        items(items, key = { it.id }) { t ->
            val entry = FileEntry(t.path, t.isDir, t.bytes, 0)
            val deleted = runCatching { Instant.parse(t.deletedAt) }.getOrNull()
            val left = Trash.expiresAt(t)?.let { Duration.between(now, it).toDays().coerceAtLeast(0) }
            Row(
                Modifier.fillMaxWidth().heightIn(min = 72.dp).background(Q2IColors.surface, RoundedCornerShape(Radius.row))
                    .padding(horizontal = Space.m, vertical = Space.s),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.m),
            ) {
                Icon(kindIcon(entry), null, tint = Q2IColors.textDim, modifier = Modifier.size(32.dp))
                Column(Modifier.weight(1f)) {
                    Text(t.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                    Text(
                        "From ${t.originalPath?.let { FilesViewModel.placeName(FilePaths.parent(it) ?: FilePaths.ROOT) } ?: "an unknown folder (restores to Download)"}" +
                            (if (t.bytes > 0) " · ${formatBytes(t.bytes)}" else ""),
                        style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        listOfNotNull(
                            deleted?.let { "Deleted ${dev.q2i.core.relativeTime(it, now)}" },
                            left?.let { if (it < 1) "removed today" else "removed in ${if (it == 1L) "1 day" else "$it days"}" },
                        ).joinToString(" · "),
                        style = Q2IType.numberSmall, color = Q2IColors.textDim,
                    )
                }
                PrimaryButton("Restore", enabled = !busy) { vm.restore(listOf(t.id)) }
                QuietButton("Delete forever", enabled = !busy, color = Q2IColors.danger) { vm.askDeleteForever(listOf(t.id)) }
            }
        }
    }
}

@Composable
fun EmptyTrashButton(enabled: Boolean, onClick: () -> Unit) = DangerButton("Empty trash", enabled = enabled, onClick = onClick)
