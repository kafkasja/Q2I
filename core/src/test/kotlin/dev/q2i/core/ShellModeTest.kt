package dev.q2i.core

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ShellModeTest {
    private val game = "com.beatgames.beatsaber"
    private val panelApp = "com.oculus.browser"
    private val self = "dev.q2i"
    private val home = ShellWatch.HOME

    private fun start(atMs: Long, outcome: ShellStartOutcome = ShellStartOutcome.FAILED) =
        ShellStart(atMs, ShellStartReason.RETURN, ShellTarget.PANEL, outcome)

    private fun watch() = ShellWatch(self) { it == game }

    private fun resumed(pkg: String, atMs: Long) = SessionEvent(SessionEventType.RESUMED, pkg, "$pkg.Main", atMs)

    // ---- crash guard

    @Test
    fun guardTripsOnThirdFailureWithinTwoMinutes() {
        val inWindow = listOf(start(0), start(50_000), start(100_000))
        assertTrue(ShellGuard.shouldTrip(inWindow, 110_000))
        val spread = listOf(start(0), start(50_000), start(130_000))
        assertFalse(ShellGuard.shouldTrip(spread, 131_000))
        assertEquals(2, ShellGuard.failuresInWindow(spread, 131_000))
    }

    @Test
    fun readyStartsNeverTripTheGuard() {
        val ok = listOf(start(0, ShellStartOutcome.READY), start(10_000, ShellStartOutcome.READY), start(20_000, ShellStartOutcome.READY))
        assertFalse(ShellGuard.shouldTrip(ok, 30_000))
    }

    @Test
    fun settleMarksOldPendingFailed() {
        val now = 100_000L
        val settled = ShellGuard.settle(listOf(start(now - 16_000, ShellStartOutcome.PENDING), start(now - 14_000, ShellStartOutcome.PENDING)), now)
        assertEquals(ShellStartOutcome.FAILED, settled[0].outcome)
        assertEquals(ShellStartOutcome.PENDING, settled[1].outcome)
    }

    @Test
    fun settleDoesNotMutateItsInput() {
        val input = listOf(start(0, ShellStartOutcome.PENDING))
        ShellGuard.settle(input, 60_000)
        assertEquals(ShellStartOutcome.PENDING, input[0].outcome)
    }

    @Test
    fun lateReadyDoesNotUndoFailure() {
        val marked = ShellGuard.mark(listOf(start(1_000, ShellStartOutcome.FAILED)), 1_000, ShellStartOutcome.READY)
        assertEquals(ShellStartOutcome.FAILED, marked.single().outcome)
        val pending = ShellGuard.mark(listOf(start(1_000, ShellStartOutcome.PENDING)), 1_000, ShellStartOutcome.READY)
        assertEquals(ShellStartOutcome.READY, pending.single().outcome)
    }

    @Test
    fun crashAfterStartFailsIt() {
        val starts = listOf(start(1_000, ShellStartOutcome.PENDING), start(5_000, ShellStartOutcome.PENDING))
        val out = ShellGuard.failCrashed(starts, listOf(3_000))
        assertEquals(ShellStartOutcome.FAILED, out[0].outcome)
        assertEquals(ShellStartOutcome.PENDING, out[1].outcome) // the crash was before this start
    }

    @Test
    fun mayStartRespectsGap() {
        val starts = listOf(start(10_000, ShellStartOutcome.READY))
        assertFalse(ShellGuard.mayStart(starts, 12_000))
        assertTrue(ShellGuard.mayStart(starts, 13_000))
        assertTrue(ShellGuard.mayStart(emptyList(), 0))
    }

    @Test
    fun recordKeepsTheNewestTen() {
        var starts = emptyList<ShellStart>()
        for (i in 0 until 15) starts = ShellGuard.record(starts, start(i * 10_000L, ShellStartOutcome.READY))
        assertEquals(ShellGuard.KEEP, starts.size)
        assertEquals(140_000L, starts.last().id)
        assertEquals(50_000L, starts.first().id)
    }

    // ---- watcher decisions

    @Test
    fun watchOpensAfterImmersiveApp() {
        val w = watch()
        assertEquals(ShellDecision.NONE, w.onResumed(game))
        assertTrue(w.gameInFront)
        assertEquals(ShellDecision.OPEN_Q2I, w.onResumed(home))
        assertEquals(game, w.lastLeft)
        assertFalse(w.gameInFront)
    }

    @Test
    fun watchIgnoresQ2IAndPanels() {
        val w = watch()
        w.onResumed(self)
        assertEquals(ShellDecision.NONE, w.onResumed(home), "quitting Q2I is the way out to Home")
        w.onResumed(panelApp)
        assertEquals(ShellDecision.NONE, w.onResumed(home), "a 2D app never brings Q2I back")
        w.onResumed(game)
        w.onResumed("com.oculus.systemux")
        assertEquals(game, w.lastFront, "systemux doesn't change what is in front")
        assertEquals(ShellDecision.OPEN_Q2I, w.onResumed(home))
    }

    @Test
    fun watchNeedsAnEventBeforeHome() {
        assertEquals(ShellDecision.NONE, watch().onResumed(home))
    }

    @Test
    fun homeTwiceOpensOnce() {
        val w = watch()
        w.onResumed(game)
        assertEquals(ShellDecision.OPEN_Q2I, w.onResumed(home))
        assertEquals(ShellDecision.NONE, w.onResumed(home))
    }

    @Test
    fun batchOpensOnlyWhenHomeStaysInFront() {
        val now = 100_000L
        val w = watch()
        assertEquals(ShellDecision.OPEN_Q2I, w.onEvents(listOf(resumed(game, now - 3_000), resumed(home, now - 400)), now))
        // The user went on to the Store right after the game: Q2I stays out of the way.
        val w2 = watch()
        assertEquals(
            ShellDecision.NONE,
            w2.onEvents(listOf(resumed(game, now - 3_000), resumed(home, now - 400), resumed(panelApp, now - 100)), now),
        )
        // Pauses and stops don't count as being in front; events arrive out of order.
        val w3 = watch()
        val events = listOf(
            resumed(home, now - 400),
            SessionEvent(SessionEventType.PAUSED, game, "$game.Main", now - 500),
            resumed(game, now - 3_000),
        )
        assertEquals(ShellDecision.OPEN_Q2I, w3.onEvents(events, now))
    }

    @Test
    fun staleHomeEventNeverOpens() {
        val now = 1_000_000L
        val w = watch()
        assertEquals(ShellDecision.NONE, w.onEvents(listOf(resumed(game, now - 60_000), resumed(home, now - 30_000)), now))
        assertEquals(home, w.lastFront)
    }

    @Test
    fun primeLearnsWithoutOpening() {
        val w = watch()
        w.prime(listOf(resumed(game, 1_000), resumed(home, 2_000), resumed(self, 3_000)))
        assertEquals(self, w.lastFront)
        assertNull(w.lastLeft)
        assertEquals(ShellDecision.NONE, w.onResumed(home))
    }

    @Test
    fun isImmersiveIsAskedOncePerApp() {
        var asked = 0
        val w = ShellWatch(self) { asked++; it == game }
        w.onResumed(game)
        w.onResumed(game)
        w.onResumed("com.oculus.systemux")
        w.onResumed(game)
        assertEquals(1, asked)
    }

    @Test
    fun paceIsFastOnlyDuringAGame() {
        assertNull(ShellPace.delayMs(interactive = false, gameInFront = true))
        assertEquals(1_000L, ShellPace.delayMs(interactive = true, gameInFront = true))
        assertEquals(3_000L, ShellPace.delayMs(interactive = true, gameInFront = false))
        assertEquals(500L, ShellPace.delayMs(interactive = true, gameInFront = true, speed = ShellSpeed.FAST))
        assertEquals(3_000L, ShellPace.delayMs(interactive = true, gameInFront = true, speed = ShellSpeed.SAVER))
        assertNull(ShellPace.delayMs(interactive = false, gameInFront = false, speed = ShellSpeed.FAST))
    }

    @Test
    fun switchSyncTrustsTheComponent() {
        assertEquals(ShellSync.ON, ShellSwitch.sync(enabled = true, componentEnabled = true))
        assertEquals(ShellSync.SWITCHED_OFF_FROM_PC, ShellSwitch.sync(enabled = true, componentEnabled = false))
        assertEquals(ShellSync.COMPONENT_LEFT_ON, ShellSwitch.sync(enabled = false, componentEnabled = true))
        assertEquals(ShellSync.OFF, ShellSwitch.sync(enabled = false, componentEnabled = false))
    }

    // ---- store

    @Test
    fun storeDefaultsToOff() {
        val store = ShellStore(TestSupport.tempDir(), TestSupport.clock)
        assertFalse(store.read().enabled)
        assertEquals(ShellTarget.PANEL, store.read().target)
    }

    @Test
    fun storeRoundTrips() {
        val dir = TestSupport.tempDir()
        val store = ShellStore(dir, TestSupport.clock)
        store.update { it.copy(enabled = true, starts = listOf(start(5, ShellStartOutcome.PENDING).copy(from = game))) }
        val again = ShellStore(dir, TestSupport.clock).read()
        assertTrue(again.enabled)
        assertEquals(game, again.starts.single().from)
        assertTrue(File(dir, ShellStore.FILE).readText().contains("\"pending\""))
    }

    @Test
    fun storeDamagedReadsOff() {
        val dir = TestSupport.tempDir()
        File(dir, ShellStore.FILE).writeText("{\"enabled\": tru")
        val store = ShellStore(dir, TestSupport.clock)
        assertFalse(store.read().enabled)
        assertTrue(File(dir, "${ShellStore.FILE}.bad").exists())
        assertFalse(File(dir, ShellStore.FILE).exists())
        // Writing afterwards starts fresh.
        store.update { it.copy(enabled = true) }
        assertTrue(store.read().enabled)
    }
}
