package dev.q2i.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.q2i.core.KeepAwakePolicy
import dev.q2i.core.PowerSavingStatus
import dev.q2i.core.SleepGuardPolicy
import dev.q2i.power.Downloads
import dev.q2i.power.PowerGuards
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val hhmm = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)
private fun clockText(epochMs: Long) = Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).format(hhmm)
private fun clockText(iso: String) = runCatching { clockText(Instant.parse(iso).toEpochMilli()) }.getOrDefault("")

/** Re-checks when the screen comes back (after Meta's settings, for example). */
@Composable
private fun RefreshOnResume(vm: PowerGuardsViewModel) {
    LifecycleResumeEffect(vm) {
        vm.refresh()
        onPauseOrDispose { }
    }
}

private fun capTitle(s: PowerSavingStatus) =
    if (s.meta == true) "Games are limited to 45 fps" else "Battery saver is on"

private fun capBody(s: PowerSavingStatus) = when {
    s.meta == true ->
        "Meta's Power Saving mode is on. It saves battery but caps games at 45 frames per second, so they can look " +
            "choppy. To switch it off: Settings > Power > Power Saving. Q2I checks again when you come back."
    else ->
        "Android's battery saver is on. It slows the headset down and can lower frame rates in games. Q2I can switch it " +
            "off for you, with Undo."
}

/** The one action for the cap: switch Android's saver off here, or open Meta's settings for Meta's own mode. */
@Composable
private fun CapActions(vm: PowerGuardsViewModel, s: PowerSavingStatus, busy: Boolean) {
    val context = LocalContext.current
    if (s.meta == true) {
        PrimaryButton("Open Power settings") {
            vm.openedMetaSettings()
            if (!openMetaSettingsPage(context, "/power") && !openFirst(context, PowerGuards.POWER_SETTINGS)) vm.message("Open Settings > Power from the Meta menu and switch Power Saving off.")
        }
    } else {
        PrimaryButton(if (busy) "Switching off…" else "Turn battery saver off", enabled = !busy, onClick = vm::turnOffAndroidSaver)
    }
}

@Composable
private fun PowerMessage(vm: PowerGuardsViewModel, s: PowerUiState) {
    val text = s.message ?: return
    Banner(Icons.Filled.Info, text, Q2IColors.action) {
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            s.undo?.let { u -> QuietButton("Undo") { vm.clearMessage(); u() } }
            QuietButton("OK", color = Q2IColors.textDim, onClick = vm::clearMessage)
        }
    }
}

private fun downloadsText(d: Downloads): String {
    val n = d.count ?: 0
    val what = when {
        d.labels.size == 1 -> d.labels.first()
        d.labels.isNotEmpty() -> d.labels.joinToString(", ")
        n == 1 -> "A game or app"
        else -> "$n games or apps"
    }
    val pct = d.progress?.takeIf { it in 0f..1f }?.let { " (${(it * 100).toInt()} %)" }.orEmpty()
    return "$what ${if (n == 1 && d.labels.size <= 1) "is" else "are"} downloading or installing$pct."
}

/**
 * Home: the 45 fps warning, downloads (keep awake), Wi-Fi/Bluetooth left off by the sleep guard, and a sleep guard
 * suggestion when standby drain is high. Self-contained; shows nothing when there is nothing to say.
 */
