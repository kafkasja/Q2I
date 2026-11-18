package dev.q2i.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FilePathsTest {
    private val r = FilePaths.ROOT

    @Test fun checkedRefusesNonCanonicalPaths() {
        assertNull(FilePaths.checked("$r/Download/../Android/data/x"))
        assertNull(FilePaths.checked("$r/Download/./x"))
        assertNull(FilePaths.checked("$r/Download//x"))
        assertNull(FilePaths.checked("$r/Download/"))
        assertNull(FilePaths.checked("/sdcard/Download/x"))
        assertNull(FilePaths.checked("$r/Download/a\nb"))
        assertNull(FilePaths.checked("$r/Download/a\u0000b"))
        assertNull(FilePaths.checked("/storage/emulated/01/x"))
        assertEquals(r, FilePaths.checked(r))
        assertEquals("$r/Download/a b's.txt", FilePaths.checked("$r/Download/a b's.txt"))
    }

    @Test fun names() {
        assertFalse(FilePaths.isValidName(""))
        assertFalse(FilePaths.isValidName("."))
        assertFalse(FilePaths.isValidName(".."))
        assertFalse(FilePaths.isValidName("a/b"))
        assertFalse(FilePaths.isValidName("a\rb"))
        assertFalse(FilePaths.isValidName("x".repeat(256)))
        assertTrue(FilePaths.isValidName("x".repeat(255)))
        assertTrue(FilePaths.isValidName(".nomedia"))
        assertFailsWith<IllegalArgumentException> { FilePaths.child("$r/Download", "a/b") }
        assertEquals("$r/Download", FilePaths.child(r, "Download"))
        assertEquals(r, FilePaths.parent("$r/Download"))
        assertNull(FilePaths.parent(r))
    }

    @Test fun zonesAndAppFolders() {
        assertEquals(FileZone.SHARED, FilePaths.zone("$r/Download/a.apk"))
        assertEquals(FileZone.SHARED, FilePaths.zone("$r/Android/media/x"))
        assertEquals(FileZone.APP_DATA, FilePaths.zone("$r/Android/data"))
        assertEquals(FileZone.APP_DATA, FilePaths.zone("$r/Android/obb/com.x.y/main.1.com.x.y.obb"))
        assertNull(FilePaths.zone("/data/local/tmp"))
        assertEquals(AndroidRoot.DATA to "com.beatgames.beatsaber", FilePaths.appFolder("$r/Android/data/com.beatgames.beatsaber/files"))
        assertEquals(AndroidRoot.OBB to "com.x.y", FilePaths.appFolder("$r/Android/obb/com.x.y"))
        assertNull(FilePaths.appFolder("$r/Android/data/bad name/x"))
        assertNull(FilePaths.appFolder("$r/Android/data"))
        assertNull(FilePaths.appFolder("$r/Download/com.x.y"))
    }

    @Test fun mayModify() {
        listOf(
            r, "$r/Android", "$r/Android/data", "$r/Android/obb", "$r/Android/data/com.x.y", "$r/Android/obb/com.beatgames.beatsaber",
            "$r/Android/data/com.oculus.vrshell/files/x", "$r/Android/data/dev.q2i/files/state/x", "$r/Android/data/com.meta.x/files/a",
            "$r/Q2I", "$r/Q2I/.Trash", "$r/Q2I/.Trash/1-0000000a/x", "$r/Q2I/.Staging/x", "$r/Q2I/Backups", "$r/Android/media/x",
            "$r/Android/other/x", "$r/Android/data/bad name/x", "/sdcard/Download/a.apk",
        ).forEach { assertFalse(FilePaths.mayModify(it), it) }
        listOf(
            "$r/Download/a.apk", "$r/Android/data/com.beatgames.beatsaber/files/PlayerData.dat", "$r/Android/obb/com.x.y/main.1.com.x.y.obb",
            "$r/Q2I/Backups/com.x.y/2026.tar", "$r/Oculus/VideoShots/a.mp4", "$r/Download",
        ).forEach { assertTrue(FilePaths.mayModify(it), it) }
        assertEquals("The app's own folder: open it to change what's inside", FilePaths.modifyRefusal("$r/Android/data/com.x.y"))
    }

    @Test fun mayCreateIn() {
        listOf(
            "$r/Android", "$r/Android/data", "$r/Android/obb", "$r/Android/data/com.meta.x/files", "$r/Android/media/com.x",
            "$r/Q2I/.Trash", "$r/Q2I/.Staging/a", "$r/Android/data/dev.q2i", "$r/Android/data/bad name",
        ).forEach { assertFalse(FilePaths.mayCreateIn(it), it) }
        listOf(r, "$r/Download", "$r/Android/data/com.beatgames.beatsaber/files", "$r/Android/obb/com.x.y", "$r/Q2I")
            .forEach { assertTrue(FilePaths.mayCreateIn(it), it) }
    }

    @Test fun trashMoves() {
        assertTrue(FilePaths.mayTrashMove("$r/Download/a.apk", "$r/Q2I/.Trash/1-0000000a/a.apk"))
        assertTrue(FilePaths.mayTrashMove("$r/Q2I/.Trash/1-0000000a/a.apk", "$r/Download/a.apk"))
        assertFalse(FilePaths.mayTrashMove("$r/Download/a.apk", "$r/Documents/a.apk"))
        assertFalse(FilePaths.mayTrashMove("$r/Android/data/com.oculus.vrshell/x", "$r/Q2I/.Trash/1-0000000a/x"))
        assertFalse(FilePaths.mayTrashMove("$r/Q2I/.Trash/1-0000000a/x", "$r/Android/data/com.oculus.vrshell/x"))
        assertFalse(FilePaths.mayTrashMove("$r/Q2I/.Trash/1-0000000a/x", "$r/Q2I/.Trash/2-0000000a/x"))
    }

    @Test fun shellQuoting() {
        assertEquals("'it'\\''s'", FilePaths.sh("it's"))
        assertEquals("'\$(rm -rf /) `x`'", FilePaths.sh("\$(rm -rf /) `x`"))
        assertFailsWith<IllegalArgumentException> { FilePaths.sh("a\nb") }
        assertFailsWith<IllegalArgumentException> { FilePaths.sh("a\u0000b") }
    }
}
