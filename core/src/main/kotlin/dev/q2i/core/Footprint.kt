package dev.q2i.core

/*
 * Q2I's own footprint: the settings that make its background work lighter, the rules for keeping wireless debugging
 * on only while it is needed, and the parsers behind "what Q2I itself costs" (CPU time and other ADB clients).
 */

/** Shell mode return speed: how often the watcher reads app switches while a game is in front, and otherwise. */
enum class ShellSpeed(val key: String, val gameMs: Long, val idleMs: Long) {
    FAST("fast", 500, 2_000),
    BALANCED("balanced", 1_000, 3_000),
    SAVER("saver", 3_000, 5_000);

    companion object {
        val DEFAULT = BALANCED
        fun of(key: String?): ShellSpeed = entries.firstOrNull { it.key == key } ?: DEFAULT
    }
}

/** How often battery history is sampled. [OFF] also means no standby report (it is built from these samples). */
enum class HistoryInterval(val key: String, val minutes: Int?) {
    M15("15", 15),
    M30("30", 30),
    M60("60", 60),
    OFF("off", null);

    companion object {
        val DEFAULT = M15
        fun of(key: String?): HistoryInterval = entries.firstOrNull { it.key == key } ?: DEFAULT
    }
}

object SampleSchedule {
    /** The controller check alone needs the job only once an hour. */
    const val CONTROLLERS_ONLY_MINUTES = 60

    /** The periodic job's period in minutes, or null when nothing needs it (no job at all). */
    fun periodMinutes(history: HistoryInterval, controllerCheck: Boolean): Int? =
        history.minutes ?: if (controllerCheck) CONTROLLERS_ONLY_MINUTES else null
}

/** Wireless debugging: kept on all the time, or switched on by Q2I only while it needs the system connection. */
enum class WirelessMode(val key: String) {
    ALWAYS_ON("always"),
    WHEN_NEEDED("needed");

    companion object {
        val DEFAULT = WHEN_NEEDED
        fun of(key: String?): WirelessMode = entries.firstOrNull { it.key == key } ?: DEFAULT
    }
}

/** Who set wireless debugging to its current state, as far as Q2I knows. */
enum class WirelessOwner(val key: String) {
    /** Not Q2I (the user, a PC, or unknown): Q2I leaves it as it is. */
    NONE("none"),

    /** Q2I switched it on and nobody changed it since: Q2I may switch it off again when idle. */
    ON_BY_Q2I("on"),

    /** Q2I switched it off to save battery: Q2I may switch it back on when it needs the connection. */
    OFF_BY_Q2I("off");

    companion object {
        fun of(key: String?): WirelessOwner = entries.firstOrNull { it.key == key } ?: NONE
    }
}

/** [bootCount]: the boot in which [owner] was recorded (a restart resets the setting, so ownership ends). */
data class WirelessRecord(val owner: WirelessOwner = WirelessOwner.NONE, val bootCount: Int = -1)

sealed interface TurnOff {
    /** Not Q2I's to switch off (mode Always on, or someone else switched it on). */
    data object NotOurs : TurnOff

    /** Something is using the connection right now (open UI, game session, command, connect). */
    data object InUse : TurnOff

    /** Idle, but the grace period runs until [atMs] (same clock as the inputs). */
    data class Wait(val atMs: Long) : TurnOff

    data object Now : TurnOff
}

/**
 * "Only when needed" rules. Q2I switches wireless debugging off only when it switched it on itself, nothing uses the
 * connection, the last use is [GRACE_MS] ago, and no other ADB client (a PC) is connected. It switches it back on only
 * when it switched it off itself; a user or PC change always wins and ends Q2I's ownership.
 */
object WirelessPolicy {
    const val GRACE_MS = 2 * 60_000L

