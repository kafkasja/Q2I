package dev.q2i.core

import kotlinx.coroutines.runBlocking
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** FakeShell plus the few commands the optimization engine sends. Commands containing a [dropOn] text throw (connection lost). */
class OptShell(private val base: FakeShell) : Shell {
    val commands = mutableListOf<String>()
    val dropOn = mutableSetOf<String>()
    var whitelist = "system-excidle,com.oculus.ocms,10009\nsystem,com.oculus.ocms,10009\nsystem,com.oculus.horizon,10031\n"

    override suspend fun run(cmd: String): ShellResult {
        commands += cmd
        if (dropOn.any { it in cmd }) throw IOException("connection lost")
        return when {
            cmd.startsWith("rm -rf -- ") -> ShellResult(0, "")
            cmd == OptCommands.TRIM_CACHES -> ShellResult(0, "")
            cmd.startsWith("dumpsys deviceidle whitelist -") -> {
                whitelist = whitelist.lines().filterNot { "com.oculus.ocms" in it }.joinToString("\n")
                ShellResult(0, "Removed: com.oculus.ocms\n")
            }
            cmd == DiagCommand.IDLE_WHITELIST.cmd -> ShellResult(0, whitelist)
            cmd.startsWith("cmd deviceidle sys-whitelist +") -> ShellResult(0, "")
            else -> base.run(cmd)
        }
    }
}

class OptimizationEngineTest {
    private val fake = FakeShell(TestSupport.deviceStates("com.oculus.explore", "com.oculus.store", "com.oculus.vrshell"))
    private val shell = OptShell(fake)
    private val dir = TestSupport.tempDir()
    private val store = StateStore(dir)
    private val health = HealthStore(dir)
    private val debloat = DebloatEngine(shell, TestSupport.catalog, store, "TEST.BUILD.1", TestSupport.clock)
    private val perf = PerfEngine(shell, store, health, TestSupport.clock)
    private val engine = OptimizationEngine(shell, debloat, health, perf, TestSupport.clock)
    private val now = TestSupport.now.epochSecond

    private fun cards(s: DiagnosticsSnapshot = Fixtures.snapshot()) = engine.evaluate(s, emptyList(), null)
    private fun List<OptimizationCard>.of(id: OptId) = first { it.def.id == id }

    @Test fun fixtureSnapshot() {
        val cards = cards()
        val top = engine.top(cards)
        assertEquals(OptId.AUTO_SLEEP, top.first().def.id)
        assertEquals(1, top.first().priority)
        assertEquals("Your headset stays awake for 4 hours after you take it off", top.first().headline)
        assertEquals("Open Power settings", top.first().primaryLabel)
        assertTrue(top.size <= 3)
        assertTrue(cards.none { it.def.id == OptId.PROXIMITY_WARNING })
        assertTrue(cards.none { it.def.id == OptId.DOZE_ALLOWLIST_OCMS })
        assertEquals(cards.sortedBy { it.priority }, cards)

        assertEquals(OptStatus.AVAILABLE, cards.of(OptId.AUTO_UPDATE_APPS).status)
        assertTrue("14 min a day" in cards.of(OptId.AUTO_UPDATE_APPS).body)
        assertEquals("4.6 GB of temporary app files", cards.of(OptId.CLEAR_CACHES).headline)
        assertEquals(OptStatus.NOT_NEEDED, cards.of(OptId.SLEEP_BACKGROUND).status) // nothing sleepable in the fixture
        assertEquals(OptStatus.NOT_NEEDED, cards.of(OptId.CLEAN_FILES).status)
        assertEquals(OptStatus.AVAILABLE, cards.of(OptId.PERF_PROFILE).status)

        val experimental = cards(Fixtures.snapshot(showExperimental = true)).of(OptId.DOZE_ALLOWLIST_OCMS)
        assertEquals(OptStatus.AVAILABLE, experimental.status)
    }

