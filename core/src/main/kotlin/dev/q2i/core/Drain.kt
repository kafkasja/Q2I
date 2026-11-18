package dev.q2i.core

import java.io.File
import java.time.Duration

enum class SampleReason { PERIODIC, LEVEL_CHANGE, PLUG_CHANGE, BOOT, APP_START }

/** One battery sample. All nullable values are "unknown" (a 0 read is stored as null). */
data class BatterySample(
    val epochS: Long,
    val elapsedS: Long,
    val bootCount: Int?,
    val levelPct: Int,
    val chargeCounterUah: Long?,
    val currentUa: Long?,
    val voltageMv: Int?,
    val tempDeciC: Int?,
    val plugged: Boolean,
    val deviceIdle: Boolean,
    val reason: SampleReason,
) {
    /** The same sample with 0 reads (transient failures) turned into "unknown". */
    fun normalized(): BatterySample = copy(
        chargeCounterUah = chargeCounterUah?.takeIf { it > 0 },
        currentUa = currentUa?.takeIf { it != 0L },
    )

    fun toCsv(): String = listOf(
        epochS, elapsedS, bootCount, levelPct, chargeCounterUah, currentUa, voltageMv, tempDeciC,
        if (plugged) 1 else 0, if (deviceIdle) 1 else 0, reason.name,
    ).joinToString(",") { it?.toString() ?: "" }

    companion object {
        const val HEADER = "epochS,elapsedS,boot,level,ccUah,curUa,mV,dC,plugged,idle,reason"

        /** Null for the header, blank or malformed lines. */
        fun fromCsv(line: String): BatterySample? {
            val f = line.trim().split(",")
            if (f.size != 11) return null
            fun opt(s: String): Long? = if (s.isEmpty()) null else s.toLongOrNull()
            return BatterySample(
                epochS = f[0].toLongOrNull() ?: return null,
                elapsedS = f[1].toLongOrNull() ?: return null,
                bootCount = if (f[2].isEmpty()) null else f[2].toIntOrNull() ?: return null,
                levelPct = f[3].toIntOrNull()?.takeIf { it in 0..100 } ?: return null,
                chargeCounterUah = opt(f[4])?.takeIf { it > 0 },
                currentUa = opt(f[5])?.takeIf { it != 0L },
                voltageMv = opt(f[6])?.toInt(),
                tempDeciC = opt(f[7])?.toInt(),
                plugged = when (f[8]) { "1" -> true; "0" -> false; else -> return null },
                deviceIdle = when (f[9]) { "1" -> true; "0" -> false; else -> return null },
                reason = SampleReason.entries.firstOrNull { it.name == f[10] } ?: return null,
            ).normalized()
        }
    }
}

/**
 * battery.csv: append-only, compacted when it grows past [maxBytes] to the last [keepDays] days (counted back
 * from the newest sample). If that is still more than 3/4 of [maxBytes], the oldest lines are dropped too, so a
 * full file is not rewritten on every append.
 */
class SampleLog(val file: File, private val keepDays: Long = 35, private val maxBytes: Long = 400_000) {
    @Synchronized
    fun append(sample: BatterySample) {
        file.parentFile?.mkdirs()
        val line = sample.normalized().toCsv() + "\n"
        if (!file.isFile || file.length() == 0L) file.writeText(BatterySample.HEADER + "\n" + line)
        else file.appendText(line)
        if (file.length() > maxBytes) compact()
    }

    /** Samples at or after [epochS], sorted by time; malformed lines are skipped. */
    @Synchronized
    fun readSince(epochS: Long): List<BatterySample> = readAll().filter { it.epochS >= epochS }

    @Synchronized
    fun last(): BatterySample? = readAll().lastOrNull()

    private fun readAll(): List<BatterySample> {
        if (!file.isFile) return emptyList()
        return file.readLines().mapNotNull { BatterySample.fromCsv(it) }.sortedBy { it.epochS }
    }

    private fun compact() {
        val all = readAll()
        val newest = all.lastOrNull()?.epochS ?: 0
        var kept = all.filter { it.epochS >= newest - keepDays * 86_400 }.map { it.toCsv() }
        val budget = maxBytes * 3 / 4
        var size = kept.sumOf { it.length + 1L }
        var drop = 0
        while (size > budget && drop < kept.size) size -= kept[drop++].length + 1L
        kept = kept.drop(drop)
        val dir = file.absoluteFile.parentFile ?: File(".")
        writeAtomically(dir, file, (listOf(BatterySample.HEADER) + kept).joinToString("\n", postfix = "\n"))
    }
}

