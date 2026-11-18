package dev.q2i.core

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** setprop/getprop on an in-memory property map; keys in [ignore] silently keep their value (like a refused write). */
class PropShell : Shell {
    val props = mutableMapOf<String, String>()
    val commands = mutableListOf<String>()
    val ignore = mutableSetOf<String>()

    override suspend fun run(cmd: String): ShellResult {
        commands += cmd
        val a = cmd.split(" ")
        return when (a[0]) {
            "setprop" -> {
                val v = a[2].removeSurrounding("\"")
                if (a[1] !in ignore) { if (v.isEmpty()) props.remove(a[1]) else props[a[1]] = v }
                ShellResult(0, "")
            }
            "getprop" -> ShellResult(0, (props[a[1]] ?: "") + "\n")
            else -> ShellResult(127, "", "unknown command")
        }
    }
}

class PerfTest {
    private val shell = PropShell()
    private val dir = TestSupport.tempDir()
    private val store = StateStore(dir)
    private val health = HealthStore(dir)
    private val perf = PerfEngine(shell, store, health, TestSupport.clock)

    @Test fun validation() {
        assertFailsWith<IllegalArgumentException> { PerfCommands.set(PerfProp.REFRESH_RATE, 85) }
        assertEquals("setprop debug.oculus.refreshRate 90", PerfCommands.set(PerfProp.REFRESH_RATE, 90))
        assertEquals("setprop debug.oculus.cpuLevel \"\"", PerfCommands.clear(PerfProp.CPU_LEVEL))
        assertFailsWith<IllegalArgumentException> { PerfProfile(cpuLevel = 5).props() }
        assertFailsWith<IllegalArgumentException> { PerfProfile(textureScale = 1.1).props() }
    }

    @Test fun textureScale() {
        val p = PerfProfile(textureScale = 1.2).props()
        assertEquals(1728, p[PerfProp.TEXTURE_WIDTH])
        assertEquals(1888, p[PerfProp.TEXTURE_HEIGHT])
        assertTrue(p.values.all { it % 32 == 0 })
        assertEquals(1440, PerfProfile(textureScale = 1.0).props()[PerfProp.TEXTURE_WIDTH])
    }

    @Test fun applyGlobalSetsVerifiesAndRecords() = runBlocking {
        shell.ignore += PerfProp.GPU_LEVEL.key
        val results = perf.applyGlobal(PerfProfile(refreshRate = 90, gpuLevel = 3, foveationDynamic = true), LogBy.user)
        assertEquals(3, results.size)
        assertEquals("90", shell.props[PerfProp.REFRESH_RATE.key])
        assertTrue(shell.commands.contains("getprop debug.oculus.refreshRate"))
        assertEquals(mapOf("debug.oculus.refreshRate" to "90", "debug.oculus.foveation.dynamic" to "1"), store.readApplied().props)
        assertFalse(results.first { it.prop == PerfProp.GPU_LEVEL }.ok)
        assertTrue(store.log.readAll().all { it.kind == LogKind.prop })

        // A new profile clears what is no longer in it.
        shell.ignore.clear()
        perf.applyGlobal(PerfProfile(refreshRate = 72), LogBy.user)
        assertEquals(mapOf("debug.oculus.refreshRate" to "72"), store.readApplied().props)
        assertEquals(null, shell.props[PerfProp.FOVEATION_DYNAMIC.key])

        perf.clearGlobal(LogBy.user)
        assertTrue(store.readApplied().props.isEmpty())
        assertTrue(shell.props.isEmpty())
    }

    @Test fun reapplyAtBootSkipsUnknownKeys() = runBlocking {
        store.writeApplied(Applied(props = mapOf("debug.oculus.refreshRate" to "90", "persist.evil.key" to "1", "debug.oculus.cpuLevel" to "9")))
        val results = perf.reapplyAtBoot()
        assertEquals(listOf(PerfProp.REFRESH_RATE), results.map { it.prop })
        assertTrue(results.all { it.ok })
        assertTrue(shell.commands.none { "persist.evil.key" in it || "cpuLevel" in it })
        assertEquals(2, store.log.readAll().count { !it.ok })
    }

