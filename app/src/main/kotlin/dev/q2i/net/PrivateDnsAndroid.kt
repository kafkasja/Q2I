package dev.q2i.net

import android.content.Context
import android.net.DnsResolver
import android.os.CancellationSignal
import android.provider.Settings
import android.util.Log
import dev.q2i.bridge.Bridge
import dev.q2i.core.DnsProbe
import dev.q2i.core.GlobalSettings
import dev.q2i.core.PrivateDns
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/**
 * Settings.Global through Q2I's own WRITE_SECURE_SETTINGS (granted at setup), with the shell as a fallback. A delete
 * needs the shell (Android has no app API for it); without the connection the value is set to null, which Android
 * treats the same as "not set".
 */
class AndroidGlobalSettings(private val context: Context, private val bridge: Bridge) : GlobalSettings {
    private val cr get() = context.contentResolver

    override suspend fun get(key: String): String? = try {
        Settings.Global.getString(cr, key)
    } catch (e: SecurityException) {
        bridge.run(PrivateDns.getCommand(key)).takeIf { it.exitCode == 0 }?.stdout?.let(PrivateDns::parseValue)
    }

    override suspend fun put(key: String, value: String): Boolean {
        val direct = try {
            Settings.Global.putString(cr, key, value)
        } catch (e: SecurityException) {
            Log.w(TAG, "No permission to write $key; using the connection", e)
            false
        }
        if (direct) return true
        return bridge.run(PrivateDns.putCommand(key, value)).exitCode == 0
    }

    override suspend fun delete(key: String): Boolean {
        if (bridge.isConnected && bridge.run(PrivateDns.deleteCommand(key)).exitCode == 0) return true
        return try {
            Settings.Global.putString(cr, key, null)
        } catch (e: SecurityException) {
            false
        }
    }

    private companion object {
        const val TAG = "Q2I"
    }
}

/** Looks names up on the default network without the resolver's cache, so a new Private DNS server is really asked. */
class AndroidDnsProbe(private val timeoutMs: Long = 5_000) : DnsProbe {
    private val executor = Executors.newSingleThreadExecutor()

    override suspend fun resolves(host: String): Boolean = withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine { cont ->
            val cancel = CancellationSignal()
            cont.invokeOnCancellation { cancel.cancel() }
            DnsResolver.getInstance().query(
                null, host, DnsResolver.FLAG_NO_CACHE_LOOKUP, executor, cancel,
                object : DnsResolver.Callback<List<InetAddress>> {
                    override fun onAnswer(answer: List<InetAddress>, rcode: Int) {
                        if (cont.isActive) cont.resume(answer.any { !PrivateDns.isBlockAnswer(it.address) })
                    }

                    override fun onError(error: DnsResolver.DnsException) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
            )
        }
    } ?: false
}
