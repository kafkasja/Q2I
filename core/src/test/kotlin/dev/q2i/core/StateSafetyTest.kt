package dev.q2i.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Package commands go to a [FakeShell], setprop/getprop to a [PropShell]. */
private class DeviceShell(val pkgs: FakeShell, val props: PropShell = PropShell()) : Shell {
    override suspend fun run(cmd: String): ShellResult =
        if (cmd.startsWith("setprop ") || cmd.startsWith("getprop ")) props.run(cmd) else pkgs.run(cmd)
}

/** A tiny model of the ocms component states. */
private class OcmsShell : Shell {
    val disabled = mutableSetOf<String>()
    val failEnable = mutableSetOf<String>()

    override suspend fun run(cmd: String): ShellResult {
        if (cmd == UpdateCommands.OCMS_DUMP) {
            val text = buildString {
                append("Packages:\n  Package [com.oculus.ocms] (abc):\n    User 0: ceDataInode=1 installed=true\n")
                if (disabled.isNotEmpty()) {
                    append("      disabledComponents:\n")
                    disabled.forEach { append("        com.oculus.ocms" + it.substringAfter('/') + "\n") }
                }
            }
            return ShellResult(0, text)
        }
        val comp = cmd.substringAfterLast(' ')
        return when {
            cmd.startsWith("pm disable ") -> { disabled += comp; ShellResult(0, "") }
            cmd.startsWith("pm default-state ") || cmd.startsWith("pm enable ") ->
                if (comp in failEnable) ShellResult(1, "", "Error") else { disabled -= comp; ShellResult(0, "") }
            else -> ShellResult(127, "", "unknown")
        }
    }
}

/** Regression tests for state safety: concurrency, lost or damaged state files, restore and verification. */
class StateSafetyTest {
    private val pkgs = arrayOf("com.oculus.explore", "com.oculus.store", "com.oculus.socialplatform", "com.oculus.metrics", "com.beatgames.beatsaber")
    private val fake = FakeShell(TestSupport.deviceStates(*pkgs))
    private val dir = TestSupport.tempDir()
    private val store = StateStore(dir)
    private val engine = DebloatEngine(fake, TestSupport.catalog, store, "B", TestSupport.clock, TestSupport.userApps)

    private fun disable(pkg: String) = runBlocking { engine.apply(engine.planToggle(pkg, ChangeKind.DISABLE), LogBy.user) }

    // ---- 1. Snapshot race and lost snapshot entries ----

    @Test fun concurrentAppliesKeepEverySnapshotEntry() = runBlocking {
        val slow = object : Shell {
            override suspend fun run(cmd: String): ShellResult { yield(); delay(5); return fake.run(cmd) }
        }
        val e = DebloatEngine(slow, TestSupport.catalog, store, "B", TestSupport.clock, TestSupport.userApps)
        val a = async(Dispatchers.Default) { e.apply(e.planToggle("com.oculus.explore", ChangeKind.DISABLE), LogBy.user) }
        val b = async(Dispatchers.Default) { e.apply(e.planToggle("com.oculus.metrics", ChangeKind.DISABLE), LogBy.user) }
        assertTrue(a.await().ok)
        assertTrue(b.await().ok)
        assertEquals(setOf("com.oculus.explore", "com.oculus.metrics"), store.readSnapshot()?.packages?.keys)
        e.restoreAll(null)
        assertEquals(true, fake.state["com.oculus.explore"]?.enabled)
        assertEquals(true, fake.state["com.oculus.metrics"]?.enabled)
    }

    @Test fun restoreWithoutSnapshotEntryTurnsBackOn() = runBlocking {
        assertTrue(disable("com.oculus.explore").ok)
        store.writeSnapshot(assertNotNull(store.readSnapshot()).copy(packages = emptyMap()))
        val results = engine.restoreAll(null)
        assertTrue(results.all { it.ok }, results.toString())
        assertEquals(true, fake.state["com.oculus.explore"]?.enabled)
        assertTrue(store.readApplied().disabled.isEmpty())
    }

