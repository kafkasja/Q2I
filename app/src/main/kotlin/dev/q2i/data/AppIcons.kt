package dev.q2i.data

import android.content.Context
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Process-wide cache of app icons, decoded at the size they are shown. Without it every row that
 * scrolls back into view loads the app's APK resources again.
 */
object AppIcons {
    private const val MAX_BYTES = 8 * 1024 * 1024

    private val cache = object : LruCache<String, ImageBitmap>(MAX_BYTES) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
    }

    private fun key(pkg: String, sizePx: Int) = "$pkg@$sizePx"

    /** The icon if it is already decoded, without blocking. */
    fun cached(pkg: String, sizePx: Int): ImageBitmap? = cache.get(key(pkg, sizePx))

    /** Decodes [pkg]'s icon at [sizePx] off the main thread, or returns the cached one. Null if the app has none. */
    suspend fun load(context: Context, pkg: String, sizePx: Int): ImageBitmap? {
        val k = key(pkg, sizePx)
        cache.get(k)?.let { return it }
        val px = sizePx.coerceIn(16, 256)
        return withContext(Dispatchers.IO) {
            runCatching { context.packageManager.getApplicationIcon(pkg).toBitmap(px, px).asImageBitmap() }.getOrNull()
        }?.also { cache.put(k, it) }
    }

    /** Drops [pkg]'s icons, e.g. after an update. */
    fun forget(pkg: String) {
        cache.snapshot().keys.filter { it.startsWith("$pkg@") }.forEach(cache::remove)
    }
}
