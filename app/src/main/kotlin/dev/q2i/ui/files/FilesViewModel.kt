package dev.q2i.ui.files

import android.app.Application
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.compose.runtime.Immutable
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.q2i.bridge.BridgeState
import dev.q2i.container
import dev.q2i.core.AndroidRoot
import dev.q2i.core.ApkInstall
import dev.q2i.core.Capture
import dev.q2i.core.FileEntry
import dev.q2i.core.FileFailure
import dev.q2i.core.FileKind
import dev.q2i.core.FileListing
import dev.q2i.core.FileOpResult
import dev.q2i.core.FilePaths
import dev.q2i.core.FileSort
import dev.q2i.core.FileZone
import dev.q2i.core.SourceKind
import dev.q2i.core.TrashEntry
import dev.q2i.core.formatBytes
import dev.q2i.files.ApkInfo
import dev.q2i.files.BatchResult
import dev.q2i.files.StorageSpace
import dev.q2i.ui.Section
import dev.q2i.ui.UiPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

sealed interface Place {
    data class Folder(val path: String) : Place
    data object Captures : Place
    data object Storage : Place
    data object Trash : Place
    /** Q2I's game save backups (SavesView). */
    data object Saves : Place
    // Parts 6 and 7 add Saves and Mods.
}

enum class SelectMode { NONE, SELECT, EDIT }

/** KFM's rule: in Select mode tapping only adds, in Edit selection mode tapping removes. [cleared] backs "Clear all" for Undo. */
data class Selection(val mode: SelectMode = SelectMode.NONE, val paths: Set<String> = emptySet(), val cleared: Set<String>? = null)

enum class TypeFilter(val title: String) { ALL("All"), PICTURES("Pictures"), VIDEOS("Videos"), APPS("Apps"), DOCUMENTS("Documents") }

fun TypeFilter.matches(e: FileEntry): Boolean = e.isDir || when (this) {
    TypeFilter.ALL -> true
    TypeFilter.PICTURES -> e.kind == FileKind.IMAGE
    TypeFilter.VIDEOS -> e.kind == FileKind.VIDEO
    TypeFilter.APPS -> e.kind == FileKind.APK || e.kind == FileKind.OBB || e.kind == FileKind.SPLIT_APK
    TypeFilter.DOCUMENTS -> e.kind == FileKind.TEXT || e.kind == FileKind.ARCHIVE || e.kind == FileKind.OTHER || e.kind == FileKind.AUDIO
}

sealed interface UndoableOp {
    val text: String
    /** new path → old parent folder. */
    data class Moved(override val text: String, val moves: List<Pair<String, String>>) : UndoableOp
    data class Renamed(override val text: String, val from: String, val to: String) : UndoableOp
    data class Trashed(override val text: String, val ids: List<String>) : UndoableOp
    /** Undo moves the copies to the trash. */
    data class Copied(override val text: String, val created: List<String>) : UndoableOp
}

/** What a file is, in plain words (Details sheet). [careful]: removing it can affect an app. */
data class Explanation(val text: String, val careful: Boolean)

sealed interface FilesDialog {
    data class NewFolder(val parent: String) : FilesDialog
    data class Rename(val path: String) : FilesDialog
    data class PickDestination(val paths: List<String>, val move: Boolean, val browsing: String, val folders: Section<List<FileEntry>>) : FilesDialog
    data class ConfirmTrash(val paths: List<String>, val bytes: Long?, val appDataWarning: String?) : FilesDialog
    data class Details(
        val entry: FileEntry,
        val explanation: Explanation?,
        val owner: String?,
        val ownerLabel: String?,
        val measured: Long? = null,
        val measuring: Boolean = false,
    ) : FilesDialog
    data class Apk(val path: String, val info: Section<ApkInfo>) : FilesDialog
    data class ConfirmDeleteForever(val ids: List<String>, val bytes: Long, val all: Boolean) : FilesDialog
}

sealed interface ViewerTarget {
    /** [paths]: the folder's pictures for next/previous; [files] what is read (a staged copy for Android/data). */
    data class Image(val paths: List<String>, val index: Int, val files: List<String> = paths) : ViewerTarget
    data class Video(val path: String, val file: String = path) : ViewerTarget
    data class Text(val path: String, val file: String = path) : ViewerTarget
}

data class FilesMessage(val id: Long, val text: String, val actionLabel: String? = null, val action: (() -> Unit)? = null)

sealed interface FilesEvent {
    data object OpenAllFilesAccess : FilesEvent
    data class View(val uri: Uri, val mime: String, val ext: String) : FilesEvent
    data class InstallWithSystem(val uri: Uri) : FilesEvent
    /** Recordings, screenshots or downloads changed: Health's cleanup cards are out of date. */
    data object StorageChanged : FilesEvent
    data object PackagesChanged : FilesEvent
    data class Uninstall(val pkg: String) : FilesEvent
}

sealed interface CaptureFilter {
    data object All : CaptureFilter
    data object Photos : CaptureFilter
    data object Videos : CaptureFilter
    data class App(val pkg: String) : CaptureFilter
}

