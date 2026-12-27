package com.airremote.ui

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration

class TouchpadView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var sensitivityProvider: () -> Float = { 1.65f }
    var onMove: (Int, Int) -> Unit = { _, _ -> }
    var onScroll: (Int) -> Unit = {}
    var onLeftTap: () -> Unit = {}
    var onRightTap: () -> Unit = {}

    private val processor = TouchpadGestureProcessor(
        touchSlopPx = ViewConfiguration.get(context).scaledTouchSlop.toFloat(),
        sensitivityProvider = { sensitivityProvider() },
        onMove = { dx, dy -> onMove(dx, dy) },
        onScroll = { delta -> onScroll(delta) },
        onLeftTap = { onLeftTap() },
        onRightTap = { onRightTap() },
    )

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                processor.onDown(event.x, event.y, event.eventTime)
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                processor.onPointerDown(averageX(event), averageY(event), event.pointerCount)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                processor.onMove(averageX(event), averageY(event), event.pointerCount)
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val upIdx = event.actionIndex
                for (i in 0 until event.pointerCount) {
                    if (i != upIdx) {
                        processor.onPointerUp(event.getX(i), event.getY(i))
                        break
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                processor.onUp(event.eventTime)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                processor.onCancel()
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
