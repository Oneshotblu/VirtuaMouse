package com.virtuamouse.android

import android.os.SystemClock
import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * "Tap, then touch again and hold = drag", driven with real MotionEvents through [TouchpadView.onTouchEvent]
 * on a 3x-density screen (Galaxy S25+ class: touch slop 24 px, 1 dp = 3 px). Event times share the clock of
 * the view's long-press timer, like on a device.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "xxhdpi")
class TouchpadTapDragTest {

    private val log = ArrayList<String>()
    private lateinit var view: TouchpadView
    private var base = 0L

    @Before
    fun setUp() {
        TestEnv.reset()
        view = TouchpadView(TestEnv.app())
        view.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(2400, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(1000, android.view.View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, 2400, 1000)
        view.sink = object : TouchpadView.Sink {
            override fun move(dx: Float, dy: Float) { log += "move" }
            override fun leftClick() { log += "click" }
            override fun rightClick() { log += "right" }
            override fun middleClick() { log += "middle" }
            override fun scroll(vertical: Int, horizontal: Int) { log += "scroll" }
            override fun zoom(delta: Int) { log += "zoom" }
            override fun leftDown() { log += "down" }
            override fun leftUp() { log += "up" }
        }
        base = SystemClock.uptimeMillis()
    }

    /** One finger: DOWN at [t0], MOVEs at the given (time, x, y), UP at the last point's time. */
    private fun touch(t0: Long, x0: Float, y0: Float, vararg moves: Triple<Long, Float, Float>, upAt: Long) {
        val downTime = base + t0
        advanceTo(t0)
        send(downTime, downTime, MotionEvent.ACTION_DOWN, x0, y0)
        var lx = x0
        var ly = y0
        for ((t, x, y) in moves) {
            advanceTo(t)
            send(downTime, base + t, MotionEvent.ACTION_MOVE, x, y)
            lx = x
            ly = y
        }
        advanceTo(upAt)
        send(downTime, base + upAt, MotionEvent.ACTION_UP, lx, ly)
    }

    private fun advanceTo(t: Long) {
        val delta = base + t - SystemClock.uptimeMillis()
        if (delta > 0) ShadowLooper.idleMainLooper(delta, TimeUnit.MILLISECONDS)
    }

    private fun send(downTime: Long, eventTime: Long, action: Int, x: Float, y: Float) {
        val e = MotionEvent.obtain(downTime, eventTime, action, x, y, 0)
        view.onTouchEvent(e)
        e.recycle()
    }

    /** Resting finger: 1 px alternating jitter every 8 ms (about 120 Hz): cumulative path > touch slop, displacement ~1 px. */
    private fun jitter(from: Long, to: Long, x: Float, y: Float): Array<Triple<Long, Float, Float>> =
        (from..to step 8).mapIndexed { i, t ->
            Triple(t, x + if (i % 2 == 0) 1f else -1f, y + if (i % 3 == 0) 1f else -1f)
        }.toTypedArray()

    private fun drag(from: Long, to: Long, x: Float, y: Float, dx: Float): Array<Triple<Long, Float, Float>> =
        (from..to step 16).mapIndexed { i, t -> Triple(t, x + dx * (i + 1) / ((to - from) / 16 + 1), y) }.toTypedArray()

    private fun compact() = log.fold(ArrayList<String>()) { acc, s ->
        if (s != "move" || acc.lastOrNull() != "move") acc += s
        acc
    }

    @Test
    fun tapThenHeldTouchDragsWithButtonDown() {
        touch(0, 1000f, 500f, upAt = 90)
        assertEquals(listOf("click"), log)
        touch(220, 1020f, 505f, *drag(236, 700, 1020f, 505f, 400f), upAt = 720)
        assertEquals(listOf("click", "down", "move", "up"), compact())
    }

    @Test
    fun tapWithFingerJitterStillCountsAsATap() {
        touch(0, 1000f, 500f, *jitter(8, 100, 1000f, 500f), upAt = 110)
        assertEquals(listOf("click"), log)
        touch(230, 1000f, 500f, *drag(246, 700, 1000f, 500f, 300f), upAt = 720)
        assertEquals(listOf("click", "down", "move", "up"), compact())
    }

    @Test
    fun slowerTapOf200msStillCountsAsATap() {
        touch(0, 1000f, 500f, *jitter(8, 190, 1000f, 500f), upAt = 200)
        assertEquals(listOf("click"), log)
        touch(380, 1000f, 500f, *drag(396, 900, 1000f, 500f, 300f), upAt = 920)
        assertEquals(listOf("click", "down", "move", "up"), compact())
    }

    @Test
    fun secondTouchAt380msAnd58dpAwayStillDrags() {
        touch(0, 1000f, 500f, upAt = 90)
        // gap 380 ms after the UP, 58 dp = 174 px away
        touch(90 + 380, 1174f, 500f, *drag(486, 900, 1174f, 500f, 300f), upAt = 920)
        assertEquals(listOf("click", "down", "move", "up"), compact())
    }

    @Test
    fun secondTouchHeldStillWithJitterIsAHeldButtonNotARightClick() {
        touch(0, 1000f, 500f, upAt = 90)
        touch(230, 1000f, 500f, *jitter(238, 900, 1000f, 500f), upAt = 910)
        assertTrue(log.toString(), "right" !in log)
        assertEquals(listOf("click", "down", "up"), compact().filter { it != "move" })
    }

    @Test
    fun quickSecondTapWithoutMovingIsADoubleClick() {
        touch(0, 1000f, 500f, upAt = 80)
        touch(200, 1002f, 500f, *jitter(208, 260, 1002f, 500f), upAt = 280)
        assertEquals(listOf("click", "down", "up"), compact().filter { it != "move" })
    }

    @Test
    fun heldDragThatLaunchesTheButtonBeforeAnyMovement() {
        touch(0, 1000f, 500f, upAt = 90)
        advanceTo(220)
        send(base + 220, base + 220, MotionEvent.ACTION_DOWN, 1010f, 500f)
        assertEquals("button is down at once", listOf("click", "down"), log)
        advanceTo(236)
        send(base + 220, base + 236, MotionEvent.ACTION_MOVE, 1015f, 500f)
        assertTrue("first movement moves the pointer", log.last() == "move")
        send(base + 220, base + 250, MotionEvent.ACTION_UP, 1015f, 500f)
        assertEquals("up", log.last())
    }

    @Test
    fun longPressIsStillARightClick() {
        touch(0, 1000f, 500f, *jitter(8, 600, 1000f, 500f), upAt = 610)
        assertEquals(listOf("right"), log)
    }

    @Test
    fun noStuckButtonAfterThreeDragsInARow() {
        var t = 0L
        repeat(3) {
            touch(t, 1000f, 500f, upAt = t + 90)
            touch(t + 230, 1000f, 500f, *drag(t + 246, t + 600, 1000f, 500f, 200f), upAt = t + 620)
            t += 1500
        }
        assertEquals(3, log.count { it == "down" })
        assertEquals(3, log.count { it == "up" })
        assertTrue(abs(log.indexOfLast { it == "up" } - log.lastIndex) == 0)
    }
}