data class StorageCategory(val title: String, val path: String, val bytes: Long)
data class AppStorage(val pkg: String, val label: String, val bytes: Long?, val dataBytes: Long?, val obbBytes: Long?) {
    /** StorageStats already counts Android/obb in appBytes and Android/data in dataBytes (same storage device). */
    val total: Long get() = bytes ?: ((dataBytes ?: 0) + (obbBytes ?: 0))
}
data class StorageUi(val categories: List<StorageCategory>, val apps: List<AppStorage>, val folderSizes: Boolean)

@Immutable
data class FilesUiState(
    val hasAccess: Boolean? = null,
    val bridgeConnected: Boolean = false,
    val place: Place = Place.Folder(FilePaths.ROOT),
    val back: List<Place> = emptyList(),
    val listing: Section<List<FileEntry>> = Section.Loading,
    val sort: FileSort = FileSort(),
    val filter: TypeFilter = TypeFilter.ALL,
    val grid: Boolean = false,
    val query: String = "",
    val searching: Boolean = false,
    val selection: Selection = Selection(),
    val busy: String? = null,
    val progress: Pair<Int, Int>? = null,
    val lastOp: UndoableOp? = null,
    val dialog: FilesDialog? = null,
    val viewer: ViewerTarget? = null,
    val space: StorageSpace? = null,
    val pinned: List<String> = emptyList(),
    val trash: Section<List<TrashEntry>> = Section.Loading,
    val captures: Section<List<Capture>> = Section.Loading,
    val captureFilter: CaptureFilter = CaptureFilter.All,
    val storage: Section<StorageUi> = Section.Loading,
    /** Package → label for folders, captures and storage rows. */
    val labels: Map<String, String> = emptyMap(),
    val message: FilesMessage? = null,
) {
    val folder: String? get() = (place as? Place.Folder)?.path
    fun label(pkg: String): String = labels[pkg] ?: pkg
}

class FilesViewModel(app: Application) : AndroidViewModel(app) {
    private val c = app.container
    private val repo = c.files
    private val _state = MutableStateFlow(FilesUiState())
    val state: StateFlow<FilesUiState> = _state
    private val _events = MutableSharedFlow<FilesEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<FilesEvent> = _events

    /** Serialises every change (KFM's serial lock). Listings don't take it. */
    private val opLock = Mutex()
    private var loadJob: Job? = null
    private var searchJob: Job? = null
    private var messageId = 0L
    private var tipShown = false

    init {
        viewModelScope.launch {
            c.bridge.state.collect { b ->
                val connected = b is BridgeState.Connected
                val was = _state.value.bridgeConnected
                _state.update { it.copy(bridgeConnected = connected) }
                if (connected != was && _state.value.folder?.let { FilePaths.zone(it) == FileZone.APP_DATA } == true) load()
            }
        }
        viewModelScope.launch {
            val pinned = withContext(Dispatchers.IO) { UiPrefs.readPinned(getApplication()) }
            _state.update { it.copy(pinned = pinned) }
        }
    }

    // ---- Lifecycle ----

    /** The Files tab became visible: re-check access, purge the trash, clear staging, reload. */
    fun onEnter() {
        viewModelScope.launch {
            val access = withContext(Dispatchers.IO) { repo.hasAccess() }
            _state.update { it.copy(hasAccess = access, bridgeConnected = repo.bridgeConnected()) }
            if (!access) return@launch
            opLock.withLock {
                try {
                    val purged = repo.purgeExpired()
                    repo.clearStaging()
                    val items = repo.trashItems()
                    _state.update { it.copy(trash = Section.Ready(items, SourceKind.APP)) }
                    if (purged > 0) message("Removed ${items(purged)} older than 7 days from the trash")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    message("Q2I couldn't tidy its trash: ${e.message ?: e::class.simpleName}")
                }
            }
            load()
        }
    }

    fun allowAccess() {
        _events.tryEmit(FilesEvent.OpenAllFilesAccess)
    }

    fun refresh() = load()

    private fun refreshSpace() {
        viewModelScope.launch { _state.update { it.copy(space = withContext(Dispatchers.IO) { runCatching { repo.space() }.getOrNull() }) } }
    }

    private fun load() {
        loadJob?.cancel()
        refreshSpace()
        val s = _state.value
        if (s.hasAccess != true) return
        loadJob = viewModelScope.launch {
            when (val p = s.place) {
                is Place.Folder -> loadFolder(p.path)
                Place.Trash -> {
                    _state.update { it.copy(trash = if (it.trash is Section.Ready) it.trash else Section.Loading) }
                    val items = runCatching { repo.trashItems() }
                    _state.update { it.copy(trash = items.fold({ v -> Section.Ready(v, SourceKind.APP) }, { e -> Section.Failed(e.message ?: "Could not read the trash") })) }
                }
                Place.Captures -> loadCaptures()
                Place.Storage -> loadStorage()
                Place.Saves -> Unit // SavesViewModel reads its own list.
            }
        }
    }

