package com.airremote

import com.airremote.net.TlsPinning
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLServerSocket

/**
 * Pure-JVM loopback TLS tests verifying:
 * - Zero-app-byte certificate probe & out-of-band SHA-256 fingerprint extraction
 * - Strict standard TrustManagerFactory pinning + OkHttp default HostnameVerifier
 * - Rejection of wrong/MITM CA, mismatched IP SAN, and legacy plaintext servers
 * - Persistent Host CA surviving leaf cert IP re-issuance
 */
class TlsPinningTest {

    @Test
    fun probeCapturesPersistentCaFingerprintAndStrictOkHttpVerifiesPinAndHostname() {
        val caPair = generateRsaKeyPair()
        val caCert = createX509Cert(
            subjectCn = "AirRemote Host CA (test1)",
            issuerCn = "AirRemote Host CA (test1)",
            subjectPub = caPair.public,
            issuerPriv = caPair.private,
            isCa = true,
            sanIps = emptyList(),
            sanDns = emptyList(),
            serial = BigInteger.valueOf(1001L),
        )
        val leafPair = generateRsaKeyPair()
        val leafCert = createX509Cert(
            subjectCn = "AirRemote Host (test1)",
            issuerCn = "AirRemote Host CA (test1)",
            subjectPub = leafPair.public,
            issuerPriv = caPair.private,
            isCa = false,
            sanIps = listOf("127.0.0.1"),
            sanDns = listOf("localhost", "test1.airremote.local"),
            serial = BigInteger.valueOf(2001L),
        )

        val expectedFp = TlsPinning.computeCertFingerprintSha256(caCert)
        assertEquals(64, expectedFp.length)
        assertEquals(19, TlsPinning.formatShortFingerprint(expectedFp).length) // XXXX-XXXX-XXXX-XXXX

        val server = startLoopbackTlsServer(leafPair.private, leafCert, caCert)
        try {
            val port = server.localPort

            // 1. Probe captures chain over loopback without trusting or sending app bytes
            val probe = TlsPinning.probeHostIdentity("127.0.0.1", port, timeoutMs = 4000)
            assertTrue("Probe should succeed, got ${probe.exceptionOrNull()}", probe.isSuccess)
            val identity = probe.getOrThrow()
            assertEquals(expectedFp, identity.fingerprintSha256)
            assertEquals(TlsPinning.formatShortFingerprint(expectedFp), identity.shortFingerprint)

            // PEM round-trip preserves exact certificate
            val decoded = TlsPinning.decodeCertificatePem(identity.caCertPem)
            assertEquals(expectedFp, TlsPinning.computeCertFingerprintSha256(decoded))

            // 2. Standard strict OkHttp (TrustManagerFactory + default OkHostnameVerifier) succeeds
            val pinned = TlsPinning.buildPinnedSslConfigFromPem(identity.caCertPem)
            val client = OkHttpClient.Builder()
                .sslSocketFactory(pinned.sslSocketFactory, pinned.trustManager)
                .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(3, TimeUnit.SECONDS)
                .build()

            client.newCall(Request.Builder().url("https://127.0.0.1:$port/ping").build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertTrue(
                    TlsPinning.verifyPeerChainMatchesPinnedCa(
                        peerCerts = resp.handshake?.peerCertificates,
                        pinnedCaCert = pinned.pinnedCaCert,
                        expectedFingerprintSha256 = identity.fingerprintSha256,
                    )
                )
            }

            // 3. Different pinned CA (MITM simulation) MUST fail TLS handshake
            val rogueCaPair = generateRsaKeyPair()
            val rogueCaCert = createX509Cert(
                subjectCn = "AirRemote Host CA (rogue)",
                issuerCn = "AirRemote Host CA (rogue)",
                subjectPub = rogueCaPair.public,
                issuerPriv = rogueCaPair.private,
                isCa = true,
                sanIps = emptyList(),
                sanDns = emptyList(),
                serial = BigInteger.valueOf(9999L),
            )
            val roguePinned = TlsPinning.buildPinnedSslConfig(rogueCaCert)
            val rogueClient = OkHttpClient.Builder()
                .sslSocketFactory(roguePinned.sslSocketFactory, roguePinned.trustManager)
                .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(3, TimeUnit.SECONDS)
                .build()

            try {
                rogueClient.newCall(Request.Builder().url("https://127.0.0.1:$port/ping").build()).execute().close()
                fail("Expected SSLException when server cert does not chain to pinned CA")
            } catch (_: SSLException) {
                // Expected strict rejection
            }
        } finally {
            server.close()
        }

        // 4. Re-issuing a new leaf cert with updated IP SAN using the SAME persistent CA still verifies
        val leaf2Pair = generateRsaKeyPair()
        val leaf2Cert = createX509Cert(
            subjectCn = "AirRemote Host (test1)",
            issuerCn = "AirRemote Host CA (test1)",
            subjectPub = leaf2Pair.public,
            issuerPriv = caPair.private,
            isCa = false,
            sanIps = listOf("127.0.0.1", "192.168.88.55"),
            sanDns = listOf("localhost"),
            serial = BigInteger.valueOf(2002L),
        )
        assertTrue(TlsPinning.verifyLeafMatchesHost(leaf2Cert, "192.168.88.55"))
        assertTrue(TlsPinning.verifyLeafMatchesHost(leaf2Cert, "127.0.0.1"))
        assertFalse(TlsPinning.verifyLeafMatchesHost(leaf2Cert, "10.0.0.99"))

        val server2 = startLoopbackTlsServer(leaf2Pair.private, leaf2Cert, caCert)
        try {
            val pinnedOriginalCa = TlsPinning.buildPinnedSslConfig(caCert)
            val client2 = OkHttpClient.Builder()
                .sslSocketFactory(pinnedOriginalCa.sslSocketFactory, pinnedOriginalCa.trustManager)
                .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(3, TimeUnit.SECONDS)
                .build()
            client2.newCall(Request.Builder().url("https://127.0.0.1:${server2.localPort}/ping").build())
                .execute().use { resp ->
                    assertEquals(200, resp.code)
                }
        } finally {
            server2.close()
        }
    }

