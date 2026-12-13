package com.virtuamouse.android

import com.virtuamouse.android.gesture.GestureConfig
import com.virtuamouse.android.gesture.HandFrame
import com.virtuamouse.android.gesture.HandPoseClassifier
import com.virtuamouse.android.gesture.Pose
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The glue between the tracker and the engine (clock, release on stop / pause / stall, live options). */
class GesturePipelineTest {

    private val aspect = 0.75f
    private val dt = 33L

    private class Run(config: GestureConfig = GestureConfig()) {
        val sink = RecordingSink()
        val pipeline = GesturePipeline(config, sink).also { it.start() }
        var t = 10_000L

        fun feed(n: Int, make: (Long) -> HandFrame?) {
            repeat(n) {
                pipeline.onDetection(make(t), 0.75f, t, t + 20)
                t += 33
            }
        }

        fun palm(n: Int, x: Float = 0.5f, y: Float = 0.5f) = feed(n) { TestHands.openPalm(x, y, it) }
        fun index(n: Int, x: Float = 0.5f, y: Float = 0.5f) = feed(n) { TestHands.index(x, y, it) }
        fun drag(n: Int, x: Float = 0.5f, y: Float = 0.5f) = feed(n) { TestHands.indexPinky(x, y, it) }
        fun none(n: Int) = feed(n) { null }
    }

    @Test
    fun theSyntheticHandsAreClassifiedAsIntended() {
        // Guards the helper itself, so a failing glue test points at the glue and not at the fixture.
        fun pose(f: HandFrame) = HandPoseClassifier.classify(HandPoseClassifier.fingerScores(f, aspect), Pose.NONE)
        assertEquals(Pose.OPEN_PALM, pose(TestHands.openPalm(0.5f, 0.5f, 0)))
        assertEquals(Pose.INDEX, pose(TestHands.index(0.5f, 0.5f, 0)))
        assertEquals(Pose.INDEX_PINKY, pose(TestHands.indexPinky(0.5f, 0.5f, 0)))
        assertEquals(Pose.FIST, pose(TestHands.fist(0.5f, 0.5f, 0)))
    }

    @Test
    fun resultsBeforeStartAreIgnored() {
        val sink = RecordingSink()
        val pipeline = GesturePipeline(GestureConfig(), sink)
        for (i in 0 until 20) pipeline.onDetection(TestHands.openPalm(0.5f, 0.5f, 1000L + i * dt), aspect, 1000L + i * dt, 1000L + i * dt)
        assertFalse(pipeline.snapshot().state.handVisible)
        assertEquals(0, sink.dx)
    }

    @Test
    fun openHandMovingTowardTheLeftOfTheImageMovesTheCursorRight() {
        val run = Run()
        run.palm(12)
        var x = 0.5f
        run.feed(20) { x -= 0.006f; TestHands.openPalm(x, 0.5f, it) }
        assertTrue("dx=${run.sink.dx}", run.sink.dx > 20)
        assertTrue("dy=${run.sink.dy}", Math.abs(run.sink.dy) < run.sink.dx / 4)
        assertEquals(ActionKind.MOVE, run.pipeline.snapshot().action)
    }

    @Test
    fun fingerPointClicksOnceAndReleasesTheButton() {
        val run = Run()
        run.palm(12)
        run.index(15)
        run.palm(12)
        assertEquals(1, run.sink.downs(0))
        assertEquals(1, run.sink.ups(0))
        assertEquals(0, run.sink.downs(1))
    }

    @Test
    fun stopReleasesAHeldDragAndLateResultsAreIgnored() {
        val run = Run()
        run.palm(12)
        run.drag(15)
        assertEquals(1, run.sink.downs(0))
        assertEquals(0, run.sink.ups(0))
        assertEquals(ActionKind.DRAG, run.pipeline.snapshot().action)

        run.pipeline.stop()
        assertEquals(1, run.sink.ups(0))
        run.drag(15) // a late callback after the screen paused
        assertEquals(1, run.sink.downs(0))
        assertEquals(1, run.sink.ups(0))
    }

