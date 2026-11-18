package dev.q2i.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.q2i.core.MetaChanges
import dev.q2i.core.OsUpdateMode
import dev.q2i.core.SupportTimeline
import dev.q2i.core.UpdatePlan
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

private val ANNOUNCED_FMT = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH)

/** One-line summary of an update's changes ("Horizon OS v2.11: 2 Meta apps added, 1 switched back on."). */
fun changesSummary(c: MetaChanges): String {
    val to = SupportTimeline.versionName(c.toVros)?.let { "Horizon OS $it" } ?: "The Horizon OS update"
    val parts = listOfNotNull(
        c.added.size.takeIf { it > 0 }?.let { "$it Meta ${if (it == 1) "app" else "apps"} added" },
        c.removed.size.takeIf { it > 0 }?.let { "$it removed" },
        c.reEnabled.size.takeIf { it > 0 }?.let { "$it switched back on" },
        c.turnedOff.size.takeIf { it > 0 }?.let { "$it switched off" },
    )
    return if (parts.isEmpty()) "$to didn't add, remove or switch on any of Meta's apps."
    else "$to: ${parts.joinToString(", ")}."
}

/**
 * Settings > Updates: Quest 2's remaining support, the installed version, and the user's plan for Meta's last updates.
 * The timeline is the one picture on the page; everything else follows the Settings panels.
 */
@Composable
fun FinalUpdatePanel(s: UpdatesUiState, vm: UpdatesActions) {
    val idle = s.busy == null && !s.loading && s.configReadable
    val plan = s.config.plan
    Panel {
        Column(verticalArrangement = Arrangement.spacedBy(Space.l)) {
            Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                Text("Meta's last updates for Quest 2", style = MaterialTheme.typography.titleLarge)
                Text(
                    "${SupportTimeline.FINAL_FEATURE_VERSION} is the last feature update (${SupportTimeline.FINAL_FEATURE_ROLLOUT}). " +
                        "After that, Meta ships security fixes only, until ${SupportTimeline.SECURITY_FIXES_UNTIL}. " +
                        "Per Meta's announcement of ${SupportTimeline.ANNOUNCED.format(ANNOUNCED_FMT)}.",
                    style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                )
            }
            SupportTimelineBar(LocalDate.now())
            Text(installedLine(s), style = MaterialTheme.typography.bodyLarge)

            Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(Space.s)) {
                PlanOption(
                    "Stay on this version", plan == UpdatePlan.STAY, idle,
                    "System updates stay paused. Q2I reminds you every 3 months, when Meta's security fixes are due. " +
                        "Update now still works any time.",
                ) { vm.setPlan(UpdatePlan.STAY) }
                PlanOption(
                    "Update when Q2I supports it", plan == UpdatePlan.WHEN_SUPPORTED, idle,
                    whenSupportedText(s),
                ) { vm.setPlan(UpdatePlan.WHEN_SUPPORTED) }
                PlanOption(
                    "Always update", plan == UpdatePlan.ALWAYS, idle,
                    "Meta installs updates as it always has. Q2I still shows what each update changed.",
                ) { vm.setPlan(UpdatePlan.ALWAYS) }
            }
            if (plan == null && !s.loading) {
                Text(
                    "You haven't chosen yet. Until you do, the pause works as set above.",
                    style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                )
            }
            Text(
                when {
                    s.listRecorded -> "Q2I has a list of Meta's apps on this version, so it can show what the next update changes."
                    s.bridgeConnected -> "Q2I is recording the list of Meta's apps on this version…"
                    else -> "Connect the system connection so Q2I can record Meta's apps before an update and show what changed after it."
                },
                style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
            )
        }
    }
}

private fun installedLine(s: UpdatesUiState): String {
    val name = SupportTimeline.versionName(s.vros)
    val left = SupportTimeline.featureUpdatesLeft(s.vros)
    val version = name?.let { "Installed: Horizon OS $it" } ?: "Installed: ${s.osVersion.ifEmpty { "unknown version" }}"
    val patch = if (s.securityPatch.isNotEmpty()) ", security patch from ${s.securityPatch}" else ""
    val remaining = when (left) {
        null -> ""
        0 -> ". This is the last feature version."
        1 -> ". One more feature update is due."
        else -> ". $left more feature updates are due."
    }
    return version + patch + remaining.ifEmpty { "." }
}

private fun whenSupportedText(s: UpdatesUiState): String {
    val newest = SupportTimeline.versionName(s.newestCatalog)
    val base = "Q2I only learns which version Meta sends after it has been downloaded. So it lets the next update through " +
        "once this copy of Q2I includes a checked app list for a Horizon OS version newer than yours, and pauses again " +
        "after it is installed. If Meta skips a version, you may get a newer one than Q2I checked."
    val status = when {
        s.config.osMode == OsUpdateMode.UPDATING && s.config.untilNewBuild -> " Ready: updates are allowed until the next version is installed."
        s.supportedTarget != null -> " Ready for ${SupportTimeline.versionName(s.supportedTarget) ?: "the next version"}."
        newest != null -> " Q2I's newest checked version is $newest, so updates stay paused for now. Updating Q2I brings newer ones."
        else -> " Updates stay paused for now."
    }
    return base + status
}

