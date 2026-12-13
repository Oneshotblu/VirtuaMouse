package com.virtuamouse.android.gesture

import kotlin.math.abs
import kotlin.math.hypot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GestureEngineTest {

    sealed class Ev {
        abstract val at: Long
        data class Move(override val at: Long, val dx: Int, val dy: Int) : Ev()
        data class Btn(override val at: Long, val button: Int, val down: Boolean) : Ev()
        data class Win(override val at: Long, val action: Int) : Ev()
        data class Zoom(override val at: Long, val delta: Int) : Ev()
        data class Scroll(override val at: Long, val vertical: Int, val horizontal: Int) : Ev()
    }

    /** Drives an engine with synthetic 30 fps frames and records everything the sink receives. */
    class Rig(config: GestureConfig = GestureConfig(imageAspect = SyntheticHand.ASPECT)) {
        val events = ArrayList<Ev>()
        var t = 1000L
        val engine = GestureEngine(config, object : GestureSink {
            override fun move(dx: Int, dy: Int) { events += Ev.Move(t, dx, dy) }
            override fun button(button: Int, down: Boolean) { events += Ev.Btn(t, button, down) }
            override fun windowAction(action: Int) { events += Ev.Win(t, action) }
            override fun zoom(delta: Int) { events += Ev.Zoom(t, delta) }
            override fun scroll(vertical: Int, horizontal: Int) { events += Ev.Scroll(t, vertical, horizontal) }
        })
        val frameMs = 33L

        fun config(c: GestureConfig) = engine.updateConfig(c.copy(imageAspect = SyntheticHand.ASPECT))

        fun frame(spec: HandSpec) {
            engine.onFrame(SyntheticHand.frame(spec, t), t)
            t += frameMs
        }

        fun lost() {
            engine.onFrame(null, t)
            t += frameMs
        }

        /** Holds [spec] for [ms]. */
        fun hold(spec: HandSpec, ms: Long) {
            val n = (ms / frameMs).toInt()
            repeat(n) { frame(spec) }
        }

        /** Runs [ms] with a spec built from the progress 0..1. */
        fun run(ms: Long, build: (Double) -> HandSpec) {
            val n = (ms / frameMs).toInt()
            for (i in 1..n) frame(build(i / n.toDouble()))
        }

        fun loseFor(ms: Long) = repeat((ms / frameMs).toInt()) { lost() }

        /** Two (or more) hands in one camera frame. */
        fun frames(vararg specs: HandSpec) {
            engine.onFrame(specs.map { SyntheticHand.frame(it, t) }, t)
            t += frameMs
        }

        fun hold(a: HandSpec, b: HandSpec, ms: Long) = repeat((ms / frameMs).toInt()) { frames(a, b) }

        fun runHands(ms: Long, build: (Double) -> List<HandSpec>) {
            val n = (ms / frameMs).toInt()
            for (i in 1..n) frames(*build(i / n.toDouble()).toTypedArray())
        }

        fun mark() = events.size

        fun net(from: Int = 0, to: Int = events.size): Pair<Int, Int> {
            var x = 0
            var y = 0
            for (e in events.subList(from, to)) if (e is Ev.Move) { x += e.dx; y += e.dy }
            return x to y
        }

        fun buttons(from: Int = 0, to: Int = events.size) = events.subList(from, to).filterIsInstance<Ev.Btn>()

        fun moves(from: Int = 0, to: Int = events.size) = events.subList(from, to).filterIsInstance<Ev.Move>()

        fun windows(from: Int = 0, to: Int = events.size) = events.subList(from, to).filterIsInstance<Ev.Win>()

        fun zooms(from: Int = 0, to: Int = events.size) = events.subList(from, to).filterIsInstance<Ev.Zoom>()

        fun scrolls(from: Int = 0, to: Int = events.size) = events.subList(from, to).filterIsInstance<Ev.Scroll>()
    }

    private fun palm(cx: Double = 0.5, cy: Double = 0.5, noise: Double = 0.0, seed: Long = 1) =
        SyntheticHand.spec(Pose.OPEN_PALM, cx = cx, cy = cy, noise = noise, seed = seed)

    private fun at(pose: Pose, cx: Double = 0.5, cy: Double = 0.5, noise: Double = 0.0, seed: Long = 1) =
        SyntheticHand.spec(pose, cx = cx, cy = cy, noise = noise, seed = seed)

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

    /** Frames with a hand curling from one pose to another over [ms] (linear curl interpolation). */
    private fun transition(r: Rig, from: Pose, to: Pose, ms: Long, cx: Double = 0.5, cy: Double = 0.5, driftX: Double = 0.0) {
        val a = SyntheticHand.curlFor(from)
        val b = SyntheticHand.curlFor(to)
        r.run(ms) { p ->
            HandSpec(DoubleArray(5) { a[it] + (b[it] - a[it]) * p }, cx = cx + driftX * p, cy = cy)
        }
    }

    // ---- movement ----

    @Test fun stillOpenPalmDoesNotMove() {
        val r = Rig()
        r.hold(palm(noise = 0.01, seed = 5), 100)
        r.run(3000) { palm(noise = 0.01, seed = (it * 1000).toLong() + 7) }
        assertEquals(Pose.OPEN_PALM, r.engine.state.stablePose)
        val (x, y) = r.net()
        assertTrue("net $x,$y", abs(x) <= 3 && abs(y) <= 3)
        assertTrue("max step", r.moves().all { abs(it.dx) <= 2 && abs(it.dy) <= 2 })
        assertTrue(r.buttons().isEmpty())
    }

    @Test fun movesRightAndDownWithExpectedSignAndSize() {
        val r = Rig()
        r.hold(palm(), 400)
        val m = r.mark()
        // hand moves in the image to the right/down by 0.10 / 0.075 (= 0.10 widths) over one second
        r.run(990) { p -> palm(cx = 0.5 + 0.10 * p, cy = 0.5 + 0.1333 * p) }
        r.hold(palm(cx = 0.6, cy = 0.6333), 600)
        val (x, y) = r.net(m)
        // mirrorX (default): the hand moving right in the image is the user's left -> negative x; y goes down
        val expected = 0.10 * 1600 * 1.05
        assertTrue("x=$x", x < 0 && abs(x) in (expected * 0.8).toInt()..(expected * 1.1).toInt())
        assertTrue("y=$y", y > 0 && y in (expected * 0.8).toInt()..(expected * 1.1).toInt())
    }

    @Test fun mirrorXFalseAndInvertYFlipSigns() {
        val r = Rig(GestureConfig(mirrorX = false, invertY = true, imageAspect = SyntheticHand.ASPECT))
        r.hold(palm(), 400)
        val m = r.mark()
        r.run(990) { p -> palm(cx = 0.5 + 0.10 * p, cy = 0.5 + 0.1333 * p) }
        r.hold(palm(cx = 0.6, cy = 0.6333), 600)
        val (x, y) = r.net(m)
        assertTrue("x=$x", x > 100)
        assertTrue("y=$y", y < -100)
    }

    @Test fun sensitivityScalesTheOutput() {
        fun total(sens: Float): Int {
            val r = Rig(GestureConfig(sensitivity = sens, imageAspect = SyntheticHand.ASPECT))
            r.hold(palm(), 400)
            val m = r.mark()
            r.run(990) { p -> palm(cx = 0.5 - 0.05 * p) }
            r.hold(palm(cx = 0.45), 600)
            return r.net(m).first
        }
        val one = total(1f)
        val two = total(2f)
        assertTrue("1x=$one 2x=$two", one > 40 && abs(two - 2.0 * one) <= 0.08 * 2.0 * one)
        assertTrue(total(0.5f) < one)
    }

    @Test fun fastMovementIsAcceleratedMoreThanSlow() {
        fun pxPerWidth(ms: Long): Double {
            val r = Rig()
            r.hold(palm(cx = 0.2), 400)
            val m = r.mark()
            r.run(ms) { p -> palm(cx = 0.2 + 0.4 * p) }
            r.hold(palm(cx = 0.6), 800)
            return abs(r.net(m).first) / 0.4
        }
        assertTrue(pxPerWidth(300) > pxPerWidth(2400) * 1.2)
    }

    @Test fun handRotationDoesNotCreateMovement() {
        val r = Rig()
        r.hold(palm(), 300)
        val m = r.mark()
        // palm centre fixed while the whole hand rolls +-40 degrees and fingers keep their shape
        r.run(2000) { p -> SyntheticHand.spec(Pose.OPEN_PALM, rollDeg = 40 * kotlin.math.sin(p * 6.28)) }
        val (x, y) = r.net(m)
        assertTrue("net $x,$y", abs(x) <= 3 && abs(y) <= 3)
    }

    // ---- stability ----

    @Test fun stablePoseNeedsHoldTimeAndTwoFrames() {
        val r = Rig(GestureConfig(holdMs = 120, imageAspect = SyntheticHand.ASPECT))
        r.frame(palm())
        r.frame(palm())
        r.frame(palm())
        assertEquals(Pose.NONE, r.engine.state.stablePose) // 66 ms so far
        assertEquals(Pose.OPEN_PALM, r.engine.state.rawPose)
        r.frame(palm())
        r.frame(palm())
        assertEquals(Pose.OPEN_PALM, r.engine.state.stablePose)
    }

    @Test fun flickerFasterThanHoldNeverClicks() {
        val r = Rig()
        r.hold(palm(), 500)
        repeat(30) {
            r.frame(at(Pose.INDEX))
            r.frame(at(Pose.INDEX))
            r.frame(palm())
            r.frame(palm())
        }
        assertTrue(r.buttons().isEmpty())
        assertEquals(Pose.OPEN_PALM, r.engine.state.stablePose)
    }

    @Test fun cursorFreezesAsSoonAsRawPoseDiffers() {
        val r = Rig()
        r.hold(palm(), 400)
        val m = r.mark()
        // one frame with the index finger curled (a pose that is not OPEN_PALM) while the hand jumps sideways
        val half = HandSpec(doubleArrayOf(0.0, 1.0, 0.0, 0.0, 0.0), cx = 0.7)
        r.frame(half)
        assertTrue(r.moves(m).isEmpty())
    }

    // ---- clicks ----

    @Test fun openIndexOpenIsExactlyOneLeftClick() {
        val r = Rig()
        r.hold(palm(), 500)
        val m = r.mark()
        transition(r, Pose.OPEN_PALM, Pose.INDEX, 200)
        r.hold(at(Pose.INDEX), 400)
        transition(r, Pose.INDEX, Pose.OPEN_PALM, 200)
        r.hold(palm(), 500)
        assertEquals(listOf(Triple(0, true, 0), Triple(0, false, 0)), r.buttons(m).map { Triple(it.button, it.down, 0) })
        assertEquals(1, downs(r, 0))
        assertEquals(0, downs(r, 1))
        assertBalanced(r)
    }

    @Test fun clickLandsWhereTheTransitionBegan() {
        val r = Rig()
        r.hold(palm(), 500)
        val m = r.mark()
        // while the fingers curl the wrist drifts: 0.004 widths (about 6 px)
        transition(r, Pose.OPEN_PALM, Pose.INDEX, 250, driftX = 0.004)
        r.hold(at(Pose.INDEX, cx = 0.504), 400)
        val (x, y) = r.net(m)
        assertEquals(1, downs(r, 0))
        assertTrue("net drift $x,$y", abs(x) <= 2 && abs(y) <= 2)
        // the click event comes after the correction
        val click = r.events.indexOfFirst { it is Ev.Btn && it.down }
        val netBefore = r.net(m, click)
        assertTrue("before click $netBefore", abs(netBefore.first) <= 2 && abs(netBefore.second) <= 2)
    }

    @Test fun indexHeldThreeSecondsIsOneClick() {
        val r = Rig()
        r.hold(palm(), 500)
        r.hold(at(Pose.INDEX), 3000)
        assertEquals(1, downs(r, 0))
        assertEquals(Pose.INDEX, r.engine.state.stablePose)
        assertEquals("Left click", r.engine.state.label)
        assertBalanced(r)
    }

    @Test fun indexMiddleIsOneRightClick() {
        val r = Rig()
        r.hold(palm(), 500)
        transition(r, Pose.OPEN_PALM, Pose.INDEX_MIDDLE, 150)
        r.hold(at(Pose.INDEX_MIDDLE), 1500)
        transition(r, Pose.INDEX_MIDDLE, Pose.OPEN_PALM, 150)
        r.hold(palm(), 400)
        assertEquals(1, downs(r, 1))
        assertEquals(0, downs(r, 0))
        assertBalanced(r)
    }

    @Test fun twoClicksNeedTwoGestures() {
        val r = Rig()
        r.hold(palm(), 400)
        repeat(2) {
            r.hold(at(Pose.INDEX), 400)
            r.hold(palm(), 400)
        }
        assertEquals(2, downs(r, 0))
        assertBalanced(r)
    }

    @Test fun clickWorksFromFistToo() {
        val r = Rig()
        r.hold(at(Pose.FIST), 400)
        r.hold(at(Pose.INDEX), 400)
        assertEquals(1, downs(r, 0))
        assertEquals("Left click", r.engine.state.label)
    }

    // ---- drag ----

    @Test fun dragIsDownMovesUp() {
        val r = Rig()
        r.hold(palm(cx = 0.7), 500)
        val m = r.mark()
        transition(r, Pose.OPEN_PALM, Pose.INDEX_PINKY, 150, cx = 0.7)
        r.hold(at(Pose.INDEX_PINKY, cx = 0.7), 300)
        assertTrue(r.engine.state.dragging)
        assertEquals("Drag", r.engine.state.label)
        val down = r.events.indexOfFirst { it is Ev.Btn && it.down }
        assertTrue(down >= m)
        // drag the hand 0.2 widths to the left in the image (= right on screen with mirrorX)
        val d = r.mark()
        r.run(990) { p -> at(Pose.INDEX_PINKY, cx = 0.7 - 0.2 * p) }
        r.hold(at(Pose.INDEX_PINKY, cx = 0.5), 300)
        val dragged = r.net(d).first
        assertTrue("dragged $dragged", dragged in 280..380)
        // release by opening the hand
        val u = r.mark()
        transition(r, Pose.INDEX_PINKY, Pose.OPEN_PALM, 150, cx = 0.5)
        r.hold(palm(cx = 0.5), 300)
        assertFalse(r.engine.state.dragging)
        val btns = r.buttons(m)
        assertEquals(listOf(true, false), btns.map { it.down })
        assertTrue(btns.all { it.button == 0 })
        val up = r.events.indexOfFirst { it is Ev.Btn && !it.down }
        assertTrue(up >= u)
        assertBalanced(r)
        // no jump at the release
        assertTrue(r.net(u).first.let { abs(it) <= 3 })
    }

    @Test fun dragReleasedByFist() {
        val r = Rig()
        r.hold(palm(), 400)
        r.hold(at(Pose.INDEX_PINKY), 400)
        assertTrue(r.engine.state.dragging)
        r.hold(at(Pose.FIST), 300)
        assertFalse(r.engine.state.dragging)
        assertEquals(1, downs(r, 0))
        assertBalanced(r)
    }

    @Test fun handLostDuringDragReleasesAfter400ms() {
        val r = Rig()
        r.hold(palm(), 400)
        r.hold(at(Pose.INDEX_PINKY), 400)
        assertTrue(r.engine.state.dragging)
        val m = r.mark()
        val t0 = r.t - r.frameMs // time of the last frame with a hand
        r.loseFor(330)
        assertTrue("still held at 330 ms", r.buttons(m).isEmpty())
        r.loseFor(130)
        val up = r.buttons(m).single()
        assertFalse(up.down)
        assertTrue("released after ${up.at - t0} ms", up.at - t0 in 400..440)
        assertFalse(r.engine.state.dragging)
        assertEquals(Pose.NONE, r.engine.state.stablePose)
        assertTrue(r.moves(m).isEmpty())
        assertBalanced(r)
    }

    @Test fun shortDropoutDuringDragKeepsTheDrag() {
        val r = Rig()
        r.hold(palm(), 400)
        r.hold(at(Pose.INDEX_PINKY), 400)
        r.loseFor(300) // pose reset (> 250 ms) but the button is still held (< 400 ms)
        r.hold(at(Pose.INDEX_PINKY), 400)
        assertTrue(r.engine.state.dragging)
        assertEquals(1, downs(r, 0))
        r.hold(palm(), 300)
        assertBalanced(r)
        assertEquals(1, downs(r, 0))
    }

    @Test fun returningWithAnotherPoseAfterDropoutReleases() {
        val r = Rig()
        r.hold(palm(), 400)
        r.hold(at(Pose.INDEX_PINKY), 400)
        r.loseFor(300)
        r.hold(palm(), 400)
        assertFalse(r.engine.state.dragging)
        assertBalanced(r)
    }

    @Test fun noMovementWhileHandIsLostButNoJumpOnReturn() {
        val r = Rig()
        r.hold(palm(cx = 0.2), 500)
        r.loseFor(200)
        val m = r.mark()
        r.hold(palm(cx = 0.8), 800) // reappears far away
        assertTrue("jump ${r.net(m)}", r.moves(m).isEmpty() || abs(r.net(m).first) <= 3)
    }

    // ---- fist clutch ----

    @Test fun fistIsAClutchForRepositioning() {
        val r = Rig()
        r.hold(palm(cx = 0.3), 500)
        r.hold(at(Pose.FIST, cx = 0.3), 300)
        assertEquals("Paused (fist)", r.engine.state.label)
        val m = r.mark()
        r.run(600) { p -> at(Pose.FIST, cx = 0.3 + 0.4 * p) } // carry the fist across the image
        assertTrue(r.moves(m).isEmpty())
        r.hold(at(Pose.FIST, cx = 0.7), 200)
        r.hold(palm(cx = 0.7), 400)
        val m2 = r.mark()
        r.hold(palm(cx = 0.7), 600)
        assertTrue("no jump after the clutch: ${r.net(m)}", abs(r.net(m).first) <= 3)
        assertTrue(r.moves(m2).isEmpty() || abs(r.net(m2).first) <= 2)
        assertTrue(r.buttons().isEmpty())
    }

    // ---- disabled gestures ----

    @Test fun disabledLeftClickDoesNothing() {
        val r = Rig(GestureConfig(leftClickEnabled = false, imageAspect = SyntheticHand.ASPECT))
        r.hold(palm(), 400)
        r.hold(at(Pose.INDEX), 800)
        assertTrue(r.buttons().isEmpty())
        assertEquals(Pose.OTHER, r.engine.state.rawPose)
    }

    @Test fun disabledRightClickDoesNothing() {
        val r = Rig(GestureConfig(rightClickEnabled = false, imageAspect = SyntheticHand.ASPECT))
        r.hold(palm(), 400)
        r.hold(at(Pose.INDEX_MIDDLE), 800)
        assertTrue(r.buttons().isEmpty())
        // left click still works
        r.hold(at(Pose.INDEX), 400)
        assertEquals(1, downs(r, 0))
    }

    @Test fun disabledDragDoesNothing() {
        val r = Rig(GestureConfig(dragEnabled = false, imageAspect = SyntheticHand.ASPECT))
        r.hold(palm(cx = 0.7), 400)
        val m = r.mark()
        r.hold(at(Pose.INDEX_PINKY, cx = 0.7), 500)
        r.run(600) { p -> at(Pose.INDEX_PINKY, cx = 0.7 - 0.2 * p) }
        assertTrue(r.buttons().isEmpty())
        assertTrue(r.moves(m).isEmpty())
        assertFalse(r.engine.state.dragging)
    }

    @Test fun disabledMoveKeepsClicksAndDrag() {
        val r = Rig(GestureConfig(moveEnabled = false, imageAspect = SyntheticHand.ASPECT))
        r.hold(palm(cx = 0.3), 400)
        val m = r.mark()
        r.run(600) { p -> palm(cx = 0.3 + 0.3 * p) }
        assertTrue(r.moves(m).isEmpty())
        r.hold(at(Pose.INDEX, cx = 0.6), 400)
        assertEquals(1, downs(r, 0))
        r.hold(at(Pose.INDEX_PINKY, cx = 0.6), 400)
        assertTrue(r.engine.state.dragging)
        val d = r.mark()
        r.run(600) { p -> at(Pose.INDEX_PINKY, cx = 0.6 - 0.2 * p) }
        assertTrue(r.net(d).first > 50)
        r.hold(at(Pose.FIST, cx = 0.4), 300)
        assertBalanced(r)
    }

    @Test fun disablingDragWhileDraggingReleases() {
        val r = Rig()
        r.hold(palm(), 400)
        r.hold(at(Pose.INDEX_PINKY), 400)
        assertTrue(r.engine.state.dragging)
        r.config(GestureConfig(dragEnabled = false))
        assertFalse(r.engine.state.dragging)
        val m = r.mark()
        r.hold(at(Pose.INDEX_PINKY), 400)
        assertTrue(r.moves(m).isEmpty())
        assertBalanced(r)
    }

    // ---- hand preference, loss, reset ----

    @Test fun handPreferenceFiltersFrames() {
        val r = Rig(GestureConfig(hand = HandPref.RIGHT, imageAspect = SyntheticHand.ASPECT))
        r.hold(SyntheticHand.spec(Pose.OPEN_PALM, left = true), 600)
        assertEquals(Pose.NONE, r.engine.state.stablePose)
        assertFalse(r.engine.state.handVisible)
        r.hold(SyntheticHand.spec(Pose.OPEN_PALM, left = false), 400)
        assertEquals(Pose.OPEN_PALM, r.engine.state.stablePose)
        assertTrue(r.engine.state.handVisible)
        r.config(GestureConfig(hand = HandPref.LEFT))
        r.hold(SyntheticHand.spec(Pose.OPEN_PALM, left = false), 400)
        assertFalse(r.engine.state.handVisible)
        r.hold(SyntheticHand.spec(Pose.OPEN_PALM, left = true), 400)
        assertEquals(Pose.OPEN_PALM, r.engine.state.stablePose)
        r.config(GestureConfig(hand = HandPref.ANY))
        r.hold(SyntheticHand.spec(Pose.OPEN_PALM, left = false), 100)
        assertTrue(r.engine.state.handVisible)
    }

    @Test fun missingHandednessIsAccepted() {
        val r = Rig(GestureConfig(hand = HandPref.LEFT, imageAspect = SyntheticHand.ASPECT))
        r.hold(palm().copy(handedness = "").let { HandSpec(it.curl, handedness = null).copy() }, 0)
        val f = SyntheticHand.frame(palm())
        r.engine.onFrame(HandFrame(0, f.image, f.world, null, 1f), 5000)
        assertTrue(r.engine.state.handVisible)
    }

    @Test fun handLostForMoreThan250msClearsThePose() {
        val r = Rig()
        r.hold(palm(), 500)
        assertEquals(Pose.OPEN_PALM, r.engine.state.stablePose)
        r.loseFor(200)
        assertEquals(Pose.OPEN_PALM, r.engine.state.stablePose)
        assertFalse(r.engine.state.handVisible)
        r.loseFor(100)
        assertEquals(Pose.NONE, r.engine.state.stablePose)
        assertEquals("No hand", r.engine.state.label)
    }

    @Test fun resetReleasesHeldDrag() {
        val r = Rig()
        r.hold(palm(), 400)
        r.hold(at(Pose.INDEX_PINKY), 400)
        assertTrue(r.engine.state.dragging)
        r.engine.reset()
        assertFalse(r.engine.state.dragging)
        assertEquals(Pose.NONE, r.engine.state.stablePose)
        assertBalanced(r)
        // usable again afterwards
        r.hold(palm(), 400)
        assertEquals(Pose.OPEN_PALM, r.engine.state.stablePose)
    }

    @Test fun stateReportsScoresAndLabels() {
        val r = Rig()
        assertEquals("No hand", r.engine.state.label)
        assertEquals(5, r.engine.state.fingerScores.size)
        r.hold(palm(), 400)
        val s = r.engine.state
        assertEquals("Move", s.label)
        assertTrue(s.handVisible)
        assertTrue(s.fingerScores.drop(1).all { it > 0.8f })
        r.hold(at(Pose.FIST), 300)
        assertEquals("Paused (fist)", r.engine.state.label)
        r.hold(SyntheticHand.spec(Pose.INDEX_MIDDLE), 300)
        assertEquals("Right click", r.engine.state.label)
    }

    @Test fun halfCurledHandStartingUncertainIsNotAGesture() {
        val r = Rig()
        r.hold(HandSpec(doubleArrayOf(0.0, 0.44, 0.44, 0.44, 0.44)), 800) // all fingers in between: no certain pose
        assertTrue(r.buttons().isEmpty())
        assertEquals(Pose.OTHER, r.engine.state.rawPose)
        assertEquals("Ready", r.engine.state.label)
    }

    @Test fun marginalFingersKeepTheirPreviousStateHysteresis() {
        val r = Rig()
        r.hold(palm(), 400)
        r.hold(HandSpec(doubleArrayOf(0.0, 0.44, 0.44, 0.44, 0.44)), 600) // scores 0.4-0.6, in between: still counted as extended
        assertTrue(r.buttons().isEmpty())
        assertEquals(Pose.OPEN_PALM, r.engine.state.rawPose)
        assertEquals(Pose.OPEN_PALM, r.engine.state.stablePose)
    }

    @Test fun configValuesAreClamped() {
        val r = Rig(GestureConfig(sensitivity = 50f, smoothing = 9f, holdMs = 1, imageAspect = SyntheticHand.ASPECT))
        r.frame(palm())
        r.frame(palm())
        // holdMs clamped to 40: two frames (33 ms) are not enough, three are
        assertEquals(Pose.NONE, r.engine.state.stablePose)
        r.frame(palm())
        assertEquals(Pose.OPEN_PALM, r.engine.state.stablePose)
    }

    @Test fun noGlitchesWithNoisyFullGestureSequence() {
        val r = Rig()
        var seed = 1L
        fun n(p: Pose, cx: Double = 0.5) = at(p, cx = cx, noise = 0.008, seed = seed++)
        r.run(500) { n(Pose.OPEN_PALM) }
        r.run(800) { p -> n(Pose.OPEN_PALM, 0.5 - 0.1 * p) }
        r.run(500) { n(Pose.INDEX, 0.4) }
        r.run(500) { n(Pose.OPEN_PALM, 0.4) }
        r.run(500) { n(Pose.INDEX_MIDDLE, 0.4) }
        r.run(500) { n(Pose.OPEN_PALM, 0.4) }
        r.run(500) { n(Pose.INDEX_PINKY, 0.4) }
        r.run(600) { p -> n(Pose.INDEX_PINKY, 0.4 + 0.15 * p) }
        r.run(500) { n(Pose.OPEN_PALM, 0.55) }
        assertEquals(1, downs(r, 0) - 1) // one click + one drag = two left downs
        assertEquals(1, downs(r, 1))
        assertBalanced(r)
    }
    // ---- pinch: thumb tip against the index tip. Released before 500 ms = left click on release; still closed at 500 ms = right click ----

    private fun pinched(gap: Double, cx: Double = 0.5, left: Boolean = false) =
        SyntheticHand.spec(Pose.OPEN_PALM, cx = cx, left = left).copy(pinchWith = 1, pinchGap = gap)

    /** Thumb closes in [closeMs], stays [holdMs], opens in [openMs]; the palm drifts by [drift] image widths and back. */
    private fun pinch(
        r: Rig, closeMs: Long = 120, holdMs: Long = 150, openMs: Long = 120,
        cx: Double = 0.5, drift: Double = 0.0,
    ) {
        r.run(closeMs) { p -> pinched(0.6 - 0.55 * p, cx + drift * p) }
        r.hold(pinched(0.05, cx + drift), holdMs)
        r.run(openMs) { p -> pinched(0.05 + 0.55 * p, cx + drift * (1 - p)) }
    }

    private fun openHand(cx: Double = 0.5) = palm(cx = cx)

    @Test fun aShortPinchIsOneLeftClickSentOnReleaseAndTheCursorStaysPut() {
        val r = Rig()
        r.hold(openHand(), 600)
        val m = r.mark()
        r.run(120) { p -> pinched(0.6 - 0.55 * p, 0.5 + 0.008 * p) }
        r.hold(pinched(0.05, 0.508), 150)
        assertTrue("nothing while the fingers are closed", r.buttons(m).isEmpty())
        r.run(120) { p -> pinched(0.05 + 0.55 * p, 0.5 + 0.008 * (1 - p)) }
        r.hold(openHand(), 600)
        assertEquals(listOf(Pair(0, true), Pair(0, false)), r.buttons(m).map { it.button to it.down })
        val (x, y) = r.net(m)
        assertTrue("net $x,$y", abs(x) <= 3 && abs(y) <= 3)
        assertBalanced(r)
    }

    @Test fun aHeldPinchIsOneRightClickAndNoLeftClick() {
        val r = Rig()
        r.hold(openHand(), 600)
        val m = r.mark()
        r.run(120) { p -> pinched(0.6 - 0.55 * p, 0.5 + 0.008 * p) }
        r.hold(pinched(0.05, 0.508), 300)
        assertTrue("not before 500 ms", r.buttons(m).isEmpty())
        r.hold(pinched(0.05, 0.508), 300)
        assertEquals(listOf(Pair(1, true), Pair(1, false)), r.buttons(m).map { it.button to it.down })
        assertEquals(Special.RIGHT_CLICK, r.engine.state.special)
        assertEquals("Right click", r.engine.state.label)
        r.hold(pinched(0.05, 0.508), 1200) // still held: not repeated
        r.run(120) { p -> pinched(0.05 + 0.55 * p, 0.5 + 0.008 * (1 - p)) }
        r.hold(openHand(), 800) // and nothing on release
        assertEquals(1, downs(r, 1))
        assertEquals(0, downs(r, 0))
        val (x, y) = r.net(m)
        assertTrue("net $x,$y", abs(x) <= 3 && abs(y) <= 3)
        assertBalanced(r)
    }

    @Test fun twoShortPinchesAreADoubleClickOnTheSameSpot() {
        val r = Rig()
        r.hold(openHand(), 600)
        val m = r.mark()
        pinch(r, closeMs = 90, holdMs = 60, openMs = 90, drift = 0.008)
        r.hold(openHand(), 60)
        pinch(r, closeMs = 90, holdMs = 60, openMs = 90, drift = 0.008)
        r.hold(openHand(), 100)
        assertEquals(Special.DOUBLE_CLICK, r.engine.state.special)
        assertEquals("Double click", r.engine.state.label)
        r.hold(openHand(), 600)
        val clicks = r.buttons(m)
        assertEquals(listOf(true, false, true, false), clicks.map { it.down })
        assertTrue(clicks.all { it.button == 0 })
        assertTrue("clicks ${clicks[2].at - clicks[0].at} ms apart", clicks[2].at - clicks[0].at <= 500)
        val (x, y) = r.net(m)
        assertTrue("net $x,$y", abs(x) <= 3 && abs(y) <= 3)
        assertBalanced(r)
    }

    @Test fun twoPinchesFarApartAreTwoSingleClicks() {
        val r = Rig()
        r.hold(openHand(), 600)
        pinch(r)
        r.hold(openHand(), 1000)
        pinch(r)
        r.hold(openHand(), 100)
        assertEquals(2, downs(r, 0))
        assertEquals(Special.CLICK, r.engine.state.special)
        assertEquals("Click", r.engine.state.label)
    }

    @Test fun aSlowNearPinchAboveTheThresholdDoesNothing() {
        val r = Rig()
        r.hold(openHand(), 600)
        r.run(2000) { p -> pinched(0.6 - 0.25 * p) } // ends at 0.35 hand sizes: never below 0.30
        r.hold(pinched(0.35), 1000)
        r.run(2000) { p -> pinched(0.35 + 0.25 * p) }
        r.hold(openHand(), 400)
        assertTrue(r.buttons().isEmpty())
    }

    @Test fun aPinchThatDoesNotLastTheStabilityTimeIsIgnored() {
        val r = Rig()
        r.hold(openHand(), 600)
        r.frame(pinched(0.05)) // one frame (33 ms) < 60 ms
        r.hold(openHand(), 600)
        assertTrue(r.buttons().isEmpty())
    }

    @Test fun eachPinchHasItsOwnSwitch() {
        // Short pinch (left click) off: a short pinch does nothing, a held one is still the right click.
        val r = Rig(GestureConfig(pinchClickEnabled = false, imageAspect = SyntheticHand.ASPECT))
        r.hold(openHand(), 600)
        pinch(r)
        r.hold(openHand(), 500)
        assertTrue(r.buttons().isEmpty())
        pinch(r, holdMs = 800)
        r.hold(openHand(), 500)
        assertEquals(listOf(Pair(1, true), Pair(1, false)), r.buttons().map { it.button to it.down })

        // Held pinch (right click) off: the pinch is a plain click on release, however long it was held.
        val q = Rig(GestureConfig(pinchRightClickEnabled = false, imageAspect = SyntheticHand.ASPECT))
        q.hold(openHand(), 600)
        pinch(q, holdMs = 800)
        q.hold(openHand(), 500)
        assertEquals(listOf(Pair(0, true), Pair(0, false)), q.buttons().map { it.button to it.down })
    }

    @Test fun bothPinchSwitchesOffDoNothing() {
        val r = Rig(GestureConfig(pinchClickEnabled = false, pinchRightClickEnabled = false, imageAspect = SyntheticHand.ASPECT))
        r.hold(openHand(), 600)
        pinch(r)
        r.hold(openHand(), 300)
        pinch(r, holdMs = 800)
        r.hold(openHand(), 500)
        assertTrue(r.buttons().isEmpty())
        assertEquals(Special.NONE, r.engine.state.special)
    }

    @Test fun pinchWorksFromTheImageAloneWithoutWorldLandmarks() {
        val r = Rig()
        r.hold(openHand(), 600)
        r.run(120) { p -> pinched(0.6 - 0.55 * p).copy(withWorld = false) }
        r.hold(pinched(0.05).copy(withWorld = false), 150)
        r.hold(openHand(), 600)
        assertEquals(1, downs(r, 0))
    }

    @Test fun makingAFistIsNotAPinch() {
        val r = Rig()
        r.hold(openHand(), 600)
        // thumb tucked over the curled fingers: its tip ends up about 0.2 hand sizes from the index tip
        r.hold(SyntheticHand.spec(Pose.FIST, thumbOut = false), 800)
        r.hold(openHand(), 400)
        assertTrue(r.buttons().isEmpty())
    }

    @Test fun pinchDoesNotClickInTheMiddleOfADrag() {
        val r = Rig()
        r.hold(openHand(), 400)
        r.hold(at(Pose.INDEX_PINKY), 500)
        assertTrue(r.engine.state.dragging)
        r.run(120) { p -> SyntheticHand.spec(Pose.INDEX_PINKY).copy(pinchWith = 1, pinchGap = 0.6 - 0.55 * p) }
        r.hold(SyntheticHand.spec(Pose.INDEX_PINKY).copy(pinchWith = 1, pinchGap = 0.05), 800)
        r.hold(openHand(), 400)
        assertEquals(1, downs(r, 0)) // the drag only
        assertEquals(0, downs(r, 1))
        assertBalanced(r)
    }

    @Test fun aPinchDoesNotAddAPoseClickOnTop() {
        // Index finger out, the other three fingers curled, thumb to the index tip: a pinch, not an INDEX click as well.
        val r = Rig()
        r.hold(openHand(), 600)
        val m = r.mark()
        r.run(150) { p -> SyntheticHand.spec(Pose.INDEX, thumbOut = true).copy(pinchWith = 1, pinchGap = 0.6 - 0.55 * p) }
        r.hold(SyntheticHand.spec(Pose.INDEX, thumbOut = true).copy(pinchWith = 1, pinchGap = 0.05), 250)
        r.hold(openHand(), 600)
        assertEquals("downs ${downs(r, 0)}", 1, downs(r, 0))
        assertEquals(0, downs(r, 1))
        assertTrue(r.net(m).let { abs(it.first) <= 3 && abs(it.second) <= 3 })
        assertBalanced(r)
    }

    // ---- two hands: primary hand ----

    private fun rightHand(cx: Double, scale: Double = 1.0, cy: Double = 0.5) =
        SyntheticHand.spec(Pose.OPEN_PALM, cx = cx, cy = cy, scale = scale)

    private fun leftHand(cx: Double, scale: Double = 1.0, cy: Double = 0.5) =
        SyntheticHand.spec(Pose.OPEN_PALM, cx = cx, cy = cy, scale = scale, left = true)

    @Test fun theFirstHandStaysPrimaryWhenALargerSecondHandAppears() {
        val r = Rig()
        r.hold(rightHand(0.3), 600)
        assertEquals(0, r.engine.state.primaryIndex)
        val m = r.mark()
        // a larger hand comes in on the other side: it is listed first, the cursor must not follow it
        r.hold(leftHand(0.75, scale = 1.4), rightHand(0.3), 900)
        assertEquals(1, r.engine.state.primaryIndex)
        assertEquals(Pose.OPEN_PALM, r.engine.state.stablePose)
        val (x, y) = r.net(m)
        assertTrue("net $x,$y", abs(x) <= 3 && abs(y) <= 3)
        // and it keeps following the first hand
        r.runHands(500) { p -> listOf(leftHand(0.75, scale = 1.4), rightHand(0.3 + 0.1 * p)) }
        r.hold(leftHand(0.75, scale = 1.4), rightHand(0.4), 300)
        assertEquals(1, r.engine.state.primaryIndex)
        assertTrue("moved ${r.net(m).first}", r.net(m).first < -100)
    }

    @Test fun withoutAPreviousHandTheLargerOneIsPrimary() {
        val r = Rig()
        r.hold(leftHand(0.25), rightHand(0.7, scale = 1.4), 300)
        assertEquals(1, r.engine.state.primaryIndex)
        val r2 = Rig()
        r2.hold(leftHand(0.25, scale = 1.4), rightHand(0.7), 300)
        assertEquals(0, r2.engine.state.primaryIndex)
    }

    @Test fun theHandPreferenceDecidesWhichOfTwoHandsMovesTheCursor() {
        for ((pref, expected) in listOf(HandPref.LEFT to 0, HandPref.RIGHT to 1)) {
            val r = Rig(GestureConfig(hand = pref, imageAspect = SyntheticHand.ASPECT))
            // the other side's hand is the larger one
            val big = if (pref == HandPref.LEFT) 1.4 else 1.0
            r.hold(leftHand(0.25, scale = 1.4 / big), rightHand(0.7, scale = big), 600)
            assertEquals("$pref", expected, r.engine.state.primaryIndex)
            assertEquals(Pose.OPEN_PALM, r.engine.state.stablePose)
        }
    }

    @Test fun whenThePrimaryHandLeavesTheOtherOneTakesOverWithoutAJump() {
        val r = Rig()
        r.hold(rightHand(0.3), leftHand(0.75), 600)
        val first = r.engine.state.primaryIndex
        assertEquals(0, first)
        val m = r.mark()
        r.hold(leftHand(0.75), 600) // the primary hand left
        assertEquals(0, r.engine.state.primaryIndex)
        assertTrue(r.engine.state.handVisible)
        val (x, y) = r.net(m)
        assertTrue("net $x,$y", abs(x) <= 3 && abs(y) <= 3)
        assertTrue(r.buttons().isEmpty())
    }

    // ---- two hands: thumbs together = minimize ----

    /** Left hand on the left, right hand on the right, thumb tips [gap] image widths apart. */
    private fun thumbsPair(gap: Double, cy: Double = 0.5): List<HandSpec> {
        val l = leftHand(0.3, cy = cy)
        val rBase = rightHand(0.5, cy = cy)
        val tipL = SyntheticHand.frame(l).image[4].x
        val tipR = SyntheticHand.frame(rBase).image[4].x
        return listOf(l, rBase.copy(cx = 0.5 + (tipL + gap - tipR)))
    }

    @Test fun thumbsTogetherMinimizeOnceAndTheCursorStaysPut() {
        val r = Rig()
        val (l, rt) = thumbsPair(0.2).let { it[0] to it[1] }
        r.hold(l, rt, 600) // far apart: two open hands, nothing happens
        val m = r.mark()
        r.runHands(400) { p -> thumbsPair(0.2 - 0.19 * p) } // thumbs meet
        r.runHands(1000) { thumbsPair(0.01) }
        assertEquals(listOf(1), r.windows(m).map { it.action })
        val (x, y) = r.net(m)
        assertTrue("net $x,$y", abs(x) <= 3 && abs(y) <= 3)
        assertTrue(r.buttons().isEmpty())
    }

    @Test fun minimizeIsShownOnTheLabel() {
        val r = Rig()
        r.runHands(600) { thumbsPair(0.01) }
        assertTrue(r.windows().size == 1)
        // the label stays up for a moment after it fires
        val r2 = Rig()
        var shown = false
        repeat(20) {
            r2.frames(*thumbsPair(0.01).toTypedArray())
            if (r2.engine.state.special == Special.MINIMIZE) shown = true
        }
        assertTrue(shown)
        assertEquals(1, r2.windows().size)
    }

    @Test fun anotherMinimizeNeedsTheThumbsApartAndTheCooldown() {
        val r = Rig()
        r.runHands(600) { thumbsPair(0.01) }
        assertEquals(1, r.windows().size)
        // apart, then together again inside the 1.5 s cooldown: nothing
        r.runHands(200) { thumbsPair(0.25) }
        r.runHands(600) { thumbsPair(0.01) }
        assertEquals(1, r.windows().size)
        // after the cooldown it works again, but only once per meeting
        r.runHands(600) { thumbsPair(0.25) }
        r.runHands(1500) { thumbsPair(0.01) }
        assertEquals(2, r.windows().size)
    }

    @Test fun holdingTheThumbsTogetherDoesNotRepeat() {
        val r = Rig()
        r.runHands(5000) { thumbsPair(0.01) }
        assertEquals(1, r.windows().size)
    }

    @Test fun oneHandNeverMinimizes() {
        val r = Rig()
        r.hold(rightHand(0.5), 1500)
        r.hold(SyntheticHand.spec(Pose.OPEN_PALM, left = true), 1500)
        r.hold(at(Pose.FIST), 800)
        assertTrue(r.windows().isEmpty())
        // two hands that are not touching
        r.runHands(1000) { thumbsPair(0.3) }
        assertTrue(r.windows().isEmpty())
        // one of the two disappears while they were together
        r.runHands(66) { thumbsPair(0.01) } // 2 frames: shorter than the hold time
        r.hold(rightHand(0.5), 800)
        assertTrue(r.windows().isEmpty())
    }

    @Test fun thumbsMinimizeNeedsTheSwitch() {
        val r = Rig(GestureConfig(thumbsMinimizeEnabled = false, imageAspect = SyntheticHand.ASPECT))
        r.runHands(1000) { thumbsPair(0.01) }
        assertTrue(r.windows().isEmpty())
    }

    @Test fun thumbsMinimizeNeedsTheHoldTime() {
        val r = Rig()
        r.runHands(33) { thumbsPair(0.01) } // a single frame
        r.runHands(500) { thumbsPair(0.3) }
        assertTrue(r.windows().isEmpty())
    }

    @Test fun theCursorIsFrozenWhileTheTwoHandsAreClose() {
        val r = Rig()
        r.runHands(500) { thumbsPair(0.3) }
        val m = r.mark()
        // both hands drift together while the thumbs touch
        r.runHands(1000) { p -> thumbsPair(0.01).map { it.copy(cx = it.cx + 0.1 * p) } }
        val (x, y) = r.net(m)
        assertTrue("net $x,$y", abs(x) <= 3 && abs(y) <= 3)
    }
}
