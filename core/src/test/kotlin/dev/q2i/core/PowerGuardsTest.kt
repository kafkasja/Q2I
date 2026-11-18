package dev.q2i.core

import kotlinx.coroutines.runBlocking
import java.io.File
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A model of the headset for the power features: radios, battery saver, virtual proximity. */
private class PowerShell : Shell, RadioIo, AndroidSaverIo {
    var connected = true
    var wifi: Boolean? = true
    var bt: Boolean? = true
    var saver = false
    var proximity = "DISABLED"
    var metaSaver: Int? = 1
    var refuse = mutableSetOf<String>()
    var appPutAllowed = true
    val commands = mutableListOf<String>()

    override suspend fun run(cmd: String): ShellResult {
        commands += cmd
        if (!connected) return ShellResult(-1, "", "Not connected")
        if (cmd in refuse) return ShellResult(255, "", "Exception: refused")
        return when (cmd) {
            RadioCommands.WIFI_OFF -> { wifi = false; ShellResult(0, "") }
            RadioCommands.WIFI_ON -> { wifi = true; ShellResult(0, "") }
            RadioCommands.BLUETOOTH_OFF -> { bt = false; ShellResult(0, "") }
            RadioCommands.BLUETOOTH_ON -> { bt = true; ShellResult(0, "") }
            PowerSavingSources.ANDROID_OFF -> { saver = false; ShellResult(0, "") }
            PowerSavingSources.ANDROID_ON -> { saver = true; ShellResult(0, "") }
            KeepAwakeCommands.ON -> { proximity = "CLOSE"; ShellResult(0, "Broadcast completed: result=0") }
            KeepAwakeCommands.OFF -> { proximity = "DISABLED"; ShellResult(0, "Broadcast completed: result=0") }
            KeepAwakeCommands.STATE -> ShellResult(0, "  Virtual proximity state: $proximity\n")
            PowerSavingSources.META_COMMAND -> ShellResult(
                0,
                metaSaver?.let {
                    "{ initialized_ 1, developerMode_ 1, enableThermalThrottling_ 1, batterySaverModeEnabled $it, dynamicBatterySaverModeEnabled0 }\n" +
                        "DisplayRefreshRate : 72, TargetRefreshRate : 72\n"
                } ?: "",
            )
            else -> ShellResult(127, "", "unknown")
        }
    }

    override fun wifiOn() = wifi
    override fun bluetoothOn() = bt
    override fun isOn() = saver
    override fun put(on: Boolean): Boolean {
        if (!appPutAllowed) return false
        saver = on
        return true
    }
}

class PowerGuardsTest {
    private val dir: File = TestSupport.tempDir()
    private val mirror: File = TestSupport.tempDir()
    private val store = PowerGuardStore(dir, mirror)
    private val log = ActionLog(File(dir, "log.jsonl"))
    private val clock = TestSupport.clock
    private val dev = PowerShell()

    private fun ctx(loopback: Boolean = true, downloading: Boolean = false, pc: Boolean? = false, keepAwake: Boolean = false, adb: Boolean = true) =
        SleepContext(loopback, downloading, pc, keepAwake, adb)

    // ---- Power saving detection

    @Test
    fun `parses Meta's power saving flag without confusing the dynamic one`() {
        val on = PowerSavingParser.meta("{ initialized_ 1, batterySaverModeEnabled 1, dynamicBatterySaverModeEnabled0 }")
        assertEquals(true, on.first)
        assertEquals(false, on.second)
        val off = PowerSavingParser.meta("{ batterySaverModeEnabled 0, dynamicBatterySaverModeEnabled1 }")
        assertEquals(false, off.first)
        assertEquals(true, off.second)
        // Only the dynamic flag present: the main flag is unknown, not "on".
        assertNull(PowerSavingParser.meta("{ dynamicBatterySaverModeEnabled1 }").first)
        assertEquals(72 to 90, PowerSavingParser.meta("DisplayRefreshRate : 72, TargetRefreshRate : 90").third)
        assertNull(PowerSavingParser.meta("").first)
    }

    @Test
    fun `parses Android's low_power setting`() {
        assertEquals(true, PowerSavingParser.android("1\n"))
        assertEquals(false, PowerSavingParser.android("0"))
        assertEquals(false, PowerSavingParser.android("null"))
        assertNull(PowerSavingParser.android("Exception"))
    }

