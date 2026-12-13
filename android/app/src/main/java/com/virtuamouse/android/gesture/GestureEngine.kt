package com.virtuamouse.android.gesture

import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Turns a stream of hand frames into mouse actions: open palm = move, index = left click, index + middle =
 * right click, index + little finger = drag, fist = clutch (pause). Thumb tip against the index tip = the LEFT
 * button: released before 500 ms without moving = click (twice within the double-pinch time = double click),
 * moving while closed = drag (button down at the frozen point, up on release), closed and still for 500 ms = right
 * click once. Both hands pinching = two-hand mode: the distance between the hands zooms or scrolls. With two hands
 * in view, the thumb tips together = minimize the PC window. Pure Kotlin, no Android dependencies.
 *
 * One hand (the "primary" one) moves the cursor and makes the one-hand gestures; the second hand only counts for
 * the two-hand pinch and the two-thumbs gesture. Safe to call from different threads (frames from the camera
 * thread, config / reset from the UI thread). Every button-down sent to the sink is always followed by its button-up.
 */
class GestureEngine(config: GestureConfig, private val sink: GestureSink) {

    private class Move(val t: Long, val dx: Int, val dy: Int)

    /** Thumb tip against the index tip of one hand: distance with hysteresis, [held] = stable for a short time. */
    private class PinchTracker {
        var raw = false
        var rawSince = 0L
        private var rawFrames = 0
        var held = false

        /** True when [held] changed. */
        fun update(d: Double, now: Long, mayStart: Boolean): Boolean {
            val r = if (raw) d < PINCH_OPEN_AT else (d < PINCH_CLOSED_AT && mayStart)
            if (r != raw) {
                raw = r
                rawSince = now
                rawFrames = 1
            } else {
                rawFrames++
            }
            if (r == held || now - rawSince < PINCH_STABLE_MS || rawFrames < 2) return false
            held = r
            return true
        }

        fun clear() {
            raw = false
            held = false
            rawFrames = 0
        }
    }

    /** IDLE = no pinch; PENDING = closed, nothing sent yet; DRAG = left button down; DONE = used up, wait for the release. */
    private enum class Phase { IDLE, PENDING, DRAG, DONE }

    private var cfg = sanitize(config)
    private var filterX = newFilter()
    private var filterY = newFilter()

    // pose tracking
    private var scores = FloatArray(5)
    private var classifiedPrev = Pose.NONE // classifier output (before "disabled" mapping): hysteresis memory
    private var rawPose = Pose.NONE
    private var stablePose = Pose.NONE
    private var rawSinceMs = 0L
    private var rawFrames = 0
    private var divergedAtMs = -1L // when the raw pose first left the stable pose (-1 = raw == stable)
    private var handVisible = false
    private var hasHand = false
    private var lastHandMs = 0L
    private var lastFrameMs = 0L
    private var dragging = false

    // primary hand: palm centre (aspect-corrected image units) and its index in the list of the last frame
    private var primaryIndex = -1
    private var primX = 0.0
    private var primY = 0.0

    // movement
    private var moving = false
    private var refX = 0.0
    private var refY = 0.0
    private var lastMoveMs = 0L
    private var remX = 0.0
    private var remY = 0.0
    private val moves = ArrayDeque<Move>()
    private var freezeUntilMs = 0L // cursor frozen (and pose clicks held back) until then

    // pinch of the primary hand (A) and of the other hand (B, only for the two-hand pinch)
    private val pinchA = PinchTracker()
    private val pinchB = PinchTracker()
    private var phase = Phase.IDLE
    /** true when the non-dominant (B) pinch became raw before the dominant (A) pinch. */
    private var bPinchedFirst = false
    private var pinchRefX = 0.0 // palm centre when the fingers began to close: movement from here starts a drag
    private var pinchRefY = 0.0
    private var rightSent = false // the right click of this hold already went out: nothing on release
    private var lastPinchClickMs = NEVER
    private var lastPinchButton = -1
    private var pinchKind = Special.NONE
    private var pinchShownUntilMs = 0L

