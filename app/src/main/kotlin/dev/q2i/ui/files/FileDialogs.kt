package dev.q2i.ui.files

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import android.content.ClipData
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import kotlinx.coroutines.launch
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.q2i.core.AndroidRoot
import dev.q2i.core.Captures
import dev.q2i.core.Commands
import dev.q2i.core.FileEntry
import dev.q2i.core.FileKind
import dev.q2i.core.FilePaths
import dev.q2i.core.FileZone
import dev.q2i.core.formatBytes
import dev.q2i.ui.AppIcon
import dev.q2i.ui.Badge
import dev.q2i.ui.ConfirmDialog
import dev.q2i.ui.LoadingState
import dev.q2i.ui.PrimaryButton
import dev.q2i.ui.Q2IColors
import dev.q2i.ui.Q2IIcons
import dev.q2i.ui.QuietButton
import dev.q2i.ui.Radius
import dev.q2i.ui.Section
import dev.q2i.ui.SecondaryButton
import dev.q2i.ui.Space
import dev.q2i.ui.clickableSurface
import java.time.ZoneId

// ---- What a file is (KFM's "What is this?", Quest-specific) ----

/** The app a path belongs to: Android/data|obb/<pkg>, ModData/<pkg>, QuestPatcher/<pkg>, or a capture's name. */
fun ownerOf(path: String): String? {
    FilePaths.appFolder(path)?.let { return it.second }
    val rel = FilePaths.relative(path).split('/')
    if (rel.size >= 2 && (rel[0] == "ModData" || rel[0] == "QuestPatcher") && Commands.isValidPackage(rel[1])) return rel[1]
    if (Captures.rootPaths().any { FilePaths.isUnder(path, it) }) {
        return Captures.parse(FileEntry(path, false, 0, 0), ZoneId.systemDefault())?.pkg
    }
    return null
}

/** Plain explanation for well-known Quest places. Hints never recommend deleting (KFM rule). */
fun explain(path: String, label: String?): Explanation? {
    val r = FilePaths.ROOT
    val game = label ?: "this app"
    val app = FilePaths.appFolder(path)
    val name = FilePaths.name(path)
    return when {
        FilePaths.isUnder(path, "$r/Oculus/VideoShots") && path != "$r/Oculus/VideoShots" -> Explanation("A video you recorded with the Meta button.", false)
        FilePaths.isUnder(path, "$r/Oculus/Screenshots") && path != "$r/Oculus/Screenshots" -> Explanation("A screenshot you took with the Meta button.", false)
        app?.first == AndroidRoot.OBB && name.endsWith(".obb", true) -> Explanation("Game files for $game. The game needs them to start.", true)
        app?.first == AndroidRoot.OBB -> Explanation("$game's game files.", true)
        app?.first == AndroidRoot.DATA -> Explanation("$game's own data: settings, saves, downloads.", true)
        FilePaths.isUnder(path, "$r/QuestAppVersionSwitcher/Backups") -> Explanation("An app backup made by QuestAppVersionSwitcher.", false)
        listOf("ModData", "BMBFData", "QuestPatcher", "QuestAppVersionSwitcher/Mods").any { FilePaths.isUnder(path, "$r/$it") } ->
            Explanation("Mod files used by a mod manager.", true)
        FilePaths.isUnder(path, FilePaths.BACKUP_DIR) || FilePaths.isUnder(path, FilePaths.SAVES_DIR) ->
            Explanation("A game save backup made by Q2I. Restore it from Files > Saved games.", true)
        name.endsWith(".apk", true) -> Explanation("An app installer. Installed apps don't need it any more.", false)
        name.endsWith(".obb", true) -> Explanation("Game files waiting to be copied next to their game.", true)
        dev.q2i.core.FileNames.kind(name, false) == FileKind.SPLIT_APK -> Explanation("Split app package: Q2I can't install these yet.", false)
        else -> null
    }
}

// ---- Dialogs ----

