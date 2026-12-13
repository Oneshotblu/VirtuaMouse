package com.virtuamouse.android

import com.virtuamouse.android.gesture.Landmark
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Head position from the face landmarks, in millimetres in the frame of the PHONE camera. Pure Kotlin (no android.*),
 * so the JVM tests check it against SpaceView's own formula (`faceToCameraMm` in `src/spatial/headEstimate.ts`): the
 * two must give the same numbers. The PC does the rest (offset of the phone from the screen centre, mirror,
 * calibration).
 *
 * Axes: +x = right of the NON mirrored image, +y = up, +z = distance from the camera.
 */
object HeadPoseMath {
    /** Distance between the pupils of an average adult, the PC calibrates its own value on top of this one. */
    const val IPD_MM = 63.0

    /** MediaPipe iris centres: 468 = left iris, 473 = right iris (only with the 478-point model). */
    private const val LEFT_IRIS = 468
    private const val RIGHT_IRIS = 473
    private const val LANDMARKS_WITH_IRIS = 478

    /** [confidence] 0..1; [yaw] radians (only cos(yaw) matters for the distance). */
    data class Pose(val x: Float, val y: Float, val z: Float, val confidence: Float, val yaw: Float)

    /** Optics of the camera that took the picture: focal length and the physical size of its (active) pixel array. */
    class Optics(val focalLengthMm: Float, val arrayWidthMm: Float, val arrayHeightMm: Float)

    /**
     * Size in mm of the ACTIVE pixel array (the area the camera pictures come from). `physicalSize` is the size of the
     * whole pixel array, `pixelArray` its pixels and `activeArray` the pixels actually used.
     */
    fun activeArrayMm(physicalW: Float, physicalH: Float, pixelW: Int, pixelH: Int, activeW: Int, activeH: Int): Pair<Float, Float> =
        if (pixelW > 0 && pixelH > 0 && activeW in 1..pixelW && activeH in 1..pixelH) {
            physicalW * activeW / pixelW to physicalH * activeH / pixelH
        } else {
            physicalW to physicalH
        }

    /**
     * Focal length in PIXELS of an analysis buffer of [bufferW] x [bufferH] (the sensor's own orientation, before the
     * rotation to upright). The picture is the largest centred crop of the sensor with the buffer's aspect ratio, so the
     * scale is `bufferW / width of that crop`. Null when the numbers are unusable.
     */
    fun focalPx(optics: Optics, bufferW: Int, bufferH: Int): Double? {
        if (!(optics.focalLengthMm > 0f) || !(optics.arrayWidthMm > 0f) || !(optics.arrayHeightMm > 0f) || bufferW <= 0 || bufferH <= 0) return null
        // The buffer and the sensor are both landscape or both portrait.
        var arrayW = optics.arrayWidthMm.toDouble()
        var arrayH = optics.arrayHeightMm.toDouble()
        if ((bufferW >= bufferH) != (arrayW >= arrayH)) {
            val t = arrayW
            arrayW = arrayH
            arrayH = t
        }
        val bufferAspect = bufferW.toDouble() / bufferH
        val coveredW = if (bufferAspect <= arrayW / arrayH) arrayH * bufferAspect else arrayW
        return optics.focalLengthMm * bufferW / coveredW
    }

    /**
     * Optics of what the camera really shows right now: the focal length it reports, times the zoom ratio when that is above
     * 1 (it narrows the view), over the part of the ACTIVE pixel array it uses ([cropW] x [cropH] of [activeW] x [activeH]
     * pixels: the crop region of the capture result). A zoom ratio below 1 is the camera widening its view (it switches to
     * its ultra-wide lens, which then shows at its own view): it adds nothing. Null when a number is unusable.
     */
    fun lensOptics(
        focalMm: Float, physicalW: Float, physicalH: Float, pixelW: Int, pixelH: Int,
        activeW: Int, activeH: Int, cropW: Int, cropH: Int, zoomRatio: Float,
    ): Optics? {
        val (arrayW, arrayH) = activeArrayMm(physicalW, physicalH, pixelW, pixelH, activeW, activeH)
        val fx = if (activeW > 0 && cropW in 1..activeW) cropW.toFloat() / activeW else 1f
        val fy = if (activeH > 0 && cropH in 1..activeH) cropH.toFloat() / activeH else 1f
        val zoom = if (zoomRatio > 1f) zoomRatio else 1f
        return Optics(focalMm * zoom, arrayW * fx, arrayH * fy).takeIf {
            it.focalLengthMm > 0f && it.arrayWidthMm > 0f && it.arrayHeightMm > 0f &&
                it.focalLengthMm.isFinite() && it.arrayWidthMm.isFinite() && it.arrayHeightMm.isFinite()
        }
    }

    /** Field of view in degrees along a side of an upright picture that is [sizePx] long, for a focal length in pixels. */
    fun fovDeg(focalPx: Double, sizePx: Int): Double = Math.toDegrees(2 * kotlin.math.atan(sizePx / (2 * focalPx)))

