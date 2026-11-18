package dev.q2i.ui.files

import android.app.Application
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.q2i.bridge.BridgeState
import dev.q2i.container
import dev.q2i.core.FilePaths
import dev.q2i.core.Partials
import dev.q2i.core.SaveBackupEntry
import dev.q2i.core.SaveOutcome
import dev.q2i.core.SaveReason
import dev.q2i.core.SaveResult
import dev.q2i.core.SaveRules
import dev.q2i.core.SourceKind
import dev.q2i.core.formatBytes
import dev.q2i.ui.AppIcon
import dev.q2i.ui.ConfirmDialog
import dev.q2i.ui.EmptyState
import dev.q2i.ui.LoadingState
import dev.q2i.ui.Panel
import dev.q2i.ui.PrimaryButton
import dev.q2i.ui.Q2IColors
import dev.q2i.ui.QuietButton
import dev.q2i.ui.ScreenTitle
import dev.q2i.ui.SecondaryButton
import dev.q2i.ui.Section
import dev.q2i.ui.Space
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** One backup in Q2I/Saves. [installed]: the game is on the headset now, so it can be restored. */
@Immutable
data class SaveItem(val entry: SaveBackupEntry, val label: String, val installed: Boolean)

/** A message for the Files snackbar, with an optional action. */
data class SavesMessage(val id: Long, val text: String, val actionLabel: String? = null, val action: (() -> Unit)? = null)

@Immutable
data class SavesUiState(
    val items: Section<List<SaveItem>> = Section.Loading,
    val bridgeConnected: Boolean = false,
    val busy: String? = null,
    val message: SavesMessage? = null,
)

/** Files > Saved games: the backups Q2I made, and putting them back. */
class SavesViewModel(app: Application) : AndroidViewModel(app) {
    private val c = app.container
    private val _state = MutableStateFlow(SavesUiState())
    val state: StateFlow<SavesUiState> = _state
    private var messageId = 0L

    init {
        viewModelScope.launch { c.bridge.state.collect { b -> _state.update { it.copy(bridgeConnected = b is BridgeState.Connected) } } }
    }

    fun load() {
        viewModelScope.launch {
            val items = runCatching { withContext(Dispatchers.IO) { readBackups() } }
            _state.update { s ->
                s.copy(items = items.fold({ Section.Ready(it, SourceKind.APP) }, { e -> Section.Failed(e.message ?: "Q2I couldn't read its save backups") }))
            }
        }
    }

    private fun readBackups(): List<SaveItem> {
        val dirs = File(SaveRules.SAVES_DIR).listFiles().orEmpty().filter { it.isDirectory && !Partials.isPartial(it.name) }
        return dirs.mapNotNull { d ->
            val path = "${SaveRules.SAVES_DIR}/${d.name}"
            if (!SaveRules.isBackupFolder(path)) return@mapNotNull null
            val m = runCatching { File(d, SaveRules.MANIFEST).takeIf { it.isFile }?.readText() }.getOrNull()?.let(SaveRules::parseManifest)
                ?: return@mapNotNull null
            val installed = runCatching { getApplication<Application>().packageManager.getPackageInfo(m.pkg, 0) }.isSuccess
            SaveItem(SaveBackupEntry(path, m), if (installed) c.healthRepo.label(m.pkg) else m.label, installed)
        }.sortedByDescending { it.entry.manifest.createdAt }
    }

    /**
     * Puts [item]'s saves back. First keeps a copy of the game's current saves ([keepCopy]), so the restore can be
     * undone; if that copy fails, nothing is changed.
     */
    fun restore(item: SaveItem, keepCopy: Boolean = true) {
        if (_state.value.busy != null) return
        if (!c.bridge.isConnected) return message("Restoring needs Q2I's connection. Reconnect in Settings > Connection.")
        _state.update { it.copy(busy = "Restoring the saves of ${item.label}…") }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { restoreNow(item, keepCopy) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message("Something went wrong: ${e.message ?: e::class.simpleName}")
            } finally {
                _state.update { it.copy(busy = null) }
                load()
            }
        }
    }

    private suspend fun restoreNow(item: SaveItem, keepCopy: Boolean) {
        val pkg = item.entry.manifest.pkg
        var safety: SaveResult? = null
        if (keepCopy) {
            val current = c.saves.scan(pkg) ?: return message("Q2I couldn't look at the game's current saves, so it changed nothing. Check the connection and try again.")
            if (current.hasSaves) {
                safety = c.saves.backup(item.label, current, SaveReason.before_restore)
                if (safety.outcome != SaveOutcome.DONE) {
                    return message("Q2I couldn't keep a copy of the game's current saves first, so it changed nothing. ${safety.message}.")
                }
            }
        }
        val r = c.saves.restore(item.entry)
        val undo = safety?.path?.let { p ->
            val m = runCatching { File(p, SaveRules.MANIFEST).readText() }.getOrNull()?.let(SaveRules::parseManifest)
            m?.let { SaveItem(SaveBackupEntry(p, it), item.label, true) }
        }
        when {
            r.needsFirstRun -> message(
                "${item.label} hasn't made its folder yet. Open it once until its menu shows, quit it, then press Restore again.",
                "Open game",
            ) { open(pkg) }
            r.outcome == SaveOutcome.DONE -> message(
                "Saves of ${item.label} restored (${formatBytes(r.bytes)})." + if (undo != null) " The previous saves are kept here too." else "",
                undo?.let { "Undo" }, undo?.let { u -> { restore(u, keepCopy = false) } },
            )
            r.outcome == SaveOutcome.PARTIAL -> message(
                "${r.message}. See Settings > Activity." + if (undo != null) " The previous saves are kept here." else "",
                undo?.let { "Undo" }, undo?.let { u -> { restore(u, keepCopy = false) } },
            )
            else -> message("Q2I couldn't restore the saves: ${r.message}.")
        }
    }

    private fun open(pkg: String) {
        val ctx = getApplication<Application>()
        val intent = ctx.packageManager.getLaunchIntentForPackage(pkg)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent == null) message("Open the game from your library, then come back.") else runCatching { ctx.startActivity(intent) }
    }

    private fun message(text: String, actionLabel: String? = null, action: (() -> Unit)? = null) =
        _state.update { it.copy(message = SavesMessage(++messageId, text, actionLabel, action)) }

    fun clearMessage(id: Long) = _state.update { if (it.message?.id == id) it.copy(message = null) else it }
}

