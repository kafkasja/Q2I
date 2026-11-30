package dev.q2i.ui

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

private enum class StepState { DONE, NOW, LATER }

/**
 * "Set up in the headset": connects Q2I without a computer. Four steps, each checked live; the user flips the switches
 * in Android's settings (opened next to Q2I) and types the pairing code here. [onClose] returns to where it was opened.
 */
@Composable
fun SelfSetupScreen(onClose: () -> Unit, onDone: () -> Unit, vm: SelfSetupViewModel = viewModel()) {
    val s by vm.state.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    DisposableEffect(Unit) {
        vm.onOpen()
        vm.startWatching()
        onDispose { vm.stopWatching() }
    }
    val c = s.checks
    val paired = c.connected || s.phase == SetupPhase.GRANTING || s.phase == SetupPhase.DONE
    // The first step that isn't done is the one to do now.
    val states = run {
        val done = listOf(c.wifi, c.developerOptions, c.wirelessDebugging, paired, s.phase == SetupPhase.DONE)
        val now = done.indexOfFirst { !it }
        done.mapIndexed { i, d -> if (d) StepState.DONE else if (i == now) StepState.NOW else StepState.LATER }
    }

    Column(Modifier.fillMaxSize().background(Q2IColors.bg)) {
        BackRow("Back", onClose)
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Space.xxl, vertical = Space.l),
            verticalArrangement = Arrangement.spacedBy(Space.l),
        ) {
            ScreenTitle("Set up in the headset", "No computer needed. About 3 minutes. You only do this once.")
            Text(
                "Q2I needs a special connection to the headset to turn apps off, pause updates and more. These steps switch " +
                    "it on. Q2I checks each step by itself; a green tick means it's done.",
                style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim, modifier = Modifier.widthIn(max = 1000.dp),
            )
            Text(
                "Before you start: Meta's developer mode must be on (in the Meta Horizon app on your phone). See the Q2I " +
                    "instructions, step 1.",
                style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim, modifier = Modifier.widthIn(max = 1000.dp),
            )

            Step(1, "Connect to Wi-Fi", states[0]) {
                Body("The connection works over Wi-Fi, even though it stays inside the headset.")
                if (states[0] == StepState.NOW) SecondaryButton("Open Wi-Fi settings") { open(ctx, Intent(Settings.ACTION_WIFI_SETTINGS)) }
            }
            Step(2, "Turn on developer options", states[1]) {
                Body(
                    "Press the button: the headset's \"About\" page opens next to Q2I. Scroll down to \"Build number\" and " +
                        "tap it 7 times, until it says you are a developer. Then come back here.",
                )
                if (states[1] == StepState.NOW) SecondaryButton("Open About") { open(ctx, Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)) }
            }
            Step(3, "Turn on Wireless debugging", states[2]) {
                Body(
                    "Press the button: Developer options opens. Find \"Wireless debugging\" and switch it on. If the " +
                        "headset asks, tick \"Always allow on this network\" and press Allow.",
                )
                if (states[2] == StepState.NOW) SecondaryButton("Open Developer options") { openDeveloperOptions(ctx) }
            }
            Step(4, "Type the pairing code", states[3]) {
                Body(
                    "In Developer options, tap the words \"Wireless debugging\" (not the switch), then \"Pair device with " +
                        "pairing code\". A window shows 6 numbers. Keep it open, and type the numbers here.",
                )
                if (states[3] == StepState.NOW) PairBox(s, vm, ctx)
            }
            Step(5, "Give Q2I its permissions", states[4]) {
                when {
                    s.phase == SetupPhase.GRANTING -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                        CircularProgressIndicator(Modifier.size(24.dp), color = Q2IColors.action, strokeWidth = 3.dp)
                        Body("Giving Q2I its permissions…")
                    }
                    s.phase == SetupPhase.DONE -> Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                        s.grants.forEach { g ->
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                                Icon(
                                    if (g.ok) Icons.Filled.CheckCircle else Icons.Filled.Warning, null,
                                    tint = if (g.ok) Q2IColors.stateOn else Q2IColors.caution, modifier = Modifier.size(20.dp),
                                )
                                Body(g.title + if (g.ok) "" else if (g.required) ": didn't work, press Try again" else ": not available, Q2I works without it")
                            }
                        }
                    }
                    states[4] == StepState.NOW && c.connected -> {
                        Body("Q2I is connected. One more press gives it the permissions it needs.")
                        PrimaryButton("Give permissions") { vm.grantOnly() }
                    }
                    else -> Body("Q2I does this by itself after the pairing code.")
                }
            }

            if (s.phase == SetupPhase.DONE) {
                val missing = s.grants.any { it.required && !it.ok }
                Panel(accent = if (missing) Q2IColors.caution else Q2IColors.stateOn) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.l)) {
                        Column(Modifier.weight(1f)) {
                            Text(if (missing) "Almost done" else "Q2I is set up", style = MaterialTheme.typography.titleLarge)
                            Body(
                                if (missing) "Q2I is connected, but a permission it needs didn't work. Press Try again."
                                else "You can close the settings window. After a restart Q2I reconnects by itself. You don't need to " +
                                    "do this again, unless you reset the headset or turn off developer mode.",
                            )
                        }
                        if (missing) SecondaryButton("Try again") { vm.grantOnly() }
                        PrimaryButton("Done", onClick = onDone)
                    }
                }
            }
            Gap(Space.xl)
        }
    }
}