@Composable
fun PowerGuardsHomePanel(standbyAbnormal: Boolean, vm: PowerGuardsViewModel = viewModel()) {
    val s by vm.state.collectAsStateWithLifecycle()
    val prefs = LocalUiPrefs.current
    RefreshOnResume(vm)
    Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
        PowerMessage(vm, s)
        val saver = s.saver
        if (saver != null && saver.capped && !s.saverKeptOn) {
            Panel(accent = Q2IColors.caution) {
                Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
                    Text(capTitle(saver), style = MaterialTheme.typography.titleMedium)
                    Text(capBody(saver), style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim)
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.m), verticalAlignment = Alignment.CenterVertically) {
                        CapActions(vm, saver, s.busy)
                        QuietButton("I want battery saver on", color = Q2IColors.textDim, onClick = vm::keepSaverOn)
                    }
                }
            }
        }
        if (s.radiosLeftOff) {
            Panel(accent = Q2IColors.caution) {
                Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
                    Text("Wi-Fi or Bluetooth is still off", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "The sleep guard turned it off while the headset slept and couldn't turn it back on. Q2I tries again " +
                            "every time the headset wakes. You can also switch it on in the quick settings.",
                        style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                        PrimaryButton("Turn back on", enabled = !s.busy, onClick = vm::retryRadios)
                        val context = LocalContext.current
                        SecondaryButton("Open Wi-Fi settings") {
                            openFirst(context, META_SHORTCUTS.first { it.title == "Wi-Fi" }.actions)
                        }
                    }
                }
            }
        }
        val ka = s.keepAwake
        val d = s.downloads
        if (ka != null && s.keepAwakeStale) {
            Panel(accent = Q2IColors.caution) {
                Row(horizontalArrangement = Arrangement.spacedBy(Space.l), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("The headset may not go to sleep by itself", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Q2I kept it awake for downloads and couldn't confirm that it switched this off. Until it does, the " +
                                "screen may stay on and the sleep guard waits. Q2I keeps trying by itself; restarting the headset also helps.",
                            style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                        )
                    }
                    PrimaryButton("Try again", enabled = !s.busy, onClick = vm::retryKeepAwakeStop)
                }
            }
        } else if (ka != null) {
            Panel(accent = Q2IColors.action) {
                Row(horizontalArrangement = Arrangement.spacedBy(Space.l), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Keeping the headset awake until downloads finish", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Since ${clockText(ka.since)}, ${clockText(ka.until)} at the latest. The screen stays on and uses " +
                                "battery: plug in if you can. Q2I lets the headset sleep again by itself when downloads are done.",
                            style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                        )
                    }
                    SecondaryButton("Stop now", onClick = vm::stopKeepAwake)
                }
            }
        } else if (d != null && (d.count ?: 0) > 0 && !prefs.isDismissed("downloads:${d.labels.joinToString()}")) {
            Panel {
                Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
                    Text(downloadsText(d), style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Downloads pause when the headset sleeps. Q2I can keep it awake until they finish (${KeepAwakePolicy.CAP_S / 3600} hours " +
                            "at most). The screen stays on and uses battery, so plug in if you can.",
                        style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.m), verticalAlignment = Alignment.CenterVertically) {
                        PrimaryButton("Keep awake until done", onClick = vm::keepAwakeNow)
                        if (!s.config.autoKeepAwake) {
                            SecondaryButton("Always do this") { vm.setConfig { it.copy(autoKeepAwake = true) } }
                        }
                        QuietButton("Not now", color = Q2IColors.textDim) { prefs.dismiss("downloads:${d.labels.joinToString()}") }
                    }
                }
            }
        }
        if (standbyAbnormal && s.loaded && s.config.powerOffHours == 0 && !prefs.isDismissed("sleepguard:suggest")) {
            Panel {
                Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
                    Text("Stop the battery draining while the headset is put away", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Q2I can power the headset off after ${SleepGuardPolicy.RECOMMENDED_HOURS} hours asleep. It never does " +
                            "this while it is charging or downloading. More options in Settings > Sleep and downloads.",
                        style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                        PrimaryButton("Turn on") { vm.setConfig { it.copy(powerOffHours = SleepGuardPolicy.RECOMMENDED_HOURS) } }
                        QuietButton("Not now", color = Q2IColors.textDim) { prefs.dismiss("sleepguard:suggest") }
                    }
                }
            }
        }
    }
}

/** Library app dialog and game settings: a short warning when games are capped at 45 fps. Checked as it opens. */
@Composable
fun PowerSavingNotice(vm: PowerGuardsViewModel = viewModel()) {
    val s by vm.state.collectAsStateWithLifecycle()
    RefreshOnResume(vm)
    val saver = s.saver ?: return
    if (!saver.capped) return
    Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
        Banner(Icons.Filled.Warning, "${capTitle(saver)}. ${if (saver.meta == true) "Meta's Power Saving mode is on; switch it off in Settings > Power > Power Saving." else "Android's battery saver is on."}", Q2IColors.caution) {
            CapActions(vm, saver, s.busy)
        }
        PowerMessage(vm, s)
    }
}

