package com.airremote.net

import com.airremote.model.DraftTarget
import com.airremote.model.SubmitMode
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.SocketFactory

interface RemoteClientListener {
    fun onPairPending(requestId: String, verifyCode: String, hostName: String, expiresIn: Int)
    fun onConnected(hostId: String, hostName: String, ip: String, wsPort: Int, issuedToken: String?, paused: Boolean)
    fun onAuthError(code: String, message: String)
    fun onHostPausedChanged(paused: Boolean)
    fun onDraftTarget(target: DraftTarget)
    fun onTextResult(requestId: String, status: String, message: String)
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

class RemoteClient(private val listener: RemoteClientListener) {

    private val httpClient = OkHttpClient.Builder()
        .socketFactory(TcpNoDelaySocketFactory())
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private val seqGen = AtomicLong(0)
    private val pendingDx = AtomicInteger(0)
    private val pendingDy = AtomicInteger(0)

    @Volatile private var ws: WebSocket? = null
    @Volatile private var authenticated = false
    @Volatile private var targetIp = ""
    @Volatile private var targetPort = 27183
    @Volatile private var heartbeatFuture: ScheduledFuture<*>? = null
    @Volatile private var moveFlushFuture: ScheduledFuture<*>? = null

    val isConnected: Boolean
        get() = ws != null && authenticated

    fun connectWithToken(ip: String, port: Int, token: String) {
        val hello = JSONObject().put("type", "auth").put("token", token)
        openSocket(ip, port, hello)
    }

    fun requestInteractivePair(ip: String, port: Int, deviceName: String, deviceModel: String) {
        val hello = JSONObject()
            .put("type", "pair_request")
            .put("deviceName", deviceName)
            .put("deviceModel", deviceModel)
        openSocket(ip, port, hello)
    }

    fun pairWithPin(ip: String, port: Int, pin: String, deviceName: String) {
        val hello = JSONObject()
            .put("type", "pair")
            .put("pin", pin.trim())
            .put("deviceName", deviceName)
        openSocket(ip, port, hello)
    }

    private fun openSocket(ip: String, port: Int, helloMsg: JSONObject) {
        disconnect()
        targetIp = ip
        targetPort = port
        authenticated = false
        seqGen.set(0)
        pendingDx.set(0)
        pendingDy.set(0)

        val request = Request.Builder()
            .url("ws://$ip:$port/ws")
            .build()

        ws = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(helloMsg.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== ws) return
                handleMessage(text)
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
                    listener.onDisconnected("网络已断开")
                } else {
                    listener.onAuthError("CONNECT_FAILED", "无法连接到 $ip:$port，请确认电脑已打开 AirRemote 且防火墙已放行。")
                }
            }
        })
    }

    private fun handleMessage(raw: String) {
        val obj = try { JSONObject(raw) } catch (_: Exception) { return }
        when (obj.optString("type")) {
            "pair_pending" -> {
                listener.onPairPending(
                    requestId = obj.optString("requestId"),
                    verifyCode = obj.optString("verifyCode"),
                    hostName = obj.optString("hostName"),
                    expiresIn = obj.optInt("expiresIn", 60),
                )
            }
            "auth_ok" -> {
                authenticated = true
                startLoops()
                val token = if (obj.has("token")) obj.optString("token") else null
                listener.onConnected(
                    hostId = obj.optString("hostId"),
                    hostName = obj.optString("hostName", targetIp),
                    ip = targetIp,
                    wsPort = targetPort,
                    issuedToken = token,
                    paused = obj.optBoolean("paused", false),
                )
            }
            "auth_error" -> {
                val code = obj.optString("code", "AUTH_ERROR")
                val msg = obj.optString("message", "配对或认证失败")
                cleanupSocketState()
                listener.onAuthError(code, msg)
            }
            "pong" -> {
                listener.onHostPausedChanged(obj.optBoolean("paused", false))
            }
            "draft_target" -> {
                listener.onDraftTarget(
                    DraftTarget(
                        hwnd = obj.optLong("hwnd", 0L),
                        title = obj.optString("title"),
                        processName = obj.optString("processName"),
                        display = obj.optString("display", "未知窗口"),
                        isPassword = obj.optBoolean("isPassword", false),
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
            "error" -> {
                val code = obj.optString("code")
                val msg = obj.optString("message")
                if (code == "PAUSED") {
                    listener.onHostPausedChanged(true)
                    listener.onTextResult("", "paused", msg)
                }
            }
        }
    }

    private fun startLoops() {
        stopLoops()
        heartbeatFuture = scheduler.scheduleAtFixedRate({
            if (isConnected) {
                sendOrdered(JSONObject().put("type", "ping").put("ts", System.currentTimeMillis()))
            }
        }, 250, 250, TimeUnit.MILLISECONDS)

        moveFlushFuture = scheduler.scheduleAtFixedRate({
            if (!isConnected) return@scheduleAtFixedRate
            val dx = pendingDx.getAndSet(0)
            val dy = pendingDy.getAndSet(0)
            if (dx != 0 || dy != 0) {
                sendOrdered(JSONObject().put("type", "move").put("dx", dx).put("dy", dy))
            }
        }, 16, 16, TimeUnit.MILLISECONDS)
    }

    private fun stopLoops() {
        heartbeatFuture?.cancel(false)
        heartbeatFuture = null
        moveFlushFuture?.cancel(false)
        moveFlushFuture = null
    }

    private fun sendOrdered(obj: JSONObject): Boolean {
        val activeWs = ws ?: return false
        if (!authenticated) return false
        obj.put("seq", seqGen.incrementAndGet())
        return activeWs.send(obj.toString())
    }

    private fun flushPendingMovesNow() {
        val dx = pendingDx.getAndSet(0)
        val dy = pendingDy.getAndSet(0)
        if (dx != 0 || dy != 0) {
            sendOrdered(JSONObject().put("type", "move").put("dx", dx).put("dy", dy))
        }
    }

    fun queueMove(dx: Int, dy: Int) {
        if (!isConnected) return
        pendingDx.addAndGet(dx)
        pendingDy.addAndGet(dy)
    }

    fun sendButton(button: String, down: Boolean) {
        if (!isConnected) return
        // Always flush queued move BEFORE button transition so ordering is preserved.
        flushPendingMovesNow()
        sendOrdered(
            JSONObject()
                .put("type", "btn")
                .put("button", button)
                .put("action", if (down) "down" else "up")
        )
    }

    fun sendScroll(delta: Int) {
        if (!isConnected || delta == 0) return
        sendOrdered(JSONObject().put("type", "scroll").put("delta", delta))
    }

    fun sendReleaseAll() {
        pendingDx.set(0)
        pendingDy.set(0)
        if (!isConnected) return
        sendOrdered(JSONObject().put("type", "release_all"))
    }

    fun sendDraftBegin() {
        if (!isConnected) return
        sendOrdered(JSONObject().put("type", "draft_begin"))
    }

    fun sendDraftCancel() {
        if (!isConnected) return
        sendOrdered(JSONObject().put("type", "draft_cancel"))
    }

    fun sendTextSubmit(requestId: String, text: String, mode: SubmitMode): Boolean {
        if (!isConnected) return false
        return sendOrdered(
            JSONObject()
                .put("type", "text_submit")
                .put("requestId", requestId)
                .put("text", text)
                .put("submitMode", mode.wireValue)
        )
    }

    private fun cleanupSocketState() {
        authenticated = false
        stopLoops()
        ws = null
        pendingDx.set(0)
        pendingDy.set(0)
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
}
