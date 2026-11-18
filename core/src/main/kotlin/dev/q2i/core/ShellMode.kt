package dev.q2i.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.File
import java.time.Clock
import java.time.Instant

/** What Q2I opens in Shell mode. VR only when the build contains the VR view and the device check passed. */
@Serializable
enum class ShellTarget { @SerialName("panel") PANEL, @SerialName("vr") VR }

/** What the VR view shows around the panel. Quest 2 passthrough is black and white. */
@Serializable
enum class ShellEnvironment { @SerialName("room") ROOM, @SerialName("passthrough") PASSTHROUGH, @SerialName("dark") DARK }

@Serializable
enum class ShellStartReason { @SerialName("boot") BOOT, @SerialName("return") RETURN, @SerialName("user") USER }

@Serializable
enum class ShellStartOutcome { @SerialName("pending") PENDING, @SerialName("ready") READY, @SerialName("failed") FAILED }

/**
 * One attempt to open Q2I. [id] = the request time in ms (wall clock), also sent with the launch intent.
 * [from] = the app the user just quit (RETURN only), for the Activity line.
 */
@Serializable
data class ShellStart(
    val id: Long,
    val reason: ShellStartReason,
    val target: ShellTarget,
    val outcome: ShellStartOutcome,
    val from: String? = null,
)

/** shell.json (private, not mirrored: the PC script turns Shell mode off through the starter component). */
@Serializable
data class ShellConfig(
    val schema: Int = 1,
    val enabled: Boolean = false,
    val target: ShellTarget = ShellTarget.PANEL,
    val environment: ShellEnvironment = ShellEnvironment.ROOM,
    /** Newest last, at most [ShellGuard.KEEP]. */
    val starts: List<ShellStart> = emptyList(),
    /** ISO-8601 instant when the crash guard switched Shell mode off; cleared when the user switches it on again. */
    val guardTrippedAt: String? = null,
)

/** Crash guard: 3 failed starts within 2 minutes switch Shell mode off. Pure functions over [ShellConfig.starts]. */
object ShellGuard {
    const val MAX_FAILURES = 3
    const val WINDOW_MS = 120_000L

    /** A start that hasn't reported ready after this long counts as failed. */
    const val READY_TIMEOUT_MS = 15_000L

    /** Minimum gap between two automatic starts (stops a relaunch loop even before the guard trips). */
    const val MIN_GAP_MS = 3_000L
    const val KEEP = 10

    /** Pending starts older than the timeout become failed. Returns a new list; never mutates. */
    fun settle(starts: List<ShellStart>, nowMs: Long): List<ShellStart> = starts.map {
        if (it.outcome == ShellStartOutcome.PENDING && nowMs - it.id > READY_TIMEOUT_MS) it.copy(outcome = ShellStartOutcome.FAILED) else it
    }

    /** Pending starts that a crash of the target's process after their request time ended are failed. */
    fun failCrashed(starts: List<ShellStart>, crashTimesMs: List<Long>): List<ShellStart> = starts.map { s ->
        if (s.outcome == ShellStartOutcome.PENDING && crashTimesMs.any { it >= s.id }) s.copy(outcome = ShellStartOutcome.FAILED) else s
    }

    fun failuresInWindow(starts: List<ShellStart>, nowMs: Long): Int =
        starts.count { it.outcome == ShellStartOutcome.FAILED && nowMs - it.id in 0..WINDOW_MS }

    fun shouldTrip(starts: List<ShellStart>, nowMs: Long): Boolean = failuresInWindow(starts, nowMs) >= MAX_FAILURES

    /** True when an automatic start may happen now (not within [MIN_GAP_MS] of the previous one). */
    fun mayStart(starts: List<ShellStart>, nowMs: Long): Boolean = starts.lastOrNull()?.let { nowMs - it.id >= MIN_GAP_MS } ?: true

    fun record(starts: List<ShellStart>, start: ShellStart): List<ShellStart> = (starts + start).takeLast(KEEP)

    /** Marks start [id] with [outcome] (only while it is still pending; a late "ready" never undoes a failure). */
    fun mark(starts: List<ShellStart>, id: Long, outcome: ShellStartOutcome): List<ShellStart> =
        starts.map { if (it.id == id && it.outcome == ShellStartOutcome.PENDING) it.copy(outcome = outcome) else it }

    fun hasPending(starts: List<ShellStart>): Boolean = starts.any { it.outcome == ShellStartOutcome.PENDING }
}

/** What the watcher should do after an event. */
enum class ShellDecision { NONE, OPEN_Q2I }

/**
 * Decides when Q2I comes back: Horizon Home resumed right after an immersive app other than Q2I was in front.
 * Not when the user quit Q2I itself (that is the way out to Home), not after a 2D panel app (Home stays resumed next
 * to panels), not for Meta's lock screen, Guardian or system UI.
 * [isImmersive] is asked once per app that comes to the front (rare), never per poll.
 * Not thread-safe: one instance per watcher loop.
 */
class ShellWatch(private val self: String, private val isImmersive: (String) -> Boolean) {
    /** The last package that came to the front, ignoring [IGNORED]. Null until the first event. */
    var lastFront: String? = null
        private set

