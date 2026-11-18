package dev.q2i.core

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A package manager and the two Android folders, for uninstall tests. */
private class UninstallShell(
    val installed: MutableSet<String>,
    val folders: MutableSet<String> = mutableSetOf(),
    var pmFails: Boolean = false,
    var rmFails: Boolean = false,
) : Shell {
    val commands = mutableListOf<String>()

    override suspend fun run(cmd: String): ShellResult {
        commands += cmd
        val a = cmd.split(" ")
        return when {
            cmd.startsWith("pm uninstall ") -> {
                val pkg = a.last()
                if (pmFails || pkg !in installed) ShellResult(1, "Failure [DELETE_FAILED_INTERNAL_ERROR]\n")
                else { installed -= pkg; ShellResult(0, "Success\n") }
            }
            cmd.startsWith("pm path ") -> ShellResult(if (a.last() in installed) 0 else 1, if (a.last() in installed) "package:/data/app/x/base.apk\n" else "")
            cmd.startsWith("[ -e /sdcard/Android/") -> {
                val path = cmd.removePrefix("[ -e ").substringBefore(" ]")
                ShellResult(0, if (path in folders) "present\n" else "absent\n")
            }
            cmd.startsWith("rm -rf -- ") -> {
                val path = cmd.removePrefix("rm -rf -- ")
                if (rmFails) ShellResult(1, "", "rm: Permission denied") else { folders -= path; ShellResult(0, "") }
            }
            else -> ShellResult(127, "", "unknown command")
        }
    }
}

class UninstallPolicyTest {
    private val catalog = Catalog(
        CatalogFile(schema = 1, packages = listOf(CatalogEntry("com.example.listed", protected = false, risk = Risk.LOW))),
    )

    @Test fun userAppIsAllowed() { assertNull(UninstallPolicy.refusal("com.beatgames.beatsaber", catalog, isUserApp = true)) }

    @Test fun metaAndProtectedAndOwnAreRefused() {
        listOf(
            "com.oculus.browser", "com.meta.horizon.worlds", "com.facebook.katana", "horizonos.something",
            "com.android.settings", "android", "dev.q2i", "com.oculus.vrshell",
        ).forEach { p -> assertNotNull(UninstallPolicy.refusal(p, catalog, isUserApp = true), p) }
    }

    @Test fun catalogListedIsRefused() { assertNotNull(UninstallPolicy.refusal("com.example.listed", catalog, isUserApp = true)) }

    @Test fun systemAppIsRefused() { assertNotNull(UninstallPolicy.refusal("com.vendor.tool", catalog, isUserApp = false)) }

    @Test fun invalidNameIsRefused() {
        listOf("com.foo; rm -rf /", "", "nodots", "com.foo bar").forEach { p ->
            assertNotNull(UninstallPolicy.refusal(p, catalog, isUserApp = true), p)
        }
    }

    @Test fun commandIsAFullUninstall() {
        val cmd = UninstallPolicy.command("com.beatgames.beatsaber")
        assertEquals("pm uninstall com.beatgames.beatsaber", cmd)
        assertFalse(" -k" in cmd)
    }
}

class UninstallerTest {
    private val log = mutableListOf<Pair<LogKind, String>>()
    private fun uninstaller(shell: Shell) = Uninstaller(shell) { kind, _, detail, _ -> log += kind to detail }

    @Test fun uninstallsAndRemovesFoldersTheOsLeft() = runBlocking {
        val pkg = "com.game.one"
        val shell = UninstallShell(mutableSetOf(pkg), mutableSetOf("/sdcard/Android/data/$pkg", "/sdcard/Android/obb/$pkg", "/sdcard/Android/data/com.other.app"))
        val r = uninstaller(shell).uninstall(pkg, "Game One", null, isUserApp = true)
        assertTrue(r.ok)
        assertEquals(listOf("Android/data/$pkg", "Android/obb/$pkg"), r.removedFolders)
        assertEquals(setOf("/sdcard/Android/data/com.other.app"), shell.folders)
        assertTrue(shell.commands.none { it.startsWith("rm") && "com.other.app" in it })
        assertTrue(log.any { it.second == "Uninstalled Game One" })
    }

