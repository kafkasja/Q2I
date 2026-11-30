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
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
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
    openHealth: () -> Unit,
    openActivity: () -> Unit,
    openSetup: () -> Unit,
    showIntro: () -> Unit,
) {
    var confirmRestore by remember { mutableStateOf(false) }
    var confirmShell by remember { mutableStateOf(false) }
    var metaPage by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    if (metaPage) {
        MetaSettingsPage(onBack = { metaPage = false })
        return
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Space.l)) {
        ScreenTitle("Settings")
        DamagedFilesNotice(state.damagedFiles, enabled = state.busy == null) { vm.setAsideDamaged(it) }
        Row(horizontalArrangement = Arrangement.spacedBy(Space.l)) {
            PageLink(
                "Health details", "Battery, history, heat, memory, Wi-Fi, background work and storage.",
                Modifier.weight(1f), onClick = openHealth,
            )
            PageLink(
                "Activity", if (state.log.isEmpty()) "Everything Q2I changes, with Undo." else "Everything Q2I changed, with Undo. ${state.log.size} entries.",
                Modifier.weight(1f), onClick = openActivity,
            )
        }

        SectionHeader("Updates", "Pause Meta's system updates and choose how apps update.", Modifier.padding(top = Space.s))
        UpdatesPanel(updates, updatesVm)
        MetaChangesPanel(updates, updatesVm)
        FinalUpdatePanel(updates, updatesVm)

        SectionHeader("Headset", "Restart, power off and quiet games.", Modifier.padding(top = Space.s))
        PowerPanel()
        QuietModeRow()

        SectionHeader("Internet", "Block ads, trackers or adult websites on the whole headset.", Modifier.padding(top = Space.s))
        PrivateDnsPanel(vm)

        SectionHeader("Sleep and downloads", "45 fps check, keep awake for downloads, and what happens while the headset sleeps.", Modifier.padding(top = Space.s))
        PowerGuardsSettings()

        SectionHeader("Shell mode", "Make Q2I the headset's home instead of Horizon Home.", Modifier.padding(top = Space.s))
        ShellModePanel(state, onSwitch = { on -> if (on) confirmShell = true else vm.setShellEnabled(false) })

        SectionHeader("Connection", "How Q2I makes changes on the headset.", Modifier.padding(top = Space.s))
        Panel {
            Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                    Text("Q2I's connection", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    ConnectionChip(state.bridge)
                }
                Text(
                    "Q2I needs this connection to turn apps off, put them to sleep or uninstall them. After a restart it " +
                        "connects again by itself. The first setup takes a few steps in the headset, no computer needed. (Technically: Android's wireless debugging, ADB.)",
                    style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                )
                when (val b = state.bridge) {
                    BridgeState.WaitingForAllow -> Text(
                        "A prompt \"Allow USB debugging?\" is showing in the headset. Tick \"Always allow from this computer\" and choose Allow.",
                        style = MaterialTheme.typography.bodyLarge, color = Q2IColors.caution,
                    )
                    is BridgeState.WirelessDebuggingOff -> Text(
                        "The connection is switched off. Q2I doesn't switch it on by itself while you use the headset. Press " +
                            "Let Q2I make changes.",
                        style = MaterialTheme.typography.bodyLarge, color = Q2IColors.caution,
                    )
                    is BridgeState.Unavailable -> Text(
                        "Not connected: ${b.reason}\nMake sure Wi-Fi is on, then press Reconnect. If that still fails, press Set up " +
                            "in the headset and do the steps again. Anything you already changed stays in place.",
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
                        is BridgeState.WirelessDebuggingOff -> PrimaryButton("Let Q2I make changes") { vm.reconnect(enableWireless = true) }
                        else -> PrimaryButton("Reconnect") { vm.reconnect(enableWireless = true) }
                    }
                    SecondaryButton("Set up in the headset", onClick = openSetup)
                }
            }
        }


        SectionHeader("What Q2I does by itself", "After restarts and updates, and how to undo it all.", Modifier.padding(top = Space.s))
        SwitchRow(
            "Reconnect automatically after restart",
            "After a restart, Q2I switches its connection back on by itself, so you never need a computer. While it is " +
                "on, other devices on your home Wi-Fi could ask to connect too (the headset still asks you first). Turn " +
                "this off and Q2I only connects when you press Reconnect.",
            state.autoReconnect, vm::setAutoReconnect,
        )
        SwitchRow(
            "Re-apply after updates",
            "After a restart, if Meta switched something back on, Q2I turns it off again and notes it in Activity (top of Settings).",
            state.autoReapply, vm::setAutoReapply,
        )

        SectionHeader(
            "Q2I's own battery and memory use",
            "What Q2I runs in the background, what it costs, and how to turn it down or off.",
            Modifier.padding(top = Space.s),
        )
        FootprintSection()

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
                    "Unofficial and not affiliated with Meta. Every change is reversible: Undo in Activity (top of Settings), " +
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
                ". Your choices in Optimize > Each app are kept, so a profile you apply later still respects them.",
            lines = names + listOfNotNull(
                "System updates: allowed again".takeIf { updates.config.osMode != dev.q2i.core.OsUpdateMode.OFF },
                "Automatic app updates: back on".takeIf { updates.config.components.isNotEmpty() },
                "Shell mode: off, Horizon Home is the home again".takeIf { state.shell.enabled },
                "Recording quality: back to Meta's own".takeIf { state.applied.props.keys.any(dev.q2i.core.CaptureProp::isCaptureKey) },
            ),
            confirmLabel = if (total > 0) "Restore $total ${if (total == 1) "app" else "apps"}" else "Restore everything",
            danger = true,
            onConfirm = { confirmRestore = false; vm.restoreAll() },
            onDismiss = { confirmRestore = false },
        )
    }

    if (confirmShell) {
        ConfirmDialog(
            title = "Switch Shell mode on?",
            summary = "Q2I opens by itself after you restart and unlock the headset, and comes back when you quit a game. " +
                "Horizon Home stays installed underneath and still works.",
            lines = listOf(
                "Back to Horizon Home any time: quit Q2I from Meta's menu",
                "Switch it off here, or run the Q2I restore script on a PC",
                "If Q2I can't open 3 times in 2 minutes, Shell mode switches itself off",
                "A silent notification shows while the watcher runs",
            ),
            confirmLabel = "Switch on",
            onConfirm = { confirmShell = false; vm.setShellEnabled(true) },
            onDismiss = { confirmShell = false },
        )
    }
}

