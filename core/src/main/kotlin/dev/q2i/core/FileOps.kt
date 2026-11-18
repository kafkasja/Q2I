package dev.q2i.core

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext

/** The bridge's stderr when it has no connection (Bridge.NOT_CONNECTED uses this text). */
const val BRIDGE_NOT_CONNECTED = "Q2I's system connection isn't available"

/** The bridge's stderr when a command ran past its time limit. The command may still be running on the headset. */
const val BRIDGE_TIMED_OUT = "The headset didn't answer in time"

/**
 * Q2I's in-progress copies: a hidden, fixed-length name in the destination folder (so it is on the same volume, and
 * a 255-byte target name still fits), renamed to the real name only when complete. A name is picked that nothing in
 * the folder uses, so a user's file is never overwritten or removed; only names of exactly this form are swept.
 */
object Partials {
    const val PREFIX = ".q2ipart-"
    private val pattern = Regex("^\\.q2ipart-[0-9a-f]{16}$")

    /** Left behind by an interrupted copy after this long (a copy in progress keeps writing to it). */
    const val STALE_MS = 24 * 3_600_000L

    /** The `find -name` glob for [isPartial] names. */
    val GLOB: String = PREFIX + "[0-9a-f]".repeat(16)

    fun isPartial(name: String) = pattern.matches(name)

    /** A partial name not in [taken] (compared ignoring case, like shared storage). */
    fun unique(taken: Set<String>, random: () -> Long): String {
        val lower = taken.mapTo(HashSet()) { it.lowercase() }
        while (true) {
            val name = PREFIX + "%016x".format(random())
            if (name !in lower) return name
        }
    }
}

enum class FileFailure { NOT_FOUND, NOT_ALLOWED, NO_SPACE, NEEDS_BRIDGE, INVALID_NAME, EXISTS, IO }

sealed interface FileOpResult<out T> {
    data class Ok<T>(val value: T) : FileOpResult<T>
    data class Failed(val failure: FileFailure, val detail: String = "") : FileOpResult<Nothing>
}

/** One storage zone's operations. Every method re-checks FilePaths rules; callers may not skip them. */
interface FileOps {
    suspend fun list(dir: String): FileOpResult<List<FileEntry>>
    suspend fun mkdir(parent: String, name: String): FileOpResult<String>
    /** Renames in place; fails with EXISTS if the new name is taken (never overwrites). */
    suspend fun rename(path: String, newName: String): FileOpResult<String>
    /** Copies into [destDir] under a unique name; returns the new path. */
    suspend fun copy(src: String, destDir: String): FileOpResult<String>
    /** Moves into [destDir] under a unique name; returns the new path. */
    suspend fun move(src: String, destDir: String): FileOpResult<String>
    /** Moves [src] to exactly [dest] (into or out of the trash only, see FilePaths.mayTrashMove). [dest] must not exist. */
    suspend fun moveTo(src: String, dest: String): FileOpResult<String>
    /** Permanent delete: only Trash purge, "Delete forever" and staging cleanup call it. */
    suspend fun deleteForever(path: String): FileOpResult<Unit>
    suspend fun sizeOf(path: String): FileOpResult<Long>
}

internal fun notAllowed(why: String?) = FileOpResult.Failed(FileFailure.NOT_ALLOWED, why.orEmpty())

/** Inside the trash or staging folder (never the folders themselves): Q2I's own files, deletable for good. */
internal fun isQ2iScratch(path: String) =
    path.startsWith("${FilePaths.TRASH_DIR}/") || path.startsWith("${FilePaths.STAGING_DIR}/")

/**
 * Shared storage through java.io (the app holds MANAGE_EXTERNAL_STORAGE). [toFile] maps a device path to a real
 * file (tests point it at a temp folder); every path in and out is a device path.
 */
