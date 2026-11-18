package dev.q2i

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.q2i.core.LogEntry
import dev.q2i.ui.ActivityScreen
import dev.q2i.ui.AppsScreen
import dev.q2i.ui.MainViewModel
import dev.q2i.ui.OverviewScreen
import dev.q2i.ui.ProfilesScreen
import dev.q2i.ui.Q2IColors
import dev.q2i.ui.Q2ITheme
import dev.q2i.ui.SettingsScreen
import dev.q2i.ui.HealthEvent
import dev.q2i.ui.HealthScreen
import dev.q2i.ui.HealthViewModel
import dev.q2i.ui.exportText
import java.io.File

enum class Tab(val title: String, val icon: ImageVector) {
    OVERVIEW("Overview", Icons.Filled.Home),
    HEALTH("Health", Icons.Filled.Favorite),
    APPS("Apps", Icons.Filled.List),
    PROFILES("Profiles", Icons.Filled.Star),
    ACTIVITY("Activity", Icons.Filled.DateRange),
    SETTINGS("Settings", Icons.Filled.Settings),
}

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()
    private val healthVm: HealthViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            Q2ITheme {
                val state by vm.state.collectAsStateWithLifecycle()
                var tab by rememberSaveable { mutableStateOf(Tab.OVERVIEW) }
                val snackbar = remember { SnackbarHostState() }
                val health by healthVm.state.collectAsStateWithLifecycle()
                LaunchedEffect(health.message) {
                    health.message?.let { snackbar.showSnackbar(it); healthVm.clearMessage() }
                }
                LaunchedEffect(Unit) { healthVm.events.collect(::onHealthEvent) }
                LaunchedEffect(state.message) {
                    state.message?.let { snackbar.showSnackbar(it); vm.clearMessage() }
                }
                Scaffold(snackbarHost = { SnackbarHost(snackbar) }, containerColor = Q2IColors.background) { pad ->
                    Row(Modifier.fillMaxSize().padding(pad)) {
                        NavigationRail(Modifier.fillMaxHeight().padding(top = 16.dp), containerColor = Q2IColors.surface) {
                            Tab.entries.forEach { t ->
                                NavigationRailItem(
                                    selected = tab == t,
                                    onClick = { tab = t },
                                    icon = { Icon(t.icon, null) },
                                    label = { Text(t.title) },
                                    modifier = Modifier.padding(vertical = 6.dp),
                                )
                            }
                        }
                        Box(Modifier.weight(1f).fillMaxHeight().padding(horizontal = 32.dp, vertical = 24.dp)) {
                            when (tab) {
                                Tab.OVERVIEW -> OverviewScreen(state, vm, ::uninstall)
                                Tab.HEALTH -> HealthScreen(healthVm, health) { vm.reconnect() }
                                Tab.APPS -> AppsScreen(state, vm, ::uninstall)
                                Tab.PROFILES -> ProfilesScreen(state, vm)
                                Tab.ACTIVITY -> ActivityScreen(state, vm, ::share)
                                Tab.SETTINGS -> SettingsScreen(state, vm, ::openSettings)
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        vm.refresh()
        healthVm.onReturnFromSettings()
        healthVm.restoreGlobalPerfIfNeeded()
    }

    private fun uninstall(pkg: String) {
        startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg")))
    }

    private fun share(log: List<LogEntry>, label: (String) -> String) {
        val dir = File(cacheDir, "exports").apply { mkdirs() }
        val file = File(dir, "q2i-activity.txt").apply { writeText(exportText(log, label)) }
        val uri = FileProvider.getUriForFile(this, "dev.q2i.files", file)
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, "Export activity"))
    }

    private fun onHealthEvent(e: HealthEvent) {
        when (e) {
            is HealthEvent.OpenSettings -> {
                val opened = e.actions.any { action -> runCatching { startActivity(Intent(action)) }.isSuccess }
                if (!opened) healthVm.message("Open Settings > System > Power on the headset to change Auto sleep.")
            }
            is HealthEvent.Launch -> {
                val launch = packageManager.getLaunchIntentForPackage(e.pkg)
                if (launch == null) healthVm.message("Q2I can't start this app; start it from your library.")
                else runCatching { startActivity(launch) }.onFailure { healthVm.message("Q2I can't start this app; start it from your library.") }
            }
            is HealthEvent.Share -> {
                val dir = File(cacheDir, "exports").apply { mkdirs() }
                val file = File(dir, "q2i-health.txt").apply { writeText(e.text) }
                val uri = FileProvider.getUriForFile(this, "dev.q2i.files", file)
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                runCatching { startActivity(Intent.createChooser(send, "Export health report")) }
                    .onFailure { healthVm.message("No app to share the report with") }
            }
            HealthEvent.PackagesChanged -> vm.refresh()
        }
    }

    private fun openSettings(action: String) {
        runCatching { startActivity(Intent(action)) }
            .onFailure { vm.message("This settings page isn't available on this headset") }
    }
}
