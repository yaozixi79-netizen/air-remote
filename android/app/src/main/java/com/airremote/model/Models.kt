package com.airremote.model

object ProtocolConstants {
    const val PROTOCOL_VERSION = 3
}

object HostCapabilities {
    const val HOST_STATE_PUSH = "host_state_push"
    const val HOTKEY = "hotkey"
    const val CLIPBOARD_PULL = "clipboard_pull"
}

enum class HotkeyAction(val wireValue: String, val label: String) {
    TAB("tab", "Tab"),
    SHIFT_TAB("shift_tab", "Shift+Tab"),
    ESC("esc", "Esc"),
    ENTER("enter", "回车"),
    BACKSPACE("backspace", "退格"),
    UNDO("undo", "撤销"),
    COPY("copy", "复制"),
    PASTE("paste", "粘贴"),
    PLAY_PAUSE("play_pause", "播放/暂停"),
    VOL_DOWN("vol_down", "音量-"),
    VOL_UP("vol_up", "音量+");

    companion object {
        // Tab / Shift+Tab / Enter live in the dedicated thumb key row; keep top bar focused on secondary keys.
        val TOP_BAR_ACTIONS: List<HotkeyAction> = listOf(
            ESC,
            BACKSPACE,
            UNDO,
            COPY,
            PASTE,
            PLAY_PAUSE,
            VOL_DOWN,
            VOL_UP,
        )
    }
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
    PASTE_ONLY("paste_only");

    companion object {
        fun fromWireValue(raw: String?): SubmitMode {
            return entries.firstOrNull { it.wireValue == raw } ?: ENTER
        }
    }
}
