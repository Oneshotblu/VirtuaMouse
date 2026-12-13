package com.virtuamouse.android

import com.virtuamouse.android.gesture.EngineState
import com.virtuamouse.android.gesture.Pose
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HandOverlayGeometryTest {

    @Test
    fun bonesStayInsideTheTwentyOneJointsAndTouchEveryJoint() {
        val touched = HashSet<Int>()
        for ((a, b) in HandOverlayGeometry.BONES) {
            assertTrue(a in 0 until 21 && b in 0 until 21 && a != b)
            touched.add(a)
            touched.add(b)
        }
        assertEquals(21, touched.size)
        assertEquals(setOf(4, 8, 12, 16, 20), HandOverlayGeometry.FINGERTIPS)
    }

    @Test
    fun mirrorFlipsX() {
        assertEquals(0.75f, HandOverlayGeometry.mirror(0.25f), 1e-6f)
        assertEquals(0f, HandOverlayGeometry.mirror(1f), 1e-6f)
    }

    @Test
    fun fitRectLetterboxesLikeFitCenter() {
        // Portrait phone view 1080 x 2000, upright 3:4 picture: full width, bars above and below.
        val portrait = HandOverlayGeometry.fitRect(1080f, 2000f, 0.75f)
        assertEquals(0f, portrait.left, 1e-3f)
        assertEquals(1080f, portrait.width, 1e-3f)
        assertEquals(1440f, portrait.height, 1e-3f)
        assertEquals(280f, portrait.top, 1e-3f)
        // Landscape view 2000 x 1000, upright 4:3 picture: full height, bars left and right.
        val landscape = HandOverlayGeometry.fitRect(2000f, 1000f, 4f / 3f)
        assertEquals(1000f * 4f / 3f, landscape.width, 1e-2f)
        assertEquals(1000f, landscape.height, 1e-3f)
        assertEquals(0f, landscape.top, 1e-3f)
        assertEquals((2000f - landscape.width) / 2f, landscape.left, 1e-2f)
    }

    private fun state(stable: Pose, dragging: Boolean = false, visible: Boolean = true, raw: Pose = stable) =
        EngineState(raw, stable, dragging, visible, FloatArray(5), "")

    @Test
    fun actionLabelFollowsTheEngineState() {
        assertEquals(ActionKind.NO_HAND, GestureDisplay.actionOf(state(Pose.NONE, visible = false), false))
        assertEquals(ActionKind.MOVE, GestureDisplay.actionOf(state(Pose.OPEN_PALM), false))
        assertEquals(ActionKind.LEFT_CLICK, GestureDisplay.actionOf(state(Pose.INDEX), false))
        assertEquals(ActionKind.RIGHT_CLICK, GestureDisplay.actionOf(state(Pose.INDEX_MIDDLE), false))
        assertEquals(ActionKind.DRAG, GestureDisplay.actionOf(state(Pose.INDEX_PINKY, dragging = true), false))
        assertEquals(ActionKind.FIST, GestureDisplay.actionOf(state(Pose.FIST), false))
        assertEquals(ActionKind.READY, GestureDisplay.actionOf(state(Pose.OTHER), false))
        // Pause wins over everything, a lost hand wins over a stale pose.
        assertEquals(ActionKind.PAUSED, GestureDisplay.actionOf(state(Pose.OPEN_PALM), true))
        assertEquals(ActionKind.NO_HAND, GestureDisplay.actionOf(state(Pose.OPEN_PALM, visible = false), false))
        assertEquals("Paused (fist)", ActionKind.FIST.title)
    }

    @Test
    fun messageGoesToTheMostImportantProblemFirst() {
        fun pick(
            detectorError: String? = null, cameraError: String? = null, ready: Boolean = true,
            connected: Boolean = true, paused: Boolean = false, action: ActionKind = ActionKind.MOVE,
        ) = GestureMessages.pick(detectorError, cameraError, ready, connected, paused, action)

        assertEquals("tracker", pick(detectorError = "tracker", cameraError = "camera", ready = false, connected = false))
        assertEquals("camera", pick(cameraError = "camera", ready = false, connected = false))
        assertEquals("Starting the hand tracker…", pick(ready = false, connected = false))
        assertEquals("Waiting for the PC connection…", pick(connected = false))
        assertEquals("Paused. Tap Resume to control the PC again.", pick(paused = true, action = ActionKind.PAUSED))
        assertEquals("Show your open hand to the camera", pick(action = ActionKind.NO_HAND))
        assertEquals(null, pick())
        assertEquals(null, pick(action = ActionKind.LEFT_CLICK))
    }

    @Test
    fun theSecondHandIsDrawnFirstSoThePrimaryOneIsOnTop() {
        assertEquals(listOf(1, 0), HandOverlayGeometry.drawOrder(2, 0))
        assertEquals(listOf(0, 1), HandOverlayGeometry.drawOrder(2, 1))
        assertEquals(listOf(0), HandOverlayGeometry.drawOrder(1, 0))
        assertEquals(listOf(0, 1), HandOverlayGeometry.drawOrder(2, -1)) // no primary: both dimmed
        assertTrue(HandOverlayGeometry.drawOrder(0, 0).isEmpty())
    }

    @Test
    fun pinchAndMinimizeHaveTheirLabelsOnTheBigLabel() {
        fun action(special: com.virtuamouse.android.gesture.Special) = GestureDisplay.actionOf(
            EngineState(Pose.OPEN_PALM, Pose.OPEN_PALM, false, true, FloatArray(5), "", special), false,
        )
        assertEquals("Click", action(com.virtuamouse.android.gesture.Special.CLICK).title)
        assertEquals("Double click", action(com.virtuamouse.android.gesture.Special.DOUBLE_CLICK).title)
        assertEquals("Right click", action(com.virtuamouse.android.gesture.Special.RIGHT_CLICK).title)
        assertEquals("Minimize window", action(com.virtuamouse.android.gesture.Special.MINIMIZE).title)
        assertEquals(ActionKind.MOVE, action(com.virtuamouse.android.gesture.Special.NONE))
    }
}
