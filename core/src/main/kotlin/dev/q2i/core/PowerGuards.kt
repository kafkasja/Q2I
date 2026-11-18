package dev.q2i.core

import kotlinx.serialization.Serializable
import java.io.File

/**
 * power.json: the user's choices for the sleep guard and keep-awake, plus a journal of every headset change these
 * features make, written before the change. Restore everything (in Q2I and the PC scripts) reads the journals.
 */
@Serializable
data class PowerGuardConfig(
    /** Turn Wi-Fi off while the headset sleeps; back on when it wakes. */
    val wifiOff: Boolean = false,
    /** Turn Bluetooth off while the headset sleeps; back on when it wakes. */
    val bluetoothOff: Boolean = false,
    /** Power off after this many hours asleep; 0 = never. */
    val powerOffHours: Int = 0,
    /** Also power off while plugged in (off: a charging headset is left alone). */
    val powerOffWhenPlugged: Boolean = false,
    /** Keep the headset awake by itself when it is about to sleep during a download. */
    val autoKeepAwake: Boolean = false,
) {
    val sleepGuardOn: Boolean get() = wifiOff || bluetoothOff || powerOffHours > 0
}

/** Q2I keeps the headset awake (virtual proximity "close") since [since] (ISO); it ends by [until] at the latest. */
@Serializable
data class KeepAwakeJournal(val since: String, val until: String, val by: String = KeepAwakeBy.USER, val boot: Int = -1)

object KeepAwakeBy {
    const val USER = "user"
    const val AUTO = "auto"
}

/**
 * The headset went to sleep at [at] (ISO; [sleepId] = elapsed-realtime ms of the screen-off in boot [boot]). The
 * `...ByQ2i` flags are what Q2I switched off and must switch back on; they are written before the command runs.
 */
@Serializable
data class SleepJournal(
    val sleepId: Long,
    val at: String,
    val boot: Int = -1,
    val wifiOffByQ2i: Boolean = false,
    val bluetoothOffByQ2i: Boolean = false,
    /** Wireless debugging was on before Wi-Fi went off (Android switches it off with Wi-Fi). */
    val adbWifiWasOn: Boolean = false,
) {
    val pending: Boolean get() = wifiOffByQ2i || bluetoothOffByQ2i
}

/** Q2I switched Android's battery saver off at [turnedOffAt] (ISO). Undo switches it back on. */
@Serializable
data class SaverJournal(val turnedOffAt: String)

@Serializable
data class PowerGuardState(
    val schema: Int = 1,
    val config: PowerGuardConfig = PowerGuardConfig(),
    val keepAwake: KeepAwakeJournal? = null,
    val sleep: SleepJournal? = null,
    val saver: SaverJournal? = null,
)

/**
 * Reads and writes power.json (private, `.bak`, mirrored for the PC scripts). An unreadable file and backup read as
 * defaults: no options on, nothing to undo.
 */
class PowerGuardStore(val dir: File, private val mirrorDir: File? = null) {
    private val file = File(dir, FILE)

    @Synchronized
    fun read(): PowerGuardState = when (val s = readStored(file, PowerGuardState.serializer())) {
        is Stored.Good -> s.value
        else -> PowerGuardState()
    }

    @Synchronized
    fun update(change: (PowerGuardState) -> PowerGuardState): PowerGuardState {
        val before = read()
        val after = change(before)
        if (after != before) write(after)
        return after
    }

    private fun write(s: PowerGuardState) {
        val text = Json.encodeToString(PowerGuardState.serializer(), s)
        writeAtomically(dir, file, text)
        writeAtomically(dir, backupOf(file), text)
        mirrorDir?.let { m -> runCatching { writeAtomically(m, File(m, FILE), text) } }
    }

    companion object {
        const val FILE = "power.json"
    }
}

internal fun logInfo(log: ActionLog?, clockIso: String, detail: String, ok: Boolean, pkg: String? = null, by: LogBy = LogBy.user) {
    runCatching { log?.append(LogEntry(clockIso, LogKind.info, pkg, detail, by, ok)) }
}
