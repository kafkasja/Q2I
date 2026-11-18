package dev.q2i.core

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The newer health reports for the export. Each part is null (or empty) when it wasn't read; the section then says
 * "Not available". Nothing here carries a network name, address, serial number or account.
 */
data class ReportExtras(
    val standby: StandbyReport? = null,
    /** Controller readings, oldest first. */
    val controllerHistory: List<ControllerReading> = emptyList(),
    val controllerAlerts: List<ControllerAlert> = emptyList(),
    /** Newest first. */
    val sessions: List<SessionReport> = emptyList(),
    val wifi: WifiReport? = null,
    val updates: UpdatesConfig? = null,
    /** `ro.vros.build.version`, for "Horizon OS v2.10". */
    val vros: Int? = null,
    /** The version "Update when Q2I supports it" would let through. */
    val supportedTarget: Int? = null,
    val quiet: QuietConfig? = null,
    val zone: ZoneId = ZoneId.of("UTC"),
)

/** The exportable plain-text health report. */
object HealthReport {
    const val MAX_SESSIONS = 5
    private val timeFormat = DateTimeFormatter.ofPattern("d MMM HH:mm", java.util.Locale.US)

    fun text(
        snapshot: DiagnosticsSnapshot,
        cards: List<OptimizationCard>,
        label: (String) -> String,
        now: Instant,
        extras: ReportExtras = ReportExtras(),
    ): String {
        val out = StringBuilder()
        fun section(title: String, lines: List<String>) {
            out.append(title).append('\n')
            if (lines.isEmpty()) out.append("  Not available\n")
            lines.forEach { out.append("  ").append(it).append('\n') }
            out.append('\n')
        }

        out.append("Q2I health report\n").append(now.toString()).append("\n\n")

        val b = snapshot.battery
        val c = snapshot.checkin
        val health = BatteryHealth(b?.cycleCount, c?.learnedMah, snapshot.designMah)
        val drain = snapshot.drain
        section(
            "Battery",
            listOfNotNull(
                b?.let { "Level: ${it.levelPct} %" + if (it.charging) " (charging)" else if (it.plugged) " (plugged in)" else "" },
                b?.currentUa?.let { "Current: ${kotlin.math.abs(it) / 1000} mA" },
                b?.tempDeciC?.let { "Temperature: ${fmt(it / 10.0, 1)} °C" },
                health.cycleCount?.let { "Charge cycles: $it" },
                health.learnedMah?.let { l -> "Capacity: $l mAh" + (health.designMah?.let { " of $it mAh design" } ?: "") },
                health.healthPct?.let { "Battery health: $it %" },
                drain?.overall?.let { "Drain on battery: ${fmt(it.pctPerHour, 2)} %/h over ${fmt(it.hours, 1)} h" },
                drain?.idle?.let { "Drain while not in use: ${fmt(it.pctPerHour, 2)} %/h over ${fmt(it.hours, 1)} h" },
                b?.let { bat -> DrainAnalyzer.timeLeft(bat.levelPct, drain?.overall?.pctPerHour)?.let { "Time left at this rate: ${it.toHours()} h ${it.toMinutesPart()} min" } },
                c?.asleepShare?.let { "Asleep since last charge: ${fmt0(it * 100)} % of ${fmt(c.batteryHours, 1)} h on battery" },
            ) + snapshot.controllers.orEmpty().map { "${it.side} controller: ${it.pct} % (${it.status.lowercase()})" },
        )

        val t = snapshot.thermal
        section(
            "Thermals",
            if (t == null) emptyList() else listOfNotNull(
                "Thermal status: ${thermalStatusText(t.status)}",
                t.max(SensorKind.CPU)?.let { "Processor: ${fmt(it, 1)} °C" },
                t.max(SensorKind.GPU)?.let { "Graphics: ${fmt(it, 1)} °C" },
                t.max(SensorKind.BATTERY)?.let { "Battery: ${fmt(it, 1)} °C" },
                t.frontPanel?.let { "Front panel: ${fmt(it, 1)} °C" },
            ),
        )

        section(
            "Memory",
            listOfNotNull(
                snapshot.memory?.let { "Free: ${gb(it.availableBytes)} of ${gb(it.totalBytes)} (${pressureText(it.pressure)})" },
                snapshot.meta?.let { "Meta apps running: ${it.active} (stock headset: about $STOCK_ACTIVE_META_PROCESSES), ${it.cached} more paused" },
            ),
        )

        section(
            "Background",
            snapshot.offenders.orEmpty().map { o ->
                val name = o.packages.firstOrNull()?.let(label) ?: "Unknown app"
                "$name: ${fmt0(o.cpuMinPerDay)} min working and ${fmt0(o.awakeMinPerDay)} min keeping the headset awake a day" +
                    (o.whyNot?.let { " - $it" } ?: "")
            } + listOfNotNull(c?.let { "Android and Meta system: ${fmt0(BackgroundRanker.systemShare(it) * 100)} % of all processor time" }),
        )

        val d = snapshot.disk
        section(
            "Storage",
            listOfNotNull(
                (snapshot.freeBytes ?: d?.dataFreeBytes)?.let { f -> "Free: ${formatBytes(f)}" + (d?.dataTotalBytes?.let { " of ${formatBytes(it)}" } ?: "") },
                d?.let { "Apps: ${formatBytes(it.appBytes)}, app data: ${formatBytes(it.appDataBytes)}, temporary files: ${formatBytes(it.appCacheBytes)}" },
                d?.let { "Photos: ${formatBytes(it.photosBytes)}, videos: ${formatBytes(it.videosBytes)}, other: ${formatBytes(it.otherBytes)}" },
                snapshot.leftovers?.takeIf { it.isNotEmpty() }?.let { l -> "Leftovers from removed apps: ${formatBytes(l.sumOf { it.bytes })}" },
            ),
        )

        section("While put away", standbyLines(extras.standby, snapshot.vrPower?.autoSleepMs))
        section("Controller batteries", controllerLines(extras.controllerHistory, extras.controllerAlerts, now))
        section("Recent game sessions", extras.sessions.take(MAX_SESSIONS).map { r ->
            val start = runCatching { Instant.parse(r.startedAt) }.getOrNull()
            val whenText = start?.let { timeFormat.format(it.atZone(extras.zone)) } ?: "Unknown time"
            "$whenText, ${label(r.pkg)}, ${StandbyAnalyzer.hoursText(r.durationS)}: ${r.summary()}"
        })
        section("Wi-Fi", wifiLines(extras.wifi))
        section("System updates", updateLines(extras.updates, extras.vros, extras.supportedTarget))
        section("Quiet mode", extras.quiet?.let { q ->
            listOfNotNull(
                if (q.enabled) "Do not disturb during games: on" else "Do not disturb during games: off",
                q.journal?.let { "Do not disturb is on right now for a game and is put back afterwards" },
            )
        }.orEmpty())

        section(
            "Optimizations",
            cards.map { card ->
                "${card.def.title}: ${statusText(card.status)} - ${card.headline}" + (card.effect?.let { " (${it.text})" } ?: "")
            },
        )

        section(
            "Sources",
            listOf("Battery, memory and free space: read by Q2I itself") + snapshot.sources.entries.sortedBy { it.key.ordinal }.map { (cmd, src) ->
                "${sourceTopic(cmd)}: " + when (src) {
                    SourceKind.APP -> "read by Q2I itself"
                    SourceKind.APP_DUMP -> "read directly by Q2I"
                    SourceKind.BRIDGE -> "read through the system connection"
                }
            },
        )
        return out.toString().trimEnd() + "\n"
    }

