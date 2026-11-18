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

    @Test fun reportContainsTheNewerSectionsAndNoPrivateFields() {
        val now = TestSupport.now
        val t = now.epochSecond
        val snapshot = Fixtures.snapshot()
        val standby = StandbyReport(
            fromEpochS = t - 10 * 3600, toEpochS = t - 2 * 3600, startLevel = 90, endLevel = 70,
            asleepS = 6 * 3600, awakeS = 2 * 3600, offS = 0, asleepPctPerHour = 0.4, awakePctPerHour = 8.0,
            awakeSpans = listOf(TimeRange(t - 6 * 3600, t - 4 * 3600)),
            wakes = listOf(StandbyWake(t - 6 * 3600, 2 * 3600, atNight = true)),
            findings = setOf(StandbyFinding.WOKE_UP, StandbyFinding.AWAKE_LONG), splitKnown = true, ongoing = false,
        )
        val readings = listOf(
            ControllerReading(t - 3 * 86_400, "left", 80, "Active"),
            ControllerReading(t - 3600, "left", 15, "Searching"),
            ControllerReading(t - 3600, "right", 60, "Active"),
        )
        val session = SessionReport(
            pkg = "com.roblox.client", startedAt = "2026-11-18T09:00:00Z", endedAt = "2026-11-18T10:00:00Z", durationS = 3600,
            close = CloseReason.LOW_MEMORY, exitDetail = "secret-process-detail",
            frames = FrameSummary(seconds = 3600, avgFps = 71.6, targetFps = 72, slowSeconds = 30, staleFrames = 12),
        )
        val wifi = WifiCheck.check(WifiNow(true, frequencyMhz = 2437, rssiDbm = -65, linkMbps = 72, standard = 4), emptyList(), t)
        val extras = ReportExtras(
            standby = standby,
            controllerHistory = readings,
            controllerAlerts = ControllerAnalyzer.alerts(readings, null, t),
            sessions = listOf(session),
            wifi = wifi,
            updates = UpdatesConfig(osMode = OsUpdateMode.PAUSED, pausedSince = "2026-11-10T08:00:00Z", plan = UpdatePlan.WHEN_SUPPORTED, appUpdatesPaused = true),
            vros = 210,
            supportedTarget = null,
            quiet = QuietConfig(enabled = true),
        )
        val label = { pkg: String -> labels[pkg] ?: pkg }
        val text = HealthReport.text(snapshot, emptyList(), label, now, extras)

        for (section in listOf("While put away", "Controller batteries", "Recent game sessions", "Wi-Fi", "System updates", "Quiet mode")) {
            assertTrue("\n$section\n" in text, section)
        }
        assertTrue("Lost 20 % in 8 h while put away: it woke up by itself once" in text, text)
        assertTrue("Asleep 6 h, awake 2 h" in text)
        assertTrue("Left controller: 15 % now, 80 % 3 days ago" in text, text)
        assertTrue("Left controller battery is at 15 %" in text)
        assertTrue("18 Nov 09:00, Roblox, 1 h: Closed by the headset because memory ran out. 72 fps on average" in text, text)
        assertTrue("Band: 2.4 GHz, Wi-Fi 4" in text)
        assertTrue("Signal: -65 dBm" in text)
        assertTrue("Installed: Horizon OS v2.10 (3 more feature updates due)" in text, text)
        assertTrue("System updates: paused by Q2I since 2026-11-10" in text)
        assertTrue("update when Q2I supports the next version (not ready yet)" in text)
        assertTrue("App updates: paused by Q2I" in text)
        assertTrue("Do not disturb during games: on" in text)

        // Privacy: package names, the system's exit text, network names and device identifiers never appear.
        for (forbidden in listOf("com.roblox.client", "secret-process-detail", "SSID", "BSSID", "serial", "Serial", "account", "Account", "@")) {
            assertFalse(forbidden in text, forbidden)
        }
        assertFalse(Regex("""([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}""").containsMatchIn(text), "MAC address")
        assertFalse(Regex("""\b\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3}\b""").containsMatchIn(text), "IP address")
    }

    @Test fun missingExtrasSayNotAvailable() {
        val text = HealthReport.text(Fixtures.snapshot(), emptyList(), { it }, TestSupport.now)
        assertTrue("While put away\n  No time put away on battery in the last 36 hours" in text, text)
        assertTrue("Wi-Fi\n  Not available" in text)
        assertTrue("Recent game sessions\n  Not available" in text)
    }
}
