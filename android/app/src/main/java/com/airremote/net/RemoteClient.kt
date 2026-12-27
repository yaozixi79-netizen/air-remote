package com.airremote.net

import com.airremote.BuildConfig
import com.airremote.model.DraftTarget
import com.airremote.model.HotkeyAction
import com.airremote.model.ProtocolConstants
import com.airremote.model.SubmitMode
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException

interface RemoteClientListener {
    fun onPairPending(
        requestId: String,
        verifyCode: String,
        hostName: String,
        expiresIn: Int,
        certFingerprint: String,
    )

    fun onConnected(
        sessionId: String,
        hostId: String,
        hostName: String,
        ip: String,
        wsPort: Int,
        issuedToken: String?,
        certPem: String,
        certFingerprint: String,
        paused: Boolean,
        serverVersion: String,
        capabilities: Set<String>,
    )

    fun onAuthError(code: String, message: String)
    fun onHostPausedChanged(paused: Boolean)
    fun onHostCapabilitiesChanged(capabilities: Set<String>)
    fun onLatencyUpdated(rttMs: Long)
    fun onDraftTarget(target: DraftTarget)
    fun onDraftBeginPaused(beginId: String, message: String)
    fun onTextResult(requestId: String, status: String, message: String)
    fun onClipboardData(
        requestId: String,
        status: String,
        text: String,
        truncated: Boolean,
        message: String,
    )
    fun onHotkeyResult(action: String, status: String, message: String)
    fun onDisconnected(reason: String)
}

private class TcpNoDelaySocketFactory : SocketFactory() {
    private val base = getDefault()
    private fun configure(s: Socket): Socket = s.apply {
        try { tcpNoDelay = true } catch (_: Exception) {}
    }
    override fun createSocket(): Socket = configure(base.createSocket())
    override fun createSocket(host: String, port: Int): Socket = configure(base.createSocket(host, port))
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        configure(base.createSocket(host, port, localHost, localPort))
    override fun createSocket(host: InetAddress, port: Int): Socket = configure(base.createSocket(host, port))
    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        configure(base.createSocket(address, port, localAddress, localPort))
}

/**
 * Strict WSS-only WebSocket client.
 * - Uses standard TrustManagerFactory pinned to the host's persistent CA certificate.
 * - Uses OkHttp's default strict HostnameVerifier (never disabled / never trust-all).
 * - Verifies handshake peer certificates match the pinned identity before sending any token/PIN.
 * - Serializes sequence allocation, move flushing, and frame sends via [OrderedCommandSender].
 */
class RemoteClient(private val listener: RemoteClientListener) {

    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private val sender = OrderedCommandSender()

    @Volatile private var activeHttpClient: OkHttpClient? = null
    @Volatile private var ws: WebSocket? = null
    @Volatile private var authenticated = false
    @Volatile private var targetIp = ""
    @Volatile private var targetPort = 27183
    @Volatile private var activeCertPem = ""
    @Volatile private var activeCertFingerprint = ""
    @Volatile private var heartbeatFuture: ScheduledFuture<*>? = null
    @Volatile private var moveFlushFuture: ScheduledFuture<*>? = null
    @Volatile private var smoothedRttMs: Long = -1L
    @Volatile private var lastReportedRttMs: Long = -1L
    @Volatile private var lastRttReportTimeMs: Long = 0L

    val isConnected: Boolean
        get() = ws != null && authenticated && sender.isActive

    fun connectWithToken(
        ip: String,
        port: Int,
        token: String,
        pinnedCaCertPem: String,
        expectedFingerprintSha256: String,
    ) {
        val hello = JSONObject()
            .put("type", "auth")
            .put("protocolVersion", ProtocolConstants.PROTOCOL_VERSION)
            .put("clientVersion", BuildConfig.VERSION_NAME)
            .put("token", token)
        openPinnedWss(ip, port, pinnedCaCertPem, expectedFingerprintSha256, hello)
    }

    fun requestInteractivePair(
        ip: String,
        port: Int,
        deviceName: String,
        deviceModel: String,
        confirmedCaCertPem: String,
        confirmedFingerprintSha256: String,
    ) {
        val hello = JSONObject()
            .put("type", "pair_request")
            .put("protocolVersion", ProtocolConstants.PROTOCOL_VERSION)
            .put("clientVersion", BuildConfig.VERSION_NAME)
            .put("deviceName", deviceName)
            .put("deviceModel", deviceModel)
        openPinnedWss(ip, port, confirmedCaCertPem, confirmedFingerprintSha256, hello)
    }

