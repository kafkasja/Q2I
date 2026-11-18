package dev.q2i.data

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import androidx.core.graphics.scale
import dev.q2i.core.Commands
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Where a cover came from. ICON = no artwork: the card shows the app icon on a tile. */
enum class CoverKind { CUSTOM, BANNER, SPLASH, ICON }

data class Cover(val image: ImageBitmap?, val kind: CoverKind)

/**
 * Library cover art. Meta's Store art is not readable by apps, so the order is: a cover the user picked, the app's
 * `android:banner`, the OS loading splash in the APK (`assets/vr_splash.png`), else the icon. Decoded once per app
 * version: kept in memory (16 MB) and as WEBP in cacheDir/covers. Never uses the network.
 */
object Covers {
    const val WIDTH_PX = 480
    const val HEIGHT_PX = 270
    private const val MAX_DECODE_WIDTH = 960
    private const val MAX_SPLASH_BYTES = 8L * 1024 * 1024
    private const val MAX_BYTES = 16 * 1024 * 1024
    private const val SPLASH_ENTRY = "assets/vr_splash.png"

    private val memory = object : LruCache<String, Cover>(MAX_BYTES) {
        override fun sizeOf(key: String, value: Cover) = value.image?.let { it.width * it.height * 4 } ?: 1
    }

    private fun key(pkg: String, updatedAtMs: Long) = "$pkg@$updatedAtMs"

    /** The cover if already decoded, without blocking. */
    fun cached(pkg: String, updatedAtMs: Long): Cover? = memory.get(key(pkg, updatedAtMs))

    /** Off the main thread. Never throws: any failure falls through to the next source, finally ICON (image = null). */
    suspend fun load(context: Context, pkg: String, updatedAtMs: Long): Cover {
        val k = key(pkg, updatedAtMs)
        memory.get(k)?.let { return it }
        val cover = withContext(Dispatchers.IO) { runCatching { read(context, pkg, updatedAtMs) }.getOrElse {
            Log.w("Q2I", "Cover for $pkg unavailable", it)
            Cover(null, CoverKind.ICON)
        } }
        memory.put(k, cover)
        return cover
    }

