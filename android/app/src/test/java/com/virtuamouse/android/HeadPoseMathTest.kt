package com.virtuamouse.android

import com.virtuamouse.android.gesture.Landmark
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The head position must match SpaceView's own `faceToCameraMm` (src/spatial/headEstimate.ts). The expected numbers
 * below were computed by running that TypeScript function on the same landmarks (480 x 640 picture, focal length 500 px,
 * IPD 63 mm, camera not mirrored).
 */
class HeadPoseMathTest {

    private val w = 480
    private val h = 640
    private val f = 500.0

    private fun landmarks(n: Int, vararg over: Pair<Int, Pair<Float, Float>>): List<Landmark> {
        val map = over.toMap()
        return List(n) { i -> map[i]?.let { Landmark(it.first, it.second, 0f) } ?: Landmark(0.5f, 0.5f, 0f) }
    }

    private fun assertPose(expected: DoubleArray, pose: HeadPoseMath.Pose?) {
        assertNotNull(pose)
        pose!!
        assertEquals("x", expected[0], pose.x.toDouble(), 0.02)
        assertEquals("y", expected[1], pose.y.toDouble(), 0.02)
        assertEquals("z", expected[2], pose.z.toDouble(), 0.05)
        assertEquals("confidence", expected[3], pose.confidence.toDouble(), 1e-4)
    }

    @Test
    fun irisPointsWithYawGiveTheSameAsTheTypeScript() {
        val lm = landmarks(478, 468 to (0.40f to 0.42f), 473 to (0.50f to 0.43f), 1 to (0.5f to 0.5f))
        assertPose(doubleArrayOf(-30.601284099207824, 61.20256819841565, 637.5267520668297, 1.0), HeadPoseMath.faceToCameraMm(lm, w, h, 0.2f, f))
    }

    @Test
    fun withoutYawTheNoseGivesARoughOne() {
        val lm = landmarks(478, 468 to (0.40f to 0.42f), 473 to (0.50f to 0.43f), 1 to (0.47f to 0.5f))
        assertPose(doubleArrayOf(-30.249794391416998, 60.499588782833996, 630.2040498211875, 1.0), HeadPoseMath.faceToCameraMm(lm, w, h, null, f))
    }

    @Test
    fun withoutIrisesTheEyeCornersAreUsed() {
        val lm = landmarks(468, 33 to (0.38f to 0.41f), 133 to (0.42f to 0.41f), 362 to (0.48f to 0.42f), 263 to (0.52f to 0.42f), 1 to (0.5f to 0.5f))
        assertPose(doubleArrayOf(-31.223678871502997, 70.77367210874017, 650.4933098229791, 1.0), HeadPoseMath.faceToCameraMm(lm, w, h, 0f, f))
    }

    @Test
    fun aHeadTurnedFarAwayLosesConfidenceAndATinyFaceToo() {
        val lm = landmarks(478, 468 to (0.40f to 0.42f), 473 to (0.50f to 0.43f), 1 to (0.5f to 0.5f))
        assertPose(doubleArrayOf(-16.870225691959387, 33.740451383918774, 351.46303524915385, 0.7267604552648372), HeadPoseMath.faceToCameraMm(lm, w, h, 1.0f, f))
        val tiny = landmarks(478, 468 to (0.499f to 0.5f), 473 to (0.5006f to 0.5f))
        val pose = HeadPoseMath.faceToCameraMm(tiny, w, h, 0f, f)
        assertTrue("small face = low confidence", pose!!.confidence < 0.2f)
    }

    @Test
    fun badInputGivesNoPoseInsteadOfNumbers() {
        val lm = landmarks(478, 468 to (0.40f to 0.42f), 473 to (0.50f to 0.43f))
        assertNull(HeadPoseMath.faceToCameraMm(emptyList(), w, h, 0f, f))
        assertNull(HeadPoseMath.faceToCameraMm(lm, 0, h, 0f, f))
        assertNull(HeadPoseMath.faceToCameraMm(lm, w, h, 0f, 0.0))
        assertNull(HeadPoseMath.faceToCameraMm(lm, w, h, 0f, f, ipdMm = 0.0))
        assertNull("irises on top of each other", HeadPoseMath.faceToCameraMm(landmarks(478), w, h, 0f, f))
        assertNull("too few points for the eye corners", HeadPoseMath.faceToCameraMm(landmarks(100), w, h, 0f, f))
    }

    @Test
    fun yawComesFromTheColumnMajorMatrix() {
        val m = FloatArray(16)
        m[8] = 0.5f // column 2, row 0
        m[10] = 0.5f
        assertEquals(Math.PI / 4, HeadPoseMath.yawFromMatrix(m)!!.toDouble(), 1e-6)
        assertNull(HeadPoseMath.yawFromMatrix(null))
        assertNull(HeadPoseMath.yawFromMatrix(FloatArray(4)))
    }

