package dev.q2i.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.q2i.core.Allowed
import dev.q2i.core.AppInfo
import dev.q2i.core.Change
import dev.q2i.core.ChangeKind
import dev.q2i.core.CustomProfile
import dev.q2i.core.Override
import dev.q2i.core.Plan
import dev.q2i.core.Profile
import dev.q2i.core.ProfileAction
import dev.q2i.core.ProfileDef
import dev.q2i.core.Protection
import dev.q2i.core.Risk
import androidx.compose.runtime.setValue

val profileText = mapOf(
    Profile.MINIMAL to "Everything optional is off: Store, social, Horizon Worlds, Explore, promotions, telemetry, assistant and ads.",
    Profile.BALANCED to "Promotions, Explore, Horizon Worlds, telemetry and ads are off. Store, social, browser and TV stay on.",
    Profile.STOCK to "Nothing is changed. Choosing this undoes the changes a profile made.",
)

private val profileShort = mapOf(
    Profile.MINIMAL to "Only what you need to play",
    Profile.BALANCED to "Turns off the extras, keeps Store and social",
    Profile.STOCK to "As Meta set it up",
)

private fun ProfileAction.word() = when (this) {
    ProfileAction.KEEP -> "on"
    ProfileAction.SLEEP -> "deep sleep"
    ProfileAction.DISABLE -> "off"
}

/** "Turns off 14 apps and puts 9 to deep sleep" for the changes that are ticked. */
fun planSentence(changes: List<Change>): String {
    fun n(k: ChangeKind) = changes.count { it.kind == k }
    fun apps(c: Int) = if (c == 1) "1 app" else "$c apps"
    val parts = listOfNotNull(
        n(ChangeKind.DISABLE).takeIf { it > 0 }?.let { "turns off ${apps(it)}" },
        n(ChangeKind.SLEEP).takeIf { it > 0 }?.let { "puts ${apps(it)} to deep sleep" },
        n(ChangeKind.ENABLE).takeIf { it > 0 }?.let { "turns ${apps(it)} back on" },
        n(ChangeKind.WAKE).takeIf { it > 0 }?.let { "wakes ${apps(it)}" },
    )
    if (parts.isEmpty()) return "Changes nothing"
    val text = if (parts.size == 1) parts[0] else parts.dropLast(1).joinToString(", ") + " and " + parts.last()
    return text.replaceFirstChar { it.uppercase() }
}

fun applyLabel(n: Int) = if (n == 1) "Apply 1 change" else "Apply $n changes"

@Composable
fun ProfilesScreen(state: UiState, vm: MainViewModel) {
    var creating by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<CustomProfile?>(null) }
    var deleting by remember { mutableStateOf<CustomProfile?>(null) }
    var confirmApply by remember { mutableStateOf(false) }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    val active = state.activeProfile
    val plan = state.plan
    val all: List<ProfileDef> = Profile.entries + state.customProfiles
    val editingProfile = state.customProfiles.firstOrNull { it.id == editing }

    Column(Modifier.fillMaxSize()) {
        ScreenTitle("Profiles", "Pick one to see exactly what it would change. Nothing happens until you apply it.")
        ReadOnlyNotice(state.readOnly()) { vm.reconnect(enableWireless = it) }
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(Space.xl)) {
            LazyColumn(
                Modifier.width(360.dp).fillMaxHeight().focusGroup().selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(Space.s),
            ) {
                items(all, key = { it.id }) { p ->
                    ProfileRow(p, selected = plan?.profile?.id == p.id || editing == p.id, active = active?.id == p.id) {
                        editing = null
                        vm.previewProfile(p)
                    }
                }
                item { NewProfileRow { creating = true } }
            }
            Box(Modifier.weight(1f).fillMaxHeight().focusGroup()) {
                when {
                    editingProfile != null -> CustomEditor(editingProfile, state, vm) { editing = null; vm.previewProfile(editingProfile) }
                    plan == null && state.applying != null -> ApplyingPanel(state.applying)
                    plan == null -> EmptyState(
                        "Choose a profile on the left",
                        "You'll see every app it would change, with what stops working. Untick anything you want to leave alone, then apply.",
                    )
                    else -> Preview(
                        plan, state, vm,
                        onEdit = { editing = it.id }, onRename = { renaming = it }, onDelete = { deleting = it },
                        onApply = { confirmApply = true },
                    )
                }
            }
        }
    }

    if (confirmApply) {
        val p = state.plan
        if (p == null) confirmApply = false
        else ApplyConfirm(p, state, onDismiss = { confirmApply = false }) { confirmApply = false; vm.applyPlan() }
    }
    if (creating) {
        CreateDialog(onDismiss = { creating = false }) { name, base ->
            creating = false
            editing = vm.createCustomProfile(name, base)
        }
    }
    renaming?.let { p ->
        NameDialog("Rename profile", p.name, "Rename", onDismiss = { renaming = null }) { renaming = null; vm.renameCustomProfile(p.id, it) }
    }
    deleting?.let { p ->
        ConfirmDialog(
            title = "Delete ${p.name}?",
            summary = if (active?.id == p.id) "This is your active profile. Deleting it changes nothing on the headset; apps stay as they are now."
            else "The profile is removed. Nothing on the headset changes.",
            confirmLabel = "Delete profile",
            danger = true,
            onConfirm = { deleting = null; editing = null; vm.deleteCustomProfile(p.id) },
            onDismiss = { deleting = null },
        )
    }
}