    @Test fun alreadyChangedStateIsNeverRecordedAsOriginal() = runBlocking {
        fake.state["com.oculus.explore"] = PackageState(false, Buckets.RARE, "default")
        fake.state["com.oculus.metrics"] = PackageState(true, Buckets.RESTRICTED, "ignore")
        store.writeApplied(Applied(disabled = listOf("com.oculus.explore"), sleeping = listOf("com.oculus.metrics")))
        engine.ensureSnapshot(setOf("com.oculus.explore", "com.oculus.metrics", "com.oculus.store"))
        val snap = assertNotNull(store.readSnapshot()).packages
        assertEquals(PackageState(true, Buckets.RARE, "default"), snap["com.oculus.explore"])
        assertEquals(PackageState(true, null, "default"), snap["com.oculus.metrics"])
        assertEquals(PackageState(true, Buckets.RARE, "default"), snap["com.oculus.store"])
    }

    // ---- 2. Partial resume of app updates ----

    @Test fun partialResumeStopsPausingAndKeepsFailedForRetry() = runBlocking {
        val shell = OcmsShell()
        val updDir = TestSupport.tempDir()
        val health = HealthStore(updDir)
        val updates = UpdateStore(TestSupport.tempDir())
        val control = UpdateControl(shell, updates, DebloatEngine(shell, TestSupport.catalog, StateStore(updDir), "B", TestSupport.clock), health, TestSupport.clock)
        assertTrue(control.pauseAppUpdates(Baseline()).ok)
        val job = UpdateCommands.OCMS_AUTO_UPDATE[0]
        shell.failEnable += job
        assertFalse(control.resumeAppUpdates().ok)
        val c = updates.readConfig()
        assertFalse(c.appUpdatesPaused)
        assertEquals(setOf(job), c.components.keys)
        // Not paused any more: nothing is switched off again behind the user's back.
        assertTrue(control.appUpdateDrift().isEmpty())
        shell.failEnable.clear()
        assertTrue(control.resumeAppUpdates().ok)
        assertTrue(shell.disabled.isEmpty())
        assertTrue(updates.readConfig().components.isEmpty())
    }

    @Test fun driftOnlyForRecordedComponents() = runBlocking {
        val shell = OcmsShell()
        val updDir = TestSupport.tempDir()
        val updates = UpdateStore(TestSupport.tempDir())
        val control = UpdateControl(shell, updates, DebloatEngine(shell, TestSupport.catalog, StateStore(updDir), "B", TestSupport.clock), HealthStore(updDir), TestSupport.clock)
        assertTrue(control.pauseAppUpdates(Baseline()).ok)
        val job = UpdateCommands.OCMS_AUTO_UPDATE[0]
        updates.updateConfig { it.copy(components = it.components.filterKeys { k -> k == job }) }
        shell.disabled.clear()
        assertEquals(listOf(job), control.appUpdateDrift())
        assertTrue(control.reapplyAppUpdates(UpdateCommands.OCMS_AUTO_UPDATE, LogBy.boot).ok)
        assertEquals(setOf(job), shell.disabled)
    }

    // ---- 3. Damaged state files ----

    @Test fun writesKeepABackupThatReadsFallBackTo() = runBlocking {
        assertTrue(disable("com.oculus.explore").ok)
        assertTrue(File(dir, "applied.json.bak").isFile)
        File(dir, "applied.json").writeText("")
        assertEquals(listOf("com.oculus.explore"), store.readApplied().disabled)
        val results = engine.restoreAll(null)
        assertTrue(results.all { it.ok })
        assertEquals(true, fake.state["com.oculus.explore"]?.enabled)
    }