    @Test
    fun focalLengthInPixelsFollowsTheCropOfTheSensor() {
        val sensor43 = HeadPoseMath.Optics(3.0f, 4.8f, 3.6f)
        assertEquals(400.0, HeadPoseMath.focalPx(sensor43, 640, 480)!!, 1e-4) // same aspect: the whole width
        assertEquals(300.0, HeadPoseMath.focalPx(sensor43, 480, 360)!!, 1e-4) // same crop, fewer pixels: shorter focal length in pixels
        assertEquals(300.0, HeadPoseMath.focalPx(sensor43, 360, 480)!!, 1e-4) // portrait buffer on a landscape sensor
        // 16:9 sensor, 4:3 picture: the sides are cropped, the height is all used
        val sensor169 = HeadPoseMath.Optics(3.0f, 6.4f, 3.6f)
        assertEquals(400.0, HeadPoseMath.focalPx(sensor169, 640, 480)!!, 1e-4)
        // 4:3 sensor, 16:9 picture: the width is all used
        assertEquals(3.0 * 640 / 4.8, HeadPoseMath.focalPx(sensor43, 640, 360)!!, 1e-4)
        assertEquals(77.3, HeadPoseMath.hfovDeg(400.0, 640), 0.05)
        assertNull(HeadPoseMath.focalPx(HeadPoseMath.Optics(0f, 4.8f, 3.6f), 640, 480))
        assertNull(HeadPoseMath.focalPx(sensor43, 0, 480))
    }

    @Test
    fun theActiveArrayIsTheCroppedPartOfThePhysicalSize() {
        assertEquals(4.8f to 3.6f, HeadPoseMath.activeArrayMm(4.8f, 3.6f, 4000, 3000, 4000, 3000))
        val (w, h) = HeadPoseMath.activeArrayMm(4.8f, 3.6f, 4000, 3000, 3840, 2160)
        assertEquals(4.608f, w, 1e-4f)
        assertEquals(2.592f, h, 1e-4f)
        assertEquals(4.8f to 3.6f, HeadPoseMath.activeArrayMm(4.8f, 3.6f, 0, 0, 100, 100)) // unusable numbers: physical size
    }

    private class Sent(val x: Float, val confidence: Float, val tMs: Long)

    private fun streamer(log: MutableList<Sent>, accept: () -> Boolean = { true }) =
        HeadPoseStreamer { x, _, _, confidence, _, tMs ->
            if (accept()) log.add(Sent(x, confidence, tMs)) else false
        }

    private fun pose(x: Float) = HeadPoseMath.Pose(x, 1f, 600f, 1f, 0f)

    @Test
    fun upToSixtyPosesPerSecondWhileAFaceIsSeen() {
        val log = ArrayList<Sent>()
        val s = streamer(log)
        var t = 0L
        repeat(100) { s.onFace(pose(it.toFloat()), t); t += 10 } // frames every 10 ms
        assertEquals("one second of 100 Hz frames: one in two", 50, log.size)
        assertTrue("never closer than 16 ms", log.zipWithNext().all { (a, b) -> b.tMs - a.tMs >= 16 })
        assertTrue(log.all { it.confidence == 1f })
    }

    @Test
    fun noFaceSendsOneZeroConfidenceNowAndThenEveryHalfSecond() {
        val log = ArrayList<Sent>()
        val s = streamer(log)
        assertTrue("first call: the PC hears the phone is alive", s.onNoFace(0))
        assertFalse(s.onNoFace(100))
        assertFalse(s.onNoFace(499))
        assertTrue(s.onNoFace(500))
        assertEquals(listOf(0L, 500L), log.map { it.tMs })
        assertTrue(log.all { it.confidence == 0f })

        // a face that disappears is announced at once, not 500 ms later
        assertTrue(s.onFace(pose(1f), 600))
        assertTrue(s.onNoFace(640))
        assertFalse(s.onNoFace(700))
        assertEquals(listOf(0L, 500L, 600L, 640L), log.map { it.tMs })
    }

    @Test
    fun aMessageTheLinkRefusedIsTriedAgainWithTheNextFrame() {
        val log = ArrayList<Sent>()
        var open = false
        val s = streamer(log) { open }
        assertFalse(s.onFace(pose(1f), 0))
        assertFalse(s.onFace(pose(2f), 10))
        open = true
        assertTrue(s.onFace(pose(3f), 20)) // not delayed by the two refused ones
        assertEquals(listOf(3f), log.map { it.x })
    }

    @Test
    fun theScreenSaysTheMostImportantThingFirst() {
        // head only: the same order as before the hands were added (see SpaceViewPolicyTest for the hands)
        fun head(tracker: String?, camera: String?, ready: Boolean, connected: Boolean, face: Boolean) =
            SpaceViewMessages.pick(true, false, tracker, camera, ready, connected, face, false)
        assertEquals("boom", head("boom", "cam", false, false, false))
        assertEquals("cam", head(null, "cam", false, false, false))
        assertEquals("Starting the trackers…", head(null, null, false, true, true))
        assertTrue(head(null, null, true, false, true)!!.startsWith("Not connected"))
        assertTrue(head(null, null, true, true, false)!!.startsWith("No face"))
        assertNull(head(null, null, true, true, true))
    }
}
