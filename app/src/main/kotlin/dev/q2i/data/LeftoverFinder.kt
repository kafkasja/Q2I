package dev.q2i.data

import android.content.Context
import android.os.Environment
import dev.q2i.core.FilePaths
import dev.q2i.core.LeftoverItem
import dev.q2i.core.LocalFileOps
import dev.q2i.core.StorageItem
import dev.q2i.core.UninstallLeftovers
import java.io.File

/**
 * Lists shared storage for [UninstallLeftovers]: only the few places it looks at, and sizes only for what can
 * match. The matching rules themselves live in core. Call off the main thread.
 */
class LeftoverFinder(private val context: Context) {
    /** Null without "Access all files" (nothing can be looked at). */
    fun find(pkg: String, label: String, otherLabels: Collection<String>): List<LeftoverItem>? {
        if (!Environment.isExternalStorageManager()) return null
        val root = File(FilePaths.ROOT)
        val labelKey = UninstallLeftovers.normalize(label)
        val topLevel = root.listFiles().orEmpty().filter { f ->
            f.isDirectory && (f.name.equals(pkg, ignoreCase = true) || UninstallLeftovers.normalize(f.name) == labelKey)
        }.map { item(it) }
        val mods = UninstallLeftovers.modPaths(pkg).map(::File).filter { it.exists() }.map { item(it) }
        val download = File(FilePaths.DOWNLOAD)
        val downloads = download.walkTopDown().maxDepth(2)
            .filter { it.isFile && (it.name.endsWith(".apk", ignoreCase = true) || it.name.endsWith(".obb", ignoreCase = true)) }
            .map { f ->
                val apkPkg = if (f.name.endsWith(".apk", ignoreCase = true)) apkPackage(f) else null
                StorageItem(path(f), false, f.length(), apkPkg)
            }.toList()
        val captures = UninstallLeftovers.CAPTURE_DIRS.flatMap { d ->
            File(d).listFiles().orEmpty().filter { it.isFile && it.name.startsWith(pkg) }.map { StorageItem(path(it), false, it.length()) }
        }
        return UninstallLeftovers.find(pkg, label, topLevel, mods, downloads, captures, otherLabels)
    }

    /** "/storage/emulated/0/…" spelled the way FilePaths expects (the listing already starts from ROOT). */
    private fun path(f: File) = f.absolutePath

    private fun item(f: File) = StorageItem(path(f), f.isDirectory, if (f.isDirectory) LocalFileOps.treeSize(f) else f.length())

    /** The package an APK declares, read from the file itself. */
    private fun apkPackage(f: File): String? =
        runCatching { context.packageManager.getPackageArchiveInfo(f.absolutePath, 0)?.packageName }.getOrNull()
}
