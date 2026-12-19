package com.airremote.ui

import android.content.Context
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.truncate

/**
 * Multi-touch micro-adjustment touchpad:
 * - Single-finger drag: fine relative mouse move
 * - Single-finger quick tap: left click
 * - Two-finger quick tap: right click
 * - Two-finger vertical slide: scroll wheel
 */
class TouchpadView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    var touchSensitivity: Float = 1.6f
    var onMoveDelta: ((dx: Int, dy: Int) -> Unit)? = null
    var onScrollDelta: ((delta: Int) -> Unit)? = null
    var onSingleTap: (() -> Unit)? = null
    var onTwoFingerTap: (() -> Unit)? = null

    private val lastPos = HashMap<Int, Pair<Float, Float>>()
    private var tapStartMs = 0L
    private var tapMoved = false
    private var maxPointers = 0
    private var remX = 0f
    private var remY = 0f
    private var scrollRem = 0f

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                lastPos.clear()
                val pid = event.getPointerId(0)
                lastPos[pid] = event.getX(0) to event.getY(0)
                tapStartMs = SystemClock.uptimeMillis()
                tapMoved = false
                maxPointers = 1
                scrollRem = 0f
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                val idx = event.actionIndex
                val pid = event.getPointerId(idx)
                lastPos[pid] = event.getX(idx) to event.getY(idx)
                maxPointers = maxOf(maxPointers, event.pointerCount)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount == 1) {
                    val pid = event.getPointerId(0)
                    val x = event.getX(0)
                    val y = event.getY(0)
                    val prev = lastPos[pid]
                    lastPos[pid] = x to y
                    if (prev != null) {
                        val dxDp = (x - prev.first) / density
                        val dyDp = (y - prev.second) / density
                        if (hypot(dxDp.toDouble(), dyDp.toDouble()) > 2.2) {
                            tapMoved = true
                        }
                        val totalX = dxDp * touchSensitivity + remX
                        val totalY = dyDp * touchSensitivity + remY
                        val ix = truncate(totalX).toInt()
                        val iy = truncate(totalY).toInt()
                        remX = totalX - ix
                        remY = totalY - iy
                        if (ix != 0 || iy != 0) {
                            onMoveDelta?.invoke(ix, iy)
                        }
                    }
                } else if (event.pointerCount >= 2) {
                    var sumDyDp = 0f
                    var counted = 0
                    for (i in 0 until event.pointerCount) {
                        val pid = event.getPointerId(i)
                        val x = event.getX(i)
                        val y = event.getY(i)
                        val prev = lastPos[pid]
                        lastPos[pid] = x to y
                        if (prev != null) {
                            val dxDp = (x - prev.first) / density
                            val dyDp = (y - prev.second) / density
                            if (hypot(dxDp.toDouble(), dyDp.toDouble()) > 2.2) {
                                tapMoved = true
                            }
                            sumDyDp += dyDp
                            counted += 1
                        }
                    }
                    if (counted > 0) {
                        val avgDy = sumDyDp / counted
                        scrollRem += avgDy * 6.0f
                        val step = truncate(scrollRem).toInt()
                        if (abs(step) >= 24) {
                            scrollRem -= step
                            onScrollDelta?.invoke(step)
                        }
                    }
                }
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val idx = event.actionIndex
                lastPos.remove(event.getPointerId(idx))
                return true
            }
            MotionEvent.ACTION_UP -> {
                lastPos.clear()
                val elapsed = SystemClock.uptimeMillis() - tapStartMs
                if (!tapMoved && elapsed < 240L) {
                    if (maxPointers == 1) {
                        onSingleTap?.invoke()
                    } else if (maxPointers == 2) {
                        onTwoFingerTap?.invoke()
                    }
                }
                remX = 0f
                remY = 0f
                scrollRem = 0f
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                lastPos.clear()
                remX = 0f
                remY = 0f
                scrollRem = 0f
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
