package com.airremote.sensor

import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.truncate

data class GyroConfig(
    val sensitivity: Float = 1.2f,
    val dragDamping: Float = 0.55f,
    val deadzoneDegPerSec: Float = 1.6f,
    val invertX: Boolean = false,
    val invertY: Boolean = false,
    val useGravityProjection: Boolean = true,
)

data class MoveDelta(val dx: Int, val dy: Int)

data class Telemetry(
    val gxDeg: Float = 0f,
    val gyDeg: Float = 0f,
    val gzDeg: Float = 0f,
    val biasXDeg: Float = 0f,
    val biasYDeg: Float = 0f,
    val biasZDeg: Float = 0f,
    val hasGravity: Boolean = false,
)

/**
 * Pure Kotlin air-mouse kinematics engine.
 * Projects 3-axis gyroscope angular velocity (rad/s) onto the world gravity vertical axis
 * so tilted hand grips still produce horizontal/vertical cursor movement without diagonal drift.
 */
class GyroAirMouse(
    @Volatile var config: GyroConfig = GyroConfig(),
) {
    companion object {
        private const val RAD_TO_DEG = 57.2957795f
        private const val BASE_PX_PER_DEG = 14.0f
        private const val MAX_DT_SECONDS = 0.08f
        private const val CALIBRATION_WINDOW_NS = 500_000_000L
    }

    private var biasX = 0f
    private var biasY = 0f
    private var biasZ = 0f

    private var gravX = 0f
    private var gravY = 0f
    private var gravZ = 9.81f
    private var hasGravity = false

    private var lastTimestampNs: Long? = null
    private var remX = 0f
    private var remY = 0f

    private var calibrating = false
    private var calibrationStartNs = 0L
    private var calSumX = 0.0
    private var calSumY = 0.0
    private var calSumZ = 0.0
    private var calCount = 0
    private var onCalibrationComplete: (() -> Unit)? = null

    @Volatile
    var latestTelemetry: Telemetry = Telemetry()
        private set

    val isCalibrating: Boolean
        get() = calibrating

    fun updateGravity(gx: Float, gy: Float, gz: Float) {
        val norm = sqrt(gx * gx + gy * gy + gz * gz)
        if (norm > 1.0f) {
            gravX = gx / norm
            gravY = gy / norm
            gravZ = gz / norm
            hasGravity = true
        }
    }

    fun startCalibration(onComplete: (() -> Unit)? = null) {
        calibrating = true
        calibrationStartNs = 0L
        calSumX = 0.0
        calSumY = 0.0
        calSumZ = 0.0
        calCount = 0
        onCalibrationComplete = onComplete
        resetMotionState()
    }

    fun resetMotionState() {
        lastTimestampNs = null
        remX = 0f
        remY = 0f
    }

    /**
     * Feed one gyroscope sample (rad/s, monotonic timestampNs).
     * Returns integer pixel delta (may be 0,0) while preserving sub-pixel remainder.
     */
    fun onGyroSample(
        gxRad: Float,
        gyRad: Float,
        gzRad: Float,
        timestampNs: Long,
        enabled: Boolean,
        paused: Boolean,
        isDragging: Boolean,
    ): MoveDelta {
        latestTelemetry = Telemetry(
            gxDeg = gxRad * RAD_TO_DEG,
            gyDeg = gyRad * RAD_TO_DEG,
            gzDeg = gzRad * RAD_TO_DEG,
            biasXDeg = biasX * RAD_TO_DEG,
            biasYDeg = biasY * RAD_TO_DEG,
            biasZDeg = biasZ * RAD_TO_DEG,
            hasGravity = hasGravity,
        )

        if (calibrating) {
            if (calibrationStartNs == 0L) {
                calibrationStartNs = timestampNs
            }
            calSumX += gxRad
            calSumY += gyRad
            calSumZ += gzRad
            calCount += 1
            if (timestampNs - calibrationStartNs >= CALIBRATION_WINDOW_NS && calCount >= 5) {
                biasX = (calSumX / calCount).toFloat()
                biasY = (calSumY / calCount).toFloat()
                biasZ = (calSumZ / calCount).toFloat()
                calibrating = false
                resetMotionState()
                val cb = onCalibrationComplete
                onCalibrationComplete = null
                cb?.invoke()
            }
            return MoveDelta(0, 0)
        }

        if (!enabled || paused) {
            resetMotionState()
            return MoveDelta(0, 0)
        }

        val prevTs = lastTimestampNs
        lastTimestampNs = timestampNs
        if (prevTs == null) {
            return MoveDelta(0, 0)
        }

        val dt = min((timestampNs - prevTs) / 1_000_000_000f, MAX_DT_SECONDS)
        if (dt <= 0f) {
            return MoveDelta(0, 0)
        }

        val wx = gxRad - biasX
        val wy = gyRad - biasY
        val wz = gzRad - biasZ

        val cfg = config
        var yawRightDeg: Float
        var pitchDownDeg: Float

        if (cfg.useGravityProjection && hasGravity) {
            // World-up gravity unit vector: rotating clockwise (turning wrist right) is negative dot product.
            val yawRad = -(wx * gravX + wy * gravY + wz * gravZ)

            // Project device local +X axis onto horizontal plane orthogonal to gravity.
            val hx = 1f - gravX * gravX
            val hy = -gravX * gravY
            val hz = -gravX * gravZ
            val hNorm = sqrt(hx * hx + hy * hy + hz * hz)
            val pitchRad = if (hNorm > 0.25f) {
                -((wx * hx + wy * hy + wz * hz) / hNorm)
            } else {
                -wx
            }

            yawRightDeg = yawRad * RAD_TO_DEG
            pitchDownDeg = pitchRad * RAD_TO_DEG
        } else {
            // Fallback raw portrait axes: -Z (yaw flat) or -Y (yaw upright), combined simply via -Z
            yawRightDeg = -wz * RAD_TO_DEG
            pitchDownDeg = -wx * RAD_TO_DEG
        }

        if (cfg.invertX) yawRightDeg = -yawRightDeg
        if (cfg.invertY) pitchDownDeg = -pitchDownDeg

        val speed = hypot(yawRightDeg.toDouble(), pitchDownDeg.toDouble()).toFloat()
        if (speed < cfg.deadzoneDegPerSec) {
            return MoveDelta(0, 0)
        }

        val effectiveMag = speed - cfg.deadzoneDegPerSec
        val nonLinearBoost = 1f + min(effectiveMag / 70f, 1.4f)
        val scale = nonLinearBoost * (effectiveMag / speed)
        val dragFactor = if (isDragging) cfg.dragDamping else 1.0f
        val pxPerDeg = BASE_PX_PER_DEG * cfg.sensitivity * dragFactor

        val rawDx = yawRightDeg * scale * dt * pxPerDeg + remX
        val rawDy = pitchDownDeg * scale * dt * pxPerDeg + remY

        val intDx = truncate(rawDx).toInt()
        val intDy = truncate(rawDy).toInt()
        remX = rawDx - intDx
        remY = rawDy - intDy

        return MoveDelta(intDx, intDy)
    }
}