@Composable
private fun ProfileRow(p: ProfileDef, selected: Boolean, active: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 88.dp)
            .selectableSurface(selected, RoundedCornerShape(Radius.row), if (selected) Q2IColors.surfaceRaised else Q2IColors.surface, onClick = onClick)
            .then(if (selected) Modifier.border(2.dp, Q2IColors.action, RoundedCornerShape(Radius.row)) else Modifier)
            .padding(horizontal = Space.l, vertical = Space.m),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.m),
    ) {
        Column(Modifier.weight(1f)) {
            Text(p.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val text = when (p) {
                is Profile -> profileShort.getValue(p)
                is CustomProfile -> "Yours, from ${p.baseProfile.title}. " + if (p.actions.isEmpty()) "No apps set yet" else "${p.actions.size} apps set"
                else -> ""
            }
            Text(text, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (active) Badge("Active", Q2IColors.stateOn)
    }
}

@Composable
private fun NewProfileRow(onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 72.dp)
            .clickableSurface(RoundedCornerShape(Radius.row), onClick = onClick)
            .border(1.5.dp, Q2IColors.outline, RoundedCornerShape(Radius.row))
            .padding(horizontal = Space.l, vertical = Space.m),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.m),
    ) {
        Icon(Icons.Filled.Add, null, tint = Q2IColors.action)
        Column {
            Text("New profile…", style = MaterialTheme.typography.titleMedium, color = Q2IColors.action)
            Text("Start from one and choose app by app", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
        }
    }
}

@Composable
private fun Preview(
    plan: Plan,
    state: UiState,
    vm: MainViewModel,
    onEdit: (CustomProfile) -> Unit,
    onRename: (CustomProfile) -> Unit,
    onDelete: (CustomProfile) -> Unit,
    onApply: () -> Unit,
) {
    val custom = plan.profile as? CustomProfile
    val included = plan.changes.filter { it.pkg !in state.planExcluded }
    Column(Modifier.fillMaxSize()) {
        // Sticky header: what this is, and the one action.
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.panel)).background(Q2IColors.surface).padding(horizontal = Space.xl, vertical = Space.m),
            verticalArrangement = Arrangement.spacedBy(Space.s),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                Column(Modifier.weight(1f)) {
                    Text(
                        if (plan.isEmpty) "${plan.profile?.title}: nothing to change"
                        else "${plan.profile?.title}: ${plan.changes.size} ${if (plan.changes.size == 1) "change" else "changes"}",
                        style = MaterialTheme.typography.titleLarge,
                    )
                    Text(
                        when {
                            custom != null -> "Based on ${custom.baseProfile.title}, ${custom.actions.size} apps set differently. "
                            else -> ""
                        } + if (plan.isEmpty) "Your headset already matches it." else planSentence(included) + ".",
                        style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                    )
                }
                if (!plan.isEmpty) {
                    val allOn = state.planExcluded.isEmpty()
                    ActionChip(if (allOn) "Untick all" else "Tick all") { vm.setAllPlanLines(!allOn) }
                }
                QuietButton("Cancel", color = Q2IColors.textDim) { vm.dismissPlan() }
                PrimaryButton(applyLabel(included.size), enabled = included.isNotEmpty() && state.canWrite && state.idle, onClick = onApply)
            }
            if (custom != null || (!state.canWrite && !plan.isEmpty)) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                if (custom != null) {
                    ActionChip("Edit apps") { onEdit(custom) }
                    ActionChip("Rename") { onRename(custom) }
                    ActionChip("Delete") { onDelete(custom) }
                }
                Box(Modifier.weight(1f))
                if (!state.canWrite && !plan.isEmpty) {
                    Text("Preview only: applying needs Q2I's connection", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.caution)
                }
            }
        }
        Gap(Space.s)
        PlanList(plan, state, vm, Modifier.weight(1f))
    }
}

