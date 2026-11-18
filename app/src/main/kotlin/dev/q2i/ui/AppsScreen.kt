package dev.q2i.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.q2i.core.AppInfo
import dev.q2i.core.AppState
import dev.q2i.core.DebloatEngine
import dev.q2i.core.NotificationState
import dev.q2i.bridge.BridgeState
import dev.q2i.core.Override
import dev.q2i.core.ProfileAction
import dev.q2i.core.Resolution
import dev.q2i.core.Risk
import dev.q2i.core.Source
import dev.q2i.core.formatBytes
import dev.q2i.core.relativeTime
import java.time.Duration
import java.time.Instant
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue

/** Per data load: which apps can change and how long each has been idle. */
class AppsIndex(val data: DeviceData) {
    val idleDays: Map<String, Long> = data.apps.mapNotNull { a ->
        (a.lastUsed ?: a.installedAt)?.let { a.pkg to Duration.between(it, data.loadedAt).toDays() }
    }.toMap()
    val byFilter: Map<AppFilter, List<AppInfo>> = AppFilter.entries.associateWith { f -> data.apps.filter { f.test(it, this) } }
}

enum class AppFilter(val title: String, val test: (AppInfo, AppsIndex) -> Boolean) {
    CAN_CHANGE("Can change", { a, ix -> !ix.data.isLocked(a.pkg) }),
    CHANGED("Changed by you", { a, ix -> ix.data.override(a.pkg) != Override.FOLLOW_PROFILE }),
    OFF_OR_ASLEEP("Off or asleep", { a, _ -> a.state != AppState.NORMAL }),
    UNUSED("Unused games & apps", { a, ix -> a.isUserApp && (ix.idleDays[a.pkg] ?: 0) >= 30 }),
    PROTECTED("Protected", { a, ix -> ix.data.isLocked(a.pkg) }),
}

enum class AppSort(val title: String) { NAME("Name"), SIZE("Size"), LAST_USED("Last used") }

/** Colour of a per-app choice: state colours for states, neutral for "follow the profile". */
fun Override.color(): Color = when (this) {
    Override.FOLLOW_PROFILE -> Q2IColors.textDim
    Override.KEEP_ON -> Q2IColors.stateOn
    Override.SLEEP -> Q2IColors.stateSleep
    Override.OFF -> Q2IColors.stateOff
}

fun Risk.plain(): String = when (this) {
    Risk.SAFE, Risk.LOW -> "Safe to change"
    Risk.MEDIUM -> "Some people rely on this"
    Risk.HIGH, Risk.CRITICAL -> "The headset relies on this"
}

private fun category(app: AppInfo): String =
    app.catalog?.category?.takeIf { it.isNotBlank() && it != "other" }?.replace('_', ' ')?.replaceFirstChar { it.uppercase() }
        ?: "System service"

