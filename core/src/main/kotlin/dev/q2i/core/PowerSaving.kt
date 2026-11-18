package dev.q2i.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.time.Clock

/**
 * Where Q2I looks for "games are capped at 45 fps". This is the ONE place to change when Meta renames its flag or
 * moves it: the dump command, the flag names in it, and Android's own battery saver as the secondary check.
 *
 * Verified on v210: Meta's Power Saving mode (Settings > Power > Power Saving) does not touch Android's
 * `low_power`; it shows only in the VR runtime's dump, in the "PerformanceMgr" section, as
 * `{ ..., batterySaverModeEnabled 1, dynamicBatterySaverModeEnabled0 }`. No shell command switches it off.
 */
object PowerSavingSources {
    /**
     * Read through the bridge. Plain grep (no -m1: an early-closing pipe makes dumpsys print "Broken pipe" errors);
     * dumpsys's own stderr is discarded so only the matching lines come back.
     */
    const val META_COMMAND = "dumpsys DumpsysProxy VrRuntime 2>/dev/null | grep -E 'batterySaverModeEnabled|RefreshRate'"

    /** Flag names for Meta's Power Saving mode, tried in order (the first one found counts). */
    val META_FLAGS = listOf("batterySaverModeEnabled")

    /** Meta's "dynamic" (automatic) power saving, shown as a detail only. */
    val META_DYNAMIC_FLAGS = listOf("dynamicBatterySaverModeEnabled")

    /** Android's battery saver: secondary check. Q2I can switch this one off. */
    const val ANDROID_SETTING = "low_power"
    const val ANDROID_READ = "settings get global $ANDROID_SETTING"
    const val ANDROID_OFF = "cmd power set-mode 0"
    const val ANDROID_ON = "cmd power set-mode 1"
}

/** What Q2I found. null fields: couldn't check (for Meta's mode: no bridge). */
data class PowerSavingStatus(
    val meta: Boolean?,
    val metaDynamic: Boolean? = null,
    val android: Boolean?,
    val displayHz: Int? = null,
    val targetHz: Int? = null,
) {
    /** Games are limited to 45 fps (Meta's mode) or the headset runs Android's battery saver. */
    val capped: Boolean get() = meta == true || android == true

    /** Meta's mode couldn't be read (no connection): Q2I says so rather than guessing. */
    val metaUnknown: Boolean get() = meta == null
}

object PowerSavingParser {
    private fun flag(text: String, names: List<String>): Boolean? {
        for (name in names) {
            // Not preceded by a letter, so "batterySaverModeEnabled" never matches inside "dynamicBatterySaverModeEnabled".
            val m = Regex("""(?<![A-Za-z])${Regex.escape(name)}\s*[:=]?\s*([01]|true|false)\b""").find(text) ?: continue
            return m.groupValues[1] == "1" || m.groupValues[1] == "true"
        }
        return null
    }

    private fun hz(text: String, name: String): Int? =
        Regex("""(?<![A-Za-z])${Regex.escape(name)}\s*:\s*(\d{2,3})""").find(text)?.groupValues?.get(1)?.toIntOrNull()

    /** Output of [PowerSavingSources.META_COMMAND] → Meta's flags and refresh rates. */
    fun meta(text: String): Triple<Boolean?, Boolean?, Pair<Int?, Int?>> = Triple(
        flag(text, PowerSavingSources.META_FLAGS),
        flag(text, PowerSavingSources.META_DYNAMIC_FLAGS),
        hz(text, "DisplayRefreshRate") to hz(text, "TargetRefreshRate"),
    )

    /** `settings get global low_power` → on/off; null for anything else. */
    fun android(text: String): Boolean? = when (text.trim().lineSequence().firstOrNull()?.trim()) {
        "1" -> true
        "0", "null" -> false
        else -> null
    }
}