/** Settings > Sleep and downloads. */
@Composable
fun PowerGuardsSettings(vm: PowerGuardsViewModel = viewModel()) {
    val s by vm.state.collectAsStateWithLifecycle()
    RefreshOnResume(vm)
    val cfg = s.config
    Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
        PowerMessage(vm, s)
        Panel {
            Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                    Text("Game frame rate", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    val saver = s.saver
                    when {
                        saver == null || s.saverChecking && saver.metaUnknown -> StatusBadge("Checking…", Q2IColors.textDim, Icons.Filled.Info)
                        saver.capped -> StatusBadge("Limited to 45 fps", Q2IColors.caution, Icons.Filled.Warning)
                        saver.metaUnknown -> StatusBadge("Can't check", Q2IColors.textDim, Icons.Filled.Info)
                        else -> StatusBadge("Not limited", Q2IColors.stateOn, Icons.Filled.CheckCircle)
                    }
                }
                val saver = s.saver
                Text(
                    when {
                        saver == null -> "Checking whether Meta's Power Saving mode limits games to 45 fps…"
                        saver.capped -> capBody(saver)
                        saver.metaUnknown -> "Q2I needs its connection to see Meta's Power Saving mode, which limits games to 45 fps. " +
                            "Reconnect in Settings > Connection, or check Settings > Power > Power Saving on the headset."
                        else -> "Meta's Power Saving mode and Android's battery saver are both off." +
                            (saver.displayHz?.let { " The display runs at $it Hz." } ?: "")
                    },
                    style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                    if (saver != null && saver.capped) CapActions(vm, saver, s.busy)
                    if (s.saverUndoable && saver?.android == false) SecondaryButton("Turn battery saver back on", enabled = !s.busy, onClick = vm::undoAndroidSaver)
                    SecondaryButton("Check again", enabled = !s.saverChecking) { vm.refresh(force = true) }
                }
            }
        }

        Panel {
            Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
                Text("Downloads", style = MaterialTheme.typography.titleLarge)
                SwitchRow(
                    "Keep the headset awake while downloading (suggested)",
                    "When the headset is about to sleep while a game or app downloads, Q2I keeps it awake until the download " +
                        "is done, then lets it sleep (${KeepAwakePolicy.CAP_S / 3600} hours at most). The screen stays on and uses " +
                        "battery, so plug in if you can. Q2I checks once a minute, only while this is happening.",
                    cfg.autoKeepAwake,
                ) { on -> vm.setConfig { it.copy(autoKeepAwake = on) } }
                val d = s.downloads
                val ka = s.keepAwake
                when {
                    ka != null -> Row(horizontalArrangement = Arrangement.spacedBy(Space.m), verticalAlignment = Alignment.CenterVertically) {
                        Text("Keeping awake now, until ${clockText(ka.until)} at the latest.", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                        SecondaryButton("Stop now", onClick = vm::stopKeepAwake)
                    }
                    d != null && (d.count ?: 0) > 0 -> Row(horizontalArrangement = Arrangement.spacedBy(Space.m), verticalAlignment = Alignment.CenterVertically) {
                        Text(downloadsText(d), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                        PrimaryButton("Keep awake until done", onClick = vm::keepAwakeNow)
                    }
                    else -> Text("No downloads right now.", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
                }
            }
        }

        Panel {
            Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
                Text("While the headset sleeps", style = MaterialTheme.typography.titleLarge)
                Text(
                    "Each option is off until you switch it on. Q2I acts only when the headset goes to sleep or wakes up, " +
                        "and puts everything back the way it was when you wake it.",
                    style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                )
                Column {
                    Text("Power off after the headset has been asleep for (recommended: ${SleepGuardPolicy.RECOMMENDED_HOURS} hours)", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "A sleeping Quest 2 still loses battery. Powered off, it uses none; starting it takes about a minute and, " +
                            "if you have an unlock PIN, you enter it again. Q2I turns Wi-Fi and Bluetooth back on first." +
                            (s.powerOffAt?.let { " Scheduled for ${clockText(it)} if the headset stays asleep." } ?: ""),
                        style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                    )
                }
                val hours = SleepGuardPolicy.POWER_OFF_HOURS
                Segmented(hours.map { if (it == 0) "Never" else "$it h" }, hours.indexOf(cfg.powerOffHours).coerceAtLeast(0)) { i ->
                    vm.setConfig { it.copy(powerOffHours = hours[i]) }
                }
                if (cfg.powerOffHours > 0) {
                    SwitchRow(
                        "Also while charging",
                        "Off: a headset on its charger is left on (it may be installing updates).",
                        cfg.powerOffWhenPlugged,
                    ) { on -> vm.setConfig { it.copy(powerOffWhenPlugged = on) } }
                }
                SwitchRow(
                    "Turn Wi-Fi off while asleep",
                    "Saves a little battery overnight. Downloads pause while Wi-Fi is off, so Q2I skips this while something " +
                        "downloads or a computer is connected. Q2I needs its backup connection inside the headset to turn Wi-Fi " +
                        "back on; the Q2I setup on a computer opens it, and it closes when the headset restarts.",
                    cfg.wifiOff,
                ) { on -> vm.setConfig { it.copy(wifiOff = on) } }
                if (cfg.wifiOff && s.loopbackOpen == false) {
                    Banner(
                        Icons.Filled.Info,
                        "Q2I's backup connection is closed right now, so Wi-Fi stays on while the headset sleeps. Run Q2I-Setup " +
                            "on a computer once after each restart to open it.",
                        Q2IColors.caution,
                    )
                }
                SwitchRow(
                    "Turn Bluetooth off while asleep",
                    "Bluetooth headphones, keyboards and gamepads disconnect while the headset sleeps and need to reconnect " +
                        "after it wakes. Q2I turns it back on as soon as you wake the headset. Your Quest controllers are not affected: " +
                        "they use their own wireless link, not Bluetooth.",
                    cfg.bluetoothOff,
                ) { on -> vm.setConfig { it.copy(bluetoothOff = on) } }
                if (cfg.sleepGuardOn || cfg.autoKeepAwake) {
                    Text(
                        "Runs as a small background service that only listens for the screen turning off and on. It shows in " +
                            "\"Q2I's own battery and memory use\" below.",
                        style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                    )
                }
            }
        }
    }
}
