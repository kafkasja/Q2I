package dev.q2i.core

import java.time.Instant

/** The exportable plain-text health report. */
object HealthReport {
    fun text(snapshot: DiagnosticsSnapshot, cards: List<OptimizationCard>, label: (String) -> String, now: Instant): String {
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