data class TimeRange(val fromEpochS: Long, val toEpochS: Long)

enum class SegmentKind { IDLE, IN_USE, MIXED, UNKNOWN }

data class DrainSegment(val fromEpochS: Long, val toEpochS: Long, val usedMah: Double, val kind: SegmentKind) {
    val hours: Double get() = (toEpochS - fromEpochS) / 3600.0
}

data class DrainRate(val pctPerHour: Double, val hours: Double)

data class DrainSummary(val overall: DrainRate?, val idle: DrainRate?, val inUse: DrainRate?)

object DrainAnalyzer {
    const val MIN_SEGMENT_S = 300L
    const val MAX_SEGMENT_S = 86_400L
    const val MIN_MEASURE_HOURS = 6.0
    private const val MIN_LEVEL_SEGMENT_S = 3_600L

    private sealed interface PairResult {
        data class Valid(val segment: DrainSegment) : PairResult
        data object TooShort : PairResult
        data object Invalid : PairResult
    }

    /**
     * Pairs samples into discharge segments. A pair is dropped when either sample is plugged, the boot count
     * differs or elapsed time went backwards (reboot), the gap is longer than [MAX_SEGMENT_S], the charge counter
     * rose (charged in between), or (level fallback only) the level rose. When the gap is too short
     * (< [MIN_SEGMENT_S], or < 1 h for the level fallback) the earlier sample stays the start of the segment and
     * is paired with the next one, so frequent samples still count.
     * [activity] = foreground intervals of apps other than Horizon Home; null = usage access missing → UNKNOWN.
     */
    fun segments(samples: List<BatterySample>, capacityMah: Double, activity: List<TimeRange>?): List<DrainSegment> {
        val sorted = samples.sortedBy { it.epochS }
        val merged = activity?.let(::merge)
        val out = mutableListOf<DrainSegment>()
        var anchor = sorted.firstOrNull() ?: return emptyList()
        for (s in sorted.drop(1)) {
            when (val p = pair(anchor, s, capacityMah, merged)) {
                is PairResult.Valid -> { out += p.segment; anchor = s }
                PairResult.TooShort -> Unit
                PairResult.Invalid -> anchor = s
            }
        }
        return out
    }

    private fun pair(a: BatterySample, b: BatterySample, capacityMah: Double, activity: List<TimeRange>?): PairResult {
        if (a.plugged || b.plugged) return PairResult.Invalid
        if (a.bootCount != null && b.bootCount != null && a.bootCount != b.bootCount) return PairResult.Invalid
        if (b.elapsedS < a.elapsedS) return PairResult.Invalid
        val gap = b.epochS - a.epochS
        if (gap > MAX_SEGMENT_S || gap < 0) return PairResult.Invalid
        val ccA = a.chargeCounterUah
        val ccB = b.chargeCounterUah
        val used: Double
        if (ccA != null && ccB != null) {
            if (ccB > ccA) return PairResult.Invalid
            if (gap < MIN_SEGMENT_S) return PairResult.TooShort
            used = (ccA - ccB) / 1000.0
        } else {
            if (b.levelPct > a.levelPct) return PairResult.Invalid
            if (gap < MIN_LEVEL_SEGMENT_S) return PairResult.TooShort
            used = (a.levelPct - b.levelPct) * capacityMah / 100.0
        }
        return PairResult.Valid(DrainSegment(a.epochS, b.epochS, used, classify(a.epochS, b.epochS, activity)))
    }

    private fun merge(ranges: List<TimeRange>): List<TimeRange> {
        val out = mutableListOf<TimeRange>()
        for (r in ranges.filter { it.toEpochS > it.fromEpochS }.sortedBy { it.fromEpochS }) {
            val last = out.lastOrNull()
            if (last != null && r.fromEpochS <= last.toEpochS) out[out.lastIndex] = last.copy(toEpochS = maxOf(last.toEpochS, r.toEpochS))
            else out += r
        }
        return out
    }

    private fun classify(from: Long, to: Long, activity: List<TimeRange>?): SegmentKind {
        if (activity == null) return SegmentKind.UNKNOWN
        val len = (to - from).toDouble()
        if (len <= 0) return SegmentKind.UNKNOWN
        val overlap = activity.sumOf { maxOf(0L, minOf(to, it.toEpochS) - maxOf(from, it.fromEpochS)) }
        val share = overlap / len
        return when {
            overlap == 0L -> SegmentKind.IDLE
            share >= 0.8 -> SegmentKind.IN_USE
            else -> SegmentKind.MIXED
        }
    }

