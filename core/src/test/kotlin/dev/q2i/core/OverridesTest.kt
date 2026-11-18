package dev.q2i.core

import kotlinx.coroutines.runBlocking
import java.io.File
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OverridesTest {
    private val pkgs = arrayOf(
        "com.oculus.explore", "com.oculus.store", "com.oculus.socialplatform", "com.oculus.metrics",
        "com.oculus.vrshell", "com.oculus.handtracking", "com.oculus.inputextras", "com.beatgames.beatsaber",
    )
    private val shell = FakeShell(TestSupport.deviceStates(*pkgs))
    private val dir = TestSupport.tempDir()
    private val store = StateStore(dir)
    private val cat = TestSupport.catalog
    private val engine = DebloatEngine(shell, cat, store, "TEST.BUILD.1", TestSupport.clock, TestSupport.userApps)
    private val installed = pkgs.toSet()

    private fun kinds(plan: Plan) = plan.changes.map { it.pkg to it.kind }

    // ---- Precedence matrix ----

    /**
     * explore: minimal=disable, balanced=disable, allows disable+sleep.
     * Every override wins over every profile; FOLLOW_PROFILE gives the profile's action.
     */
    @Test fun overrideWinsOverEveryProfile() {
        val expected = mapOf(
            Override.FOLLOW_PROFILE to mapOf(Profile.MINIMAL to ProfileAction.DISABLE, Profile.BALANCED to ProfileAction.DISABLE, Profile.STOCK to ProfileAction.KEEP),
            Override.KEEP_ON to mapOf(Profile.MINIMAL to ProfileAction.KEEP, Profile.BALANCED to ProfileAction.KEEP, Profile.STOCK to ProfileAction.KEEP),
            Override.SLEEP to mapOf(Profile.MINIMAL to ProfileAction.SLEEP, Profile.BALANCED to ProfileAction.SLEEP, Profile.STOCK to ProfileAction.SLEEP),
            Override.OFF to mapOf(Profile.MINIMAL to ProfileAction.DISABLE, Profile.BALANCED to ProfileAction.DISABLE, Profile.STOCK to ProfileAction.DISABLE),
        )
        for ((o, byProfile) in expected) for ((p, action) in byProfile) {
            val r = Policy.resolve("com.oculus.explore", cat, p, o)
            assertEquals(action, r.action, "$o / $p")
            assertEquals(if (o == Override.FOLLOW_PROFILE) action == ProfileAction.KEEP else false, r.source == Source.DEFAULT, "$o / $p source")
            if (o != Override.FOLLOW_PROFILE) assertEquals(Source.USER, r.source)
        }
    }

    @Test fun protectionWinsOverOverridesAndProfiles() {
        for (o in Override.entries) for (p in Profile.entries) {
            assertEquals(ProfileAction.KEEP, Policy.resolve("com.oculus.vrshell", cat, p, o).action)
            assertEquals(ProfileAction.KEEP, Policy.resolve("com.oculus.handtracking", cat, p, o).action)
        }
        assertEquals(Source.PROTECTED, Policy.resolve("com.oculus.vrshell", cat, Profile.MINIMAL, Override.FOLLOW_PROFILE).source)
    }

    @Test fun catalogLimitsDegradeOverride() {
        // socialplatform only allows sleep.
        val r = Policy.resolve("com.oculus.socialplatform", cat, Profile.STOCK, Override.OFF)
        assertEquals(ProfileAction.SLEEP, r.action)
        assertEquals(Source.LIMITED, r.source)
        // inputextras only allows disable.
        assertEquals(ProfileAction.KEEP, Policy.resolve("com.oculus.inputextras", cat, Profile.STOCK, Override.SLEEP).action)
    }

    @Test fun overridesAreRefusedForProtectedOrDisallowed() {
        assertEquals(DebloatEngine.PROTECTED, engine.setOverride("com.oculus.vrshell", Override.KEEP_ON))
        assertEquals(DebloatEngine.PROTECTED, engine.setOverride("com.oculus.handtracking", Override.OFF))
        assertEquals(DebloatEngine.PROTECTED, engine.setOverride("com.android.settings", Override.SLEEP, userApp = true))
        assertNotNull(engine.setOverride("com.oculus.socialplatform", Override.OFF))
        assertNotNull(engine.setOverride("com.oculus.inputextras", Override.SLEEP))
        assertNull(engine.setOverride("com.oculus.vrshell", Override.FOLLOW_PROFILE))
        assertTrue(store.readOverrides().isEmpty())
        assertEquals(setOf(Override.FOLLOW_PROFILE), Policy.allowedOverrides("com.oculus.vrshell", cat, false))
        assertEquals(
            setOf(Override.FOLLOW_PROFILE, Override.KEEP_ON, Override.SLEEP),
            Policy.allowedOverrides("com.beatgames.beatsaber", cat, userApp = true),
        )
    }

    @Test fun keepOnBrowserSurvivesMinimal() {
        assertNull(engine.setOverride("com.oculus.explore", Override.KEEP_ON))
        assertNull(engine.setOverride("com.oculus.metrics", Override.OFF))
        val plan = engine.planProfile(Profile.MINIMAL, installed)
        assertEquals(
            listOf(
                "com.oculus.metrics" to ChangeKind.DISABLE, // not in any profile, but the user turned it off
                "com.oculus.socialplatform" to ChangeKind.SLEEP,
                "com.oculus.store" to ChangeKind.DISABLE,
            ),
            kinds(plan),
        )
        assertTrue(plan.changes.first { it.pkg == "com.oculus.metrics" }.reason.startsWith("You chose"))
    }

    @Test fun keepOnUndoesWhatAProfileDid() = runBlocking {
        assertTrue(engine.apply(engine.planProfile(Profile.MINIMAL, installed), LogBy.profile).ok)
        assertNull(engine.setOverride("com.oculus.explore", Override.KEEP_ON))
        val plan = engine.planProfile(Profile.MINIMAL, installed)
        assertEquals(listOf("com.oculus.explore" to ChangeKind.ENABLE), kinds(plan))
        assertEquals("You chose to keep this on", plan.changes.single().reason)
    }

    @Test fun userAppOverrideOnlySleeps() {
        assertNull(engine.setOverride("com.beatgames.beatsaber", Override.SLEEP, userApp = true))
        val plan = engine.planProfile(Profile.STOCK, installed)
        val c = plan.changes.single()
        assertEquals("com.beatgames.beatsaber" to ChangeKind.SLEEP, c.pkg to c.kind)
        assertTrue(c.userApp)
        assertNull(engine.refusal(c))
    }

    @Test fun planPackageFollowsOverrideThenProfile() {
        val off = engine.planPackage("com.oculus.store", Profile.BALANCED, Override.OFF, disabled = false, sleeping = true)
        assertEquals(listOf("com.oculus.store" to ChangeKind.WAKE, "com.oculus.store" to ChangeKind.DISABLE), kinds(off))
        val follow = engine.planPackage("com.oculus.store", Profile.BALANCED, Override.FOLLOW_PROFILE, disabled = true, sleeping = false)
        assertEquals(listOf("com.oculus.store" to ChangeKind.ENABLE, "com.oculus.store" to ChangeKind.SLEEP), kinds(follow))
        val keep = engine.planPackage("com.oculus.store", null, Override.FOLLOW_PROFILE, disabled = false, sleeping = true)
        assertEquals(listOf("com.oculus.store" to ChangeKind.WAKE), kinds(keep))
        assertNull(keep.profile) // a single-app change never changes the active profile
        val prot = engine.planPackage("com.oculus.vrshell", Profile.MINIMAL, Override.OFF, disabled = false, sleeping = false)
        assertTrue(prot.isEmpty)
    }

    // ---- Manual changes are remembered ----

    @Test fun manualToggleIsRecordedAsOverride() = runBlocking {
        engine.apply(engine.planProfile(Profile.MINIMAL, installed), LogBy.profile)
        assertTrue(store.readOverrides().isEmpty()) // profile plans never create overrides
        assertTrue(engine.apply(engine.planToggle("com.oculus.explore", ChangeKind.ENABLE), LogBy.user).ok)
        assertTrue(engine.apply(engine.planToggle("com.oculus.metrics", ChangeKind.SLEEP), LogBy.user).ok)
        assertEquals(mapOf("com.oculus.explore" to Override.KEEP_ON, "com.oculus.metrics" to Override.SLEEP), store.readOverrides())
        // Re-applying Minimal leaves the browser-like choice alone.
        assertFalse(engine.planProfile(Profile.MINIMAL, installed).packages.contains("com.oculus.explore"))
    }

    // ---- Drift ----

    @Test fun driftIgnoresPackagesKeptOnAndCleansApplied() = runBlocking {
        engine.apply(engine.planProfile(Profile.BALANCED, installed), LogBy.profile)
        shell.state["com.oculus.explore"] = shell.state.getValue("com.oculus.explore").copy(enabled = true)
        shell.state["com.oculus.store"] = PackageState(true, 10, "default")
        store.updateOverrides { it + ("com.oculus.explore" to Override.KEEP_ON) }
        val drift = engine.checkDrift()
        assertEquals(listOf("com.oculus.store"), drift.map { it.pkg })
        assertFalse("com.oculus.explore" in store.readApplied().disabled)
        // Even if handed a stale drift list, a kept-on package is never re-applied.
        val stale = listOf(DriftItem("com.oculus.explore", "Explore", ChangeKind.DISABLE, "turned back on")) + drift
        assertTrue(engine.reapply(stale, LogBy.boot).ok)
        assertTrue(shell.state.getValue("com.oculus.explore").enabled)
        assertEquals(PackageState(true, 45, "ignore"), shell.state["com.oculus.store"])
    }

    // ---- Plan line selection ----

    @Test fun excludedLinesAreNotApplied() = runBlocking {
        val plan = engine.planProfile(Profile.MINIMAL, installed).excluding(setOf("com.oculus.store"))
        assertEquals(listOf("com.oculus.explore", "com.oculus.socialplatform"), plan.packages)
        assertTrue(engine.apply(plan, LogBy.profile).ok)
        assertTrue(shell.state.getValue("com.oculus.store").enabled)
        assertEquals(PackageState(true, 40, "default"), shell.state["com.oculus.store"])
        assertEquals("minimal", store.readApplied().profile)
        assertTrue(plan.excluding(emptySet()) === plan)
    }

    @Test fun excludingRemovesBothStepsOfAPackage() {
        val p = Plan(
            listOf(
                Change("a", "A", ChangeKind.WAKE, "x", Risk.SAFE),
                Change("a", "A", ChangeKind.DISABLE, "x", Risk.SAFE),
                Change("b", "B", ChangeKind.SLEEP, "x", Risk.SAFE),
            ),
        )
        assertEquals(listOf("b"), p.excluding(setOf("a")).packages)
    }

    // ---- Custom profiles ----

    @Test fun customProfileUsesBasePlusOwnActions() = runBlocking {
        val custom = CustomProfile("custom-1", "Mine", base = "minimal", actions = mapOf("com.oculus.store" to ProfileAction.KEEP, "com.oculus.metrics" to ProfileAction.SLEEP))
        val plan = engine.planProfile(custom, installed)
        assertEquals(
            listOf(
                "com.oculus.explore" to ChangeKind.DISABLE,
                "com.oculus.metrics" to ChangeKind.SLEEP,
                "com.oculus.socialplatform" to ChangeKind.SLEEP,
            ),
            kinds(plan),
        )
        assertTrue(plan.changes.first().reason.startsWith("Mine turns this off"))
        assertTrue(engine.apply(plan, LogBy.profile).ok)
        assertEquals("custom-1", store.readApplied().profile)
        assertEquals(custom, Profiles.resolve("custom-1", listOf(custom)))
        assertEquals(Profile.STOCK, Profiles.resolve("stock", listOf(custom)))
        assertNull(Profiles.resolve("custom-9", listOf(custom)))
    }

    @Test fun overridesWinOverCustomProfile() {
        val custom = CustomProfile("custom-1", "Mine", base = "stock", actions = mapOf("com.oculus.explore" to ProfileAction.DISABLE))
        store.updateOverrides { mapOf("com.oculus.explore" to Override.KEEP_ON) }
        assertTrue(engine.planProfile(custom, installed).isEmpty)
    }

    @Test fun unknownBaseFallsBackToStock() {
        val custom = CustomProfile("custom-1", "Odd", base = "nope")
        assertEquals(Profile.STOCK, custom.baseProfile)
        assertTrue(engine.planProfile(custom, installed).isEmpty)
    }

    @Test fun newIdsAreUnique() {
        val a = CustomProfile(Profiles.newId(emptyList()), "A")
        val b = CustomProfile(Profiles.newId(listOf(a)), "B")
        val c = CustomProfile(Profiles.newId(listOf(b)), "C")
        assertEquals(3, setOf(a.id, b.id, c.id).size)
    }

    // ---- Persistence ----

    @Test fun overridesRoundTripInDocumentedFormat() {
        store.writeOverrides(mapOf("com.oculus.browser" to Override.KEEP_ON, "com.oculus.store" to Override.SLEEP, "x" to Override.OFF, "y" to Override.FOLLOW_PROFILE))
        val text = File(dir, "overrides.json").readText()
        assertTrue(text.contains("\"schema\""))
        assertTrue(text.contains("\"com.oculus.browser\": \"keep_on\"") || text.contains("\"com.oculus.browser\":\"keep_on\""), text)
        assertFalse(text.contains("\"y\""))
        assertEquals(mapOf("com.oculus.browser" to Override.KEEP_ON, "com.oculus.store" to Override.SLEEP, "x" to Override.OFF), StateStore(dir).readOverrides())
    }

    @Test fun overridesFileWrittenByHandIsRead() {
        File(dir, "overrides.json").writeText("""{"schema":1,"overrides":{"com.oculus.browser":"keep_on","a":"sleep","b":"off"}}""")
        assertEquals(mapOf("com.oculus.browser" to Override.KEEP_ON, "a" to Override.SLEEP, "b" to Override.OFF), store.readOverrides())
        File(dir, "overrides.json").writeText("not json")
        assertTrue(store.readOverrides().isEmpty())
    }

    @Test fun profilesRoundTrip() {
        val ps = listOf(
            CustomProfile("custom-1", "Quiet", "minimal", mapOf("com.oculus.store" to ProfileAction.KEEP)),
            CustomProfile("custom-2", "Kids", "balanced"),
        )
        store.writeProfiles(ps)
        assertEquals(ps, StateStore(dir).readProfiles())
        store.updateProfiles { it.map { p -> if (p.id == "custom-2") p.copy(name = "Family") else p } }
        assertEquals("Family", store.readProfiles()[1].name)
        assertTrue(File(dir, "profiles.json").readText().contains("\"base\""))
    }

    // ---- Insights ----

    @Test fun insightsNeverSuggestChangingAKeptOnApp() {
        val insights = InsightsEngine(TestSupport.clock)
        val now = TestSupport.now
        val store = AppInfo("com.oculus.store", "Store", isSystem = true, runningNow = true, catalog = cat["com.oculus.store"])
        val game = AppInfo(
            "com.chat.app", "Chat", isSystem = false, installedBytes = 900_000_000, backgroundRuns7d = 5,
            lastUsed = now.minus(Duration.ofDays(40)), installedAt = now.minus(Duration.ofDays(100)),
        )
        val drift = listOf(DriftItem("com.oculus.explore", "Explore", ChangeKind.DISABLE, "turned back on"))
        val without = insights.evaluate(InsightInput(listOf(store, game), drift = drift, bridgeConnected = true))
        assertEquals(setOf("meta-bg:com.oculus.store", "unused:com.chat.app", "drift:com.oculus.explore"), without.insights.map { it.id }.toSet())
        assertEquals(ActionKind.KEEP_ON, without.insights.first { it.id.startsWith("drift") }.secondary?.kind)

        val keep = mapOf("com.oculus.store" to Override.KEEP_ON, "com.chat.app" to Override.KEEP_ON, "com.oculus.explore" to Override.KEEP_ON)
        val with = insights.evaluate(InsightInput(listOf(store, game), drift = drift, bridgeConnected = true, overrides = keep))
        assertTrue(with.insights.isEmpty(), with.insights.toString())
    }

    @Test fun insightsUseCustomProfile() {
        val insights = InsightsEngine(TestSupport.clock)
        val store = AppInfo("com.oculus.store", "Store", isSystem = true, runningNow = true, catalog = cat["com.oculus.store"])
        val sleeps = CustomProfile("custom-1", "Mine", "stock", mapOf("com.oculus.store" to ProfileAction.SLEEP))
        val r = insights.evaluate(InsightInput(listOf(store), bridgeConnected = true, profile = sleeps))
        assertTrue(r.insights.isEmpty())
    }

    @Test fun describeNamesTheSource() {
        assertEquals("Off because of the Minimal profile", Policy.resolve("com.oculus.explore", cat, Profile.MINIMAL, Override.FOLLOW_PROFILE).describe())
        assertEquals("Kept on by you", Policy.resolve("com.oculus.explore", cat, Profile.MINIMAL, Override.KEEP_ON).describe())
        assertEquals("On: protected, so Q2I never changes it", Policy.resolve("com.oculus.vrshell", cat, Profile.MINIMAL, Override.FOLLOW_PROFILE).describe())
    }
}
