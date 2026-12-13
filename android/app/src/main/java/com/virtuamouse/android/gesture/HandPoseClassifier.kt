package com.virtuamouse.android.gesture

import kotlin.math.acos
import kotlin.math.sqrt

/**
 * Finger-extension scores and pose classification from the 21 MediaPipe hand joints.
 *
 * Joint numbering: 0 wrist; thumb 1-4; index 5-8; middle 9-12; ring 13-16; pinky 17-20 (MCP, PIP, DIP, TIP).
 * Everything is measured in the hand's own proportions (hand size = wrist to middle MCP), so the result does
 * not depend on distance to the camera or on in-plane rotation. World landmarks (metres, 3-D) are preferred;
 * image landmarks are the fallback (x scaled by the image aspect so that x and y distances are comparable).
 */
object HandPoseClassifier {
    const val EXTENDED_AT = 0.65f
    const val CURLED_AT = 0.35f

    private const val JOINTS = 21
    private const val EPS = 1e-9

    /** Typical finger length (MCP to tip, straight) in hand sizes: index, middle, ring, pinky. */
    private val FINGER_LENGTH = doubleArrayOf(0.95, 1.05, 0.98, 0.75)

    /** Extension score 0..1 for thumb, index, middle, ring, pinky (0 = fully curled, 1 = fully extended). */
    fun fingerScores(frame: HandFrame, aspect: Float): FloatArray {
        val out = FloatArray(5)
        val p = points(frame, aspect) ?: return out
        out[0] = clean(thumbScore(p))
        for (f in 0..3) out[f + 1] = clean(fingerScore(p, 5 + 4 * f, FINGER_LENGTH[f]))
        return out
    }

    /**
     * Distance of the thumb tip (4) to the index tip (8), in hand sizes (wrist to middle MCP). World landmarks when
     * present, else the aspect-corrected image. Null when the hand has no usable size.
     */
    fun pinchRatio(frame: HandFrame, aspect: Float): Double? {
        val p = points(frame, aspect) ?: return null
        return dist(p[4], p[8]) / handSize(p)
    }

    /**
     * True if the thumb tip (4) is closer to the index tip (8) than to the index PIP joint (6).
     * A "claw pinch" (tips touching, other fingers curled) has dist(4,8) < dist(4,6).
     * A real fist (thumb over middle phalanges) has dist(4,8) >= dist(4,6).
     * Uses the same coordinate space as [pinchRatio]: world landmarks when present, else aspect-corrected image.
     */
    fun isClawPinch(frame: HandFrame, aspect: Float): Boolean {
        val p = points(frame, aspect) ?: return false
        val d48 = dist(p[4], p[8])
        val d46 = dist(p[4], p[6])
        return d48 < d46
    }

    /**
     * Pose from the finger scores with per-finger hysteresis: a finger is extended at >= 0.65, curled at <= 0.35,
     * and in between it keeps the state it had in [prev] (unknown, hence [Pose.OTHER], if [prev] says nothing).
     * The thumb is ignored.
     */
    fun classify(scores: FloatArray, prev: Pose): Pose {
        if (scores.size < 5) return Pose.OTHER
        val before = fingerStates(prev)
        val s = IntArray(4)
        for (i in 0..3) {
            val v = scores[i + 1]
            s[i] = when {
                v >= EXTENDED_AT -> 1
                v <= CURLED_AT -> -1
                else -> before[i]
            }
            if (s[i] == 0) return Pose.OTHER
        }
        val index = s[0]
        val middle = s[1]
        val ring = s[2]
        val pinky = s[3]
        return when {
            index == 1 && middle == 1 && ring == 1 && pinky == 1 -> Pose.OPEN_PALM
            index == 1 && middle == -1 && ring == -1 && pinky == -1 -> Pose.INDEX
            index == 1 && middle == 1 && ring == -1 && pinky == -1 -> Pose.INDEX_MIDDLE
            index == 1 && middle == -1 && ring == -1 && pinky == 1 -> Pose.INDEX_PINKY
            index == -1 && middle == -1 && ring == -1 && pinky == -1 -> Pose.FIST
            else -> Pose.OTHER
        }
    }

    /** Index..pinky state implied by a pose: +1 extended, -1 curled, 0 unknown. */
    private fun fingerStates(pose: Pose): IntArray = when (pose) {
        Pose.OPEN_PALM -> intArrayOf(1, 1, 1, 1)
        Pose.INDEX -> intArrayOf(1, -1, -1, -1)
        Pose.INDEX_MIDDLE -> intArrayOf(1, 1, -1, -1)
        Pose.INDEX_PINKY -> intArrayOf(1, -1, -1, 1)
        Pose.FIST -> intArrayOf(-1, -1, -1, -1)
        else -> intArrayOf(0, 0, 0, 0)
    }

