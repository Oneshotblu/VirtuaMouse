package com.virtuamouse.android

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.content.ContextCompat
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/**
 * Multi-touch surface.
 *
 * - one finger moves the pointer (historical samples included, mild acceleration)
 * - tap = left click, tap then a held second tap = drag, hold = right click
 * - two-finger tap = right click, three-finger tap = middle click
 * - two-finger drag scrolls (natural direction), pinch zooms
 * - touches starting inside a 12 dp border are treated as palm/edge and ignored
 *
 * One-finger logic lives in [TouchpadGestures]; this view only feeds it and turns its actions into
 * sink calls, so a held button is released on cancel, pause, drawer open and link loss.
 */
class TouchpadView(context: Context) : View(context) {

    interface Sink {
        fun move(dx: Float, dy: Float)
        fun leftClick()
        fun rightClick()
        fun middleClick()
        fun scroll(vertical: Int, horizontal: Int)
        fun zoom(delta: Int)

        /** Tap-drag: press/hold the left button while the finger moves. Default no-op for tap-only sinks. */
        fun leftDown() = Unit
        fun leftUp() = Unit
    }

    var sink: Sink? = null

    /** True while the quick launch drawer is open: touches are swallowed and nothing is sent. */
    var inputBlocked = false
        set(value) {
            field = value
            if (value) cancelActiveGesture()
        }

