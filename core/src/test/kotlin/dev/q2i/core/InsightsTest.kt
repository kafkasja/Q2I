package dev.q2i.core

import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InsightsTest {
    private val now = TestSupport.now
    private val engine = InsightsEngine(TestSupport.clock)
    private fun daysAgo(d: Long): Instant = now.minus(Duration.ofDays(d))
    private val cat = TestSupport.catalog

    private fun userApp(pkg: String, lastUsedDaysAgo: Long?, bytes: Long, background: Int = 0, installedDaysAgo: Long = 200) =
        AppInfo(pkg, pkg.substringAfterLast('.'), isSystem = false, installedBytes = bytes, lastUsed = lastUsedDaysAgo?.let(::daysAgo),
            installedAt = daysAgo(installedDaysAgo), backgroundRuns7d = background)

    private fun run(vararg apps: AppInfo, bridge: Boolean = true, profile: Profile? = null, log: List<LogEntry> = emptyList(), drift: List<DriftItem> = emptyList()) =
        engine.evaluate(InsightInput(apps.toList(), log, drift, bridge, profile, metaProcesses = 19))

    @Test fun suggestsUninstallForBigUnusedApp() {
        val r = run(userApp("com.game.big", 45, 3_200_000_000))
        val i = r.insights.single()
        assertEquals("unused:com.game.big", i.id)
        assertEquals(Severity.SUGGESTION, i.severity)
        assertEquals("You haven't opened big in 45 days", i.title)
        assertEquals("It uses 3.2 GB. Uninstall it to free the space?", i.body)
        assertEquals(SuggestedAction(ActionKind.UNINSTALL, "com.game.big", "Uninstall"), i.action)
        assertEquals(3_200_000_000, r.summary.reclaimableBytes)
    }

    @Test fun neverOpenedUsesInstallDate() {
        val i = run(userApp("com.game.never", null, 600_000_000, installedDaysAgo = 31)).insights.single()
        assertEquals("You haven't opened never since installing it 31 days ago", i.title)
    }

    @Test fun noUninstallForSmallOrRecentOrSystemApps() {
        val r = run(
            userApp("com.game.small", 90, 499_999_999),
            userApp("com.game.recent", 29, 5_000_000_000),
            userApp("com.oculus.tv", 90, 5_000_000_000).copy(isSystem = true),
            userApp("com.meta.sideloaded", 90, 5_000_000_000),
        )
        assertTrue(r.insights.isEmpty())
        assertEquals(0, r.summary.reclaimableBytes)
    }

    @Test fun suggestsDeepSleepForIdleBackgroundUserApp() {
        val r = run(userApp("com.chat.app", 20, 50_000_000, background = 12), userApp("com.chat.fg", 20, 50_000_000))
        val i = r.insights.single()
        assertEquals("sleep-unused:com.chat.app", i.id)
        assertEquals(ActionKind.SLEEP, i.action!!.kind)
        assertTrue(i.title.contains("20 days"))
    }

    @Test fun noDeepSleepWhenRecentlyUsedAlreadySleepingOrUninstallSuggested() {
        val r = run(
            userApp("com.a.recent", 13, 50_000_000, background = 3),
            userApp("com.a.sleeping", 40, 50_000_000, background = 3).copy(state = AppState.SLEEPING),
            userApp("com.a.big", 40, 900_000_000, background = 3),
        )
        assertEquals(listOf("unused:com.a.big"), r.insights.map { it.id })
    }

    @Test fun respectsRecentUserUndo() {
        val log = listOf(LogEntry(daysAgo(2).toString(), LogKind.wake, "com.chat.app", "", LogBy.user, true))
        assertTrue(run(userApp("com.chat.app", 20, 1, background = 1), log = log).insights.isEmpty())
        val old = listOf(LogEntry(daysAgo(10).toString(), LogKind.wake, "com.chat.app", "", LogBy.user, true))
        assertEquals(1, run(userApp("com.chat.app", 20, 1, background = 1), log = old).insights.size)
    }

    private fun meta(pkg: String, running: Boolean = true, state: AppState = AppState.NORMAL) =
        AppInfo(pkg, cat[pkg]?.label ?: pkg, isSystem = true, runningNow = running, state = state, catalog = cat[pkg])

    @Test fun suggestsMetaBackgroundPackagesOutsideProfile() {
        val r = run(
            meta("com.oculus.metrics"), // not in any profile, running
            meta("com.oculus.explore"), // in balanced profile -> profile handles it
            meta("com.oculus.vrshell"), // protected
            meta("com.oculus.handtracking"), // protected
            meta("com.oculus.store", running = false),
            meta("com.oculus.socialplatform", state = AppState.SLEEPING),
            profile = Profile.BALANCED,
        )
        val i = r.insights.single()
        assertEquals("meta-bg:com.oculus.metrics", i.id)
        assertEquals(SuggestedAction(ActionKind.SLEEP, "com.oculus.metrics", "Put to deep sleep"), i.action)
        assertEquals("Metrics is running in the background", i.title)
    }

    @Test fun metaSuggestionWithoutProfileUsesDisableWhenSleepNotAllowed() {
        val r = run(meta("com.oculus.inputextras"))
        assertEquals(ActionKind.DISABLE, r.insights.single().action!!.kind)
    }

    @Test fun driftIsAWarningWithReapply() {
        val r = run(drift = listOf(DriftItem("com.oculus.explore", "Explore", ChangeKind.DISABLE, "turned back on")))
        val i = r.insights.single()
        assertEquals(Severity.WARNING, i.severity)
        assertEquals("Explore was turned back on", i.title)
        assertEquals(ActionKind.REAPPLY, i.action!!.kind)
    }

    @Test fun bridgeMissingIsInfoWithReconnect() {
        val r = run(bridge = false)
        val i = r.insights.single()
        assertEquals("bridge", i.id)
        assertEquals(Severity.INFO, i.severity)
        assertEquals(ActionKind.RECONNECT_BRIDGE, i.action!!.kind)
        assertNull(i.pkg)
    }

    @Test fun wirelessDebuggingOffOffersTurnOn() {
        val r = engine.evaluate(
            InsightInput(emptyList(), bridgeConnected = false, wirelessDebuggingOff = true, wirelessTurnedOffSinceQ2i = true),
        )
        val i = r.insights.single()
        assertEquals("Q2I can only look right now", i.title)
        assertEquals(ActionKind.RECONNECT_BRIDGE, i.action?.kind)
        assertEquals("Let Q2I make changes", i.action?.label)
        assertTrue(i.body.startsWith("Q2I's connection was switched off since Q2I turned it on"))
    }

    @Test fun catalogVersionMismatchIsInfo() {
        val r = engine.evaluate(InsightInput(emptyList(), bridgeConnected = true, catalogVrosBuild = 209, deviceVrosBuild = 210))
        val i = r.insights.single()
        assertEquals("catalog-version", i.id)
        assertEquals(Severity.INFO, i.severity)
        assertEquals("Catalog verified on Horizon OS v209, you're on v210", i.title)
        assertTrue(engine.evaluate(InsightInput(emptyList(), bridgeConnected = true, catalogVrosBuild = 209, deviceVrosBuild = 209)).insights.isEmpty())
    }

    @Test fun orderedBySeverityThenIdAndSummaryCounts() {
        val r = run(
            userApp("com.game.big", 45, 3_200_000_000),
            meta("com.oculus.metrics"),
            meta("com.oculus.explore", running = false, state = AppState.DISABLED),
            meta("com.oculus.store", running = false, state = AppState.SLEEPING),
            meta("com.oculus.socialplatform", running = false, state = AppState.SLEEPING),
            bridge = false,
            drift = listOf(DriftItem("com.oculus.explore", "Explore", ChangeKind.DISABLE, "turned back on")),
        )
        assertEquals(listOf(Severity.WARNING, Severity.SUGGESTION, Severity.SUGGESTION, Severity.INFO), r.insights.map { it.severity })
        assertEquals(listOf("drift:com.oculus.explore", "meta-bg:com.oculus.metrics", "unused:com.game.big", "bridge"), r.insights.map { it.id })
        assertEquals(Summary(disabled = 1, sleeping = 2, reclaimableBytes = 3_200_000_000, metaProcesses = 19, baselineMetaProcesses = 27), r.summary)
    }

    @Test fun deterministic() {
        val apps = arrayOf(userApp("com.game.big", 45, 3_200_000_000), meta("com.oculus.metrics"), userApp("com.chat.app", 20, 1, background = 1))
        assertEquals(run(*apps), run(*apps.reversedArray()))
    }
}

