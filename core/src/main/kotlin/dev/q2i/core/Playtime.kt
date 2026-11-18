package dev.q2i.core

import kotlinx.serialization.Serializable
import java.io.File
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

enum class PlayEventType { RESUMED, PAUSED, STOPPED, SCREEN_OFF, SCREEN_ON, SHUTDOWN }

/** One UsageStats event for play time ([pkg] and [className] are empty for screen and shutdown events). */
data class PlayEvent(val type: PlayEventType, val pkg: String, val className: String, val atMs: Long)

data class PlayInterval(val pkg: String, val fromMs: Long, val toMs: Long)

/** Play time from Android's app-switch events. Pure; everything in milliseconds since the epoch. */
object PlaytimeCalc {
    /** A single stretch longer than this means events were lost (the headset can't run that long on battery). */
    const val MAX_INTERVAL_MS = 8 * 3_600_000L

    /**
     * Time each app was in front: from its first resumed activity until none is resumed any more. The screen going off
     * (headset taken off) ends the stretch and the screen coming on resumes it, so time on the table never counts;
     * a shutdown ends everything. Apps for which [counts] is false are ignored. Still open at the end: up to [endMs].
     */
    fun intervals(events: List<PlayEvent>, endMs: Long, counts: (String) -> Boolean): List<PlayInterval> {
        class Open(val fromMs: Long, val classes: MutableSet<String>)
        val open = linkedMapOf<String, Open>()
        val suspended = linkedMapOf<String, MutableSet<String>>()
        val out = mutableListOf<PlayInterval>()
        fun close(pkg: String, from: Long, to: Long) {
            if (to > from) out += PlayInterval(pkg, from, minOf(to, from + MAX_INTERVAL_MS))
        }
        for (e in events.sortedBy { it.atMs }) {
            when (e.type) {
                PlayEventType.RESUMED -> {
                    if (!counts(e.pkg)) continue
                    val back = suspended.remove(e.pkg)
                    val o = open.getOrPut(e.pkg) { Open(e.atMs, back ?: mutableSetOf()) }
                    o.classes += e.className
                }
                PlayEventType.PAUSED, PlayEventType.STOPPED -> {
                    open[e.pkg]?.let { o ->
                        o.classes -= e.className
                        if (o.classes.isEmpty()) {
                            close(e.pkg, o.fromMs, e.atMs)
                            open.remove(e.pkg)
                        }
                    }
                    suspended[e.pkg]?.let { s ->
                        s -= e.className
                        if (s.isEmpty()) suspended.remove(e.pkg)
                    }
                }
                PlayEventType.SCREEN_OFF -> {
                    open.forEach { (pkg, o) ->
                        close(pkg, o.fromMs, e.atMs)
                        suspended[pkg] = o.classes
                    }
                    open.clear()
                }
                PlayEventType.SCREEN_ON -> {
                    suspended.forEach { (pkg, classes) -> if (pkg !in open) open[pkg] = Open(e.atMs, classes) }
                    suspended.clear()
                }
                PlayEventType.SHUTDOWN -> {
                    open.forEach { (pkg, o) -> close(pkg, o.fromMs, e.atMs) }
                    open.clear()
                    suspended.clear()
                }
            }
        }
        open.forEach { (pkg, o) -> close(pkg, o.fromMs, endMs) }
        return out.sortedBy { it.fromMs }
    }

    /** Seconds per local day and app; a stretch over midnight is split between the two days. */
    fun byDay(intervals: List<PlayInterval>, zone: ZoneId): Map<LocalDate, Map<String, Long>> {
        val out = sortedMapOf<LocalDate, MutableMap<String, Long>>()
        for (i in intervals) {
            var from = i.fromMs
            while (from < i.toMs) {
                val day = Instant.ofEpochMilli(from).atZone(zone).toLocalDate()
                val dayEnd = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                val to = minOf(i.toMs, dayEnd)
                out.getOrPut(day) { mutableMapOf() }.merge(i.pkg, to - from, Long::plus)
                from = to
            }
        }
        return out.mapValues { (_, m) -> m.mapValues { it.value / 1000 }.filterValues { it > 0 } }.filterValues { it.isNotEmpty() }
    }
}

