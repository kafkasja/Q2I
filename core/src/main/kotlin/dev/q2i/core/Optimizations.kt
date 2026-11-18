package dev.q2i.core

import kotlinx.coroutines.CancellationException
import java.time.Clock
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale

enum class OptKind { GUIDED, AUTOMATIC, CLEANUP, WARNING }

enum class Metric { IDLE_DRAIN, ASLEEP_SHARE, BACKGROUND_TIME, AUTO_UPDATE_RUNS, FREED_BYTES, PROPS_VERIFIED }

data class OptimizationDef(
    val id: OptId,
    val kind: OptKind,
    val needsBridge: Boolean,
    val risk: Risk,
    val experimental: Boolean,
    /** How the effect is measured; null for warnings (nothing to measure). */
    val metric: Metric?,
    val title: String,
    val revertText: String,
    /** Lower = more important. */
    val priority: Int,
)

object Optimizations {
    val all: List<OptimizationDef> = listOf(
        OptimizationDef(
            OptId.PROXIMITY_WARNING, OptKind.WARNING, false, Risk.SAFE, false, null,
            "Something is keeping your headset awake", "Nothing to undo: Q2I only shows this warning.", 0,
        ),
        OptimizationDef(
            OptId.AUTO_SLEEP, OptKind.GUIDED, false, Risk.SAFE, false, Metric.ASLEEP_SHARE,
            "Auto sleep", "Set Auto sleep back to the old value in Settings > System > Power.", 1,
        ),
        OptimizationDef(
            OptId.SLEEP_BACKGROUND, OptKind.AUTOMATIC, true, Risk.LOW, false, Metric.BACKGROUND_TIME,
            "Background apps", "Wakes the apps up again exactly as they were.", 2,
        ),
        OptimizationDef(
            OptId.AUTO_UPDATE_APPS, OptKind.GUIDED, false, Risk.LOW, false, Metric.AUTO_UPDATE_RUNS,
            "Automatic app updates", "Turn automatic app updates back on in Meta's settings.", 3,
        ),
        OptimizationDef(
            OptId.CLEAR_CACHES, OptKind.CLEANUP, true, Risk.LOW, false, Metric.FREED_BYTES,
            "Temporary app files", "Can't be undone; apps rebuild their caches as needed.", 4,
        ),
        OptimizationDef(
            OptId.CLEAN_FILES, OptKind.CLEANUP, false, Risk.LOW, false, Metric.FREED_BYTES,
            "Old recordings and downloads", "Can't be undone: deleted files are gone.", 5,
        ),
        OptimizationDef(
            OptId.CLEAN_LEFTOVERS, OptKind.CLEANUP, true, Risk.LOW, false, Metric.FREED_BYTES,
            "Leftovers from removed apps", "Can't be undone: the folders are deleted.", 6,
        ),
        OptimizationDef(
            OptId.PERF_PROFILE, OptKind.AUTOMATIC, true, Risk.MEDIUM, false, Metric.PROPS_VERIFIED,
            "Game settings", "Clear puts the headset's own settings back (a restart does too).", 7,
        ),
        OptimizationDef(
            OptId.DOZE_ALLOWLIST_OCMS, OptKind.AUTOMATIC, true, Risk.MEDIUM, true, Metric.BACKGROUND_TIME,
            "Let the headset sleep through Meta's installer (experimental)", "Undo puts Meta's installer back on the always-awake list.", 8,
        ),
        OptimizationDef(
            OptId.PAUSE_OS_UPDATES, OptKind.AUTOMATIC, false, Risk.LOW, false, Metric.BACKGROUND_TIME,
            "System update pause", "Allow automatic updates in Settings > Updates.", 9,
        ),
    )

    fun def(id: OptId): OptimizationDef = all.first { it.id == id }
}

enum class OptStatus { AVAILABLE, APPLIED, MEASURING, NOT_NEEDED, NEEDS_BRIDGE, NEEDS_PERMISSION, UNKNOWN }

enum class EffectState { WAITING, READY, NO_BASELINE }

data class MeasuredEffect(
    val metric: Metric,
    val before: Double?,
    val after: Double?,
    /** "%/h", "% of time asleep", "min/day", "runs/day", "bytes" */
    val unit: String,
    val state: EffectState,
    /** e.g. "Measuring: 2.5 of 6 hours collected" or "Idle drain 0.48 → 0.31 %/h". */
    val text: String,
)

data class OptimizationCard(
    val def: OptimizationDef,
    val status: OptStatus,
    val headline: String,
    val body: String,
    val estimate: String?,
    /** "Open Power settings", "Put them to sleep", "Review files", … or null. */
    val primaryLabel: String?,
    /** Null for cleanups (can't be undone) and warnings. */
    val undoLabel: String?,
    val items: List<CleanupItem> = emptyList(),
    val offenders: List<Offender> = emptyList(),
    val effect: MeasuredEffect? = null,
    /** Sort key: lower = more important. */
    val priority: Int,
)

/** Everything the engine looks at. Any field may be null when no source could provide it. */
data class DiagnosticsSnapshot(
    val takenAtEpochS: Long,
    val bridgeConnected: Boolean,
    val battery: BatteryNow?,
    val checkin: CheckinReport?,
    val thermal: ThermalSnapshot?,
    val vrPower: VrPower?,
    val rc: RcProps?,
    val meta: MetaProcessCount?,
    val memory: MemoryNow?,
    val controllers: List<ControllerBattery>?,
    val disk: DiskStats?,
    val freeBytes: Long?,
    val exempt: Set<String>?,
    val offenders: List<Offender>?,
    /** Null = no file access (MANAGE_EXTERNAL_STORAGE). */
    val sharedFiles: List<CleanupItem>?,
    /** Null = needs the system connection. */
    val leftovers: List<CleanupItem>?,
    val drain: DrainSummary?,
    val showExperimental: Boolean,
    /** Battery design capacity (QUEST2_DESIGN_MAH on a Quest 2), null when unknown. */
    val designMah: Int? = null,
    /** Where each command's output came from (for the "Sources" lines). */
    val sources: Map<DiagCommand, SourceKind> = emptyMap(),
)

