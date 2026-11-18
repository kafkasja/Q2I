package dev.q2i.files

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ThumbnailUtils
import android.os.CancellationSignal
import android.util.LruCache
import android.util.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.q2i.core.FileEntry
import dev.q2i.core.FileKind
import dev.q2i.core.FilePaths
import dev.q2i.core.FileZone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/**
 * Thumbnails for shared-storage pictures, videos and APKs: memory LRU → disk cache → generate, at most four at a
 * time. A row that leaves the screen cancels its request (the caller's coroutine scope).
 */
class Thumbnails(private val context: Context, private val apks: ApkReader) {
    private val memory = object : LruCache<String, Bitmap>(MEMORY_BYTES) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val gate = Semaphore(4)
    private val writes = AtomicInteger()
    private val dir: File get() = File(context.cacheDir, "thumbs")

    private fun key(e: FileEntry): String =
        MessageDigest.getInstance("SHA-1").digest("${e.path}|${e.modifiedEpochS}|${e.bytes}".toByteArray())
            .joinToString("") { "%02x".format(it) }

    /** The cached thumbnail without any disk access, or null. */
    fun cached(e: FileEntry): ImageBitmap? = memory.get(key(e))?.asImageBitmap()

    suspend fun thumbnail(e: FileEntry): ImageBitmap? {
        if (e.isDir || e.isLink || FilePaths.zone(e.path) != FileZone.SHARED) return null
        if (e.kind != FileKind.IMAGE && e.kind != FileKind.VIDEO && e.kind != FileKind.APK) return null
        val k = key(e)
        memory.get(k)?.let { return it.asImageBitmap() }
        return gate.withPermit {
            withContext(Dispatchers.IO) {
                val disk = File(dir, "$k.jpg")
                val bmp = (if (disk.isFile) BitmapFactory.decodeFile(disk.path) else null) ?: generate(e)?.also { save(disk, it) }
                bmp?.also { memory.put(k, it) }?.asImageBitmap()
            }
        }
    }

    private suspend fun generate(e: FileEntry): Bitmap? {
        val file = File(e.path)
        val size = Size(SIZE_PX, SIZE_PX)
        return when (e.kind) {
            FileKind.APK -> apks.icon(e.path, SIZE_PX / 2)
            FileKind.IMAGE, FileKind.VIDEO -> suspendCancellableCoroutine { cont ->
                val signal = CancellationSignal()
                cont.invokeOnCancellation { signal.cancel() }
                val bmp = try {
                    if (e.kind == FileKind.IMAGE) ThumbnailUtils.createImageThumbnail(file, size, signal)
                    else ThumbnailUtils.createVideoThumbnail(file, size, signal)
                } catch (_: android.os.OperationCanceledException) {
                    null
                } catch (_: java.io.IOException) {
                    null
                }
                cont.resumeWith(Result.success(bmp))
            }
            else -> null
        }
    }

    private fun save(file: File, bmp: Bitmap) {
        runCatching {
            dir.mkdirs()
            val tmp = File(dir, file.name + ".tmp")
            FileOutputStream(tmp).use { bmp.compress(Bitmap.CompressFormat.JPEG, 80, it) }
            tmp.renameTo(file)
        }
        if (writes.incrementAndGet() % 50 == 0) trim()
    }

    /** Keeps the disk cache under 100 MB by dropping the oldest files down to 80 %. */
    private fun trim() {
        val files = dir.listFiles().orEmpty().sortedBy { it.lastModified() }
        var total = files.sumOf { it.length() }
        if (total <= DISK_BYTES) return
        for (f in files) {
            if (total <= DISK_BYTES * 8 / 10) break
            total -= f.length()
            f.delete()
        }
    }

    private companion object {
        const val SIZE_PX = 256
        const val MEMORY_BYTES = 32 * 1024 * 1024
        const val DISK_BYTES = 100L * 1024 * 1024
    }
}

/** Rethrows cancellation; for runCatching-style blocks in coroutines. */
internal inline fun <T> catchingNonCancel(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Result.failure(e)
}