/** The plan's lines, one focus stop each, with what is left alone at the end. */
@Composable
fun PlanList(plan: Plan, state: UiState, vm: MainViewModel, modifier: Modifier = Modifier) {
    LazyColumn(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.s)) {
        items(plan.changes, key = { "${it.pkg}:${it.kind}" }) { c ->
            ChangeRow(
                c, state.data.byPkg[c.pkg]?.label ?: c.label, included = c.pkg !in state.planExcluded,
                overridden = state.override(c.pkg) != Override.FOLLOW_PROFILE,
            ) { vm.togglePlanLine(c.pkg) }
        }
        if (plan.skipped.isNotEmpty()) {
            item {
                Text(
                    "Left alone (${plan.skipped.size})", style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(top = Space.l, bottom = Space.xs),
                )
            }
            items(plan.skipped, key = { "skip:${it.pkg}" }) {
                Text(
                    "${it.label}: ${it.reason}", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                    modifier = Modifier.padding(horizontal = Space.l),
                )
            }
        }
    }
}

private fun ChangeKind.verb() = when (this) {
    ChangeKind.DISABLE -> "Turn off" to Q2IColors.stateOff
    ChangeKind.SLEEP -> "Deep sleep" to Q2IColors.stateSleep
    ChangeKind.ENABLE -> "Turn on" to Q2IColors.stateOn
    ChangeKind.WAKE -> "Wake up" to Q2IColors.stateOn
}

@Composable
private fun ChangeRow(c: Change, label: String, included: Boolean, overridden: Boolean, onToggle: () -> Unit) {
    val (verb, color) = c.kind.verb()
    val dim = if (included) 1f else 0.5f
    Row(
        Modifier.fillMaxWidth().heightIn(min = 60.dp)
            .toggleableSurface(included, RoundedCornerShape(Radius.row), Q2IColors.surface) { onToggle() }
            .padding(horizontal = Space.m, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.m),
    ) {
        Checkbox(
            checked = included, onCheckedChange = null,
            colors = CheckboxDefaults.colors(checkedColor = Q2IColors.action, checkmarkColor = Q2IColors.onAction, uncheckedColor = Q2IColors.textDim),
        )
        AppIcon(c.pkg, 36.dp)
        Column(Modifier.weight(1f)) {
            Text(
                if (c.label == c.pkg) label else c.label, style = MaterialTheme.typography.titleMedium,
                color = Q2IColors.text.copy(alpha = dim), maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            val (sub, color) = when {
                !included -> "Left as it is" to Q2IColors.textDim
                c.kind == ChangeKind.SLEEP -> SLEEP_TEXT to Q2IColors.textDim
                c.kind == ChangeKind.DISABLE && c.breaks.isNotBlank() -> "Stops working: ${c.breaks}" to Q2IColors.caution
                else -> c.reason to Q2IColors.textDim
            }
            Text(sub, style = MaterialTheme.typography.bodyMedium, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (overridden) Badge("Your choice", Q2IColors.textDim, outlined = true)
        if (c.risk >= Risk.MEDIUM) Badge(c.risk.plain(), Q2IColors.caution)
        Badge(verb, color.copy(alpha = if (included) 1f else 0.5f))
    }
}

/** Broad action: say what changes, and list the lines people rely on first. */
@Composable
fun ApplyConfirm(plan: Plan, state: UiState, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    val included = plan.changes.filter { it.pkg !in state.planExcluded }
    val risky = included.filter { it.risk >= Risk.MEDIUM }
    val lines = if (risky.isNotEmpty()) {
        risky.map { c ->
            val what = if (c.kind == ChangeKind.SLEEP) SLEEP_TEXT else c.breaks.ifBlank { "Some people rely on this." }
            "${c.label}: ${c.kind.verb().first.lowercase()}. $what"
        }
    } else included.map { "${it.label}: ${it.kind.verb().first.lowercase()}" }
    ConfirmDialog(
        title = "Apply ${plan.profile?.title ?: "these changes"}?",
        summary = planSentence(included) + ". Undo any time in Settings > Activity, or all at once in Settings." +
            if (risky.isNotEmpty()) "\n\nCheck these first. Some people rely on them:" else "",
        lines = lines,
        confirmLabel = applyLabel(included.size),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    )
}

/** App-by-app choices for a custom profile. Only apps Q2I may change are listed. */
@Composable
private fun CustomEditor(p: CustomProfile, state: UiState, vm: MainViewModel, onDone: () -> Unit) {
    val editable = remember(state.apps) {
        state.apps.filter { a ->
            val e = a.catalog
            e != null && !Protection.isProtected(a.pkg, e) && e.allowed.isNotEmpty()
        }.sortedBy { it.label.lowercase() }
    }
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.panel)).background(Q2IColors.surface).padding(horizontal = Space.xl, vertical = Space.l),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m),
        ) {
            Column(Modifier.weight(1f)) {
                Text("Editing ${p.name}", style = MaterialTheme.typography.titleLarge)
                Text(
                    "Each app starts as ${p.baseProfile.title} sets it. Saved as you go; nothing changes on the headset until you apply the profile.",
                    style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                )
            }
            PrimaryButton("Done, show preview") { onDone() }
        }
        Gap(Space.m)
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.s)) {
            items(editable, key = { it.pkg }) { app -> EditorRow(app, p, vm) }
            if (editable.isEmpty()) item { EmptyState("No apps to set", "No app on this headset can be changed by a profile.") }
        }
    }
}

