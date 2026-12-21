package com.virtuamouse.android

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import androidx.core.content.ContextCompat

/**
 * Small round button drawn over a corner of the touchpad (40 dp): the keyboard or the code scanner. It is a clickable
 * view, so the touches on it never reach the pad underneath. [active] paints it blue (keyboard open).
 */
class PadIconButton(context: Context, private val icon: Icon, description: String) : View(context) {

    enum class Icon { KEYBOARD, SCAN }

    var active = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    private val density = resources.displayMetrics.density
    private val accent = ContextCompat.getColor(context, R.color.vm_accent)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        color = accent
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val rect = RectF()

    init {
        isClickable = true
        isFocusable = true
        contentDescription = description
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = (SIZE_DP * density).toInt()
        setMeasuredDimension(size, size)
    }

    override fun dispatchSetPressed(pressed: Boolean) {
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val pressedLook = active || isPressed
        fillPaint.color = ContextCompat.getColor(context, if (pressedLook) R.color.vm_accent else R.color.vm_surface_high)
        canvas.drawCircle(w / 2f, h / 2f, w / 2f - density, fillPaint)
        canvas.drawCircle(w / 2f, h / 2f, w / 2f - density, ringPaint)
        linePaint.color = ContextCompat.getColor(context, if (pressedLook) R.color.vm_bg else R.color.vm_text)
        when (icon) {
            Icon.KEYBOARD -> drawKeyboard(canvas, w, h)
            Icon.SCAN -> drawScan(canvas, w, h)
        }
    }

    /** A keyboard: a rounded frame, two rows of keys and a space bar. */
    private fun drawKeyboard(canvas: Canvas, w: Float, h: Float) {
        val left = w * 0.22f
        val right = w * 0.78f
        val top = h * 0.32f
        val bottom = h * 0.68f
        rect.set(left, top, right, bottom)
        canvas.drawRoundRect(rect, 2f * density, 2f * density, linePaint)
        val keyY1 = top + (bottom - top) * 0.30f
        val keyY2 = top + (bottom - top) * 0.55f
        val step = (right - left) / 5f
        for (i in 1..4) {
            val x = left + step * i
            canvas.drawPoint(x, keyY1, linePaint)
            canvas.drawPoint(x, keyY2, linePaint)
        }
        canvas.drawLine(left + step * 1.4f, bottom - (bottom - top) * 0.2f, right - step * 1.4f, bottom - (bottom - top) * 0.2f, linePaint)
    }

    /** A bar code between four corner brackets, like a viewfinder. */
    private fun drawScan(canvas: Canvas, w: Float, h: Float) {
        val left = w * 0.24f
        val right = w * 0.76f
        val top = h * 0.24f
        val bottom = h * 0.76f
        val arm = w * 0.14f
        canvas.drawLine(left, top + arm, left, top, linePaint)
        canvas.drawLine(left, top, left + arm, top, linePaint)
        canvas.drawLine(right - arm, top, right, top, linePaint)
        canvas.drawLine(right, top, right, top + arm, linePaint)
        canvas.drawLine(left, bottom - arm, left, bottom, linePaint)
        canvas.drawLine(left, bottom, left + arm, bottom, linePaint)
        canvas.drawLine(right - arm, bottom, right, bottom, linePaint)
        canvas.drawLine(right, bottom, right, bottom - arm, linePaint)
        val bars = floatArrayOf(0.34f, 0.42f, 0.5f, 0.6f, 0.66f)
        for (b in bars) canvas.drawLine(w * b, h * 0.36f, w * b, h * 0.64f, linePaint)
    }

    companion object {
        const val SIZE_DP = 40f
    }
}
