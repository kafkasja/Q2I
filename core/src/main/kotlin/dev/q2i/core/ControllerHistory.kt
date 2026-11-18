package dev.q2i.core

import java.io.File

/** One controller battery reading. [status] as `dumpsys OVRRemoteService` prints it ("Active", "Searching", …). */
data class ControllerReading(val epochS: Long, val side: String, val pct: Int, val status: String) {
    fun toCsv(): String = "$epochS,${side.filter { it.isLetter() }},$pct,${status.filter { it.isLetterOrDigit() || it == '_' }}"

    companion object {
        const val HEADER = "epochS,side,pct,status"

        fun fromCsv(line: String): ControllerReading? {
            val f = line.trim().split(",")
            if (f.size != 4) return null
            val t = f[0].toLongOrNull() ?: return null
            val pct = f[2].toIntOrNull()?.takeIf { it in 0..100 } ?: return null
            if (f[1].isEmpty()) return null
            return ControllerReading(t, f[1], pct, f[3])
        }
    }
}

/**
 * controllers.csv: a reading is stored only when a controller's level or status changed, or every
 * [keepAliveS] (so a flat line still has points). Compacted like battery.csv when it grows past [maxBytes].
 */
class ControllerLog(val file: File, private val keepAliveS: Long = 6 * 3600L, private val keepDays: Long = 35, private val maxBytes: Long = 120_000) {
    /** Appends the readings that are new; returns what was written. */
    @Synchronized
    fun record(readings: List<ControllerReading>): List<ControllerReading> {
        if (readings.isEmpty()) return emptyList()
        val all = readAll()
        val lastBySide = all.groupBy { it.side }.mapValues { it.value.last() }
        val fresh = readings.filter { r ->
            val last = lastBySide[r.side]
            last == null || last.pct != r.pct || last.status != r.status || r.epochS - last.epochS >= keepAliveS
        }.filter { r -> lastBySide[r.side]?.let { r.epochS > it.epochS } ?: true }
        if (fresh.isEmpty()) return emptyList()
        file.parentFile?.mkdirs()
        val text = fresh.joinToString("") { it.toCsv() + "\n" }
        if (!file.isFile || file.length() == 0L) file.writeText(ControllerReading.HEADER + "\n" + text) else file.appendText(text)
        if (file.length() > maxBytes) compact()
        return fresh
    }

    @Synchronized
    fun readSince(epochS: Long): List<ControllerReading> = readAll().filter { it.epochS >= epochS }

    private fun readAll(): List<ControllerReading> =
        if (!file.isFile) emptyList() else file.readLines().mapNotNull(ControllerReading::fromCsv).sortedBy { it.epochS }

    private fun compact() {
        val all = readAll()
        val newest = all.lastOrNull()?.epochS ?: 0
        var kept = all.filter { it.epochS >= newest - keepDays * 86_400 }.map { it.toCsv() }
        var size = kept.sumOf { it.length + 1L }
        var drop = 0
        while (size > maxBytes * 3 / 4 && drop < kept.size) size -= kept[drop++].length + 1L
        kept = kept.drop(drop)
        writeAtomically(file.absoluteFile.parentFile ?: File("."), file, (listOf(ControllerReading.HEADER) + kept).joinToString("\n", postfix = "\n"))
    }
}

enum class ControllerAlertKind { LOW, DRAINED_WHILE_STORED }

data class ControllerAlert(val kind: ControllerAlertKind, val side: String, val pct: Int, val lostPct: Int = 0, val overS: Long = 0)

object ControllerAnalyzer {
    const val LOW_PCT = 20
    const val STORED_DRAIN_PCT = 10
    const val MIN_STORED_S = 12 * 3600L
    /** Less app use than this between two readings counts as "stored". */
    private const val MAX_USE_S = 30 * 60L

    /** Readings from a `dumpsys OVRRemoteService` parse, stamped [epochS]. */
    fun readings(controllers: List<ControllerBattery>, epochS: Long): List<ControllerReading> =
        controllers.map { ControllerReading(epochS, it.side, it.pct, it.status) }

    /**
     * LOW: the newest reading of a side is under [LOW_PCT]. DRAINED_WHILE_STORED: between two readings at least
     * [MIN_STORED_S] apart in the last [windowS], the level fell by [STORED_DRAIN_PCT] or more while apps were used
     * for under 30 minutes ([activity] null = unknown use: then the gap alone counts). Newest finding per side.
     */
    fun alerts(readings: List<ControllerReading>, activity: List<TimeRange>?, nowEpochS: Long, windowS: Long = 7 * 86_400L): List<ControllerAlert> {
        val out = mutableListOf<ControllerAlert>()
        for ((side, list) in readings.filter { it.epochS >= nowEpochS - windowS }.sortedBy { it.epochS }.groupBy { it.side }) {
            val latest = list.last()
            if (latest.pct < LOW_PCT) out += ControllerAlert(ControllerAlertKind.LOW, side, latest.pct)
            val drained = list.zipWithNext().lastOrNull { (a, b) ->
                val gap = b.epochS - a.epochS
                val used = activity?.sumOf { maxOf(0L, minOf(b.epochS, it.toEpochS) - maxOf(a.epochS, it.fromEpochS)) } ?: 0L
                gap >= MIN_STORED_S && a.pct - b.pct >= STORED_DRAIN_PCT && used < MAX_USE_S
            }
            if (drained != null) {
                val (a, b) = drained
                out += ControllerAlert(ControllerAlertKind.DRAINED_WHILE_STORED, side, b.pct, a.pct - b.pct, b.epochS - a.epochS)
            }
        }
        return out.sortedBy { it.side }
    }

    fun text(a: ControllerAlert): Pair<String, String> {
        val name = "${a.side.replaceFirstChar { it.uppercase() }} controller"
        return when (a.kind) {
            ControllerAlertKind.LOW -> "$name battery is at ${a.pct} %" to
                "Replace or charge its AA battery soon. Q2I last saw this level when the controller was connected."
            ControllerAlertKind.DRAINED_WHILE_STORED -> {
                val days = a.overS / 86_400.0
                val span = if (days >= 1.5) "${Math.round(days)} days" else StandbyAnalyzer.hoursText(a.overS)
                "$name lost ${a.lostPct} % in $span while unused" to
                    "Controllers keep searching for the headset while it's put away. Take the battery out for long breaks, or check for a stuck button."
            }
        }
    }
}