/** Android's battery saver as the app sees it (PowerManager / Settings.Global) and the app-side switch. */
interface AndroidSaverIo {
    fun isOn(): Boolean?

    /** Writes `low_power` with Q2I's WRITE_SECURE_SETTINGS; false when not allowed. */
    fun put(on: Boolean): Boolean
}

data class SaverResult(val ok: Boolean, val message: String)

/**
 * Detects the 45 fps cap and switches Android's battery saver off and on again (with a journal in power.json, so
 * Undo and Restore everything put it back). Meta's own Power Saving mode can only be changed in Meta's settings.
 */
class PowerSaving(
    private val shell: Shell?,
    private val store: PowerGuardStore,
    private val io: AndroidSaverIo,
    private val log: ActionLog?,
    private val clock: Clock,
    private val verifyDelayMs: Long = 300,
) {
    /** One bridge command (when [bridgeUp]) plus app reads. Never throws (except cancellation). */
    suspend fun check(bridgeUp: Boolean): PowerSavingStatus {
        var meta: Boolean? = null
        var dynamic: Boolean? = null
        var hz: Pair<Int?, Int?> = null to null
        if (bridgeUp && shell != null) {
            val r = runSafe(PowerSavingSources.META_COMMAND)
            if (r != null && r.stdout.isNotBlank()) {
                val (m, d, h) = PowerSavingParser.meta(r.stdout)
                meta = m
                dynamic = d
                hz = h
            }
        }
        val android = io.isOn()
        // The user (or the system) switched it back on after Q2I switched it off: nothing left to undo.
        if (android == true && store.read().saver != null) store.update { it.copy(saver = null) }
        return PowerSavingStatus(meta, dynamic, android, hz.first, hz.second)
    }

    /** Switches Android's battery saver off. The journal is written first. */
    suspend fun turnOffAndroid(): SaverResult {
        if (io.isOn() == false) return SaverResult(true, "Android's battery saver is already off")
        store.update { it.copy(saver = SaverJournal(clock.instant().toString())) }
        val done = set(false)
        if (!done) {
            if (io.isOn() != false) store.update { it.copy(saver = null) }
            logInfo(log, clock.instant().toString(), "Couldn't switch Android's battery saver off", false)
            return SaverResult(false, "Q2I couldn't switch battery saver off. Switch it off in Meta's settings > Power.")
        }
        logInfo(log, clock.instant().toString(), "Switched Android's battery saver off (games were limited to 45 fps)", true)
        return SaverResult(true, "Battery saver is off. Games can run at full frame rate again.")
    }

    /** Undo: switches it back on, only if Q2I switched it off. */
    suspend fun undo(by: String = "Undo"): SaverResult {
        store.read().saver ?: return SaverResult(true, "Nothing to undo")
        if (io.isOn() == true) {
            store.update { it.copy(saver = null) }
            return SaverResult(true, "Battery saver is already on")
        }
        val done = set(true)
        if (done) store.update { it.copy(saver = null) }
        logInfo(log, clock.instant().toString(), "$by: switched Android's battery saver back on", done)
        return if (done) SaverResult(true, "Battery saver is back on") else SaverResult(false, "Q2I couldn't switch battery saver back on")
    }

    /** Bridge command first (the system's own switch), the app's settings permission as fallback; then verified. */
    private suspend fun set(on: Boolean): Boolean {
        val cmd = if (on) PowerSavingSources.ANDROID_ON else PowerSavingSources.ANDROID_OFF
        if (shell != null && runSafe(cmd)?.ok == true && settles(on)) return true
        val put = runCatching { io.put(on) }.getOrDefault(false)
        return put && settles(on)
    }

    private suspend fun settles(on: Boolean): Boolean {
        repeat(4) { i ->
            if (io.isOn() == on) return true
            if (i < 3) delay(verifyDelayMs)
        }
        return false
    }

    private suspend fun runSafe(cmd: String): ShellResult? = try {
        shell?.run(cmd)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }
}
