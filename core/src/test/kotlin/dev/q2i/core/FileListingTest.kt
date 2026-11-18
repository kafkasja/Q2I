package dev.q2i.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FileListingTest {
    private val dir = "${FilePaths.ROOT}/Android/data/com.beatgames.beatsaber/files"

    @Test fun parsesDeviceOutput() {
        // Recorded on the headset (Horizon OS v210, toybox 0.8.9) on 2026-11-18.
        val out = requireNotNull(FileListingTest::class.java.getResource("/files/beatsaber-files.txt")).readText()
        val entries = FileListing.parse(dir, out)
        assertEquals(10, entries.size)
        val player = entries.first { it.name == "PlayerData.dat" }
        assertEquals(59_199, player.bytes)
        assertEquals(false, player.isDir)
        val il2cpp = entries.first { it.name == "il2cpp" }
        assertTrue(il2cpp.isDir)
        assertEquals(0, il2cpp.bytes)
    }

    @Test fun dropsErrorsAndForeignLines() {
        val out = listOf(
            "regular empty file|0|1700000000|$dir/empty.txt",
            "stat: '$dir/secret': Permission denied",
            "regular file|5|1700000000|/other/dir/x",
            "regular file|7|1700000000|$dir/a|b.txt",
            "symbolic link|12|1700000000|$dir/link\r",
            "directory|3488|1700000000|$dir/sub/deeper",
            "Exception occurred while executing: nothing",
        ).joinToString("\n")
        val e = FileListing.parse(dir, out)
        assertEquals(listOf("empty.txt", "a|b.txt", "link"), e.map { it.name })
        assertEquals(0, e[0].bytes)
        assertTrue(e[2].isLink)
    }

    @Test fun commands() {
        assertEquals("find '$dir' -mindepth 1 -maxdepth 1 -exec stat -c '%F|%s|%Y|%n' {} +", FileListing.listCommand(dir))
        assertEquals(1024L * 1500, FileListing.parseDu("1500\t/storage/emulated/0/x\n"))
        assertEquals(null, FileListing.parseDu("du: x: No such file or directory"))
    }
}
