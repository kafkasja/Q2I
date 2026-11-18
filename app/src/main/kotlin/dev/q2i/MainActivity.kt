package dev.q2i

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.activity.result.contract.ActivityResultContracts
import dev.q2i.core.ChangeKind
import dev.q2i.core.LogEntry
import dev.q2i.shell.ShellStarter
import dev.q2i.ui.LibraryEvent
import dev.q2i.ui.files.FilesEvent
import dev.q2i.ui.files.FilesScreen
import dev.q2i.ui.files.FilesViewModel
import dev.q2i.ui.LibraryScreen
import dev.q2i.ui.LibraryViewModel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import dev.q2i.ui.ActivityScreen
import dev.q2i.ui.AppFilter
import dev.q2i.ui.AppSort
import dev.q2i.ui.AppsScreen
import dev.q2i.ui.HealthEvent
import dev.q2i.ui.HealthScreen
import dev.q2i.ui.HealthViewModel
import dev.q2i.ui.LocalUiPrefs
import dev.q2i.ui.MainViewModel
import dev.q2i.ui.OnboardingScreen
import dev.q2i.ui.OverviewScreen
import dev.q2i.ui.ProfilesScreen
import dev.q2i.ui.Q2IColors
import dev.q2i.ui.Q2IIcons
import dev.q2i.ui.Q2ITheme
import dev.q2i.ui.QuietButton
import dev.q2i.ui.SettingsScreen
import dev.q2i.ui.Space
import dev.q2i.ui.UiPrefs
import dev.q2i.ui.UpdatesEvent
import dev.q2i.ui.UpdatesViewModel
import dev.q2i.ui.exportText
import dev.q2i.ui.readOnlyReason
import dev.q2i.ui.selectableSurface
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue

/**
 * Rail tabs in three groups, separated by a rule: what you use the headset for (Library, Files), what Q2I tunes
 * (Overview, Health, Apps, Profiles), and Q2I itself (Activity, Settings). [group] decides where the rules go.
 */