    // two-hand pinch: distance between the two pinch points drives zoom / scroll
    private var twoHand = false
    private var twoFilter = newFilter()
    private var twoLn = 0.0 // filtered ln(distance) * SCALE at the last frame
    private var twoRem = 0.0

    // two thumbs together = minimize
    private var closeSinceMs = -1L
    private var minimizeArmed = true // needs the thumbs apart again before the next one
    private var minimizeCooldownUntilMs = 0L
    private var minimizeShownUntilMs = 0L

    val state: EngineState
        @Synchronized get() = EngineState(
            rawPose, stablePose, dragging || phase == Phase.DRAG, handVisible, scores.copyOf(), label(), special(), primaryIndex,
            if (twoHand) cfg.twoHandTarget else null,
        )

    @Synchronized
    fun updateConfig(config: GestureConfig) {
        val old = cfg
        cfg = sanitize(config)
        if (old.smoothing != cfg.smoothing) {
            filterX = newFilter()
            filterY = newFilter()
        }
        moving = false // restart the movement reference with the new settings: never jump
        if (dragging && !cfg.dragEnabled) releaseDrag()
        if (!cfg.pinchClickEnabled) releasePinchDrag()
        if (twoHand && !cfg.twoHandPinchEnabled) endTwoHand(lastFrameMs)
    }

    /** Releases a held drag button and forgets everything about the current hand. */
    @Synchronized
    fun reset() {
        if (dragging) releaseDrag()
        releasePinchDrag()
        clearPose()
        handVisible = false
        hasHand = false
        primaryIndex = -1
        moving = false
        remX = 0.0
        remY = 0.0
        freezeUntilMs = 0L
        twoHand = false
        lastPinchClickMs = NEVER
        pinchShownUntilMs = 0L
        minimizeCooldownUntilMs = 0L
        minimizeShownUntilMs = 0L
        filterX.reset()
        filterY.reset()
    }

    /** One hand or none: shortcut for [onFrame] with a list. */
    fun onFrame(frame: HandFrame?, nowMs: Long): Unit = onFrame(listOfNotNull(frame), nowMs)

    /** [frames] = every hand found in this camera frame (empty = none). [nowMs] = monotonic clock in milliseconds. */
    @Synchronized
    fun onFrame(frames: List<HandFrame>, nowMs: Long) {
        lastFrameMs = nowMs
        val hands = frames.filter { it.image.size >= 21 }
        val primary = choosePrimary(hands)
        if (primary == null) {
            primaryIndex = -1
            onNoHand(nowMs)
        } else {
            primaryIndex = frames.indexOf(primary)
            onHand(primary, hands, nowMs)
        }
    }

    // ---- which hand ----

    /** The hand of the preferred side; between several, the one that was primary a moment ago, else the larger. */
    private fun choosePrimary(hands: List<HandFrame>): HandFrame? {
        val candidates = hands.filter { handMatches(it) }
        if (candidates.size <= 1) return candidates.firstOrNull()
        if (handVisible) return candidates.minBy { hypot(center(it)[0] - primX, center(it)[1] - primY) }
        return candidates.maxBy { handSize(it) }
    }

    private fun handMatches(frame: HandFrame): Boolean {
        val h = frame.handedness ?: return true
        return when (cfg.hand) {
            HandPref.ANY -> true
            HandPref.LEFT -> h.equals("left", ignoreCase = true)
            HandPref.RIGHT -> h.equals("right", ignoreCase = true)
        }
    }

    private fun aspect(): Double = if (cfg.imageAspect > 0f) cfg.imageAspect.toDouble() else 1.0

    /** Palm centre in aspect-corrected image units (x scaled by the aspect, so x and y distances compare). */
    private fun center(frame: HandFrame): DoubleArray {
        val c = anchor(frame.image)
        return doubleArrayOf(c[0] * aspect(), c[1])
    }

    /** Wrist to middle MCP in the image, aspect-corrected. */
    private fun handSize(frame: HandFrame): Double {
        val img = frame.image
        return hypot((img[0].x - img[9].x) * aspect(), (img[0].y - img[9].y).toDouble())
    }

