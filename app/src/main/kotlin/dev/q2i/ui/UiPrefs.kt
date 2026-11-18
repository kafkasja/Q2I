package dev.q2i.ui

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Panel-only preferences (not device state, so not in the state dir and not seen by the restore scripts):
 * whether the introduction was finished, and suggestions the user put off with "Not now".
 * Nothing touches the disk on the main thread: call [load] once from a coroutine; until then
 * [onboarded] is null and the UI shows nothing.
 */
class UiPrefs(private val context: Context) {
    @Volatile private var p: SharedPreferences? = null

    var onboarded by mutableStateOf<Boolean?>(null)
        private set

    private val dismissed = mutableStateMapOf<String, Long>()

    suspend fun load() {
        val (prefs, done, saved) = withContext(Dispatchers.IO) {
            val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            val saved = prefs.all.mapNotNull { (k, v) -> if (k.startsWith(DISMISS) && v is Long) k.removePrefix(DISMISS) to v else null }
            Triple(prefs, prefs.getBoolean(KEY_ONBOARDED, false), saved)
        }
        p = prefs
        dismissed.putAll(saved)
        onboarded = done
    }

    fun markOnboarded(done: Boolean) {
        onboarded = done
        p?.edit()?.putBoolean(KEY_ONBOARDED, done)?.apply()
    }

    /** True while a "Not now" for [id] is less than 30 days old. */
    fun isDismissed(id: String, nowMs: Long = System.currentTimeMillis()): Boolean =
        dismissed[id]?.let { nowMs - it < DISMISS_MS } == true

    fun dismiss(id: String, nowMs: Long = System.currentTimeMillis()) {
        dismissed[id] = nowMs
        p?.edit()?.putLong(DISMISS + id, nowMs)?.apply()
    }

    companion object {
        /** Folders pinned to the Files places (newline-joined canonical paths, at most [MAX_PINNED]). */
        const val KEY_PINNED = "files.pinned"
        const val MAX_PINNED = 8
        /** Newline: never part of a valid path (FilePaths.isValidName). */
        private const val PIN_SEPARATOR = "\n"

        /** Pinned Files folders; invalid paths are dropped. Call off the main thread. */
        fun readPinned(context: Context): List<String> =
            context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY_PINNED, null).orEmpty()
                .split(PIN_SEPARATOR).mapNotNull { dev.q2i.core.FilePaths.checked(it) }.distinct().take(MAX_PINNED)

        fun writePinned(context: Context, paths: List<String>) {
            context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
                .putString(KEY_PINNED, paths.take(MAX_PINNED).joinToString(PIN_SEPARATOR)).apply()
        }

        const val FILE = "q2i_ui"
        const val KEY_ONBOARDED = "onboarded"
        private const val DISMISS = "dismiss."
        private const val DISMISS_MS = 30L * 24 * 3600 * 1000
    }
}

val LocalUiPrefs = staticCompositionLocalOf<UiPrefs> { error("UiPrefs not provided") }
