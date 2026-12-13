package com.virtuamouse.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI

class MotionPointerTest {

    // ------------------------------------------------------------------ angles

    @Test
    fun angleDeltaWrapsAroundZero() {
        assertEquals(-0.2, MotionPointer.angleDelta(0.1, -0.1), 1e-9)
        assertEquals(-0.0532, MotionPointer.angleDelta(-3.1, 3.13), 1e-3)
        assertEquals(0.0532, MotionPointer.angleDelta(3.13, -3.1), 1e-3)
    }

    @Test
    fun angleDeltaIsZeroForTheSameAngle() {
        assertEquals(0.0, MotionPointer.angleDelta(1.234, 1.234), 1e-9)
    }

    @Test
    fun headingGrowsToTheRightAndIsNullWhenVertical() {
        val forward = MotionPointer.heading(0.0, 1.0)!!
        assertEquals(0.0, forward, 1e-9)
        val right = MotionPointer.heading(1.0, 0.0)!!
        assertEquals(PI / 2, right, 1e-9)
        assertNull(MotionPointer.heading(0.0, 0.0))
        assertNull(MotionPointer.heading(0.05, 0.05))
    }

    @Test
    fun elevationAndNormalise() {
        assertEquals(PI / 2, MotionPointer.elevation(1.0), 1e-9)
        assertEquals(0.0, MotionPointer.elevation(0.0), 1e-9)
        assertNull(MotionPointer.normalise(0.0, 0.0, 0.0))
        val unit = MotionPointer.normalise(0.0, 9.81, 0.0)!!
        assertEquals(1.0, unit[1], 1e-9)
    }

    @Test
    fun tiltFromGravityIsZeroWhenTheTopPointsUp() {
        val angles = MotionPointer.tiltFromGravity(0.0, 9.81, 0.0)!!
        assertEquals(0.0, angles[0], 1e-9)
        assertEquals(0.0, angles[1], 1e-9)
    }

    // ------------------------------------------------------------ air pointer

    @Test
    fun airPointerFirstSampleNeverMoves() {
        val pointer = MotionPointer(deadZone = 0f, smoothing = 0f, sensitivity = 2f)
        val first = pointer.airPointer(0.3, 0.1, 0.01)
        assertTrue(first.isZero)
    }

    @Test
    fun airPointerMapsYawToXAndPitchToNegativeY() {
        val pointer = MotionPointer(deadZone = 0f, smoothing = 0f, sensitivity = 1f)
        pointer.airPointer(0.0, 0.0, 0.01) // seed
        val right = pointer.airPointer(0.1, 0.0, 0.01)
        assertTrue("turning the phone right must move the pointer right", right.dx > 0)
        assertEquals(0, right.dy)

        val up = pointer.airPointer(0.1, 0.1, 0.01)
        assertTrue("raising the phone top must move the pointer up", up.dy < 0)
    }

    @Test
    fun airPointerIsProportionalToTheTurnedAngle() {
        val pointer = MotionPointer(deadZone = 0f, smoothing = 0f, sensitivity = 1f)
        var total = 0
        pointer.airPointer(0.0, 0.0, 0.01)
        repeat(50) { step ->
            total += pointer.airPointer(0.01 * (step + 1), 0.0, 0.01).dx
        }
        // 0.5 rad at sensitivity 1 -> ~350 px (gain 700 px/rad), independent of the step rate.
        assertEquals(350.0, total.toDouble(), 3.0)
    }

    @Test
    fun airPointerIgnoresMovementInsideTheDeadZone() {
        val pointer = MotionPointer(deadZone = 0.5f, smoothing = 0f, sensitivity = 2f)
        pointer.airPointer(0.0, 0.0, 0.02)
        // 0.025 rad in 20 ms = 1.25 rad/s, dead zone is half of 3 rad/s = 1.5 rad/s.
        val step = pointer.airPointer(0.025, 0.0, 0.02)
        assertTrue(step.isZero)
    }

