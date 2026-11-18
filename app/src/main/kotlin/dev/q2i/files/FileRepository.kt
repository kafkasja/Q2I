package dev.q2i.files

import android.app.usage.StorageStatsManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import android.os.Process
import android.os.StatFs
import android.os.storage.StorageManager
import androidx.core.content.FileProvider
import dev.q2i.bridge.Bridge
import dev.q2i.bridge.BridgeState
import dev.q2i.core.Capture
import dev.q2i.core.Captures
import dev.q2i.core.FileEntry
import dev.q2i.core.FileFailure
import dev.q2i.core.FileNames
import dev.q2i.core.FileOpResult
import dev.q2i.core.FileOps
import dev.q2i.core.FilePaths
import dev.q2i.core.FileZone
import dev.q2i.core.LocalFileOps
import dev.q2i.core.LogBy
import dev.q2i.core.LogEntry
import dev.q2i.core.LogKind
import dev.q2i.core.ShellFileOps
import dev.q2i.core.Staging
import dev.q2i.core.StateStore
import dev.q2i.core.Trash
import dev.q2i.core.TrashEntry
import dev.q2i.core.TrashStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import java.time.Clock
import java.time.ZoneId
import kotlin.coroutines.coroutineContext

/** What a batch did: (source path or trash id, new path or trash id) per success, and the failures. */
data class BatchResult(
    val done: List<Pair<String, String>>,
    val failed: List<Pair<String, FileOpResult.Failed>>,
    /** Measured with StatFs before and after (permanent deletes only). */
    val freedBytes: Long? = null,
)

data class StorageSpace(val freeBytes: Long, val totalBytes: Long)

/**
 * Files: shared storage directly (java.io), Android/data and Android/obb through the system connection. Picks the
 * operations by zone; anything that touches APP_DATA (also across zones) runs as one shell command.
 */