    @Test
    fun hostnameMismatchAndPlaintextServerFailSafely() {
        val caPair = generateRsaKeyPair()
        val caCert = createX509Cert(
            subjectCn = "AirRemote Host CA (mismatch)",
            issuerCn = "AirRemote Host CA (mismatch)",
            subjectPub = caPair.public,
            issuerPriv = caPair.private,
            isCa = true,
            sanIps = emptyList(),
            sanDns = emptyList(),
            serial = BigInteger.valueOf(3001L),
        )
        val leafPair = generateRsaKeyPair()
        // Leaf SAN only has 192.168.1.77, NOT 127.0.0.1!
        val leafCert = createX509Cert(
            subjectCn = "AirRemote Host (mismatch)",
            issuerCn = "AirRemote Host CA (mismatch)",
            subjectPub = leafPair.public,
            issuerPriv = caPair.private,
            isCa = false,
            sanIps = listOf("192.168.1.77"),
            sanDns = listOf("other.local"),
            serial = BigInteger.valueOf(3002L),
        )

        val tlsServer = startLoopbackTlsServer(leafPair.private, leafCert, caCert)
        try {
            // Probe rejects mismatched IP SAN
            val probe = TlsPinning.probeHostIdentity("127.0.0.1", tlsServer.localPort, timeoutMs = 4000)
            assertTrue(probe.isFailure)

            // Standard OkHttp default HostnameVerifier rejects mismatched IP SAN
            val pinned = TlsPinning.buildPinnedSslConfig(caCert)
            val client = OkHttpClient.Builder()
                .sslSocketFactory(pinned.sslSocketFactory, pinned.trustManager)
                .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(3, TimeUnit.SECONDS)
                .build()
            try {
                client.newCall(Request.Builder().url("https://127.0.0.1:${tlsServer.localPort}/ping").build())
                    .execute().close()
                fail("Expected SSLPeerUnverifiedException for mismatched IP SAN")
            } catch (_: SSLPeerUnverifiedException) {
                // Expected strict hostname check failure
            }
        } finally {
            tlsServer.close()
        }

        // Plaintext loopback socket (simulating legacy v1.1.0 server) fails TLS probe safely
        val plainServer = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val plainThread = Thread {
            try {
                plainServer.accept().use { s ->
                    s.getOutputStream().write("HTTP/1.1 400 Bad Request\r\n\r\n".toByteArray())
                    s.getOutputStream().flush()
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }
        try {
            val probe = TlsPinning.probeHostIdentity("127.0.0.1", plainServer.localPort, timeoutMs = 3000)
            assertTrue(probe.isFailure)
            assertTrue(probe.exceptionOrNull()?.message?.contains("TLS") == true)
        } finally {
            plainServer.close()
            plainThread.join(1000)
        }
    }

    // -------------------------------------------------------------------------
    // Minimal ephemeral loopback TLS server & RFC 5280 DER X.509 v3 builder
    // -------------------------------------------------------------------------

    private class LoopbackTlsServer(private val socket: SSLServerSocket) {
        val localPort: Int get() = socket.localPort
        @Volatile private var stopped = false

        private val thread = Thread {
            while (!stopped) {
                val client = try {
                    socket.accept()
                } catch (_: Exception) {
                    break
                }
                Thread {
                    try {
                        client.use { s ->
                            s.soTimeout = 2000
                            val inp = s.getInputStream()
                            val buf = ByteArray(1024)
                            val n = inp.read(buf)
                            if (n > 0) {
                                val out = s.getOutputStream()
                                out.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK".toByteArray())
                                out.flush()
                            }
                        }
                    } catch (_: Exception) {
                        // Expected during probe abort or wrong-CA rejection
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        fun close() {
            stopped = true
            try { socket.close() } catch (_: Exception) {}
            thread.join(1000)
        }
    }

    private fun startLoopbackTlsServer(
        leafKey: PrivateKey,
        leafCert: X509Certificate,
        caCert: X509Certificate,
    ): LoopbackTlsServer {
        val pass = "ephemeral".toCharArray()
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("server", leafKey, pass, arrayOf<Certificate>(leafCert, caCert))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(ks, pass)
        }
        val ctx = SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, null, null)
        }
        val ss = ctx.serverSocketFactory.createServerSocket(
            0,
            16,
            InetAddress.getByName("127.0.0.1"),
        ) as SSLServerSocket
        return LoopbackTlsServer(ss)
    }

    private fun generateRsaKeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        return kpg.generateKeyPair()
    }

    private fun createX509Cert(
        subjectCn: String,
        issuerCn: String,
        subjectPub: PublicKey,
        issuerPriv: PrivateKey,
        isCa: Boolean,
        sanIps: List<String>,
        sanDns: List<String>,
        serial: BigInteger,
    ): X509Certificate {
        val nowMs = System.currentTimeMillis()
        val notBefore = Date(nowMs - 24L * 3600L * 1000L)
        val notAfter = Date(nowMs + 365L * 24L * 3600L * 1000L)

        val sha256RsaAlg = derSeq(OID_SHA256_WITH_RSA, derNull())
        val extensions = mutableListOf<ByteArray>()

        // BasicConstraints (critical = true)
        val bcVal = if (isCa) derSeq(derBool(true)) else derSeq()
        extensions.add(derSeq(OID_BASIC_CONSTRAINTS, derBool(true), derOctetString(bcVal)))

        // KeyUsage (critical = true)
        val kuBits = if (isCa) {
            derBitString(byteArrayOf(0x06), unusedBits = 1) // keyCertSign | cRLSign
        } else {
            derBitString(byteArrayOf(0xA0.toByte()), unusedBits = 5) // digitalSignature | keyEncipherment
        }
        extensions.add(derSeq(OID_KEY_USAGE, derBool(true), derOctetString(kuBits)))

        if (!isCa) {
            // ExtendedKeyUsage: serverAuth
            extensions.add(derSeq(OID_EKU, derOctetString(derSeq(OID_SERVER_AUTH))))

            // SubjectAlternativeName
            val sanEntries = mutableListOf<ByteArray>()
            for (dns in sanDns) {
                sanEntries.add(derTlv(0x82, dns.toByteArray(Charsets.US_ASCII)))
            }
            for (ip in sanIps) {
                sanEntries.add(derTlv(0x87, InetAddress.getByName(ip).address))
            }
            if (sanEntries.isNotEmpty()) {
                extensions.add(derSeq(OID_SAN, derOctetString(derSeq(*sanEntries.toTypedArray()))))
            }
        }

        val tbs = derSeq(
            derTlv(0xA0, derInt(BigInteger.valueOf(2))),
            derInt(serial),
            sha256RsaAlg,
            derName(issuerCn),
            derSeq(derUtcTime(notBefore), derUtcTime(notAfter)),
            derName(subjectCn),
            subjectPub.encoded,
            derTlv(0xA3, derSeq(*extensions.toTypedArray())),
        )

        val sig = Signature.getInstance("SHA256withRSA").apply {
            initSign(issuerPriv)
            update(tbs)
        }.sign()

        val certDer = derSeq(tbs, sha256RsaAlg, derBitString(sig, unusedBits = 0))
        val cf = CertificateFactory.getInstance("X.509")
        return cf.generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
    }

    private fun derLength(len: Int): ByteArray = when {
        len < 128 -> byteArrayOf(len.toByte())
        len < 256 -> byteArrayOf(0x81.toByte(), len.toByte())
        else -> byteArrayOf(0x82.toByte(), (len shr 8).toByte(), (len and 0xFF).toByte())
    }

    private fun derTlv(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        out.write(derLength(content.size))
        out.write(content)
        return out.toByteArray()
    }

    private fun derSeq(vararg items: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (it in items) out.write(it)
        return derTlv(0x30, out.toByteArray())
    }

    private fun derSet(vararg items: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (it in items) out.write(it)
        return derTlv(0x31, out.toByteArray())
    }

    private fun derInt(v: BigInteger): ByteArray = derTlv(0x02, v.toByteArray())

    private fun derBitString(bytes: ByteArray, unusedBits: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(unusedBits)
        out.write(bytes)
        return derTlv(0x03, out.toByteArray())
    }

    private fun derOctetString(bytes: ByteArray): ByteArray = derTlv(0x04, bytes)

    private fun derBool(v: Boolean): ByteArray = derTlv(0x01, byteArrayOf(if (v) 0xFF.toByte() else 0x00))

    private fun derNull(): ByteArray = byteArrayOf(0x05, 0x00)

    private fun derUtcTime(date: Date): ByteArray {
        val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return derTlv(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
    }

    private fun derName(cn: String): ByteArray =
        derSeq(derSet(derSeq(OID_CN, derTlv(0x0C, cn.toByteArray(Charsets.UTF_8)))))

    companion object {
        private val OID_SHA256_WITH_RSA = byteArrayOf(
            0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B
        )
        private val OID_CN = byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03)
        private val OID_BASIC_CONSTRAINTS = byteArrayOf(0x06, 0x03, 0x55, 0x1D, 0x13)
        private val OID_KEY_USAGE = byteArrayOf(0x06, 0x03, 0x55, 0x1D, 0x0F)
        private val OID_SAN = byteArrayOf(0x06, 0x03, 0x55, 0x1D, 0x11)
        private val OID_EKU = byteArrayOf(0x06, 0x03, 0x55, 0x1D, 0x25)
        private val OID_SERVER_AUTH = byteArrayOf(
            0x06, 0x08, 0x2B, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x01
        )
    }
}