    /** Ownership after looking at the real setting: any change Q2I didn't make, or a restart, ends it. */
    fun reconcile(rec: WirelessRecord, settingOn: Boolean, bootCount: Int): WirelessRecord {
        val none = WirelessRecord()
        return when {
            rec.owner == WirelessOwner.NONE -> rec
            bootCount < 0 || rec.bootCount != bootCount -> none
            rec.owner == WirelessOwner.ON_BY_Q2I && !settingOn -> none
            rec.owner == WirelessOwner.OFF_BY_Q2I && settingOn -> none
            else -> rec
        }
    }

    /** Q2I may switch it on without being asked: only to undo its own switch-off (any mode). */
    fun mayAutoEnable(rec: WirelessRecord, settingOn: Boolean): Boolean = !settingOn && rec.owner == WirelessOwner.OFF_BY_Q2I

    fun turnOff(
        mode: WirelessMode,
        rec: WirelessRecord,
        settingOn: Boolean,
        holds: Int,
        busy: Int,
        lastUseMs: Long,
        nowMs: Long,
        graceMs: Long = GRACE_MS,
    ): TurnOff = when {
        mode != WirelessMode.WHEN_NEEDED || !settingOn || rec.owner != WirelessOwner.ON_BY_Q2I -> TurnOff.NotOurs
        holds > 0 || busy > 0 -> TurnOff.InUse
        nowMs - lastUseMs < graceMs -> TurnOff.Wait(lastUseMs + graceMs)
        else -> TurnOff.Now
    }

    /** The final check: [remoteClients] null = couldn't tell, so never switch off then. */
    fun allowTurnOff(decision: TurnOff, remoteClients: Int?): Boolean = decision == TurnOff.Now && remoteClients == 0
}

/**
 * Other ADB clients connected to the headset (a PC over wireless debugging or port 5555), from `/proc/net/tcp*` read
 * through the system connection: established sockets owned by adbd (uid 2000) whose remote address is neither the
 * headset itself (Q2I's own connection) nor loopback.
 */
object AdbClients {
    const val COMMAND = "cat /proc/net/tcp /proc/net/tcp6 2>/dev/null"
    private const val ADBD_UID = "2000"
    private const val ESTABLISHED = "01"

    fun remote(procNetTcp: String): Int = procNetTcp.lineSequence().count { line ->
        val f = line.trim().split(Regex("\\s+"))
        if (f.size < 8 || f[3] != ESTABLISHED || f[7] != ADBD_UID) return@count false
        val local = f[1].substringBefore(':').uppercase()
        val remote = f[2].substringBefore(':').uppercase()
        remote != local && !isLoopback(remote)
    }

    private fun isLoopback(hex: String): Boolean = when (hex.length) {
        8 -> hex.endsWith("7F") // 127.x.x.x, little-endian
        32 -> hex == "00000000000000000000000001000000" || (hex.startsWith("0000000000000000FFFF0000") && hex.endsWith("7F"))
        else -> false
    }
}

data class ProcessCpu(val name: String, val userMs: Long, val systemMs: Long, val starts: Int) {
    val totalMs: Long get() = userMs + systemMs
}

/** Q2I's CPU time on battery since the last full charge (Android's battery stats). */
data class OwnCpu(val totalMs: Long, val processes: List<ProcessCpu>)

object OwnUsage {
    /** Q2I's own uid only (`-c <package>`): a few thousand lines instead of tens of thousands. Never `--checkin`. */
    fun command(pkg: String): String = "dumpsys batterystats -c ${Commands.requireValid(pkg)}"

