package dev.q2i.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CatalogTest {
    private val cat = TestSupport.catalog

    @Test fun parsesEntries() {
        assertEquals(7, cat.entries.size)
        val explore = cat["com.oculus.explore"]!!
        assertEquals("Explore", explore.label)
        assertEquals(Risk.SAFE, explore.risk)
        assertEquals(ProfileAction.DISABLE, explore.actionFor(Profile.BALANCED))
        assertEquals(ProfileAction.KEEP, explore.actionFor(Profile.STOCK))
        assertEquals(listOf(Allowed.DISABLE, Allowed.SLEEP), explore.allowed)
    }

    @Test fun ignoresUnknownKeysAndUsesSafeDefaults() {
        val c = Catalog.parse("""{"schema":1,"osBuild":"X","future":true,"packages":[{"id":"com.oculus.foo","extra":1}]}""")
        val e = c["com.oculus.foo"]!!
        assertTrue(e.protected)
        assertEquals(Risk.CRITICAL, e.risk)
        assertTrue(c.isProtected("com.oculus.foo"))
    }

    @Test fun unknownPackagesAreProtected() {
        assertNull(cat["com.oculus.whatever"])
        assertTrue(cat.isProtected("com.oculus.whatever"))
        assertFalse(cat.isProtected("com.oculus.explore"))
    }

    @Test fun selectsCatalogForBuild() {
        val newer = Catalog(cat.file.copy(vrosBuild = 211))
        val list = listOf(cat, newer)
        assertEquals(cat, Catalog.select(list, "hollywood", "TEST.BUILD.1", 209))
        assertEquals(newer, Catalog.select(list, "hollywood", "TEST.BUILD.1", 211))
        // Same Android build after a Horizon OS update: still used, newest first.
        assertEquals(newer, Catalog.select(list, "hollywood", "TEST.BUILD.1", 210))
        assertEquals(newer, Catalog.select(list, null, "TEST.BUILD.1", null))
        assertNull(Catalog.select(list, "seacliff", "TEST.BUILD.1", 209))
        assertNull(Catalog.select(list, "hollywood", "OTHER", 209))
        assertTrue(cat.verifiedOnOtherVersion(210))
        assertFalse(cat.verifiedOnOtherVersion(209))
        assertFalse(cat.verifiedOnOtherVersion(null))
    }

    @Test fun capabilities() {
        assertTrue(cat.canDisable("com.oculus.explore"))
        assertFalse(cat.canDisable("com.oculus.socialplatform"))
        assertTrue(cat.canSleep("com.oculus.socialplatform"))
        assertFalse(cat.canDisable("com.oculus.vrshell"))
        assertFalse(cat.canSleep("com.oculus.unknown"))
    }
}

class ProtectionTest {
    @Test fun hardDenylistBeatsCatalog() {
        val permissive = CatalogEntry("x", risk = Risk.SAFE, protected = false, allowed = listOf(Allowed.DISABLE))
        listOf(
            "com.oculus.vrshell", "com.oculus.systemux", "com.oculus.systemdriver", "com.oculus.vrruntimeservice",
            "com.oculus.guardian", "com.oculus.guardianservice", "com.oculus.os.vrlockscreen", "com.android.settings",
            "android", "com.oculus.updater", "dev.q2i",
        ).forEach { assertTrue(Protection.isProtected(it, permissive.copy(id = it)), it) }
    }

    @Test fun keywordsNeedExplicitCatalogReview() {
        assertTrue(Protection.isProtected("com.oculus.handtracking", null))
        assertTrue(Protection.isProtected("com.meta.controllerfw", CatalogEntry("com.meta.controllerfw", risk = Risk.SAFE, protected = false)))
        assertFalse(Protection.isProtected("com.oculus.inputextras", TestSupport.catalog["com.oculus.inputextras"]))
    }

    @Test fun criticalRiskIsAlwaysProtected() {
        assertTrue(Protection.isProtected("com.oculus.x", CatalogEntry("com.oculus.x", risk = Risk.CRITICAL, protected = false, allowed = listOf(Allowed.DISABLE))))
    }
}
