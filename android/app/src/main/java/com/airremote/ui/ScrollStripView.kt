package com.airremote.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.truncate

class ScrollStripView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var onScroll: (Int) -> Unit = {}

    private var lastY = 0f
    private var acc = 0f

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF94A3B8.toInt()
        textAlign = Paint.Align.CENTER
        textSize = 36f
        isFakeBoldText = true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        canvas.drawText("滚", cx, cy - 42f, textPaint)
        canvas.drawText("轮", cx, cy + 4f, textPaint)
        canvas.drawText("↕", cx, cy + 52f, textPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                lastY = event.y
                acc = 0f
                isPressed = true
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = event.y - lastY
                lastY = event.y
                acc += dy * 5.2f
                val step = truncate(acc).toInt()
                if (abs(step) >= 24) {
                    acc -= step
                    onScroll(step)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isPressed = false
                acc = 0f
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