    // ---- no hand ----

    private fun onNoHand(now: Long) {
        handVisible = false
        moving = false
        closeSinceMs = -1L
        minimizeArmed = true
        if (!hasHand) return
        val gap = now - lastHandMs
        if (gap > LOST_MS && (stablePose != Pose.NONE || rawPose != Pose.NONE)) clearPose()
        if (dragging && gap >= DRAG_RELEASE_MS) releaseDrag()
        if (gap >= DRAG_RELEASE_MS) releasePinchDrag()
    }

    // ---- hand present ----

    private fun onHand(frame: HandFrame, hands: List<HandFrame>, now: Long) {
        val c = center(frame)
        if (hasHand) {
            val gap = now - lastHandMs
            if (dragging && gap >= DRAG_RELEASE_MS) releaseDrag()
            if (gap >= DRAG_RELEASE_MS) releasePinchDrag()
            if (gap > LOST_MS) clearPose() // frames were not delivered during the dropout
            if (handVisible && hypot(c[0] - primX, c[1] - primY) > JUMP) { // another hand took over
                if (dragging) releaseDrag()
                releasePinchDrag()
                clearPose()
            }
        }
        primX = c[0]
        primY = c[1]
        hasHand = true
        handVisible = true
        lastHandMs = now

        scores = HandPoseClassifier.fingerScores(frame, cfg.imageAspect)
        val classified = HandPoseClassifier.classify(scores, classifiedPrev)
        classifiedPrev = classified
        val raw = if (enabled(classified)) classified else Pose.OTHER
        if (raw != rawPose) {
            rawPose = raw
            rawSinceMs = now
            rawFrames = 1
        } else {
            rawFrames++
        }

        if (raw == stablePose) {
            divergedAtMs = -1L
        } else if (divergedAtMs < 0) {
            divergedAtMs = now
        }

        // Pinch and two thumbs first: they freeze the cursor and hold back the clicks of the finger poses.
        pinch(frame, hands.firstOrNull { it !== frame }, now)
        twoThumbs(hands, now)

        if (raw != stablePose && now - rawSinceMs >= cfg.holdMs && rawFrames >= 2) {
            val old = stablePose
            val leftAt = if (divergedAtMs >= 0) divergedAtMs else now
            stablePose = raw
            divergedAtMs = -1L
            onStableChange(old, raw, leftAt, now)
        }

        if (divergedAtMs < 0 || phase == Phase.DRAG) trimMoves(now)
        track(frame, now)
    }

    private fun onStableChange(old: Pose, new: Pose, leftAt: Long, now: Long) {
        moving = false // any change of the stable pose restarts the movement reference
        if (dragging && new != Pose.INDEX_PINKY) {
            undoRecentMoves(leftAt) // drop where the release gesture began
            releaseDrag()
        }
        val busy = frozen(now) // a pinch or the two thumbs are on: the fingers are not meant as a pose
        when (new) {
            Pose.INDEX -> if (!busy) click(0, leftAt)
            Pose.INDEX_MIDDLE -> if (!busy) click(1, leftAt)
            Pose.INDEX_PINKY -> if (!dragging && !busy) {
                undoRecentMoves(leftAt) // pick up where the gesture began
                sink.button(0, true)
                dragging = true
            }
            else -> Unit
        }
    }

    private fun click(button: Int, leftAt: Long) {
        undoRecentMoves(leftAt) // the click lands where the transition began
        sink.button(button, true)
        sink.button(button, false)
    }

    private fun releaseDrag() {
        dragging = false
        sink.button(0, false)
    }

    private fun onePinchOn() = cfg.pinchClickEnabled || cfg.pinchRightClickEnabled

    private fun frozen(now: Long) =
        twoHand || (onePinchOn() && (pinchA.raw || pinchA.held)) || now < freezeUntilMs

    // ---- pinch: thumb tip against the index tip = the left button ----

