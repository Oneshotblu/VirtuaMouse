package com.virtuamouse.android

import com.google.mediapipe.tasks.components.containers.Category
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import com.google.mediapipe.tasks.components.containers.Landmark as MpWorld

class HandResultMapperTest {

    private fun image(n: Int = 21) = List(n) { NormalizedLandmark.create(it / 100f, 0.5f + it / 200f, -it / 1000f) }
    private fun world(n: Int = 21) = List(n) { MpWorld.create(it / 50f, -it / 50f, it / 500f) }
    private fun hand(label: String, score: Float = 0.9f) = listOf(Category.create(score, 0, label, label))

    /** The first hand of the result, or null when there is none (a broken hand is skipped). */
    private fun toFrame(
        timestampMs: Long,
        landmarks: List<List<NormalizedLandmark>>,
        world: List<List<MpWorld>>,
        handedness: List<List<Category>>,
    ) = HandResultMapper.toFrames(timestampMs, landmarks, world, handedness).firstOrNull()

    @Test
    fun mapsImageWorldAndScore() {
        val frame = toFrame(1234L, listOf(image()), listOf(world()), listOf(hand("Left", 0.8f)))
        assertNotNull(frame)
        frame!!
        assertEquals(1234L, frame.timestampMs)
        assertEquals(21, frame.image.size)
        assertEquals(0.05f, frame.image[5].x, 1e-6f)
        assertEquals(0.525f, frame.image[5].y, 1e-6f)
        assertEquals(21, frame.world!!.size)
        assertEquals(0.1f, frame.world!![5].x, 1e-6f)
        assertEquals(0.8f, frame.score, 1e-6f)
    }

    @Test
    fun handednessIsUsedAsMediaPipeReportsIt() {
        // Round 9: on the real phone the label is already the person's hand; the old swap inverted it.
        assertEquals("Left", toFrame(1, listOf(image()), emptyList(), listOf(hand("Left")))!!.handedness)
        assertEquals("Right", toFrame(1, listOf(image()), emptyList(), listOf(hand("Right")))!!.handedness)
        assertNull(toFrame(1, listOf(image()), emptyList(), emptyList())!!.handedness)
        assertNull(HandResultMapper.realHand("Both"))
        assertNull(HandResultMapper.realHand(null))
    }

    @Test
    fun noHandOrBrokenHandGivesNull() {
        assertNull(toFrame(1, emptyList(), emptyList(), emptyList()))
        assertNull(toFrame(1, listOf(image(20)), emptyList(), listOf(hand("Left"))))
    }

    @Test
    fun missingOrShortWorldLandmarksAreDropped() {
        assertNull(toFrame(1, listOf(image()), emptyList(), listOf(hand("Left")))!!.world)
        assertNull(toFrame(1, listOf(image()), listOf(world(10)), listOf(hand("Left")))!!.world)
    }

    @Test
    fun onlyTheFirstHandIsUsed() {
        val second = List(21) { NormalizedLandmark.create(0.9f, 0.9f, 0f) }
        val frame = toFrame(1, listOf(image(), second), emptyList(), listOf(hand("Left"), hand("Right")))!!
        assertEquals(0.0f, frame.image[0].x, 1e-6f)
        assertEquals("Left", frame.handedness)
    }

    @Test
    fun toFramesKeepsEveryHandWithItsOwnWorldAndHandedness() {
        val second = List(21) { NormalizedLandmark.create(0.9f, 0.9f, 0f) }
        val frames = HandResultMapper.toFrames(
            7, listOf(image(), second), listOf(world(), world()), listOf(hand("Left"), hand("Right")),
        )
        assertEquals(2, frames.size)
        assertEquals("Left", frames[0].handedness)
        assertEquals("Right", frames[1].handedness)
        assertEquals(0.9f, frames[1].image[0].x, 1e-6f)
        assertNotNull(frames[1].world)
        // a broken hand is skipped, the good one stays
        assertEquals(1, HandResultMapper.toFrames(7, listOf(image(20), image()), emptyList(), listOf(hand("Left"), hand("Right"))).size)
        assertEquals(0, HandResultMapper.toFrames(7, emptyList(), emptyList(), emptyList()).size)
    }
}
