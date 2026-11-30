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
import androidx.compose.material.icons.filled.Home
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
import dev.q2i.ui.PlaytimeScreen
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
import dev.q2i.ui.GlanceNav
import dev.q2i.ui.SelfSetupScreen
import dev.q2i.ui.OnboardingScreen
import dev.q2i.ui.OverviewScreen
import dev.q2i.ui.BackRow
import dev.q2i.ui.HomeNav
import dev.q2i.ui.ImproveScreen
import dev.q2i.ui.LibraryPage
import dev.q2i.ui.MainEvent
import dev.q2i.ui.OptimizePage
import dev.q2i.ui.OptimizeTab
import dev.q2i.ui.SettingsPage
import dev.q2i.ui.SubTabs
import dev.q2i.ui.UninstallHost
import androidx.activity.compose.BackHandler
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
 * Four rail tabs. Pages inside a tab: Library (Games & apps, Files), Optimize (Clean up & speed up, Profiles,
 * Each app) and Settings (Health details, Activity as sub-pages).
 */
enum class Tab(val title: String, val icon: ImageVector) {
    HOME("Home", Icons.Filled.Home),
    LIBRARY("Library", Q2IIcons.Grid),
    OPTIMIZE("Optimize", Q2IIcons.Tune),
    SETTINGS("Settings", Icons.Filled.Settings),
}

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()
    private val healthVm: HealthViewModel by viewModels()
    private val libraryVm: LibraryViewModel by viewModels()
    private val updatesVm: UpdatesViewModel by viewModels()
    private val filesVm: FilesViewModel by viewModels()
    /** Library > Files is showing (re-checked in onResume: file access may have changed in Settings). */
    @Volatile private var filesVisible = false
    private val vpnConsent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        updatesVm.vpnConsentResult(it.resultCode == RESULT_OK)
    }
    private val pickCover = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> libraryVm.coverPicked(uri) }
    private val prefs by lazy { UiPrefs(applicationContext) }

    /** No system connection: Android's uninstall dialog, one app after the other. */
    private val systemQueue = ArrayDeque<String>()
    private val systemBatch = mutableListOf<String>()
    private val systemUninstall = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { nextSystemUninstall() }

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
                    var tab by rememberSaveable { mutableStateOf(if (openedAsFiles(intent)) Tab.LIBRARY else Tab.HOME) }
                    var libraryPage by rememberSaveable { mutableStateOf(if (openedAsFiles(intent)) LibraryPage.FILES else LibraryPage.GAMES) }
                    var optimizePage by rememberSaveable { mutableStateOf(OptimizePage.IMPROVE) }
                    var settingsPage by rememberSaveable { mutableStateOf(SettingsPage.MAIN) }
                    var selfSetup by rememberSaveable { mutableStateOf(false) }
                    LaunchedEffect(Unit) { openFilesRequests.collect { tab = Tab.LIBRARY; libraryPage = LibraryPage.FILES } }
                    LaunchedEffect(Unit) { vm.events.collect(::onMainEvent) }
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
                    val filesShown = tab == Tab.LIBRARY && libraryPage == LibraryPage.FILES
                    LaunchedEffect(filesShown) {
                        filesVisible = filesShown
                        if (filesShown) filesVm.onEnter()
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
                        if (selfSetup) {
                            BackHandler { selfSetup = false; vm.refreshAll() }
                            Box(Modifier.fillMaxSize().padding(pad)) {
                                SelfSetupScreen(
                                    onClose = { selfSetup = false; vm.refreshAll() },
                                    onDone = { selfSetup = false; vm.refreshAll(); healthVm.refresh() },
                                )
                            }
                            return@Scaffold
                        }
                        if (!onboarded) {
                            Box(Modifier.fillMaxSize().padding(pad)) {
                                OnboardingScreen(state, vm, pauseUpdates, { pauseUpdates = it }, openSetup = { selfSetup = true }) { _, sawUpdates ->
                                    // Only an answer the user saw counts; skipping earlier leaves the Overview question.
                                    if (sawUpdates) {
                                        if (pauseUpdates) updatesVm.setOsPaused(true) else updatesVm.dismissAsk()
                                    }
                                    prefs.markOnboarded(true)
                                    tab = Tab.HOME
                                }
                            }
                            return@Scaffold
                        }
                        UninstallHost(state, vm)
                        Row(Modifier.fillMaxSize().padding(pad)) {
                            // Choosing a tab again goes back to its first page (Settings sub-pages close).
                            Rail(tab) { t -> if (t == tab && t == Tab.SETTINGS) settingsPage = SettingsPage.MAIN; tab = t }
                            Box(Modifier.weight(1f).fillMaxHeight().padding(horizontal = Space.xxl, vertical = Space.xl)) {
                                val openHealth = { tab = Tab.SETTINGS; settingsPage = SettingsPage.HEALTH }
                                val openActivity = { tab = Tab.SETTINGS; settingsPage = SettingsPage.ACTIVITY }
                                val readOnly = readOnlyReason(state.bridge, catalogFound = true, state.osBuild)
                                when (tab) {
                                    Tab.HOME -> OverviewScreen(
                                        state, vm, health, healthVm, updates, updatesVm,
                                        HomeNav(
                                            openProfiles = { tab = Tab.OPTIMIZE; optimizePage = OptimizePage.PROFILES },
                                            openOptimize = { tab = Tab.OPTIMIZE; optimizePage = OptimizePage.IMPROVE },
                                            openHealth = openHealth,
                                            openActivity = openActivity,
                                            glance = GlanceNav(
                                                openHealth = openHealth,
                                                openStorage = { tab = Tab.OPTIMIZE; optimizePage = OptimizePage.IMPROVE },
                                                openPlaytime = { tab = Tab.LIBRARY; libraryPage = LibraryPage.PLAYTIME },
                                                openSettings = { tab = Tab.SETTINGS; settingsPage = SettingsPage.MAIN },
                                            ),
                                            openSetup = { selfSetup = true },
                                        ),
                                    )
                                    Tab.LIBRARY -> Column(Modifier.fillMaxSize()) {
                                        SubTabs(LibraryPage.entries.map { it.title }, libraryPage.ordinal) { libraryPage = LibraryPage.entries[it] }
                                        Box(Modifier.weight(1f)) {
                                            when (libraryPage) {
                                                LibraryPage.GAMES -> LibraryScreen(
                                                    libraryVm, readOnly,
                                                    onTurnOn = { vm.toggle(it, ChangeKind.ENABLE) },
                                                    onReconnect = { vm.reconnect(enableWireless = it) },
                                                    canUninstall = vm::mayUninstall,
                                                    onUninstall = ::uninstall,
                                                )
                                                LibraryPage.FILES -> FilesScreen(filesVm, health, healthVm, readOnly, onReconnect = { vm.reconnect(enableWireless = it) })
                                                LibraryPage.PLAYTIME -> PlaytimeScreen(
                                                    onPlay = { libraryVm.play(it) },
                                                    onOpen = { libraryPage = LibraryPage.GAMES; libraryVm.openApp(it) },
                                                )
                                            }
                                        }
                                    }
                                    Tab.OPTIMIZE -> OptimizeTab(optimizePage, { optimizePage = it }) { page ->
                                        when (page) {
                                            OptimizePage.IMPROVE -> ImproveScreen(state, vm, health, healthVm)
                                            OptimizePage.PROFILES -> ProfilesScreen(state, vm)
                                            OptimizePage.APPS -> AppsScreen(state, vm, ::uninstall, appsFilter, { appsFilter = it }, appsSort, { appsSort = it })
                                        }
                                    }
                                    Tab.SETTINGS -> {
                                        BackHandler(enabled = settingsPage != SettingsPage.MAIN) { settingsPage = SettingsPage.MAIN }
                                        when (settingsPage) {
                                            SettingsPage.MAIN -> SettingsScreen(
                                                state, vm, updates, updatesVm, ::openSettings,
                                                openHealth = { settingsPage = SettingsPage.HEALTH },
                                                openActivity = { settingsPage = SettingsPage.ACTIVITY },
                                                openSetup = { selfSetup = true },
                                            ) { prefs.markOnboarded(false) }
                                            SettingsPage.HEALTH -> Column(Modifier.fillMaxSize()) {
                                                BackRow("Settings") { settingsPage = SettingsPage.MAIN }
                                                Box(Modifier.weight(1f)) {
                                                    HealthScreen(healthVm, health, readOnly) { vm.reconnect(enableWireless = it) }
                                                }
                                            }
                                            SettingsPage.ACTIVITY -> Column(Modifier.fillMaxSize()) {
                                                BackRow("Settings") { settingsPage = SettingsPage.MAIN }
                                                Box(Modifier.weight(1f)) { ActivityScreen(state, vm, ::share) }
                                            }
                                        }
                                    }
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

    /** Every single-app Uninstall button: the same confirm, progress and leftover review as the unused-app list. */
    private fun uninstall(pkg: String) = vm.askUninstall(listOf(pkg))

    private fun onMainEvent(e: MainEvent) {
        when (e) {
            is MainEvent.SystemUninstall -> {
                if (systemQueue.isNotEmpty() || systemBatch.isNotEmpty()) return
                systemBatch += e.pkgs
                systemQueue.addAll(e.pkgs)
                nextSystemUninstall()
            }
            MainEvent.PackagesRemoved -> {
                libraryVm.refresh()
                healthVm.refresh(force = true)
                if (filesVisible) filesVm.refresh()
            }
        }
    }

    /** Opens Android's uninstall dialog for the next app; when none is left, Q2I checks what is gone. */
    private fun nextSystemUninstall() {
        val pkg = systemQueue.removeFirstOrNull()
        if (pkg == null) {
            val done = systemBatch.toList()
            systemBatch.clear()
            if (done.isNotEmpty()) vm.systemUninstallFinished(done)
            return
        }
        vm.systemUninstallProgress(systemBatch.size - systemQueue.size, systemBatch.size, pkg)
        val intent = Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg")).putExtra(Intent.EXTRA_RETURN_RESULT, true)
        runCatching { systemUninstall.launch(intent) }.onFailure {
            vm.message("The headset can't uninstall ${vm.state.value.data.label(pkg)} from here. Uninstall it from Meta's library.")
            nextSystemUninstall()
        }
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
                    filesVm.message("Allow Q2I to install apps, then come back and tap Install again. Game files (.obb) need Q2I's connection.")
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
 * Scrolls if the panel is resized very short.
 */
@Composable
private fun Rail(current: Tab, select: (Tab) -> Unit) {
    Column(
        Modifier.width(112.dp).fillMaxHeight().background(Q2IColors.surface).verticalScroll(rememberScrollState())
            .padding(vertical = Space.l, horizontal = Space.s).selectableGroup(),
        verticalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
        Tab.entries.forEach { t ->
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