    private fun pinch(frame: HandFrame, other: HandFrame?, now: Long) {
        val two = cfg.twoHandPinchEnabled && other != null
        val wasRawA = pinchA.raw
        val wasRawB = pinchB.raw
        // A fist also puts the thumb against the fingertips, and a pose drag is not interrupted.
        // But a "claw pinch" (tips touching, other fingers curled) is allowed even if classified as FIST.
        val clawA = HandPoseClassifier.isClawPinch(frame, cfg.imageAspect)
        val dA = if (onePinchOn() || two) pinchRatio(frame) else FAR
        val changedA = pinchA.update(dA, now, !dragging && (rawPose != Pose.FIST || clawA))
        if (!wasRawA && pinchA.raw) {
            pinchRefX = primX
            pinchRefY = primY
        }
        val dB = if (two) pinchRatio(other!!) else FAR
        if (two) pinchB.update(dB, now, !isFist(other!!)) else pinchB.clear()

        // Two-hand pinch: starts only when dominant (A) becomes held while non-dominant (B) is ALREADY held.
        // Decided once, when the dominant pinch begins: B must already have been closed on an earlier frame.
        if (!two) bPinchedFirst = false
        else if (!wasRawA && pinchA.raw) bPinchedFirst = wasRawB && pinchB.raw

        val both = two && pinchA.held && pinchB.held && bPinchedFirst
        if (both && !twoHand) beginTwoHand(frame, other!!, now, changedA && pinchA.held)
        if (!both && twoHand) endTwoHand(now)
        if (twoHand) {
            driveTwoHand(frame, other!!, now, dA < PINCH_CLOSED_AT && dB < PINCH_CLOSED_AT)
        } else if (changedA) {
            if (pinchA.held) pinchBegin() else pinchEnd(now)
        } else if (pinchA.held && phase == Phase.PENDING) {
            pinchPending(now)
        }
    }

    private fun pinchRatio(frame: HandFrame) = HandPoseClassifier.pinchRatio(frame, cfg.imageAspect) ?: FAR

    /** FIST blocks the pinch only when it's a real fist (thumb over middle phalanges), not a claw pinch (tips touching). */
    private fun isFist(frame: HandFrame) =
        HandPoseClassifier.classify(HandPoseClassifier.fingerScores(frame, cfg.imageAspect), Pose.NONE) == Pose.FIST
            && !HandPoseClassifier.isClawPinch(frame, cfg.imageAspect)

    /** The cursor goes back to where the pinch began (the next pinch of a double click: to where the first click was). */
    private fun pinchBegin() {
        rightSent = false
        val again = pinchA.rawSince - lastPinchClickMs <= cfg.doublePinchMs
        undoMovesSince(if (again) lastPinchClickMs else pinchA.rawSince - LOOKBACK_MS)
        moving = false
        phase = if (onePinchOn()) Phase.PENDING else Phase.DONE
    }

    /** Closed, nothing sent yet: the palm moves = drag, still for 500 ms = right click. */
    private fun pinchPending(now: Long) {
        if (hypot(primX - pinchRefX, primY - pinchRefY) > DRAG_START * aspect()) {
            if (cfg.pinchClickEnabled) {
                sink.button(0, true) // at the frozen point: the movement so far was never sent
                phase = Phase.DRAG
                moving = false
            } else {
                phase = Phase.DONE
            }
        } else if (cfg.pinchRightClickEnabled && now - pinchA.rawSince >= RIGHT_CLICK_HOLD_MS) {
            rightSent = true
            phase = Phase.DONE
            sink.button(1, true)
            sink.button(1, false)
            show(Special.RIGHT_CLICK, now, 1)
        }
    }

    private fun pinchEnd(now: Long) {
        freezeUntilMs = max(freezeUntilMs, now + PINCH_FREEZE_MS) // the second pinch of a double click lands on the same spot
        when (phase) {
            Phase.DRAG -> {
                undoMovesSince(pinchA.rawSince - LOOKBACK_MS) // the fingers opening are not meant as movement
                sink.button(0, false)
            }
            Phase.PENDING -> if (cfg.pinchClickEnabled) {
                val again = lastPinchButton == 0 && now - lastPinchClickMs <= cfg.doublePinchMs
                sink.button(0, true)
                sink.button(0, false)
                show(if (again) Special.DOUBLE_CLICK else Special.CLICK, now, 0)
            }
            else -> Unit
        }
        phase = Phase.IDLE
    }

