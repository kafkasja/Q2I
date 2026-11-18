package dev.q2i.core

import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class LocalFileOpsTest {
    private val tmp = TestSupport.tempDir()
    private val ops = LocalFileOps(toFile = { File(tmp, it.removePrefix(FilePaths.ROOT)) }, reserveBytes = 0)
    private val r = FilePaths.ROOT

    private fun real(path: String) = File(tmp, path.removePrefix(r))
    private fun write(path: String, text: String) = real(path).apply { parentFile.mkdirs(); writeText(text) }
    private fun <T> ok(x: FileOpResult<T>): T = assertIs<FileOpResult.Ok<T>>(x).value

    @Test fun listReturnsDevicePaths() = runBlocking {
        write("$r/Download/a.apk", "12345")
        real("$r/Download/Mods").mkdirs()
        val entries = ok(ops.list("$r/Download")).sortedBy { it.name }
        assertEquals(listOf("$r/Download/Mods", "$r/Download/a.apk"), entries.map { it.path })
        assertEquals(5, entries[1].bytes)
        assertTrue(entries[0].isDir)
        assertEquals(FileFailure.NOT_FOUND, assertIs<FileOpResult.Failed>(ops.list("$r/Nope")).failure)
        assertEquals(FileFailure.NOT_ALLOWED, assertIs<FileOpResult.Failed>(ops.list("$r/Android/data")).failure)
    }

    @Test fun mkdirRenameNeverOverwrite() = runBlocking {
        real("$r/Download").mkdirs()
        assertEquals("$r/Download/Q2I-test", ok(ops.mkdir("$r/Download", "Q2I-test")))
        assertEquals(FileFailure.EXISTS, assertIs<FileOpResult.Failed>(ops.mkdir("$r/Download", "Q2I-test")).failure)
        assertEquals(FileFailure.INVALID_NAME, assertIs<FileOpResult.Failed>(ops.mkdir("$r/Download", "a/b")).failure)
        assertEquals("$r/Download/Q2I-test2", ok(ops.rename("$r/Download/Q2I-test", "Q2I-test2")))
        assertTrue(real("$r/Download/Q2I-test2").isDirectory)
        write("$r/Download/x.txt", "x")
        assertEquals(FileFailure.EXISTS, assertIs<FileOpResult.Failed>(ops.rename("$r/Download/x.txt", "Q2I-test2")).failure)
        assertEquals("x", real("$r/Download/x.txt").readText())
        assertEquals(FileFailure.NOT_ALLOWED, assertIs<FileOpResult.Failed>(ops.rename(r, "x")).failure)
        assertEquals(FileFailure.NOT_ALLOWED, assertIs<FileOpResult.Failed>(ops.mkdir("$r/Q2I/.Trash", "x")).failure)
    }

    @Test fun copyPicksUniqueNameAndLeavesNoPart() = runBlocking {
        write("$r/Download/app.apk", "A".repeat(200_000))
        real("$r/Documents").mkdirs()
        assertEquals("$r/Documents/app.apk", ok(ops.copy("$r/Download/app.apk", "$r/Documents")))
        assertEquals("$r/Documents/app (1).apk", ok(ops.copy("$r/Download/app.apk", "$r/Documents")))
        assertEquals("$r/Download/app (1).apk", ok(ops.copy("$r/Download/app.apk", "$r/Download")))
        assertEquals(200_000, real("$r/Documents/app (1).apk").length())
        assertFalse(real("$r/Documents").list().orEmpty().any { it.endsWith(".q2ipart") })
        // Folders copy with their contents.
        write("$r/Download/Mods/a/b.txt", "b")
        assertEquals("$r/Documents/Mods", ok(ops.copy("$r/Download/Mods", "$r/Documents")))
        assertEquals("b", real("$r/Documents/Mods/a/b.txt").readText())
        assertEquals(FileFailure.NOT_ALLOWED, assertIs<FileOpResult.Failed>(ops.copy("$r/Download/Mods", "$r/Download/Mods/a")).failure)
    }

    @Test fun copyRefusesWithoutSpace() = runBlocking {
        val tight = LocalFileOps(toFile = { File(tmp, it.removePrefix(r)) }, reserveBytes = Long.MAX_VALUE / 2)
        write("$r/Download/a.bin", "x")
        real("$r/Documents").mkdirs()
        assertEquals(FileFailure.NO_SPACE, assertIs<FileOpResult.Failed>(tight.copy("$r/Download/a.bin", "$r/Documents")).failure)
        assertFalse(real("$r/Documents/a.bin").exists())
    }

    @Test fun moveAndTrashMove() = runBlocking {
        write("$r/Download/a.mp4", "video")
        write("$r/Documents/a.mp4", "other")
        assertEquals("$r/Documents/a (1).mp4", ok(ops.move("$r/Download/a.mp4", "$r/Documents")))
        assertFalse(real("$r/Download/a.mp4").exists())
        assertEquals("other", real("$r/Documents/a.mp4").readText())
        val inTrash = Trash.itemPath("1-0000000a", "a (1).mp4")
        assertEquals(inTrash, ok(ops.moveTo("$r/Documents/a (1).mp4", inTrash)))
        assertEquals("video", real(inTrash).readText())
        assertEquals(FileFailure.NOT_ALLOWED, assertIs<FileOpResult.Failed>(ops.moveTo("$r/Documents/a.mp4", "$r/Download/a.mp4")).failure)
        assertEquals("$r/Download/a.mp4", ok(ops.moveTo(inTrash, "$r/Download/a.mp4")))
        assertEquals(FileFailure.NOT_ALLOWED, assertIs<FileOpResult.Failed>(ops.move("$r/Q2I", "$r/Download")).failure)
    }

    @Test fun deleteForeverDoesNotFollowLinks() = runBlocking {
        val outside = write("$r/Keep/important.txt", "keep")
        val item = Trash.itemPath("1-0000000a", "Mods")
        real(item).mkdirs()
        val linked = runCatching { Files.createSymbolicLink(File(real(item), "link").toPath(), outside.parentFile.toPath()) }.isSuccess
        write("$item/a.txt", "a")
        assertEquals(Unit, ok(ops.deleteForever(item)))
        assertFalse(real(item).exists())
        assertTrue(outside.exists(), "the link target must survive")
        if (linked) assertEquals("keep", outside.readText())
        assertEquals(FileFailure.NOT_ALLOWED, assertIs<FileOpResult.Failed>(ops.deleteForever("$r/Q2I/.Trash")).failure)
        assertEquals(FileFailure.NOT_ALLOWED, assertIs<FileOpResult.Failed>(ops.deleteForever(r)).failure)
    }

    @Test fun sizeOfCountsFiles() = runBlocking {
        write("$r/Download/Mods/a.txt", "abc")
        write("$r/Download/Mods/b/c.txt", "de")
        assertEquals(5L, ok(ops.sizeOf("$r/Download/Mods")))
    }

    @Test fun copyNeverTouchesAUsersPartNamedFile() = runBlocking {
        write("$r/Download/song.ogg", "new")
        write("$r/Music/song.ogg.q2ipart", "USER DATA")
        assertEquals("$r/Music/song.ogg", ok(ops.copy("$r/Download/song.ogg", "$r/Music")))
        assertEquals("USER DATA", real("$r/Music/song.ogg.q2ipart").readText())
        assertEquals(setOf("song.ogg", "song.ogg.q2ipart"), real("$r/Music").list().orEmpty().toSet())
    }

    @Test fun copyOfAMaxLengthNameWorks() = runBlocking {
        val name = "a".repeat(251) + ".bin"
        write("$r/Download/$name", "x")
        real("$r/Music").mkdirs()
        assertEquals("$r/Music/$name", ok(ops.copy("$r/Download/$name", "$r/Music")))
    }

    @Test fun stalePartialsAreSweptButNotUserFiles() = runBlocking {
        val dir = real("$r/Music").apply { mkdirs() }
        val stale = File(dir, ".q2ipart-00000000000000ff").apply { writeText("half") }
        val fresh = File(dir, ".q2ipart-0000000000000aaa").apply { writeText("half") }
        val user = File(dir, ".q2ipart-mine").apply { writeText("mine") }
        val now = System.currentTimeMillis()
        stale.setLastModified(now - Partials.STALE_MS - 60_000)
        user.setLastModified(now - Partials.STALE_MS - 60_000)
        assertEquals(1, LocalFileOps.sweepStalePartials(dir, now))
        assertFalse(stale.exists())
        assertTrue(fresh.exists() && user.exists())
    }
}
