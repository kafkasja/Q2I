package dev.q2i.core

import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val UTC = ZoneOffset.UTC
private fun at(iso: String) = Instant.parse(iso).epochSecond

class StandbyTest {
    private val cap = 3300.0
    private val start = at("2026-11-17T22:00:00Z")
    private val h = 3600L

    /** Hourly samples 22:00..08:00; asleep 0.4 %/h, awake (02:00-04:00) 10 %/h. */
    private fun night(awakeHours: Set<Int> = setOf(4, 5), plugAt: Int? = null): List<BatterySample> {
        var cc = 3_000_000L
        return (0..10).map { i ->
            if (i > 0) cc -= if ((i - 1) in awakeHours) 330_000L else 13_200L
            BatterySample(start + i * h, 1000 + i * h, 1, (cc / 33_000).toInt(), cc, null, 4000, 300, i == plugAt, false, SampleReason.PERIODIC)
        }
    }

    private val usedBefore = listOf(TimeRange(start - 2 * h, start - h / 2))
    private val wakeEvents = listOf(
        PowerEvent(start - h / 4, PowerEventType.ASLEEP),
        PowerEvent(start + 4 * h, PowerEventType.AWAKE),
        PowerEvent(start + 6 * h, PowerEventType.ASLEEP),
    )

    @Test fun splitsAsleepAndAwakeAndFindsTheWake() {
        val r = assertNotNull(StandbyAnalyzer.latest(night(), usedBefore, wakeEvents, cap, start + 10 * h + 60, UTC))
        assertEquals(start, r.fromEpochS)
        assertEquals(start + 10 * h, r.toEpochS)
        assertEquals(2 * h, r.awakeS)
        assertEquals(8 * h, r.asleepS)
        assertEquals(0.4, assertNotNull(r.asleepPctPerHour), 1e-6)
        assertEquals(10.0, assertNotNull(r.awakePctPerHour), 1e-6)
        assertEquals(1, r.wakes.size)
        assertTrue(r.wakes[0].atNight)
        assertEquals(setOf(StandbyFinding.WOKE_UP, StandbyFinding.AWAKE_LONG), r.findings)
        assertTrue(r.abnormal)
        assertTrue(r.ongoing)
        assertTrue(StandbyAnalyzer.headline(r).contains("woke up by itself once"))
        assertTrue(StandbyAnalyzer.advice(r, 14_400_000L).first().contains("Auto sleep"))
    }

    @Test fun quietNightIsNormal() {
        val events = listOf(PowerEvent(start - h / 4, PowerEventType.ASLEEP))
        val r = assertNotNull(StandbyAnalyzer.latest(night(awakeHours = emptySet()), usedBefore, events, cap, start + 10 * h, UTC))
        assertTrue(r.findings.isEmpty())
        assertFalse(r.abnormal)
        assertTrue(StandbyAnalyzer.headline(r).endsWith("That is normal."))
        assertTrue(StandbyAnalyzer.advice(r, 14_400_000L).isEmpty())
    }

    @Test fun autoSleepCountdownAtTheStartIsNotAWake() {
        // Taken off at 22:00 while awake; Auto sleep after 1.5 h.
        val events = listOf(PowerEvent(start - h, PowerEventType.AWAKE), PowerEvent(start + h + h / 2, PowerEventType.ASLEEP))
        val r = assertNotNull(StandbyAnalyzer.latest(night(awakeHours = setOf(0)), usedBefore, events, cap, start + 10 * h, UTC))
        assertTrue(r.wakes.isEmpty())
        assertEquals(h + h / 2, r.awakeS)
        assertEquals(setOf(StandbyFinding.AWAKE_LONG), r.findings)
    }

    @Test fun usedHeadsetOrChargingIsNoStandby() {
        val useAllNight = listOf(TimeRange(start + h, start + 3 * h), TimeRange(start + 5 * h, start + 7 * h), TimeRange(start + 8 * h, start + 9 * h + 1800))
        assertNull(StandbyAnalyzer.latest(night(), useAllNight, wakeEvents, cap, start + 10 * h, UTC))
        // Plugged at 02:00: the 4 h before still count.
        val r = assertNotNull(StandbyAnalyzer.latest(night(plugAt = 4), usedBefore, wakeEvents, cap, start + 10 * h, UTC))
        assertEquals(start + 5 * h, r.fromEpochS)
        assertNull(StandbyAnalyzer.latest(night(), usedBefore, wakeEvents, cap, start + 60 * h, UTC))
    }

    @Test fun withoutUsageAccessOnlyTotals() {
        val r = assertNotNull(StandbyAnalyzer.latest(night(), null, null, cap, start + 10 * h, UTC))
        assertFalse(r.splitKnown)
        assertTrue(r.wakes.isEmpty())
        assertEquals(23, r.lostPct)
    }
}

class ControllerHistoryTest {
    private val ovr = Fixtures.text("ovrremote.txt")