    /** Lets go of the left button of a pinch drag (pinch lost, hand lost, pause, another hand). */
    private fun releasePinchDrag() {
        if (phase != Phase.DRAG) return
        sink.button(0, false)
        phase = Phase.DONE
    }

    private fun show(kind: Special, now: Long, button: Int) {
        pinchKind = kind
        pinchShownUntilMs = now + SHOWN_MS
        lastPinchClickMs = if (kind == Special.DOUBLE_CLICK) NEVER else now // a third pinch starts a new count
        lastPinchButton = button
    }

    // ---- both hands pinching: the distance between them = zoom / scroll ----

    private fun beginTwoHand(frame: HandFrame, other: HandFrame, now: Long, justClosed: Boolean) {
        releasePinchDrag() // LEFT UP first
        if (justClosed) undoMovesSince(pinchA.rawSince - LOOKBACK_MS)
        phase = Phase.DONE // this pinch is used up: nothing when it opens
        twoHand = true
        moving = false
        twoRem = 0.0
        twoFilter = newFilter()
        twoLn = twoFilter.filter(ln(pinchGap(frame, other)) * SCALE, now)
    }

    private fun endTwoHand(now: Long) {
        twoHand = false
        moving = false
        freezeUntilMs = max(freezeUntilMs, now + PINCH_FREEZE_MS)
    }

    /** [firm] = both pinches are really closed: while a pinch opens, the pinch point slides and must not count as distance. */
    private fun driveTwoHand(frame: HandFrame, other: HandFrame, now: Long, firm: Boolean) {
        val v = twoFilter.filter(ln(pinchGap(frame, other)) * SCALE, now)
        if (firm) twoRem += (v - twoLn) / SCALE * UNITS_PER_LN
        twoLn = v
        val units = twoRem.toInt()
        if (units == 0) return
        twoRem -= units
        when (cfg.twoHandTarget) {
            TwoHandTarget.ZOOM -> sink.zoom(units)
            TwoHandTarget.SCROLL -> sink.scroll(units, 0)
            TwoHandTarget.HSCROLL -> sink.scroll(0, units)
        }
    }

    /** Distance between the two pinch points (middle of thumb tip and index tip), aspect-corrected. */
    private fun pinchGap(a: HandFrame, b: HandFrame): Double {
        val asp = aspect()
        val ax = (a.image[4].x + a.image[8].x) / 2.0
        val ay = (a.image[4].y + a.image[8].y) / 2.0
        val bx = (b.image[4].x + b.image[8].x) / 2.0
        val by = (b.image[4].y + b.image[8].y) / 2.0
        return max(hypot((ax - bx) * asp, ay - by), 1e-6)
    }

    // ---- two hands: thumb tips together = minimize ----

    private fun twoThumbs(hands: List<HandFrame>, now: Long) {
        if (twoHand) { // the hands are pinching: the thumbs meeting is part of that, and not again right after it
            closeSinceMs = -1L
            minimizeArmed = false
            return
        }
        if (!cfg.thumbsMinimizeEnabled || hands.size < 2) {
            closeSinceMs = -1L
            minimizeArmed = true
            return
        }
        val a = hands[0]
        val b = hands[1]
        val asp = aspect()
        val gap = hypot((a.image[4].x - b.image[4].x) * asp, (a.image[4].y - b.image[4].y).toDouble())
        val size = (handSize(a) + handSize(b)) / 2.0
        if (size <= 1e-6 || gap >= THUMBS_TOGETHER * size) {
            closeSinceMs = -1L
            minimizeArmed = true
            return
        }
        freezeUntilMs = max(freezeUntilMs, now + THUMBS_FREEZE_MS) // the hands travel while they meet: not a cursor move
        if (closeSinceMs < 0) closeSinceMs = now
        if (!minimizeArmed || now < minimizeCooldownUntilMs || now - closeSinceMs < cfg.holdMs) return
        undoMovesSince(closeSinceMs - LOOKBACK_MS)
        moving = false
        sink.windowAction(WINDOW_MINIMIZE)
        minimizeArmed = false
        minimizeCooldownUntilMs = now + MINIMIZE_COOLDOWN_MS
        minimizeShownUntilMs = now + SHOWN_MS
    }