@Composable
fun AppsScreen(
    state: UiState,
    vm: MainViewModel,
    uninstall: (String) -> Unit,
    filter: AppFilter,
    onFilter: (AppFilter) -> Unit,
    sort: AppSort,
    onSort: (AppSort) -> Unit,
) {
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    val data = state.data
    val index = remember(data) { AppsIndex(data) }
    val shown = remember(index, filter, sort, query) {
        val q = query.trim().lowercase()
        index.byFilter[filter].orEmpty().asSequence()
            .filter { q.isEmpty() || q in it.label.lowercase() || q in it.pkg }
            .sortedWith(
                when (sort) {
                    AppSort.NAME -> compareBy { it.label.lowercase() }
                    AppSort.SIZE -> compareByDescending<AppInfo> { it.totalBytes }.thenBy { it.label.lowercase() }
                    AppSort.LAST_USED -> compareByDescending<AppInfo> { it.lastUsed ?: Instant.EPOCH }.thenBy { it.label.lowercase() }
                },
            ).toList()
    }
    val detailFocus = remember { FocusRequester() }
    val inputMode = LocalInputModeManager.current

    Column(Modifier.fillMaxSize()) {
        ScreenTitle("Apps", "${state.apps.size} apps on this headset. Select one to choose what Q2I does with it.") {
            SearchField(query) { query = it }
        }
        ReadOnlyNotice(state.readOnly()) { vm.reconnect(enableWireless = it) }
        Row(Modifier.fillMaxWidth().padding(bottom = Space.m), verticalAlignment = Alignment.CenterVertically) {
            LazyRow(Modifier.weight(1f).selectableGroup(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                items(AppFilter.entries) { f ->
                    Choice(if (state.loading) f.title else "${f.title} (${index.byFilter[f]?.size ?: 0})", filter == f) { onFilter(f) }
                }
            }
            Gap(Space.m)
            Segmented(AppSort.entries.map { it.title }, sort.ordinal) { onSort(AppSort.entries[it]) }
        }
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(Space.xl)) {
            LazyColumn(Modifier.weight(1.1f).fillMaxHeight().focusGroup().selectableGroup(), verticalArrangement = Arrangement.spacedBy(Space.s)) {
                if (state.loading) {
                    items(7) { SkeletonRow() }
                } else {
                    items(shown, key = { it.pkg }) { app ->
                        AppRow(app, data, app.pkg == selected) {
                            selected = app.pkg
                            if (inputMode.inputMode == InputMode.Keyboard) runCatching { detailFocus.requestFocus() }
                        }
                    }
                    if (shown.isEmpty()) item { EmptyFilter(filter, query) { query = ""; onFilter(AppFilter.CAN_CHANGE) } }
                }
            }
            val app = selected?.let { data.byPkg[it] }
            Box(Modifier.weight(1f).fillMaxHeight().focusGroup()) {
                if (app == null) {
                    EmptyState(
                        "Select an app",
                        "See what it does, whether it's safe to change, and choose: follow the profile, keep it on, deep sleep or turn it off.",
                    )
                } else {
                    AppDetail(app, data, state, vm, uninstall, detailFocus)
                }
            }
        }
    }
}

@Composable
internal fun SearchField(query: String, placeholder: String = "Search apps", onChange: (String) -> Unit) {
    OutlinedTextField(
        query, onChange,
        modifier = Modifier.width(340.dp).heightIn(min = TouchTarget),
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyLarge,
        placeholder = { Text(placeholder, style = MaterialTheme.typography.bodyLarge) },
        leadingIcon = { Icon(Icons.Filled.Search, null, tint = Q2IColors.textDim) },
        trailingIcon = {
            if (query.isNotEmpty()) IconAction(Icons.Filled.Close, "Clear search", tint = Q2IColors.textDim) { onChange("") }
        },
        shape = RoundedCornerShape(Radius.row),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = Q2IColors.action, unfocusedBorderColor = Q2IColors.outline,
            focusedContainerColor = Q2IColors.surface, unfocusedContainerColor = Q2IColors.surface,
            cursorColor = Q2IColors.action,
        ),
    )
}

@Composable
private fun EmptyFilter(filter: AppFilter, query: String, showAll: () -> Unit) {
    val (title, body) = when {
        query.isNotBlank() -> "No app matches \"$query\"" to "Check the spelling, or look in another filter."
        filter == AppFilter.CHANGED -> "You haven't set anything yet" to "Select an app and choose Keep on, Deep sleep or Turn off."
        filter == AppFilter.OFF_OR_ASLEEP -> "No apps are off or asleep" to "Apply a profile, or choose Deep sleep or Turn off for an app."
        filter == AppFilter.UNUSED -> "No unused games or apps" to "Everything you installed was opened in the last 30 days."
        filter == AppFilter.CAN_CHANGE -> "Nothing can be changed here" to "Q2I's catalog doesn't cover this OS build, so every app is protected."
        else -> "No apps here" to null
    }
    EmptyState(title, body) { if (filter != AppFilter.CAN_CHANGE || query.isNotBlank()) SecondaryButton("Show apps I can change", onClick = showAll) }
}

