package com.virtuamouse.android.gesture

import java.util.Random
import kotlin.math.cos
import kotlin.math.sin

/** Parameters of one synthetic hand. [curl] = thumb, index, middle, ring, pinky: 0 = extended, 1 = fully curled. */
class HandSpec(
    val curl: DoubleArray,
    val rollDeg: Double = 0.0, // in-plane rotation
    val tiltDeg: Double = 0.0, // rotation about the x axis (palm tilts toward / away from the camera)
    val scale: Double = 1.0,
    val cx: Double = 0.5, // palm centre in the image, normalised
    val cy: Double = 0.5,
    val left: Boolean = false,
    val noise: Double = 0.0, // gaussian noise, in hand sizes
    val withWorld: Boolean = true,
    val imageZ: Boolean = true,
    val handedness: String? = null, // null = "Left"/"Right" from [left]
    val seed: Long = 1L,
    val pinchWith: Int = 0, // 0 = none, 1 = thumb tip goes to the index tip
    val pinchGap: Double = 0.0, // thumb tip to the index tip, in hand sizes
) {
    fun copy(
        curl: DoubleArray = this.curl, rollDeg: Double = this.rollDeg, tiltDeg: Double = this.tiltDeg,
        scale: Double = this.scale, cx: Double = this.cx, cy: Double = this.cy, left: Boolean = this.left,
        noise: Double = this.noise, withWorld: Boolean = this.withWorld, imageZ: Boolean = this.imageZ,
        handedness: String? = this.handedness, seed: Long = this.seed,
        pinchWith: Int = this.pinchWith, pinchGap: Double = this.pinchGap,
    ) = HandSpec(curl, rollDeg, tiltDeg, scale, cx, cy, left, noise, withWorld, imageZ, handedness, seed, pinchWith, pinchGap)
}

object SyntheticHand {
    const val WIDTH = 640.0
    const val HEIGHT = 480.0
    const val ASPECT = (WIDTH / HEIGHT).toFloat()
    private const val HAND_PX = 100.0 // wrist to middle MCP at scale 1
    private const val HAND_M = 0.09

    /** Curl of the four poses (index..pinky) plus the thumb. */
    fun curlFor(pose: Pose, thumbOut: Boolean = true): DoubleArray {
        val t = if (thumbOut) 0.0 else 1.0
        return when (pose) {
            Pose.OPEN_PALM -> doubleArrayOf(t, 0.0, 0.0, 0.0, 0.0)
            Pose.INDEX -> doubleArrayOf(t, 0.0, 1.0, 1.0, 1.0)
            Pose.INDEX_MIDDLE -> doubleArrayOf(t, 0.0, 0.0, 1.0, 1.0)
            Pose.INDEX_PINKY -> doubleArrayOf(t, 0.0, 1.0, 1.0, 0.0)
            Pose.FIST -> doubleArrayOf(t, 1.0, 1.0, 1.0, 1.0)
            else -> throw IllegalArgumentException("no curl for $pose")
        }
    }

    fun spec(pose: Pose, thumbOut: Boolean = true, rollDeg: Double = 0.0, tiltDeg: Double = 0.0, scale: Double = 1.0,
             cx: Double = 0.5, cy: Double = 0.5, left: Boolean = false, noise: Double = 0.0, seed: Long = 1L) =
        HandSpec(curlFor(pose, thumbOut), rollDeg, tiltDeg, scale, cx, cy, left, noise, seed = seed)

    // ---- hand model, hand frame: x toward the little finger, y along the fingers, z out of the palm toward the camera ----
    private val mcp = arrayOf(
        doubleArrayOf(-0.30, 0.95), doubleArrayOf(0.0, 1.0), doubleArrayOf(0.27, 0.92), doubleArrayOf(0.50, 0.80),
    )
    private val splay = doubleArrayOf(-6.0, 0.0, 4.0, 10.0)
    private val lens = arrayOf(
        doubleArrayOf(0.45, 0.28, 0.22), doubleArrayOf(0.50, 0.32, 0.23),
        doubleArrayOf(0.46, 0.30, 0.22), doubleArrayOf(0.36, 0.20, 0.19),
    )
    private val thumbExt = doubleArrayOf(70.0, 60.0, 55.0)
    private val thumbTuck = doubleArrayOf(15.0, -20.0, -45.0)
    private val thumbLens = doubleArrayOf(0.30, 0.28, 0.25)

