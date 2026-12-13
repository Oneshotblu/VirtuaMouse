package com.virtuamouse.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pure decisions of the SpaceView screen: what is sent and when, who gets which frame, the widest camera, the real field of view. */
class SpaceViewPolicyTest {

    private fun hand() = Protocol.HandWire(1, 0.9f, FloatArray(63))

    // ---- HandFrameStreamer

    @Test
    fun handFramesGoOutAtMostEverySixteenMilliseconds() {
        val sent = ArrayList<Pair<Long, Int>>()
        val s = HandFrameStreamer { t, hands -> sent.add(t to hands.size); true }
        assertTrue(s.onHands(listOf(hand()), 1000))
        assertFalse("too soon", s.onHands(listOf(hand()), 1015))
        assertTrue(s.onHands(listOf(hand(), hand()), 1016))
        assertEquals(listOf(1000L to 1, 1016L to 2), sent)
    }

    @Test
    fun aVanishedHandIsToldOnceThenEveryHalfSecond() {
        val sent = ArrayList<Pair<Long, Int>>()
        val s = HandFrameStreamer { t, hands -> sent.add(t to hands.size); true }
        s.onHands(listOf(hand()), 1000)
        assertTrue("right away", s.onNoHands(1010))
        assertFalse(s.onNoHands(1100))
        assertFalse(s.onHands(emptyList(), 1400))
        assertTrue(s.onNoHands(1510))
        assertEquals(listOf(1000L to 1, 1010L to 0, 1510L to 0), sent)
        // a hand coming back is sent at once
        assertTrue(s.onHands(listOf(hand()), 1520))
    }

    @Test
    fun aFrameTheLinkRefusedIsRetriedWithTheNextOne() {
        var accept = false
        val s = HandFrameStreamer { _, _ -> accept }
        assertFalse(s.onHands(listOf(hand()), 1000))
        accept = true
        assertTrue("no wait after a refusal", s.onHands(listOf(hand()), 1001))
    }

    // ---- TrackerSchedule

    @Test
    fun withOneSwitchOnThatModelGetsEveryFrame() {
        val s = TrackerSchedule()
        repeat(4) {
            assertTrue(s.next(headOn = true, handsOn = false).head)
            assertFalse(s.next(headOn = true, handsOn = false).hands)
            assertTrue(s.next(headOn = false, handsOn = true).hands)
        }
        val none = s.next(headOn = false, handsOn = false)
        assertFalse(none.head || none.hands)
    }

    @Test
    fun bothModelsRunTogetherUnlessTheSlowerOneNeedsMoreThanTwoCameraFrames() {
        val s = TrackerSchedule(budgetMs = 66.0)
        repeat(10) { s.onHeadLatency(10.0); s.onHandsLatency(10.0) }
        assertFalse(s.alternating)
        assertTrue(s.next(true, true).let { it.head && it.hands })

        // 25 + 25 ms: the models run on their own threads, so each still gets 40 frames a second: no turns
        repeat(30) { s.onHeadLatency(25.0); s.onHandsLatency(25.0) }
        assertFalse(s.alternating)
        assertTrue(s.next(true, true).let { it.head && it.hands })
        // even 60 ms for one of them (16 results a second) is better than the 15 it would get by taking turns
        repeat(30) { s.onHeadLatency(10.0); s.onHandsLatency(60.0) }
        assertFalse(s.alternating)

        repeat(30) { s.onHeadLatency(80.0); s.onHandsLatency(80.0) }
        assertTrue("80 ms is less than 15 results a second", s.alternating)
        val plans = List(6) { s.next(true, true) }
        assertTrue("never both on one frame", plans.all { it.head != it.hands })
        assertEquals("they alternate", 3, plans.count { it.head })
        assertTrue(plans.zipWithNext().all { (a, b) -> a.head != b.head })

        // alone they are fast again (6 + 6 ms): back to together
        repeat(60) { s.onHeadLatency(6.0); s.onHandsLatency(6.0) }
        assertFalse("fast again", s.alternating)
        assertTrue(s.next(true, true).let { it.head && it.hands })
    }

    // ---- FrontCameraPicker

