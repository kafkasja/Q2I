package dev.q2i.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import dev.q2i.core.OsUpdateMode
import dev.q2i.core.PauseServiceState
import dev.q2i.core.MetaChanges
import dev.q2i.core.SupportTimeline
import dev.q2i.core.UpdatePlan
import dev.q2i.core.UpdatePolicy
import dev.q2i.core.UpdatesConfig
import dev.q2i.core.formatBytes
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Everything the update UI can ask for; [UpdatesViewModel] implements it, previews use a no-op. */
interface UpdatesActions {
    fun setOsPaused(paused: Boolean)
    fun updateNow()
    fun pauseNow()
    fun snoozeReminder()
    fun setAppAutoUpdates(automatic: Boolean)
    fun dismissAsk()
    fun openSoftwareUpdate()
    fun setPlan(plan: UpdatePlan)
    fun dismissChanges()
}

private val DAY = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)
private val DAY_TIME = DateTimeFormatter.ofPattern("d MMM 'at' HH:mm", Locale.ENGLISH)

private fun day(iso: String?): String? = iso?.let(UpdatePolicy::instant)?.let { DAY.withZone(ZoneId.systemDefault()).format(it) }
private fun dayTime(at: Instant?): String? = at?.let { DAY_TIME.withZone(ZoneId.systemDefault()).format(it) }

/** Settings > Updates: system update pause, Update now, and Meta's automatic app updates. */
@Composable
fun UpdatesPanel(s: UpdatesUiState, vm: UpdatesActions) {
    val idle = s.busy == null
    val mode = s.config.osMode
    val accent: Color? = when {
        s.loading || !s.configReadable -> null
        s.problem -> Q2IColors.caution
        mode == OsUpdateMode.PAUSED -> Q2IColors.stateOn
        mode == OsUpdateMode.UPDATING -> Q2IColors.action
        else -> null
    }
    Column(verticalArrangement = Arrangement.spacedBy(Space.l)) {
        Panel(accent = accent) {
            Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                    Text("System updates", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    if (!s.loading) StateChip(s)
                }
                if (s.osVersion.isNotEmpty()) {
                    Text(
                        "Horizon OS ${s.osVersion}, security patch from ${s.securityPatch}",
                        style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                    )
                }
                when {
                    s.loading -> Text("Reading update settings…", style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim)
                    !s.configReadable -> {
                        Caution("Q2I couldn't read its update settings, so updates are not paused.")
                        Actions { PrimaryButton("Pause updates", enabled = idle) { vm.setOsPaused(true) } }
                    }
                    s.problem -> ProblemBody(s, vm, idle)
                    mode == OsUpdateMode.PAUSED -> PausedBody(s, vm, idle)
                    mode == OsUpdateMode.UPDATING -> UpdatingBody(s, vm, idle)
                    else -> {
                        Body("Meta installs system updates by itself, sometimes during a restart.")
                        Actions { PrimaryButton("Pause updates", enabled = idle) { vm.setOsPaused(true) } }
                    }
                }
                s.busy?.let { Busy(it) }
                Text(
                    "How it works: Q2I runs a small local VPN that only applies to Meta's system updater. Other apps, " +
                        "the Store, casting and Air Link don't go through it.",
                    style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                )
            }
        }

        val canChange = s.bridgeConnected && s.appUpdates != null && idle
        SwitchRow(
            "Automatic app updates",
            when {
                !s.bridgeConnected || s.appUpdates == null -> "Connect the system connection to change this."
                s.appUpdates.paused -> "Off. Apps only update when you press Update in the Store or your Library."
                else -> "On, Meta's default. When off, apps only update when you press Update in the Store or your Library."
            },
            on = s.appUpdates?.paused != true,
            set = { vm.setAppAutoUpdates(it) },
            enabled = canChange,
        )
    }
}

@Composable
private fun StateChip(s: UpdatesUiState) = when {
    !s.configReadable || s.problem -> Badge("Not paused", Q2IColors.caution)
    s.config.osMode == OsUpdateMode.PAUSED -> Badge("Paused", Q2IColors.stateOn)
    s.config.osMode == OsUpdateMode.UPDATING -> Badge("Updating", Q2IColors.caution)
    else -> Badge("Allowed", Q2IColors.textDim, outlined = true)
}

