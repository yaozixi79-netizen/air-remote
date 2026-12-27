package com.airremote.net

import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.Certificate
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager

data class ProbedHostIdentity(
    val ip: String,
    val port: Int,
    val caCert: X509Certificate,
    val caCertPem: String,
    val fingerprintSha256: String,
    val shortFingerprint: String,
    val formattedFingerprint: String,
    val subjectCommonName: String,
)

data class PinnedSslConfig(
    val sslSocketFactory: SSLSocketFactory,
    val trustManager: X509TrustManager,
    val pinnedCaCert: X509Certificate,
    val expectedFingerprintSha256: String,
)

private class ProbeCapturedException : CertificateException("Probe captured peer certificate chain")

object TlsPinning {

    fun computeSha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format("%02X", b))
        }
        return sb.toString()
    }

    fun computeCertFingerprintSha256(cert: X509Certificate): String =
        computeSha256Hex(cert.encoded)

    fun formatShortFingerprint(fingerprintHex: String): String {
        val clean = normalizeFingerprint(fingerprintHex)
        val head = clean.take(16)
        return head.chunked(4).joinToString("-")
    }

    fun formatFullFingerprint(fingerprintHex: String): String {
        val clean = normalizeFingerprint(fingerprintHex)
        val groups = clean.chunked(4)
        return if (groups.size > 8) {
            groups.take(8).joinToString("-") + "\n" + groups.drop(8).joinToString("-")
        } else {
            groups.joinToString("-")
        }
    }

    fun normalizeFingerprint(fingerprintHex: String): String =
        fingerprintHex.trim().uppercase().replace(":", "").replace("-", "").replace(" ", "")

    fun encodeCertificatePem(cert: X509Certificate): String {
        val b64 = Base64.getMimeEncoder(64, "\n".toByteArray(Charsets.US_ASCII))
            .encodeToString(cert.encoded)
        return "-----BEGIN CERTIFICATE-----\n$b64\n-----END CERTIFICATE-----\n"
    }

    fun decodeCertificatePem(pem: String): X509Certificate {
        val cf = CertificateFactory.getInstance("X.509")
        val bytes = pem.trim().toByteArray(Charsets.UTF_8)
        val cert = cf.generateCertificate(ByteArrayInputStream(bytes))
        return cert as? X509Certificate
            ?: throw IllegalArgumentException("Invalid X.509 PEM certificate")
    }

    /**
     * Builds a standard TrustManagerFactory-backed SSLContext pinned strictly to [caCert].
     * Never uses trust-all and never disables OkHttp hostname verification.
     */
    fun buildPinnedSslConfig(caCert: X509Certificate): PinnedSslConfig {
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("airremote-host-ca", caCert)
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(ks)
        }
        val x509Tm = tmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
            ?: throw IllegalStateException("No X509TrustManager available from TrustManagerFactory")

        val sslCtx = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(x509Tm), null)
        }
        return PinnedSslConfig(
            sslSocketFactory = sslCtx.socketFactory,
            trustManager = x509Tm,
            pinnedCaCert = caCert,
            expectedFingerprintSha256 = computeCertFingerprintSha256(caCert),
        )
    }

    fun buildPinnedSslConfigFromPem(caCertPem: String): PinnedSslConfig =
        buildPinnedSslConfig(decodeCertificatePem(caCertPem))

    fun verifyChainAgainstPinnedCa(
        chain: Array<X509Certificate>,
        pinnedCa: X509Certificate,
        authType: String = "RSA",
    ) {
        if (chain.isEmpty()) throw CertificateException("Empty server certificate chain")
        pinnedCa.checkValidity()
        if (pinnedCa.basicConstraints < 0) {
            throw CertificateException("Pinned host certificate is not a valid CA")
        }
        pinnedCa.verify(pinnedCa.publicKey)
        chain[0].checkValidity()
        val cfg = buildPinnedSslConfig(pinnedCa)
        cfg.trustManager.checkServerTrusted(chain, authType.ifBlank { "RSA" })
    }

    fun verifyLeafMatchesHost(leafCert: X509Certificate, host: String): Boolean {
        val cleanHost = host.trim().removePrefix("[").removeSuffix("]")
        if (cleanHost.isEmpty()) return false
        val sans = leafCert.subjectAlternativeNames ?: return false

        val isIp = isIpLiteral(cleanHost)
        val targetAddrBytes = if (isIp) {
            try {
                InetAddress.getByName(cleanHost).address
            } catch (_: Exception) {
                return false
            }
        } else {
            null
        }

        for (entry in sans) {
            if (entry.size < 2) continue
            val type = (entry[0] as? Number)?.toInt() ?: continue
            val value = entry[1]?.toString()?.trim().orEmpty()
            if (value.isEmpty()) continue
            if (isIp && type == 7 && targetAddrBytes != null) {
                try {
                    if (InetAddress.getByName(value).address.contentEquals(targetAddrBytes)) {
                        return true
                    }
                } catch (_: Exception) {
                }
            } else if (!isIp && type == 2) {
                if (value.equals(cleanHost, ignoreCase = true)) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * Defense-in-depth check performed on handshake peer certificates before sending any token/PIN.
     */
    fun verifyPeerChainMatchesPinnedCa(
        peerCerts: List<Certificate>?,
        pinnedCaCert: X509Certificate,
        expectedFingerprintSha256: String,
    ): Boolean {
        if (peerCerts.isNullOrEmpty()) return false
        val expectedNorm = normalizeFingerprint(expectedFingerprintSha256)
        val pinnedNorm = normalizeFingerprint(computeCertFingerprintSha256(pinnedCaCert))
        if (expectedNorm.isEmpty() || expectedNorm != pinnedNorm) return false

        val leaf = peerCerts.firstOrNull() as? X509Certificate ?: return false
        return try {
            leaf.checkValidity()
            leaf.verify(pinnedCaCert.publicKey)
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Performs a zero-application-byte TLS handshake probe to obtain the host's certificate chain
     * for out-of-band user fingerprint verification before any pairing/PIN/token message is sent.
     *
     * The probe TrustManager ALWAYS rejects the handshake immediately after capturing the chain,
     * so this socket never trusts any certificate and never transmits application data.
     */
    fun probeHostIdentity(
        ip: String,
        port: Int,
        timeoutMs: Int = 4000,
    ): Result<ProbedHostIdentity> {
        val capturedChain = AtomicReference<Array<X509Certificate>?>(null)
        val capturedAuthType = AtomicReference("RSA")

        val captureOnlyTm = object : X509ExtendedTrustManager() {
            private fun captureAndReject(chain: Array<out X509Certificate>?, authType: String?) {
                if (!chain.isNullOrEmpty()) {
                    capturedChain.set(chain.map { it }.toTypedArray())
                }
                if (!authType.isNullOrBlank()) {
                    capturedAuthType.set(authType)
                }
                throw ProbeCapturedException()
            }

            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Client authentication unsupported")
            }

            override fun checkClientTrusted(
                chain: Array<out X509Certificate>?,
                authType: String?,
                socket: Socket?,
            ) {
                throw CertificateException("Client authentication unsupported")
            }

            override fun checkClientTrusted(
                chain: Array<out X509Certificate>?,
                authType: String?,
                engine: SSLEngine?,
            ) {
                throw CertificateException("Client authentication unsupported")
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                captureAndReject(chain, authType)
            }

            override fun checkServerTrusted(
                chain: Array<out X509Certificate>?,
                authType: String?,
                socket: Socket?,
            ) {
                captureAndReject(chain, authType)
            }

            override fun checkServerTrusted(
                chain: Array<out X509Certificate>?,
                authType: String?,
                engine: SSLEngine?,
            ) {
                captureAndReject(chain, authType)
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        val probeCtx = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(captureOnlyTm), null)
        }

        var rawSocket: Socket? = null
        var sslSocket: SSLSocket? = null
        var handshakeErr: Throwable? = null

        try {
            rawSocket = Socket().apply {
                tcpNoDelay = true
                connect(InetSocketAddress(ip, port), timeoutMs)
                soTimeout = timeoutMs
            }
            sslSocket = (probeCtx.socketFactory.createSocket(rawSocket, ip, port, true) as SSLSocket).apply {
                val allowed = supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }
                if (allowed.isNotEmpty()) {
                    enabledProtocols = allowed.toTypedArray()
                }
                useClientMode = true
            }
            try {
                sslSocket.startHandshake()
            } catch (e: Throwable) {
                handshakeErr = e
            }
        } catch (e: Exception) {
            return Result.failure(
                IllegalStateException(
                    "无法连接到 $ip:$port，请确认电脑已打开 AirRemote v1.1.1 且防火墙已放行。",
                    e,
                )
            )
        } finally {
            try { sslSocket?.close() } catch (_: Exception) {}
            try { rawSocket?.close() } catch (_: Exception) {}
        }

        val chain = capturedChain.get()
        if (chain == null || chain.isEmpty()) {
            val isTlsMismatch = handshakeErr is SSLException
            val msg = if (isTlsMismatch) {
                "目标 $ip:$port 未建立 TLS 加密通道，电脑端可能仍运行旧版 AirRemote，请升级电脑端至 v1.1.1 后重试。"
            } else {
                "未能获取电脑端 TLS 证书（${handshakeErr?.localizedMessage ?: "握手失败"}），请确认电脑已运行 AirRemote v1.1.1。"
            }
            return Result.failure(IllegalStateException(msg, handshakeErr))
        }

        if (chain.size < 2) {
            return Result.failure(
                IllegalStateException("目标主机未提供完整的持久主机 CA 证书链，已拒绝连接。")
            )
        }

        val leaf = chain[0]
        val ca = chain[chain.size - 1]

        try {
            verifyChainAgainstPinnedCa(chain, ca, capturedAuthType.get())
        } catch (e: Exception) {
            return Result.failure(
                IllegalStateException("主机证书链校验失败：${e.localizedMessage ?: "证书无效"}", e)
            )
        }

        if (!verifyLeafMatchesHost(leaf, ip)) {
            return Result.failure(
                IllegalStateException(
                    "主机证书地址与当前连接地址 $ip 不匹配，请在电脑端点击「刷新网络」后重试。"
                )
            )
        }

        val fp = computeCertFingerprintSha256(ca)
        return Result.success(
            ProbedHostIdentity(
                ip = ip,
                port = port,
                caCert = ca,
                caCertPem = encodeCertificatePem(ca),
                fingerprintSha256 = fp,
                shortFingerprint = formatShortFingerprint(fp),
                formattedFingerprint = formatFullFingerprint(fp),
                subjectCommonName = extractCommonName(ca),
            )
        )
    }

    private fun extractCommonName(cert: X509Certificate): String {
        val dn = cert.subjectX500Principal?.name.orEmpty()
        for (part in dn.split(",")) {
            val trimmed = part.trim()
            if (trimmed.startsWith("CN=", ignoreCase = true)) {
                return trimmed.substring(3).trim()
            }
        }
        return dn
    }

    private fun isIpLiteral(host: String): Boolean {
        if (host.contains(':')) return true
        val parts = host.split('.')
        if (parts.size != 4) return false
        return parts.all { p ->
            val n = p.toIntOrNull()
            n != null && n in 0..255
        }
    }
}