    private fun cam(id: String, physical: String?, focal: Float, w: Float = 3.6f, h: Float = 2.7f, zoom: Float = 1f) =
        FrontCameraPicker.Candidate(id, physical, focal, w, h, zoom)

    @Test
    fun theFieldOfViewIsThatOfTheFourByThreePicture() {
        // 4:3 sensor: the whole width. 2 * atan(3.6 / (2 * 2.0)) = 83.97 degrees.
        assertEquals(83.97, FrontCameraPicker.hfovDeg(cam("1", null, 2.0f)), 0.01)
        // a 16:9 sensor 5.6 x 3.15 mm: the 4:3 picture is cropped to 4.2 mm wide.
        assertEquals(Math.toDegrees(2 * Math.atan(4.2 / 4.0)), FrontCameraPicker.hfovDeg(cam("1", null, 2.0f, 5.6f, 3.15f)), 1e-3)
        // a zoom below 1 widens it, a zoom above 1 is not used (the lowest zoom is what counts)
        assertTrue(FrontCameraPicker.hfovDeg(cam("1", null, 2.0f, zoom = 0.6f)) > FrontCameraPicker.hfovDeg(cam("1", null, 2.0f)))
        assertEquals(FrontCameraPicker.hfovDeg(cam("1", null, 2.0f)), FrontCameraPicker.hfovDeg(cam("1", null, 2.0f, zoom = 2f)), 1e-9)
        // unusable numbers
        assertEquals(0.0, FrontCameraPicker.hfovDeg(cam("1", null, 0f)), 0.0)
        assertEquals(0.0, FrontCameraPicker.hfovDeg(cam("1", null, 2f, 0f, 2.7f)), 0.0)
    }

    @Test
    fun theWidestFrontCameraWins() {
        val logical = cam("1", null, 2.0f)
        val ultraWide = cam("1", "3", 1.2f) // a lens behind the logical camera
        val tele = cam("1", "4", 3.5f)
        assertEquals("3", FrontCameraPicker.pick(listOf(logical, tele, ultraWide))?.physicalId)
        assertNull(FrontCameraPicker.pick(emptyList()))
        assertNull("no usable numbers", FrontCameraPicker.pick(listOf(cam("0", null, 0f))))

        // a logical camera that takes a zoom of 0.5 reaches the ultra-wide view by itself
        val zoomable = cam("1", null, 2.0f, zoom = 0.5f)
        val byZoom = FrontCameraPicker.pick(listOf(zoomable, tele, cam("1", "3", 1.5f)))!!
        assertNull(byZoom.physicalId)
        assertEquals(0.5f, byZoom.minZoom, 0f)

        // same view (within half a degree): the camera itself, then the lowest id
        val twin = cam("2", null, 2.0f)
        assertEquals("1", FrontCameraPicker.pick(listOf(twin, cam("1", "9", 2.0f), logical))?.cameraId)
        assertNull(FrontCameraPicker.pick(listOf(cam("1", "9", 2.0f), logical))?.physicalId)
    }

    @Test
    fun theCameraHasANameForTheScreen() {
        assertEquals("camera 1", FrontCameraPicker.label(cam("1", null, 2f)))
        assertEquals("camera 1 (lens 3)", FrontCameraPicker.label(cam("1", "3", 2f)))
    }

    // ---- the real field of view

