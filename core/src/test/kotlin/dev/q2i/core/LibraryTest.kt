package dev.q2i.core

import java.io.File
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LibraryTest {
    private val now = TestSupport.now

    private fun app(
        pkg: String, label: String, kind: AppKind = AppKind.VR, source: AppSource = AppSource.STORE,
        lastUsed: Instant? = null, size: Long? = null, installed: Instant? = null,
    ) = LibraryApp(pkg, label, kind, source, lastUsed = lastUsed, sizeBytes = size, installedAt = installed)

    private val beat = app("com.beatgames.beatsaber", "Beat Saber", size = 2_000)
    private val blade = app("com.WarpFrog.BladeAndSorcery", "Blade & Sorcery", size = 9_000)
    private val vail = app("com.AEXLAB.VAIL", "VAIL")
    private val side = app("quest.side.vr", "SideQuest", AppKind.PANEL, AppSource.SIDELOADED, size = 500)
    private val browser = app("com.oculus.browser", "Browser", AppKind.PANEL, AppSource.META, size = 1_000)
    private val all = listOf(beat, blade, vail, side, browser)

    // ---- Classification ----

    @Test fun classifierVrCategory() =
        assertEquals(AppKind.VR, AppClassifier.kind(setOf("android.intent.category.INFO", AppClassifier.CATEGORY_VR), null, false))

    @Test fun classifierVrOnlyMetaData() {
        // Beat Saber demo: INFO only, no head tracking feature, vr_only meta-data.
        assertEquals(AppKind.VR, AppClassifier.kind(setOf("android.intent.category.INFO"), "vr_only", false))
        assertEquals(AppKind.VR, AppClassifier.kind(emptySet(), "dual", false))
    }

    @Test fun classifierHeadTrackingRequired() =
        assertEquals(AppKind.VR, AppClassifier.kind(setOf("android.intent.category.INFO"), null, true))

    @Test fun classifierPanel() {
        assertEquals(AppKind.PANEL, AppClassifier.kind(setOf("android.intent.category.LAUNCHER"), null, false))
        assertEquals(AppKind.PANEL, AppClassifier.kind(setOf(AppClassifier.CATEGORY_2D), "2d", false))
    }

    @Test fun sourceStoreSideloadedMeta() {
        assertEquals(AppSource.STORE, AppClassifier.source("com.AEXLAB.VAIL", false, "com.oculus.ocms"))
        assertEquals(AppSource.SIDELOADED, AppClassifier.source("quest.side.vr", false, "quest.side.vr"))
        assertEquals(AppSource.SIDELOADED, AppClassifier.source("x.y", false, null))
        assertEquals(AppSource.META, AppClassifier.source("com.oculus.browser", true, null))
        assertEquals(AppSource.META, AppClassifier.source("com.meta.something", false, "com.oculus.ocms"))
    }

    // ---- Search ----

    @Test fun searchRanking() {
        assertEquals(50, LibrarySearch.score("bs", "Beat Saber", beat.pkg))
        assertEquals(50, LibrarySearch.score("bs", "Blade & Sorcery", blade.pkg))
        assertEquals(80, LibrarySearch.score("blade", "Blade & Sorcery", blade.pkg))
        assertEquals(60, LibrarySearch.score("sorc", "Blade & Sorcery", blade.pkg))
        assertEquals(100, LibrarySearch.score("VAIL", "VAIL", vail.pkg))
        assertNotNull(LibrarySearch.score("é", "Pokémon", "x.y"))
        assertEquals(80, LibrarySearch.score("pokemon", "Pokémon GO", "x.y"))
        assertNull(LibrarySearch.score("xyz", "VAIL", "com.AEXLAB.VAIL"))
        assertEquals(20, LibrarySearch.score("aexlab", "VAIL", "com.AEXLAB.VAIL"))
        assertEquals(0, LibrarySearch.score("  ", "VAIL", "com.AEXLAB.VAIL"))
        assertEquals("blade sorcery", LibrarySearch.normalize("Blade & Sorcery"))
    }

    @Test fun buildSearchTieBreaksByLabel() {
        val v = LibraryQuery.build(all, LibraryFile(), "bs", LibraryFilter.ALL, LibrarySort.SIZE, now)
        assertEquals(listOf(beat, blade), v.all)
    }

    // ---- Build ----

    @Test fun buildHidesHiddenExceptHiddenFilter() {
        val f = LibraryFile().withPrefs(vail.pkg) { it.copy(hidden = true, favourite = true) }
        val v = LibraryQuery.build(all, f, "", LibraryFilter.ALL, LibrarySort.NAME, now)
        assertFalse(vail in v.all)
        assertFalse(vail in v.favourites)
        val h = LibraryQuery.build(all, f, "", LibraryFilter.HIDDEN, LibrarySort.NAME, now)
        assertEquals(listOf(vail), h.all)
        assertEquals(1, h.counts[LibraryFilter.HIDDEN])
    }

    @Test fun buildRecentUsesOwnLaunchTime() {
        val f = LibraryFile().withPrefs(vail.pkg) { it.copy(lastLaunchedAt = now.minus(Duration.ofDays(2)).toString()) }
        val v = LibraryQuery.build(all, f, "", LibraryFilter.ALL, LibrarySort.NAME, now)
        assertEquals(listOf(vail), v.recent)
    }

    @Test fun buildRecentCutoff30Days() {
        val apps = listOf(
            beat.copy(lastUsed = now.minus(Duration.ofDays(31))),
            blade.copy(lastUsed = now.minus(Duration.ofDays(1))),
            vail.copy(lastUsed = now.minus(Duration.ofHours(1))),
        )
        val v = LibraryQuery.build(apps, LibraryFile(), "", LibraryFilter.ALL, LibrarySort.NAME, now)
        assertEquals(listOf(vail.pkg, blade.pkg), v.recent.map { it.pkg })
    }

    @Test fun buildRecentSkipsMetaPanels() {
        val apps = listOf(browser.copy(lastUsed = now.minusSeconds(60)), vail.copy(lastUsed = now.minusSeconds(120)))
        val v = LibraryQuery.build(apps, LibraryFile(), "", LibraryFilter.ALL, LibrarySort.NAME, now)
        assertEquals(listOf(vail.pkg), v.recent.map { it.pkg })
    }

    @Test fun buildRecentCapped() {
        val apps = (1..12).map { app("a.b$it", "App $it", lastUsed = now.minus(Duration.ofHours(it.toLong()))) }
        val v = LibraryQuery.build(apps, LibraryFile(), "", LibraryFilter.ALL, LibrarySort.NAME, now)
        assertEquals(LibraryQuery.RECENT_MAX, v.recent.size)
        assertEquals("a.b1", v.recent.first().pkg)
    }

    @Test fun buildSearchClearsSections() {
        val f = LibraryFile().withPrefs(beat.pkg) { it.copy(favourite = true, lastLaunchedAt = now.toString()) }
        val plain = LibraryQuery.build(all, f, "", LibraryFilter.ALL, LibrarySort.NAME, now)
        assertEquals(listOf(beat), plain.favourites)
        assertEquals(listOf(beat), plain.recent)
        val searching = LibraryQuery.build(all, f, "beat", LibraryFilter.ALL, LibrarySort.NAME, now)
        assertTrue(searching.favourites.isEmpty() && searching.recent.isEmpty())
        assertEquals(listOf(beat), searching.all)
    }

    @Test fun buildSortSizeUnknownLast() {
        val v = LibraryQuery.build(all, LibraryFile(), "", LibraryFilter.ALL, LibrarySort.SIZE, now)
        assertEquals(listOf(blade, beat, browser, side, vail), v.all)
    }

    @Test fun buildSortNameAndInstalled() {
        val apps = listOf(vail.copy(installedAt = now), beat.copy(installedAt = now.minusSeconds(60)), side)
        assertEquals(listOf(beat, side, vail).map { it.pkg }, LibraryQuery.build(apps, LibraryFile(), "", LibraryFilter.ALL, LibrarySort.NAME, now).all.map { it.pkg })
        assertEquals(listOf(vail, beat, side).map { it.pkg }, LibraryQuery.build(apps, LibraryFile(), "", LibraryFilter.ALL, LibrarySort.INSTALLED, now).all.map { it.pkg })
    }

    @Test fun countsPerFilter() {
        val f = LibraryFile().withPrefs(blade.pkg) { it.copy(hidden = true) }
        val c = LibraryQuery.build(all, f, "", LibraryFilter.ALL, LibrarySort.NAME, now).counts
        assertEquals(4, c[LibraryFilter.ALL])
        assertEquals(2, c[LibraryFilter.VR])
        assertEquals(2, c[LibraryFilter.PANEL])
        assertEquals(1, c[LibraryFilter.SIDELOADED])
        assertEquals(1, c[LibraryFilter.META])
        assertEquals(1, c[LibraryFilter.HIDDEN])
    }

    @Test fun filterVrOnly() {
        val v = LibraryQuery.build(all, LibraryFile(), "", LibraryFilter.VR, LibrarySort.NAME, now)
        assertEquals(listOf(beat, blade, vail), v.all)
    }

    // ---- Prefs ----

    @Test fun withPrefsDropsDefaults() {
        val f = LibraryFile().withPrefs(vail.pkg) { it.copy(favourite = true) }
        assertTrue(f.prefs(vail.pkg).favourite)
        val back = f.withPrefs(vail.pkg) { it.copy(favourite = false) }
        assertTrue(back.apps.isEmpty())
    }

    @Test fun cleanLaunchForFollowsGlobal() {
        val f = LibraryFile(cleanLaunch = CleanLaunchSettings(enabled = true))
        assertTrue(f.cleanLaunchFor(vail.pkg))
        assertFalse(f.withPrefs(vail.pkg) { it.copy(cleanLaunch = false) }.cleanLaunchFor(vail.pkg))
        assertTrue(LibraryFile().withPrefs(vail.pkg) { it.copy(cleanLaunch = true) }.cleanLaunchFor(vail.pkg))
        assertFalse(LibraryFile().cleanLaunchFor(vail.pkg))
    }
}

