package dev.q2i.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.q2i.core.AppInfo
import dev.q2i.core.Change
import dev.q2i.core.ChangeKind
import dev.q2i.core.CustomProfile
import dev.q2i.core.Override
import dev.q2i.core.Profile
import dev.q2i.core.ProfileAction
import dev.q2i.core.ProfileDef
import dev.q2i.core.Protection
import dev.q2i.core.Risk
import dev.q2i.core.Allowed

private val profileText = mapOf(
    Profile.MINIMAL to "Everything optional is off: Store, social, Horizon Worlds, Explore, promotions, telemetry, assistant and ads.",
    Profile.BALANCED to "Promotions, Explore, Horizon Worlds, telemetry and ads are off. Store, social, browser and TV stay on.",
    Profile.STOCK to "Nothing is changed. Choosing this undoes the changes a profile made.",
)

private fun ProfileAction.word() = when (this) {
    ProfileAction.KEEP -> "on"
    ProfileAction.SLEEP -> "deep sleep"
    ProfileAction.DISABLE -> "off"
}

@Composable
fun ProfilesScreen(state: UiState, vm: MainViewModel) {
    var confirmRestore by remember { mutableStateOf(false) }
    var creating by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<CustomProfile?>(null) }
    var deleting by remember { mutableStateOf<CustomProfile?>(null) }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    val active = state.activeProfile
    val plan = state.plan
    val all: List<ProfileDef> = Profile.entries + state.customProfiles
    val editingProfile = state.customProfiles.firstOrNull { it.id == editing }

    Column(Modifier.fillMaxSize()) {
        ScreenTitle("Profiles", "Pick one to see exactly what it would change. Nothing happens until you press Apply.")
        LazyRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            items(all, key = { it.id }) { p ->
                ProfileCard(p, selected = plan?.profile?.id == p.id || editing == p.id, active = active?.id == p.id) {
                    editing = null
                    vm.previewProfile(p)
                }
            }
            item {
                Card(
                    onClick = { creating = true },
                    modifier = Modifier.width(220.dp).heightIn(min = 150.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = Q2IColors.background),
                    border = BorderStroke(2.dp, Q2IColors.surfaceHigh),
                ) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Filled.Add, null, tint = Q2IColors.accent)
                        Text("Customize…", style = MaterialTheme.typography.titleLarge)
                        Text("Start from a profile and choose app by app.", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
                    }
                }
            }
        }
        Gap()
        when {
            editingProfile != null -> CustomEditor(editingProfile, state, vm) { editing = null; vm.previewProfile(editingProfile) }
            plan == null -> Text("Choose a profile above to preview it.", color = Q2IColors.textDim, modifier = Modifier.weight(1f))
            else -> Column(Modifier.weight(1f)) {
                val custom = plan.profile as? CustomProfile
                val selectedCount = plan.packages.count { it !in state.planExcluded }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (plan.isEmpty) "${plan.profile?.title}: nothing to change."
                            else "${plan.profile?.title}: $selectedCount of ${plan.packages.size} apps will change",
                            style = MaterialTheme.typography.titleLarge,
                        )
                        if (custom != null) {
                            Text(
                                "Based on ${custom.baseProfile.title}, ${custom.actions.size} apps set differently",
                                style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                            )
                        }
                    }
                    if (custom != null) {
                        SecondaryButton("Edit apps") { editing = custom.id }
                        SecondaryButton("Rename") { renaming = custom }
                        SecondaryButton("Delete", color = Q2IColors.danger) { deleting = custom }
                    }
                    SecondaryButton("Cancel") { vm.dismissPlan() }
                    PrimaryButton(
                        if (selectedCount == plan.packages.size) "Apply" else "Apply $selectedCount",
                        enabled = selectedCount > 0 && state.canChange,
                    ) { vm.applyPlan() }
                }
                if (!state.canChange && !plan.isEmpty) {
                    Text("Applying needs Q2I's system connection. See Settings.", color = Q2IColors.warning)
                }
                if (!plan.isEmpty) {
                    Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "Untick anything you want to leave as it is. To keep an app on for good, set it to Keep on in Apps.",
                            style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim, modifier = Modifier.weight(1f),
                        )
                        val allOn = state.planExcluded.isEmpty()
                        TextButton({ vm.setAllPlanLines(!allOn) }, Modifier.heightIn(min = TouchTarget)) {
                            Text(if (allOn) "Untick all" else "Tick all")
                        }
                    }
                }
                LazyColumn(Modifier.weight(1f).padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(plan.changes, key = { "${it.pkg}:${it.kind}" }) { c ->
                        ChangeRow(c, state.label(c.pkg), included = c.pkg !in state.planExcluded, overridden = state.override(c.pkg) != Override.FOLLOW_PROFILE) {
                            vm.togglePlanLine(c.pkg)
                        }
                    }
                    if (plan.skipped.isNotEmpty()) {
                        item { Text("Left alone", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp)) }
                        items(plan.skipped) { Text("${it.label}: ${it.reason}", color = Q2IColors.textDim) }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Restore everything puts every package back exactly as it was before Q2I changed anything.",
                color = Q2IColors.textDim, modifier = Modifier.weight(1f),
            )
            SecondaryButton("Restore everything", enabled = state.canChange, color = Q2IColors.danger) { confirmRestore = true }
        }
    }

    if (confirmRestore) {
        AlertDialog(
            onDismissRequest = { confirmRestore = false },
            title = { Text("Restore everything?") },
            text = { Text("Every app Q2I turned off or put to sleep goes back to how it was. Your choices in Apps are kept.") },
            confirmButton = { TextButton({ confirmRestore = false; vm.restoreAll() }) { Text("Restore") } },
            dismissButton = { TextButton({ confirmRestore = false }) { Text("Cancel") } },
        )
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
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete ${p.name}?") },
            text = {
                Text(
                    if (active?.id == p.id) "This is your active profile. Deleting it changes nothing on the headset; apps stay as they are now."
                    else "The profile is removed. Nothing on the headset changes.",
                )
            },
            confirmButton = { TextButton({ deleting = null; editing = null; vm.deleteCustomProfile(p.id) }) { Text("Delete") } },
            dismissButton = { TextButton({ deleting = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun ProfileCard(p: ProfileDef, selected: Boolean, active: Boolean, onClick: () -> Unit) {
    Card(
        onClick = onClick,
        modifier = Modifier.width(300.dp).heightIn(min = 150.dp),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = if (selected) Q2IColors.surfaceHigh else Q2IColors.surface),
        border = if (selected) BorderStroke(2.dp, Q2IColors.accent) else null,
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(p.title, style = MaterialTheme.typography.titleLarge, maxLines = 1, modifier = Modifier.weight(1f, fill = false))
                if (active) Badge("Active", Q2IColors.accent)
            }
            val text = when (p) {
                is Profile -> profileText.getValue(p)
                is CustomProfile -> "Your profile, based on ${p.baseProfile.title}. " +
                    if (p.actions.isEmpty()) "No apps changed yet." else "${p.actions.size} apps set differently."
                else -> ""
            }
            Text(text, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
        }
    }
}

@Composable
private fun ChangeRow(c: Change, label: String, included: Boolean, overridden: Boolean, onToggle: () -> Unit) {
    val (verb, color) = when (c.kind) {
        ChangeKind.DISABLE -> "Turn off" to Q2IColors.danger
        ChangeKind.SLEEP -> "Deep sleep" to Q2IColors.sleep
        ChangeKind.ENABLE -> "Turn on" to Q2IColors.accent
        ChangeKind.WAKE -> "Wake up" to Q2IColors.accent
    }
    val dim = if (included) 1f else 0.5f
    Row(
        Modifier.fillMaxWidth().heightIn(min = 72.dp)
            .background(Q2IColors.surface, RoundedCornerShape(16.dp))
            .clickable(onClick = onToggle)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Checkbox(checked = included, onCheckedChange = { onToggle() })
        AppIcon(c.pkg, 40)
        Column(Modifier.weight(1f)) {
            Text(if (c.label == c.pkg) label else c.label, style = MaterialTheme.typography.titleMedium, color = Q2IColors.text.copy(alpha = dim))
            Text(c.reason, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim.copy(alpha = dim))
            if (included && c.breaks.isNotBlank() && (c.kind == ChangeKind.DISABLE || c.kind == ChangeKind.SLEEP)) {
                Text("Stops working: ${c.breaks}", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.warning)
            }
            if (!included) Text("Left as it is", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
        }
        if (overridden) Badge("Your choice", Q2IColors.info)
        if (c.risk >= Risk.MEDIUM) Badge("Risk: ${c.risk.name.lowercase()}", Q2IColors.warning)
        Badge(verb, color.copy(alpha = if (included) 1f else 0.5f))
    }
}

/** App-by-app choices for a custom profile. Only apps Q2I may change are listed. */
@Composable
private fun CustomEditor(p: CustomProfile, state: UiState, vm: MainViewModel, onDone: () -> Unit) {
    val editable = state.apps.filter { a ->
        val e = a.catalog
        e != null && !Protection.isProtected(a.pkg, e) && e.allowed.isNotEmpty()
    }.sortedBy { it.label.lowercase() }
    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text("Editing ${p.name}", style = MaterialTheme.typography.titleLarge)
                Text(
                    "Each app starts as ${p.baseProfile.title} sets it. Saved as you go; nothing changes on the headset until you apply the profile.",
                    style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                )
            }
            PrimaryButton("Done") { onDone() }
        }
        Gap(8)
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(editable, key = { it.pkg }) { app -> EditorRow(app, p, vm) }
            if (editable.isEmpty()) item { Text("No apps on this headset can be changed by a profile.", color = Q2IColors.textDim) }
        }
    }
}

