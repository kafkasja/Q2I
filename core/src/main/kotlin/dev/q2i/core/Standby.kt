package dev.q2i.core

import java.time.Instant
import java.time.ZoneId

/**
 * Screen power transitions from UsageStats (SCREEN_INTERACTIVE = awake, SCREEN_NON_INTERACTIVE = asleep,
 * DEVICE_SHUTDOWN / DEVICE_STARTUP). On Quest "interactive" means the headset is awake, also while it lies off
 * your face waiting for Auto sleep.
 */
enum class PowerEventType { AWAKE, ASLEEP, SHUTDOWN, STARTUP }

data class PowerEvent(val epochS: Long, val type: PowerEventType)

/** One time the headset woke up by itself inside a standby stretch (no app was opened while it was awake). */
data class StandbyWake(val atEpochS: Long, val awakeS: Long, val atNight: Boolean)

enum class StandbyFinding { HIGH_SLEEP_DRAIN, AWAKE_LONG, WOKE_UP }

/**
 * A stretch of at least [StandbyAnalyzer.MIN_STANDBY_S] on battery with no app in use (the headset lay in a bag or
 * on a shelf). Rates are % of the battery per hour; null when there was too little time in that state to measure.
 */
data class StandbyReport(
    val fromEpochS: Long,
    val toEpochS: Long,
    val startLevel: Int,
    val endLevel: Int,
    val asleepS: Long,
    val awakeS: Long,
    val offS: Long,
    val asleepPctPerHour: Double?,
    val awakePctPerHour: Double?,
    /** Awake spans inside the stretch, for the timeline (clipped to it). */
    val awakeSpans: List<TimeRange>,
    val wakes: List<StandbyWake>,
    val findings: Set<StandbyFinding>,
    /** False without the screen on/off history (usage access missing): only the total is known. */
    val splitKnown: Boolean,
    /** The stretch ends with the newest sample (still on battery and unused right now). */
    val ongoing: Boolean,
) {
    val hours: Double get() = (toEpochS - fromEpochS) / 3600.0
    val lostPct: Int get() = (startLevel - endLevel).coerceAtLeast(0)
    val totalPctPerHour: Double? get() = if (hours > 0) lostPct / hours else null

    /** Worth a warning: something abnormal happened and it cost a noticeable part of the battery. */
    val abnormal: Boolean get() = findings.isNotEmpty() && lostPct >= StandbyAnalyzer.MIN_ABNORMAL_LOSS_PCT
}

/**
 * Explains drain while the headset was put away. Inputs it needs are already collected for free: battery.csv
 * (every 15 minutes), UsageStats foreground intervals and the screen on/off events. Nothing extra is sampled.
 */
object StandbyAnalyzer {
    const val MIN_STANDBY_S = 3 * 3600L
    const val LOOKBACK_S = 36 * 3600L
    /** Asleep the Quest 2 uses 10-16 mA (0.3-0.5 %/h, measured); above this something keeps waking it. */
    const val HIGH_SLEEP_PCT_PER_HOUR = 1.0
    const val AWAKE_LONG_S = 3600L
    const val MIN_ABNORMAL_LOSS_PCT = 5
    /** A wake shorter than this is a maintenance blip, not the headset turning on. */
    private const val MIN_WAKE_S = 60L
    /** A sleep rate needs this much purely-asleep time. */
    private const val MIN_ASLEEP_MEASURE_S = 2 * 3600L
    private const val MIN_AWAKE_MEASURE_S = 15 * 60L

    /**
     * The newest standby stretch that ended within [LOOKBACK_S] of [nowEpochS], or null. [activity] null = usage
     * access missing (then a whole unplugged run counts and nothing is said about wakes). [power] null = no screen
     * history (the split is estimated from the samples' idle flag only for the rate while asleep).
     */
    fun latest(
        samples: List<BatterySample>,
        activity: List<TimeRange>?,
        power: List<PowerEvent>?,
        capacityMah: Double,
        nowEpochS: Long,
        zone: ZoneId,
    ): StandbyReport? {
        val sorted = samples.sortedBy { it.epochS }.filter { it.epochS <= nowEpochS }
        if (sorted.size < 2) return null
        val runs = unpluggedRuns(sorted)
        val busy = activity?.let(::merge)
        for (run in runs.asReversed()) {
            if (run.last().epochS < nowEpochS - LOOKBACK_S) break
            val gap = idleGaps(run.first().epochS, run.last().epochS, busy).lastOrNull { it.toEpochS - it.fromEpochS >= MIN_STANDBY_S }
                ?: continue
            val inside = run.filter { it.epochS in gap.fromEpochS..gap.toEpochS }
            if (inside.size < 2 || inside.last().epochS - inside.first().epochS < MIN_STANDBY_S) continue
            return report(inside, power, capacityMah, ongoing = inside.last() == sorted.last(), zone = zone, activityKnown = activity != null)
        }
        return null
    }