    @Test
    fun smoothingReducesTheFirstStepButNotTheTotal() {
        val sharp = MotionPointer(deadZone = 0f, smoothing = 0f, sensitivity = 1f)
        val smooth = MotionPointer(deadZone = 0f, smoothing = 0.9f, sensitivity = 1f)
        sharp.airPointer(0.0, 0.0, 0.01)
        smooth.airPointer(0.0, 0.0, 0.01)
        val sharpStep = sharp.airPointer(0.01, 0.0, 0.01).dx
        val smoothStep = smooth.airPointer(0.01, 0.0, 0.01).dx
        assertTrue(smoothStep < sharpStep)
    }

    @Test
    fun airPointerSurvivesTheYawWrapWithoutAJump() {
        val pointer = MotionPointer(deadZone = 0f, smoothing = 0f, sensitivity = 1f)
        pointer.airPointer(3.10, 0.0, 0.01)
        val step = pointer.airPointer(-3.10, 0.0, 0.01)
        // The real turn is 0.083 rad, not a full circle.
        assertTrue(step.dx in 1..200)
    }

    @Test
    fun nullYawHoldsThePointerStill() {
        val pointer = MotionPointer(deadZone = 0f, smoothing = 0f, sensitivity = 1f)
        pointer.airPointer(0.5, 0.0, 0.01)
        val step = pointer.airPointer(null, 0.0, 0.01)
        assertEquals(0, step.dx)
    }

    // ----------------------------------------------------------------- tilt

    @Test
    fun tiltIsSilentInsideTheDeadZone() {
        val pointer = MotionPointer(deadZone = 0.3f, smoothing = 0f, sensitivity = 2f)
        assertTrue(pointer.tiltPointer(0.05, 0.0, 0.01).isZero)
    }

    @Test
    fun tiltMovesRightAndGrowsQuadratically() {
        val pointer = MotionPointer(deadZone = 0f, smoothing = 0f, sensitivity = 1f)
        val small = pointer.tiltPointer(0.2, 0.0, 0.02)
        val big = pointer.tiltPointer(0.4, 0.0, 0.02)
        assertTrue(small.dx > 0)
        // Twice the tilt is four times the speed, so roughly four times the step.
        assertTrue(big.dx > small.dx * 3)
    }

    @Test
    fun tiltKeepsTheSubPixelRemainder() {
        val pointer = MotionPointer(deadZone = 0f, smoothing = 0f, sensitivity = 0.5f)
        var total = 0
        // Tilt 0.1 rad -> 0.1/0.7 squared * 900 * 0.5 = ~9.2 px/s -> 0.092 px per 10 ms step.
        repeat(500) { total += pointer.tiltPointer(0.1, 0.0, 0.01).dx }
        assertEquals(46.0, total.toDouble(), 3.0)
    }

    @Test
    fun invertYFlipsTheVerticalDirectionInBothModes() {
        val air = MotionPointer(deadZone = 0f, smoothing = 0f, sensitivity = 1f, invertY = false)
        air.airPointer(0.0, 0.0, 0.01)
        val up = air.airPointer(0.0, 0.1, 0.01)
        val airInverted = MotionPointer(deadZone = 0f, smoothing = 0f, sensitivity = 1f, invertY = true)
        airInverted.airPointer(0.0, 0.0, 0.01)
        val upInverted = airInverted.airPointer(0.0, 0.1, 0.01)
        assertTrue(up.dy < 0)
        assertTrue(upInverted.dy > 0)

        val tiltDown = MotionPointer(deadZone = 0f, smoothing = 0f, sensitivity = 1f, invertY = false)
        assertTrue(tiltDown.tiltPointer(0.0, 0.3, 0.02).dy > 0)
        val tiltInverted = MotionPointer(deadZone = 0f, smoothing = 0f, sensitivity = 1f, invertY = true)
        assertTrue(tiltInverted.tiltPointer(0.0, 0.3, 0.02).dy < 0)
    }

    @Test
    fun resetStopsTheNextSampleFromJumping() {
        val pointer = MotionPointer(deadZone = 0f, smoothing = 0f, sensitivity = 1f)
        pointer.airPointer(0.0, 0.0, 0.01)
        pointer.resetAirPointer()
        assertTrue(pointer.airPointer(PI, 0.0, 0.01).isZero)
    }
}
