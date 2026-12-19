package com.airremote.net

import com.airremote.input.ButtonCommand
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.InetAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.SocketFactory

private class TcpNoDelaySocketFactory : SocketFactory() {
    private val delegate = getDefault()

    private fun configure(socket: Socket): Socket = socket.apply {
        runCatching { tcpNoDelay = true }
    }

    override fun createSocket(): Socket = configure(delegate.createSocket())

    override fun createSocket(host: String?, port: Int): Socket =
        configure(delegate.createSocket(host, port))

    override fun createSocket(
        host: String?,
        port: Int,
        localHost: InetAddress?,
        localPort: Int,
    ): Socket = configure(delegate.createSocket(host, port, localHost, localPort))

    override fun createSocket(host: InetAddress?, port: Int): Socket =
        configure(delegate.createSocket(host, port))

    override fun createSocket(
        address: InetAddress?,
        port: Int,
        localAddress: InetAddress?,
        localPort: Int,
    ): Socket = configure(delegate.createSocket(address, port, localAddress, localPort))
}

interface RemoteClientListener {
    fun onConnecting(host: String, port: Int)
    fun onAuthenticated(event: ServerEvent.AuthOk)
    fun onAuthError(event: ServerEvent.AuthError)
    fun onHostPausedChanged(paused: Boolean)
    fun onDraftTarget(event: ServerEvent.DraftTarget)
    fun onTextResult(event: ServerEvent.TextResult)
    fun onServerError(event: ServerEvent.Error)
    fun onDisconnected(hadUnconfirmedSubmit: Boolean, reason: String)
}

/**
 * Low-latency WebSocket client with TCP_NODELAY, 250ms heartbeat, 60Hz coalesced relative move loop,
 * auto-reconnect with persisted token, and strict no-auto-resend protection for text submissions.
 */
