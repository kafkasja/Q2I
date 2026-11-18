package dev.q2i.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ApkInstallTest {
    private val r = FilePaths.ROOT

    @Test fun parsesPmOutput() {
        assertTrue(ApkInstall.parse(ShellResult(0, "Performing Streamed Install\nSuccess\n")).ok)
        assertFalse(ApkInstall.parse(ShellResult(0, "Performing Streamed Install\n")).ok)
        assertEquals(
            InstallFailure.DOWNGRADE,
            ApkInstall.parse(ShellResult(1, "Failure [INSTALL_FAILED_VERSION_DOWNGRADE: Downgrade detected]\n")).failure,
        )
        assertEquals(InstallFailure.SIGNATURE, ApkInstall.parse(ShellResult(1, "Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE: x]")).failure)
        assertEquals(InstallFailure.INVALID, ApkInstall.parse(ShellResult(1, "Failure [INSTALL_PARSE_FAILED_NOT_APK: x]")).failure)
        assertEquals(InstallFailure.NO_SPACE, ApkInstall.parse(ShellResult(1, "Failure [INSTALL_FAILED_INSUFFICIENT_STORAGE]")).failure)
        assertEquals(InstallFailure.OTHER, ApkInstall.parse(ShellResult(-1, "", BRIDGE_NOT_CONNECTED)).failure)
        assertEquals("INSTALL_FAILED_OLDER_SDK", ApkInstall.parse(ShellResult(1, "Failure [INSTALL_FAILED_OLDER_SDK]")).code)
    }

    @Test fun installCommandChecks() {
        assertEquals("pm install -r '$r/Download/app-release.apk'", ApkInstall.installCommand("$r/Download/app-release.apk", "com.x.y"))
        assertFailsWith<IllegalArgumentException> { ApkInstall.installCommand("$r/Android/data/x/a.apk", "com.x.y") }
        assertFailsWith<IllegalArgumentException> { ApkInstall.installCommand("$r/Download/a.apk", "dev.q2i") }
        assertFailsWith<IllegalArgumentException> { ApkInstall.installCommand("$r/Download/a.apk", "com.oculus.vrshell") }
        assertFailsWith<IllegalArgumentException> { ApkInstall.installCommand("$r/Download/a.zip", "com.x.y") }
        assertFailsWith<IllegalArgumentException> { ApkInstall.installCommand("/sdcard/Download/a.apk", "com.x.y") }
        assertFalse(ApkInstall.mayInstall("bad name"))
    }

    @Test fun obbDiscoveryAndCopy() {
        val pkg = "com.AnotherAxiom.GorillaTag"
        val siblings = listOf(
            FileEntry("$r/Download/main.31308.$pkg.obb", false, 637_000_000, 0),
            FileEntry("$r/Download/main.1.com.other.game.obb", false, 1, 0),
            FileEntry("$r/Download/$pkg", true, 0, 0),
        )
        val inFolder = listOf(FileEntry("$r/Download/$pkg/patch.31308.$pkg.obb", false, 5, 0), FileEntry("$r/Download/$pkg/readme.txt", false, 1, 0))
        assertEquals(listOf("main.31308.$pkg.obb", "patch.31308.$pkg.obb"), ApkInstall.obbFor(pkg, siblings, inFolder).map { it.name })
        assertEquals(
            "mkdir -p '$r/Android/obb/$pkg' && cp -f -- '$r/Download/main.31308.$pkg.obb' '$r/Android/obb/$pkg/'",
            ApkInstall.copyObbCommand(pkg, listOf("$r/Download/main.31308.$pkg.obb")),
        )
        assertFailsWith<IllegalArgumentException> { ApkInstall.copyObbCommand("com.oculus.browser", listOf("$r/Download/a.obb")) }
        assertFailsWith<IllegalArgumentException> { ApkInstall.copyObbCommand(pkg, listOf("$r/Android/obb/x/a.obb")) }
        assertFailsWith<IllegalArgumentException> { ApkInstall.copyObbCommand(pkg, emptyList()) }
    }

    @Test fun metaPackagesAreNeverInstalled() {
        assertFalse(ApkInstall.mayInstall("com.oculus.horizon"))
        assertFalse(ApkInstall.mayInstall("com.meta.something"))
        assertFalse(ApkInstall.mayInstall("dev.q2i"))
        assertTrue(ApkInstall.mayInstall("com.beatgames.beatsaber"))
        assertFailsWith<IllegalArgumentException> { ApkInstall.installCommand("$r/Download/a.apk", "com.oculus.horizon") }
    }
}