    private suspend fun loadFolder(dir: String) {
        if (_state.value.query.isNotBlank()) return runSearch(dir, _state.value.query)
        _state.update { it.copy(listing = if (it.listing is Section.Ready && it.folder == dir) it.listing else Section.Loading) }
        val r = repo.list(dir)
        if (_state.value.folder != dir) return
        val listing: Section<List<FileEntry>> = when (r) {
            is FileOpResult.Ok -> Section.Ready(r.value.filterNot { hidden(it.path) }, if (FilePaths.zone(dir) == FileZone.APP_DATA) SourceKind.BRIDGE else SourceKind.APP)
            is FileOpResult.Failed -> if (r.failure == FileFailure.NEEDS_BRIDGE) Section.Unavailable(failureText(r)) else Section.Failed(failureText(r))
        }
        _state.update { it.copy(listing = listing) }
        (listing as? Section.Ready)?.value?.mapNotNull { FilePaths.appFolder(it.path)?.second }?.let(::ensureLabels)
    }

    /** Q2I's trash and staging folders are reached through Trash, not the folder list. */
    private fun hidden(path: String) = path == FilePaths.TRASH_DIR || path == FilePaths.STAGING_DIR

    private fun ensureLabels(pkgs: Collection<String>) {
        val missing = pkgs.filter { it !in _state.value.labels }.distinct()
        if (missing.isEmpty()) return
        viewModelScope.launch {
            val found = withContext(Dispatchers.IO) { missing.associateWith { c.healthRepo.label(it) } }
            _state.update { it.copy(labels = it.labels + found) }
        }
    }

    // ---- Navigation ----

    fun open(place: Place) {
        _state.update { s ->
            if (s.place == place) return@update s
            s.copy(place = place, back = (s.back + s.place).takeLast(MAX_BACK), query = "", searching = false, listing = Section.Loading)
        }
        load()
    }

    fun openFolder(path: String) = FilePaths.checked(path)?.let { open(Place.Folder(it)) }

    /** True when Back has something to do in Files. */
    fun canGoBack(s: FilesUiState = _state.value): Boolean =
        s.viewer != null || s.selection.mode != SelectMode.NONE || s.query.isNotEmpty() || s.back.isNotEmpty() ||
            (s.folder != null && s.folder != FilePaths.ROOT)

    /** KFM's order: viewer → Edit → Select → search → up a folder → previous place. */
    fun back() {
        val s = _state.value
        when {
            s.viewer != null -> closeViewer()
            s.selection.mode == SelectMode.EDIT -> _state.update { it.copy(selection = it.selection.copy(mode = SelectMode.SELECT)) }
            s.selection.mode == SelectMode.SELECT -> _state.update { it.copy(selection = Selection()) }
            s.query.isNotEmpty() -> setQuery("")
            s.folder != null && s.folder != FilePaths.ROOT -> {
                val up = s.folder?.let(FilePaths::parent) ?: FilePaths.ROOT
                _state.update { it.copy(place = Place.Folder(up)) }
                load()
            }
            s.back.isNotEmpty() -> {
                _state.update { it.copy(place = it.back.last(), back = it.back.dropLast(1), listing = Section.Loading) }
                load()
            }
        }
    }

    fun setSort(sort: FileSort) = _state.update { it.copy(sort = sort) }
    fun setFilter(f: TypeFilter) = _state.update { it.copy(filter = f) }
    fun setGrid(grid: Boolean) = _state.update { it.copy(grid = grid) }

    fun setQuery(q: String) {
        _state.update { it.copy(query = q) }
        searchJob?.cancel()
        val dir = _state.value.folder ?: return
        if (q.isBlank()) {
            _state.update { it.copy(searching = false) }
            load()
            return
        }
        searchJob = viewModelScope.launch {
            delay(300)
            runSearch(dir, q)
        }
    }

    private suspend fun runSearch(dir: String, q: String) {
        if (FilePaths.zone(dir) != FileZone.SHARED) return
        _state.update { it.copy(searching = true) }
        val found = repo.search(dir, q)
        if (_state.value.query == q && _state.value.folder == dir) {
            _state.update { it.copy(listing = Section.Ready(found, SourceKind.APP), searching = false) }
        }
    }

    // ---- Selection (KFM B6) ----

    fun startSelect() = _state.update { it.copy(selection = it.selection.copy(mode = SelectMode.SELECT)) }

    fun editSelection() = _state.update { it.copy(selection = it.selection.copy(mode = SelectMode.EDIT)) }

    fun doneSelecting() = _state.update { it.copy(selection = Selection()) }

    fun selectAll(paths: List<String>) = _state.update { it.copy(selection = it.selection.copy(mode = SelectMode.SELECT, paths = it.selection.paths + paths)) }

    fun clearAll() {
        val old = _state.value.selection.paths
        if (old.isEmpty()) return
        _state.update { it.copy(selection = it.selection.copy(paths = emptySet(), cleared = old)) }
        message("Selection cleared", "Undo") {
            _state.update { s -> s.copy(selection = s.selection.copy(mode = SelectMode.SELECT, paths = s.selection.paths + old, cleared = null)) }
        }
    }

    fun longPress(e: FileEntry) =
        _state.update { it.copy(selection = it.selection.copy(mode = if (it.selection.mode == SelectMode.EDIT) SelectMode.EDIT else SelectMode.SELECT, paths = it.selection.paths + e.path)) }