@Composable
private fun PausedBody(s: UpdatesUiState, vm: UpdatesActions, idle: Boolean) {
    val since = day(s.config.pausedSince)
    val remind = day(s.config.remindAfter)
    Body(
        (since?.let { "Paused since $it. " } ?: "Paused. ") +
            "Meta's updater can't look for or download updates." +
            (remind?.let { " Q2I reminds you on $it." } ?: ""),
    )
    val tries = s.status.refusedLookups + s.status.resetConnections
    if (tries > 0) {
        Text(
            "Meta's updater tried to go online ${if (tries == 1L) "once" else "$tries times"} since then.",
            style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
        )
    }
    if (s.downloadedAnyway) Caution(downloadedText(s.downloadedBytes))
    Actions {
        SecondaryButton("Update now", enabled = idle) { vm.updateNow() }
        QuietButton("Allow automatic updates", enabled = idle) { vm.setOsPaused(false) }
    }
}

@Composable
private fun UpdatingBody(s: UpdatesUiState, vm: UpdatesActions, idle: Boolean) {
    val until = dayTime(UpdatePolicy.windowEndsAt(s.config))
    Body(
        when {
            s.config.untilNewBuild -> "Updates are allowed until the next Horizon OS version is installed, then Q2I pauses them again."
            until != null -> "Updates are allowed until $until, then Q2I pauses them again."
            else -> "Updates are allowed for now; Q2I pauses them again soon."
        } +
            (s.downloadedBytes?.takeIf { it > 0 }?.let { " Meta has downloaded ${formatBytes(it)} so far." } ?: ""),
    )
    Actions {
        SecondaryButton("Open Software update", enabled = idle) { vm.openSoftwareUpdate() }
        QuietButton("Pause now", enabled = idle) { vm.pauseNow() }
    }
}

@Composable
private fun ProblemBody(s: UpdatesUiState, vm: UpdatesActions, idle: Boolean) {
    when (s.status.state) {
        PauseServiceState.NEEDS_PERMISSION -> {
            Caution("System updates are not paused: Q2I needs your OK.")
            Actions {
                PrimaryButton("Allow", enabled = idle) { vm.setOsPaused(true) }
                QuietButton("Keep updates on", enabled = idle) { vm.setOsPaused(false) }
            }
        }
        else -> {
            Caution(problemText(s))
            Actions {
                PrimaryButton("Pause again", enabled = idle) { vm.setOsPaused(true) }
                QuietButton("Allow automatic updates", enabled = idle) { vm.setOsPaused(false) }
            }
        }
    }
}

private fun problemText(s: UpdatesUiState): String = when (s.status.state) {
    PauseServiceState.NEEDS_PERMISSION -> "System updates are not paused: Q2I needs your OK."
    PauseServiceState.REVOKED -> "Another VPN app took over, so system updates are no longer paused."
    PauseServiceState.ERROR -> "Pausing stopped: ${s.status.error ?: "unknown error"}."
    else -> "The pause isn't running right now, so Meta can update."
}

private fun downloadedText(bytes: Long?): String =
    "Meta downloaded a system update" + (bytes?.let { " (${formatBytes(it)})" } ?: "") +
        " before the pause took effect. It installs at the next restart. Q2I can't cancel it."

@Composable
private fun Body(text: String) = Text(text, style = MaterialTheme.typography.bodyLarge)

@Composable
private fun Caution(text: String) = Text(text, style = MaterialTheme.typography.bodyLarge, color = Q2IColors.caution)

@Composable
private fun Actions(content: @Composable () -> Unit) =
    Row(horizontalArrangement = Arrangement.spacedBy(Space.m), verticalAlignment = Alignment.CenterVertically) { content() }

@Composable
private fun Busy(text: String) = Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
    CircularProgressIndicator(Modifier.size(20.dp), color = Q2IColors.action, strokeWidth = 3.dp)
    Text(text, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
}

// ---- Overview banner ----

/** The single Overview banner, highest priority first. */
enum class UpdatesBannerCase { PROBLEM, DOWNLOADED, CHANGED, REMINDER, UPDATING, ASK }

fun updatesBannerCase(s: UpdatesUiState): UpdatesBannerCase? = when {
    s.loading -> null
    s.problem -> UpdatesBannerCase.PROBLEM
    s.downloadedAnyway -> UpdatesBannerCase.DOWNLOADED
    s.changes?.seen == false -> UpdatesBannerCase.CHANGED
    s.reminderDue -> UpdatesBannerCase.REMINDER
    s.config.osMode == OsUpdateMode.UPDATING -> UpdatesBannerCase.UPDATING
    s.askToPause -> UpdatesBannerCase.ASK
    else -> null
}