class LocalFileOps(
    private val toFile: (String) -> File = ::File,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Room kept free after a copy. */
    private val reserveBytes: Long = 200_000_000,
    private val random: () -> Long = SecureRandom()::nextLong,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : FileOps {

    private fun shared(path: String): String? = FilePaths.checked(path)?.takeIf { FilePaths.zone(it) == FileZone.SHARED }

    private fun isLink(f: File) = Files.isSymbolicLink(f.toPath())

    private fun names(dir: File): Set<String> = dir.list()?.toSet().orEmpty()

    override suspend fun list(dir: String): FileOpResult<List<FileEntry>> = withContext(dispatcher) {
        val d = shared(dir) ?: return@withContext notAllowed("Not in your shared files")
        val f = toFile(d)
        val children = f.listFiles() ?: return@withContext if (!f.exists()) {
            FileOpResult.Failed(FileFailure.NOT_FOUND)
        } else if (!f.isDirectory) {
            FileOpResult.Failed(FileFailure.NOT_FOUND, "Not a folder")
        } else {
            notAllowed("Android didn't let Q2I read this folder")
        }
        FileOpResult.Ok(
            children.filter { FilePaths.isValidName(it.name) }.map { c ->
                val link = isLink(c)
                val dirFlag = !link && c.isDirectory
                FileEntry(FilePaths.child(d, c.name), dirFlag, if (dirFlag || link) 0 else c.length(), c.lastModified() / 1000, link)
            },
        )
    }

    override suspend fun mkdir(parent: String, name: String): FileOpResult<String> = withContext(dispatcher) {
        val p = shared(parent) ?: return@withContext notAllowed("Not in your shared files")
        FilePaths.createRefusal(p)?.let { return@withContext notAllowed(it) }
        if (!FilePaths.isValidName(name)) return@withContext FileOpResult.Failed(FileFailure.INVALID_NAME)
        val target = FilePaths.child(p, name)
        val f = toFile(target)
        when {
            f.exists() || Files.isSymbolicLink(f.toPath()) -> FileOpResult.Failed(FileFailure.EXISTS)
            f.mkdir() -> FileOpResult.Ok(target)
            !toFile(p).isDirectory -> FileOpResult.Failed(FileFailure.NOT_FOUND)
            else -> FileOpResult.Failed(FileFailure.IO, "Could not create the folder")
        }
    }

    override suspend fun rename(path: String, newName: String): FileOpResult<String> = withContext(dispatcher) {
        val p = shared(path) ?: return@withContext notAllowed("Not in your shared files")
        FilePaths.modifyRefusal(p)?.let { return@withContext notAllowed(it) }
        if (!FilePaths.isValidName(newName)) return@withContext FileOpResult.Failed(FileFailure.INVALID_NAME)
        val parent = FilePaths.parent(p) ?: return@withContext notAllowed(null)
        val dest = FilePaths.child(parent, newName)
        if (dest == p) return@withContext FileOpResult.Ok(p)
        val src = toFile(p)
        val target = toFile(dest)
        when {
            !src.exists() && !isLink(src) -> FileOpResult.Failed(FileFailure.NOT_FOUND)
            // Shared storage ignores case: "a.txt" → "A.txt" goes through a temporary name.
            target.exists() && !dest.equals(p, ignoreCase = true) -> FileOpResult.Failed(FileFailure.EXISTS)
            dest.equals(p, ignoreCase = true) -> {
                val tmp = toFile("$p.q2irename")
                if (tmp.exists() || !src.renameTo(tmp)) return@withContext FileOpResult.Failed(FileFailure.IO, "Could not rename")
                if (tmp.renameTo(target)) FileOpResult.Ok(dest) else {
                    tmp.renameTo(src)
                    FileOpResult.Failed(FileFailure.IO, "Could not rename")
                }
            }
            src.renameTo(target) -> FileOpResult.Ok(dest)
            else -> FileOpResult.Failed(FileFailure.IO, "Could not rename")
        }
    }

    override suspend fun copy(src: String, destDir: String): FileOpResult<String> = withContext(dispatcher) {
        val s = shared(src) ?: return@withContext notAllowed("Not in your shared files")
        val d = shared(destDir) ?: return@withContext notAllowed("Not in your shared files")
        FilePaths.createRefusal(d)?.let { return@withContext notAllowed(it) }
        if (FilePaths.isUnder(d, s)) return@withContext notAllowed("A folder can't be copied into itself")
        val from = toFile(s)
        if (isLink(from)) return@withContext notAllowed("Links are not copied")
        if (!from.exists()) return@withContext FileOpResult.Failed(FileFailure.NOT_FOUND)
        val dir = toFile(d)
        if (!dir.isDirectory) return@withContext FileOpResult.Failed(FileFailure.NOT_FOUND, "The destination folder is gone")
        val size = treeSize(from)
        if (dir.usableSpace < size + reserveBytes) return@withContext FileOpResult.Failed(FileFailure.NO_SPACE)
        val name = FileNames.unique(from.name, names(dir), from.isDirectory)
        copyInto(from, d, name, size)
    }

    /**
     * Copies [from] to `<dir>/<name>` through a fresh hidden partial name ([Partials]), so a failed copy never looks
     * complete and nothing already in the folder is touched. Stale partials of earlier interrupted copies go first.
     */
    private suspend fun copyInto(from: File, deviceDir: String, name: String, expectBytes: Long): FileOpResult<String> {
        val dir = toFile(deviceDir)
        sweepStalePartials(dir, nowMs())
        var part: File
        do {
            part = File(dir, Partials.unique(names(dir), random))
        } while (part.exists() || isLink(part) || !active.add(part.absolutePath))
        val target = File(dir, name)
        try {
            copyTree(from, part)
            if (treeSize(part) != expectBytes) throw IOException("The copy is incomplete")
            if (target.exists() || !part.renameTo(target)) throw IOException("Could not finish the copy")
            return FileOpResult.Ok(FilePaths.child(deviceDir, name))
        } catch (e: IOException) {
            deleteTree(part)
            return if (e.message.orEmpty().contains("ENOSPC") || e.message.orEmpty().contains("No space")) {
                FileOpResult.Failed(FileFailure.NO_SPACE)
            } else {
                FileOpResult.Failed(FileFailure.IO, e.message.orEmpty())
            }
        } catch (e: Throwable) {
            deleteTree(part)
            throw e
        } finally {
            active.remove(part.absolutePath)
        }
    }

    private suspend fun copyTree(from: File, to: File) {
        coroutineContext.ensureActive()
        if (isLink(from)) return
        if (from.isDirectory) {
            if (!to.mkdir()) throw IOException("Could not create ${to.name}")
            val children = from.listFiles() ?: throw IOException("Could not read ${from.name}")
            for (c in children) copyTree(c, File(to, c.name))
        } else {
            from.inputStream().use { input ->
                FileOutputStream(to).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                    out.fd.sync()
                }
            }
            to.setLastModified(from.lastModified())
        }
    }

    override suspend fun move(src: String, destDir: String): FileOpResult<String> = withContext(dispatcher) {
        val s = shared(src) ?: return@withContext notAllowed("Not in your shared files")
        val d = shared(destDir) ?: return@withContext notAllowed("Not in your shared files")
        FilePaths.modifyRefusal(s)?.let { return@withContext notAllowed(it) }
        FilePaths.createRefusal(d)?.let { return@withContext notAllowed(it) }
        if (FilePaths.isUnder(d, s)) return@withContext notAllowed("A folder can't be moved into itself")
        if (FilePaths.parent(s) == d) return@withContext FileOpResult.Ok(s)
        val from = toFile(s)
        if (!from.exists() && !isLink(from)) return@withContext FileOpResult.Failed(FileFailure.NOT_FOUND)
        val dir = toFile(d)
        if (!dir.isDirectory) return@withContext FileOpResult.Failed(FileFailure.NOT_FOUND, "The destination folder is gone")
        val name = FileNames.unique(from.name, names(dir), from.isDirectory)
        moveFile(from, d, name)
    }

    /** rename(2) first; across mounts copy, check the size, then delete the source. */
    private suspend fun moveFile(from: File, deviceDir: String, name: String): FileOpResult<String> {
        val dir = toFile(deviceDir)
        val target = File(dir, name)
        if (target.exists()) return FileOpResult.Failed(FileFailure.EXISTS)
        if (from.renameTo(target)) return FileOpResult.Ok(FilePaths.child(deviceDir, name))
        if (isLink(from)) return FileOpResult.Failed(FileFailure.IO, "Could not move the link")
        val size = treeSize(from)
        if (dir.usableSpace < size + reserveBytes) return FileOpResult.Failed(FileFailure.NO_SPACE)
        val copied = copyInto(from, deviceDir, name, size)
        if (copied is FileOpResult.Ok) deleteTree(from)
        return copied
    }

    override suspend fun moveTo(src: String, dest: String): FileOpResult<String> = withContext(dispatcher) {
        val s = shared(src) ?: return@withContext notAllowed("Not in your shared files")
        val d = shared(dest) ?: return@withContext notAllowed("Not in your shared files")
        if (!FilePaths.mayTrashMove(s, d)) return@withContext notAllowed(FilePaths.modifyRefusal(s))
        val from = toFile(s)
        if (!from.exists() && !isLink(from)) return@withContext FileOpResult.Failed(FileFailure.NOT_FOUND)
        val parent = FilePaths.parent(d) ?: return@withContext notAllowed(null)
        val dir = toFile(parent)
        if (!dir.isDirectory && !dir.mkdirs()) return@withContext FileOpResult.Failed(FileFailure.IO, "Could not create the folder")
        moveFile(from, parent, FilePaths.name(d))
    }

    override suspend fun deleteForever(path: String): FileOpResult<Unit> = withContext(dispatcher) {
        val p = shared(path) ?: return@withContext notAllowed("Not in your shared files")
        if (!isQ2iScratch(p)) FilePaths.modifyRefusal(p)?.let { return@withContext notAllowed(it) }
        val f = toFile(p)
        if (!f.exists() && !isLink(f)) return@withContext FileOpResult.Ok(Unit)
        if (deleteTree(f)) FileOpResult.Ok(Unit) else FileOpResult.Failed(FileFailure.IO, "Some files could not be deleted")
    }

    override suspend fun sizeOf(path: String): FileOpResult<Long> = withContext(dispatcher) {
        val p = shared(path) ?: return@withContext notAllowed("Not in your shared files")
        val f = toFile(p)
        if (!f.exists()) FileOpResult.Failed(FileFailure.NOT_FOUND) else FileOpResult.Ok(treeSize(f))
    }

    companion object {
        /** Partials being written by this process: never swept, whatever their age. */
        private val active: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /**
         * Removes [Partials] in [dir] (not below) older than [Partials.STALE_MS] that no copy of this process is
         * writing. Only exact partial names: a user's file ending in ".q2ipart" is not one. Returns how many.
         */
        fun sweepStalePartials(dir: File, nowMs: Long): Int {
            var n = 0
            dir.listFiles().orEmpty().forEach { f ->
                if (Partials.isPartial(f.name) && f.absolutePath !in active && !Files.isSymbolicLink(f.toPath()) &&
                    nowMs - f.lastModified() > Partials.STALE_MS && deleteTree(f)
                ) n++
            }
            return n
        }

        /** Total bytes of regular files under [f]; symbolic links are not followed. */
        fun treeSize(f: File): Long {
            var total = 0L
            if (!f.exists()) return 0
            Files.walkFileTree(f.toPath(), object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isRegularFile) total += attrs.size()
                    return FileVisitResult.CONTINUE
                }
                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = FileVisitResult.CONTINUE
            })
            return total
        }

        /** Deletes [f] and everything under it without following symbolic links (a link is removed, not its target). */
        fun deleteTree(f: File): Boolean {
            if (!f.exists() && !Files.isSymbolicLink(f.toPath())) return true
            var ok = true
            Files.walkFileTree(f.toPath(), object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (!runCatching { Files.delete(file) }.isSuccess) ok = false
                    return FileVisitResult.CONTINUE
                }
                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                    if (!runCatching { Files.delete(file) }.isSuccess) ok = false
                    return FileVisitResult.CONTINUE
                }
                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (!runCatching { Files.delete(dir) }.isSuccess) ok = false
                    return FileVisitResult.CONTINUE
                }
            })
            return ok
        }
    }
}

