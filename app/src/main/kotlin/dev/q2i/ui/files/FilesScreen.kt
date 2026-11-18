package dev.q2i.ui.files

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.q2i.core.FileEntry
import dev.q2i.core.FilePaths
import dev.q2i.core.FileSort
import dev.q2i.core.FileSortField
import dev.q2i.core.FileZone
import dev.q2i.core.OptId
import dev.q2i.core.formatBytes
import dev.q2i.core.sortEntries
import dev.q2i.ui.CleanupDialog
import dev.q2i.ui.EmptyState
import dev.q2i.ui.HealthUiState
import dev.q2i.ui.HealthViewModel
import dev.q2i.ui.LoadingState
import dev.q2i.ui.Panel
import dev.q2i.ui.PrimaryButton
import dev.q2i.ui.Q2IColors
import dev.q2i.ui.Q2IIcons
import dev.q2i.ui.Q2IType
import dev.q2i.ui.QuietButton
import dev.q2i.ui.Radius
import dev.q2i.ui.ReadOnly
import dev.q2i.ui.ReadOnlyNotice
import dev.q2i.ui.ScreenTitle
import dev.q2i.ui.SecondaryButton
import dev.q2i.ui.Section
import dev.q2i.ui.Segmented
import dev.q2i.ui.SmallTarget
import dev.q2i.ui.Space
import dev.q2i.ui.clickableSurface

/** The Files tab: places on the left, the current place on the right, viewers over the right side. */
@Composable
fun FilesScreen(
    vm: FilesViewModel,
    health: HealthUiState,
    healthVm: HealthViewModel,
    readOnly: ReadOnly?,
    onReconnect: (Boolean) -> Unit,
) {
    val s by vm.state.collectAsStateWithLifecycle()
    when (s.hasAccess) {
        null -> return LoadingState("Opening your files…")
        false -> return Column {
            ScreenTitle("Files")
            EmptyState(
                "Q2I needs access to your files",
                "Allow \"Access all files\" for Q2I to browse downloads, captures and game files. Nothing changes until you ask.",
                Q2IIcons.Folder,
            ) { PrimaryButton("Allow", onClick = vm::allowAccess) }
        }
        true -> Unit
    }
    BackHandler(enabled = vm.canGoBack(s)) { vm.back() }

    // Health's cleanup dialog runs here as it does on Overview; Files re-lists once it has finished.
    var awaitingCleanup by remember { mutableStateOf(false) }
    LaunchedEffect(health.busy, health.cleanup) {
        if (awaitingCleanup && health.cleanup == null && health.busy == null) {
            awaitingCleanup = false
            vm.refresh()
        }
    }
    LaunchedEffect(s.place) { if (s.place == Place.Storage || s.place == Place.Captures) healthVm.refresh() }
    val openCleanup: (OptId) -> Unit = { awaitingCleanup = true; healthVm.openCleanup(it) }

    Row(Modifier.fillMaxSize()) {
        PlacesColumn(s, vm)
        Spacer(Modifier.width(Space.xl))
        Box(Modifier.weight(1f).fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                when (val p = s.place) {
                    is Place.Folder -> FolderPane(p.path, s, vm, readOnly, onReconnect)
                    Place.Trash -> TrashPane(s, vm)
                    Place.Captures -> CapturesPane(s, vm, health, healthVm, openCleanup, readOnly, onReconnect)
                    Place.Storage -> StoragePane(s, vm, health, healthVm, openCleanup)
                    Place.Saves -> SavesPane(s, vm)
                }
            }
            s.viewer?.let { ViewerOverlay(it, s, vm) }
        }
    }
    FilesDialogHost(s, vm)
    health.cleanup?.let { CleanupDialog(it, healthVm) }
}

// ---- Folder ----

private fun folderTitle(path: String, s: FilesUiState): String = when (path) {
    FilePaths.ROOT -> "Headset storage"
    FilePaths.ANDROID_DATA -> "Apps' data"
    FilePaths.ANDROID_OBB -> "Game files"
    else -> FilePaths.appFolder(path)?.takeIf { FilePaths.appRoot(it.first, it.second) == path }?.second?.let { s.labels[it] }
        ?: FilePaths.name(path)
}