class LibraryStoreTest {
    private val dir = TestSupport.tempDir()
    private val store = LibraryStore(dir)

    @Test fun roundTrip() {
        val written = store.update { f ->
            f.withPrefs("com.AEXLAB.VAIL") { it.copy(favourite = true, launchCount = 2) }
                .copy(sort = LibrarySort.LAST_PLAYED, filter = LibraryFilter.VR, cleanLaunch = CleanLaunchSettings(enabled = true, alsoStop = listOf("a.b")))
        }
        assertEquals(written, LibraryStore(dir).read())
        val text = File(dir, "library.json").readText()
        assertTrue("\"last_played\"" in text && "\"favourite\": true" in text.replace("\":true", "\": true"))
    }

    @Test fun brokenJsonKeptAsBad() {
        File(dir, "library.json").writeText("{ not json")
        assertEquals(LibraryFile(), store.read())
        assertTrue(File(dir, "library.json.bad").isFile)
        assertFalse(File(dir, "library.json").exists())
    }

    @Test fun unknownKeysIgnored() {
        File(dir, "library.json").writeText("""{"schema":1,"future":42,"apps":{"x.y":{"hidden":true,"newField":"z"}},"sort":"size"}""")
        val f = store.read()
        assertTrue(f.prefs("x.y").hidden)
        assertEquals(LibrarySort.SIZE, f.sort)
    }
}

