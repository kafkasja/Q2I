package dev.q2i.core

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import java.security.SecureRandom
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** One file of a game's own folder; [rel] is relative to `Android/data/<pkg>` (or to a backup's `data` folder). */
data class SaveFile(val rel: String, val bytes: Long)

/**
 * What a save backup of [pkg] would copy. [folderFound]: the app has an `Android/data/<pkg>` folder at all.
 * [skippedFiles] / [skippedBytes]: caches, logs, downloaded game content and files over [SaveRules.MAX_FILE_BYTES].
 */
data class SavePlan(
    val pkg: String,
    val folderFound: Boolean,
    val files: List<SaveFile> = emptyList(),
    val skippedFiles: Int = 0,
    val skippedBytes: Long = 0,
) {
    val bytes: Long get() = files.sumOf { it.bytes }
    val hasSaves: Boolean get() = files.isNotEmpty()
}

/** Why a backup was made. */
@Serializable
enum class SaveReason { uninstall, before_restore, manual }

/** `q2i-saves.json` in each backup folder. The files themselves are in the backup's `data` folder. */
@Serializable
data class SaveManifest(
    val format: Int = 1,
    val pkg: String,
    val label: String,
    val createdAt: String,
    val files: Int,
    val bytes: Long,
    /** False when some files couldn't be copied ([failed] of them). */
    val complete: Boolean = true,
    val failed: Int = 0,
    val reason: SaveReason = SaveReason.uninstall,
    /** Where the files came from, relative to shared storage. */
    val source: String = "",
)

/** A backup folder in [SaveRules.SAVES_DIR] with a readable manifest. */
data class SaveBackupEntry(val path: String, val manifest: SaveManifest) {
    val name: String get() = FilePaths.name(path)
}

/**
 * Which files of a game's folder are saves worth keeping, the shell commands that list and copy them, and the
 * names of backup folders. Pure; [SaveBackup] runs it.
 */
object SaveRules {
    const val SAVES_DIR = FilePaths.SAVES_DIR
    const val MANIFEST = "q2i-saves.json"
    const val DATA = "data"

    /** Bigger files are downloaded content, not saves. */
    const val MAX_FILE_BYTES = 64_000_000L

    /** Room kept free after a backup or restore. */
    const val RESERVE_BYTES = 200_000_000L

    /** Longest command line sent in one round trip (one batch of copies). */
    const val MAX_COMMAND_CHARS = 8_000

    /**
     * Folder names (any depth, ignoring case) that hold caches, logs or downloaded content: Android's own `cache`,
     * Unity's and Unreal's caches and downloads, crash reports, analytics.
     */
    val SKIP_DIRS = setOf(
        "cache", "caches", "code_cache", "temp", "tmp", "logs", "log", "crashes", "crashreports", "crashdumps",
        "analytics", "shadercache", "shadercaches", "unityshadercache", "unitycache", "pipelinecache", "gpucache",
        "webcache", "httpcache", "il2cpp", "assetbundles", "com.unity.addressables", "aa", "paks", "persistentdownloaddir",
        "downloadcache", "unity",
    )

    /** File types that are game content or logs, never saves. */
    val SKIP_EXTENSIONS = setOf(
        "obb", "apk", "pak", "ucas", "utoc", "bundle", "assets", "ress", "resource", "unity3d", "bank", "log", "tmp",
        "mp4", "mkv", "webm",
    )

    fun appDir(pkg: String) = FilePaths.appRoot(AndroidRoot.DATA, pkg)

    /** True when [rel] (with [bytes]) is left out of a backup: caches, logs, game content, big files. */
    fun skipped(rel: String, bytes: Long): Boolean {
        val segs = rel.split('/')
        if (segs.dropLast(1).any { it.lowercase() in SKIP_DIRS }) return true
        if (FileNames.extension(segs.last()) in SKIP_EXTENSIONS) return true
        if (Partials.isPartial(segs.last())) return true
        return bytes > MAX_FILE_BYTES
    }

    /** Marks the start of a listing, so "folder missing" and "folder empty" can be told apart. */
    const val FOUND_MARK = "@@Q2I_FOUND@@"

