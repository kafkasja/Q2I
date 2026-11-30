package dev.q2i.bridge

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import dev.q2i.core.AdbClients
import dev.q2i.core.Shell
import dev.q2i.core.ShellResult
import dev.q2i.core.TurnOff
import dev.q2i.core.WirelessPolicy
import dev.q2i.footprint.WirelessKeeper
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import io.github.muntashirakon.adb.android.AdbMdns
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.util.concurrent.TimeUnit

private class CommandTimeoutException : Exception()

enum class Transport(val title: String) {
    WIRELESS("wireless debugging"),
    TCP("ADB over TCP (port 5555)"),
}

sealed interface BridgeState {
    data object Connecting : BridgeState
    data class Connected(val transport: Transport) : BridgeState
    /** adbd is reachable but the "Allow USB debugging?" prompt has not been accepted yet. */
    data object WaitingForAllow : BridgeState
    data class Unavailable(val reason: String) : BridgeState
    /**
     * Wireless debugging is switched off and Q2I leaves it that way until the user asks.
     * [sinceQ2iTurnedItOn]: Q2I switched it on earlier in this boot, so someone (usually the user)
     * switched it off since.
     */
    data class WirelessDebuggingOff(val sinceQ2iTurnedItOn: Boolean) : BridgeState
}

/** Result of pairing Q2I with the headset's own wireless debugging (setup without a computer). */
sealed interface PairResult {
    data object Paired : PairResult
    /** No "Pair device with pairing code" window is open (nothing announces a pairing port). */
    data object NoPairingWindow : PairResult
    /** The pairing ran but adbd refused it: usually a mistyped or expired code. */
    data class Refused(val detail: String) : PairResult
}

/**
 * Q2I's privileged shell: an ADB client talking to the headset's own adbd.
 *
 * Transport B (preferred): wireless debugging over TLS, found via mDNS `_adb-tls-connect._tcp`.
 * It survives reboots once Q2I's key is authorized. Transport A: plain ADB to localhost:5555,
 * available after a PC ran `adb tcpip 5555` until the next reboot; the first connection there
 * shows the one-time "Allow" prompt that authorizes Q2I's key.
 *
 * Wireless debugging opens a TLS port on the Wi-Fi network, so Q2I switches it on only when asked
 * to ([connect] with enableWireless): after a restart (BootReceiver), when the user presses
 * Reconnect / Turn on, and when Q2I opens before it has ever connected (first-run setup). The one
 * other case: Q2I switched it off itself to save battery ("Only when needed", [WirelessKeeper]); then
 * any reconnect switches it back on. A user or PC change always ends that ([WirelessPolicy]).
 */
class Bridge(private val context: Context, private val keys: AdbKeys) : Shell {
    private val _state = MutableStateFlow<BridgeState>(BridgeState.Unavailable("Not connected yet"))
    val state: StateFlow<BridgeState> = _state

    private val connectLock = Mutex()
    private val commandLock = Mutex()
    private val random = SecureRandom()
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Volatile
    private var manager: AbsAdbConnectionManager? = null

    @Volatile
    private var lastReconnectAt = 0L

    /**
     * A TCP connection attempt that may be waiting for the user to tap "Allow". It outlives a cancelled [connect]
     * (its own scope), so the prompt on screen stays the one that counts: the next [connect] waits for the same
     * attempt instead of opening a second prompt, and a late "Allow" is still adopted.
     */
    private class PendingTcp(val manager: AbsAdbConnectionManager, val attempt: Deferred<Boolean>)

    @Volatile
    private var pendingTcp: PendingTcp? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val isConnected: Boolean get() = manager?.isAlive() == true

    /**
     * libadb's own isConnected only checks the socket object, which stays "connected" after the
     * reader thread has died (headset asleep, adbd restarted). The handshake flag is cleared then.
     */
    private fun AbsAdbConnectionManager.isAlive(): Boolean =
        isConnected && adbConnection?.isConnectionEstablished == true