    @Test
    fun `check reads Meta's mode only with the bridge and says when it can't`() = runBlocking {
        val ps = PowerSaving(dev, store, dev, log, clock, verifyDelayMs = 1)
        val withBridge = ps.check(bridgeUp = true)
        assertEquals(true, withBridge.meta)
        assertTrue(withBridge.capped)
        assertEquals(72, withBridge.displayHz)
        val without = ps.check(bridgeUp = false)
        assertTrue(without.metaUnknown)
        assertFalse(without.capped)
        dev.metaSaver = 0
        assertFalse(ps.check(true).capped)
    }

    @Test
    fun `turning Android's battery saver off is journalled and undone`() = runBlocking {
        dev.saver = true
        val ps = PowerSaving(dev, store, dev, log, clock, verifyDelayMs = 1)
        assertTrue(ps.turnOffAndroid().ok)
        assertFalse(dev.saver)
        assertNotNull(store.read().saver)
        assertTrue(File(mirror, PowerGuardStore.FILE).isFile)
        assertTrue(ps.undo().ok)
        assertTrue(dev.saver)
        assertNull(store.read().saver)
    }

    @Test
    fun `battery saver falls back to the app's settings permission and clears the journal on failure`() = runBlocking {
        dev.saver = true
        dev.refuse += PowerSavingSources.ANDROID_OFF
        val ps = PowerSaving(dev, store, dev, log, clock, verifyDelayMs = 1)
        assertTrue(ps.turnOffAndroid().ok)
        assertFalse(dev.saver)
        dev.saver = true
        store.update { it.copy(saver = null) }
        dev.appPutAllowed = false
        assertFalse(ps.turnOffAndroid().ok)
        assertNull(store.read().saver)
    }

    @Test
    fun `switching battery saver on by hand ends Q2I's undo`() = runBlocking {
        dev.saver = true
        val ps = PowerSaving(dev, store, dev, log, clock, verifyDelayMs = 1)
        ps.turnOffAndroid()
        dev.saver = true
        ps.check(bridgeUp = false)
        assertNull(store.read().saver)
    }

    // ---- Keep awake

    @Test
    fun `parses install sessions from the package dump`() {
        val dump = """
            Active install sessions:
              Session 1234:
                userId=0 mOriginalInstallerUid=10050 mOriginalInstallerPackageName=com.oculus.ocms
                mInstallerUid=10050
                mClientProgress=0.4 mProgress=0.36 mCommitted=false
                params.mode=1 installFlags=0x12 installLocation=1 appPackageName=com.beatgames.beatsaber
              Session 99:
                userId=0 mOriginalInstallerPackageName=com.android.shell
                appPackageName=null
            Historical install sessions:
              Session 1:
                mOriginalInstallerPackageName=com.oculus.ocms appPackageName=old.game
        """.trimIndent()
        val s = InstallSessions.parse(dump)
        assertEquals(2, s.size)
        assertEquals(InstallSession(1234, "com.oculus.ocms", "com.beatgames.beatsaber", 0.36f), s[0])
        assertNull(s[1].appPackage)
        assertEquals(listOf(1234), InstallSessions.downloads(s).map { it.id })
        assertTrue(InstallSessions.parse("nothing here").isEmpty())
    }

    @Test
    fun `keep awake ends after quiet checks, at the cap, and never on a broken check`() {
        val start = Instant.parse("2026-11-18T12:00:00Z")
        val j = KeepAwakePolicy.journal(start, KeepAwakeBy.USER, 3)
        val t = start.plusSeconds(60)
        assertEquals(KeepAwakeStep.Continue(0), KeepAwakePolicy.step(j, t, 1, 1))
        assertEquals(KeepAwakeStep.Continue(1), KeepAwakePolicy.step(j, t, 0, 0))
        assertEquals(KeepAwakeStep.End(KeepAwakeEnd.DONE), KeepAwakePolicy.step(j, t, 0, 1))
        assertEquals(KeepAwakeStep.End(KeepAwakeEnd.DONE), KeepAwakePolicy.step(j, t, null, 1))
        assertEquals(KeepAwakeStep.End(KeepAwakeEnd.CAP), KeepAwakePolicy.step(j, start.plusSeconds(KeepAwakePolicy.CAP_S), 5, 0))
        assertTrue(KeepAwakePolicy.mayResume(j, t, 3))
        assertFalse(KeepAwakePolicy.mayResume(j, t, 4))
        assertFalse(KeepAwakePolicy.mayResume(j, start.plusSeconds(KeepAwakePolicy.CAP_S + 1), 3))
    }

