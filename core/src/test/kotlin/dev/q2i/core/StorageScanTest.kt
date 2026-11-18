package dev.q2i.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StorageScanTest {
    private val root = "/storage/emulated/0"

    @Test fun deletablePaths() {
        assertTrue(StorageScan.isDeletableSharedPath(root, "$root/Download/game.apk"))
        assertTrue(StorageScan.isDeletableSharedPath("$root/", "$root/Oculus/VideoShots/clip.mp4"))
        assertTrue(StorageScan.isDeletableSharedPath(root, "$root/QuestAppVersionSwitcher/Backups/com.x/app.apk"))
        assertFalse(StorageScan.isDeletableSharedPath(root, "$root/Download/../Android/data/x"))
        assertFalse(StorageScan.isDeletableSharedPath(root, "$root/Download/./x"))
        assertFalse(StorageScan.isDeletableSharedPath(root, "$root/Download//x"))
        assertFalse(StorageScan.isDeletableSharedPath(root, "$root/Download"))
        assertFalse(StorageScan.isDeletableSharedPath(root, "$root/Download/"))
        assertFalse(StorageScan.isDeletableSharedPath(root, "$root/DCIM/x"))
        assertFalse(StorageScan.isDeletableSharedPath(root, "$root/Oculus/Avatars/x"))
        assertFalse(StorageScan.isDeletableSharedPath(root, "$root/Downloads/x"))
        assertFalse(StorageScan.isDeletableSharedPath(root, "/data/Download/x"))
        assertFalse(StorageScan.isDeletableSharedPath(root, "$root/QuestAppVersionSwitcher/x"))
    }

    @Test fun duplicatesKeepOldest() {
        val a = SharedFile("$root/Download/beat.apk", 1000, 100)
        val b = SharedFile("$root/Download/beat (1).apk", 1000, 200)
        val c = SharedFile("$root/Download/other.apk", 1000, 50)
        val d = SharedFile("$root/Download/notes.txt", 1000, 10)
        val e = SharedFile("$root/Download/solo.apk", 5, 10)
        val groups = StorageScan.duplicateCandidates(listOf(a, b, c, d, e))
        assertEquals(listOf(setOf(a, b, c)), groups.map { it.toSet() })
        val dups = StorageScan.duplicates(listOf(a to "h1", b to "h1", c to "h2"))
        assertEquals(listOf(b.path), dups.map { it.path })
        assertTrue(dups.all { it.preselected && it.kind == CleanupKind.DUPLICATE_APK })
        // Same age: the shorter name is kept.
        val x = SharedFile("$root/Download/a.apk", 1, 100)
        val y = SharedFile("$root/Download/a-copy.apk", 1, 100)
        assertEquals(listOf(y.path), StorageScan.duplicates(listOf(y to "h", x to "h")).map { it.path })
    }

    @Test fun leftoversFromFixture() {
        val folders = DiagParsers.androidFolders(Fixtures.text("du.txt")) + FolderSize(AndroidRoot.DATA, "dev.q2i", 10_000_000)
        val installed = folders.map { it.pkg }.toSet() - "com.oculus.shellenv" - "dev.q2i"
        val items = StorageScan.leftovers(folders, installed)
        assertEquals(listOf("com.oculus.shellenv"), items.map { it.leftover?.pkg })
        assertEquals("leftover:data:com.oculus.shellenv", items[0].id)
        assertEquals(86_777L * 1024, items[0].bytes)
        assertFalse(items[0].preselected)
        // dev.q2i is never a leftover, even when it looks uninstalled.
        assertTrue(StorageScan.leftovers(folders, emptySet()).none { it.leftover?.pkg == "dev.q2i" })
    }

    @Test fun recordingsNewestFirst() {
        val files = listOf(SharedFile("$root/Oculus/VideoShots/a.mp4", 10, 1), SharedFile("$root/Oculus/VideoShots/b.mp4", 10, 5))
        val items = StorageScan.recordings(files, CleanupKind.RECORDING)
        assertEquals(listOf("b.mp4", "a.mp4"), items.map { it.title })
        assertTrue(items.none { it.preselected })
    }
}
