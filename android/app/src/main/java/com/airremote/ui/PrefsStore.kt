package com.airremote.ui

import android.content.Context
import android.os.Build
import com.airremote.input.VolumeUpAction
import com.airremote.net.Protocol
import com.airremote.sensor.GyroConfig

data class AppPrefs(
    val hostIp: String = "",
    val hostPort: Int = Protocol.DEFAULT_WS_PORT,
    val deviceName: String = defaultDeviceName(),
    val token: String = "",
    val sensitivity: Float = 1.2f,
    val dragDamping: Float = 0.55f,
    val deadzoneDegPerSec: Float = 1.6f,
    val touchSensitivity: Float = 1.6f,
    val invertX: Boolean = false,
    val invertY: Boolean = false,
    val useGravityProjection: Boolean = true,
    val volumeUpAction: VolumeUpAction = VolumeUpAction.RIGHT_CLICK,
    val submitMode: String = "enter",
) {
    fun toGyroConfig(): GyroConfig = GyroConfig(
        sensitivity = sensitivity,
        dragDamping = dragDamping,
        deadzoneDegPerSec = deadzoneDegPerSec,
        invertX = invertX,
        invertY = invertY,
        useGravityProjection = useGravityProjection,
    )

    companion object {
        fun defaultDeviceName(): String {
            val model = Build.MODEL?.trim().orEmpty()
            return if (model.isNotEmpty()) "Huawei $model" else "Huawei P50 Pro"
        }
    }
}

class PrefsStore(context: Context) {
    private val sp = context.getSharedPreferences("air_remote_prefs", Context.MODE_PRIVATE)

    fun load(): AppPrefs {
        val volModeName = sp.getString("volumeUpAction", VolumeUpAction.RIGHT_CLICK.name)
        val volMode = runCatching { VolumeUpAction.valueOf(volModeName ?: "") }
            .getOrDefault(VolumeUpAction.RIGHT_CLICK)
        return AppPrefs(
            hostIp = sp.getString("hostIp", "") ?: "",
            hostPort = sp.getInt("hostPort", Protocol.DEFAULT_WS_PORT),
            deviceName = sp.getString("deviceName", AppPrefs.defaultDeviceName()) ?: AppPrefs.defaultDeviceName(),
            token = sp.getString("token", "") ?: "",
            sensitivity = sp.getFloat("sensitivity", 1.2f),
            dragDamping = sp.getFloat("dragDamping", 0.55f),
            deadzoneDegPerSec = sp.getFloat("deadzoneDegPerSec", 1.6f),
            touchSensitivity = sp.getFloat("touchSensitivity", 1.6f),
            invertX = sp.getBoolean("invertX", false),
            invertY = sp.getBoolean("invertY", false),
            useGravityProjection = sp.getBoolean("useGravityProjection", true),
            volumeUpAction = volMode,
            submitMode = sp.getString("submitMode", "enter") ?: "enter",
        )
    }

    fun save(p: AppPrefs) {
        sp.edit()
            .putString("hostIp", p.hostIp)
            .putInt("hostPort", p.hostPort)
            .putString("deviceName", p.deviceName)
            .putString("token", p.token)
            .putFloat("sensitivity", p.sensitivity)
            .putFloat("dragDamping", p.dragDamping)
            .putFloat("deadzoneDegPerSec", p.deadzoneDegPerSec)
            .putFloat("touchSensitivity", p.touchSensitivity)
            .putBoolean("invertX", p.invertX)
            .putBoolean("invertY", p.invertY)
            .putBoolean("useGravityProjection", p.useGravityProjection)
            .putString("volumeUpAction", p.volumeUpAction.name)
            .putString("submitMode", p.submitMode)
            .apply()
    }
}