@Composable
private fun ColumnScope.FolderPane(dir: String, s: FilesUiState, vm: FilesViewModel, readOnly: ReadOnly?, onReconnect: (Boolean) -> Unit) {
    val appData = FilePaths.zone(dir) == FileZone.APP_DATA
    val all = (s.listing as? Section.Ready)?.value
    val visible = remember(all, s.sort, s.filter) { all?.let { l -> sortEntries(l.filter { s.filter.matches(it) }, s.sort) } }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    val list = rememberLazyListState()
    val grid = rememberLazyGridState()

    ScreenTitle(
        if (s.query.isNotEmpty()) "Search" else folderTitle(dir, s),
        when {
            s.query.isNotEmpty() -> if (s.searching) "Looking in ${FilesViewModel.placeName(dir)}…" else "${visible?.size ?: 0} found in ${FilesViewModel.placeName(dir)} and below"
            all != null -> FilesViewModel.items(all.size) + if (dir == FilePaths.ROOT) "" else " · ${FilesViewModel.placeName(dir)}"
            else -> null
        },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
            s.lastOp?.let { op -> SecondaryButton("Undo", enabled = s.busy == null, onClick = vm::undo) }
            ToolButton(Icons.Filled.Search, "Search", enabled = !appData, caption = if (appData) "Search works in your own files" else null) {
                searchOpen = !searchOpen
                if (!searchOpen) vm.setQuery("")
            }
            SortButton(s.sort, vm::setSort)
            ToolButton(if (s.grid) Q2IIcons.ViewList else Q2IIcons.Grid, if (s.grid) "List" else "Grid") { vm.setGrid(!s.grid) }
            ToolButton(Icons.Filled.Check, "Select", enabled = s.selection.mode == SelectMode.NONE) { vm.startSelect() }
            ToolButton(Icons.Filled.Add, "New folder", enabled = FilePaths.mayCreateIn(dir) && s.busy == null, onClick = vm::askNewFolder)
        }
    }
    Breadcrumb(dir, s, vm)
    Row(Modifier.fillMaxWidth().padding(vertical = Space.s), verticalAlignment = Alignment.CenterVertically) {
        Segmented(TypeFilter.entries.map { it.title }, s.filter.ordinal) { vm.setFilter(TypeFilter.entries[it]) }
        Spacer(Modifier.weight(1f))
        if (appData) Text("Search works in your own files", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
    }
    if (searchOpen && !appData) {
        OutlinedTextField(
            s.query, vm::setQuery, singleLine = true, textStyle = MaterialTheme.typography.bodyLarge,
            placeholder = { Text("Name contains…", style = MaterialTheme.typography.bodyLarge) },
            leadingIcon = { Icon(Icons.Filled.Search, null) },
            trailingIcon = { if (s.query.isNotEmpty()) QuietButton("Clear") { vm.setQuery("") } },
            modifier = Modifier.fillMaxWidth().padding(bottom = Space.s),
        )
    }
    if (appData && !s.bridgeConnected) ReadOnlyNotice(readOnly ?: dev.q2i.ui.ReadOnly("Needs Q2I's connection.", "Reconnect", true), onReconnect)
    BusyPanel(s)
    Box(Modifier.weight(1f).fillMaxWidth()) {
        when (val l = s.listing) {
            Section.Loading -> LoadingState("Reading ${FilesViewModel.placeName(dir).ifEmpty { "headset storage" }}…")
            is Section.Unavailable -> EmptyState("Needs Q2I's connection", "Android keeps app folders private; Q2I reads them through its connection.", Icons.Filled.Close)
            is Section.Failed -> EmptyState("Q2I couldn't open this folder", l.message.replaceFirstChar { it.uppercase() })
            is Section.Ready -> when {
                visible.isNullOrEmpty() && l.value.isEmpty() && s.query.isEmpty() -> EmptyState("This folder is empty", null, Q2IIcons.Folder) {
                    if (FilePaths.mayCreateIn(dir)) SecondaryButton("New folder", onClick = vm::askNewFolder)
                }
                visible.isNullOrEmpty() -> EmptyState("No files match", if (s.query.isNotEmpty()) "Try part of the name." else "Choose All to see every file.")
                s.grid -> FileGrid(visible, s, vm, grid)
                else -> FileRows(visible, s, vm, list, showParent = s.query.isNotEmpty())
            }
        }
    }
    SelectionBar(s, vm, visible.orEmpty())
}

@Composable
private fun Breadcrumb(dir: String, s: FilesUiState, vm: FilesViewModel) {
    val parts = buildList {
        var p: String? = dir
        while (p != null) { add(p); p = FilePaths.parent(p) }
    }.reversed()
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
        parts.forEachIndexed { i, p ->
            if (i > 0) Text("›", style = MaterialTheme.typography.titleMedium, color = Q2IColors.textDim, modifier = Modifier.padding(horizontal = Space.xs))
            val last = i == parts.lastIndex
            Text(
                folderTitle(p, s), style = MaterialTheme.typography.labelLarge, maxLines = 1,
                color = if (last) Q2IColors.text else Q2IColors.action,
                modifier = Modifier.heightIn(min = SmallTarget).clickableSurface(RoundedCornerShape(Radius.chip), enabled = !last) { vm.openFolder(p) }
                    .padding(horizontal = Space.m, vertical = Space.m),
            )
        }
    }
}