    @Test
    fun `keep awake journals before the broadcast and clears only after undo`() = runBlocking {
        val ka = KeepAwake(dev, store, log, clock)
        assertTrue(ka.start(KeepAwakeBy.USER, 1))
        assertEquals("CLOSE", dev.proximity)
        assertNotNull(store.read().keepAwake)
        dev.connected = false
        assertFalse(ka.stop(KeepAwakeEnd.DONE))
        assertNotNull(store.read().keepAwake, "kept so it is undone later")
        dev.connected = true
        assertTrue(ka.stop(KeepAwakeEnd.STALE))
        assertEquals("DISABLED", dev.proximity)
        assertNull(store.read().keepAwake)
    }

    @Test
    fun `a refused keep awake leaves nothing behind`() = runBlocking {
        dev.refuse += KeepAwakeCommands.ON
        assertFalse(KeepAwake(dev, store, log, clock).start(KeepAwakeBy.AUTO, 1))
        assertNull(store.read().keepAwake)
    }

    // ---- Sleep guard

    @Test
    fun `sleep plan never turns Wi-Fi off without a way back or during downloads`() {
        val cfg = PowerGuardConfig(wifiOff = true, bluetoothOff = true)
        assertEquals(SleepPlan(true, true), SleepGuardPolicy.plan(cfg, true, true, ctx()))
        assertFalse(SleepGuardPolicy.plan(cfg, true, true, ctx(loopback = false)).wifiOff)
        assertFalse(SleepGuardPolicy.plan(cfg, true, true, ctx(downloading = true)).wifiOff)
        assertFalse(SleepGuardPolicy.plan(cfg, true, true, ctx(pc = true)).wifiOff)
        assertFalse(SleepGuardPolicy.plan(cfg, true, true, ctx(pc = null)).wifiOff)
        assertNotNull(SleepGuardPolicy.plan(cfg, true, true, ctx(loopback = false)).wifiSkipped)
        // Keep-awake makes the headset count as worn: the guard stays out of the way.
        assertEquals(SleepPlan(false, false), SleepGuardPolicy.plan(cfg, true, true, ctx(keepAwake = true)))
        // Already off: nothing to do and nothing to undo later.
        assertEquals(SleepPlan(false, false), SleepGuardPolicy.plan(cfg, false, false, ctx()))
        assertEquals(SleepPlan(false, false), SleepGuardPolicy.plan(PowerGuardConfig(), true, true, ctx()))
    }

    @Test
    fun `power off only in the same sleep, not charging, not kept awake`() {
        val cfg = PowerGuardConfig(powerOffHours = 8)
        fun d(sleep: Long? = 5, interactive: Boolean = false, plugged: Boolean = false, ka: Boolean = false, dl: Boolean = false, c: PowerGuardConfig = cfg) =
            SleepGuardPolicy.powerOff(c, 5, sleep, interactive, plugged, ka, dl)
        assertEquals(PowerOffDecision.Go, d())
        assertIs<PowerOffDecision.Skip>(d(interactive = true))
        assertIs<PowerOffDecision.Skip>(d(sleep = 6))
        assertIs<PowerOffDecision.Skip>(d(sleep = null))
        assertIs<PowerOffDecision.Skip>(d(plugged = true))
        assertEquals(PowerOffDecision.Go, d(plugged = true, c = cfg.copy(powerOffWhenPlugged = true)))
        assertIs<PowerOffDecision.Skip>(d(ka = true))
        assertIs<PowerOffDecision.Skip>(d(dl = true))
        assertIs<PowerOffDecision.Skip>(d(c = PowerGuardConfig()))
        assertEquals(8 * 3_600_000L, SleepGuardPolicy.powerOffDelayMs(8))
        assertEquals(0, SleepGuardPolicy.validHours(5))
    }