    // ---- movement ----

    private fun anchor(img: List<Landmark>): DoubleArray {
        var ax = 0.0
        var ay = 0.0
        for (i in ANCHOR) {
            ax += img[i].x
            ay += img[i].y
        }
        return doubleArrayOf(ax / ANCHOR.size, ay / ANCHOR.size)
    }

    private fun track(frame: HandFrame, now: Long) {
        val canMove = phase == Phase.DRAG || (rawPose == stablePose && !frozen(now) &&
            ((stablePose == Pose.OPEN_PALM && cfg.moveEnabled) || (stablePose == Pose.INDEX_PINKY && dragging)))
        if (!canMove) {
            moving = false
            return
        }
        val img = frame.image
        val c = anchor(img)
        val ax = c[0]
        val ay = c[1]
        val aspect = aspect()
        // image widths (isotropic), then flipped as configured, scaled so the filter's speed units are sensible
        val x = (if (cfg.mirrorX) -ax else ax) * SCALE
        val y = (if (cfg.invertY) -ay else ay) / aspect * SCALE

        if (!moving) {
            filterX.reset()
            filterY.reset()
            refX = filterX.filter(x, now)
            refY = filterY.filter(y, now)
            lastMoveMs = now
            remX = 0.0
            remY = 0.0
            moving = true
            return
        }
        val fx = filterX.filter(x, now)
        val fy = filterY.filter(y, now)
        val dt = maxOf(1L, now - lastMoveMs) / 1000.0
        val dX = (fx - refX) / SCALE
        val dY = (fy - refY) / SCALE
        val speed = hypot(dX, dY) / dt // image widths per second
        val accel = 1.0 + 0.6 * min(speed / 1.2, 2.0)
        val gain = cfg.sensitivity * PX_PER_WIDTH * accel
        remX += dX * gain
        remY += dY * gain
        val ix = remX.toInt()
        val iy = remY.toInt()
        remX -= ix
        remY -= iy
        refX = fx
        refY = fy
        lastMoveMs = now
        if (ix != 0 || iy != 0) {
            sink.move(ix, iy)
            moves.addLast(Move(now, ix, iy))
        }
    }

    /** Takes back the movement emitted around the moment the raw pose started to leave the stable one. */
    private fun undoRecentMoves(leftAt: Long) = undoMovesSince(leftAt - LOOKBACK_MS)

    private fun undoMovesSince(from: Long) {
        var sx = 0
        var sy = 0
        for (m in moves) {
            if (m.t >= from) {
                sx += m.dx
                sy += m.dy
            }
        }
        moves.clear()
        if (sx != 0 || sy != 0) sink.move(-sx, -sy)
    }

    private fun trimMoves(now: Long) {
        val keep = max(max(cfg.holdMs + 120L, MOTION_KEEP_MS), cfg.doublePinchMs + 200L)
        while (moves.isNotEmpty() && now - moves.first().t > keep) moves.removeFirst()
    }

    // ---- helpers ----

    private fun clearPose() {
        rawPose = Pose.NONE
        stablePose = Pose.NONE
        classifiedPrev = Pose.NONE
        rawFrames = 0
        divergedAtMs = -1L
        scores = FloatArray(5)
        moves.clear()
        if (phase != Phase.DRAG) { // a pinch drag survives a short dropout, like the pose drag; it is released after 400 ms
            pinchA.clear()
            phase = Phase.IDLE
        }
        pinchB.clear()
        twoHand = false
        rightSent = false
        closeSinceMs = -1L
        moving = false
    }