/** Renders nothing when no case applies (callers can check [updatesBannerCase] to skip the slot). */
@Composable
fun UpdatesBanner(s: UpdatesUiState, vm: UpdatesActions) {
    val idle = s.busy == null
    when (updatesBannerCase(s)) {
        null -> Unit
        UpdatesBannerCase.PROBLEM -> Banner(Icons.Filled.Warning, problemText(s), Q2IColors.caution) {
            if (s.status.state == PauseServiceState.NEEDS_PERMISSION) {
                PrimaryButton("Allow", enabled = idle) { vm.setOsPaused(true) }
                QuietButton("Keep updates on", enabled = idle) { vm.setOsPaused(false) }
            } else {
                PrimaryButton("Pause again", enabled = idle) { vm.setOsPaused(true) }
            }
        }
        UpdatesBannerCase.DOWNLOADED -> Banner(Icons.Filled.Info, downloadedText(s.downloadedBytes), Q2IColors.caution)
        UpdatesBannerCase.CHANGED -> Banner(
            Icons.Filled.Info,
            s.changes?.let { changesSummary(it) + " Details in Settings > Updates." }.orEmpty(),
            Q2IColors.textDim,
        ) { QuietButton("OK", enabled = idle) { vm.dismissChanges() } }
        UpdatesBannerCase.REMINDER -> Banner(
            Icons.Filled.Refresh,
            "System updates have been paused for ${UpdatePolicy.pausedDays(s.config, Instant.now()) ?: 30} days. They include " +
                "security fixes, and some apps need a newer system.",
            Q2IColors.textDim,
        ) {
            SecondaryButton("Update now", enabled = idle) { vm.updateNow() }
            QuietButton("Remind me in 30 days", enabled = idle) { vm.snoozeReminder() }
        }
        UpdatesBannerCase.UPDATING -> Banner(
            Icons.Filled.Refresh,
            dayTime(UpdatePolicy.windowEndsAt(s.config))?.let { "System updates are allowed until $it." } ?: "System updates are allowed for now.",
            Q2IColors.textDim,
        ) { QuietButton("Pause now", enabled = idle) { vm.pauseNow() } }
        UpdatesBannerCase.ASK -> Banner(
            Icons.Filled.Info,
            "Pause system updates? Meta installs them by itself, sometimes during a restart.",
            Q2IColors.textDim,
        ) {
            PrimaryButton("Pause updates", enabled = idle) { vm.setOsPaused(true) }
            QuietButton("Not now", enabled = idle) { vm.dismissAsk() }
        }
    }
}

/** Onboarding, Confirm step. */
@Composable
fun PauseUpdatesRow(on: Boolean, set: (Boolean) -> Unit) = SwitchRow(
    "Pause system updates (recommended)",
    "Meta installs updates by itself, sometimes during a restart. You can update any time with Update now in Settings.",
    on, set,
)

// ---- Previews ----

private object NoUpdatesActions : UpdatesActions {
    override fun setOsPaused(paused: Boolean) = Unit
    override fun updateNow() = Unit
    override fun pauseNow() = Unit
    override fun snoozeReminder() = Unit
    override fun setAppAutoUpdates(automatic: Boolean) = Unit
    override fun dismissAsk() = Unit
    override fun openSoftwareUpdate() = Unit
    override fun setPlan(plan: UpdatePlan) = Unit
    override fun dismissChanges() = Unit
}

private val previewPaused = UpdatesUiState(
    loading = false,
    config = UpdatesConfig(osMode = OsUpdateMode.PAUSED, pausedSince = "2026-10-18T12:00:00Z", remindAfter = "2026-11-17T12:00:00Z"),
    tunnelUp = true,
    osVersion = "v210",
    securityPatch = "5 Oct 2026",
    reminderDue = true,
)

@Preview(widthDp = 1100)
@Composable
private fun UpdatesBannerReminderPreview() = Q2ITheme { UpdatesBanner(previewPaused, NoUpdatesActions) }

@Preview(widthDp = 1100)
@Composable
private fun UpdatesPanelPausedPreview() = Q2ITheme { UpdatesPanel(previewPaused.copy(reminderDue = false), NoUpdatesActions) }

@Preview(widthDp = 1100)
@Composable
private fun FinalUpdatePreview() = Q2ITheme {
    FinalUpdatePanel(
        previewPaused.copy(
            config = previewPaused.config.copy(plan = UpdatePlan.WHEN_SUPPORTED), vros = 210, newestCatalog = 209, listRecorded = true,
            changes = MetaChanges("A", "B", 209, 210, "2026-11-01T00:00:00Z", "2026-11-02T00:00:00Z", added = listOf("com.meta.x"), reEnabled = listOf("com.oculus.explore")),
        ),
        NoUpdatesActions,
    )
}
