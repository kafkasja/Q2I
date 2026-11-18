package dev.q2i.core

import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Maps exact command lines to results (queued results are used once, in order) and records every command. */
private class ScriptedShell : Shell {
    val commands = mutableListOf<String>()
    private val queued = mutableMapOf<String, ArrayDeque<ShellResult>>()
    val fixed = mutableMapOf<String, ShellResult>()
    val throwOn = mutableSetOf<String>()

    fun queue(cmd: String, vararg results: ShellResult) {
        queued.getOrPut(cmd) { ArrayDeque() }.addAll(results)
    }

    override suspend fun run(cmd: String): ShellResult {
        commands += cmd
        if (cmd in throwOn) throw IOException("connection lost")
        queued[cmd]?.removeFirstOrNull()?.let { return it }
        return fixed[cmd] ?: ShellResult(127, "", "unknown command")
    }
}

class UpdateControlTest {
    private val shell = ScriptedShell()
    private val dir = TestSupport.tempDir()
    private val mirror = File(TestSupport.tempDir(), "state")
    private val state = StateStore(dir)
    private val health = HealthStore(dir)
    private val debloat = DebloatEngine(shell, TestSupport.catalog, state, "TEST.BUILD.1", TestSupport.clock)
    private val store = UpdateStore(TestSupport.tempDir(), mirror)
    private val control = UpdateControl(shell, store, debloat, health, TestSupport.clock)

    private val job = "com.oculus.ocms/.updates.auto.AutoUpdateJobService"
    private val charging = "com.oculus.ocms/.updates.auto.AutoUpdateWhenChargingJobService"
    private val screenOff = "com.oculus.ocms/.updates.auto.AutoUpdateOnScreenOffAlarmReceiver"
    private val ok = ShellResult(0, "")
    private val fail = ShellResult(1, "", "Error: failed")

    private fun dump(vararg disabled: String) = ShellResult(
        0,
        buildString {
            appendLine("  Package [com.oculus.ocms] (1):")
            appendLine("    User 0: installed=true enabled=0")
            appendLine("      disabledComponents:")
            disabled.forEach { appendLine("        com.oculus.ocms" + it.substringAfter('/')) }
            appendLine("  Queries:")
        },
    )

    private val fixtureDump = ShellResult(0, Fixtures.text("ocms-components.txt"))
    private fun records(id: OptId) = health.readOptimizations().records.filter { it.id == id }
    private fun logs() = state.log.readAll()

    @Test fun pauseOsAndResumeOs() = runBlocking {
        val r = control.pauseOs(Baseline())
        assertTrue(r.ok)
        val c = store.readConfig()
        assertEquals(OsUpdateMode.PAUSED, c.osMode)
        assertEquals(TestSupport.now.toString(), c.pausedSince)
        assertEquals("2026-12-18T12:00:00Z", c.remindAfter)
        val rec = records(OptId.PAUSE_OS_UPDATES).single()
        assertEquals(RecordStatus.APPLIED, rec.status)
        assertEquals(listOf("com.oculus.updater"), rec.packages)
        assertTrue("\"pause_os_updates\"" in File(dir, "optimizations.json").readText())
        assertTrue(shell.commands.isEmpty())
        assertTrue(File(mirror, UpdateStore.CONFIG).isFile)

        assertTrue(control.resumeOs().ok)
        assertEquals(OsUpdateMode.OFF, store.readConfig().osMode)
        assertEquals(RecordStatus.REVERTED, health.readOptimizations().current(OptId.PAUSE_OS_UPDATES)?.status)
    }

    @Test fun pauseAppUpdatesDisablesOnlyWhatIsOn() = runBlocking {
        shell.queue(UpdateCommands.OCMS_DUMP, fixtureDump, dump(job, charging, screenOff))
        shell.fixed[UpdateCommands.disable(charging)] = ok
        shell.fixed[UpdateCommands.disable(screenOff)] = ok
        val r = control.pauseAppUpdates(Baseline())
        assertTrue(r.ok, r.message)
        assertEquals(
            listOf(UpdateCommands.disable(charging), UpdateCommands.disable(screenOff)),
            shell.commands.filter { it.startsWith("pm ") },
        )
        assertEquals("pm disable --user 0 $charging", UpdateCommands.disable(charging))
        val c = store.readConfig()
        assertTrue(c.appUpdatesPaused)
        assertEquals(mapOf(job to ComponentState.DISABLED, charging to ComponentState.DEFAULT, screenOff to ComponentState.DEFAULT), c.components)
        val rec = records(OptId.AUTO_UPDATE_APPS).single()
        assertEquals(RecordStatus.APPLIED, rec.status)
        assertEquals(listOf("com.oculus.ocms"), rec.packages)
        Unit
    }

