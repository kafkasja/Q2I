package dev.q2i.ui

import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import dev.q2i.core.SessionReport
import dev.q2i.health.HealthFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.q2i.core.AppKind
import dev.q2i.core.AppSource
import dev.q2i.core.LibraryApp
import dev.q2i.core.LibraryAppPrefs
import dev.q2i.core.LibraryFilter
import dev.q2i.core.LibraryQuery
import dev.q2i.core.LibrarySort
import dev.q2i.core.GamePreset
import dev.q2i.core.PerfProfile
import dev.q2i.core.formatBytes
import dev.q2i.core.relativeTime
import dev.q2i.data.CoverKind
import dev.q2i.data.Covers
import dev.q2i.launch.LaunchStage
import dev.q2i.launch.ProblemKind
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val filterTitles = mapOf(
    LibraryFilter.ALL to "All",
    LibraryFilter.VR to "VR",
    LibraryFilter.PANEL to "2D",
    LibraryFilter.SIDELOADED to "Sideloaded",
    LibraryFilter.META to "Meta",
    LibraryFilter.HIDDEN to "Hidden",
)

private val sorts = listOf(LibrarySort.NAME to "Name", LibrarySort.LAST_PLAYED to "Last played", LibrarySort.SIZE to "Size", LibrarySort.INSTALLED to "Newest")

private val CardShape = RoundedCornerShape(Radius.panel)

/**
 * The Library: every app you can start, with covers, search, favourites and one-tap Play. The cover art is the
 * one bold element; everything around it stays in the quiet panel style of the other tabs.
 */
