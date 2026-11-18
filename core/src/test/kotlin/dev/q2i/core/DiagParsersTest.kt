package dev.q2i.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Sanitized real probe output from a Quest 2 (Horizon OS v210), in src/test/resources/diag/. */
object Fixtures {
    fun text(name: String): String =
        requireNotNull(Fixtures::class.java.getResource("/diag/$name")) { "Missing fixture $name" }.readText()

    val checkin: CheckinReport by lazy { requireNotNull(Checkin.parse(text("checkin.txt"))) }
    val exempt: Set<String> by lazy { DiagParsers.idleWhitelist(text("whitelist.txt")) }

    /** A snapshot built from the fixtures, as the app would build it with the bridge connected. */
    fun snapshot(showExperimental: Boolean = false, bridge: Boolean = true) = DiagnosticsSnapshot(
        takenAtEpochS = TestSupport.now.epochSecond,
        bridgeConnected = bridge,
        battery = BatteryNow(84, plugged = false, charging = false, currentUa = -350_000, chargeCounterUah = 2_704_201, voltageMv = 4289, tempDeciC = 375, cycleCount = 212, health = 2),
        checkin = checkin,
        thermal = DiagParsers.thermal(text("thermal.txt")),
        vrPower = DiagParsers.vrPower(text("vrpower.txt")),
        rc = DiagParsers.rcProps(text("rc.txt")),
        meta = DiagParsers.metaProcesses(DiagParsers.lru(text("lru.txt"))),
        memory = MemoryNow(6_000_000_000, 2_900_000_000, false),
        controllers = DiagParsers.controllers(text("ovrremote.txt")),
        disk = DiagParsers.diskStats(text("diskstats.txt")),
        freeBytes = 147_000_000_000,
        exempt = exempt,
        offenders = BackgroundRanker.rank(checkin, exempt, { "The catalog does not allow deep sleep for this" }, emptySet()),
        sharedFiles = emptyList(),
        leftovers = emptyList(),
        drain = null,
        showExperimental = showExperimental,
        designMah = QUEST2_DESIGN_MAH,
    )
}

class DiagParsersTest {
    @Test fun thermalUsesCurrentBlockOnly() {
        val t = assertNotNull(DiagParsers.thermal(Fixtures.text("thermal.txt")))
        assertEquals(0, t.status)
        assertEquals(58.614, assertNotNull(t.max(SensorKind.CPU)), 0.01) // the "Cached" block has 69.818
        assertEquals(37.4, assertNotNull(t.max(SensorKind.BATTERY)), 0.01)
        assertEquals(38.202, assertNotNull(t.frontPanel), 0.01)
        assertEquals(56.84, assertNotNull(t.max(SensorKind.GPU)), 0.01)
    }

    @Test fun vrPower() {
        val v = assertNotNull(DiagParsers.vrPower(Fixtures.text("vrpower.txt")))
        assertEquals(14_400_000L, v.autoSleepMs)
        assertEquals(false, v.autoSleepDisabled)
        assertEquals("HEADSET_UNMOUNTED", v.state)
        assertEquals("DISABLED", v.virtualProximity)
        assertTrue(v.events.isNotEmpty())
        assertEquals("transition from HEADSET_MOUNTED to HEADSET_UNMOUNTED", v.events[3].text)
    }

    @Test fun rcProps() {
        val rc = assertNotNull(DiagParsers.rcProps(Fixtures.text("rc.txt")))
        assertEquals(false, rc.disableAutosleep)
        assertEquals(false, rc.setProximityClose)
    }

    @Test fun lru() {
        val entries = DiagParsers.lru(Fixtures.text("lru.txt"))
        assertEquals(49, entries.size) // #48 … #0, header lines skipped
        val updater = entries.first { it.process == "com.oculus.updater" }
        assertEquals("cch+", updater.adj)
        assertEquals("SVC", updater.procState)
        assertTrue(updater.cached)
        val systemux = entries.first { it.process == "com.oculus.systemux:SystemUX" }
        assertEquals("TOP", systemux.procState)
        assertEquals("com.oculus.systemux", systemux.pkg)
        assertFalse(systemux.cached)
        assertEquals("CEM", entries.first { it.pid == 2684 }.procState) // "fg + 1"
        val meta = DiagParsers.metaProcesses(entries)
        assertTrue(meta.active > 0 && meta.cached > 0)
    }

    @Test fun diskStats() {
        val d = assertNotNull(DiagParsers.diskStats(Fixtures.text("diskstats.txt")))
        assertEquals(4_577_898_496L, d.appCacheBytes)
        assertEquals(78_576_464_384L, d.appBytes)
        assertEquals(144_282_164L * 1024, d.dataFreeBytes)
        assertEquals(242_680_204L * 1024, d.dataTotalBytes)
        assertTrue(assertNotNull(d.cacheByPackage["com.roblox.client"]) > 1_000_000_000)
    }

    @Test fun idleWhitelist() {
        val w = DiagParsers.idleWhitelist(Fixtures.text("whitelist.txt"))
        assertTrue("com.oculus.ocms" in w)
        assertTrue("com.oculus.vrshell" in w)
    }

    @Test fun controllers() {
        val c = DiagParsers.controllers(Fixtures.text("ovrremote.txt"))
        assertEquals(listOf("Right" to 60, "Left" to 40), c.map { it.side to it.pct })
        assertEquals("Searching", c[0].status)
    }

    @Test fun androidFolders() {
        val f = DiagParsers.androidFolders(Fixtures.text("du.txt"))
        val zenith = f.first { it.pkg == "com.ramenvr.zenith" && it.root == AndroidRoot.DATA }
        assertEquals(15_508_939L * 1024, zenith.bytes)
        assertTrue(f.any { it.root == AndroidRoot.OBB && it.pkg == "com.AEXLAB.VAIL" })
    }

    @Test fun androidFoldersDropsInvalidNames() {
        val f = DiagParsers.androidFolders("12\t/sdcard/Android/data/bad name\n5\t/sdcard/Android/data/x;rm\n7\t/sdcard/Android/obb/com.ok.app\n")
        assertEquals(listOf("com.ok.app"), f.map { it.pkg })
    }

    @Test fun unknownOutputGivesNullOrEmpty() {
        val denied = "Permission Denial: can't dump from pid=123, uid=10112 without permission android.permission.DUMP"
        for (s in listOf("", denied, "Can't find service: vrpowermanager")) {
            assertNull(DiagParsers.thermal(s))
            assertNull(DiagParsers.vrPower(s))
            assertNull(DiagParsers.rcProps(s))
            assertNull(DiagParsers.diskStats(s))
            assertTrue(DiagParsers.lru(s).isEmpty())
            assertTrue(DiagParsers.controllers(s).isEmpty())
            assertTrue(DiagParsers.idleWhitelist(s).isEmpty())
            assertTrue(DiagParsers.androidFolders(s).isEmpty())
        }
    }

    @Test fun crlfOutputParses() {
        val v = assertNotNull(DiagParsers.vrPower(Fixtures.text("vrpower.txt").replace("\n", "\r\n")))
        assertEquals(14_400_000L, v.autoSleepMs)
        assertEquals("com.oculus.ocms" in DiagParsers.idleWhitelist(Fixtures.text("whitelist.txt").replace("\n", "\r\n")), true)
    }
}

class DiagCommandTest {
    @Test fun commandsAreReadOnly() {
        val forbidden = listOf("--checkin", "--reset", "SET_PROPERTY", "rm ", "setprop")
        for (c in DiagCommand.entries) {
            for (f in forbidden) assertFalse(f in c.cmd, "${c.name} contains $f")
        }
    }
}
