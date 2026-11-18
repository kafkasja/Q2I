package dev.q2i.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** How a game session ended, in the user's terms. */
@Serializable
enum class CloseReason {
    @SerialName("quit") QUIT,
    @SerialName("low_memory") LOW_MEMORY,
    @SerialName("crashed") CRASHED,
    @SerialName("not_responding") NOT_RESPONDING,
    @SerialName("closed_by_system") CLOSED_BY_SYSTEM,
    @SerialName("updated") UPDATED,
    /** No exit record: the game is still in memory in the background (normal after leaving it). */
    @SerialName("still_open") STILL_OPEN,
    @SerialName("unknown") UNKNOWN,
}

/** One process exit (ApplicationExitInfo, or a `dumpsys activity exit-info` block). */
data class ExitRecord(
    val epochMs: Long,
    val pid: Int,
    val process: String,
    val reason: Int,
    val subReason: Int,
    val status: Int,
    val description: String?,
    /** RunningAppProcessInfo importance when it died: 100 = in front, 400 = cached in the background. */
    val importance: Int? = null,
)

object ExitReasons {
    // android.app.ApplicationExitInfo.REASON_*
    const val EXIT_SELF = 1
    const val SIGNALED = 2
    const val LOW_MEMORY = 3
    const val CRASH = 4
    const val CRASH_NATIVE = 5
    const val ANR = 6
    const val INITIALIZATION_FAILURE = 7
    const val PERMISSION_CHANGE = 8
    const val EXCESSIVE_RESOURCE_USAGE = 9
    const val USER_REQUESTED = 10
    const val USER_STOPPED = 11
    const val DEPENDENCY_DIED = 12
    const val OTHER = 13
    const val FREEZER = 14
    const val PACKAGE_STATE_CHANGE = 15
    const val PACKAGE_UPDATED = 16

    /** Importance at or above this: the process was in the background (cached) when it died. */
    private const val BACKGROUND_IMPORTANCE = 300

    fun classify(r: ExitRecord): CloseReason = when (r.reason) {
        EXIT_SELF, USER_REQUESTED, USER_STOPPED -> CloseReason.QUIT
        // A game killed for memory after you left it (cached) is housekeeping; in front it is the crash users see.
        LOW_MEMORY -> if ((r.importance ?: 100) < BACKGROUND_IMPORTANCE) CloseReason.LOW_MEMORY else CloseReason.CLOSED_BY_SYSTEM
        CRASH, CRASH_NATIVE, INITIALIZATION_FAILURE -> CloseReason.CRASHED
        ANR -> CloseReason.NOT_RESPONDING
        PACKAGE_UPDATED, PACKAGE_STATE_CHANGE -> CloseReason.UPDATED
        // SIGNALED with SIGKILL is how Horizon closes an app from the menu; a crash signal (SIGSEGV 11, SIGABRT 6) is a crash.
        SIGNALED -> if (r.status == 6 || r.status == 11 || r.status == 7 || r.status == 4) CloseReason.CRASHED else CloseReason.QUIT
        OTHER, EXCESSIVE_RESOURCE_USAGE, FREEZER, DEPENDENCY_DIED, PERMISSION_CHANGE -> CloseReason.CLOSED_BY_SYSTEM
        else -> CloseReason.UNKNOWN
    }

    /**
     * The exit of the game's main process during the session ([fromMs] .. [toMs] + a grace for a late record).
     * Processes other than the main one (":service" etc.) only count when the main one has no record.
     */
    fun forSession(records: List<ExitRecord>, pkg: String, fromMs: Long, toMs: Long, graceMs: Long = 60_000): ExitRecord? {
        val inWindow = records.filter { it.epochMs in fromMs..(toMs + graceMs) }
        return inWindow.filter { it.process == pkg }.maxByOrNull { it.epochMs } ?: inWindow.maxByOrNull { it.epochMs }
    }

    private val tsLine = Regex("""timestamp=(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d\.\d{3}) pid=(\d+)""")
    private val procLine = Regex("""process=(\S+) reason=(\d+) \(.*?\) subreason=(\d+) \(.*?\) status=(-?\d+)""")
    private val descLine = Regex("""importance=(\d+) .*description=(.*?) state=""")
    private val tsFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")

