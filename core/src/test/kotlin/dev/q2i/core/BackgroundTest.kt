package dev.q2i.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BackgroundTest {
    private val report = Fixtures.checkin

    @Test fun ranksFixture() {
        val list = BackgroundRanker.rank(report, Fixtures.exempt, { "The catalog does not allow deep sleep for this" }, emptySet())
        assertEquals(listOf(10009, 10020, 10027), list.take(3).map { it.uid })
        val ocms = list[0]
        assertEquals(listOf("com.oculus.ocms"), ocms.packages)
        assertNull(ocms.sleepablePkg)
        assertEquals(BackgroundRanker.EXEMPT_TEXT, ocms.whyNot)
        assertEquals(10.0, ocms.cpuMinPerDay, 0.1) // 640097 ms / 25.55 h × 24
        assertEquals(14.5, ocms.awakeMinPerDay, 0.1)
        assertTrue(list.zipWithNext().all { (a, b) -> a.score >= b.score })
        assertTrue(list.size <= 8)
    }

    @Test fun refusalAndSleepable() {
        val refusal = "The catalog does not allow deep sleep for this"
        val list = BackgroundRanker.rank(report, emptySet(), { if (it == "com.oculus.ocms") null else refusal }, emptySet())
        val ocms = list.first { it.uid == 10009 }
        assertEquals("com.oculus.ocms", ocms.sleepablePkg)
        assertNull(ocms.whyNot)
        // vrshell is hard-protected: "Part of the system." even without the exempt list.
        assertEquals(BackgroundRanker.SYSTEM_TEXT, list.first { it.uid == 10020 }.whyNot)
        val other = list.first { it.uid !in setOf(10009, 10020) && it.packages.size == 1 && !Protection.isHardProtected(it.packages[0]) }
        assertEquals(refusal, other.whyNot)
    }

    @Test fun excludesForegroundAndSystem() {
        val list = BackgroundRanker.rank(report, Fixtures.exempt, { null }, setOf("com.oculus.ocms"), limit = 50)
        assertTrue(list.none { it.uid < 10_000 })
        assertTrue(list.none { "com.oculus.ocms" in it.packages })
        val share = BackgroundRanker.systemShare(report)
        assertTrue(share > 0.3 && share < 1.0)
    }

    @Test fun shortWindowGivesNothing() {
        val short = report.copy(batteryRealtimeMs = 1_800_000)
        assertTrue(BackgroundRanker.rank(short, emptySet(), { null }, emptySet()).isEmpty())
    }
}