@Composable
private fun PlanOption(title: String, selected: Boolean, enabled: Boolean, body: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .selectableSurface(selected, RoundedCornerShape(Radius.row), if (selected) Q2IColors.surfaceRaised else Q2IColors.bg, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .padding(Space.l),
        horizontalArrangement = Arrangement.spacedBy(Space.l),
    ) {
        Box(Modifier.padding(top = 6.dp)) {
            StateDot(if (selected) Q2IColors.action else Q2IColors.outline, 14.dp)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = if (enabled || selected) Q2IColors.text else Q2IColors.textDim)
            Text(body, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
        }
    }
}

/** Three phases on one track, sized by their length in days, with a marker for today. */
@Composable
private fun SupportTimelineBar(today: LocalDate) {
    val start = SupportTimeline.ANNOUNCED.withDayOfMonth(1)
    val rolloutStart = SupportTimeline.ROLLOUT_START
    val rolloutEnd = SupportTimeline.ROLLOUT_END.plusDays(1)
    val end = SupportTimeline.SUPPORT_ENDS.plusDays(1)
    val total = ChronoUnit.DAYS.between(start, end).toFloat()
    val phases = listOf(
        Triple("Feature updates", ChronoUnit.DAYS.between(start, rolloutStart).toFloat(), Q2IColors.action),
        Triple("${SupportTimeline.FINAL_FEATURE_VERSION} rolls out", ChronoUnit.DAYS.between(rolloutStart, rolloutEnd).toFloat(), Q2IColors.stateOn),
        Triple("Security fixes only", ChronoUnit.DAYS.between(rolloutEnd, end).toFloat(), Q2IColors.outline),
    )
    val todayFraction = (ChronoUnit.DAYS.between(start, today) / total).coerceIn(0f, 1f)
    val after = today.isAfter(SupportTimeline.SUPPORT_ENDS)
    Column(
        Modifier.semantics {
            contentDescription = "Timeline: feature updates until December 2026, ${SupportTimeline.FINAL_FEATURE_VERSION} from " +
                "${SupportTimeline.FINAL_FEATURE_ROLLOUT}, security fixes only until ${SupportTimeline.SECURITY_FIXES_UNTIL}."
        },
        verticalArrangement = Arrangement.spacedBy(Space.s),
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth().height(28.dp)) {
            Row(Modifier.fillMaxWidth().padding(top = 9.dp).height(10.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                phases.forEach { (_, days, color) ->
                    Box(Modifier.weight(days).height(10.dp).background(color, RoundedCornerShape(5.dp)))
                }
            }
            if (!after) {
                Box(
                    Modifier.offset(x = (maxWidth - 4.dp) * todayFraction).width(4.dp).height(28.dp)
                        .background(Q2IColors.text, RoundedCornerShape(2.dp)),
                )
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            phases.forEach { (label, days, color) ->
                Column(Modifier.weight(days)) {
                    Text(label, style = MaterialTheme.typography.labelMedium, color = if (color == Q2IColors.outline) Q2IColors.textDim else color, maxLines = 2)
                }
            }
        }
        Text(
            if (after) "Meta's support for Quest 2 has ended. Q2I keeps working on the last version."
            else "The white mark is today. Support ends in ${SupportTimeline.SECURITY_FIXES_UNTIL}.",
            style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
        )
    }
}

/** What the last Horizon OS update changed among Meta's apps. Shown until the user dismisses it, then kept collapsed. */
@Composable
fun MetaChangesPanel(s: UpdatesUiState, vm: UpdatesActions) {
    val c = s.changes ?: return
    val idle = s.busy == null
    val from = SupportTimeline.versionName(c.fromVros) ?: "the previous version"
    val to = SupportTimeline.versionName(c.toVros) ?: "the new version"
    Panel(accent = if (!c.seen) Q2IColors.action else null) {
        Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
            Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                Text("What Meta changed", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                if (!c.seen) QuietButton("Mark as read", enabled = idle) { vm.dismissChanges() }
            }
            Text(
                "From $from to $to, compared with the list Q2I recorded before the update. Only Meta's apps are counted.",
                style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
            )
            if (c.isEmpty) {
                Text("Nothing changed: no Meta app was added, removed, or switched on or off.", style = MaterialTheme.typography.bodyLarge)
            }
            ChangeGroup("Switched back on", c.reEnabled, s, Q2IColors.caution) { pkg ->
                if (pkg in s.q2iTurnedOff) "Q2I had turned this off. Overview offers to turn it off again." else null
            }
            ChangeGroup("Added", c.added, s, Q2IColors.action) { null }
            ChangeGroup("Removed", c.removed, s, Q2IColors.textDim) { null }
            ChangeGroup("Switched off by Meta", c.turnedOff, s, Q2IColors.textDim) { null }
        }
    }
}

@Composable
private fun ChangeGroup(title: String, pkgs: List<String>, s: UpdatesUiState, color: Color, note: (String) -> String?) {
    if (pkgs.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            Badge("${pkgs.size}", color)
            Text(title, style = MaterialTheme.typography.titleMedium)
        }
        pkgs.take(MAX_SHOWN).forEach { p ->
            val label = s.labels[p] ?: p
            Column(Modifier.padding(start = Space.s)) {
                Text(if (label == p) p else "$label ($p)", style = MaterialTheme.typography.bodyLarge)
                note(p)?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.caution) }
            }
        }
        if (pkgs.size > MAX_SHOWN) {
            Text("and ${pkgs.size - MAX_SHOWN} more", style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
        }
    }
}

private const val MAX_SHOWN = 12