@Composable
fun FilesDialogHost(s: FilesUiState, vm: FilesViewModel) {
    when (val d = s.dialog) {
        null -> Unit
        is FilesDialog.NewFolder -> NameDialog("New folder", "Create", "", vm::dismissDialog) { vm.newFolder(d.parent, it) }
        is FilesDialog.Rename -> NameDialog("Rename", "Rename", FilePaths.name(d.path), vm::dismissDialog) { vm.rename(d.path, it) }
        is FilesDialog.PickDestination -> DestinationDialog(d, vm)
        is FilesDialog.ConfirmTrash -> ConfirmDialog(
            title = "Move to trash?",
            summary = "Move ${FilesViewModel.items(d.paths.size)}" + (d.bytes?.takeIf { it > 0 }?.let { " (${formatBytes(it)})" } ?: "") +
                " to the trash? You can restore them for 7 days." + (d.appDataWarning?.let { "\n\n$it" } ?: ""),
            confirmLabel = "Move ${FilesViewModel.items(d.paths.size)} to trash",
            onConfirm = vm::confirmTrash,
            onDismiss = vm::dismissDialog,
            lines = d.paths.map { FilePaths.relative(it) },
        )
        is FilesDialog.ConfirmDeleteForever -> ConfirmDialog(
            title = if (d.all) "Empty the trash?" else "Delete forever?",
            summary = "Delete ${FilesViewModel.items(d.ids.size)} (${formatBytes(d.bytes)}) for good? This can't be undone.",
            confirmLabel = if (d.all) "Empty trash" else "Delete ${FilesViewModel.items(d.ids.size)} forever",
            onConfirm = vm::confirmDeleteForever,
            onDismiss = vm::dismissDialog,
            danger = true,
        )
        is FilesDialog.Details -> DetailsDialog(d, vm)
        is FilesDialog.Apk -> ApkSheet(d, s.bridgeConnected, vm)
    }
}

@Composable
private fun NameDialog(title: String, confirm: String, initial: String, onDismiss: () -> Unit, onDone: (String) -> Unit) {
    // The name is selected up to its extension, so typing replaces the name and keeps ".mp4".
    val dot = initial.lastIndexOf('.').takeIf { it > 0 } ?: initial.length
    var value by remember { mutableStateOf(TextFieldValue(initial, TextRange(0, dot))) }
    val name = value.text.trim()
    val valid = FilePaths.isValidName(name)
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Q2IColors.surfaceRaised,
        title = { Text(title, style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
                OutlinedTextField(
                    value, { value = it }, singleLine = true, textStyle = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (valid && name != initial) onDone(name) }),
                    isError = name.isNotEmpty() && !valid,
                )
                if (name.isNotEmpty() && !valid) Text("Names can't contain / or be . or ..", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.caution)
            }
        },
        confirmButton = { PrimaryButton(confirm, enabled = valid && name != initial) { onDone(name) } },
        dismissButton = { QuietButton("Cancel", onClick = onDismiss) },
    )
}

