package com.airremote.ui

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.truncate

/**
 * Dedicated right-edge vertical scroll strip for effortless page scrolling.
 */
class ScrollStripView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    var onScrollDelta: ((delta: Int) -> Unit)? = null

    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var lastY = 0f
    private var acc = 0f

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                activePointerId = event.getPointerId(0)
                lastY = event.getY(0)
                acc = 0f
                isPressed = true
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val idx = event.findPointerIndex(activePointerId)
                if (idx >= 0) {
                    val y = event.getY(idx)
                    val dyDp = (y - lastY) / density
                    lastY = y
                    acc += dyDp * 7.0f
                    val step = truncate(acc).toInt()
                    if (abs(step) >= 24) {
                        acc -= step
                        onScrollDelta?.invoke(step)
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                activePointerId = MotionEvent.INVALID_POINTER_ID
                acc = 0f
                isPressed = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
