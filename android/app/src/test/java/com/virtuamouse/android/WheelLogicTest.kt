package com.virtuamouse.android

import com.virtuamouse.android.WheelLogic.Action
import com.virtuamouse.android.WheelLogic.Action.HapticTick
import com.virtuamouse.android.WheelLogic.Action.MiddleDown
import com.virtuamouse.android.WheelLogic.Action.MiddleUp
import com.virtuamouse.android.WheelLogic.Action.Scroll
import org.junit.Assert.assertEquals
import org.junit.Test

/** Virtual wheel logic: notches, carried remainder, tap / hold = middle, scroll never sends middle. */
class WheelLogicTest {

    private fun wheel() = WheelLogic(notchPx = 18f, slopPx = 8f)

    @Test
    fun oneNotchPer18dpInTheNaturalDirection() {
        val w = wheel()
        w.down(0L)
        assertEquals(listOf<Action>(Scroll(120), HapticTick), w.move(18f))
        assertEquals(listOf<Action>(Scroll(-120), HapticTick), w.move(-18f))
    }

    @Test
    fun smallDragsAccumulateTheirRemainder() {
        val w = wheel()
        w.down(0L)
        assertEquals(emptyList<Action>(), w.move(10f))
        assertEquals(listOf<Action>(Scroll(120), HapticTick), w.move(8f))
        // The remainder (0 here) keeps carrying: 9 dp twice is one notch.
        assertEquals(emptyList<Action>(), w.move(9f))
        assertEquals(listOf<Action>(Scroll(120), HapticTick), w.move(9f))
    }

    @Test
    fun tapIsAMiddleClick() {
        val w = wheel()
        w.down(0L)
        assertEquals(listOf<Action>(MiddleDown, MiddleUp), w.up(120L))
    }

    @Test
    fun holdIsAMiddleButtonUntilRelease() {
        val w = wheel()
        w.down(0L)
        assertEquals(emptyList<Action>(), w.tick(299L))
        assertEquals(listOf<Action>(MiddleDown), w.tick(300L))
        assertEquals(listOf<Action>(MiddleUp), w.up(800L))
    }

    @Test
    fun aScrollNeverSendsMiddle() {
        val w = wheel()
        w.down(0L)
        assertEquals(listOf<Action>(Scroll(120), HapticTick), w.move(20f))
        assertEquals(emptyList<Action>(), w.tick(900L))
        assertEquals(emptyList<Action>(), w.up(1000L))
    }

    @Test
    fun cancelReleasesAHeldMiddle() {
        val w = wheel()
        w.down(0L)
        w.tick(300L)
        assertEquals(listOf<Action>(MiddleUp), w.cancel())
        assertEquals(emptyList<Action>(), w.cancel())
    }
}