/**
 * playtime.json: seconds per day (yyyy-MM-dd) and package. Android keeps detailed app-switch events only for about a
 * week, so Q2I saves the daily totals; history grows from the first time they were read.
 */
@Serializable
data class PlaytimeFile(
    val schema: Int = 1,
    val days: Map<String, Map<String, Long>> = emptyMap(),
    /** Names of the apps seen, so uninstalled games keep their name in the history. */
    val labels: Map<String, String> = emptyMap(),
    /** ISO-8601 instant of the last read. */
    val syncedAt: String? = null,
    /** Daily goal in minutes; null = off (the default). */
    val goalMinutes: Int? = null,
    /** The day (yyyy-MM-dd) the goal reminder was last shown, so it shows once per day. */
    val remindedOn: String? = null,
    /** Seconds per app of days older than the kept history, so the all-time total never shrinks. */
    val archived: Map<String, Long> = emptyMap(),
    /**
     * Seconds per app from before Q2I started counting, from the headset's own yearly app records (read once; null =
     * not read yet). An estimate: those records can include time with the headset off the head.
     */
    val before: Map<String, Long>? = null,
    /** First day (yyyy-MM-dd) the headset's records in [before] go back to. */
    val beforeFrom: String? = null,
) {
    fun day(d: LocalDate): Map<String, Long> = days[d.toString()].orEmpty()

    /** Seconds per app over everything: saved days, archived days and the estimate from before Q2I. */
    fun allTime(): Map<String, Long> {
        val out = archived.toMutableMap()
        days.values.forEach { m -> m.forEach { (p, s) -> out.merge(p, s, Long::plus) } }
        before.orEmpty().forEach { (p, s) -> out.merge(p, s, Long::plus) }
        return out.filterValues { it > 0 }
    }

    /** First saved day with play time (null = none yet). */
    fun historyFrom(): LocalDate? = days.filterValues { it.values.any { s -> s > 0 } }.keys.minOrNull()?.let(LocalDate::parse)

    /**
     * Sets [before] once: for each app, the time the headset's records show ([recordedS], all yearly records) minus the
     * time they show since Q2I's history starts ([recordedSinceS]) or, if larger, what Q2I counted itself. Never
     * negative; under a minute is dropped. Only apps in [counted].
     */
    fun withBefore(recordedS: Map<String, Long>, recordedSinceS: Map<String, Long>, counted: Set<String>, from: LocalDate?): PlaytimeFile {
        val mine = mutableMapOf<String, Long>()
        days.values.forEach { m -> m.forEach { (p, s) -> mine.merge(p, s, Long::plus) } }
        archived.forEach { (p, s) -> mine.merge(p, s, Long::plus) }
        val est = recordedS.filterKeys { it in counted }.mapValues { (p, s) ->
            s - maxOf(recordedSinceS[p] ?: 0L, mine[p] ?: 0L)
        }.filterValues { it >= 60 }
        return copy(before = est, beforeFrom = if (est.isEmpty()) null else from?.toString())
    }

    /**
     * Adds freshly computed days. A day keeps the larger value per app: the first day of a read window is cut off at its
     * start, and a day Android has already forgotten must never shrink. Keeps [keepDays] days.
     */
    fun merge(fresh: Map<LocalDate, Map<String, Long>>, labels: Map<String, String>, syncedAt: Instant, today: LocalDate, keepDays: Long = 400): PlaytimeFile {
        val out = days.mapValues { it.value.toMutableMap() }.toMutableMap()
        fresh.forEach { (d, m) ->
            val day = out.getOrPut(d.toString()) { mutableMapOf() }
            m.forEach { (pkg, s) -> day[pkg] = maxOf(day[pkg] ?: 0L, s) }
        }
        val oldest = today.minusDays(keepDays).toString()
        val archive = archived.toMutableMap()
        out.filterKeys { it < oldest }.values.forEach { m -> m.forEach { (p, s) -> archive.merge(p, s, Long::plus) } }
        return copy(
            days = out.filterKeys { it >= oldest }.filterValues { it.isNotEmpty() }.toSortedMap(),
            archived = archive,
            labels = this.labels + labels,
            syncedAt = syncedAt.toString(),
        )
    }
}

