package dev.q2i.launch

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import dev.q2i.core.SessionEvent
import dev.q2i.core.SessionEventType

/**
 * Activity resumes, pauses and stops between [fromMs] and [toMs] (wall clock), in the order Android recorded them.
 * Shared by the game session watcher and the Shell mode watcher; both use [EventWindow] for overlapping windows.
 * Empty without usage access.
 */
internal fun UsageStatsManager.sessionEvents(fromMs: Long, toMs: Long): List<SessionEvent> {
    val out = ArrayList<SessionEvent>()
    val events = queryEvents(fromMs, toMs) ?: return out
    val e = UsageEvents.Event()
    while (events.hasNextEvent()) {
        events.getNextEvent(e)
        val type = when (e.eventType) {
            UsageEvents.Event.ACTIVITY_RESUMED -> SessionEventType.RESUMED
            UsageEvents.Event.ACTIVITY_PAUSED -> SessionEventType.PAUSED
            UsageEvents.Event.ACTIVITY_STOPPED -> SessionEventType.STOPPED
            else -> null
        } ?: continue
        out += SessionEvent(type, e.packageName, e.className.orEmpty(), e.timeStamp)
    }
    return out
}
