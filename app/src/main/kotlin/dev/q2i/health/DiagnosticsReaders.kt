package dev.q2i.health

import dev.q2i.bridge.Bridge
import dev.q2i.core.DiagCommand
import dev.q2i.core.DiagOutput
import dev.q2i.core.DiagnosticsReader
import dev.q2i.core.SourceKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import android.util.Log

/**
 * Runs a diagnostics command in Q2I's own process (`sh -c`). Works only for services that allow callers holding
 * DUMP; a command that fails once is not tried again in this process.
 */
class AppDumpReader : DiagnosticsReader {
    private val failed = ConcurrentHashMap.newKeySet<DiagCommand>()

    override suspend fun read(cmd: DiagCommand): DiagOutput? {
        if (!cmd.appAllowed || cmd in failed) return null
        val run = runCatching { exec(cmd) }
        val r = run.getOrNull()
        val out = r?.output
        if (r == null || out == null || r.exitCode != 0 || looksDenied(out)) {
            failed += cmd
            val why = run.exceptionOrNull()?.message
                ?: r?.let { "exit ${it.exitCode}: ${it.output?.lineSequence()?.firstOrNull { l -> l.isNotBlank() }.orEmpty().take(160)}" }
                ?: "timed out"
            Log.i("Q2I", "In-app ${cmd.name} unavailable ($why); using the system connection")
            return null
        }
        return DiagOutput(out, SourceKind.APP_DUMP)
    }

    private class Exec(val exitCode: Int, val output: String?)

    /** stderr merged; killed after the command's timeout (null). */
    private suspend fun exec(cmd: DiagCommand): Exec? = withContext(Dispatchers.IO) {
        val p = ProcessBuilder("sh", "-c", cmd.cmd).redirectErrorStream(true).start()
        try {
            p.outputStream.close()
            // Drain output on its own thread so a large dump can't block the process before waitFor returns.
            val out = AtomicReference<String?>(null)
            val drain = Thread { out.set(runCatching { p.inputStream.bufferedReader().readText() }.getOrNull()) }
            drain.start()
            if (!p.waitFor(cmd.timeoutMs, TimeUnit.MILLISECONDS)) return@withContext null
            drain.join(2_000)
            Exec(p.exitValue(), out.get())
        } finally {
            p.destroyForcibly()
        }
    }

    private fun looksDenied(s: String) = s.isBlank() || DENIED.any { it in s }

    private companion object {
        val DENIED = listOf("Permission Denial", "does not have permission", "Can't find service", "SecurityException", "not allowed")
    }
}

/** Runs the command over the system connection, when it is up. */
class BridgeReader(private val bridge: Bridge) : DiagnosticsReader {
    override suspend fun read(cmd: DiagCommand): DiagOutput? {
        if (!bridge.isConnected) return null
        val r = bridge.run(cmd.cmd, cmd.timeoutMs)
        // grep exits 1 on no match; everything else needs exit 0 and some output.
        return if (r.exitCode == 0 && r.stdout.isNotBlank()) DiagOutput(r.stdout, SourceKind.BRIDGE) else null
    }
}

/** Tries each source in order and returns the first usable output. */
class ChainedReader(private val sources: List<DiagnosticsReader>) : DiagnosticsReader {
    override suspend fun read(cmd: DiagCommand): DiagOutput? {
        for (s in sources) s.read(cmd)?.let { return it }
        return null
    }
}