    @Test
    fun `sleep then wake puts the radios back exactly`() = runBlocking {
        store.update { it.copy(config = PowerGuardConfig(wifiOff = true, bluetoothOff = true)) }
        val g = SleepGuard(dev, store, dev, log, clock, verifyDelayMs = 1)
        val r = g.applySleep(42, 1, ctx())
        assertTrue(r.wifiOff && r.bluetoothOff)
        assertEquals(false, dev.wifi)
        assertEquals(false, dev.bt)
        val j = assertNotNull(store.read().sleep)
        assertTrue(j.wifiOffByQ2i && j.bluetoothOffByQ2i && j.adbWifiWasOn)
        // Bluetooth first, Wi-Fi last (Wi-Fi off may end the command's own connection).
        assertTrue(dev.commands.indexOf(RadioCommands.BLUETOOTH_OFF) < dev.commands.indexOf(RadioCommands.WIFI_OFF))
        val w = g.wake()
        assertTrue(w.ok && w.wifiRestored && w.bluetoothRestored && w.adbWifiWasOn)
        assertEquals(true, dev.wifi)
        assertEquals(true, dev.bt)
        assertNull(store.read().sleep)
    }

    @Test
    fun `wake leaves alone what the user switched on and keeps what failed`() = runBlocking {
        store.update { it.copy(config = PowerGuardConfig(wifiOff = true, bluetoothOff = true)) }
        val g = SleepGuard(dev, store, dev, log, clock, verifyDelayMs = 1)
        g.applySleep(1, 1, ctx())
        dev.bt = true // the user switched Bluetooth on by hand
        dev.connected = false // no way to reach the shell yet
        val w = g.wake()
        assertFalse(w.ok)
        assertFalse(dev.commands.contains(RadioCommands.BLUETOOTH_ON))
        val j = assertNotNull(store.read().sleep)
        assertTrue(j.wifiOffByQ2i)
        assertFalse(j.bluetoothOffByQ2i)
        dev.connected = true
        assertTrue(g.wake().ok)
        assertNull(store.read().sleep)
    }

    @Test
    fun `a sent radio command stays recorded even when the radio doesn't read off, and wake leaves it alone`() = runBlocking {
        store.update { it.copy(config = PowerGuardConfig(wifiOff = true, bluetoothOff = true)) }
        dev.refuse += RadioCommands.BLUETOOTH_OFF
        val g = SleepGuard(dev, store, dev, log, clock, verifyDelayMs = 1)
        val r = g.applySleep(1, 1, ctx())
        assertFalse(r.bluetoothOff)
        assertTrue(r.wifiOff)
        assertTrue(store.read().sleep!!.bluetoothOffByQ2i, "sent, so recorded")
        assertTrue(g.wake().ok)
        // Bluetooth still reads on: nothing to switch back on.
        assertFalse(dev.commands.contains(RadioCommands.BLUETOOTH_ON))
        assertNull(store.read().sleep)
    }

    @Test
    fun `a headset that wakes up before a radio command keeps that radio and leaves no journal`() = runBlocking {
        store.update { it.copy(config = PowerGuardConfig(wifiOff = true, bluetoothOff = true)) }
        val g = SleepGuard(dev, store, dev, log, clock, verifyDelayMs = 1)
        // Asleep for the first check only: woke up before Bluetooth's command.
        var checks = 0
        val r = g.applySleep(1, 1, ctx(), stillAsleep = { checks++ == 0 })
        assertFalse(r.bluetoothOff || r.wifiOff)
        assertFalse(dev.commands.contains(RadioCommands.BLUETOOTH_OFF))
        assertFalse(dev.commands.contains(RadioCommands.WIFI_OFF))
        assertNull(store.read().sleep)
        // Asleep through Bluetooth, awake before Wi-Fi: only Bluetooth is recorded.
        checks = 0
        g.applySleep(2, 1, ctx(), stillAsleep = { checks++ < 2 })
        val j = assertNotNull(store.read().sleep)
        assertTrue(j.bluetoothOffByQ2i)
        assertFalse(j.wifiOffByQ2i)
        assertFalse(dev.commands.contains(RadioCommands.WIFI_OFF))
    }

