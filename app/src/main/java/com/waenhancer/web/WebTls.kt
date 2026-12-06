package com.waenhancer.web

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLServerSocketFactory
import javax.net.ssl.X509ExtendedKeyManager

/**
 * HTTPS for WAEX Web with a certificate the phone makes for itself. No certificate authority
 * knows it, so a browser warns once; the fingerprint shown in the WAEX app lets the person check
 * that the page really is their phone before going on.
 *
 * The key and certificate are kept in the same [WebStore] as the sign-ins, so they survive restarts
 * and account switches. A new pair is made shortly before the old one runs out (browsers do not
 * accept server certificates valid for more than about a year), and when the phone has a Wi-Fi
 * address the certificate does not name yet (WhatsApp often starts before the Wi-Fi is up).
 */
class WebTls(private val store: WebStore, private val addresses: () -> List<ByteArray>) {

    private var key: PrivateKey? = null
    private var cert: X509Certificate? = null
    /** The IPv4 addresses the certificate names, to notice when the phone got a new one. */
    private var certIps: Set<String> = emptySet()
    private var context: SSLContext? = null
    /** Bumped with every new pair; part of the alias so a handshake never mixes old and new. */
    private var generation = 0
    private val recent = LinkedHashMap<String, Pair<PrivateKey, X509Certificate>>()

    /** SHA-256 of the certificate as colon separated hex, the way browsers show it. */
    @get:Synchronized
    val fingerprint: String
        get() {
            load()
            val digest = MessageDigest.getInstance("SHA-256").digest(cert!!.encoded)
            return digest.joinToString(":") { String.format("%02X", it.toInt() and 0xff) }
        }

    /**
     * The server socket lives as long as WhatsApp runs, so its key manager asks for the current
     * pair on every handshake; a certificate renewed later is used without restarting anything.
     */
    @Synchronized
    fun serverSocketFactory(): SSLServerSocketFactory {
        load()
        context?.let { return it.serverSocketFactory }
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(arrayOf<KeyManager>(OneKey(this)), null, null)
        context = ctx
        return ctx.serverSocketFactory
    }

    /** The alias of the pair to use now; made anew first when the old one is due. */
    @Synchronized
    private fun currentAlias(): String? = try {
        load()
        "$ALIAS-$generation"
    } catch (_: Throwable) {
        null
    }

    @Synchronized
    private fun pairFor(alias: String?): Pair<PrivateKey, X509Certificate>? = alias?.let { recent[it] }