    fun pairWithPin(
        ip: String,
        port: Int,
        pin: String,
        deviceName: String,
        confirmedCaCertPem: String,
        confirmedFingerprintSha256: String,
    ) {
        val hello = JSONObject()
            .put("type", "pair")
            .put("protocolVersion", ProtocolConstants.PROTOCOL_VERSION)
            .put("clientVersion", BuildConfig.VERSION_NAME)
            .put("pin", pin.trim())
            .put("deviceName", deviceName)
        openPinnedWss(ip, port, confirmedCaCertPem, confirmedFingerprintSha256, hello)
    }

    private fun openPinnedWss(
        ip: String,
        port: Int,
        pinnedCaCertPem: String,
        expectedFingerprintSha256: String,
        helloMsg: JSONObject,
    ) {
        disconnect()

        val pinnedConfig = try {
            TlsPinning.buildPinnedSslConfigFromPem(pinnedCaCertPem)
        } catch (e: Exception) {
            listener.onAuthError("INVALID_PINNED_CERT", "本地保存的主机加密证书无效，请重新配对。")
            return
        }

        val expectedNorm = TlsPinning.normalizeFingerprint(expectedFingerprintSha256)
        if (expectedNorm.isEmpty() || expectedNorm != pinnedConfig.expectedFingerprintSha256) {
            listener.onAuthError("TLS_PIN_MISMATCH", "证书指纹校验不一致，已中止连接并保护凭据。")
            return
        }

        targetIp = ip
        targetPort = port
        activeCertPem = pinnedCaCertPem
        activeCertFingerprint = pinnedConfig.expectedFingerprintSha256
        authenticated = false

        // Standard strict TLS: pinned TrustManagerFactory + default OkHostnameVerifier + MODERN_TLS.
        val pinnedClient = OkHttpClient.Builder()
            .socketFactory(TcpNoDelaySocketFactory())
            .sslSocketFactory(pinnedConfig.sslSocketFactory, pinnedConfig.trustManager)
            .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        activeHttpClient = pinnedClient

        val request = Request.Builder()
            .url("wss://$ip:$port/ws")
            .build()

        ws = pinnedClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== ws) {
                    webSocket.close(1000, null)
                    return
                }
                val peerCerts = response.handshake?.peerCertificates
                val verified = TlsPinning.verifyPeerChainMatchesPinnedCa(
                    peerCerts = peerCerts,
                    pinnedCaCert = pinnedConfig.pinnedCaCert,
                    expectedFingerprintSha256 = pinnedConfig.expectedFingerprintSha256,
                )
                if (!verified) {
                    cleanupSocketState()
                    webSocket.close(1008, "TLS identity mismatch")
                    listener.onAuthError("TLS_PIN_MISMATCH", "服务器 TLS 身份与绑定指纹不一致，已拒绝发送凭据。")
                    return
                }
                webSocket.send(helloMsg.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== ws) return
                handleMessage(webSocket, text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== ws) return
                val wasAuth = authenticated
                cleanupSocketState()
                if (wasAuth) {
                    listener.onDisconnected(reason.ifBlank { "连接已关闭" })
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== ws) return
                val wasAuth = authenticated
                cleanupSocketState()
                if (wasAuth) {
                    listener.onDisconnected("加密连接已断开")
                } else {
                    val (code, msg) = classifyConnectFailure(ip, port, t)
                    listener.onAuthError(code, msg)
                }
            }
        })
    }

    private fun classifyConnectFailure(ip: String, port: Int, t: Throwable): Pair<String, String> {
        return when (t) {
            is SSLPeerUnverifiedException -> {
                "TLS_HOSTNAME_MISMATCH" to
                    "TLS 主机地址校验未通过（$ip 未在电脑当前证书内或证书不匹配）。请在电脑端点击「刷新网络」后重试，若更换过电脑请重新配对。"
            }
            is SSLException -> {
                "TLS_HANDSHAKE_FAILED" to
                    "TLS 加密握手失败：电脑身份不匹配或对方仍为旧版 AirRemote（不支持 WSS）。请确认电脑已升级至 v1.1.1，必要时点击「换台电脑」重新配对。"
            }
            else -> {
                "CONNECT_FAILED" to
                    "无法加密连接到 $ip:$port，请确认电脑已打开 AirRemote v1.1.1 且防火墙已放行。"
            }
        }
    }

    private fun handleMessage(activeWs: WebSocket, raw: String) {
        val obj = try { JSONObject(raw) } catch (_: Exception) { return }
        when (obj.optString("type")) {
            "pair_pending" -> {
                listener.onPairPending(
                    requestId = obj.optString("requestId"),
                    verifyCode = obj.optString("verifyCode"),
                    hostName = obj.optString("hostName"),
                    expiresIn = obj.optInt("expiresIn", 60),
                    certFingerprint = obj.optString("certFingerprint", activeCertFingerprint),
                )
            }
            "auth_ok" -> {
                val serverProto = obj.optInt("protocolVersion", 0)
                if (serverProto != ProtocolConstants.PROTOCOL_VERSION) {
                    cleanupSocketState()
                    activeWs.close(1008, "Protocol mismatch")
                    listener.onAuthError(
                        "PROTOCOL_MISMATCH",
                        "电脑端协议版本不兼容（收到 v$serverProto，需要 v${ProtocolConstants.PROTOCOL_VERSION}），请同步升级两端。",
                    )
                    return
                }
                authenticated = true
                smoothedRttMs = -1L
                lastReportedRttMs = -1L
                lastRttReportTimeMs = 0L
                sender.activate { frame -> activeWs.send(frame) }
                startLoops()
                val token = if (obj.has("token")) obj.optString("token") else null
                listener.onConnected(
                    sessionId = obj.optString("sessionId"),
                    hostId = obj.optString("hostId"),
                    hostName = obj.optString("hostName", targetIp),
                    ip = targetIp,
                    wsPort = targetPort,
                    issuedToken = token,
                    certPem = activeCertPem,
                    certFingerprint = activeCertFingerprint,
                    paused = obj.optBoolean("paused", false),
                    serverVersion = obj.optString("serverVersion", "").trim(),
                    capabilities = parseCapabilities(obj),
                )
            }
            "auth_error" -> {
                val code = obj.optString("code", "AUTH_ERROR")
                val msg = obj.optString("message", "配对或认证失败")
                cleanupSocketState()
                listener.onAuthError(code, msg)
            }
            "host_state" -> {
                if (obj.has("paused")) {
                    listener.onHostPausedChanged(obj.optBoolean("paused", false))
                }
                if (obj.has("capabilities")) {
                    listener.onHostCapabilitiesChanged(parseCapabilities(obj))
                }
            }
            "pong" -> {
                listener.onHostPausedChanged(obj.optBoolean("paused", false))
                val sentTs = obj.optLong("ts", 0L)
                if (sentTs > 0L) {
                    val now = System.currentTimeMillis()
                    val sample = (now - sentTs).coerceIn(0L, 9999L)
                    val smoothed = if (smoothedRttMs < 0L) {
                        sample
                    } else {
                        (smoothedRttMs * 3L + sample) / 4L
                    }
                    smoothedRttMs = smoothed
                    if (
                        lastReportedRttMs < 0L ||
                        kotlin.math.abs(smoothed - lastReportedRttMs) >= 2L ||
                        (now - lastRttReportTimeMs) >= 1500L
                    ) {
                        lastReportedRttMs = smoothed
                        lastRttReportTimeMs = now
                        listener.onLatencyUpdated(smoothed)
                    }
                }
            }
            "draft_target" -> {
                listener.onDraftTarget(
                    DraftTarget(
                        targetId = obj.optString("targetId"),
                        beginId = obj.optString("beginId"),
                        sessionId = obj.optString("sessionId"),
                        hwnd = obj.optLong("hwnd", 0L),
                        title = obj.optString("title"),
                        processName = obj.optString("processName"),
                        display = obj.optString("display", "未知窗口"),
                        isPassword = obj.optBoolean("isPassword", false),
                        valid = obj.optBoolean("valid", false),
                    )
                )
            }
            "text_result" -> {
                listener.onTextResult(
                    requestId = obj.optString("requestId"),
                    status = obj.optString("status"),
                    message = obj.optString("message"),
                )
            }
            "clipboard_data" -> {
                listener.onClipboardData(
                    requestId = obj.optString("requestId"),
                    status = obj.optString("status"),
                    text = obj.optString("text"),
                    truncated = obj.optBoolean("truncated", false),
                    message = obj.optString("message"),
                )
            }
            "hotkey_result" -> {
                listener.onHotkeyResult(
                    action = obj.optString("action"),
                    status = obj.optString("status"),
                    message = obj.optString("message"),
                )
            }
            "error" -> {
                val code = obj.optString("code")
                val msg = obj.optString("message")
                if (code == "PAUSED") {
                    listener.onHostPausedChanged(true)
                    listener.onDraftBeginPaused(obj.optString("beginId"), msg)
                }
            }
        }
    }

    private fun startLoops() {
        stopLoops()
        heartbeatFuture = scheduler.scheduleAtFixedRate({
            if (isConnected) {
                sender.sendOrdered(JSONObject().put("type", "ping").put("ts", System.currentTimeMillis()))
            }
        }, 250, 250, TimeUnit.MILLISECONDS)

        moveFlushFuture = scheduler.scheduleAtFixedRate({
            if (isConnected) {
                sender.flushPendingMoves()
            }
        }, 16, 16, TimeUnit.MILLISECONDS)
    }

    private fun stopLoops() {
        heartbeatFuture?.cancel(false)
        heartbeatFuture = null
        moveFlushFuture?.cancel(false)
        moveFlushFuture = null
    }

    fun queueMove(dx: Int, dy: Int) {
        if (!isConnected) return
        sender.queueMove(dx, dy)
    }

    fun sendButton(button: String, down: Boolean): Boolean {
        if (!isConnected) return false
        return sender.sendOrdered(
            JSONObject()
                .put("type", "btn")
                .put("button", button)
                .put("action", if (down) "down" else "up"),
            flushMovesFirst = true,
        )
    }

    fun sendScroll(delta: Int): Boolean {
        if (!isConnected || delta == 0) return false
        return sender.sendOrdered(JSONObject().put("type", "scroll").put("delta", delta))
    }

    fun sendReleaseAll(): Boolean {
        return sender.clearPendingMovesAndSend(JSONObject().put("type", "release_all"))
    }

    fun sendDraftBegin(beginId: String): Boolean {
        if (!isConnected) return false
        return sender.sendOrdered(
            JSONObject()
                .put("type", "draft_begin")
                .put("beginId", beginId)
        )
    }

    fun sendDraftCancel(): Boolean {
        if (!isConnected) return false
        return sender.sendOrdered(JSONObject().put("type", "draft_cancel"))
    }

    fun sendTextSubmit(
        requestId: String,
        targetId: String,
        text: String,
        mode: SubmitMode,
    ): Boolean {
        if (!isConnected) return false
        return sender.sendOrdered(
            JSONObject()
                .put("type", "text_submit")
                .put("requestId", requestId)
                .put("targetId", targetId)
                .put("text", text)
                .put("submitMode", mode.wireValue)
        )
    }

    fun sendHotkey(action: HotkeyAction): Boolean {
        if (!isConnected) return false
        return sender.sendOrdered(
            JSONObject()
                .put("type", "hotkey")
                .put("action", action.wireValue),
            flushMovesFirst = true,
        )
    }

    fun requestClipboardPull(requestId: String): Boolean {
        if (!isConnected) return false
        return sender.sendOrdered(
            JSONObject()
                .put("type", "clipboard_pull")
                .put("requestId", requestId)
        )
    }

    private fun cleanupSocketState() {
        authenticated = false
        smoothedRttMs = -1L
        lastReportedRttMs = -1L
        lastRttReportTimeMs = 0L
        stopLoops()
        sender.reset()
        ws = null
        val client = activeHttpClient
        activeHttpClient = null
        if (client != null) {
            try {
                client.connectionPool.evictAll()
            } catch (_: Exception) {}
        }
    }

    fun disconnect() {
        val old = ws
        cleanupSocketState()
        try { old?.close(1000, "Client disconnect") } catch (_: Exception) {}
    }

    fun destroy() {
        disconnect()
        scheduler.shutdownNow()
    }

    companion object {
        fun parseCapabilities(obj: JSONObject): Set<String> {
            val arr = obj.optJSONArray("capabilities") ?: return emptySet()
            val out = LinkedHashSet<String>()
            for (i in 0 until arr.length()) {
                val cap = arr.optString(i).trim()
                if (cap.isNotEmpty()) out.add(cap)
            }
            return out
        }
    }
}
