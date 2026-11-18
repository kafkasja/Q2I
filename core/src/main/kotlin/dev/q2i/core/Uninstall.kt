package dev.q2i.core

import kotlinx.coroutines.CancellationException

/**
 * Who Q2I may uninstall: only games and apps the user installed. Never Meta's apps, protected or catalog-listed
 * packages, system packages or Q2I itself. The one place that decides; the UI and [Uninstaller] both ask it.
 */
object UninstallPolicy {
    /** Why [pkg] can't be uninstalled, in plain words; null when it can. [isUserApp]: installed by the user, not a system package. */
    fun refusal(pkg: String, catalog: Catalog?, isUserApp: Boolean): String? = when {
        !Commands.isValidPackage(pkg) -> "Not a valid app name"
        pkg == "dev.q2i" -> "Q2I doesn't uninstall itself"
        DebloatEngine.isMetaPackage(pkg) -> "A Meta app: Q2I never uninstalls these"
        Protection.isHardProtected(pkg) -> "Protected: the headset needs this"
        catalog?.get(pkg) != null -> "Part of the headset: Q2I can turn it off, not uninstall it"
        !isUserApp -> "Not an app you installed"
        else -> null
    }

    fun mayUninstall(pkg: String, catalog: Catalog?, isUserApp: Boolean) = refusal(pkg, catalog, isUserApp) == null

    /** A full uninstall for every user: app, data and caches. Never `-k` (keep data). */
    fun command(pkg: String) = "pm uninstall ${Commands.requireValid(pkg)}"

    /** Prints `package:<path>` lines while [pkg] is still installed. */
    fun pathCommand(pkg: String) = "pm path ${Commands.requireValid(pkg)}"

    /** Prints "present" or "absent" for the app's own Android/data or Android/obb folder. */
    fun folderCheck(root: AndroidRoot, pkg: String) =
        "[ -e /sdcard/Android/${root.dir}/${Commands.requireValid(pkg)} ] && echo present || echo absent"
}

data class UninstallOutcome(
    val pkg: String,
    val label: String,
    val ok: Boolean,
    /** Plain words for the result list: "Uninstalled", or why not. */
    val message: String,
    /** "Android/data/<pkg>" etc. the OS left behind and Q2I removed. */
    val removedFolders: List<String> = emptyList(),
    /** Folders still there afterwards. */
    val foldersLeft: List<String> = emptyList(),
)

/**
 * Uninstalls one app at a time through Q2I's connection, then makes sure the app's own Android/data and
 * Android/obb folders are gone (only those two exact folders, and only once the package is really gone). Every
 * step is logged. Never throws, except cancellation.
 */
