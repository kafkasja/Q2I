package dev.q2i.playtime

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import dev.q2i.MainActivity
import dev.q2i.R
import dev.q2i.container
import dev.q2i.core.PlayEvent
import dev.q2i.core.PlayEventType
import dev.q2i.core.Playtime
import dev.q2i.core.PlaytimeCalc
import dev.q2i.core.PlaytimeFile
import dev.q2i.core.PlaytimeStore
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Play time from Android's app-switch events (UsageStats), so games started from Meta's menu count too. Android keeps
 * those events for about a week; the daily totals are saved in playtime.json when the Play time page opens and once a
 * day from the existing periodic job, so history grows beyond that. No extra background work of its own.
 */
object PlaytimeData {
    private const val CHANNEL = "playtime"
    private const val NOTIFICATION_ID = 17
    /** The periodic job saves at most this often (unless a goal needs today's total). */
    private val DAILY = Duration.ofHours(20)
    /** Never read further back than this; Android rarely keeps more. */
    private const val MAX_BACK_DAYS = 35L
    /**
     * System UI and Meta's utility apps (store, avatar editor, gallery, camera, tips, calendar, files): time spent there
     * is not play. Browser and TV stay counted, since watching is what people use them for.
     */
    private val NOT_PLAY = setOf(
        "com.oculus.vrshell", "com.oculus.systemux", "com.android.systemui",
        "com.oculus.store", "com.oculus.avatareditor", "com.oculus.guidebook", "com.oculus.hzosgallery",
        "com.oculus.metacam", "com.oculus.systemutilities", "com.oculus.explore",
        // Chats: Meta's messaging panel, often left open beside a game.
        "com.oculus.socialplatform",
    )

    private fun countsAsPlay(pkg: String): Boolean = pkg !in NOT_PLAY && !pkg.startsWith("com.oculus.panelapp.")

    @Volatile private var store: PlaytimeStore? = null

    fun store(context: Context): PlaytimeStore = store ?: synchronized(this) {
        store ?: PlaytimeStore(File(context.filesDir, "state")).also { store = it }
    }

    fun hasAccess(context: Context): Boolean = context.container.libraryRepo.hasUsageAccess()

    /**
     * Reads the events Android still has since the last save (at least the last 8 days) and saves the daily totals of
     * the apps in [labels] (package → name; the Library's apps). Not on main.
     */
    fun sync(context: Context, labels: Map<String, String>, now: Instant = Instant.now()): PlaytimeFile {
        val s = store(context)
        if (!hasAccess(context)) return s.read()
        val zone = ZoneId.systemDefault()
        val today = now.atZone(zone).toLocalDate()
        val last = s.read().syncedAt?.let { runCatching { Instant.parse(it) }.getOrNull() }
        // First read: whatever Android still has. Later: from the day before the last save, at least the last 8 days.
        val fromDay = if (last == null) today.minusDays(MAX_BACK_DAYS) else {
            minOf(today.minusDays(7), last.atZone(zone).toLocalDate().minusDays(1)).coerceAtLeast(today.minusDays(MAX_BACK_DAYS))
        }
        return syncFrom(context, s, fromDay, labels, now, zone, today)
    }

    private fun syncFrom(
        context: Context, s: PlaytimeStore, fromDay: LocalDate, labels: Map<String, String>, now: Instant, zone: ZoneId, today: LocalDate,
        markSynced: Boolean = true,
    ): PlaytimeFile {
        val own = context.packageName
        val counted = labels.keys.filter { countsAsPlay(it) }.toSet() - own
        val events = events(context, fromDay.atStartOfDay(zone).toInstant().toEpochMilli(), now.toEpochMilli())
        val days = PlaytimeCalc.byDay(PlaytimeCalc.intervals(events, now.toEpochMilli()) { it in counted }, zone)
        // A goal check reads only today: it must not count as the daily save.
        val merged = s.update { old0 ->
            // Apps that stopped counting as play (the list above grew) leave the history too.
            val old = old0.copy(
                days = old0.days.mapValues { (_, m) -> m.filterKeys(::countsAsPlay) }.filterValues { it.isNotEmpty() },
                before = old0.before?.filterKeys(::countsAsPlay),
                archived = old0.archived.filterKeys(::countsAsPlay),
            )
            old.merge(days, labels.filterKeys { k -> k in counted }, now, today).let { if (markSynced) it else it.copy(syncedAt = old.syncedAt) }
        }
        if (!markSynced || merged.before != null) return merged
        // Once: what the headset's own records show from before Q2I's history, for the all-time totals.
        return runCatching { readBefore(context, s, counted, zone, today, now) }
            .onFailure { Log.w("Q2I", "Play time from before Q2I not read", it) }
            .getOrDefault(merged)
    }

