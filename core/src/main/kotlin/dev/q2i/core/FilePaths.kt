package dev.q2i.core

/** SHARED: the app reads and writes it with java.io. APP_DATA: Android/data and Android/obb, only through the shell. */
enum class FileZone { SHARED, APP_DATA }

/**
 * The one place that decides where a path is and what Q2I may do there. Paths are absolute, '/'-separated and
 * canonical: no ".", "..", empty segments or trailing '/'. Callers canonicalise real files (File.canonicalPath)
 * before asking; these checks are textual so they behave the same in tests.
 */
object FilePaths {
    const val ROOT = "/storage/emulated/0"
    const val ANDROID = "$ROOT/Android"
    const val ANDROID_DATA = "$ANDROID/data"
    const val ANDROID_OBB = "$ANDROID/obb"
    const val ANDROID_MEDIA = "$ANDROID/media"
    const val DOWNLOAD = "$ROOT/Download"
    const val Q2I_DIR = "$ROOT/Q2I"
    const val TRASH_DIR = "$Q2I_DIR/.Trash"
    const val STAGING_DIR = "$Q2I_DIR/.Staging"
    const val BACKUP_DIR = "$Q2I_DIR/Backups"
    /** Game save backups (see SaveRules). */
    const val SAVES_DIR = "$Q2I_DIR/Saves"
    const val DISABLED_MODS_DIR = "$Q2I_DIR/DisabledMods"
    private const val MAX_NAME_BYTES = 255

    fun isValidName(name: String): Boolean =
        name.isNotEmpty() && name != "." && name != ".." &&
            name.none { it == '/' || it == '\u0000' || it == '\n' || it == '\r' } &&
            name.toByteArray(Charsets.UTF_8).size <= MAX_NAME_BYTES

    /** [path] when it is ROOT or a canonical path inside ROOT, else null. */
    fun checked(path: String): String? {
        if (path == ROOT) return path
        if (!path.startsWith("$ROOT/")) return null
        return path.takeIf { it.removePrefix("$ROOT/").split('/').all(::isValidName) }
    }

    fun child(dir: String, name: String): String {
        require(checked(dir) != null) { "Not a storage path: $dir" }
        require(isValidName(name)) { "Invalid name: $name" }
        return if (dir == ROOT) "$ROOT/$name" else "$dir/$name"
    }

    fun parent(path: String): String? = checked(path)?.takeIf { it != ROOT }?.substringBeforeLast('/')

    fun name(path: String): String = path.substringAfterLast('/')

    /** "Download/clip.mp4" for display; ROOT itself is "". */
    fun relative(path: String): String = if (path == ROOT) "" else path.removePrefix("$ROOT/")

    fun isUnder(path: String, dir: String) = path == dir || path.startsWith("$dir/")

    fun zone(path: String): FileZone? = checked(path)?.let {
        if (isUnder(it, ANDROID_DATA) || isUnder(it, ANDROID_OBB)) FileZone.APP_DATA else FileZone.SHARED
    }

    /** `Android/data/<pkg>/…` or `Android/obb/<pkg>/…` → (root, pkg). Null elsewhere or for a non-package name. */
    fun appFolder(path: String): Pair<AndroidRoot, String>? {
        val p = checked(path) ?: return null
        val (root, base) = when {
            p.startsWith("$ANDROID_DATA/") -> AndroidRoot.DATA to ANDROID_DATA
            p.startsWith("$ANDROID_OBB/") -> AndroidRoot.OBB to ANDROID_OBB
            else -> return null
        }
        val pkg = p.removePrefix("$base/").substringBefore('/')
        return if (Commands.isValidPackage(pkg)) root to pkg else null
    }

    /** `Android/data/<pkg>` or `Android/obb/<pkg>` for [pkg]. */
    fun appRoot(root: AndroidRoot, pkg: String): String =
        "${if (root == AndroidRoot.DATA) ANDROID_DATA else ANDROID_OBB}/${Commands.requireValid(pkg)}"