    @Test fun recordsOnlyChangesFromTheRealDump() {
        val log = ControllerLog(java.io.File(TestSupport.tempDir(), "controllers.csv"))
        val t0 = at("2026-11-18T10:00:00Z")
        val first = ControllerAnalyzer.readings(DiagParsers.controllers(ovr), t0)
        assertEquals(setOf("Right" to 60, "Left" to 40), first.map { it.side to it.pct }.toSet())
        assertEquals(2, log.record(first).size)
        assertEquals(0, log.record(ControllerAnalyzer.readings(DiagParsers.controllers(ovr), t0 + 900)).size)
        val lower = DiagParsers.controllers(ovr.replace("Battery:  40%", "Battery:  35%"))
        assertEquals(listOf("Left"), log.record(ControllerAnalyzer.readings(lower, t0 + 1800)).map { it.side })
        // Keep-alive after 6 h.
        assertEquals(2, log.record(ControllerAnalyzer.readings(lower, t0 + 1800 + 6 * 3600)).size)
        assertEquals(5, log.readSince(0).size)
    }

    @Test fun alertsLowAndStoredDrain() {
        val t0 = at("2026-11-15T20:00:00Z")
        val readings = listOf(
            ControllerReading(t0, "Left", 60, "Active"),
            ControllerReading(t0 + 2 * 86_400, "Left", 18, "Active"),
            ControllerReading(t0, "Right", 70, "Active"),
            ControllerReading(t0 + 2 * 86_400, "Right", 68, "Active"),
        )
        val a = ControllerAnalyzer.alerts(readings, emptyList(), t0 + 2 * 86_400 + 60)
        assertEquals(setOf(ControllerAlertKind.LOW, ControllerAlertKind.DRAINED_WHILE_STORED), a.map { it.kind }.toSet())
        assertTrue(a.all { it.side == "Left" })
        assertEquals(42, a.first { it.kind == ControllerAlertKind.DRAINED_WHILE_STORED }.lostPct)
        // Played for 3 h in between: not "stored".
        val played = ControllerAnalyzer.alerts(readings, listOf(TimeRange(t0 + 86_400, t0 + 86_400 + 3 * 3600)), t0 + 2 * 86_400 + 60)
        assertEquals(listOf(ControllerAlertKind.LOW), played.map { it.kind })
        assertTrue(ControllerAnalyzer.text(a.first()).first.startsWith("Left controller"))
    }
}

class SessionReportTest {
    @Test fun parsesRealExitInfo() {
        val recs = ExitReasons.parseDump(Fixtures.text("exitinfo-mixed.txt"), UTC)
        assertEquals(10, recs.size)
        val crash = recs.first { it.reason == ExitReasons.CRASH }
        assertEquals(100, crash.importance)
        assertTrue(crash.description.orEmpty().startsWith("crash: java.lang.NullPointerException"))
        assertEquals(CloseReason.CRASHED, ExitReasons.classify(crash))
        // Killed for memory while cached in the background: housekeeping, not the game's fault.
        assertEquals(CloseReason.CLOSED_BY_SYSTEM, ExitReasons.classify(recs.first { it.reason == ExitReasons.LOW_MEMORY }))
        // SIGKILL (status 9) is how Horizon closes an app from the menu.
        assertEquals(CloseReason.QUIT, ExitReasons.classify(recs.first { it.reason == ExitReasons.SIGNALED }))
        assertEquals(CloseReason.LOW_MEMORY, ExitReasons.classify(crash.copy(reason = ExitReasons.LOW_MEMORY)))
        val recRoom = ExitReasons.parseDump(Fixtures.text("exitinfo-recroom.txt"), UTC)
        assertTrue(recRoom.isNotEmpty() && recRoom.all { it.process == "com.AgainstGravity.RecRoom" })
    }

    @Test fun picksTheExitInsideTheSession() {
        val recs = ExitReasons.parseDump(Fixtures.text("exitinfo-mixed.txt"), UTC)
        val crashAt = recs.first { it.reason == ExitReasons.CRASH }.epochMs
        val e = ExitReasons.forSession(recs, "com.mgatelabs.mobilevrstationthree", crashAt - 3_600_000, crashAt - 5_000)
        assertEquals(ExitReasons.CRASH, e?.reason)
        assertNull(ExitReasons.forSession(recs, "com.mgatelabs.mobilevrstationthree", crashAt + 1000, crashAt + 2000))
    }

    @Test fun summarizesRealVrApiLines() {
        val lines = VrApiLog.parse(Fixtures.text("vrapi-reduced.txt"), 2026, UTC)
        assertEquals(200, lines.size)
        val f = assertNotNull(VrApiLog.summarize(lines, lines.first().epochMs, lines.last().epochMs))
        assertEquals(90, f.targetFps)
        assertEquals(3, f.staleFrames)
        assertEquals(0, f.slowSeconds)
        assertEquals(90.98, f.avgFps, 1e-9)
        assertEquals(33.5, f.maxTempC)
        // Another pid (Horizon Home) for a minority of the window is ignored.
        val home = lines.take(20).map { it.copy(pid = 1, fps = 10) }
        assertEquals(90.98, assertNotNull(VrApiLog.summarize(lines + home, 0, Long.MAX_VALUE)).avgFps, 1e-9)
        assertNull(VrApiLog.summarize(lines.take(5), 0, Long.MAX_VALUE))
    }