    @Test fun gameProfileAndRestore() = runBlocking<Unit> {
        perf.applyGlobal(PerfProfile(refreshRate = 90), LogBy.user)
        health.updatePerf { it.copy(games = mapOf("com.beatgames.beatsaber" to PerfProfile(refreshRate = 120, cpuLevel = 4))) }
        perf.applyForGame("com.beatgames.beatsaber")
        assertEquals("120", shell.props[PerfProp.REFRESH_RATE.key])
        assertEquals("4", shell.props[PerfProp.CPU_LEVEL.key])
        assertEquals(mapOf("debug.oculus.refreshRate" to "90"), store.readApplied().props)
        perf.restoreGlobal()
        assertEquals("90", shell.props[PerfProp.REFRESH_RATE.key])
        assertEquals(null, shell.props[PerfProp.CPU_LEVEL.key])
        assertTrue(perf.restoreGlobal().isEmpty())
        assertFailsWith<IllegalArgumentException> { perf.applyForGame("bad;name") }
    }

    @Test fun applyForGameWritesSessionFirst() = runBlocking<Unit> {
        health.updatePerf { it.copy(games = mapOf("com.AEXLAB.VAIL" to PerfProfile(refreshRate = 90, cpuLevel = 3))) }
        shell.ignore += PerfProp.CPU_LEVEL.key
        val results = perf.applyForGame("com.AEXLAB.VAIL")
        assertFalse(results.all { it.ok })
        val session = health.readPerf().session
        assertEquals("com.AEXLAB.VAIL", session?.pkg)
        assertEquals(setOf(PerfProp.REFRESH_RATE.key, PerfProp.CPU_LEVEL.key), session?.props?.toSet())
        assertEquals(TestSupport.now.toString(), session?.startedAt)
        assertTrue(perf.hasPendingRestore())
    }

    @Test fun restoreGlobalFromPersistedSession() = runBlocking<Unit> {
        perf.applyGlobal(PerfProfile(refreshRate = 72), LogBy.user)
        health.updatePerf { it.copy(games = mapOf("com.AEXLAB.VAIL" to PerfProfile(refreshRate = 90, cpuLevel = 3))) }
        perf.applyForGame("com.AEXLAB.VAIL")
        // Q2I was killed during the game: a new engine on the same files.
        val fresh = PerfEngine(shell, StateStore(dir), HealthStore(dir), TestSupport.clock)
        assertTrue(fresh.hasPendingRestore())
        val results = fresh.restoreGlobal()
        assertEquals(2, results.size)
        assertTrue(results.all { it.ok })
        assertEquals("72", shell.props[PerfProp.REFRESH_RATE.key])
        assertEquals(null, shell.props[PerfProp.CPU_LEVEL.key])
        assertEquals(null, health.readPerf().session)
        assertFalse(fresh.hasPendingRestore())
        assertTrue(fresh.restoreGlobal().isEmpty())
    }

    @Test fun restoreKeepsRecordOnFailure() = runBlocking<Unit> {
        health.updatePerf { it.copy(games = mapOf("com.AEXLAB.VAIL" to PerfProfile(refreshRate = 90))) }
        perf.applyForGame("com.AEXLAB.VAIL")
        shell.ignore += PerfProp.REFRESH_RATE.key
        assertFalse(perf.restoreGlobal().all { it.ok })
        assertEquals("com.AEXLAB.VAIL", health.readPerf().session?.pkg)
        assertTrue(perf.hasPendingRestore())
        shell.ignore.clear()
        assertTrue(perf.restoreGlobal().all { it.ok })
        assertEquals(null, health.readPerf().session)
    }

    @Test fun applyGlobalClearsSession() = runBlocking<Unit> {
        health.updatePerf { it.copy(games = mapOf("com.AEXLAB.VAIL" to PerfProfile(refreshRate = 90))) }
        perf.applyForGame("com.AEXLAB.VAIL")
        perf.applyGlobal(PerfProfile(refreshRate = 72), LogBy.user)
        assertEquals(null, health.readPerf().session)
        assertFalse(perf.hasPendingRestore())
        perf.applyForGame("com.AEXLAB.VAIL")
        perf.clearGlobal(LogBy.user)
        assertEquals(null, health.readPerf().session)
    }

    @Test fun forgetSession() = runBlocking<Unit> {
        health.updatePerf { it.copy(games = mapOf("com.AEXLAB.VAIL" to PerfProfile(refreshRate = 90))) }
        perf.applyForGame("com.AEXLAB.VAIL")
        perf.forgetSession()
        assertFalse(perf.hasPendingRestore())
        assertEquals(null, health.readPerf().session)
        assertTrue(perf.restoreGlobal().isEmpty())
        // Games are kept.
        assertTrue("com.AEXLAB.VAIL" in health.readPerf().games)
    }

    @Test fun oldPerfFileStillParses() {
        java.io.File(dir, "perf.json").writeText("""{"schema":1,"games":{"a.b":{"refreshRate":90}}}""")
        val f = health.readPerf()
        assertEquals(90, f.games["a.b"]?.refreshRate)
        assertEquals(null, f.session)
    }
}
