package com.virtuamouse.android

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.sign
import kotlin.math.sqrt

/** Integer pointer movement for one sensor event, ready for [ConnectionManager.sendMove]. */
data class PointerDelta(val dx: Int, val dy: Int) {
    val isZero: Boolean get() = dx == 0 && dy == 0
}

/**
 * Pure Kotlin pointer math for the motion-sensor mouse: no android.* here so it can be
 * unit-tested on the JVM.
 *
 * Two behaviours share the dead zone, the smoothing and the sub-pixel remainder:
 *  - [airPointer]: the phone is held like a remote; the angle of its top axis in world
 *    coordinates is mapped to pointer movement (`dx` grows with the yaw, `dy` shrinks
 *    with the pitch). Movement is proportional to the turned angle, so it is
 *    independent of how the phone is held and of the sensor rate.
 *  - [tiltPointer]: the tilt away from a captured neutral pose sets the pointer SPEED
 *    on a quadratic curve, so small tilts are precise and large tilts cover the screen.
 *
 * The dead zone is a fraction (0..1) of the full-scale speed; [smoothing] is an
 * exponential filter (0 = none, 0.9 = very smooth) applied to the speed so the
 * integral of the movement is preserved.
 */
class MotionPointer(
    deadZone: Float = 0.15f,
    smoothing: Float = 0.35f,
    sensitivity: Float = 2.0f,
    invertY: Boolean = false,
) {

    var deadZone: Float = deadZone.coerceIn(0f, 1f)
    var smoothing: Float = smoothing.coerceIn(0f, MAX_SMOOTHING)
    var sensitivity: Float = sensitivity.coerceIn(MIN_SENSITIVITY, MAX_SENSITIVITY)
    var invertY: Boolean = invertY

    private var hasAngles = false
    private var hasYaw = false
    private var lastYaw = 0.0
    private var lastPitch = 0.0
    private var smoothYawRate = 0.0
    private var smoothPitchRate = 0.0

    private var smoothTiltX = 0.0
    private var smoothTiltY = 0.0

    private var restX = 0.0
    private var restY = 0.0

    /** Drops the angle history so the next sample only re-seeds (no jump after a pause). */
    fun resetAirPointer() {
        hasAngles = false
        hasYaw = false
        smoothYawRate = 0.0
        smoothPitchRate = 0.0
        restX = 0.0
        restY = 0.0
    }

    /** Drops the tilt speed history (after Recenter or after a style change). */
    fun resetTilt() {
        smoothTiltX = 0.0
        smoothTiltY = 0.0
        restX = 0.0
        restY = 0.0
    }

    /**
     * Air pointer step. [yawRad] is the heading of the phone's top axis (0 = forward,
     * growing to the right) and [pitchRad] its elevation; pass a null yaw when the top
     * axis points nearly straight up (heading undefined) to hold the previous yaw.
     * [dtSeconds] is the time since the previous sample.
     */
    fun airPointer(yawRad: Double?, pitchRad: Double, dtSeconds: Double): PointerDelta {
        val dt = dtSeconds.coerceIn(MIN_DT, MAX_DT)
        if (!hasAngles) {
            hasAngles = true
            lastPitch = pitchRad
            if (yawRad != null) {
                lastYaw = yawRad
                hasYaw = true
            }
            return PointerDelta(0, 0)
        }
        val yawRate: Double
        if (yawRad == null) {
            yawRate = 0.0
        } else if (!hasYaw) {
            lastYaw = yawRad
            hasYaw = true
            yawRate = 0.0
        } else {
            val delta = angleDelta(lastYaw, yawRad)
            lastYaw = yawRad
            yawRate = delta / dt
        }
        val pitchRate = angleDelta(lastPitch, pitchRad) / dt
        lastPitch = pitchRad

        val yawAfterDeadZone = rateAfterDeadZone(yawRate)
        val pitchAfterDeadZone = rateAfterDeadZone(pitchRate)

        val alpha = 1.0 - smoothing
        smoothYawRate += (yawAfterDeadZone - smoothYawRate) * alpha
        smoothPitchRate += (pitchAfterDeadZone - smoothPitchRate) * alpha

        val dx = smoothYawRate * AIR_GAIN_PX_PER_RAD * sensitivity * dt
        val dy = -smoothPitchRate * AIR_GAIN_PX_PER_RAD * sensitivity * dt
        return emit(dx, dy)
    }

    /**
     * Tilt step. [tiltXRad] grows when the phone leans right (pointer right),
     * [tiltYRad] grows when the phone leans back / top away (pointer down); both are
     * measured against the pose captured by Recenter.
     */
    fun tiltPointer(tiltXRad: Double, tiltYRad: Double, dtSeconds: Double): PointerDelta {
        val dt = dtSeconds.coerceIn(MIN_DT, MAX_DT)
        val speedX = tiltSpeed(tiltXRad)
        val speedY = tiltSpeed(tiltYRad)
        val alpha = 1.0 - smoothing
        smoothTiltX += (speedX - smoothTiltX) * alpha
        smoothTiltY += (speedY - smoothTiltY) * alpha
        val dx = smoothTiltX * sensitivity * dt
        val dy = smoothTiltY * sensitivity * dt
        return emit(dx, dy)
    }

    /** Quadratic response outside the dead zone, in pointer pixels per second. */
    private fun tiltSpeed(tiltRad: Double): Double {
        val magnitude = abs(tiltRad)
        val dead = deadZone * MAX_TILT_RAD
        if (magnitude <= dead) return 0.0
        val usable = (MAX_TILT_RAD - dead).coerceAtLeast(1e-6)
        val normalised = ((magnitude - dead) / usable).coerceIn(0.0, 1.0)
        return sign(tiltRad) * normalised * normalised * MAX_TILT_SPEED_PX_PER_S
    }

    /** Removes the dead zone from an angular speed, keeping the remaining scale. */
    private fun rateAfterDeadZone(rate: Double): Double {
        val dead = deadZone * MAX_ANGULAR_RATE
        val magnitude = abs(rate)
        if (magnitude <= dead) return 0.0
        val remaining = (1.0 - deadZone).coerceAtLeast(0.01)
        val scaled = ((magnitude - dead) / remaining).coerceAtMost(MAX_ANGULAR_RATE * 2.0)
        return sign(rate) * scaled
    }

    private fun emit(dx: Double, dy: Double): PointerDelta {
        restX = (restX + dx).coerceIn(-MAX_STEP, MAX_STEP)
        restY = (restY + (if (invertY) -dy else dy)).coerceIn(-MAX_STEP, MAX_STEP)
        val stepX = restX.toInt()
        val stepY = restY.toInt()
        restX -= stepX
        restY -= stepY
        return PointerDelta(stepX, stepY)
    }

    companion object {
        const val MIN_SENSITIVITY = 0.5f
        const val MAX_SENSITIVITY = 6f
        const val MAX_SMOOTHING = 0.9f

        /** Pointer pixels per radian of hand rotation at sensitivity 1. */
        private const val AIR_GAIN_PX_PER_RAD = 700.0

        /** Angular speed that counts as "full scale" for the air-pointer dead zone. */
        private const val MAX_ANGULAR_RATE = 3.0

        /** Tilt that produces full pointer speed (about 40 degrees). */
        private const val MAX_TILT_RAD = 0.7
        private const val MAX_TILT_SPEED_PX_PER_S = 900.0

        private const val MIN_DT = 0.001
        private const val MAX_DT = 0.2

        /** One sensor event never moves further than this (a dropped frame cannot jump). */
        private const val MAX_STEP = 400.0

        /** Shortest signed difference between two angles, in (-PI, PI]. */
        fun angleDelta(from: Double, to: Double): Double {
            var delta = (to - from) % TWO_PI
            if (delta > PI) delta -= TWO_PI
            if (delta <= -PI) delta += TWO_PI
            return delta
        }

        /**
         * Heading of a horizontal direction vector, 0 = the given "north", growing
         * clockwise (to the right). Null when the vector is nearly vertical.
         */
        fun heading(x: Double, y: Double): Double? {
            if (hypot(x, y) < MIN_HORIZONTAL) return null
            return atan2(x, y)
        }

        /** Elevation of a unit direction vector in radians, +PI/2 = straight up. */
        fun elevation(z: Double): Double = asin(z.coerceIn(-1.0, 1.0))

        /** Normalises a gravity-like vector; null for a degenerate (zero) sample. */
        fun normalise(x: Double, y: Double, z: Double): DoubleArray? {
            val length = sqrt(x * x + y * y + z * z)
            if (length < 1e-3) return null
            return doubleArrayOf(x / length, y / length, z / length)
        }

        /** Tilt of the top axis away from vertical, and of the screen around it, radians. */
        fun tiltFromGravity(gx: Double, gy: Double, gz: Double): DoubleArray? {
            if (abs(gy) < 0.05) return null
            return doubleArrayOf(atan2(gx, gy), atan2(gz, gy))
        }

        private const val TWO_PI = 2.0 * PI
        private const val MIN_HORIZONTAL = 0.15
    }
}