enum class Tab(val title: String, val icon: ImageVector, val group: Int) {
    LIBRARY("Library", Q2IIcons.Grid, 0),
    FILES("Files", Q2IIcons.Folder, 0),
    OVERVIEW("Overview", Icons.Filled.Home, 1),
    HEALTH("Health", Icons.Filled.Favorite, 1),
    APPS("Apps", Icons.Filled.List, 1),
    PROFILES("Profiles", Q2IIcons.Tune, 1),
    ACTIVITY("Activity", Q2IIcons.History, 2),
    SETTINGS("Settings", Icons.Filled.Settings, 2),
}

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()
    private val healthVm: HealthViewModel by viewModels()
    private val libraryVm: LibraryViewModel by viewModels()
    private val updatesVm: UpdatesViewModel by viewModels()
    private val filesVm: FilesViewModel by viewModels()
    /** The Files tab is showing (re-checked in onResume: file access may have changed in Settings). */
    @Volatile private var filesVisible = false
    private val vpnConsent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        updatesVm.vpnConsentResult(it.resultCode == RESULT_OK)
    }
    private val pickCover = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> libraryVm.coverPicked(uri) }
    private val prefs by lazy { UiPrefs(applicationContext) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Panel prefs are read on IO; the content appears once they are known (a few ms).
        lifecycleScope.launch { prefs.load() }
        setContent {
            Q2ITheme {
                CompositionLocalProvider(LocalUiPrefs provides prefs) {
                    val state by vm.state.collectAsStateWithLifecycle()
                    val health by healthVm.state.collectAsStateWithLifecycle()
                    val updates by updatesVm.state.collectAsStateWithLifecycle()
                    var pauseUpdates by rememberSaveable { mutableStateOf(true) }
                    val libraryMsg by remember { libraryVm.state.map { it.message }.distinctUntilChanged() }.collectAsStateWithLifecycle(null)
                    val filesMsg by remember { filesVm.state.map { it.message }.distinctUntilChanged() }.collectAsStateWithLifecycle(null)
                    var tab by rememberSaveable { mutableStateOf(if (openedAsFiles(intent)) Tab.FILES else Tab.LIBRARY) }
                    LaunchedEffect(Unit) { openFilesRequests.collect { tab = Tab.FILES } }
                    var appsFilter by rememberSaveable { mutableStateOf(AppFilter.CAN_CHANGE) }
                    var appsSort by rememberSaveable { mutableStateOf(AppSort.NAME) }
                    val snackbar = remember { SnackbarHostState() }

                    LaunchedEffect(Unit) { healthVm.events.collect(::onHealthEvent) }
                    LaunchedEffect(Unit) { libraryVm.events.collect(::onLibraryEvent) }
                    LaunchedEffect(libraryMsg?.id) {
                        val m = libraryMsg ?: return@LaunchedEffect
                        val r = snackbar.showSnackbar(
                            m.text, actionLabel = m.actionLabel,
                            duration = if (m.action != null) SnackbarDuration.Long else SnackbarDuration.Short,
                        )
                        if (r == SnackbarResult.ActionPerformed) m.action?.invoke()
                        libraryVm.clearMessage(m.id)
                    }
                    LaunchedEffect(Unit) { updatesVm.events.collect(::onUpdatesEvent) }
                    LaunchedEffect(Unit) { filesVm.events.collect(::onFilesEvent) }
                    LaunchedEffect(tab) {
                        filesVisible = tab == Tab.FILES
                        if (tab == Tab.FILES) filesVm.onEnter()
                    }
                    LaunchedEffect(filesMsg?.id) {
                        val m = filesMsg ?: return@LaunchedEffect
                        val r = snackbar.showSnackbar(
                            m.text, actionLabel = m.actionLabel,
                            duration = if (m.action != null) SnackbarDuration.Long else SnackbarDuration.Short,
                        )
                        if (r == SnackbarResult.ActionPerformed) m.action?.invoke()
                        filesVm.clearMessage(m.id)
                    }
                    LaunchedEffect(updates.message) {
                        updates.message?.let { snackbar.showSnackbar(it); updatesVm.clearMessage() }
                    }
                    LaunchedEffect(health.message) {
                        health.message?.let { snackbar.showSnackbar(it); healthVm.clearMessage() }
                    }
                    // One message at a time, keyed by id, so a replaced text never cancels or repeats another.
                    val msg = state.messages.firstOrNull()
                    LaunchedEffect(msg?.id) {
                        msg ?: return@LaunchedEffect
                        val r = snackbar.showSnackbar(
                            msg.text, actionLabel = msg.actionLabel,
                            duration = if (msg.action != null) SnackbarDuration.Long else SnackbarDuration.Short,
                        )
                        if (r == SnackbarResult.ActionPerformed) msg.action?.invoke()
                        vm.messageShown(msg.id)
                    }

                    Scaffold(
                        snackbarHost = {
                            SnackbarHost(snackbar) { data ->
                                Snackbar(
                                    modifier = Modifier.widthIn(max = 760.dp).padding(Space.l),
                                    shape = RoundedCornerShape(14.dp),
                                    containerColor = Q2IColors.surfaceRaised,
                                    contentColor = Q2IColors.text,
                                    action = data.visuals.actionLabel?.let { label -> { QuietButton(label) { data.performAction() } } },
                                ) { Text(data.visuals.message, style = MaterialTheme.typography.bodyLarge) }
                            }
                        },
                        containerColor = Q2IColors.bg,
                    ) { pad ->
                        val onboarded = prefs.onboarded ?: return@Scaffold
                        if (!onboarded) {
                            Box(Modifier.fillMaxSize().padding(pad)) {
                                OnboardingScreen(state, vm, pauseUpdates, { pauseUpdates = it }) { _, sawUpdates ->
                                    // Only an answer the user saw counts; skipping earlier leaves the Overview question.
                                    if (sawUpdates) {
                                        if (pauseUpdates) updatesVm.setOsPaused(true) else updatesVm.dismissAsk()
                                    }
                                    prefs.markOnboarded(true)
                                    tab = Tab.OVERVIEW
                                }
                            }
                            return@Scaffold
                        }
                        Row(Modifier.fillMaxSize().padding(pad)) {
                            Rail(tab) { tab = it }
                            Box(Modifier.weight(1f).fillMaxHeight().padding(horizontal = Space.xxl, vertical = Space.xl)) {
                                when (tab) {
                                    Tab.LIBRARY -> LibraryScreen(
                                        libraryVm, readOnlyReason(state.bridge, catalogFound = true, state.osBuild),
                                        onTurnOn = { vm.toggle(it, ChangeKind.ENABLE) },
                                        onReconnect = { vm.reconnect(enableWireless = it) },
                                    )
                                    Tab.FILES -> FilesScreen(
                                        filesVm, health, healthVm, readOnlyReason(state.bridge, catalogFound = true, state.osBuild),
                                        onReconnect = { vm.reconnect(enableWireless = it) },
                                    )
                                    Tab.OVERVIEW -> OverviewScreen(
                                        state, vm, ::uninstall,
                                        openProfiles = { tab = Tab.PROFILES },
                                        openUnusedApps = { appsFilter = AppFilter.UNUSED; appsSort = AppSort.SIZE; tab = Tab.APPS },
                                        openActivity = { tab = Tab.ACTIVITY },
                                        health = health,
                                        healthVm = healthVm,
                                        openHealth = { tab = Tab.HEALTH },
                                        updates = updates,
                                        updatesVm = updatesVm,
                                    )
                                    Tab.HEALTH -> HealthScreen(
                                        healthVm, health, readOnlyReason(state.bridge, catalogFound = true, state.osBuild),
                                    ) { vm.reconnect(enableWireless = it) }
                                    Tab.APPS -> AppsScreen(state, vm, ::uninstall, appsFilter, { appsFilter = it }, appsSort, { appsSort = it })
                                    Tab.PROFILES -> ProfilesScreen(state, vm)
                                    Tab.ACTIVITY -> ActivityScreen(state, vm, ::share)
                                    Tab.SETTINGS -> SettingsScreen(state, vm, updates, updatesVm, ::openSettings) { prefs.markOnboarded(false) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /** Started from the "Q2I Files" launcher entry. */
    private fun openedAsFiles(i: Intent?) = i?.component?.className == "dev.q2i.FilesLauncher"

    private val openFilesRequests = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (openedAsFiles(intent)) openFilesRequests.tryEmit(Unit)
    }

    override fun onResume() {
        super.onResume()
        vm.refresh()
        healthVm.onReturnFromSettings()
        libraryVm.restoreIfNoSession()
        libraryVm.refresh()
        updatesVm.refresh()
        if (filesVisible) filesVm.onEnter()
        // Shell mode: report a start as done (the crash guard counts starts that never show), and keep the watcher running.
        val shellStart = intent?.getLongExtra(ShellStarter.EXTRA_SHELL_START, 0L) ?: 0L
        if (shellStart != 0L) intent?.removeExtra(ShellStarter.EXTRA_SHELL_START)
        val app = applicationContext
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                if (shellStart != 0L) ShellStarter.markReady(app, shellStart)
                ShellStarter.ensureWatching(app)
            }.onFailure { android.util.Log.w("Q2I", "Shell mode check failed", it) }
        }
    }

    private fun uninstall(pkg: String) {
        runCatching { startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg"))) }
            .onFailure { vm.message("The headset can't uninstall this app from here. Uninstall it from your library.") }
    }

    /** Writes [text] to an export file on IO, then opens the share sheet. */
    private fun shareText(name: String, title: String, text: () -> String, onFail: (String) -> Unit) {
        lifecycleScope.launch {
            val uri = runCatching {
                withContext(Dispatchers.IO) {
                    val dir = File(cacheDir, "exports").apply { mkdirs() }
                    val file = File(dir, name).apply { writeText(text()) }
                    FileProvider.getUriForFile(this@MainActivity, "dev.q2i.files", file)
                }
            }.getOrElse { onFail("Q2I couldn't write the export: ${it.message}"); return@launch }
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            runCatching { startActivity(Intent.createChooser(send, title)) }
                .onFailure { onFail("No app to share the export with") }
        }
    }

    private fun share(log: List<LogEntry>, label: (String) -> String) =
        shareText("q2i-activity.txt", "Export activity", { exportText(log, label) }) { vm.message(it) }

    private fun onHealthEvent(e: HealthEvent) {
        when (e) {
            is HealthEvent.OpenSettings -> {
                val opened = e.actions.any { action -> runCatching { startActivity(Intent(action)) }.isSuccess }
                if (!opened) healthVm.message("Open Settings > System > Power on the headset to change Auto sleep.")
            }
            is HealthEvent.Launch -> runCatching { startActivity(e.intent) }.onFailure {
                libraryVm.launchFailed(e.pkg)
                healthVm.message("Q2I can't start this app; start it from your library.")
            }
            is HealthEvent.Share -> shareText("q2i-health.txt", "Export health report", { e.text }) { healthVm.message(it) }
            HealthEvent.PackagesChanged -> vm.refresh()
        }
    }

    private fun onUpdatesEvent(e: UpdatesEvent) {
        when (e) {
            is UpdatesEvent.NeedVpnConsent -> runCatching { vpnConsent.launch(e.intent) }
                .onFailure { updatesVm.vpnConsentResult(false) }
            // The platform constant is hidden; on Quest this action opens Meta's Software update page.
            UpdatesEvent.OpenSoftwareUpdate -> runCatching { startActivity(Intent("android.settings.SYSTEM_UPDATE_SETTINGS")) }
                .onFailure {
                    runCatching { startActivity(Intent(android.provider.Settings.ACTION_SETTINGS)) }
                    updatesVm.message("Open Settings > System > Software update")
                }
        }
    }

    private fun onFilesEvent(e: FilesEvent) {
        when (e) {
            FilesEvent.OpenAllFilesAccess -> {
                val opened = listOf(
                    Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")),
                    Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
                ).any { runCatching { startActivity(it) }.isSuccess }
                if (!opened) filesVm.message("Run the Q2I setup on your computer again to allow access to files.")
            }
            is FilesEvent.View -> runCatching {
                startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(e.uri, e.mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            }.onFailure { filesVm.message("No app on the headset can open ${if (e.ext.isEmpty()) "this file" else ".${e.ext} files"}.") }
            is FilesEvent.InstallWithSystem -> {
                if (!packageManager.canRequestPackageInstalls()) {
                    runCatching { startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))) }
                    filesVm.message("Allow Q2I to install apps, then come back and tap Install again. Game files (OBB) need the system connection.")
                } else {
                    runCatching {
                        startActivity(
                            Intent(Intent.ACTION_VIEW).setDataAndType(e.uri, "application/vnd.android.package-archive")
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                        )
                    }.onFailure { filesVm.message("Android's installer isn't available on this headset.") }
                }
            }
            FilesEvent.StorageChanged -> healthVm.refresh(force = true)
            FilesEvent.PackagesChanged -> { vm.refresh(); libraryVm.refresh() }
            is FilesEvent.Uninstall -> uninstall(e.pkg)
        }
    }

    private fun onLibraryEvent(e: LibraryEvent) {
        when (e) {
            is LibraryEvent.Start -> runCatching { startActivity(e.intent) }.onFailure { libraryVm.launchFailed(e.pkg) }
            is LibraryEvent.PickCover -> runCatching { pickCover.launch(arrayOf("image/*")) }
                .onFailure { libraryVm.coverPicked(null); libraryVm.message("The headset has no app to pick a picture with.") }
        }
    }

    private fun openSettings(action: String) {
        runCatching { startActivity(Intent(action)) }
            .onFailure { vm.message("This settings page isn't available on this headset") }
    }
}

/**
 * Navigation rail: wide enough for 16 sp labels, one focus stop per tab, same focus ring as everything else.
 * Groups are split by a thin rule; the rail scrolls if the panel is resized shorter than the eight tabs.
 */
@Composable
private fun Rail(current: Tab, select: (Tab) -> Unit) {
    Column(
        Modifier.width(112.dp).fillMaxHeight().background(Q2IColors.surface).verticalScroll(rememberScrollState())
            .padding(vertical = Space.l, horizontal = Space.s).selectableGroup(),
        verticalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
        Tab.entries.forEachIndexed { i, t ->
            if (i > 0 && Tab.entries[i - 1].group != t.group) {
                Box(Modifier.padding(horizontal = Space.l, vertical = Space.s).fillMaxWidth().height(1.dp).background(Q2IColors.outline))
            }
            val on = t == current
            Column(
                Modifier.fillMaxWidth().heightIn(min = 72.dp)
                    .selectableSurface(on, RoundedCornerShape(16.dp), role = Role.Tab, onClick = { select(t) })
                    .padding(vertical = Space.s),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Space.xs),
            ) {
                Box(
                    Modifier.width(60.dp).height(32.dp).background(if (on) Q2IColors.action else Color.Transparent, RoundedCornerShape(16.dp)),
                    contentAlignment = Alignment.Center,
                ) { Icon(t.icon, null, tint = if (on) Q2IColors.onAction else Q2IColors.textDim) }
                Text(t.title, style = MaterialTheme.typography.labelMedium, color = if (on) Q2IColors.text else Q2IColors.textDim, maxLines = 1)
            }
        }
    }
}
