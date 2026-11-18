package dev.q2i.core

/**
 * Read-only diagnostics commands. Fixed strings: no user or device value is ever interpolated.
 *
 * Batterystats is read with `-c` only. Never use the `--checkin` variant: it deletes the saved history window
 * on the headset. `--reset` is never used either. A unit test guards both.
 */
enum class DiagCommand(val cmd: String, val timeoutMs: Long, val appAllowed: Boolean) {
    BATTERYSTATS("dumpsys batterystats -c | grep -E '^9,[0-9]+,[il],'", 60_000, true),
    THERMAL("dumpsys thermalservice", 15_000, true),
    VRPOWER("dumpsys vrpowermanager", 15_000, true),
    LRU("dumpsys activity lru", 15_000, true),
    CONTROLLERS("dumpsys OVRRemoteService", 15_000, true),
    DISKSTATS("dumpsys diskstats", 15_000, true),
    IDLE_WHITELIST("dumpsys deviceidle whitelist", 15_000, true),
    RC_PROPS("content call --uri content://com.oculus.rc --method GET_PROPERTY", 15_000, false),
    ANDROID_FOLDERS("du -sk /sdcard/Android/data/* /sdcard/Android/obb/*", 120_000, false),
    /** StaEventList lines only (connect/disconnect history); the full dump is about 9000 lines. */
    WIFI_EVENTS("dumpsys wifi | grep -E '^[0-9]{2}-[0-9]{2} [0-9:.]+ [A-Z][A-Z0-9_]+ '", 20_000, true),
}

/** Where a value came from, shown in the UI as a small caption. */
enum class SourceKind { APP, APP_DUMP, BRIDGE }

data class DiagOutput(val stdout: String, val source: SourceKind)

/** Runs one [DiagCommand]; returns null when no source could provide it. Implemented in the app. */
fun interface DiagnosticsReader {
    suspend fun read(cmd: DiagCommand): DiagOutput?
}

/** Battery facts available without a shell (BatteryManager + sticky ACTION_BATTERY_CHANGED). */
data class BatteryNow(
    val levelPct: Int,
    val plugged: Boolean,
    val charging: Boolean,
    /** µA, sign convention unknown on Quest while discharging: always use abs(). Null when the read returned 0. */
    val currentUa: Long?,
    /** µAh remaining. Null when the read returned 0 (transient binder failure). */
    val chargeCounterUah: Long?,
    val voltageMv: Int?,
    val tempDeciC: Int?,
    val cycleCount: Int?,
    /** BatteryManager.BATTERY_HEALTH_* (2 = good). */
    val health: Int?,
)

data class BatteryHealth(val cycleCount: Int?, val learnedMah: Int?, val designMah: Int?) {
    /** learned / design in percent, or null when either is unknown. */
    val healthPct: Int?
        get() = if (learnedMah != null && designMah != null && designMah > 0) (learnedMah * 100) / designMah else null
}

enum class SensorKind { CPU, GPU, BATTERY, SKIN, OTHER }

data class ThermalReading(val name: String, val kind: SensorKind, val celsius: Double, val status: Int)

/** [status] is Android's thermal status (0 = none … 6 = shutdown), or -1 when the output had no status line. */
data class ThermalSnapshot(val status: Int, val readings: List<ThermalReading>) {
    fun max(kind: SensorKind): Double? = readings.filter { it.kind == kind }.maxOfOrNull { it.celsius }

    /** Front panel ("vrapi-front-panel") is the closest to what the user feels. */
    val frontPanel: Double? get() = readings.firstOrNull { it.name == "vrapi-front-panel" }?.celsius
}

data class VrPowerEvent(val clock: String, val secondsAgo: Double, val text: String)

data class VrPower(
    val autoSleepMs: Long?,
    val autoSleepDisabled: Boolean?,
    /** "DISABLED" normally; anything else means a tool simulates the proximity sensor. */
    val virtualProximity: String?,
    /** HEADSET_MOUNTED, HEADSET_UNMOUNTED, … */
    val state: String?,
    val events: List<VrPowerEvent>,
)

data class RcProps(val disableAutosleep: Boolean?, val setProximityClose: Boolean?)

data class LruEntry(val adj: String, val procState: String, val pid: Int, val process: String) {
    val cached: Boolean get() = adj.startsWith("cch")
    val pkg: String get() = Parsers.processPackage(process)
}

data class MetaProcessCount(val active: Int, val cached: Int)

data class ControllerBattery(val side: String, val model: String, val pct: Int, val status: String)

enum class MemoryPressure { OK, GETTING_LOW, LOW }

data class MemoryNow(val totalBytes: Long, val availableBytes: Long, val lowMemory: Boolean) {
    val pressure: MemoryPressure
        get() = when {
            lowMemory || availableBytes < 700_000_000L -> MemoryPressure.LOW
            availableBytes < 1_500_000_000L -> MemoryPressure.GETTING_LOW
            else -> MemoryPressure.OK
        }
}

/** `dumpsys diskstats` summary plus the per-package cache sizes. Sizes in bytes. */
data class DiskStats(
    val appBytes: Long,
    val appDataBytes: Long,
    val appCacheBytes: Long,
    val photosBytes: Long,
    val videosBytes: Long,
    val otherBytes: Long,
    val dataFreeBytes: Long?,
    val dataTotalBytes: Long?,
    val cacheByPackage: Map<String, Long>,
)

enum class AndroidRoot(val dir: String) { DATA("data"), OBB("obb") }

data class FolderSize(val root: AndroidRoot, val pkg: String, val bytes: Long)

/** Stock reference for the overview metric: `dumpsys activity lru`, 33 min uptime, Horizon OS v210. */
const val STOCK_ACTIVE_META_PROCESSES = 26

/** Quest 2 battery design capacity (spec, not reported by the OS). Only for Build.DEVICE == "hollywood". */
const val QUEST2_DESIGN_MAH = 3640
