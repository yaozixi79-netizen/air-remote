package com.airremote.net

import org.json.JSONObject

data class DiscoveredHost(
    val name: String,
    val primaryIp: String,
    val allIps: List<String>,
    val wsPort: Int,
    val httpsPort: Int,
)

sealed class ServerEvent {
    data class AuthOk(
        val sessionId: String,
        val hostName: String,
        val deviceName: String,
        val paused: Boolean,
        val issuedToken: String?,
    ) : ServerEvent()

    data class AuthError(val code: String, val message: String) : ServerEvent()
    data class Pong(val paused: Boolean, val ts: Long) : ServerEvent()
    data class DraftTarget(
        val hwnd: Long,
        val title: String,
        val processName: String,
        val display: String,
        val isPassword: Boolean,
    ) : ServerEvent()

    data object DraftCancelled : ServerEvent()
    data class TextResult(
        val requestId: String,
        val status: String,
        val message: String,
    ) : ServerEvent()

    data class Error(val code: String, val message: String) : ServerEvent()
}

object Protocol {
    const val DEFAULT_UDP_PORT = 27182
    const val DEFAULT_WS_PORT = 27183
    const val DISCOVER_MAGIC = "AIR_REMOTE_DISCOVER"

    fun encodePair(pin: String, deviceName: String): String =
        JSONObject()
            .put("type", "pair")
            .put("pin", pin.trim())
            .put("deviceName", deviceName.trim().ifEmpty { "Huawei P50 Pro" })
            .toString()

    fun encodeAuth(token: String): String =
        JSONObject()
            .put("type", "auth")
            .put("token", token)
            .toString()

    fun encodePing(seq: Long, ts: Long): String =
        JSONObject()
            .put("type", "ping")
            .put("ts", ts)
            .put("seq", seq)
            .toString()

    fun encodeMove(seq: Long, dx: Int, dy: Int): String =
        JSONObject()
            .put("type", "move")
            .put("dx", dx)
            .put("dy", dy)
            .put("seq", seq)
            .toString()

    fun encodeButton(seq: Long, button: String, action: String): String =
        JSONObject()
            .put("type", "btn")
            .put("button", button)
            .put("action", action)
            .put("seq", seq)
            .toString()

    fun encodeScroll(seq: Long, delta: Int): String =
        JSONObject()
            .put("type", "scroll")
            .put("delta", delta)
            .put("seq", seq)
            .toString()

    fun encodeReleaseAll(seq: Long): String =
        JSONObject()
            .put("type", "release_all")
            .put("seq", seq)
            .toString()

    fun encodeDraftBegin(seq: Long): String =
        JSONObject()
            .put("type", "draft_begin")
            .put("seq", seq)
            .toString()

    fun encodeDraftCancel(seq: Long): String =
        JSONObject()
            .put("type", "draft_cancel")
            .put("seq", seq)
            .toString()

    fun encodeTextSubmit(
        seq: Long,
        requestId: String,
        text: String,
        submitMode: String,
    ): String =
        JSONObject()
            .put("type", "text_submit")
            .put("requestId", requestId)
            .put("text", text)
            .put("submitMode", submitMode)
            .put("seq", seq)
            .toString()

    fun parseDiscoveryResponse(rawJson: String, fallbackSenderIp: String): DiscoveredHost? {
        val obj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        if (obj.optString("service") != "air-remote") return null
        val name = obj.optString("name", "Windows PC")
        val wsPort = obj.optInt("wsPort", DEFAULT_WS_PORT)
        val httpsPort = obj.optInt("httpsPort", 27184)
        val ipsArr = obj.optJSONArray("ips")
        val ips = mutableListOf<String>()
        if (ipsArr != null) {
            for (i in 0 until ipsArr.length()) {
                val ip = ipsArr.optString(i).trim()
                if (ip.isNotEmpty() && !ips.contains(ip)) {
                    ips.add(ip)
                }
            }
        }
        val primary = fallbackSenderIp.takeIf { it.isNotBlank() && it != "0.0.0.0" }
            ?: ips.firstOrNull()
            ?: return null
        if (!ips.contains(primary)) {
            ips.add(0, primary)
        }
        return DiscoveredHost(
            name = name,
            primaryIp = primary,
            allIps = ips,
            wsPort = wsPort,
            httpsPort = httpsPort,
        )
    }

    fun parseServerEvent(rawJson: String): ServerEvent? {
        val obj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        return when (obj.optString("type")) {
            "auth_ok" -> ServerEvent.AuthOk(
                sessionId = obj.optString("sessionId"),
                hostName = obj.optString("hostName", "Windows PC"),
                deviceName = obj.optString("deviceName", "Huawei P50 Pro"),
                paused = obj.optBoolean("paused", false),
                issuedToken = if (obj.isNull("token")) null else obj.optString("token").takeIf { it.isNotEmpty() },
            )
            "auth_error" -> ServerEvent.AuthError(
                code = obj.optString("code", "AUTH_ERROR"),
                message = obj.optString("message", "配对或认证失败。"),
            )
            "pong" -> ServerEvent.Pong(
                paused = obj.optBoolean("paused", false),
                ts = obj.optLong("ts", 0L),
            )
            "draft_target" -> ServerEvent.DraftTarget(
                hwnd = obj.optLong("hwnd", 0L),
                title = obj.optString("title", ""),
                processName = obj.optString("processName", ""),
                display = obj.optString("display", "未知窗口"),
                isPassword = obj.optBoolean("isPassword", false),
            )
            "draft_cancelled" -> ServerEvent.DraftCancelled
            "text_result" -> ServerEvent.TextResult(
                requestId = obj.optString("requestId", ""),
                status = obj.optString("status", "unknown"),
                message = obj.optString("message", ""),
            )
            "error" -> ServerEvent.Error(
                code = obj.optString("code", "ERROR"),
                message = obj.optString("message", "操作被拒绝。"),
            )
            else -> null
        }
    }
}