/** playtime.json next to the other state files. Not a safety file: a damaged one is set aside and history restarts. */
class PlaytimeStore(private val dir: File) {
    private val file = File(dir, "playtime.json")

    @Synchronized
    fun read(): PlaytimeFile = when (val s = readStored(file, PlaytimeFile.serializer())) {
        is Stored.Good -> s.value
        Stored.Missing -> PlaytimeFile()
        Stored.Damaged -> {
            file.renameTo(File(dir, "playtime.json.damaged-${System.currentTimeMillis()}"))
            PlaytimeFile()
        }
    }

    @Synchronized
    fun update(f: (PlaytimeFile) -> PlaytimeFile): PlaytimeFile {
        val next = f(read())
        writeStored(dir, file, Json.encodeToString(PlaytimeFile.serializer(), next), PlaytimeFile.serializer())
        return next
    }
}

data class DayPlay(val date: LocalDate, val byPkg: Map<String, Long>) {
    val totalS: Long get() = byPkg.values.sum()
}

data class WeekPlay(val start: LocalDate, val totalS: Long)

/** One game's totals for its options in the Library. */
data class GamePlay(val todayS: Long, val weekS: Long, val days14S: Long, val allS: Long, val beforeS: Long, val lastPlayed: LocalDate?)

data class PlaytimeReport(
    val today: LocalDate,
    val todayS: Long,
    /** Calendar week up to today, starting on the locale's first day. */
    val weekStart: LocalDate,
    val weekS: Long,
    /** The last 14 days, oldest first, today last. */
    val last14: List<DayPlay>,
    /** The last 4 calendar weeks, oldest first, this week last. */
    val weeks: List<WeekPlay>,
    /** Calendar month up to today. */
    val monthS: Long,
    /** Everything: Q2I's history, archived days and the estimate from before Q2I ([beforeS]). */
    val allS: Long,
    val beforeS: Long,
    /** First day the headset's own records go back to (null = no estimate). */
    val beforeFrom: LocalDate?,
    /** Days with any play time in Q2I's history. */
    val daysPlayed: Int,
    /** The day with the most play time in Q2I's history (null = none). */
    val bestDay: DayPlay?,
    /** Apps by time, most first: this calendar week, the last 14 days, the last 30 days, and all time. */
    val topWeek: List<Pair<String, Long>>,
    val top14: List<Pair<String, Long>>,
    val top30: List<Pair<String, Long>>,
    val topAll: List<Pair<String, Long>>,
    /** Seconds per app from before Q2I (part of [topAll]). */
    val beforeByPkg: Map<String, Long>,
    /** First day with saved play time (null = none yet). */
    val historyFrom: LocalDate?,
) {
    val last7: List<DayPlay> get() = last14.takeLast(7)
    val avg7S: Long get() = last7.sumOf { it.totalS } / 7
    val days14S: Long get() = last14.sumOf { it.totalS }
    val avg14S: Long get() = days14S / 14
}