    @Synchronized
    private fun load() {
        val now = addresses().map { LanPolicy.format(it) }
        if (key != null && cert != null && !expiresSoon(cert!!) && !addressMissing(now)) return
        // The certificate made last time, also when it is no longer good enough to use.
        var old = cert
        val saved = try {
            val k = store.get(KEY)?.let { Base64.decode(it, Base64.NO_WRAP) }
            val c = store.get(CERT)?.let { Base64.decode(it, Base64.NO_WRAP) }
            if (k != null && c != null) {
                val privateKey = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(k))
                val certificate = CertificateFactory.getInstance("X.509")
                    .generateCertificate(c.inputStream()) as X509Certificate
                if (old == null) old = certificate
                (privateKey to certificate).takeIf { !expiresSoon(certificate) && !addressMissing(now, ipsOf(certificate)) }
            } else null
        } catch (_: Throwable) {
            null
        }
        // A new certificate keeps the addresses of the old one, so a phone that moves between two
        // networks does not get a new fingerprint every time.
        val keep = old?.let { ipsOf(it) }.orEmpty()
        val (privateKey, certificate) = saved ?: create((now + keep).distinct().take(MAX_IPS)).also { (k, c) ->
            store.put(KEY, Base64.encodeToString(k.encoded, Base64.NO_WRAP))
            store.put(CERT, Base64.encodeToString(c.encoded, Base64.NO_WRAP))
        }
        key = privateKey
        cert = certificate
        certIps = ipsOf(certificate)
        generation++
        recent["$ALIAS-$generation"] = privateKey to certificate
        // A handshake that just picked the previous alias may still ask for it.
        while (recent.size > 2) recent.remove(recent.keys.first())
    }

    /**
     * True when the phone has a Wi-Fi address the certificate does not name: a browser opening
     * that address would see a second warning (wrong name) on top of the self-signed one.
     */
    private fun addressMissing(now: List<String>, ips: Set<String> = certIps): Boolean =
        now.any { it !in ips }

    private fun ipsOf(c: X509Certificate): Set<String> = try {
        c.subjectAlternativeNames.orEmpty()
            .filter { it.size >= 2 && it[0] == 7 && it[1] != "127.0.0.1" }
            .map { it[1].toString() }.toSet()
    } catch (_: Throwable) {
        emptySet()
    }

    private fun expiresSoon(c: X509Certificate): Boolean =
        c.notAfter.time - System.currentTimeMillis() < 14L * DAY_MS

    private fun create(ips: List<String>): Pair<PrivateKey, X509Certificate> {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        val pair = generator.generateKeyPair()
        val now = System.currentTimeMillis()
        val tbs = Der.tbsCertificate(
            serial = ByteArray(16).also { SecureRandom().nextBytes(it); it[0] = (it[0].toInt() and 0x7f or 0x01).toByte() },
            notBefore = Date(now - DAY_MS),
            notAfter = Date(now + VALID_DAYS * DAY_MS),
            publicKeyInfo = pair.public.encoded,
            ips = ips.mapNotNull { parseIp(it) }
        )
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(pair.private)
            update(tbs)
            sign()
        }
        val der = Der.seq(tbs, Der.ECDSA_SHA256, Der.bitString(signature))
        val certificate = CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as X509Certificate
        return pair.private to certificate
    }

    private fun parseIp(text: String): ByteArray? {
        val parts = text.split('.')
        if (parts.size != 4) return null
        val bytes = parts.map { it.toIntOrNull()?.takeIf { n -> n in 0..255 } ?: return null }
        return ByteArray(4) { bytes[it].toByte() }
    }

    /** Always answers with the phone's one current key and certificate. */
    private class OneKey(private val tls: WebTls) : X509ExtendedKeyManager() {
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? = null
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
            tls.currentAlias()?.let { arrayOf(it) }
        // Conscrypt asks once per key type its cipher suites need ("RSA", "EC"; older versions "EC_EC").
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? =
            if (keyType == null || keyType.startsWith("EC")) tls.currentAlias() else null
        override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?): String? =
            chooseServerAlias(keyType, issuers, null)
        override fun getCertificateChain(alias: String?): Array<X509Certificate>? = tls.pairFor(alias)?.let { arrayOf(it.second) }
        override fun getPrivateKey(alias: String?): PrivateKey? = tls.pairFor(alias)?.first
    }

    /** Just enough DER to write one self-signed server certificate. */
    internal object Der {
        val ECDSA_SHA256 = seq(oid(1, 2, 840, 10045, 4, 3, 2))
        private val NAME = seq(set(seq(oid(2, 5, 4, 3), tlv(0x0c, "WAEX Web".toByteArray()))))

        fun tbsCertificate(serial: ByteArray, notBefore: Date, notAfter: Date, publicKeyInfo: ByteArray, ips: List<ByteArray>): ByteArray {
            val names = ArrayList<ByteArray>()
            names.add(tlv(0x82, "localhost".toByteArray()))
            for (ip in ips) names.add(tlv(0x87, ip))
            names.add(tlv(0x87, byteArrayOf(127, 0, 0, 1)))
            val extensions = seq(
                seq(oid(2, 5, 29, 17), octets(seq(*names.toTypedArray()))),                 // subjectAltName
                seq(oid(2, 5, 29, 37), octets(seq(oid(1, 3, 6, 1, 5, 5, 7, 3, 1)))),         // serverAuth only
                seq(oid(2, 5, 29, 19), tlv(0x01, byteArrayOf(0xff.toByte())), octets(seq())) // not a CA
            )
            return seq(
                tlv(0xa0, integer(byteArrayOf(2))),
                integer(serial),
                ECDSA_SHA256,
                NAME,
                seq(utcTime(notBefore), utcTime(notAfter)),
                NAME,
                publicKeyInfo,
                tlv(0xa3, extensions)
            )
        }

        fun seq(vararg parts: ByteArray) = tlv(0x30, concat(parts))
        private fun set(vararg parts: ByteArray) = tlv(0x31, concat(parts))
        private fun octets(content: ByteArray) = tlv(0x04, content)
        fun bitString(content: ByteArray) = tlv(0x03, byteArrayOf(0) + content)

        private fun integer(value: ByteArray): ByteArray {
            val positive = if (value.isNotEmpty() && value[0] < 0) byteArrayOf(0) + value else value
            return tlv(0x02, positive)
        }

        private fun utcTime(date: Date): ByteArray {
            val format = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US)
            format.timeZone = TimeZone.getTimeZone("UTC")
            return tlv(0x17, format.format(date).toByteArray(Charsets.US_ASCII))
        }

        fun oid(vararg arcs: Int): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(arcs[0] * 40 + arcs[1])
            for (i in 2 until arcs.size) {
                var v = arcs[i]
                val chunk = ArrayList<Int>()
                do { chunk.add(v and 0x7f); v = v ushr 7 } while (v != 0)
                for (j in chunk.indices.reversed()) out.write(if (j > 0) chunk[j] or 0x80 else chunk[j])
            }
            return tlv(0x06, out.toByteArray())
        }

        fun tlv(tag: Int, content: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(content.size + 6)
            out.write(tag)
            val n = content.size
            when {
                n < 0x80 -> out.write(n)
                n < 0x100 -> { out.write(0x81); out.write(n) }
                n < 0x10000 -> { out.write(0x82); out.write(n shr 8); out.write(n and 0xff) }
                else -> { out.write(0x83); out.write(n shr 16); out.write((n shr 8) and 0xff); out.write(n and 0xff) }
            }
            out.write(content)
            return out.toByteArray()
        }

        private fun concat(parts: Array<out ByteArray>): ByteArray {
            val out = ByteArrayOutputStream()
            for (p in parts) out.write(p)
            return out.toByteArray()
        }
    }

    companion object {
        private const val KEY = "tls_key"
        private const val CERT = "tls_cert"
        private const val ALIAS = "waex"
        private const val DAY_MS = 24L * 60 * 60 * 1000
        private const val VALID_DAYS = 390L
        private const val MAX_IPS = 32

        /** The HTTPS port next to a page's HTTP port. */
        fun portFor(httpPort: Int): Int = if (httpPort + 1000 <= 65535) httpPort + 1000 else httpPort - 1000
    }
}
