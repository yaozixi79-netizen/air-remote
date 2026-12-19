package com.airremote.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import com.airremote.model.AirMousePrefs
import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.truncate

data class DeltaPx(val dx: Int, val dy: Int)

/**
 * Pure-Kotlin gravity-compensated gyroscope air-mouse math processor.
 * Decoupled from Android SensorManager so all edge cases are covered by JVM unit tests.
 */
class GyroMathProcessor {
    private var biasX = 0f
    private var biasY = 0f
    private var biasZ = 0f

    private var hasGravity = false
    private var gx = 0f
    private var gy = 0f
    private var gz = 9.81f

    private var calibrating = false
    private var calCount = 0
    private var calSumX = 0.0
    private var calSumY = 0.0
    private var calSumZ = 0.0

    private var lastTimestampNs: Long = 0L
    private var remX = 0f
    private var remY = 0f

    var paused: Boolean = false
        set(value) {
            field = value
            resetMotionState()
        }

    fun startCalibration() {
        calibrating = true
        calCount = 0
        calSumX = 0.0
        calSumY = 0.0
        calSumZ = 0.0
        resetMotionState()
    }

    fun finishCalibration(): Boolean {
        calibrating = false
        if (calCount <= 0) return false
        biasX = (calSumX / calCount).toFloat()
        biasY = (calSumY / calCount).toFloat()
        biasZ = (calSumZ / calCount).toFloat()
        resetMotionState()
        return true
    }

    fun resetMotionState() {
        lastTimestampNs = 0L
        remX = 0f
        remY = 0f
    }

    fun updateGravity(x: Float, y: Float, z: Float) {
        val norm = sqrt(x * x + y * y + z * z)
        if (norm > 1.0f) {
            gx = x / norm
            gy = y / norm
            gz = z / norm
            hasGravity = true
        }
    }

    /**
     * Feed a raw gyroscope sample (rad/s) and return integer pixel delta to emit.
     */
    fun onGyroSample(
        wxRaw: Float,
        wyRaw: Float,
        wzRaw: Float,
        timestampNs: Long,
        prefs: AirMousePrefs,
        isDragging: Boolean,
    ): DeltaPx {
        if (calibrating) {
            calSumX += wxRaw
            calSumY += wyRaw
            calSumZ += wzRaw
            calCount += 1
            return DeltaPx(0, 0)
        }

        if (!prefs.gyroEnabled || paused) {
            lastTimestampNs = 0L
            return DeltaPx(0, 0)
        }

        if (lastTimestampNs == 0L) {
            lastTimestampNs = timestampNs
            return DeltaPx(0, 0)
        }

        val dtSec = ((timestampNs - lastTimestampNs) / 1_000_000_000.0f).coerceIn(0f, 0.08f)
        lastTimestampNs = timestampNs
        if (dtSec <= 0f) return DeltaPx(0, 0)

        val wx = wxRaw - biasX
        val wy = wyRaw - biasY
        val wz = wzRaw - biasZ

        // Gravity-projected horizontal yaw keeps wrist left/right aligned even when phone is tilted.
        val yawRightRad = if (hasGravity) {
            -(wx * gx + wy * gy + wz * gz)
        } else {
            // Fallback for phones without TYPE_GRAVITY: assume ~45 deg portrait tilt
            -(wz * 0.7071f + wy * 0.7071f)
        }
        val pitchDownRad = -wx

        val radToDeg = (180.0 / PI).toFloat()
        var vxDeg = yawRightRad * radToDeg
        var vyDeg = pitchDownRad * radToDeg

        if (prefs.invertX) vxDeg = -vxDeg
        if (prefs.invertY) vyDeg = -vyDeg

        val speedDeg = hypot(vxDeg, vyDeg)
        if (speedDeg < prefs.deadzoneDegPerSec) {
            return DeltaPx(0, 0)
        }

        val effective = speedDeg - prefs.deadzoneDegPerSec
        val accelCurve = (1f + min(effective / 75f, 1.45f)) * (effective / speedDeg)
        val dragFactor = if (isDragging) prefs.dragDamping else 1.0f
        val pxPerDeg = 14.5f * prefs.sensitivity * dragFactor

        val totalX = remX + vxDeg * accelCurve * dtSec * pxPerDeg
        val totalY = remY + vyDeg * accelCurve * dtSec * pxPerDeg

        val ix = truncate(totalX).toInt()
        val iy = truncate(totalY).toInt()
        remX = totalX - ix
        remY = totalY - iy
        return DeltaPx(ix, iy)
    }
}

/**
 * Android SensorManager bridge supporting all Android devices (gracefully degrades if no gyro).
 */
class AndroidGyroController(
    context: Context,
    private val prefsProvider: () -> AirMousePrefs,
    private val isDraggingProvider: () -> Boolean,
    private val onMoveDelta: (Int, Int) -> Unit,
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyroSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val gravitySensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
        ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    val processor = GyroMathProcessor()
    val hasGyroscope: Boolean
        get() = gyroSensor != null

    private var listening = false

    fun start() {
        if (listening || gyroSensor == null) return
        listening = true
        processor.resetMotionState()
        sensorManager.registerListener(this, gyroSensor, SensorManager.SENSOR_DELAY_GAME)
        gravitySensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    fun stop() {
        if (!listening) return
        listening = false
        sensorManager.unregisterListener(this)
        processor.resetMotionState()
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_GRAVITY, Sensor.TYPE_ACCELEROMETER -> {
                processor.updateGravity(event.values[0], event.values[1], event.values[2])
            }
            Sensor.TYPE_GYROSCOPE -> {
                val delta = processor.onGyroSample(
                    wxRaw = event.values[0],
                    wyRaw = event.values[1],
                    wzRaw = event.values[2],
                    timestampNs = event.timestamp,
                    prefs = prefsProvider(),
                    isDragging = isDraggingProvider(),
                )
                if (delta.dx != 0 || delta.dy != 0) {
                    onMoveDelta(delta.dx, delta.dy)
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
