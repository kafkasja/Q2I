package dev.q2i.core

import java.io.File
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UpdatePolicyTest {
    private val t0: Instant = Instant.parse("2026-11-18T12:00:00Z")
    private val paused = UpdatePolicy.pause(UpdatesConfig(), t0)

    @Test fun pauseSetsReminder() {
        assertEquals(OsUpdateMode.PAUSED, paused.osMode)
        assertEquals(t0.toString(), paused.pausedSince)
        assertEquals(t0.plus(Duration.ofDays(30)).toString(), paused.remindAfter)
        assertTrue(UpdatePolicy.blocks(paused))
        assertFalse(UpdatePolicy.reminderDue(paused, t0.plus(Duration.ofDays(29))))
        assertTrue(UpdatePolicy.reminderDue(paused, t0.plus(Duration.ofDays(30))))
    }

    @Test fun offNeverBlocksNorReminds() {
        assertFalse(UpdatePolicy.blocks(UpdatesConfig()))
        assertFalse(UpdatePolicy.reminderDue(UpdatesConfig(), t0))
    }

    @Test fun unparseableReminderIsDue() {
        assertTrue(UpdatePolicy.reminderDue(paused.copy(remindAfter = "not-a-date"), t0))
    }

    @Test fun updateNowOnlyFromPaused() {
        assertEquals(UpdatesConfig(), UpdatePolicy.updateNow(UpdatesConfig(), t0, "B1"))
        val u = UpdatePolicy.updateNow(paused, t0, "B1")
        assertEquals(OsUpdateMode.UPDATING, u.osMode)
        assertEquals("B1", u.updatingFromBuild)
        assertEquals(t0.toString(), u.updatingSince)
        assertFalse(UpdatePolicy.blocks(u))
        assertEquals(t0.plus(Duration.ofHours(24)), UpdatePolicy.windowEndsAt(u))
    }

    @Test fun settle() {
        val u = UpdatePolicy.updateNow(paused, t0, "B1")
        val h1 = t0.plus(Duration.ofHours(1))
        assertEquals(u to null, UpdatePolicy.settle(u, h1, "B1"))

        val (updated, e1) = UpdatePolicy.settle(u, h1, "B2")
        assertEquals(UpdateEvent.UPDATED, e1)
        assertEquals(OsUpdateMode.PAUSED, updated.osMode)
        assertEquals(h1.toString(), updated.pausedSince)
        assertNull(updated.updatingSince)
        assertNull(updated.updatingFromBuild)

        val (ended, e2) = UpdatePolicy.settle(u, t0.plus(Duration.ofHours(24)), "B1")
        assertEquals(UpdateEvent.WINDOW_ENDED, e2)
        assertEquals(OsUpdateMode.PAUSED, ended.osMode)

        val (broken, e3) = UpdatePolicy.settle(u.copy(updatingSince = "garbage"), h1, "B1")
        assertEquals(UpdateEvent.WINDOW_ENDED, e3)
        assertEquals(OsUpdateMode.PAUSED, broken.osMode)

        assertEquals(paused to null, UpdatePolicy.settle(paused, h1, "B2"))
    }

    @Test fun snoozeAndResume() {
        val later = t0.plus(Duration.ofDays(31))
        assertEquals(later.plus(Duration.ofDays(30)).toString(), UpdatePolicy.snooze(paused, later).remindAfter)
        assertEquals(UpdatesConfig(), UpdatePolicy.snooze(UpdatesConfig(), later))
        val r = UpdatePolicy.resume(UpdatePolicy.updateNow(paused, t0, "B1"))
        assertEquals(OsUpdateMode.OFF, r.osMode)
        assertNull(r.pausedSince)
        assertNull(r.remindAfter)
        assertNull(r.updatingSince)
        assertNull(r.updatingFromBuild)
    }

    @Test fun pausedDays() {
        assertEquals(3L, UpdatePolicy.pausedDays(paused, t0.plus(Duration.ofHours(80))))
        assertNull(UpdatePolicy.pausedDays(UpdatesConfig(), t0))
    }

    @Test fun storeRoundTripAndMirror() {
        val dir = TestSupport.tempDir()
        val mirror = File(TestSupport.tempDir(), "state")
        val store = UpdateStore(dir, mirror)
        val example = UpdatesConfig(
            schema = 1,
            osMode = OsUpdateMode.PAUSED,
            pausedSince = "2026-11-18T12:00:00Z",
            remindAfter = "2026-12-18T12:00:00Z",
            appUpdatesPaused = true,
            components = UpdateCommands.OCMS_AUTO_UPDATE.associateWith { ComponentState.DEFAULT },
        )
        store.updateConfig { example }
        assertEquals(example, store.readConfig())
        assertEquals(File(dir, UpdateStore.CONFIG).readText(), File(mirror, UpdateStore.CONFIG).readText())
        assertNull(store.lastMirrorError)
        assertFalse("updatingSince" in File(dir, UpdateStore.CONFIG).readText())

        val status = PauseStatus(PauseServiceState.RUNNING, "2026-11-18T12:00:00Z", 3, 4, null, null)
        store.writeStatus(status)
        assertEquals(status, store.readStatus())
        assertFalse(File(mirror, UpdateStore.STATUS).exists())
    }

    @Test fun parsesThePlanExampleText() {
        val dir = TestSupport.tempDir()
        File(dir, UpdateStore.CONFIG).writeText(
            """
            {"schema":1,"osMode":"paused","pausedSince":"2026-11-18T12:00:00Z","remindAfter":"2026-12-18T12:00:00Z",
             "updatingSince":null,"updatingFromBuild":null,"appUpdatesPaused":true,
             "components":{"com.oculus.ocms/.updates.auto.AutoUpdateJobService":"default",
               "com.oculus.ocms/.updates.auto.AutoUpdateWhenChargingJobService":"default",
               "com.oculus.ocms/.updates.auto.AutoUpdateOnScreenOffAlarmReceiver":"default"}}
            """.trimIndent(),
        )
        val c = UpdateStore(dir).readConfig()
        assertEquals(OsUpdateMode.PAUSED, c.osMode)
        assertEquals(3, c.components.size)
    }

    @Test fun corruptConfigIsOffAndNotRenamed() {
        val dir = TestSupport.tempDir()
        val f = File(dir, UpdateStore.CONFIG)
        f.writeText("{\"osMode\":\"paused\",")
        val store = UpdateStore(dir)
        assertNull(store.readConfigOrNull())
        assertEquals(UpdatesConfig(), store.readConfig())
        assertFalse(UpdatePolicy.blocks(store.readConfig()))
        assertTrue(f.isFile)
        assertEquals(listOf(UpdateStore.CONFIG), dir.list()?.toList())
    }

    @Test fun missingFilesAreDefaults() {
        val store = UpdateStore(TestSupport.tempDir())
        assertEquals(UpdatesConfig(), store.readConfigOrNull())
        assertEquals(PauseStatus(), store.readStatus())
    }

    @Test fun windowEndsWhenTheClockGoesBack() {
        val u = UpdatePolicy.updateNow(paused, t0, "B1")
        val (after, e) = UpdatePolicy.settle(u, Instant.parse("2026-01-01T00:00:00Z"), "B1")
        assertEquals(UpdateEvent.WINDOW_ENDED, e)
        assertEquals(OsUpdateMode.PAUSED, after.osMode)
        // A small correction (network time) keeps it open.
        assertEquals(u to null, UpdatePolicy.settle(u, t0.minus(Duration.ofMinutes(2)), "B1"))
        // Also for a window that waits for the new build.
        val untilBuild = u.copy(untilNewBuild = true)
        assertEquals(UpdateEvent.WINDOW_ENDED, UpdatePolicy.settle(untilBuild, t0.minus(Duration.ofDays(3)), "B1").second)
    }
}