    /** A tap on a row: open it, or add to (Select) / remove from (Edit) the selection. Tapping again never unselects in Select mode. */
    fun tap(e: FileEntry, visible: List<FileEntry>) {
        when (_state.value.selection.mode) {
            SelectMode.SELECT -> if (e.path in _state.value.selection.paths) {
                // KFM: the first tap on a selected item explains how to remove it (once).
                if (!tipShown) { tipShown = true; message("Already selected. To remove files, use Edit selection.") }
            } else {
                _state.update { it.copy(selection = it.selection.copy(paths = it.selection.paths + e.path)) }
            }
            SelectMode.EDIT -> _state.update { it.copy(selection = it.selection.copy(paths = it.selection.paths - e.path)) }
            SelectMode.NONE -> openEntry(e, visible)
        }
    }

    // ---- Opening files ----

    fun openEntry(e: FileEntry, visible: List<FileEntry> = emptyList()) {
        if (e.isLink) return message("This is a link. Q2I doesn't follow links.")
        if (e.isDir) return open(Place.Folder(e.path))
        val appData = FilePaths.zone(e.path) == FileZone.APP_DATA
        when (e.kind) {
            FileKind.IMAGE -> if (!appData) {
                val images = visible.filter { it.kind == FileKind.IMAGE }.map { it.path }.ifEmpty { listOf(e.path) }
                _state.update { it.copy(viewer = ViewerTarget.Image(images, images.indexOf(e.path).coerceAtLeast(0))) }
            } else staged(e) { f -> ViewerTarget.Image(listOf(e.path), 0, listOf(f.path)) }
            FileKind.VIDEO -> if (!appData) _state.update { it.copy(viewer = ViewerTarget.Video(e.path)) } else staged(e) { ViewerTarget.Video(e.path, it.path) }
            FileKind.TEXT -> if (!appData) _state.update { it.copy(viewer = ViewerTarget.Text(e.path)) } else staged(e) { ViewerTarget.Text(e.path, it.path) }
            FileKind.APK -> if (!appData) openApk(e.path) else message("Copy the installer to Download first to install it.")
            else -> openWithOtherApp(e)
        }
    }

    private fun staged(e: FileEntry, viewer: (File) -> ViewerTarget) {
        viewModelScope.launch {
            _state.update { it.copy(busy = "Opening ${e.name}…") }
            try {
                when (val r = repo.stageForReading(e.path)) {
                    is FileOpResult.Ok -> _state.update { it.copy(viewer = viewer(r.value)) }
                    is FileOpResult.Failed -> message("Q2I can't open ${e.name}: ${failureText(r)}")
                }
            } finally {
                _state.update { it.copy(busy = null) }
            }
        }
    }

    private fun openWithOtherApp(e: FileEntry) {
        if (e.kind == FileKind.SPLIT_APK) return message("Split app package: Q2I can't install these yet.")
        viewModelScope.launch {
            val file = when (val r = repo.stageForReading(e.path)) {
                is FileOpResult.Ok -> r.value
                is FileOpResult.Failed -> return@launch message("Q2I can't open ${e.name}: ${failureText(r)}")
            }
            val ext = dev.q2i.core.FileNames.extension(e.name)
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
            val uri = runCatching { repo.contentUri(file) }.getOrElse { return@launch message("Q2I can't share ${e.name} with another app.") }
            _events.tryEmit(FilesEvent.View(uri, mime, ext))
        }
    }

    fun showViewer(v: ViewerTarget) = _state.update { it.copy(viewer = v) }

    fun closeViewer() {
        val v = _state.value.viewer
        _state.update { it.copy(viewer = null) }
        // Only the copies this viewer read; a copy handed to another app is left for the age-based cleanup.
        val staged = when (v) {
            is ViewerTarget.Image -> v.files.filterIndexed { i, f -> f != v.paths.getOrNull(i) }
            is ViewerTarget.Video -> listOf(v.file).filter { it != v.path }
            is ViewerTarget.Text -> listOf(v.file).filter { it != v.path }
            null -> emptyList()
        }
        if (staged.isNotEmpty()) viewModelScope.launch { opLock.withLock { staged.forEach { repo.unstage(File(it)) } } }
    }

    // ---- Dialogs ----

    fun dismissDialog() = _state.update { it.copy(dialog = null) }

    fun askNewFolder() {
        val dir = _state.value.folder ?: return
        FilePaths.createRefusal(dir)?.let { return message(it) }
        _state.update { it.copy(dialog = FilesDialog.NewFolder(dir)) }
    }

    fun askRename(path: String) {
        FilePaths.modifyRefusal(path)?.let { return message(it) }
        _state.update { it.copy(dialog = FilesDialog.Rename(path)) }
    }

    fun details(e: FileEntry) {
        viewModelScope.launch {
            val owner = ownerOf(e.path)
            val label = owner?.let { withContext(Dispatchers.IO) { c.healthRepo.label(it) } }
            _state.update { it.copy(dialog = FilesDialog.Details(e, explain(e.path, label), owner, label)) }
        }
    }

    fun measure() {
        val d = _state.value.dialog as? FilesDialog.Details ?: return
        _state.update { it.copy(dialog = d.copy(measuring = true)) }
        viewModelScope.launch {
            val r = repo.sizeOf(d.entry.path)
            _state.update { s ->
                val cur = s.dialog as? FilesDialog.Details
                if (cur?.entry != d.entry) return@update s
                s.copy(dialog = cur.copy(measuring = false, measured = (r as? FileOpResult.Ok)?.value))
            }
            if (r is FileOpResult.Failed) message("Q2I couldn't measure ${d.entry.name}: ${failureText(r)}")
        }
    }

