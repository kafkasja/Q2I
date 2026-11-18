package dev.q2i.core

import java.io.File
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TrashTest {
    private val now = TestSupport.now
    private val r = FilePaths.ROOT

    private fun entry(id: String, daysAgo: Long, original: String? = "$r/Download/a.apk") =
        TrashEntry(id, original, "a.apk", false, 10, now.minus(Duration.ofDays(daysAgo)).toString())

    @Test fun idsAndPaths() {
        val id = Trash.newId(1_700_000_000_000, -1)
        assertEquals("1700000000000-ffffffff", id)
        assertEquals("${FilePaths.TRASH_DIR}/$id/a b.txt", Trash.itemPath(id, "a b.txt"))
        assertFailsWith<IllegalArgumentException> { Trash.itemPath("../x", "a") }
        assertFailsWith<IllegalArgumentException> { Trash.itemPath(id, "../a") }
    }

    @Test fun expiresAfterSevenDays() {
        val index = TrashIndex(items = listOf(entry("1-00000001", 8), entry("2-00000002", 7), entry("3-00000003", 2)))
        assertEquals(listOf("1-00000001", "2-00000002"), Trash.expired(index, now).map { it.id })
        val bad = entry("4-00000004", 0).copy(deletedAt = "yesterday")
        assertEquals(emptyList(), Trash.expired(TrashIndex(items = listOf(bad)), now))
    }

    @Test fun reconcileDropsGoneAndAddsUnknown() {
        val index = TrashIndex(items = listOf(entry("1-00000001", 1), entry("2-00000002", 1), entry("3-00000003", 1).copy(deletedAt = "x")))
        val onDisk = mapOf(
            "1-00000001" to FileEntry(Trash.itemPath("1-00000001", "a.apk"), false, 10, 0),
            "3-00000003" to FileEntry(Trash.itemPath("3-00000003", "a.apk"), false, 10, 0),
            "9-00000009" to FileEntry(Trash.itemPath("9-00000009", "Mods"), true, 0, 0),
            "8-00000008" to null,
        )
        val out = Trash.reconcile(index, onDisk, now)
        assertEquals(setOf("1-00000001", "3-00000003", "9-00000009"), out.items.map { it.id }.toSet())
        val found = out.items.first { it.id == "9-00000009" }
        assertEquals(null, found.originalPath)
        assertEquals("Mods", found.name)
        assertEquals(now.toString(), out.items.first { it.id == "3-00000003" }.deletedAt)
    }

    @Test fun restoreDirFallsBackToDownload() {
        assertEquals("$r/Documents", Trash.restoreDir(entry("1-00000001", 1, "$r/Documents/a.apk")))
        assertEquals(FilePaths.DOWNLOAD, Trash.restoreDir(entry("1-00000001", 1, null)))
        assertEquals(FilePaths.DOWNLOAD, Trash.restoreDir(entry("1-00000001", 1, "$r/Android/data/com.oculus.vrshell/x/a.apk")))
        assertEquals(FilePaths.DOWNLOAD, Trash.restoreDir(entry("1-00000001", 1, "/sdcard/x/a.apk")))
        assertEquals("$r/Android/data/com.beatgames.beatsaber/files", Trash.restoreDir(entry("1-00000001", 1, "$r/Android/data/com.beatgames.beatsaber/files/a.apk")))
    }

    @Test fun storeKeepsBadIndexAside() {
        val dir = TestSupport.tempDir()
        val store = TrashStore(dir)
        assertEquals(TrashIndex(), store.read())
        store.update { it.copy(items = it.items + entry("1-00000001", 0)) }
        assertEquals(1, store.read().items.size)
        assertTrue(File(dir, ".nomedia").exists())
        File(dir, Trash.INDEX_NAME).writeText("{not json")
        assertEquals(TrashIndex(), store.read())
        assertTrue(File(dir, "index.json.bad").exists())
        File(dir, "1-00000001").mkdirs()
        File(dir, "1-00000001/a.apk").writeText("12345")
        File(dir, "junk").mkdirs()
        val scan = store.scan()
        assertEquals(setOf("1-00000001"), scan.keys)
        assertEquals(5, scan.getValue("1-00000001")?.bytes)
    }

    @Test fun implausibleClocksNeverPurge() {
        val old = entry("1-00000001", 30)
        val index = TrashIndex(items = listOf(old))
        assertEquals(listOf(old), Trash.expired(index, now))
        // The clock fell back to 1970 (or 2000): nothing is purged.
        assertEquals(emptyList(), Trash.expired(index, java.time.Instant.parse("1970-01-02T00:00:00Z")))
        // An entry dated in 1970 (deleted while the clock was wrong) isn't purged; reconcile restarts its period.
        val wrong = TrashEntry("2-00000002", "$r/a", "a", false, 1, "1970-01-01T00:00:00Z")
        val future = TrashEntry("3-00000003", "$r/b", "b", false, 1, now.plus(Duration.ofDays(400)).toString())
        val both = TrashIndex(items = listOf(wrong, future))
        assertEquals(emptyList(), Trash.expired(both, now))
        val disk = mapOf("2-00000002" to FileEntry("${Trash.itemDir("2-00000002")}/a", false, 1, 0), "3-00000003" to FileEntry("${Trash.itemDir("3-00000003")}/b", false, 1, 0))
        val fixed = Trash.reconcile(both, disk, now)
        assertTrue(fixed.items.all { it.deletedAt == now.toString() }, fixed.toString())
    }

    @Test fun pendingEntryOutlivesAnEmptyFolderForADay() {
        val p = entry("1-00000001", 0).copy(pending = true)
        assertEquals(listOf(p.id), Trash.reconcile(TrashIndex(items = listOf(p)), emptyMap(), now).items.map { it.id })
        assertEquals(emptyList(), Trash.expired(TrashIndex(items = listOf(p.copy(deletedAt = now.minus(Duration.ofDays(9)).toString()))), now))
        val old = p.copy(deletedAt = now.minus(Duration.ofDays(2)).toString())
        assertEquals(emptyList(), Trash.reconcile(TrashIndex(items = listOf(old)), emptyMap(), now).items)
        // Once the item arrived the entry is an ordinary one.
        val disk = mapOf(p.id to FileEntry(p.path, false, 10, 0))
        assertEquals(false, Trash.reconcile(TrashIndex(items = listOf(p)), disk, now).items.single().pending)
    }

    @Test fun scanIgnoresPartials() {
        val dir = TestSupport.tempDir()
        File(dir, "1-00000001").mkdirs()
        File(dir, "1-00000001/.q2ipart-0000000000000001").writeText("half")
        assertEquals(mapOf("1-00000001" to null), TrashStore(dir).scan())
    }

    @Test fun stagingKeepsCopiesForHours() {
        val made = 1_700_000_000_000L
        val name = Trash.newId(made, 1)
        assertFalse(Staging.isExpired(name, made, made + 60_000), "a copy handed to another app may still be open")
        assertTrue(Staging.isExpired(name, made, made + Staging.KEEP_MS + 1))
        assertFalse(Staging.isExpired("other", made + Staging.KEEP_MS, made + Staging.KEEP_MS + 1))
    }
}
