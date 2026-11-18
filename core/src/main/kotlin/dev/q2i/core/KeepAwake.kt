package dev.q2i.core

import kotlinx.coroutines.CancellationException
import java.time.Clock
import java.time.Instant

/**
 * Meta's documented automation broadcasts (verified on v210): `prox_close` makes the headset act as worn
 * ("Virtual proximity state: CLOSE", HEADSET_MOUNTED, screen on); `automation_disable` puts it back (DISABLED).
 */
object KeepAwakeCommands {
    const val ON = "am broadcast -a com.oculus.vrpowermanager.prox_close"
    const val OFF = "am broadcast -a com.oculus.vrpowermanager.automation_disable"
    const val STATE = "dumpsys vrpowermanager | grep 'Virtual proximity state'"

    /** "Virtual proximity state: CLOSE" → CLOSE; null when the line is missing. */
    fun parseState(text: String): String? =
        Regex("""Virtual proximity state:\s*(\w+)""").find(text)?.groupValues?.get(1)?.uppercase()

    fun isClose(state: String?): Boolean = state == "CLOSE"
}

/** One install session from the system's package installer. */
data class InstallSession(
    val id: Int,
    val installer: String?,
    val appPackage: String?,
    /** 0..1, null when unknown. */
    val progress: Float? = null,
    /** Staged for the next restart (system updates). Not a download that sleep would interrupt. */
    val staged: Boolean = false,
)

object InstallSessions {
    /**
     * Meta's store and installers: their sessions are downloads or installs of games and apps. Meta's system updater
     * (com.oculus.updater) is left out: its sessions are system updates staged for the next restart and can sit
     * there for months (seen on v210: one created in August 2025, still at 0 %).
     */
    val STORE_INSTALLERS = setOf("com.oculus.ocms", "com.oculus.store", "com.oculus.horizon")

    /**
     * Fallback through the bridge when the app's PackageInstaller API doesn't list Meta's sessions. Only the
     * "Active install sessions" part of the package dump, cut short so it stays small.
     */
    const val DUMPSYS = "dumpsys package 2>/dev/null | sed -n '/Active install sessions:/,/Historical install sessions:/p' | head -n 600"

    /** "Active Session 123:" and "Active Child Session 456:" on v210; plain "Session 123:" on other builds. */
    private val header = Regex("""^\s*(?:Active\s+)?(?:Child\s+)?Session (\d+):""")
    private val installerRe = Regex("""(?:mOriginalInstallerPackageName|mInstallerPackageName|installerPackageName)=([\w.]+)""")
    private val appRe = Regex("""appPackageName=([\w.]+)""")
    private val stagedRe = Regex("""(?<![\w.])isStaged=true""")
    private val progressRe = Regex("""(?<![A-Za-z])mProgress=([\d.]+)""")

    /** Parses the dump's "Active install sessions:" section. Unknown layouts give an empty list. */
    fun parse(text: String): List<InstallSession> {
        val out = mutableListOf<InstallSession>()
        var inActive = false
        var id: Int? = null
        var installer: String? = null
        var app: String? = null
        var progress: Float? = null
        var staged = false
        fun flush() {
            id?.let { out += InstallSession(it, installer, app, progress, staged) }
            id = null; installer = null; app = null; progress = null; staged = false
        }
        for (line in text.lineSequence()) {
            val t = line.trim()
            if (t.startsWith("Active install sessions:")) { inActive = true; continue }
            if (!inActive) continue
            if (t.startsWith("Historical install sessions") || t.startsWith("Staged session") || (line.isNotEmpty() && !line[0].isWhitespace())) {
                break
            }
            header.find(line)?.let { m -> flush(); id = m.groupValues[1].toIntOrNull(); return@let }
            if (id == null) continue
            if (installer == null) installerRe.find(line)?.let { v -> installer = v.groupValues[1].takeIf { it != "null" } }
            if (app == null) appRe.find(line)?.let { v -> app = v.groupValues[1].takeIf { it != "null" } }
            if (progress == null) progressRe.find(line)?.let { v -> progress = v.groupValues[1].toFloatOrNull() }
            if (stagedRe.containsMatchIn(line)) staged = true
        }
        flush()
        return out
    }

    /** Sessions of Meta's store or installers that aren't staged for a restart. */
    fun downloads(sessions: List<InstallSession>): List<InstallSession> =
        sessions.filter { it.installer in STORE_INSTALLERS && !it.staged }
}

enum class KeepAwakeEnd(val text: String) {
    DONE("downloads finished"),
    CAP("the 3-hour limit was reached"),
    CANCELLED("you stopped it"),
    STALE("it was left on from before"),
    RESTORE("Undo everything"),
}

sealed interface KeepAwakeStep {
    /** Keep going; [quiet] = checks in a row that saw no download. */
    data class Continue(val quiet: Int) : KeepAwakeStep
    data class End(val reason: KeepAwakeEnd) : KeepAwakeStep
}

object KeepAwakePolicy {
    /** Never longer than this, whatever the downloads do. */
    const val CAP_S = 3 * 3600L
    /** One check a minute, only while keeping awake. */
    const val POLL_MS = 60_000L
    /** Ends after this many checks in a row without a download (bridges the gap between download and install). */
    const val QUIET_CHECKS = 2

