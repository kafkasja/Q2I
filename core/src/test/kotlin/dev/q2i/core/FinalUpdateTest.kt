package dev.q2i.core

import kotlinx.coroutines.runBlocking
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `pm list packages` / `pm list packages -d` from a mutable model; everything else fails. */
private class PackageListShell : Shell {
    var installed = mutableSetOf<String>()
    var disabled = mutableSetOf<String>()
    var connected = true
    val commands = mutableListOf<String>()

    override suspend fun run(cmd: String): ShellResult {
        commands += cmd
        if (!connected) return ShellResult(-1, "", "Not connected")
        return when (cmd) {
            UpdateCommands.LIST_ALL_PACKAGES -> ShellResult(0, installed.sorted().joinToString("\n") { "package:$it" })
            Commands.LIST_DISABLED -> ShellResult(0, disabled.sorted().joinToString("\n") { "package:$it" })
            else -> ShellResult(127, "", "unknown command")
        }
    }
}

class FinalUpdateTest {
    private val shell = PackageListShell().apply {
        installed += listOf("com.oculus.explore", "com.oculus.updater", "com.facebook.horizon", "com.beatgames.beatsaber", "com.oculus.guidebook")
        disabled += listOf("com.oculus.explore", "com.oculus.guidebook")
    }
    private val dir = TestSupport.tempDir()
    private val state = StateStore(dir)
    private val debloat = DebloatEngine(shell, TestSupport.catalog, state, "TEST.BUILD.1", TestSupport.clock)
    private val store = UpdateStore(TestSupport.tempDir())
    private val control = UpdateControl(shell, store, debloat, HealthStore(dir), TestSupport.clock)
    private val now = TestSupport.now

    @Test fun timelineNamesAndUpdatesLeft() {
        assertEquals("v2.10", SupportTimeline.versionName(210))
        assertEquals("v2.13", SupportTimeline.versionName(213))
        assertNull(SupportTimeline.versionName(null))
        assertNull(SupportTimeline.versionName(7))
        assertEquals(3, SupportTimeline.featureUpdatesLeft(210))
        assertEquals(0, SupportTimeline.featureUpdatesLeft(214))
        assertNull(SupportTimeline.featureUpdatesLeft(null))
    }

    @Test fun supportedTargetIsTheLowestNewerCatalog() {
        assertNull(UpdatePlanner.supportedTarget(listOf(209, 210), 210))
        assertEquals(211, UpdatePlanner.supportedTarget(listOf(209, 212, 211), 210))
        assertNull(UpdatePlanner.supportedTarget(listOf(211), null), "unknown version: never ready")
    }

    @Test fun shouldOpenOnlyWhenPausedWithThePlan() {
        val paused = UpdatePolicy.pause(UpdatesConfig(plan = UpdatePlan.WHEN_SUPPORTED), now)
        assertTrue(UpdatePlanner.shouldOpen(paused, 211))
        assertFalse(UpdatePlanner.shouldOpen(paused, null))
        assertFalse(UpdatePlanner.shouldOpen(paused.copy(plan = UpdatePlan.STAY), 211))
        assertFalse(UpdatePlanner.shouldOpen(UpdatesConfig(plan = UpdatePlan.WHEN_SUPPORTED), 211), "off: nothing to open")
    }

    @Test fun stayRemindsQuarterly() {
        val stay = UpdatePolicy.pause(UpdatesConfig(plan = UpdatePlan.STAY), now)
        assertEquals(now.plus(Duration.ofDays(90)).toString(), stay.remindAfter)
        val other = UpdatePolicy.pause(UpdatesConfig(), now)
        assertEquals(now.plus(Duration.ofDays(30)).toString(), other.remindAfter)
        // Switching plans while paused moves the reminder.
        assertEquals(now.plus(Duration.ofDays(90)).toString(), UpdatePolicy.choosePlan(other, UpdatePlan.STAY, now).remindAfter)
    }

    @Test fun windowUntilNewBuildIgnoresTheClock() {
        val paused = UpdatePolicy.pause(UpdatesConfig(plan = UpdatePlan.WHEN_SUPPORTED), now)
        val open = UpdatePolicy.openUntilNewBuild(paused, now, "B1")
        assertEquals(OsUpdateMode.UPDATING, open.osMode)
        assertNull(UpdatePolicy.windowEndsAt(open))
        val (same, e1) = UpdatePolicy.settle(open, now.plus(Duration.ofDays(40)), "B1")
        assertNull(e1)
        assertEquals(OsUpdateMode.UPDATING, same.osMode)
        val (after, e2) = UpdatePolicy.settle(open, now.plus(Duration.ofDays(3)), "B2")
        assertEquals(UpdateEvent.UPDATED, e2)
        assertEquals(OsUpdateMode.PAUSED, after.osMode)
        assertFalse(after.untilNewBuild)
        assertEquals(UpdatePlan.WHEN_SUPPORTED, after.plan, "the plan survives the update")
        // No recorded build: the safe path pauses at once.
        assertEquals(UpdateEvent.WINDOW_ENDED, UpdatePolicy.settle(open.copy(updatingFromBuild = null), now, "B1").second)
    }

