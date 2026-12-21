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
import kotlin.math.hypot
import kotlin.math.min

/**
 * Multi-touch surface.
 *
 * - one finger moves the pointer (historical samples included, mild acceleration)
 * - tap = left click, tap then a held second tap = drag, hold = right click
 * - two-finger tap = right click, three-finger tap = middle click
 * - two-finger drag scrolls (natural direction), pinch zooms (decided once per gesture, see [TwoFingerDecision])
 * - touches starting inside a 12 dp border are treated as palm/edge and ignored
 * - blue border around the work area, a blue circle under every finger, a small "Zoom" tag while pinching
 * - every click a gesture makes is reported to [onButtonLit], so the button strip lights up as if pressed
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

    /** A gesture lit ([on] = true) or released a mouse button ([Protocol.BUTTON_LEFT] ...): the strip shows it as pressed. */
    var onButtonLit: ((button: Int, on: Boolean) -> Unit)? = null

    /** Pointer speed multiplier (Settings > Touchpad speed, 0.5..2). */
    var speed = 1f

    /** True while the quick launch drawer is open: touches are swallowed and nothing is sent. */
    var inputBlocked = false
        set(value) {
            field = value
            if (value) cancelActiveGesture()
        }

    private val density = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val borderPx = 12f * density
    private val gestures = TouchpadGestures(
        slopPx = slop,
        tapDragRadiusPx = 60f * density,
        moveSlopPx = min(MOVE_SLOP_DP * density, slop)
    )

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.vm_surface)
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.vm_accent)
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val dotFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.vm_accent)
        style = Paint.Style.FILL
    }
    private val dotStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.vm_accent)
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val tagFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.vm_surface_high)
        style = Paint.Style.FILL
    }
    private val tagTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.vm_text)
        textSize = 12f * density
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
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
    private var twoFinger = newDecision()
    private var gesture = MODE_NONE
    private var zoomAcc = 0f
    private var scrollAccV = 0f
    private var scrollAccH = 0f

    private val longPressTick = Runnable {
        dispatch(gestures.tick(SystemClock.uptimeMillis()))
    }

    /** A finger on the pad: where it is now, and (once lifted) when, so the circle can fade out. */
    private class Dot(var x: Float, var y: Float, var releasedAt: Long = 0L)

    private val dots = HashMap<Int, Dot>()
    private val fading = ArrayList<Dot>()

    private val held = BooleanArray(BUTTONS)
    private val flashing = BooleanArray(BUTTONS)
    private val flashEnd = Array(BUTTONS) { button ->
        Runnable {
            flashing[button] = false
            notifyLit(button)
        }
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

        drawDots(canvas)
        if (mode == MODE_MULTI && gesture == MODE_ZOOM) drawZoomTag(canvas)
    }

    private fun drawDots(canvas: Canvas) {
        val radius = DOT_RADIUS_DP * density
        for (dot in dots.values) drawDot(canvas, dot, radius, 1f)
        if (fading.isEmpty()) return
        val now = SystemClock.uptimeMillis()
        val it = fading.iterator()
        while (it.hasNext()) {
            val dot = it.next()
            val left = 1f - (now - dot.releasedAt) / FADE_MS.toFloat()
            if (left <= 0f) it.remove() else drawDot(canvas, dot, radius, left)
        }
        if (fading.isNotEmpty()) postInvalidateOnAnimation()
    }

    private fun drawDot(canvas: Canvas, dot: Dot, radius: Float, fade: Float) {
        dotFillPaint.alpha = (DOT_FILL_ALPHA * fade).toInt()
        dotStrokePaint.alpha = (255 * fade).toInt()
        canvas.drawCircle(dot.x, dot.y, radius, dotFillPaint)
        canvas.drawCircle(dot.x, dot.y, radius, dotStrokePaint)
    }

    /** "Zoom" next to the middle of the two fingers, kept inside the pad. */
    private fun drawZoomTag(canvas: Canvas) {
        val halfW = 28f * density
        val halfH = 12f * density
        val cx = lastCx.coerceIn(halfW + 4f * density, width - halfW - 4f * density)
        val cy = (lastCy - 48f * density).coerceIn(halfH + 4f * density, height - halfH - 4f * density)
        rect.set(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
        canvas.drawRoundRect(rect, halfH, halfH, tagFillPaint)
        canvas.drawRoundRect(rect, halfH, halfH, dotStrokePaint.apply { alpha = 255 })
        canvas.drawText("Zoom", cx, cy + 4.5f * density, tagTextPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (inputBlocked) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Full sensor rate instead of one batch per frame: the first movement is not held back.
                requestUnbufferedDispatch(event)
                trackDots(event)
                startGesture(event)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                trackDots(event)
                addPointer(event)
            }
            MotionEvent.ACTION_MOVE -> {
                trackDots(event)
                onMove(event)
            }
            MotionEvent.ACTION_POINTER_UP -> {
                releaseDot(event.getPointerId(event.actionIndex))
                removePointer(event)
            }
            MotionEvent.ACTION_UP -> {
                dispatch(gestures.up(event.eventTime, event.x, event.y))
                val elapsed = event.eventTime - downAt
                if (maxPointers > 1 && multiTap && !multiMoved && elapsed < TouchpadGestures.TAP_MS) {
                    when (maxPointers) {
                        2 -> {
                            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                            flash(Protocol.BUTTON_RIGHT)
                            sink?.rightClick()
                        }
                        3 -> {
                            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                            flash(Protocol.BUTTON_MIDDLE)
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

    override fun onDetachedFromWindow() {
        removeCallbacks(longPressTick)
        for (button in 0 until BUTTONS) {
            removeCallbacks(flashEnd[button])
            held[button] = false
            flashing[button] = false
            notifyLit(button)
        }
        dots.clear()
        fading.clear()
        super.onDetachedFromWindow()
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
            // A third finger landing during a pinch or a scroll does not reopen the decision.
            if (!wasMulti) {
                gesture = MODE_NONE
                twoFinger = newDecision()
            }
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

            var justZoom = false
            if (gesture == MODE_NONE) {
                when (twoFinger.update(dSpan, dx, dy)) {
                    TwoFingerDecision.Kind.ZOOM -> {
                        gesture = MODE_ZOOM
                        multiTap = false
                        multiMoved = true
                        justZoom = true
                        // Everything the fingers spread so far counts, so the first notch comes at once.
                        zoomAcc += twoFinger.spanChange / (24f * density) * NOTCH
                        emitZoom()
                    }
                    TwoFingerDecision.Kind.SCROLL -> {
                        gesture = MODE_SCROLL
                        multiTap = false
                        multiMoved = true
                    }
                    else -> Unit
                }
            }

            if (gesture == MODE_ZOOM) {
                if (!justZoom) {
                    zoomAcc += dSpan / (24f * density) * NOTCH
                    emitZoom()
                }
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
            gestures.resumeSingle()
        } else {
            lastCx = centroidX(event)
            lastCy = centroidY(event)
            lastSpan = span(event)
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
                    flash(Protocol.BUTTON_LEFT)
                    sink?.leftClick()
                }
                is TouchpadGestures.Action.LeftDown -> {
                    hold(Protocol.BUTTON_LEFT, true)
                    sink?.leftDown()
                }
                is TouchpadGestures.Action.LeftUp -> {
                    hold(Protocol.BUTTON_LEFT, false)
                    sink?.leftUp()
                }
                is TouchpadGestures.Action.RightClick -> {
                    flash(Protocol.BUTTON_RIGHT)
                    sink?.rightClick()
                }
                is TouchpadGestures.Action.HapticTick ->
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            }
        }
    }

    private fun emitMove(dx: Float, dy: Float) {
        val distance = hypot(dx, dy)
        if (distance < 0.01f) return
        val quick = (distance / (18f * density)).coerceIn(0f, 1f) // 0..1: how fast this sample moved
        val gain = BASE_GAIN * speed * (1f + ACCELERATION * quick)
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
        releaseAllDots()
        zoomAcc = 0f
        scrollAccV = 0f
        scrollAccH = 0f
        parent?.requestDisallowInterceptTouchEvent(false)
    }

    // ------------------------------------------------------------------ helpers

    private fun newDecision() = TwoFingerDecision(zoomStartPx = slop * 0.5f, scrollStartPx = slop)

    /** Follows every finger on the pad (border and palm contacts too) so each gets its circle. */
    private fun trackDots(event: MotionEvent) {
        for (i in 0 until event.pointerCount) {
            val id = event.getPointerId(i)
            val dot = dots[id]
            if (dot == null) dots[id] = Dot(event.getX(i), event.getY(i))
            else {
                dot.x = event.getX(i)
                dot.y = event.getY(i)
            }
        }
        invalidate()
    }

    private fun releaseDot(id: Int) {
        val dot = dots.remove(id) ?: return
        dot.releasedAt = SystemClock.uptimeMillis()
        fading.add(dot)
        invalidate()
    }

    private fun releaseAllDots() {
        for (id in dots.keys.toList()) releaseDot(id)
        invalidate()
    }

    private fun notifyLit(button: Int) {
        onButtonLit?.invoke(button, held[button] || flashing[button])
    }

    /** The button looks pressed for a moment ([FLASH_MS]): a tap, a long press, a two or three finger tap. */
    private fun flash(button: Int) {
        flashing[button] = true
        notifyLit(button)
        removeCallbacks(flashEnd[button])
        postDelayed(flashEnd[button], FLASH_MS)
    }

    /** The button looks pressed as long as a gesture holds it (tap-drag). */
    private fun hold(button: Int, on: Boolean) {
        held[button] = on
        notifyLit(button)
    }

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

        private const val BUTTONS = 3
        private const val MOVE_SLOP_DP = 3f
        private const val DOT_RADIUS_DP = 22f
        private const val DOT_FILL_ALPHA = 38 // about 15 %
        private const val FADE_MS = 150L
        private const val FLASH_MS = 120L
        private const val BASE_GAIN = 2.0f
        private const val ACCELERATION = 0.5f
        private const val NOTCH = 120f
        private const val NOTCH_UNITS = 120
    }
}
