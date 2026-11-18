package dev.q2i.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CommandsTest {
    @Test fun backgroundModeMustBeKnown() {
        assertFailsWith<IllegalArgumentException> { Commands.setRunAnyInBackground("com.a.b", "default; reboot") }
        assertFailsWith<IllegalArgumentException> { Commands.setRunAnyInBackground("com.a.b", "") }
        assertFailsWith<IllegalArgumentException> { Commands.setRunAnyInBackground("com.a.b", "IGNORE") }
        for (mode in listOf("default", "allow", "ignore", "deny", "foreground")) {
            assertEquals("cmd appops set com.a.b RUN_ANY_IN_BACKGROUND $mode", Commands.setRunAnyInBackground("com.a.b", mode))
        }
    }

    @Test fun packageNameMustBeValid() {
        assertFailsWith<IllegalArgumentException> { Commands.disable("com.a.b;reboot") }
        assertFailsWith<IllegalArgumentException> { Commands.setRunAnyInBackground("com.a.b c", "default") }
    }

    @Test fun unknownParsedModeIsDefault() {
        assertEquals("ignore", Parsers.runAnyInBackground("RUN_ANY_IN_BACKGROUND: ignore; time=+1m ago"))
        assertEquals("default", Parsers.runAnyInBackground("RUN_ANY_IN_BACKGROUND: weird"))
        assertEquals("default", Parsers.runAnyInBackground("No operations."))
    }
}