@Composable
fun LibraryScreen(
    vm: LibraryViewModel,
    readOnly: ReadOnly?,
    onTurnOn: (String) -> Unit,
    onReconnect: (Boolean) -> Unit,
    canUninstall: (String) -> Boolean = { false },
    onUninstall: (String) -> Unit = {},
) {
    val s by vm.state.collectAsStateWithLifecycle()
    val searching = s.query.isNotBlank()
    val filter = s.file.filter
    Column(Modifier.fillMaxSize()) {
        ScreenTitle("Library", if (s.loading) "Looking for your games and apps…" else subtitle(s)) {
            SearchField(s.query, "Search your library", vm::setQuery)
            SecondaryButton("Tune all my games", enabled = !s.loading) { vm.openTune() }
            SecondaryButton("Launch options") { vm.openLaunchOptions() }
        }
        val usesBridge = s.profiles.isNotEmpty() || s.file.cleanLaunch.enabled || s.file.apps.values.any { it.cleanLaunch == true }
        if (usesBridge && readOnly != null) {
            Box(Modifier.padding(bottom = Space.m)) {
                Banner(Icons.Filled.Info, "Games still start, but game settings and clean launch need Q2I's connection.", Q2IColors.caution) {
                    readOnly.actionLabel?.let { l -> SecondaryButton(l) { onReconnect(readOnly.enablesWireless) } }
                }
            }
        }
        s.problem?.let { p ->
            val label = s.label(p.pkg)
            Box(Modifier.padding(bottom = Space.m)) {
                Banner(
                    Icons.Filled.Warning,
                    when (p.kind) {
                        ProblemKind.BLOCKED_BY_SYSTEM_MESSAGE ->
                            "$label hasn't started. A system message is probably open in the headset (for example \"Allow USB debugging?\"). Look around for it, answer it, then press Try again."
                        ProblemKind.CANNOT_START -> "Q2I can't start $label. Open it from Meta's library instead."
                    },
                    Q2IColors.caution,
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        if (p.kind == ProblemKind.BLOCKED_BY_SYSTEM_MESSAGE) SecondaryButton("Try again", enabled = s.launching == null) { vm.play(p.pkg) }
                        QuietButton("Dismiss") { vm.dismissProblem() }
                    }
                }
            }
        }
        if (!s.usageAccess && !s.loading) {
            Box(Modifier.padding(bottom = Space.m)) {
                Banner(
                    Icons.Filled.Info,
                    "Q2I can only show games you started from Q2I under \"Continue playing\". Run the PC setup again to allow usage access.",
                    Q2IColors.caution,
                )
            }
        }
        Row(Modifier.fillMaxWidth().padding(bottom = Space.l), verticalAlignment = Alignment.CenterVertically) {
            LazyRow(Modifier.weight(1f).selectableGroup(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                val shown = LibraryFilter.entries.filter { it != LibraryFilter.HIDDEN || (s.view.counts[it] ?: 0) > 0 || filter == it }
                items(shown, key = { it.name }) { f ->
                    val title = filterTitles.getValue(f)
                    Choice(if (s.loading) title else "$title (${s.view.counts[f] ?: 0})", filter == f) { vm.setFilter(f) }
                }
            }
            Gap(Space.m)
            Segmented(sorts.map { it.second }, sorts.indexOfFirst { it.first == s.file.sort }, enabled = { !searching }) { vm.setSort(sorts[it].first) }
        }

        val grid = rememberLazyGridState()
        // Sections appear above the grid once play times are read; a lazy grid keeps its first item in place, which
        // would scroll them out of sight. They appear once per load, so go to the top then.
        val hasSections = s.view.recent.isNotEmpty() || s.view.favourites.isNotEmpty()
        LaunchedEffect(hasSections) { if (hasSections) grid.scrollToItem(0) }
        LazyVerticalGrid(
            GridCells.Adaptive(220.dp),
            Modifier.fillMaxSize(),
            state = grid,
            horizontalArrangement = Arrangement.spacedBy(Space.l),
            verticalArrangement = Arrangement.spacedBy(Space.l),
            contentPadding = PaddingValues(bottom = Space.xl),
        ) {
            when {
                s.loading -> items(10) { SkeletonCard() }
                else -> {
                    if (!searching && filter == LibraryFilter.ALL) sections(s, vm)
                    if (s.view.all.isEmpty()) {
                        item(span = { GridItemSpan(maxLineSpan) }) { EmptyLibrary(s, vm) }
                    } else {
                        items(s.view.all, key = { it.pkg }) { app ->
                            GameCard(
                                app, s.file.prefs(app.pkg), s.coverRev, s.launching?.takeIf { it.pkg == app.pkg }?.stage,
                                preset = s.preset(app),
                                detail = detailLine(app, s.file.prefs(app.pkg), s.file.sort, s.now),
                                enabled = s.launching == null,
                                onPlay = { vm.play(app.pkg) }, onMore = { vm.openApp(app.pkg) },
                            )
                        }
                    }
                }
            }
        }
    }

    when (val d = s.dialog) {
        is LibraryDialog.App -> s.app(d.pkg)?.let { LibraryAppDialog(it, s, vm, canUninstall(it.pkg)) { vm.dismissDialog(); onUninstall(it.pkg) } }
        LibraryDialog.Options -> LaunchOptionsDialog(s, vm, readOnly, onReconnect)
        LibraryDialog.Tune -> TuneAllDialog(s, vm)
        is LibraryDialog.TurnOn -> ConfirmDialog(
            title = "Turn on ${s.label(d.pkg)}?",
            summary = if (readOnly == null) "${s.label(d.pkg)} is turned off. Turn it on to play it." else readOnly.text,
            confirmLabel = "Turn on",
            onConfirm = { vm.dismissDialog(); onTurnOn(d.pkg) },
            onDismiss = vm::dismissDialog,
        )
        null -> Unit
    }
}

private fun subtitle(s: LibraryUiState): String {
    val n = s.view.counts[LibraryFilter.ALL] ?: s.apps.size
    val vr = s.view.counts[LibraryFilter.VR] ?: 0
    return "$n apps, $vr of them in VR"
}