    @Test
    fun stalledResultsReleaseTheDragThroughTheWatchdog() {
        val run = Run()
        run.palm(12)
        run.drag(15)
        assertEquals(1, run.sink.downs(0))
        val last = run.t
        // Results stop arriving (camera stalled): the watchdog says "no hand" a few times per second.
        var now = last
        while (now < last + 1500) {
            now += 100
            run.pipeline.tick(now)
        }
        assertEquals(1, run.sink.ups(0))
        assertEquals(ActionKind.NO_HAND, run.pipeline.snapshot().action)
    }

    @Test
    fun watchdogDoesNothingWhileResultsKeepComing() {
        val run = Run()
        run.palm(12)
        run.drag(15)
        // A tick shortly after a result must not look like a lost hand.
        run.pipeline.tick(run.t - dt + 50)
        assertEquals(0, run.sink.ups(0))
        assertEquals(ActionKind.DRAG, run.pipeline.snapshot().action)
    }

    @Test
    fun pauseReleasesTheDragAndSuspendsEveryAction() {
        val run = Run()
        run.palm(12)
        run.drag(15)
        run.pipeline.setPaused(true)
        assertEquals(1, run.sink.ups(0))
        assertEquals(ActionKind.PAUSED, run.pipeline.snapshot().action)
        assertTrue(run.pipeline.isPaused())

        run.palm(10)
        run.index(15)
        run.palm(10)
        assertEquals(1, run.sink.downs(0)) // no new click while paused

        run.pipeline.setPaused(false)
        run.palm(12)
        run.index(15)
        run.palm(12)
        assertEquals(2, run.sink.downs(0)) // works again after resuming
    }

    @Test
    fun optionsApplyLive() {
        val run = Run()
        run.palm(12)
        run.pipeline.updateConfig(GestureConfig(leftClickEnabled = false))
        run.index(20)
        run.palm(10)
        assertEquals(0, run.sink.downs(0))

        run.pipeline.updateConfig(GestureConfig(leftClickEnabled = true))
        run.palm(10)
        run.index(15)
        run.palm(10)
        assertEquals(1, run.sink.downs(0))
    }

    @Test
    fun frameRateAndLatencyAreMeasured() {
        val run = Run()
        run.palm(61) // 61 frames at 33 ms = a little over 2 s
        val snap = run.pipeline.snapshot()
        assertEquals(20, snap.latencyMs)
        assertTrue("fps=${snap.fps}", snap.fps in 28..32)
    }

    @Test
    fun timeNeverRunsBackwardsAfterAWatchdogTick() {
        val run = Run()
        run.palm(12)
        run.pipeline.tick(run.t + 600) // pushes the engine clock ahead
        // A late result with an older capture time must not crash or rewind the engine.
        run.pipeline.onDetection(TestHands.openPalm(0.5f, 0.5f, run.t), aspect, run.t, run.t + 700)
        run.t += 700
        run.palm(12)
        assertEquals(ActionKind.MOVE, run.pipeline.snapshot().action)
    }

    @Test
    fun allHandsReachTheEngineAndTwoThumbsTogetherMinimizeOnce() {
        val run = Run()
        run.feed(12) { null }
        repeat(20) {
            run.pipeline.onDetection(
                listOf(TestHands.openPalm(0.5f, 0.5f, run.t), TestHands.openPalm(0.51f, 0.5f, run.t)), 0.75f, run.t, run.t + 20,
            )
            run.t += 33
        }
        assertEquals(listOf(1), run.sink.windowActions)
        val snap = run.pipeline.snapshot()
        assertEquals(2, snap.frames.size)
        assertEquals(0, snap.state.primaryIndex)
    }

    @Test
    fun oneHandNeverMinimizes() {
        val run = Run()
        run.palm(40)
        assertTrue(run.sink.windowActions.isEmpty())
        assertEquals(1, run.pipeline.snapshot().frames.size)
    }

    @Test
    fun theWatchdogEmptiesTheHandList() {
        val run = Run()
        run.palm(12)
        run.pipeline.tick(run.t + 1000)
        assertTrue(run.pipeline.snapshot().frames.isEmpty())
    }
}