    private fun standbyLines(r: StandbyReport?, autoSleepMs: Long?): List<String> {
        if (r == null) return listOf("No time put away on battery in the last 36 hours")
        return listOfNotNull(
            StandbyAnalyzer.headline(r) + if (r.ongoing) " (still put away)" else "",
            if (r.splitKnown) {
                "Asleep ${StandbyAnalyzer.hoursText(r.asleepS)}, awake ${StandbyAnalyzer.hoursText(r.awakeS)}" +
                    (if (r.offS > 0) ", off ${StandbyAnalyzer.hoursText(r.offS)}" else "")
            } else null,
            r.asleepPctPerHour?.let { "Drain while asleep: ${fmt(it, 2)} %/h" },
            r.awakePctPerHour?.let { "Drain while awake off your face: ${fmt(it, 1)} %/h" },
            r.wakes.takeIf { it.isNotEmpty() }?.let { w -> "Woke up by itself: ${w.size} times (${w.count { it.atNight }} at night)" },
        ) + StandbyAnalyzer.advice(r, autoSleepMs).map { "Tip: $it" }
    }

    private fun controllerLines(history: List<ControllerReading>, alerts: List<ControllerAlert>, now: Instant): List<String> {
        val week = history.filter { it.epochS >= now.epochSecond - 7 * 86_400L }
        val perSide = week.groupBy { it.side }.toSortedMap().map { (side, list) ->
            val name = side.replaceFirstChar { it.uppercase() }
            val first = list.first()
            val last = list.last()
            val days = (now.epochSecond - first.epochS) / 86_400.0
            val span = if (days >= 1.5) "${Math.round(days)} days" else StandbyAnalyzer.hoursText(now.epochSecond - first.epochS)
            "$name controller: ${last.pct} % now, ${first.pct} % $span ago (${list.size} readings)"
        }
        return perSide + alerts.map { ControllerAnalyzer.text(it).first }
    }