    /**
     * Android keeps yearly app totals (about two years) long after the detailed events are gone. The time each app was
     * on screen in all yearly records, minus what the daily records show since Q2I's history starts, is the time from
     * before. Daily records that started a little before that day are subtracted too, so the estimate errs low.
     */
    private fun readBefore(context: Context, s: PlaytimeStore, counted: Set<String>, zone: ZoneId, today: LocalDate, now: Instant): PlaytimeFile {
        val usm = context.getSystemService(UsageStatsManager::class.java) ?: return s.read()
        val since = s.read().historyFrom() ?: today
        fun visible(interval: Int, fromMs: Long): Pair<Map<String, Long>, Long?> {
            val out = mutableMapOf<String, Long>()
            var first: Long? = null
            usm.queryUsageStats(interval, fromMs, now.toEpochMilli()).orEmpty().forEach { u ->
                if (u.packageName in counted && u.totalTimeVisible > 0) {
                    out.merge(u.packageName, u.totalTimeVisible / 1000, Long::plus)
                    first = minOf(first ?: u.firstTimeStamp, u.firstTimeStamp)
                }
            }
            return out to first
        }
        val (all, first) = visible(UsageStatsManager.INTERVAL_YEARLY, 0L)
        val (recent, _) = visible(UsageStatsManager.INTERVAL_DAILY, since.atStartOfDay(zone).toInstant().toEpochMilli())
        val from = first?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
        return s.update { it.withBefore(all, recent, counted, from) }
    }

    private fun events(context: Context, fromMs: Long, toMs: Long): List<PlayEvent> {
        val usm = context.getSystemService(UsageStatsManager::class.java) ?: return emptyList()
        val out = ArrayList<PlayEvent>()
        val q = usm.queryEvents(fromMs, toMs) ?: return out
        val e = UsageEvents.Event()
        while (q.hasNextEvent()) {
            q.getNextEvent(e)
            val type = when (e.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> PlayEventType.RESUMED
                UsageEvents.Event.ACTIVITY_PAUSED -> PlayEventType.PAUSED
                UsageEvents.Event.ACTIVITY_STOPPED -> PlayEventType.STOPPED
                UsageEvents.Event.SCREEN_NON_INTERACTIVE -> PlayEventType.SCREEN_OFF
                UsageEvents.Event.SCREEN_INTERACTIVE -> PlayEventType.SCREEN_ON
                UsageEvents.Event.DEVICE_SHUTDOWN -> PlayEventType.SHUTDOWN
                else -> null
            } ?: continue
            out += PlayEvent(type, e.packageName.orEmpty(), e.className.orEmpty(), e.timeStamp)
        }
        return out
    }

    /**
     * From the existing periodic job (no job of its own): saves the totals once a day, and when a daily goal is set,
     * today's total so the reminder can show. A few milliseconds; nothing at all when neither is due.
     */
    fun onPeriodicJob(context: Context) {
        // No usage-access check up front: it needs the app container, and without access the query is simply empty.
        val s = store(context)
        val f = s.read()
        val now = Instant.now()
        val last = f.syncedAt?.let { runCatching { Instant.parse(it) }.getOrNull() }
        val due = last == null || Duration.between(last, now) >= DAILY
        if (!due && f.goalMinutes == null) return
        val zone = ZoneId.systemDefault()
        val today = now.atZone(zone).toLocalDate()
        val updated = if (due) {
            // Once a day: the Library's apps, so games installed since are counted.
            val labels = runCatching { context.container.libraryRepo.load().associate { it.pkg to it.label } }.getOrDefault(f.labels)
            sync(context, labels, now)
        } else {
            // Goal check: since yesterday (a game started before midnight), only the apps already known.
            syncFrom(context, s, today.minusDays(1), f.labels, now, zone, today, markSynced = false)
        }
        if (Playtime.shouldRemind(updated, today)) remind(context, updated, today)
    }

    fun setGoal(context: Context, minutes: Int?) {
        store(context).update { it.copy(goalMinutes = minutes, remindedOn = null) }
    }

    fun canNotify(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED &&
            context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true

    private fun remind(context: Context, f: PlaytimeFile, today: LocalDate) {
        if (!canNotify(context)) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Play time goal", NotificationManager.IMPORTANCE_DEFAULT))
            val open = PendingIntent.getActivity(
                context, NOTIFICATION_ID, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE,
            )
            val total = Playtime.format(f.day(today).values.sum())
            val n = Notification.Builder(context, CHANNEL)
                .setContentTitle("You reached your play time goal")
                .setContentText("$total today. Your goal is ${Playtime.format((f.goalMinutes ?: 0) * 60L)}. Time for a break?")
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIFICATION_ID, n)
        }.onSuccess {
            store(context).update { it.copy(remindedOn = today.toString()) }
        }.onFailure { Log.w("Q2I", "Play time reminder not shown", it) }
    }
}
