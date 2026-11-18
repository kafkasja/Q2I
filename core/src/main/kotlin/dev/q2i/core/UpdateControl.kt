package dev.q2i.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.File
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale

@Serializable
enum class OsUpdateMode { @SerialName("off") OFF, @SerialName("paused") PAUSED, @SerialName("updating") UPDATING }

/** A component's state before Q2I changed it, as `dumpsys package` lists it for user 0. */
@Serializable
enum class ComponentState { @SerialName("default") DEFAULT, @SerialName("enabled") ENABLED, @SerialName("disabled") DISABLED }

/** updates.json. Times are ISO-8601 instants. */
@Serializable
data class UpdatesConfig(
    val schema: Int = 1,
    val osMode: OsUpdateMode = OsUpdateMode.OFF,
    val pausedSince: String? = null,
    val remindAfter: String? = null,
    val updatingSince: String? = null,
    /** Build fingerprint when Update now was pressed. */
    val updatingFromBuild: String? = null,
    val appUpdatesPaused: Boolean = false,
    /** Component -> its state before Q2I disabled it. Only names from [UpdateCommands.OCMS_AUTO_UPDATE] are acted on. */
    val components: Map<String, ComponentState> = emptyMap(),
    /** The user's choice for Meta's last updates; null = not chosen (pause and allow work as before). */
    val plan: UpdatePlan? = null,
    /** UPDATING that lasts until the build changes instead of 24 hours (opened by [UpdatePlan.WHEN_SUPPORTED]). */
    val untilNewBuild: Boolean = false,
)

@Serializable
enum class PauseServiceState {
    @SerialName("stopped") STOPPED,
    @SerialName("running") RUNNING,
    @SerialName("needs_permission") NEEDS_PERMISSION,
    @SerialName("revoked") REVOKED,
    @SerialName("error") ERROR,
}

/** update-pause-status.json, written only by the pause service. */
@Serializable
data class PauseStatus(
    val state: PauseServiceState = PauseServiceState.STOPPED,
    val since: String? = null,
    val refusedLookups: Long = 0,
    val resetConnections: Long = 0,
    val lastBlockedAt: String? = null,
    val error: String? = null,
    /** When the service wrote this status; lets a caller ignore a status written before its request. */
    val at: String? = null,
)

/**
 * updates.json and update-pause-status.json in [dir] (device-protected storage on the headset). updates.json is
 * copied to [mirrorDir] after every write for the PC scripts and never read back from there. Pass a null
 * [mirrorDir] in the pause service process: it never writes updates.json.
 */
class UpdateStore(val dir: File, private val mirrorDir: File? = null) {
    private val configFile = File(dir, CONFIG)
    private val statusFile = File(dir, STATUS)
    private val historyFile = File(dir, HISTORY)

    @Volatile
    var lastMirrorError: String? = null
        private set

    /** Null when the file and its `.bak` copy both exist-but-can't-be-parsed (the caller decides; nothing is renamed). */
    @Synchronized
    fun readConfigOrNull(): UpdatesConfig? = when (val r = readStored(configFile, UpdatesConfig.serializer())) {
        Stored.Missing -> UpdatesConfig()
        is Stored.Good -> r.value
        Stored.Damaged -> null
    }

    /** Unreadable counts as OFF: Q2I never blocks updates on a guess. */
    fun readConfig(): UpdatesConfig = readConfigOrNull() ?: UpdatesConfig()

    /**
     * Throws [StateFileDamaged] instead of writing when updates.json can't be read: overwriting it would lose
     * the recorded original state of Meta's installer components.
     */
    @Synchronized
    fun updateConfig(change: (UpdatesConfig) -> UpdatesConfig): UpdatesConfig {
        val current = readConfigOrNull() ?: throw StateFileDamaged(configFile)
        val next = change(current)
        val text = Json.encodeToString(UpdatesConfig.serializer(), next)
        writeStored(dir, configFile, text, UpdatesConfig.serializer())
        mirrorDir?.let { m ->
            lastMirrorError = runCatching { writeAtomically(m, File(m, CONFIG), text) }
                .exceptionOrNull()?.let { "Could not copy $CONFIG for PC scripts: ${it.message}" }
        }
        return next
    }

    /** update-history.json; a missing or unreadable file is empty (it only feeds "What Meta changed"). */
    @Synchronized
    fun readHistory(): UpdateHistory = parseFile(historyFile, UpdateHistory.serializer()) ?: UpdateHistory()

