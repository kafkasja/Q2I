package dev.q2i.core

data class Offender(
    val uid: Int,
    val packages: List<String>,
    val cpuMinPerDay: Double,
    val awakeMinPerDay: Double,
    val alarmsPerDay: Double,
    val jobRunsPerDay: Double,
    /** Package Q2I may deep-sleep, or null (shared uid, system, protected, exempt or not allowed by the catalog). */
    val sleepablePkg: String?,
    /** Why it can't be slept, in plain language, when [sleepablePkg] is null. */
    val whyNot: String?,
) {
    val score: Double get() = cpuMinPerDay + awakeMinPerDay
}

object BackgroundRanker {
    const val EXEMPT_TEXT = "Meta keeps this running even in sleep, so deep sleep wouldn't help."
    const val SYSTEM_TEXT = "Part of the system."
    const val USER_CHOICE_TEXT = "You chose a setting for this app yourself, so Q2I leaves it as you set it."

    /**
     * Ranks app uids (uid ≥ 10000) by CPU + keep-awake time per 24 h on battery. Uids < 10000 (system, root,
     * audioserver) are never actionable and are counted only by [systemShare]. [exempt] = idle-whitelist packages:
     * deep sleep has no effect on them. [sleepRefusal] is the caller's DebloatEngine.refusal(...) for a SLEEP change
     * (null = allowed). [foreground] = packages with foreground time in the window (the user's own games are not
     * "background offenders"): they are excluded. [overridden] = packages with a choice the user made in Apps:
     * they are listed but never offered for deep sleep, so the optimization can't replace that choice.
     */
    fun rank(
        report: CheckinReport,
        exempt: Set<String>,
        sleepRefusal: (String) -> String?,
        foreground: Set<String>,
        overridden: Set<String> = emptySet(),
        limit: Int = 8,
    ): List<Offender> {
        val hours = report.batteryHours
        if (hours < 1) return emptyList()
        val perDay = 24.0 / hours
        val uids = (report.cpu.keys + report.uidWakelockMs.keys).filter { it >= 10_000 }.toSet()
        return uids.mapNotNull { uid ->
            val pkgs = report.uidPackages[uid].orEmpty()
            if (pkgs.any { it in foreground }) return@mapNotNull null
            val (sleepable, whyNot) = when {
                pkgs.size != 1 -> null to SYSTEM_TEXT
                pkgs[0] in exempt -> null to EXEMPT_TEXT
                Protection.isHardProtected(pkgs[0]) -> null to SYSTEM_TEXT
                pkgs[0] in overridden -> null to USER_CHOICE_TEXT
                else -> sleepRefusal(pkgs[0])?.let { null to it } ?: (pkgs[0] to null)
            }
            Offender(
                uid = uid,
                packages = pkgs,
                cpuMinPerDay = (report.cpu[uid]?.totalMs ?: 0) / 60_000.0 * perDay,
                awakeMinPerDay = (report.uidWakelockMs[uid] ?: 0) / 60_000.0 * perDay,
                alarmsPerDay = report.alarms.filter { it.uid == uid }.sumOf { it.count } * perDay,
                jobRunsPerDay = report.jobs.filter { it.uid == uid }.sumOf { it.count } * perDay,
                sleepablePkg = sleepable,
                whyNot = whyNot,
            )
        }.sortedByDescending { it.score }.take(limit)
    }

    /** Share of total CPU time used by uids < 10000, 0..1 (shown as "Android and Meta system"). */
    fun systemShare(report: CheckinReport): Double {
        val total = report.cpu.values.sumOf { it.totalMs }
        if (total <= 0) return 0.0
        return report.cpu.filterKeys { it < 10_000 }.values.sumOf { it.totalMs }.toDouble() / total
    }
}