    @Test fun copyAvoidsJargon() {
        val all = cards(Fixtures.snapshot(showExperimental = true))
        val text = all.joinToString(" ") { "${it.headline} ${it.body} ${it.primaryLabel} ${it.undoLabel} ${it.def.title} ${it.def.revertText}" }.lowercase()
        for (word in listOf("wakelock", "doze", "uid", "bucket")) assertFalse(word in text, word)
    }

    @Test fun sleepableOffendersAreOffered() {
        val offenders = BackgroundRanker.rank(Fixtures.checkin, emptySet(), { if (it == "com.oculus.ocms") null else "no" }, emptySet())
        val card = cards(Fixtures.snapshot().copy(offenders = offenders, exempt = emptySet())).of(OptId.SLEEP_BACKGROUND)
        assertEquals(OptStatus.AVAILABLE, card.status)
        assertEquals("1 app keeps working in the background", card.headline)
        assertEquals(listOf("com.oculus.ocms"), card.offenders.map { it.sleepablePkg })
    }

    @Test fun withoutBridgeOrFileAccess() {
        val cards = cards(Fixtures.snapshot(bridge = false).copy(sharedFiles = null, vrPower = null))
        assertEquals(OptStatus.NEEDS_BRIDGE, cards.of(OptId.CLEAR_CACHES).status)
        assertEquals(OptStatus.NEEDS_BRIDGE, cards.of(OptId.PERF_PROFILE).status)
        assertEquals(OptStatus.UNKNOWN, cards.of(OptId.AUTO_SLEEP).status)
        assertEquals("Open Power settings", cards.of(OptId.AUTO_SLEEP).primaryLabel)
        val files = cards.of(OptId.CLEAN_FILES)
        assertEquals(OptStatus.NEEDS_PERMISSION, files.status)
        assertEquals("Run the PC setup again to allow file access.", files.body)
    }

    @Test fun proximityWarning() {
        val s = Fixtures.snapshot().copy(rc = RcProps(disableAutosleep = false, setProximityClose = true))
        val first = cards(s).first()
        assertEquals(OptId.PROXIMITY_WARNING, first.def.id)
        assertEquals(0, first.priority)
        assertNull(first.undoLabel)
    }

    @Test fun autoSleepGuidedFlow() {
        val baseline = engine.baseline(Fixtures.snapshot(), emptyList(), null)
        assertEquals(Fixtures.checkin.batteryRealtimeMs, baseline.checkin?.batteryRealtimeMs)
        val started = engine.startGuided(OptId.AUTO_SLEEP, "14400000", baseline)
        assertEquals(RecordStatus.APPLIED, started.status)
        // Still 4 hours: not verified, card stays available.
        assertNull(engine.verifyGuided(OptId.AUTO_SLEEP, Fixtures.snapshot()))
        assertEquals(OptStatus.AVAILABLE, cards().of(OptId.AUTO_SLEEP).status)

        val fixed = Fixtures.snapshot().let { it.copy(vrPower = it.vrPower?.copy(autoSleepMs = 300_000)) }
        val done = assertNotNull(engine.verifyGuided(OptId.AUTO_SLEEP, fixed))
        assertEquals(RecordStatus.DONE, done.status)
        assertEquals("300000", done.settingAfter)
        val card = cards(fixed).of(OptId.AUTO_SLEEP)
        assertEquals(OptStatus.APPLIED, card.status)
        assertEquals("Auto sleep is now 5 minutes", card.headline)
        assertTrue(card.body.startsWith("It was 4 hours before."))

        // The user changed it back: available again; the app then marks the record reverted.
        assertEquals(OptStatus.AVAILABLE, cards().of(OptId.AUTO_SLEEP).status)
        assertEquals(RecordStatus.REVERTED, engine.markReverted(OptId.AUTO_SLEEP)?.status)
        assertTrue(store.log.readAll().all { it.ok })
    }