    /** True until Q2I has connected once: the first-run setup may still switch wireless debugging on. */
    val isFirstRun: Boolean get() = !prefs.getBoolean(KEY_EVER_CONNECTED, false)

    /**
     * Connects if needed. Safe to call repeatedly; returns the resulting state. Only with [enableWireless] does Q2I
     * switch wireless debugging on: callers pass it for an explicit Reconnect / Turn on, after a restart, and when
     * Q2I opens during first-run setup ([isFirstRun]); background reconnects never do.
     */
    suspend fun connect(allowTcp: Boolean = true, enableWireless: Boolean = false): BridgeState {
        WirelessKeeper.useStarted()
        try {
            return connectNow(allowTcp, enableWireless)
        } finally {
            WirelessKeeper.useEnded(context)
        }
    }

    private suspend fun connectNow(allowTcp: Boolean, enableWireless: Boolean): BridgeState = connectLock.withLock {
        if (isConnected) return@withLock _state.value
        manager?.let { stale -> manager = null; withContext(Dispatchers.IO) { close(stale) } }
        _state.value = BridgeState.Connecting
        val result = try {
            withContext(Dispatchers.IO) {
                // Q2I switched it off itself to save battery: switching it back on needs no asking.
                val mayEnable = enableWireless || WirelessKeeper.mayAutoEnable(context)
                val wasOn = wirelessDebuggingEnabled()
                val wireless = wirelessDebuggingOn(mayEnable)
                val viaWireless = if (wireless) connectWireless() else null
                // Switched on just now but it flipped back (prompt declined, new network): never retry that by itself.
                if (viaWireless == null && wireless && !wasOn && !wirelessDebuggingEnabled()) WirelessKeeper.onEnableRejected(context)
                viaWireless
                    ?: (if (allowTcp) connectTcp() else null)
                    ?: if (wireless) BridgeState.Unavailable(UNREACHABLE) else offState(enableWireless)
            }
        } catch (e: AdbKeyDamagedException) {
            Log.w(TAG, "Q2I's connection key can't be read. Uninstall Q2I, install it again and redo the setup.", e)
            BridgeState.Unavailable(e.message ?: "Q2I's connection key is damaged")
        } catch (e: CancellationException) {
            _state.value = if (pendingTcp?.attempt?.isActive == true) BridgeState.WaitingForAllow
            else BridgeState.Unavailable("Connecting took too long")
            throw e
        }
        if (result is BridgeState.Connected) prefs.edit().putBoolean(KEY_EVER_CONNECTED, true).apply()
        _state.value = result
        Log.i(TAG, "Connection state: $result")
        result
    }

