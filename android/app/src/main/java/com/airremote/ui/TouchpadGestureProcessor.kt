package com.airremote.ui

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.truncate

/**
 * Pure-Kotlin touchpad gesture processor tracking cumulative travel distance, max displacement
 * from anchor, scroll emission, and touch slop so slow multi-step moves, return-to-origin paths,
 * and two-finger scrolls never emit spurious clicks while preserving crisp single/two-finger taps.
 */
class TouchpadGestureProcessor(
    touchSlopPx: Float,
    private val tapTimeoutMs: Long = 230L,
    var sensitivityProvider: () -> Float = { 1.65f },
    var onMove: (Int, Int) -> Unit = { _, _ -> },
    var onScroll: (Int) -> Unit = {},
    var onLeftTap: () -> Unit = {},
    var onRightTap: () -> Unit = {},
) {
    val effectiveTapSlopPx: Float = minOf(touchSlopPx.coerceAtLeast(MIN_TAP_SLOP_PX), MAX_TAP_SLOP_PX)

    private var anchorX = 0f
    private var anchorY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var remX = 0f
    private var remY = 0f
    private var scrollRem = 0f
    private var downTimeMs = 0L
    private var totalTravelPx = 0f
    private var maxDistanceFromAnchorPx = 0f
    private var moved = false
    private var scrolled = false
    private var maxPointers = 0
    private var active = false

    fun onDown(x: Float, y: Float, eventTimeMs: Long) {
        active = true
        anchorX = x
        anchorY = y
        lastX = x
        lastY = y
        remX = 0f
        remY = 0f
        scrollRem = 0f
        downTimeMs = eventTimeMs
        totalTravelPx = 0f
        maxDistanceFromAnchorPx = 0f
        moved = false
        scrolled = false
        maxPointers = 1
    }

    fun onPointerDown(avgX: Float, avgY: Float, pointerCount: Int) {
        if (!active) return
        maxPointers = maxOf(maxPointers, pointerCount)
        anchorX = avgX
        anchorY = avgY
        lastX = avgX
        lastY = avgY
    }

    fun onMove(avgX: Float, avgY: Float, pointerCount: Int) {
        if (!active) return
        val dx = avgX - lastX
        val dy = avgY - lastY
        lastX = avgX
        lastY = avgY

        val stepDist = hypot(dx, dy)
        totalTravelPx += stepDist
        val distFromAnchor = hypot(avgX - anchorX, avgY - anchorY)
        if (distFromAnchor > maxDistanceFromAnchorPx) {
            maxDistanceFromAnchorPx = distFromAnchor
        }

        if (totalTravelPx > effectiveTapSlopPx || maxDistanceFromAnchorPx > effectiveTapSlopPx) {
            moved = true
        }

        if (pointerCount == 1 && !scrolled) {
            val scale = sensitivityProvider()
            val tx = remX + dx * scale
            val ty = remY + dy * scale
            val ix = truncate(tx).toInt()
            val iy = truncate(ty).toInt()
            remX = tx - ix
            remY = ty - iy
            if (ix != 0 || iy != 0) onMove(ix, iy)
        } else if (pointerCount >= 2) {
            scrollRem += dy * 4.5f
            val step = truncate(scrollRem).toInt()
            if (abs(step) >= 24) {
                scrollRem -= step
                scrolled = true
                moved = true
                onScroll(step)
            }
        }
    }

    fun onPointerUp(remainingX: Float, remainingY: Float) {
        if (!active) return
        anchorX = remainingX
        anchorY = remainingY
        lastX = remainingX
        lastY = remainingY
    }

    fun onUp(eventTimeMs: Long) {
        if (!active) return
        val elapsed = eventTimeMs - downTimeMs
        if (!moved && !scrolled && elapsed in 0 until tapTimeoutMs) {
            if (maxPointers == 1) onLeftTap()
            else if (maxPointers >= 2) onRightTap()
        }
        reset()
    }

    fun onCancel() {
        reset()
    }

    private fun reset() {
        active = false
        remX = 0f
        remY = 0f
        scrollRem = 0f
        totalTravelPx = 0f
        maxDistanceFromAnchorPx = 0f
        moved = false
        scrolled = false
        maxPointers = 0
    }

    companion object {
        private const val MIN_TAP_SLOP_PX = 4f
        private const val MAX_TAP_SLOP_PX = 12f
    }
}