/** The Library visibility rule, checked against the real Quest 2 catalog. */
class LibraryVisibilityTest {
    private val catalog = Catalog.parse(File("../catalog/hollywood-UP1A.231005.007.A1-vros209.json").readText())

    private fun listed(pkg: String) = LibraryVisibility.listed(pkg, catalog[pkg], DebloatEngine.isMetaPackage(pkg) || catalog[pkg] != null)

    @Test fun setupEnvironmentAndSystemPanelsAreHidden() {
        listOf(
            "com.oculus.firsttimenux", "com.oculus.MiramarSetupRetail", "com.oculus.mobile_mrc_setup", "com.meta.handseducationmodule",
            "com.oculus.nux.ota", "com.meta.environment.prod.theaterhome", "com.meta.shell.env.vista.calming", "com.meta.environment.prod.nuxd",
            "com.oculus.panelapp.settings", "com.oculus.panelapp.library", "com.oculus.accountscenter", "com.oculus.vrprivacycheckup",
            "com.oculus.guardiansetup", "com.android.settings",
        ).forEach { assertFalse(listed(it), it) }
    }

    @Test fun userFacingMetaAppsStay() {
        listOf(
            "com.oculus.browser", "com.oculus.tv", "com.oculus.store", "com.facebook.horizon", "com.oculus.explore", "com.oculus.hzosgallery",
            "com.oculus.horizonmediaplayer", "com.oculus.systemutilities", "com.oculus.metacam", "com.oculus.fitnesstracker",
            "com.oculus.socialplatform", "com.oculus.remotedesktop",
        ).forEach { assertTrue(listed(it), it) }
    }

