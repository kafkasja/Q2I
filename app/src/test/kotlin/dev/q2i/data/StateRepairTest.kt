package dev.q2i.data

import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StateRepairTest {
    private fun dir(): File = Files.createTempDirectory("q2i-repair").toFile().apply { deleteOnExit() }
    private val now = Instant.parse("2026-11-18T10:15:30Z")

    @Test fun renamesTheFileAndItsBackupNeverDeletes() {
        val d = dir()
        File(d, "applied.json").writeText("{broken")
        File(d, "applied.json.bak").writeText("{also broken")
        val moved = StateRepair.setAside(d, "applied.json", now)
        assertEquals(listOf("applied.json.damaged-20261118-101530", "applied.json.bak.damaged-20261118-101530"), moved.map { it.name })
        assertFalse(File(d, "applied.json").exists())
        assertFalse(File(d, "applied.json.bak").exists())
        assertEquals("{broken", moved[0].readText())
    }

    @Test fun aSecondSetAsideInTheSameSecondKeepsTheFirst() {
        val d = dir()
        File(d, "snapshot.json").writeText("a")
        StateRepair.setAside(d, "snapshot.json", now)
        File(d, "snapshot.json").writeText("b")
        val second = StateRepair.setAside(d, "snapshot.json", now).single()
        assertEquals("snapshot.json.damaged-20261118-101530-1", second.name)
        assertTrue(File(d, "snapshot.json.damaged-20261118-101530").isFile)
    }

    @Test fun refusesFilesThatAreNotQ2iState() {
        assertFailsWith<IllegalArgumentException> { StateRepair.setAside(dir(), "../outside.json", now) }
        assertFailsWith<IllegalArgumentException> { StateRepair.setAside(dir(), "battery.csv", now) }
    }
}