    private fun enabled(pose: Pose): Boolean = when (pose) {
        Pose.OPEN_PALM -> cfg.moveEnabled
        Pose.INDEX -> cfg.leftClickEnabled
        Pose.INDEX_MIDDLE -> cfg.rightClickEnabled
        Pose.INDEX_PINKY -> cfg.dragEnabled
        else -> true
    }

    private fun special(): Special = when {
        lastFrameMs < minimizeShownUntilMs -> Special.MINIMIZE
        (pinchA.held && rightSent) || lastFrameMs < pinchShownUntilMs -> pinchKind
        else -> Special.NONE
    }

    private fun label(): String = when {
        twoHand -> when (cfg.twoHandTarget) {
            TwoHandTarget.ZOOM -> "Zoom"
            TwoHandTarget.SCROLL -> "Scroll"
            TwoHandTarget.HSCROLL -> "Horizontal scroll"
        }
        special() == Special.MINIMIZE -> "Minimize window"
        special() == Special.DOUBLE_CLICK -> "Double click"
        special() == Special.RIGHT_CLICK -> "Right click"
        special() == Special.CLICK -> "Click"
        dragging || phase == Phase.DRAG -> "Drag"
        stablePose == Pose.OPEN_PALM -> "Move"
        stablePose == Pose.INDEX -> "Left click"
        stablePose == Pose.INDEX_MIDDLE -> "Right click"
        stablePose == Pose.FIST -> "Paused (fist)"
        !handVisible && stablePose == Pose.NONE -> "No hand"
        else -> "Ready"
    }

    private fun newFilter(): OneEuroFilter {
        val s = cfg.smoothing.toDouble()
        return OneEuroFilter(
            minCutoff = 3.0 + (0.6 - 3.0) * s,
            beta = 0.02 + (0.004 - 0.02) * s,
        )
    }

    private fun sanitize(c: GestureConfig) = c.copy(
        sensitivity = c.sensitivity.coerceIn(0.3f, 3f),
        smoothing = c.smoothing.coerceIn(0f, 1f),
        holdMs = c.holdMs.coerceIn(40, 250),
        doublePinchMs = c.doublePinchMs.coerceIn(200, 800),
    )

    private companion object {
        val ANCHOR = intArrayOf(0, 5, 9, 13, 17) // wrist + the four finger bases: palm centre, unaffected by finger curl
        const val SCALE = 1000.0 // filter works in thousandths of an image width
        const val PX_PER_WIDTH = 1600.0
        const val LOST_MS = 250L
        const val DRAG_RELEASE_MS = 400L
        const val LOOKBACK_MS = 100L
        const val NEVER = Long.MIN_VALUE / 2
        const val MOTION_KEEP_MS = 700L
        const val FAR = 1e9
        const val JUMP = 0.3 // palm centre travel between two frames (image heights) that can only be another hand
        const val SHOWN_MS = 400L // how long a click or minimize stays on the label

        // pinch: distance thumb tip to fingertip in hand sizes, with hysteresis, and a short stability time
        const val PINCH_CLOSED_AT = 0.30
        const val PINCH_OPEN_AT = 0.42
        const val PINCH_STABLE_MS = 60L
        const val PINCH_FREEZE_MS = 250L // after the release: the next pinch of a double click lands on the same spot
        const val RIGHT_CLICK_HOLD_MS = 500L // pinch closed and still this long (from the moment it closed) = right click
        const val DRAG_START = 0.015 // palm travel while the pinch is closed (image widths) that turns it into a drag

        // two-hand pinch: about one 120-unit step for every 8 % change of the distance between the hands
        val UNITS_PER_LN = 120.0 / ln(1.08)

        // two thumbs: tips closer than this share of the mean hand size
        const val THUMBS_TOGETHER = 0.35
        const val THUMBS_FREEZE_MS = 250L
        const val MINIMIZE_COOLDOWN_MS = 1500L
        const val WINDOW_MINIMIZE = 1
    }
}