    /** `dumpsys activity exit-info <pkg>`. Timestamps are local time ([zone]). */
    fun parseDump(stdout: String, zone: ZoneId): List<ExitRecord> {
        val out = mutableListOf<ExitRecord>()
        var ts: Long? = null
        var pid = 0
        var proc: MatchResult? = null
        fun flush(importance: Int?, desc: String?) {
            val t = ts ?: return
            val p = proc ?: return
            out += ExitRecord(
                t, pid, p.groupValues[1], p.groupValues[2].toIntOrNull() ?: 0, p.groupValues[3].toIntOrNull() ?: 0,
                p.groupValues[4].toIntOrNull() ?: 0, desc?.takeIf { it != "null" }, importance,
            )
            ts = null
            proc = null
        }
        for (raw in stdout.lineSequence()) {
            val line = raw.trimEnd('\r')
            tsLine.find(line)?.let { m ->
                ts = runCatching { LocalDateTime.parse(m.groupValues[1], tsFormat).atZone(zone).toInstant().toEpochMilli() }.getOrNull()
                pid = m.groupValues[2].toIntOrNull() ?: 0
                proc = null
                return@let
            }
            procLine.find(line)?.let { proc = it }
            descLine.find(line)?.let { flush(it.groupValues[1].toIntOrNull(), it.groupValues[2]) }
        }
        return out
    }
}

/** VrApi's once-a-second performance line, reduced on the headset to "MM-dd HH:mm:ss.SSS pid fps target stale temp". */
data class FrameLine(val epochMs: Long, val pid: Int, val fps: Int, val target: Int, val stale: Int, val tempC: Double?)

@Serializable
data class FrameSummary(
    val seconds: Int,
    val avgFps: Double,
    val targetFps: Int,
    /** Seconds under 90 % of the target rate. */
    val slowSeconds: Int,
    val staleFrames: Int,
    val maxTempC: Double? = null,
)

object VrApiLog {
    /**
     * The reducing sed applied on the headset. VrApi lines look like
     * `11-18 14:03:43.000  3661  5216 I VrApi   : FPS=91/90,Prd=21ms,…,Stale=0,…,Temp=33.5C/0.0C,…`.
     */
    const val SED = """sed -E 's/^([0-9-]+ [0-9:.]+) +([0-9]+) .*FPS=([0-9]+)\/([0-9]+),.*,Stale=([0-9]+),.*,Temp=([0-9.]+)C.*$/\1 \2 \3 \4 \5 \6/'"""

    private val since = Regex("""^\d\d-\d\d \d\d:\d\d:\d\d\.\d{3}$""")
    private val sinceFormat = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS")

    /** `logcat -d -s VrApi -t '<since>'`, reduced. [epochMs] is formatted in [zone]; nothing else reaches the line. */
    fun command(epochMs: Long, zone: ZoneId): String {
        val t = sinceFormat.format(java.time.Instant.ofEpochMilli(epochMs).atZone(zone))
        require(since.matches(t))
        return "logcat -d -s VrApi -t '$t' | $SED"
    }

    private val reduced = Regex("""^(\d\d)-(\d\d) (\d\d):(\d\d):(\d\d)\.(\d{3}) (\d+) (\d+) (\d+) (\d+) ([\d.]+)$""")

    /** Parses reduced lines (and ignores anything else, such as logcat's "beginning of" banners). [year] of the session. */
    fun parse(stdout: String, year: Int, zone: ZoneId): List<FrameLine> = stdout.lineSequence().mapNotNull { raw ->
        val m = reduced.find(raw.trim()) ?: return@mapNotNull null
        val g = m.groupValues
        val t = runCatching {
            LocalDateTime.of(year, g[1].toInt(), g[2].toInt(), g[3].toInt(), g[4].toInt(), g[5].toInt(), g[6].toInt() * 1_000_000)
                .atZone(zone).toInstant().toEpochMilli()
        }.getOrNull() ?: return@mapNotNull null
        FrameLine(t, g[7].toInt(), g[8].toInt(), g[9].toInt(), g[10].toInt(), g[11].toDoubleOrNull()?.takeIf { it > 0 })
    }.toList()