    /**
     * `9,<uid>,l,cpu,<user>,<system>,…` and `9,<uid>,l,pr,<name>,<user>,<system>,<fg>,<starts>,…` (ms). Null without a
     * `vers` line (not a checkin dump). No cpu line means no CPU recorded on battery: 0.
     */
    fun parseCheckin(text: String, uid: Int): OwnCpu? {
        var version = false
        var cpu: Long? = null
        val procs = mutableListOf<ProcessCpu>()
        val prefix = "9,$uid,l,"
        for (raw in text.lineSequence()) {
            val line = raw.trimEnd('\r')
            if (line.startsWith("9,0,i,vers,")) version = true
            if (!line.startsWith(prefix)) continue
            val f = splitCsv(line)
            when (f.getOrNull(3)) {
                "cpu" -> {
                    val u = f.getOrNull(4)?.toLongOrNull()
                    val s = f.getOrNull(5)?.toLongOrNull()
                    if (u != null && s != null) cpu = u + s
                }
                "pr" -> {
                    val name = f.getOrNull(4) ?: continue
                    val u = f.getOrNull(5)?.toLongOrNull() ?: continue
                    val s = f.getOrNull(6)?.toLongOrNull() ?: continue
                    procs += ProcessCpu(name, u, s, f.getOrNull(8)?.toIntOrNull() ?: 0)
                }
            }
        }
        if (!version) return null
        return OwnCpu(cpu ?: procs.sumOf { it.totalMs }, procs.sortedByDescending { it.totalMs })
    }
}

/** A reading of Q2I's cumulative battery-stats CPU time, kept to work out the last 24 hours. */
data class CpuSnapshot(val epochMs: Long, val cpuMs: Long)

/** CPU used within a window: [cpuMs] over [spanMs] (close to, not exactly, the window asked for). */
data class CpuSpan(val cpuMs: Long, val spanMs: Long)

object CpuWindow {
    const val DAY_MS = 24 * 3_600_000L
    private const val KEEP_MS = 30 * 3_600_000L
    private const val MIN_GAP_MS = 30 * 60_000L

    /** Adds [s] (at most one per 30 minutes; a reset replaces history) and drops readings older than 30 h. */
    fun add(snaps: List<CpuSnapshot>, s: CpuSnapshot): List<CpuSnapshot> {
        val kept = snaps.filter { s.epochMs - it.epochMs in 0..KEEP_MS }.sortedBy { it.epochMs }
        // Battery stats reset (full charge): older readings can't be compared any more.
        if (kept.any { it.cpuMs > s.cpuMs }) return listOf(s)
        val last = kept.lastOrNull()
        return if (last != null && s.epochMs - last.epochMs < MIN_GAP_MS) kept else kept + s
    }

    /**
     * CPU in about the last [windowMs]: against the reading closest to [windowMs] ago, if one lies between 75 % and
     * 125 % of the window back and no reset happened since (counters only grow). Null otherwise.
     */
    fun last(snaps: List<CpuSnapshot>, nowMs: Long, nowCpuMs: Long, windowMs: Long = DAY_MS): CpuSpan? {
        val lo = nowMs - windowMs * 5 / 4
        val hi = nowMs - windowMs * 3 / 4
        val base = snaps.filter { it.epochMs in lo..hi }.minByOrNull { kotlin.math.abs(nowMs - windowMs - it.epochMs) } ?: return null
        val since = snaps.filter { it.epochMs >= base.epochMs }.sortedBy { it.epochMs }.map { it.cpuMs } + nowCpuMs
        if (since.zipWithNext().any { (a, b) -> b < a }) return null
        return CpuSpan(nowCpuMs - base.cpuMs, nowMs - base.epochMs)
    }

    /** `epoch:cpu;epoch:cpu` (preferences). Bad entries are skipped. */
    fun encode(snaps: List<CpuSnapshot>): String = snaps.joinToString(";") { "${it.epochMs}:${it.cpuMs}" }

    fun decode(text: String?): List<CpuSnapshot> = text.orEmpty().split(';').mapNotNull { e ->
        val (a, b) = e.split(':').takeIf { it.size == 2 } ?: return@mapNotNull null
        val t = a.toLongOrNull() ?: return@mapNotNull null
        val c = b.toLongOrNull() ?: return@mapNotNull null
        CpuSnapshot(t, c)
    }
}