    @Synchronized
    fun updateHistory(change: (UpdateHistory) -> UpdateHistory): UpdateHistory {
        val next = change(readHistory())
        writeAtomically(dir, historyFile, Json.encodeToString(UpdateHistory.serializer(), next))
        return next
    }

    fun readStatus(): PauseStatus =
        if (statusFile.isFile) parse(statusFile, PauseStatus.serializer()) ?: PauseStatus() else PauseStatus()

    @Synchronized
    fun writeStatus(status: PauseStatus) =
        writeAtomically(dir, statusFile, Json.encodeToString(PauseStatus.serializer(), status))

    private fun <T> parse(file: File, s: KSerializer<T>): T? =
        runCatching { Json.decodeFromString(s, file.readText()) }.getOrNull()

    companion object {
        const val CONFIG = "updates.json"
        const val STATUS = "update-pause-status.json"
        const val HISTORY = "update-history.json"
    }
}

enum class UpdateEvent { UPDATED, WINDOW_ENDED }

/** Pure state changes for updates.json. Unparseable instants count as "due" so the safe path wins. */
object UpdatePolicy {
    val REMIND_AFTER: Duration = Duration.ofDays(30)

    /** "Stay on this version": Meta's security fixes for Quest 2 come quarterly, so one reminder per quarter. */
    val REMIND_AFTER_STAY: Duration = Duration.ofDays(90)
    val UPDATE_WINDOW: Duration = Duration.ofHours(24)

    /** A clock correction this small (network time right after Update now) doesn't end the window. */
    val CLOCK_SLACK: Duration = Duration.ofMinutes(10)

    /** Below this, uid 1061 traffic is metadata or noise, not a downloaded update. */
    const val STAGED_MIN_BYTES = 20_000_000L

    fun blocks(c: UpdatesConfig): Boolean = c.osMode == OsUpdateMode.PAUSED

    fun remindEvery(c: UpdatesConfig): Duration = if (c.plan == UpdatePlan.STAY) REMIND_AFTER_STAY else REMIND_AFTER

    fun pause(c: UpdatesConfig, now: Instant): UpdatesConfig = c.copy(
        osMode = OsUpdateMode.PAUSED,
        pausedSince = now.toString(),
        remindAfter = now.plus(remindEvery(c)).toString(),
        updatingSince = null,
        updatingFromBuild = null,
        untilNewBuild = false,
    )

    fun resume(c: UpdatesConfig): UpdatesConfig = c.copy(
        osMode = OsUpdateMode.OFF, pausedSince = null, remindAfter = null, updatingSince = null, updatingFromBuild = null,
        untilNewBuild = false,
    )

    /** Records [plan]; while paused, the next reminder follows the plan's interval. */
    fun choosePlan(c: UpdatesConfig, plan: UpdatePlan, now: Instant): UpdatesConfig {
        val next = c.copy(plan = plan)
        return if (next.osMode == OsUpdateMode.PAUSED) next.copy(remindAfter = now.plus(remindEvery(next)).toString()) else next
    }

    /** PAUSED -> UPDATING until the build changes (the plan found a supported newer version). */
    fun openUntilNewBuild(c: UpdatesConfig, now: Instant, build: String): UpdatesConfig =
        if (c.osMode != OsUpdateMode.PAUSED) c
        else c.copy(osMode = OsUpdateMode.UPDATING, updatingSince = now.toString(), updatingFromBuild = build, untilNewBuild = true)

    /** Only from PAUSED; anything else is returned unchanged. */
    fun updateNow(c: UpdatesConfig, now: Instant, build: String): UpdatesConfig =
        if (c.osMode != OsUpdateMode.PAUSED) c
        else c.copy(osMode = OsUpdateMode.UPDATING, updatingSince = now.toString(), updatingFromBuild = build)

    fun snooze(c: UpdatesConfig, now: Instant): UpdatesConfig =
        if (c.osMode != OsUpdateMode.PAUSED) c else c.copy(remindAfter = now.plus(remindEvery(c)).toString())

    fun reminderDue(c: UpdatesConfig, now: Instant): Boolean {
        if (c.osMode != OsUpdateMode.PAUSED) return false
        val at = c.remindAfter?.let(::instant) ?: return true
        return !now.isBefore(at)
    }

