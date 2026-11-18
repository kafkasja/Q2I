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
    private val engine = DebloatEngine(shell, TestSupport.catalog, store, "TEST.BUILD.1", TestSupport.clock, TestSupport.userApps)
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
        val results = engine.restoreAll(null)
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

    @Test fun applyReportsProgressBeforeEachStep() = runBlocking {
        val plan = engine.planProfile(Profile.MINIMAL, installed)
        val seen = mutableListOf<Pair<Int, Int>>()
        val commandsAtStep = mutableListOf<Int>()
        shell.failOn += "pm disable-user --user 0 com.oculus.store"
        val r = engine.apply(plan, LogBy.profile) { step, total ->
            seen += step to total
            commandsAtStep += shell.commands.count { it.startsWith("pm disable-user") || it.startsWith("am set-") }
        }
        assertEquals(listOf(1 to 3, 2 to 3, 3 to 3), seen)
        // Reported before the step runs, and a failed step doesn't stop the count.
        assertEquals(0, commandsAtStep.first())
        assertEquals(3, r.steps.size)
        // An empty plan reports nothing.
        val none = mutableListOf<Int>()
        engine.apply(Plan(emptyList()), LogBy.user) { step, _ -> none += step }
        assertTrue(none.isEmpty())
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

    // ---- Security: state files are untrusted input ----

    private fun writeSnapshot(vararg entries: Pair<String, PackageState>) =
        store.writeSnapshot(Snapshot(takenAt = "2026-11-18T10:00:00Z", osBuild = "TEST.BUILD.1", packages = entries.toMap()))

    @Test fun injectedBackgroundModeNeverReachesTheShell() = runBlocking {
        writeSnapshot("com.oculus.metrics" to PackageState(true, 40, "x; y"))
        assertTrue(engine.restoreOne("com.oculus.metrics").ok)
        assertTrue("cmd appops set com.oculus.metrics RUN_ANY_IN_BACKGROUND default" in shell.commands)
        assertTrue(shell.commands.none { "x; y" in it || ";" in it })
        val warning = store.log.readAll().first { it.kind == LogKind.info }
        assertFalse(warning.ok)
        assertTrue("unknown background setting" in warning.detail)
    }

    @Test fun injectedBackgroundModeOnWakeFallsBackToDefault() = runBlocking {
        writeSnapshot("com.oculus.metrics" to PackageState(true, 30, "default;reboot"))
        store.writeApplied(Applied(sleeping = listOf("com.oculus.metrics")))
        shell.state["com.oculus.metrics"] = PackageState(true, 45, "ignore")
        assertTrue(engine.apply(engine.planToggle("com.oculus.metrics", ChangeKind.WAKE), LogBy.user).ok)
        assertEquals(PackageState(true, 30, "default"), shell.state["com.oculus.metrics"])
        assertTrue(shell.commands.none { "reboot" in it })
    }

    @Test fun restoreNeverDisablesOrSleepsAProtectedPackage() = runBlocking {
        writeSnapshot(
            "com.oculus.vrshell" to PackageState(false, Buckets.RESTRICTED, "ignore"),
            "com.oculus.metrics" to PackageState(false, 40, "default"),
        )
        val results = engine.restoreAll(null)
        assertTrue(results.all { it.ok })
        assertTrue(shell.commands.none { it == "pm disable-user --user 0 com.oculus.vrshell" })
        assertTrue(shell.commands.none { it.startsWith("am set-standby-bucket com.oculus.vrshell restricted") })
        assertEquals(PackageState(true, 40, "default"), shell.state["com.oculus.vrshell"])
        assertTrue(results.first { it.change.pkg == "com.oculus.vrshell" }.message.startsWith("Left on"))
        // An unprotected package still goes back to how the snapshot recorded it.
        assertFalse(shell.state.getValue("com.oculus.metrics").enabled)
    }

    @Test fun systemPackagesAreNeverTreatedAsUserApps() = runBlocking {
        val sys = "com.qualcomm.foo"
        shell.state[sys] = PackageState(true, 40, "default")
        val e = DebloatEngine(shell, TestSupport.catalog, store, "TEST.BUILD.1", TestSupport.clock) { false }
        store.writeOverrides(mapOf(sys to Override.SLEEP))
        assertTrue(e.planProfile(Profile.STOCK, installed + sys).changes.none { it.pkg == sys })
        val forged = Plan(listOf(Change(sys, sys, ChangeKind.SLEEP, "x", Risk.LOW, userApp = true)))
        val r = e.apply(forged, LogBy.user)
        assertFalse(r.ok)
        assertEquals(PackageState(true, 40, "default"), shell.state[sys])
        // A caller claiming "user app" is not enough either.
        assertTrue(e.planToggle(sys, ChangeKind.SLEEP, userApp = true).isEmpty)
        assertNotNull(e.setOverride(sys, Override.SLEEP, userApp = true))
        Unit
    }

    @Test fun stalePlanDoesNotUndoANewerChoice() = runBlocking {
        val plan = engine.planProfile(Profile.MINIMAL, installed)
        assertTrue(plan.changes.any { it.pkg == "com.oculus.explore" && it.kind == ChangeKind.DISABLE })
        assertNull(engine.setOverride("com.oculus.explore", Override.KEEP_ON))
        val r = engine.apply(plan, LogBy.profile)
        val step = r.steps.single { it.change.pkg == "com.oculus.explore" }
        assertFalse(step.ok)
        assertEquals(DebloatEngine.STALE_PLAN, step.message)
        assertTrue(shell.state.getValue("com.oculus.explore").enabled)
        assertTrue(shell.commands.none { it.endsWith("com.oculus.explore") && it.startsWith("pm disable") })
        // The rest of the plan still applied.
        assertFalse(shell.state.getValue("com.oculus.store").enabled)
    }

    @Test fun processes() = runBlocking {
        shell.processes = listOf("com.oculus.vrshell", "com.oculus.explore:bg", "com.beatgames.beatsaber")
        assertEquals(2, Parsers.metaProcessCount(engine.processes()!!))
    }

    // ---- Batched reads ----

    private fun sleepingHeadset(n: Int): Pair<FakeShell, DebloatEngine> {
        val names = (1..n).map { "com.oculus.app$it" }
        val sh = FakeShell(names.associateWith { PackageState(true, Buckets.RESTRICTED, "ignore") })
        val st = StateStore(TestSupport.tempDir())
        st.writeApplied(Applied(sleeping = names))
        return sh to DebloatEngine(sh, TestSupport.catalog, st, "TEST.BUILD.1", TestSupport.clock, TestSupport.userApps)
    }

    @Test fun driftCheckOfTenSleepingPackagesTakesThreeRoundTrips() = runBlocking {
        val (sh, eng) = sleepingHeadset(10)
        assertTrue(eng.checkDrift().isEmpty())
        assertTrue(sh.roundTrips <= 3, "round trips: ${sh.roundTrips}")
        // One package woken behind Q2I's back is still found.
        sh.state["com.oculus.app7"] = PackageState(true, Buckets.ACTIVE, "default")
        assertEquals(listOf("com.oculus.app7"), eng.checkDrift().map { it.pkg })
    }

    @Test fun snapshotOfManyPackagesIsBatched() = runBlocking {
        val names = (1..23).map { "com.oculus.app$it" }
        val sh = FakeShell(names.associateWith { PackageState(true, Buckets.RARE, if (it.endsWith("5")) "deny" else "default") })
        val st = StateStore(TestSupport.tempDir())
        val eng = DebloatEngine(sh, TestSupport.catalog, st, "TEST.BUILD.1", TestSupport.clock)
        eng.ensureSnapshot(names.toSet() + "com.not.installed")
        assertTrue(sh.roundTrips <= 3, "round trips: ${sh.roundTrips}")
        val snap = st.readSnapshot()!!.packages
        assertEquals(PackageState(true, Buckets.RARE, "deny"), snap.getValue("com.oculus.app15"))
        assertEquals(PackageState(true, Buckets.RARE, "default"), snap.getValue("com.oculus.app1"))
        // Unknown packages read as before: no bucket, default mode.
        assertEquals(PackageState(true, null, "default"), snap.getValue("com.not.installed"))
    }

    @Test fun cutOffBatchIsAFailureNotDrift() = runBlocking {
        val (sh, eng) = sleepingHeadset(3)
        sh.failOn += "echo '@@Q2I@@END'"
        val e = runCatching { eng.checkDrift() }.exceptionOrNull()
        assertTrue(e is ShellFailure, "expected ShellFailure, got $e")
    }

    @Test fun sleepIsOneRoundTrip() = runBlocking {
        engine.ensureSnapshot(setOf("com.oculus.store"))
        val before = shell.roundTrips
        val r = engine.apply(Plan(listOf(Change("com.oculus.store", "Store", ChangeKind.SLEEP, "test", Risk.LOW))), LogBy.user)
        assertTrue(r.ok)
        assertEquals(1, shell.roundTrips - before)
        assertEquals(PackageState(true, Buckets.RESTRICTED, "ignore"), shell.state.getValue("com.oculus.store"))
    }
}