data class OptResult(val ok: Boolean, val message: String, val record: OptimizationRecord?)

object OptCommands {
    const val OCMS = "com.oculus.ocms"
    private val DOZE_PACKAGES = setOf(OCMS)
    const val TRIM_CACHES = "pm trim-caches 999G"

    fun dozeRemove(pkg: String): String {
        require(pkg in DOZE_PACKAGES) { "Not allowed for $pkg" }
        return "dumpsys deviceidle whitelist -${Commands.requireValid(pkg)}"
    }

    fun dozeRestore(pkg: String): String {
        require(pkg in DOZE_PACKAGES) { "Not allowed for $pkg" }
        return "cmd deviceidle sys-whitelist +${Commands.requireValid(pkg)}"
    }

    fun removeFolder(root: AndroidRoot, pkg: String): String {
        require(pkg != "dev.q2i") { "Q2I never deletes its own folder" }
        return "rm -rf -- /sdcard/Android/${root.dir}/${Commands.requireValid(pkg)}"
    }
}

/**
 * Detects, applies, reverts and measures the optimizations. [evaluate] only reads; every function that runs a
 * shell command returns an [OptResult] and never throws (except cancellation). Every step is logged.
 */
class OptimizationEngine(
    private val shell: Shell,
    private val debloat: DebloatEngine,
    private val health: HealthStore,
    private val perf: PerfEngine,
    private val clock: Clock,
) {
    // ---- Evaluate ----

    /**
     * Cards for every optimization (experimental ones only when snapshot.showExperimental; the proximity warning
     * only when it applies), sorted by priority. [label] turns a package name into the name users know.
     */
    fun evaluate(
        snapshot: DiagnosticsSnapshot,
        samples: List<BatterySample>,
        activity: List<TimeRange>?,
        label: (String) -> String = { it },
        records: OptimizationsFile = health.readOptimizations(),
        globalProps: Map<PerfProp, Int> = perf.globalProps(),
    ): List<OptimizationCard> {
        val cap = DrainAnalyzer.capacityMah(snapshot.checkin?.learnedMah, snapshot.battery, snapshot.designMah)
        fun effectOf(id: OptId) = effect(records.current(id), samples, activity, snapshot.checkin, cap)
        val cards = listOfNotNull(
            proximityCard(snapshot),
            autoSleepCard(snapshot, records.current(OptId.AUTO_SLEEP), effectOf(OptId.AUTO_SLEEP)),
            sleepBackgroundCard(snapshot, records.current(OptId.SLEEP_BACKGROUND), effectOf(OptId.SLEEP_BACKGROUND), label),
            autoUpdateCard(snapshot, records.current(OptId.AUTO_UPDATE_APPS), effectOf(OptId.AUTO_UPDATE_APPS)),
            pauseUpdatesCard(records.current(OptId.PAUSE_OS_UPDATES), effectOf(OptId.PAUSE_OS_UPDATES)),
            clearCachesCard(snapshot, records.current(OptId.CLEAR_CACHES), label),
            cleanFilesCard(snapshot, records.current(OptId.CLEAN_FILES)),
            cleanLeftoversCard(snapshot, records.current(OptId.CLEAN_LEFTOVERS)),
            perfCard(globalProps),
            if (snapshot.showExperimental) dozeCard(snapshot, records.current(OptId.DOZE_ALLOWLIST_OCMS), effectOf(OptId.DOZE_ALLOWLIST_OCMS)) else null,
        )
        return cards.map { c ->
            if (c.def.needsBridge && !snapshot.bridgeConnected && (c.status == OptStatus.AVAILABLE || c.status == OptStatus.UNKNOWN)) {
                c.copy(status = OptStatus.NEEDS_BRIDGE)
            } else c
        }.sortedBy { it.priority }
    }

    /** Top [n] AVAILABLE cards (Overview). */
    fun top(cards: List<OptimizationCard>, n: Int = 3): List<OptimizationCard> =
        cards.filter { it.status == OptStatus.AVAILABLE }.sortedBy { it.priority }.take(n)

    private fun card(
        id: OptId, status: OptStatus, headline: String, body: String,
        estimate: String? = null, primary: String? = null, undo: String? = null,
        items: List<CleanupItem> = emptyList(), offenders: List<Offender> = emptyList(), effect: MeasuredEffect? = null,
    ): OptimizationCard {
        val def = Optimizations.def(id)
        return OptimizationCard(def, status, headline, body, estimate, primary, undo, items, offenders, effect, def.priority)
    }

    private fun appliedStatus(effect: MeasuredEffect?) =
        if (effect?.state == EffectState.WAITING) OptStatus.MEASURING else OptStatus.APPLIED

    private fun proximityCard(s: DiagnosticsSnapshot): OptimizationCard? {
        val virtual = s.vrPower?.virtualProximity?.let { it != "DISABLED" } == true
        val applies = virtual || s.rc?.setProximityClose == true || s.rc?.disableAutosleep == true
        if (!applies) return null
        return card(
            OptId.PROXIMITY_WARNING, OptStatus.AVAILABLE,
            "Something is keeping your headset awake",
            "Another tool (for example SideQuest) turned on a setting that stops the headset from sleeping when " +
                "you take it off. Turn it off in that tool, or restart the headset.",
        )
    }

    private fun autoSleepCard(s: DiagnosticsSnapshot, rec: OptimizationRecord?, effect: MeasuredEffect?): OptimizationCard {
        val live = s.vrPower?.autoSleepMs
        val guide = "Set Auto sleep to 5 minutes or less in Settings > System > Power."
        return when {
            live == null -> card(
                OptId.AUTO_SLEEP, OptStatus.UNKNOWN, "Check how long your headset stays awake",
                "Q2I can't read the Auto sleep time right now. $guide", primary = OPEN_POWER,
            )
            rec != null && rec.status != RecordStatus.REVERTED && live <= AUTO_SLEEP_LIMIT_MS -> card(
                OptId.AUTO_SLEEP, OptStatus.APPLIED, "Auto sleep is now ${durationText(live)}",
                listOfNotNull(
                    rec.settingBefore?.toLongOrNull()?.let { "It was ${durationText(it)} before." },
                    "To change it back, set Auto sleep in Settings > System > Power.",
                ).joinToString(" "),
                effect = effect,
            )
            live > AUTO_SLEEP_LIMIT_MS && s.vrPower?.autoSleepDisabled != true -> card(
                OptId.AUTO_SLEEP, OptStatus.AVAILABLE,
                "Your headset stays awake for ${durationText(live)} after you take it off",
                "While it waits it keeps tracking and the home screen running, which drains the battery in a few hours. $guide",
                primary = OPEN_POWER,
            )
            else -> card(
                OptId.AUTO_SLEEP, OptStatus.NOT_NEEDED, "Auto sleep is ${durationText(live)}",
                "Your headset goes to sleep soon after you take it off.",
            )
        }
    }

    private fun sleepBackgroundCard(
        s: DiagnosticsSnapshot, rec: OptimizationRecord?, effect: MeasuredEffect?, label: (String) -> String,
    ): OptimizationCard {
        if (rec != null && rec.status == RecordStatus.APPLIED) {
            val n = rec.packages.size
            val names = joinNames(rec.packages.map(label))
            val extra = listOfNotNull(
                rec.before?.metaActive?.let { b -> s.meta?.active?.let { "Meta apps running $b → $it" } },
                rec.before?.memAvailableBytes?.let { b -> s.memory?.availableBytes?.let { "free memory ${gb(b)} → ${gb(it)}" } },
            ).joinToString(", ")
            return card(
                OptId.SLEEP_BACKGROUND, appliedStatus(effect),
                if (n == 1) "1 app is in deep sleep" else "$n apps are in deep sleep",
                "$names no longer ${if (n == 1) "works" else "work"} in the background. They still open normally." +
                    if (extra.isNotEmpty()) " ${extra.replaceFirstChar { it.uppercase() }}." else "",
                undo = "Wake them up", effect = effect,
            )
        }
        val offenders = s.offenders ?: return card(
            OptId.SLEEP_BACKGROUND, OptStatus.UNKNOWN, "Background apps",
            "Q2I needs the system connection to see which apps work in the background.",
        )
        val sleepable = offenders.filter { it.sleepablePkg != null && it.score >= MIN_OFFENDER_MIN_PER_DAY }.take(MAX_SLEEP)
        if (sleepable.isEmpty()) {
            return card(
                OptId.SLEEP_BACKGROUND, OptStatus.NOT_NEEDED, "No apps need deep sleep",
                "The apps that work most in the background are part of the system, or Meta keeps them running anyway.",
                offenders = offenders,
            )
        }
        val n = sleepable.size
        val minutes = sleepable.sumOf { it.score }
        val names = joinNames(sleepable.mapNotNull { it.sleepablePkg }.map(label))
        return card(
            OptId.SLEEP_BACKGROUND, OptStatus.AVAILABLE,
            if (n == 1) "1 app keeps working in the background" else "$n apps keep working in the background",
            "$names ran for ${fmt0(minutes)} min a day while you weren't using ${if (n == 1) "it" else "them"}. " +
                "Deep sleep stops that; ${if (n == 1) "it still opens" else "they still open"} normally.",
            estimate = "About ${fmt0(minutes)} min of background work a day",
            primary = if (n == 1) "Put it to sleep" else "Put them to sleep",
            undo = "Wake them up", offenders = sleepable,
        )
    }

    private fun autoUpdateCard(s: DiagnosticsSnapshot, rec: OptimizationRecord?, effect: MeasuredEffect?): OptimizationCard {
        if (rec != null && rec.status == RecordStatus.APPLIED) {
            return card(
                OptId.AUTO_UPDATE_APPS, appliedStatus(effect), "Automatic app updates are paused",
                "Q2I switched off Meta's automatic app updates. Apps update when you press Update in the Store. Q2I measures the difference.",
                undo = "Turn them back on", effect = effect,
            )
        }
        if (rec != null && rec.status == RecordStatus.DONE) {
            return card(
                OptId.AUTO_UPDATE_APPS, appliedStatus(effect), "Automatic app updates are off",
                "You update apps yourself in the Store. Q2I measures the difference.",
                undo = "I turned it back on", effect = effect,
            )
        }
        val c = s.checkin
        val uid = c?.uidOf(OptCommands.OCMS)
        if (c == null || c.batteryHours < 1) {
            return card(
                OptId.AUTO_UPDATE_APPS, OptStatus.UNKNOWN, "Automatic app updates",
                "Q2I needs battery history to see how much Meta's installer works in the background.",
            )
        }
        val perDay = 24.0 / c.batteryHours
        val runs = if (uid == null) 0.0 else c.jobs.filter { it.uid == uid && it.name.endsWith(CheckinReport.AUTO_UPDATE_JOB) }.sumOf { it.count } * perDay
        val awake = if (uid == null) 0.0 else (c.uidWakelockMs[uid] ?: 0) / 60_000.0 * perDay
        if (runs < 1 && awake < 5) {
            return card(
                OptId.AUTO_UPDATE_APPS, OptStatus.NOT_NEEDED, "Automatic app updates are quiet",
                "Meta's installer barely works in the background on this headset.",
            )
        }
        val biggest = uid != null && s.offenders?.firstOrNull()?.uid == uid
        return card(
            OptId.AUTO_UPDATE_APPS, OptStatus.AVAILABLE, "Automatic app updates keep the headset busy",
            "Meta's installer kept the headset awake ${fmt0(awake)} min a day" + (if (biggest) " and is the biggest background user" else "") +
                if (s.bridgeConnected) {
                    ". If you pause automatic app updates, apps only update when you press Update in the Store. " +
                        "Q2I will measure the difference."
                } else {
                    ". If you turn off automatic app updates in Meta's settings, you update apps yourself in the Store. " +
                        "Q2I will measure the difference."
                },
            primary = if (s.bridgeConnected) "Pause app updates" else "I've turned it off",
        )
    }

    private fun pauseUpdatesCard(rec: OptimizationRecord?, effect: MeasuredEffect?): OptimizationCard? {
        if (rec == null || rec.status != RecordStatus.APPLIED) return null
        return card(
            OptId.PAUSE_OS_UPDATES, appliedStatus(effect), "System updates are paused",
            "Meta's updater can't go online, so it can't download or install updates. Q2I measures how much less it " +
                "runs in the background. Change this in Settings > Updates.",
            effect = effect,
        )
    }

    private fun recentCleanup(rec: OptimizationRecord?): MeasuredEffect? {
        if (rec == null || rec.status != RecordStatus.DONE) return null
        val at = parseInstant(rec.appliedAt) ?: return null
        if (at.isBefore(clock.instant().minusSeconds(CLEANUP_SHOW_S))) return null
        return freedEffect(rec)
    }

    private fun clearCachesCard(s: DiagnosticsSnapshot, rec: OptimizationRecord?, label: (String) -> String): OptimizationCard {
        val effect = recentCleanup(rec)
        val disk = s.disk ?: return card(
            OptId.CLEAR_CACHES, OptStatus.UNKNOWN, "Temporary app files",
            "Q2I needs the system connection to measure app caches.", effect = effect,
        )
        if (disk.appCacheBytes < MIN_CACHE_BYTES) {
            return card(OptId.CLEAR_CACHES, OptStatus.NOT_NEEDED, "App caches are small", "Apps keep only ${formatBytes(disk.appCacheBytes)} of temporary files.", effect = effect)
        }
        val top = disk.cacheByPackage.entries.sortedByDescending { it.value }.take(3).map { label(it.key) }
        val like = if (top.isEmpty()) "Apps keep" else "Apps like ${joinNames(top)} keep"
        return card(
            OptId.CLEAR_CACHES, OptStatus.AVAILABLE, "${formatBytes(disk.appCacheBytes)} of temporary app files",
            "$like caches they can rebuild. Clearing them is safe; apps may load a bit slower the first time.",
            estimate = "Frees up to ${formatBytes(disk.appCacheBytes)}", primary = "Clear caches", effect = effect,
        )
    }

    private fun cleanFilesCard(s: DiagnosticsSnapshot, rec: OptimizationRecord?): OptimizationCard {
        val effect = recentCleanup(rec)
        val files = s.sharedFiles ?: return card(
            OptId.CLEAN_FILES, OptStatus.NEEDS_PERMISSION, "Old recordings and downloads",
            "Run the PC setup again to allow file access.", effect = effect,
        )
        val total = files.sumOf { it.bytes }
        if (total < MIN_FILES_BYTES) {
            return card(OptId.CLEAN_FILES, OptStatus.NOT_NEEDED, "Recordings and downloads are small", "They use ${formatBytes(total)}.", effect = effect)
        }
        val recordings = files.filter { it.kind == CleanupKind.RECORDING }
        val parts = listOfNotNull(
            recordings.takeIf { it.isNotEmpty() }?.let { r ->
                val year = r.mapNotNull { it.modifiedEpochS }.minOrNull()?.let { Instant.ofEpochSecond(it).atZone(clock.zone).year }
                "${r.size} recording${if (r.size == 1) "" else "s"}" + (year?.let { " from $it onward" } ?: "")
            },
            files.count { it.kind == CleanupKind.SCREENSHOT }.takeIf { it > 0 }?.let { "$it screenshot${if (it == 1) "" else "s"}" },
            files.any { it.kind == CleanupKind.DUPLICATE_APK }.takeIf { it }?.let { "duplicate APK files" },
            files.any { it.kind == CleanupKind.OLD_BACKUP }.takeIf { it }?.let { "old app backups" },
        )
        return card(
            OptId.CLEAN_FILES, OptStatus.AVAILABLE, "${formatBytes(total)} in old recordings and downloads",
            (if (parts.isEmpty()) "" else "You have ${joinNames(parts)}. ") + "Choose what to delete; nothing is deleted without your OK.",
            estimate = "Up to ${formatBytes(total)}", primary = "Review files", items = files, effect = effect,
        )
    }

    private fun cleanLeftoversCard(s: DiagnosticsSnapshot, rec: OptimizationRecord?): OptimizationCard {
        val effect = recentCleanup(rec)
        val items = s.leftovers ?: return card(
            OptId.CLEAN_LEFTOVERS, OptStatus.UNKNOWN, "Leftovers from apps you removed",
            "Q2I needs the system connection to look for them.", effect = effect,
        )
        val total = items.sumOf { it.bytes }
        if (total < MIN_LEFTOVER_BYTES) {
            return card(OptId.CLEAN_LEFTOVERS, OptStatus.NOT_NEEDED, "No leftovers from removed apps", "Nothing to clean up.", effect = effect)
        }
        return card(
            OptId.CLEAN_LEFTOVERS, OptStatus.AVAILABLE, "Leftovers from apps you removed",
            "${formatBytes(total)} of data from apps that are no longer installed.",
            estimate = "Frees ${formatBytes(total)}", primary = "Review folders", items = items, effect = effect,
        )
    }

    private fun perfCard(global: Map<PerfProp, Int>): OptimizationCard {
        if (global.isNotEmpty()) {
            val hz = global[PerfProp.REFRESH_RATE]?.let { "$it Hz" }
            return card(
                OptId.PERF_PROFILE, OptStatus.APPLIED, "Game settings are on" + (hz?.let { ": $it" } ?: ""),
                "Q2I puts them back after a restart.", primary = "Choose", undo = "Clear",
                effect = MeasuredEffect(Metric.PROPS_VERIFIED, null, null, "", EffectState.READY, PROPS_TEXT),
            )
        }
        return card(
            OptId.PERF_PROFILE, OptStatus.AVAILABLE, "Smoother or longer-lasting games",
            "Set the refresh rate and detail level for all games, or per game. Q2I puts it back after a restart.",
            primary = "Choose",
        )
    }

    private fun dozeCard(s: DiagnosticsSnapshot, rec: OptimizationRecord?, effect: MeasuredEffect?): OptimizationCard {
        val title = Optimizations.def(OptId.DOZE_ALLOWLIST_OCMS).title
        val body = "Downloads and app updates stop while the headset sleeps. They still work while you use it."
        if (rec != null && rec.status == RecordStatus.APPLIED) {
            return card(OptId.DOZE_ALLOWLIST_OCMS, appliedStatus(effect), title, body, undo = "Undo", effect = effect)
        }
        val exempt = s.exempt ?: return card(OptId.DOZE_ALLOWLIST_OCMS, OptStatus.UNKNOWN, title, body)
        return if (OptCommands.OCMS in exempt) card(OptId.DOZE_ALLOWLIST_OCMS, OptStatus.AVAILABLE, title, body, primary = "Let it sleep")
        else card(OptId.DOZE_ALLOWLIST_OCMS, OptStatus.NOT_NEEDED, title, "Meta's installer already sleeps with the headset.")
    }

    // ---- Effects ----

    /** The effect of the current record of [id] (null when nothing is applied). */
    fun effect(id: OptId, samples: List<BatterySample>, activity: List<TimeRange>?, checkin: CheckinReport?, capacityMah: Double): MeasuredEffect? =
        effect(health.readOptimizations().current(id), samples, activity, checkin, capacityMah)

    private fun effect(rec: OptimizationRecord?, samples: List<BatterySample>, activity: List<TimeRange>?, checkin: CheckinReport?, capacityMah: Double): MeasuredEffect? {
        if (rec == null || rec.status == RecordStatus.REVERTED) return null
        return when (val metric = Optimizations.def(rec.id).metric) {
            null -> null
            Metric.FREED_BYTES -> freedEffect(rec)
            Metric.PROPS_VERIFIED -> MeasuredEffect(metric, null, null, "", EffectState.READY, PROPS_TEXT)
            else -> checkinEffect(rec, metric, checkin) ?: idleDrainEffect(rec, samples, activity, capacityMah)
        }
    }

    private fun freedEffect(rec: OptimizationRecord): MeasuredEffect {
        val day = parseInstant(rec.appliedAt)?.let { DAY.withZone(clock.zone).format(it) }
        val freed = rec.freedBytes
        val text = (if (freed != null) "Freed ${formatBytes(freed)}" else "Done") + (day?.let { " on $it" } ?: "")
        return MeasuredEffect(Metric.FREED_BYTES, null, freed?.toDouble(), "bytes", if (freed != null) EffectState.READY else EffectState.NO_BASELINE, text)
    }

    /** Batterystats counters: before = stored totals / stored time; after = delta since apply (or the whole window after a reset). */
    private fun checkinEffect(rec: OptimizationRecord, metric: Metric, now: CheckinReport?): MeasuredEffect? {
        val stored = rec.before?.checkin ?: return null
        if (now == null || metric == Metric.IDLE_DRAIN) return null
        val continued = now.batteryRealtimeMs >= stored.batteryRealtimeMs
        val afterMs = if (continued) now.batteryRealtimeMs - stored.batteryRealtimeMs else now.batteryRealtimeMs
        val beforeMs = stored.batteryRealtimeMs
        val beforeDays = beforeMs / 86_400_000.0
        val afterDays = afterMs / 86_400_000.0

        fun uidsFor(pkgs: List<String>) = pkgs.mapNotNull { now.uidOf(it) }.toSet()
        fun nowTotals(uid: Int) = now.totals(setOf(uid)).uids.getValue(uid)

        val unit: String
        val label: String
        val suffix: String
        val before: Double
        val after: Double
        when (metric) {
            Metric.ASLEEP_SHARE -> {
                if (beforeMs <= 0) return null
                unit = "% of time asleep"
                label = "Asleep"
                suffix = "% of the time on battery"
                before = stored.deepIdleMs * 100.0 / beforeMs
                val idle = if (continued) now.deepIdleMs - stored.deepIdleMs else now.deepIdleMs
                after = if (afterMs > 0) idle * 100.0 / afterMs else 0.0
            }
            Metric.BACKGROUND_TIME, Metric.AUTO_UPDATE_RUNS -> {
                val pkgs = when (rec.id) {
                    OptId.AUTO_UPDATE_APPS -> listOf(OptCommands.OCMS)
                    else -> rec.packages
                }
                // A uid missing from the stored totals can't be split into before/after while the window continues.
                val uids = uidsFor(pkgs).filter { !continued || it in stored.uids }
                if (uids.isEmpty() || beforeDays <= 0) return null
                fun value(t: UidTotals) =
                    if (metric == Metric.AUTO_UPDATE_RUNS) t.autoUpdateRuns.toDouble() else (t.cpuMs + t.awakeMs) / 60_000.0
                val zero = UidTotals(0, 0, 0, 0)
                val beforeSum = uids.sumOf { value(stored.uids[it] ?: zero) }
                val afterSum = uids.sumOf { uid ->
                    val n = value(nowTotals(uid))
                    if (continued) n - value(stored.uids[uid] ?: zero) else n
                }
                unit = if (metric == Metric.AUTO_UPDATE_RUNS) "runs/day" else "min/day"
                label = if (metric == Metric.AUTO_UPDATE_RUNS) "Automatic updates" else "Background time"
                suffix = if (metric == Metric.AUTO_UPDATE_RUNS) "times a day" else "min a day"
                before = beforeSum / beforeDays
                after = if (afterDays > 0) afterSum.coerceAtLeast(0.0) / afterDays else 0.0
            }
            else -> return null
        }
        return measured(metric, before, after, unit, beforeMs / 3_600_000.0, afterMs / 3_600_000.0, label, suffix, decimals = if (metric == Metric.AUTO_UPDATE_RUNS) 1 else 0)
    }

    private fun idleDrainEffect(rec: OptimizationRecord, samples: List<BatterySample>, activity: List<TimeRange>?, capacityMah: Double): MeasuredEffect? {
        val base = rec.before ?: return MeasuredEffect(Metric.IDLE_DRAIN, null, null, "%/h", EffectState.NO_BASELINE, NO_BASELINE_TEXT)
        val applied = parseInstant(rec.appliedAt)?.epochSecond ?: return null
        val from = applied + AFTER_DELAY_S
        val to = clock.instant().epochSecond
        val segs = DrainAnalyzer.segments(samples.filter { it.epochS >= from }, capacityMah, activity)
        val sum = DrainAnalyzer.summarize(segs, capacityMah, from, to)
        val after = if (activity != null) sum.idle else sum.overall
        return measured(
            Metric.IDLE_DRAIN, base.idlePctPerHour, after?.pctPerHour, "%/h", base.idleHours, after?.hours ?: 0.0,
            if (activity != null) "Idle drain" else "Drain on battery", "%/h", decimals = 2,
        )
    }

    private fun measured(
        metric: Metric, before: Double?, after: Double?, unit: String, beforeHours: Double, afterHours: Double,
        label: String, suffix: String, decimals: Int,
    ): MeasuredEffect {
        val min = DrainAnalyzer.MIN_MEASURE_HOURS
        return when {
            before == null || beforeHours < min -> MeasuredEffect(metric, before, after, unit, EffectState.NO_BASELINE, NO_BASELINE_TEXT)
            after == null || afterHours < min -> MeasuredEffect(
                metric, before, after, unit, EffectState.WAITING,
                "Measuring: ${fmt(afterHours.coerceAtMost(min), 1)} of ${fmt0(min)} hours collected",
            )
            else -> MeasuredEffect(metric, before, after, unit, EffectState.READY, "$label ${fmt(before, decimals)} → ${fmt(after, decimals)} $suffix")
        }
    }

    /** The baseline to store at apply time: idle drain over the last 7 days, batterystats totals, process count, memory. */
    fun baseline(snapshot: DiagnosticsSnapshot, samples: List<BatterySample>, activity: List<TimeRange>?): Baseline {
        val cap = DrainAnalyzer.capacityMah(snapshot.checkin?.learnedMah, snapshot.battery, snapshot.designMah)
        val now = clock.instant().epochSecond
        val from = now - BEFORE_WINDOW_S
        val sum = DrainAnalyzer.summarize(DrainAnalyzer.segments(samples.filter { it.epochS >= from }, cap, activity), cap, from, now)
        val rate = if (activity != null) sum.idle else sum.overall
        val totals = snapshot.checkin?.let { c -> c.totals((c.cpu.keys + c.uidWakelockMs.keys).filter { it >= 10_000 }.toSet()) }
        return Baseline(rate?.pctPerHour, rate?.hours ?: 0.0, totals, snapshot.meta?.active, snapshot.memory?.availableBytes)
    }

    // ---- Guided ----

    /**
     * GUIDED: records the start with the current value; the UI then opens Settings. AUTO_SLEEP stays `applied`
     * until [verifyGuided] sees the new value; AUTO_UPDATE_APPS can't be read back, so the user's word marks it `done`
     * on this guided route. Q2I's own route (UpdateControl.pauseAppUpdates, with the system connection) records `applied`.
     */
    fun startGuided(id: OptId, current: String?, baseline: Baseline): OptimizationRecord {
        require(Optimizations.def(id).kind == OptKind.GUIDED) { "$id is not a guided optimization" }
        val status = if (id == OptId.AUTO_SLEEP) RecordStatus.APPLIED else RecordStatus.DONE
        val rec = health.append(OptimizationRecord(id, status, now(), settingBefore = current, before = baseline))
        val detail = when (id) {
            OptId.AUTO_SLEEP -> "Opened Power settings to shorten Auto sleep" + (current?.toLongOrNull()?.let { " (it was ${durationText(it)})" } ?: "")
            else -> "You turned off automatic app updates; Q2I is measuring the difference"
        }
        debloat.log(LogKind.info, null, detail, LogBy.user, true)
        return rec
    }

    /** GUIDED verify after the user returns: AUTO_SLEEP is done when the new value is 15 minutes or less. */
    fun verifyGuided(id: OptId, snapshot: DiagnosticsSnapshot): OptimizationRecord? {
        if (id != OptId.AUTO_SLEEP) return null
        val rec = health.readOptimizations().current(id)?.takeIf { it.status == RecordStatus.APPLIED } ?: return null
        val live = snapshot.vrPower?.autoSleepMs ?: return null
        if (live > AUTO_SLEEP_LIMIT_MS) return null
        val done = health.append(rec.copy(status = RecordStatus.DONE, settingAfter = live.toString()))
        debloat.log(LogKind.info, null, "Auto sleep is now ${durationText(live)}", LogBy.user, true)
        return done
    }

    /** The user undid a guided change (or changed the setting back): appends a `reverted` record. */
    fun markReverted(id: OptId): OptimizationRecord? {
        val rec = health.readOptimizations().current(id)?.takeIf { it.status != RecordStatus.REVERTED } ?: return null
        val out = health.append(rec.copy(status = RecordStatus.REVERTED, revertedAt = now()))
        debloat.log(LogKind.info, null, "${Optimizations.def(id).title}: back to how it was", LogBy.user, true)
        return out
    }

    // ---- Automatic ----

    /**
     * Deep-sleeps [pkgs] through DebloatEngine.planToggle + apply, so protection and catalog limits are checked
     * again and the choice is remembered like a manual toggle. Refused packages never reach the shell.
     */
    suspend fun sleepBackground(pkgs: List<String>, userApps: Set<String>, baseline: Baseline): OptResult = guarded("Deep sleep") {
        val plans = pkgs.distinct().map { debloat.planToggle(it, ChangeKind.SLEEP, it in userApps) }
        val refused = plans.flatMap { it.skipped }.map { "${it.label}: ${it.reason}" }
        val changes = plans.flatMap { it.changes }
        if (changes.isEmpty()) {
            return@guarded OptResult(false, refused.ifEmpty { listOf("No apps selected") }.joinToString("; "), null)
        }
        // Recording the sleep replaces the user's own choice for these apps; remembered so undo can put it back.
        val choicesBefore = debloat.overrides()
        val result = debloat.apply(Plan(changes, recordOverrides = true), LogBy.user)
        if (result.error != null) return@guarded OptResult(false, result.error, null)
        val slept = result.steps.filter { it.ok }.map { it.change.pkg }
        val failed = result.steps.filterNot { it.ok }.map { "${it.change.label}: ${it.message}" } + refused
        if (slept.isEmpty()) return@guarded OptResult(false, failed.joinToString("; "), null)
        val prev = health.readOptimizations().current(OptId.SLEEP_BACKGROUND)?.takeIf { it.status == RecordStatus.APPLIED }
        val rec = health.append(
            OptimizationRecord(
                OptId.SLEEP_BACKGROUND, RecordStatus.APPLIED, prev?.appliedAt ?: now(),
                packages = (prev?.packages.orEmpty() + slept).distinct(), before = prev?.before ?: baseline,
                // The first recorded choice wins: a later run sees Q2I's own "sleep" choice, not the user's.
                overridesBefore = choicesBefore.filterKeys { it in slept } + prev?.overridesBefore.orEmpty(),
            ),
        )
        val msg = "Put ${plural(slept.size, "app")} to sleep" + if (failed.isEmpty()) "" else ". Not changed: ${failed.joinToString("; ")}"
        OptResult(failed.isEmpty(), msg, rec)
    }

    /**
     * Wakes every package of the current record (original bucket and background mode, DebloatEngine logic).
     * Woken packages go back to the user's own choice from before the optimization, or else follow the profile
     * again; no "keep on" choice is recorded.
     */
    suspend fun undoSleepBackground(): OptResult = guarded("Wake up") {
        val rec = health.readOptimizations().current(OptId.SLEEP_BACKGROUND)?.takeIf { it.status == RecordStatus.APPLIED }
            ?: return@guarded OptResult(false, "Nothing to undo", null)
        val changes = rec.packages.flatMap {
            val userApp = !DebloatEngine.isMetaPackage(it) && !Protection.isHardProtected(it)
            debloat.planToggle(it, ChangeKind.WAKE, userApp).changes
        }
        val result = debloat.apply(Plan(changes, followProfileAfter = true), LogBy.user)
        if (result.error != null) return@guarded OptResult(false, result.error, null)
        val woken = result.steps.filter { it.ok }.map { it.change.pkg }.toSet()
        for (pkg in woken) {
            val o = rec.overridesBefore[pkg] ?: continue
            val userApp = !DebloatEngine.isMetaPackage(pkg) && !Protection.isHardProtected(pkg)
            debloat.setOverride(pkg, o, userApp)
        }
        val remaining = rec.packages.filterNot { it in woken }
        val out = if (remaining.isEmpty()) health.append(rec.copy(status = RecordStatus.REVERTED, revertedAt = now()))
        else health.append(rec.copy(packages = remaining, overridesBefore = rec.overridesBefore.filterKeys { it in remaining }))
        val failed = result.steps.filterNot { it.ok }.map { "${it.change.label}: ${it.message}" }
        OptResult(remaining.isEmpty(), "Woke up ${plural(woken.size, "app")}" + if (failed.isEmpty()) "" else ". Not changed: ${failed.joinToString("; ")}", out)
    }

    /** CLEAR_CACHES: `pm trim-caches`; freed bytes = free space after − before, read by the app through [freeBytes]. */
    suspend fun clearCaches(freeBytes: suspend () -> Long?): OptResult = guarded("Clear caches") {
        val before = readFree(freeBytes)
        val r = shell.run(OptCommands.TRIM_CACHES)
        if (!r.ok) {
            debloat.log(LogKind.info, null, "Could not clear app caches: ${r.message}", LogBy.user, false)
            return@guarded OptResult(false, "Could not clear caches: ${r.message.ifBlank { "exit ${r.exitCode}" }}", null)
        }
        val after = readFree(freeBytes)
        val freed = if (before != null && after != null) (after - before).coerceAtLeast(0) else null
        val rec = health.append(OptimizationRecord(OptId.CLEAR_CACHES, RecordStatus.DONE, now(), freedBytes = freed))
        val msg = freed?.let { "Freed ${formatBytes(it)}" } ?: "Caches cleared"
        debloat.log(LogKind.info, null, "Cleared app caches: $msg", LogBy.user, true)
        OptResult(true, msg, rec)
    }

    /**
     * CLEAN_LEFTOVERS: deletes each confirmed folder, re-checked against [installedNow] (a fresh list at confirm
     * time). Refuses installed packages, invalid names and dev.q2i. The record holds only folders actually deleted.
     */
    suspend fun deleteLeftovers(items: List<CleanupItem>, installedNow: Set<String>, freeBytes: suspend () -> Long?): OptResult =
        guarded("Delete leftovers") {
            val refused = mutableListOf<String>()
            val allowed = mutableListOf<Pair<FolderSize, String>>()
            for (item in items) {
                val f = item.leftover
                when {
                    f == null -> refused += "${item.title}: not a leftover folder"
                    f.pkg in installedNow -> refused += "${f.pkg}: the app is installed"
                    else -> runCatching { OptCommands.removeFolder(f.root, f.pkg) }
                        .onSuccess { allowed += f to it }
                        .onFailure { refused += "${f.pkg}: not allowed" }
                }
            }
            if (allowed.isEmpty()) return@guarded OptResult(false, "Nothing deleted. ${refused.joinToString("; ")}", null)
            val before = readFree(freeBytes)
            val deleted = mutableListOf<FolderSize>()
            val failed = mutableListOf<String>()
            for ((f, cmd) in allowed) {
                val r = try {
                    shell.run(cmd)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ShellResult(-1, "", e.message ?: "connection lost")
                }
                val where = "Android/${f.root.dir}/${f.pkg}"
                if (r.ok) deleted += f else failed += "$where (${r.message.ifBlank { "exit ${r.exitCode}" }})"
                debloat.log(LogKind.info, f.pkg, if (r.ok) "Deleted leftover folder $where" else "Could not delete $where: ${r.message}", LogBy.user, r.ok)
            }
            val after = readFree(freeBytes)
            val measured = if (before != null && after != null) (after - before).coerceAtLeast(0) else null
            val rec = if (deleted.isEmpty()) null else health.append(
                OptimizationRecord(
                    OptId.CLEAN_LEFTOVERS, RecordStatus.DONE, now(),
                    packages = deleted.map { "${it.root.dir}/${it.pkg}" },
                    freedBytes = measured ?: deleted.sumOf { it.bytes },
                ),
            )
            val parts = listOfNotNull(
                if (deleted.isEmpty()) "Nothing deleted." else "Deleted ${plural(deleted.size, "folder")} (${formatBytes(rec?.freedBytes ?: 0)}).",
                failed.takeIf { it.isNotEmpty() }?.let { "Could not delete: ${it.joinToString(", ")}." },
                refused.takeIf { it.isNotEmpty() }?.let { "Skipped: ${it.joinToString("; ")}." },
            )
            OptResult(failed.isEmpty() && refused.isEmpty(), parts.joinToString(" "), rec)
        }

    /** CLEAN_FILES: records the result of the app-side delete (the app deletes after checking StorageScan.isDeletableSharedPath). */
    fun recordFilesDeleted(deleted: List<CleanupItem>, freedBytes: Long?): OptimizationRecord {
        val freed = freedBytes ?: deleted.sumOf { it.bytes }
        val rec = health.append(OptimizationRecord(OptId.CLEAN_FILES, RecordStatus.DONE, now(), freedBytes = freed))
        debloat.log(LogKind.info, null, "Deleted ${plural(deleted.size, "file")} (${formatBytes(freed)})", LogBy.user, true)
        return rec
    }

    /** DOZE_ALLOWLIST_OCMS (experimental): lets the headset sleep through com.oculus.ocms. */
    suspend fun applyDozeRemoval(baseline: Baseline): OptResult = guarded("Let the headset sleep") {
        val r = shell.run(OptCommands.dozeRemove(OptCommands.OCMS))
        if (!r.ok) {
            debloat.log(LogKind.info, OptCommands.OCMS, "Could not let the headset sleep through Meta's installer: ${r.message}", LogBy.user, false)
            return@guarded OptResult(false, "Could not change it: ${r.message.ifBlank { "exit ${r.exitCode}" }}", null)
        }
        val check = shell.run(DiagCommand.IDLE_WHITELIST.cmd)
        val stillListed = check.ok && OptCommands.OCMS in DiagParsers.idleWhitelist(check.stdout)
        val rec = health.append(OptimizationRecord(OptId.DOZE_ALLOWLIST_OCMS, RecordStatus.APPLIED, now(), packages = listOf(OptCommands.OCMS), before = baseline))
        debloat.log(
            LogKind.info, OptCommands.OCMS,
            "The headset now sleeps through Meta's installer" + if (stillListed) " (but it is still listed as always awake)" else "",
            LogBy.user, !stillListed,
        )
        OptResult(!stillListed, if (stillListed) "Sent, but Meta's installer is still listed as always awake." else "Done", rec)
    }

    suspend fun revertDozeRemoval(): OptResult = guarded("Undo") {
        val rec = health.readOptimizations().current(OptId.DOZE_ALLOWLIST_OCMS)?.takeIf { it.status == RecordStatus.APPLIED }
            ?: return@guarded OptResult(false, "Nothing to undo", null)
        val r = shell.run(OptCommands.dozeRestore(OptCommands.OCMS))
        debloat.log(LogKind.info, OptCommands.OCMS, if (r.ok) "Meta's installer stays awake again" else "Could not undo: ${r.message}", LogBy.user, r.ok)
        if (!r.ok) return@guarded OptResult(false, "Could not undo: ${r.message.ifBlank { "exit ${r.exitCode}" }}", null)
        OptResult(true, "Done", health.append(rec.copy(status = RecordStatus.REVERTED, revertedAt = now())))
    }

    // ---- Helpers ----

    private suspend fun guarded(what: String, block: suspend () -> OptResult): OptResult = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val msg = e.message ?: e::class.simpleName.orEmpty()
        runCatching { debloat.log(LogKind.error, null, "$what failed: $msg", LogBy.user, false) }
        OptResult(false, "$what failed: $msg", null)
    }

    private suspend fun readFree(freeBytes: suspend () -> Long?): Long? = try {
        freeBytes()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private fun now(): String = clock.instant().toString()

    companion object {
        const val AUTO_SLEEP_LIMIT_MS = 15 * 60_000L
        const val MIN_OFFENDER_MIN_PER_DAY = 2.0
        const val MAX_SLEEP = 5
        const val MIN_CACHE_BYTES = 500_000_000L
        const val MIN_FILES_BYTES = 200_000_000L
        const val MIN_LEFTOVER_BYTES = 1_000_000L
        const val CLEANUP_SHOW_S = 7 * 86_400L
        const val AFTER_DELAY_S = 30 * 60L
        const val BEFORE_WINDOW_S = 7 * 86_400L
        const val PROPS_TEXT = "Set and verified. Q2I can't measure smoothness yet."
        const val NO_BASELINE_TEXT = "Not enough battery history from before the change to compare."
        private const val OPEN_POWER = "Open Power settings"
        private val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)

        internal fun parseInstant(s: String): Instant? = runCatching { Instant.parse(s) }.getOrNull()
    }
}

// ---- Plain-language formatting shared by the engine and the report ----

/** "4 hours", "5 minutes", "1 h 30 min", "30 seconds". */
fun durationText(ms: Long): String {
    val s = ms / 1000
    return when {
        s < 60 -> plural(s.toInt(), "second")
        s % 3600 == 0L -> plural((s / 3600).toInt(), "hour")
        s < 3600 -> plural((s / 60).toInt(), "minute")
        else -> "${s / 3600} h ${(s % 3600) / 60} min"
    }
}

internal fun plural(n: Int, word: String) = if (n == 1) "1 $word" else "$n ${word}s"

/** "A", "A and B", "A, B and C". */
internal fun joinNames(names: List<String>): String = when (names.size) {
    0 -> ""
    1 -> names[0]
    else -> names.dropLast(1).joinToString(", ") + " and " + names.last()
}

internal fun fmt(v: Double, decimals: Int): String = String.format(Locale.US, "%.${decimals}f", v)
internal fun fmt0(v: Double): String = fmt(v, 0)
internal fun gb(bytes: Long): String = fmt(bytes / 1e9, 1) + " GB"