    /**
     * When the Update now window ends, or null when not UPDATING, the start time can't be read, or the window
     * lasts until the build changes ([UpdatesConfig.untilNewBuild]).
     */
    fun windowEndsAt(c: UpdatesConfig): Instant? =
        if (c.osMode != OsUpdateMode.UPDATING || c.untilNewBuild) null else c.updatingSince?.let(::instant)?.plus(UPDATE_WINDOW)

    /**
     * UPDATING ends when the build changed (an update was installed) or the window is over. A window that lasts
     * until the build changes needs a recorded build; without one it ends at once (the safe path).
     */
    fun settle(c: UpdatesConfig, now: Instant, build: String): Pair<UpdatesConfig, UpdateEvent?> {
        if (c.osMode != OsUpdateMode.UPDATING) return c to null
        if (c.updatingFromBuild != null && c.updatingFromBuild != build) return pause(c, now) to UpdateEvent.UPDATED
        // The clock went back past the window's start (a lost time, a manual change): the 24 hours can't be counted,
        // so the window ends (the safe path) instead of lasting until the clock catches up.
        val since = c.updatingSince?.let(::instant)
        if (since != null && now.isBefore(since.minus(CLOCK_SLACK))) return pause(c, now) to UpdateEvent.WINDOW_ENDED
        if (c.untilNewBuild) return if (c.updatingFromBuild != null) c to null else pause(c, now) to UpdateEvent.WINDOW_ENDED
        val end = windowEndsAt(c)
        if (end == null || !now.isBefore(end)) return pause(c, now) to UpdateEvent.WINDOW_ENDED
        return c to null
    }

    fun pausedDays(c: UpdatesConfig, now: Instant): Long? =
        c.pausedSince?.let(::instant)?.let { Duration.between(it, now).toDays().coerceAtLeast(0) }

    fun instant(s: String): Instant? = runCatching { Instant.parse(s) }.getOrNull()
}

/** Every shell command update control issues. Nothing from a file or the UI reaches a command line. */
object UpdateCommands {
    const val UPDATER = "com.oculus.updater"
    const val OCMS = "com.oculus.ocms"

    /** AID_OTA_UPDATE: update_engine tags its payload downloads with this uid. */
    const val OTA_UID = 1061

    val OCMS_AUTO_UPDATE: List<String> = listOf(
        "com.oculus.ocms/.updates.auto.AutoUpdateJobService",
        "com.oculus.ocms/.updates.auto.AutoUpdateWhenChargingJobService",
        "com.oculus.ocms/.updates.auto.AutoUpdateOnScreenOffAlarmReceiver",
    )
    private val componentName = Regex("""^com\.oculus\.ocms/\.[A-Za-z0-9_.]+$""")

    fun requireKnown(component: String): String {
        require(component in OCMS_AUTO_UPDATE && componentName.matches(component)) { "Not an allowed component: $component" }
        return component
    }

    fun disable(component: String) = "pm disable --user 0 ${requireKnown(component)}"
    fun enable(component: String) = "pm enable --user 0 ${requireKnown(component)}"
    fun defaultState(component: String) = "pm default-state --user 0 ${requireKnown(component)}"

    /** Puts a component back to [original]; null when nothing needs to run. */
    fun restore(component: String, original: ComponentState): String? = when (original) {
        ComponentState.DEFAULT -> defaultState(component)
        ComponentState.ENABLED -> enable(component)
        ComponentState.DISABLED -> null
    }

    const val OCMS_DUMP = "dumpsys package $OCMS"

    /** Every installed package (disabled ones too), as `package:<name>` lines. */
    const val LIST_ALL_PACKAGES = "pm list packages"

    /** Runs the updater's check job now (job id 1, seen in dumpsys jobscheduler on v210). */
    const val RUN_UPDATE_CHECK = "cmd jobscheduler run -f $UPDATER 1"
    const val NETSTATS_UID = "dumpsys netstats --full --uid"
    const val ALLOW_VPN = "cmd appops set dev.q2i ACTIVATE_VPN allow"
}

object UpdateParsers {
    private val identRow = Regex("""\buid=(-?\d+) set=\S+ tag=0x0\b""")
    private val bucketDuration = Regex("""bucketDuration=(\d+)""")
    private val bucketStart = Regex("""\bst=(\d+)""")
    private val bucketRx = Regex("""\brb=(\d+)""")

