package dev.q2i.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CheckinTest {
    private val r = Fixtures.checkin

    @Test fun parsesWindow() {
        assertEquals(36, r.version)
        assertEquals(91_990_423L, r.batteryRealtimeMs)
        assertEquals(3221, r.estimatedCapacityMah)
        assertEquals(3317, r.learnedMah)
        assertEquals(1008, r.dischargeMah)
        assertEquals(503, r.screenOffDischargeMah)
        assertEquals(258, r.deepDozeDischargeMah)
        assertEquals(1_111_435L, r.screenOnMs)
        assertEquals(88_469_709L, r.deepIdleMs)
        assertEquals(0.962, assertNotNull(r.asleepShare), 0.001)
    }

    @Test fun parsesUids() {
        assertEquals(listOf("com.oculus.ocms"), r.uidPackages[10009])
        assertEquals(10009, r.uidOf("com.oculus.ocms"))
        assertEquals(640_097L, assertNotNull(r.cpu[10009]).totalMs)
        assertEquals(924_653L, r.uidWakelockMs[10009])
        val lock = r.wakelocks.first { it.name == "TimedWifiLock::installer_lock" }
        assertEquals(10009, lock.uid)
        assertEquals(924_435L, lock.partialTotalMs)
        assertEquals(926_714L, r.kernelWakelocks.first { it.name == "qcom_rx_wakelock" }.ms)
        val spmi = r.kernelWakelocks.first { it.name == "c440000.qcom,spmi:qcom,pm8150b@2:qpnp,fg" }
        assertEquals(9969L, spmi.ms)
        assertEquals(43688, spmi.count)
        val job = r.jobs.first { it.name == "com.oculus.ocms/.updates.auto.AutoUpdateJobService" }
        assertEquals(1, job.count)
        assertEquals(77_867L, job.totalMs)
        assertEquals(21, r.steps.size)
        assertEquals(DischargeStep(44_776, 77, screenOn = true, deviceIdle = false), r.steps[0])
        assertEquals(null, r.steps[1].screenOn)
    }

    @Test fun totals() {
        val t = r.totals(setOf(10009))
        assertEquals(91_990_423L, t.batteryRealtimeMs)
        assertEquals(258, t.deepDozeMah)
        val ocms = assertNotNull(t.uids[10009])
        assertEquals(640_097L, ocms.cpuMs)
        assertEquals(924_653L, ocms.awakeMs)
        assertEquals(1, ocms.autoUpdateRuns)
        assertTrue(ocms.jobRuns >= 1)
    }

    @Test fun wakelockNameWithComma() {
        val text = """
            9,0,i,vers,36,212,X,X
            9,0,l,bt,20,7200000,1,2,3,4,5,6,3221,3317000,3317000,0
            9,10050,l,wl,lock,with,commas,0,f,0,0,0,0,500,p,7,0,300,1234,0,bp,0,0,0,0,0,w,0,0,0,0
        """.trimIndent()
        val rep = assertNotNull(Checkin.parse(text))
        val wl = rep.wakelocks.single()
        assertEquals("lock,with,commas", wl.name)
        assertEquals(1234L, wl.partialTotalMs)
        assertEquals(7, wl.partialCount)
        assertEquals(10050, wl.uid)
        assertEquals(2.0, rep.batteryHours, 1e-9)
    }

    @Test fun ignoresGarbage() {
        assertNull(Checkin.parse(""))
        assertNull(Checkin.parse("Permission Denial: can't dump BatteryStats from pid=1, uid=10112"))
        assertNull(Checkin.parse("9,0,i,vers,36\n9,h,1:RESET:TIME:1700000000000\nnot,a,line\n")) // no bt line
        val partial = Checkin.parse("9,0,i,vers,36\n9,0,l,bt,20,1000\n9,x,l,cpu,1,2\n9,10001,l,cpu,abc\n9,10002,l,wl,short\n")
        assertNotNull(partial)
        assertTrue(partial.cpu.isEmpty())
        assertTrue(partial.wakelocks.isEmpty())
        assertEquals(1000L, partial.batteryRealtimeMs)
    }
}