/** Shell mode switch, the crash guard's status and how to get back to Horizon Home. */
@Composable
private fun ShellModePanel(state: UiState, onSwitch: (Boolean) -> Unit) {
    val shell = state.shell
    // Switching off always works; switching on needs usage access (the watcher has to see a game end).
    val canSwitch = shell.enabled || state.usageAccess
    Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
        SwitchRow(
            "Open Q2I after restart and when you quit a game",
            if (canSwitch) {
                "After you unlock the headset, Q2I opens by itself, and when you quit a game you come back to Q2I instead of " +
                    "Horizon Home. Off by default."
            } else {
                "Needs usage access: Q2I has to see when a game ends. Run the Q2I setup on your PC again to allow it."
            },
            on = shell.enabled, enabled = canSwitch, set = onSwitch,
        )
        val tripped = shell.guardTrippedAt?.let { runCatching { java.time.Instant.parse(it) }.getOrNull() }
        if (!shell.enabled && tripped != null) {
            Text(
                "Shell mode turned itself off ${dev.q2i.core.relativeTime(tripped, java.time.Instant.now())}: Q2I couldn't open 3 times in " +
                    "2 minutes. Horizon Home works as usual; switch it on again when you're ready.",
                style = MaterialTheme.typography.bodyMedium, color = Q2IColors.caution,
            )
        }
        Panel {
            Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
                Text("How to get back to Horizon Home", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Quit Q2I from Meta's menu: Horizon Home stays until your next game ends or the next restart. To stop " +
                        "Shell mode, switch it off here, or run the Q2I restore script on a PC. Uninstalling Q2I also ends it.",
                    style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                )
                Text(
                    "Meta's menu button, the start-up logo, the lock screen and Guardian stay Meta's. Horizon Home shows for a " +
                        "moment before Q2I opens. While Shell mode is on, a small watcher runs in the background; it does nothing " +
                        "while the headset is off your face.",
                    style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                )
            }
        }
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

/** A row that opens a Settings sub-page. */
@Composable
private fun PageLink(title: String, body: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Row(
        modifier.heightIn(min = 88.dp).clickableSurface(RoundedCornerShape(Radius.panel), Q2IColors.surface, onClick = onClick)
            .padding(horizontal = Space.xl, vertical = Space.l),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.l),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            Text(body, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
        }
        androidx.compose.material3.Icon(
            androidx.compose.material.icons.Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Q2IColors.textDim,
        )
    }
}
