package com.virtuamouse.android.gesture

import com.virtuamouse.android.ActionKind
import com.virtuamouse.android.GestureDisplay
import com.virtuamouse.android.gesture.GestureEngineTest.Ev
import com.virtuamouse.android.gesture.GestureEngineTest.Rig
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The thumb-index pinch as the left button (click, double click, drag, right click) and the two-hand pinch. */
class PinchGestureTest {

    private fun cfg(
        pinchClick: Boolean = true,
        pinchRight: Boolean = true,
        doublePinchMs: Int = 400,
        twoHand: Boolean = true,
        target: TwoHandTarget = TwoHandTarget.ZOOM,
    ) = GestureConfig(
        pinchClickEnabled = pinchClick, pinchRightClickEnabled = pinchRight, doublePinchMs = doublePinchMs,
        twoHandPinchEnabled = twoHand, twoHandTarget = target, imageAspect = SyntheticHand.ASPECT,
    )

    private fun open(cx: Double = 0.5, cy: Double = 0.5, left: Boolean = false) =
        SyntheticHand.spec(Pose.OPEN_PALM, cx = cx, cy = cy, left = left)

    private fun pinched(gap: Double, cx: Double = 0.5, cy: Double = 0.5, left: Boolean = false) =
        open(cx, cy, left).copy(pinchWith = 1, pinchGap = gap)

    /** Every button-down is followed by its up, per button, in order. */
    private fun assertBalanced(r: Rig) {
        val down = booleanArrayOf(false, false)
        for (e in r.events) if (e is Ev.Btn) {
            assertTrue("double ${if (e.down) "down" else "up"} of button ${e.button}", down[e.button] != e.down)
            down[e.button] = e.down
        }
        assertFalse("left button left down", down[0])
        assertFalse("right button left down", down[1])
    }

    private fun downs(r: Rig, button: Int) = r.buttons().count { it.button == button && it.down }

    private fun closeThenHold(r: Rig, cx: Double = 0.5, holdMs: Long) {
        r.run(120) { p -> pinched(0.6 - 0.55 * p, cx) }
        r.hold(pinched(0.05, cx), holdMs)
    }

    private fun pinchOnce(r: Rig) {
        r.run(90) { p -> pinched(0.6 - 0.55 * p) }
        r.hold(pinched(0.05), 60)
        r.run(90) { p -> pinched(0.05 + 0.55 * p) }
    }

    // ---- one hand: pending, click, drag, right click ----

    @Test fun aShortPinchIsALeftClickOnRelease() {
        val r = Rig(cfg())
        r.hold(open(), 600)
        val m = r.mark()
        closeThenHold(r, holdMs = 200)
        assertTrue("nothing while closed", r.buttons(m).isEmpty())
        r.run(120) { p -> pinched(0.05 + 0.55 * p) }
        r.hold(open(), 400)
        assertEquals(listOf(0 to true, 0 to false), r.buttons(m).map { it.button to it.down })
        assertEquals(Special.CLICK, r.engine.state.special)
        assertBalanced(r)
    }

    @Test fun pinchAndMoveIsALeftDragThatStartsAtTheFrozenPoint() {
        val r = Rig(cfg())
        r.hold(open(), 600)
        val m = r.mark()
        closeThenHold(r, holdMs = 100)
        assertTrue("still pending", r.buttons(m).isEmpty())
        r.run(600) { p -> pinched(0.05, cx = 0.5 - 0.15 * p) } // hand moves toward the left of the image = cursor to the right
        val downAt = r.events.indexOfFirst { it is Ev.Btn && it.down }
        assertTrue(downAt >= m)
        val (bx, by) = r.net(m, downAt)
        assertTrue("moved before the button went down: $bx,$by", abs(bx) <= 3 && abs(by) <= 3)
        val (dx, dy) = r.net(downAt)
        assertTrue("drag moves $dx,$dy", dx > 100 && abs(dy) < dx / 4)
        assertTrue(r.engine.state.dragging)
        assertEquals("Drag", r.engine.state.label)
        r.hold(pinched(0.05, cx = 0.35), 200)
        assertEquals("still down while the pinch is closed", 1, r.buttons(m).size)
        r.run(120) { p -> pinched(0.05 + 0.55 * p, cx = 0.35) }
        r.hold(open(cx = 0.35), 500)
        assertEquals(listOf(0 to true, 0 to false), r.buttons(m).map { it.button to it.down })
        assertFalse(r.engine.state.dragging)
        assertBalanced(r)
    }

    @Test fun aSmallMovementWhilePinchedIsStillAClick() {
        val r = Rig(cfg())
        r.hold(open(), 600)
        val m = r.mark()
        r.run(120) { p -> pinched(0.6 - 0.55 * p, 0.5 + 0.008 * p) }
        r.hold(pinched(0.05, 0.508), 200)
        r.run(120) { p -> pinched(0.05 + 0.55 * p, 0.508 - 0.008 * p) }
        r.hold(open(), 400)
        assertEquals(listOf(0 to true, 0 to false), r.buttons(m).map { it.button to it.down })
        assertEquals(Special.CLICK, r.engine.state.special)
    }