    /**
     * `dumpsys package com.oculus.ocms` → state of each [UpdateCommands.OCMS_AUTO_UPDATE] component for user 0.
     * Lists under `disabledComponents:` / `enabledComponents:` hold full class names, one per line, indented deeper
     * than the header. Components in neither list are DEFAULT. Returns null when no `User 0:` block is found.
     *
     * Android 14 prints `<library> overlay paths:` lines at column 0 inside the user block (seen on Horizon OS
     * v210); they are skipped so they don't end the block early.
     */
    fun componentStates(dump: String): Map<String, ComponentState>? {
        val lines = dump.lines()
        val user = lines.indexOfFirst { it.trimStart().startsWith("User 0:") }
        if (user < 0) return null
        val userIndent = indent(lines[user])
        val disabled = mutableSetOf<String>()
        val enabled = mutableSetOf<String>()
        var target: MutableSet<String>? = null
        var headerIndent = 0
        for (line in lines.drop(user + 1)) {
            if (line.isBlank()) continue
            val t = line.trim()
            if (t.endsWith("overlay paths:")) { target = null; continue }
            val ind = indent(line)
            if (ind <= userIndent) break
            when {
                t == "disabledComponents:" -> { target = disabled; headerIndent = ind }
                t == "enabledComponents:" -> { target = enabled; headerIndent = ind }
                target != null && ind > headerIndent -> target.add(t)
                else -> target = null
            }
        }
        return UpdateCommands.OCMS_AUTO_UPDATE.associateWith { c ->
            when (UpdateCommands.OCMS + c.substringAfter('/')) {
                in disabled -> ComponentState.DISABLED
                in enabled -> ComponentState.ENABLED
                else -> ComponentState.DEFAULT
            }
        }
    }

    /**
     * `dumpsys netstats --full --uid` → bytes received by [uid] in buckets that end after [sinceEpochS], summed over
     * all networks, `tag=0x0` rows only (tagged rows repeat the same bytes). Only the `UID stats:` section is read.
     * Returns null when that section is missing (format changed).
     */
    fun rxBytesSince(dump: String, uid: Int, sinceEpochS: Long): Long? {
        val lines = dump.lines()
        val start = lines.indexOfFirst { it.trim() == "UID stats:" && !it[0].isWhitespace() }
        if (start < 0) return null
        var inUid = false
        var duration = 0L
        var total = 0L
        for (line in lines.drop(start + 1)) {
            if (line.isNotEmpty() && !line[0].isWhitespace()) break // next section, e.g. "UID tag stats:"
            val t = line.trim()
            when {
                t.startsWith("ident=") -> inUid = identRow.find(t)?.groupValues?.get(1) == uid.toString()
                inUid && t.startsWith("NetworkStatsHistory:") ->
                    duration = bucketDuration.find(t)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                inUid && t.startsWith("st=") -> {
                    val st = bucketStart.find(t)?.groupValues?.get(1)?.toLongOrNull() ?: continue
                    val rb = bucketRx.find(t)?.groupValues?.get(1)?.toLongOrNull() ?: continue
                    if (st + duration > sinceEpochS) total += rb
                }
            }
        }
        return total
    }

    private fun indent(s: String) = s.length - s.trimStart().length
}

data class AppUpdateState(val components: Map<String, ComponentState>) {
    /** Paused = every auto-update component is disabled. */
    val paused: Boolean get() = UpdateCommands.OCMS_AUTO_UPDATE.all { components[it] == ComponentState.DISABLED }
}

/**
 * System-update pause bookkeeping and app auto-update control. The VPN itself is started and stopped by the app
 * (it reads updates.json); this class only changes the config, the ocms components, and the records. One action at a
 * time ([lock]); every action logs and returns an [OptResult], never throws (except cancellation).
 */
