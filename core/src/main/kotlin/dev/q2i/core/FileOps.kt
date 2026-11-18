package dev.q2i.core

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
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
import kotlin.coroutines.coroutineContext

/** The bridge's stderr when it has no connection (Bridge.NOT_CONNECTED uses this text). */
const val BRIDGE_NOT_CONNECTED = "Q2I's system connection isn't available"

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

    /** Copies [from] to `<dir>/<name>` through `<name>.q2ipart`, so a failed copy never looks complete. */
    private suspend fun copyInto(from: File, deviceDir: String, name: String, expectBytes: Long): FileOpResult<String> {
        val dir = toFile(deviceDir)
        val part = File(dir, "$name.q2ipart")
        val target = File(dir, name)
        try {
            if (part.exists()) deleteTree(part)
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
 * Android/data and Android/obb through the system connection, as text commands only (file bytes never travel
 * through the bridge). Checks exit codes and parses output; never uses [ShellResult.ok], because a file name
 * may contain "Exception occurred".
 */
class ShellFileOps(
    private val shell: Shell,
    private val runLong: suspend (String, Long) -> ShellResult = { cmd, _ -> shell.run(cmd) },
) : FileOps {
    private fun q(s: String) = FilePaths.sh(s)

    private fun failure(r: ShellResult): FileOpResult.Failed {
        val out = r.stdout + "\n" + r.stderr
        val first = r.message
        return when {
            r.exitCode == -1 && r.stderr.trim() == BRIDGE_NOT_CONNECTED -> FileOpResult.Failed(FileFailure.NEEDS_BRIDGE)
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

    override suspend fun list(dir: String): FileOpResult<List<FileEntry>> {
        val d = FilePaths.checked(dir) ?: return notAllowed("Not a storage path")
        val r = runLong(FileListing.listCommand(d), LIST_MS)
        if (r.exitCode == -1 && r.stderr.trim() == BRIDGE_NOT_CONNECTED) return FileOpResult.Failed(FileFailure.NEEDS_BRIDGE)
        val entries = FileListing.parse(d, r.stdout)
        // find exits 1 when one entry can't be read: what could be read is still shown.
        return if (r.exitCode == 0 || entries.isNotEmpty()) FileOpResult.Ok(entries) else failure(r)
    }

    private suspend fun names(dir: String): FileOpResult<Set<String>> = when (val l = list(dir)) {
        is FileOpResult.Ok -> FileOpResult.Ok(l.value.mapTo(HashSet()) { it.name })
        is FileOpResult.Failed -> l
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
        val isDir = when (val l = list(FilePaths.parent(s) ?: return notAllowed(null))) {
            is FileOpResult.Ok -> l.value.firstOrNull { it.path == s }?.isDir ?: return FileOpResult.Failed(FileFailure.NOT_FOUND)
            is FileOpResult.Failed -> return l
        }
        val dest = FilePaths.child(d, FileNames.unique(FilePaths.name(s), taken, isDir))
        val part = "$dest.q2ipart"
        // Copies into a .q2ipart name and renames at the end; a failed copy removes the part.
        val cmd = refuseExisting(dest) + "rm -rf -- ${q(part)}; " +
            "cp -r -- ${q(s)} ${q(part)} && mv -- ${q(part)} ${q(dest)} || { rm -rf -- ${q(part)}; exit 1; }"
        val r = runLong(cmd, COPY_MS)
        return if (r.exitCode == 0) FileOpResult.Ok(dest) else failure(r)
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
        val dest = FilePaths.child(d, FileNames.unique(FilePaths.name(s), taken))
        val r = runLong(refuseExisting(dest) + "mv -- ${q(s)} ${q(dest)}", COPY_MS)
        return if (r.exitCode == 0) FileOpResult.Ok(dest) else failure(r)
    }

    override suspend fun moveTo(src: String, dest: String): FileOpResult<String> {
        val s = FilePaths.checked(src) ?: return notAllowed("Not a storage path")
        val d = FilePaths.checked(dest) ?: return notAllowed("Not a storage path")
        if (!FilePaths.mayTrashMove(s, d)) return notAllowed(FilePaths.modifyRefusal(s))
        val parent = FilePaths.parent(d) ?: return notAllowed(null)
        val r = runLong(refuseExisting(d) + "mkdir -p -- ${q(parent)} && mv -- ${q(s)} ${q(d)}", COPY_MS)
        return if (r.exitCode == 0) FileOpResult.Ok(d) else failure(r)
    }

    override suspend fun deleteForever(path: String): FileOpResult<Unit> {
        val p = FilePaths.checked(path) ?: return notAllowed("Not a storage path")
        if (!isQ2iScratch(p)) FilePaths.modifyRefusal(p)?.let { return notAllowed(it) }
        val r = runLong("rm -rf -- ${q(p)}", DELETE_MS)
        return if (r.exitCode == 0) FileOpResult.Ok(Unit) else failure(r)
    }

    override suspend fun sizeOf(path: String): FileOpResult<Long> {
        val p = FilePaths.checked(path) ?: return notAllowed("Not a storage path")
        val r = runLong(FileListing.duCommand(p), LIST_MS)
        val bytes = FileListing.parseDu(r.stdout)
        return if (bytes != null) FileOpResult.Ok(bytes) else failure(r)
    }

    companion object {
        const val LIST_MS = 30_000L
        const val COPY_MS = 600_000L
        const val DELETE_MS = 120_000L
        /** Printed instead of overwriting. Only exit-1 output is searched for it, so a file name can at worst mislabel a failure. */
        const val EXISTS_MARK = "@@Q2I_EXISTS@@"
    }
}