    @Test fun sleepBackgroundGoesThroughDebloatEngine() = runBlocking {
        val r = engine.sleepBackground(listOf("com.oculus.explore"), emptySet(), Baseline())
        assertTrue(r.ok, r.message)
        assertTrue("am set-standby-bucket com.oculus.explore restricted" in fake.commands)
        assertEquals(listOf("com.oculus.explore"), health.readOptimizations().current(OptId.SLEEP_BACKGROUND)?.packages)
        assertEquals(listOf("com.oculus.explore"), store.readApplied().sleeping)
        assertEquals(Override.SLEEP, store.readOverrides()["com.oculus.explore"])
        assertEquals(OptStatus.APPLIED, cards().of(OptId.SLEEP_BACKGROUND).status.let { if (it == OptStatus.MEASURING) OptStatus.APPLIED else it })

        val undo = engine.undoSleepBackground()
        assertTrue(undo.ok, undo.message)
        assertEquals(RecordStatus.REVERTED, health.readOptimizations().current(OptId.SLEEP_BACKGROUND)?.status)
        assertEquals(Buckets.RARE, fake.state["com.oculus.explore"]?.bucket)
        assertTrue(store.readApplied().sleeping.isEmpty())
        // Undoing an optimization returns the app to its profile; it does not become "keep on".
        assertNull(store.readOverrides()["com.oculus.explore"])
    }

    @Test fun undoSleepKeepsOtherChoices() = runBlocking {
        assertNull(debloat.setOverride("com.oculus.store", Override.KEEP_ON))
        assertTrue(engine.sleepBackground(listOf("com.oculus.explore"), emptySet(), Baseline()).ok)
        assertTrue(engine.undoSleepBackground().ok)
        assertEquals(mapOf("com.oculus.store" to Override.KEEP_ON), store.readOverrides())
    }

    @Test fun protectedPackageSendsNothing() = runBlocking {
        val r = engine.sleepBackground(listOf("com.oculus.vrshell"), emptySet(), Baseline())
        assertFalse(r.ok)
        assertTrue(DebloatEngine.PROTECTED in r.message)
        assertTrue(shell.commands.isEmpty())
        assertNull(health.readOptimizations().current(OptId.SLEEP_BACKGROUND))
    }

    @Test fun deleteLeftoversRefusesInstalledAndSelf() = runBlocking {
        fun item(pkg: String) = CleanupItem("leftover:data:$pkg", pkg, 2_000_000, null, false, CleanupKind.LEFTOVER, null, FolderSize(AndroidRoot.DATA, pkg, 2_000_000))
        val r = engine.deleteLeftovers(listOf(item("com.installed.app"), item("dev.q2i"), item("com.old.app")), setOf("com.installed.app")) { null }
        assertFalse(r.ok)
        assertEquals(listOf("rm -rf -- /sdcard/Android/data/com.old.app"), shell.commands)
        val rec = assertNotNull(r.record)
        assertEquals(listOf("data/com.old.app"), rec.packages)
        assertEquals(2_000_000L, rec.freedBytes)
        assertTrue("com.installed.app: the app is installed" in r.message)
    }

    @Test fun deleteLeftoversWhenConnectionDrops() = runBlocking {
        fun item(pkg: String) = CleanupItem("leftover:obb:$pkg", pkg, 5_000_000, null, false, CleanupKind.LEFTOVER, null, FolderSize(AndroidRoot.OBB, pkg, 5_000_000))
        shell.dropOn += "com.second.app"
        val r = engine.deleteLeftovers(listOf(item("com.first.app"), item("com.second.app")), emptySet()) { null }
        assertFalse(r.ok)
        assertTrue("Deleted 1 folder" in r.message)
        assertTrue("Android/obb/com.second.app" in r.message)
        assertEquals(listOf("obb/com.first.app"), r.record?.packages)
    }

    @Test fun commandGuards() {
        assertFailsWith<IllegalArgumentException> { OptCommands.dozeRemove("com.oculus.horizon") }
        assertFailsWith<IllegalArgumentException> { OptCommands.dozeRestore("com.oculus.horizon") }
        assertFailsWith<IllegalArgumentException> { OptCommands.removeFolder(AndroidRoot.DATA, "dev.q2i") }
        assertFailsWith<IllegalArgumentException> { OptCommands.removeFolder(AndroidRoot.DATA, "../x") }
        assertEquals("dumpsys deviceidle whitelist -com.oculus.ocms", OptCommands.dozeRemove("com.oculus.ocms"))
        assertEquals("cmd deviceidle sys-whitelist +com.oculus.ocms", OptCommands.dozeRestore("com.oculus.ocms"))
    }