    private fun model(curl: DoubleArray): Array<DoubleArray> {
        val p = Array(21) { DoubleArray(3) }
        // thumb 1..4
        p[1] = doubleArrayOf(-0.20, 0.15, 0.0)
        val zf = Math.toRadians(25.0 * curl[0])
        for (k in 0..2) {
            val a = Math.toRadians(thumbExt[k] + (thumbTuck[k] - thumbExt[k]) * curl[0])
            val prev = p[1 + k]
            p[2 + k] = doubleArrayOf(
                prev[0] - thumbLens[k] * sin(a) * cos(zf),
                prev[1] + thumbLens[k] * cos(a) * cos(zf),
                prev[2] + thumbLens[k] * sin(zf),
            )
        }
        // fingers
        for (f in 0..3) {
            val base = 5 + 4 * f
            val c = curl[f + 1]
            val flex = doubleArrayOf(3.0 + 82.0 * c, 5.0 + 95.0 * c, 3.0 + 57.0 * c)
            val s = Math.toRadians(splay[f])
            val ux = sin(s)
            val uy = cos(s)
            p[base] = doubleArrayOf(mcp[f][0], mcp[f][1], 0.0)
            var phi = 0.0
            for (k in 0..2) {
                phi += Math.toRadians(flex[k])
                val prev = p[base + k]
                p[base + k + 1] = doubleArrayOf(
                    prev[0] + lens[f][k] * cos(phi) * ux,
                    prev[1] + lens[f][k] * cos(phi) * uy,
                    prev[2] + lens[f][k] * sin(phi),
                )
            }
        }
        return p
    }

    /** Moves the thumb (joints 2..4) so that its tip sits [gap] hand sizes from fingertip [target] (8 = index), on the side it came from. */
    private fun pinch(p: Array<DoubleArray>, target: Int, gap: Double) {
        val d = DoubleArray(3) { p[4][it] - p[target][it] }
        val len = kotlin.math.sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2])
        val u = if (len > 1e-9) DoubleArray(3) { d[it] / len } else doubleArrayOf(-1.0, 0.0, 0.0)
        val shift = DoubleArray(3) { p[target][it] + u[it] * gap - p[4][it] }
        for ((joint, w) in listOf(2 to 1.0 / 3, 3 to 2.0 / 3, 4 to 1.0)) for (a in 0..2) p[joint][a] += shift[a] * w
    }

    fun frame(spec: HandSpec, timestampMs: Long = 0L): HandFrame {
        val rnd = Random(spec.seed)
        val p = model(spec.curl)
        if (spec.pinchWith != 0) pinch(p, 8, spec.pinchGap)
        val roll = Math.toRadians(spec.rollDeg)
        val tilt = Math.toRadians(spec.tiltDeg)
        val rolled = Array(21) { i ->
            var x = p[i][0]
            val y = p[i][1]
            if (spec.left) x = -x
            val nx = rnd.nextGaussian() * spec.noise
            val ny = rnd.nextGaussian() * spec.noise
            val nz = rnd.nextGaussian() * spec.noise
            val rx = x * cos(roll) - y * sin(roll) + nx
            val ry = x * sin(roll) + y * cos(roll) + ny
            val z = p[i][2] + nz
            doubleArrayOf(rx, ry * cos(tilt) - z * sin(tilt), ry * sin(tilt) + z * cos(tilt))
        }
        // palm centre (joints 0, 5, 9, 13, 17) goes to (cx, cy)
        var mx = 0.0
        var my = 0.0
        for (i in intArrayOf(0, 5, 9, 13, 17)) {
            mx += rolled[i][0]
            my += rolled[i][1]
        }
        mx /= 5
        my /= 5
        val k = HAND_PX * spec.scale
        val image = List(21) { i ->
            val x = rolled[i][0] - mx
            val y = rolled[i][1] - my
            Landmark(
                (spec.cx + x * k / WIDTH).toFloat(),
                (spec.cy - y * k / HEIGHT).toFloat(),
                if (spec.imageZ) (-rolled[i][2] * k / WIDTH).toFloat() else 0f,
            )
        }
        val sizeM = HAND_M * spec.scale
        val world = if (spec.withWorld) List(21) { i ->
            Landmark((rolled[i][0] * sizeM).toFloat(), (-rolled[i][1] * sizeM).toFloat(), (-rolled[i][2] * sizeM).toFloat())
        } else null
        val handedness = spec.handedness ?: if (spec.left) "Left" else "Right"
        return HandFrame(timestampMs, image, world, handedness, 1f)
    }
}