    @Test fun everyHiddenCategoryEntryIsHiddenAndExtrasExist() {
        catalog.entries.filter { it.category in LibraryVisibility.HIDDEN_CATEGORIES }.forEach { assertFalse(listed(it.id), it.id) }
        // A typo in the extra list would silently stop hiding it.
        LibraryVisibility.HIDDEN_PACKAGES.forEach { assertNotNull(catalog[it], "$it is not in the catalog") }
    }

    @Test fun uncataloguedPackages() {
        // Games and other apps are always listed, whatever their name.
        assertTrue(LibraryVisibility.listed("com.beatgames.beatsaber", null, false))
        assertTrue(LibraryVisibility.listed("com.example.setupwizardgame", null, false))
        // A Meta setup or environment package the catalog does not know yet.
        assertFalse(LibraryVisibility.listed("com.oculus.newdevicesetup", null, true))
        assertFalse(LibraryVisibility.listed("com.meta.shell.env.vista.sunset", null, true))
        assertTrue(LibraryVisibility.listed("com.oculus.newmediaapp", null, true))
    }
}

class LibraryCacheStoreTest {
    private val dir = TestSupport.tempDir()
    private val store = LibraryCacheStore(dir)
    private val apps = mapOf(
        "com.beatgames.beatsaber" to LibraryCacheEntry(1_700_000_000_000, "Beat Saber", AppKind.VR, AppSource.STORE),
        "com.oculus.browser" to LibraryCacheEntry(5, "Browser", AppKind.PANEL, AppSource.META),
    )

    @Test fun roundTrip() {
        store.write("v1/en-US", apps)
        assertEquals(apps, LibraryCacheStore(dir).read("v1/en-US"))
    }

    @Test fun otherKeyOrSchemaIsEmpty() {
        store.write("v1/en-US", apps)
        assertEquals(emptyMap(), store.read("v2/en-US"))
        assertEquals(emptyMap(), store.read("v1/de-DE"))
        val f = File(dir, "library-cache.json")
        f.writeText(f.readText().replace("\"schema\":${LibraryCacheFile.SCHEMA}", "\"schema\":${LibraryCacheFile.SCHEMA + 1}"))
        assertEquals(emptyMap(), store.read("v1/en-US"))
    }

    @Test fun missingFileIsEmpty() = assertEquals(emptyMap(), store.read("k"))

    @Test fun corruptFileIsEmptyAndDeleted() {
        File(dir, "library-cache.json").writeText("{ \"apps\": { \"x\": { \"kind\": \"spaceship\"")
        assertEquals(emptyMap(), store.read("k"))
        assertFalse(File(dir, "library-cache.json").exists())
        store.write("k", apps)
        assertEquals(apps, store.read("k"))
    }

    @Test fun unknownKindIsCorruptNotCrash() {
        File(dir, "library-cache.json").writeText(
            """{"schema":${LibraryCacheFile.SCHEMA},"key":"k","apps":{"x.y":{"updatedAt":1,"label":"X","kind":"hologram","source":"meta"}}}""",
        )
        assertEquals(emptyMap(), store.read("k"))
    }
}