    @Test fun heldStillIsARightClickWhenTheSwitchIsOn() {
        val r = Rig(cfg())
        r.hold(open(), 600)
        val m = r.mark()
        closeThenHold(r, holdMs = 300)
        assertTrue("not before 500 ms", r.buttons(m).isEmpty())
        r.hold(pinched(0.05), 400)
        assertEquals(listOf(1 to true, 1 to false), r.buttons(m).map { it.button to it.down })
        r.run(120) { p -> pinched(0.05 + 0.55 * p) }
        r.hold(open(), 600)
        assertEquals("nothing on release", 1, downs(r, 1))
        assertEquals(0, downs(r, 0))
        assertBalanced(r)
    }

    @Test fun heldStillDoesNothingUntilReleaseWhenTheSwitchIsOff() {
        val r = Rig(cfg(pinchRight = false))
        r.hold(open(), 600)
        val m = r.mark()
        closeThenHold(r, holdMs = 1500)
        assertTrue("waiting, nothing sent", r.buttons(m).isEmpty())
        r.run(120) { p -> pinched(0.05 + 0.55 * p) }
        r.hold(open(), 400)
        assertEquals(listOf(0 to true, 0 to false), r.buttons(m).map { it.button to it.down })

        // after a long wait, moving is still a drag
        val q = Rig(cfg(pinchRight = false))
        q.hold(open(), 600)
        closeThenHold(q, holdMs = 1200)
        q.run(500) { p -> pinched(0.05, cx = 0.5 - 0.1 * p) }
        assertTrue(q.engine.state.dragging)
        q.run(120) { p -> pinched(0.05 + 0.55 * p, cx = 0.4) }
        q.hold(open(cx = 0.4), 400)
        assertEquals(1, downs(q, 0))
        assertBalanced(q)
    }

    @Test fun movingFirstThenWaitingNeverSendsARightClick() {
        val r = Rig(cfg())
        r.hold(open(), 600)
        closeThenHold(r, holdMs = 100)
        r.run(400) { p -> pinched(0.05, cx = 0.5 - 0.1 * p) }
        r.hold(pinched(0.05, 0.4), 1500)
        r.run(120) { p -> pinched(0.05 + 0.55 * p, cx = 0.4) }
        r.hold(open(0.4), 400)
        assertEquals(0, downs(r, 1))
        assertEquals(1, downs(r, 0))
        assertBalanced(r)
    }

    // ---- double pinch ----

    /** Two quick pinches [gapMs] apart: the time between the two clicks and what the engine shows afterwards. */
    private fun twoPinches(doublePinchMs: Int, gapMs: Long): Pair<Long, Special> {
        val r = Rig(cfg(doublePinchMs = doublePinchMs))
        r.hold(open(), 600)
        pinchOnce(r)
        r.hold(open(), gapMs)
        pinchOnce(r)
        r.hold(open(), 100)
        val clicks = r.buttons().filter { it.down }
        assertEquals(2, clicks.size)
        assertBalanced(r)
        return (clicks[1].at - clicks[0].at) to r.engine.state.special
    }

    @Test fun twoPinchesInsideTheConfiguredIntervalAreADoubleClick() {
        val (interval, special) = twoPinches(doublePinchMs = 800, gapMs = 300)
        assertTrue("interval $interval", interval in 300..800)
        assertEquals(Special.DOUBLE_CLICK, special)
    }

    @Test fun twoPinchesOutsideTheConfiguredIntervalAreTwoSingleClicks() {
        val (interval, special) = twoPinches(doublePinchMs = 200, gapMs = 300)
        assertTrue("interval $interval", interval > 200)
        assertEquals(Special.CLICK, special)
        // the same two pinches are a double click as soon as the interval allows it
        assertEquals(Special.DOUBLE_CLICK, twoPinches(doublePinchMs = 800, gapMs = 300).second)
        // and a long pause is never one
        val (longInterval, longSpecial) = twoPinches(doublePinchMs = 800, gapMs = 1200)
        assertTrue("interval $longInterval", longInterval > 800)
        assertEquals(Special.CLICK, longSpecial)
    }

    @Test fun theSecondPinchOfADoubleClickLandsOnTheSpotOfTheFirst() {
        val r = Rig(cfg(doublePinchMs = 800))
        r.hold(open(), 600)
        val m = r.mark()
        pinchOnce(r)
        r.run(300) { p -> open(0.5 + 0.01 * p) } // the hand drifts a little between the pinches
        r.hold(open(0.51), 100)
        pinchOnce(r)
        r.hold(open(0.51), 400)
        assertEquals(Special.DOUBLE_CLICK, r.engine.state.special)
        val (x, y) = r.net(m)
        assertTrue("net $x,$y", abs(x) <= 3 && abs(y) <= 3)
    }

