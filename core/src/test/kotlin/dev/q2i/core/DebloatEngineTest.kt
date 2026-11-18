package dev.q2i.core

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DebloatEngineTest {
    private val pkgs = arrayOf(
        "com.oculus.explore", "com.oculus.store", "com.oculus.socialplatform", "com.oculus.metrics",
        "com.oculus.vrshell", "com.oculus.handtracking", "com.oculus.inputextras", "com.beatgames.beatsaber",
    )
    private val shell = FakeShell(TestSupport.deviceStates(*pkgs))
    private val store = StateStore(TestSupport.tempDir())
    private val engine = DebloatEngine(shell, TestSupport.catalog, store, "TEST.BUILD.1", TestSupport.clock)
    private val installed = pkgs.toSet()

    private fun kinds(plan: Plan) = plan.changes.map { it.pkg to it.kind }

    @Test fun minimalPlanRespectsCatalogAndProtection() {
        val plan = engine.planProfile(Profile.MINIMAL, installed)
        assertEquals(
            listOf(
                "com.oculus.explore" to ChangeKind.DISABLE,
                "com.oculus.socialplatform" to ChangeKind.SLEEP, // profile says disable, catalog only allows sleep
                "com.oculus.store" to ChangeKind.DISABLE,
            ),
            kinds(plan),
        )
        val skipped = plan.skipped.map { it.pkg }.toSet()
        assertEquals(setOf("com.oculus.vrshell", "com.oculus.handtracking"), skipped)
        assertTrue(plan.changes.all { it.reason.isNotBlank() })
        assertEquals(Profile.MINIMAL, plan.profile)
    }

    @Test fun planIsDryRun() {
        engine.planProfile(Profile.MINIMAL, installed)
        assertTrue(shell.commands.isEmpty())
        assertNull(store.readSnapshot())
    }

    @Test fun planSkipsPackagesNotInstalled() {
        val plan = engine.planProfile(Profile.BALANCED, setOf("com.oculus.store"))
        assertEquals(listOf("com.oculus.store" to ChangeKind.SLEEP), kinds(plan))
    }

    @Test fun applyTakesSnapshotBeforeFirstChange() = runBlocking {
        shell.state["com.oculus.store"] = PackageState(true, 20, "allow")
        val result = engine.apply(engine.planProfile(Profile.BALANCED, installed), LogBy.profile)
        assertTrue(result.ok)
        val firstChange = shell.commands.indexOfFirst { it.startsWith("pm disable-user") || it.startsWith("am set-") }
        val lastRead = shell.commands.indexOfLast { it.startsWith("am get-") || it.startsWith("cmd appops get") }
        assertTrue(lastRead < firstChange)
        val snap = store.readSnapshot()!!
        assertEquals(PackageState(true, 20, "allow"), snap.packages["com.oculus.store"])
        assertEquals(PackageState(true, 40, "default"), snap.packages["com.oculus.explore"])
        assertEquals("TEST.BUILD.1", snap.osBuild)

        assertFalse(shell.state.getValue("com.oculus.explore").enabled)
        assertEquals(PackageState(true, 45, "ignore"), shell.state["com.oculus.store"])
        val applied = store.readApplied()
        assertEquals(listOf("com.oculus.explore"), applied.disabled)
        assertEquals(listOf("com.oculus.store"), applied.sleeping)
        assertEquals("balanced", applied.profile)
        assertEquals(listOf(LogKind.disable, LogKind.sleep), store.log.readAll().map { it.kind })
        assertTrue(store.log.readAll().all { it.by == LogBy.profile && it.ok })
    }

    @Test fun snapshotIsNeverOverwritten() = runBlocking {
        engine.apply(engine.planToggle("com.oculus.explore", ChangeKind.DISABLE), LogBy.user)
        engine.apply(engine.planToggle("com.oculus.explore", ChangeKind.ENABLE), LogBy.user)
        engine.apply(engine.planToggle("com.oculus.explore", ChangeKind.SLEEP), LogBy.user)
        engine.apply(engine.planToggle("com.oculus.metrics", ChangeKind.SLEEP), LogBy.user)
        val snap = store.readSnapshot()!!
        assertEquals(PackageState(true, 40, "default"), snap.packages["com.oculus.explore"])
        assertEquals(setOf("com.oculus.explore", "com.oculus.metrics"), snap.packages.keys)
        assertEquals("2026-11-18T12:00:00Z", snap.takenAt)
    }

    @Test fun noSnapshotNoChange() = runBlocking {
        shell.failOn += "pm list packages"
        val result = engine.apply(engine.planToggle("com.oculus.explore", ChangeKind.DISABLE), LogBy.user)
        assertFalse(result.ok)
        assertNotNull(result.error)
        assertTrue(shell.state.getValue("com.oculus.explore").enabled)
        assertTrue(shell.commands.none { it.startsWith("pm disable") })
        assertEquals(LogKind.error, store.log.readAll().single().kind)
    }

    @Test fun refusesProtectedEvenWithHandMadePlan() = runBlocking {
        assertTrue(engine.planToggle("com.oculus.vrshell", ChangeKind.DISABLE).isEmpty)
        assertTrue(engine.planToggle("com.oculus.unknownthing", ChangeKind.SLEEP).isEmpty)
        val forged = Plan(listOf(Change("com.oculus.vrshell", "Shell", ChangeKind.DISABLE, "x", Risk.SAFE, userApp = true)))
        val result = engine.apply(forged, LogBy.user)
        assertFalse(result.ok)
        assertTrue(shell.state.getValue("com.oculus.vrshell").enabled)
        val forgedSleep = Plan(listOf(Change("com.oculus.handtracking", "HT", ChangeKind.SLEEP, "x", Risk.SAFE, userApp = true)))
        assertFalse(engine.apply(forgedSleep, LogBy.user).ok)
        assertEquals(40, shell.state.getValue("com.oculus.handtracking").bucket)
    }

    @Test fun userAppsCanSleepButNotBeDisabled() = runBlocking {
        assertTrue(engine.planToggle("com.beatgames.beatsaber", ChangeKind.DISABLE, userApp = true).isEmpty)
        val plan = engine.planToggle("com.beatgames.beatsaber", ChangeKind.SLEEP, userApp = true)
        assertTrue(engine.apply(plan, LogBy.user).ok)
        assertEquals(45, shell.state.getValue("com.beatgames.beatsaber").bucket)
    }

    @Test fun noCatalogMeansNoChanges() {
        val e = DebloatEngine(shell, null, store, "X", TestSupport.clock)
        assertTrue(e.planProfile(Profile.MINIMAL, installed).isEmpty)
        assertTrue(e.planToggle("com.oculus.explore", ChangeKind.DISABLE).isEmpty)
    }

    @Test fun deepSleepAndWakeRestoreOriginals() = runBlocking {
        shell.state["com.oculus.metrics"] = PackageState(true, 30, "allow")
        engine.apply(engine.planToggle("com.oculus.metrics", ChangeKind.SLEEP), LogBy.user)
        assertTrue("cmd appops set com.oculus.metrics RUN_ANY_IN_BACKGROUND ignore" in shell.commands)
        assertEquals(PackageState(true, 45, "ignore"), shell.state["com.oculus.metrics"])
        engine.apply(engine.planToggle("com.oculus.metrics", ChangeKind.WAKE), LogBy.user)
        assertEquals(PackageState(true, 30, "allow"), shell.state["com.oculus.metrics"])
        assertTrue(store.readApplied().sleeping.isEmpty())
    }

    @Test fun wakeFromExemptFallsBackToActive() = runBlocking {
        shell.state["com.oculus.metrics"] = PackageState(true, 5, "default")
        engine.apply(engine.planToggle("com.oculus.metrics", ChangeKind.SLEEP), LogBy.user)
        engine.apply(engine.planToggle("com.oculus.metrics", ChangeKind.WAKE), LogBy.user)
        assertEquals(10, shell.state.getValue("com.oculus.metrics").bucket)
    }

    @Test fun switchingProfilesUndoesWhatIsNoLongerWanted() = runBlocking {
        engine.apply(engine.planProfile(Profile.MINIMAL, installed), LogBy.profile)
        val toBalanced = engine.planProfile(Profile.BALANCED, installed)
        assertEquals(
            listOf(
                "com.oculus.socialplatform" to ChangeKind.WAKE,
                "com.oculus.store" to ChangeKind.ENABLE,
                "com.oculus.store" to ChangeKind.SLEEP,
            ),
            kinds(toBalanced),
        )
        engine.apply(toBalanced, LogBy.profile)
        val toStock = engine.planProfile(Profile.STOCK, installed)
        assertEquals(
            listOf("com.oculus.explore" to ChangeKind.ENABLE, "com.oculus.store" to ChangeKind.WAKE),
            kinds(toStock),
        )
        engine.apply(toStock, LogBy.profile)
        assertEquals(Applied(profile = "stock"), store.readApplied())
        assertTrue(shell.state.values.all { it.enabled })
    }

    @Test fun restoreAllReplaysSnapshot() = runBlocking {
        shell.state["com.oculus.store"] = PackageState(true, 20, "allow")
        engine.apply(engine.planProfile(Profile.MINIMAL, installed), LogBy.profile)
        val results = engine.restoreAll()
        assertTrue(results.all { it.ok })
        assertEquals(PackageState(true, 20, "allow"), shell.state["com.oculus.store"])
        assertEquals(PackageState(true, 40, "default"), shell.state["com.oculus.explore"])
        assertEquals(PackageState(true, 40, "default"), shell.state["com.oculus.socialplatform"])
        assertEquals(Applied(), store.readApplied())
        assertEquals(LogKind.restore, store.log.readAll().last().kind)
        assertTrue(store.log.readAll().last().pkg == null)
    }

    @Test fun restoreOneKeepsOriginallyDisabledPackagesDisabled() = runBlocking {
        shell.state["com.oculus.metrics"] = PackageState(false, 40, "default")
        engine.apply(engine.planToggle("com.oculus.metrics", ChangeKind.SLEEP), LogBy.user)
        val r = engine.restoreOne("com.oculus.metrics")
        assertTrue(r.ok)
        assertEquals(PackageState(false, 40, "default"), shell.state["com.oculus.metrics"])
    }

    @Test fun restoreOneWithoutSnapshotIsHarmless() = runBlocking {
        val r = engine.restoreOne("com.oculus.explore")
        assertTrue(r.ok)
        assertTrue(shell.commands.isEmpty())
    }

    @Test fun failedStepIsReportedAndNotRecorded() = runBlocking {
        shell.failOn += "pm disable-user --user 0 com.oculus.explore"
        val r = engine.apply(engine.planProfile(Profile.BALANCED, installed), LogBy.profile)
        assertFalse(r.ok)
        assertEquals(listOf(false, true), r.steps.map { it.ok })
        assertTrue(store.readApplied().disabled.isEmpty())
        assertFalse(store.log.readAll().first().ok)
    }

    @Test fun driftDetectsReenabledAndWokenPackagesAndReapplies() = runBlocking {
        engine.apply(engine.planProfile(Profile.BALANCED, installed), LogBy.profile)
        assertTrue(engine.checkDrift().isEmpty())
        // An OS update turns things back on.
        shell.state["com.oculus.explore"] = PackageState(true, 10, "default")
        shell.state["com.oculus.store"] = PackageState(true, 10, "ignore")
        val drift = engine.checkDrift()
        assertEquals(listOf("com.oculus.explore" to ChangeKind.DISABLE, "com.oculus.store" to ChangeKind.SLEEP), drift.map { it.pkg to it.expected })
        assertTrue(engine.reapply(drift).ok)
        assertFalse(shell.state.getValue("com.oculus.explore").enabled)
        assertEquals(45, shell.state.getValue("com.oculus.store").bucket)
        assertTrue(engine.checkDrift().isEmpty())
        assertEquals(2, store.log.readAll().count { it.kind == LogKind.drift })
        // The snapshot still holds the state from before Q2I, not the drifted one.
        assertEquals(40, store.readSnapshot()!!.packages.getValue("com.oculus.store").bucket)
    }

    @Test fun processes() = runBlocking {
        shell.processes = listOf("com.oculus.vrshell", "com.oculus.explore:bg", "com.beatgames.beatsaber")
        assertEquals(2, Parsers.metaProcessCount(engine.processes()!!))
    }
}