@Composable
private fun SkeletonRow() {
    Row(
        Modifier.fillMaxWidth().height(76.dp).clip(RoundedCornerShape(Radius.row)).background(Q2IColors.surface).padding(horizontal = Space.l),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.l),
    ) {
        Box(Modifier.size(44.dp).background(Q2IColors.surfaceRaised, RoundedCornerShape(12.dp)))
        Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
            Box(Modifier.width(220.dp).height(18.dp).background(Q2IColors.surfaceRaised, RoundedCornerShape(6.dp)))
            Box(Modifier.width(140.dp).height(14.dp).background(Q2IColors.surfaceRaised, RoundedCornerShape(6.dp)))
        }
    }
}

@Composable
private fun AppRow(app: AppInfo, data: DeviceData, selected: Boolean, onClick: () -> Unit) {
    val override = data.override(app.pkg)
    val locked = data.isLocked(app.pkg)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 76.dp)
            .selectableSurface(selected, RoundedCornerShape(Radius.row), if (selected) Q2IColors.surfaceRaised else Q2IColors.surface, onClick = onClick)
            .padding(horizontal = Space.l, vertical = Space.m),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.l),
    ) {
        AppIcon(app.pkg, 44.dp)
        Column(Modifier.weight(1f)) {
            Text(app.label, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            // Usage means nothing for a background service: show what it is instead.
            val sub = if (app.isUserApp) {
                val used = app.lastUsed?.let { "Used ${relativeTime(it, data.loadedAt)}" } ?: "Not opened yet"
                if (app.totalBytes > 0) "$used, ${formatBytes(app.totalBytes)}" else used
            } else category(app)
            Text(sub, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (locked) Icon(Icons.Filled.Lock, "Protected", tint = Q2IColors.textDim, modifier = Modifier.size(20.dp))
        if (override != Override.FOLLOW_PROFILE) Badge("You: ${override.title.lowercase()}", override.color(), outlined = true)
        StateBadge(app)
    }
}

@Composable
private fun AppDetail(app: AppInfo, data: DeviceData, state: UiState, vm: MainViewModel, uninstall: (String) -> Unit, focus: FocusRequester) {
    val e = app.catalog
    val allowed = data.allowed[app.pkg].orEmpty()
    val locked = data.isLocked(app.pkg)
    val res = vm.resolution(app, state)
    var details by rememberSaveable(app.pkg) { mutableStateOf(false) }
    var confirm by remember(app.pkg) { mutableStateOf<Override?>(null) }
    val current = data.override(app.pkg)

    Panel {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Space.l)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.l)) {
                AppIcon(app.pkg, 64.dp)
                Column(Modifier.weight(1f)) {
                    Text(app.label, style = MaterialTheme.typography.titleLarge)
                    Text(
                        listOfNotNull(
                            if (app.isUserApp) "Installed by you" else category(app),
                            e?.risk?.plain(),
                        ).joinToString(". "),
                        style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                    )
                }
                StateBadge(app)
            }
            if (e != null && e.description.isNotBlank()) Text(e.description, style = MaterialTheme.typography.bodyLarge)
            val facts = listOfNotNull(
                "Uses ${formatBytes(app.totalBytes)}".takeIf { app.totalBytes > 0 },
                if (app.isUserApp) "Opened for ${app.foreground30d.toMinutes()} min in the last 30 days" else null,
                if (app.runsInBackground) "Runs in the background" else null,
            )
            if (facts.isNotEmpty()) Text(facts.joinToString(". ") + ".", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)

            EffectiveState(app, res)

            if (locked) {
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.row)).background(Q2IColors.surfaceRaised).padding(Space.l),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m),
                ) {
                    Icon(Icons.Filled.Lock, null, tint = Q2IColors.textDim)
                    Text(
                        when {
                            app.isUserApp -> "Q2I can't change this app."
                            e == null -> "Not in Q2I's catalog, so Q2I leaves it alone."
                            else -> "Protected: the headset needs this to work properly, so it always stays on."
                        },
                        style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                    )
                }
                // Undo is always possible, even for protected packages.
                if (app.pkg in state.applied.disabled || app.pkg in state.applied.sleeping) {
                    SecondaryButton("Restore original state", enabled = state.canWrite && state.idle) { vm.restoreOne(app.pkg) }
                }
            } else {
                Text("What Q2I does with this app", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = Space.s))
                OverrideControl(
                    current = current,
                    allowed = allowed,
                    enabled = state.canWrite && state.idle,
                    profileName = state.activeProfile?.title ?: "Stock",
                    breaks = e?.breaks.orEmpty(),
                    focus = focus,
                    onSelect = { o ->
                        val risky = (e?.risk ?: Risk.SAFE) >= Risk.MEDIUM && (o == Override.OFF || o == Override.SLEEP)
                        if (risky) confirm = o else vm.setOverride(app.pkg, o)
                    },
                )
                if (!state.canWrite) {
                    Text("You can look at every option. Changing one needs Q2I's connection.", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.caution)
                }
            }

            if (app.isUserApp || DebloatEngine.isMetaPackage(app.pkg)) NotificationsControl(app, state, vm)

            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                QuietButton(if (details) "Hide details" else "Details", color = Q2IColors.textDim) { details = !details }
                Box(Modifier.weight(1f))
                if (vm.mayUninstall(app.pkg)) DangerButton("Uninstall…", enabled = state.idle) { uninstall(app.pkg) }
            }
            if (details) {
                Text(
                    "Package: ${app.pkg}" + (e?.let { "\nCatalog risk level: ${it.risk.name.lowercase()}" } ?: ""),
                    style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                )
            }
        }
    }

    confirm?.let { o ->
        val verb = if (o == Override.OFF) "Turn off" else "Put to deep sleep"
        ConfirmDialog(
            title = "$verb ${app.label}?",
            summary = if (o == Override.OFF) {
                e?.breaks?.takeIf { it.isNotBlank() }?.let { "Stops working: $it" } ?: "${app.label} is switched off completely until you choose another option."
            } else SLEEP_TEXT,
            lines = listOf("Some people rely on this app. You can undo it here or in Settings > Activity."),
            confirmLabel = verb,
            danger = o == Override.OFF,
            onConfirm = { confirm = null; vm.setOverride(app.pkg, o) },
            onDismiss = { confirm = null },
        )
    }
}