/**
 * Free space and mount points through the shell, in one round trip. `stat -c %m` tells whether a move is a rename
 * (same mount) or a copy and delete: Android/data and Android/obb are separate mounts from the rest of the storage.
 */
object SpaceProbe {
    fun command(freeAt: String, mountsOf: List<String>): String =
        "echo \"@F \$(stat -f -c '%a %S' -- ${FilePaths.sh(freeAt)} 2>/dev/null)\"; " +
            mountsOf.withIndex().joinToString("") { (i, p) -> "echo \"@M$i \$(stat -c %m -- ${FilePaths.sh(p)} 2>/dev/null)\"; " }

    data class Result(val freeBytes: Long?, val mounts: List<String?>)

    fun parse(stdout: String, mountCount: Int): Result {
        val lines = stdout.lineSequence().map { it.trimEnd('\r') }.toList()
        val free = lines.firstOrNull { it.startsWith("@F ") }?.removePrefix("@F ")?.trim()?.split(Regex("\\s+"))
            ?.takeIf { it.size == 2 }
            ?.let { (blocks, size) ->
                val b = blocks.toLongOrNull()
                val s = size.toLongOrNull()
                if (b == null || s == null || b < 0 || s <= 0 || b > Long.MAX_VALUE / s) null else b * s
            }
        val mounts = (0 until mountCount).map { i ->
            lines.firstOrNull { it.startsWith("@M$i ") }?.removePrefix("@M$i ")?.trim()?.takeIf { it.startsWith("/") }
        }
        return Result(free, mounts)
    }
}

