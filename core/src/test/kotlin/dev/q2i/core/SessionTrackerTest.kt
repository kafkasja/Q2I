package dev.q2i.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SessionTrackerTest {
    private val pkg = "com.AEXLAB.VAIL"
    private fun t() = SessionTracker(pkg, launchedAtMs = 0)
    private fun resumed(cls: String, at: Long, p: String = pkg) = SessionEvent(SessionEventType.RESUMED, p, cls, at)
    private fun stopped(cls: String, at: Long, p: String = pkg) = SessionEvent(SessionEventType.STOPPED, p, cls, at)

    @Test fun started() {
        val t = t()
        assertEquals(emptyList(), t.tick(500, true))
        t.onEvent(resumed("Main", 900))
        assertEquals(listOf(SessionSignal.STARTED), t.tick(1_000, true))
        assertEquals(SessionPhase.RUNNING, t.phase)
    }

    @Test fun blockedThenStartedLate() {
        val t = t()
        assertEquals(listOf(SessionSignal.BLOCKED), t.tick(12_000, true))
        assertEquals(SessionPhase.BLOCKED, t.phase)
        assertEquals(emptyList(), t.tick(20_000, true))
        t.onEvent(resumed("Main", 30_000))
        assertEquals(listOf(SessionSignal.STARTED), t.tick(30_500, true))
        assertEquals(SessionPhase.RUNNING, t.phase)
    }

    @Test fun gaveUp() {
        val t = t()
        t.tick(12_000, true)
        assertEquals(emptyList(), t.tick(119_999, true))
        assertEquals(listOf(SessionSignal.GAVE_UP), t.tick(120_000, true))
        assertEquals(SessionPhase.OVER, t.phase)
        t.onEvent(resumed("Main", 121_000))
        assertEquals(emptyList(), t.tick(122_000, true))
        assertEquals(SessionPhase.OVER, t.phase)
    }

    @Test fun splashToMainDoesNotLeave() {
        val t = t()
        t.onEvent(resumed("Splash", 100))
        t.tick(200, true)
        t.onEvent(resumed("Main", 2_000))
        t.onEvent(stopped("Splash", 2_100))
        assertEquals(emptyList(), t.tick(10_000, true))
        assertEquals(SessionPhase.RUNNING, t.phase)
    }

    @Test fun exitEndsAfterGrace() {
        val t = t()
        t.onEvent(resumed("Main", 100))
        t.tick(200, true)
        t.onEvent(stopped("Main", 5_000))
        assertEquals(emptyList(), t.tick(5_500, true))
        assertEquals(SessionPhase.LEAVING, t.phase)
        assertEquals(emptyList(), t.tick(7_999, true))
        assertEquals(listOf(SessionSignal.ENDED), t.tick(8_000, true))
        assertEquals(SessionPhase.OVER, t.phase)
    }

    @Test fun reResumeWithinGraceKeepsRunning() {
        val t = t()
        t.onEvent(resumed("Main", 100))
        t.tick(200, true)
        t.onEvent(stopped("Main", 5_000))
        t.tick(6_000, true)
        t.onEvent(resumed("Main", 6_500))
        assertEquals(emptyList(), t.tick(10_000, true))
        assertEquals(SessionPhase.RUNNING, t.phase)
    }

    @Test fun notInteractiveHoldsTimer() {
        val t = t()
        t.onEvent(resumed("Main", 100))
        t.tick(200, true)
        t.onEvent(stopped("Main", 5_000))
        // Headset off for 30 s: no end.
        for (ms in 6_000L..36_000L step 1_000) assertEquals(emptyList(), t.tick(ms, false))
        assertEquals(SessionPhase.LEAVING, t.phase)
        // On again: the grace counts from the last asleep tick.
        assertEquals(emptyList(), t.tick(38_000, true))
        assertEquals(listOf(SessionSignal.ENDED), t.tick(39_000, true))
    }

    @Test fun otherPackagesIgnored() {
        val t = t()
        t.onEvent(resumed("Home", 100, "com.oculus.vrshell"))
        assertEquals(emptyList(), t.tick(1_000, true))
        assertEquals(SessionPhase.WAITING, t.phase)
        t.onEvent(resumed("Main", 1_100))
        t.tick(1_200, true)
        t.onEvent(stopped("Home", 1_300, "com.oculus.vrshell"))
        assertEquals(SessionPhase.RUNNING, t.phase)
    }

    @Test fun signalsEmittedOnce() {
        val t = t()
        t.onEvent(resumed("Main", 100))
        t.onEvent(resumed("Other", 150))
        assertEquals(listOf(SessionSignal.STARTED), t.tick(200, true))
        assertTrue(t.tick(300, true).isEmpty())
        t.onEvent(stopped("Main", 400))
        t.onEvent(stopped("Other", 450))
        assertEquals(listOf(SessionSignal.ENDED), t.tick(4_000, true))
        assertTrue(t.tick(5_000, true).isEmpty())
    }
}