    @Test fun commandHasOnlyATimestamp() {
        val cmd = VrApiLog.command(at("2026-11-18T14:03:43Z") * 1000, UTC)
        assertTrue(cmd.startsWith("logcat -d -s VrApi -t '11-18 14:03:43.000' | sed -E "))
    }

    @Test fun storeKeepsNewestAndSuggestsCleanLaunch() {
        val store = SessionReportStore(TestSupport.tempDir(), keep = 3)
        (1..5).forEach { i ->
            store.append(SessionReport("com.x.game$i", "2026-11-18T1$i:00:00Z", "2026-11-18T1$i:30:00Z", 1800, CloseReason.QUIT))
        }
        assertEquals(listOf("com.x.game3", "com.x.game4", "com.x.game5"), store.read().map { it.pkg })
        val lm = SessionReport("com.x.game5", "a", "b", 60, CloseReason.LOW_MEMORY, cleanLaunch = false)
        assertTrue(lm.suggestCleanLaunch && lm.problem)
        assertFalse(lm.copy(cleanLaunch = true).suggestCleanLaunch)
        assertTrue(lm.summary().startsWith("Closed by the headset because memory ran out"))
    }
}

class WifiCheckTest {
    private val now = at("2026-11-18T14:05:00Z")

    @Test fun parsesRealStaEvents() {
        val ev = WifiCheck.parseEvents(Fixtures.text("wifi-events.txt"), now, UTC)
        assertEquals(10, ev.size)
        assertEquals("WIFI_ENABLED", ev.first().type)
        assertTrue(ev.all { it.screenOn })
        val r = WifiCheck.check(WifiNow(true, 5180, -39, 866, 5), ev, now)
        assertEquals(WifiBand.GHZ_5, r.band)
        assertEquals(0, r.disconnects24h)
        assertEquals(WifiVerdict.GOOD, r.verdict)
        assertEquals("Wi-Fi 5", r.standardName)
        assertTrue(r.advice.isEmpty())
    }

    @Test fun poorLinkGetsPlainAdvice() {
        // Disconnect lines in AOSP's StaEvent format (no disconnect happened on the test headset that day).
        val drops = (1..4).joinToString("\n") {
            "11-18 1$it:00:00.000 NETWORK_DISCONNECTION_EVENT screenOn=true cellularData=false adaptiveConnectivity=true localGen=false reason=4"
        } + "\n11-18 09:00:00.000 NETWORK_DISCONNECTION_EVENT screenOn=false cellularData=false"
        val ev = WifiCheck.parseEvents(Fixtures.text("wifi-events.txt") + drops, now, UTC)
        val r = WifiCheck.check(WifiNow(true, 2437, -74, 72, 4), ev, now)
        assertEquals(WifiBand.GHZ_2_4, r.band)
        assertEquals(4, r.disconnects24h)
        assertEquals(WifiVerdict.POOR, r.verdict)
        assertEquals(3, r.advice.size)
        assertTrue(r.advice[0].contains("2.4 GHz"))
        assertEquals(WifiVerdict.OFFLINE, WifiCheck.check(WifiNow(false), null, now).verdict)
        assertEquals(WifiBand.GHZ_6, WifiCheck.band(5955))
    }

    @Test fun eventDatesAfterNowAreLastYear() {
        val ev = WifiCheck.parseEvents("12-30 10:00:00.000 WIFI_ENABLED screenOn=true", now, UTC)
        assertEquals(at("2025-12-30T10:00:00Z"), ev.single().epochS)
    }
}

class HealthAlertsTest {
    @Test fun combinesFindings() {
        val r = StandbyReport(0, 36_000, 90, 60, 20_000, 16_000, 0, 0.4, 9.0, emptyList(), emptyList(), setOf(StandbyFinding.AWAKE_LONG), true, false)
        val session = SessionReport("com.x.game", "2026-11-18T10:00:00Z", "2026-11-18T11:00:00Z", 3600, CloseReason.LOW_MEMORY, cleanLaunch = false)
        val a = HealthAlerts.from(r, 14_400_000L, listOf(ControllerAlert(ControllerAlertKind.LOW, "Left", 12)), session, { "Game" }, at("2026-11-18T12:00:00Z"))
        assertEquals(listOf(HealthAlertKind.STANDBY, HealthAlertKind.CONTROLLER, HealthAlertKind.SESSION), a.map { it.kind })
        assertTrue(a[2].body.contains("Clean launch"))
        assertTrue(HealthAlerts.from(r.copy(findings = emptySet()), null, emptyList(), null, { it }, 0).isEmpty())
    }
}
