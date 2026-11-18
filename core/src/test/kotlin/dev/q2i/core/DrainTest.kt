package dev.q2i.core

import java.io.File
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val T0 = 1_763_000_000L

internal fun sample(
    t: Long, level: Int = 80, cc: Long? = null, plugged: Boolean = false, boot: Int? = 1,
    elapsed: Long = t - T0 + 1000, reason: SampleReason = SampleReason.PERIODIC,
) = BatterySample(t, elapsed, boot, level, cc, null, 4000, 300, plugged, false, reason)

class DrainTest {
    private val cap = 3317.0
    private val h = 3600L

    @Test fun counterSegments() {
        val s = listOf(sample(T0, cc = 2_000_000), sample(T0 + h, cc = 1_990_000), sample(T0 + 2 * h, cc = 1_985_000))
        val segs = DrainAnalyzer.segments(s, cap, null)
        assertEquals(2, segs.size)
        assertEquals(10.0, segs[0].usedMah, 1e-9)
        assertEquals(SegmentKind.UNKNOWN, segs[0].kind)
    }

    @Test fun dropsPluggedRebootGapAndCharge() {
        val plugged = listOf(sample(T0, cc = 2_000_000), sample(T0 + h, cc = 1_990_000, plugged = true))
        assertTrue(DrainAnalyzer.segments(plugged, cap, null).isEmpty())
        val reboot = listOf(sample(T0, cc = 2_000_000, boot = 1), sample(T0 + h, cc = 1_990_000, boot = 2))
        assertTrue(DrainAnalyzer.segments(reboot, cap, null).isEmpty())
        val backwards = listOf(sample(T0, cc = 2_000_000, elapsed = 5000), sample(T0 + h, cc = 1_990_000, elapsed = 100))
        assertTrue(DrainAnalyzer.segments(backwards, cap, null).isEmpty())
        val gap = listOf(sample(T0, cc = 2_000_000), sample(T0 + 25 * h, cc = 1_900_000))
        assertTrue(DrainAnalyzer.segments(gap, cap, null).isEmpty())
        val charged = listOf(sample(T0, cc = 1_900_000), sample(T0 + h, cc = 2_000_000))
        assertTrue(DrainAnalyzer.segments(charged, cap, null).isEmpty())
    }

    @Test fun shortGapsExtendTheSegment() {
        val s = listOf(sample(T0, cc = 2_000_000), sample(T0 + 60, cc = 1_999_000), sample(T0 + 600, cc = 1_995_000))
        val segs = DrainAnalyzer.segments(s, cap, null)
        assertEquals(1, segs.size)
        assertEquals(T0, segs[0].fromEpochS)
        assertEquals(5.0, segs[0].usedMah, 1e-9)
    }

    @Test fun levelFallback() {
        val short = listOf(sample(T0, level = 80), sample(T0 + 1800, level = 79))
        assertTrue(DrainAnalyzer.segments(short, cap, null).isEmpty())
        val ok = listOf(sample(T0, level = 80), sample(T0 + 2 * h, level = 78))
        val segs = DrainAnalyzer.segments(ok, cap, null)
        assertEquals(2 * cap / 100, segs.single().usedMah, 1e-9)
        val rose = listOf(sample(T0, level = 80), sample(T0 + 2 * h, level = 81))
        assertTrue(DrainAnalyzer.segments(rose, cap, null).isEmpty())
    }

    @Test fun summarizeIdle() {
        val segs = listOf(
            DrainSegment(T0, T0 + 10 * h, 30.0, SegmentKind.IDLE),
            DrainSegment(T0 + 10 * h, T0 + 20 * h, 30.0, SegmentKind.IDLE),
        )
        val sum = DrainAnalyzer.summarize(segs, cap, T0, T0 + 20 * h)
        assertEquals(0.09, assertNotNull(sum.idle).pctPerHour, 0.001)
        assertEquals(20.0, assertNotNull(sum.idle).hours, 1e-9)
        assertNull(sum.inUse)
        assertNull(DrainAnalyzer.summarize(emptyList(), cap, T0, T0 + h).overall)
    }