@Composable
private fun EditorRow(app: AppInfo, p: CustomProfile, vm: MainViewModel) {
    val e = app.catalog ?: return
    val baseAction = e.actionFor(p.baseProfile)
    val chosen = p.actions[app.pkg]
    Row(
        Modifier.fillMaxWidth().heightIn(min = 72.dp).background(Q2IColors.surface, RoundedCornerShape(16.dp)).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AppIcon(app.pkg, 40)
        Column(Modifier.weight(1f)) {
            Text(app.label, style = MaterialTheme.typography.titleMedium, maxLines = 1)
            Text(e.description, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim, maxLines = 1)
        }
        FilterChip(
            selected = chosen == null, onClick = { vm.setCustomAction(p.id, app.pkg, null) },
            label = { Text("As ${p.baseProfile.title} (${baseAction.word()})") }, modifier = Modifier.heightIn(min = TouchTarget),
        )
        val options = listOfNotNull(
            ProfileAction.KEEP to "Keep on",
            (ProfileAction.SLEEP to "Deep sleep").takeIf { Allowed.SLEEP in e.allowed },
            (ProfileAction.DISABLE to "Turn off").takeIf { Allowed.DISABLE in e.allowed },
        )
        options.forEach { (a, title) ->
            FilterChip(
                selected = chosen == a, onClick = { vm.setCustomAction(p.id, app.pkg, a) },
                label = { Text(title) }, modifier = Modifier.heightIn(min = TouchTarget),
            )
        }
    }
}

@Composable
private fun CreateDialog(onDismiss: () -> Unit, onCreate: (String, Profile) -> Unit) {
    var name by remember { mutableStateOf("") }
    var base by remember { mutableStateOf(Profile.BALANCED) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New profile") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true, placeholder = { Text("My ${base.title.lowercase()} profile") })
                Text("Start from", style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Profile.entries.forEach { b ->
                        FilterChip(selected = base == b, onClick = { base = b }, label = { Text(b.title) }, modifier = Modifier.heightIn(min = TouchTarget))
                    }
                }
            }
        },
        confirmButton = { TextButton({ onCreate(name, base) }, Modifier.heightIn(min = TouchTarget)) { Text("Create") } },
        dismissButton = { TextButton(onDismiss, Modifier.heightIn(min = TouchTarget)) { Text("Cancel") } },
    )
}

@Composable
private fun NameDialog(title: String, initial: String, confirm: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var name by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true) },
        confirmButton = { TextButton({ onConfirm(name) }, Modifier.heightIn(min = TouchTarget), enabled = name.isNotBlank()) { Text(confirm) } },
        dismissButton = { TextButton(onDismiss, Modifier.heightIn(min = TouchTarget)) { Text("Cancel") } },
    )
}
