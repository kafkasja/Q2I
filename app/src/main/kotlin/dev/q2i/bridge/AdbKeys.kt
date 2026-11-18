package dev.q2i.bridge

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.concurrent.TimeUnit

/**
 * Q2I's ADB identity: one RSA key used for both plain ADB auth and the wireless-debugging TLS
 * certificate, so a single "Allow" during setup authorizes both transports.
 */
class AdbKeys(private val dir: File) {
    private val keyFile = File(dir, "adbkey.pk8")
    private val certFile = File(dir, "adbkey.crt")

    /**
     * Q2I's key and certificate. A new key is made only when neither file exists (first run).
     * Files that exist but can't be read are never replaced: the old key is the one the headset
     * authorized, and a silent new one would just fail later without saying why.
     */
    @Synchronized
    fun load(): Pair<PrivateKey, X509Certificate> {
        val hasKey = keyFile.isFile
        val hasCert = certFile.isFile
        if (!hasKey && !hasCert) return generate()
        if (!hasKey || !hasCert) throw AdbKeyDamagedException(null)
        return try {
            val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
            val cert = certFile.inputStream().use {
                CertificateFactory.getInstance("X.509").generateCertificate(it) as? X509Certificate
            } ?: throw AdbKeyDamagedException(null)
            key to cert
        } catch (e: AdbKeyDamagedException) {
            throw e
        } catch (e: Exception) {
            throw AdbKeyDamagedException(e)
        }
    }

    private fun generate(): Pair<PrivateKey, X509Certificate> {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val name = X500Name("CN=Q2I")
        val now = System.currentTimeMillis()
        val holder = JcaX509v3CertificateBuilder(
            name, BigInteger.valueOf(now), Date(now - TimeUnit.DAYS.toMillis(1)),
            Date(now + TimeUnit.DAYS.toMillis(365L * 30)), name, kp.public,
        ).build(JcaContentSignerBuilder("SHA256withRSA").build(kp.private))
        val cert = JcaX509CertificateConverter().getCertificate(holder)
        dir.mkdirs()
        // Both files are written in full before either gets its final name.
        val keyTmp = File(dir, keyFile.name + ".tmp").apply { writeBytes(kp.private.encoded) }
        val certTmp = File(dir, certFile.name + ".tmp").apply { writeBytes(cert.encoded) }
        check(keyTmp.renameTo(keyFile) && certTmp.renameTo(certFile)) { "Could not save Q2I's connection key" }
        return kp.private to cert
    }
}

/** Q2I's ADB key files exist but can't be read. Reinstalling Q2I with the setup script makes a new one. */
class AdbKeyDamagedException(cause: Throwable?) : Exception(
    "Q2I's connection key is damaged. Run q2i-restore with -Uninstall, then q2i-setup again on a PC.",
    cause,
)