    @Test fun classification() {
        val s = listOf(sample(T0, cc = 2_000_000), sample(T0 + h, cc = 1_900_000), sample(T0 + 2 * h, cc = 1_890_000), sample(T0 + 3 * h, cc = 1_880_000))
        val activity = listOf(TimeRange(T0, T0 + 3000), TimeRange(T0 + 2 * h + 600, T0 + 2 * h + 1200))
        val kinds = DrainAnalyzer.segments(s, cap, activity).map { it.kind }
        assertEquals(listOf(SegmentKind.IN_USE, SegmentKind.IDLE, SegmentKind.MIXED), kinds)
    }

    @Test fun timeLeft() {
        assertNull(DrainAnalyzer.timeLeft(50, 0.0))
        assertNull(DrainAnalyzer.timeLeft(50, null))
        assertEquals(Duration.ofHours(5), DrainAnalyzer.timeLeft(50, 10.0))
        assertEquals(Duration.ofDays(14), DrainAnalyzer.timeLeft(100, 0.06))
    }

    @Test fun capacity() {
        assertEquals(3317.0, DrainAnalyzer.capacityMah(3317, null, 3640))
        val now = BatteryNow(50, false, false, null, 1_600_000, null, null, null, null)
        assertEquals(3200.0, DrainAnalyzer.capacityMah(null, now, 3640), 1e-9)
        assertEquals(3276.0, DrainAnalyzer.capacityMah(null, null, 3640), 1e-9)
        assertEquals(3000.0, DrainAnalyzer.capacityMah(null, null, null))
    }
}

class SampleLogTest {
    private fun log(dir: File = TestSupport.tempDir(), maxBytes: Long = 400_000) = SampleLog(File(dir, "battery.csv"), 35, maxBytes)

    @Test fun roundTrip() {
        val l = log()
        val a = sample(T0, cc = 2_000_000, reason = SampleReason.APP_START)
        val b = sample(T0 + 900, cc = 1_999_000).copy(currentUa = -250_000, deviceIdle = true)
        l.append(b)
        l.append(a)
        assertEquals(listOf(a, b), l.readSince(0))
        assertEquals(listOf(b), l.readSince(T0 + 1))
        assertEquals(b, l.last())
        val lines = l.file.readLines()
        assertEquals(BatterySample.HEADER, lines[0])
        assertEquals(1, lines.count { it == BatterySample.HEADER })
    }

    @Test fun zeroCounterIsUnknownAndMalformedSkipped() {
        val l = log()
        l.append(sample(T0, cc = 0))
        l.file.appendText("garbage,line\n\n1,2,3\n")
        l.append(sample(T0 + 60, level = 79))
        val all = l.readSince(0)
        assertEquals(2, all.size)
        assertNull(all[0].chargeCounterUah)
        assertNull(BatterySample.fromCsv(BatterySample.HEADER))
        assertNull(BatterySample.fromCsv("1,2,,500,,,,,0,0,PERIODIC")) // level out of range
    }

    @Test fun compactionKeeps35Days() {
        val l = log(maxBytes = 40_000)
        val day = 86_400L
        // 60 days, 8 samples a day ≈ 480 lines ≈ 25 KB, written as an older Q2I would have left it.
        val lines = (0 until 60).flatMap { d -> (0 until 8).map { i -> sample(T0 + d * day + i * 3 * 3600, cc = 2_000_000L - i).toCsv() } }
        l.file.parentFile.mkdirs()
        l.file.writeText((listOf(BatterySample.HEADER) + lines).joinToString("\n", postfix = "\n"))
        assertEquals(480, l.readSince(0).size)
        // Growing past the limit compacts to the last 35 days.
        repeat(400) { l.append(sample(T0 + 60 * day + it * 60L, cc = 1_000_000)) }
        val all = l.readSince(0)
        assertTrue(all.first().epochS >= T0 + 25 * day) // compacted when the newest sample was day 60
        assertTrue(l.file.length() <= 40_000)
        assertEquals(BatterySample.HEADER, l.file.readLines().first())
        assertTrue(all.zipWithNext().all { (a, b) -> a.epochS <= b.epochS })
        assertTrue(all.size > 50)
    }
}