/** "Continue playing" (one wide hero card, then the rest) and "Favourites", only when not searching. */
private fun LazyGridScope.sections(s: LibraryUiState, vm: LibraryViewModel) {
    val recent = s.view.recent
    if (recent.isNotEmpty()) {
        item(span = { GridItemSpan(maxLineSpan) }, key = "h-recent") { SectionHeader("Continue playing") }
        item(span = { GridItemSpan(maxLineSpan) }, key = "row-recent") {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(Space.l)) {
                items(recent, key = { "r-" + it.pkg }) { app ->
                    val first = app == recent.first()
                    val prefs = s.file.prefs(app.pkg)
                    GameCard(
                        app, prefs, s.coverRev, s.launching?.takeIf { it.pkg == app.pkg }?.stage,
                        preset = s.preset(app),
                        detail = LibraryQuery.lastPlayed(app, prefs)?.let { "Played ${relativeTime(it, s.now)}" },
                        enabled = s.launching == null,
                        width = if (first) 460.dp else 300.dp,
                        hero = first,
                        onPlay = { vm.play(app.pkg) }, onMore = { vm.openApp(app.pkg) },
                    )
                }
            }
        }
    }
    if (s.view.favourites.isNotEmpty()) {
        item(span = { GridItemSpan(maxLineSpan) }, key = "h-fav") { SectionHeader("Favourites", modifier = Modifier.padding(top = Space.m)) }
        item(span = { GridItemSpan(maxLineSpan) }, key = "row-fav") {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(Space.l)) {
                items(s.view.favourites, key = { "f-" + it.pkg }) { app ->
                    GameCard(
                        app, s.file.prefs(app.pkg), s.coverRev, s.launching?.takeIf { it.pkg == app.pkg }?.stage,
                        preset = s.preset(app),
                        detail = null, enabled = s.launching == null, width = 260.dp,
                        onPlay = { vm.play(app.pkg) }, onMore = { vm.openApp(app.pkg) },
                    )
                }
            }
        }
    }
    if (recent.isNotEmpty() || s.view.favourites.isNotEmpty()) {
        item(span = { GridItemSpan(maxLineSpan) }, key = "h-all") { SectionHeader("All apps", modifier = Modifier.padding(top = Space.m)) }
    }
}

/** The game's preset for its badge; 2D apps take no game settings. */
private fun LibraryUiState.preset(app: LibraryApp): GamePreset =
    if (app.kind == AppKind.VR) GamePreset.of(profiles[app.pkg]) else GamePreset.DEFAULT

private fun detailLine(app: LibraryApp, prefs: LibraryAppPrefs, sort: LibrarySort, now: Instant): String? = when {
    sort == LibrarySort.SIZE -> app.sizeBytes?.let(::formatBytes)
    sort == LibrarySort.INSTALLED -> app.installedAt?.let { "Installed ${relativeTime(it, now)}" }
    else -> LibraryQuery.lastPlayed(app, prefs)?.let { "Played ${relativeTime(it, now)}" }
}

@Composable
private fun EmptyLibrary(s: LibraryUiState, vm: LibraryViewModel) {
    if (s.query.isNotBlank()) {
        EmptyState("No app matches \"${s.query}\"", "Check the spelling or clear the search.", Icons.Filled.Search) {
            QuietButton("Clear search") { vm.setQuery("") }
        }
    } else {
        val body = when (s.file.filter) {
            LibraryFilter.HIDDEN -> "Apps you hide from the library show up here."
            LibraryFilter.SIDELOADED -> "Apps installed with SideQuest or a PC show up here."
            LibraryFilter.ALL -> "Q2I didn't find any app it can start."
            else -> "No apps of this kind are installed."
        }
        EmptyState("Nothing here yet", body) {
            if (s.file.filter != LibraryFilter.ALL) QuietButton("Show all") { vm.setFilter(LibraryFilter.ALL) }
        }
    }
}

// ---- Cards ----

@Composable
private fun SkeletonCard() {
    Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(CardShape).background(Q2IColors.surface))
        Box(Modifier.width(140.dp).heightIn(min = 20.dp).clip(RoundedCornerShape(6.dp)).background(Q2IColors.surface))
    }
}

