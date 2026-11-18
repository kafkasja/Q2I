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
}