    @Test fun resumeAppUpdatesRestoresOriginals() = runBlocking {
        shell.queue(UpdateCommands.OCMS_DUMP, fixtureDump, dump(job, charging, screenOff))
        shell.fixed[UpdateCommands.disable(charging)] = ok
        shell.fixed[UpdateCommands.disable(screenOff)] = ok
        assertTrue(control.pauseAppUpdates(Baseline()).ok)
        shell.commands.clear()
        shell.fixed[UpdateCommands.defaultState(charging)] = ok
        shell.fixed[UpdateCommands.defaultState(screenOff)] = ok
        val r = control.resumeAppUpdates()
        assertTrue(r.ok, r.message)
        assertEquals(
            setOf("pm default-state --user 0 $charging", "pm default-state --user 0 $screenOff"),
            shell.commands.toSet(),
        )
        assertEquals(2, shell.commands.size)
        val c = store.readConfig()
        assertTrue(c.components.isEmpty())
        assertFalse(c.appUpdatesPaused)
        assertEquals(RecordStatus.REVERTED, health.readOptimizations().current(OptId.AUTO_UPDATE_APPS)?.status)
    }

    @Test fun unknownComponentInFileNeverRuns() = runBlocking {
        val evil = "com.oculus.ocms/.Evil;reboot"
        store.updateConfig { it.copy(appUpdatesPaused = true, components = mapOf(evil to ComponentState.DEFAULT, charging to ComponentState.ENABLED)) }
        shell.fixed[UpdateCommands.enable(charging)] = ok
        val r = control.resumeAppUpdates()
        assertTrue(r.ok, r.message)
        assertTrue(shell.commands.none { "Evil" in it || "reboot" in it })
        assertEquals(listOf("pm enable --user 0 $charging"), shell.commands)
        assertTrue(store.readConfig().components.isEmpty())
    }

    @Test fun partialFailureKeepsUndo() = runBlocking {
        shell.queue(UpdateCommands.OCMS_DUMP, fixtureDump, dump(job, charging))
        shell.fixed[UpdateCommands.disable(charging)] = ok
        shell.fixed[UpdateCommands.disable(screenOff)] = fail
        val r = control.pauseAppUpdates(Baseline())
        assertFalse(r.ok)
        assertTrue("AutoUpdateOnScreenOffAlarmReceiver" in r.message, r.message)
        val c = store.readConfig()
        assertTrue(c.appUpdatesPaused)
        assertEquals(3, c.components.size)
        assertTrue(records(OptId.AUTO_UPDATE_APPS).isEmpty())
        assertTrue(logs().any { it.kind == LogKind.error && !it.ok })
    }

    @Test fun connectionLostDuringPauseKeepsUndo() = runBlocking {
        shell.queue(UpdateCommands.OCMS_DUMP, fixtureDump)
        shell.fixed[UpdateCommands.disable(charging)] = ok
        shell.throwOn += UpdateCommands.disable(screenOff)
        // The verifying dump fails too (queue empty -> unknown command).
        val r = control.pauseAppUpdates(Baseline())
        assertFalse(r.ok)
        val c = store.readConfig()
        assertTrue(c.appUpdatesPaused)
        assertEquals(3, c.components.size)
        assertTrue(records(OptId.AUTO_UPDATE_APPS).isEmpty())
    }

    @Test fun everyDisableFailingForgetsOriginals() = runBlocking {
        shell.queue(UpdateCommands.OCMS_DUMP, fixtureDump, fixtureDump)
        shell.fixed[UpdateCommands.disable(charging)] = fail
        shell.fixed[UpdateCommands.disable(screenOff)] = fail
        val r = control.pauseAppUpdates(Baseline())
        assertFalse(r.ok)
        val c = store.readConfig()
        assertFalse(c.appUpdatesPaused)
        assertTrue(c.components.isEmpty())
        assertTrue(records(OptId.AUTO_UPDATE_APPS).isEmpty())
    }

    @Test fun onlyConstantComponents() {
        assertFailsWith<IllegalArgumentException> { UpdateCommands.disable("com.oculus.ocms/.Other") }
        assertFailsWith<IllegalArgumentException> { UpdateCommands.defaultState("com.oculus.ocms/.Evil;reboot") }
        assertNull(UpdateCommands.restore(job, ComponentState.DISABLED))
    }

    @Test fun updateNowOnlyFromPaused() = runBlocking {
        val off = control.updateNow("B1")
        assertFalse(off.ok)
        assertEquals(UpdatesConfig(), store.readConfig())
        control.pauseOs(Baseline())
        val r = control.updateNow("B1")
        assertTrue(r.ok, r.message)
        assertEquals("Updates allowed until 19 Nov 12:00", r.message)
        val c = store.readConfig()
        assertEquals(OsUpdateMode.UPDATING, c.osMode)
        assertEquals("B1", c.updatingFromBuild)
        // Only the read of Meta's package list for "What Meta changed" (it fails here, which never blocks the update).
        assertEquals(listOf(UpdateCommands.LIST_ALL_PACKAGES), shell.commands)
    }

