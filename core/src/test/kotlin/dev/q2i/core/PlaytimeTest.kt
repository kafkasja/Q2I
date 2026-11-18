package dev.q2i.core

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaytimeTest {
    private val zone = ZoneOffset.UTC
    private val t0 = Instant.parse("2026-11-18T10:00:00Z").toEpochMilli()
    private val min = 60_000L
    private val game = "com.beatgames.beatsaber"
    private val home = "com.oculus.vrshell"
    private val counts: (String) -> Boolean = { it != home }

    private fun ev(type: PlayEventType, at: Long, pkg: String = game, cls: String = "Main") = PlayEvent(type, pkg, cls, at)

    @Test fun resumeToPause() {
        val i = PlaytimeCalc.intervals(
            listOf(ev(PlayEventType.RESUMED, t0, home), ev(PlayEventType.RESUMED, t0), ev(PlayEventType.PAUSED, t0 + 30 * min)),
            t0 + 60 * min, counts,
        )
        assertEquals(listOf(PlayInterval(game, t0, t0 + 30 * min)), i)
    }

    @Test fun activityChangeInsideTheGameIsOneStretch() {
        val i = PlaytimeCalc.intervals(
            listOf(
                ev(PlayEventType.RESUMED, t0, cls = "Splash"),
                ev(PlayEventType.RESUMED, t0 + min, cls = "Main"),
                ev(PlayEventType.PAUSED, t0 + min, cls = "Splash"),
                ev(PlayEventType.PAUSED, t0 + 20 * min, cls = "Main"),
            ),
            t0 + 60 * min, counts,
        )
        assertEquals(listOf(PlayInterval(game, t0, t0 + 20 * min)), i)
    }

    @Test fun headsetOffTimeDoesNotCount() {
        val i = PlaytimeCalc.intervals(
            listOf(
                ev(PlayEventType.RESUMED, t0),
                ev(PlayEventType.SCREEN_OFF, t0 + 10 * min, ""),
                ev(PlayEventType.SCREEN_ON, t0 + 70 * min, ""),
                ev(PlayEventType.PAUSED, t0 + 75 * min),
            ),
            t0 + 120 * min, counts,
        )
        assertEquals(listOf(PlayInterval(game, t0, t0 + 10 * min), PlayInterval(game, t0 + 70 * min, t0 + 75 * min)), i)
    }

    @Test fun pausedWhileAsleepDoesNotResume() {
        val i = PlaytimeCalc.intervals(
            listOf(
                ev(PlayEventType.RESUMED, t0),
                ev(PlayEventType.SCREEN_OFF, t0 + 10 * min, ""),
                ev(PlayEventType.PAUSED, t0 + 11 * min),
                ev(PlayEventType.SCREEN_ON, t0 + 70 * min, ""),
            ),
            t0 + 120 * min, counts,
        )
        assertEquals(listOf(PlayInterval(game, t0, t0 + 10 * min)), i)
    }

    @Test fun openAtTheEndCountsUntilNowAndLongStretchesAreCapped() {
        assertEquals(
            listOf(PlayInterval(game, t0, t0 + 5 * min)),
            PlaytimeCalc.intervals(listOf(ev(PlayEventType.RESUMED, t0)), t0 + 5 * min, counts),
        )
        val long = PlaytimeCalc.intervals(listOf(ev(PlayEventType.RESUMED, t0)), t0 + 20 * 60 * min, counts)
        assertEquals(PlaytimeCalc.MAX_INTERVAL_MS, long.single().toMs - long.single().fromMs)
    }

    @Test fun shutdownEndsEverything() {
        val i = PlaytimeCalc.intervals(
            listOf(ev(PlayEventType.RESUMED, t0), ev(PlayEventType.SHUTDOWN, t0 + 3 * min, ""), ev(PlayEventType.SCREEN_ON, t0 + 9 * min, "")),
            t0 + 60 * min, counts,
        )
        assertEquals(listOf(PlayInterval(game, t0, t0 + 3 * min)), i)
    }

    @Test fun splitAtMidnight() {
        val start = Instant.parse("2026-11-17T23:30:00Z").toEpochMilli()
        val days = PlaytimeCalc.byDay(listOf(PlayInterval(game, start, start + 60 * min)), zone)
        assertEquals(1800L, days[LocalDate.parse("2026-11-17")]!![game])
        assertEquals(1800L, days[LocalDate.parse("2026-11-18")]!![game])
    }

    @Test fun mergeKeepsTheLargerValueAndOldHistory() {
        val today = LocalDate.parse("2026-11-18")
        val f = PlaytimeFile(days = mapOf("2026-10-01" to mapOf(game to 600L), "2026-11-17" to mapOf(game to 900L)))
        val m = f.merge(
            mapOf(LocalDate.parse("2026-11-17") to mapOf(game to 300L), today to mapOf(game to 120L)),
            mapOf(game to "Beat Saber"), Instant.parse("2026-11-18T12:00:00Z"), today,
        )
        assertEquals(600L, m.day(LocalDate.parse("2026-10-01"))[game])
        assertEquals(900L, m.day(LocalDate.parse("2026-11-17"))[game])
        assertEquals(120L, m.day(today)[game])
        assertEquals("Beat Saber", m.labels[game])
        val pruned = m.merge(emptyMap(), emptyMap(), Instant.parse("2026-11-18T12:00:00Z"), today, keepDays = 30)
        assertFalse("2026-10-01" in pruned.days)
    }

    @Test fun report() {
        val today = LocalDate.parse("2026-11-18") // a Wednesday
        val f = PlaytimeFile(
            days = mapOf(
                "2026-11-18" to mapOf(game to 1200L),
                "2026-11-16" to mapOf(game to 600L, "com.other" to 3600L),
                "2026-11-15" to mapOf("com.other" to 60L),
                "2026-10-01" to mapOf(game to 7200L),
            ),
        )
        val r = Playtime.report(f, today, DayOfWeek.MONDAY)
        assertEquals(1200L, r.todayS)
        assertEquals(LocalDate.parse("2026-11-16"), r.weekStart)
        assertEquals(5400L, r.weekS)
        assertEquals(7, r.last7.size)
        assertEquals(today, r.last7.last().date)
        assertEquals(4, r.weeks.size)
        assertEquals(5400L, r.weeks.last().totalS)
        assertEquals(60L, r.weeks[2].totalS)
        assertEquals(listOf("com.other" to 3600L, game to 1800L), r.topWeek)
        assertEquals(game to 9000L, r.topAll.first())
        assertEquals(LocalDate.parse("2026-10-01"), r.historyFrom)
        assertEquals(1800L, Playtime.weekFor(f, game, today, DayOfWeek.MONDAY))
    }

    @Test fun goalReminderOncePerDay() {
        val today = LocalDate.parse("2026-11-18")
        val f = PlaytimeFile(days = mapOf("2026-11-18" to mapOf(game to 3600L)), goalMinutes = 60)
        assertTrue(Playtime.shouldRemind(f, today))
        assertFalse(Playtime.shouldRemind(f.copy(remindedOn = "2026-11-18"), today))
        assertFalse(Playtime.shouldRemind(f.copy(goalMinutes = 90), today))
        assertFalse(Playtime.shouldRemind(f.copy(goalMinutes = null), today))
    }

    @Test fun formats() {
        assertEquals("0 min", Playtime.format(0))
        assertEquals("Under a minute", Playtime.format(30))
        assertEquals("45 min", Playtime.format(45 * 60))
        assertEquals("2 h", Playtime.format(7200))
        assertEquals("3 h 20 min", Playtime.format(12_000))
        assertEquals("3h 20m", Playtime.short(12_000))
    }

    @Test fun storeRoundTripAndDamagedFile() {
        val dir = TestSupport.tempDir()
        val s = PlaytimeStore(dir)
        s.update { it.copy(goalMinutes = 60) }
        assertEquals(60, s.read().goalMinutes)
        java.io.File(dir, "playtime.json").writeText("{broken")
        java.io.File(dir, "playtime.json.bak").writeText("{broken")
        assertEquals(PlaytimeFile(), s.read())
        s.update { it.copy(goalMinutes = 30) }
        assertEquals(30, s.read().goalMinutes)
    }

    @Test fun prunedDaysStayInTheAllTimeTotal() {
        val today = LocalDate.parse("2026-11-18")
        val f = PlaytimeFile(days = mapOf("2025-01-01" to mapOf(game to 600L), "2026-11-17" to mapOf(game to 60L)), archived = mapOf(game to 40L))
        val m = f.merge(emptyMap(), emptyMap(), Instant.parse("2026-11-18T12:00:00Z"), today)
        assertFalse("2025-01-01" in m.days)
        assertEquals(640L, m.archived[game])
        assertEquals(700L, m.allTime()[game])
    }

    @Test fun estimateFromBeforeQ2I() {
        val f = PlaytimeFile(days = mapOf("2026-11-15" to mapOf(game to 1000L, "com.other" to 500L)))
        val b = f.withBefore(
            recordedS = mapOf(game to 5000L, "com.other" to 520L, "com.notcounted" to 9000L, "com.third" to 300L),
            recordedSinceS = mapOf(game to 1200L, "com.other" to 400L),
            counted = setOf(game, "com.other", "com.third"),
            from = LocalDate.parse("2026-06-22"),
        )
        // game: 5000 - max(1200, 1000); other: 520 - 500 = 20 s, under a minute, dropped; third: nothing since.
        assertEquals(mapOf(game to 3800L, "com.third" to 300L), b.before)
        assertEquals("2026-06-22", b.beforeFrom)
        assertEquals(4800L, b.allTime()[game])
        val none = f.withBefore(emptyMap(), emptyMap(), setOf(game), LocalDate.parse("2026-06-22"))
        assertEquals(emptyMap(), none.before)
        assertEquals(null, none.beforeFrom)
    }

    @Test fun twoWeeksMonthAllTimeAndBestDay() {
        val today = LocalDate.parse("2026-11-18")
        val f = PlaytimeFile(
            days = mapOf(
                "2026-11-18" to mapOf(game to 600L),
                "2026-11-10" to mapOf(game to 1200L, "com.other" to 2400L),
                "2026-11-04" to mapOf(game to 60L),
                "2026-10-30" to mapOf("com.other" to 300L),
            ),
            before = mapOf(game to 10_000L),
            beforeFrom = "2026-06-22",
        )
        val r = Playtime.report(f, today, DayOfWeek.MONDAY)
        assertEquals(14, r.last14.size)
        assertEquals(7, r.last7.size)
        assertEquals(4200L, r.days14S)
        assertEquals(300L, r.avg14S)
        assertEquals(4260L, r.monthS)
        assertEquals(14_560L, r.allS)
        assertEquals(10_000L, r.beforeS)
        assertEquals(LocalDate.parse("2026-06-22"), r.beforeFrom)
        assertEquals(4, r.daysPlayed)
        assertEquals(LocalDate.parse("2026-11-10"), r.bestDay?.date)
        assertEquals(listOf("com.other" to 2400L, game to 1800L), r.top14)
        assertEquals(listOf("com.other" to 2700L, game to 1860L), r.top30)
        assertEquals(game to 11_860L, r.topAll.first())
        val g = Playtime.forGame(f, game, today, DayOfWeek.MONDAY)
        assertEquals(GamePlay(600L, 600L, 1800L, 11_860L, 10_000L, today), g)
        assertEquals(LocalDate.parse("2026-11-10"), Playtime.forGame(f, "com.other", today, DayOfWeek.MONDAY).lastPlayed)
    }
}