/**
 * Android/data and Android/obb through the system connection, as text commands only (file bytes never travel
 * through the bridge). Checks exit codes and parses output; never uses [ShellResult.ok], because a file name
 * may contain "Exception occurred".
 */
class ShellFileOps(
    private val shell: Shell,
    /** Room kept free after a copy (as in [LocalFileOps]). */
    private val reserveBytes: Long = 200_000_000,
    private val random: () -> Long = SecureRandom()::nextLong,
    /** Waits between checks on a copy or move that outlived the bridge's time limit. */
    private val pause: suspend (Long) -> Unit = { delay(it) },
    /** Runs a command with a time limit (the bridge's own); last, so callers can pass it as a trailing lambda. */
    private val runLong: suspend (String, Long) -> ShellResult = { cmd, _ -> shell.run(cmd) },
) : FileOps {
    private fun q(s: String) = FilePaths.sh(s)

    private fun notConnected(r: ShellResult) = r.exitCode == -1 && r.stderr.trim() == BRIDGE_NOT_CONNECTED

    private fun timedOut(r: ShellResult) = r.exitCode == -1 && r.stderr.trim() == BRIDGE_TIMED_OUT

    private fun failure(r: ShellResult): FileOpResult.Failed {
        val out = r.stdout + "\n" + r.stderr
        val first = r.message
        return when {
            notConnected(r) -> FileOpResult.Failed(FileFailure.NEEDS_BRIDGE)
            EXISTS_MARK in out -> FileOpResult.Failed(FileFailure.EXISTS)
            "No space left" in out -> FileOpResult.Failed(FileFailure.NO_SPACE)
            "No such file" in out -> FileOpResult.Failed(FileFailure.NOT_FOUND)
            "Permission denied" in out || "Read-only file system" in out || "Operation not permitted" in out ->
                FileOpResult.Failed(FileFailure.NOT_ALLOWED, "Android refused: ${first.take(200)}")
            else -> FileOpResult.Failed(FileFailure.IO, first.take(200))
        }
    }

    /** Prints a marker and fails when [path] exists, so the next command never overwrites it. */
    private fun refuseExisting(path: String) = "if [ -e ${q(path)} ] || [ -L ${q(path)} ]; then echo $EXISTS_MARK; exit 1; fi; "

    /** Removes partials of interrupted copies in [dir] (exact partial names, a day old). Never fails the command. */
    private fun sweep(dir: String) =
        "find ${q(dir)} -mindepth 1 -maxdepth 1 -name '${Partials.GLOB}' -mmin +${Partials.STALE_MS / 60_000} -exec rm -rf {} + 2>/dev/null; "

    override suspend fun list(dir: String): FileOpResult<List<FileEntry>> {
        val d = FilePaths.checked(dir) ?: return notAllowed("Not a storage path")
        val r = runLong(FileListing.listCommand(d), LIST_MS)
        if (notConnected(r)) return FileOpResult.Failed(FileFailure.NEEDS_BRIDGE)
        val entries = FileListing.parse(d, r.stdout)
        // find exits 1 when one entry can't be read: what could be read is still shown.
        return if (r.exitCode == 0 || entries.isNotEmpty()) FileOpResult.Ok(entries) else failure(r)
    }

    private suspend fun names(dir: String): FileOpResult<Set<String>> = when (val l = list(dir)) {
        is FileOpResult.Ok -> FileOpResult.Ok(l.value.mapTo(HashSet()) { it.name })
        is FileOpResult.Failed -> l
    }

    /** Whether [path] is a folder, from its parent's listing; NOT_FOUND when it isn't there. */
    private suspend fun isDir(path: String): FileOpResult<Boolean> {
        val parent = FilePaths.parent(path) ?: return notAllowed(null)
        return when (val l = list(parent)) {
            is FileOpResult.Ok -> l.value.firstOrNull { it.path == path }?.let { FileOpResult.Ok(it.isDir) }
                ?: FileOpResult.Failed(FileFailure.NOT_FOUND)
            is FileOpResult.Failed -> l
        }
    }

    private suspend fun probe(freeAt: String, mountsOf: List<String>): FileOpResult<SpaceProbe.Result> {
        val r = runLong(SpaceProbe.command(freeAt, mountsOf), LIST_MS)
        if (notConnected(r)) return FileOpResult.Failed(FileFailure.NEEDS_BRIDGE)
        return FileOpResult.Ok(SpaceProbe.parse(r.stdout, mountsOf.size))
    }

    /** NO_SPACE unless [src] (its `du` size) plus the reserve fits in [free]. */
    private suspend fun spaceFor(src: String, free: Long?): FileOpResult.Failed? {
        val need = when (val s = sizeOf(src)) {
            is FileOpResult.Ok -> s.value
            is FileOpResult.Failed -> return s
        }
        if (free == null) return FileOpResult.Failed(FileFailure.IO, "Q2I couldn't check the free space")
        return if (free < need + reserveBytes) FileOpResult.Failed(FileFailure.NO_SPACE) else null
    }

    override suspend fun mkdir(parent: String, name: String): FileOpResult<String> {
        val p = FilePaths.checked(parent) ?: return notAllowed("Not a storage path")
        FilePaths.createRefusal(p)?.let { return notAllowed(it) }
        if (!FilePaths.isValidName(name)) return FileOpResult.Failed(FileFailure.INVALID_NAME)
        val target = FilePaths.child(p, name)
        val r = runLong(refuseExisting(target) + "mkdir -- ${q(target)}", LIST_MS)
        return if (r.exitCode == 0) FileOpResult.Ok(target) else failure(r)
    }

    override suspend fun rename(path: String, newName: String): FileOpResult<String> {
        val p = FilePaths.checked(path) ?: return notAllowed("Not a storage path")
        FilePaths.modifyRefusal(p)?.let { return notAllowed(it) }
        if (!FilePaths.isValidName(newName)) return FileOpResult.Failed(FileFailure.INVALID_NAME)
        val parent = FilePaths.parent(p) ?: return notAllowed(null)
        val dest = FilePaths.child(parent, newName)
        if (dest == p) return FileOpResult.Ok(p)
        val r = runLong(refuseExisting(dest) + "mv -- ${q(p)} ${q(dest)}", LIST_MS)
        return if (r.exitCode == 0) FileOpResult.Ok(dest) else failure(r)
    }

    override suspend fun copy(src: String, destDir: String): FileOpResult<String> {
        val s = FilePaths.checked(src) ?: return notAllowed("Not a storage path")
        val d = FilePaths.checked(destDir) ?: return notAllowed("Not a storage path")
        FilePaths.createRefusal(d)?.let { return notAllowed(it) }
        if (FilePaths.isUnder(d, s)) return notAllowed("A folder can't be copied into itself")
        val taken = when (val n = names(d)) {
            is FileOpResult.Ok -> n.value
            is FileOpResult.Failed -> return n
        }
        val dir = when (val i = isDir(s)) {
            is FileOpResult.Ok -> i.value
            is FileOpResult.Failed -> return i
        }
        val free = when (val p = probe(d, emptyList())) {
            is FileOpResult.Ok -> p.value.freeBytes
            is FileOpResult.Failed -> return p
        }
        spaceFor(s, free)?.let { return it }
        val dest = FilePaths.child(d, FileNames.unique(FilePaths.name(s), taken, dir))
        val part = FilePaths.child(d, Partials.unique(taken, random))
        // Copies into a fresh partial name and renames at the end; a failed copy removes only its own partial.
        val cmd = sweep(d) + refuseExisting(dest) + refuseExisting(part) +
            "cp -r -- ${q(s)} ${q(part)} && mv -- ${q(part)} ${q(dest)} || { rm -rf -- ${q(part)}; exit 1; }"
        return finish(runLong(cmd, COPY_MS), null, part, dest)
    }

    override suspend fun move(src: String, destDir: String): FileOpResult<String> {
        val s = FilePaths.checked(src) ?: return notAllowed("Not a storage path")
        val d = FilePaths.checked(destDir) ?: return notAllowed("Not a storage path")
        FilePaths.modifyRefusal(s)?.let { return notAllowed(it) }
        FilePaths.createRefusal(d)?.let { return notAllowed(it) }
        if (FilePaths.isUnder(d, s)) return notAllowed("A folder can't be moved into itself")
        if (FilePaths.parent(s) == d) return FileOpResult.Ok(s)
        val taken = when (val n = names(d)) {
            is FileOpResult.Ok -> n.value
            is FileOpResult.Failed -> return n
        }
        val dir = when (val i = isDir(s)) {
            is FileOpResult.Ok -> i.value
            is FileOpResult.Failed -> return i
        }
        return moveInto(s, FilePaths.child(d, FileNames.unique(FilePaths.name(s), taken, dir)), taken)
    }

    override suspend fun moveTo(src: String, dest: String): FileOpResult<String> {
        val s = FilePaths.checked(src) ?: return notAllowed("Not a storage path")
        val d = FilePaths.checked(dest) ?: return notAllowed("Not a storage path")
        if (!FilePaths.mayTrashMove(s, d)) return notAllowed(FilePaths.modifyRefusal(s))
        val parent = FilePaths.parent(d) ?: return notAllowed(null)
        val mk = runLong("mkdir -p -- ${q(parent)}", LIST_MS)
        if (mk.exitCode != 0) return failure(mk)
        val taken = when (val n = names(parent)) {
            is FileOpResult.Ok -> n.value
            is FileOpResult.Failed -> return n
        }
        return moveInto(s, d, taken)
    }

    /**
     * Within one mount a move is a rename. Across mounts (Android/data ↔ the rest) it is a copy into a partial name
     * next to [dest], checked for space first, renamed when complete, and only then is [s] removed: an interrupted
     * move never loses the original and never leaves a half item under the real name.
     */
    private suspend fun moveInto(s: String, dest: String, taken: Set<String>): FileOpResult<String> {
        val parent = FilePaths.parent(dest) ?: return notAllowed(null)
        val p = when (val r = probe(parent, listOf(s, parent))) {
            is FileOpResult.Ok -> r.value
            is FileOpResult.Failed -> return r
        }
        val sameMount = p.mounts[0] != null && p.mounts[0] == p.mounts[1]
        if (sameMount) return finish(runLong(refuseExisting(dest) + "mv -- ${q(s)} ${q(dest)}", COPY_MS), s, null, dest)
        spaceFor(s, p.freeBytes)?.let { return it }
        val part = FilePaths.child(parent, Partials.unique(taken, random))
        val cmd = sweep(parent) + refuseExisting(dest) + refuseExisting(part) +
            "cp -r -- ${q(s)} ${q(part)} || { rm -rf -- ${q(part)}; exit 1; }; " +
            "mv -- ${q(part)} ${q(dest)} || { rm -rf -- ${q(part)}; exit 1; }; " +
            "rm -rf -- ${q(s)} || { echo $LEFT_MARK; exit 1; }"
        val r = runLong(cmd, COPY_MS)
        if (r.exitCode != 0 && LEFT_MARK in r.stdout) {
            return FileOpResult.Failed(FileFailure.IO, "Copied, but Q2I couldn't remove all of the original")
        }
        return finish(r, s, part, dest)
    }

    /**
     * The command's result; when it outlived the bridge's time limit it may still be running on the headset, so
     * Q2I watches the paths until it is done or clearly stopped (or [SETTLE_MS] passes).
     */
    private suspend fun finish(r: ShellResult, src: String?, part: String?, dest: String): FileOpResult<String> {
        if (r.exitCode == 0) return FileOpResult.Ok(dest)
        if (!timedOut(r)) return failure(r)
        repeat((SETTLE_MS / POLL_MS).toInt()) {
            pause(POLL_MS)
            val poll = runLong(MoveProgress.command(src, part, dest), LIST_MS)
            if (poll.exitCode != 0) return@repeat
            when (MoveProgress.state(poll.stdout, hasSrc = src != null, hasPart = part != null)) {
                MoveProgress.State.DONE -> return FileOpResult.Ok(dest)
                MoveProgress.State.STOPPED -> return FileOpResult.Failed(FileFailure.IO, "It stopped before it finished")
                MoveProgress.State.RUNNING -> Unit
            }
        }
        return FileOpResult.Failed(FileFailure.IO, STILL_RUNNING)
    }

    override suspend fun deleteForever(path: String): FileOpResult<Unit> {
        val p = FilePaths.checked(path) ?: return notAllowed("Not a storage path")
        if (!isQ2iScratch(p)) FilePaths.modifyRefusal(p)?.let { return notAllowed(it) }
        val r = runLong("rm -rf -- ${q(p)}", DELETE_MS)
        return if (r.exitCode == 0) FileOpResult.Ok(Unit) else failure(r)
    }

    override suspend fun sizeOf(path: String): FileOpResult<Long> {
        val p = FilePaths.checked(path) ?: return notAllowed("Not a storage path")
        val r = runLong(FileListing.duCommand(p), DU_MS)
        val bytes = FileListing.parseDu(r.stdout)
        return if (bytes != null) FileOpResult.Ok(bytes) else failure(r)
    }

    companion object {
        const val LIST_MS = 30_000L
        const val DU_MS = 120_000L
        const val COPY_MS = 600_000L
        const val DELETE_MS = 120_000L
        /** After a time-out: how often and how long Q2I keeps checking a copy or move that is still running. */
        const val POLL_MS = 5_000L
        const val SETTLE_MS = 30 * 60_000L
        const val STILL_RUNNING = "It is still running on the headset; look again in a few minutes"
        /** Printed instead of overwriting. Only exit-1 output is searched for it, so a file name can at worst mislabel a failure. */
        const val EXISTS_MARK = "@@Q2I_EXISTS@@"
        /** Printed when a cross-mount move copied everything but couldn't remove the whole original. */
        const val LEFT_MARK = "@@Q2I_LEFT@@"
    }
}