    @Test
    fun theOpticsFollowTheCropAndTheZoomTheCameraReallyUsed() {
        // whole 4:3 sensor, no zoom: the active array in mm
        val whole = HeadPoseMath.lensOptics(2.0f, 3.6f, 2.7f, 4000, 3000, 4000, 3000, 4000, 3000, 1f)!!
        assertEquals(2.0f, whole.focalLengthMm, 1e-6f)
        assertEquals(3.6f, whole.arrayWidthMm, 1e-5f)
        assertEquals(2.7f, whole.arrayHeightMm, 1e-5f)
        // only the active part of a bigger pixel array counts
        val active = HeadPoseMath.lensOptics(2.0f, 4.0f, 3.0f, 4000, 3000, 2000, 1500, 2000, 1500, 1f)!!
        assertEquals(2.0f, active.arrayWidthMm, 1e-5f)
        assertEquals(1.5f, active.arrayHeightMm, 1e-5f)
        // a crop region of half the width and height sees half the sensor
        val cropped = HeadPoseMath.lensOptics(2.0f, 3.6f, 2.7f, 4000, 3000, 4000, 3000, 2000, 1500, 1f)!!
        assertEquals(1.8f, cropped.arrayWidthMm, 1e-5f)
        // a zoom above 1 narrows the view (longer focal length); below 1 it adds nothing
        assertEquals(4.0f, HeadPoseMath.lensOptics(2.0f, 3.6f, 2.7f, 4000, 3000, 4000, 3000, 4000, 3000, 2f)!!.focalLengthMm, 1e-6f)
        assertEquals(2.0f, HeadPoseMath.lensOptics(2.0f, 3.6f, 2.7f, 4000, 3000, 4000, 3000, 4000, 3000, 0.6f)!!.focalLengthMm, 1e-6f)
        // numbers that cannot be used
        assertNull(HeadPoseMath.lensOptics(0f, 3.6f, 2.7f, 4000, 3000, 4000, 3000, 4000, 3000, 1f))
        assertNull(HeadPoseMath.lensOptics(2f, 0f, 2.7f, 4000, 3000, 4000, 3000, 4000, 3000, 1f))
        assertNotNull(HeadPoseMath.lensOptics(2f, 3.6f, 2.7f, 4000, 3000, 4000, 3000, 0, 0, 1f)) // no crop region: the whole array
    }

    @Test
    fun theFieldOfViewOfTheAnalysedPictureIsReadFromItsFocalLength() {
        val optics = HeadPoseMath.Optics(2.0f, 3.6f, 2.7f)
        // 640 x 480 buffer of the whole 4:3 sensor: 1 px = 3.6 / 640 mm, focal length 2.0 mm = 355.6 px
        val focalPx = HeadPoseMath.focalPx(optics, 640, 480)!!
        assertEquals(2.0 * 640 / 3.6, focalPx, 1e-3)
        assertEquals(83.97, HeadPoseMath.fovDeg(focalPx, 640), 0.01)
        assertEquals(Math.toDegrees(2 * Math.atan(2.7 / 4.0)), HeadPoseMath.fovDeg(focalPx, 480), 0.01)
        assertEquals(HeadPoseMath.hfovDeg(focalPx, 640), HeadPoseMath.fovDeg(focalPx, 640), 0.0)
        // a pixel focal length that gives exactly 90 degrees
        assertEquals(90.0, HeadPoseMath.fovDeg(320.0, 640), 1e-9)
    }

    // ---- what the middle of the screen says

    @Test
    fun theMessageIsTheMostImportantThing() {
        fun pick(
            head: Boolean = true, hands: Boolean = true, tracker: String? = null, camera: String? = null, ready: Boolean = true,
            connected: Boolean = true, face: Boolean = false, hand: Boolean = false,
        ) = SpaceViewMessages.pick(head, hands, tracker, camera, ready, connected, face, hand)

        assertEquals("boom", pick(tracker = "boom", camera = "no camera"))
        assertEquals("no camera", pick(camera = "no camera"))
        assertTrue(pick(head = false, hands = false)!!.contains("Turn on Head or Hands"))
        assertTrue(pick(ready = false)!!.contains("Starting"))
        assertTrue(pick(connected = false)!!.contains("Not connected"))
        assertEquals("Connecting to the PC…", SpaceViewMessages.pick(true, true, null, null, true, false, false, false, reconnecting = true))
        assertNull("a link that is up wins over the reconnecting flag", SpaceViewMessages.pick(true, true, null, null, true, true, true, false, reconnecting = true))
        assertTrue(pick()!!.contains("No face or hand"))
        assertTrue(pick(hands = false)!!.contains("No face found"))
        assertNull("a face is enough", pick(face = true))
        assertNull("so is a hand when the head tracking is on and the face is out of view", pick(hand = true))
        assertTrue(pick(head = false)!!.contains("No hand found"))
        assertNull(pick(head = false, hand = true))
    }
}