    fun pickDestination(paths: List<String>, move: Boolean) {
        if (paths.isEmpty()) return
        if (move) paths.firstNotNullOfOrNull { FilePaths.modifyRefusal(it)?.let { why -> "${FilePaths.name(it)}: $why" } }?.let { return message(it) }
        val start = _state.value.folder?.takeIf { FilePaths.zone(it) == FileZone.SHARED } ?: FilePaths.ROOT
        _state.update { it.copy(dialog = FilesDialog.PickDestination(paths, move, start, Section.Loading)) }
        browseTo(start)
    }

    fun browseTo(dir: String) {
        val d = _state.value.dialog as? FilesDialog.PickDestination ?: return
        _state.update { it.copy(dialog = d.copy(browsing = dir, folders = Section.Loading)) }
        viewModelScope.launch {
            val r = repo.list(dir)
            _state.update { s ->
                val cur = s.dialog as? FilesDialog.PickDestination
                if (cur?.browsing != dir) return@update s
                val folders: Section<List<FileEntry>> = when (r) {
                    is FileOpResult.Ok -> Section.Ready(
                        r.value.filter { it.isDir && !hidden(it.path) }.sortedBy { it.name.lowercase() },
                        SourceKind.APP,
                    )
                    is FileOpResult.Failed -> Section.Failed(failureText(r))
                }
                s.copy(dialog = cur.copy(folders = folders))
            }
        }
    }

    fun askTrash(paths: List<String>) {
        if (paths.isEmpty()) return
        paths.firstNotNullOfOrNull { FilePaths.modifyRefusal(it)?.let { why -> "${FilePaths.name(it)}: $why" } }?.let { return message(it) }
        viewModelScope.launch {
            val listed = (_state.value.listing as? Section.Ready)?.value.orEmpty().associateBy { it.path }
            val bytes = paths.sumOf { p ->
                val e = listed[p]
                if (e != null && !e.isDir) e.bytes else (repo.sizeOf(p) as? FileOpResult.Ok)?.value ?: 0L
            }
            val pkgs = paths.mapNotNull { FilePaths.appFolder(it)?.second }.distinct().filter { withContext(Dispatchers.IO) { repo.isInstalled(it) } }
            val warning = pkgs.takeIf { it.isNotEmpty() }?.let { list ->
                val names = withContext(Dispatchers.IO) { list.map { c.healthRepo.label(it) } }
                "This is ${names.joinToString(" and ")}'s own data. Removing it can reset progress or break the game."
            }
            _state.update { it.copy(dialog = FilesDialog.ConfirmTrash(paths, bytes, warning)) }
        }
    }

    fun askDeleteForever(ids: List<String>, all: Boolean = false) {
        val items = (_state.value.trash as? Section.Ready)?.value.orEmpty().filter { it.id in ids }
        if (items.isEmpty()) return
        _state.update { it.copy(dialog = FilesDialog.ConfirmDeleteForever(items.map { i -> i.id }, items.sumOf { i -> i.bytes }, all)) }
    }

    // ---- Changes ----

    private fun op(busy: String, block: suspend () -> Unit) {
        _state.update { it.copy(dialog = null) }
        viewModelScope.launch {
            opLock.withLock {
                _state.update { it.copy(busy = busy, progress = null) }
                try {
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    message("Something went wrong: ${e.message ?: e::class.simpleName}")
                } finally {
                    _state.update { it.copy(busy = null, progress = null) }
                }
            }
            if (_state.value.place != Place.Trash) refreshTrash()
            load()
        }
    }

    /** Keeps the trash size in Places current. */
    private suspend fun refreshTrash() {
        runCatching { repo.trashItems() }.getOrNull()?.let { items -> _state.update { it.copy(trash = Section.Ready(items, SourceKind.APP)) } }
    }

    private val progress: (Int, Int) -> Unit = { done, total -> if (total > 1) _state.update { it.copy(progress = done to total) } }

    fun newFolder(parent: String, name: String) = op("Creating folder…") {
        when (val r = repo.mkdir(parent, name.trim())) {
            is FileOpResult.Ok -> message("Created ${FilePaths.name(r.value)}")
            is FileOpResult.Failed -> message("Q2I couldn't create the folder: ${failureText(r)}")
        }
    }

    fun rename(path: String, newName: String) = op("Renaming…") {
        when (val r = repo.rename(path, newName.trim())) {
            is FileOpResult.Ok -> {
                if (r.value != path) {
                    setLastOp(UndoableOp.Renamed("Rename ${FilePaths.name(path)}", path, r.value))
                    replaceSelected(path, r.value)
                    message("Renamed to ${FilePaths.name(r.value)}", "Undo") { undo() }
                    changed(listOf(path, r.value))
                }
            }
            is FileOpResult.Failed -> message("Q2I couldn't rename ${FilePaths.name(path)}: ${failureText(r)}")
        }
    }