    // ---- two hands pinching ----

    private fun pinchPair(gap: Double, closeGap: Double = 0.05) =
        listOf(pinched(closeGap, cx = 0.5 - gap / 2, left = true), pinched(closeGap, cx = 0.5 + gap / 2))

    private val MEET = 0.14

    private fun openPair(gap: Double) = listOf(open(0.5 - gap / 2, left = true), open(0.5 + gap / 2))

    /** Distance between the two pinch points, the way the engine measures it (aspect-corrected). */
    private fun pinchGap(specs: List<HandSpec>): Double {
        val (a, b) = specs.map { SyntheticHand.frame(it) }
        fun mid(f: HandFrame, axis: Int) = if (axis == 0) (f.image[4].x + f.image[8].x) / 2.0 else (f.image[4].y + f.image[8].y) / 2.0
        return hypot((mid(a, 0) - mid(b, 0)) * SyntheticHand.ASPECT, mid(a, 1) - mid(b, 1))
    }

    /** About one 120-unit step per 8 % change of the distance. */
    private fun expectedUnits(from: List<HandSpec>, to: List<HandSpec>) = 120.0 * ln(pinchGap(to) / pinchGap(from)) / ln(1.08)

    /** Both hands open, then pinching (non-dominant first), then the gap goes from [from] to [to]; returns the rig. */
    private fun twoHandRun(config: GestureConfig, from: Double, to: Double): Rig {
        val r = Rig(config)
        val leftCx = 0.5 - from / 2
        val rightCx = 0.5 + from / 2
        // Both hands open
        r.runHands(500) { listOf(open(leftCx, left = true), open(rightCx)) }
        // Non-dominant (right, index 1) closes first
        r.runHands(66) { p -> listOf(open(leftCx, left = true), pinched(0.6 - 0.55 * p, rightCx)) }
        r.runHands(300) { listOf(open(leftCx, left = true), pinched(0.05, rightCx)) }
        // Then dominant (left, index 0) closes
        r.runHands(66) { p -> listOf(pinched(0.6 - 0.55 * p, leftCx, left = true), pinched(0.05, rightCx)) }
        r.runHands(300) { pinchPair(from) }
        // Move hands
        r.runHands(600) { p -> pinchPair(from + (to - from) * p) }
        r.runHands(500) { pinchPair(to) }
        return r
    }

    private fun assertUnits(expected: Double, actual: Int) =
        assertTrue("expected about $expected units, got $actual", abs(actual - expected) <= 0.12 * abs(expected) + 12)

    @Test fun handsApartZoomInAndCloserZoomOutWithTheExpectedStepCount() {
        val apart = twoHandRun(cfg(), from = 0.3, to = 0.5)
        val total = apart.zooms().sumOf { it.delta }
        assertTrue(apart.zooms().all { it.delta > -5 }) // no flicker the other way
        assertUnits(expectedUnits(pinchPair(0.3), pinchPair(0.5)), total)
        assertTrue("more than a few steps: $total", total > 120)
        assertEquals(TwoHandTarget.ZOOM, apart.engine.state.twoHand)
        assertEquals("Zoom", apart.engine.state.label)
        assertEquals(0, downs(apart, 0) + downs(apart, 1))
        assertTrue(apart.scrolls().isEmpty())

        val closer = twoHandRun(cfg(), from = 0.5, to = 0.3)
        val back = closer.zooms().sumOf { it.delta }
        assertUnits(expectedUnits(pinchPair(0.5), pinchPair(0.3)), back)
        assertTrue("negative: $back", back < -120)
    }

    @Test fun theCursorStaysPutAndReleasingEndsTheModeWithoutAClick() {
        val r = twoHandRun(cfg(), from = 0.3, to = 0.45)
        val m = r.mark()
        r.runHands(120) { p -> pinchPair(0.45, 0.05 + 0.55 * p) } // both pinches open
        r.runHands(500) { openPair(0.45) }
        assertNull(r.engine.state.twoHand)
        assertTrue("no click when the pinches open", r.buttons().isEmpty())
        val (x, y) = r.net()
        assertTrue("net $x,$y", abs(x) <= 3 && abs(y) <= 3)
        assertTrue("release nudge ${r.zooms(m).sumOf { abs(it.delta) }}", r.zooms(m).sumOf { abs(it.delta) } < 120)
    }