    fun journal(now: Instant, by: String, boot: Int) = KeepAwakeJournal(now.toString(), now.plusSeconds(CAP_S).toString(), by, boot)

    /** [downloads] null = couldn't tell, which counts as "none" so a broken check can never keep the screen on. */
    fun step(j: KeepAwakeJournal, now: Instant, downloads: Int?, quiet: Int): KeepAwakeStep {
        val until = runCatching { Instant.parse(j.until) }.getOrNull()
        if (until == null || !now.isBefore(until)) return KeepAwakeStep.End(KeepAwakeEnd.CAP)
        val q = if ((downloads ?: 0) > 0) 0 else quiet + 1
        return if (q >= QUIET_CHECKS) KeepAwakeStep.End(KeepAwakeEnd.DONE) else KeepAwakeStep.Continue(q)
    }

    /**
     * A journal with no loop running for it in this process: resume only when it is from this boot and before its
     * limit (the service was restarted); otherwise it is stale and is undone.
     */
    fun mayResume(j: KeepAwakeJournal, now: Instant, boot: Int): Boolean {
        val until = runCatching { Instant.parse(j.until) }.getOrNull() ?: return false
        return j.boot == boot && boot >= 0 && now.isBefore(until)
    }
}

enum class KeepAwakeState {
    /** No journal. */
    NONE,
    /** The journal said on but the headset is back to normal: journal cleared. */
    CLEARED,
    /** The headset still acts as worn. */
    ON,
    /** Couldn't read the state (no connection). */
    UNKNOWN,
}

/** Retries of a failed "let the headset sleep again": backoff, bounded. */
object KeepAwakeRetry {
    const val MAX_ATTEMPTS = 8
    private val DELAYS_MIN = listOf(2L, 4L, 8L, 15L)

    /** Delay before retry [attempt] (1-based), or null when Q2I should stop retrying and tell the user. */
    fun delayMs(attempt: Int): Long? {
        if (attempt < 1 || attempt > MAX_ATTEMPTS) return null
        return DELAYS_MIN[(attempt - 1).coerceAtMost(DELAYS_MIN.size - 1)] * 60_000L
    }
}

/** Starts and ends keep-awake. The journal is written before `prox_close` and cleared only after a confirmed undo. */
class KeepAwake(
    private val shell: Shell,
    private val store: PowerGuardStore,
    private val log: ActionLog?,
    private val clock: Clock,
) {
    val active: KeepAwakeJournal? get() = store.read().keepAwake

    /** True when the headset now acts as worn. */
    suspend fun start(by: String, boot: Int): Boolean {
        if (store.read().keepAwake != null) return true
        store.update { it.copy(keepAwake = KeepAwakePolicy.journal(clock.instant(), by, boot)) }
        val r = run(KeepAwakeCommands.ON)
        val state = run(KeepAwakeCommands.STATE)?.let { KeepAwakeCommands.parseState(it.stdout) }
        // An unreadable state with an accepted broadcast counts as "on" (the journal stays, so it is undone later).
        val ok = r?.ok == true && (state == null || KeepAwakeCommands.isClose(state))
        if (!ok) {
            // The journal goes only once the undo is confirmed; otherwise a later stop or repair undoes it.
            if (run(KeepAwakeCommands.OFF)?.ok == true) store.update { it.copy(keepAwake = null) }
        }
        val who = if (by == KeepAwakeBy.AUTO) "automatically, a download was running" else "until downloads finish"
        logInfo(
            log, clock.instant().toString(), if (ok) "Keeping the headset awake ($who)" else "Couldn't keep the headset awake", ok,
            by = if (by == KeepAwakeBy.AUTO) LogBy.auto else LogBy.user,
        )
        return ok
    }

    /** Puts normal sleep back. Keeps the journal (to retry later) when the command couldn't run. */
    suspend fun stop(reason: KeepAwakeEnd): Boolean {
        val j = store.read().keepAwake ?: return true
        val r = run(KeepAwakeCommands.OFF)
        val ok = r?.ok == true
        if (ok) store.update { if (it.keepAwake == j) it.copy(keepAwake = null) else it }
        logInfo(
            log, clock.instant().toString(),
            if (ok) "The headset can sleep again: ${reason.text}" else "Couldn't let the headset sleep again (${reason.text}); Q2I tries again",
            ok,
        )
        return ok
    }

    /**
     * Compares the journal with the headset's real state ("Virtual proximity state:"), never assuming a restart
     * reset it. Already back to normal: the journal is cleared without a command. Still on: [KeepAwakeState.ON].
     */
    suspend fun reconcile(): KeepAwakeState {
        store.read().keepAwake ?: return KeepAwakeState.NONE
        val r = run(KeepAwakeCommands.STATE)
        val state = r?.takeIf { it.exitCode == 0 }?.let { KeepAwakeCommands.parseState(it.stdout) } ?: return KeepAwakeState.UNKNOWN
        if (KeepAwakeCommands.isClose(state)) return KeepAwakeState.ON
        store.update { it.copy(keepAwake = null) }
        logInfo(log, clock.instant().toString(), "The headset can sleep normally again (keep-awake had already ended)", true)
        return KeepAwakeState.CLEARED
    }

    private suspend fun run(cmd: String): ShellResult? = try {
        shell.run(cmd)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }
}
