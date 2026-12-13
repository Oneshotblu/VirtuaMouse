package com.virtuamouse.android

import com.virtuamouse.android.gesture.EngineState
import com.virtuamouse.android.gesture.GestureConfig
import com.virtuamouse.android.gesture.GestureEngine
import com.virtuamouse.android.gesture.GestureSink
import com.virtuamouse.android.gesture.HandFrame
import com.virtuamouse.android.gesture.Pose
import com.virtuamouse.android.gesture.Special
import com.virtuamouse.android.gesture.TwoHandTarget
import kotlin.math.abs

/** What the screen shows for the gesture the engine currently recognises. */
enum class ActionKind(val title: String) {
    NO_HAND("No hand"),
    READY("Hand ready"),
    MOVE("Move"),
    LEFT_CLICK("Left click"),
    RIGHT_CLICK("Right click"),
    DRAG("Drag"),
    PINCH_CLICK("Click"),
    PINCH_DOUBLE("Double click"),
    PINCH_RIGHT("Right click"),
    MINIMIZE("Minimize window"),
    ZOOM("Zoom"),
    SCROLL("Scroll"),
    HSCROLL("Horizontal scroll"),
    FIST("Paused (fist)"),
    PAUSED("Paused"),
}

object GestureDisplay {
    fun actionOf(state: EngineState, paused: Boolean): ActionKind = when {
        paused -> ActionKind.PAUSED
        !state.handVisible -> ActionKind.NO_HAND
        state.twoHand == TwoHandTarget.ZOOM -> ActionKind.ZOOM
        state.twoHand == TwoHandTarget.SCROLL -> ActionKind.SCROLL
        state.twoHand == TwoHandTarget.HSCROLL -> ActionKind.HSCROLL
        state.special == Special.CLICK -> ActionKind.PINCH_CLICK
        state.special == Special.DOUBLE_CLICK -> ActionKind.PINCH_DOUBLE
        state.special == Special.RIGHT_CLICK -> ActionKind.PINCH_RIGHT
        state.special == Special.MINIMIZE -> ActionKind.MINIMIZE
        state.dragging -> ActionKind.DRAG
        else -> when (state.stablePose) {
            Pose.OPEN_PALM -> ActionKind.MOVE
            Pose.INDEX -> ActionKind.LEFT_CLICK
            Pose.INDEX_MIDDLE -> ActionKind.RIGHT_CLICK
            Pose.INDEX_PINKY -> ActionKind.DRAG
            Pose.FIST -> ActionKind.FIST
            Pose.NONE -> ActionKind.NO_HAND
            Pose.OTHER -> ActionKind.READY
        }
    }
}

/** The one message shown in the middle of the preview: the most important thing the person has to know. */
object GestureMessages {
    fun pick(
        detectorError: String?,
        cameraError: String?,
        detectorReady: Boolean,
        connected: Boolean,
        paused: Boolean,
        action: ActionKind,
    ): String? = when {
        detectorError != null -> detectorError
        cameraError != null -> cameraError
        !detectorReady -> "Starting the hand tracker…"
        !connected -> "Waiting for the PC connection…"
        paused -> "Paused. Tap Resume to control the PC again."
        action == ActionKind.NO_HAND -> "Show your open hand to the camera"
        else -> null
    }
}

/** Everything the screen needs to draw one refresh. */
class GestureSnapshot(
    val state: EngineState,
    val action: ActionKind,
    /** Every hand of the last result; [EngineState.primaryIndex] says which one moves the cursor. */
    val frames: List<HandFrame>,
    val imageAspect: Float,
    val fps: Int,
    val latencyMs: Int,
    val paused: Boolean,
)

/**
 * Glue between the tracker and the [GestureEngine]: serialises the engine (tracker thread, UI thread and watchdog
 * all touch it), keeps monotonic time, feeds "no hand" when results stop arriving (so a held drag is released),
 * and measures the frame rate and latency. Pure Kotlin: unit-tested on the JVM.
 */
class GesturePipeline(initialConfig: GestureConfig, sink: GestureSink) {