    @Test fun nothingToRemoveWhenFoldersAreGone() = runBlocking {
        val shell = UninstallShell(mutableSetOf("com.game.one"))
        val r = uninstaller(shell).uninstall("com.game.one", "Game One", null, isUserApp = true)
        assertTrue(r.ok)
        assertTrue(r.removedFolders.isEmpty())
        assertTrue(shell.commands.none { it.startsWith("rm") })
    }

    @Test fun failedUninstallTouchesNoFolders() = runBlocking {
        val pkg = "com.game.one"
        val shell = UninstallShell(mutableSetOf(pkg), mutableSetOf("/sdcard/Android/data/$pkg"), pmFails = true)
        val r = uninstaller(shell).uninstall(pkg, "Game One", null, isUserApp = true)
        assertFalse(r.ok)
        assertEquals(setOf("/sdcard/Android/data/$pkg"), shell.folders)
        assertTrue(shell.commands.none { it.startsWith("rm") || it.startsWith("[ -e") })
        assertTrue(log.any { it.first == LogKind.error })
    }

    @Test fun refusedPackagesNeverReachTheShell() = runBlocking {
        val shell = UninstallShell(mutableSetOf("com.oculus.browser"))
        val r = uninstaller(shell).uninstall("com.oculus.browser", "Browser", null, isUserApp = true)
        assertFalse(r.ok)
        assertTrue(shell.commands.isEmpty())
    }

    @Test fun folderThatCannotBeRemovedIsReported() = runBlocking {
        val pkg = "com.game.one"
        val shell = UninstallShell(mutableSetOf(pkg), mutableSetOf("/sdcard/Android/obb/$pkg"), rmFails = true)
        val r = uninstaller(shell).uninstall(pkg, "Game One", null, isUserApp = true)
        assertTrue(r.ok)
        assertEquals(listOf("Android/obb/$pkg"), r.foldersLeft)
    }
}

class UninstallLeftoversTest {
    private val root = FilePaths.ROOT
    private val pkg = "com.beatgames.beatsaber"

    private fun dir(rel: String, bytes: Long = 1000) = StorageItem("$root/$rel", true, bytes)
    private fun file(rel: String, bytes: Long = 1000, apk: String? = null) = StorageItem("$root/$rel", false, bytes, apk)

    private fun find(
        topLevel: List<StorageItem> = emptyList(),
        mods: List<StorageItem> = emptyList(),
        downloads: List<StorageItem> = emptyList(),
        captures: List<StorageItem> = emptyList(),
        label: String = "Beat Saber",
        p: String = pkg,
        others: List<String> = emptyList(),
    ) = UninstallLeftovers.find(p, label, topLevel, mods, downloads, captures, others)

    @Test fun findsFoldersNamedAfterThePackageOrTheApp() {
        val r = find(topLevel = listOf(dir(pkg), dir("BeatSaber", 0), dir("Beat_Saber_Songs")))
        assertEquals(setOf("$root/$pkg", "$root/BeatSaber"), r.map { it.path }.toSet())
        assertTrue(r.first { it.path == "$root/BeatSaber" }.preselected, "an empty folder is ticked")
        assertFalse(r.first { it.path == "$root/$pkg" }.preselected, "a folder with content is not")
    }

    @Test fun neverOffersSharedFolders() {
        val shared = listOf("Download", "Pictures", "Movies", "Music", "DCIM", "Oculus", "Android", "ModData", "Q2I", "Documents")
        shared.forEach { name ->
            assertTrue(find(topLevel = listOf(dir(name, 0)), label = name).isEmpty(), name)
        }
    }

    @Test fun ignoresOtherAppsFolders() {
        val r = find(
            topLevel = listOf(dir("com.other.game"), dir("Other Game")),
            mods = listOf(dir("ModData/com.other.game"), dir("QuestPatcher/com.other.game")),
        )
        assertTrue(r.isEmpty())
    }