    /**
     * Summary over [fromMs, toMs] for the app that rendered most of that time (Horizon Home logs the same line while
     * it is in front, so the most frequent pid is the game). Null under 10 lines.
     */
    fun summarize(lines: List<FrameLine>, fromMs: Long, toMs: Long): FrameSummary? {
        val inWindow = lines.filter { it.epochMs in fromMs..toMs }.distinctBy { it.epochMs to it.pid }
        val pid = inWindow.groupingBy { it.pid }.eachCount().maxByOrNull { it.value }?.key ?: return null
        val game = inWindow.filter { it.pid == pid }
        if (game.size < 10) return null
        val target = game.groupingBy { it.target }.eachCount().maxByOrNull { it.value }?.key ?: return null
        return FrameSummary(
            seconds = game.size,
            avgFps = game.map { it.fps }.average(),
            targetFps = target,
            slowSeconds = game.count { it.fps < target * 0.9 },
            staleFrames = game.sumOf { it.stale },
            maxTempC = game.mapNotNull { it.tempC }.maxOrNull(),
        )
    }
}

@Serializable
data class SessionReport(
    val pkg: String,
    /** ISO-8601 instants. */
    val startedAt: String,
    val endedAt: String,
    val durationS: Long,
    val close: CloseReason,
    /** The system's own words for the exit (e.g. "too many empty"), when it gave any. */
    val exitDetail: String? = null,
    /** Highest Android thermal status seen while playing (0 = none … 6 = shutdown), null when unknown. */
    val maxThermalStatus: Int? = null,
    val frames: FrameSummary? = null,
    /** Clean launch was on for this start. */
    val cleanLaunch: Boolean? = null,
) {
    /** Suggest "always clean launch" after a low-memory close when it wasn't on. */
    val suggestCleanLaunch: Boolean get() = close == CloseReason.LOW_MEMORY && cleanLaunch != true

    val problem: Boolean get() = close == CloseReason.LOW_MEMORY || close == CloseReason.CRASHED || close == CloseReason.NOT_RESPONDING

    fun summary(): String = buildString {
        append(closeText(close))
        frames?.let { f ->
            append(". ").append(Math.round(f.avgFps)).append(" fps on average (target ").append(f.targetFps).append(")")
            if (f.slowSeconds > 0) append(", below target for ").append(if (f.slowSeconds < 60) "${f.slowSeconds} s" else StandbyAnalyzer.hoursText(f.slowSeconds.toLong()))
            if (f.staleFrames > 0) append(", ").append(f.staleFrames).append(" dropped frames")
        }
        maxThermalStatus?.takeIf { it >= 2 }?.let { append(". It got hot enough to slow down") }
    }

    companion object {
        fun closeText(c: CloseReason) = when (c) {
            CloseReason.QUIT -> "Closed normally"
            CloseReason.LOW_MEMORY -> "Closed by the headset because memory ran out"
            CloseReason.CRASHED -> "The game crashed"
            CloseReason.NOT_RESPONDING -> "The game stopped responding and was closed"
            CloseReason.CLOSED_BY_SYSTEM -> "Closed by the headset in the background"
            CloseReason.UPDATED -> "Closed for an app update"
            CloseReason.STILL_OPEN -> "Left running in the background"
            CloseReason.UNKNOWN -> "Ended"
        }
    }
}

@Serializable
data class SessionReportsFile(val schema: Int = 1, val reports: List<SessionReport> = emptyList())

/** session-reports.json: the newest [keep] reports. Not restore information, so not mirrored for the PC scripts. */
class SessionReportStore(dir: File, private val keep: Int = 200) {
    private val dirFile = dir
    private val file = File(dir, "session-reports.json")

    @Synchronized
    fun read(): List<SessionReport> {
        if (!file.isFile) return emptyList()
        val obj = runCatching { Json.decodeFromString(JsonObject.serializer(), file.readText()) }.getOrNull() ?: return emptyList()
        return (obj["reports"] as? JsonArray).orEmpty().mapNotNull { runCatching { Json.decodeFromJsonElement(SessionReport.serializer(), it) }.getOrNull() }
    }

    @Synchronized
    fun append(r: SessionReport) {
        val all = (read() + r).takeLast(keep)
        writeAtomically(dirFile, file, Json.encodeToString(SessionReportsFile.serializer(), SessionReportsFile(reports = all)))
    }

    fun forPackage(pkg: String, n: Int = 5): List<SessionReport> = read().filter { it.pkg == pkg }.takeLast(n).reversed()
}