    fun duplicate(path: String) {
        val dir = FilePaths.parent(path) ?: return
        copyOrMove(listOf(path), dir, move = false)
    }

    fun confirmDestination() {
        val d = _state.value.dialog as? FilesDialog.PickDestination ?: return
        FilePaths.createRefusal(d.browsing)?.let { return message(it) }
        copyOrMove(d.paths, d.browsing, d.move)
    }

    private fun copyOrMove(paths: List<String>, dest: String, move: Boolean) = op("${if (move) "Moving" else "Copying"} ${items(paths.size)}…") {
        if (paths.any { FilePaths.zone(it) == FileZone.APP_DATA } || FilePaths.zone(dest) == FileZone.APP_DATA) {
            _state.update { it.copy(busy = "${if (move) "Moving" else "Copying"} ${items(paths.size)}… other system actions wait until this finishes") }
        }
        val r = if (move) repo.move(paths, dest, progress) else repo.copy(paths, dest, progress)
        val where = placeName(dest)
        val verb = if (move) "Moved" else "Copied"
        if (r.done.isNotEmpty()) {
            setLastOp(
                if (move) UndoableOp.Moved("Move ${items(r.done.size)}", r.done.map { (from, to) -> to to (FilePaths.parent(from) ?: FilePaths.ROOT) })
                else UndoableOp.Copied("Copy ${items(r.done.size)}", r.done.map { it.second }),
            )
            if (move) r.done.forEach { (from, to) -> replaceSelected(from, to) }
        }
        report(r, "$verb ${items(r.done.size)} to $where", if (move) "not moved" else "not copied") { openFolder(dest) }
        changed(paths + dest)
    }

    fun confirmTrash() {
        val d = _state.value.dialog as? FilesDialog.ConfirmTrash ?: return
        op("Moving ${items(d.paths.size)} to the trash…") {
            val r = repo.toTrash(d.paths, progress)
            if (r.done.isNotEmpty()) {
                setLastOp(UndoableOp.Trashed("Move to trash", r.done.map { it.second }))
                _state.update { s -> s.copy(selection = s.selection.copy(paths = s.selection.paths - r.done.map { it.first }.toSet())) }
            }
            report(r, "Moved ${items(r.done.size)} to the trash", "not moved", actionLabel = "Undo") { undo() }
            changed(d.paths)
        }
    }

    fun restore(ids: List<String>) = op("Restoring ${items(ids.size)}…") {
        val r = repo.restore(ids, progress)
        val where = r.done.map { FilePaths.parent(it.second) ?: FilePaths.ROOT }.distinct().singleOrNull()
        report(r, "Restored ${items(r.done.size)}" + (where?.let { " to ${placeName(it)}" } ?: ""), "not restored", actionLabel = "Show") {
            where?.let(::openFolder)
        }
        changed(r.done.map { it.second })
    }

    fun confirmDeleteForever() {
        val d = _state.value.dialog as? FilesDialog.ConfirmDeleteForever ?: return
        op("Deleting ${items(d.ids.size)}…") {
            val r = repo.deleteForever(d.ids, progress)
            report(r, "Deleted ${items(r.done.size)} for good" + (r.freedBytes?.let { " (${formatBytes(it)} freed)" } ?: ""), "not deleted")
        }
    }

    fun undo() {
        val last = _state.value.lastOp ?: return
        op("Undoing…") {
            _state.update { it.copy(lastOp = null) }
            when (last) {
                is UndoableOp.Renamed -> when (val r = repo.rename(last.to, FilePaths.name(last.from))) {
                    is FileOpResult.Ok -> { replaceSelected(last.to, r.value); message("Renamed back to ${FilePaths.name(r.value)}") }
                    is FileOpResult.Failed -> message("Q2I couldn't undo the rename: ${failureText(r)}")
                }
                is UndoableOp.Moved -> {
                    var ok = 0
                    val failed = mutableListOf<String>()
                    for ((now, oldDir) in last.moves) {
                        when (val r = repo.move(listOf(now), oldDir) { _, _ -> }.let { it.failed.firstOrNull()?.second ?: FileOpResult.Ok(it.done.first().second) }) {
                            is FileOpResult.Ok -> { ok++; replaceSelected(now, r.value) }
                            is FileOpResult.Failed -> failed += "${FilePaths.name(now)} (${failureText(r)})"
                        }
                    }
                    message("Moved ${items(ok)} back" + if (failed.isEmpty()) "" else ". Not moved: ${failed.joinToString("; ")}")
                    changed(last.moves.flatMap { listOf(it.first, it.second) })
                }
                is UndoableOp.Trashed -> {
                    val r = repo.restore(last.ids, progress)
                    report(r, "Put ${items(r.done.size)} back", "not restored")
                    changed(r.done.map { it.second })
                }
                is UndoableOp.Copied -> {
                    val r = repo.toTrash(last.created, progress)
                    report(r, "Moved the ${if (r.done.size == 1) "copy" else "${r.done.size} copies"} to the trash", "not moved")
                }
            }
        }
    }