@Composable
private fun ToolButton(icon: ImageVector, label: String, enabled: Boolean = true, caption: String? = null, onClick: () -> Unit) {
    Row(
        Modifier.heightIn(min = SmallTarget).clickableSurface(RoundedCornerShape(Radius.chip), enabled = enabled, onClick = onClick)
            .padding(horizontal = Space.m, vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.s),
    ) {
        val color = if (enabled) Q2IColors.text else Q2IColors.textDim.copy(alpha = 0.6f)
        Icon(icon, caption, tint = color, modifier = Modifier.size(22.dp))
        Text(label, style = MaterialTheme.typography.labelMedium, color = color, maxLines = 1)
    }
}

private val sortChoices = listOf(
    "Name A to Z" to FileSort(FileSortField.NAME, false),
    "Name Z to A" to FileSort(FileSortField.NAME, true),
    "Newest first" to FileSort(FileSortField.DATE, true),
    "Oldest first" to FileSort(FileSortField.DATE, false),
    "Largest first" to FileSort(FileSortField.SIZE, true),
    "Smallest first" to FileSort(FileSortField.SIZE, false),
)

@Composable
private fun SortButton(sort: FileSort, set: (FileSort) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        ToolButton(Q2IIcons.Sort, sortChoices.firstOrNull { it.second == sort }?.first ?: "Sort") { open = true }
        DropdownMenu(open, { open = false }, containerColor = Q2IColors.surfaceRaised) {
            sortChoices.forEach { (label, value) ->
                DropdownMenuItem(
                    { Text(label, style = MaterialTheme.typography.bodyLarge) }, { open = false; set(value) },
                    trailingIcon = { if (value == sort) Icon(Icons.Filled.Check, "Current", tint = Q2IColors.action) },
                    modifier = Modifier.heightIn(min = 52.dp),
                )
            }
        }
    }
}

@Composable
private fun BusyPanel(s: FilesUiState) {
    val busy = s.busy ?: return
    Panel(Modifier.padding(bottom = Space.m), accent = Q2IColors.action, padding = Space.l) {
        Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
            LoadingState(busy)
            s.progress?.let { (done, total) ->
                Text("$done of $total", style = Q2IType.numberSmall, color = Q2IColors.textDim)
                LinearProgressIndicator(
                    progress = { if (total > 0) done.toFloat() / total else 0f },
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(3.dp)),
                    color = Q2IColors.action, trackColor = Q2IColors.outline, drawStopIndicator = {},
                )
            }
        }
    }
}

/** KFM's selection bar: count and size, the actions, and how to change the selection. */
@Composable
private fun SelectionBar(s: FilesUiState, vm: FilesViewModel, visible: List<FileEntry>) {
    val sel = s.selection
    if (sel.mode == SelectMode.NONE) return
    val paths = sel.paths.toList()
    val known = visible.associateBy { it.path }
    val bytes = paths.mapNotNull { known[it] }.filterNot { it.isDir }.sumOf { it.bytes }
    val idle = s.busy == null
    Panel(Modifier.padding(top = Space.m), padding = Space.l) {
        Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                Text(
                    "${paths.size} selected" + (if (bytes > 0) " · ${formatBytes(bytes)}" else ""),
                    style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f),
                )
                Text(
                    if (sel.mode == SelectMode.EDIT) "Tap an item to remove it from the selection" else "Tap items to add them",
                    style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Space.s), verticalAlignment = Alignment.CenterVertically) {
                PrimaryButton("Move to…", enabled = idle && paths.isNotEmpty()) { vm.pickDestination(paths, move = true) }
                SecondaryButton("Copy to…", enabled = idle && paths.isNotEmpty()) { vm.pickDestination(paths, move = false) }
                SecondaryButton("Move to trash", enabled = idle && paths.isNotEmpty()) { vm.askTrash(paths) }
                if (paths.size == 1) known[paths.first()]?.let { e -> QuietButton("Details") { vm.details(e) } }
                QuietButton("Select all", enabled = visible.isNotEmpty()) { vm.selectAll(visible.map { it.path }) }
                if (sel.mode == SelectMode.EDIT) QuietButton("Add more", onClick = vm::startSelect)
                else QuietButton("Edit selection", enabled = paths.isNotEmpty(), onClick = vm::editSelection)
                QuietButton("Clear all", enabled = paths.isNotEmpty(), onClick = vm::clearAll)
                QuietButton("Done", onClick = vm::doneSelecting)
            }
        }
    }
}

// ---- Trash, Captures, Storage ----

