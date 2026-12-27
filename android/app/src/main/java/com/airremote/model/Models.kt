package com.airremote.model

object ProtocolConstants {
    const val PROTOCOL_VERSION = 3
}

data class DiscoveredHost(
    val hostId: String,
    val name: String,
    val ips: List<String>,
    val wsPort: Int,
    val protocolVersion: Int = 0,
    val tls: Boolean = false,
    val serverVersion: String = "",
    val lastSeenMs: Long = System.currentTimeMillis(),
) {
    val primaryIp: String
        get() = ips.firstOrNull() ?: ""

    val isCompatibleProtocol: Boolean
        get() = protocolVersion == ProtocolConstants.PROTOCOL_VERSION && tls
}

data class SavedHost(
    val hostId: String,
    val name: String,
    val lastIp: String,
    val wsPort: Int,
    val token: String,
    val certPem: String,
    val certFingerprint: String,
    val protocolVersion: Int = ProtocolConstants.PROTOCOL_VERSION,
)

data class AirMousePrefs(
    val sensitivity: Float = 1.25f,
    val dragDamping: Float = 0.55f,
    val deadzoneDegPerSec: Float = 1.8f,
    val touchSensitivity: Float = 1.65f,
    val invertX: Boolean = false,
    val invertY: Boolean = false,
    val gyroEnabled: Boolean = true,
)

data class DraftTarget(
    val targetId: String,
    val beginId: String,
    val sessionId: String,
    val hwnd: Long,
    val title: String,
    val processName: String,
    val display: String,
    val isPassword: Boolean,
    val valid: Boolean,
)

enum class SubmitMode(val wireValue: String) {
    ENTER("enter"),
    CTRL_ENTER("ctrl_enter"),
    PASTE_ONLY("paste_only"),
}