object Playtime {
    fun report(file: PlaytimeFile, today: LocalDate, firstDayOfWeek: DayOfWeek): PlaytimeReport {
        val weekStart = today.with(TemporalAdjusters.previousOrSame(firstDayOfWeek))
        fun range(from: LocalDate, to: LocalDate): Map<String, Long> {
            val out = mutableMapOf<String, Long>()
            var d = from
            while (!d.isAfter(to)) {
                file.day(d).forEach { (p, s) -> out.merge(p, s, Long::plus) }
                d = d.plusDays(1)
            }
            return out
        }
        fun ranked(m: Map<String, Long>) = m.filterValues { it > 0 }.toList().sortedWith(compareByDescending<Pair<String, Long>> { it.second }.thenBy { it.first })
        val all = file.allTime()
        val week = range(weekStart, today)
        val saved = file.days.map { (d, m) -> DayPlay(LocalDate.parse(d), m) }.filter { it.totalS > 0 }
        return PlaytimeReport(
            today = today,
            todayS = file.day(today).values.sum(),
            weekStart = weekStart,
            weekS = week.values.sum(),
            last14 = (13 downTo 0).map { today.minusDays(it.toLong()) }.map { DayPlay(it, file.day(it)) },
            weeks = (3 downTo 0).map { weekStart.minusWeeks(it.toLong()) }.map { s ->
                WeekPlay(s, range(s, minOf(s.plusDays(6), today)).values.sum())
            },
            monthS = range(today.withDayOfMonth(1), today).values.sum(),
            allS = all.values.sum(),
            beforeS = file.before.orEmpty().values.sum(),
            beforeFrom = file.beforeFrom?.let { runCatching { LocalDate.parse(it) }.getOrNull() },
            daysPlayed = saved.size,
            bestDay = saved.maxWithOrNull(compareBy<DayPlay> { it.totalS }.thenBy { it.date }),
            topWeek = ranked(week),
            top14 = ranked(range(today.minusDays(13), today)),
            top30 = ranked(range(today.minusDays(29), today)),
            topAll = ranked(all),
            beforeByPkg = file.before.orEmpty(),
            historyFrom = file.historyFrom(),
        )
    }

    /** One game's totals: today, this calendar week, the last 14 days, all time, and the last day it was played. */
    fun forGame(file: PlaytimeFile, pkg: String, today: LocalDate, firstDayOfWeek: DayOfWeek): GamePlay {
        var d14 = 0L
        for (i in 0L..13L) d14 += file.day(today.minusDays(i))[pkg] ?: 0L
        return GamePlay(
            todayS = file.day(today)[pkg] ?: 0L,
            weekS = weekFor(file, pkg, today, firstDayOfWeek),
            days14S = d14,
            allS = file.allTime()[pkg] ?: 0L,
            beforeS = file.before.orEmpty()[pkg] ?: 0L,
            lastPlayed = file.days.filterValues { (it[pkg] ?: 0L) > 0 }.keys.maxOrNull()?.let(LocalDate::parse),
        )
    }

    /** Seconds [pkg] was played in the calendar week of [today]. */
    fun weekFor(file: PlaytimeFile, pkg: String, today: LocalDate, firstDayOfWeek: DayOfWeek): Long {
        val start = today.with(TemporalAdjusters.previousOrSame(firstDayOfWeek))
        var d = start
        var s = 0L
        while (!d.isAfter(today)) {
            s += file.day(d)[pkg] ?: 0L
            d = d.plusDays(1)
        }
        return s
    }

    /** True once per day when today's play time reached the goal. */
    fun shouldRemind(file: PlaytimeFile, today: LocalDate): Boolean {
        val goal = file.goalMinutes ?: return false
        return file.remindedOn != today.toString() && file.day(today).values.sum() >= goal * 60L
    }

    /** "3 h 20 min", "45 min", "Under a minute"; zero is "0 min". */
    fun format(seconds: Long): String {
        val m = seconds / 60
        return when {
            seconds <= 0 -> "0 min"
            m == 0L -> "Under a minute"
            m < 60 -> "$m min"
            m % 60 == 0L -> "${m / 60} h"
            else -> "${m / 60} h ${m % 60} min"
        }
    }

    /** Short form for chart axes and labels: "3h 20m", "45m", "0". */
    fun short(seconds: Long): String {
        val m = seconds / 60
        return when {
            m <= 0 -> "0"
            m < 60 -> "${m}m"
            m % 60 == 0L -> "${m / 60}h"
            else -> "${m / 60}h ${m % 60}m"
        }
    }

    val GOAL_CHOICES = listOf(30, 60, 90, 120, 180)
}
