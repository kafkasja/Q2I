package dev.q2i.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import dev.q2i.bridge.BridgeState
import dev.q2i.core.Profile
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue

private val steps = listOf("What Q2I does", "Check access", "Choose a profile", "Confirm")

/** Choices on the profile step; "later" applies nothing. */
private enum class Pick(val title: String, val profile: Profile?, val text: String) {
    MINIMAL("Minimal", Profile.MINIMAL, "Only what you need to play. Store, social, Explore, Horizon Worlds, promotions, telemetry and ads go quiet."),
    BALANCED("Balanced", Profile.BALANCED, "Promotions, Explore, Horizon Worlds, telemetry and ads go quiet. Store, social, browser and TV stay."),
    STOCK("Stock", Profile.STOCK, "Keep everything as Meta set it up."),
    LATER("Decide later", null, "Look around first. Nothing changes until you choose a profile in Optimize > Profiles."),
}

/**
 * First run: four steps, nothing is applied until "Apply N changes" on the last one.
 * [finish] lands on Overview; [applied] is true when the user pressed Apply. [sawUpdates] is true when the user
 * finished on the last step, where the "Pause system updates" switch is (skipping earlier leaves that question open).
 */
@Composable
fun OnboardingScreen(
    state: UiState,
    vm: MainViewModel,
    pauseUpdates: Boolean,
    setPauseUpdates: (Boolean) -> Unit,
    openSetup: () -> Unit,
    finish: (applied: Boolean, sawUpdates: Boolean) -> Unit,
) {
    var step by rememberSaveable { mutableIntStateOf(0) }
    var pick by rememberSaveable { mutableStateOf<Pick?>(null) }

    fun choose(p: Pick) {
        pick = p
        if (p.profile != null) vm.previewProfile(p.profile) else vm.dismissPlan()
    }
    fun skip() { vm.dismissPlan(); finish(false, step == 3) }

    Column(Modifier.fillMaxSize().background(Q2IColors.bg).padding(horizontal = 48.dp, vertical = Space.xxl)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Q2I", style = MaterialTheme.typography.headlineMedium, color = Q2IColors.action, modifier = Modifier.width(120.dp))
            StepIndicator(step, Modifier.weight(1f))
            Box(Modifier.width(120.dp), contentAlignment = Alignment.CenterEnd) {
                if (step < 3) QuietButton("Skip", color = Q2IColors.textDim, onClick = ::skip)
            }
        }
        Gap(Space.xxl)
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (step) {
                0 -> Intro()
                1 -> Access(state, vm, openSetup)
                2 -> ChooseProfile(state, vm, pick, ::choose)
                else -> Confirm(state, pick, pauseUpdates, setPauseUpdates)
            }
        }
        Gap(Space.xl)
        // Back on the left, the way forward on the right.
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
            if (step > 0) SecondaryButton("Back") { step-- }
            Box(Modifier.weight(1f))
            when (step) {
                0 -> PrimaryButton("Next") { step = 1 }
                1 -> PrimaryButton(if (state.canWrite) "Next" else "Continue read-only") { step = 2 }
                2 -> PrimaryButton("Next", enabled = pick != null) { step = 3 }
                else -> {
                    val plan = state.plan
                    val n = plan?.changes?.count { it.pkg !in state.planExcluded } ?: 0
                    if (pick?.profile != null && n > 0 && state.canWrite) {
                        QuietButton("Skip, change nothing", color = Q2IColors.textDim, onClick = ::skip)
                        PrimaryButton(applyLabel(n), enabled = state.canWrite && state.idle) {
                            vm.applyPlan()
                            finish(true, true)
                        }
                    } else {
                        PrimaryButton("Finish", onClick = ::skip)
                    }
                }
            }
        }
    }
}

@Composable
private fun StepIndicator(current: Int, modifier: Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        steps.forEachIndexed { i, title ->
            val done = i < current
            val now = i == current
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                Box(
                    Modifier.size(32.dp).clip(CircleShape)
                        .background(if (now) Q2IColors.action else if (done) Q2IColors.surfaceRaised else Color.Transparent)
                        .border(1.5.dp, if (now) Q2IColors.action else Q2IColors.outline, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "${i + 1}", style = MaterialTheme.typography.labelMedium,
                        color = if (now) Q2IColors.onAction else if (done) Q2IColors.text else Q2IColors.textDim,
                    )
                }
                Text(title, style = MaterialTheme.typography.labelMedium, color = if (now) Q2IColors.text else Q2IColors.textDim)
            }
            if (i < steps.lastIndex) Box(Modifier.padding(horizontal = Space.m).width(40.dp).heightIn(min = 2.dp, max = 2.dp).background(Q2IColors.outline))
        }
    }
}