    private val density = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val borderPx = 12f * density
    private val gestures = TouchpadGestures(slopPx = slop, tapDragRadiusPx = 60f * density)

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.vm_surface)
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.vm_surface_high)
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.vm_grid)
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.vm_text_dim)
        textSize = 12f * density
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        alpha = 150
    }
    private val rect = RectF()
    private val clip = Path()

    private var mode = MODE_NONE
    private val activeIds = HashSet<Int>()
    private val ignoredIds = HashSet<Int>()
    private var maxPointers = 0
    private var downAt = 0L
    private var multiTap = false
    private var multiMoved = false
    private var lastX = 0f
    private var lastY = 0f

    private var moveAccX = 0f
    private var moveAccY = 0f

    private var lastCx = 0f
    private var lastCy = 0f
    private var lastSpan = 0f
    private var multiTravel = 0f
    private var gesture = MODE_NONE
    private var zoomAcc = 0f
    private var scrollAccV = 0f
    private var scrollAccH = 0f

    private val longPressTick = Runnable {
        dispatch(gestures.tick(SystemClock.uptimeMillis()))
    }

    init {
        isClickable = true
        isFocusable = true
        isHapticFeedbackEnabled = true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val inset = 2f * density
        val radius = 18f * density
        rect.set(inset, inset, width - inset, height - inset)
        canvas.drawRoundRect(rect, radius, radius, fillPaint)
        canvas.drawRoundRect(rect, radius, radius, strokePaint)

        clip.reset()
        clip.addRoundRect(rect, radius, radius, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clip)
        val step = 48f * density
        var x = rect.left + step
        while (x < rect.right) {
            canvas.drawLine(x, rect.top, x, rect.bottom, gridPaint)
            x += step
        }
        var y = rect.top + step
        while (y < rect.bottom) {
            canvas.drawLine(rect.left, y, rect.right, y, gridPaint)
            y += step
        }
        canvas.restore()

        canvas.drawText("drag to move  ·  tap = left  ·  tap then hold-drag = drag", width / 2f, height / 2f - 8f * density, hintPaint)
        canvas.drawText("hold = right  ·  2 fingers = scroll / right  ·  3 = middle  ·  pinch = zoom", width / 2f, height / 2f + 12f * density, hintPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (inputBlocked) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> startGesture(event)
            MotionEvent.ACTION_POINTER_DOWN -> addPointer(event)
            MotionEvent.ACTION_MOVE -> onMove(event)
            MotionEvent.ACTION_POINTER_UP -> removePointer(event)
            MotionEvent.ACTION_UP -> {
                dispatch(gestures.up(event.eventTime, event.x, event.y))
                val elapsed = event.eventTime - downAt
                if (maxPointers > 1 && multiTap && !multiMoved && elapsed < TouchpadGestures.TAP_MS) {
                    when (maxPointers) {
                        2 -> {
                            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                            sink?.rightClick()
                        }
                        3 -> {
                            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                            sink?.middleClick()
                        }
                    }
                }
                resetTouch()
            }
            MotionEvent.ACTION_CANCEL -> cancelActiveGesture()
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    /** Releases a button held by a tap-drag (pause, drawer open, link loss). */
    fun cancelActiveGesture() {
        removeCallbacks(longPressTick)
        dispatch(gestures.cancel())
        resetTouch()
    }

    // ------------------------------------------------------------- gesture core

    private fun startGesture(event: MotionEvent) {
        parent?.requestDisallowInterceptTouchEvent(true)
        activeIds.clear()
        ignoredIds.clear()
        maxPointers = 0
        downAt = event.eventTime
        multiTap = true
        multiMoved = false
        moveAccX = 0f
        moveAccY = 0f
        multiTravel = 0f
        gesture = MODE_NONE
        zoomAcc = 0f
        scrollAccV = 0f
        scrollAccH = 0f

        val id = event.getPointerId(0)
        if (inBorder(event.x, event.y)) {
            ignoredIds.add(id)
            mode = MODE_IGNORE
            multiTap = false
        } else {
            activeIds.add(id)
            mode = MODE_ONE
            maxPointers = 1
            lastX = event.x
            lastY = event.y
            dispatch(gestures.down(event.eventTime, event.x, event.y))
            postDelayed(longPressTick, TouchpadGestures.LONG_PRESS_MS + 20L)
        }
    }

    private fun addPointer(event: MotionEvent) {
        val index = event.actionIndex
        val id = event.getPointerId(index)
        if (inBorder(event.getX(index), event.getY(index))) {
            // Palm or edge contact: keep it out of every calculation.
            ignoredIds.add(id)
            multiTap = false
            return
        }
        val wasMulti = mode == MODE_MULTI
        activeIds.add(id)
        if (activeIds.size >= 2) {
            if (!wasMulti) {
                // Another finger: no pending long press, no held left button.
                removeCallbacks(longPressTick)
                dispatch(gestures.secondFinger())
            }
            mode = MODE_MULTI
            gesture = MODE_NONE
            multiTravel = 0f
            zoomAcc = 0f
            scrollAccV = 0f
            scrollAccH = 0f
            lastCx = centroidX(event)
            lastCy = centroidY(event)
            lastSpan = span(event)
        }
        if (activeIds.size > maxPointers) maxPointers = activeIds.size
    }

    private fun onMove(event: MotionEvent) {
        if (mode == MODE_ONE) {
            val index = firstActiveIndex(event)
            if (index < 0) return
            for (h in 0 until event.historySize) {
                stepSingle(event.getHistoricalX(index, h), event.getHistoricalY(index, h))
            }
            stepSingle(event.getX(index), event.getY(index))
        } else if (mode == MODE_MULTI) {
            if (activeIds.size < 2) return
            val cx = centroidX(event)
            val cy = centroidY(event)
            val currentSpan = span(event)
            val dx = cx - lastCx
            val dy = cy - lastCy
            val dSpan = currentSpan - lastSpan
            multiTravel += hypot(dx, dy)

            if (gesture == MODE_NONE) {
                if (abs(dSpan) > slop * 1.2f) {
                    gesture = MODE_ZOOM
                    multiTap = false
                    multiMoved = true
                } else if (multiTravel > slop) {
                    gesture = MODE_SCROLL
                    multiTap = false
                    multiMoved = true
                }
            }

            if (gesture == MODE_ZOOM) {
                zoomAcc += dSpan / (24f * density) * NOTCH
                emitZoom()
            } else if (gesture == MODE_SCROLL) {
                // Natural direction (content follows the fingers): fingers down = scroll up,
                // fingers right = scroll left.
                scrollAccV += dy / (36f * density) * NOTCH
                scrollAccH += -dx / (36f * density) * NOTCH
                emitScroll()
            }

            lastCx = cx
            lastCy = cy
            lastSpan = currentSpan
        }
    }

    private fun removePointer(event: MotionEvent) {
        val id = event.getPointerId(event.actionIndex)
        val wasActive = activeIds.remove(id)
        ignoredIds.remove(id)
        if (!wasActive) return

        if (activeIds.isEmpty()) {
            mode = if (ignoredIds.isEmpty()) MODE_NONE else MODE_IGNORE
            return
        }
        if (activeIds.size == 1) {
            val index = firstActiveIndex(event)
            if (index < 0) {
                mode = MODE_NONE
                return
            }
            mode = MODE_ONE
            gesture = MODE_NONE
            lastX = event.getX(index)
            lastY = event.getY(index)
            multiTravel = 0f
            gestures.resumeSingle()
        } else {
            lastCx = centroidX(event)
            lastCy = centroidY(event)
            lastSpan = span(event)
            multiTravel = 0f
            gesture = MODE_NONE
        }
    }

    private fun stepSingle(x: Float, y: Float) {
        val dx = x - lastX
        val dy = y - lastY
        lastX = x
        lastY = y
        dispatch(gestures.move(dx, dy))
    }

    private fun dispatch(actions: List<TouchpadGestures.Action>) {
        for (action in actions) {
            when (action) {
                is TouchpadGestures.Action.Move -> emitMove(action.dx, action.dy)
                is TouchpadGestures.Action.LeftClick -> {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    sink?.leftClick()
                }
                is TouchpadGestures.Action.LeftDown -> sink?.leftDown()
                is TouchpadGestures.Action.LeftUp -> sink?.leftUp()
                is TouchpadGestures.Action.RightClick -> sink?.rightClick()
                is TouchpadGestures.Action.HapticTick ->
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            }
        }
    }

    private fun emitMove(dx: Float, dy: Float) {
        val distance = hypot(dx, dy)
        if (distance < 0.01f) return
        val speed = (distance / (18f * density)).coerceIn(0f, 1f)
        val gain = BASE_GAIN * (1f + ACCELERATION * speed)
        moveAccX += dx * gain
        moveAccY += dy * gain
        val ix = moveAccX.toInt()
        val iy = moveAccY.toInt()
        // Truncation carries the sub-pixel remainder to the next event.
        moveAccX -= ix
        moveAccY -= iy
        if (ix == 0 && iy == 0) return
        sink?.move(ix.toFloat(), iy.toFloat())
    }

    private fun emitScroll() {
        val v = (scrollAccV / NOTCH).toInt()
        val h = (scrollAccH / NOTCH).toInt()
        if (v == 0 && h == 0) return
        scrollAccV -= v * NOTCH
        scrollAccH -= h * NOTCH
        sink?.scroll(v * NOTCH_UNITS, h * NOTCH_UNITS)
    }

    private fun emitZoom() {
        val whole = (zoomAcc / NOTCH).toInt()
        if (whole == 0) return
        zoomAcc -= whole * NOTCH
        sink?.zoom(whole * NOTCH_UNITS)
    }

    /** End of a touch: clears view state, keeps the tap memory of [gestures] for a tap-drag. */
    private fun resetTouch() {
        removeCallbacks(longPressTick)
        mode = MODE_NONE
        gesture = MODE_NONE
        activeIds.clear()
        ignoredIds.clear()
        maxPointers = 0
        multiTap = false
        multiMoved = false
        multiTravel = 0f
        zoomAcc = 0f
        scrollAccV = 0f
        scrollAccH = 0f
        parent?.requestDisallowInterceptTouchEvent(false)
    }

    // ------------------------------------------------------------------ helpers

    private fun inBorder(x: Float, y: Float): Boolean {
        if (width <= 0 || height <= 0) return false
        val margin = min(borderPx, min(width, height) / 4f)
        return x < margin || y < margin || x > width - margin || y > height - margin
    }

    private fun firstActiveIndex(event: MotionEvent): Int {
        for (i in 0 until event.pointerCount) {
            if (activeIds.contains(event.getPointerId(i))) return i
        }
        return -1
    }

    private fun centroidX(event: MotionEvent): Float {
        var sum = 0f
        var count = 0
        for (i in 0 until event.pointerCount) {
            if (!activeIds.contains(event.getPointerId(i))) continue
            sum += event.getX(i)
            count++
        }
        return if (count == 0) 0f else sum / count
    }

    private fun centroidY(event: MotionEvent): Float {
        var sum = 0f
        var count = 0
        for (i in 0 until event.pointerCount) {
            if (!activeIds.contains(event.getPointerId(i))) continue
            sum += event.getY(i)
            count++
        }
        return if (count == 0) 0f else sum / count
    }

    private fun span(event: MotionEvent): Float {
        var first = -1
        var second = -1
        for (i in 0 until event.pointerCount) {
            if (!activeIds.contains(event.getPointerId(i))) continue
            if (first < 0) first = i else if (second < 0) second = i
        }
        if (first < 0 || second < 0) return 0f
        return hypot(
            (event.getX(first) - event.getX(second)).toDouble(),
            (event.getY(first) - event.getY(second)).toDouble()
        ).toFloat()
    }

    companion object {
        private const val MODE_NONE = 0
        private const val MODE_ONE = 1
        private const val MODE_MULTI = 2
        private const val MODE_IGNORE = 3
        private const val MODE_SCROLL = 4
        private const val MODE_ZOOM = 5

        private const val TAP_MS = 180L
        private const val BASE_GAIN = 1.6f
        private const val ACCELERATION = 0.32f
        private const val NOTCH = 120f
        private const val NOTCH_UNITS = 120
    }
}
