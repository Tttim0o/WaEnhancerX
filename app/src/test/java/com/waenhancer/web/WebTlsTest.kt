package com.waenhancer.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date

class WebTlsTest {
    private fun certificate(ips: List<ByteArray>): X509Certificate {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        val pair = generator.generateKeyPair()
        val now = System.currentTimeMillis()
        val tbs = WebTls.Der.tbsCertificate(
            serial = byteArrayOf(0x81.toByte(), 2, 3, 4, 5, 6, 7, 8),
            notBefore = Date(now - 60_000),
            notAfter = Date(now + 390L * 24 * 60 * 60 * 1000),
            publicKeyInfo = pair.public.encoded,
            ips = ips
        )
        val signature = Signature.getInstance("SHA256withECDSA").run { initSign(pair.private); update(tbs); sign() }
        val der = WebTls.Der.seq(tbs, WebTls.Der.ECDSA_SHA256, WebTls.Der.bitString(signature))
        val cert = CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as X509Certificate
        cert.verify(pair.public)
        return cert
    }

    @Test fun `self-signed certificate parses, verifies and names the phone`() {
        val cert = certificate(listOf(byteArrayOf(192.toByte(), 168.toByte(), 1, 50)))
        cert.checkValidity()
        assertEquals(3, cert.version)
        assertEquals(-1, cert.basicConstraints)
        assertTrue(cert.extendedKeyUsage.contains("1.3.6.1.5.5.7.3.1"))
        val names = cert.subjectAlternativeNames.map { it[1].toString() }
        assertTrue(names.toString(), "192.168.1.50" in names)
        assertTrue("localhost" in names)
        assertTrue("127.0.0.1" in names)
    }

    @Test fun `many addresses still give a valid certificate`() {
        val ips = (1..40).map { byteArrayOf(10, 0, 0, it.toByte()) }
        assertEquals(43, certificate(ips).subjectAlternativeNames.size)
    }

    @Test fun `https port sits next to the page port`() {
        assertEquals(9377, WebTls.portFor(8377))
        assertEquals(64535, WebTls.portFor(65535))
    }

    @Test fun `origin must match the scheme the page was opened with`() {
        assertTrue(LanPolicy.originAllowed("https://192.168.1.2:9377", "192.168.1.2:9377", secure = true))
        assertTrue(!LanPolicy.originAllowed("http://192.168.1.2:9377", "192.168.1.2:9377", secure = true))
        assertTrue(!LanPolicy.originAllowed("https://192.168.1.2:8377", "192.168.1.2:8377"))
    }
}