class HumanizeTest {
    @Test fun bytes() {
        assertEquals("3.2 GB", formatBytes(3_200_000_000))
        assertEquals("512 MB", formatBytes(512_000_000))
        assertEquals("1.5 KB", formatBytes(1500))
        assertEquals("999 B", formatBytes(999))
    }

    @Test fun relative() {
        val now = TestSupport.now
        assertEquals("just now", relativeTime(now.minusSeconds(30), now))
        assertEquals("2 min ago", relativeTime(now.minusSeconds(120), now))
        assertEquals("3 h ago", relativeTime(now.minusSeconds(3 * 3600), now))
        assertEquals("yesterday", relativeTime(now.minusSeconds(30 * 3600), now))
        assertEquals("5 days ago", relativeTime(now.minusSeconds(5 * 86400), now))
    }

    @Test fun describesLogEntries() {
        val label = { _: String -> "Horizon Worlds" }
        assertEquals("Put Horizon Worlds into deep sleep", describe(LogEntry("t", LogKind.sleep, "com.x.y"), label))
        assertEquals("Turned off Horizon Worlds", describe(LogEntry("t", LogKind.disable, "com.x.y"), label))
        assertEquals("Could not do: Turned off Horizon Worlds (boom)", describe(LogEntry("t", LogKind.disable, "com.x.y", "boom", ok = false), label))
    }
}
