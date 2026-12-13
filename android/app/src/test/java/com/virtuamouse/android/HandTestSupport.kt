package com.virtuamouse.android

import java.nio.ByteBuffer
import com.virtuamouse.android.gesture.GestureSink
import com.virtuamouse.android.gesture.HandFrame
import com.virtuamouse.android.gesture.Landmark

/** Records what the engine sends to the PC. */
class RecordingSink : GestureSink {
    var dx = 0
    var dy = 0
    val buttons = ArrayList<Pair<Int, Boolean>>()
    val windowActions = ArrayList<Int>()
    override fun move(dx: Int, dy: Int) {
        this.dx += dx
        this.dy += dy
    }

    override fun button(button: Int, down: Boolean) {
        buttons.add(button to down)
    }

    override fun windowAction(action: Int) {
        windowActions.add(action)
    }

    fun downs(button: Int) = buttons.count { it == button to true }
    fun ups(button: Int) = buttons.count { it == button to false }
}

/**
 * A small geometric hand for the glue tests (image landmarks only, y down, upright, fingers up). Extended finger:
 * straight line up; curled finger: the tip comes back down next to the palm.
 */
object TestHands {
    private val mcpDx = floatArrayOf(-0.045f, -0.015f, 0.015f, 0.045f) // index, middle, ring, pinky
    private val ext = floatArrayOf(0.060f, 0.040f, 0.032f) // MCP->PIP, PIP->DIP, DIP->TIP
    private val tipScale = floatArrayOf(1.0f, 1.1f, 1.0f, 0.8f)

    fun frame(
        cx: Float, cy: Float, index: Boolean, middle: Boolean, ring: Boolean, pinky: Boolean,
        t: Long, hand: String? = null,
    ): HandFrame {
        val pts = ArrayList<Landmark>()
        val wrist = Landmark(cx, cy + 0.16f, 0f)
        pts.add(wrist)
        // Thumb (1..4): out to the side, tolerated by the classifier.
        pts.add(Landmark(cx - 0.05f, cy + 0.12f, 0f))
        pts.add(Landmark(cx - 0.085f, cy + 0.09f, 0f))
        pts.add(Landmark(cx - 0.11f, cy + 0.06f, 0f))
        pts.add(Landmark(cx - 0.13f, cy + 0.04f, 0f))
        val extended = booleanArrayOf(index, middle, ring, pinky)
        for (f in 0 until 4) {
            val x = cx + mcpDx[f]
            val s = tipScale[f]
            val mcp = Landmark(x, cy, 0f)
            if (extended[f]) {
                val pip = Landmark(x, cy - ext[0] * s, 0f)
                val dip = Landmark(x, pip.y - ext[1] * s, 0f)
                val tip = Landmark(x, dip.y - ext[2] * s, 0f)
                pts.addAll(listOf(mcp, pip, dip, tip))
            } else {
                val pip = Landmark(x, cy - 0.030f * s, 0f)
                val dip = Landmark(x, pip.y + 0.025f * s, 0f)
                val tip = Landmark(x, dip.y + 0.030f * s, 0f)
                pts.addAll(listOf(mcp, pip, dip, tip))
            }
        }
        return HandFrame(t, pts, null, hand, 0.95f)
    }

    fun openPalm(cx: Float, cy: Float, t: Long) = frame(cx, cy, true, true, true, true, t)
    fun index(cx: Float, cy: Float, t: Long) = frame(cx, cy, true, false, false, false, t)
    fun indexPinky(cx: Float, cy: Float, t: Long) = frame(cx, cy, true, false, false, true, t)
    fun fist(cx: Float, cy: Float, t: Long) = frame(cx, cy, false, false, false, false, t)
}

/** A tracker the tests drive by hand: no native code. */
class FakeHandDetector(val listener: HandDetectorListener, override val backend: String = "CPU") : HandDetector {
    @Volatile var closed = false
    @Volatile var frames = 0
    @Volatile var lastRotation = -1
    @Volatile var lastTimestamp = -1L
    @Volatile var lastSize = 0 to 0
    @Volatile var lastBytes = -1
    var threadName: String? = null

    override fun detect(rgba: ByteBuffer, width: Int, height: Int, rotationDegrees: Int, timestampMs: Long) {
        frames++
        lastSize = width to height
        lastBytes = rgba.capacity()
        lastRotation = rotationDegrees
        lastTimestamp = timestampMs
    }

    override fun close() {
        closed = true
    }
}

/** A factory that records its calls (and the thread it ran on). */
class FakeDetectorFactory(private val failWith: String? = null) : HandDetectorFactory {
    @Volatile var created: FakeHandDetector? = null
    @Volatile var createdOn: String? = null
    @Volatile var calls = 0
    @Volatile var lastAllowGpu: Boolean? = null
    @Volatile var lastNumHands: Int? = null

    override fun create(context: android.content.Context, listener: HandDetectorListener, allowGpu: Boolean, numHands: Int): HandDetector {
        calls++
        lastAllowGpu = allowGpu
        lastNumHands = numHands
        createdOn = Thread.currentThread().name
        if (failWith != null) throw HandDetectorException(failWith)
        return FakeHandDetector(listener).also { created = it }
    }
}