    /** Consecutive unplugged samples; a plugged sample ends a run. Reboots stay inside (a wake in a bag can restart it). */
    private fun unpluggedRuns(sorted: List<BatterySample>): List<List<BatterySample>> {
        val out = mutableListOf<List<BatterySample>>()
        var cur = mutableListOf<BatterySample>()
        for (s in sorted) {
            val prev = cur.lastOrNull()
            // A rise in level means it charged in between (a plug-in the sampler didn't see).
            if (s.plugged || (prev != null && s.levelPct > prev.levelPct + 1)) {
                if (cur.size >= 2) out += cur
                cur = mutableListOf()
                if (!s.plugged) cur += s
            } else {
                cur += s
            }
        }
        if (cur.size >= 2) out += cur
        return out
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

    /** [from, to] minus the busy ranges. */
    private fun idleGaps(from: Long, to: Long, busy: List<TimeRange>?): List<TimeRange> {
        if (busy == null) return listOf(TimeRange(from, to))
        val out = mutableListOf<TimeRange>()
        var start = from
        for (b in busy) {
            if (b.toEpochS <= start) continue
            if (b.fromEpochS >= to) break
            if (b.fromEpochS > start) out += TimeRange(start, b.fromEpochS)
            start = maxOf(start, b.toEpochS)
        }
        if (start < to) out += TimeRange(start, to)
        return out
    }

    private enum class Power { AWAKE, ASLEEP, OFF }

    /** Awake / asleep / off ranges over [from, to] from the events (state before [from] from the last event before it). */
    internal fun states(events: List<PowerEvent>, from: Long, to: Long): List<Pair<TimeRange, PowerStateKind>> {
        val sorted = events.sortedBy { it.epochS }
        var state = sorted.lastOrNull { it.epochS <= from }?.let(::stateAfter) ?: Power.ASLEEP
        var at = from
        val out = mutableListOf<Pair<TimeRange, PowerStateKind>>()
        for (e in sorted.filter { it.epochS in (from + 1)..to }) {
            val next = stateAfter(e)
            if (next == state) continue
            if (e.epochS > at) out += TimeRange(at, e.epochS) to state.kind()
            state = next
            at = e.epochS
        }
        if (to > at) out += TimeRange(at, to) to state.kind()
        return out
    }

    private fun stateAfter(e: PowerEvent) = when (e.type) {
        PowerEventType.AWAKE, PowerEventType.STARTUP -> Power.AWAKE
        PowerEventType.ASLEEP -> Power.ASLEEP
        PowerEventType.SHUTDOWN -> Power.OFF
    }

    private fun Power.kind() = when (this) {
        Power.AWAKE -> PowerStateKind.AWAKE
        Power.ASLEEP -> PowerStateKind.ASLEEP
        Power.OFF -> PowerStateKind.OFF
    }

    private fun report(
        inside: List<BatterySample>,
        power: List<PowerEvent>?,
        capacityMah: Double,
        ongoing: Boolean,
        zone: ZoneId,
        activityKnown: Boolean,
    ): StandbyReport {
        val from = inside.first().epochS
        val to = inside.last().epochS
        val states = power?.let { states(it, from, to) }
        fun total(kind: PowerStateKind) = states.orEmpty().filter { it.second == kind }.sumOf { it.first.toEpochS - it.first.fromEpochS }
        val awakeSpans = states.orEmpty().filter { it.second == PowerStateKind.AWAKE }.map { it.first }
        val awakeS = total(PowerStateKind.AWAKE)
        val offS = total(PowerStateKind.OFF)
        val asleepS = if (states == null) to - from else total(PowerStateKind.ASLEEP)

        // Drain per state: the rate while asleep comes from battery segments with no awake time at all; whatever the
        // stretch used beyond that is put on the awake time (awake drains about 30 times faster).
        val segments = DrainAnalyzer.segments(inside, capacityMah, null)
        fun awakeIn(seg: DrainSegment) = awakeSpans.sumOf { maxOf(0L, minOf(seg.toEpochS, it.toEpochS) - maxOf(seg.fromEpochS, it.fromEpochS)) }
        val pureAsleep = segments.filter { seg ->
            if (states != null) awakeIn(seg) == 0L
            else inside.firstOrNull { it.epochS == seg.fromEpochS }?.deviceIdle == true && inside.firstOrNull { it.epochS == seg.toEpochS }?.deviceIdle == true
        }
        val asleepMeasureS = pureAsleep.sumOf { it.toEpochS - it.fromEpochS }
        val asleepRate = if (asleepMeasureS >= MIN_ASLEEP_MEASURE_S && capacityMah > 0) {
            pureAsleep.sumOf { it.usedMah } / capacityMah * 100 / (asleepMeasureS / 3600.0)
        } else null
        val awakeRate = if (states != null && asleepRate != null && awakeS >= MIN_AWAKE_MEASURE_S && capacityMah > 0) {
            val usedPct = segments.sumOf { it.usedMah } / capacityMah * 100
            val segHours = segments.sumOf { it.toEpochS - it.fromEpochS } / 3600.0
            val segAwakeHours = segments.sumOf { awakeIn(it) } / 3600.0
            if (segAwakeHours > 0) ((usedPct - asleepRate * (segHours - segAwakeHours)) / segAwakeHours).coerceAtLeast(0.0) else null
        } else null

        // Wakes: an awake span that starts after the stretch began (the first span may be the Auto sleep countdown
        // after the headset was taken off). Only meaningful when app use is known (the stretch has none by design).
        val wakes = if (activityKnown && states != null) {
            awakeSpans.filter { it.fromEpochS > from && it.toEpochS - it.fromEpochS >= MIN_WAKE_S }.map {
                val hour = Instant.ofEpochSecond(it.fromEpochS).atZone(zone).hour
                StandbyWake(it.fromEpochS, it.toEpochS - it.fromEpochS, hour < 7)
            }
        } else emptyList()

        val findings = buildSet {
            if (asleepRate != null && asleepRate > HIGH_SLEEP_PCT_PER_HOUR) add(StandbyFinding.HIGH_SLEEP_DRAIN)
            if (awakeS >= AWAKE_LONG_S) add(StandbyFinding.AWAKE_LONG)
            if (wakes.isNotEmpty()) add(StandbyFinding.WOKE_UP)
        }
        return StandbyReport(
            fromEpochS = from, toEpochS = to,
            startLevel = inside.first().levelPct, endLevel = inside.last().levelPct,
            asleepS = asleepS, awakeS = awakeS, offS = offS,
            asleepPctPerHour = asleepRate, awakePctPerHour = awakeRate,
            awakeSpans = awakeSpans, wakes = wakes, findings = findings,
            splitKnown = states != null, ongoing = ongoing,
        )
    }

    /** One plain sentence for the card and the Overview. */
    fun headline(r: StandbyReport): String {
        val lost = "Lost ${r.lostPct} % in ${hoursText(r.toEpochS - r.fromEpochS)} while put away"
        return when {
            StandbyFinding.WOKE_UP in r.findings ->
                "$lost: it woke up by itself ${times(r.wakes.size)}" + (if (r.awakeS >= 600) " and stayed awake ${hoursText(r.awakeS)}" else "")
            StandbyFinding.AWAKE_LONG in r.findings -> "$lost: it stayed awake off your face for ${hoursText(r.awakeS)}"
            StandbyFinding.HIGH_SLEEP_DRAIN in r.findings -> "$lost: it drains faster than normal while asleep"
            else -> "$lost. That is normal."
        }
    }

    /** What the user can do, most useful first. Q2I can't change these settings itself (Meta keeps them). */
    fun advice(r: StandbyReport, autoSleepMs: Long?): List<String> = buildList {
        if (StandbyFinding.AWAKE_LONG in r.findings || StandbyFinding.WOKE_UP in r.findings) {
            if (autoSleepMs == null || autoSleepMs > 15 * 60_000L) {
                add("Set Auto sleep to 15 minutes or less (Settings > System > Power). Awake off your face uses about 30 times more battery than asleep.")
            }
        }
        if (StandbyFinding.WOKE_UP in r.findings) {
            add("Turn off Auto Wake (Settings > System > Power) so a bump or the strap touching the sensor doesn't wake it in a bag.")
            add("For travel or a long break, hold the power button and choose Power off.")
        }
        if (StandbyFinding.HIGH_SLEEP_DRAIN in r.findings) {
            add("Something keeps the headset busy while asleep. Check Working in the background below and put those apps into deep sleep.")
        }
    }

    fun hoursText(seconds: Long): String {
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        return when {
            h == 0L -> "$m min"
            m == 0L -> "$h h"
            else -> "$h h $m min"
        }
    }

    private fun times(n: Int) = if (n == 1) "once" else "$n times"
}

enum class PowerStateKind { AWAKE, ASLEEP, OFF }
