package com.virtuamouse.android

import com.virtuamouse.android.TouchpadGestures.Action
import com.virtuamouse.android.TouchpadGestures.Action.HapticTick
import com.virtuamouse.android.TouchpadGestures.Action.LeftClick
import com.virtuamouse.android.TouchpadGestures.Action.LeftDown
import com.virtuamouse.android.TouchpadGestures.Action.LeftUp
import com.virtuamouse.android.TouchpadGestures.Action.Move
import com.virtuamouse.android.TouchpadGestures.Action.RightClick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** One-finger touchpad state machine: taps, double taps, tap-drag, long press, cancel. */
class TouchpadGesturesTest {

    private fun gestures() = TouchpadGestures(slopPx = 10f, tapDragRadiusPx = 40f)

    private fun TouchpadGestures.tapAt(t: Long, x: Float = 100f, y: Float = 100f) {
        down(t, x, y)
        up(t + 80, x, y)
    }

    @Test
    fun shortTapIsOneLeftClick() {
        val g = gestures()
        assertTrue(g.down(0L, 100f, 100f).isEmpty())
        assertEquals(listOf<Action>(LeftClick), g.up(100L, 100f, 100f))
    }

    @Test
    fun slowPressWithoutMovingIsNotATap() {
        val g = gestures()
        g.down(0L, 100f, 100f)
        assertEquals(emptyList<Action>(), g.up(300L, 100f, 100f))
    }

    @Test
    fun doubleTapIsTwoClicks() {
        val g = gestures()
        g.tapAt(0L)
        assertEquals(listOf<Action>(LeftDown), g.down(200L, 102f, 100f))
        assertEquals(listOf<Action>(LeftUp), g.up(280L, 102f, 100f))
    }

    @Test
    fun tapDragHoldsLeftUntilLifted() {
        val g = gestures()
        g.tapAt(0L)
        assertEquals(listOf<Action>(LeftDown), g.down(220L, 100f, 100f))
        assertEquals(listOf<Action>(Move(4f, 0f)), g.move(4f, 0f))
        assertEquals(listOf<Action>(Move(20f, -3f)), g.move(20f, -3f))
        assertEquals(listOf<Action>(LeftUp), g.up(400L, 124f, 97f))
    }

    @Test
    fun secondTouchTooLateStartsANewTapNotADrag() {
        val g = gestures()
        g.tapAt(0L)
        // tapAt() lifts at 80 ms: 400 ms later is still a drag, 401 ms is a new tap.
        assertEquals(emptyList<Action>(), g.down(481L, 100f, 100f))
        assertEquals(listOf<Action>(LeftClick), g.up(550L, 100f, 100f))
    }

    @Test
    fun secondTouchTooFarIsANewTapNotADrag() {
        val g = gestures()
        g.tapAt(0L)
        assertEquals(emptyList<Action>(), g.down(200L, 300f, 100f))
        assertEquals(listOf<Action>(LeftClick), g.up(260L, 300f, 100f))
    }

    @Test
    fun longPressIsOneRightClickAndItsMovementIsIgnored() {
        val g = gestures()
        g.down(0L, 100f, 100f)
        assertEquals(emptyList<Action>(), g.tick(499L))
        assertEquals(listOf<Action>(RightClick, HapticTick), g.tick(500L))
        assertEquals(emptyList<Action>(), g.tick(900L))
        assertEquals(emptyList<Action>(), g.move(30f, 30f))
        assertEquals(emptyList<Action>(), g.up(1000L, 130f, 130f))
    }

    @Test
    fun jitterThatReturnsToTheStartIsStillATap() {
        val g = gestures()
        g.down(0L, 100f, 100f)
        repeat(20) { i -> assertEquals(emptyList<Action>(), g.move(if (i % 2 == 0) 3f else -3f, 0f)) }
        assertEquals(listOf<Action>(LeftClick), g.up(120L, 100f, 100f))
    }

    @Test
    fun movementBeforeTheLongPressMakesItADrag() {
        val g = gestures()
        g.down(0L, 100f, 100f)
        assertEquals(emptyList<Action>(), g.move(4f, 0f))
        assertEquals(listOf<Action>(Move(24f, 0f)), g.move(20f, 0f))
        assertEquals(emptyList<Action>(), g.tick(600L))
        assertEquals(emptyList<Action>(), g.up(700L, 124f, 100f))
    }

    @Test
    fun noLongPressWhileTapDragging() {
        val g = gestures()
        g.tapAt(0L)
        assertEquals(listOf<Action>(LeftDown), g.down(200L, 100f, 100f))
        assertEquals(emptyList<Action>(), g.tick(900L))
        assertEquals(listOf<Action>(LeftUp), g.up(1000L, 100f, 100f))
    }

    @Test
    fun secondFingerCancelsAPendingLongPress() {
        val g = gestures()
        g.down(0L, 100f, 100f)
        assertEquals(emptyList<Action>(), g.secondFinger())
        assertEquals(emptyList<Action>(), g.tick(600L))
        assertEquals(emptyList<Action>(), g.up(700L, 100f, 100f))
    }

    @Test
    fun secondFingerReleasesAHeldLeftButton() {
        val g = gestures()
        g.tapAt(0L)
        g.down(200L, 100f, 100f)
        assertEquals(listOf<Action>(LeftUp), g.secondFinger())
        assertEquals(emptyList<Action>(), g.up(300L, 100f, 100f))
    }

    @Test
    fun cancelReleasesAHeldButton() {
        val g = gestures()
        g.tapAt(0L)
        g.down(200L, 100f, 100f)
        assertEquals(listOf<Action>(LeftUp), g.cancel())
        assertEquals(emptyList<Action>(), g.cancel())
    }

    @Test
    fun movementBeyondThreeDpStartsMovingButStaysTapUntilTheOriginalSlop() {
        val g = TouchpadGestures(slopPx = 10f, tapDragRadiusPx = 40f, moveSlopPx = 3f)
        g.down(0L, 100f, 100f)
        assertEquals(listOf<Action>(Move(4f, 0f)), g.move(4f, 0f))
        assertEquals(listOf<Action>(LeftClick), g.up(100L, 104f, 100f))
    }

    @Test
    fun movementPastTheOriginalSlopBecomesADragNotATap() {
        val g = TouchpadGestures(slopPx = 10f, tapDragRadiusPx = 40f, moveSlopPx = 3f)
        g.down(0L, 100f, 100f)
        assertEquals(listOf<Action>(Move(4f, 0f)), g.move(4f, 0f))
        assertEquals(listOf<Action>(Move(7f, 0f)), g.move(7f, 0f))
        assertEquals(emptyList<Action>(), g.up(900L, 111f, 100f))
    }

    @Test
    fun cancelDoesNotClick() {
        val g = gestures()
        g.down(0L, 100f, 100f)
        assertEquals(emptyList<Action>(), g.cancel())
    }
}