    @Test fun oneReleasedPinchEndsTheModeAndTheOtherOneDoesNotClick() {
        val r = twoHandRun(cfg(), from = 0.3, to = 0.4)
        val zoomsBefore = r.zooms().size
        r.runHands(120) { p -> listOf(pinchPair(0.4)[0], pinched(0.05 + 0.55 * p, cx = 0.7)) } // right hand opens
        r.runHands(800) { listOf(pinchPair(0.4)[0], open(0.7)) }
        assertNull(r.engine.state.twoHand)
        r.runHands(600) { p -> listOf(pinched(0.05, cx = 0.3 - 0.1 * p, left = true), open(0.7)) } // the rest of the pinch is spent
        r.runHands(120) { p -> listOf(pinched(0.05 + 0.55 * p, cx = 0.2, left = true), open(0.7)) }
        r.runHands(500) { listOf(open(0.2, left = true), open(0.7)) }
        assertTrue("no more zoom after the mode ended", r.zooms().size - zoomsBefore <= 3)
        assertTrue(r.buttons().isEmpty())
    }

    @Test fun theThreeOutputTargets() {
        val zoom = twoHandRun(cfg(target = TwoHandTarget.ZOOM), from = 0.3, to = 0.5)
        assertTrue(zoom.zooms().isNotEmpty() && zoom.scrolls().isEmpty())

        val scroll = twoHandRun(cfg(target = TwoHandTarget.SCROLL), from = 0.3, to = 0.5)
        assertTrue(scroll.zooms().isEmpty())
        assertTrue(scroll.scrolls().all { it.horizontal == 0 })
        assertUnits(expectedUnits(pinchPair(0.3), pinchPair(0.5)), scroll.scrolls().sumOf { it.vertical })
        assertEquals("Scroll", scroll.engine.state.label)

        val horizontal = twoHandRun(cfg(target = TwoHandTarget.HSCROLL), from = 0.3, to = 0.5)
        assertTrue(horizontal.zooms().isEmpty())
        assertTrue(horizontal.scrolls().all { it.vertical == 0 })
        assertUnits(expectedUnits(pinchPair(0.3), pinchPair(0.5)), horizontal.scrolls().sumOf { it.horizontal })
        assertEquals("Horizontal scroll", horizontal.engine.state.label)

        val shrink = twoHandRun(cfg(target = TwoHandTarget.SCROLL), from = 0.5, to = 0.3)
        assertTrue(shrink.scrolls().sumOf { it.vertical } < -120)
    }

    @Test fun aOneHandDragContinuesWhenSecondHandPinches_DominantPinchedFirst() {
        // Dominant (right) hand pinches and drags first, then non-dominant (left) pinches.
        // With new logic, drag should continue, no zoom mode starts.
        val r = Rig(cfg())
        r.hold(open(0.3), 500)
        r.run(120) { p -> pinched(0.6 - 0.55 * p, 0.3) }
        r.hold(pinched(0.05, 0.3), 100)
        r.run(500) { p -> pinched(0.05, cx = 0.3 + 0.1 * p) } // the drag
        assertTrue(r.engine.state.dragging)
        assertEquals(1, downs(r, 0))
        r.hold(pinched(0.05, 0.4), open(0.8, left = true), 400)
        assertTrue("second hand only watching: the drag goes on", r.engine.state.dragging)
        // the second hand pinches, but dominant pinched first -> no two-hand mode
        r.runHands(66) { p -> listOf(pinched(0.05, 0.4), pinched(0.6 - 0.55 * p, 0.8, left = true)) }
        r.runHands(300) { listOf(pinched(0.05, 0.4), pinched(0.05, 0.8, left = true)) }
        // Drag should still be active, no left up, no zoom
        assertTrue("drag continues", r.engine.state.dragging)
        assertEquals(1, downs(r, 0)) // still only the initial drag down
        assertTrue("no zoom", r.zooms().isEmpty())
        // Continue drag with both hands pinched
        r.runHands(500) { p -> listOf(pinched(0.05, 0.4), pinched(0.05, 0.8 + 0.15 * p, left = true)) }
        r.runHands(300) { listOf(pinched(0.05, 0.4), pinched(0.05, 0.95, left = true)) }
        // Release both
        r.runHands(120) { p -> listOf(pinched(0.05 + 0.55 * p, 0.4), pinched(0.05 + 0.55 * p, 0.95, left = true)) }
        r.runHands(400) { listOf(open(0.4), open(0.95, left = true)) }
        assertBalanced(r)
        assertEquals("drag released, no click", 1, downs(r, 0))
    }

    @Test fun minimizeNeverFiresInTwoHandMode() {
        // both hands pinch with the thumb tips on top of each other (thumbs within 0.35 hand sizes at a palm distance of 0.14)
        val together = Rig(cfg(twoHand = false))
        together.runHands(2000) { pinchPair(MEET) }
        assertEquals("the shape is a minimize without the two-hand pinch", 1, together.windows().size)

        val r = Rig(cfg())
        r.runHands(500) { openPair(0.5) }
        // Non-dominant (right) closes first
        r.runHands(66) { p -> listOf(open(0.5 - MEET / 2, left = true), pinched(0.6 - 0.55 * p, 0.5 + MEET / 2)) }
        r.runHands(300) { listOf(open(0.5 - MEET / 2, left = true), pinched(0.05, 0.5 + MEET / 2)) }
        // Then dominant (left) closes
        r.runHands(66) { p -> listOf(pinched(0.6 - 0.55 * p, 0.5 - MEET / 2, left = true), pinched(0.05, 0.5 + MEET / 2)) }
        r.runHands(2000) { pinchPair(MEET) }
        assertTrue(r.windows().isEmpty())
        assertNotNull(r.engine.state.twoHand)
        // one pinch opens while the thumbs are still together: still nothing
        r.runHands(1500) { listOf(pinchPair(MEET)[0], open(0.5 + MEET / 2)) }
        assertTrue(r.windows().isEmpty())
    }

