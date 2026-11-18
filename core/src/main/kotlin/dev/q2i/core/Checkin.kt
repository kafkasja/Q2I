package dev.q2i.core

data class CpuTime(val userMs: Long, val systemMs: Long) {
    val totalMs: Long get() = userMs + systemMs
}

data class WakelockStat(val uid: Int, val name: String, val partialTotalMs: Long, val partialCount: Int)

data class KernelWakelock(val name: String, val ms: Long, val count: Int)

data class AlarmStat(val uid: Int, val name: String, val count: Int)

data class JobStat(val uid: Int, val name: String, val totalMs: Long, val count: Int)

/** One 1 % discharge step (`9,0,i,dsd,<ms>,<level>,<s±>,<p±>,<i±>`); idle = `i+` (device-idle on). */
data class DischargeStep(val durationMs: Long, val level: Int, val screenOn: Boolean?, val deviceIdle: Boolean?)

/** `dumpsys batterystats -c`, category `l` (since last charge). */
data class CheckinReport(
    val version: Int,
    val batteryRealtimeMs: Long,
    val estimatedCapacityMah: Int?,
    val maxLearnedUah: Long?,
    val dischargeMah: Int,
    val screenOffDischargeMah: Int,
    val deepDozeDischargeMah: Int,
    val screenOnMs: Long,
    val deepIdleMs: Long,
    val uidPackages: Map<Int, List<String>>,
    val cpu: Map<Int, CpuTime>,
    /** `awl` per-uid aggregate partial wakelock ms ("kept the headset awake"). */
    val uidWakelockMs: Map<Int, Long>,
    val wakelocks: List<WakelockStat>,
    val kernelWakelocks: List<KernelWakelock>,
    val alarms: List<AlarmStat>,
    val jobs: List<JobStat>,
    val steps: List<DischargeStep>,
) {
    val learnedMah: Int? get() = maxLearnedUah?.let { (it / 1000).toInt() }?.takeIf { it > 0 }
    val batteryHours: Double get() = batteryRealtimeMs / 3_600_000.0

    /** Share of time on battery spent in deep sleep, 0..1. */
    val asleepShare: Double? get() = if (batteryRealtimeMs > 0) deepIdleMs.toDouble() / batteryRealtimeMs else null

    /** The uid that runs [pkg], or null. */
    fun uidOf(pkg: String): Int? = uidPackages.entries.firstOrNull { pkg in it.value }?.key

    /** Cumulative counters to store at apply time (see [CheckinTotals]). */
    fun totals(uids: Set<Int>): CheckinTotals = CheckinTotals(
        batteryRealtimeMs = batteryRealtimeMs,
        dischargeMah = dischargeMah,
        deepDozeMah = deepDozeDischargeMah,
        deepIdleMs = deepIdleMs,
        uids = uids.associateWith { uid ->
            val uidJobs = jobs.filter { it.uid == uid }
            UidTotals(
                cpuMs = cpu[uid]?.totalMs ?: 0,
                awakeMs = uidWakelockMs[uid] ?: 0,
                jobRuns = uidJobs.sumOf { it.count },
                autoUpdateRuns = uidJobs.filter { it.name.endsWith(AUTO_UPDATE_JOB) }.sumOf { it.count },
            )
        },
    )

    companion object {
        /** Meta's automatic app update job (in com.oculus.ocms). */
        const val AUTO_UPDATE_JOB = ".updates.auto.AutoUpdateJobService"
    }
}

