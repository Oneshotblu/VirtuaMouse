package com.virtuamouse.android.gesture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HandPoseClassifierTest {

    private val poses = listOf(Pose.OPEN_PALM, Pose.INDEX, Pose.INDEX_MIDDLE, Pose.INDEX_PINKY, Pose.FIST)
    private val rolls = listOf(-45.0, -20.0, 0.0, 20.0, 45.0)
    private val tilts = listOf(-30.0, 0.0, 30.0)
    private val scales = listOf(0.5, 1.0, 2.0)

    private fun classify(frame: HandFrame): Pose =
        HandPoseClassifier.classify(HandPoseClassifier.fingerScores(frame, SyntheticHand.ASPECT), Pose.NONE)

    /** Runs every pose x roll x tilt x scale x hand x thumb and returns the failures. */
    private fun sweep(noise: Double, withWorld: Boolean, imageZ: Boolean, tilts: List<Double> = this.tilts): List<String> {
        val bad = ArrayList<String>()
        var seed = 100L
        for (pose in poses) for (roll in rolls) for (tilt in tilts) for (scale in scales)
            for (left in listOf(false, true)) for (thumbOut in listOf(true, false)) {
                val spec = SyntheticHand.spec(pose, thumbOut, roll, tilt, scale, 0.4, 0.6, left, noise, seed++)
                    .copy(withWorld = withWorld, imageZ = imageZ)
                val got = classify(SyntheticHand.frame(spec))
                if (got != pose) bad += "$pose roll=$roll tilt=$tilt scale=$scale left=$left thumbOut=$thumbOut -> $got"
            }
        return bad
    }

    @Test fun worldLandmarksAllPosesNoNoise() {
        val bad = sweep(0.0, withWorld = true, imageZ = true)
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    @Test fun worldLandmarksAllPosesWithNoise() {
        val bad = sweep(0.012, withWorld = true, imageZ = true)
        assertTrue("${bad.size} failures:\n" + bad.take(15).joinToString("\n"), bad.isEmpty())
    }

    @Test fun imageLandmarksOnlyWithDepth() {
        val bad = sweep(0.01, withWorld = false, imageZ = true)
        assertTrue("${bad.size} failures:\n" + bad.take(15).joinToString("\n"), bad.isEmpty())
    }

    @Test fun imageLandmarksOnlyFlat2DWithoutDepthUpToFifteenDegreesTilt() {
        // last-resort fallback (MediaPipe always delivers world landmarks and image depth): fingers that curl
        // toward the camera are foreshortened, so only moderate tilt is supported
        val bad = sweep(0.01, withWorld = false, imageZ = false, tilts = listOf(-15.0, 0.0, 15.0))
        assertTrue("${bad.size} failures:\n" + bad.take(15).joinToString("\n"), bad.isEmpty())
    }

    @Test fun scoresAreSeparatedByFingerState() {
        val s = HandPoseClassifier.fingerScores(SyntheticHand.frame(SyntheticHand.spec(Pose.INDEX_PINKY)), SyntheticHand.ASPECT)
        assertEquals(5, s.size)
        assertTrue("index ${s[1]}", s[1] >= 0.85f)
        assertTrue("middle ${s[2]}", s[2] <= 0.15f)
        assertTrue("ring ${s[3]}", s[3] <= 0.15f)
        assertTrue("pinky ${s[4]}", s[4] >= 0.85f)
        for (v in s) assertTrue(v in 0f..1f)
    }

    @Test fun thumbScoreFollowsThumbPosition() {
        val out = HandPoseClassifier.fingerScores(SyntheticHand.frame(SyntheticHand.spec(Pose.OPEN_PALM, thumbOut = true)), SyntheticHand.ASPECT)
        val tucked = HandPoseClassifier.fingerScores(SyntheticHand.frame(SyntheticHand.spec(Pose.OPEN_PALM, thumbOut = false)), SyntheticHand.ASPECT)
        assertTrue("thumb out ${out[0]} vs tucked ${tucked[0]}", out[0] > tucked[0] + 0.3f)
    }

    @Test fun thumbIsIgnoredByTheClassifier() {
        for (pose in poses) for (t in listOf(true, false)) {
            assertEquals(pose, classify(SyntheticHand.frame(SyntheticHand.spec(pose, thumbOut = t))))
        }
        assertEquals(Pose.INDEX, HandPoseClassifier.classify(floatArrayOf(0f, 0.9f, 0.1f, 0.1f, 0.1f), Pose.NONE))
        assertEquals(Pose.INDEX, HandPoseClassifier.classify(floatArrayOf(1f, 0.9f, 0.1f, 0.1f, 0.1f), Pose.NONE))
    }

    @Test fun aHalfClosedHandIsNotAPose() {
        val half = floatArrayOf(0f, 0.45f, 0.45f, 0.45f, 0.45f) // all four fingers in the middle band
        assertEquals(Pose.OTHER, HandPoseClassifier.classify(half, Pose.NONE))
        for (pose in listOf(Pose.OPEN_PALM, Pose.INDEX, Pose.INDEX_MIDDLE, Pose.INDEX_PINKY, Pose.FIST)) {
            val s = HandPoseClassifier.fingerScores(SyntheticHand.frame(SyntheticHand.spec(pose)), SyntheticHand.ASPECT)
            assertEquals(pose, HandPoseClassifier.classify(s, Pose.NONE))
        }
    }

    @Test fun hysteresisKeepsPreviousStateInBetween() {
        // middle finger at 0.5: stays what it was
        val mid = floatArrayOf(0f, 0.9f, 0.5f, 0.1f, 0.1f)
        assertEquals(Pose.INDEX, HandPoseClassifier.classify(mid, Pose.INDEX))
        assertEquals(Pose.INDEX_MIDDLE, HandPoseClassifier.classify(mid, Pose.INDEX_MIDDLE))
        // no usable memory: uncertain means OTHER
        assertEquals(Pose.OTHER, HandPoseClassifier.classify(mid, Pose.NONE))
        assertEquals(Pose.OTHER, HandPoseClassifier.classify(mid, Pose.OTHER))
        // crossing a threshold decides
        assertEquals(Pose.INDEX_MIDDLE, HandPoseClassifier.classify(floatArrayOf(0f, 0.9f, 0.7f, 0.1f, 0.1f), Pose.INDEX))
        assertEquals(Pose.INDEX, HandPoseClassifier.classify(floatArrayOf(0f, 0.9f, 0.3f, 0.1f, 0.1f), Pose.INDEX_MIDDLE))
        // thresholds are inclusive
        assertEquals(Pose.OPEN_PALM, HandPoseClassifier.classify(floatArrayOf(0f, 0.65f, 0.65f, 0.65f, 0.65f), Pose.NONE))
        assertEquals(Pose.FIST, HandPoseClassifier.classify(floatArrayOf(0f, 0.35f, 0.35f, 0.35f, 0.35f), Pose.NONE))
    }

    @Test fun otherCombinationsAreOther() {
        assertEquals(Pose.OTHER, HandPoseClassifier.classify(floatArrayOf(0f, 0f, 1f, 0f, 0f), Pose.NONE)) // only middle
        assertEquals(Pose.OTHER, HandPoseClassifier.classify(floatArrayOf(0f, 1f, 1f, 1f, 0f), Pose.NONE)) // three up
        assertEquals(Pose.OTHER, HandPoseClassifier.classify(floatArrayOf(0f, 1f, 0f, 1f, 0f), Pose.NONE))
        assertEquals(Pose.OTHER, HandPoseClassifier.classify(FloatArray(2), Pose.NONE))
    }

    @Test fun partialCurlNeverJumpsToAWrongNamedPose() {
        // sweeping the middle finger from extended to curled starting at index+middle: only INDEX_MIDDLE, OTHER or INDEX
        var prev = Pose.INDEX_MIDDLE
        val seen = LinkedHashSet<Pose>()
        for (i in 0..20) {
            val c = i / 20.0
            val spec = SyntheticHand.spec(Pose.INDEX_MIDDLE).let {
                HandSpec(doubleArrayOf(0.0, 0.0, c, 1.0, 1.0), noise = 0.0)
            }
            val s = HandPoseClassifier.fingerScores(SyntheticHand.frame(spec), SyntheticHand.ASPECT)
            prev = HandPoseClassifier.classify(s, prev)
            seen += prev
        }
        assertTrue("$seen", seen.all { it == Pose.INDEX_MIDDLE || it == Pose.INDEX || it == Pose.OTHER })
        assertEquals(Pose.INDEX, prev)
    }

    @Test fun degenerateFramesDoNotCrash() {
        val short = HandFrame(0, List(5) { Landmark(0f, 0f, 0f) }, null, null, 1f)
        assertEquals(5, HandPoseClassifier.fingerScores(short, 1.3333f).size)
        assertTrue(HandPoseClassifier.fingerScores(short, 1.3333f).all { it == 0f })
        val zeros = HandFrame(0, List(21) { Landmark(0.5f, 0.5f, 0f) }, List(21) { Landmark(0f, 0f, 0f) }, null, 1f)
        assertTrue(HandPoseClassifier.fingerScores(zeros, 1.3333f).all { it == 0f })
        val nan = HandFrame(0, List(21) { Landmark(Float.NaN, 0.5f, 0f) }, null, null, 1f)
        assertTrue(HandPoseClassifier.fingerScores(nan, 1.3333f).all { it in 0f..1f })
    }

    @Test fun worldIsPreferredOverImage() {
        // image says "fist" (flat nonsense), world says open palm: world wins
        val open = SyntheticHand.frame(SyntheticHand.spec(Pose.OPEN_PALM))
        val fist = SyntheticHand.frame(SyntheticHand.spec(Pose.FIST))
        val mixed = HandFrame(0, fist.image, open.world, null, 1f)
        assertEquals(Pose.OPEN_PALM, classify(mixed))
    }
}