    /** Duration-weighted: Σ usedMah / capacity / Σ hours × 100, per kind, over segments inside [fromEpochS, toEpochS]. */
    fun summarize(segments: List<DrainSegment>, capacityMah: Double, fromEpochS: Long, toEpochS: Long): DrainSummary {
        val inside = segments.filter { it.fromEpochS >= fromEpochS && it.toEpochS <= toEpochS }
        fun rate(list: List<DrainSegment>): DrainRate? {
            val hours = list.sumOf { it.hours }
            if (hours <= 0 || capacityMah <= 0) return null
            return DrainRate(list.sumOf { it.usedMah } / capacityMah / hours * 100, hours)
        }
        return DrainSummary(
            overall = rate(inside),
            idle = rate(inside.filter { it.kind == SegmentKind.IDLE }),
            inUse = rate(inside.filter { it.kind == SegmentKind.IN_USE }),
        )
    }

    /** Null when the rate is ≤ 0.05 %/h or unknown; capped at 14 days. */
    fun timeLeft(levelPct: Int, pctPerHour: Double?): Duration? {
        if (pctPerHour == null || pctPerHour <= 0.05 || levelPct <= 0) return null
        val seconds = (levelPct / pctPerHour * 3600).toLong()
        return Duration.ofSeconds(minOf(seconds, Duration.ofDays(14).seconds))
    }

    /**
     * An immediate "time left" on battery from the current draw, before there is history: what is left in the
     * battery (the charge counter, else [capacityMah] × level) ÷ the average draw in mA. Null when the draw is under
     * 1 mA or unknown, or the level is 0; capped at 14 days.
     */
    fun quickTimeLeft(levelPct: Int, chargeCounterUah: Long?, capacityMah: Double, drainMa: Double?): Duration? {
        if (drainMa == null || drainMa < 1.0 || levelPct <= 0) return null
        val leftMah = chargeCounterUah?.takeIf { it > 0 }?.let { it / 1000.0 } ?: (capacityMah * levelPct.coerceAtMost(100) / 100.0)
        if (leftMah <= 0) return null
        val seconds = (leftMah / drainMa * 3600).toLong()
        return Duration.ofSeconds(minOf(seconds, Duration.ofDays(14).seconds))
    }

    /**
     * How long until full while plugged in. [Duration.ZERO] at 100 %. Otherwise from the charging current
     * ([chargingMa], at least 10 mA): [capacityMah] × the missing percent ÷ current; else from a measured charge
     * rate in %/h ([pctPerHour], above 0.05). Null when neither is known; capped at 2 days.
     */
    fun chargeTimeLeft(levelPct: Int, capacityMah: Double, chargingMa: Double?, pctPerHour: Double? = null): Duration? {
        if (levelPct >= 100) return Duration.ZERO
        val missingPct = (100 - levelPct.coerceAtLeast(0)).toDouble()
        val hours = when {
            chargingMa != null && chargingMa >= 10.0 && capacityMah > 0 -> capacityMah * missingPct / 100.0 / chargingMa
            pctPerHour != null && pctPerHour > 0.05 -> missingPct / pctPerHour
            else -> return null
        }
        return Duration.ofSeconds(minOf((hours * 3600).toLong(), Duration.ofDays(2).seconds))
    }

    /**
     * The charge rate in %/h of the plug-in still going on: the newest unbroken run of plugged samples (same boot),
     * at least 20 minutes long and with the level rising. Null otherwise.
     */
    fun chargeRate(samples: List<BatterySample>): Double? {
        val sorted = samples.sortedBy { it.epochS }
        val last = sorted.lastOrNull()?.takeIf { it.plugged } ?: return null
        var first = last
        for (s in sorted.asReversed().drop(1)) {
            if (!s.plugged || s.bootCount != last.bootCount) break
            first = s
        }
        val hours = (last.epochS - first.epochS) / 3600.0
        val gained = last.levelPct - first.levelPct
        if (hours < 1.0 / 3 || gained <= 0) return null
        return gained / hours
    }

    /** Capacity for rate maths: learned capacity, else counter/level estimate, else 90 % of design, else 3000. */
    fun capacityMah(learnedMah: Int?, now: BatteryNow?, designMah: Int?): Double {
        if (learnedMah != null && learnedMah > 0) return learnedMah.toDouble()
        val cc = now?.chargeCounterUah
        if (cc != null && cc > 0 && now.levelPct in 5..100) return cc / 1000.0 / now.levelPct * 100
        if (designMah != null && designMah > 0) return designMah * 0.9
        return 3000.0
    }
}