class UpdateControl(
    private val shell: Shell,
    val store: UpdateStore,
    private val debloat: DebloatEngine,
    private val health: HealthStore,
    private val clock: Clock,
) {
    private val lock = Mutex()

    fun config(): UpdatesConfig = store.readConfig()

    /**
     * Pauses system updates. [plan] records the user's choice in the same write; null keeps the current plan,
     * except that "Always update" becomes "Stay on this version" (pausing contradicts it).
     */
    suspend fun pauseOs(baseline: Baseline, plan: UpdatePlan? = null): OptResult = guarded("Pause system updates") {
        val c = store.updateConfig {
            val p = plan ?: if (it.plan == UpdatePlan.ALWAYS) UpdatePlan.STAY else it.plan
            UpdatePolicy.pause(it.copy(plan = p), now())
        }
        val rec = health.append(
            OptimizationRecord(
                OptId.PAUSE_OS_UPDATES, RecordStatus.APPLIED, now().toString(),
                packages = listOf(UpdateCommands.UPDATER), before = baseline,
            ),
        )
        debloat.log(LogKind.info, UpdateCommands.UPDATER, "Paused system updates (reminder on ${day(c.remindAfter)})", LogBy.user, true)
        OptResult(true, "System updates are paused", rec)
    }

    /** Allows updates. By the user that means "Always update"; Restore everything forgets the plan. */
    suspend fun resumeOs(by: LogBy = LogBy.user): OptResult = guarded("Allow system updates") {
        store.updateConfig { UpdatePolicy.resume(it).copy(plan = if (by == LogBy.restore) null else UpdatePlan.ALWAYS) }
        val rec = health.readOptimizations().current(OptId.PAUSE_OS_UPDATES)?.takeIf { it.status == RecordStatus.APPLIED }
            ?.let { health.append(it.copy(status = RecordStatus.REVERTED, revertedAt = now().toString())) }
        debloat.log(LogKind.info, UpdateCommands.UPDATER, "System updates are allowed again", by, true)
        OptResult(true, "Meta can install system updates again", rec)
    }

    /**
     * PAUSED -> UPDATING (config only). The app then stops the tunnel and, with the bridge, calls [requestCheck].
     * First records Meta's package list (bridge), so "What Meta changed" can compare after the update.
     */
    suspend fun updateNow(build: String, vros: Int? = null): OptResult = guarded("Update now") {
        if (store.readConfig().osMode != OsUpdateMode.PAUSED) return@guarded OptResult(false, "System updates aren't paused", null)
        val recorded = trackBuildLocked(build, vros, fresh = true, by = LogBy.user) != null
        val c = store.updateConfig { UpdatePolicy.updateNow(it, now(), build) }
        val until = "Updates allowed until ${time(UpdatePolicy.windowEndsAt(c))}"
        debloat.log(LogKind.info, UpdateCommands.UPDATER, until + if (recorded) "" else NO_LIST, LogBy.user, true)
        OptResult(true, until, null)
    }

    /**
     * Records the plan. Only the config changes: pausing or allowing (VPN, consent) is the caller's step, before
     * or after this.
     */
    suspend fun choosePlan(plan: UpdatePlan): OptResult = guarded("Choose update plan") {
        store.updateConfig { UpdatePolicy.choosePlan(it, plan, now()) }
        debloat.log(LogKind.info, UpdateCommands.UPDATER, "Update plan: ${planText(plan)}", LogBy.user, true)
        OptResult(true, "Update plan: ${planText(plan)}", null)
    }

    /**
     * "Update when Q2I supports it": when paused and a bundled catalog covers a newer Horizon OS version ([target],
     * from [UpdatePlanner.supportedTarget]), records the package list and lets updates through until the build
     * changes. True when it opened the window; the app then stops the tunnel.
     */
    suspend fun followPlan(build: String, vros: Int?, target: Int?, by: LogBy): Boolean = lock.withLock {
        try {
            if (!UpdatePlanner.shouldOpen(store.readConfig(), target)) return@withLock false
            val recorded = trackBuildLocked(build, vros, fresh = true, by = by) != null
            store.updateConfig { UpdatePolicy.openUntilNewBuild(it, now(), build) }
            val name = SupportTimeline.versionName(target) ?: "a newer version"
            debloat.log(
                LogKind.info, UpdateCommands.UPDATER,
                "Q2I is ready for Horizon OS $name, so system updates are allowed until the next one is installed" +
                    if (recorded) "" else NO_LIST,
                by, true,
            )
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            runCatching { debloat.log(LogKind.error, UpdateCommands.UPDATER, "Update plan failed: ${e.message}", by, false) }
            false
        }
    }

    /**
     * Keeps update-history.json in step with the installed build (bridge). With no list yet, or [fresh], records the
     * current list. When the build changed since the recorded list, compares Meta's packages, stores the result as
     * the last changes and records the new list. Returns the changes found by this call (null otherwise or on failure).
     */
    suspend fun trackBuild(build: String, vros: Int?, fresh: Boolean = false): MetaChanges? = lock.withLock {
        try {
            if (trackBuildLocked(build, vros, fresh, LogBy.drift)?.second == true) store.readHistory().lastChanges else null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /** The user has read "What Meta changed". */
    fun dismissChanges() {
        store.updateHistory { h -> h.copy(lastChanges = h.lastChanges?.copy(seen = true)) }
    }

    /** Null when the list could not be read; otherwise the list now on file and whether a build change was found. */
    private suspend fun trackBuildLocked(build: String, vros: Int?, fresh: Boolean, by: LogBy): Pair<PackageListSnapshot, Boolean>? {
        val old = store.readHistory().snapshot
        if (!fresh && old != null && old.build == build) return old to false
        val current = readPackageList(build, vros) ?: return null
        if (old != null && old.build != build) {
            val changes = PackageDiff.between(old, current, now().toString())
            store.updateHistory { it.copy(snapshot = current, lastChanges = changes) }
            debloat.log(LogKind.info, UpdateCommands.UPDATER, changesText(changes), by, true)
            return current to true
        }
        store.updateHistory { it.copy(snapshot = current) }
        return current to false
    }

    private suspend fun readPackageList(build: String, vros: Int?): PackageListSnapshot? {
        val all = runShell(UpdateCommands.LIST_ALL_PACKAGES)?.takeIf { it.ok } ?: return null
        val installed = Parsers.disabledPackages(all.stdout) // the same `package:<name>` lines
        if (installed.isEmpty()) return null // an empty read is never a real package list
        val disabled = try {
            debloat.disabledPackages()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return null
        }
        return PackageListSnapshot(build, vros, now().toString(), installed.sorted(), disabled.sorted())
    }

    /** Bridge: runs the updater's check job now. Call only after the tunnel is down. */
    suspend fun requestCheck(): OptResult = guarded("Check for updates") {
        val r = shell.run(UpdateCommands.RUN_UPDATE_CHECK)
        if (r.ok) debloat.log(LogKind.info, UpdateCommands.UPDATER, "Asked Meta's updater to check now", LogBy.user, true)
        else debloat.log(LogKind.error, UpdateCommands.UPDATER, "Could not start the check: ${r.message}", LogBy.user, false)
        OptResult(r.ok, if (r.ok) "Checking for updates…" else "Press Check for updates on the next page.", null)
    }

    /** UPDATING -> PAUSED early ("Pause now"). */
    suspend fun pauseNow(): OptResult = guarded("Pause now") {
        store.updateConfig { if (it.osMode == OsUpdateMode.UPDATING) UpdatePolicy.pause(it, now()) else it }
        debloat.log(LogKind.info, UpdateCommands.UPDATER, "System updates are paused again", LogBy.user, true)
        OptResult(true, "System updates are paused", null)
    }

    suspend fun snoozeReminder(): OptResult = guarded("Remind me later") {
        val c = store.updateConfig { UpdatePolicy.snooze(it, now()) }
        OptResult(true, "Q2I will remind you on ${day(c.remindAfter)}", null)
    }

    /** Called at boot and on every refresh. Returns the event that changed the mode, if any. */
    suspend fun settle(build: String, by: LogBy): UpdateEvent? = lock.withLock {
        val (next, event) = UpdatePolicy.settle(store.readConfig(), now(), build)
        if (event == null) return@withLock null // nothing changed: no write, no mirror copy
        store.updateConfig { c -> if (c.osMode == OsUpdateMode.UPDATING) next else c }
        when (event) {
            UpdateEvent.UPDATED -> debloat.log(LogKind.info, UpdateCommands.UPDATER, "System updated; system updates are paused again", by, true)
            UpdateEvent.WINDOW_ENDED -> debloat.log(LogKind.info, UpdateCommands.UPDATER, "No update was installed within 24 hours; system updates are paused again", by, true)
        }
        event
    }

    /** Bytes update_engine downloaded since the pause (or Update now) started. Null without a pause, the bridge, or a parsable dump. */
    suspend fun downloadedWhilePaused(): Long? {
        val c = store.readConfig()
        val since = when (c.osMode) {
            OsUpdateMode.PAUSED -> c.pausedSince
            OsUpdateMode.UPDATING -> c.updatingSince
            OsUpdateMode.OFF -> null
        }?.let(UpdatePolicy::instant) ?: return null
        val r = runShell(UpdateCommands.NETSTATS_UID) ?: return null
        if (!r.ok) return null
        return UpdateParsers.rxBytesSince(r.stdout, UpdateCommands.OTA_UID, since.epochSecond)
    }

    /** Null when the shell fails or the dump can't be read. */
    suspend fun readAppUpdates(): AppUpdateState? {
        val r = runShell(UpdateCommands.OCMS_DUMP) ?: return null
        if (!r.ok) return null
        return UpdateParsers.componentStates(r.stdout)?.let(::AppUpdateState)
    }

    /**
     * Saves each component's original state first (so a crash mid-way can still be undone), then disables each one,
     * then verifies with a fresh dump. Partial success is reported and kept (undo restores what was changed).
     */
    suspend fun pauseAppUpdates(baseline: Baseline): OptResult = guarded("Pause app updates") {
        val before = readAppUpdates() ?: return@guarded OptResult(false, "Could not read Meta's installer state", null)
        val newlyRecorded = before.components.keys - store.readConfig().components.keys
        // Right side wins: an original recorded by an earlier, interrupted pause is kept.
        store.updateConfig { c -> c.copy(components = before.components + c.components) }
        val failed = UpdateCommands.OCMS_AUTO_UPDATE
            .filter { before.components[it] != ComponentState.DISABLED }
            .mapNotNull { comp ->
                val r = runShell(UpdateCommands.disable(comp))
                when {
                    r == null -> comp to "connection lost"
                    !r.ok -> comp to r.message
                    else -> null
                }
            }
        val after = readAppUpdates()
        val ok = after?.paused == true
        // Paused (for undo and drift) as soon as Q2I changed at least one component; an unknown after-state counts as changed.
        val changedAny = after == null || UpdateCommands.OCMS_AUTO_UPDATE.any {
            after.components[it] == ComponentState.DISABLED && before.components[it] != ComponentState.DISABLED
        }
        store.updateConfig { c ->
            if (changedAny) c.copy(appUpdatesPaused = true) else c.copy(components = c.components - newlyRecorded)
        }
        val rec = if (ok && changedAny) {
            health.append(
                OptimizationRecord(
                    OptId.AUTO_UPDATE_APPS, RecordStatus.APPLIED, now().toString(),
                    packages = listOf(UpdateCommands.OCMS), before = baseline,
                ),
            )
        } else null
        val detail = when {
            ok -> "Paused automatic app updates; the Store still installs and updates apps when you ask"
            failed.isEmpty() -> "Could not confirm that automatic app updates are paused"
            else -> "Could not pause every automatic app update: " +
                failed.joinToString("; ") { "${it.first.substringAfterLast('.')}: ${it.second}" }
        }
        debloat.log(if (ok) LogKind.info else LogKind.error, UpdateCommands.OCMS, detail, LogBy.user, ok)
        OptResult(ok, if (ok) "Automatic app updates are off" else detail, rec)
    }

    /**
     * Puts every recorded component back to its original state and forgets the ones that worked. App updates count
     * as not paused afterwards even when some failed (that is what the user asked for, and drift must not switch the
     * restored ones off again); the failed ones stay recorded so a later resume or Restore everything retries them.
     */
    suspend fun resumeAppUpdates(by: LogBy = LogBy.user): OptResult = guarded("Turn app updates back on") {
        val recorded = store.readConfig().components
        val results = recorded.map { (comp, orig) ->
            // An unknown name in the file is dropped, never run.
            if (comp !in UpdateCommands.OCMS_AUTO_UPDATE) return@map comp to true
            val cmd = UpdateCommands.restore(comp, orig) ?: return@map comp to true
            comp to (runShell(cmd)?.ok == true)
        }
        val done = results.filter { it.second }.map { it.first }.toSet()
        val ok = done.size == results.size
        store.updateConfig { c -> c.copy(appUpdatesPaused = false, components = c.components - done) }
        if (ok) {
            health.readOptimizations().current(OptId.AUTO_UPDATE_APPS)?.takeIf { it.status == RecordStatus.APPLIED }
                ?.let { health.append(it.copy(status = RecordStatus.REVERTED, revertedAt = now().toString())) }
        }
        debloat.log(
            if (ok) LogKind.info else LogKind.error, UpdateCommands.OCMS,
            if (ok) "Automatic app updates are on again" else "Could not turn every automatic app update back on", by, ok,
        )
        OptResult(ok, if (ok) "Automatic app updates are on" else "Some parts could not be turned back on. See Settings > Activity.", null)
    }

    /**
     * Components Meta switched back on while app updates are paused (empty when not paused or unreadable). Only
     * components with a recorded original state count: Q2I never disables one it could not put back.
     */
    suspend fun appUpdateDrift(): List<String> {
        val c = store.readConfig()
        if (!c.appUpdatesPaused) return emptyList()
        val s = readAppUpdates() ?: return emptyList()
        return UpdateCommands.OCMS_AUTO_UPDATE.filter { it in c.components && s.components[it] != ComponentState.DISABLED }
    }

    /** Disables [items] again; only components still recorded in updates.json (so undo can put them back). */
    suspend fun reapplyAppUpdates(items: List<String>, by: LogBy): OptResult = guarded("Re-apply app update pause") {
        val c = store.readConfig()
        if (!c.appUpdatesPaused) return@guarded OptResult(true, "App updates aren't paused", null)
        val failed = items.filter { it in c.components }.filter { runShell(UpdateCommands.disable(it))?.ok != true }
        debloat.log(
            LogKind.drift, UpdateCommands.OCMS,
            "Meta switched automatic app updates back on; " + if (failed.isEmpty()) "turned them off again" else "could not turn them all off",
            by, failed.isEmpty(),
        )
        OptResult(failed.isEmpty(), if (failed.isEmpty()) "Done" else "Could not turn them all off", null)
    }

    /** Restore everything: allow system updates and turn app updates back on. Not [guarded]: each step takes the lock. */
    suspend fun restoreAll(): OptResult {
        val os = if (store.readConfig().osMode != OsUpdateMode.OFF) resumeOs(LogBy.restore) else OptResult(true, "Done", null)
        val apps = if (store.readConfig().components.isNotEmpty()) resumeAppUpdates(LogBy.restore) else OptResult(true, "Done", null)
        val failed = listOf(os, apps).firstOrNull { !it.ok }
        return OptResult(failed == null, failed?.message ?: "Done", null)
    }

    /** Runs [cmd]; a lost connection (any non-cancellation exception) is null. */
    private suspend fun runShell(cmd: String): ShellResult? = try {
        shell.run(cmd)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private suspend fun guarded(what: String, block: suspend () -> OptResult): OptResult = lock.withLock {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = e.message ?: e::class.simpleName.orEmpty()
            runCatching { debloat.log(LogKind.error, null, "$what failed: $msg", LogBy.user, false) }
            OptResult(false, "$what failed: $msg", null)
        }
    }

    private fun now(): Instant = clock.instant()

    private fun planText(p: UpdatePlan) = when (p) {
        UpdatePlan.STAY -> "stay on this version"
        UpdatePlan.WHEN_SUPPORTED -> "update when Q2I supports the new version"
        UpdatePlan.ALWAYS -> "always update"
    }

    private fun changesText(c: MetaChanges): String {
        val from = SupportTimeline.versionName(c.fromVros) ?: "the old build"
        val to = SupportTimeline.versionName(c.toVros) ?: "a new build"
        val parts = listOfNotNull(
            c.added.size.takeIf { it > 0 }?.let { "$it Meta apps added" },
            c.removed.size.takeIf { it > 0 }?.let { "$it removed" },
            c.reEnabled.size.takeIf { it > 0 }?.let { "$it switched back on" },
            c.turnedOff.size.takeIf { it > 0 }?.let { "$it switched off" },
        )
        return "Horizon OS changed from $from to $to: " + if (parts.isEmpty()) "no changes to Meta's apps" else parts.joinToString(", ")
    }
    private fun day(iso: String?): String =
        iso?.let(UpdatePolicy::instant)?.let { DAY.withZone(clock.zone).format(it) } ?: "?"
    private fun time(at: Instant?): String = at?.let { DAY_TIME.withZone(clock.zone).format(it) } ?: "?"

    private companion object {
        val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)
        val DAY_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM HH:mm", Locale.ENGLISH)
        const val NO_LIST = " (Q2I couldn't record Meta's app list first, so it can't show what the update changes)"
    }
}