@Composable
private fun GameCard(
    app: LibraryApp,
    prefs: LibraryAppPrefs,
    coverRev: Int,
    launching: LaunchStage?,
    preset: GamePreset,
    detail: String?,
    enabled: Boolean,
    onPlay: () -> Unit,
    onMore: () -> Unit,
    width: Dp? = null,
    hero: Boolean = false,
) {
    val outer = if (width != null) Modifier.width(width) else Modifier.fillMaxWidth()
    Column(
        outer.clickableSurface(CardShape, Q2IColors.surface, enabled = enabled, onClick = onPlay)
            .semantics { if (prefs.favourite) stateDescription = "Favourite" },
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
            CoverArt(app, coverRev, Modifier.fillMaxSize())
            if (prefs.favourite) {
                Icon(
                    Icons.Filled.Star, null, tint = Q2IColors.action,
                    modifier = Modifier.align(Alignment.TopStart).padding(Space.s).background(Q2IColors.bg.copy(alpha = 0.6f), CircleShape).padding(6.dp).size(20.dp),
                )
            }
            IconAction(
                Icons.Filled.MoreVert, "More for ${app.label}",
                Modifier.align(Alignment.TopEnd).padding(Space.xs), background = Q2IColors.bg.copy(alpha = 0.6f), onClick = onMore,
            )
            if (preset != GamePreset.DEFAULT && launching == null) {
                Box(Modifier.align(Alignment.BottomEnd).padding(Space.s).background(Q2IColors.bg.copy(alpha = 0.8f), RoundedCornerShape(8.dp))) {
                    PresetBadge(preset)
                }
            }
            if (hero && launching == null) {
                Row(
                    Modifier.align(Alignment.BottomStart).padding(Space.l).background(Q2IColors.action, RoundedCornerShape(12.dp))
                        .padding(horizontal = Space.l, vertical = Space.s),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.xs),
                ) {
                    Icon(Icons.Filled.PlayArrow, null, tint = Q2IColors.onAction)
                    Text("Play", style = MaterialTheme.typography.labelLarge, color = Q2IColors.onAction)
                }
            }
            if (launching != null) {
                Box(Modifier.fillMaxSize().background(Q2IColors.bg.copy(alpha = 0.72f)), contentAlignment = Alignment.Center) {
                    LoadingState(launching.text)
                }
            }
        }
        Column(Modifier.padding(horizontal = Space.l, vertical = Space.m), verticalArrangement = Arrangement.spacedBy(Space.s)) {
            Text(
                app.label, style = if (hero) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                Badge(if (app.kind == AppKind.VR) "VR" else "2D", Q2IColors.textDim, outlined = true)
                if (app.source == AppSource.SIDELOADED) Badge("Sideloaded", Q2IColors.textDim, outlined = true)
                when {
                    !app.enabled -> Text("Turned off", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.stateOff, maxLines = 1)
                    detail != null -> Text(detail, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/** Banner and custom covers fill the frame; splash logos sit on a dark stage (they are made for one); else the icon. */
@Composable
private fun CoverArt(app: LibraryApp, coverRev: Int, modifier: Modifier) {
    val context = LocalContext.current
    val cover by produceState(Covers.cached(app.pkg, app.updatedAtMs), app.pkg, app.updatedAtMs, coverRev) {
        value = Covers.load(context, app.pkg, app.updatedAtMs)
    }
    val stage = Brush.verticalGradient(listOf(Q2IColors.surfaceRaised, Q2IColors.bg))
    Box(modifier.clip(CardShape).background(stage), contentAlignment = Alignment.Center) {
        val c = cover
        val img = c?.image
        when {
            c == null -> Unit
            img != null && (c.kind == CoverKind.CUSTOM || c.kind == CoverKind.BANNER) ->
                Image(img, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            img != null -> Image(img, null, Modifier.fillMaxSize().padding(Space.m), contentScale = ContentScale.Fit)
            else -> AppIcon(app.pkg, 72.dp)
        }
    }
}

// ---- Dialogs ----

@Composable
private fun LibraryAppDialog(app: LibraryApp, s: LibraryUiState, vm: LibraryViewModel, canUninstall: Boolean, onUninstall: () -> Unit) {
    val prefs = s.file.prefs(app.pkg)
    val vr = app.kind == AppKind.VR
    val saved = s.profiles[app.pkg]
    var edited by remember(app.pkg, saved) { mutableStateOf(saved ?: PerfProfile()) }
    val preset = GamePreset.of(saved)
    var custom by remember(app.pkg) { mutableStateOf(preset == GamePreset.CUSTOM) }
    val clean = s.file.cleanLaunchFor(app.pkg)
    val changes = vr && (saved != null || clean)
    AlertDialog(
        onDismissRequest = vm::dismissDialog,
        modifier = WideDialog,
        properties = WideDialogProperties,
        containerColor = Q2IColors.surfaceRaised,
        title = {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                    Text(app.label, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f, fill = false))
                    if (vr) PresetBadge(preset)
                }
                Text(dialogSubtitle(app, prefs, s.now), style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim)
            }
        },
        text = {
            LazyColumn(Modifier.heightIn(max = 560.dp), verticalArrangement = Arrangement.spacedBy(Space.l)) {
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                        PrimaryButton("Play", enabled = s.launching == null) { vm.play(app.pkg) }
                        if (changes) SecondaryButton("Play without changes", enabled = s.launching == null) { vm.play(app.pkg, plain = true) }
                    }
                }
                item { PlaytimeLine(app.pkg) }
                if (vr) item { PowerSavingNotice() }
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
                        SwitchRow("Favourite", "Shown at the top of your library.", prefs.favourite) { vm.toggleFavourite(app.pkg) }
                        SwitchRow("Hide from library", "Find it again under Hidden.", prefs.hidden) { vm.setHidden(app.pkg, it) }
                    }
                }
                if (vr) {
                    item {
                        val context = LocalContext.current
                        val reports by produceState(emptyList<SessionReport>(), app.pkg, s.file) {
                            value = withContext(Dispatchers.IO) { runCatching { HealthFiles.sessions(context).forPackage(app.pkg) }.getOrDefault(emptyList()) }
                        }
                        SessionReportList(reports, prefs.cleanLaunch == true) { vm.setCleanLaunch(app.pkg, true) }
                    }
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
                            Text("Clean launch for this game", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "Closes apps you don't need right before the game starts, for more free memory.",
                                style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                            )
                            Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                                Choice("Use default (${if (s.file.cleanLaunch.enabled) "On" else "Off"})", prefs.cleanLaunch == null) { vm.setCleanLaunch(app.pkg, null) }
                                Choice("On", prefs.cleanLaunch == true) { vm.setCleanLaunch(app.pkg, true) }
                                Choice("Off", prefs.cleanLaunch == false) { vm.setCleanLaunch(app.pkg, false) }
                            }
                        }
                    }
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
                            Text("Game settings", style = MaterialTheme.typography.titleMedium)
                            PresetPicker(if (custom) GamePreset.CUSTOM else preset) { p ->
                                if (p == GamePreset.CUSTOM) {
                                    custom = true
                                } else {
                                    custom = false
                                    vm.setPreset(app.pkg, p)
                                }
                            }
                            if (custom) {
                                PerfControls(edited) { edited = it }
                                Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                                    SecondaryButton("Save game settings", enabled = edited != (saved ?: PerfProfile())) {
                                        vm.saveGameProfile(app.pkg, edited.takeIf { it != PerfProfile() })
                                    }
                                    if (saved != null) QuietButton("Remove") { custom = false; vm.saveGameProfile(app.pkg, null) }
                                }
                            }
                            Text(
                                "Used when you start the game from Q2I. Q2I switches back to your all-games setting when the game ends.",
                                style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                            )
                        }
                    }
                }
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
                        Text("Cover", style = MaterialTheme.typography.titleMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                            SecondaryButton("Choose cover…") { vm.pickCover(app.pkg) }
                            if (prefs.customCover) QuietButton("Use default cover") { vm.resetCover(app.pkg) }
                        }
                    }
                }
                if (canUninstall) {
                    item {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                            Text(
                                "Removes the app and what it stored on the headset. Cloud saves and purchases stay; reinstall from Meta's library.",
                                style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim, modifier = Modifier.weight(1f),
                            )
                            DangerButton("Uninstall…", onClick = onUninstall)
                        }
                    }
                }
            }
        },
        confirmButton = { QuietButton("Close") { vm.dismissDialog() } },
    )
}

