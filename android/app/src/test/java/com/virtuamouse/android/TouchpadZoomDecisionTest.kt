package com.virtuamouse.android

import com.virtuamouse.android.TwoFingerDecision.Kind
import org.junit.Assert.assertEquals
import org.junit.Test

/** Two-finger zoom / scroll decision: easy zoom entry, scroll fallback, locked for the whole gesture. */
class TouchpadZoomDecisionTest {

    @Test
    fun smallPinchChoosesZoomAndKeepsIt() {
        val d = TwoFingerDecision(zoomStartPx = 5f, scrollStartPx = 10f)
        assertEquals(Kind.UNDECIDED, d.update(0.5f, 0.2f, 0f))
        assertEquals(Kind.ZOOM, d.update(5f, 0.5f, 0f))
        assertEquals("locked for the gesture", Kind.ZOOM, d.update(-40f, 20f, 20f))
    }

    @Test
    fun parallelDragChoosesScrollOnceItTravelsTheSlop() {
        val d = TwoFingerDecision(zoomStartPx = 5f, scrollStartPx = 10f)
        assertEquals(Kind.UNDECIDED, d.update(0f, 6f, 0f))
        assertEquals(Kind.SCROLL, d.update(0f, 5f, 0f))
        assertEquals("locked for the gesture", Kind.SCROLL, d.update(30f, 0f, 0f))
    }

    @Test
    fun spanChangeSmallAgainstTravelDoesNotStealAZoomFromScroll() {
        val d = TwoFingerDecision(zoomStartPx = 5f, scrollStartPx = 10f)
        assertEquals(Kind.UNDECIDED, d.update(3f, 8f, 0f))
        // Span 6 >= 5 but less than 60 % of the 11 px midpoint travel: still scroll.
        assertEquals(Kind.SCROLL, d.update(3f, 3f, 0f))
    }
}