/** "Notifications: Allowed / Blocked" for one app. Blocking revokes the app's notification permission; undo puts it back exactly. */
@Composable
private fun NotificationsControl(app: AppInfo, state: UiState, vm: MainViewModel) {
    val connected = state.bridge is BridgeState.Connected
    LaunchedEffect(app.pkg, connected) { if (connected) vm.loadNotifications(app.pkg) }
    val all by vm.notifications.collectAsState()
    val status = all[app.pkg]
    Text("Notifications", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = Space.s))
    val note: String? = when {
        status == null && !connected -> "Q2I needs Q2I's connection to see this app's notifications."
        status == null -> null
        status.state == NotificationState.NOT_USED -> "This app doesn't show notifications."
        status.state == NotificationState.FIXED -> "Allowed. The headset keeps notifications on for this app."
        status.state == NotificationState.BLOCKED -> "Blocked. They were switched off in the headset's settings, or the app was never allowed to show them."
        status.state == NotificationState.ALLOWED && !status.mayChange -> "Allowed. Q2I leaves this app's notifications alone because the headset needs it."
        else -> null
    }
    if (status == null && connected) {
        LoadingState("Checking notifications…")
        return
    }
    if (note != null || status == null) {
        Text(note.orEmpty(), style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
        return
    }
    val blocked = status.state == NotificationState.BLOCKED_BY_Q2I
    val enabled = state.canWrite && state.idle
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.panel)).background(Q2IColors.bg).padding(Space.xs + 2.dp).selectableGroup(),
        verticalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
        ChoiceRow(
            "Allowed",
            if (blocked) "Back to how it was before Q2I blocked them." else "${app.label} can show notifications.",
            selected = !blocked, enabled = enabled, color = Q2IColors.stateOn,
        ) { if (blocked) vm.setNotificationsBlocked(app.pkg, false) }
        ChoiceRow(
            "Blocked",
            "No pop-ups or notification sounds from ${app.label}. If it is open, it closes.",
            selected = blocked, enabled = enabled, color = Q2IColors.stateOff,
        ) { if (!blocked) vm.setNotificationsBlocked(app.pkg, true) }
    }
}

