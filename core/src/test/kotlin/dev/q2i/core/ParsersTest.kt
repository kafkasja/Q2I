package dev.q2i.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ParsersTest {
    @Test fun disabledPackages() {
        val out = "package:com.meta.credentialsmanager\r\npackage:com.oculus.explore\n\n"
        assertEquals(setOf("com.meta.credentialsmanager", "com.oculus.explore"), Parsers.disabledPackages(out))
        assertEquals(emptySet(), Parsers.disabledPackages(""))
    }

    @Test fun standbyBucket() {
        assertEquals(40, Parsers.standbyBucket("40\n"))
        assertEquals(5, Parsers.standbyBucket("5"))
        assertNull(Parsers.standbyBucket("\nException occurred while executing 'get-standby-bucket':\n"))
    }

    @Test fun runAnyInBackground() {
        assertEquals("default", Parsers.runAnyInBackground("RUN_ANY_IN_BACKGROUND: default\n"))
        assertEquals("ignore", Parsers.runAnyInBackground("RUN_ANY_IN_BACKGROUND: ignore; time=+3m12s ago\n"))
        assertEquals("default", Parsers.runAnyInBackground("No operations.\nDefault mode: allow\n"))
    }

    @Test fun processes() {
        val ps = "NAME\ninit\ncom.oculus.vrshell\ncom.oculus.socialplatform:graphqlprefetchjobservice\ncom.meta.systemui\n" +
            "com.facebook.spatial_persistence_service\nhorizonos.openxr.runtimebroker\nvendor.oculus.hardware.wifi@1.0-service\ncom.beatgames.beatsaber\n"
        val list = Parsers.processes(ps)
        assertEquals(8, list.size)
        assertEquals(5, Parsers.metaProcessCount(list))
        assertEquals("com.oculus.socialplatform", Parsers.processPackage(list[2]))
    }

    @Test fun commandsRejectInjection() {
        assertEquals("pm disable-user --user 0 com.oculus.explore", Commands.disable("com.oculus.explore"))
        assertEquals("am set-standby-bucket com.x.y restricted", Commands.setBucket("com.x.y", Buckets.RESTRICTED))
        assertFailsWith<IllegalArgumentException> { Commands.disable("com.x; reboot") }
        assertFailsWith<IllegalStateException> { Commands.setBucket("com.x.y", Buckets.EXEMPT) }
    }

    @Test fun allBuckets() {
        // As printed by `am get-standby-bucket` on the Quest 2 (Android 14).
        val out = "com.magnopus.ElixirStore: 45\r\ncom.android.cts.priv.ctsshim: 10\ncom.oculus.assetdelivery: 5\n\nnot a line\n"
        assertEquals(
            mapOf("com.magnopus.ElixirStore" to 45, "com.android.cts.priv.ctsshim" to 10, "com.oculus.assetdelivery" to 5),
            Parsers.allBuckets(out),
        )
        assertEquals(emptyMap(), Parsers.allBuckets(""))
    }

    @Test fun runAnyInBackgroundAll() {
        val cmd = Commands.getRunAnyInBackgroundAll(listOf("com.a.b", "com.c.d", "com.e.f"))
        assertEquals(
            "echo '@@Q2I@@com.a.b'; cmd appops get com.a.b RUN_ANY_IN_BACKGROUND; echo '@@Q2I@@com.c.d'; " +
                "cmd appops get com.c.d RUN_ANY_IN_BACKGROUND; echo '@@Q2I@@com.e.f'; cmd appops get com.e.f RUN_ANY_IN_BACKGROUND; " +
                "echo '@@Q2I@@END'",
            cmd,
        )
        assertFailsWith<IllegalArgumentException> { Commands.getRunAnyInBackgroundAll(listOf("com.a.b; reboot")) }
        val out = "@@Q2I@@com.a.b\nRUN_ANY_IN_BACKGROUND: ignore; time=+3m ago\n" +
            "@@Q2I@@com.c.d\nNo operations.\nDefault mode: allow\n" +
            "@@Q2I@@com.e.f\nException occurred while executing 'get':\njava.lang.IllegalArgumentException: Unknown package: com.e.f\n" +
            "@@Q2I@@END\n"
        assertEquals(mapOf("com.a.b" to "ignore", "com.c.d" to "default", "com.e.f" to "default"), Parsers.runAnyInBackgroundAll(out))
        // Cut off before the end marker: nothing is trusted.
        assertNull(Parsers.runAnyInBackgroundAll("@@Q2I@@com.a.b\nRUN_ANY_IN_BACKGROUND: ignore\n"))
        // An injected mode still reads as default.
        assertEquals(mapOf("com.a.b" to "default"), Parsers.runAnyInBackgroundAll("@@Q2I@@com.a.b\nRUN_ANY_IN_BACKGROUND: evil\n@@Q2I@@END"))
    }
}