/** What a copy or move that outlived its time limit is doing, from which of its paths exist. */
object MoveProgress {
    enum class State { RUNNING, DONE, STOPPED }

    private fun exists(path: String, mark: String) =
        "{ [ -e ${FilePaths.sh(path)} ] || [ -L ${FilePaths.sh(path)} ]; } && echo $mark; "

    fun command(src: String?, part: String?, dest: String): String =
        (src?.let { exists(it, "@SRC") } ?: "") + (part?.let { exists(it, "@PART") } ?: "") + exists(dest, "@DEST") + "true"

    /**
     * Copy (no source): done when the target exists and the partial is gone. Move: done when the target exists and
     * the source is gone. A partial, or target and source both present (the original being removed), is running.
     * Neither partial nor target: it stopped (the original, if any, is untouched).
     */
    fun state(stdout: String, hasSrc: Boolean, hasPart: Boolean): State {
        val marks = stdout.lineSequence().map { it.trim() }.toSet()
        val src = hasSrc && "@SRC" in marks
        val part = hasPart && "@PART" in marks
        val dest = "@DEST" in marks
        return when {
            part -> State.RUNNING
            dest && src -> if (hasPart) State.RUNNING else State.STOPPED
            dest -> State.DONE
            else -> State.STOPPED
        }
    }
}

/** Copies of APP_DATA files made so they can be opened (each in its own folder named by [Trash.newId]). */
object Staging {
    /** A copy opened in another app may still be in use there: it is kept at least this long. */
    const val KEEP_MS = 6 * 3_600_000L

    /** [name]: the staging folder; its creation time comes from the name, else from [lastModifiedMs]. */
    fun isExpired(name: String, lastModifiedMs: Long, nowMs: Long): Boolean {
        val created = name.takeIf(Trash::isValidId)?.substringBefore('-')?.toLongOrNull()
        val newest = maxOf(created ?: 0L, lastModifiedMs)
        return nowMs - newest > KEEP_MS
    }
}
