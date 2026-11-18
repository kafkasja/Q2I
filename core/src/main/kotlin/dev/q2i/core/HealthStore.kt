package dev.q2i.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

// ---- optimizations.json ----

@Serializable
enum class OptId {
    @SerialName("auto_sleep") AUTO_SLEEP,
    @SerialName("proximity_warning") PROXIMITY_WARNING,
    @SerialName("sleep_background") SLEEP_BACKGROUND,
    @SerialName("auto_update_apps") AUTO_UPDATE_APPS,
    @SerialName("clear_caches") CLEAR_CACHES,
    @SerialName("clean_files") CLEAN_FILES,
    @SerialName("clean_leftovers") CLEAN_LEFTOVERS,
    @SerialName("perf_profile") PERF_PROFILE,
    @SerialName("doze_allowlist_ocms") DOZE_ALLOWLIST_OCMS,
    @SerialName("pause_os_updates") PAUSE_OS_UPDATES,
}

/** `applied` = in effect (for a guided change: started, not verified yet); `done` = finished or verified. */
@Serializable
enum class RecordStatus { @SerialName("applied") APPLIED, @SerialName("reverted") REVERTED, @SerialName("done") DONE }

@Serializable
data class UidTotals(val cpuMs: Long, val awakeMs: Long, val jobRuns: Int, val autoUpdateRuns: Int = 0)

/** Cumulative batterystats counters at one moment (no reset needed to compare later). */
@Serializable
data class CheckinTotals(
    val batteryRealtimeMs: Long,
    val dischargeMah: Int,
    val deepDozeMah: Int,
    val deepIdleMs: Long,
    val uids: Map<Int, UidTotals> = emptyMap(),
)

@Serializable
data class Baseline(
    val idlePctPerHour: Double? = null,
    val idleHours: Double = 0.0,
    val checkin: CheckinTotals? = null,
    /** Non-cached Meta processes and free memory at apply time. */
    val metaActive: Int? = null,
    val memAvailableBytes: Long? = null,
)

@Serializable
data class OptimizationRecord(
    val id: OptId,
    val status: RecordStatus,
    /** ISO-8601 instant. */
    val appliedAt: String,
    val revertedAt: String? = null,
    /** SLEEP_BACKGROUND: packages Q2I put to sleep for this; DOZE: the package; CLEAN_LEFTOVERS: deleted folders. */
    val packages: List<String> = emptyList(),
    /** AUTO_SLEEP: "14400000". */
    val settingBefore: String? = null,
    /** AUTO_SLEEP: verified new value. */
    val settingAfter: String? = null,
    /** Cleanups. */
    val freedBytes: Long? = null,
    val before: Baseline? = null,
    /** SLEEP_BACKGROUND: the user's own choice for a package before Q2I slept it; undo puts it back. */
    val overridesBefore: Map<String, Override> = emptyMap(),
)

@Serializable
data class OptimizationsFile(val schema: Int = 1, val records: List<OptimizationRecord> = emptyList()) {
    /** Latest record per id (records are append-only history). */
    fun current(id: OptId): OptimizationRecord? = records.lastOrNull { it.id == id }
}

/**
 * optimizations.json, perf.json and battery.csv next to StateStore's files, with the same atomic write.
 * An unreadable JSON file counts as empty and is kept as `<name>.bad`, so restore information is never lost silently.
 * Like StateStore, every JSON write is copied to [mirrorDir] (read by the PC scripts, never read back).
 */
class HealthStore(val dir: File, private val mirrorDir: File? = null) {
    private val optimizationsFile = File(dir, "optimizations.json")
    private val perfFile = File(dir, "perf.json")
    val samples = SampleLog(File(dir, "battery.csv"))

    /** Records with an unknown id (from a newer Q2I) or a broken shape are skipped; the rest is kept. */
    @Synchronized
    fun readOptimizations(): OptimizationsFile = read(optimizationsFile, JsonObject.serializer())?.let { obj ->
        val records = (obj["records"] as? JsonArray).orEmpty().mapNotNull {
            runCatching { Json.decodeFromJsonElement(OptimizationRecord.serializer(), it) }.getOrNull()
        }
        OptimizationsFile(schema = obj["schema"]?.jsonPrimitive?.intOrNull ?: 1, records = records)
    } ?: OptimizationsFile()

    @Synchronized
    fun updateOptimizations(change: (OptimizationsFile) -> OptimizationsFile): OptimizationsFile =
        change(readOptimizations()).also { write(optimizationsFile, Json.encodeToString(OptimizationsFile.serializer(), it)) }

    /** Appends one record to the history. */
    fun append(record: OptimizationRecord): OptimizationRecord =
        record.also { r -> updateOptimizations { it.copy(records = it.records + r) } }

    @Synchronized
    fun readPerf(): PerfFile = read(perfFile, PerfFile.serializer()) ?: PerfFile()

    @Synchronized
    fun updatePerf(change: (PerfFile) -> PerfFile): PerfFile =
        change(readPerf()).also { write(perfFile, Json.encodeToString(PerfFile.serializer(), it)) }

    private fun <T> read(file: File, serializer: KSerializer<T>): T? {
        if (!file.isFile) return null
        val parsed = runCatching { Json.decodeFromString(serializer, file.readText()) }
        if (parsed.isSuccess) return parsed.getOrNull()
        val bad = File(dir, file.name + ".bad")
        bad.delete()
        if (!file.renameTo(bad)) {
            file.copyTo(bad, overwrite = true)
            file.delete()
        }
        return null
    }

    /** Why the last copy to the PC-readable mirror failed, or null. */
    @Volatile
    var lastMirrorError: String? = null
        private set

    private fun write(file: File, text: String) {
        writeAtomically(dir, file, text)
        val m = mirrorDir ?: return
        lastMirrorError = runCatching { writeAtomically(m, File(m, file.name), text) }
            .exceptionOrNull()?.let { "Could not copy ${file.name} for PC scripts: ${it.message}" }
    }
}