    /** Meta, protected and Q2I's own packages: their folders are read-only in Files. */
    fun isLockedPackage(pkg: String): Boolean =
        pkg == "dev.q2i" || Protection.isHardProtected(pkg) || DebloatEngine.isMetaPackage(pkg)

    /** Folders that are never renamed, moved or trashed themselves (their contents may be). */
    private val fixedRoots = setOf(
        ROOT, ANDROID, ANDROID_DATA, ANDROID_OBB, ANDROID_MEDIA, Q2I_DIR, TRASH_DIR, STAGING_DIR, BACKUP_DIR, DISABLED_MODS_DIR,
        SAVES_DIR,
    )

    private fun isOtherAndroid(p: String) = p.startsWith("$ANDROID/") && !isUnder(p, ANDROID_DATA) && !isUnder(p, ANDROID_OBB)

    /** Why [path] can't be renamed, moved or trashed, in plain words; null when it can. */
    fun modifyRefusal(path: String): String? {
        val p = checked(path) ?: return "This isn't a place Q2I can change"
        if (p in fixedRoots) return "Q2I keeps this folder in place"
        if (isUnder(p, TRASH_DIR)) return "Use Restore or Delete forever in Trash"
        if (isUnder(p, STAGING_DIR)) return "Q2I's temporary files"
        if (isUnder(p, ANDROID_MEDIA) || isOtherAndroid(p)) return "Android keeps this folder unchanged"
        if (isUnder(p, ANDROID_DATA) || isUnder(p, ANDROID_OBB)) {
            val app = appFolder(p) ?: return "Not an app's folder"
            if (isLockedPackage(app.second)) return "A system app's files: Q2I keeps them unchanged"
            // The package folder itself is removed only by Health's leftover cleanup (uninstalled apps).
            if (p == appRoot(app.first, app.second)) return "The app's own folder: open it to change what's inside"
        }
        return null
    }

    /** Rename, move, trash [path] itself (the user-facing operations). */
    fun mayModify(path: String): Boolean = modifyRefusal(path) == null

    /** Why nothing can be created in [dir], in plain words; null when it can. */
    fun createRefusal(dir: String): String? {
        val d = checked(dir) ?: return "This isn't a place Q2I can change"
        if (d == ANDROID || d == ANDROID_DATA || d == ANDROID_OBB) return "Only apps create folders here"
        if (isUnder(d, ANDROID_MEDIA) || isOtherAndroid(d)) return "Android keeps this folder unchanged"
        if (isUnder(d, TRASH_DIR) || isUnder(d, STAGING_DIR)) return "Q2I's own folder"
        if (isUnder(d, ANDROID_DATA) || isUnder(d, ANDROID_OBB)) {
            val app = appFolder("$d/x") ?: return "Not an app's folder"
            if (isLockedPackage(app.second)) return "A system app's files: Q2I keeps them unchanged"
        }
        return null
    }

    /** New folder, paste, upload, unzip into [dir]. */
    fun mayCreateIn(dir: String): Boolean = createRefusal(dir) == null

    /**
     * Moves into or out of Q2I's trash (the only moves that cross [TRASH_DIR]): exactly one side is inside the
     * trash, and the other side passes [mayModify] (going in) or [mayCreateIn] for its folder (coming out).
     */
    fun mayTrashMove(src: String, dest: String): Boolean {
        val s = checked(src) ?: return false
        val d = checked(dest) ?: return false
        val inTrash = { p: String -> p.startsWith("$TRASH_DIR/") }
        return when {
            !inTrash(s) && inTrash(d) -> mayModify(s)
            inTrash(s) && !inTrash(d) -> parent(d)?.let(::mayCreateIn) == true
            else -> false
        }
    }

    /** Single-quotes [s] for sh. Rejects NUL and newlines (Bridge wraps commands in "( cmd\n)"). */
    fun sh(s: String): String {
        require(s.none { it == '\u0000' || it == '\n' || it == '\r' }) { "Unsafe shell argument" }
        return "'" + s.replace("'", "'\\''") + "'"
    }
}
