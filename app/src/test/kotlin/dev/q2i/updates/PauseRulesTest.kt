package dev.q2i.updates

import dev.q2i.core.OsUpdateMode
import dev.q2i.core.UpdatePolicy
import dev.q2i.core.UpdatesConfig
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PauseRulesTest {
    private val t0 = Instant.parse("2026-11-01T10:00:00Z")
    private val build = "oculus/hollywood/1"
    private val paused = UpdatePolicy.pause(UpdatesConfig(), t0)
    private val updating = UpdatePolicy.updateNow(paused, t0, build)

    @Test fun pausedBlocksAndOffDoesNot() {
        assertTrue(PauseRules.shouldBlock(paused, t0, build))
        assertFalse(PauseRules.shouldBlock(UpdatesConfig(), t0, build))
    }

    @Test fun updateNowWindowLetsUpdatesThrough() {
        assertEquals(OsUpdateMode.UPDATING, updating.osMode)
        assertFalse(PauseRules.shouldBlock(updating, t0.plus(Duration.ofHours(23)), build))
    }

    @Test fun windowOverBlocksBeforeTheMainProcessRecordsIt() {
        assertTrue(PauseRules.shouldBlock(updating, t0.plus(Duration.ofHours(24)), build))
    }

    @Test fun newBuildBlocksAgain() {
        assertTrue(PauseRules.shouldBlock(updating, t0.plus(Duration.ofMinutes(30)), "oculus/hollywood/2"))
    }

    @Test fun planWindowLastsUntilTheBuildChanges() {
        val open = UpdatePolicy.openUntilNewBuild(paused, t0, build)
        assertFalse(PauseRules.shouldBlock(open, t0.plus(Duration.ofDays(30)), build), "no 24-hour limit")
        assertTrue(PauseRules.shouldBlock(open, t0.plus(Duration.ofMinutes(5)), "oculus/hollywood/2"), "blocks before unlock after the update")
    }

    @Test fun windowCheckRunsJustAfterTheEnd() {
        val end = t0.plus(Duration.ofHours(24))
        assertEquals(Duration.ofHours(24).toMillis() + PauseRules.GRACE_MS, PauseRules.delayUntil(end, t0))
        assertEquals(0, PauseRules.delayUntil(t0, end))
    }
}
