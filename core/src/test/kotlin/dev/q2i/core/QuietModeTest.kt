package dev.q2i.core

import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A model of Android's zen_mode setting and `cmd notification set_dnd`. */
private class DndShell(var zen: Int = 0) : Shell {
    var connected = true
    var refuseSet = false
    val commands = mutableListOf<String>()

    override suspend fun run(cmd: String): ShellResult {
        commands += cmd
        if (!connected) return ShellResult(-1, "", "Not connected")
        return when {
            cmd == QuietCommands.READ -> ShellResult(0, "$zen\n")
            cmd.startsWith("cmd notification set_dnd ") -> {
                if (refuseSet) return ShellResult(255, "", "Exception: not allowed")
                zen = when (cmd.substringAfterLast(' ')) {
                    "off", "all" -> 0
                    "priority" -> 1
                    "none", "on" -> 2
                    "alarms" -> 3
                    else -> return ShellResult(255, "", "bad mode")
                }
                ShellResult(0, "")
            }
            else -> ShellResult(127, "", "unknown command")
        }
    }
}

class QuietModeTest {
    private val dir = TestSupport.tempDir()
    private val shell = DndShell()
    private val log = ActionLog(File(dir, "actions.log"))
    private val quiet = QuietMode(shell, dir, log, TestSupport.clock).apply { setEnabled(true) }
    private val game = "com.beatgames.beatsaber"

    @Test fun parse() {
        assertEquals(DndMode.OFF, QuietCommands.parse("0\n"))
        assertEquals(DndMode.ALARMS, QuietCommands.parse("3"))
        assertNull(QuietCommands.parse("null"))
        assertNull(QuietCommands.parse("7"))
        assertEquals("cmd notification set_dnd priority", QuietCommands.set(DndMode.PRIORITY))
    }

    @Test fun disabledDoesNothing() = runBlocking {
        quiet.setEnabled(false)
        assertEquals(QuietOutcome.SKIPPED, quiet.start(1, game).outcome)
        assertTrue(shell.commands.isEmpty())
    }

    @Test fun onDuringTheSessionAndBackAfter() = runBlocking {
        assertEquals(QuietOutcome.ON, quiet.start(1, game).outcome)
        assertEquals(1, shell.zen)
        val j = assertNotNull(quiet.read().journal)
        assertEquals(DndMode.OFF, j.previous)
        assertEquals(QuietOutcome.SKIPPED, quiet.end(2).outcome, "another session's end leaves it alone")
        assertEquals(1, shell.zen)
        assertEquals(QuietOutcome.RESTORED, quiet.end(1).outcome)
        assertEquals(0, shell.zen)
        assertNull(quiet.read().journal)
    }

    @Test fun alreadyOnIsLeftAlone() = runBlocking {
        shell.zen = 3
        assertEquals(QuietOutcome.ALREADY_QUIET, quiet.start(1, game).outcome)
        assertNull(quiet.read().journal)
        assertEquals(QuietOutcome.SKIPPED, quiet.end(1).outcome)
        assertEquals(3, shell.zen)
    }

    @Test fun userChangeDuringTheGameWins() = runBlocking {
        quiet.start(1, game)
        shell.zen = 2 // the user picked "total silence" in the game
        assertEquals(QuietOutcome.RESTORED, quiet.end(1).outcome)
        assertEquals(2, shell.zen)
        assertNull(quiet.read().journal)
    }

    @Test fun lostConnectionKeepsTheJournalForTheNextStart() = runBlocking {
        quiet.start(1, game)
        shell.connected = false
        assertEquals(QuietOutcome.FAILED, quiet.end(1).outcome)
        assertNotNull(quiet.read().journal)
        // Q2I crashed; the next start of the app (no session) repairs it, even from a new instance.
        shell.connected = true
        val again = QuietMode(shell, dir, log, TestSupport.clock)
        assertTrue(again.pending)
        assertEquals(QuietOutcome.RESTORED, again.end(null).outcome)
        assertEquals(0, shell.zen)
        assertFalse(again.pending)
    }

    @Test fun newerGameKeepsTheOriginalLevel() = runBlocking {
        quiet.start(1, game)
        assertEquals(QuietOutcome.ON, quiet.start(2, "com.other.game").outcome)
        val j = assertNotNull(quiet.read().journal)
        assertEquals(2, j.sessionId)
        assertEquals(DndMode.OFF, j.previous)
        assertEquals(QuietOutcome.SKIPPED, quiet.end(1).outcome)
        assertEquals(QuietOutcome.RESTORED, quiet.end(2).outcome)
        assertEquals(0, shell.zen)
    }

    @Test fun refusedCommandLeavesNoJournal() = runBlocking {
        shell.refuseSet = true
        val r = quiet.start(1, game)
        assertEquals(QuietOutcome.FAILED, r.outcome)
        assertNull(quiet.read().journal)
        assertFalse(log.readAll().last().ok)
    }

    @Test fun noConnectionAtStart() = runBlocking {
        shell.connected = false
        assertEquals(QuietOutcome.FAILED, quiet.start(1, game).outcome)
        assertNull(quiet.read().journal)
    }

    @Test fun damagedFileReadsAsOff() {
        File(dir, QuietMode.FILE).writeText("{")
        assertFalse(QuietMode(shell, dir, log, TestSupport.clock).enabled)
    }

    @Test fun orphanedJournalEndsWithTheCurrentSession() = runBlocking {
        // Session 1 switched it on; a newer launch (2) did not take it over (quiet off for it, or unwatched).
        quiet.start(1, game)
        assertEquals(QuietOutcome.SKIPPED, quiet.end(2, current = 1).outcome, "session 1 is still the newest: left alone")
        assertEquals(1, shell.zen)
        assertEquals(QuietOutcome.RESTORED, quiet.end(2, current = 2).outcome, "session 1 was replaced: its journal is orphaned")
        assertEquals(0, shell.zen)
        assertNull(quiet.read().journal)
    }

    @Test fun journalIsMirroredForThePcScripts() = runBlocking {
        val mirror = File(dir, "mirror")
        val q = QuietMode(shell, dir, log, TestSupport.clock, mirror)
        q.start(1, game)
        val copy = Json.decodeFromString(QuietConfig.serializer(), File(mirror, QuietMode.FILE).readText())
        assertEquals(DndMode.OFF, assertNotNull(copy.journal).previous)
        q.end(1)
        assertNull(Json.decodeFromString(QuietConfig.serializer(), File(mirror, QuietMode.FILE).readText()).journal)
    }
}
