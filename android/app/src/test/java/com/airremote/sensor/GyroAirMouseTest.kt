package com.airremote.sensor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

class GyroAirMouseTest {

    @Test
    fun stationaryCalibrationRemovesBiasAndPreventsDrift() {
        val mouse = GyroAirMouse(
            GyroConfig(
                sensitivity = 1.2f,
                deadzoneDegPerSec = 0.5f,
                useGravityProjection = true,
            ),
        )
        mouse.updateGravity(0f, 0f, 9.81f)

        var done = false
        mouse.startCalibration { done = true }

        // Feed 0.6s of constant sensor bias (~3 deg/s = 0.052 rad/s)
        var ts = 1_000_000_000L
        repeat(60) {
            val delta = mouse.onGyroSample(
                gxRad = 0.05f,
                gyRad = -0.04f,
                gzRad = 0.06f,
                timestampNs = ts,
                enabled = true,
                paused = false,
                isDragging = false,
            )
            assertEquals(0, delta.dx)
            assertEquals(0, delta.dy)
            ts += 10_000_000L // 10ms
        }
        assertTrue("Calibration should complete after 0.5s", done)

        // Subsequent stationary samples with same bias should produce zero cursor drift
        var totalX = 0
        var totalY = 0
        repeat(100) {
            val d = mouse.onGyroSample(
                gxRad = 0.05f,
                gyRad = -0.04f,
                gzRad = 0.06f,
                timestampNs = ts,
                enabled = true,
                paused = false,
                isDragging = false,
            )
            totalX += d.dx
            totalY += d.dy
            ts += 10_000_000L
        }
        assertEquals(0, totalX)
        assertEquals(0, totalY)
    }

    @Test
    fun gravityProjectionKeepsTiltedYawHorizontal() {
        val mouse = GyroAirMouse(
            GyroConfig(
                sensitivity = 1.0f,
                deadzoneDegPerSec = 0.0f,
                useGravityProjection = true,
            ),
        )
        // Phone tilted 45 degrees towards user in portrait: gravity along (0, +0.707, +0.707)
        val invSqrt2 = (1.0 / sqrt(2.0)).toFloat()
        mouse.updateGravity(0f, 9.81f * invSqrt2, 9.81f * invSqrt2)

        // Pure world-vertical right turn (negative rotation around gHat)
        val omega = 0.6f // rad/s
        val gx = 0f
        val gy = -omega * invSqrt2
        val gz = -omega * invSqrt2

        var ts = 1_000_000_000L
        // Prime first timestamp
        mouse.onGyroSample(gx, gy, gz, ts, enabled = true, paused = false, isDragging = false)
        ts += 20_000_000L

        var sumX = 0
        var sumY = 0
        repeat(20) {
            val d = mouse.onGyroSample(gx, gy, gz, ts, enabled = true, paused = false, isDragging = false)
            sumX += d.dx
            sumY += d.dy
            ts += 20_000_000L
        }
        assertTrue("Expected positive rightward dx, got $sumX", sumX > 50)
        assertEquals("Expected zero vertical drift on pure world-yaw", 0, sumY)
    }

    @Test
    fun dragDampingReducesSpeedAndPauseResetsRemainder() {
        val cfg = GyroConfig(
            sensitivity = 1.0f,
            dragDamping = 0.5f,
            deadzoneDegPerSec = 0.0f,
            useGravityProjection = true,
        )
        val normalMouse = GyroAirMouse(cfg).apply { updateGravity(0f, 0f, 9.81f) }
        val dragMouse = GyroAirMouse(cfg).apply { updateGravity(0f, 0f, 9.81f) }

        var ts = 1_000_000_000L
        normalMouse.onGyroSample(0f, 0f, -0.5f, ts, true, false, false)
        dragMouse.onGyroSample(0f, 0f, -0.5f, ts, true, false, true)
        ts += 20_000_000L

        var normalSum = 0
        var dragSum = 0
        repeat(25) {
            normalSum += normalMouse.onGyroSample(0f, 0f, -0.5f, ts, true, false, false).dx
            dragSum += dragMouse.onGyroSample(0f, 0f, -0.5f, ts, true, false, true).dx
            ts += 20_000_000L
        }
        assertTrue("Normal sum should be significant: $normalSum", normalSum > 100)
        val ratio = dragSum.toFloat() / normalSum.toFloat()
        assertTrue("Drag damping ratio should be ~0.5, got $ratio", abs(ratio - 0.5f) < 0.08f)

        // Pause and wait 5 seconds, then resume: first sample after resume must emit 0 (no jump)
        normalMouse.onGyroSample(0f, 0f, -1.0f, ts, enabled = true, paused = true, isDragging = false)
        ts += 5_000_000_000L
        val afterResume = normalMouse.onGyroSample(0f, 0f, -1.0f, ts, enabled = true, paused = false, isDragging = false)
        assertEquals(0, afterResume.dx)
        assertEquals(0, afterResume.dy)
    }
}