    /**
     * Setup without a computer: pairs Q2I's key with the headset's own wireless debugging, using the 6-digit code from
     * "Pair device with pairing code" (Developer options > Wireless debugging), then connects. Wireless debugging must be
     * on and the pairing window open; Q2I finds the pairing port itself (mDNS `_adb-tls-pairing._tcp`), so the user only
     * types the code. Once paired, the key is trusted like a PC's, and [connect] works after restarts as before.
     */
    suspend fun pair(code: String): PairResult = connectLock.withLock {
        val found = withContext(Dispatchers.IO) { findPairingPort(PAIRING_SEARCH_MS) } ?: return@withLock PairResult.NoPairingWindow
        val (host, port) = found
        // adbd's pairing server listens on every interface: the address mDNS gave first, loopback as a fallback.
        val hosts = listOfNotNull(host?.hostAddress, LOCALHOST).distinct()
        var last: Exception? = null
        for (h in hosts) {
            val m = newManager(timeoutSeconds = 20)
            try {
                // libadb's pairing socket has no read timeout of its own: never hold connectLock longer than this.
                val ok = withTimeoutOrNull(PAIRING_TIMEOUT_MS) {
                    withContext(Dispatchers.IO) { runInterruptible { m.pair(h, port, code) } }
                } ?: throw java.net.SocketTimeoutException("Pairing took too long")
                if (ok) {
                    Log.i(TAG, "Paired with wireless debugging")
                    return@withLock PairResult.Paired
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.i(TAG, "Pairing via $h:$port failed: $e")
                last = e
                // Only "couldn't reach that address" is worth the next one; a refused code is final for this window.
                if (e !is java.net.ConnectException && e !is java.net.SocketTimeoutException) break
            } finally {
                withContext(Dispatchers.IO) { close(m) }
            }
        }
        PairResult.Refused(last?.message ?: "Pairing failed")
    }

    /** The pairing port that "Pair device with pairing code" announces, or null within [timeoutMs]. */
    private suspend fun findPairingPort(timeoutMs: Long): Pair<InetAddress?, Int>? {
        val found = CompletableDeferred<Pair<InetAddress?, Int>>()
        val mdns = AdbMdns(context, AdbMdns.SERVICE_TYPE_TLS_PAIRING) { host, port -> if (port > 0) found.complete(host to port) }
        return try {
            mdns.start()
            withTimeoutOrNull(timeoutMs) { found.await() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.i(TAG, "Pairing port search failed: $e")
            null
        } finally {
            runCatching { mdns.stop() }
        }
    }

    suspend fun disconnect() = connectLock.withLock {
        withContext(Dispatchers.IO) { manager?.let(::close) }
        manager = null
        _state.value = BridgeState.Unavailable("Disconnected")
    }

    private suspend fun connectWireless(): BridgeState? {
        val m = newManager(timeoutSeconds = 15)
        val ok = try {
            runInterruptible { m.connectTls(context, 12_000) }
        } catch (e: CancellationException) {
            close(m) // a cancelled connect must not leave a half-open connection behind
            throw e
        } catch (e: Exception) {
            Log.i(TAG, "Wireless debugging connection failed: $e")
            false
        }
        return if (ok && m.isAlive()) BridgeState.Connected(Transport.WIRELESS).also { manager = m } else close(m)
    }

    /** Under [connectLock]. Reuses an attempt still waiting for "Allow" rather than starting a second one. */
    private suspend fun connectTcp(): BridgeState? {
        val p = pendingTcp?.takeIf { it.attempt.isActive } ?: run {
            if (!portOpen(TCP_PORT)) return null
            val m = newManager(timeoutSeconds = 90).apply { setThrowOnUnauthorised(false) }
            val attempt = scope.async {
                try {
                    runInterruptible { m.connect(LOCALHOST, TCP_PORT) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.i(TAG, "TCP connection failed: $e")
                    false
                }
            }
            PendingTcp(m, attempt).also { started ->
                pendingTcp = started
                scope.launch { adoptLate(started) }
            }
        }
        // If the handshake takes more than a moment, adbd is waiting for the user to tap "Allow".
        if (withTimeoutOrNull(3_000) { p.attempt.await() } == null) _state.value = BridgeState.WaitingForAllow
        val ok = p.attempt.await()
        if (pendingTcp === p) pendingTcp = null
        return if (ok && p.manager.isAlive()) BridgeState.Connected(Transport.TCP).also { manager = p.manager } else close(p.manager)
    }

    /** The caller of [connectTcp] was cancelled before the attempt ended: take the connection if "Allow" came later. */
    private suspend fun adoptLate(p: PendingTcp) {
        val ok = runCatching { p.attempt.await() }.getOrDefault(false)
        connectLock.withLock {
            if (pendingTcp !== p) return@withLock // a connect() call took (or dropped) it
            pendingTcp = null
            if (ok && p.manager.isAlive() && manager?.isAlive() != true) {
                manager?.let(::close)
                manager = p.manager
                prefs.edit().putBoolean(KEY_EVER_CONNECTED, true).apply()
                _state.value = BridgeState.Connected(Transport.TCP)
                Log.i(TAG, "Connection state: connected after Allow")
            } else {
                close(p.manager)
                if (_state.value == BridgeState.WaitingForAllow) _state.value = BridgeState.Unavailable("Q2I wasn't allowed to connect")
            }
        }
    }

    private fun close(m: AbsAdbConnectionManager): BridgeState? {
        runCatching { m.close() }
        return null
    }

    private fun wirelessDebuggingEnabled(): Boolean =
        Settings.Global.getInt(context.contentResolver, ADB_WIFI_ENABLED, 0) == 1

    private fun bootCount(): Int = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)

    /**
     * Whether wireless debugging is on, switching it on first only when [mayEnable].
     * Needs WRITE_SECURE_SETTINGS from setup.
     */
    private fun wirelessDebuggingOn(mayEnable: Boolean): Boolean {
        if (wirelessDebuggingEnabled()) return true
        if (!mayEnable) return false
        return try {
            Settings.Global.putInt(context.contentResolver, ADB_WIFI_ENABLED, 1)
            prefs.edit().putInt(KEY_ENABLED_AT_BOOT, bootCount()).apply()
            WirelessKeeper.onQ2iEnabled(context)
            Log.i(TAG, "Switched wireless debugging on")
            true
        } catch (e: SecurityException) {
            Log.i(TAG, "Cannot switch on wireless debugging: $e")
            false
        }
    }

    /** Why nothing connected while wireless debugging is off. */
    private fun offState(enableRequested: Boolean): BridgeState = when {
        enableRequested -> BridgeState.Unavailable(
            "Q2I's connection is off and Q2I isn't allowed to switch it on. Open Settings > Connection > Set up in the headset.",
        )
        else -> BridgeState.WirelessDebuggingOff(prefs.getInt(KEY_ENABLED_AT_BOOT, Int.MIN_VALUE) == bootCount())
    }

    /**
     * adbd listens on 127.0.0.1:5555 (opened by the PC setup until the next restart): Q2I can reach its shell without
     * Wi-Fi. The sleep guard needs this before it turns Wi-Fi off. Blocks up to half a second; call off the main thread.
     */
    fun loopbackOpen(): Boolean = portOpen(TCP_PORT)

    val transport: Transport? get() = (_state.value as? BridgeState.Connected)?.transport

    private fun portOpen(port: Int): Boolean = runCatching {
        Socket().use { it.connect(InetSocketAddress(LOCALHOST, port), 500) }
    }.isSuccess

    private fun newManager(timeoutSeconds: Long): AbsAdbConnectionManager {
        val (key, cert) = keys.load()
        return object : AbsAdbConnectionManager() {
            override fun getPrivateKey(): PrivateKey = key
            override fun getCertificate(): Certificate = cert
            override fun getDeviceName(): String = "Q2I"
        }.apply {
            setApi(Build.VERSION.SDK_INT)
            setTimeout(timeoutSeconds, TimeUnit.SECONDS)
        }
    }

    /** Drops a connection that stopped answering, so the next command reconnects. */
    private suspend fun dropConnection(m: AbsAdbConnectionManager) {
        connectLock.withLock {
            if (manager !== m) return@withLock
            manager = null
            _state.value = BridgeState.Unavailable("The connection to the headset was lost")
        }
        withContext(Dispatchers.IO) { close(m) }
    }

    /** The live connection, reconnecting (at most every few seconds) if it dropped, e.g. after sleep. */
    private suspend fun liveManager(): AbsAdbConnectionManager? {
        manager?.takeIf { it.isAlive() }?.let { return it }
        manager?.let { dropConnection(it) }
        val now = SystemClock.elapsedRealtime()
        if (now - lastReconnectAt < RECONNECT_INTERVAL_MS) return null
        lastReconnectAt = now
        Log.i(TAG, "Not connected; reconnecting")
        withTimeoutOrNull(RECONNECT_TIMEOUT_MS) { connectNow(allowTcp = true, enableWireless = false) }
        return manager?.takeIf { it.isAlive() }
    }

    override suspend fun run(cmd: String): ShellResult = run(cmd, COMMAND_TIMEOUT_MS)

    /** Runs [cmd] with stdout and stderr combined. Never blocks longer than [timeoutMs]. */
    suspend fun run(cmd: String, timeoutMs: Long): ShellResult {
        WirelessKeeper.useStarted()
        try {
            return runNow(cmd, timeoutMs)
        } finally {
            WirelessKeeper.useEnded(context)
        }
    }

    /**
     * Switches wireless debugging off to save battery ("Only when needed"). Only when [WirelessKeeper] still says it
     * is due (Q2I switched it on, nothing uses the connection, grace period over) and no other ADB client (a PC) is
     * connected. Checked under both locks, so it never happens in the middle of a command or a connect. Its own
     * check command doesn't count as a use. Returns true when it switched it off.
     */
    suspend fun restWireless(): Boolean {
        if (WirelessKeeper.decision(context) != TurnOff.Now) return false
        // Wireless only: a background check must never open the "Allow USB debugging?" prompt of a TCP connect.
        if (!isConnected) connectNow(allowTcp = false, enableWireless = false)

        val clients = if (!isConnected) null
        else runNow(AdbClients.COMMAND, CLIENTS_TIMEOUT_MS).takeIf { it.exitCode == 0 && it.stdout.isNotBlank() }
            ?.let { AdbClients.remote(it.stdout) }

        when {
            clients == null -> Log.i(TAG, "Wireless debugging stays on: couldn't check for other connections")
            clients > 0 -> Log.i(TAG, "Wireless debugging stays on: $clients other connection(s), probably a PC")
        }
        return commandLock.withLock {
            connectLock.withLock {
                if (!WirelessPolicy.allowTurnOff(WirelessKeeper.decision(context), clients)) return@withLock false
                val m = manager
                val onWireless = (_state.value as? BridgeState.Connected)?.transport == Transport.WIRELESS
                try {
                    Settings.Global.putInt(context.contentResolver, ADB_WIFI_ENABLED, 0)
                } catch (e: SecurityException) {
                    Log.i(TAG, "Cannot switch off wireless debugging: $e")
                    return@withLock false
                }
                WirelessKeeper.onQ2iDisabled(context)
                if (onWireless && m != null) {
                    manager = null
                    withContext(Dispatchers.IO) { close(m) }
                }
                if (manager == null) _state.value = BridgeState.Unavailable(RESTING)
                Log.i(TAG, "Switched wireless debugging off (idle; Q2I switches it back on when needed)")
                true
            }
        }
    }

    private suspend fun runNow(cmd: String, timeoutMs: Long): ShellResult {
        val first = liveManager() ?: return ShellResult(-1, "", NOT_CONNECTED)
        return commandLock.withLock {
            // The connection may have been replaced (or rested) while this command waited for its turn.
            val m = manager?.takeIf { it.isAlive() } ?: first
            try {
                execute(m, cmd, timeoutMs)
            } catch (e: CommandTimeoutException) {
                Log.w(TAG, "Command timed out after $timeoutMs ms: $cmd")
                // A slow command is fine; a connection that no longer answers is not.
                val alive = runCatching { execute(m, "echo ok", PROBE_TIMEOUT_MS).stdout.trim() == "ok" }.getOrDefault(false)
                if (!alive) dropConnection(m)
                ShellResult(-1, "", dev.q2i.core.BRIDGE_TIMED_OUT)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Command failed: $cmd", e)
                if (!m.isAlive()) dropConnection(m)
                ShellResult(-1, "", e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private suspend fun execute(m: AbsAdbConnectionManager, cmd: String, timeoutMs: Long): ShellResult {
        // A fresh marker per command, so command output can never be mistaken for it.
        val mark = "__Q2I_EXIT_%016x=".format(random.nextLong())
        // A subshell, so "exit N" still reaches the marker. The newline before ")" keeps a trailing
        // comment in cmd from swallowing the parenthesis.
        val service = "shell:( $cmd\n) 2>&1; echo \"$mark\$?\""
        val output = try {
            withTimeout(timeoutMs) {
                runInterruptible(Dispatchers.IO) { m.openStream(service).use { readUntilExit(it, mark) } }
            }
        } catch (e: TimeoutCancellationException) {
            throw CommandTimeoutException()
        } catch (e: IOException) {
            // The timeout interrupts libadb's wait, which surfaces as an IOException, not a cancellation.
            if (e.cause !is InterruptedException) throw e
            currentCoroutineContext().ensureActive()
            throw CommandTimeoutException()
        }
        return parse(output, mark)
    }

    /**
     * Reads the shell output up to the exit marker. libadb 3.1.1 cannot be trusted to signal the end
     * of a stream: when adbd's close arrives while data is still queued, AdbInputStream drops the
     * unread data and AdbStream.read either throws "Stream closed." or waits forever (it sets
     * mPendingClose but never re-checks it). So the marker, which the shell prints last, is the
     * end of output, and the stream is read directly instead of through AdbInputStream.
     */
    private fun readUntilExit(stream: AdbStream, mark: String): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        val markBytes = mark.toByteArray()
        while (true) {
            val n = try {
                stream.read(buf, 0, buf.size)
            } catch (e: IOException) {
                if (e.cause is InterruptedException || Thread.currentThread().isInterrupted) throw e
                -1 // closed by adbd with nothing left to read
            }
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > MAX_OUTPUT_BYTES) throw IOException("Output larger than ${MAX_OUTPUT_BYTES / 1_000_000} MB")
            if (buf[n - 1] == '\n'.code.toByte() && endsWithExitLine(out, markBytes)) break
        }
        return out.toString(Charsets.UTF_8.name())
    }

    /** True when the output ends with "<mark><digits>\n". */
    private fun endsWithExitLine(out: ByteArrayOutputStream, mark: ByteArray): Boolean {
        val tailLen = minOf(out.size(), mark.size + 16)
        val tail = String(out.toByteArray(), out.size() - tailLen, tailLen, Charsets.UTF_8)
        val at = tail.lastIndexOf(String(mark))
        return at >= 0 && tail.substring(at + mark.size).trimEnd('\n').let { it.isNotEmpty() && it.all(Char::isDigit) }
    }

    private fun parse(output: String, mark: String): ShellResult {
        val at = output.lastIndexOf(mark)
        if (at < 0) return ShellResult(-1, output, "No exit code (connection closed early)")
        val code = output.substring(at + mark.length).trim().toIntOrNull() ?: -1
        return ShellResult(code, output.substring(0, at))
    }

    companion object {
        private const val TAG = "Q2I.Bridge"
        private const val LOCALHOST = "127.0.0.1"
        const val TCP_PORT = 5555
        private const val ADB_WIFI_ENABLED = "adb_wifi_enabled"
        private const val PREFS = "q2i_bridge"
        private const val KEY_EVER_CONNECTED = "everConnected"
        private const val KEY_ENABLED_AT_BOOT = "wifiAdbEnabledAtBoot"
        private const val UNREACHABLE = "Q2I couldn't connect. Make sure Wi-Fi is on."
        private const val RESTING = "Wireless debugging is resting to save battery. Q2I switches it back on when it needs it."
        private const val CLIENTS_TIMEOUT_MS = 10_000L
        private const val COMMAND_TIMEOUT_MS = 30_000L
        private const val PROBE_TIMEOUT_MS = 3_000L
        private const val RECONNECT_TIMEOUT_MS = 20_000L
        private const val RECONNECT_INTERVAL_MS = 10_000L
        private const val MAX_OUTPUT_BYTES = 32_000_000
        private const val PAIRING_SEARCH_MS = 10_000L
        private const val PAIRING_TIMEOUT_MS = 20_000L
        const val NOT_CONNECTED = dev.q2i.core.BRIDGE_NOT_CONNECTED
    }
}