class FileRepository(
    private val context: Context,
    private val bridge: Bridge,
    private val store: StateStore,
    private val trash: TrashStore,
    private val clock: Clock,
) {
    private val local = LocalFileOps()
    private val shell = ShellFileOps(bridge) { cmd, timeout -> bridge.run(cmd, timeout) }
    private val random = SecureRandom()

    fun hasAccess(): Boolean = Environment.isExternalStorageManager()

    fun bridgeConnected(): Boolean = bridge.state.value is BridgeState.Connected

    private fun ops(vararg paths: String): FileOps = if (paths.any { FilePaths.zone(it) == FileZone.APP_DATA }) shell else local

    /** APP_DATA needs the connection; asking the bridge while it is down would wait for a reconnect attempt. */
    private fun needsBridge(vararg paths: String) = paths.any { FilePaths.zone(it) == FileZone.APP_DATA } && !bridgeConnected()

    private val noBridge = FileOpResult.Failed(FileFailure.NEEDS_BRIDGE)

    fun log(pkg: String?, detail: String, ok: Boolean = true) =
        store.log.append(LogEntry(clock.instant().toString(), if (ok) LogKind.info else LogKind.error, pkg, detail, LogBy.user, ok))

    suspend fun list(dir: String): FileOpResult<List<FileEntry>> = if (needsBridge(dir)) noBridge else ops(dir).list(dir)

    suspend fun mkdir(parent: String, name: String): FileOpResult<String> =
        if (needsBridge(parent)) noBridge else ops(parent).mkdir(parent, name)

    suspend fun rename(path: String, newName: String): FileOpResult<String> =
        if (needsBridge(path)) noBridge else ops(path).rename(path, newName)

    suspend fun sizeOf(path: String): FileOpResult<Long> = if (needsBridge(path)) noBridge else ops(path).sizeOf(path)

    private suspend fun batch(
        paths: List<String>,
        progress: (Int, Int) -> Unit,
        one: suspend (String) -> FileOpResult<String>,
    ): BatchResult {
        val done = mutableListOf<Pair<String, String>>()
        val failed = mutableListOf<Pair<String, FileOpResult.Failed>>()
        paths.forEachIndexed { i, p ->
            progress(i, paths.size)
            when (val r = one(p)) {
                is FileOpResult.Ok -> done += p to r.value
                is FileOpResult.Failed -> failed += p to r
            }
        }
        progress(paths.size, paths.size)
        return BatchResult(done, failed)
    }

    suspend fun copy(paths: List<String>, destDir: String, progress: (Int, Int) -> Unit): BatchResult = batch(paths, progress) { p ->
        if (needsBridge(p, destDir)) noBridge else ops(p, destDir).copy(p, destDir)
    }

    suspend fun move(paths: List<String>, destDir: String, progress: (Int, Int) -> Unit): BatchResult = batch(paths, progress) { p ->
        if (needsBridge(p, destDir)) noBridge else ops(p, destDir).move(p, destDir)
    }

    // ---- Trash ----

    /** Moves each item into its own trash folder and records it; done = (path, trash id). */
    suspend fun toTrash(paths: List<String>, progress: (Int, Int) -> Unit = { _, _ -> }): BatchResult {
        withContext(Dispatchers.IO) { trash.ensureDir() }
        return batch(paths, progress) { p ->
            if (needsBridge(p)) return@batch noBridge
            FilePaths.modifyRefusal(p)?.let { return@batch FileOpResult.Failed(FileFailure.NOT_ALLOWED, it) }
            val bytes = (sizeOf(p) as? FileOpResult.Ok)?.value ?: 0L
            val isDir = withContext(Dispatchers.IO) {
                if (FilePaths.zone(p) == FileZone.SHARED) File(p).isDirectory else isDirViaShell(p)
            }
            val id = Trash.newId(clock.millis(), random.nextLong())
            val dest = Trash.itemPath(id, FilePaths.name(p))
            // Recorded before the move: if Q2I stops mid-way (a large move out of Android/data is a copy), the
            // entry still knows where the item goes back to.
            val entry = TrashEntry(id, p, FilePaths.name(p), isDir, bytes, clock.instant().toString(), pending = true)
            withContext(Dispatchers.IO) { trash.update { idx -> idx.copy(items = listOf(entry) + idx.items) } }
            val r = ops(p).moveTo(p, dest)
            withContext(Dispatchers.IO) {
                trash.update { idx ->
                    when {
                        r is FileOpResult.Ok -> idx.copy(items = idx.items.map { if (it.id == id) it.copy(pending = false) else it })
                        // Still moving on the headset: the entry stays pending and the trash shows the item once it arrives.
                        r is FileOpResult.Failed && r.detail == ShellFileOps.STILL_RUNNING -> idx
                        else -> idx.copy(items = idx.items.filterNot { it.id == id })
                    }
                }
            }
            when (r) {
                is FileOpResult.Ok -> FileOpResult.Ok(id)
                is FileOpResult.Failed -> r
            }
        }
    }

    private suspend fun isDirViaShell(p: String): Boolean {
        val parent = FilePaths.parent(p) ?: return false
        return (shell.list(parent) as? FileOpResult.Ok)?.value?.firstOrNull { it.path == p }?.isDir == true
    }

    /** Puts trashed items back where they were (or in Download); done = (trash id, restored path). */
    suspend fun restore(ids: List<String>, progress: (Int, Int) -> Unit = { _, _ -> }): BatchResult {
        val index = withContext(Dispatchers.IO) { trash.read() }
        return batch(ids, progress) { id ->
            val e = index.items.firstOrNull { it.id == id } ?: return@batch FileOpResult.Failed(FileFailure.NOT_FOUND)
            val dir = Trash.restoreDir(e)
            if (needsBridge(dir)) return@batch noBridge
            val taken = when (val l = list(dir)) {
                is FileOpResult.Ok -> l.value.map { it.name }.toSet()
                is FileOpResult.Failed -> if (l.failure == FileFailure.NOT_FOUND) emptySet() else return@batch l
            }
            val target = FilePaths.child(dir, FileNames.unique(e.name, taken, e.isDir))
            when (val r = ops(target).moveTo(e.path, target)) {
                is FileOpResult.Ok -> {
                    withContext(Dispatchers.IO) {
                        local.deleteForever(Trash.itemDir(id))
                        trash.update { idx -> idx.copy(items = idx.items.filterNot { it.id == id }) }
                    }
                    FileOpResult.Ok(target)
                }
                is FileOpResult.Failed -> r
            }
        }
    }

    /** Permanent: removes the trash folders of [ids]. */
    suspend fun deleteForever(ids: List<String>, progress: (Int, Int) -> Unit = { _, _ -> }): BatchResult {
        val before = runCatching { space().freeBytes }.getOrNull()
        val r = batch(ids, progress) { id ->
            if (!Trash.isValidId(id)) return@batch FileOpResult.Failed(FileFailure.NOT_FOUND)
            when (val d = local.deleteForever(Trash.itemDir(id))) {
                is FileOpResult.Ok -> {
                    withContext(Dispatchers.IO) { trash.update { idx -> idx.copy(items = idx.items.filterNot { it.id == id }) } }
                    FileOpResult.Ok(id)
                }
                is FileOpResult.Failed -> d
            }
        }
        val after = runCatching { space().freeBytes }.getOrNull()
        return r.copy(freedBytes = if (before != null && after != null) (after - before).coerceAtLeast(0) else null)
    }

    /** The trash as it is on disk (index reconciled with the folders). */
    suspend fun trashItems(): List<TrashEntry> = withContext(Dispatchers.IO) {
        if (!File(FilePaths.TRASH_DIR).isDirectory) return@withContext emptyList()
        // Partials of interrupted moves into the trash (a day old; never one being written).
        File(FilePaths.TRASH_DIR).listFiles().orEmpty()
            .filter { it.isDirectory && Trash.isValidId(it.name) }
            .forEach { LocalFileOps.sweepStalePartials(it, clock.millis()) }
        val onDisk = trash.scan()
        trash.update { Trash.reconcile(it, onDisk, clock.instant()) }.items
    }

    /** Removes items older than 7 days; returns how many. Runs when Files opens. */
    suspend fun purgeExpired(): Int {
        val items = trashItems()
        val expired = Trash.expired(dev.q2i.core.TrashIndex(items = items), clock.instant())
        if (expired.isEmpty()) return 0
        return deleteForever(expired.map { it.id }).done.size
    }

    // ---- Search, staging, space ----

    /** Names containing [query] in [dir] and below (SHARED only, no links followed, Q2I's own folders skipped). */
    suspend fun search(dir: String, query: String, maxDepth: Int = 6, max: Int = 2_000): List<FileEntry> = withContext(Dispatchers.IO) {
        val d = FilePaths.checked(dir)?.takeIf { FilePaths.zone(it) == FileZone.SHARED } ?: return@withContext emptyList()
        val q = query.trim()
        if (q.isEmpty()) return@withContext emptyList()
        val out = mutableListOf<FileEntry>()
        File(d).walkTopDown().maxDepth(maxDepth)
            .onEnter { f ->
                val p = f.path
                !Files.isSymbolicLink(f.toPath()) && !FilePaths.isUnder(p, FilePaths.ANDROID_DATA) && !FilePaths.isUnder(p, FilePaths.ANDROID_OBB) &&
                    !FilePaths.isUnder(p, FilePaths.TRASH_DIR) && !FilePaths.isUnder(p, FilePaths.STAGING_DIR)
            }
            .drop(1)
            .forEach { f ->
                coroutineContext.ensureActive()
                if (out.size >= max) return@forEach
                if (f.name.contains(q, ignoreCase = true)) {
                    val p = FilePaths.checked(f.path) ?: return@forEach
                    val isDir = f.isDirectory
                    out += FileEntry(p, isDir, if (isDir) 0 else f.length(), f.lastModified() / 1000, Files.isSymbolicLink(f.toPath()))
                }
            }
        out
    }

    /**
     * Where APP_DATA files are copied to be opened: Q2I's own app folder (Android/data/dev.q2i/cache/staging), which
     * other apps can't list and which is on the same storage area as the file. Q2I/.Staging when that is unavailable.
     */
    private val stagingRoot: String = context.externalCacheDir
        ?.let { File(it, "staging").path }
        ?.let(FilePaths::checked)
        ?: FilePaths.STAGING_DIR

    /** A file Q2I can read with java.io: shared files as they are, APP_DATA files copied into [stagingRoot] first. */
    suspend fun stageForReading(path: String, maxBytes: Long = 200_000_000): FileOpResult<File> {
        if (FilePaths.zone(path) == FileZone.SHARED) return FileOpResult.Ok(File(path))
        if (needsBridge(path)) return noBridge
        val size = when (val s = shell.sizeOf(path)) {
            is FileOpResult.Ok -> s.value
            is FileOpResult.Failed -> return s
        }
        if (size > maxBytes) return FileOpResult.Failed(FileFailure.NOT_ALLOWED, "Too large to open here")
        val id = Trash.newId(clock.millis(), random.nextLong())
        val dir = "$stagingRoot/$id"
        withContext(Dispatchers.IO) { File(dir).mkdirs() }
        val dest = FilePaths.child(dir, FilePaths.name(path))
        val r = bridge.run("cp -- ${FilePaths.sh(path)} ${FilePaths.sh(dest)}", ShellFileOps.COPY_MS)
        return if (r.exitCode == 0) FileOpResult.Ok(File(dest)) else FileOpResult.Failed(FileFailure.IO, r.message)
    }

    /** Removes the staged copy [file] (its own folder): Q2I's viewer is done with it. */
    suspend fun unstage(file: File) = withContext(Dispatchers.IO) {
        val dir = file.parentFile ?: return@withContext
        val inStaging = listOf(stagingRoot, FilePaths.STAGING_DIR).any { dir.parent == it } && Trash.isValidId(dir.name)
        if (inStaging) LocalFileOps.deleteTree(dir)
    }

    /**
     * Removes staged copies older than [Staging.KEEP_MS] (on Files open). A copy handed to another app may still be
     * open there, so it is never removed right away. Both locations (older versions staged in Q2I/.Staging).
     */
    suspend fun clearStaging() = withContext(Dispatchers.IO) {
        listOf(stagingRoot, FilePaths.STAGING_DIR).distinct().forEach { root ->
            File(root).listFiles().orEmpty()
                .filter { Staging.isExpired(it.name, it.lastModified(), clock.millis()) }
                .forEach { LocalFileOps.deleteTree(it) }
        }
    }

    fun space(): StorageSpace = StatFs(FilePaths.ROOT).let { StorageSpace(it.availableBytes, it.totalBytes) }

    fun contentUri(file: File): Uri = FileProvider.getUriForFile(context, "dev.q2i.files", file)

    // ---- Apps and captures ----

    /** appBytes + dataBytes per package (same query as the Library); packages that fail are left out. */
    fun appSizes(pkgs: Collection<String>): Map<String, Long> {
        val storage = context.getSystemService(StorageStatsManager::class.java) ?: return emptyMap()
        return pkgs.mapNotNull { pkg ->
            runCatching { storage.queryStatsForPackage(StorageManager.UUID_DEFAULT, pkg, Process.myUserHandle()) }.getOrNull()
                ?.let { pkg to it.appBytes + it.dataBytes }
        }.toMap()
    }

    /** Installed third-party apps (not part of the system image). */
    fun userApps(): List<String> = context.packageManager.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0))
        .filter { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 && it.packageName != context.packageName }
        .map { it.packageName }

    fun isInstalled(pkg: String): Boolean = runCatching { context.packageManager.getPackageInfo(pkg, 0) }.isSuccess

    /** Screenshots and recordings under [Captures.ROOTS] (two folder levels). */
    suspend fun captures(zone: ZoneId = ZoneId.systemDefault()): List<Capture> = withContext(Dispatchers.IO) {
        Captures.rootPaths().flatMap { root ->
            File(root).walkTopDown().maxDepth(2).onEnter { !Files.isSymbolicLink(it.toPath()) }.filter { it.isFile }.mapNotNull { f ->
                val p = FilePaths.checked(f.path) ?: return@mapNotNull null
                Captures.parse(FileEntry(p, false, f.length(), f.lastModified() / 1000), zone)
            }.toList()
        }
    }

    /** Total bytes of a shared folder (java.io, links not followed); 0 when missing. */
    suspend fun localSize(path: String): Long = withContext(Dispatchers.IO) { LocalFileOps.treeSize(File(path)) }
}
