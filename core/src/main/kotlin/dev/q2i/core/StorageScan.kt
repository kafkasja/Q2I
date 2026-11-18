package dev.q2i.core

/** A file in shared storage as the app listed it. */
data class SharedFile(val path: String, val bytes: Long, val modifiedEpochS: Long)

enum class CleanupKind { RECORDING, SCREENSHOT, DUPLICATE_APK, OLD_BACKUP, LEFTOVER }

data class CleanupItem(
    /** Stable: "<kind>:<path>", or "leftover:<root>:<pkg>". */
    val id: String,
    /** File name, or "Old data of com.oculus.shellenv (uninstalled)". */
    val title: String,
    val bytes: Long,
    val modifiedEpochS: Long?,
    /** Only duplicate copies are preselected; recordings and backups never. */
    val preselected: Boolean,
    val kind: CleanupKind,
    /** Shared-storage absolute path (the app deletes it), or null for leftovers. */
    val path: String?,
    /** Android/data|obb leftover (deleted through the system connection), or null. */
    val leftover: FolderSize?,
)

object StorageScan {
    /** Roots the app may ever delete from, relative to the shared storage root. Anything else is refused. */
    val SHARED_ROOTS = listOf("Oculus/VideoShots", "Oculus/Screenshots", "Download", "QuestAppVersionSwitcher/Backups")

    /** Folders this small are empty placeholders; not worth listing. */
    private const val MIN_LEFTOVER_BYTES = 64L * 1024

    /**
     * True only for a path strictly inside one of [SHARED_ROOTS] under [storageRoot], with no "." / ".." / empty
     * segments, and not a root itself. The app passes canonical paths (File.canonicalPath, symlinks resolved);
     * this check is textual so it behaves the same on every platform.
     */
    fun isDeletableSharedPath(storageRoot: String, path: String): Boolean {
        val root = storageRoot.trimEnd('/')
        if (root.isEmpty() || !path.startsWith("$root/")) return false
        val rel = path.removePrefix("$root/")
        val segments = rel.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return false
        return SHARED_ROOTS.any { r ->
            val rs = r.split('/')
            segments.size > rs.size && segments.subList(0, rs.size) == rs
        }
    }

    private fun name(path: String) = path.substringAfterLast('/')

    /** APKs in Download grouped by identical size (≥ 2 per group): candidates for hashing. */
    fun duplicateCandidates(downloads: List<SharedFile>): List<List<SharedFile>> =
        downloads.filter { it.bytes > 0 && name(it.path).endsWith(".apk", ignoreCase = true) }
            .groupBy { it.bytes }.values.filter { it.size >= 2 }

    /** Given files with SHA-256 hashes: keep the oldest per hash (ties: shortest name), the others are duplicates. */
    fun duplicates(hashed: List<Pair<SharedFile, String>>): List<CleanupItem> =
        hashed.groupBy({ it.second }, { it.first }).values.filter { it.size >= 2 }.flatMap { group ->
            val keep = group.minWith(compareBy<SharedFile> { it.modifiedEpochS }.thenBy { name(it.path).length }.thenBy { it.path })
            group.filter { it !== keep }.map { item(it, CleanupKind.DUPLICATE_APK, preselected = true) }
        }.sortedByDescending { it.bytes }

    /**
     * Android/data|obb folders whose package is not installed ([installed] includes uninstalled-with-data,
     * MATCH_UNINSTALLED_PACKAGES). Never `dev.q2i`. Folders ≤ 64 KiB are ignored. Largest first.
     */
    fun leftovers(folders: List<FolderSize>, installed: Set<String>): List<CleanupItem> =
        folders.filter { it.pkg != "dev.q2i" && it.pkg !in installed && it.bytes > MIN_LEFTOVER_BYTES }
            .map { f ->
                val what = if (f.root == AndroidRoot.OBB) "Old game files" else "Old data"
                CleanupItem(
                    id = "leftover:${f.root.dir}:${f.pkg}",
                    title = "$what of ${f.pkg} (uninstalled)",
                    bytes = f.bytes,
                    modifiedEpochS = null,
                    preselected = false,
                    kind = CleanupKind.LEFTOVER,
                    path = null,
                    leftover = f,
                )
            }.sortedByDescending { it.bytes }

    /** Recordings, screenshots or backups: newest first, never preselected. */
    fun recordings(files: List<SharedFile>, kind: CleanupKind): List<CleanupItem> =
        files.sortedByDescending { it.modifiedEpochS }.map { item(it, kind, preselected = false) }

    private fun item(f: SharedFile, kind: CleanupKind, preselected: Boolean) = CleanupItem(
        id = "${kind.name}:${f.path}",
        title = name(f.path),
        bytes = f.bytes,
        modifiedEpochS = f.modifiedEpochS,
        preselected = preselected,
        kind = kind,
        path = f.path,
        leftover = null,
    )
}