@Composable
private fun TrashPane(s: FilesUiState, vm: FilesViewModel) {
    val items = (s.trash as? Section.Ready)?.value
    ScreenTitle(
        "Trash",
        items?.let { "${FilesViewModel.items(it.size)} · ${formatBytes(it.sumOf { i -> i.bytes })}. Items are removed for good after 7 days." },
    ) {
        if (!items.isNullOrEmpty()) dev.q2i.ui.DangerButton("Empty trash", enabled = s.busy == null) { vm.askDeleteForever(items.map { it.id }, all = true) }
    }
    BusyPanel(s)
    when (val t = s.trash) {
        Section.Loading -> LoadingState("Reading the trash…")
        is Section.Failed -> EmptyState("Q2I couldn't read the trash", t.message)
        is Section.Unavailable -> EmptyState("Q2I couldn't read the trash", t.reason)
        is Section.Ready -> if (t.value.isEmpty()) {
            EmptyState("The trash is empty", "Files you move to the trash stay here for 7 days, so you can put them back.", Icons.Filled.Delete)
        } else {
            TrashList(t.value, vm, busy = s.busy != null)
        }
    }
}

/** Health's "Free up space" card, reused: its dialog deletes for good and records what was freed. */
@Composable
private fun CleanupPanel(health: HealthUiState, healthVm: HealthViewModel, openCleanup: (OptId) -> Unit, leftovers: Boolean) {
    val files = health.cards.firstOrNull { it.def.id == OptId.CLEAN_FILES }?.items.orEmpty()
    val left = health.cards.firstOrNull { it.def.id == OptId.CLEAN_LEFTOVERS }?.items.orEmpty()
    if (files.isEmpty() && !leftovers) return
    Panel(Modifier.padding(bottom = Space.m), accent = Q2IColors.caution, padding = Space.l) {
        Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
            if (files.isNotEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                    Text("Old recordings and downloads: ${formatBytes(files.sumOf { it.bytes })}", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    SecondaryButton("Review", enabled = health.busy == null) { openCleanup(OptId.CLEAN_FILES) }
                }
            }
            if (leftovers) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                    Text(
                        if (left.isEmpty()) "Leftovers from removed apps" else "Leftovers from removed apps: ${formatBytes(left.sumOf { it.bytes })}",
                        style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f),
                    )
                    if (left.isEmpty()) SecondaryButton("Find", enabled = health.busy == null && health.bridgeConnected, onClick = healthVm::scanLeftovers)
                    else SecondaryButton("Review", enabled = health.busy == null) { openCleanup(OptId.CLEAN_LEFTOVERS) }
                }
            }
            health.busy?.let { LoadingState(it) }
            Text("These are deleted for good, not moved to the trash.", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
        }
    }
}

@Composable
private fun ColumnScope.CapturesPane(
    s: FilesUiState, vm: FilesViewModel, health: HealthUiState, healthVm: HealthViewModel, openCleanup: (OptId) -> Unit,
    readOnly: ReadOnly?, onReconnect: (Boolean) -> Unit,
) {
    val grid = rememberLazyGridState()
    ScreenTitle("Captures", "Screenshots and recordings, by month") {
        s.lastOp?.let { op -> SecondaryButton("Undo", enabled = s.busy == null, onClick = vm::undo) }
    }
    CleanupPanel(health, healthVm, openCleanup, leftovers = false)
    RecordingQualityRow(readOnly, onReconnect)
    BusyPanel(s)
    Box(Modifier.weight(1f).fillMaxWidth()) {
        when (val c = s.captures) {
            Section.Loading -> LoadingState("Finding your captures…")
            is Section.Failed -> EmptyState("Q2I couldn't read your captures", c.message)
            is Section.Unavailable -> EmptyState("Q2I couldn't read your captures", c.reason)
            is Section.Ready -> CapturesView(c.value, s, vm, grid)
        }
    }
    val visible = remember(s.captures, s.captureFilter) {
        (s.captures as? Section.Ready)?.value.orEmpty().filter { s.captureFilter.matches(it) }.map { it.entry }
    }
    SelectionBar(s, vm, visible)
}

@Composable
private fun StoragePane(s: FilesUiState, vm: FilesViewModel, health: HealthUiState, healthVm: HealthViewModel, openCleanup: (OptId) -> Unit) {
    val list = rememberLazyListState()
    ScreenTitle("Storage", s.space?.let { "${formatBytes(it.freeBytes)} free of ${formatBytes(it.totalBytes)}" })
    BusyPanel(s)
    when (val u = s.storage) {
        Section.Loading -> LoadingState("Measuring…")
        is Section.Failed -> EmptyState("Q2I couldn't measure storage", u.message)
        is Section.Unavailable -> EmptyState("Q2I couldn't measure storage", u.reason)
        is Section.Ready -> StorageView(u.value, s, vm, list) { CleanupPanel(health, healthVm, openCleanup, leftovers = true) }
    }
}