    fun togglePin(path: String) {
        val cur = _state.value.pinned
        val next = if (path in cur) cur - path else (cur + path).take(UiPrefs.MAX_PINNED)
        if (next.size == cur.size && path !in cur) return message("Up to ${UiPrefs.MAX_PINNED} folders can be pinned")
        _state.update { it.copy(pinned = next) }
        viewModelScope.launch(Dispatchers.IO) { UiPrefs.writePinned(getApplication(), next) }
    }

    // ---- APK install (Part 4) ----

    fun openApk(path: String) {
        _state.update { it.copy(dialog = FilesDialog.Apk(path, Section.Loading)) }
        viewModelScope.launch {
            val info = withContext(Dispatchers.IO) { readApk(path) }
            _state.update { s ->
                val cur = s.dialog as? FilesDialog.Apk
                if (cur?.path != path) return@update s
                s.copy(dialog = cur.copy(info = info?.let { Section.Ready(it, SourceKind.APP) } ?: Section.Failed("This file isn't a readable app installer.")))
            }
        }
    }

    private suspend fun readApk(path: String): ApkInfo? {
        val f = File(path)
        val base = c.apks.read(path, f.length()) ?: return null
        val parent = FilePaths.parent(path) ?: return base
        val siblings = (repo.list(parent) as? FileOpResult.Ok)?.value.orEmpty()
        val pkgFolder = siblings.firstOrNull { it.isDir && it.name == base.pkg }?.let { (repo.list(it.path) as? FileOpResult.Ok)?.value }
        return base.copy(obb = ApkInstall.obbFor(base.pkg, siblings, pkgFolder))
    }