    @Test fun theTwoHandPinchHasItsOwnSwitch() {
        val r = twoHandRun(cfg(twoHand = false), from = 0.3, to = 0.5)
        assertTrue(r.zooms().isEmpty() && r.scrolls().isEmpty())
        assertNull(r.engine.state.twoHand)
        r.runHands(120) { p -> pinchPair(0.5, 0.05 + 0.55 * p) }
        r.runHands(400) { openPair(0.5) }
        assertBalanced(r)
    }

    // ---- every down gets its up ----

    private fun startPinchDrag(r: Rig) {
        r.hold(open(), 500)
        closeThenHold(r, holdMs = 100)
        r.run(400) { p -> pinched(0.05, cx = 0.5 - 0.1 * p) }
        assertTrue(r.engine.state.dragging)
    }

    @Test fun aPinchDragIsReleasedWhenTheHandIsLostForMoreThan400ms() {
        val r = Rig(cfg())
        startPinchDrag(r)
        r.loseFor(200)
        assertEquals("a short dropout keeps the drag", 1, r.buttons().size)
        r.hold(pinched(0.05, 0.4), 200)
        assertTrue(r.engine.state.dragging)
        r.loseFor(600)
        assertEquals(listOf(true, false), r.buttons().map { it.down })
        assertFalse(r.engine.state.dragging)
        r.hold(open(0.4), 500)
        assertBalanced(r)
        assertEquals(1, downs(r, 0))
    }

    @Test fun aPinchDragIsReleasedByResetAndWhenThePinchSwitchGoesOff() {
        val r = Rig(cfg())
        startPinchDrag(r)
        r.engine.reset()
        assertEquals(listOf(true, false), r.buttons().map { it.down })
        assertFalse(r.engine.state.dragging)

        val q = Rig(cfg())
        startPinchDrag(q)
        q.config(cfg(pinchClick = false))
        assertEquals(listOf(true, false), q.buttons().map { it.down })
        q.hold(pinched(0.05, 0.4), 300)
        q.hold(open(0.4), 400)
        assertEquals("nothing after the switch went off", 1, downs(q, 0))
        assertBalanced(q)
    }

    @Test fun thePinchDragNeedsTheClickSwitch() {
        val r = Rig(cfg(pinchClick = false))
        r.hold(open(), 500)
        closeThenHold(r, holdMs = 100)
        r.run(500) { p -> pinched(0.05, cx = 0.5 - 0.1 * p) }
        r.run(120) { p -> pinched(0.05 + 0.55 * p, cx = 0.4) }
        r.hold(open(0.4), 400)
        assertTrue(r.buttons().isEmpty())
        assertFalse(r.engine.state.dragging)
    }

    // ---- what the screen shows ----

    @Test fun theScreenShowsZoomScrollAndHorizontalScroll() {
        fun action(target: TwoHandTarget?) = GestureDisplay.actionOf(
            EngineState(Pose.OPEN_PALM, Pose.OPEN_PALM, false, true, FloatArray(5), "", Special.NONE, 0, target), false,
        )
        assertEquals(ActionKind.ZOOM, action(TwoHandTarget.ZOOM))
        assertEquals(ActionKind.SCROLL, action(TwoHandTarget.SCROLL))
        assertEquals(ActionKind.HSCROLL, action(TwoHandTarget.HSCROLL))
        assertEquals(ActionKind.MOVE, action(null))
        assertEquals(listOf("Zoom", "Scroll", "Horizontal scroll"), listOf(ActionKind.ZOOM, ActionKind.SCROLL, ActionKind.HSCROLL).map { it.title })
    }

    // ---- Fix 1: two-hand pinch must start only when NON-dominant hand pinches first ----

