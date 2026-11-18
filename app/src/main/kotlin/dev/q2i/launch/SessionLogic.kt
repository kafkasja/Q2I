package dev.q2i.launch

import dev.q2i.core.SessionEvent
import dev.q2i.core.SessionEventType

/**
 * Overlapping UsageStats query windows for the session watcher. Each poll asks from [overlapMs] before the end of
 * the last poll, so an event recorded a moment after its timestamp is not missed; events already seen are dropped.
 */
class EventWindow(startMs: Long, private val overlapMs: Long = OVERLAP_MS) {
    private data class Key(val atMs: Long, val type: SessionEventType, val pkg: String, val className: String)

    private var endMs = startMs
    private val seen = HashSet<Key>()

    /** Where the next query starts. */
    val fromMs: Long get() = endMs - overlapMs

    /** True the first time [e] is offered; false for a repeat from an overlapping window. */
    fun firstTime(e: SessionEvent): Boolean = seen.add(Key(e.atMs, e.type, e.pkg, e.className))

    /** The query up to [nowMs] is done: the next one starts at [nowMs] - overlap, so older events can't come back. */
    fun advance(nowMs: Long) {
        if (nowMs > endMs) endMs = nowMs
        val cutoff = fromMs
        seen.removeAll { it.atMs < cutoff }
    }

    companion object {
        const val OVERLAP_MS = 5_000L
    }
}

/**
 * The class of an activity of [pkg] that is still resumed at the end of [events] (resumed and neither paused nor
 * stopped since), or null. Used before giving up on a launch: the watcher may have missed the RESUMED event.
 */
fun resumedActivity(events: List<SessionEvent>, pkg: String): String? {
    val resumed = LinkedHashSet<String>()
    for (e in events.sortedBy { it.atMs }) {
        if (e.pkg != pkg) continue
        when (e.type) {
            SessionEventType.RESUMED -> {
                resumed -= e.className
                resumed += e.className
            }
            SessionEventType.PAUSED, SessionEventType.STOPPED -> resumed -= e.className
        }
    }
    return resumed.lastOrNull()
}

/** How long the watcher waits before each further try to put the all-games settings back (about four minutes in all). */
object RestoreRetry {
    val DELAYS_MS: List<Long> = listOf(5_000, 10_000, 20_000, 30_000, 60_000, 60_000, 60_000)

    /** The wait before retry number [retry] (0-based), or null when the watcher should stop trying. */
    fun delayBefore(retry: Int): Long? = DELAYS_MS.getOrNull(retry)
}

/** What happened when the watcher asked to put the all-games settings back. */
enum class EndResult {
    /** Restored, or nothing was left to restore. */
    DONE,
    /** A newer launch owns the props now (it put this game's settings back itself): nothing to do. */
    SUPERSEDED,
    /** Some props couldn't be set (usually: no connection). The perf.json record stays. */
    FAILED,
}
