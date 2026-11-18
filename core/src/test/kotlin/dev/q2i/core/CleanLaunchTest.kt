package dev.q2i.core

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CleanLaunchTest {
    private val lru = DiagParsers.lru(javaClass.getResource("/diag/lru.txt")!!.readText())

    private fun entry(id: String, risk: Risk, category: String = "other", protected: Boolean = false, allowed: List<Allowed> = listOf(Allowed.SLEEP)) =
        CatalogEntry(id = id, category = category, risk = risk, protected = protected, allowed = allowed)

    private val catalog = Catalog(
        CatalogFile(
            schema = 1,
            packages = listOf(
                entry("com.oculus.store", Risk.MEDIUM, "store", allowed = listOf(Allowed.DISABLE, Allowed.SLEEP)),
                entry("com.oculus.guidebook", Risk.LOW, "promotions"),
                entry("com.oculus.horizon", Risk.CRITICAL, "system", protected = true, allowed = emptyList()),
                entry("com.oculus.vrshell", Risk.LOW),
                entry("com.oculus.horizonmediaplayer", Risk.LOW, "media"),
                entry("com.oculus.socialplatform", Risk.HIGH, "social"),
                entry("com.oculus.panelapp.settings", Risk.LOW, "system"),
            ),
        ),
    )

    private val userApp: (String) -> Boolean = { it == "com.example.desktop" }
    private val settings = CleanLaunchSettings(enabled = true)

    private fun running(vararg pkgs: String) = pkgs.map { LruEntry("cch+5", "CEM", 1, it) }

    @Test fun planStopsOptionalMetaAppsOnly() {
        val plan = CleanLaunch.plan(lru, "com.AEXLAB.VAIL", settings, catalog, userApp)
        // store (medium) + guidebook (low); horizon is critical, vrshell hard-protected, socialplatform high,
        // panelapp.settings in a kept category, horizonmediaplayer on the never list.
        assertEquals(listOf("com.oculus.guidebook", "com.oculus.store"), plan.stop.map { it.pkg })
        assertTrue(plan.stop.all { it.reason == StopReason.META_APP })
        assertTrue(plan.closeIdle)
    }

    @Test fun planNeverStopsNeverList() {
        val plan = CleanLaunch.plan(running("com.oculus.horizonmediaplayer", "com.oculus.horizon"), "x.y", settings, catalog, userApp)
        assertTrue(plan.stop.isEmpty())
        assertFalse(CleanLaunch.mayStop("com.oculus.horizonmediaplayer", "x.y"))
    }

    @Test fun planSkipsTarget() {
        val plan = CleanLaunch.plan(running("com.oculus.store"), "com.oculus.store", settings, catalog, userApp)
        assertTrue(plan.stop.isEmpty())
    }

    @Test fun planSkipsQ2I() {
        val plan = CleanLaunch.plan(running("dev.q2i"), "x.y", settings.copy(alsoStop = listOf("dev.q2i")), catalog) { true }
        assertTrue(plan.stop.isEmpty())
    }

    @Test fun planYourChoiceOnlyUserApps() {
        val s = settings.copy(stopMetaApps = false, alsoStop = listOf("com.example.desktop", "com.oculus.store"))
        val plan = CleanLaunch.plan(running("com.example.desktop", "com.oculus.store"), "x.y", s, catalog) { true }
        assertEquals(listOf(StopItem("com.example.desktop", StopReason.YOUR_CHOICE)), plan.stop)
    }

    @Test fun planOnlyRunning() {
        val s = settings.copy(alsoStop = listOf("com.example.desktop"))
        val plan = CleanLaunch.plan(running("com.oculus.store"), "x.y", s, catalog, userApp)
        assertEquals(listOf("com.oculus.store"), plan.stop.map { it.pkg })
    }

    @Test fun planWithoutCatalogOnlyYourChoice() {
        val s = settings.copy(alsoStop = listOf("com.example.desktop"))
        val plan = CleanLaunch.plan(running("com.example.desktop", "com.oculus.store"), "x.y", s, null, userApp)
        assertEquals(listOf("com.example.desktop"), plan.stop.map { it.pkg })
    }

    @Test fun planIgnoresInvalidNames() {
        val plan = CleanLaunch.plan(running("bad;name", "com.example.desktop"), "x.y", settings.copy(alsoStop = listOf("bad;name", "com.example.desktop")), catalog) { true }
        assertEquals(listOf("com.example.desktop"), plan.stop.map { it.pkg })
    }

    @Test fun engineRechecksProtection() = runBlocking {
        val shell = FakeShell()
        val engine = CleanLaunchEngine(shell, StateStore(TestSupport.tempDir()), TestSupport.clock)
        val plan = CleanLaunchPlan(
            listOf(
                StopItem("com.oculus.vrshell", StopReason.META_APP),
                StopItem("com.oculus.horizon", StopReason.META_APP),
                StopItem("com.oculus.store", StopReason.META_APP),
            ),
            closeIdle = false,
        )
        val r = engine.run(plan, "x.y", { null }, settleMs = 0)
        assertTrue(shell.commands.none { it.contains("vrshell") || it.contains("com.oculus.horizon") })
        assertEquals(listOf("am force-stop com.oculus.store"), shell.commands)
        assertEquals(listOf("com.oculus.vrshell", "com.oculus.horizon"), r.failed)
        assertEquals(listOf("com.oculus.store"), r.stopped)
    }

    @Test fun engineMeasuresMemory() = runBlocking {
        val shell = FakeShell()
        val store = StateStore(TestSupport.tempDir())
        val engine = CleanLaunchEngine(shell, store, TestSupport.clock)
        val readings = ArrayDeque(listOf(1000L, 1500L))
        val r = engine.run(CleanLaunchPlan(listOf(StopItem("com.oculus.store", StopReason.META_APP)), true), "x.y", { readings.removeFirst() }, settleMs = 0)
        assertEquals(500L, r.freedBytes)
        assertTrue(r.idleClosed)
        assertTrue(Commands.KILL_ALL in shell.commands)
        val log = store.log.readAll().single()
        assertEquals(LogKind.info, log.kind)
        assertEquals("x.y", log.pkg)
        assertTrue(log.detail.startsWith("Clean launch: closed 1 app and idle background apps; free memory"), log.detail)
        assertTrue(log.ok)
    }

    @Test fun engineReportsFailures() = runBlocking {
        val shell = FakeShell().apply { failOn += "am force-stop com.oculus.store"; failOn += Commands.KILL_ALL }
        val store = StateStore(TestSupport.tempDir())
        val r = CleanLaunchEngine(shell, store, TestSupport.clock)
            .run(CleanLaunchPlan(listOf(StopItem("com.oculus.store", StopReason.META_APP)), true), "x.y", { null }, settleMs = 0)
        assertEquals(listOf("com.oculus.store"), r.failed)
        assertFalse(r.idleClosed)
        assertEquals(null, r.freedBytes)
        assertFalse(store.log.readAll().single().ok)
    }

    @Test fun engineNoDelayWhenNothingRan() = runBlocking {
        val shell = FakeShell()
        val t0 = System.nanoTime()
        // A huge settle time would hang the test if it were used for an empty plan.
        val r = CleanLaunchEngine(shell, StateStore(TestSupport.tempDir()), TestSupport.clock)
            .run(CleanLaunchPlan(emptyList(), false), "x.y", { 5L }, settleMs = 60_000)
        assertTrue(System.nanoTime() - t0 < 10_000_000_000)
        assertTrue(shell.commands.isEmpty())
        assertEquals(0L, r.freedBytes)
    }

    @Test fun commandsValidate() {
        assertEquals("am force-stop com.oculus.store", Commands.forceStop("com.oculus.store"))
        assertTrue(runCatching { Commands.forceStop("a; reboot") }.isFailure)
        assertFalse(Commands.isValidPackage("a b"))
    }
}