@Composable
private fun Intro() {
    Column(Modifier.widthIn(max = 900.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.xl)) {
        Text("Less Meta running in the background.\nMore of your headset for your games.", style = MaterialTheme.typography.displaySmall)
        Column(verticalArrangement = Arrangement.spacedBy(Space.l)) {
            Point(Q2IIcons.Tune, "Turns off Meta apps you don't use", "Store, social, promotions, telemetry: you decide, app by app or with a profile.")
            Point(Q2IIcons.Battery, "Stops apps running in the background", "Deep sleep keeps an app installed and working when you open it, but quiet the rest of the time.")
            Point(Q2IIcons.History, "Everything can be undone", "Undo any change here, all at once in Settings, or from a PC with the restore script.")
        }
        Text(
            "Q2I is unofficial and not affiliated with Meta.",
            style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
        )
    }
}

@Composable
private fun Point(icon: ImageVector, title: String, body: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(Space.l), verticalAlignment = Alignment.Top) {
        Box(
            Modifier.size(48.dp).clip(RoundedCornerShape(Radius.row)).background(Q2IColors.surfaceRaised),
            contentAlignment = Alignment.Center,
        ) { Icon(icon, null, tint = Q2IColors.action) }
        Column {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(body, style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim)
        }
    }
}

private enum class Check { OK, WAIT, MISSING }

@Composable
private fun Access(state: UiState, vm: MainViewModel, openSetup: () -> Unit) {
    Column(Modifier.widthIn(max = 1000.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.m)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Check access", style = MaterialTheme.typography.titleLarge)
                Text("Q2I needs these to change apps. Without them it still shows everything, read-only.", style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim)
            }
            QuietButton("Check again") { vm.reconnect(enableWireless = false) }
        }
        val b = state.bridge
        val (bridgeCheck, bridgeText) = when (b) {
            is BridgeState.Connected -> Check.OK to "Connected. Q2I can make changes."
            BridgeState.Connecting -> Check.WAIT to "Connecting…"
            BridgeState.WaitingForAllow -> Check.WAIT to "Waiting for \"Allow\". Tick \"Always allow from this computer\" in the prompt in the headset and choose Allow."
            is BridgeState.WirelessDebuggingOff -> Check.MISSING to "Q2I's connection is switched off. Switch it on to let Q2I make changes."
            is BridgeState.Unavailable -> Check.MISSING to "Not set up yet. Press Set up in the headset: a few steps, no computer needed. Already set up? Make sure Wi-Fi is on and press Reconnect."
        }
        CheckRow(bridgeCheck, "System connection", bridgeText) {
            when (b) {
                is BridgeState.WirelessDebuggingOff -> {
                    SecondaryButton("Turn on") { vm.reconnect(enableWireless = true) }
                    PrimaryButton("Set up in the headset", onClick = openSetup)
                }
                is BridgeState.Unavailable -> {
                    SecondaryButton("Reconnect") { vm.reconnect(enableWireless = true) }
                    PrimaryButton("Set up in the headset", onClick = openSetup)
                }
                else -> Unit
            }
        }
        CheckRow(
            when {
                state.loading -> Check.WAIT
                state.usageAccess -> Check.OK
                else -> Check.MISSING
            },
            "Usage access",
            when {
                state.loading -> "Checking…"
                state.usageAccess -> "Allowed. Q2I can tell which apps you use."
                else -> "Not allowed yet. Set up in the headset gives it. Q2I works without it, but can't tell which apps you use."
            },
        )
        CheckRow(
            if (state.catalogFound) Check.OK else Check.MISSING,
            "Catalog for this OS build",
            if (state.catalogFound) "Found for build ${state.osBuild}. Q2I knows which apps are safe to change."
            else "Build ${state.osBuild} isn't in Q2I's catalog yet, so Q2I is read-only on it.",
        )
    }
}

