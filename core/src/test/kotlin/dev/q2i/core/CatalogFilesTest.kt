package dev.q2i.core

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Checks the real catalog files shipped in the app (repo-root catalog/ folder). */
class CatalogFilesTest {
    private val files = File("../catalog").listFiles { f -> f.name.endsWith(".json") }.orEmpty().toList()

    @Test fun everyCatalogParsesAndNamesItsBuild() {
        files.forEach { f ->
            val c = Catalog.parse(f.readText())
            assertEquals(1, c.file.schema, f.name)
            assertTrue(f.name.contains(c.file.osBuild), "${f.name} should contain ${c.file.osBuild}")
            assertEquals(c.entries.size, c.file.packages.size, "${f.name} has duplicate ids")
        }
    }

    @Test fun questTwoCatalogLoads() {
        val f = File("../catalog/hollywood-UP1A.231005.007.A1-vros209.json")
        assertTrue(f.isFile, "missing $f")
        val c = Catalog.parse(f.readText())
        assertEquals("hollywood", c.file.device)
        assertEquals(209, c.file.vrosBuild)
        assertTrue(c.entries.size >= 100)
        assertEquals(c, Catalog.select(listOf(c), "hollywood", "UP1A.231005.007.A1", 210))
        assertTrue(c.verifiedOnOtherVersion(210))
        assertTrue(c.entries.any { c.canDisable(it.id) } && c.entries.any { c.canSleep(it.id) })
    }

    @Test fun profilesNeverTouchProtectedPackages() {
        files.forEach { f ->
            val c = Catalog.parse(f.readText())
            val engine = DebloatEngine(FakeShell(), c, StateStore(TestSupport.tempDir()), c.file.osBuild, TestSupport.clock)
            for (p in Profile.entries) {
                val plan = engine.planProfile(p, c.entries.map { it.id }.toSet())
                plan.changes.forEach { ch ->
                    assertTrue(!c.isProtected(ch.pkg), "${f.name}/${p.id} would change protected ${ch.pkg}")
                    assertTrue(ch.risk < Risk.HIGH, "${f.name}/${p.id} includes high-risk ${ch.pkg}")
                }
            }
            listOf("com.oculus.vrshell", "com.oculus.systemux", "com.oculus.updater", "android").forEach {
                assertTrue(c.isProtected(it), "${f.name}: $it must be protected")
            }
        }
    }
}