    @Test fun clearCachesRecordsFreedBytes() = runBlocking {
        var free = 100L
        val r = engine.clearCaches { free.also { free += 4_400_000_000 } }
        assertTrue(r.ok)
        assertEquals(4_400_000_000L, r.record?.freedBytes)
        assertEquals("Freed 4.4 GB", r.message)
        assertEquals("Freed 4.4 GB on 18 Nov", cards().of(OptId.CLEAR_CACHES).effect?.text)
    }

    @Test fun dozeApplyAndRevert() = runBlocking {
        val r = engine.applyDozeRemoval(Baseline())
        assertTrue(r.ok, r.message)
        val cards = cards(Fixtures.snapshot(showExperimental = true))
        assertTrue(cards.of(OptId.DOZE_ALLOWLIST_OCMS).status in setOf(OptStatus.APPLIED, OptStatus.MEASURING))
        val undo = engine.revertDozeRemoval()
        assertTrue(undo.ok)
        assertTrue("cmd deviceidle sys-whitelist +com.oculus.ocms" in shell.commands)
        assertEquals(RecordStatus.REVERTED, health.readOptimizations().current(OptId.DOZE_ALLOWLIST_OCMS)?.status)
        assertFalse(engine.revertDozeRemoval().ok)
    }

    @Test fun idleDrainEffectWaitsForSixHours() {
        val applied = now - 10 * 3600
        health.append(OptimizationRecord(OptId.AUTO_SLEEP, RecordStatus.DONE, java.time.Instant.ofEpochSecond(applied).toString(), before = Baseline(0.5, 30.0)))
        fun samples(hours: Int) = (0..hours).map { sample(applied + 1800 + it * 3600L, cc = 2_000_000L - it * 3_000L) }
        val waiting = assertNotNull(engine.effect(OptId.AUTO_SLEEP, samples(2), emptyList(), null, 3317.0))
        assertEquals(EffectState.WAITING, waiting.state)
        assertEquals("Measuring: 2.0 of 6 hours collected", waiting.text)
        val ready = assertNotNull(engine.effect(OptId.AUTO_SLEEP, samples(8), emptyList(), null, 3317.0))
        assertEquals(EffectState.READY, ready.state)
        assertEquals("Idle drain 0.50 → 0.09 %/h", ready.text)
    }

    @Test fun checkinEffect() {
        val report = Fixtures.checkin
        fun record(storedHours: Double) = OptimizationRecord(
            OptId.DOZE_ALLOWLIST_OCMS, RecordStatus.APPLIED, TestSupport.now.toString(), packages = listOf("com.oculus.ocms"),
            before = Baseline(checkin = CheckinTotals((storedHours * 3_600_000).toLong(), 500, 100, 1_000_000, mapOf(10009 to UidTotals(400_000, 600_000, 3)))),
        )
        health.append(record(20.0)) // 5.55 h after
        assertEquals(EffectState.WAITING, engine.effect(OptId.DOZE_ALLOWLIST_OCMS, emptyList(), null, report, 3317.0)?.state)
        health.append(record(18.0)) // 7.55 h after
        val ready = assertNotNull(engine.effect(OptId.DOZE_ALLOWLIST_OCMS, emptyList(), null, report, 3317.0))
        assertEquals(EffectState.READY, ready.state)
        assertEquals("min/day", ready.unit)
        assertEquals("Background time 22 → 30 min a day", ready.text)
        // Not enough history before the change.
        health.append(record(2.0))
        assertEquals(EffectState.NO_BASELINE, engine.effect(OptId.DOZE_ALLOWLIST_OCMS, emptyList(), null, report, 3317.0)?.state)
    }
}
