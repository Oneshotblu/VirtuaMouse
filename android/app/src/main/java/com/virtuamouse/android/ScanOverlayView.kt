package com.virtuamouse.android

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat
import kotlin.math.min

/** Aim frame with blue corners, dimmed outside, and a blue scan line moving up and down (~1.6 s per pass). */
class ScanOverlayView(context: Context) : View(context) {

    private val accent = ContextCompat.getColor(context, R.color.vm_accent)
    private val green = ContextCompat.getColor(context, R.color.vm_green)

    private val veilPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x8C000000.toInt() }
    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = context.dp(4f).toFloat()
        color = accent
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = context.dp(10f).toFloat()
        color = accent
        alpha = 60
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = context.dp(2.5f).toFloat()
        color = accent
    }
    private val frame = RectF()
    private val veilPath = Path()
    private val cornerLength = context.dp(30f).toFloat()
    private val lineInset = context.dp(8f).toFloat()

    private var phase = 0f
    private var scanning = false
    private var lineVisible = false
    private var greenFlash = false
    private var flashDone: (() -> Unit)? = null

    private val flashEnd = Runnable {
        greenFlash = false
        lineVisible = false
        cornerPaint.color = accent
        glowPaint.color = accent
        linePaint.color = accent
        invalidate()
        flashDone?.invoke()
        flashDone = null
    }

    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1600L
        repeatCount = ValueAnimator.INFINITE
        repeatMode = ValueAnimator.REVERSE
        interpolator = LinearInterpolator()
        addUpdateListener {
            phase = it.animatedValue as Float
            invalidate()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val side = min(w, h) * 0.62f
        val cx = w / 2f
        val cy = h * 0.44f
        frame.set(cx - side / 2f, cy - side / 2f, cx + side / 2f, cy + side / 2f)
        veilPath.reset()
        veilPath.fillType = Path.FillType.EVEN_ODD
        veilPath.addRect(0f, 0f, w.toFloat(), h.toFloat(), Path.Direction.CW)
        veilPath.addRect(frame, Path.Direction.CW)
    }

    fun startScanning() {
        greenFlash = false
        scanning = true
        lineVisible = true
        cornerPaint.color = accent
        glowPaint.color = accent
        linePaint.color = accent
        if (!animator.isStarted) animator.start()
        invalidate()
    }

    fun stopScanning() {
        scanning = false
        lineVisible = false
        greenFlash = false
        if (animator.isStarted) animator.cancel()
        invalidate()
    }

    /** The scan line turns green for 400 ms, then [onDone] runs on the main thread. */
    fun flashGreen(onDone: () -> Unit) {
        scanning = false
        if (animator.isStarted) animator.cancel()
        greenFlash = true
        lineVisible = true
        cornerPaint.color = green
        glowPaint.color = green
        linePaint.color = green
        invalidate()
        flashDone = onDone
        removeCallbacks(flashEnd)
        postDelayed(flashEnd, 400L)
    }

    fun reset() {
        stopScanning()
        removeCallbacks(flashEnd)
        flashDone = null
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        reset()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawPath(veilPath, veilPaint)

        val l = frame.left
        val t = frame.top
        val r = frame.right
        val b = frame.bottom
        val len = cornerLength
        // Top-left, top-right, bottom-right, bottom-left corner brackets.
        canvas.drawLine(l, t + len, l, t, cornerPaint)
        canvas.drawLine(l, t, l + len, t, cornerPaint)
        canvas.drawLine(r - len, t, r, t, cornerPaint)
        canvas.drawLine(r, t, r, t + len, cornerPaint)
        canvas.drawLine(r, b - len, r, b, cornerPaint)
        canvas.drawLine(r, b, r - len, b, cornerPaint)
        canvas.drawLine(l + len, b, l, b, cornerPaint)
        canvas.drawLine(l, b, l, b - len, cornerPaint)

        if (lineVisible) {
            val y = t + lineInset + (b - t - 2 * lineInset) * phase
            canvas.drawLine(l + lineInset, y, r - lineInset, y, glowPaint)
            canvas.drawLine(l + lineInset, y, r - lineInset, y, linePaint)
            if (greenFlash) {
                // Slightly brighter core during the green confirmation.
                val core = Paint(linePaint).apply { color = Color.WHITE; alpha = 180; strokeWidth = context.dp(1.2f).toFloat() }
                canvas.drawLine(l + lineInset, y, r - lineInset, y, core)
            }
        }
    }
}