    // ---- geometry ----

    private fun points(frame: HandFrame, aspect: Float): Array<DoubleArray>? {
        val world = frame.world
        if (world != null && world.size >= JOINTS) {
            val p = Array(JOINTS) { i -> doubleArrayOf(world[i].x.toDouble(), world[i].y.toDouble(), world[i].z.toDouble()) }
            if (handSize(p) > EPS) return p
        }
        val img = frame.image
        if (img.size >= JOINTS) {
            val a = if (aspect > 0f) aspect.toDouble() else 1.0
            val p = Array(JOINTS) { i -> doubleArrayOf(img[i].x * a, img[i].y.toDouble(), img[i].z * a) }
            if (handSize(p) > EPS) return p
        }
        return null
    }

    private fun handSize(p: Array<DoubleArray>): Double = dist(p[0], p[9])

    private fun fingerScore(p: Array<DoubleArray>, mcp: Int, typicalLength: Double): Double {
        val pip = mcp + 1
        val dip = mcp + 2
        val tip = mcp + 3
        // (a) straightness: bend at PIP and DIP, 0 deg = straight
        val atPip = angleDeg(sub(p[pip], p[mcp]), sub(p[dip], p[pip]))
        val atDip = angleDeg(sub(p[dip], p[pip]), sub(p[tip], p[dip]))
        val straight = 1.0 - ramp(0.6 * atPip + 0.4 * atDip, 15.0, 75.0)
        // (b) reach: wrist-to-tip over wrist-to-PIP, > 1.15 extended, < 1.0 curled
        val reachRatio = dist(p[0], p[tip]) / maxOf(dist(p[0], p[pip]), EPS)
        val reach = ramp(reachRatio, 1.0, 1.15)
        // (c) compactness: straight line MCP-TIP over the length of the finger, ~1 straight, ~0.3 fist.
        // The chain never counts as shorter than 80 % of a typical finger, so a finger that is foreshortened
        // in a flat 2-D projection (curling toward the camera) is not mistaken for a short straight one.
        val size = handSize(p)
        val chain = maxOf(dist(p[mcp], p[pip]) + dist(p[pip], p[dip]) + dist(p[dip], p[tip]), 0.8 * typicalLength * size)
        val compact = ramp(dist(p[mcp], p[tip]) / maxOf(chain, EPS), 0.55, 0.9)
        // Straightness alone is meaningless when the finger points at the camera (it projects to a straight
        // line), so it only counts in full when reach and compactness agree that the finger is out.
        val gate = 0.5 + 0.5 * minOf(reach, compact)
        return (0.4 * straight + 0.3 * reach + 0.3 * compact) * gate
    }

    private fun thumbScore(p: Array<DoubleArray>): Double {
        val size = handSize(p)
        val atMcp = angleDeg(sub(p[2], p[1]), sub(p[3], p[2]))
        val atIp = angleDeg(sub(p[3], p[2]), sub(p[4], p[3]))
        val straight = 1.0 - ramp(0.5 * atMcp + 0.5 * atIp, 10.0, 50.0)
        val away = ramp(dist(p[4], p[5]) / size, 0.4, 0.9)
        return 0.5 * straight + 0.5 * away
    }

    private fun clean(v: Double): Float = if (v.isFinite()) v.coerceIn(0.0, 1.0).toFloat() else 0f

    private fun ramp(x: Double, lo: Double, hi: Double): Double = ((x - lo) / (hi - lo)).coerceIn(0.0, 1.0)

    private fun sub(a: DoubleArray, b: DoubleArray) = doubleArrayOf(a[0] - b[0], a[1] - b[1], a[2] - b[2])

    private fun dist(a: DoubleArray, b: DoubleArray): Double {
        val dx = a[0] - b[0]
        val dy = a[1] - b[1]
        val dz = a[2] - b[2]
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    private fun angleDeg(a: DoubleArray, b: DoubleArray): Double {
        val la = sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2])
        val lb = sqrt(b[0] * b[0] + b[1] * b[1] + b[2] * b[2])
        if (la < EPS || lb < EPS) return 0.0
        val c = ((a[0] * b[0] + a[1] * b[1] + a[2] * b[2]) / (la * lb)).coerceIn(-1.0, 1.0)
        return Math.toDegrees(acos(c))
    }
}