    private val lock = Any()
    private val engine = GestureEngine(initialConfig, sink)
    private var config = initialConfig
    private var active = false
    private var paused = false
    private var lastNowMs = Long.MIN_VALUE
    private var lastResultMs = Long.MIN_VALUE
    private var lastFrames: List<HandFrame> = emptyList()
    private var imageAspect = initialConfig.imageAspect

    // Frame-rate window (results per second) and the latency of the latest result.
    private var windowStartMs = 0L
    private var windowCount = 0
    private var fps = 0
    private var latencyMs = 0

    /** Starts accepting results (screen resumed). */
    fun start() = synchronized(lock) {
        active = true
        lastNowMs = Long.MIN_VALUE
        lastResultMs = Long.MIN_VALUE
        lastFrames = emptyList()
        windowStartMs = 0L
        windowCount = 0
        fps = 0
        latencyMs = 0
    }

    /** Stops accepting results and releases whatever the engine holds (screen paused). Late results are ignored. */
    fun stop() = synchronized(lock) {
        active = false
        lastFrames = emptyList()
        engine.reset()
    }

    fun setPaused(value: Boolean) = synchronized(lock) {
        if (paused == value) return@synchronized
        paused = value
        // Pause releases a held drag at once; resuming starts from a clean engine.
        engine.reset()
    }

    fun isPaused(): Boolean = synchronized(lock) { paused }

    fun updateConfig(newConfig: GestureConfig) = synchronized(lock) {
        // The aspect belongs to the camera frames, not to the options the person edits.
        config = newConfig.copy(imageAspect = imageAspect)
        engine.updateConfig(config)
    }

    /**
     * One tracker result ([frames] empty = no hand). [captureMs] is the camera-side time of the frame (monotonic
     * clock in ms), [nowMs] is the time the result arrived (same clock), used for the latency figure.
     */
    fun onDetection(frame: HandFrame?, aspect: Float, captureMs: Long, nowMs: Long): Unit =
        onDetection(listOfNotNull(frame), aspect, captureMs, nowMs)

    fun onDetection(frames: List<HandFrame>, aspect: Float, captureMs: Long, nowMs: Long): Unit = synchronized(lock) {
        if (!active) return@synchronized
        if (aspect > 0f && abs(aspect - imageAspect) > ASPECT_EPSILON) {
            imageAspect = aspect
            config = config.copy(imageAspect = aspect)
            engine.updateConfig(config)
        }
        val t = monotonic(captureMs)
        lastResultMs = t
        lastFrames = frames
        latencyMs = (nowMs - captureMs).coerceAtLeast(0L).toInt()
        countFrame(nowMs)
        if (!paused) engine.onFrame(frames, t)
    }

    /**
     * Watchdog, called a few times per second: when no result arrived for [STALL_MS] (camera stalled, tracker
     * busy, nothing in view) the engine is told "no hand" so it stops the cursor and releases a held drag.
     */
    fun tick(nowMs: Long) = synchronized(lock) {
        if (!active) return@synchronized
        if (lastResultMs != Long.MIN_VALUE && nowMs - lastResultMs < STALL_MS) return@synchronized
        if (nowMs - windowStartMs > WINDOW_MS * 2) {
            fps = 0
            windowCount = 0
            windowStartMs = nowMs
        }
        lastFrames = emptyList()
        if (!paused) engine.onFrame(emptyList(), monotonic(nowMs))
    }

    fun snapshot(): GestureSnapshot = synchronized(lock) {
        val state = engine.state
        GestureSnapshot(state, GestureDisplay.actionOf(state, paused), lastFrames, imageAspect, fps, latencyMs, paused)
    }

    private fun monotonic(t: Long): Long {
        val value = if (t <= lastNowMs) lastNowMs else t
        lastNowMs = value
        return value
    }

    private fun countFrame(nowMs: Long) {
        if (windowStartMs == 0L) windowStartMs = nowMs
        windowCount++
        val elapsed = nowMs - windowStartMs
        if (elapsed >= WINDOW_MS) {
            fps = (windowCount * 1000f / elapsed).toInt()
            windowCount = 0
            windowStartMs = nowMs
        }
    }

    companion object {
        /** No result for this long: tell the engine that the hand is gone. */
        const val STALL_MS = 200L
        private const val WINDOW_MS = 1000L
        private const val ASPECT_EPSILON = 0.01f
    }
}
