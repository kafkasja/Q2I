package dev.q2i.core

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CaptureQualityTest {
    private val shell = PropShell()
    private val dir = TestSupport.tempDir()
    private val store = StateStore(dir)
    private val engine = CaptureQualityEngine(shell, store, TestSupport.clock)
    private val perf = PerfEngine(shell, store, HealthStore(dir), TestSupport.clock)

    @Test fun presetsUseAllowedValuesOnly() {
        CapturePreset.entries.forEach { p -> p.props.forEach { (k, v) -> assertTrue(v in k.allowed, "${p.name} ${k.key}") } }
        assertTrue(CapturePreset.DEFAULT.props.isEmpty())
    }

    @Test fun applySetsVerifiesAndRecords() = runBlocking {
        val r = engine.apply(CapturePreset.SHARP, LogBy.user)
        assertTrue(r.all { it.ok })
        assertEquals("1920", shell.props["debug.oculus.capture.width"])
        assertEquals("1080", shell.props["debug.oculus.capture.height"])
        assertEquals("20000000", shell.props["debug.oculus.capture.bitrate"])
        assertEquals(CapturePreset.SHARP, engine.current())
        assertEquals(3, store.readApplied().props.size)
    }

    @Test fun switchingPresetClearsPropsItNoLongerUses() = runBlocking {
        engine.apply(CapturePreset.SHARP, LogBy.user)
        engine.apply(CapturePreset.SMOOTH, LogBy.user)
        assertNull(shell.props["debug.oculus.capture.width"])
        assertEquals("1", shell.props["debug.oculus.capture.fullRate"])
        assertEquals("1", shell.props["debug.oculus.fullRateCapture"])
        assertEquals("10000000", shell.props["debug.oculus.capture.bitrate"])
        assertEquals(CapturePreset.SMOOTH, engine.current())
        engine.apply(CapturePreset.DEFAULT, LogBy.user)
        assertTrue(shell.props.isEmpty())
        assertTrue(store.readApplied().props.isEmpty())
        assertEquals(CapturePreset.DEFAULT, engine.current())
    }

    @Test fun failedClearStaysListed() = runBlocking {
        engine.apply(CapturePreset.SMALL, LogBy.user)
        shell.ignore += "debug.oculus.capture.bitrate"
        val r = engine.reset(LogBy.restore)
        assertFalse(r.all { it.ok })
        assertEquals("3000000", store.readApplied().props["debug.oculus.capture.bitrate"])
    }

    @Test fun resetWithNothingSetDoesNothing() = runBlocking {
        assertTrue(engine.reset(LogBy.restore).isEmpty())
        assertTrue(shell.commands.isEmpty())
    }

    @Test fun bootReappliesOnlyValidCaptureProps() = runBlocking {
        engine.apply(CapturePreset.SHARP, LogBy.user)
        store.updateApplied { it.copy(props = it.props + ("debug.oculus.capture.height" to "4000") + ("debug.oculus.refreshRate" to "90")) }
        shell.props.clear()
        val r = engine.reapplyAtBoot()
        assertEquals(2, r.size)
        assertEquals("1920", shell.props["debug.oculus.capture.width"])
        assertNull(shell.props["debug.oculus.capture.height"])
        assertNull(shell.props["debug.oculus.refreshRate"])
    }

    @Test fun perfEngineLeavesCapturePropsAlone() = runBlocking {
        engine.apply(CapturePreset.SHARP, LogBy.user)
        perf.applyGlobal(PerfProfile(refreshRate = 90), LogBy.user)
        assertEquals("1920", shell.props["debug.oculus.capture.width"])
        perf.applyGlobal(PerfProfile(), LogBy.user)
        assertEquals("1920", shell.props["debug.oculus.capture.width"])
        perf.clearGlobal(LogBy.user)
        assertEquals("1920", shell.props["debug.oculus.capture.width"])
        assertEquals(CapturePreset.SHARP, engine.current())
        assertTrue(store.log.readAll().none { it.detail.startsWith("Skipped") })
        shell.props.clear()
        perf.reapplyAtBoot()
        assertTrue(shell.props.isEmpty())
    }

    @Test fun mixedValuesMatchNoPreset() {
        assertNull(CapturePreset.matching(mapOf("debug.oculus.capture.bitrate" to "5000000")))
        assertEquals(CapturePreset.DEFAULT, CapturePreset.matching(mapOf("debug.oculus.refreshRate" to "90")))
    }
}
