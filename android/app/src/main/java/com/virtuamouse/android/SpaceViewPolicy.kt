package com.virtuamouse.android

import kotlin.math.atan
import kotlin.math.max
import kotlin.math.min

/**
 * Small pure-Kotlin (no android.*) decisions of the SpaceView screen (head + hands from the front camera), so they are
 * unit-tested on the JVM: what goes to the PC and when, which frames go to which model, which camera is the widest.
 */

/** Shortest time between two HEAD_POSE (or two HAND_FRAME) messages: up to about 60 per second, so a result is never held back. */
const val STREAM_GAP_MS = 16L

/**
 * What goes to the PC and when, for the hands: at most one HAND_FRAME per [minGapMs] (up to 60 per second: practically every
 * result, the gap only absorbs the jitter of the clock) while a hand is seen; when the last hand disappears one frame with
 * 0 hands, then one every [noHandEveryMs] ms (so the PC can tell "no hand" from "phone gone"). [send] returns false when
 * the message was not sent: it is then retried with the next frame.
 */
class HandFrameStreamer(
    private val minGapMs: Long = STREAM_GAP_MS,
    private val noHandEveryMs: Long = 500L,
    private val send: (tMs: Long, hands: List<Protocol.HandWire>) -> Boolean,
) {
    private var lastHandsSentAt = Long.MIN_VALUE / 2
    private var lastEmptySentAt = Long.MIN_VALUE / 2
    private var handsActive = false

    /** [hands] were measured at [nowMs]; an empty list is the same as [onNoHands]. Returns true if a message was sent. */
    fun onHands(hands: List<Protocol.HandWire>, nowMs: Long): Boolean {
        if (hands.isEmpty()) return onNoHands(nowMs)
        handsActive = true
        if (nowMs - lastHandsSentAt < minGapMs) return false
        val sent = send(nowMs, hands)
        if (sent) lastHandsSentAt = nowMs
        return sent
    }

    /** No hand in the picture (or no picture) at [nowMs]. Returns true if a message was sent. */
    fun onNoHands(nowMs: Long): Boolean {
        if (!handsActive && nowMs - lastEmptySentAt < noHandEveryMs) return false
        val sent = send(nowMs, emptyList())
        if (sent) {
            lastEmptySentAt = nowMs
            handsActive = false
        }
        return sent
    }
}

/**
 * Which models run on the next camera frame. With only one switch on that model runs every frame. With both on they
 * run together (each model has its own thread, and drops the frames that arrive while it is still busy), so a slow one
 * never holds the other back. Only when the slowest of the two needs more than [budgetMs] (two camera frames: below that
 * each model still sees more frames than it would get by taking turns, 15 per second) the frames are shared out: one for
 * the face, the next for the hands, and so on. While they take turns the measured times are those of a model running
 * alone, so the way back to "together" is judged on their sum. The measured time of each model is the delay between
 * handing it a frame and its result.
 */
class TrackerSchedule(private val budgetMs: Double = 66.0) {
    private var headMs = 0.0
    private var handsMs = 0.0
    private var turn = 0

    /** True while the frames are being shared out (shown on the screen). */
    @Volatile
    var alternating = false
        private set

    class Plan(val head: Boolean, val hands: Boolean)

    @Synchronized
    fun onHeadLatency(ms: Double) {
        headMs = ema(headMs, ms)
        update()
    }

    @Synchronized
    fun onHandsLatency(ms: Double) {
        handsMs = ema(handsMs, ms)
        update()
    }

    private fun ema(old: Double, sample: Double): Double = if (old == 0.0) sample else old + (sample - old) * 0.2

    // Two limits so it does not flip back and forth around the budget.
    private fun update() {
        if (!alternating && max(headMs, handsMs) > budgetMs) alternating = true
        else if (alternating && headMs + handsMs < budgetMs * 0.8) alternating = false
    }

    @Synchronized
    fun next(headOn: Boolean, handsOn: Boolean): Plan {
        if (!headOn || !handsOn) return Plan(headOn, handsOn)
        if (!alternating) return Plan(head = true, hands = true)
        turn++
        return if (turn % 2 == 0) Plan(head = true, hands = false) else Plan(head = false, hands = true)
    }
}

/** The widest front camera (a lens behind a logical camera counts too). Pure: the Camera2 numbers come in as [Candidate]s. */
object FrontCameraPicker {

    /**
     * [cameraId] = the id CameraX opens; [physicalId] = the lens behind it (null = the camera itself); [focalMm] and the size of
     * its active pixel array in mm; [minZoom] = the lowest zoom ratio the camera takes (below 1 = it widens the view, e.g.
     * by switching to its ultra-wide lens).
     */
    class Candidate(
        val cameraId: String,
        val physicalId: String?,
        val focalMm: Float,
        val sensorWmm: Float,
        val sensorHmm: Float,
        val minZoom: Float = 1f,
    )

    /** Horizontal field of view in degrees of the 4:3 landscape picture the screen asks for, at the lowest zoom. */
    fun hfovDeg(c: Candidate): Double {
        if (!(c.focalMm > 0f) || !(c.sensorWmm > 0f) || !(c.sensorHmm > 0f)) return 0.0
        val wide = max(c.sensorWmm, c.sensorHmm).toDouble()
        val narrow = min(c.sensorWmm, c.sensorHmm).toDouble()
        val covered = min(wide, narrow * 4.0 / 3.0)
        val zoom = if (c.minZoom > 0f && c.minZoom < 1f) c.minZoom.toDouble() else 1.0
        return Math.toDegrees(2 * atan(covered / (2 * c.focalMm * zoom)))
    }

    /** The candidate with the widest view; within half a degree the camera itself beats a lens behind it, then the lowest id. */
    fun pick(candidates: List<Candidate>): Candidate? {
        val usable = candidates.filter { hfovDeg(it) > 0.0 }
        val best = usable.maxOfOrNull { hfovDeg(it) } ?: return null
        return usable.filter { hfovDeg(it) >= best - 0.5 }
            .sortedWith(compareBy<Candidate>({ it.physicalId != null }, { it.cameraId }, { it.physicalId ?: "" }))
            .first()
    }

    /** "camera 1" or "camera 1 (lens 3)", for the screen. */
    fun label(c: Candidate): String = "camera ${c.cameraId}" + (c.physicalId?.let { " (lens $it)" } ?: "")
}

/** What the middle of the SpaceView screen says, most important first (pure, JVM-testable). */
object SpaceViewMessages {
    fun pick(
        headOn: Boolean,
        handsOn: Boolean,
        trackerError: String?,
        cameraError: String?,
        trackersReady: Boolean,
        connected: Boolean,
        faceSeen: Boolean,
        handSeen: Boolean,
        reconnecting: Boolean = false,
    ): String? = when {
        // Both off wins over a camera error: nothing uses the camera now, and the error comes back when a switch is turned on.
        !headOn && !handsOn -> "Turn on Head or Hands: both are off."
        trackerError != null -> trackerError
        cameraError != null -> cameraError
        !trackersReady -> "Starting the trackers…"
        !connected && reconnecting -> "Connecting to the PC…"
        !connected -> "Not connected to a PC: open the main screen and connect first."
        headOn && !faceSeen && !(handsOn && handSeen) ->
            if (handsOn) "No face or hand found. Look at the phone, in good light." else "No face found. Look at the phone, in good light."
        !headOn && handsOn && !handSeen -> "No hand found. Show your hand to the camera."
        else -> null
    }
}
