package dev.q2i.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class UpdateParsersTest {
    private val netstats = Fixtures.text("netstats-uid.txt")
    private val ocms = Fixtures.text("ocms-components.txt")

    @Test fun rxSinceSkipsOldBucketsTaggedRowsAndTagSection() {
        assertEquals(216_813_013L, UpdateParsers.rxBytesSince(netstats, 1061, 1_794_952_800L - 1))
    }

    @Test fun rxSinceSumsEveryBucketThatEndsLater() {
        assertEquals(1_110_043_758L + 216_813_013L, UpdateParsers.rxBytesSince(netstats, 1061, 1_794_074_400L))
    }

    @Test fun rxSinceAfterLastBucketIsZero() {
        assertEquals(0L, UpdateParsers.rxBytesSince(netstats, 1061, 1_794_960_001L))
    }

    @Test fun rxSinceOtherUid() {
        assertEquals(7_611L, UpdateParsers.rxBytesSince(netstats, 10027, 0))
    }

    @Test fun rxSinceWithoutSectionIsNull() {
        assertNull(UpdateParsers.rxBytesSince("garbage", 1061, 0))
    }

    @Test fun componentStatesFromUserZeroBlockOnly() {
        val s = assertNotNull(UpdateParsers.componentStates(ocms))
        assertEquals(ComponentState.DISABLED, s["com.oculus.ocms/.updates.auto.AutoUpdateJobService"])
        // Listed as disabled only in an unrelated block after the user block ends.
        assertEquals(ComponentState.DEFAULT, s["com.oculus.ocms/.updates.auto.AutoUpdateWhenChargingJobService"])
        assertEquals(ComponentState.DEFAULT, s["com.oculus.ocms/.updates.auto.AutoUpdateOnScreenOffAlarmReceiver"])
        assertEquals(UpdateCommands.OCMS_AUTO_UPDATE.toSet(), s.keys)
    }

    @Test fun componentStatesEnabled() {
        val dump = """
            |  Package [com.oculus.ocms] (1):
            |    User 0: installed=true
            |      enabledComponents:
            |        com.oculus.ocms.updates.auto.AutoUpdateOnScreenOffAlarmReceiver
        """.trimMargin()
        val s = assertNotNull(UpdateParsers.componentStates(dump))
        assertEquals(ComponentState.ENABLED, s["com.oculus.ocms/.updates.auto.AutoUpdateOnScreenOffAlarmReceiver"])
        assertEquals(ComponentState.DEFAULT, s["com.oculus.ocms/.updates.auto.AutoUpdateJobService"])
    }

    @Test fun componentStatesWithoutUserBlockIsNull() {
        assertNull(UpdateParsers.componentStates(""))
    }
}
