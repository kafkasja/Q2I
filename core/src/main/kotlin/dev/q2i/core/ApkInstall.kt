package dev.q2i.core

enum class InstallFailure { DOWNGRADE, SIGNATURE, NO_SPACE, INVALID, NEEDS_NEWER_OS, WRONG_DEVICE, OTHER }

data class InstallOutcome(val ok: Boolean, val failure: InstallFailure? = null, val code: String? = null)

/** Installing an APK from shared storage through the system connection, and copying its OBB game files. */
object ApkInstall {
    private val obbName = Regex("""^(main|patch)\.\d+\.(.+)\.obb$""", RegexOption.IGNORE_CASE)
    private val installCode = Regex("""(INSTALL_[A-Z_]+)""")

    const val INSTALL_MS = 600_000L
    const val OBB_COPY_MS = 600_000L

    /**
     * Q2I itself (the install would kill the running panel mid-operation; Q2I updates go through q2i-setup),
     * hard-protected and Meta packages ([FilePaths.isLockedPackage]: an APK named like a system app would replace
     * or shadow it) are never installed from Files. Re-checked here, not only in the sheet.
     */
    fun mayInstall(pkg: String): Boolean = Commands.isValidPackage(pkg) && !FilePaths.isLockedPackage(pkg)

    /** SHARED .apk only. No -g (never grants all runtime permissions silently), no -d (downgrades are refused). */
    fun installCommand(apkPath: String, pkg: String): String {
        require(mayInstall(pkg)) { "Q2I doesn't install $pkg" }
        require(FilePaths.zone(apkPath) == FileZone.SHARED && apkPath.endsWith(".apk", ignoreCase = true)) { "Not an APK in shared storage" }
        return "pm install -r ${FilePaths.sh(apkPath)}"
    }

    fun parse(r: ShellResult): InstallOutcome {
        val out = r.stdout + "\n" + r.stderr
        if (r.exitCode == 0 && out.lineSequence().any { it.trim() == "Success" }) return InstallOutcome(true)
        val code = installCode.find(out)?.groupValues?.get(1)
        val failure = when {
            code == null -> InstallFailure.OTHER
            code == "INSTALL_FAILED_VERSION_DOWNGRADE" -> InstallFailure.DOWNGRADE
            code == "INSTALL_FAILED_UPDATE_INCOMPATIBLE" || code == "INSTALL_FAILED_SHARED_USER_INCOMPATIBLE" -> InstallFailure.SIGNATURE
            code == "INSTALL_FAILED_INSUFFICIENT_STORAGE" -> InstallFailure.NO_SPACE
            code == "INSTALL_FAILED_OLDER_SDK" -> InstallFailure.NEEDS_NEWER_OS
            code == "INSTALL_FAILED_NO_MATCHING_ABIS" || code == "INSTALL_FAILED_MISSING_FEATURE" -> InstallFailure.WRONG_DEVICE
            code.startsWith("INSTALL_PARSE_FAILED") || code == "INSTALL_FAILED_INVALID_APK" -> InstallFailure.INVALID
            else -> InstallFailure.OTHER
        }
        return InstallOutcome(false, failure, code)
    }

    /** Plain text for a failed install. */
    fun failureText(o: InstallOutcome): String = when (o.failure) {
        InstallFailure.DOWNGRADE -> "A newer version is installed. Android doesn't replace a newer version with an older one."
        InstallFailure.SIGNATURE -> "The installed version was signed by someone else. Uninstall it first (back up its saves before that)."
        InstallFailure.NO_SPACE -> "There isn't enough free space on the headset."
        InstallFailure.INVALID -> "This file isn't a complete app installer (it may be damaged or cut off)."
        InstallFailure.NEEDS_NEWER_OS -> "This app needs a newer headset system version."
        InstallFailure.WRONG_DEVICE -> "This app isn't made for Quest 2."
        InstallFailure.OTHER, null -> "Android refused the install" + (o.code?.let { " ($it)" } ?: "") + "."
    }

    /** OBB files for [pkg]: `main|patch.<v>.<pkg>.obb` next to the APK, or anything .obb in a sibling folder named exactly [pkg]. */
    fun obbFor(pkg: String, siblings: List<FileEntry>, pkgFolder: List<FileEntry>?): List<FileEntry> {
        Commands.requireValid(pkg)
        val beside = siblings.filter { !it.isDir && obbName.matchEntire(it.name)?.groupValues?.get(2) == pkg }
        val inFolder = pkgFolder.orEmpty().filter { !it.isDir && it.name.endsWith(".obb", ignoreCase = true) }
        return (beside + inFolder).distinctBy { it.name.lowercase() }
    }

    /** Copies OBBs to Android/obb/<pkg>/ and overwrites same-named files (an update replaces its OBB: the one documented exception to "never overwrite"). */
    fun copyObbCommand(pkg: String, obbPaths: List<String>): String {
        require(mayInstall(pkg) && !FilePaths.isLockedPackage(pkg)) { "Q2I doesn't write game files for $pkg" }
        require(obbPaths.isNotEmpty() && obbPaths.all { FilePaths.zone(it) == FileZone.SHARED && it.endsWith(".obb", ignoreCase = true) }) {
            "Not OBB files in shared storage"
        }
        val dest = FilePaths.appRoot(AndroidRoot.OBB, pkg)
        return "mkdir -p ${FilePaths.sh(dest)} && cp -f -- ${obbPaths.joinToString(" ") { FilePaths.sh(it) }} ${FilePaths.sh("$dest/")}"
    }
}
