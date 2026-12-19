package com.airremote.ui

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.truncate

class TouchpadView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var sensitivityProvider: () -> Float = { 1.65f }
    var onMove: (Int, Int) -> Unit = { _, _ -> }
    var onScroll: (Int) -> Unit = {}
    var onLeftTap: () -> Unit = {}
    var onRightTap: () -> Unit = {}

    private var lastX = 0f
    private var lastY = 0f
    private var remX = 0f
    private var remY = 0f
    private var scrollRem = 0f
    private var downTime = 0L
    private var moved = false
    private var maxPointers = 0

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                lastX = event.x
                lastY = event.y
                remX = 0f
                remY = 0f
                scrollRem = 0f
                downTime = event.eventTime
                moved = false
                maxPointers = 1
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                maxPointers = maxOf(maxPointers, event.pointerCount)
                lastX = averageX(event)
                lastY = averageY(event)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val curX = averageX(event)
                val curY = averageY(event)
                val dx = curX - lastX
                val dy = curY - lastY
                lastX = curX
                lastY = curY

                if (hypot(dx, dy) > 2.5f) moved = true

                if (event.pointerCount == 1) {
                    val scale = sensitivityProvider()
                    val tx = remX + dx * scale
                    val ty = remY + dy * scale
                    val ix = truncate(tx).toInt()
                    val iy = truncate(ty).toInt()
                    remX = tx - ix
                    remY = ty - iy
                    if (ix != 0 || iy != 0) onMove(ix, iy)
                } else if (event.pointerCount >= 2) {
                    scrollRem += dy * 4.5f
                    val step = truncate(scrollRem).toInt()
                    if (kotlin.math.abs(step) >= 24) {
                        scrollRem -= step
                        onScroll(step)
                    }
                }
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                // Re-anchor remaining finger so pointer doesn't jump
                val upIdx = event.actionIndex
                for (i in 0 until event.pointerCount) {
                    if (i != upIdx) {
                        lastX = event.getX(i)
                        lastY = event.getY(i)
                        break
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val elapsed = event.eventTime - downTime
                if (!moved && elapsed < 230L) {
                    if (maxPointers == 1) onLeftTap()
                    else if (maxPointers >= 2) onRightTap()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                remX = 0f
                remY = 0f
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun averageX(e: MotionEvent): Float {
        var sum = 0f
        for (i in 0 until e.pointerCount) sum += e.getX(i)
        return sum / e.pointerCount.coerceAtLeast(1)
    }

    private fun averageY(e: MotionEvent): Float {
        var sum = 0f
        for (i in 0 until e.pointerCount) sum += e.getY(i)
        return sum / e.pointerCount.coerceAtLeast(1)
    }
}