    fun install(info: ApkInfo) {
        if (!ApkInstall.mayInstall(info.pkg)) return message("Q2I can't install this app.")
        if (!repo.bridgeConnected()) {
            _state.update { it.copy(dialog = null) }
            val uri = runCatching { repo.contentUri(File(info.path)) }.getOrElse { return message("Q2I can't hand this file to Android's installer.") }
            _events.tryEmit(FilesEvent.InstallWithSystem(uri))
            return
        }
        op("Installing ${info.label}… other system actions wait until this finishes") {
            val free = repo.space().freeBytes
            if (free < info.bytes + info.obbBytes + 500_000_000) {
                return@op message("Not enough free space to install ${info.label}: it needs ${formatBytes(info.bytes + info.obbBytes)} plus 500 MB to spare.")
            }
            // The file may have been replaced since the sheet read it: read its package again right before installing.
            val now = withContext(Dispatchers.IO) { c.apks.read(info.path, File(info.path).length()) }
            if (now == null || now.pkg != info.pkg || !ApkInstall.mayInstall(now.pkg)) {
                return@op message("${info.label} changed since it was opened. Open it again to install it.")
            }
            val outcome = ApkInstall.parse(c.bridge.run(ApkInstall.installCommand(info.path, info.pkg), ApkInstall.INSTALL_MS))
            if (!outcome.ok) {
                repo.log(info.pkg, "Install of ${info.label} failed: ${outcome.code ?: outcome.failure}", ok = false)
                return@op message("${info.label} wasn't installed. ${ApkInstall.failureText(outcome)}")
            }
            val version = info.versionName ?: info.versionCode.toString()
            var obbNote = ""
            if (info.obb.isNotEmpty()) {
                val copied = c.bridge.run(ApkInstall.copyObbCommand(info.pkg, info.obb.map { it.path }), ApkInstall.OBB_COPY_MS)
                val dest = FilePaths.appRoot(AndroidRoot.OBB, info.pkg)
                val listed = FileListing.parse(dest, c.bridge.run(FileListing.listCommand(dest)).stdout).associateBy { it.name }
                val verified = copied.exitCode == 0 && info.obb.all { listed[it.name]?.bytes == it.bytes }
                obbNote = if (verified) " with ${info.obb.size} game file${if (info.obb.size == 1) "" else "s"}" else ""
                if (!verified) {
                    repo.log(info.pkg, "Installed ${info.label} $version, but the game files weren't copied", ok = false)
                    message("Installed ${info.label}, but the game files weren't copied: ${copied.message.ifBlank { "their sizes don't match" }}. Copy them later from Files.")
                    _events.tryEmit(FilesEvent.PackagesChanged)
                    return@op
                }
            }
            repo.log(info.pkg, "Installed ${info.label} $version$obbNote")
            _events.tryEmit(FilesEvent.PackagesChanged)
            _events.tryEmit(FilesEvent.StorageChanged)
            message("Installed ${info.label} $version. Open it from your Library.")
        }
    }

    // ---- Captures and storage (Part 5) ----

    private suspend fun loadCaptures() {
        _state.update { it.copy(captures = if (it.captures is Section.Ready) it.captures else Section.Loading) }
        val list = runCatching { repo.captures() }
        _state.update { it.copy(captures = list.fold({ v -> Section.Ready(v, SourceKind.APP) }, { e -> Section.Failed(e.message ?: "Could not read your captures") })) }
        list.getOrNull()?.mapNotNull { it.pkg }?.let(::ensureLabels)
    }

    fun setCaptureFilter(f: CaptureFilter) = _state.update { it.copy(captureFilter = f) }

    private suspend fun loadStorage() {
        _state.update { it.copy(storage = if (it.storage is Section.Ready) it.storage else Section.Loading) }
        try {
            val ui = withContext(Dispatchers.IO) {
                val shared = c.healthRepo.sharedFiles().orEmpty()
                val r = FilePaths.ROOT
                fun sum(rel: String) = shared[rel].orEmpty().sumOf { it.bytes }
                val categories = listOf(
                    StorageCategory("Recordings", "$r/Oculus/VideoShots", sum("Oculus/VideoShots")),
                    StorageCategory("Screenshots", "$r/Oculus/Screenshots", sum("Oculus/Screenshots")),
                    StorageCategory("Downloads", FilePaths.DOWNLOAD, sum("Download")),
                    StorageCategory("APKs in Download", FilePaths.DOWNLOAD, shared["Download"].orEmpty().filter { it.path.endsWith(".apk", true) }.sumOf { it.bytes }),
                    StorageCategory("QuestAppVersionSwitcher backups", "$r/QuestAppVersionSwitcher/Backups", sum("QuestAppVersionSwitcher/Backups")),
                    StorageCategory("Q2I save backups", FilePaths.SAVES_DIR, dev.q2i.core.LocalFileOps.treeSize(File(FilePaths.SAVES_DIR))),
                    StorageCategory("Q2I trash", FilePaths.TRASH_DIR, dev.q2i.core.LocalFileOps.treeSize(File(FilePaths.TRASH_DIR))),
                )
                val pkgs = repo.userApps()
                val sizes = repo.appSizes(pkgs)
                val folders = if (repo.bridgeConnected()) c.healthRepo.androidFolderSizes() else null
                val data = folders?.filter { it.root == AndroidRoot.DATA }?.associate { it.pkg to it.bytes }
                val obb = folders?.filter { it.root == AndroidRoot.OBB }?.associate { it.pkg to it.bytes }
                val apps = pkgs.map { p -> AppStorage(p, c.healthRepo.label(p), sizes[p], data?.let { it[p] ?: 0 }, obb?.let { it[p] ?: 0 }) }
                    .sortedByDescending { it.total }
                StorageUi(categories, apps, folders != null)
            }
            _state.update { it.copy(storage = Section.Ready(ui, if (ui.folderSizes) SourceKind.BRIDGE else SourceKind.APP)) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(storage = Section.Failed(e.message ?: "Could not measure storage")) }
        }
    }

    fun uninstall(pkg: String) {
        _events.tryEmit(FilesEvent.Uninstall(pkg))
    }

    // ---- Messages ----

    fun message(text: String, actionLabel: String? = null, action: (() -> Unit)? = null) =
        _state.update { it.copy(message = FilesMessage(++messageId, text, actionLabel, action)) }

    fun clearMessage(id: Long) = _state.update { if (it.message?.id == id) it.copy(message = null) else it }

    private fun setLastOp(op: UndoableOp) = _state.update { it.copy(lastOp = op) }

    private fun replaceSelected(old: String, new: String) = _state.update { s ->
        if (old !in s.selection.paths) s else s.copy(selection = s.selection.copy(paths = s.selection.paths - old + new))
    }

    private fun report(r: BatchResult, okText: String, failVerb: String, actionLabel: String = "Show", action: (() -> Unit)? = null) {
        val failed = r.failed.joinToString("; ") { (p, f) -> "${FilePaths.name(p)} (${failureText(f)})" }
        val text = when {
            r.failed.isEmpty() -> okText
            r.done.isEmpty() -> "${failVerb.replaceFirstChar { it.uppercase() }}: $failed"
            else -> "$okText. ${failVerb.replaceFirstChar { it.uppercase() }}: $failed"
        }
        if (r.done.isNotEmpty() && action != null) message(text, actionLabel, action) else message(text)
    }

    /** Health's cleanup cards count these folders; tell it when Files changed one. */
    private fun changed(paths: List<String>) {
        val r = FilePaths.ROOT
        val roots = listOf("$r/Oculus/Screenshots", "$r/Oculus/VideoShots", FilePaths.DOWNLOAD, "$r/QuestAppVersionSwitcher/Backups")
        if (paths.any { p -> roots.any { FilePaths.isUnder(p, it) } }) _events.tryEmit(FilesEvent.StorageChanged)
        refreshSpace()
    }

    companion object {
        private const val MAX_BACK = 50

        fun items(n: Int) = if (n == 1) "1 item" else "$n items"

        fun failureText(f: FileOpResult.Failed): String = when (f.failure) {
            FileFailure.NOT_FOUND -> "it's no longer there"
            FileFailure.NOT_ALLOWED -> f.detail.ifBlank { "Q2I keeps this folder unchanged" }.replaceFirstChar { it.lowercase() }
            FileFailure.NO_SPACE -> "not enough free space"
            FileFailure.NEEDS_BRIDGE -> "needs Q2I's connection"
            FileFailure.INVALID_NAME -> "names can't contain / or be empty"
            FileFailure.EXISTS -> "something with that name is already there"
            FileFailure.IO -> "the headset reported an error" + (f.detail.takeIf { it.isNotBlank() }?.let { ": $it" } ?: "")
        }

        /** "Download", "Headset storage", "Android/data/com.x" for messages. */
        fun placeName(dir: String): String = if (dir == FilePaths.ROOT) "Headset storage" else FilePaths.relative(dir)
    }
}
