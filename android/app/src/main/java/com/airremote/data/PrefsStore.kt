package com.airremote.data

import android.content.Context
import android.os.Build
import com.airremote.model.AirMousePrefs
import com.airremote.model.SavedHost

class PrefsStore(context: Context) {
    private val sp = context.getSharedPreferences("air_remote_prefs", Context.MODE_PRIVATE)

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

    fun loadSavedHost(): SavedHost? {
        val token = sp.getString(KEY_TOKEN, null) ?: return null
        val ip = sp.getString(KEY_LAST_IP, null) ?: return null
        val hostId = sp.getString(KEY_HOST_ID, "") ?: ""
        val name = sp.getString(KEY_HOST_NAME, ip) ?: ip
        val port = sp.getInt(KEY_WS_PORT, 27183)
        return SavedHost(hostId = hostId, name = name, lastIp = ip, wsPort = port, token = token)
    }

    fun saveHost(host: SavedHost) {
        sp.edit()
            .putString(KEY_HOST_ID, host.hostId)
            .putString(KEY_HOST_NAME, host.name)
            .putString(KEY_LAST_IP, host.lastIp)
            .putInt(KEY_WS_PORT, host.wsPort)
            .putString(KEY_TOKEN, host.token)
            .apply()
    }

    fun clearSavedHost() {
        sp.edit()
            .remove(KEY_HOST_ID)
            .remove(KEY_HOST_NAME)
            .remove(KEY_LAST_IP)
            .remove(KEY_WS_PORT)
            .remove(KEY_TOKEN)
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

    companion object {
        private const val KEY_HOST_ID = "host_id"
        private const val KEY_HOST_NAME = "host_name"
        private const val KEY_LAST_IP = "last_ip"
        private const val KEY_WS_PORT = "ws_port"
        private const val KEY_TOKEN = "token"
        private const val KEY_GITHUB_TOKEN = "github_token"

        private const val KEY_SENS = "sens"
        private const val KEY_DAMPING = "damping"
        private const val KEY_DEADZONE = "deadzone"
        private const val KEY_TOUCH_SENS = "touch_sens"
        private const val KEY_INVERT_X = "invert_x"
        private const val KEY_INVERT_Y = "invert_y"
        private const val KEY_GYRO_ENABLED = "gyro_enabled"
    }
}