    @Test fun diffCountsMetaPackagesOnly() {
        val before = PackageListSnapshot("B1", 210, "t0", listOf("com.oculus.a", "com.oculus.b", "com.oculus.c", "com.user.game"), listOf("com.oculus.a", "com.oculus.c"))
        val after = PackageListSnapshot("B2", 211, "t1", listOf("com.oculus.a", "com.oculus.b", "com.meta.new", "com.user.other"), listOf("com.oculus.b"))
        val d = PackageDiff.between(before, after, "t2")
        assertEquals(listOf("com.meta.new"), d.added)
        assertEquals(listOf("com.oculus.c"), d.removed)
        assertEquals(listOf("com.oculus.a"), d.reEnabled)
        assertEquals(listOf("com.oculus.b"), d.turnedOff)
        assertEquals(210, d.fromVros)
        assertEquals(211, d.toVros)
    }

    @Test fun pauseAndResumeRecordThePlan() = runBlocking {
        assertTrue(control.pauseOs(Baseline(), UpdatePlan.STAY).ok)
        assertEquals(UpdatePlan.STAY, store.readConfig().plan)
        assertTrue(control.resumeOs().ok)
        assertEquals(UpdatePlan.ALWAYS, store.readConfig().plan, "allowing by hand means always update")
        assertTrue(control.pauseOs(Baseline()).ok)
        assertEquals(UpdatePlan.STAY, store.readConfig().plan, "pausing contradicts always update")
        assertTrue(control.resumeOs(LogBy.restore).ok)
        assertNull(store.readConfig().plan, "Restore everything forgets the plan")
        assertTrue(control.pauseOs(Baseline()).ok)
        assertNull(store.readConfig().plan, "no plan chosen: pause keeps it unset")
    }

    @Test fun followPlanOpensOnceAndRecordsTheList() = runBlocking {
        control.pauseOs(Baseline(), UpdatePlan.WHEN_SUPPORTED)
        assertFalse(control.followPlan("B1", 210, null, LogBy.user), "no newer catalog: stays paused")
        assertEquals(OsUpdateMode.PAUSED, store.readConfig().osMode)

        assertTrue(control.followPlan("B1", 210, 211, LogBy.user))
        val c = store.readConfig()
        assertEquals(OsUpdateMode.UPDATING, c.osMode)
        assertTrue(c.untilNewBuild)
        assertEquals("B1", c.updatingFromBuild)
        val snap = assertNotNull(store.readHistory().snapshot)
        assertEquals("B1", snap.build)
        assertTrue("com.oculus.explore" in snap.disabled)
        assertFalse(control.followPlan("B1", 210, 211, LogBy.user), "already open")
    }

    @Test fun followPlanWithoutBridgeStillOpensAndSaysSo() = runBlocking {
        control.pauseOs(Baseline(), UpdatePlan.WHEN_SUPPORTED)
        shell.connected = false
        assertTrue(control.followPlan("B1", 210, 211, LogBy.user))
        assertNull(store.readHistory().snapshot)
        assertTrue(state.log.readAll().last().detail.contains("couldn't record"))
    }

    @Test fun updateNowRecordsTheListThenTrackBuildFindsChanges() = runBlocking {
        control.pauseOs(Baseline())
        assertTrue(control.updateNow("B1", 210).ok)
        assertEquals("B1", store.readHistory().snapshot?.build)

        // Meta's update: explore back on, a new package, guidebook removed.
        shell.disabled -= "com.oculus.explore"
        shell.installed += "com.meta.newthing"
        shell.installed -= "com.oculus.guidebook"
        shell.disabled -= "com.oculus.guidebook"
        shell.installed += "com.user.sideloaded"
        assertEquals(UpdateEvent.UPDATED, control.settle("B2", LogBy.boot))

        val changes = assertNotNull(control.trackBuild("B2", 211))
        assertEquals(listOf("com.meta.newthing"), changes.added)
        assertEquals(listOf("com.oculus.guidebook"), changes.removed)
        assertEquals(listOf("com.oculus.explore"), changes.reEnabled)
        assertFalse(changes.seen)
        assertEquals("B2", store.readHistory().snapshot?.build, "the new build's list replaces the old one")
        assertNull(control.trackBuild("B2", 211), "nothing new the second time")

        control.dismissChanges()
        assertTrue(store.readHistory().lastChanges?.seen == true)
    }

    @Test fun trackBuildSameBuildDoesNotReadUnlessFresh() = runBlocking {
        assertNull(control.trackBuild("B1", 210))
        val calls = shell.commands.size
        assertNull(control.trackBuild("B1", 210))
        assertEquals(calls, shell.commands.size)
        control.trackBuild("B1", 210, fresh = true)
        assertTrue(shell.commands.size > calls)
    }

    @Test fun emptyListIsNeverRecorded() = runBlocking {
        shell.installed.clear()
        assertNull(control.trackBuild("B1", 210, fresh = true))
        assertNull(store.readHistory().snapshot)
    }

    @Test fun damagedHistoryReadsEmpty() {
        java.io.File(store.dir, UpdateStore.HISTORY).writeText("{not json")
        assertNull(store.readHistory().snapshot)
    }
}