class Uninstaller(
    private val shell: Shell,
    private val log: (kind: LogKind, pkg: String?, detail: String, ok: Boolean) -> Unit,
) {
    suspend fun uninstall(pkg: String, label: String, catalog: Catalog?, isUserApp: Boolean): UninstallOutcome {
        UninstallPolicy.refusal(pkg, catalog, isUserApp)?.let { why ->
            log(LogKind.error, pkg.takeIf(Commands::isValidPackage), "Did not uninstall $label: $why", false)
            return UninstallOutcome(pkg, label, false, why)
        }
        val r = runSafely(UninstallPolicy.command(pkg))
        if (!(r.ok && r.stdout.contains("Success"))) {
            val why = r.message.ifBlank { "exit ${r.exitCode}" }
            log(LogKind.error, pkg, "Could not uninstall $label: $why", false)
            return UninstallOutcome(pkg, label, false, "Not uninstalled. Android said: $why")
        }
        log(LogKind.info, pkg, "Uninstalled $label", true)
        val (removed, left) = removeAppFolders(pkg, label)
        val msg = when {
            left.isNotEmpty() -> "Uninstalled. Some of its files couldn't be removed; see Settings > Activity."
            removed.isNotEmpty() -> "Uninstalled, and removed the files it left behind."
            else -> "Uninstalled"
        }
        return UninstallOutcome(pkg, label, true, msg, removed, left)
    }

    /**
     * After an uninstall: removes Android/data/<pkg> and Android/obb/<pkg> when the OS left them. Does nothing while
     * the package is still installed (for example for another user). Returns (removed, still there).
     */
    private suspend fun removeAppFolders(pkg: String, pkgLabel: String): Pair<List<String>, List<String>> {
        fun label(root: AndroidRoot) = if (root == AndroidRoot.OBB) "game files" else "app data"
        val stillInstalled = runSafely(UninstallPolicy.pathCommand(pkg)).stdout.contains("package:")
        if (stillInstalled) return emptyList<String>() to emptyList()
        val removed = mutableListOf<String>()
        val left = mutableListOf<String>()
        for (root in AndroidRoot.entries) {
            val where = "Android/${root.dir}/$pkg"
            if (!isPresent(root, pkg)) continue
            val rm = runSafely(OptCommands.removeFolder(root, pkg))
            val gone = isPresent(root, pkg) == false
            if (gone) removed += where else left += where
            log(
                if (gone) LogKind.info else LogKind.error, pkg,
                if (gone) "Removed ${label(root)} that $pkgLabel left behind ($where)" else "Could not remove ${label(root)} that $pkgLabel left behind ($where): ${rm.message.ifBlank { "still there" }}",
                gone,
            )
        }
        return removed to left
    }

    /** True / false when known; an unreadable answer counts as present (nothing is assumed gone). */
    private suspend fun isPresent(root: AndroidRoot, pkg: String): Boolean {
        val out = runSafely(UninstallPolicy.folderCheck(root, pkg)).stdout
        return !out.contains("absent")
    }

    private suspend fun runSafely(cmd: String): ShellResult = try {
        shell.run(cmd)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ShellResult(-1, "", e.message ?: "connection lost")
    }
}

/** What a leftover is; decides the wording and whether it is ticked at first. */
enum class LeftoverKind { APK_COPY, OBB_COPY, MOD_FILES, APP_FOLDER, CAPTURE }

/** A shared-storage item found for an uninstalled app. */
data class LeftoverItem(
    val pkg: String,
    val path: String,
    val bytes: Long,
    val isDir: Boolean,
    val kind: LeftoverKind,
    /** Ticked at first: copies, mod files and empty folders. Captures and folders with content never are. */
    val preselected: Boolean,
) {
    val name: String get() = FilePaths.name(path)
}

/** One item the app listed in shared storage. [apkPackage]: the package an APK declares (parsed, not its file name). */
data class StorageItem(val path: String, val isDir: Boolean, val bytes: Long, val apkPackage: String? = null)

/**
 * Finds shared-storage items clearly tied to one uninstalled app. Conservative on purpose: shared folders
 * themselves, other apps' folders and anything Q2I may not move to the trash are never offered.
 */
object UninstallLeftovers {
    const val BEAT_SABER = "com.beatgames.beatsaber"

    /** Top-level folders that hold many apps' files; never offered as one app's folder. Compared ignoring case. */
    private val sharedFolders = setOf(
        "android", "download", "downloads", "dcim", "pictures", "movies", "music", "documents", "podcasts", "ringtones",
        "alarms", "notifications", "audiobooks", "recordings", "oculus", "q2i", "moddata", "questpatcher", "bmbfdata",
        "questappversionswitcher", "screenshots", "videoshots", "mods", "data", "games", "backups", "files",
    )

    /** Where the app looks for captures. */
    val CAPTURE_DIRS = listOf("${FilePaths.ROOT}/Oculus/Screenshots", "${FilePaths.ROOT}/Oculus/VideoShots")

    /** Mod folders that belong to exactly one game. */
    fun modPaths(pkg: String): List<String> {
        val p = Commands.requireValid(pkg)
        return listOfNotNull(
            "${FilePaths.ROOT}/ModData/$p",
            "${FilePaths.ROOT}/QuestPatcher/$p",
            "${FilePaths.ROOT}/BMBFData".takeIf { p == BEAT_SABER },
        )
    }