    /** Prints [FOUND_MARK] when [dir] is a folder, then `<bytes>|<path>` for every file under it (links not followed). */
    fun listCommand(dir: String): String {
        val d = FilePaths.sh(dir)
        return "if [ -d $d ]; then echo $FOUND_MARK; find $d -type f -exec stat -c '%s|%n' {} + 2>/dev/null; true; fi"
    }

    private val fileLine = Regex("""^(\d+)\|(.+)$""")

    /** Files under [dir] from [listCommand]'s output; lines that aren't exactly `<bytes>|<dir>/<valid path>` are dropped. */
    fun parseListing(dir: String, stdout: String): List<SaveFile> = stdout.lineSequence().mapNotNull { l ->
        val m = fileLine.matchEntire(l.trimEnd('\r')) ?: return@mapNotNull null
        val path = m.groupValues[2]
        if (!path.startsWith("$dir/") || FilePaths.checked(path) == null) return@mapNotNull null
        val bytes = m.groupValues[1].toLongOrNull() ?: return@mapNotNull null
        SaveFile(path.removePrefix("$dir/"), bytes)
    }.toList()

    fun found(stdout: String): Boolean = stdout.lineSequence().any { it.trim() == FOUND_MARK }

    /** The plan for [pkg] from [listCommand] on [appDir]. */
    fun plan(pkg: String, stdout: String): SavePlan {
        if (!found(stdout)) return SavePlan(pkg, folderFound = false)
        val (skip, keep) = parseListing(appDir(pkg), stdout).partition { skipped(it.rel, it.bytes) }
        return SavePlan(pkg, true, keep.sortedBy { it.rel }, skip.size, skip.sumOf { it.bytes })
    }

    private val stamp = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm")

    /** "Beat Saber-com.beatgames.beatsaber-2026-11-18_15-30": the label without unusual characters, then package and time. */
    fun folderName(label: String, pkg: String, at: Instant, zone: ZoneId): String {
        val clean = label.map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else ' ' }.joinToString("")
            .replace(Regex(" +"), " ").trim().take(40).trim()
        val time = stamp.format(at.atZone(zone))
        val name = listOf(clean, Commands.requireValid(pkg), time).filter { it.isNotEmpty() }.joinToString("-")
        return if (FilePaths.isValidName(name)) name else "${Commands.requireValid(pkg)}-$time"
    }

    /**
     * Copies [files] from [fromDir] to [toDir] (same relative paths), as few command lines as possible, each at most
     * [maxChars] long (a single long path still gets its own line). Exit codes aren't relied on: the copy is checked
     * afterwards by listing [toDir].
     */
    fun copyCommands(files: List<SaveFile>, fromDir: String, toDir: String, maxChars: Int = MAX_COMMAND_CHARS): List<String> {
        val out = mutableListOf<String>()
        var dirs = LinkedHashSet<String>()
        var copies = mutableListOf<String>()
        var size = 0
        fun flush() {
            if (copies.isEmpty()) return
            val mk = if (dirs.isEmpty()) "" else "mkdir -p -- ${dirs.joinToString(" ") { FilePaths.sh(it) }}; "
            out += mk + copies.joinToString("; ") + "; true"
            dirs = LinkedHashSet()
            copies = mutableListOf()
            size = 0
        }
        for (f in files) {
            val dest = "$toDir/${f.rel}"
            val parent = dest.substringBeforeLast('/')
            val cp = "cp -- ${FilePaths.sh("$fromDir/${f.rel}")} ${FilePaths.sh(dest)}"
            fun cost() = cp.length + 2 + if (parent == toDir || parent in dirs) 0 else FilePaths.sh(parent).length + 1
            if (copies.isNotEmpty() && size + cost() > maxChars) flush()
            size += cost()
            if (parent != toDir) dirs += parent
            copies += cp
        }
        flush()
        return out
    }

    /** Files of [want] that are in [got] with the same size. */
    fun copied(want: List<SaveFile>, got: List<SaveFile>): List<SaveFile> {
        val sizes = got.associate { it.rel to it.bytes }
        return want.filter { sizes[it.rel] == it.bytes }
    }

    /** True when [path] is a backup folder directly in [SAVES_DIR]. */
    fun isBackupFolder(path: String): Boolean =
        FilePaths.checked(path) != null && FilePaths.parent(path) == SAVES_DIR && !Partials.isPartial(FilePaths.name(path))

    fun parseManifest(text: String): SaveManifest? = runCatching { Json.decodeFromString(SaveManifest.serializer(), text) }
        .getOrNull()?.takeIf { Commands.isValidPackage(it.pkg) && it.files >= 0 && it.bytes >= 0 }

    fun encodeManifest(m: SaveManifest): String = Json.encodeToString(SaveManifest.serializer(), m)
}