    /** Two-hand pinch where the non-dominant (right) hand closes first, then the dominant (left) hand. */
    private fun twoHandRunNonDomFirst(config: GestureConfig, from: Double, to: Double): Rig {
        val r = Rig(config)
        val leftCx = 0.5 - from / 2
        val rightCx = 0.5 + from / 2
        // Both hands open
        r.runHands(500) { listOf(open(leftCx, left = true), open(rightCx)) }
        // Non-dominant (right, index 1) closes first
        r.runHands(66) { p -> listOf(open(leftCx, left = true), pinched(0.6 - 0.55 * p, rightCx)) }
        r.runHands(300) { listOf(open(leftCx, left = true), pinched(0.05, rightCx)) }
        // Then dominant (left, index 0) closes
        r.runHands(66) { p -> listOf(pinched(0.6 - 0.55 * p, leftCx, left = true), pinched(0.05, rightCx)) }
        r.runHands(300) { pinchPair(from) }
        // Move hands
        r.runHands(600) { p -> pinchPair(from + (to - from) * p) }
        r.runHands(500) { pinchPair(to) }
        return r
    }

    /** Two-hand pinch where the dominant (left) hand closes first, then the non-dominant (right) hand. */
    private fun twoHandRunDomFirst(config: GestureConfig, from: Double, to: Double): Rig {
        val r = Rig(config)
        val leftCx = 0.5 - from / 2
        val rightCx = 0.5 + from / 2
        // Both hands open
        r.runHands(500) { listOf(open(leftCx, left = true), open(rightCx)) }
        // Dominant (left, index 0) closes first
        r.runHands(66) { p -> listOf(pinched(0.6 - 0.55 * p, leftCx, left = true), open(rightCx)) }
        r.runHands(300) { listOf(pinched(0.05, leftCx, left = true), open(rightCx)) }
        // Then non-dominant (right, index 1) closes
        r.runHands(66) { p -> listOf(pinched(0.05, leftCx, left = true), pinched(0.6 - 0.55 * p, rightCx)) }
        r.runHands(300) { pinchPair(from) }
        // Move hands
        r.runHands(600) { p -> pinchPair(from + (to - from) * p) }
        r.runHands(500) { pinchPair(to) }
        return r
    }

    @Test fun dominantPinchClosesFirstThenOtherPinches_NoTwoHandMode_LeftClickOnRelease() {
        // Dominant (left) pinches first (short pinch = click), then non-dominant (right) pinches -> stays one-hand pinch, gives click on release
        val r = Rig(cfg())
        val leftCx = 0.35
        val rightCx = 0.65
        // Both hands open
        r.runHands(500) { listOf(open(leftCx, left = true), open(rightCx)) }
        // Dominant (left) pinches first (short pinch)
        r.runHands(66) { p -> listOf(pinched(0.6 - 0.55 * p, leftCx, left = true), open(rightCx)) }
        r.hold(pinched(0.05, leftCx, left = true), open(rightCx), 100)
        r.runHands(66) { p -> listOf(pinched(0.05 + 0.55 * p, leftCx, left = true), open(rightCx)) }
        // Then non-dominant (right) pinches (after dominant already released)
        r.runHands(66) { p -> listOf(open(leftCx, left = true), pinched(0.6 - 0.55 * p, rightCx)) }
        r.hold(open(leftCx, left = true), pinched(0.05, rightCx), 200)
        r.runHands(66) { p -> listOf(open(leftCx, left = true), pinched(0.05 + 0.55 * p, rightCx)) }
        r.runHands(500) { listOf(open(leftCx, left = true), open(rightCx)) }
        // Should NOT have entered two-hand mode
        assertNull(r.engine.state.twoHand)
        // Should have a left click (from the dominant pinch releasing)
        assertEquals(1, downs(r, 0))
        assertEquals(0, downs(r, 1))
        assertTrue(r.zooms().isEmpty())
        assertBalanced(r)
    }

    @Test fun nonDominantPinchClosesFirstThenDominantPinch_TwoHandModeStarts_NoClick() {
        // Non-dominant (right) pinches first, then dominant (left) pinches -> two-hand zoom starts, no click
        val r = twoHandRunNonDomFirst(cfg(), from = 0.3, to = 0.5)
        // Should have entered two-hand mode
        assertNotNull(r.engine.state.twoHand)
        assertEquals(TwoHandTarget.ZOOM, r.engine.state.twoHand)
        // No left click from the dominant pinch
        assertEquals(0, downs(r, 0))
        assertEquals(0, downs(r, 1))
        assertTrue(r.zooms().isNotEmpty())
        assertBalanced(r)
    }

    // ---- Fix 2: pinch threshold changes and FIST/claw pinch ----

    @Test fun pinchRatio027NowTriggersPinch() {
        // With new thresholds (CLOSED_AT=0.30, OPEN_AT=0.42), ratio 0.27 should trigger a pinch
        val r = Rig(cfg())
        r.hold(open(), 600)
        val m = r.mark()
        // Close to 0.27 (was 0.26 before, which was ignored)
        r.run(120) { p -> pinched(0.6 - 0.33 * p) } // ends at 0.27
        r.hold(pinched(0.27), 200)
        r.run(120) { p -> pinched(0.27 + 0.33 * p) }
        r.hold(open(), 600)
        // Should register as a click (pinch closed and opened)
        assertEquals(1, downs(r, 0))
        assertBalanced(r)
    }

