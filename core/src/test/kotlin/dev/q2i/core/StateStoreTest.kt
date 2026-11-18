package dev.q2i.core

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StateStoreTest {
    @Test fun snapshotAndAppliedRoundTripInBriefFormat() {
        val dir = TestSupport.tempDir()
        val store = StateStore(dir)
        assertNull(store.readSnapshot())
        assertEquals(Applied(), store.readApplied())

        store.writeSnapshot(Snapshot(takenAt = "2026-11-18T12:00:00Z", osBuild = "B", packages = mapOf("com.a.b" to PackageState(true, 40, "default"))))
        store.writeApplied(Applied(disabled = listOf("com.a.b"), sleeping = listOf("com.c.d"), props = mapOf("debug.oculus.x" to "1")))

        val snap = File(dir, "snapshot.json").readText()
        assertTrue(snap.contains("\"schema\":1"))
        assertTrue(snap.contains("\"com.a.b\":{\"enabled\":true,\"bucket\":40,\"runAnyInBackground\":\"default\"}"))
        val applied = File(dir, "applied.json").readText()
        assertTrue(applied.contains("\"disabled\":[\"com.a.b\"]") && applied.contains("\"sleeping\":[\"com.c.d\"]"))
        assertTrue(applied.contains("\"props\":{\"debug.oculus.x\":\"1\"}"))
        assertEquals(listOf("com.c.d"), store.readApplied().sleeping)
        assertEquals(40, store.readSnapshot()!!.packages["com.a.b"]!!.bucket)
    }

    @Test fun readsSnapshotWrittenByPcScript() {
        val dir = TestSupport.tempDir()
        File(dir, "snapshot.json").writeText(
            """{"schema":1,"takenAt":"2026-11-18T10:00:00Z","osBuild":"X","packages":{"com.oculus.explore":{"enabled":false,"bucket":45,"runAnyInBackground":"ignore"}}}""",
        )
        val p = StateStore(dir).readSnapshot()!!.packages.getValue("com.oculus.explore")
        assertEquals(PackageState(false, 45, "ignore"), p)
    }

    private fun entry(i: Int) = LogEntry("2026-11-18T12:00:00Z", LogKind.info, null, "entry $i", LogBy.user, true)

    @Test fun actionLogRotatesAndKeepsTheNewest() {
        val dir = TestSupport.tempDir()
        val mirror = TestSupport.tempDir()
        val log = StateStore(dir, mirror).log
        repeat(10) { log.append(entry(it)) }
        File(dir, "log.jsonl").appendText("garbage line\n{\"t\":\"cut\n")
        for (i in 10 until 2_500) log.append(entry(i))
        val lines = File(dir, "log.jsonl").readLines()
        assertTrue(lines.size <= 2_000, "lines: ${lines.size}")
        assertTrue(lines.none { it.startsWith("garbage") || it.contains("\"cut") })
        val all = log.readAll()
        assertEquals("entry 2499", all.last().detail)
        assertEquals((2_499 - all.size + 1 until 2_500).map { "entry $it" }, all.map { it.detail })
        assertEquals((2_492 until 2_500).map { "entry $it" }, log.readRecent(8).map { it.detail })
        // The previous generation holds older entries, and the mirror matches the private copy.
        assertTrue(File(dir, "log.1.jsonl").readLines().isNotEmpty())
        assertEquals(File(dir, "log.jsonl").readText(), File(mirror, "log.jsonl").readText())
    }

    @Test fun readRecentSkipsBadLinesAndHandlesShortLogs() {
        val dir = TestSupport.tempDir()
        val log = StateStore(dir).log
        assertTrue(log.readRecent(8).isEmpty())
        log.append(entry(1))
        File(dir, "log.jsonl").appendText("garbage\n")
        log.append(entry(2))
        assertEquals(listOf("entry 1", "entry 2"), log.readRecent(8).map { it.detail })
        assertEquals(listOf("entry 2"), log.readRecent(1).map { it.detail })
        // Long lines across the 8 KB read window.
        val long = "x".repeat(20_000)
        log.append(LogEntry("2026-11-18T12:00:00Z", LogKind.info, null, long, LogBy.user, true))
        log.append(entry(3))
        assertEquals(listOf("entry 2", long, "entry 3"), log.readRecent(3).map { it.detail })
    }

    @Test fun actionLogIsAppendOnlyJsonl() {
        val dir = TestSupport.tempDir()
        val log = StateStore(dir).log
        log.append(LogEntry("2026-11-18T12:00:00Z", LogKind.disable, "com.oculus.explore", "Balanced", LogBy.profile, true))
        log.append(LogEntry("2026-11-18T12:01:00Z", LogKind.info, null, "bridge unavailable after restart", LogBy.boot, true))
        File(dir, "log.jsonl").appendText("garbage line\n")
        val lines = File(dir, "log.jsonl").readLines()
        assertEquals(3, lines.size)
        assertEquals(
            """{"t":"2026-11-18T12:00:00Z","kind":"disable","pkg":"com.oculus.explore","detail":"Balanced","by":"profile","ok":true}""",
            lines[0],
        )
        val entries = log.readAll()
        assertEquals(2, entries.size)
        assertEquals(LogBy.boot, entries[1].by)
        assertNull(entries[1].pkg)
    }

    @Test fun privateCopyIsAuthoritativeAndMirroredForPcScripts() {
        val private = TestSupport.tempDir()
        val mirror = TestSupport.tempDir()
        val store = StateStore(private, mirror)
        store.writeApplied(Applied(disabled = listOf("com.a.b")))
        store.writeOverrides(mapOf("com.a.b" to Override.OFF))
        store.log.append(LogEntry("2026-11-18T12:00:00Z", LogKind.disable, "com.a.b", "x", LogBy.user, true))
        assertEquals(File(private, "applied.json").readText(), File(mirror, "applied.json").readText())
        assertTrue(File(mirror, "overrides.json").isFile)
        assertEquals(File(private, "log.jsonl").readText(), File(mirror, "log.jsonl").readText())
        // Editing the mirror changes nothing Q2I reads.
        File(mirror, "applied.json").writeText("""{"schema":1,"disabled":["com.evil.x"]}""")
        assertEquals(listOf("com.a.b"), store.readApplied().disabled)
        assertNull(store.lastMirrorError)
    }

    @Test fun migratesFromSharedStorageOnce() {
        val old = TestSupport.tempDir()
        File(old, "snapshot.json").writeText("""{"schema":1,"takenAt":"T","osBuild":"B","packages":{"com.a.b":{"enabled":true}}}""")
        File(old, "applied.json").writeText("""{"schema":1,"disabled":["com.a.b"]}""")
        val private = File(TestSupport.tempDir(), "state")
        val store = StateStore(private, old)
        assertEquals(listOf("snapshot.json", "applied.json"), store.migrateFrom(old))
        assertEquals(listOf("com.a.b"), store.readApplied().disabled)
        // A second run never copies again, even if the shared copy changes.
        File(old, "applied.json").writeText("""{"schema":1,"disabled":["com.evil.x"]}""")
        assertTrue(store.migrateFrom(old).isEmpty())
        assertEquals(listOf("com.a.b"), store.readApplied().disabled)
    }
}