    @Test fun damagedFileWithoutBackupIsNeverOverwrittenAndNothingRuns() = runBlocking {
        File(dir, "applied.json").writeText("{ cut off")
        assertFailsWith<StateFileDamaged> { store.readApplied() }
        assertFailsWith<StateFileDamaged> { store.writeApplied(Applied()) }
        val r = disable("com.oculus.explore")
        assertNotNull(r.error)
        assertTrue(fake.commands.none { it.startsWith("pm ") || it.startsWith("am set") })
        assertEquals("{ cut off", File(dir, "applied.json").readText())
        assertEquals(listOf("applied.json"), store.damagedFiles())
    }

    @Test fun damagedOverridesAreNotWipedByTheNextChoice() {
        File(dir, "overrides.json").writeText("not json")
        assertTrue(store.readOverrides().isEmpty())
        assertFailsWith<StateFileDamaged> { store.updateOverrides { it + ("com.oculus.store" to Override.KEEP_ON) } }
        assertEquals("not json", File(dir, "overrides.json").readText())
    }

    @Test fun damagedUpdatesConfigIsNotOverwritten() {
        val d = TestSupport.tempDir()
        val f = File(d, UpdateStore.CONFIG)
        f.writeText("{\"osMode\":\"paused\",")
        val updates = UpdateStore(d)
        assertFailsWith<StateFileDamaged> { updates.updateConfig { it.copy(appUpdatesPaused = true) } }
        assertEquals("{\"osMode\":\"paused\",", f.readText())
        // With a good backup the update goes through and keeps the recorded state.
        File(d, UpdateStore.CONFIG + ".bak").writeText(Json.encodeToString(UpdatesConfig.serializer(), UpdatesConfig(osMode = OsUpdateMode.PAUSED)))
        assertEquals(OsUpdateMode.PAUSED, updates.updateConfig { it.copy(appUpdatesPaused = true) }.osMode)
    }

    @Test fun disableIsRecordedBeforeItRuns() = runBlocking {
        // The command itself never answers: the record must already be there.
        // ... and after that, nothing can be read back either.
        val dropping = object : Shell {
            var lost = false
            override suspend fun run(cmd: String): ShellResult {
                if (cmd.startsWith("pm disable-user")) lost = true
                if (lost) throw java.io.IOException("connection lost")
                return fake.run(cmd)
            }
        }
        val e = DebloatEngine(dropping, TestSupport.catalog, store, "B", TestSupport.clock, TestSupport.userApps)
        val r = e.apply(e.planToggle("com.oculus.explore", ChangeKind.DISABLE), LogBy.user)
        assertFalse(r.ok)
        assertEquals(listOf("com.oculus.explore"), store.readApplied().disabled)
    }

    // ---- 4. Restore everything and game settings ----

    @Test fun restoreAllClearsGameSettings() = runBlocking {
        val shell = DeviceShell(fake)
        val health = HealthStore(dir)
        val perf = PerfEngine(shell, store, health, TestSupport.clock)
        val e = DebloatEngine(shell, TestSupport.catalog, store, "B", TestSupport.clock, TestSupport.userApps)
        perf.applyGlobal(PerfProfile(refreshRate = 90), LogBy.user)
        assertEquals("90", shell.props.props[PerfProp.REFRESH_RATE.key])
        assertTrue(e.apply(e.planToggle("com.oculus.explore", ChangeKind.DISABLE), LogBy.user).ok)
        assertTrue(e.restoreAll(perf).all { it.ok })
        assertNull(shell.props.props[PerfProp.REFRESH_RATE.key])
        assertEquals(Applied(), store.readApplied())
    }

    @Test fun restoreAllKeepsPropsItCouldNotClear() = runBlocking {
        val shell = DeviceShell(fake)
        val perf = PerfEngine(shell, store, HealthStore(dir), TestSupport.clock)
        val e = DebloatEngine(shell, TestSupport.catalog, store, "B", TestSupport.clock, TestSupport.userApps)
        perf.applyGlobal(PerfProfile(refreshRate = 90), LogBy.user)
        shell.props.ignore += PerfProp.REFRESH_RATE.key
        e.restoreAll(perf)
        assertEquals(mapOf(PerfProp.REFRESH_RATE.key to "90"), store.readApplied().props)
        // Without a PerfEngine the props are kept, never silently dropped.
        e.restoreAll(null)
        assertEquals(mapOf(PerfProp.REFRESH_RATE.key to "90"), store.readApplied().props)
    }

