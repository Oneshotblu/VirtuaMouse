package com.virtuamouse.android

import kotlin.math.hypot

/**
 * One-finger touchpad gestures as a pure state machine: time is injected, no android.* types.
 * [TouchpadView] feeds it touch events and turns the returned actions into link messages.
 *
 * - a quick tap = left click
 * - a touch starting within [TAP_DRAG_GAP_MS] of a tap's lift, near it, holds the left button down (tap-drag)
 * - a finger resting still for [longPressMs] = one right click; its movement is then ignored
 *
 * Two/three-finger gestures live in the view; it calls [secondFinger] when another finger lands.
 */
class TouchpadGestures(
    private val slopPx: Float,
    private val tapDragRadiusPx: Float,
    private val tapMs: Long = TAP_MS,
    private val tapDragGapMs: Long = TAP_DRAG_GAP_MS,
    private val longPressMs: Long = LONG_PRESS_MS
) {

    sealed class Action {
        object LeftClick : Action()
        object LeftDown : Action()
        object LeftUp : Action()
        object RightClick : Action()
        object HapticTick : Action()
        data class Move(val dx: Float, val dy: Float) : Action()
    }

    private enum class State { IDLE, PRESSED, DRAGGING, TAP_DRAG, LONG_PRESSED, MULTI }

    private var state = State.IDLE
    private var downAt = 0L
    /** Net displacement from the touch-down point: finger jitter that returns to the start must not count as travel. */
    private var netX = 0f
    private var netY = 0f
    private var pendingX = 0f
    private var pendingY = 0f
    private var moved = false
    private var tapDragMoved = false
    private var leftHeld = false
    private var longPressSent = false

    /** Up time / point of the last tap: a touch landing near it soon after starts a tap-drag. */
    private var tapAt = Long.MIN_VALUE
    private var tapX = 0f
    private var tapY = 0f

    fun down(timeMs: Long, x: Float, y: Float): List<Action> {
        downAt = timeMs
        netX = 0f
        netY = 0f
        pendingX = 0f
        pendingY = 0f
        moved = false
        tapDragMoved = false
        longPressSent = false

        val nearLastTap = tapAt != Long.MIN_VALUE &&
            timeMs - tapAt <= tapDragGapMs &&
            hypot((x - tapX).toDouble(), (y - tapY).toDouble()) <= tapDragRadiusPx
        return if (nearLastTap) {
            state = State.TAP_DRAG
            leftHeld = true
            listOf(Action.LeftDown)
        } else {
            state = State.PRESSED
            emptyList()
        }
    }

    fun move(dx: Float, dy: Float): List<Action> {
        when (state) {
            State.PRESSED -> {
                netX += dx
                netY += dy
                pendingX += dx
                pendingY += dy
                if (hypot(netX, netY) <= slopPx) return emptyList()
                moved = true
                state = State.DRAGGING
                val px = pendingX
                val py = pendingY
                pendingX = 0f
                pendingY = 0f
                return if (px == 0f && py == 0f) emptyList() else listOf(Action.Move(px, py))
            }
            State.DRAGGING -> return if (dx == 0f && dy == 0f) emptyList() else listOf(Action.Move(dx, dy))
            State.TAP_DRAG -> {
                netX += dx
                netY += dy
                if (hypot(netX, netY) > slopPx) tapDragMoved = true
                // The button is already down: every sample moves the pointer from the first one.
                return if (dx == 0f && dy == 0f) emptyList() else listOf(Action.Move(dx, dy))
            }
            else -> return emptyList()
        }
    }

    fun up(timeMs: Long, x: Float, y: Float): List<Action> {
        val out = ArrayList<Action>(2)
        var wasTap = false
        when (state) {
            State.PRESSED -> {
                val elapsed = timeMs - downAt
                if (!moved) {
                    if (elapsed < tapMs) {
                        out += Action.LeftClick
                        wasTap = true
                    } else if (elapsed >= longPressMs && !longPressSent) {
                        // The long-press timer was late: still one right click.
                        out += Action.RightClick
                        out += Action.HapticTick
                    }
                }
            }
            State.TAP_DRAG -> {
                leftHeld = false
                out += Action.LeftUp
                // A quick second touch that never moved is an ordinary second click.
                wasTap = !tapDragMoved
            }
            else -> Unit
        }
        if (wasTap) {
            tapAt = timeMs
            tapX = x
            tapY = y
        } else {
            tapAt = Long.MIN_VALUE
        }
        state = State.IDLE
        return out
    }

    /** Long-press timer from the view; fires the right click once at [longPressMs]. */
    fun tick(timeMs: Long): List<Action> {
        if (state != State.PRESSED || moved || longPressSent) return emptyList()
        if (timeMs - downAt < longPressMs) return emptyList()
        longPressSent = true
        state = State.LONG_PRESSED
        return listOf(Action.RightClick, Action.HapticTick)
    }

    /** A second finger landed: drop the pending long press and release a held left button. */
    fun secondFinger(): List<Action> {
        val out = ArrayList<Action>(1)
        if (leftHeld) {
            leftHeld = false
            out += Action.LeftUp
        }
        state = State.MULTI
        tapAt = Long.MIN_VALUE
        return out
    }

    /** Back to one finger after a multi-touch gesture: move the pointer, but a lift is not a click. */
    fun resumeSingle() {
        state = State.DRAGGING
        leftHeld = false
    }

    /** Cancel / pause / drawer / link loss: every down gets its up. */
    fun cancel(): List<Action> {
        val out = if (leftHeld) listOf<Action>(Action.LeftUp) else emptyList()
        leftHeld = false
        state = State.IDLE
        tapAt = Long.MIN_VALUE
        return out
    }

    companion object {
        const val TAP_MS = 250L
        const val TAP_DRAG_GAP_MS = 400L
        const val LONG_PRESS_MS = 500L
    }
}
