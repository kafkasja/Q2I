package dev.q2i.files

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import androidx.core.graphics.drawable.toBitmap
import dev.q2i.core.FileEntry

/** An APK in shared storage, compared with the installed version (KFM's APK model). */
data class ApkInfo(
    val path: String,
    val label: String,
    val pkg: String,
    val versionName: String?,
    val versionCode: Long,
    val installedVersionName: String?,
    val installedVersionCode: Long?,
    /** Null when not installed or a signature is unreadable. */
    val sameSigner: Boolean?,
    val bytes: Long,
    val obb: List<FileEntry>,
    /** The installed app has Android/data/<pkg>/files (a save backup is possible). */
    val hasSaves: Boolean,
) {
    val isInstalled: Boolean get() = installedVersionCode != null
    val isUpdate: Boolean get() = installedVersionCode?.let { versionCode > it } == true
    val isDowngrade: Boolean get() = installedVersionCode?.let { versionCode < it } == true
    val isSameVersion: Boolean get() = installedVersionCode == versionCode
    val obbBytes: Long get() = obb.sumOf { it.bytes }
}

/** Reads APK files with PackageManager. Call off the main thread. */
class ApkReader(private val context: Context) {
    private val pm get() = context.packageManager
    private val signingFlags = PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())

    private fun archive(path: String): PackageInfo? = runCatching { pm.getPackageArchiveInfo(path, signingFlags) }.getOrNull()?.also { info ->
        // Labels and icons are read from the archive itself.
        info.applicationInfo?.apply { sourceDir = path; publicSourceDir = path }
    }

    /** Null when the file isn't a readable APK. [obb] and [hasSaves] are filled in by the caller. */
    fun read(path: String, bytes: Long): ApkInfo? {
        val info = archive(path) ?: return null
        val app = info.applicationInfo ?: return null
        val installed = try {
            pm.getPackageInfo(info.packageName, signingFlags)
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
        fun signers(p: PackageInfo?) = p?.signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet()
        val mine = signers(info)
        val theirs = signers(installed)
        return ApkInfo(
            path = path,
            label = runCatching { app.loadLabel(pm).toString() }.getOrDefault(info.packageName),
            pkg = info.packageName,
            versionName = info.versionName,
            versionCode = info.longVersionCode,
            installedVersionName = installed?.versionName,
            installedVersionCode = installed?.longVersionCode,
            sameSigner = if (installed == null || mine.isNullOrEmpty() || theirs.isNullOrEmpty()) null else mine == theirs,
            bytes = bytes,
            obb = emptyList(),
            hasSaves = false,
        )
    }

    /** The APK's own icon at [px], or null. */
    fun icon(path: String, px: Int): Bitmap? = archive(path)?.applicationInfo?.let { app ->
        runCatching { app.loadIcon(pm).toBitmap(px, px) }.getOrNull()
    }
}
