package dev.q2i.bridge

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Log
import dev.q2i.core.Shell
import dev.q2i.core.ShellResult
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetSocketAddress
import java.net.Socket
import java.security.PrivateKey
import java.security.cert.Certificate
import java.util.concurrent.TimeUnit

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
}

/**
 * Q2I's privileged shell: an ADB client talking to the headset's own adbd.
 *
 * Transport B (preferred): wireless debugging over TLS, found via mDNS `_adb-tls-connect._tcp`.
 * It survives reboots once Q2I's key is authorized. Transport A: plain ADB to localhost:5555,
 * available after a PC ran `adb tcpip 5555` until the next reboot; the first connection there
 * shows the one-time "Allow" prompt that authorizes Q2I's key.
 */
class Bridge(private val context: Context, private val keys: AdbKeys) : Shell {
    private val _state = MutableStateFlow<BridgeState>(BridgeState.Unavailable("Not connected yet"))
    val state: StateFlow<BridgeState> = _state

    private val connectLock = Mutex()
    private val commandLock = Mutex()

    @Volatile
    private var manager: AbsAdbConnectionManager? = null

    val isConnected: Boolean get() = manager?.isConnected == true

    /** Connects if needed. Safe to call repeatedly; returns the resulting state. */
    suspend fun connect(allowTcp: Boolean = true): BridgeState = connectLock.withLock {
        if (isConnected) return@withLock _state.value
        _state.value = BridgeState.Connecting
        val result = withContext(Dispatchers.IO) {
            connectWireless() ?: if (allowTcp) connectTcp() else null
        } ?: BridgeState.Unavailable(unavailableReason())
        _state.value = result
        result
    }

    suspend fun disconnect() = connectLock.withLock {
        withContext(Dispatchers.IO) { runCatching { manager?.close() } }
        manager = null
        _state.value = BridgeState.Unavailable("Disconnected")
    }

    private suspend fun connectWireless(): BridgeState? {
        if (!ensureWirelessDebugging()) return null
        val m = newManager(timeoutSeconds = 15)
        val ok = runCatching { runInterruptible { m.connectTls(context, 12_000) } }
            .onFailure { Log.i(TAG, "Wireless debugging connection failed: $it") }
            .getOrDefault(false)
        return if (ok && m.isConnected) BridgeState.Connected(Transport.WIRELESS).also { manager = m } else close(m)
    }

    private suspend fun connectTcp(): BridgeState? = coroutineScope {
        if (!portOpen(TCP_PORT)) return@coroutineScope null
        val m = newManager(timeoutSeconds = 90).apply { setThrowOnUnauthorised(false) }
        val attempt = async(Dispatchers.IO) {
            runCatching { runInterruptible { m.connect(LOCALHOST, TCP_PORT) } }
                .onFailure { Log.i(TAG, "TCP connection failed: $it") }
                .getOrDefault(false)
        }
        // If the handshake takes more than a moment, adbd is waiting for the user to tap "Allow".
        if (withTimeoutOrNull(3_000) { attempt.await() } == null) _state.value = BridgeState.WaitingForAllow
        val ok = attempt.await()
        if (ok && m.isConnected) BridgeState.Connected(Transport.TCP).also { manager = m } else close(m)
    }

    private fun close(m: AbsAdbConnectionManager): BridgeState? {
        runCatching { m.close() }
        return null
    }

    /** Turns wireless debugging on if it was switched off. Needs WRITE_SECURE_SETTINGS from setup. */
    private fun ensureWirelessDebugging(): Boolean = try {
        val cr = context.contentResolver
        if (Settings.Global.getInt(cr, ADB_WIFI_ENABLED, 0) == 0) Settings.Global.putInt(cr, ADB_WIFI_ENABLED, 1)
        true
    } catch (e: SecurityException) {
        Log.i(TAG, "Cannot switch on wireless debugging: $e")
        Settings.Global.getInt(context.contentResolver, ADB_WIFI_ENABLED, 0) == 1
    }

    private fun unavailableReason(): String = when {
        Settings.Global.getInt(context.contentResolver, ADB_WIFI_ENABLED, 0) == 0 ->
            "Wireless debugging is off and Q2I isn't allowed to switch it on. Run the setup on a PC once."
        else -> "Q2I couldn't reach the headset's debugging service. Make sure Wi-Fi is on."
    }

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

    override suspend fun run(cmd: String): ShellResult {
        val m = manager?.takeIf { it.isConnected } ?: return ShellResult(-1, "", NOT_CONNECTED)
        return commandLock.withLock {
            try {
                withTimeout(COMMAND_TIMEOUT_MS) {
                    runInterruptible(Dispatchers.IO) {
                        m.openStream("shell:$cmd 2>&1; echo $EXIT_MARK$?").use { s ->
                            parse(s.openInputStream().readBytes().decodeToString())
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Command failed: $cmd", e)
                if (!m.isConnected) {
                    manager = null
                    _state.value = BridgeState.Unavailable("The connection was lost")
                }
                ShellResult(-1, "", e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun parse(output: String): ShellResult {
        val at = output.lastIndexOf(EXIT_MARK)
        if (at < 0) return ShellResult(-1, output, "No exit code (connection closed early)")
        val code = output.substring(at + EXIT_MARK.length).trim().toIntOrNull() ?: -1
        return ShellResult(code, output.substring(0, at))
    }

    companion object {
        private const val TAG = "Q2I.Bridge"
        private const val LOCALHOST = "127.0.0.1"
        const val TCP_PORT = 5555
        private const val ADB_WIFI_ENABLED = "adb_wifi_enabled"
        private const val EXIT_MARK = "__Q2I_EXIT="
        private const val COMMAND_TIMEOUT_MS = 30_000L
        const val NOT_CONNECTED = "Q2I's system connection isn't available"
    }
}
