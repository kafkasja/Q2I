package dev.q2i.core

import java.time.Clock

enum class ChangeKind { DISABLE, ENABLE, SLEEP, WAKE }

data class Change(
    val pkg: String,
    val label: String,
    val kind: ChangeKind,
    val reason: String,
    val risk: Risk,
    val breaks: String = "",
    /** A third-party app the user installed; these may be deep-slept without a catalog entry. */
    val userApp: Boolean = false,
)

data class Skip(val pkg: String, val label: String, val reason: String)

/** A dry-run: nothing happens until it is passed to [DebloatEngine.apply]. */
data class Plan(val changes: List<Change>, val skipped: List<Skip> = emptyList(), val profile: Profile? = null) {
    val isEmpty: Boolean get() = changes.isEmpty()
}

data class StepResult(val change: Change, val ok: Boolean, val message: String)

data class ApplyResult(val steps: List<StepResult>, val error: String? = null) {
    val ok: Boolean get() = error == null && steps.all { it.ok }
}

data class DriftItem(val pkg: String, val label: String, val expected: ChangeKind, val actual: String)

class ShellFailure(cmd: String, result: ShellResult) :
    Exception("$cmd: ${result.message.ifBlank { "exit ${result.exitCode}" }}")

class DebloatEngine(
    private val shell: Shell,
    private val catalog: Catalog?,
    private val store: StateStore,
    private val osBuild: String,
    private val clock: Clock = Clock.systemUTC(),
) {
    private fun label(pkg: String) = catalog?.get(pkg)?.label ?: pkg

    // ---- Reading device state ----

    suspend fun disabledPackages(): Set<String> {
        val r = shell.run(Commands.LIST_DISABLED)
        if (r.exitCode != 0) throw ShellFailure(Commands.LIST_DISABLED, r)
        return Parsers.disabledPackages(r.stdout)
    }

    suspend fun readState(pkg: String, disabled: Set<String>): PackageState {
        val bucket = shell.run(Commands.getBucket(pkg)).takeIf { it.ok }?.let { Parsers.standbyBucket(it.stdout) }
        val mode = shell.run(Commands.getRunAnyInBackground(pkg)).takeIf { it.ok }
            ?.let { Parsers.runAnyInBackground(it.stdout) } ?: "default"
        return PackageState(enabled = pkg !in disabled, bucket = bucket, runAnyInBackground = mode)
    }

    /** Names of running processes, or null if the shell could not list them. */
    suspend fun processes(): List<String>? {
        val r = shell.run(Commands.LIST_PROCESSES)
        return if (r.ok) Parsers.processes(r.stdout) else null
    }

    // ---- Planning ----

    fun planProfile(profile: Profile, installed: Set<String>, applied: Applied = store.readApplied()): Plan {
        val cat = catalog ?: return Plan(emptyList(), listOf(Skip("*", "Catalog", NO_CATALOG)), profile)
        val changes = mutableListOf<Change>()
        val skipped = mutableListOf<Skip>()
        for (e in cat.entries.sortedBy { it.label.lowercase() }) {
            if (e.id !in installed) continue
            val disabled = e.id in applied.disabled
            val sleeping = e.id in applied.sleeping
            var target = e.actionFor(profile)
            if (target != ProfileAction.KEEP && cat.isProtected(e.id)) {
                skipped += Skip(e.id, e.label, PROTECTED)
                continue
            }
            if (target == ProfileAction.DISABLE && !cat.canDisable(e.id)) {
                target = if (cat.canSleep(e.id)) ProfileAction.SLEEP else ProfileAction.KEEP
            }
            if (target == ProfileAction.SLEEP && !cat.canSleep(e.id)) target = ProfileAction.KEEP
            fun add(kind: ChangeKind, why: String) {
                changes += Change(e.id, e.label, kind, why, e.risk, e.breaks)
            }
            when (target) {
                ProfileAction.DISABLE -> if (!disabled) {
                    if (sleeping) add(ChangeKind.WAKE, "${profile.title}: turned off instead of sleeping")
                    add(ChangeKind.DISABLE, "${profile.title} turns this off. ${e.description}".trim())
                }
                ProfileAction.SLEEP -> if (!sleeping) {
                    if (disabled) add(ChangeKind.ENABLE, "${profile.title}: deep sleep instead of off")
                    add(ChangeKind.SLEEP, "${profile.title} stops this running in the background. ${e.description}".trim())
                }
                ProfileAction.KEEP -> {
                    if (disabled) add(ChangeKind.ENABLE, "${profile.title} keeps this on")
                    if (sleeping) add(ChangeKind.WAKE, "${profile.title} lets this run normally")
                }
            }
        }
        return Plan(changes, skipped, profile)
    }

    /** A plan for one individual toggle. Undo actions (enable / wake) are always allowed. */
    fun planToggle(pkg: String, kind: ChangeKind, userApp: Boolean = false): Plan {
        val e = catalog?.get(pkg)
        val label = e?.label ?: pkg
        val reason = when (kind) {
            ChangeKind.DISABLE -> "Turned off by you"
            ChangeKind.ENABLE -> "Turned back on by you"
            ChangeKind.SLEEP -> "Put into deep sleep by you"
            ChangeKind.WAKE -> "Woken up by you"
        }
        val change = Change(pkg, label, kind, reason, e?.risk ?: Risk.LOW, e?.breaks.orEmpty(), userApp)
        val refusal = refusal(change)
        return if (refusal == null) Plan(listOf(change)) else Plan(emptyList(), listOf(Skip(pkg, label, refusal)))
    }

    /** Why a change is not allowed, or null. Checked again for every step at apply time. */
    fun refusal(c: Change): String? {
        if (c.kind == ChangeKind.ENABLE || c.kind == ChangeKind.WAKE) return null
        if (Protection.isHardProtected(c.pkg)) return PROTECTED
        if (c.kind == ChangeKind.SLEEP && c.userApp && !isMetaPackage(c.pkg)) return null
        val cat = catalog ?: return NO_CATALOG
        return when {
            cat.isProtected(c.pkg) -> PROTECTED
            c.kind == ChangeKind.DISABLE && !cat.canDisable(c.pkg) -> "The catalog does not allow turning this off"
            c.kind == ChangeKind.SLEEP && !cat.canSleep(c.pkg) -> "The catalog does not allow deep sleep for this"
            else -> null
        }
    }

    // ---- Applying ----

    suspend fun apply(plan: Plan, by: LogBy): ApplyResult {
        if (plan.isEmpty) return ApplyResult(emptyList())
        try {
            ensureSnapshot(plan.changes.map { it.pkg }.toSet())
        } catch (e: ShellFailure) {
            log(LogKind.error, null, "Nothing changed: could not take a snapshot first (${e.message})", by, false)
            return ApplyResult(emptyList(), "Could not take a snapshot first: ${e.message}")
        }
        val snapshot = store.readSnapshot()
        val steps = plan.changes.map { c ->
            val refusal = refusal(c)
            val result = if (refusal != null) StepResult(c, false, refusal) else execute(c, snapshot?.packages?.get(c.pkg))
            log(c.kind.logKind, c.pkg, if (result.ok) c.reason else result.message, by, result.ok)
            result
        }
        if (plan.profile != null) store.updateApplied { it.copy(profile = plan.profile.id) }
        return ApplyResult(steps)
    }

    private suspend fun execute(c: Change, original: PackageState?): StepResult {
        val cmds = when (c.kind) {
            ChangeKind.DISABLE -> listOf(Commands.disable(c.pkg))
            ChangeKind.ENABLE -> listOf(Commands.enable(c.pkg))
            ChangeKind.SLEEP -> listOf(
                Commands.setBucket(c.pkg, Buckets.RESTRICTED),
                Commands.setRunAnyInBackground(c.pkg, "ignore"),
            )
            ChangeKind.WAKE -> wakeCommands(c.pkg, original)
        }
        for (cmd in cmds) {
            val r = shell.run(cmd)
            if (!r.ok) return StepResult(c, false, r.message.ifBlank { "Command failed (exit ${r.exitCode})" })
        }
        store.updateApplied { a ->
            when (c.kind) {
                ChangeKind.DISABLE -> a.copy(disabled = (a.disabled + c.pkg).distinct())
                ChangeKind.ENABLE -> a.copy(disabled = a.disabled - c.pkg)
                ChangeKind.SLEEP -> a.copy(sleeping = (a.sleeping + c.pkg).distinct())
                ChangeKind.WAKE -> a.copy(sleeping = a.sleeping - c.pkg)
            }
        }
        return StepResult(c, true, "Done")
    }

    /** Wake = put back the original bucket and background mode. */
    private fun wakeCommands(pkg: String, original: PackageState?): List<String> {
        val bucket = original?.bucket?.takeIf { Buckets.isSettable(it) && it != Buckets.RESTRICTED } ?: Buckets.ACTIVE
        val mode = original?.runAnyInBackground?.takeIf { it != "ignore" } ?: "default"
        return listOf(Commands.setBucket(pkg, bucket), Commands.setRunAnyInBackground(pkg, mode))
    }

    /** Records the original state of [pkgs] not in the snapshot yet. Existing entries are never overwritten. */
    suspend fun ensureSnapshot(pkgs: Set<String>) {
        val existing = store.readSnapshot()
        val missing = pkgs - existing?.packages?.keys.orEmpty()
        if (missing.isEmpty()) return
        val disabled = disabledPackages()
        val states = missing.sorted().associateWith { readState(it, disabled) }
        val base = existing ?: Snapshot(takenAt = clock.instant().toString(), osBuild = osBuild)
        store.writeSnapshot(base.copy(packages = base.packages + states))
    }

    // ---- Restoring ----

    /** Puts one package back exactly as the snapshot recorded it. */
    suspend fun restoreOne(pkg: String, by: LogBy = LogBy.restore): StepResult {
        val original = store.readSnapshot()?.packages?.get(pkg)
        val kind = if (original?.enabled == false) ChangeKind.DISABLE else ChangeKind.ENABLE
        val change = Change(pkg, label(pkg), kind, "Restored to original state", Risk.SAFE)
        if (original == null) {
            store.updateApplied { it.copy(disabled = it.disabled - pkg, sleeping = it.sleeping - pkg) }
            log(LogKind.info, pkg, "Nothing to restore: Q2I never changed this package", by, true)
            return StepResult(change, true, "Q2I never changed this package")
        }
        val cmds = buildList {
            add(if (original.enabled) Commands.enable(pkg) else Commands.disable(pkg))
            original.bucket?.takeIf { Buckets.isSettable(it) }?.let { add(Commands.setBucket(pkg, it)) }
            add(Commands.setRunAnyInBackground(pkg, original.runAnyInBackground))
        }
        val failures = cmds.map { shell.run(it) }.filterNot { it.ok }
        val ok = failures.isEmpty()
        if (ok) store.updateApplied { it.copy(disabled = it.disabled - pkg, sleeping = it.sleeping - pkg) }
        val msg = if (ok) "Restored to original state" else failures.first().message
        log(LogKind.restore, pkg, msg, by, ok)
        return StepResult(change, ok, msg)
    }

    /** Restores every package in the snapshot and everything Q2I has applied. */
    suspend fun restoreAll(by: LogBy = LogBy.restore): List<StepResult> {
        val applied = store.readApplied()
        val pkgs = (store.readSnapshot()?.packages?.keys.orEmpty() + applied.disabled + applied.sleeping).sorted()
        val results = pkgs.map { restoreOne(it, by) }
        val ok = results.all { it.ok }
        if (ok) store.writeApplied(Applied())
        log(LogKind.restore, null, "Restore everything: ${results.count { it.ok }} of ${results.size} packages restored", by, ok)
        return results
    }

    // ---- Drift ----

    /** Compares applied.json with the device and returns what was changed back behind Q2I's back. */
    suspend fun checkDrift(): List<DriftItem> {
        val applied = store.readApplied()
        val disabled = disabledPackages()
        val items = mutableListOf<DriftItem>()
        for (pkg in applied.disabled) {
            if (pkg !in disabled) items += DriftItem(pkg, label(pkg), ChangeKind.DISABLE, "turned back on")
        }
        for (pkg in applied.sleeping) {
            val s = readState(pkg, disabled)
            if (s.bucket != Buckets.RESTRICTED || s.runAnyInBackground != "ignore") {
                items += DriftItem(pkg, label(pkg), ChangeKind.SLEEP, "woken up (bucket ${s.bucket}, background ${s.runAnyInBackground})")
            }
        }
        return items
    }

    suspend fun reapply(items: List<DriftItem>, by: LogBy = LogBy.drift): ApplyResult {
        items.forEach { log(LogKind.drift, it.pkg, "${it.label} was ${it.actual}; re-applying", by, true) }
        val changes = items.map {
            Change(it.pkg, it.label, it.expected, "Re-applied after it was changed back", catalog?.get(it.pkg)?.risk ?: Risk.LOW, userApp = catalog?.get(it.pkg) == null)
        }
        return apply(Plan(changes), by)
    }

    fun log(kind: LogKind, pkg: String?, detail: String, by: LogBy, ok: Boolean) =
        store.log.append(LogEntry(clock.instant().toString(), kind, pkg, detail, by, ok))

    companion object {
        const val NO_CATALOG = "No catalog for this OS build, so Q2I will not change anything"
        const val PROTECTED = "Protected: Q2I never changes this package"

        fun isMetaPackage(pkg: String) =
            listOf("com.oculus.", "com.meta.", "com.facebook.", "horizonos.").any { pkg.startsWith(it) }
    }
}

private val ChangeKind.logKind: LogKind
    get() = when (this) {
        ChangeKind.DISABLE -> LogKind.disable
        ChangeKind.ENABLE -> LogKind.enable
        ChangeKind.SLEEP -> LogKind.sleep
        ChangeKind.WAKE -> LogKind.wake
    }