object Checkin {
    /** Null when there is no `9,0,i,vers` line or no `l,bt` line. Never throws on malformed lines (skips them). */
    fun parse(text: String): CheckinReport? {
        var version: Int? = null
        var bt: List<String>? = null
        var dc: List<String>? = null
        var m: List<String>? = null
        val uidPackages = mutableMapOf<Int, MutableList<String>>()
        val cpu = mutableMapOf<Int, CpuTime>()
        val awl = mutableMapOf<Int, Long>()
        val wakelocks = mutableListOf<WakelockStat>()
        val kernel = mutableListOf<KernelWakelock>()
        val alarms = mutableListOf<AlarmStat>()
        val jobs = mutableListOf<JobStat>()
        val steps = mutableListOf<DischargeStep>()

        for (raw in text.lineSequence()) {
            val line = raw.trimEnd('\r')
            if (!line.startsWith("9,")) continue
            val f = splitCsv(line)
            if (f.size < 5) continue
            val uid = f[1].toIntOrNull() ?: continue
            when ("${f[2]},${f[3]}") {
                "i,vers" -> version = f.int(4)
                "i,uid" -> {
                    val u = f.int(4)
                    val pkg = f.getOrNull(5)
                    if (u != null && !pkg.isNullOrEmpty()) uidPackages.getOrPut(u) { mutableListOf() }.let { if (pkg !in it) it += pkg }
                }
                "i,dsd" -> {
                    val ms = f.long(4)
                    val level = f.int(5)
                    if (ms != null && level != null) {
                        val flags = f.drop(6)
                        steps += DischargeStep(ms, level, flag(flags, 's'), flag(flags, 'i'))
                    }
                }
                "l,bt" -> bt = f
                "l,dc" -> dc = f
                "l,m" -> m = f
                "l,cpu" -> {
                    val user = f.long(4)
                    val sys = f.long(5)
                    if (user != null && sys != null) cpu[uid] = CpuTime(user, sys)
                }
                "l,awl" -> f.long(4)?.let { awl[uid] = it }
                "l,wl" -> wakelock(uid, f)?.let { wakelocks += it }
                "l,kwl" -> {
                    val ms = f.long(5)
                    val count = f.int(6)
                    if (ms != null && count != null) kernel += KernelWakelock(f[4], ms, count)
                }
                "l,wua" -> f.int(5)?.let { alarms += AlarmStat(uid, f[4], it) }
                "l,jb" -> {
                    val ms = f.long(5)
                    val count = f.int(6)
                    if (ms != null && count != null) jobs += JobStat(uid, f[4], ms, count)
                }
            }
        }
        val v = version ?: return null
        val b = bt ?: return null
        val realtime = b.long(5) ?: return null
        return CheckinReport(
            version = v,
            batteryRealtimeMs = realtime,
            estimatedCapacityMah = b.int(12)?.takeIf { it > 0 },
            maxLearnedUah = b.long(14)?.takeIf { it > 0 },
            dischargeMah = dc?.int(8) ?: 0,
            screenOffDischargeMah = dc?.int(9) ?: 0,
            deepDozeDischargeMah = dc?.int(13) ?: 0,
            screenOnMs = m?.long(4) ?: 0,
            deepIdleMs = m?.long(13) ?: 0,
            uidPackages = uidPackages.mapValues { it.value.toList() },
            cpu = cpu,
            uidWakelockMs = awl,
            wakelocks = wakelocks,
            kernelWakelocks = kernel,
            alarms = alarms,
            jobs = jobs,
            steps = steps,
        )
    }

    /**
     * `wl` names are unquoted and may contain commas, so the name is everything before the last 24 fields
     * (four timer groups of 6: `<ms>,<f|p|bp|w>,<count>,<current>,<max>,<total>`). Partial = the second group.
     */
    private fun wakelock(uid: Int, f: List<String>): WakelockStat? {
        if (f.size < 29) return null
        val group = f.subList(f.size - 18, f.size - 12)
        if (group[1] != "p") return null
        val total = group[5].toLongOrNull() ?: return null
        if (total == 0L) return null
        return WakelockStat(uid, f.subList(4, f.size - 24).joinToString(","), total, group[2].toIntOrNull() ?: 0)
    }

    /** `s+`/`s-`/empty → true/false/null (same for `i`). */
    private fun flag(flags: List<String>, letter: Char): Boolean? {
        val f = flags.firstOrNull { it.length == 2 && it[0] == letter } ?: return null
        return when (f[1]) {
            '+' -> true
            '-' -> false
            else -> null
        }
    }

    private fun List<String>.long(i: Int): Long? = getOrNull(i)?.toLongOrNull()
    private fun List<String>.int(i: Int): Int? = getOrNull(i)?.toIntOrNull()
}

/** Quote-aware CSV split: names that contain commas are quoted (`pr`, `kwl`, `jb`). Quotes are removed. */
internal fun splitCsv(line: String): List<String> {
    val out = ArrayList<String>(32)
    val sb = StringBuilder()
    var quoted = false
    for (ch in line) {
        when {
            ch == '"' -> quoted = !quoted
            ch == ',' && !quoted -> {
                out += sb.toString()
                sb.setLength(0)
            }
            else -> sb.append(ch)
        }
    }
    out += sb.toString()
    return out
}