private val dateFmt = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Locale.UK)

private fun whenMade(createdAt: String): String =
    runCatching { dateFmt.format(Instant.parse(createdAt).atZone(ZoneId.systemDefault())) }.getOrDefault(createdAt)

/** Files > Saved games. Trash and messages go through [files]. */
@Composable
fun SavesPane(s: FilesUiState, files: FilesViewModel) {
    val vm: SavesViewModel = viewModel()
    val st by vm.state.collectAsStateWithLifecycle()
    var confirm by remember { mutableStateOf<SaveItem?>(null) }
    // Reads again after every Files change (moving a backup to the trash) and when the pane opens.
    LaunchedEffect(s.busy) { if (s.busy == null) vm.load() }
    LaunchedEffect(st.message?.id) {
        val m = st.message ?: return@LaunchedEffect
        files.message(m.text, m.actionLabel, m.action)
        vm.clearMessage(m.id)
    }
    val items = (st.items as? Section.Ready)?.value
    ScreenTitle(
        "Saved games",
        items?.let { "${if (it.size == 1) "1 backup" else "${it.size} backups"} · ${formatBytes(it.sumOf { i -> i.entry.manifest.bytes })}, in ${FilePaths.relative(SaveRules.SAVES_DIR)}" },
    ) {
        SecondaryButton("Open folder") { files.openFolder(SaveRules.SAVES_DIR) }
    }
    st.busy?.let { Panel(Modifier.padding(bottom = Space.m), accent = Q2IColors.action, padding = Space.l) { LoadingState(it) } }
    when (val l = st.items) {
        Section.Loading -> LoadingState("Reading your save backups…")
        is Section.Failed -> EmptyState("Q2I couldn't read the save backups", l.message)
        is Section.Unavailable -> EmptyState("Q2I couldn't read the save backups", l.reason)
        is Section.Ready -> if (l.value.isEmpty()) {
            EmptyState(
                "No saved games yet",
                "When you uninstall a game, Q2I can keep a copy of its saves here. After you reinstall it, restore them from this page.",
            )
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(Space.s)) {
                items(l.value, key = { it.entry.path }) { item ->
                    SaveRow(item, idle = st.busy == null && s.busy == null, connected = st.bridgeConnected, onRestore = { confirm = item }) {
                        files.askTrash(listOf(item.entry.path))
                    }
                }
                item(key = "cloud") {
                    Text(
                        "Games that use Meta's cloud backup may also keep their saves online. Q2I can't see or change those.",
                        style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim, modifier = Modifier.padding(top = Space.m),
                    )
                }
            }
        }
    }
    confirm?.let { item ->
        ConfirmDialog(
            title = "Restore the saves of ${item.label}?",
            summary = "This overwrites the game's current saves with this copy from ${whenMade(item.entry.manifest.createdAt)}. " +
                "Q2I closes the game first and keeps a copy of its current saves here, so you can go back.",
            confirmLabel = "Restore and overwrite",
            danger = true,
            onConfirm = { confirm = null; vm.restore(item) },
            onDismiss = { confirm = null },
        )
    }
}

@Composable
private fun SaveRow(item: SaveItem, idle: Boolean, connected: Boolean, onRestore: () -> Unit, onTrash: () -> Unit) {
    val m = item.entry.manifest
    Panel(padding = Space.l) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.l)) {
            AppIcon(m.pkg, 48.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                Text(item.label, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    listOfNotNull(
                        whenMade(m.createdAt),
                        when (m.reason) {
                            SaveReason.uninstall -> "before uninstall"
                            SaveReason.before_restore -> "saves replaced by a restore"
                            SaveReason.manual -> null
                        },
                        "${if (m.files == 1) "1 file" else "${m.files} files"}, ${formatBytes(m.bytes)}",
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                )
                val note = when {
                    !m.complete -> "${m.failed} files couldn't be copied when this backup was made." to Q2IColors.caution
                    !item.installed -> "Install ${item.label} again to restore these saves." to Q2IColors.textDim
                    !connected -> "Restoring needs Q2I's connection." to Q2IColors.caution
                    else -> null
                }
                note?.let { (t, col) -> Text(t, style = MaterialTheme.typography.bodyMedium, color = col) }
            }
            QuietButton("Move to Trash", enabled = idle, onClick = onTrash)
            PrimaryButton("Restore…", enabled = idle && item.installed && connected, onClick = onRestore)
        }
    }
}