enum class SaveOutcome {
    /** Every file was copied. */
    DONE,

    /** Some files were copied, [SaveResult.failedFiles] were not. */
    PARTIAL,

    /** There was nothing to copy. */
    NOTHING,

    /** Nothing usable was made; [SaveResult.message] says why. */
    FAILED,
}

data class SaveResult(
    val outcome: SaveOutcome,
    val message: String,
    /** The backup folder (backups), or the game's folder (restores). */
    val path: String? = null,
    val files: Int = 0,
    val bytes: Long = 0,
    val failedFiles: Int = 0,
    /** Failed only for lack of free space. */
    val noSpace: Boolean = false,
    /** Restore: the game has no folder yet (it was never opened). */
    val needsFirstRun: Boolean = false,
) {
    val ok: Boolean get() = outcome == SaveOutcome.DONE || outcome == SaveOutcome.NOTHING
}

/**
 * Game save backup and restore through Q2I's connection (Android 14 keeps other apps' `Android/data` from Q2I
 * itself). Backups are plain folders in `Q2I/Saves`, built under a hidden partial name and renamed when complete,
 * with a manifest. File bytes never pass through the connection: only `cp` command lines do. Never throws, except
 * cancellation.
 */
class SaveBackup(
    private val shell: Shell,
    private val clock: Clock,
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val random: () -> Long = SecureRandom()::nextLong,
    private val log: (kind: LogKind, pkg: String?, detail: String, ok: Boolean) -> Unit = { _, _, _, _ -> },
    /** Runs a command with a time limit (the bridge's own). */
    private val runLong: suspend (String, Long) -> ShellResult = { cmd, _ -> shell.run(cmd) },
) {
    private fun q(s: String) = FilePaths.sh(s)

    /** What a backup of [pkg] would hold. Null when the connection isn't there or the headset didn't answer. */
    suspend fun scan(pkg: String): SavePlan? {
        if (!Commands.isValidPackage(pkg)) return null
        val r = run(SaveRules.listCommand(SaveRules.appDir(pkg)), LIST_MS) ?: return null
        if (r.exitCode != 0 && !SaveRules.found(r.stdout)) return null
        return SaveRules.plan(pkg, r.stdout)
    }

    /** Copies [plan]'s files into a new folder in Q2I/Saves. */
    suspend fun backup(label: String, plan: SavePlan, reason: SaveReason = SaveReason.uninstall): SaveResult {
        val pkg = plan.pkg
        if (!Commands.isValidPackage(pkg)) return SaveResult(SaveOutcome.FAILED, "Not a valid app name")
        if (!plan.hasSaves) return SaveResult(SaveOutcome.NOTHING, "No saved games found")
        val result = try {
            backupNow(label, plan, reason)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SaveResult(SaveOutcome.FAILED, "Something went wrong: ${e.message ?: e::class.simpleName}")
        }
        val what = if (reason == SaveReason.before_restore) "current saves of $label" else "saves of $label"
        when (result.outcome) {
            SaveOutcome.DONE -> log(LogKind.info, pkg, "Backed up $what (${result.files} files, ${formatBytes(result.bytes)}) to ${FilePaths.relative(result.path!!)}", true)
            SaveOutcome.PARTIAL -> log(LogKind.error, pkg, "Backed up $what to ${FilePaths.relative(result.path!!)}, but ${result.failedFiles} files couldn't be copied", false)
            SaveOutcome.FAILED -> log(LogKind.error, pkg, "Could not back up $what: ${result.message}", false)
            SaveOutcome.NOTHING -> Unit
        }
        return result
    }

    private suspend fun backupNow(label: String, plan: SavePlan, reason: SaveReason): SaveResult {
        val pkg = plan.pkg
        val saves = SaveRules.SAVES_DIR
        val mk = run("mkdir -p -- ${q(saves)} && touch ${q("$saves/.nomedia")}", LIST_MS) ?: return noConnection()
        if (mk.exitCode != 0) return SaveResult(SaveOutcome.FAILED, "Q2I couldn't create ${FilePaths.relative(saves)}: ${mk.message}")
        space(saves, plan.bytes)?.let { return it }
        val listing = run(FileListing.listCommand(saves), LIST_MS) ?: return noConnection()
        val taken = FileListing.parse(saves, listing.stdout).mapTo(HashSet()) { it.name }
        val final = FilePaths.child(saves, FileNames.unique(SaveRules.folderName(label, pkg, clock.instant(), zone), taken, isDir = true))
        val part = FilePaths.child(saves, Partials.unique(taken, random))
        val partData = "$part/${SaveRules.DATA}"
        val made = run("mkdir -p -- ${q(partData)}", LIST_MS) ?: return noConnection()
        if (made.exitCode != 0) return SaveResult(SaveOutcome.FAILED, "Q2I couldn't create the backup folder: ${made.message}")

        val copied = copyAll(plan.files, SaveRules.appDir(pkg), partData) ?: run {
            discard(part)
            return noConnection()
        }
        if (copied.isEmpty()) {
            discard(part)
            return SaveResult(SaveOutcome.FAILED, "None of the files could be copied")
        }
        val failed = plan.files.size - copied.size
        val bytes = copied.sumOf { it.bytes }
        val manifest = SaveManifest(
            pkg = pkg, label = label, createdAt = clock.instant().toString(), files = copied.size, bytes = bytes,
            complete = failed == 0, failed = failed, reason = reason, source = FilePaths.relative(SaveRules.appDir(pkg)),
        )
        val write = run("printf '%s' ${q(SaveRules.encodeManifest(manifest))} > ${q("$part/${SaveRules.MANIFEST}")}", LIST_MS)
        val mv = run(
            "if [ -e ${q(final)} ]; then exit 1; fi; mv -- ${q(part)} ${q(final)}",
            LIST_MS,
        )
        if (write == null || write.exitCode != 0 || mv == null || mv.exitCode != 0) {
            discard(part)
            return SaveResult(SaveOutcome.FAILED, "Q2I couldn't finish the backup folder")
        }
        return if (failed == 0) {
            SaveResult(SaveOutcome.DONE, "Saves backed up (${formatBytes(bytes)})", final, copied.size, bytes)
        } else {
            SaveResult(
                SaveOutcome.PARTIAL, "Backed up ${copied.size} of ${plan.files.size} files (${formatBytes(bytes)}); $failed couldn't be copied",
                final, copied.size, bytes, failed,
            )
        }
    }

    /**
     * Copies a backup back into the game's folder, overwriting files with the same name (other files are left alone).
     * The game is stopped first so it can't write over the restored files. The game must have its folder already:
     * Android creates it the first time the game runs, with the right owner.
     */
    suspend fun restore(backup: SaveBackupEntry): SaveResult {
        val pkg = backup.manifest.pkg
        if (!SaveRules.isBackupFolder(backup.path)) return SaveResult(SaveOutcome.FAILED, "Not a backup in ${FilePaths.relative(SaveRules.SAVES_DIR)}")
        if (!Commands.isValidPackage(pkg) || FilePaths.isLockedPackage(pkg)) return SaveResult(SaveOutcome.FAILED, "Q2I doesn't change this app's files")
        val label = backup.manifest.label
        val result = try {
            restoreNow(backup)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SaveResult(SaveOutcome.FAILED, "Something went wrong: ${e.message ?: e::class.simpleName}")
        }
        when (result.outcome) {
            SaveOutcome.DONE -> log(LogKind.info, pkg, "Restored saves of $label from ${backup.name} (${result.files} files)", true)
            SaveOutcome.PARTIAL -> log(LogKind.error, pkg, "Restored saves of $label from ${backup.name}, but ${result.failedFiles} files couldn't be copied", false)
            SaveOutcome.FAILED -> log(LogKind.error, pkg, "Could not restore saves of $label: ${result.message}", false)
            SaveOutcome.NOTHING -> Unit
        }
        return result
    }

    private suspend fun restoreNow(backup: SaveBackupEntry): SaveResult {
        val pkg = backup.manifest.pkg
        val appDir = SaveRules.appDir(pkg)
        val from = "${backup.path}/${SaveRules.DATA}"
        val src = run(SaveRules.listCommand(from), LIST_MS) ?: return noConnection()
        if (!SaveRules.found(src.stdout)) return SaveResult(SaveOutcome.FAILED, "The backup's files are missing")
        val files = SaveRules.parseListing(from, src.stdout)
        if (files.isEmpty()) return SaveResult(SaveOutcome.NOTHING, "The backup is empty")
        val there = run("[ -d ${q(appDir)} ] && echo present || echo absent", LIST_MS) ?: return noConnection()
        if (!there.stdout.contains("present")) {
            return SaveResult(SaveOutcome.FAILED, "Open the game once, then restore", needsFirstRun = true)
        }
        space(appDir, files.sumOf { it.bytes })?.let { return it }
        run(Commands.forceStop(pkg), LIST_MS) ?: return noConnection()
        val copied = copyAll(files, from, appDir) ?: return noConnection()
        val failed = files.size - copied.size
        val bytes = copied.sumOf { it.bytes }
        return when {
            copied.isEmpty() -> SaveResult(SaveOutcome.FAILED, "None of the files could be copied back", appDir, failedFiles = failed)
            failed == 0 -> SaveResult(SaveOutcome.DONE, "Saves restored (${formatBytes(bytes)})", appDir, copied.size, bytes)
            else -> SaveResult(SaveOutcome.PARTIAL, "Restored ${copied.size} of ${files.size} files; $failed couldn't be copied", appDir, copied.size, bytes, failed)
        }
    }

    /** Copies in batches, then lists [toDir] to see what really arrived. Null when the connection was lost. */
    private suspend fun copyAll(files: List<SaveFile>, fromDir: String, toDir: String): List<SaveFile>? {
        for (cmd in SaveRules.copyCommands(files, fromDir, toDir)) {
            val r = runLong(cmd, COPY_MS)
            if (r.exitCode == -1 && r.stderr.trim() == BRIDGE_NOT_CONNECTED) return null
        }
        val check = run(SaveRules.listCommand(toDir), LIST_MS) ?: return null
        return SaveRules.copied(files, SaveRules.parseListing(toDir, check.stdout))
    }

    /** NO_SPACE result unless [bytes] plus the reserve fit at [dir]; null when they do. */
    private suspend fun space(dir: String, bytes: Long): SaveResult? {
        val p = run(SpaceProbe.command(dir, emptyList()), LIST_MS) ?: return noConnection()
        val free = SpaceProbe.parse(p.stdout, 0).freeBytes ?: return SaveResult(SaveOutcome.FAILED, "Q2I couldn't check the free space")
        if (free >= bytes + SaveRules.RESERVE_BYTES) return null
        return SaveResult(
            SaveOutcome.FAILED,
            "Not enough free space: needs ${formatBytes(bytes + SaveRules.RESERVE_BYTES)}, ${formatBytes(free)} free",
            noSpace = true,
        )
    }

    private suspend fun discard(part: String) {
        if (Partials.isPartial(FilePaths.name(part))) run("rm -rf -- ${q(part)}", LIST_MS)
    }

    private fun noConnection() = SaveResult(SaveOutcome.FAILED, "Q2I's connection isn't available")

    /** Null when the connection is gone (or the call threw). */
    private suspend fun run(cmd: String, timeoutMs: Long): ShellResult? = try {
        runLong(cmd, timeoutMs).takeUnless { it.exitCode == -1 && it.stderr.trim() == BRIDGE_NOT_CONNECTED }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    companion object {
        const val LIST_MS = 60_000L
        const val COPY_MS = 300_000L
    }
}