    @Test
    fun `an unknown download count counts as downloading`() {
        assertTrue(SleepGuardPolicy.downloading(null))
        assertTrue(SleepGuardPolicy.downloading(2))
        assertFalse(SleepGuardPolicy.downloading(0))
    }

    @Test
    fun `a failed keep awake start keeps its journal when the undo isn't confirmed`() = runBlocking {
        dev.refuse += KeepAwakeCommands.ON
        dev.refuse += KeepAwakeCommands.OFF
        assertFalse(KeepAwake(dev, store, log, clock).start(KeepAwakeBy.USER, 1))
        assertNotNull(store.read().keepAwake)
        Unit
    }

    @Test
    fun `reconcile reads the real state before sending anything`() = runBlocking {
        val ka = KeepAwake(dev, store, log, clock)
        assertEquals(KeepAwakeState.NONE, ka.reconcile())
        ka.start(KeepAwakeBy.USER, 1)
        assertEquals(KeepAwakeState.ON, ka.reconcile())
        assertNotNull(store.read().keepAwake)
        // A restart (or anything else) already put it back: cleared without a command.
        dev.proximity = "DISABLED"
        val before = dev.commands.size
        assertEquals(KeepAwakeState.CLEARED, ka.reconcile())
        assertNull(store.read().keepAwake)
        assertFalse(dev.commands.drop(before).contains(KeepAwakeCommands.OFF))
        ka.start(KeepAwakeBy.USER, 1)
        dev.connected = false
        assertEquals(KeepAwakeState.UNKNOWN, ka.reconcile())
        assertNotNull(store.read().keepAwake)
        Unit
    }

    @Test
    fun `failed undo retries back off and are bounded`() {
        assertEquals(2 * 60_000L, KeepAwakeRetry.delayMs(1))
        assertEquals(4 * 60_000L, KeepAwakeRetry.delayMs(2))
        assertEquals(15 * 60_000L, KeepAwakeRetry.delayMs(KeepAwakeRetry.MAX_ATTEMPTS))
        assertNull(KeepAwakeRetry.delayMs(KeepAwakeRetry.MAX_ATTEMPTS + 1))
        assertNull(KeepAwakeRetry.delayMs(0))
    }

    @Test
    fun `power json survives a damaged file through its backup and reads defaults otherwise`() {
        store.update { it.copy(config = PowerGuardConfig(powerOffHours = 8)) }
        File(dir, PowerGuardStore.FILE).writeText("{broken")
        assertEquals(8, store.read().config.powerOffHours)
        File(dir, PowerGuardStore.FILE + ".bak").writeText("{broken")
        assertEquals(PowerGuardState(), store.read())
    }

    @Test
    fun `a staged system update from Meta's updater is not a download`() {
        // Shape seen on v210: an updater session from August 2025, staged, still at 0 %, with a child session.
        val dump = """
Active install sessions:
  Active Session 695557755:
    userId=0 mOriginalInstallerUid=10027 mOriginalInstallerPackageName=com.oculus.updater 
    installerPackageName=com.oculus.updater installInitiatingPackageName=com.oculus.updater 
    mode=1 installFlags=0x440002 sizeBytes=-1 appPackageName=null 
    installerPackageName=null isMultiPackage=true isStaged=true forceQueryable=false 
    mClientProgress=0.0 mProgress=0.0 mCommitted=false 
    mFinalMessage=null params.isMultiPackage=true params.isStaged=true mParentSessionId=-1 
  Active Session 12345:
    userId=0 mOriginalInstallerUid=10009 mOriginalInstallerPackageName=com.oculus.ocms 
    appPackageName=com.example.game isStaged=false 
    mClientProgress=0.4 mProgress=0.4 mCommitted=false 
Historical install sessions:
""".trimIndent()
        val all = InstallSessions.parse(dump)
        assertEquals(2, all.size)
        assertTrue(all.first { it.id == 695557755 }.staged)
        assertEquals(listOf(12345), InstallSessions.downloads(all).map { it.id })
        assertTrue(InstallSessions.downloads(listOf(InstallSession(1, "com.oculus.updater", "com.oculus.ocms", 0f))).isEmpty())
    }
}
