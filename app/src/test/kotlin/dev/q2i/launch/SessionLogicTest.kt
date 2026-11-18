package dev.q2i.launch

import dev.q2i.core.SessionEvent
import dev.q2i.core.SessionEventType.PAUSED
import dev.q2i.core.SessionEventType.RESUMED
import dev.q2i.core.SessionEventType.STOPPED
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionLogicTest {
    private val game = "com.example.game"

    @Test fun windowsOverlapAndRepeatsAreDropped() {
        val w = EventWindow(startMs = 100_000)
        assertEquals(95_000, w.fromMs)
        val e = SessionEvent(RESUMED, game, "Main", 101_000)
        assertTrue(w.firstTime(e))
        w.advance(102_000)
        assertEquals(97_000, w.fromMs) // the next poll asks again from 5 s back
        assertFalse(w.firstTime(e)) // ...and the same event is not counted twice
        assertTrue(w.firstTime(e.copy(type = STOPPED)))
        assertTrue(w.firstTime(e.copy(atMs = 101_001)))
    }

    @Test fun windowForgetsEventsThatCanNoLongerComeBack() {
        val w = EventWindow(startMs = 0)
        val old = SessionEvent(RESUMED, game, "Main", 1_000)
        w.firstTime(old)
        w.advance(10_000) // next query starts at 5 000
        assertTrue(w.firstTime(old)) // forgotten (it can't be returned by a query starting later)
    }

    @Test fun windowNeverMovesBack() {
        val w = EventWindow(startMs = 50_000)
        w.advance(40_000)
        assertEquals(45_000, w.fromMs)
    }

    @Test fun resumedActivityFindsTheGameStillInFront() {
        val events = listOf(
            SessionEvent(RESUMED, "com.oculus.vrshell", "Home", 1),
            SessionEvent(RESUMED, game, "Splash", 2),
            SessionEvent(RESUMED, game, "Main", 3),
            SessionEvent(STOPPED, game, "Splash", 4),
        )
        assertEquals("Main", resumedActivity(events, game))
    }

    @Test fun resumedActivityIsNullWhenTheGameLeftOrNeverCame() {
        assertNull(resumedActivity(listOf(SessionEvent(RESUMED, game, "Main", 1), SessionEvent(PAUSED, game, "Main", 2)), game))
        assertNull(resumedActivity(listOf(SessionEvent(RESUMED, "com.other", "Main", 1)), game))
        assertNull(resumedActivity(emptyList(), game))
    }

    @Test fun resumedActivityOrdersByTime() {
        // Returned out of order: the pause came last.
        val events = listOf(SessionEvent(PAUSED, game, "Main", 5), SessionEvent(RESUMED, game, "Main", 3))
        assertNull(resumedActivity(events, game))
    }

    @Test fun restoreRetriesAreBoundedToAFewMinutes() {
        val waits = generateSequence(0) { it + 1 }.map(RestoreRetry::delayBefore).takeWhile { it != null }.filterNotNull().toList()
        assertTrue(waits.isNotEmpty())
        assertTrue(waits.sum() in 120_000L..300_000L, "total ${waits.sum()}")
        assertTrue(waits.zipWithNext().all { (a, b) -> b >= a }, "backoff never shrinks")
        assertNull(RestoreRetry.delayBefore(waits.size))
    }
}
