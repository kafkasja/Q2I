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
    /**
     * A third-party app the user installed; these may be deep-slept without a catalog entry.
     * Display only: the engine decides with its own `isUserApp` check, never with this flag.
     */
    val userApp: Boolean = false,
)

data class Skip(val pkg: String, val label: String, val reason: String)

/**
 * A dry-run: nothing happens until it is passed to [DebloatEngine.apply]. When
 * [recordOverrides] is set, each successful step is remembered as the user's own choice for
 * that package (see [Override]), so profiles and drift checks leave it as the user set it.
 * When [followProfileAfter] is set (undoing an optimization), each successful step removes the
 * package's override instead, so it follows the profile again as it did before.
 */
data class Plan(
    val changes: List<Change>,
    val skipped: List<Skip> = emptyList(),
    val profile: ProfileDef? = null,
    val recordOverrides: Boolean = false,
    val followProfileAfter: Boolean = false,
) {
    val isEmpty: Boolean get() = changes.isEmpty()

    /** Packages this plan would change, in order. */
    val packages: List<String> get() = changes.map { it.pkg }.distinct()

    /** The same plan without any change to [pkgs]: lets the user untick lines before applying. */
    fun excluding(pkgs: Set<String>): Plan = if (pkgs.isEmpty()) this else copy(changes = changes.filter { it.pkg !in pkgs })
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
    /**
     * True for a third-party app the user installed (on the headset: not FLAG_SYSTEM). This is
     * the only source of truth for "user app" in safety checks; flags passed in by callers can
     * only narrow it. The default treats nothing as a user app.
     */
    private val isUserApp: (String) -> Boolean = { false },
) {
    private fun label(pkg: String) = catalog?.get(pkg)?.label ?: pkg

    /** A user app that may be deep-slept without a catalog entry. */
    private fun sleepableUserApp(pkg: String) =
        isUserApp(pkg) && !isMetaPackage(pkg) && !Protection.isHardProtected(pkg)

    // ---- Reading device state ----

    suspend fun disabledPackages(): Set<String> {
        val r = shell.run(Commands.LIST_DISABLED)
        if (r.exitCode != 0) throw ShellFailure(Commands.LIST_DISABLED, r)
        return Parsers.disabledPackages(r.stdout)
    }

    suspend fun readState(pkg: String, disabled: Set<String>): PackageState =
        readStates(listOf(pkg), disabled).getValue(pkg)

    /**
     * Bucket and background mode of [pkgs] in 1 + ceil(n / [BATCH]) shell round trips. Throws
     * [ShellFailure] when a batch didn't run to the end (for example the connection dropped), so a
     * cut-off read is never mistaken for a real state.
     */
    suspend fun readStates(pkgs: Collection<String>, disabled: Set<String>): Map<String, PackageState> {
        if (pkgs.isEmpty()) return emptyMap()
        val sorted = pkgs.distinct().sorted()
        val b = shell.run(Commands.GET_ALL_BUCKETS)
        if (b.exitCode != 0) throw ShellFailure(Commands.GET_ALL_BUCKETS, b)
        val buckets = Parsers.allBuckets(b.stdout)
        val modes = mutableMapOf<String, String>()
        for (chunk in sorted.chunked(BATCH)) {
            val cmd = Commands.getRunAnyInBackgroundAll(chunk)
            val r = shell.run(cmd)
            val parsed = Parsers.runAnyInBackgroundAll(r.stdout)
                ?: throw ShellFailure("cmd appops get (${chunk.size} packages)", r)
            modes += parsed
        }
        return sorted.associateWith {
            PackageState(enabled = it !in disabled, bucket = buckets[it], runAnyInBackground = modes[it] ?: "default")
        }
    }

    /** Names of running processes, or null if the shell could not list them. */
    suspend fun processes(): List<String>? {
        val r = shell.run(Commands.LIST_PROCESSES)
        return if (r.ok) Parsers.processes(r.stdout) else null
    }

    // ---- Planning ----

    /**
     * What [profile] would change on this headset. The user's overrides always win over the
     * profile; protection and catalog limits win over both.
     */
    fun planProfile(
        profile: ProfileDef,
        installed: Set<String>,
        applied: Applied = store.readApplied(),
        overrides: Map<String, Override> = store.readOverrides(),
    ): Plan {
        val cat = catalog ?: return Plan(emptyList(), listOf(Skip("*", "Catalog", NO_CATALOG)), profile)
        val changes = mutableListOf<Change>()
        val skipped = mutableListOf<Skip>()
        for (e in cat.entries.sortedBy { it.label.lowercase() }) {
            if (e.id !in installed) continue
            val res = Policy.resolve(e.id, cat, profile, overrides[e.id] ?: Override.FOLLOW_PROFILE)
            if (res.source == Source.PROTECTED && res.requested != ProfileAction.KEEP) {
                skipped += Skip(e.id, e.label, PROTECTED)
                continue
            }
            changes += changesFor(e.id, e.label, e.risk, e.breaks, e.description, res, e.id in applied.disabled, e.id in applied.sleeping, false)
        }
        // Overrides on apps the catalog doesn't list (the user's own apps): only deep sleep is possible.
        for ((pkg, o) in overrides.toSortedMap()) {
            if (pkg !in installed || cat[pkg] != null) continue
            val userApp = sleepableUserApp(pkg)
            val res = Policy.resolve(pkg, cat, profile, o, userApp)
            if (res.source == Source.PROTECTED && res.requested != ProfileAction.KEEP) {
                skipped += Skip(pkg, pkg, PROTECTED)
                continue
            }
            changes += changesFor(pkg, pkg, Risk.LOW, "", "", res, pkg in applied.disabled, pkg in applied.sleeping, userApp)
        }
        return Plan(changes, skipped, profile)
    }

    /**
     * The changes that bring one package to the state its override (or else [profile]) asks for.
     * [disabled] and [sleeping] describe the package as it is now.
     */
    fun planPackage(
        pkg: String,
        profile: ProfileDef?,
        override: Override,
        disabled: Boolean,
        sleeping: Boolean,
        userApp: Boolean = false,
    ): Plan {
        val e = catalog?.get(pkg)
        @Suppress("NAME_SHADOWING") val userApp = userApp && isUserApp(pkg)
        val res = Policy.resolve(pkg, catalog, profile, override, userApp)
        if (res.source == Source.PROTECTED && res.requested != ProfileAction.KEEP) {
            return Plan(emptyList(), listOf(Skip(pkg, label(pkg), PROTECTED)))
        }
        val changes = changesFor(
            pkg, e?.label ?: pkg, e?.risk ?: Risk.LOW, e?.breaks.orEmpty(), e?.description.orEmpty(), res, disabled, sleeping, userApp,
        )
        return Plan(changes)
    }

    /** Where [pkg] should end up and why. */
    fun resolve(pkg: String, profile: ProfileDef?, overrides: Map<String, Override> = store.readOverrides(), userApp: Boolean = false) =
        Policy.resolve(pkg, catalog, profile, overrides[pkg] ?: Override.FOLLOW_PROFILE, userApp)

    private fun changesFor(
        pkg: String, label: String, risk: Risk, breaks: String, description: String,
        res: Resolution, disabled: Boolean, sleeping: Boolean, userApp: Boolean,
    ): List<Change> {
        val out = mutableListOf<Change>()
        fun add(kind: ChangeKind, why: String) {
            out += Change(pkg, label, kind, why.trim(), risk, breaks, userApp)
        }
        val byUser = res.source == Source.USER
        val who = if (byUser) "Your choice" else res.profile?.title ?: Profile.STOCK.title
        when (res.action) {
            ProfileAction.DISABLE -> if (!disabled) {
                if (sleeping) add(ChangeKind.WAKE, "$who: turned off instead of sleeping")
                add(ChangeKind.DISABLE, (if (byUser) "You chose to turn this off. " else "$who turns this off. ") + description)
            }
            ProfileAction.SLEEP -> if (!sleeping) {
                if (disabled) add(ChangeKind.ENABLE, "$who: deep sleep instead of off")
                add(ChangeKind.SLEEP, (if (byUser) "You chose deep sleep for this. " else "$who stops this running in the background. ") + description)
            }
            ProfileAction.KEEP -> {
                val why = when (res.source) {
                    Source.USER -> "You chose to keep this on"
                    Source.PROTECTED -> "Protected, so Q2I puts it back on"
                    else -> "$who keeps this on"
                }
                if (disabled) add(ChangeKind.ENABLE, why)
                if (sleeping) add(ChangeKind.WAKE, if (res.source == Source.USER || res.source == Source.PROTECTED) why else "$who lets this run normally")
            }
        }
        return out
    }

    /**
     * Records the user's choice for [pkg]. Returns why it was refused, or null. Setting
     * FOLLOW_PROFILE removes the override.
     */
    fun setOverride(pkg: String, o: Override, userApp: Boolean = false): String? {
        Policy.overrideRefusal(pkg, o, catalog, userApp && isUserApp(pkg))?.let { return it }
        val before = store.readOverrides()[pkg] ?: Override.FOLLOW_PROFILE
        if (before == o) return null
        store.updateOverrides { if (o == Override.FOLLOW_PROFILE) it - pkg else it + (pkg to o) }
        val detail = if (o == Override.FOLLOW_PROFILE) "Follows the profile again" else "Set to \"${o.title}\" by you"
        log(LogKind.info, pkg, detail, LogBy.user, true)
        return null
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
        val change = Change(pkg, label, kind, reason, e?.risk ?: Risk.LOW, e?.breaks.orEmpty(), userApp && isUserApp(pkg))
        val refusal = refusal(change)
        return if (refusal == null) Plan(listOf(change), recordOverrides = true)
        else Plan(emptyList(), listOf(Skip(pkg, label, refusal)))
    }

    /** Why a change is not allowed, or null. Checked again for every step at apply time. */
    fun refusal(c: Change): String? {
        if (c.kind == ChangeKind.ENABLE || c.kind == ChangeKind.WAKE) return null
        if (Protection.isHardProtected(c.pkg)) return PROTECTED
        if (c.kind == ChangeKind.SLEEP && sleepableUserApp(c.pkg)) return null
        val cat = catalog ?: return NO_CATALOG
        return when {
            cat.isProtected(c.pkg) -> PROTECTED
            c.kind == ChangeKind.DISABLE && !cat.canDisable(c.pkg) -> "The catalog does not allow turning this off"
            c.kind == ChangeKind.SLEEP && !cat.canSleep(c.pkg) -> "The catalog does not allow deep sleep for this"
            else -> null
        }
    }

    // ---- Applying ----

    /**
     * Runs [plan] step by step. [progress] is called before each step with (1-based step number, total),
     * so a screen can show "Applying 7 of 23…".
     */
    suspend fun apply(plan: Plan, by: LogBy, progress: (step: Int, total: Int) -> Unit = { _, _ -> }): ApplyResult {
        if (plan.isEmpty) return ApplyResult(emptyList())
        try {
            ensureSnapshot(plan.changes.map { it.pkg }.toSet())
        } catch (e: ShellFailure) {
            log(LogKind.error, null, "Nothing changed: could not take a snapshot first (${e.message})", by, false)
            return ApplyResult(emptyList(), "Could not take a snapshot first: ${e.message}")
        }
        val snapshot = store.readSnapshot()
        // A profile or drift plan can be older than the user's latest choice for an app; it must never undo that choice.
        val overrides = if (plan.recordOverrides || plan.followProfileAfter) emptyMap() else store.readOverrides()
        val total = plan.changes.size
        val steps = plan.changes.mapIndexed { i, c ->
            progress(i + 1, total)
            if (contradicts(overrides[c.pkg], c.kind)) {
                log(LogKind.info, c.pkg, STALE_PLAN, by, true)
                return@mapIndexed StepResult(c, false, STALE_PLAN)
            }
            val refusal = refusal(c)
            val result = if (refusal != null) StepResult(c, false, refusal) else execute(c, snapshot?.packages?.get(c.pkg), by)
            log(c.kind.logKind, c.pkg, if (result.ok) c.reason else result.message, by, result.ok)
            if (result.ok && plan.followProfileAfter) followProfile(c.pkg)
            else if (result.ok && plan.recordOverrides) recordChoice(c)
            result
        }
        if (plan.profile != null) store.updateApplied { it.copy(profile = plan.profile.id) }
        return ApplyResult(steps)
    }

    /** True when [kind] would move a package away from what the user chose for it. */
    private fun contradicts(o: Override?, kind: ChangeKind): Boolean = when (o) {
        null, Override.FOLLOW_PROFILE -> false
        Override.KEEP_ON -> kind != ChangeKind.ENABLE && kind != ChangeKind.WAKE
        Override.SLEEP -> kind != ChangeKind.ENABLE && kind != ChangeKind.SLEEP
        Override.OFF -> kind != ChangeKind.WAKE && kind != ChangeKind.DISABLE
    }

    /** A manual change through Q2I is remembered so profiles and drift checks never undo it. */
    private fun recordChoice(c: Change) {
        val o = when (c.kind) {
            ChangeKind.ENABLE, ChangeKind.WAKE -> Override.KEEP_ON
            ChangeKind.SLEEP -> Override.SLEEP
            ChangeKind.DISABLE -> Override.OFF
        }
        if (Policy.overrideRefusal(c.pkg, o, catalog, isUserApp(c.pkg)) == null) store.updateOverrides { it + (c.pkg to o) }
    }

    private fun followProfile(pkg: String) {
        if (store.readOverrides().containsKey(pkg)) store.updateOverrides { it - pkg }
    }

    private suspend fun execute(c: Change, original: PackageState?, by: LogBy): StepResult {
        val cmds = when (c.kind) {
            ChangeKind.DISABLE -> listOf(Commands.disable(c.pkg))
            ChangeKind.ENABLE -> listOf(Commands.enable(c.pkg))
            ChangeKind.SLEEP -> listOf(
                Commands.setBucket(c.pkg, Buckets.RESTRICTED),
                Commands.setRunAnyInBackground(c.pkg, "ignore"),
            )
            ChangeKind.WAKE -> wakeCommands(c.pkg, original, by)
        }
        // One round trip per step; `&&` stops at the first failing command, as running them one by one did.
        val r = shell.run(Commands.allOf(cmds))
        if (!r.ok) return StepResult(c, false, r.message.ifBlank { "Command failed (exit ${r.exitCode})" })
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
    private fun wakeCommands(pkg: String, original: PackageState?, by: LogBy): List<String> {
        val bucket = original?.bucket?.takeIf { Buckets.isSettable(it) && it != Buckets.RESTRICTED } ?: Buckets.ACTIVE
        val mode = original?.let { safeMode(pkg, it.runAnyInBackground, by) }?.takeIf { it != "ignore" } ?: "default"
        return listOf(Commands.setBucket(pkg, bucket), Commands.setRunAnyInBackground(pkg, mode))
    }

    /**
     * [mode] from the snapshot if it is a real background mode, else "default" plus a log entry.
     * The snapshot is a file other tools can edit, so it is never trusted as a command argument.
     */
    private fun safeMode(pkg: String, mode: String, by: LogBy): String {
        if (Commands.isValidMode(mode)) return mode
        log(LogKind.info, pkg, "The snapshot had an unknown background setting (\"${mode.take(40)}\"); used \"default\" instead", by, false)
        return "default"
    }

    /** True when Q2I must never turn [pkg] off ([kind] DISABLE) or put it to sleep ([kind] SLEEP). */
    private fun mustStayOn(pkg: String, kind: ChangeKind): Boolean = when {
        Protection.isHardProtected(pkg) -> true
        kind == ChangeKind.SLEEP && sleepableUserApp(pkg) -> false
        else -> catalog?.isProtected(pkg) != false
    }

    /** Records the original state of [pkgs] not in the snapshot yet. Existing entries are never overwritten. */
    suspend fun ensureSnapshot(pkgs: Set<String>) {
        val existing = store.readSnapshot()
        val missing = pkgs - existing?.packages?.keys.orEmpty()
        if (missing.isEmpty()) return
        val disabled = disabledPackages()
        val states = readStates(missing, disabled)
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
        // Protection is re-checked here as in apply(): an edited snapshot must not turn off the shell.
        val leaveOn = !original.enabled && mustStayOn(pkg, ChangeKind.DISABLE)
        val noSleep = mustStayOn(pkg, ChangeKind.SLEEP)
        val mode = safeMode(pkg, original.runAnyInBackground, by).let { if (noSleep && it == "ignore") "default" else it }
        val cmds = buildList {
            add(if (original.enabled || leaveOn) Commands.enable(pkg) else Commands.disable(pkg))
            original.bucket?.takeIf { Buckets.isSettable(it) && !(noSleep && it == Buckets.RESTRICTED) }
                ?.let { add(Commands.setBucket(pkg, it)) }
            add(Commands.setRunAnyInBackground(pkg, mode))
        }
        val failures = cmds.map { shell.run(it) }.filterNot { it.ok }
        val ok = failures.isEmpty()
        if (ok) store.updateApplied { it.copy(disabled = it.disabled - pkg, sleeping = it.sleeping - pkg) }
        val msg = when {
            !ok -> failures.first().message
            leaveOn -> "Left on: protected, so Q2I never turns it off"
            else -> "Restored to original state"
        }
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

    /**
     * Compares applied.json with the device and returns what was changed back behind Q2I's back.
     * Packages the user chose to keep on are never reported: they are dropped from applied.json
     * instead, so nothing ever turns them off again.
     */
    suspend fun checkDrift(): List<DriftItem> {
        val applied = store.readApplied()
        val overrides = store.readOverrides()
        val disabled = disabledPackages()
        val items = mutableListOf<DriftItem>()
        val keptOn = mutableSetOf<String>()
        for (pkg in applied.disabled) {
            if (pkg in disabled) continue
            if (overrides[pkg] == Override.KEEP_ON) keptOn += pkg
            else items += DriftItem(pkg, label(pkg), ChangeKind.DISABLE, "turned back on")
        }
        val states = readStates(applied.sleeping, disabled)
        for (pkg in applied.sleeping) {
            val s = states.getValue(pkg)
            if (s.bucket != Buckets.RESTRICTED || s.runAnyInBackground != "ignore") {
                if (overrides[pkg] == Override.KEEP_ON) keptOn += pkg
                else items += DriftItem(pkg, label(pkg), ChangeKind.SLEEP, "woken up (bucket ${s.bucket}, background ${s.runAnyInBackground})")
            }
        }
        if (keptOn.isNotEmpty()) {
            store.updateApplied { it.copy(disabled = it.disabled - keptOn, sleeping = it.sleeping - keptOn) }
            keptOn.forEach { log(LogKind.info, it, "Left on: you chose to keep this on", LogBy.drift, true) }
        }
        return items
    }

    /** Re-applies drifted changes, except for packages the user chose to keep on. */
    suspend fun reapply(items: List<DriftItem>, by: LogBy = LogBy.drift): ApplyResult {
        val overrides = store.readOverrides()
        val wanted = items.filter { overrides[it.pkg] != Override.KEEP_ON }
        wanted.forEach { log(LogKind.drift, it.pkg, "${it.label} was ${it.actual}; re-applying", by, true) }
        val changes = wanted.map {
            Change(it.pkg, it.label, it.expected, "Re-applied after it was changed back", catalog?.get(it.pkg)?.risk ?: Risk.LOW, userApp = isUserApp(it.pkg))
        }
        return apply(Plan(changes), by)
    }

    fun log(kind: LogKind, pkg: String?, detail: String, by: LogBy, ok: Boolean) =
        store.log.append(LogEntry(clock.instant().toString(), kind, pkg, detail, by, ok))

    companion object {
        const val NO_CATALOG = "No catalog for this OS build, so Q2I will not change anything"
        const val PROTECTED = "Protected: Q2I never changes this package"
        const val STALE_PLAN = "Skipped: you changed this app since the preview"

        /** Packages per batched `cmd appops get` line (keeps the command line short). */
        const val BATCH = 40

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
