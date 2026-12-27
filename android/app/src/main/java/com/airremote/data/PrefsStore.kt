package com.airremote.data

import android.content.Context
import android.os.Build
import com.airremote.model.AirMousePrefs
import com.airremote.model.ProtocolConstants
import com.airremote.model.SavedHost
import com.airremote.model.SubmitMode

class PrefsStore(context: Context) {
    private val sp = context.getSharedPreferences("air_remote_prefs", Context.MODE_PRIVATE)

    @Volatile
    private var legacyClearedNoticePending = false

    fun getDeviceName(): String {
        val brand = Build.BRAND.orEmpty().replaceFirstChar { it.uppercaseChar() }
        val model = Build.MODEL.orEmpty()
        return if (model.startsWith(brand, ignoreCase = true)) {
            model
        } else {
            "$brand $model".trim().ifEmpty { "Android Phone" }
        }
    }

    fun getDeviceModel(): String = Build.MODEL.orEmpty()

    fun consumeLegacyCredentialsClearedNotice(): Boolean {
        val flag = legacyClearedNoticePending
        legacyClearedNoticePending = false
        return flag
    }

    fun loadSavedHost(): SavedHost? {
        val token = sp.getString(KEY_TOKEN, null) ?: return null
        val ip = sp.getString(KEY_LAST_IP, null) ?: return null
        val proto = sp.getInt(KEY_PROTOCOL_VERSION, 0)
        val certPem = sp.getString(KEY_CERT_PEM, null).orEmpty().trim()
        val certFingerprint = sp.getString(KEY_CERT_FINGERPRINT, null).orEmpty().trim()

        // Invalidate pre-v1.1.1 plaintext credentials so the user must re-pair with pinned WSS.
        if (proto != ProtocolConstants.PROTOCOL_VERSION || certPem.isBlank() || certFingerprint.isBlank()) {
            clearSavedHost()
            legacyClearedNoticePending = true
            return null
        }

        val hostId = sp.getString(KEY_HOST_ID, "") ?: ""
        val name = sp.getString(KEY_HOST_NAME, ip) ?: ip
        val port = sp.getInt(KEY_WS_PORT, 27183)
        return SavedHost(
            hostId = hostId,
            name = name,
            lastIp = ip,
            wsPort = port,
            token = token,
            certPem = certPem,
            certFingerprint = certFingerprint,
            protocolVersion = proto,
        )
    }

    fun saveHost(host: SavedHost) {
        sp.edit()
            .putString(KEY_HOST_ID, host.hostId)
            .putString(KEY_HOST_NAME, host.name)
            .putString(KEY_LAST_IP, host.lastIp)
            .putInt(KEY_WS_PORT, host.wsPort)
            .putString(KEY_TOKEN, host.token)
            .putString(KEY_CERT_PEM, host.certPem)
            .putString(KEY_CERT_FINGERPRINT, host.certFingerprint)
            .putInt(KEY_PROTOCOL_VERSION, host.protocolVersion)
            .apply()
    }

    fun clearSavedHost() {
        sp.edit()
            .remove(KEY_HOST_ID)
            .remove(KEY_HOST_NAME)
            .remove(KEY_LAST_IP)
            .remove(KEY_WS_PORT)
            .remove(KEY_TOKEN)
            .remove(KEY_CERT_PEM)
            .remove(KEY_CERT_FINGERPRINT)
            .remove(KEY_PROTOCOL_VERSION)
            .apply()
    }

    fun loadMousePrefs(): AirMousePrefs {
        return AirMousePrefs(
            sensitivity = sp.getFloat(KEY_SENS, 1.25f),
            dragDamping = sp.getFloat(KEY_DAMPING, 0.55f),
            deadzoneDegPerSec = sp.getFloat(KEY_DEADZONE, 1.8f),
            touchSensitivity = sp.getFloat(KEY_TOUCH_SENS, 1.65f),
            invertX = sp.getBoolean(KEY_INVERT_X, false),
            invertY = sp.getBoolean(KEY_INVERT_Y, false),
            gyroEnabled = sp.getBoolean(KEY_GYRO_ENABLED, true),
        )
    }

    fun saveMousePrefs(p: AirMousePrefs) {
        sp.edit()
            .putFloat(KEY_SENS, p.sensitivity)
            .putFloat(KEY_DAMPING, p.dragDamping)
            .putFloat(KEY_DEADZONE, p.deadzoneDegPerSec)
            .putFloat(KEY_TOUCH_SENS, p.touchSensitivity)
            .putBoolean(KEY_INVERT_X, p.invertX)
            .putBoolean(KEY_INVERT_Y, p.invertY)
            .putBoolean(KEY_GYRO_ENABLED, p.gyroEnabled)
            .apply()
    }

    fun getGithubToken(): String = sp.getString(KEY_GITHUB_TOKEN, "") ?: ""

    fun saveGithubToken(token: String) {
        sp.edit().putString(KEY_GITHUB_TOKEN, token.trim()).apply()
    }

    fun loadSubmitMode(): SubmitMode {
        return SubmitMode.fromWireValue(sp.getString(KEY_SUBMIT_MODE, null))
    }

    fun saveSubmitMode(mode: SubmitMode) {
        sp.edit().putString(KEY_SUBMIT_MODE, mode.wireValue).apply()
    }

    companion object {
        private const val KEY_HOST_ID = "host_id"
        private const val KEY_HOST_NAME = "host_name"
        private const val KEY_LAST_IP = "last_ip"
        private const val KEY_WS_PORT = "ws_port"
        private const val KEY_TOKEN = "token"
        private const val KEY_CERT_PEM = "cert_pem"
        private const val KEY_CERT_FINGERPRINT = "cert_fingerprint"
        private const val KEY_PROTOCOL_VERSION = "protocol_version"
        private const val KEY_GITHUB_TOKEN = "github_token"
        private const val KEY_SUBMIT_MODE = "submit_mode"

        private const val KEY_SENS = "sens"
        private const val KEY_DAMPING = "damping"
        private const val KEY_DEADZONE = "deadzone"
        private const val KEY_TOUCH_SENS = "touch_sens"
        private const val KEY_INVERT_X = "invert_x"
        private const val KEY_INVERT_Y = "invert_y"
        private const val KEY_GYRO_ENABLED = "gyro_enabled"
    }
}
