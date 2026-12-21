package com.virtuamouse.android

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.content.ContextCompat
import kotlin.math.abs

/**
 * Virtual wheel between the Left and Right buttons: drag up/down scrolls (natural direction, one notch
 * per 18 dp), a tap is a middle click, a hold is a middle-button press (browser autoscroll).
 * Once a gesture scrolls it never sends middle.
 */
class WheelView(context: Context) : View(context) {

    var onScroll: ((Int) -> Unit)? = null
    var onMiddleDown: (() -> Unit)? = null
    var onMiddleUp: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val logic = WheelLogic(
        notchPx = 18f * density,
        slopPx = slop,
        tapMs = TouchpadGestures.TAP_MS,
        holdMs = HOLD_MS
    )

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.vm_surface)
        style = Paint.Style.FILL
    }
    private val ridgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.vm_surface_high)
        strokeWidth = 1.5f * density
    }
    private val centrePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.vm_accent)
        strokeWidth = 2f * density
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.vm_surface_high)
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }
    private val rect = RectF()
    private val clip = Path()

    private var ridgeOffset = 0f
    private var pressed = false
    private var lastTouchY = 0f

    /** Lit by a touchpad gesture (three-finger tap): looks like a manual press, sends nothing by itself. */
    var lit = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    private val holdTick = Runnable {
        dispatch(logic.tick(android.os.SystemClock.uptimeMillis()))
    }

    init {
        isClickable = true
        isFocusable = true
        isHapticFeedbackEnabled = true
        contentDescription = "Wheel: drag to scroll, tap for middle click"
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val inset = 2f * density
        val radius = 14f * density
        rect.set(inset, inset, width - inset, height - inset)
        val down = pressed || lit
        fillPaint.color = ContextCompat.getColor(context, if (down) R.color.vm_accent else R.color.vm_surface)
        canvas.drawRoundRect(rect, radius, radius, fillPaint)
        if (!down) canvas.drawRoundRect(rect, radius, radius, strokePaint)

        clip.reset()
        clip.addRoundRect(rect, radius, radius, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clip)
        ridgePaint.color = ContextCompat.getColor(
            context,
            if (down) R.color.vm_bg else R.color.vm_surface_high
        )
        val step = 9f * density
        val shift = ((ridgeOffset % step) + step) % step
        var y = rect.top + shift
        while (y < rect.bottom) {
            canvas.drawLine(rect.left + 5f * density, y, rect.right - 5f * density, y, ridgePaint)
            y += step
        }
        canvas.drawLine(rect.left + 5f * density, height / 2f, rect.right - 5f * density, height / 2f, centrePaint)
        canvas.restore()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                removeCallbacks(holdTick)
                lastTouchY = event.y
                if (!logic.down(event.eventTime)) return true
                pressed = true
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                postDelayed(holdTick, HOLD_MS + 20L)
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = event.y - lastTouchY
                lastTouchY = event.y
                ridgeOffset += dy
                dispatch(logic.move(dy))
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(holdTick)
                lastTouchY = event.y
                dispatch(logic.up(event.eventTime))
                pressed = false
                invalidate()
                performClick()
            }
            MotionEvent.ACTION_CANCEL -> cancelGesture()
        }
        return true
    }

    /** Releases a held middle button (pause, drawer, link loss) and forgets the gesture. */
    fun cancelGesture() {
        removeCallbacks(holdTick)
        dispatch(logic.cancel())
        pressed = false
        invalidate()
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun dispatch(actions: List<WheelLogic.Action>) {
        for (action in actions) {
            when (action) {
                is WheelLogic.Action.Scroll -> onScroll?.invoke(action.units)
                is WheelLogic.Action.HapticTick ->
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                is WheelLogic.Action.MiddleDown -> onMiddleDown?.invoke()
                is WheelLogic.Action.MiddleUp -> onMiddleUp?.invoke()
            }
        }
    }

    companion object {
        const val HOLD_MS = 300L
    }
}

/**
 * Wheel interaction as pure logic: notches with a carried remainder, tap = middle click,
 * hold = middle button until release, and a gesture that scrolled never sends middle.
 */
class WheelLogic(
    private val notchPx: Float,
    private val slopPx: Float,
    private val tapMs: Long = TouchpadGestures.TAP_MS,
    private val holdMs: Long = 300L
) {

    sealed class Action {
        data class Scroll(val units: Int) : Action()
        object HapticTick : Action()
        object MiddleDown : Action()
        object MiddleUp : Action()
    }

    private var downAt = 0L
    private var accumulator = 0f
    private var travel = 0f
    private var scrolled = false
    private var middleHeld = false
    private var isDown = false

    /** @return true when the press started (false for a second finger or no previous up). */
    fun down(timeMs: Long): Boolean {
        if (isDown) return false
        isDown = true
        downAt = timeMs
        accumulator = 0f
        travel = 0f
        scrolled = false
        middleHeld = false
        return true
    }

    fun move(dyPx: Float): List<Action> {
        if (!isDown) return emptyList()
        travel += abs(dyPx)
        // Natural direction like the pad: the finger moves down, the content scrolls up.
        accumulator += dyPx / notchPx * NOTCH
        val notches = (accumulator / NOTCH).toInt()
        if (notches == 0) return emptyList()
        accumulator -= notches * NOTCH
        scrolled = true
        return listOf(Action.Scroll(notches * NOTCH_UNITS), Action.HapticTick)
    }

    fun tick(timeMs: Long): List<Action> {
        if (!isDown || scrolled || middleHeld || travel > slopPx) return emptyList()
        if (timeMs - downAt < holdMs) return emptyList()
        middleHeld = true
        return listOf(Action.MiddleDown)
    }

    fun up(timeMs: Long): List<Action> {
        if (!isDown) return emptyList()
        isDown = false
        return when {
            middleHeld -> listOf(Action.MiddleUp)
            scrolled -> emptyList()
            travel <= slopPx -> {
                // A quick tap, or a hold whose timer did not fire: still a middle click.
                if (timeMs - downAt < tapMs || timeMs - downAt >= holdMs) {
                    listOf(Action.MiddleDown, Action.MiddleUp)
                } else emptyList()
            }
            else -> emptyList()
        }
    }

    fun cancel(): List<Action> {
        val out = if (middleHeld) listOf<Action>(Action.MiddleUp) else emptyList()
        isDown = false
        middleHeld = false
        scrolled = false
        return out
    }

    companion object {
        const val NOTCH = 120f
        const val NOTCH_UNITS = 120
    }
}
