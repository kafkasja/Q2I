package dev.q2i.core

enum class SessionEventType { RESUMED, PAUSED, STOPPED }

/** One UsageStats event, mapped in the app (ACTIVITY_RESUMED=1, ACTIVITY_PAUSED=2, ACTIVITY_STOPPED=23). */
data class SessionEvent(val type: SessionEventType, val pkg: String, val className: String, val atMs: Long)

enum class SessionPhase { WAITING, BLOCKED, RUNNING, LEAVING, OVER }

enum class SessionSignal { STARTED, BLOCKED, ENDED, GAVE_UP }

/**
 * Follows one launched app. Not thread-safe: one tracker per watcher coroutine.
 * - WAITING → RUNNING on the first RESUMED of [pkg] (signal STARTED).
 * - WAITING for [blockedAfterMs] → BLOCKED (signal BLOCKED: most often a system message is open). Still watched:
 *   a later RESUMED → RUNNING (signal STARTED). After [giveUpAfterMs] → OVER (signal GAVE_UP).
 * - RUNNING → LEAVING when no activity of [pkg] is visible any more (every RESUMED class got STOPPED). Activity
 *   changes inside the game (splash → main) resume a new class before stopping the old one, so they never leave.
 * - LEAVING → RUNNING on RESUMED; → OVER after [leaveGraceMs] of interactive time (signal ENDED). While the headset
 *   is asleep (not interactive) the grace timer is held, so taking the headset off never ends the session.
 */
class SessionTracker(
    val pkg: String,
    private val launchedAtMs: Long,
    private val blockedAfterMs: Long = 12_000,
    private val giveUpAfterMs: Long = 120_000,
    private val leaveGraceMs: Long = 3_000,
) {
    var phase: SessionPhase = SessionPhase.WAITING
        private set
    private val visible = mutableSetOf<String>()
    private var leftAtMs = 0L
    private val pending = mutableListOf<SessionSignal>()

    fun onEvent(e: SessionEvent) {
        if (phase == SessionPhase.OVER || e.pkg != pkg) return
        when (e.type) {
            SessionEventType.RESUMED -> {
                visible += e.className
                if (phase == SessionPhase.WAITING || phase == SessionPhase.BLOCKED) pending += SessionSignal.STARTED
                phase = SessionPhase.RUNNING
            }
            SessionEventType.STOPPED -> {
                visible -= e.className
                if (phase == SessionPhase.RUNNING && visible.isEmpty()) {
                    phase = SessionPhase.LEAVING
                    leftAtMs = e.atMs
                }
            }
            SessionEventType.PAUSED -> Unit
        }
    }

    /** Advances the timers; returns the signals raised since the last call (each one once). */
    fun tick(nowMs: Long, interactive: Boolean): List<SessionSignal> {
        when (phase) {
            SessionPhase.WAITING -> if (nowMs - launchedAtMs >= blockedAfterMs) {
                phase = SessionPhase.BLOCKED
                pending += SessionSignal.BLOCKED
            }
            SessionPhase.BLOCKED -> if (nowMs - launchedAtMs >= giveUpAfterMs) {
                phase = SessionPhase.OVER
                pending += SessionSignal.GAVE_UP
            }
            SessionPhase.LEAVING -> when {
                !interactive -> leftAtMs = nowMs
                nowMs - leftAtMs >= leaveGraceMs -> {
                    phase = SessionPhase.OVER
                    pending += SessionSignal.ENDED
                }
            }
            SessionPhase.RUNNING, SessionPhase.OVER -> Unit
        }
        return pending.toList().also { pending.clear() }
    }
}