    @Test fun requestCheck() = runBlocking {
        shell.fixed[UpdateCommands.RUN_UPDATE_CHECK] = ok
        assertTrue(control.requestCheck().ok)
        assertEquals(listOf("cmd jobscheduler run -f com.oculus.updater 1"), shell.commands)
        shell.fixed[UpdateCommands.RUN_UPDATE_CHECK] = fail
        assertFalse(control.requestCheck().ok)
        assertTrue(logs().any { it.kind == LogKind.error && !it.ok })
    }

    @Test fun settleWithoutChangeDoesNotWrite() = runBlocking {
        control.pauseOs(Baseline())
        val f = File(store.dir, UpdateStore.CONFIG)
        f.setLastModified(1_000_000L)
        assertNull(control.settle("B1", LogBy.boot))
        assertEquals(1_000_000L, f.lastModified())
    }

    @Test fun settleAfterNewBuildPausesAgain() = runBlocking {
        control.pauseOs(Baseline())
        control.updateNow("B1")
        assertEquals(UpdateEvent.UPDATED, control.settle("B2", LogBy.boot))
        assertEquals(OsUpdateMode.PAUSED, store.readConfig().osMode)
        assertTrue(logs().any { "paused again" in it.detail })
    }

    @Test fun downloadedWhilePaused() = runBlocking {
        assertNull(control.downloadedWhilePaused())
        store.updateConfig { it.copy(osMode = OsUpdateMode.PAUSED, pausedSince = "2026-11-17T21:00:00Z") }
        shell.fixed[UpdateCommands.NETSTATS_UID] = ShellResult(0, Fixtures.text("netstats-uid.txt"))
        assertEquals(216_813_013L, control.downloadedWhilePaused())
        shell.throwOn += UpdateCommands.NETSTATS_UID
        assertNull(control.downloadedWhilePaused())
    }

    @Test fun driftAndReapply() = runBlocking {
        assertTrue(control.appUpdateDrift().isEmpty())
        store.updateConfig { it.copy(appUpdatesPaused = true, components = UpdateCommands.OCMS_AUTO_UPDATE.associateWith { ComponentState.DEFAULT }) }
        shell.fixed[UpdateCommands.OCMS_DUMP] = dump(job)
        assertEquals(listOf(charging, screenOff), control.appUpdateDrift())
        shell.fixed[UpdateCommands.disable(charging)] = ok
        shell.fixed[UpdateCommands.disable(screenOff)] = ok
        assertTrue(control.reapplyAppUpdates(listOf(charging, screenOff), LogBy.boot).ok)
    }

    @Test fun restoreAll() = runBlocking {
        control.pauseOs(Baseline())
        shell.queue(UpdateCommands.OCMS_DUMP, fixtureDump, dump(job, charging, screenOff))
        shell.fixed[UpdateCommands.disable(charging)] = ok
        shell.fixed[UpdateCommands.disable(screenOff)] = ok
        assertTrue(control.pauseAppUpdates(Baseline()).ok)
        shell.fixed[UpdateCommands.defaultState(charging)] = ok
        shell.fixed[UpdateCommands.defaultState(screenOff)] = ok
        val r = control.restoreAll()
        assertTrue(r.ok, r.message)
        val c = store.readConfig()
        assertEquals(OsUpdateMode.OFF, c.osMode)
        assertTrue(c.components.isEmpty())
        assertFalse(c.appUpdatesPaused)
        assertEquals(RecordStatus.REVERTED, health.readOptimizations().current(OptId.PAUSE_OS_UPDATES)?.status)
        assertEquals(RecordStatus.REVERTED, health.readOptimizations().current(OptId.AUTO_UPDATE_APPS)?.status)
        assertTrue(logs().any { it.by == LogBy.restore })
    }

    @Test fun cardsShowPauseWhileApplied() = runBlocking {
        val perf = PerfEngine(shell, state, health, TestSupport.clock)
        val engine = OptimizationEngine(shell, debloat, health, perf, TestSupport.clock)
        assertTrue(engine.evaluate(Fixtures.snapshot(), emptyList(), null).none { it.def.id == OptId.PAUSE_OS_UPDATES })
        control.pauseOs(Baseline())
        val card = assertNotNull(engine.evaluate(Fixtures.snapshot(), emptyList(), null).firstOrNull { it.def.id == OptId.PAUSE_OS_UPDATES })
        assertEquals("System updates are paused", card.headline)
        assertNull(card.primaryLabel)
        assertNull(card.undoLabel)
        control.resumeOs()
        assertTrue(engine.evaluate(Fixtures.snapshot(), emptyList(), null).none { it.def.id == OptId.PAUSE_OS_UPDATES })
    }
}