class BatteryEstimateTest {
    @Test fun quickTimeLeftFromChargeCounter() {
        // 1500 mAh left at 500 mA = 3 h.
        assertEquals(Duration.ofHours(3), DrainAnalyzer.quickTimeLeft(50, 1_500_000, 3000.0, 500.0))
    }

    @Test fun quickTimeLeftFallsBackToCapacityTimesLevel() {
        // No counter: 3000 mAh × 40 % = 1200 mAh at 600 mA = 2 h.
        assertEquals(Duration.ofHours(2), DrainAnalyzer.quickTimeLeft(40, null, 3000.0, 600.0))
    }

    @Test fun quickTimeLeftNeedsADraw() {
        assertNull(DrainAnalyzer.quickTimeLeft(50, 1_500_000, 3000.0, 0.0))
        assertNull(DrainAnalyzer.quickTimeLeft(50, 1_500_000, 3000.0, null))
        assertNull(DrainAnalyzer.quickTimeLeft(0, null, 3000.0, 500.0))
    }

    @Test fun quickTimeLeftIsCapped() {
        assertEquals(Duration.ofDays(14), DrainAnalyzer.quickTimeLeft(100, null, 3000.0, 1.0))
    }

    @Test fun fullAtHundred() {
        assertEquals(Duration.ZERO, DrainAnalyzer.chargeTimeLeft(100, 3000.0, 0.0))
        assertEquals(Duration.ZERO, DrainAnalyzer.chargeTimeLeft(100, 3000.0, null))
    }

    @Test fun chargeTimeFromCurrent() {
        // 3000 mAh × 50 % = 1500 mAh at 1500 mA = 1 h.
        assertEquals(Duration.ofHours(1), DrainAnalyzer.chargeTimeLeft(50, 3000.0, 1500.0))
    }

    @Test fun chargeTimeFromRateWhenCurrentIsUnknownOrZero() {
        assertEquals(Duration.ofHours(2), DrainAnalyzer.chargeTimeLeft(60, 3000.0, null, 20.0))
        assertEquals(Duration.ofHours(2), DrainAnalyzer.chargeTimeLeft(60, 3000.0, 0.0, 20.0))
    }

    @Test fun chargeTimeUnknown() {
        assertNull(DrainAnalyzer.chargeTimeLeft(60, 3000.0, 0.0, null))
        assertNull(DrainAnalyzer.chargeTimeLeft(60, 0.0, 800.0, null))
    }

    @Test fun chargeTimeIsCapped() {
        assertEquals(Duration.ofDays(2), DrainAnalyzer.chargeTimeLeft(1, 3000.0, 10.0))
    }

    @Test fun chargeRateFromThePlugInGoingOn() {
        val t = T0
        val samples = listOf(
            sample(t, level = 70, plugged = false),
            sample(t + 600, level = 40, plugged = true),
            sample(t + 600 + 3600, level = 60, plugged = true),
        )
        assertEquals(20.0, DrainAnalyzer.chargeRate(samples))
    }

    @Test fun chargeRateNeedsAPlugInOfTwentyMinutes() {
        assertNull(DrainAnalyzer.chargeRate(listOf(sample(T0, level = 40, plugged = true), sample(T0 + 600, level = 42, plugged = true))))
        assertNull(DrainAnalyzer.chargeRate(listOf(sample(T0, level = 40, plugged = true), sample(T0 + 3600, level = 60, plugged = false))))
        assertNull(DrainAnalyzer.chargeRate(emptyList()))
    }
}