    @Test fun ambiguousNameIsNotMatched() {
        val r = find(topLevel = listOf(dir("Beat Saber")), others = listOf("Beat Saber"))
        assertTrue(r.isEmpty())
    }

    @Test fun shortNamesAreNotMatched() {
        val r = find(topLevel = listOf(dir("VR")), label = "VR", p = "com.small.vr")
        assertTrue(r.isEmpty())
    }

    @Test fun modFoldersForThisGameAreTicked() {
        val r = find(mods = listOf(dir("ModData/$pkg"), dir("QuestPatcher/$pkg"), dir("BMBFData")))
        assertEquals(3, r.size)
        assertTrue(r.all { it.kind == LeftoverKind.MOD_FILES && it.preselected })
    }

    @Test fun bmbfOnlyForBeatSaber() {
        val r = find(mods = listOf(dir("BMBFData")), p = "com.other.game", label = "Other Game")
        assertTrue(r.isEmpty())
    }

    @Test fun apkCopiesMatchByParsedPackageNotFileName() {
        val r = find(
            downloads = listOf(
                file("Download/totally-random.apk", apk = pkg),
                file("Download/$pkg.apk", apk = "com.other.game"),
                file("Download/broken.apk", apk = null),
            ),
        )
        assertEquals(listOf("$root/Download/totally-random.apk"), r.map { it.path })
        assertEquals(LeftoverKind.APK_COPY, r.single().kind)
        assertTrue(r.single().preselected)
    }

    @Test fun obbCopiesMatchByObbNaming() {
        val r = find(
            downloads = listOf(
                file("Download/main.1234.$pkg.obb"),
                file("Download/$pkg/patch.7.$pkg.obb"),
                file("Download/main.1.com.beatgames.beatsaber2.obb"),
                file("Download/notes-$pkg.obb"),
            ),
        )
        assertEquals(setOf("$root/Download/main.1234.$pkg.obb", "$root/Download/$pkg/patch.7.$pkg.obb"), r.map { it.path }.toSet())
        assertTrue(r.all { it.kind == LeftoverKind.OBB_COPY && it.preselected })
    }

    @Test fun capturesAreOfferedButNeverTicked() {
        val r = find(
            captures = listOf(
                file("Oculus/Screenshots/$pkg-20240101-101010.jpg"),
                file("Oculus/VideoShots/$pkg-20240101-101010.mp4"),
                file("Oculus/Screenshots/com.beatgames.beatsaber2-20240101.jpg"),
                file("Oculus/Screenshots/com.other.game-20240101.jpg"),
            ),
        )
        assertEquals(2, r.size)
        assertTrue(r.all { it.kind == LeftoverKind.CAPTURE && !it.preselected })
    }

    @Test fun lockedPackagesFindNothing() {
        assertTrue(find(topLevel = listOf(dir("com.oculus.browser")), p = "com.oculus.browser", label = "Browser").isEmpty())
        assertTrue(find(topLevel = listOf(dir("dev.q2i")), p = "dev.q2i", label = "Q2I").isEmpty())
    }

    @Test fun nothingOutsideItsPlace() {
        // A "download" entry outside Download, and a top-level entry that is really nested, are ignored.
        val r = find(
            topLevel = listOf(dir("Some/$pkg")),
            downloads = listOf(file("Pictures/x.apk", apk = pkg), StorageItem(FilePaths.DOWNLOAD, true, 0)),
            captures = listOf(file("Pictures/$pkg-1.jpg")),
        )
        assertTrue(r.isEmpty())
    }

    @Test fun obbPackageParsing() {
        assertEquals(pkg, UninstallLeftovers.obbPackage("main.12.$pkg.obb"))
        assertNull(UninstallLeftovers.obbPackage("main.$pkg.obb"))
        assertNull(UninstallLeftovers.obbPackage("readme.obb"))
    }
}