    /** Horizontal field of view in degrees of an upright picture [imageW] wide, for a focal length in pixels. */
    fun hfovDeg(focalPx: Double, imageW: Int): Double = fovDeg(focalPx, imageW)

    /** Yaw from the face's 4x4 transformation matrix (16 floats, column-major): independent of the scale. */
    fun yawFromMatrix(m: FloatArray?): Float? =
        if (m != null && m.size >= 11) atan2(m[8], m[10]).takeIf { it.isFinite() } else null

    /**
     * [landmarks] normalised 0..1 of the UPRIGHT picture [imageW] x [imageH] (not mirrored); [focalPx] the focal length in
     * pixels of that picture. Same steps as `faceToCameraMm`: pupil distance, yaw correction, pinhole camera.
     */
    fun faceToCameraMm(landmarks: List<Landmark>, imageW: Int, imageH: Int, yawRad: Float?, focalPx: Double, ipdMm: Double = IPD_MM): Pose? {
        if (landmarks.isEmpty() || imageW <= 0 || imageH <= 0 || !(ipdMm > 0) || !(focalPx > 0)) return null
        val left: Pair<Double, Double>
        val right: Pair<Double, Double>
        if (landmarks.size >= LANDMARKS_WITH_IRIS) {
            left = landmarks[LEFT_IRIS].let { it.x.toDouble() to it.y.toDouble() }
            right = landmarks[RIGHT_IRIS].let { it.x.toDouble() to it.y.toDouble() }
        } else {
            // No irises: eye centres (33, 133) and (362, 263).
            val e = intArrayOf(33, 133, 362, 263).map { landmarks.getOrNull(it) ?: return null }
            left = (e[0].x + e[1].x) / 2.0 to (e[0].y + e[1].y) / 2.0
            right = (e[2].x + e[3].x) / 2.0 to (e[2].y + e[3].y) / 2.0
        }
        val dPx = hypot((right.first - left.first) * imageW, (right.second - left.second) * imageH)
        if (!(dPx > 0)) return null

        var yaw = yawRad?.toDouble()?.takeIf { it.isFinite() }
        if (yaw == null) {
            // Rough guess: how far the nose sits from the middle of the eyes, in pupil distances (~0.8 * sin(yaw)).
            val nose = landmarks.getOrNull(1)
            yaw = if (nose == null) 0.0 else {
                val midX = (left.first + right.first) / 2
                asin(max(-1.0, min(1.0, (nose.x - midX) * imageW / dPx / 0.8)))
            }
        }

        val d = dPx / max(cos(yaw), 0.5)
        val z = focalPx * ipdMm / d
        val cx = (left.first + right.first) / 2 * imageW
        val cy = (left.second + right.second) / 2 * imageH
        val x = (cx - imageW / 2.0) * z / focalPx
        val y = -(cy - imageH / 2.0) * z / focalPx

        var confidence = 1.0
        if (dPx < 8) confidence *= dPx / 8
        val yawDeg = abs(yaw) * 180 / Math.PI
        if (yawDeg > 45) confidence *= max(0.0, 1 - (yawDeg - 45) / 45)
        return Pose(x.toFloat(), y.toFloat(), z.toFloat(), confidence.coerceIn(0.0, 1.0).toFloat(), yaw.toFloat())
    }
}

/**
 * What goes to the PC and when: at most one HEAD_POSE per [minGapMs] (up to 60 per second) while a face is seen; with no
 * face nothing, except a message with confidence 0 right when the face is lost and then every [noFaceEveryMs] (so the PC
 * can tell "no face" from "phone gone"). [send] returns false when the message was not sent: it is then retried with
 * the next frame.
 */
class HeadPoseStreamer(
    private val minGapMs: Long = STREAM_GAP_MS,
    private val noFaceEveryMs: Long = 500L,
    private val send: (x: Float, y: Float, z: Float, confidence: Float, yaw: Float, tMs: Long) -> Boolean,
) {
    private var lastFaceSentAt = Long.MIN_VALUE / 2
    private var lastNoFaceSentAt = Long.MIN_VALUE / 2
    private var faceActive = false

    /** A face was measured at [nowMs]. Returns true if a message was sent. */
    fun onFace(pose: HeadPoseMath.Pose, nowMs: Long): Boolean {
        faceActive = true
        if (nowMs - lastFaceSentAt < minGapMs) return false
        val sent = send(pose.x, pose.y, pose.z, pose.confidence, pose.yaw, nowMs)
        if (sent) lastFaceSentAt = nowMs
        return sent
    }

    /** No face in the picture (or no picture) at [nowMs]. Returns true if a message was sent. */
    fun onNoFace(nowMs: Long): Boolean {
        if (!faceActive && nowMs - lastNoFaceSentAt < noFaceEveryMs) return false
        val sent = send(0f, 0f, 0f, 0f, 0f, nowMs)
        if (sent) {
            lastNoFaceSentAt = nowMs
            faceActive = false
        }
        return sent
    }
}
