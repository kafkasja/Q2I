package dev.q2i.core

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NotificationsTest {
    private val perm = NotificationCommands.PERMISSION

    /** A package manager that knows POST_NOTIFICATIONS for a few packages, as `dumpsys package` prints it. */
    private class PermShell(val perms: MutableMap<String, Pair<Boolean, MutableSet<String>>>) : Shell {
        val commands = mutableListOf<String>()
        val failOn = mutableSetOf<String>()
        var offline = false

        override suspend fun run(cmd: String): ShellResult {
            if (offline) throw IllegalStateException("not connected")
            val out = StringBuilder()
            for (part in cmd.split(" && ")) {
                commands += part
                if (failOn.any { part.startsWith(it) }) return ShellResult(255, out.toString(), "Exception occurred while executing")
                val a = part.split(" ")
                when {
                    part.startsWith("dumpsys package ") -> {
                        perms[a[2]]?.let { (g, f) ->
                            val flags = if (f.isEmpty()) "" else ", flags=[ ${f.joinToString("|")}]"
                            out.append("      android.permission.POST_NOTIFICATIONS: granted=$g$flags\n")
                        }
                        out.append(NotificationCommands.END).append('\n')
                    }
                    part.startsWith("pm revoke") -> perms[a[4]]?.let { perms[a[4]] = false to it.second }
                    part.startsWith("pm grant") -> perms[a[4]]?.let { perms[a[4]] = true to it.second }
                    part.startsWith("pm set-permission-flags") -> perms[a[4]]?.second?.addAll(a.drop(6).map(::dumpName))
                    part.startsWith("pm clear-permission-flags") -> perms[a[4]]?.second?.removeAll(a.drop(6).map(::dumpName).toSet())
                }
            }
            return ShellResult(0, out.toString())
        }

        private fun dumpName(pm: String) = NotificationCommands.SETTABLE.entries.first { it.value == pm }.key
    }

    private fun control(shell: Shell, dir: java.io.File = TestSupport.tempDir(), mirror: java.io.File? = null) =
        NotificationControl(shell, dir, ActionLog(java.io.File(dir, "log.jsonl")), TestSupport.clock, mirror)

    @Test fun commandsAreExact() {
        assertEquals(
            "dumpsys package com.roblox.client | grep '$perm: granted='; echo '@@Q2I@@END'",
            NotificationCommands.read("com.roblox.client"),
        )
        assertEquals(
            "pm revoke --user 0 com.roblox.client $perm && pm set-permission-flags --user 0 com.roblox.client $perm user-set user-fixed",
            NotificationCommands.block("com.roblox.client"),
        )
        assertEquals(
            "pm clear-permission-flags --user 0 a.b $perm user-set user-fixed && pm grant --user 0 a.b $perm && " +
                "pm set-permission-flags --user 0 a.b $perm review-required",
            NotificationCommands.restore("a.b", NotificationOriginal(true, listOf("REVIEW_REQUIRED"))),
        )
        assertEquals(
            "pm clear-permission-flags --user 0 a.b $perm user-set user-fixed && pm grant --user 0 a.b $perm",
            NotificationCommands.restore("a.b", NotificationOriginal(true)),
        )
        assertFailsWith<IllegalArgumentException> { NotificationCommands.block("a.b; reboot") }
        assertFailsWith<IllegalArgumentException> { NotificationCommands.read("\$(id)") }
    }

    @Test fun parsesTheHeadsetsOutput() {
        val granted = NotificationCommands.parse(
            "        android.permission.POST_NOTIFICATIONS: granted=true, flags=[ USER_SENSITIVE_WHEN_GRANTED|USER_SENSITIVE_WHEN_DENIED|GRANTED_BY_ROLE]\n" +
                "        android.permission.POST_NOTIFICATIONS: granted=true, flags=[ USER_SENSITIVE_WHEN_GRANTED]\n@@Q2I@@END\n",
        )
        assertNotNull(granted)
        assertTrue(granted.allowed)
        assertFalse(granted.fixed)
        assertEquals(setOf("USER_SENSITIVE_WHEN_GRANTED", "USER_SENSITIVE_WHEN_DENIED", "GRANTED_BY_ROLE"), granted.flags)
        assertEquals(NotificationOriginal(true, emptyList()), granted.original())

        val fixed = NotificationCommands.parse("android.permission.POST_NOTIFICATIONS: granted=true, flags=[ SYSTEM_FIXED|GRANTED_BY_DEFAULT]\n@@Q2I@@END")
        assertTrue(fixed?.fixed == true)

        val denied = NotificationCommands.parse("android.permission.POST_NOTIFICATIONS: granted=false, flags=[ USER_SET|USER_SENSITIVE_WHEN_DENIED]\r\n@@Q2I@@END\r\n")
        assertFalse(denied?.allowed ?: true)
        assertEquals(listOf("USER_SET"), denied?.original()?.flags)

        // An old app whose grant is switched off for compatibility can't post.
        assertFalse(NotificationCommands.parse("android.permission.POST_NOTIFICATIONS: granted=true, flags=[ REVOKED_COMPAT|REVIEW_REQUIRED]\n@@Q2I@@END")?.allowed ?: true)
        // No flags at all.
        assertTrue(NotificationCommands.parse("android.permission.POST_NOTIFICATIONS: granted=true\n@@Q2I@@END")?.allowed == true)

        val notUsed = NotificationCommands.parse("@@Q2I@@END\n")
        assertEquals(false, notUsed?.declared)
        // Cut off: no end marker, so nothing is concluded.
        assertNull(NotificationCommands.parse(""))
        assertNull(NotificationCommands.parse("android.permission.POST_NOTIFICATIONS: granted=true"))
    }

    @Test fun policyRefusesProtectedPackages() {
        assertTrue(NotificationPolicy.mayBlock("com.roblox.client", null, isUserApp = true))
        assertFalse(NotificationPolicy.mayBlock("dev.q2i", null, isUserApp = true))
        assertFalse(NotificationPolicy.mayBlock("com.oculus.vrshell", null, isUserApp = false))
        assertFalse(NotificationPolicy.mayBlock("com.android.settings", null, isUserApp = false))
        // A Meta app not reviewed in the catalog counts as protected.
        assertFalse(NotificationPolicy.mayBlock("com.oculus.socialplatform", null, isUserApp = false))
        // Not Meta and not installed by the user: left alone.
        assertFalse(NotificationPolicy.mayBlock("org.example.system", null, isUserApp = false))
        val ocms = TestSupport.catalog["com.oculus.ocms"]
        if (ocms != null) assertEquals(!Protection.isProtected("com.oculus.ocms", ocms), NotificationPolicy.mayBlock("com.oculus.ocms", ocms, false))
    }

    @Test fun blockThenUndoPutsBackTheExactOriginal() = runBlocking {
        val shell = PermShell(mutableMapOf("com.roblox.client" to (true to mutableSetOf("USER_SENSITIVE_WHEN_GRANTED", "REVIEW_REQUIRED"))))
        val dir = TestSupport.tempDir()
        val mirror = TestSupport.tempDir()
        val n = control(shell, dir, mirror)
        assertEquals(NotificationState.ALLOWED, n.status("com.roblox.client", true)?.state)

        val r = n.block("com.roblox.client", null, isUserApp = true)
        assertTrue(r.ok, r.message)
        assertEquals(NotificationState.BLOCKED_BY_Q2I, r.status?.state)
        assertEquals(false to setOf("USER_SENSITIVE_WHEN_GRANTED", "REVIEW_REQUIRED", "USER_SET", "USER_FIXED"), shell.perms.getValue("com.roblox.client").let { it.first to it.second.toSet() })
        val saved = n.read().blocked.getValue("com.roblox.client")
        assertEquals(NotificationOriginal(true, listOf("REVIEW_REQUIRED")), saved.original)
        assertTrue(java.io.File(mirror, NotificationControl.FILE).readText().contains("com.roblox.client"))
        assertTrue(java.io.File(dir, "log.jsonl").readText().contains("Notifications blocked"))

        val u = n.restore("com.roblox.client")
        assertTrue(u.ok, u.message)
        assertEquals(true to setOf("USER_SENSITIVE_WHEN_GRANTED", "REVIEW_REQUIRED"), shell.perms.getValue("com.roblox.client").let { it.first to it.second.toSet() })
        assertTrue(n.read().blocked.isEmpty())
        assertEquals(NotificationState.ALLOWED, n.status("com.roblox.client", true)?.state)
    }

    @Test fun protectedPackagesNeverReachTheShell() = runBlocking {
        val shell = PermShell(mutableMapOf("com.oculus.vrshell" to (true to mutableSetOf())))
        val n = control(shell)
        val r = n.block("com.oculus.vrshell", null, isUserApp = false)
        assertFalse(r.ok)
        assertTrue(shell.commands.isEmpty())
        assertFalse(n.block("dev.q2i", null, isUserApp = true).ok)
        assertTrue(shell.commands.isEmpty())
    }

    @Test fun fixedNotUsedAndAlreadyBlockedChangeNothing() = runBlocking {
        val shell = PermShell(
            mutableMapOf(
                "a.fixed" to (true to mutableSetOf("SYSTEM_FIXED")),
                "a.denied" to (false to mutableSetOf("USER_SET")),
            ),
        )
        val n = control(shell)
        assertEquals(NotificationState.FIXED, n.status("a.fixed", true)?.state)
        assertEquals(NotificationState.BLOCKED, n.status("a.denied", true)?.state)
        assertEquals(NotificationState.NOT_USED, n.status("a.none", true)?.state)
        assertFalse(n.block("a.fixed", null, true).ok)
        assertTrue(n.block("a.denied", null, true).ok)
        assertFalse(n.block("a.none", null, true).ok)
        assertTrue(shell.commands.none { it.startsWith("pm ") })
        assertTrue(n.read().blocked.isEmpty())
    }

    @Test fun failedBlockLeavesNothingToUndo() = runBlocking {
        val shell = PermShell(mutableMapOf("com.roblox.client" to (true to mutableSetOf())))
        shell.failOn += "pm revoke"
        val n = control(shell)
        val r = n.block("com.roblox.client", null, true)
        assertFalse(r.ok)
        assertTrue(n.read().blocked.isEmpty())
        assertEquals(NotificationState.ALLOWED, r.status?.state)
    }

    @Test fun lostConnectionKeepsTheJournal() = runBlocking {
        val shell = PermShell(mutableMapOf("com.roblox.client" to (true to mutableSetOf())))
        val n = control(shell)
        assertTrue(n.block("com.roblox.client", null, true).ok)
        shell.offline = true
        assertNull(n.status("com.roblox.client", true))
        val u = n.restore("com.roblox.client")
        assertFalse(u.ok)
        assertTrue("com.roblox.client" in n.read().blocked)
        shell.offline = false
        val all = n.restoreAll()
        assertTrue(all.all { it.ok })
        assertTrue(n.read().blocked.isEmpty())
        assertEquals(true, shell.perms.getValue("com.roblox.client").first)
    }

    @Test fun undoAfterUninstallForgetsTheEntry() = runBlocking {
        val shell = PermShell(mutableMapOf("com.roblox.client" to (true to mutableSetOf())))
        val n = control(shell)
        assertTrue(n.block("com.roblox.client", null, true).ok)
        shell.perms.remove("com.roblox.client")
        assertTrue(n.restore("com.roblox.client").ok)
        assertTrue(n.read().blocked.isEmpty())
    }
}
