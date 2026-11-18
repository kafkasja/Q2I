package dev.q2i.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FootprintTest {
    private val on = WirelessRecord(WirelessOwner.ON_BY_Q2I, bootCount = 7)
    private val off = WirelessRecord(WirelessOwner.OFF_BY_Q2I, bootCount = 7)

    // ---- Settings ----

    @Test
    fun settingsDefaultsAndUnknownKeys() {
        assertEquals(ShellSpeed.BALANCED, ShellSpeed.of(null))
        assertEquals(ShellSpeed.BALANCED, ShellSpeed.of("nonsense"))
        assertEquals(1_000L, ShellSpeed.BALANCED.gameMs)
        assertEquals(3_000L, ShellSpeed.BALANCED.idleMs)
        assertEquals(ShellSpeed.FAST, ShellSpeed.of("fast"))
        assertEquals(HistoryInterval.M15, HistoryInterval.of(null))
        assertEquals(HistoryInterval.OFF, HistoryInterval.of("off"))
        assertEquals(WirelessMode.WHEN_NEEDED, WirelessMode.of(null))
        assertEquals(WirelessMode.ALWAYS_ON, WirelessMode.of("always"))
    }

    @Test
    fun periodicJobOnlyRunsWhenSomethingNeedsIt() {
        assertEquals(30, SampleSchedule.periodMinutes(HistoryInterval.M30, controllerCheck = false))
        assertEquals(60, SampleSchedule.periodMinutes(HistoryInterval.OFF, controllerCheck = true))
        assertNull(SampleSchedule.periodMinutes(HistoryInterval.OFF, controllerCheck = false))
    }

    // ---- Wireless debugging policy ----

    @Test
    fun ownershipEndsWhenSomeoneElseChangesTheSettingOrAfterARestart() {
        assertEquals(on, WirelessPolicy.reconcile(on, settingOn = true, bootCount = 7))
        assertEquals(WirelessOwner.NONE, WirelessPolicy.reconcile(on, settingOn = false, bootCount = 7).owner) // user switched it off
        assertEquals(off, WirelessPolicy.reconcile(off, settingOn = false, bootCount = 7))
        assertEquals(WirelessOwner.NONE, WirelessPolicy.reconcile(off, settingOn = true, bootCount = 7).owner) // user/PC switched it on
        assertEquals(WirelessOwner.NONE, WirelessPolicy.reconcile(off, settingOn = false, bootCount = 8).owner) // restarted
        assertEquals(WirelessOwner.NONE, WirelessPolicy.reconcile(on, settingOn = true, bootCount = -1).owner) // unknown boot
    }

    @Test
    fun autoEnableOnlyUndoesQ2isOwnSwitchOff() {
        assertTrue(WirelessPolicy.mayAutoEnable(off, settingOn = false))
        assertFalse(WirelessPolicy.mayAutoEnable(WirelessRecord(), settingOn = false)) // the user switched it off
        assertFalse(WirelessPolicy.mayAutoEnable(on, settingOn = true))
        assertFalse(WirelessPolicy.mayAutoEnable(off, settingOn = true))
    }

    @Test
    fun turnsOffOnlyWhenOwnedIdleAndPastTheGracePeriod() {
        val g = WirelessPolicy.GRACE_MS
        fun t(mode: WirelessMode = WirelessMode.WHEN_NEEDED, rec: WirelessRecord = on, settingOn: Boolean = true, holds: Int = 0, busy: Int = 0, last: Long = 0, now: Long = g) =
            WirelessPolicy.turnOff(mode, rec, settingOn, holds, busy, last, now)
        assertEquals(TurnOff.Now, t())
        assertEquals(TurnOff.NotOurs, t(mode = WirelessMode.ALWAYS_ON))
        assertEquals(TurnOff.NotOurs, t(rec = WirelessRecord())) // on, but not by Q2I (user or PC)
        assertEquals(TurnOff.NotOurs, t(settingOn = false))
        assertEquals(TurnOff.InUse, t(holds = 1)) // Q2I open, or a game session that needs a restore
        assertEquals(TurnOff.InUse, t(busy = 1, now = 10 * g)) // never mid-operation
        assertEquals(TurnOff.Wait(1_000 + g), t(last = 1_000, now = g))
    }

    @Test
    fun neverTurnsOffWhileAnotherClientIsConnectedOrUnknown() {
        assertTrue(WirelessPolicy.allowTurnOff(TurnOff.Now, remoteClients = 0))
        assertFalse(WirelessPolicy.allowTurnOff(TurnOff.Now, remoteClients = 1))
        assertFalse(WirelessPolicy.allowTurnOff(TurnOff.Now, remoteClients = null))
        assertFalse(WirelessPolicy.allowTurnOff(TurnOff.InUse, remoteClients = 0))
    }

    // ---- Other ADB clients ----

    @Test
    fun countsOnlyRemoteClientsOfAdbd() {
        // Real lines (Quest 2, 2026-11-18): headset 192.168.0.31 (1F00A8C0), PC 192.168.0.101 (6500A8C0).
        val tcp6 = """
              sl  local_address                         remote_address                        st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
               2: 0000000000000000FFFF00001F00A8C0:EA08 0000000000000000FFFF00008D049139:01BB 01 00000000:00000000 00:00000000 00000000 10177        0 432984 1
               3: 0000000000000000FFFF00001F00A8C0:15B3 0000000000000000FFFF00006500A8C0:C80F 01 00000000:00000000 00:00000000 00000000  2000        0 314865 1
               4: 0000000000000000FFFF00001F00A8C0:B335 0000000000000000FFFF00001F00A8C0:C2C2 01 00000000:00000000 00:00000000 00000000  2000        0 393955 1
               5: 0000000000000000FFFF00001F00A8C0:B335 0000000000000000FFFF00006500A8C0:FC4E 01 00000000:00000000 00:00000000 00000000  2000        0 355729 1
               6: 0000000000000000FFFF00001F00A8C0:B335 0000000000000000FFFF00006500A8C0:D99C 0A 00000000:00000000 00:00000000 00000000  2000        0 351860 1
               7: 0000000000000000FFFF00000100007F:15B3 0000000000000000FFFF00000100007F:D99C 01 00000000:00000000 00:00000000 00000000  2000        0 351860 1
        """.trimIndent()
        // PC on 5555 and PC on the TLS port; not: another app's socket, Q2I's own connection, a listener, loopback.
        assertEquals(2, AdbClients.remote(tcp6))
        val tcp4 = "   1: 0100007F:15B3 0100007F:CC60 01 00000000:00000000 00:00000000 00000000  2000        0 49966 1"
        assertEquals(0, AdbClients.remote(tcp4))
        assertEquals(0, AdbClients.remote(""))
    }

    // ---- Own CPU time ----

    @Test
    fun parsesOwnUidFromCheckin() {
        val text = """
            9,0,i,vers,36,212,UP1A.231005.007.A1,UP1A.231005.007.A1
            9,0,l,bt,20,91990423,3686173,149452637,59265350,1787440061406,90878988,2574738,3221,3317000,3317000,0
            9,10112,l,cpu,1200,300,0
            9,10112,l,pr,dev.q2i,900,200,5000,3,0,0
            9,10112,l,pr,dev.q2i:vpn,100,50,0,1,0,0
            9,10113,l,cpu,99999,99999,0
        """.trimIndent()
        val own = OwnUsage.parseCheckin(text, 10112)
        assertEquals(1_500L, own?.totalMs)
        assertEquals(listOf("dev.q2i", "dev.q2i:vpn"), own?.processes?.map { it.name })
        assertEquals(1_100L, own?.processes?.first()?.totalMs)
        assertEquals(3, own?.processes?.first()?.starts)
        // No CPU recorded on battery yet (the device on the test day): 0, not unknown.
        assertEquals(0L, OwnUsage.parseCheckin("9,0,i,vers,36,212,x,y\n9,10112,l,awl,0,0", 10112)?.totalMs)
        assertNull(OwnUsage.parseCheckin("Permission Denial", 10112))
    }

    @Test
    fun lastDayNeedsAReadingAboutADayOldWithoutAReset() {
        val h = 3_600_000L
        val now = 100 * h
        val snaps = listOf(CpuSnapshot(now - 30 * h, 100), CpuSnapshot(now - 25 * h, 1_000), CpuSnapshot(now - 12 * h, 4_000))
        assertEquals(CpuSpan(5_000, 25 * h), CpuWindow.last(snaps, now, 6_000))
        // Only a 12 h old reading: no 24 h figure.
        assertNull(CpuWindow.last(listOf(CpuSnapshot(now - 12 * h, 4_000)), now, 6_000))
        // Counters went down in between (full charge reset the stats).
        assertNull(CpuWindow.last(snaps, now, 500))
    }

    @Test
    fun snapshotsArePrunedThrottledAndResetAfterACharge() {
        val m = 60_000L
        var s = CpuWindow.add(emptyList(), CpuSnapshot(0, 10))
        s = CpuWindow.add(s, CpuSnapshot(10 * m, 20)) // too soon
        assertEquals(1, s.size)
        s = CpuWindow.add(s, CpuSnapshot(40 * m, 30))
        assertEquals(2, s.size)
        assertEquals(listOf(CpuSnapshot(50 * m, 5)), CpuWindow.add(s, CpuSnapshot(50 * m, 5))) // reset
        val late = CpuWindow.add(s, CpuSnapshot(30 * 60 * m + 10 * m, 40))
        assertEquals(listOf(40 * m, 30 * 60 * m + 10 * m), late.map { it.epochMs }) // the 30 h+ reading is gone
        assertEquals(s, CpuWindow.decode(CpuWindow.encode(s)))
        assertEquals(emptyList(), CpuWindow.decode("garbage;1:x;"))
    }
}