@Composable
private fun PairBox(s: SelfSetupState, vm: SelfSetupViewModel, ctx: Context) {
    var code by rememberSaveable { mutableStateOf("") }
    val busy = s.phase == SetupPhase.PAIRING
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
        OutlinedTextField(
            value = code,
            onValueChange = { v -> code = v.filter(Char::isDigit).take(6) },
            label = { Text("6-digit code") },
            singleLine = true,
            enabled = !busy,
            textStyle = MaterialTheme.typography.headlineSmall.copy(letterSpacing = 6.sp),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { vm.pair(code) }),
            modifier = Modifier.width(260.dp),
        )
        if (s.pairedNotConnected && !busy) {
            PrimaryButton("Connect again") { vm.connectAgain() }
        } else {
            PrimaryButton(if (busy) "Connecting…" else if (s.error != null) "Try again" else "Connect", enabled = !busy && code.length == 6) { vm.pair(code) }
        }
        if (busy) CircularProgressIndicator(Modifier.size(24.dp), color = Q2IColors.action, strokeWidth = 3.dp)
        QuietButton("Open Developer options") { openDeveloperOptions(ctx) }
    }
    s.error?.let { Text(it, style = MaterialTheme.typography.bodyLarge, color = Q2IColors.caution) }
}

@Composable
private fun Step(n: Int, title: String, state: StepState, content: @Composable () -> Unit) {
    val now = state == StepState.NOW
    Row(
        Modifier.fillMaxWidth().widthIn(max = 1100.dp)
            .clip(RoundedCornerShape(Radius.panel))
            .background(if (now) Q2IColors.surfaceRaised else Q2IColors.surface)
            .then(if (now) Modifier.border(2.dp, Q2IColors.action, RoundedCornerShape(Radius.panel)) else Modifier)
            .padding(Space.xl),
        horizontalArrangement = Arrangement.spacedBy(Space.l),
    ) {
        Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
            if (state == StepState.DONE) {
                Icon(Icons.Filled.CheckCircle, "Done", tint = Q2IColors.stateOn, modifier = Modifier.size(34.dp))
            } else {
                Box(
                    Modifier.size(34.dp).clip(CircleShape).background(if (now) Q2IColors.action else Q2IColors.bg),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("$n", style = MaterialTheme.typography.labelLarge, color = if (now) Q2IColors.onAction else Q2IColors.textDim)
                }
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.s)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = if (state == StepState.LATER) Q2IColors.textDim else Q2IColors.text)
            if (state != StepState.DONE || n == 5) content()
        }
    }
}

@Composable
private fun Body(text: String) = Text(text, style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim)

/** Opens a settings page in its own window, next to Q2I, so the user can see both. */
private fun open(ctx: Context, i: Intent) {
    runCatching {
        ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT))
    }
}

/** Developer options, scrolled to the Wireless debugging row where Android supports it. */
private fun openDeveloperOptions(ctx: Context) = open(
    ctx,
    Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).putExtra(":settings:fragment_args_key", "toggle_adb_wireless"),
)