    private val obbName = Regex("""^(main|patch)\.\d+\.(.+)\.obb$""", RegexOption.IGNORE_CASE)

    /** The package an OBB file is for, from Android's `main|patch.<version>.<package>.obb` naming. */
    fun obbPackage(fileName: String): String? = obbName.matchEntire(fileName)?.groupValues?.get(2)?.takeIf(Commands::isValidPackage)

    /** Letters and digits only, lower case: "Beat Saber" and "beat_saber" compare equal. */
    fun normalize(name: String) = name.lowercase().filter { it.isLetterOrDigit() }

    private fun isCaptureOf(fileName: String, pkg: String) =
        listOf("-", "_", ".").any { fileName.startsWith(pkg + it) } && fileName != pkg

    /**
     * [topLevel]: the entries directly in shared storage. [mods]: what exists of [modPaths]. [downloads]: files in
     * Download (and one level below), with APK packages parsed. [captures]: files in [CAPTURE_DIRS].
     * [otherLabels]: names of the other installed apps (a name two apps share is not matched).
     */
    fun find(
        pkg: String,
        label: String,
        topLevel: List<StorageItem>,
        mods: List<StorageItem>,
        downloads: List<StorageItem>,
        captures: List<StorageItem>,
        otherLabels: Collection<String> = emptyList(),
    ): List<LeftoverItem> {
        if (!Commands.isValidPackage(pkg) || FilePaths.isLockedPackage(pkg)) return emptyList()
        val out = mutableListOf<LeftoverItem>()
        val root = FilePaths.ROOT
        val labelKey = normalize(label)
        val labelUsable = labelKey.length >= 4 && labelKey !in sharedFolders && otherLabels.none { normalize(it) == labelKey }

        topLevel.filter { it.isDir && FilePaths.parent(it.path) == root }.forEach { e ->
            val name = FilePaths.name(e.path)
            if (name.lowercase() in sharedFolders) return@forEach
            val match = name.equals(pkg, ignoreCase = true) || (labelUsable && normalize(name) == labelKey)
            if (match) out += LeftoverItem(pkg, e.path, e.bytes, true, LeftoverKind.APP_FOLDER, preselected = e.bytes == 0L)
        }

        val allowedMods = modPaths(pkg).toSet()
        mods.filter { it.path in allowedMods }.forEach { e ->
            out += LeftoverItem(pkg, e.path, e.bytes, e.isDir, LeftoverKind.MOD_FILES, preselected = true)
        }

        downloads.filter { !it.isDir && FilePaths.isUnder(it.path, FilePaths.DOWNLOAD) && it.path != FilePaths.DOWNLOAD }.forEach { e ->
            val name = FilePaths.name(e.path)
            when {
                name.endsWith(".apk", ignoreCase = true) && e.apkPackage == pkg ->
                    out += LeftoverItem(pkg, e.path, e.bytes, false, LeftoverKind.APK_COPY, preselected = true)
                name.endsWith(".obb", ignoreCase = true) && obbPackage(name) == pkg ->
                    out += LeftoverItem(pkg, e.path, e.bytes, false, LeftoverKind.OBB_COPY, preselected = true)
            }
        }

        captures.filter { e -> !e.isDir && CAPTURE_DIRS.any { d -> FilePaths.parent(e.path) == d } }.forEach { e ->
            if (isCaptureOf(FilePaths.name(e.path), pkg)) {
                out += LeftoverItem(pkg, e.path, e.bytes, false, LeftoverKind.CAPTURE, preselected = false)
            }
        }

        return out.filter { FilePaths.checked(it.path) != null && FilePaths.mayModify(it.path) && !FilePaths.isUnder(it.path, FilePaths.Q2I_DIR) }
            .distinctBy { it.path }
            .sortedWith(compareByDescending<LeftoverItem> { it.preselected }.thenByDescending { it.bytes })
    }
}