@Composable
private fun CheckRow(check: Check, title: String, body: String, action: @Composable () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.panel)).background(Q2IColors.surface).padding(Space.xl),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.l),
    ) {
        Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
            when (check) {
                Check.OK -> Icon(Icons.Filled.CheckCircle, "Done", tint = Q2IColors.stateOn, modifier = Modifier.size(30.dp))
                Check.WAIT -> CircularProgressIndicator(Modifier.size(24.dp), color = Q2IColors.action, strokeWidth = 3.dp)
                Check.MISSING -> Icon(Icons.Filled.Warning, "Missing", tint = Q2IColors.caution, modifier = Modifier.size(30.dp))
            }
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(body, style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim)
        }
        action()
    }
}

@Composable
private fun ChooseProfile(state: UiState, vm: MainViewModel, pick: Pick?, choose: (Pick) -> Unit) {
    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(Space.xl)) {
        Column(Modifier.width(420.dp).fillMaxHeight().selectableGroup(), verticalArrangement = Arrangement.spacedBy(Space.s)) {
            Text("Choose a profile", style = MaterialTheme.typography.titleLarge)
            Text("You can change it, or set single apps, any time.", style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim)
            Gap(Space.s)
            Pick.entries.forEach { p ->
                ChoiceRow(p.title, p.text, selected = pick == p, enabled = true, color = Q2IColors.action) { choose(p) }
            }
        }
        Box(Modifier.weight(1f).fillMaxHeight()) {
            val plan = state.plan
            when {
                pick == null -> EmptyState("Pick one on the left", "You'll see every app it would change, with what stops working.")
                pick.profile == null -> EmptyState("Nothing changes now", "Q2I shows you what's running and suggests changes. Choose a profile later in Optimize > Profiles.", Icons.Filled.Info)
                state.loading -> LoadingState("Reading your apps…")
                plan == null -> LoadingState("Working out the changes…")
                plan.isEmpty -> EmptyState("${pick.title}: nothing to change", "Your headset already matches it.", Icons.Filled.CheckCircle)
                else -> Column {
                    val included = plan.changes.filter { it.pkg !in state.planExcluded }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("${pick.title}: ${plan.changes.size} changes", style = MaterialTheme.typography.titleLarge)
                            Text("${planSentence(included)}. Untick anything you want to keep as it is.", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
                        }
                        ActionChip(if (state.planExcluded.isEmpty()) "Untick all" else "Tick all") { vm.setAllPlanLines(state.planExcluded.isNotEmpty()) }
                    }
                    Gap(Space.m)
                    PlanList(plan, state, vm, Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun Confirm(state: UiState, pick: Pick?, pauseUpdates: Boolean, setPauseUpdates: (Boolean) -> Unit) {
    val plan = state.plan
    val included = plan?.changes?.filter { it.pkg !in state.planExcluded }.orEmpty()
    Column(Modifier.widthIn(max = 900.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.xl)) {
        when {
            pick?.profile == null || included.isEmpty() -> {
                Text("You're set. Q2I doesn't change any apps.", style = MaterialTheme.typography.displaySmall)
                Text(
                    "Home shows what's running in the background and suggests what to change. Optimize lets you decide, profile by profile or app by app.",
                    style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                )
            }
            else -> {
                Text("${pick.title}: ${planSentence(included).replaceFirstChar { it.lowercase() }}.", style = MaterialTheme.typography.displaySmall)
                val risky = included.filter { it.risk >= dev.q2i.core.Risk.MEDIUM }
                if (risky.isNotEmpty()) {
                    Text(
                        "Some people rely on: " + risky.joinToString(", ") { it.label } + ". Go back to untick them if you use them.",
                        style = MaterialTheme.typography.bodyLarge, color = Q2IColors.caution,
                    )
                }
                Text(
                    "Undo any time: one change in Settings > Activity, or everything at once in Settings.",
                    style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                )
                if (!state.canWrite) {
                    Banner(
                        Icons.Filled.Refresh,
                        "Applying needs Q2I's connection, which isn't available yet. Press Finish, then apply ${pick.title} in Optimize > Profiles once Q2I is connected.",
                        Q2IColors.caution,
                    )
                }
            }
        }
        PauseUpdatesRow(pauseUpdates, setPauseUpdates)
    }
}