    private fun read(context: Context, pkg: String, updatedAtMs: Long): Cover {
        if (!Commands.isValidPackage(pkg)) return Cover(null, CoverKind.ICON)
        customFile(context, pkg).takeIf { it.isFile }?.let { f ->
            BitmapFactory.decodeFile(f.path)?.let { return Cover(it.asImageBitmap(), CoverKind.CUSTOM) }
        }
        val dir = File(context.cacheDir, "covers")
        val stem = "$pkg-$updatedAtMs"
        // Disk cache: <pkg>-<version>.<kind>.webp, or an empty <pkg>-<version>.icon marker.
        for (kind in listOf(CoverKind.BANNER, CoverKind.SPLASH)) {
            val f = File(dir, "$stem.${kind.name.lowercase()}.webp")
            if (f.isFile) BitmapFactory.decodeFile(f.path)?.let { return Cover(it.asImageBitmap(), kind) }
        }
        if (File(dir, "$stem.icon").isFile) return Cover(null, CoverKind.ICON)

        val pm = context.packageManager
        val app = pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
        val found: Pair<Bitmap, CoverKind>? = runCatching {
            if (app.banner == 0) null else pm.getApplicationBanner(app)?.let { d ->
                val w = d.intrinsicWidth.takeIf { it > 0 } ?: WIDTH_PX
                val h = d.intrinsicHeight.takeIf { it > 0 } ?: HEIGHT_PX
                val s = min(1.0, MAX_DECODE_WIDTH.toDouble() / w)
                d.toBitmap((w * s).roundToInt().coerceAtLeast(1), (h * s).roundToInt().coerceAtLeast(1)) to CoverKind.BANNER
            }
        }.onFailure { Log.w("Q2I", "Banner of $pkg unreadable", it) }.getOrNull()
            ?: runCatching { splash(app.sourceDir)?.let { it to CoverKind.SPLASH } }
                .onFailure { Log.w("Q2I", "Splash of $pkg unreadable", it) }.getOrNull()

        dir.mkdirs()
        dir.listFiles { f -> f.name.startsWith("$pkg-") }?.forEach { it.delete() }
        if (found == null) {
            runCatching { File(dir, "$stem.icon").createNewFile() }
            return Cover(null, CoverKind.ICON)
        }
        val (bitmap, kind) = found
        runCatching {
            File(dir, "$stem.${kind.name.lowercase()}.webp").outputStream().use { bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, 85, it) }
        }.onFailure { Log.w("Q2I", "Could not cache the cover of $pkg", it) }
        return Cover(bitmap.asImageBitmap(), kind)
    }

    /** `assets/vr_splash.png` from the APK, bounds first, decoded at most [MAX_DECODE_WIDTH] wide. */
    private fun splash(apk: String?): Bitmap? {
        apk ?: return null
        ZipFile(apk).use { zip ->
            val entry = zip.getEntry(SPLASH_ENTRY) ?: return null
            if (entry.size > MAX_SPLASH_BYTES) return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            zip.getInputStream(entry).use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= MAX_DECODE_WIDTH) sample *= 2
            if (bounds.outWidth / sample > MAX_DECODE_WIDTH) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            return zip.getInputStream(entry).use { BitmapFactory.decodeStream(it, null, opts) }
        }
    }

    private fun customFile(context: Context, pkg: String) = File(File(context.filesDir, "covers"), "$pkg.webp")

    /** Decodes [uri], scales it to fit 960 x 540 and saves it as [pkg]'s cover. Throws IOException with a plain message. */
    suspend fun saveCustom(context: Context, pkg: String, uri: Uri) = withContext(Dispatchers.IO) {
        if (!Commands.isValidPackage(pkg)) throw IOException("Not an app Q2I knows")
        val cr = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        (cr.openInputStream(uri) ?: throw IOException("The picture couldn't be opened")).use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("That file isn't a picture Q2I can read")
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= MAX_DECODE_WIDTH * 2) sample *= 2
        val decoded = (cr.openInputStream(uri) ?: throw IOException("The picture couldn't be opened"))
            .use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
            ?: throw IOException("That file isn't a picture Q2I can read")
        val s = min(1.0, min(MAX_DECODE_WIDTH.toDouble() / decoded.width, 540.0 / decoded.height))
        val scaled = if (s < 1.0) decoded.scale(max(1, (decoded.width * s).roundToInt()), max(1, (decoded.height * s).roundToInt())) else decoded
        val file = customFile(context, pkg)
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.outputStream().use { if (!scaled.compress(Bitmap.CompressFormat.WEBP_LOSSY, 90, it)) throw IOException("The picture couldn't be saved") }
        if (!tmp.renameTo(file)) {
            file.delete()
            if (!tmp.renameTo(file)) throw IOException("The picture couldn't be saved")
        }
        forget(pkg)
    }

    suspend fun deleteCustom(context: Context, pkg: String) = withContext(Dispatchers.IO) {
        if (Commands.isValidPackage(pkg)) customFile(context, pkg).delete()
        forget(pkg)
    }

    /** Drops [pkg]'s decoded covers from memory (package changed, custom cover changed). */
    fun forget(pkg: String) {
        memory.snapshot().keys.filter { it.startsWith("$pkg@") }.forEach(memory::remove)
    }

    /** [forget] plus the disk cache: the package was removed or updated. */
    fun forgetAll(context: Context, pkg: String) {
        forget(pkg)
        if (!Commands.isValidPackage(pkg)) return
        File(context.cacheDir, "covers").listFiles { f -> f.name.startsWith("$pkg-") }?.forEach { it.delete() }
    }
}
