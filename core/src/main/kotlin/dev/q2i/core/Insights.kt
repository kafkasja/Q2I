package dev.q2i.core

import java.time.Clock
import java.time.Duration
import java.time.Instant

enum class AppState { NORMAL, DISABLED, SLEEPING }

/** Everything Q2I knows about one installed app. Sizes in bytes; unknown usage = null. */
data class AppInfo(
    val pkg: String,
    val label: String,
    val isSystem: Boolean,
    val installedBytes: Long = 0,
    val dataBytes: Long = 0,
    val lastUsed: Instant? = null,
    val installedAt: Instant? = null,
    val foreground7d: Duration = Duration.ZERO,
    val foreground30d: Duration = Duration.ZERO,
    /** Background starts (services, jobs, wakeups) seen in the last 7 days, if known. */
    val backgroundRuns7d: Int = 0,
    /** Has a running process right now (only known while the bridge is connected). */
    val runningNow: Boolean = false,
    val state: AppState = AppState.NORMAL,
    val catalog: CatalogEntry? = null,
) {
    val totalBytes: Long get() = installedBytes + dataBytes
    val isUserApp: Boolean get() = !isSystem && !DebloatEngine.isMetaPackage(pkg)
    val runsInBackground: Boolean get() = runningNow || backgroundRuns7d > 0
}

enum class Severity { INFO, SUGGESTION, WARNING }

enum class ActionKind { UNINSTALL, SLEEP, DISABLE, WAKE, ENABLE, RESTORE, REAPPLY, KEEP_ON, RECONNECT_BRIDGE }

data class SuggestedAction(val kind: ActionKind, val pkg: String? = null, val label: String)

data class Insight(
    val id: String,
    val severity: Severity,
    val title: String,
    val body: String,
    val pkg: String? = null,
    val action: SuggestedAction? = null,
    /** A second, quieter choice, e.g. "Keep it on" next to "Re-apply". */
    val secondary: SuggestedAction? = null,
)

data class Summary(
    val disabled: Int,
    val sleeping: Int,
    val reclaimableBytes: Long,
    val metaProcesses: Int?,
    val baselineMetaProcesses: Int = BASELINE_META_PROCESSES,
)

data class InsightReport(val summary: Summary, val insights: List<Insight>)

data class InsightInput(
    val apps: List<AppInfo>,
    val log: List<LogEntry> = emptyList(),
    val drift: List<DriftItem> = emptyList(),
    val bridgeConnected: Boolean,
    val profile: ProfileDef? = null,
    val metaProcesses: Int? = null,
    /** The user's per-package choices. Q2I never suggests changing an app the user chose to keep on. */
    val overrides: Map<String, Override> = emptyMap(),
    /** Horizon OS version the catalog was verified on, and the one the headset runs. */
    val catalogVrosBuild: Int? = null,
    val deviceVrosBuild: Int? = null,
    /**
     * Wireless debugging is off and Q2I leaves it off until the user asks. [wirelessTurnedOffSinceQ2i]:
     * it was switched off after Q2I had switched it on in this boot.
     */
    val wirelessDebuggingOff: Boolean = false,
    val wirelessTurnedOffSinceQ2i: Boolean = false,
)

const val BASELINE_META_PROCESSES = 27

/** Turns device facts into plain-language suggestions. Pure and deterministic given the clock. */
class InsightsEngine(private val clock: Clock) {

