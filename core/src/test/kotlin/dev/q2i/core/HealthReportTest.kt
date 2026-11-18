package dev.q2i.core

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HealthReportTest {
    private val labels = mapOf(
        "com.oculus.ocms" to "Meta app installer",
        "com.oculus.vrshell" to "Horizon Home",
        "com.oculus.updater" to "System updater",
        "com.roblox.client" to "Roblox",
    )

    @Test fun reportContainsTheEssentials() {
        val dir = TestSupport.tempDir()
        val store = StateStore(dir)
        val health = HealthStore(dir)
        val shell = FakeShell()
        val engine = OptimizationEngine(
            shell, DebloatEngine(shell, TestSupport.catalog, store, "TEST.BUILD.1", TestSupport.clock), health,
            PerfEngine(shell, store, health, TestSupport.clock), TestSupport.clock,
        )
        val snapshot = Fixtures.snapshot().copy(sources = mapOf(DiagCommand.BATTERYSTATS to SourceKind.BRIDGE, DiagCommand.THERMAL to SourceKind.APP_DUMP))
        val label = { pkg: String -> labels[pkg] ?: pkg }
        val cards = engine.evaluate(snapshot, emptyList(), null, label)
        val text = HealthReport.text(snapshot, cards, label, TestSupport.now)

        assertTrue("Level: 84 %" in text, text)
        assertTrue("Battery health: 91 %" in text) // 3317 of 3640 mAh
        assertTrue("Charge cycles: 212" in text)
        assertTrue("Meta app installer: 10 min working" in text)
        assertFalse("com.oculus.ocms" in text)
        assertFalse("com.oculus.vrshell" in text)
        assertTrue("Thermal status: normal" in text)
        assertTrue("Right controller: 60 %" in text)
        assertTrue("Auto sleep: recommended" in text)
        assertTrue("Battery history and background use: read through the system connection" in text)
        assertTrue("Temperatures: read directly by Q2I" in text)
        for (section in listOf("Battery", "Thermals", "Memory", "Background", "Storage", "Optimizations", "Sources")) {
            assertTrue("\n$section\n" in text, section)
        }
    }
}