@Composable
private fun EditorRow(app: AppInfo, p: CustomProfile, vm: MainViewModel) {
    val e = app.catalog ?: return
    val baseAction = e.actionFor(p.baseProfile)
    val chosen = p.actions[app.pkg]
    val options: List<Pair<ProfileAction?, String>> = listOf(
        null to "As ${p.baseProfile.title} (${baseAction.word()})",
        ProfileAction.KEEP to "Keep on",
        ProfileAction.SLEEP to "Deep sleep",
        ProfileAction.DISABLE to "Turn off",
    )
    fun allowed(a: ProfileAction?) = when (a) {
        ProfileAction.SLEEP -> Allowed.SLEEP in e.allowed
        ProfileAction.DISABLE -> Allowed.DISABLE in e.allowed
        else -> true
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 80.dp).clip(RoundedCornerShape(Radius.row)).background(Q2IColors.surface)
            .padding(horizontal = Space.l, vertical = Space.m),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(Space.m),
    ) {
        AppIcon(app.pkg, 40.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.s)) {
            Column {
                Text(app.label, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(e.description, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Segmented(
                options.map { it.second },
                options.indexOfFirst { it.first == chosen }.coerceAtLeast(0),
                enabled = { allowed(options[it].first) },
            ) { i -> vm.setCustomAction(p.id, app.pkg, options[i].first) }
        }
    }
}

@Composable
private fun CreateDialog(onDismiss: () -> Unit, onCreate: (String, Profile) -> Unit) {
    var name by remember { mutableStateOf("") }
    var base by remember { mutableStateOf(Profile.BALANCED) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Q2IColors.surfaceRaised,
        title = { Text("New profile", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
                OutlinedTextField(
                    name, { name = it }, label = { Text("Name") }, singleLine = true, textStyle = MaterialTheme.typography.bodyLarge,
                    placeholder = { Text("My ${base.title.lowercase()} profile") },
                )
                Text("Start from", style = MaterialTheme.typography.titleMedium)
                Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    Profile.entries.forEach { b -> Choice(b.title, base == b) { base = b } }
                }
                Text(
                    if (base == Profile.STOCK) "Starts with nothing changed; you pick every app." else profileText.getValue(base),
                    style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                )
            }
        },
        confirmButton = { PrimaryButton("Create and edit apps") { onCreate(name, base) } },
        dismissButton = { QuietButton("Cancel", onClick = onDismiss) },
    )
}

@Composable
private fun NameDialog(title: String, initial: String, confirm: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var name by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Q2IColors.surfaceRaised,
        title = { Text(title, style = MaterialTheme.typography.titleLarge) },
        text = { OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true, textStyle = MaterialTheme.typography.bodyLarge) },
        confirmButton = { PrimaryButton(confirm, enabled = name.isNotBlank()) { onConfirm(name) } },
        dismissButton = { QuietButton("Cancel", onClick = onDismiss) },
    )
}