    /** True while an immersive app other than Q2I is in front (the watcher polls faster then). */
    var gameInFront: Boolean = false
        private set

    /** The immersive app whose end caused the last [ShellDecision.OPEN_Q2I]. */
    var lastLeft: String? = null
        private set

    fun onResumed(pkg: String): ShellDecision {
        if (pkg in IGNORED) return ShellDecision.NONE
        if (pkg == HOME) {
            val before = lastFront
            val wasGame = gameInFront
            lastFront = HOME
            gameInFront = false
            if (before != null && before != self && before != HOME && wasGame) {
                lastLeft = before
                return ShellDecision.OPEN_Q2I
            }
            return ShellDecision.NONE
        }
        if (pkg != lastFront) gameInFront = pkg != self && isImmersive(pkg)
        lastFront = pkg
        return ShellDecision.NONE
    }

    /**
     * One poll's events, in time order. Opens only when Home is still in front after the whole batch (the user didn't
     * go on to another app right away) and the Home event is recent (events read after the screen was off, or from
     * before the watcher started, never open Q2I).
     */
    fun onEvents(events: List<SessionEvent>, nowMs: Long): ShellDecision {
        var openAt: Long? = null
        for (e in events.sortedBy { it.atMs }) {
            if (e.type != SessionEventType.RESUMED) continue
            when (onResumed(e.pkg)) {
                ShellDecision.OPEN_Q2I -> openAt = e.atMs
                ShellDecision.NONE -> if (e.pkg !in IGNORED && e.pkg != HOME) openAt = null
            }
        }
        val at = openAt ?: return ShellDecision.NONE
        return if (lastFront == HOME && nowMs - at <= MAX_EVENT_AGE_MS) ShellDecision.OPEN_Q2I else ShellDecision.NONE
    }

    /** Learns what is in front from past events without deciding anything (watcher start). */
    fun prime(events: List<SessionEvent>) {
        for (e in events.sortedBy { it.atMs }) if (e.type == SessionEventType.RESUMED) onResumed(e.pkg)
        lastLeft = null
    }

    companion object {
        const val HOME = "com.oculus.vrshell"

        /** Resumes that never change what was in front (the system overlay and Meta's lock and boundary screens). */
        val IGNORED: Set<String> = setOf("com.oculus.systemux", "com.oculus.os.vrlockscreen", "com.oculus.guardian")

        /** A Home event older than this when the watcher reads it never opens Q2I. */
        const val MAX_EVENT_AGE_MS = 10_000L
    }
}

/**
 * How often the watcher reads app-switch events. Fast only while a game is in front (its end is what Shell mode
 * reacts to); slower otherwise (a game that starts and ends within one slow poll is still seen, in order); not at
 * all while the screen is off (no app can be switched then; the watcher waits for the screen-on broadcast).
 */
object ShellPace {
    /** Null = wait for the screen to come on. [speed] is the user's "Shell mode return speed" (Settings). */
    fun delayMs(interactive: Boolean, gameInFront: Boolean, speed: ShellSpeed = ShellSpeed.DEFAULT): Long? = when {
        !interactive -> null
        gameInFront -> speed.gameMs
        else -> speed.idleMs
    }
}

/** What to do when shell.json and the starter component disagree (the component is the PC's off switch). */
enum class ShellSync {
    /** Both on. */
    ON,

    /** Both off. */
    OFF,

    /** shell.json on, component off: switched off from a PC. Write enabled=false and say so. */
    SWITCHED_OFF_FROM_PC,

    /** shell.json off, component on (Q2I stopped between the two writes): disable the component. */
    COMPONENT_LEFT_ON,
}

object ShellSwitch {
    fun sync(enabled: Boolean, componentEnabled: Boolean): ShellSync = when {
        enabled && componentEnabled -> ShellSync.ON
        enabled -> ShellSync.SWITCHED_OFF_FROM_PC
        componentEnabled -> ShellSync.COMPONENT_LEFT_ON
        else -> ShellSync.OFF
    }
}

/**
 * shell.json: atomic writes; an unreadable file is renamed to shell.json.bad and Shell mode reads as off
 * (fail-safe: a damaged file never keeps the headset in Shell mode).
 */
class ShellStore(private val dir: File, private val clock: Clock) {
    private val file = File(dir, FILE)
    private val lock = Any()

    fun read(): ShellConfig = synchronized(lock) { readUnlocked() }

    /** Applies [change] to the current config and writes it. Returns the written config. */
    fun update(change: (ShellConfig) -> ShellConfig): ShellConfig = synchronized(lock) {
        val next = change(readUnlocked())
        writeAtomically(dir, file, Json.encodeToString(ShellConfig.serializer(), next))
        next
    }

    fun now(): Instant = clock.instant()

    private fun readUnlocked(): ShellConfig {
        if (!file.exists()) return ShellConfig()
        return parseFile(file, ShellConfig.serializer()) ?: run {
            val bad = File(dir, "$FILE.bad")
            bad.delete()
            file.renameTo(bad)
            ShellConfig()
        }
    }

    companion object {
        const val FILE = "shell.json"
    }
}
