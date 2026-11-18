package dev.q2i.ui

import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import dev.q2i.bridge.BridgeState
import dev.q2i.core.LogBy
import dev.q2i.core.LogKind
import kotlinx.coroutines.launch
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue

@Composable
fun SettingsScreen(
    state: UiState,
    vm: MainViewModel,
    updates: UpdatesUiState,
    updatesVm: UpdatesViewModel,
    openSettings: (String) -> Unit,
    showIntro: () -> Unit,
) {
    var confirmRestore by remember { mutableStateOf(false) }
    var metaPage by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    if (metaPage) {
        MetaSettingsPage(onBack = { metaPage = false })
        return
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Space.l)) {
        ScreenTitle("Settings")
        DamagedFilesNotice(state.damagedFiles, enabled = state.busy == null) { vm.setAsideDamaged(it) }

        Panel {
            Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                    Text("System connection", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    ConnectionChip(state.bridge)
                }
                Text(
                    "Q2I changes system apps through the headset's own debugging service. After a restart it " +
                        "reconnects by itself over wireless debugging; only the very first setup needs a PC.",
                    style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                )
                when (val b = state.bridge) {
                    BridgeState.WaitingForAllow -> Text(
                        "A prompt \"Allow USB debugging?\" is showing in the headset. Tick \"Always allow from this computer\" and choose Allow.",
                        style = MaterialTheme.typography.bodyLarge, color = Q2IColors.caution,
                    )
                    is BridgeState.WirelessDebuggingOff -> Text(
                        "Wireless debugging is off. Q2I doesn't switch it on by itself while you use the headset. Press Turn on to " +
                            "let Q2I make changes again.",
                        style = MaterialTheme.typography.bodyLarge, color = Q2IColors.caution,
                    )
                    is BridgeState.Unavailable -> Text(
                        "Not connected: ${b.reason}\nMake sure Wi-Fi is on, then press Reconnect. If that still fails, connect the " +
                            "headset to a PC and run the Q2I setup once more. Anything you already changed stays in place.",
                        style = MaterialTheme.typography.bodyLarge, color = Q2IColors.caution,
                    )
                    is BridgeState.Connected -> Text(
                        "Details: ${b.transport.title}.",
                        style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                    )
                    BridgeState.Connecting -> Unit
                }
                Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                    when (state.bridge) {
                        is BridgeState.Connected -> SecondaryButton("Check connection") {
                            scope.launch {
                                vm.reconnect(enableWireless = false).join()
                                vm.message(
                                    if (vm.state.value.bridge is BridgeState.Connected) "Connected. Q2I can make changes."
                                    else "The connection dropped. Press Reconnect.",
                                )
                            }
                        }
                        BridgeState.Connecting -> SecondaryButton("Connecting…", enabled = false) {}
                        is BridgeState.WirelessDebuggingOff -> PrimaryButton("Turn on") { vm.reconnect(enableWireless = true) }
                        else -> PrimaryButton("Reconnect") { vm.reconnect(enableWireless = true) }
                    }
                }
            }
        }

        SectionHeader("Updates", "Pause Meta's system updates and choose how apps update.", Modifier.padding(top = Space.s))
        UpdatesPanel(updates, updatesVm)
        MetaChangesPanel(updates, updatesVm)
        FinalUpdatePanel(updates, updatesVm)

        SectionHeader("Headset", "Restart, power off and quiet games.", Modifier.padding(top = Space.s))
        PowerPanel()
        QuietModeRow()

        SectionHeader("What Q2I does by itself", "After restarts and updates, and how to undo it all.", Modifier.padding(top = Space.s))
        SwitchRow(
            "Reconnect automatically after restart",
            "After a restart, Q2I switches wireless debugging back on so it can reconnect without a PC. This keeps " +
                "the headset's debugging service available on your Wi-Fi network. Turn this off to keep wireless " +
                "debugging off after a restart; Q2I then only reconnects when you press Reconnect.",
            state.autoReconnect, vm::setAutoReconnect,
        )
        SwitchRow(
            "Re-apply after updates",
            "After a restart, if Meta switched something back on, Q2I turns it off again and notes it in Activity.",
            state.autoReapply, vm::setAutoReapply,
        )

        val updatesChanged = updates.config.osMode != dev.q2i.core.OsUpdateMode.OFF || updates.config.components.isNotEmpty()
        UndoAllPanel(state, updatesChanged) { confirmRestore = true }

        SectionHeader("More", modifier = Modifier.padding(top = Space.s))
        Panel {
            Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
                Text("Meta settings", style = MaterialTheme.typography.titleLarge)
                Text(
                    "Shortcuts into the headset's own settings: Software update, Storage, Wi-Fi, Bluetooth and Quick settings, " +
                        "plus where to find the ones Meta doesn't link to.",
                    style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                    PrimaryButton("Open Meta settings shortcuts") { metaPage = true }
                    SecondaryButton("Android app settings") { openSettings(Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS) }
                    SecondaryButton("Developer options") { openSettings(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS) }
                }
            }
        }

        Panel {
            Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("About", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    SecondaryButton("Show introduction again", onClick = showIntro)
                }
                val context = LocalContext.current
                val version = remember { runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() }
                Text("Q2I ${version.orEmpty()}", style = MaterialTheme.typography.bodyLarge)
                Text(
                    "OS build ${state.osBuild}. " + if (state.catalogFound) "Q2I's catalog covers this build." else "Q2I's catalog doesn't cover this build yet, so Q2I is read-only.",
                    style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                )
                Text(
                    "Unofficial and not affiliated with Meta. Every change is reversible: Undo in Activity, " +
                        "\"Undo everything Q2I did\" above, or the Q2I restore script on a PC. A factory reset also undoes everything.",
                    style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                )
            }
        }
        Gap(Space.xl)
    }

    if (confirmRestore) {
        val names = remember(state.applied, state.apps) { changedApps(state) }
        val off = state.applied.disabled.size
        val asleep = state.applied.sleeping.size
        val total = names.size
        ConfirmDialog(
            title = "Undo everything Q2I did?",
            summary = listOfNotNull(
                off.takeIf { it > 0 }?.let { "Turns ${if (it == 1) "1 app" else "$it apps"} back on" },
                asleep.takeIf { it > 0 }?.let { "wakes ${if (it == 1) "1 app" else "$it apps"}" },
            ).joinToString(" and ").ifEmpty { "Puts every app Q2I touched back the way it was" }.replaceFirstChar { it.uppercase() } +
                ". Your choices in Apps are kept, so a profile you apply later still respects them.",
            lines = names + listOfNotNull(
                "System updates: allowed again".takeIf { updates.config.osMode != dev.q2i.core.OsUpdateMode.OFF },
                "Automatic app updates: back on".takeIf { updates.config.components.isNotEmpty() },
            ),
            confirmLabel = if (total > 0) "Restore $total ${if (total == 1) "app" else "apps"}" else "Restore everything",
            danger = true,
            onConfirm = { confirmRestore = false; vm.restoreAll() },
            onDismiss = { confirmRestore = false },
        )
    }
}