private fun dialogSubtitle(app: LibraryApp, prefs: LibraryAppPrefs, now: Instant): String {
    val kind = if (app.kind == AppKind.VR) "VR game" else "2D app"
    val source = when (app.source) {
        AppSource.STORE -> "from the Store"
        AppSource.SIDELOADED -> "sideloaded"
        AppSource.META -> "by Meta"
    }
    val parts = mutableListOf("$kind $source")
    app.sizeBytes?.let { parts += formatBytes(it) }
    LibraryQuery.lastPlayed(app, prefs)?.let { parts += "played ${relativeTime(it, now)}" }
    if (!app.enabled) parts += "turned off"
    return parts.joinToString(", ").replaceFirstChar { it.uppercase() }
}

@Composable
private fun LaunchOptionsDialog(s: LibraryUiState, vm: LibraryViewModel, readOnly: ReadOnly?, onReconnect: (Boolean) -> Unit) {
    val cl = s.file.cleanLaunch
    val others = remember(s.apps) { s.apps.filter { it.source != AppSource.META }.sortedBy { it.label.lowercase() } }
    AlertDialog(
        onDismissRequest = vm::dismissDialog,
        modifier = WideDialog,
        properties = WideDialogProperties,
        containerColor = Q2IColors.surfaceRaised,
        title = { Text("Launch options", style = MaterialTheme.typography.titleLarge) },
        text = {
            LazyColumn(Modifier.heightIn(max = 580.dp), verticalArrangement = Arrangement.spacedBy(Space.m)) {
                if (readOnly != null) {
                    item {
                        ReadOnlyNotice(readOnly, onReconnect)
                        Text("Without the connection Q2I can only close idle apps.", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
                    }
                }
                item {
                    SwitchRow(
                        "Clean launch for every game",
                        "Closes apps you don't need right before a VR game starts. You can change this per game.",
                        cl.enabled,
                    ) { on -> vm.updateCleanSettings { it.copy(enabled = on) } }
                }
                item {
                    SwitchRow(
                        "Close Meta apps you don't need while playing",
                        "Store, People, Explore, Tips… Never the system, Link, casting or audio.",
                        cl.stopMetaApps,
                    ) { on -> vm.updateCleanSettings { it.copy(stopMetaApps = on) } }
                }
                item {
                    SwitchRow("Close idle background apps", "Apps Android keeps in memory but isn't using.", cl.closeIdleApps) { on ->
                        vm.updateCleanSettings { it.copy(closeIdleApps = on) }
                    }
                }
                if (others.isNotEmpty()) {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
                            Text("Also close these apps", style = MaterialTheme.typography.titleMedium)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s), verticalArrangement = Arrangement.spacedBy(Space.s)) {
                                others.forEach { a ->
                                    val on = a.pkg in cl.alsoStop
                                    Choice(a.label, on, role = Role.Checkbox) {
                                        vm.updateCleanSettings { c -> c.copy(alsoStop = if (on) c.alsoStop - a.pkg else (c.alsoStop + a.pkg).distinct()) }
                                    }
                                }
                            }
                        }
                    }
                }
                item {
                    val text = when {
                        s.cleanPreviewLoading -> "Checking which apps are running…"
                        s.cleanPreview == null -> "Q2I can't see running apps without the connection."
                        s.cleanPreview.labels.isEmpty() -> "Right now this would close no apps" + if (cl.closeIdleApps) ", only idle background apps." else "."
                        else -> "Right now this would close: ${s.cleanPreview.labels.joinToString()}" + if (cl.closeIdleApps) ", plus idle background apps." else "."
                    }
                    Text(text, style = MaterialTheme.typography.bodyLarge)
                }
                s.file.lastCleanLaunch?.let { r ->
                    item {
                        val time = runCatching { DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault()).format(Instant.parse(r.at)) }.getOrDefault("")
                        val before = r.memBeforeBytes
                        val after = r.memAfterBytes
                        val mem = if (before != null && after != null) {
                            val d = after - before
                            "free memory ${formatBytes(before)} → ${formatBytes(after)} (${if (d >= 0) "+" else "−"}${formatBytes(kotlin.math.abs(d))})"
                        } else {
                            "free memory not measured"
                        }
                        Text(
                            "Last clean launch (${s.label(r.pkg)}, $time): $mem.",
                            style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                        )
                    }
                }
            }
        },
        confirmButton = { QuietButton("Close") { vm.dismissDialog() } },
    )
}