class RemoteClient(
    private val listener: RemoteClientListener,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val okHttp = OkHttpClient.Builder()
        .socketFactory(TcpNoDelaySocketFactory())
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var authenticated = false

    @Volatile
    var hostPaused: Boolean = false
        private set

    @Volatile
    var inflightRequestId: String? = null
        private set

    @Volatile
    private var lastHost: String = ""

    @Volatile
    private var lastPort: Int = Protocol.DEFAULT_WS_PORT

    @Volatile
    private var savedToken: String? = null

    private val manualDisconnect = AtomicBoolean(false)
    private val seq = AtomicLong(0L)
    private val pendingDx = AtomicInteger(0)
    private val pendingDy = AtomicInteger(0)

    private var heartbeatJob: Job? = null
    private var flushJob: Job? = null
    private var reconnectJob: Job? = null

    val isConnectedAndAuth: Boolean
        get() = authenticated && webSocket != null

    fun connectWithPin(host: String, port: Int, pin: String, deviceName: String) {
        manualDisconnect.set(false)
        reconnectJob?.cancel()
        lastHost = host.trim()
        lastPort = port
        openSocket(lastHost, lastPort, firstFrame = Protocol.encodePair(pin, deviceName))
    }

    fun connectWithToken(host: String, port: Int, token: String) {
        manualDisconnect.set(false)
        reconnectJob?.cancel()
        lastHost = host.trim()
        lastPort = port
        savedToken = token
        openSocket(lastHost, lastPort, firstFrame = Protocol.encodeAuth(token))
    }

    fun disconnect(clearReconnect: Boolean = true) {
        if (clearReconnect) {
            manualDisconnect.set(true)
            reconnectJob?.cancel()
        }
        stopLoops()
        authenticated = false
        pendingDx.set(0)
        pendingDy.set(0)
        val ws = webSocket
        webSocket = null
        runCatching { ws?.close(1000, "Client disconnect") }
    }

    fun queueMove(dx: Int, dy: Int) {
        if (!isConnectedAndAuth || hostPaused) return
        if (dx != 0) pendingDx.addAndGet(dx)
        if (dy != 0) pendingDy.addAndGet(dy)
    }

    fun flushPendingMovesNow() {
        val ws = webSocket ?: return
        if (!authenticated || hostPaused) {
            pendingDx.set(0)
            pendingDy.set(0)
            return
        }
        val dx = pendingDx.getAndSet(0).coerceIn(-800, 800)
        val dy = pendingDy.getAndSet(0).coerceIn(-800, 800)
        if (dx != 0 || dy != 0) {
            ws.send(Protocol.encodeMove(seq.incrementAndGet(), dx, dy))
        }
    }

    fun sendButtonCommands(commands: List<ButtonCommand>) {
        if (commands.isEmpty()) return
        val ws = webSocket ?: return
        if (!authenticated) return
        // Flush queued moves first so click/release happens at exact latest cursor position.
        flushPendingMovesNow()
        for (cmd in commands) {
            when (cmd) {
                is ButtonCommand.Button ->
                    ws.send(Protocol.encodeButton(seq.incrementAndGet(), cmd.button, cmd.action))
                ButtonCommand.ReleaseAll ->
                    ws.send(Protocol.encodeReleaseAll(seq.incrementAndGet()))
            }
        }
    }

    fun sendScroll(delta: Int) {
        val ws = webSocket ?: return
        if (!authenticated || hostPaused || delta == 0) return
        ws.send(Protocol.encodeScroll(seq.incrementAndGet(), delta.coerceIn(-1200, 1200)))
    }

    fun sendReleaseAll() {
        val ws = webSocket ?: return
        if (!authenticated) return
        pendingDx.set(0)
        pendingDy.set(0)
        ws.send(Protocol.encodeReleaseAll(seq.incrementAndGet()))
    }

    fun sendDraftBegin() {
        val ws = webSocket ?: return
        if (!authenticated) return
        pendingDx.set(0)
        pendingDy.set(0)
        ws.send(Protocol.encodeDraftBegin(seq.incrementAndGet()))
    }

    fun sendDraftCancel() {
        val ws = webSocket ?: return
        if (!authenticated) return
        ws.send(Protocol.encodeDraftCancel(seq.incrementAndGet()))
    }

    /**
     * Submits finalized draft text once. Returns generated requestId or null if rejected locally.
     */
    fun submitDraftText(text: String, submitMode: String): String? {
        val ws = webSocket ?: return null
        if (!authenticated || inflightRequestId != null || text.isBlank()) return null
        val reqId = "req_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}"
        inflightRequestId = reqId
        val sent = ws.send(Protocol.encodeTextSubmit(seq.incrementAndGet(), reqId, text, submitMode))
        if (!sent) {
            inflightRequestId = null
            return null
        }
        return reqId
    }

    private fun openSocket(host: String, port: Int, firstFrame: String) {
        stopLoops()
        authenticated = false
        pendingDx.set(0)
        pendingDy.set(0)
        val old = webSocket
        webSocket = null
        runCatching { old?.close(1000, "Replacing socket") }

        val url = "ws://$host:$port/ws"
        listener.onConnecting(host, port)

        val request = Request.Builder().url(url).build()
        val socket = okHttp.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(ws: WebSocket, response: Response) {
                    if (webSocket !== ws) return
                    seq.set(0L)
                    ws.send(firstFrame)
                }

                override fun onMessage(ws: WebSocket, text: String) {
                    if (webSocket !== ws) return
                    val ev = Protocol.parseServerEvent(text) ?: return
                    handleEvent(ev)
                }

                override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                    ws.close(1000, null)
                }

                override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                    handleSocketDrop(ws, reason.ifEmpty { "连接已关闭 ($code)" })
                }

                override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                    handleSocketDrop(ws, t.message ?: "网络连接失败")
                }
            },
        )
        webSocket = socket
    }

    private fun handleEvent(ev: ServerEvent) {
        when (ev) {
            is ServerEvent.AuthOk -> {
                if (ev.issuedToken != null) {
                    savedToken = ev.issuedToken
                }
                authenticated = true
                hostPaused = ev.paused
                startLoops()
                listener.onAuthenticated(ev)
            }
            is ServerEvent.AuthError -> {
                authenticated = false
                if (ev.code == "INVALID_TOKEN") {
                    savedToken = null
                }
                manualDisconnect.set(true)
                stopLoops()
                listener.onAuthError(ev)
            }
            is ServerEvent.Pong -> {
                if (hostPaused != ev.paused) {
                    hostPaused = ev.paused
                    listener.onHostPausedChanged(ev.paused)
                }
            }
            is ServerEvent.DraftTarget -> listener.onDraftTarget(ev)
            ServerEvent.DraftCancelled -> Unit
            is ServerEvent.TextResult -> {
                if (inflightRequestId != null && inflightRequestId == ev.requestId) {
                    inflightRequestId = null
                }
                listener.onTextResult(ev)
            }
            is ServerEvent.Error -> {
                if (inflightRequestId != null) {
                    inflightRequestId = null
                }
                listener.onServerError(ev)
            }
        }
    }

    private fun handleSocketDrop(ws: WebSocket, reason: String) {
        if (webSocket !== ws) return
        webSocket = null
        authenticated = false
        stopLoops()
        pendingDx.set(0)
        pendingDy.set(0)

        // Never auto-resend an unconfirmed draft submission after reconnect.
        val hadUnconfirmed = inflightRequestId != null
        inflightRequestId = null

        listener.onDisconnected(hadUnconfirmed, reason)

        val token = savedToken
        if (!manualDisconnect.get() && !token.isNullOrEmpty() && lastHost.isNotEmpty()) {
            reconnectJob?.cancel()
            reconnectJob = scope.launch {
                delay(1500)
                if (!manualDisconnect.get() && webSocket == null) {
                    openSocket(lastHost, lastPort, Protocol.encodeAuth(token))
                }
            }
        }
    }

    private fun startLoops() {
        stopLoops()
        heartbeatJob = scope.launch {
            while (isActive && authenticated) {
                val ws = webSocket ?: break
                ws.send(Protocol.encodePing(seq.incrementAndGet(), System.currentTimeMillis()))
                delay(250)
            }
        }
        flushJob = scope.launch {
            while (isActive && authenticated) {
                flushPendingMovesNow()
                delay(16)
            }
        }
    }

    private fun stopLoops() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        flushJob?.cancel()
        flushJob = null
    }
}