private fun changedApps(state: UiState): List<String> {
    val labels = state.apps.associate { it.pkg to it.label }
    fun name(p: String) = labels[p] ?: p
    return state.applied.disabled.map { "${name(it)}: back on" } + state.applied.sleeping.map { "${name(it)}: wake up" }
}

@Composable
private fun UndoAllPanel(state: UiState, updatesChanged: Boolean, onClick: () -> Unit) {
    // Quiet mode, notification blocks and optimizations log as user-initiated info entries, so count those too.
    val changedSomething = updatesChanged || state.applied.disabled.isNotEmpty() || state.applied.sleeping.isNotEmpty() ||
        state.applied.props.isNotEmpty() ||
        state.log.any { it.ok && (it.kind == LogKind.disable || it.kind == LogKind.sleep || it.kind == LogKind.prop ||
            (it.kind == LogKind.info && it.by == LogBy.user)) }
    Panel {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.l)) {
            Column(Modifier.weight(1f)) {
                Text("Undo everything Q2I did", style = MaterialTheme.typography.titleLarge)
                Text(
                    if (changedSomething) "Puts every app back exactly as it was before Q2I changed anything. It also allows system updates again and " +
                        "turns automatic app updates back on. You'll see the list first."
                    else "Q2I hasn't changed anything, so there's nothing to undo.",
                    style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                )
            }
            DangerButton("Restore everything…", enabled = changedSomething && state.canWrite && state.idle, onClick = onClick)
        }
    }
}