    // ---- 5. Two games in a row without a restore in between ----

    @Test fun secondGameKeepsTheFirstGamesPendingProps() = runBlocking {
        val shell = PropShell()
        val health = HealthStore(dir)
        val perf = PerfEngine(shell, store, health, TestSupport.clock)
        health.updatePerf { it.copy(games = mapOf("com.a.game" to PerfProfile(refreshRate = 120), "com.b.game" to PerfProfile(cpuLevel = 4))) }
        perf.applyForGame("com.a.game")
        shell.ignore += PerfProp.REFRESH_RATE.key
        perf.restoreGlobal() // fails: 120 Hz stays set
        shell.ignore.clear()
        perf.applyForGame("com.b.game")
        assertEquals(setOf(PerfProp.REFRESH_RATE.key, PerfProp.CPU_LEVEL.key), health.readPerf().session?.props?.toSet())
        assertTrue(perf.restoreGlobal().all { it.ok })
        assertTrue(shell.props.isEmpty(), shell.props.toString())
        assertFalse(perf.hasPendingRestore())
    }

    // ---- 6. Restore without a usable bucket ----

    @Test fun restoreWakesSleepingPackageWithoutRecordedBucket() = runBlocking {
        fake.state["com.oculus.metrics"] = PackageState(true, Buckets.RESTRICTED, "ignore")
        store.writeSnapshot(Snapshot(takenAt = "T", osBuild = "B", packages = mapOf("com.oculus.metrics" to PackageState(true, Buckets.EXEMPT, "default"))))
        store.writeApplied(Applied(sleeping = listOf("com.oculus.metrics")))
        assertTrue(engine.restoreOne("com.oculus.metrics").ok)
        assertEquals(PackageState(true, Buckets.ACTIVE, "default"), fake.state["com.oculus.metrics"])
    }

    @Test fun restoreLeavesNoRestrictedBucketBehind() = runBlocking {
        // Not recorded as sleeping, but restricted now and nothing usable in the snapshot.
        fake.state["com.oculus.metrics"] = PackageState(true, Buckets.RESTRICTED, "default")
        store.writeSnapshot(Snapshot(takenAt = "T", osBuild = "B", packages = mapOf("com.oculus.metrics" to PackageState(true, null, "default"))))
        assertTrue(engine.restoreOne("com.oculus.metrics").ok)
        assertEquals(Buckets.ACTIVE, fake.state["com.oculus.metrics"]?.bucket)
    }

    // ---- 7. Drift after a Horizon OS update ----

    @Test fun autoReapplyOnlyOnTheVerifiedVersion() {
        val verified = TestSupport.catalog.file.vrosBuild
        assertTrue(engine.mayAutoReapply(verified))
        assertTrue(engine.mayAutoReapply(null))
        assertFalse(engine.mayAutoReapply((verified ?: 0) + 1))
        assertFalse(DebloatEngine(fake, null, store, "B").mayAutoReapply(verified))
    }

    // ---- 8. Catalog protection beats the user-app sleep allowance ----

    @Test fun catalogProtectionWinsOverUserApp() {
        val cat = Catalog.parse(
            """{"schema":1,"osBuild":"B","packages":[{"id":"com.example.game","label":"Game","category":"other",
               "description":"","risk":"low","protected":true,"allowed":["sleep"],"profiles":{}}]}""",
        )
        val e = DebloatEngine(fake, cat, store, "B", TestSupport.clock, isUserApp = { true })
        assertEquals(DebloatEngine.PROTECTED, e.refusal(Change("com.example.game", "Game", ChangeKind.SLEEP, "", Risk.LOW, userApp = true)))
        // An unlisted user app may still be slept.
        assertNull(e.refusal(Change("com.example.other", "Other", ChangeKind.SLEEP, "", Risk.LOW, userApp = true)))
    }