    private fun wifiLines(w: WifiReport?): List<String> {
        if (w == null) return emptyList()
        return listOfNotNull(
            w.headline,
            w.band?.let { b -> "Band: ${WifiCheck.bandName(b)}" + (w.standardName?.let { ", $it" } ?: "") },
            w.now.rssiDbm?.let { "Signal: $it dBm" },
            w.now.linkMbps?.let { "Link speed: $it Mbps" },
            w.disconnects24h?.let { "Dropped while in use, last 24 hours: $it" },
        ) + w.advice.map { "Tip: $it" }
    }

    private fun updateLines(c: UpdatesConfig?, vros: Int?, target: Int?): List<String> {
        val version = SupportTimeline.versionName(vros)?.let { v ->
            "Installed: Horizon OS $v" + when (SupportTimeline.featureUpdatesLeft(vros)) {
                0 -> " (the last feature version)"
                1 -> " (one more feature update due)"
                null -> ""
                else -> " (${SupportTimeline.featureUpdatesLeft(vros)} more feature updates due)"
            }
        }
        if (c == null) return listOfNotNull(version)
        return listOfNotNull(
            version,
            "System updates: " + when (c.osMode) {
                OsUpdateMode.PAUSED -> "paused by Q2I" + (c.pausedSince?.let { UpdatePolicy.instant(it) }?.let { " since ${it.toString().take(10)}" } ?: "")
                OsUpdateMode.UPDATING -> if (c.untilNewBuild) "allowed until the next version is installed" else "allowed for now"
                OsUpdateMode.OFF -> "allowed (not paused)"
            },
            "Plan for Meta's last updates: " + when (c.plan) {
                UpdatePlan.STAY -> "stay on this version"
                UpdatePlan.WHEN_SUPPORTED -> "update when Q2I supports the next version" +
                    (SupportTimeline.versionName(target)?.let { " (ready for $it)" } ?: " (not ready yet)")
                UpdatePlan.ALWAYS -> "update as usual"
                null -> "not chosen"
            },
            "App updates: " + if (c.appUpdatesPaused) "paused by Q2I" else "automatic",
            "Meta's support: final feature version ${SupportTimeline.FINAL_FEATURE_VERSION} (${SupportTimeline.FINAL_FEATURE_ROLLOUT}), security fixes until ${SupportTimeline.SECURITY_FIXES_UNTIL}",
        )
    }

    private fun thermalStatusText(status: Int) = when (status) {
        0 -> "normal"
        1 -> "light"
        2 -> "moderate"
        3 -> "severe"
        4 -> "critical"
        5 -> "emergency"
        6 -> "shutdown"
        else -> "unknown"
    }

    private fun pressureText(p: MemoryPressure) = when (p) {
        MemoryPressure.OK -> "fine"
        MemoryPressure.GETTING_LOW -> "getting low"
        MemoryPressure.LOW -> "low"
    }

    private fun statusText(s: OptStatus) = when (s) {
        OptStatus.AVAILABLE -> "recommended"
        OptStatus.APPLIED -> "done"
        OptStatus.MEASURING -> "done, measuring"
        OptStatus.NOT_NEEDED -> "already fine"
        OptStatus.NEEDS_BRIDGE -> "needs the system connection"
        OptStatus.NEEDS_PERMISSION -> "needs file access"
        OptStatus.UNKNOWN -> "unknown"
    }

    private fun sourceTopic(cmd: DiagCommand) = when (cmd) {
        DiagCommand.BATTERYSTATS -> "Battery history and background use"
        DiagCommand.THERMAL -> "Temperatures"
        DiagCommand.VRPOWER -> "Auto sleep"
        DiagCommand.LRU -> "Running apps"
        DiagCommand.CONTROLLERS -> "Controllers"
        DiagCommand.DISKSTATS -> "Storage breakdown"
        DiagCommand.IDLE_WHITELIST -> "Apps that stay awake"
        DiagCommand.RC_PROPS -> "Headset settings set by other tools"
        DiagCommand.ANDROID_FOLDERS -> "App folders"
        DiagCommand.WIFI_EVENTS -> "Wi-Fi connection history"
    }
}
