package dev.q2i.core

import java.io.File
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
}