@Composable
private fun DestinationDialog(d: FilesDialog.PickDestination, vm: FilesViewModel) {
    val refusal = FilePaths.createRefusal(d.browsing)
    val verb = if (d.move) "Move" else "Copy"
    AlertDialog(
        onDismissRequest = vm::dismissDialog,
        containerColor = Q2IColors.surfaceRaised,
        modifier = Modifier.widthIn(max = 760.dp),
        title = { Text("$verb ${FilesViewModel.items(d.paths.size)} to…", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    SecondaryButton("Up", enabled = d.browsing != FilePaths.ROOT) { FilePaths.parent(d.browsing)?.let(vm::browseTo) }
                    Text(
                        FilesViewModel.placeName(d.browsing), style = MaterialTheme.typography.titleMedium, maxLines = 1,
                        overflow = TextOverflow.StartEllipsis, modifier = Modifier.weight(1f),
                    )
                }
                val box = Modifier.fillMaxWidth().heightIn(min = 200.dp, max = 360.dp)
                    .background(Q2IColors.bg, RoundedCornerShape(Radius.row)).padding(Space.xs)
                when (val f = d.folders) {
                    Section.Loading -> LoadingState("Reading folders…", Modifier.padding(Space.l))
                    is Section.Ready -> if (f.value.isEmpty()) {
                        Text("No folders inside.", style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim, modifier = Modifier.padding(Space.l))
                    } else {
                        LazyColumn(box) {
                            items(f.value, key = { it.path }) { e ->
                                Row(
                                    Modifier.fillMaxWidth().heightIn(min = 56.dp).clickableSurface(RoundedCornerShape(Radius.chip)) { vm.browseTo(e.path) }
                                        .padding(horizontal = Space.m),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(Space.m),
                                ) {
                                    Icon(Q2IIcons.Folder, null, tint = Q2IColors.textDim)
                                    Text(e.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                    is Section.Failed -> Text(f.message, color = Q2IColors.caution, style = MaterialTheme.typography.bodyLarge)
                    is Section.Unavailable -> Text(f.reason, color = Q2IColors.caution, style = MaterialTheme.typography.bodyLarge)
                }
                if (refusal != null) Text(refusal, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.caution)
            }
        },
        confirmButton = { PrimaryButton("$verb here", enabled = refusal == null, onClick = vm::confirmDestination) },
        dismissButton = { QuietButton("Cancel", onClick = vm::dismissDialog) },
    )
}

@Composable
private fun DetailsDialog(d: FilesDialog.Details, vm: FilesViewModel) {
    val e = d.entry
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = vm::dismissDialog,
        containerColor = Q2IColors.surfaceRaised,
        modifier = Modifier.widthIn(max = 760.dp),
        title = { Text(e.name, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
                if (d.owner != null) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                        AppIcon(d.owner, 40.dp)
                        Text("Belongs to ${d.ownerLabel ?: d.owner}", style = MaterialTheme.typography.titleMedium)
                    }
                }
                d.explanation?.let { x ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                        Text(x.text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                        if (x.careful) Badge("Apps use this", Q2IColors.caution) else Badge("Your file", Q2IColors.textDim, outlined = true)
                    }
                }
                Fact("Kind", kindTitle(e))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                    Fact(
                        "Size",
                        when {
                            !e.isDir -> formatBytes(e.bytes)
                            d.measuring -> "Measuring…"
                            d.measured != null -> formatBytes(d.measured)
                            else -> "Not measured"
                        },
                        Modifier.weight(1f),
                    )
                    if (e.isDir && d.measured == null && !d.measuring) SecondaryButton("Measure", onClick = vm::measure)
                }
                Fact("Changed", dateText(e.modifiedEpochS))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                    Column(Modifier.weight(1f)) {
                        Text("Full path", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
                        SelectionContainer { Text(e.path, style = MaterialTheme.typography.bodyLarge) }
                    }
                    SecondaryButton("Copy path") {
                        scope.launch {
                            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Path", e.path)))
                            vm.message("Copied the path")
                        }
                    }
                }
                if (FilePaths.zone(e.path) == FileZone.APP_DATA) {
                    Text("Q2I reaches this folder through its connection.", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
                }
            }
        },
        confirmButton = { PrimaryButton("Done", onClick = vm::dismissDialog) },
    )
}

@Composable
private fun Fact(title: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(title, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
        Text(value, style = MaterialTheme.typography.bodyLarge)
    }
}

fun kindTitle(e: FileEntry): String = when (e.kind) {
    FileKind.FOLDER -> "Folder"
    FileKind.IMAGE -> "Picture"
    FileKind.VIDEO -> "Video"
    FileKind.AUDIO -> "Sound"
    FileKind.APK -> "App installer (.apk)"
    FileKind.OBB -> "Game files (.obb)"
    FileKind.ARCHIVE -> "Archive"
    FileKind.TEXT -> "Text"
    FileKind.SPLIT_APK -> "Part of an app installer (split .apk)"
    FileKind.OTHER -> if (e.isLink) "Link" else dev.q2i.core.FileNames.extension(e.name).uppercase().let { if (it.isEmpty()) "File" else "$it file" }
}

private val dateFmt = java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", java.util.Locale.UK)
private val shortDateFmt = java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy", java.util.Locale.UK)

fun dateText(epochS: Long): String = dateFmt.format(java.time.Instant.ofEpochSecond(epochS).atZone(ZoneId.systemDefault()))
fun shortDate(epochS: Long): String = shortDateFmt.format(java.time.Instant.ofEpochSecond(epochS).atZone(ZoneId.systemDefault()))