    fun evaluate(input: InsightInput): InsightReport {
        val now = clock.instant()
        val recentlyUndone = recentlyUndone(input.log, now)
        // Anything the user set by hand is their call: no suggestions to change it.
        val userChosen = input.overrides.filterValues { it != Override.FOLLOW_PROFILE }.keys
        val out = mutableListOf<Insight>()

        input.drift.filter { input.overrides[it.pkg] != Override.KEEP_ON }.forEach { d ->
            out += Insight(
                id = "drift:${d.pkg}",
                severity = Severity.WARNING,
                title = "${d.label} was turned back on",
                body = "Q2I had ${if (d.expected == ChangeKind.DISABLE) "turned this off" else "put this into deep sleep"}, " +
                    "but it was ${d.actual}, probably by a Meta update.",
                pkg = d.pkg,
                action = SuggestedAction(ActionKind.REAPPLY, d.pkg, "Re-apply"),
                secondary = SuggestedAction(ActionKind.KEEP_ON, d.pkg, "Keep it on"),
            )
        }

        val uninstallSuggested = mutableSetOf<String>()
        for (app in input.apps.filter { it.isUserApp && it.state != AppState.DISABLED && input.overrides[it.pkg] != Override.KEEP_ON }) {
            val idle = idleDays(app, now) ?: continue
            if (idle >= 30 && app.totalBytes >= UNINSTALL_MIN_BYTES) {
                uninstallSuggested += app.pkg
                val never = app.lastUsed == null
                out += Insight(
                    id = "unused:${app.pkg}",
                    severity = Severity.SUGGESTION,
                    title = if (never) "You haven't opened ${app.label} since installing it $idle days ago"
                    else "You haven't opened ${app.label} in $idle days",
                    body = "It uses ${formatBytes(app.totalBytes)}. Uninstall it to free the space?",
                    pkg = app.pkg,
                    action = SuggestedAction(ActionKind.UNINSTALL, app.pkg, "Uninstall"),
                )
            }
        }

        for (app in input.apps.filter { it.isUserApp && it.state == AppState.NORMAL && it.pkg !in uninstallSuggested && it.pkg !in userChosen }) {
            val idle = idleDays(app, now) ?: continue
            if (idle >= 14 && app.runsInBackground && app.pkg !in recentlyUndone) {
                out += Insight(
                    id = "sleep-unused:${app.pkg}",
                    severity = Severity.SUGGESTION,
                    title = "${app.label} runs in the background but you haven't opened it in $idle days",
                    body = "Deep sleep stops it running in the background. It still opens normally when you start it.",
                    pkg = app.pkg,
                    action = SuggestedAction(ActionKind.SLEEP, app.pkg, "Put to deep sleep"),
                )
            }
        }

        for (app in input.apps) {
            val e = app.catalog ?: continue
            if (app.state != AppState.NORMAL || !app.runsInBackground || app.pkg in recentlyUndone || app.pkg in userChosen) continue
            if (Protection.isProtected(app.pkg, e) || e.risk > Risk.MEDIUM) continue
            if (input.profile != null && input.profile.actionFor(e) != ProfileAction.KEEP) continue
            val kind = when {
                Allowed.SLEEP in e.allowed -> ActionKind.SLEEP
                Allowed.DISABLE in e.allowed -> ActionKind.DISABLE
                else -> continue
            }
            val breaks = e.breaks.takeIf { it.isNotBlank() }?.let { " If you turn it off: $it" }.orEmpty()
            out += Insight(
                id = "meta-bg:${app.pkg}",
                severity = Severity.SUGGESTION,
                title = "${e.label} is running in the background",
                body = "${e.description}$breaks".trim(),
                pkg = app.pkg,
                action = SuggestedAction(kind, app.pkg, if (kind == ActionKind.SLEEP) "Put to deep sleep" else "Turn off"),
            )
        }

        if (!input.bridgeConnected && input.wirelessDebuggingOff) {
            val why = if (input.wirelessTurnedOffSinceQ2i) "Wireless debugging was switched off since Q2I turned it on. " else ""
            out += Insight(
                id = "bridge",
                severity = Severity.INFO,
                title = "Wireless debugging is off",
                body = "${why}Q2I uses it to change system apps, so for now it only shows information. Turn it on to let " +
                    "Q2I make changes. Q2I doesn't switch it on by itself while you use the headset. Everything you already changed stays in place.",
                action = SuggestedAction(ActionKind.RECONNECT_BRIDGE, null, "Turn on"),
            )
        } else if (!input.bridgeConnected) {
            out += Insight(
                id = "bridge",
                severity = Severity.INFO,
                title = "Q2I can't make changes right now",
                body = "The connection Q2I uses to change system apps isn't available. After a restart Q2I " +
                    "reconnects by itself; if it doesn't, open Settings for help. Everything you already changed stays in place.",
                action = SuggestedAction(ActionKind.RECONNECT_BRIDGE, null, "Reconnect"),
            )
        }

        val cv = input.catalogVrosBuild
        val dv = input.deviceVrosBuild
        if (cv != null && dv != null && cv != dv) {
            out += Insight(
                id = "catalog-version",
                severity = Severity.INFO,
                title = "Catalog verified on Horizon OS v$cv, you're on v$dv",
                body = "Q2I's package list was checked on v$cv. Apps it doesn't know stay protected, so nothing unexpected is changed.",
            )
        }

        val summary = Summary(
            disabled = input.apps.count { it.state == AppState.DISABLED },
            sleeping = input.apps.count { it.state == AppState.SLEEPING },
            reclaimableBytes = input.apps.filter { it.pkg in uninstallSuggested }.sumOf { it.totalBytes },
            metaProcesses = input.metaProcesses,
        )
        val sorted = out.sortedWith(compareByDescending<Insight> { it.severity }.thenBy { it.id })
        return InsightReport(summary, sorted)
    }

    /** Days since last use, or since install if never used. Null if neither is known. */
    private fun idleDays(app: AppInfo, now: Instant): Long? {
        val since = app.lastUsed ?: app.installedAt ?: return null
        return Duration.between(since, now).toDays()
    }

    /** Packages the user woke or re-enabled in the last 7 days: don't nag about those. */
    private fun recentlyUndone(log: List<LogEntry>, now: Instant): Set<String> =
        log.asSequence()
            .filter { it.by == LogBy.user && it.ok && (it.kind == LogKind.wake || it.kind == LogKind.enable) }
            .filter { runCatching { Duration.between(Instant.parse(it.t), now).toDays() < 7 }.getOrDefault(false) }
            .mapNotNull { it.pkg }
            .toSet()

    companion object {
        const val UNINSTALL_MIN_BYTES = 500_000_000L
    }
}
