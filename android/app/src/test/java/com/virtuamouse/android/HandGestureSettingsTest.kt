package com.virtuamouse.android

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.virtuamouse.android.TestEnv.allViews
import com.virtuamouse.android.TestEnv.hasOwnText
import com.virtuamouse.android.gesture.GestureConfig
import com.virtuamouse.android.gesture.HandPref
import com.virtuamouse.android.gesture.TwoHandTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class HandGestureSettingsTest {

    @Before
    fun setUp() = TestEnv.reset()

    private fun settings() = InputSettings(TestEnv.app())

    @Test
    fun defaultsAreTheEngineDefaults() {
        val s = settings()
        assertEquals(InputMode.TOUCHPAD, s.mode)
        assertEquals(GestureConfig(), s.gestureConfig())
        assertTrue(s.gestureShowCamera)
        assertFalse(s.gestureTipsSeen)
    }

    @Test
    fun theOldHandGestureCameraModeBecomesMinorityReport() {
        val prefs = { TestEnv.app().getSharedPreferences(InputSettings.PREFS_NAME, Context.MODE_PRIVATE) }
        fun storedMode(style: String?): InputMode {
            prefs().edit().putString("mode", "CAMERA").putString("camera_style", style).remove("migrated_r9").apply()
            return settings().mode
        }

        assertEquals(InputMode.MINORITY_REPORT, storedMode("HAND"))
        assertEquals(InputMode.MINORITY_REPORT, storedMode(null))
        assertEquals("the Camera mouse no longer exists: the touchpad", InputMode.TOUCHPAD, storedMode("DESK"))
    }

    @Test
    fun valuesAreClampedToTheDocumentedRanges() {
        val s = settings()
        s.gestureSensitivity = 99f
        assertEquals(3f, s.gestureSensitivity, 0f)
        s.gestureSensitivity = 0f
        assertEquals(0.3f, s.gestureSensitivity, 0f)
        s.gestureSmoothing = -1f
        assertEquals(0f, s.gestureSmoothing, 0f)
        s.gestureSmoothing = 5f
        assertEquals(1f, s.gestureSmoothing, 0f)
        s.gestureHoldMs = 5
        assertEquals(40, s.gestureHoldMs)
        s.gestureHoldMs = 9999
        assertEquals(250, s.gestureHoldMs)
        s.gestureDoublePinchMs = 5
        assertEquals(200, s.gestureDoublePinchMs)
        s.gestureDoublePinchMs = 9999
        assertEquals(800, s.gestureDoublePinchMs)
    }

    @Test
    fun everyOptionIsPersistedAndReachesTheEngineConfig() {
        val s = settings()
        s.gestureMoveEnabled = false
        s.gestureDragEnabled = false
        s.gesturePinchClickEnabled = false
        s.gesturePinchRightClickEnabled = false
        s.gestureShowCamera = false
        s.gestureThumbsMinimizeEnabled = false
        s.gestureTwoHandPinchEnabled = false
        s.gestureTwoHandTarget = TwoHandTarget.HSCROLL
        s.gestureDoublePinchMs = 650
        s.gestureSensitivity = 1.7f
        s.gestureSmoothing = 0.2f
        s.gestureHoldMs = 150
        s.gestureMirrorX = false
        s.gestureInvertY = true
        s.gestureHand = HandPref.LEFT
        s.gestureTipsSeen = true

        val again = settings() // a new object reads the saved values
        val config = again.gestureConfig(0.75f)
        assertEquals(
            GestureConfig(
                moveEnabled = false, dragEnabled = false,
                sensitivity = 1.7f, smoothing = 0.2f, holdMs = 150, mirrorX = false, invertY = true,
                hand = HandPref.LEFT, pinchClickEnabled = false, pinchRightClickEnabled = false,
                thumbsMinimizeEnabled = false, doublePinchMs = 650, twoHandPinchEnabled = false,
                twoHandTarget = TwoHandTarget.HSCROLL,
                imageAspect = 0.75f,
            ),
            config,
        )
        assertFalse(again.gestureShowCamera)
        assertTrue(again.gestureTipsSeen)
    }

    @Test
    fun pinchTwoHandPinchAndTwoThumbsAreOnByDefault() {
        val config = settings().gestureConfig()
        assertTrue(config.pinchClickEnabled && config.pinchRightClickEnabled && config.thumbsMinimizeEnabled)
        assertTrue(config.twoHandPinchEnabled)
        assertEquals(TwoHandTarget.ZOOM, config.twoHandTarget)
        assertEquals(400, config.doublePinchMs)
        assertEquals(GestureConfig(), config)
    }

    @Test
    fun unknownStoredEnumsFallBackToTheDefaults() {
        TestEnv.app().getSharedPreferences(InputSettings.PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString("gesture_hand", "bogus").apply()
        assertEquals(HandPref.ANY, settings().gestureHand)
    }

    @Test
    fun theFingerClickOptionsAreGoneAndTheirOldValuesAreCleanedOutOnce() {
        val prefs = TestEnv.app().getSharedPreferences(InputSettings.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean("gesture_left_click", false).putBoolean("gesture_right_click", false).putBoolean("gesture_drag", false).apply()

        val s = settings()
        assertFalse("old value removed", prefs.contains("gesture_left_click"))
        assertFalse("old value removed", prefs.contains("gesture_right_click"))
        assertTrue("the other options are not touched", !prefs.getBoolean("gesture_drag", true))
        val config = s.gestureConfig()
        assertTrue("the index-finger click and index + middle follow the engine defaults", config.leftClickEnabled && config.rightClickEnabled)
    }

    @Test
    fun theSettingsScreenHasNoIndexFingerOrIndexMiddleOption() {
        settings().mode = InputMode.MINORITY_REPORT
        ActivityScenario.launch(SettingsActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val root = activity.findViewById<ViewGroup>(android.R.id.content)
                val texts = allViews(root).filterIsInstance<TextView>().map { it.text.toString() }
                assertTrue(texts.none { it == "Left click (index finger)" || it == "Right click (index + middle)" })
                assertTrue("the mode is just called Minority report", texts.count { it == "Minority report" } >= 2) // its card and its section
                assertTrue(texts.none { it.contains("(VirtuaMouse)") })
                assertTrue(texts.contains("Drag (index + little finger)"))
            }
        }
    }

    // ---------------------------------------------------------------- Settings screen

    /** The Switch that sits in the same row as the label [text]. */
    private fun switchOf(root: ViewGroup, text: String): Switch {
        val label = allViews(root).first { it.hasOwnText(text) }
        return allViews(label.parent as View).filterIsInstance<Switch>().first()
    }

    private fun sliderOf(root: ViewGroup, text: String): SeekBar {
        val label = allViews(root).first { it.hasOwnText(text) && (it.parent as? ViewGroup)?.parent != null }
        // The label sits in a line inside the column that also holds the SeekBar.
        var node: View? = label
        while (node != null) {
            val bar = allViews(node).filterIsInstance<SeekBar>().firstOrNull()
            if (bar != null) return bar
            node = node.parent as? View
        }
        throw AssertionError("no slider for $text")
    }

    private fun progress(bar: SeekBar, fraction: Float) {
        val value = (bar.max * fraction).toInt()
        bar.progress = value
        shadowOf(bar).onSeekBarChangeListener?.onProgressChanged(bar, value, true)
    }

    @Test
    fun minorityReportSectionSwitchesWriteTheSettings() {
        settings().mode = InputMode.MINORITY_REPORT
        ActivityScenario.launch(SettingsActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val root = activity.findViewById<ViewGroup>(android.R.id.content)
                val s = settings()
                val switches = mapOf(
                    "Move (open hand)" to { s.gestureMoveEnabled },
                    "Drag (index + little finger)" to { s.gestureDragEnabled },
                    "Thumb + index = click" to { s.gesturePinchClickEnabled },
                    "Thumb + index held = right click" to { s.gesturePinchRightClickEnabled },
                    "Two-hand pinch" to { s.gestureTwoHandPinchEnabled },
                    "Show camera image" to { s.gestureShowCamera },
                    "Thumbs together (two hands) = minimize window" to { s.gestureThumbsMinimizeEnabled },
                    "Mirror left/right" to { s.gestureMirrorX },
                    "Invert up/down" to { s.gestureInvertY },
                )
                for ((label, read) in switches) {
                    val toggle = switchOf(root, label)
                    val before = read()
                    toggle.performClick()
                    assertEquals("$label toggled", !before, read())
                    toggle.performClick()
                    assertEquals("$label restored", before, read())
                }
            }
        }
    }

    @Test
    fun minorityReportSectionSlidersAndSegmentsWriteTheSettings() {
        settings().mode = InputMode.MINORITY_REPORT
        ActivityScenario.launch(SettingsActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val root = activity.findViewById<ViewGroup>(android.R.id.content)
                val s = settings()

                // Which hand
                allViews(root).first { it.hasOwnText("Left") }.performClick()
                assertEquals(HandPref.LEFT, s.gestureHand)
                allViews(root).first { it.hasOwnText("Right") }.performClick()
                assertEquals(HandPref.RIGHT, s.gestureHand)
                allViews(root).first { it.hasOwnText("Any") }.performClick()
                assertEquals(HandPref.ANY, s.gestureHand)

                // Hold time slider: ends of the range and the "ms" read-out.
                val hold = sliderOf(root, "Gesture hold time")
                progress(hold, 0f)
                assertEquals(40, s.gestureHoldMs)
                progress(hold, 1f)
                assertEquals(250, s.gestureHoldMs)
                assertTrue(allViews(root).any { it is TextView && it.text.toString() == "250 ms" })

                // Gesture sensitivity: the one inside the HAND GESTURES block (first "Sensitivity" row).
                val sensitivity = sliderOf(root, "Sensitivity")
                progress(sensitivity, 0f)
                assertEquals(0.3f, s.gestureSensitivity, 1e-3f)
                progress(sensitivity, 1f)
                assertEquals(3f, s.gestureSensitivity, 1e-3f)

                val smoothing = sliderOf(root, "Smoothing")
                progress(smoothing, 1f)
                assertEquals(1f, s.gestureSmoothing, 1e-3f)

                // Double pinch interval: 200..800 ms
                val interval = sliderOf(root, "Double pinch interval")
                progress(interval, 0f)
                assertEquals(200, s.gestureDoublePinchMs)
                progress(interval, 1f)
                assertEquals(800, s.gestureDoublePinchMs)
                assertTrue(allViews(root).any { it is TextView && it.text.toString() == "800 ms" })

                // What the two-hand pinch controls
                allViews(root).first { it.hasOwnText("Scroll") }.performClick()
                assertEquals(TwoHandTarget.SCROLL, s.gestureTwoHandTarget)
                allViews(root).first { it.hasOwnText("Horizontal scroll") }.performClick()
                assertEquals(TwoHandTarget.HSCROLL, s.gestureTwoHandTarget)
                allViews(root).first { it.hasOwnText("Zoom") }.performClick()
                assertEquals(TwoHandTarget.ZOOM, s.gestureTwoHandTarget)
            }
        }
    }

    @Test
    fun onlyTheSelectedModesOptionsAreShown() {
        val s = settings()
        s.mode = InputMode.MOTION
        ActivityScenario.launch(SettingsActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val root = activity.findViewById<ViewGroup>(android.R.id.content)
                assertTrue(allViews(root).any { it.hasOwnText("Dead zone") })
                assertTrue(allViews(root).none { it.hasOwnText("Move (open hand)") })
            }
        }

        s.mode = InputMode.TOUCHPAD
        ActivityScenario.launch(SettingsActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val root = activity.findViewById<ViewGroup>(android.R.id.content)
                // The touchpad has its own options: speed, buttons position and keyboard layout.
                val speed = sliderOf(root, "Touchpad speed")
                progress(speed, 0f)
                assertEquals(0.5f, s.touchpadSpeed, 1e-3f)
                progress(speed, 1f)
                assertEquals(2f, s.touchpadSpeed, 1e-3f)
                allViews(root).first { it.hasOwnText("Left side") && it.isClickable }.performClick()
                assertEquals(ButtonsPosition.LEFT, s.buttonsPosition)
                allViews(root).first { it.hasOwnText("ENG") && it.isClickable }.performClick()
                assertEquals(KeyboardLayoutId.ENG, s.keyboardLayout)
                assertTrue(allViews(root).none { it.hasOwnText("Move (open hand)") })
                val switches = allViews(root).filterIsInstance<Switch>()
                assertEquals("only the update check switch", 1, switches.size)
                assertTrue(allViews(switches.single().parent as ViewGroup).any { it.hasOwnText("Check automatically") })
            }
        }
    }

    @Test
    fun licencesTextNamesTheModelAndApache() {
        ActivityScenario.launch(SettingsActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val root = activity.findViewById<ViewGroup>(android.R.id.content)
                val text = allViews(root).filterIsInstance<TextView>().map { it.text.toString() }
                assertNotNull(text.firstOrNull { it.contains("hand_landmarker.task") && it.contains("Apache License") })
            }
        }
    }
}