/** What deep sleep does, for every place that offers it (the catalog's "breaks" text is about turning off). */
const val SLEEP_TEXT = "Can't run in the background. Opens normally when you start it."

private fun AppState.matches(a: ProfileAction) = when (this) {
    AppState.NORMAL -> a == ProfileAction.KEEP
    AppState.SLEEPING -> a == ProfileAction.SLEEP
    AppState.DISABLED -> a == ProfileAction.DISABLE
}

private fun AppState.word() = when (this) {
    AppState.NORMAL -> "On"
    AppState.SLEEPING -> "In deep sleep"
    AppState.DISABLED -> "Off"
}

/** One line: what state the app is in and who decided it. */
@Composable
private fun EffectiveState(app: AppInfo, res: Resolution) {
    val color = when (res.action) {
        ProfileAction.KEEP -> Q2IColors.stateOn
        ProfileAction.SLEEP -> Q2IColors.stateSleep
        ProfileAction.DISABLE -> Q2IColors.stateOff
    }
    val text = if (app.state.matches(res.action)) res.describe()
    else "${app.state.word()} right now. Planned: ${res.describe().replaceFirstChar { it.lowercase() }}."
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
        StateDot(color)
        Text(
            text, style = MaterialTheme.typography.titleMedium,
            color = if (res.source == Source.USER) Q2IColors.text else Q2IColors.textDim,
        )
    }
}

/**
 * Four stacked choices, sized for a controller ray. The chosen one carries its state colour;
 * unavailable ones stay visible with the reason, so nothing is a mystery. One focus stop each,
 * and the chosen one stays focusable.
 */
@Composable
fun OverrideControl(
    current: Override,
    allowed: Set<Override>,
    enabled: Boolean,
    profileName: String,
    breaks: String,
    focus: FocusRequester? = null,
    onSelect: (Override) -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.panel)).background(Q2IColors.bg).padding(Space.xs + 2.dp).selectableGroup(),
        verticalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
        Override.entries.forEach { o ->
            val ok = o in allowed
            val caption = when (o) {
                Override.FOLLOW_PROFILE -> "Do what the $profileName profile says."
                Override.KEEP_ON -> "Always on. Profiles and suggestions leave it alone."
                Override.SLEEP -> if (ok) SLEEP_TEXT else "Not available: Q2I's catalog doesn't allow deep sleep for this app."
                Override.OFF ->
                    if (!ok) "Not available: Q2I's catalog doesn't allow turning this app off."
                    else if (breaks.isNotBlank()) "Switched off completely. Stops working: $breaks"
                    else "Switched off completely until you choose another option."
            }
            val mod = if (focus != null && current == o) Modifier.focusRequester(focus) else Modifier
            ChoiceRow(o.title, caption, selected = current == o, enabled = enabled && ok, color = o.color(), modifier = mod) { onSelect(o) }
        }
    }
}

@Composable
fun ChoiceRow(
    title: String,
    caption: String,
    selected: Boolean,
    enabled: Boolean,
    color: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val alpha = if (enabled || selected) 1f else 0.5f
    val dot = if (color == Q2IColors.textDim) Q2IColors.action else color
    Row(
        modifier.fillMaxWidth().heightIn(min = 72.dp)
            .selectableSurface(
                selected, RoundedCornerShape(Radius.row), if (selected) Q2IColors.surfaceRaised else Color.Transparent,
                enabled = enabled || selected, role = Role.RadioButton,
            ) { if (enabled) onClick() }
            .padding(horizontal = Space.l, vertical = Space.m),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.l),
    ) {
        Box(
            Modifier.size(24.dp).background(if (selected) dot else Q2IColors.surfaceRaised, androidx.compose.foundation.shape.CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) Box(Modifier.size(9.dp).background(Q2IColors.bg, androidx.compose.foundation.shape.CircleShape))
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = Q2IColors.text.copy(alpha = alpha))
            Text(caption, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim.copy(alpha = alpha))
        }
    }
}
