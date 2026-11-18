package dev.q2i.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FileModelTest {
    private val d = "${FilePaths.ROOT}/Download"
    private fun f(name: String, bytes: Long = 0, t: Long = 0, dir: Boolean = false) = FileEntry("$d/$name", dir, bytes, t)

    @Test fun kinds() {
        assertEquals(FileKind.IMAGE, FileNames.kind("a.JPG", false))
        assertEquals(FileKind.VIDEO, FileNames.kind("clip.mp4", false))
        assertEquals(FileKind.APK, FileNames.kind("beat-saber (1).apk", false))
        assertEquals(FileKind.OBB, FileNames.kind("main.31308.com.AnotherAxiom.GorillaTag.obb", false))
        assertEquals(FileKind.ARCHIVE, FileNames.kind("mod.qmod", false))
        assertEquals(FileKind.AUDIO, FileNames.kind("song.egg", false))
        assertEquals(FileKind.TEXT, FileNames.kind("gt.log", false))
        assertEquals(FileKind.SPLIT_APK, FileNames.kind("app.xapk", false))
        assertEquals(FileKind.OTHER, FileNames.kind(".nomedia", false))
        assertEquals(FileKind.OTHER, FileNames.kind("RobloxPlayerLauncher.exe", false))
        assertEquals(FileKind.FOLDER, FileNames.kind("photos.jpg", true))
        assertEquals("", FileNames.extension(".nomedia"))
    }

    @Test fun uniqueNames() {
        assertEquals("a.txt", FileNames.unique("a.txt", setOf("b.txt")))
        assertEquals("a (1).txt", FileNames.unique("a.txt", setOf("A.TXT")))
        assertEquals("a (2).txt", FileNames.unique("a.txt", setOf("a.txt", "a (1).txt")))
        assertEquals("Mods.v2 (1)", FileNames.unique("Mods.v2", setOf("Mods.v2"), isDir = true))
        assertEquals(".nomedia (1)", FileNames.unique(".nomedia", setOf(".nomedia")))
        val long = "x".repeat(251) + ".txt"
        val u = FileNames.unique(long, setOf(long))
        assertTrue(FilePaths.isValidName(u) && u.endsWith(" (1).txt"), u)
    }

    @Test fun sortFoldersFirst() {
        val list = listOf(f("b.mp4", 186_000_000, 30), f("Z", dir = true, t = 5), f("a.mp4", 10, 50), f("c.mp4", 50_000, 10), f("a", dir = true, t = 9))
        assertEquals(listOf("a", "Z", "a.mp4", "b.mp4", "c.mp4"), sortEntries(list, FileSort()).map { it.name })
        assertEquals(listOf("Z", "a", "b.mp4", "c.mp4", "a.mp4"), sortEntries(list, FileSort(FileSortField.SIZE, true)).map { it.name })
        assertEquals(listOf("a", "Z", "a.mp4", "b.mp4", "c.mp4"), sortEntries(list, FileSort(FileSortField.DATE, true)).map { it.name })
    }
}