    @Test fun clawPinchWithFistClassificationIsAccepted() {
        // A hand classified as FIST but with thumb tip closer to index tip than to index PIP
        // should be accepted as a pinch (claw pinch)
        val r = Rig(cfg())
        r.hold(open(), 600)
        val m = r.mark()
        // Create a FIST pose but with pinch gap small (claw pinch)
        // thumbOut=false makes it a fist, but pinchWith=1, pinchGap=0.05 makes thumb touch index
        val clawFist = SyntheticHand.spec(Pose.FIST, thumbOut = false).copy(pinchWith = 1, pinchGap = 0.05)
        r.hold(clawFist, 200)
        r.hold(open(), 600)
        // Should register as a click (pinch accepted despite FIST classification)
        assertEquals(1, downs(r, 0))
        assertBalanced(r)
    }

    @Test fun realFistStillBlocksPinch() {
        // A real fist (thumb over middle phalanges, dist(4,8) >= dist(4,6)) should still block pinch
        val r = Rig(cfg())
        r.hold(open(), 600)
        val m = r.mark()
        // Normal fist without pinch
        r.hold(SyntheticHand.spec(Pose.FIST, thumbOut = false), 800)
        r.hold(open(), 400)
        assertTrue(r.buttons().isEmpty())
        assertBalanced(r)
    }

    // ---- Update existing two-hand tests to have non-dominant hand close first ----

    @Test fun handsApartZoomInAndCloserZoomOutWithExpectedStepCount_NonDomFirst() {
        val apart = twoHandRunNonDomFirst(cfg(), from = 0.3, to = 0.5)
        val total = apart.zooms().sumOf { it.delta }
        assertTrue(apart.zooms().all { it.delta > -5 })
        assertUnits(expectedUnits(pinchPair(0.3), pinchPair(0.5)), total)
        assertTrue("more than a few steps: $total", total > 120)
        assertEquals(TwoHandTarget.ZOOM, apart.engine.state.twoHand)
        assertEquals("Zoom", apart.engine.state.label)
        assertEquals(0, downs(apart, 0) + downs(apart, 1))
        assertTrue(apart.scrolls().isEmpty())

        val closer = twoHandRunNonDomFirst(cfg(), from = 0.5, to = 0.3)
        val back = closer.zooms().sumOf { it.delta }
        assertUnits(expectedUnits(pinchPair(0.5), pinchPair(0.3)), back)
        assertTrue("negative: $back", back < -120)
    }

    @Test fun theCursorStaysPutAndReleasingEndsTheModeWithoutAClick_NonDomFirst() {
        val r = twoHandRunNonDomFirst(cfg(), from = 0.3, to = 0.45)
        val m = r.mark()
        r.runHands(120) { p -> pinchPair(0.45, 0.05 + 0.55 * p) }
        r.runHands(500) { openPair(0.45) }
        assertNull(r.engine.state.twoHand)
        assertTrue("no click when the pinches open", r.buttons().isEmpty())
        val (x, y) = r.net()
        assertTrue("net $x,$y", abs(x) <= 3 && abs(y) <= 3)
        assertTrue("release nudge ${r.zooms(m).sumOf { abs(it.delta) }}", r.zooms(m).sumOf { abs(it.delta) } < 120)
    }

    @Test fun oneReleasedPinchEndsTheModeAndTheOtherOneDoesNotClick_NonDomFirst() {
        val r = twoHandRunNonDomFirst(cfg(), from = 0.3, to = 0.4)
        val zoomsBefore = r.zooms().size
        r.runHands(120) { p -> listOf(pinchPair(0.4)[0], pinched(0.05 + 0.55 * p, cx = 0.7)) }
        r.runHands(800) { listOf(pinchPair(0.4)[0], open(0.7)) }
        assertNull(r.engine.state.twoHand)
        r.runHands(600) { p -> listOf(pinched(0.05, cx = 0.3 - 0.1 * p, left = true), open(0.7)) }
        r.runHands(120) { p -> listOf(pinched(0.05 + 0.55 * p, cx = 0.2, left = true), open(0.7)) }
        r.runHands(500) { listOf(open(0.2, left = true), open(0.7)) }
        assertTrue("no more zoom after the mode ended", r.zooms().size - zoomsBefore <= 3)
        assertTrue(r.buttons().isEmpty())
    }