    // ---- 9. Background ranking and the user's own choices ----

    @Test fun rankerNeverOffersAppsWithAUserChoice() {
        val list = BackgroundRanker.rank(Fixtures.checkin, emptySet(), { null }, emptySet(), overridden = setOf("com.oculus.ocms"), limit = 50)
        val ocms = list.first { "com.oculus.ocms" in it.packages }
        assertNull(ocms.sleepablePkg)
        assertEquals(BackgroundRanker.USER_CHOICE_TEXT, ocms.whyNot)
        assertEquals(setOf("com.oculus.store"), DebloatEngine(fake, TestSupport.catalog, store, "B").also {
            assertNull(it.setOverride("com.oculus.store", Override.KEEP_ON))
        }.overriddenPackages())
    }

    @Test fun undoSleepPutsThePreviousChoiceBack() = runBlocking {
        val health = HealthStore(dir)
        val shell = DeviceShell(fake)
        val debloat = DebloatEngine(shell, TestSupport.catalog, store, "B", TestSupport.clock)
        val opt = OptimizationEngine(shell, debloat, health, PerfEngine(shell, store, health, TestSupport.clock), TestSupport.clock)
        assertNull(debloat.setOverride("com.oculus.explore", Override.KEEP_ON))
        assertTrue(opt.sleepBackground(listOf("com.oculus.explore"), emptySet(), Baseline()).ok)
        assertEquals(Override.SLEEP, store.readOverrides()["com.oculus.explore"])
        assertTrue(opt.undoSleepBackground().ok)
        assertEquals(Override.KEEP_ON, store.readOverrides()["com.oculus.explore"])
    }

    // ---- 10. Verifying what the headset actually did ----

    @Test fun disableThatDidNotTakeIsNotRecorded() = runBlocking {
        fake.ignoreOn += "pm disable-user"
        val r = disable("com.oculus.explore")
        assertFalse(r.ok)
        assertTrue(store.readApplied().disabled.isEmpty())
        assertNull(store.readOverrides()["com.oculus.explore"])
    }

    @Test fun withoutStateLineTheDisabledListIsReadAgain() = runBlocking {
        fake.pmPrintsState = false
        assertTrue(disable("com.oculus.explore").ok)
        assertEquals(listOf("com.oculus.explore"), store.readApplied().disabled)
        fake.ignoreOn += "pm disable-user"
        assertFalse(disable("com.oculus.metrics").ok)
        assertEquals(listOf("com.oculus.explore"), store.readApplied().disabled)
    }

    @Test fun timeoutRecordsWhatActuallyHappened() = runBlocking {
        fake.timeoutAfter += "pm disable-user"
        val r = disable("com.oculus.explore")
        assertTrue(r.ok, r.toString())
        assertEquals(false, fake.state["com.oculus.explore"]?.enabled)
        assertEquals(listOf("com.oculus.explore"), store.readApplied().disabled)

        fake.timeoutAfter += "pm enable"
        assertTrue(engine.apply(engine.planToggle("com.oculus.explore", ChangeKind.ENABLE), LogBy.user).ok)
        assertTrue(store.readApplied().disabled.isEmpty())
    }

    @Test fun halfDoneSleepStaysRecordedForUndo() = runBlocking {
        fake.timeoutAfter += "am set-standby-bucket"
        val r = engine.apply(engine.planToggle("com.oculus.metrics", ChangeKind.SLEEP), LogBy.user)
        assertFalse(r.ok)
        assertEquals(Buckets.RESTRICTED, fake.state["com.oculus.metrics"]?.bucket)
        assertEquals(listOf("com.oculus.metrics"), store.readApplied().sleeping)
        assertTrue(engine.restoreOne("com.oculus.metrics").ok)
        assertEquals(Buckets.RARE, fake.state["com.oculus.metrics"]?.bucket)
    }
}