    @Test fun theThreeOutputTargets_NonDomFirst() {
        val zoom = twoHandRunNonDomFirst(cfg(target = TwoHandTarget.ZOOM), from = 0.3, to = 0.5)
        assertTrue(zoom.zooms().isNotEmpty() && zoom.scrolls().isEmpty())

        val scroll = twoHandRunNonDomFirst(cfg(target = TwoHandTarget.SCROLL), from = 0.3, to = 0.5)
        assertTrue(scroll.zooms().isEmpty())
        assertTrue(scroll.scrolls().all { it.horizontal == 0 })
        assertUnits(expectedUnits(pinchPair(0.3), pinchPair(0.5)), scroll.scrolls().sumOf { it.vertical })
        assertEquals("Scroll", scroll.engine.state.label)

        val horizontal = twoHandRunNonDomFirst(cfg(target = TwoHandTarget.HSCROLL), from = 0.3, to = 0.5)
        assertTrue(horizontal.zooms().isEmpty())
        assertTrue(horizontal.scrolls().all { it.vertical == 0 })
        assertUnits(expectedUnits(pinchPair(0.3), pinchPair(0.5)), horizontal.scrolls().sumOf { it.horizontal })
        assertEquals("Horizontal scroll", horizontal.engine.state.label)

        val shrink = twoHandRunNonDomFirst(cfg(target = TwoHandTarget.SCROLL), from = 0.5, to = 0.3)
        assertTrue(shrink.scrolls().sumOf { it.vertical } < -120)
    }

    @Test fun aOneHandDragContinuesWhenSecondHandPinches_NonDomPinchesDuringDomDrag() {
        // Dominant (right) hand pinches and drags first, then non-dominant (left) pinches.
        // Since dominant pinched first, two-hand mode should NOT start. Drag continues.
        val r = Rig(cfg())
        r.hold(open(0.3), 500)
        r.run(120) { p -> pinched(0.6 - 0.55 * p, 0.3) }
        r.hold(pinched(0.05, 0.3), 100)
        r.run(500) { p -> pinched(0.05, cx = 0.3 + 0.1 * p) }
        assertTrue(r.engine.state.dragging)
        assertEquals(1, downs(r, 0))
        r.hold(pinched(0.05, 0.4), open(0.8, left = true), 400)
        assertTrue("second hand only watching: the drag goes on", r.engine.state.dragging)
        // the second hand (non-dominant) pinches, but dominant pinched first -> no two-hand mode
        r.runHands(66) { p -> listOf(pinched(0.05, 0.4), pinched(0.6 - 0.55 * p, 0.8, left = true)) }
        r.runHands(300) { listOf(pinched(0.05, 0.4), pinched(0.05, 0.8, left = true)) }
        // Drag should still be active, no left up, no zoom
        assertTrue("drag continues", r.engine.state.dragging)
        assertEquals(1, downs(r, 0)) // still only the initial drag down
        assertTrue("no zoom", r.zooms().isEmpty())
        // Continue drag with both hands pinched
        r.runHands(500) { p -> listOf(pinched(0.05, 0.4), pinched(0.05, 0.8 + 0.15 * p, left = true)) }
        r.runHands(300) { listOf(pinched(0.05, 0.4), pinched(0.05, 0.95, left = true)) }
        // Release both
        r.runHands(120) { p -> listOf(pinched(0.05 + 0.55 * p, 0.4), pinched(0.05 + 0.55 * p, 0.95, left = true)) }
        r.runHands(400) { listOf(open(0.4), open(0.95, left = true)) }
        assertBalanced(r)
        assertEquals("drag released, no click", 1, downs(r, 0))
    }

    @Test fun minimizeNeverFiresInTwoHandMode_NonDomFirst() {
        val together = Rig(cfg(twoHand = false))
        together.runHands(2000) { pinchPair(MEET) }
        assertEquals("the shape is a minimize without the two-hand pinch", 1, together.windows().size)

        val r = Rig(cfg())
        r.runHands(500) { openPair(0.5) }
        // Non-dominant (right) closes first
        r.runHands(66) { p -> listOf(open(0.5 - MEET / 2, left = true), pinched(0.6 - 0.55 * p, 0.5 + MEET / 2)) }
        r.runHands(300) { listOf(open(0.5 - MEET / 2, left = true), pinched(0.05, 0.5 + MEET / 2)) }
        // Then dominant (left) closes
        r.runHands(66) { p -> listOf(pinched(0.6 - 0.55 * p, 0.5 - MEET / 2, left = true), pinched(0.05, 0.5 + MEET / 2)) }
        r.runHands(2000) { pinchPair(MEET) }
        assertTrue(r.windows().isEmpty())
        assertNotNull(r.engine.state.twoHand)
        r.runHands(1500) { listOf(pinchPair(MEET)[0], open(0.5 + MEET / 2)) }
        assertTrue(r.windows().isEmpty())
    }

    @Test fun theTwoHandPinchHasItsOwnSwitch_NonDomFirst() {
        val r = twoHandRunNonDomFirst(cfg(twoHand = false), from = 0.3, to = 0.5)
        assertTrue(r.zooms().isEmpty() && r.scrolls().isEmpty())
        assertNull(r.engine.state.twoHand)
        r.runHands(120) { p -> pinchPair(0.5, 0.05 + 0.55 * p) }
        r.runHands(400) { openPair(0.5) }
        assertBalanced(r)
    }
}
