package com.virtuamouse.android

import android.app.Activity
import android.view.ViewGroup
import android.widget.SeekBar
import android.widget.Switch
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import com.virtuamouse.android.TestEnv.allViews
import com.virtuamouse.android.TestEnv.hasOwnText
import com.virtuamouse.android.TestEnv.hasText

/**
 * Launches every screen on the JVM (Robolectric) at API 34 and 35 and, on Settings, flips every option
 * and mode once. Any exception thrown by onCreate / onResume / a click listener fails the test.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34, 35])
class ActivitySmokeTest {

    @Before
    fun setUp() = TestEnv.reset()

    private fun <T : Activity> launchAndCycle(type: Class<T>) {
        ActivityScenario.launch(type).use { scenario ->
            scenario.onActivity { assertNotNull(it) }
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.STARTED)
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.DESTROYED)
        }
    }

    @Test
    fun mainActivityLaunches() = launchAndCycle(MainActivity::class.java)

    @Test
    fun settingsActivityLaunches() = launchAndCycle(SettingsActivity::class.java)

    @Test
    fun touchpadActivityLaunches() = launchAndCycle(TouchpadActivity::class.java)

    @Test
    fun motionMouseActivityLaunches() = launchAndCycle(MotionMouseActivity::class.java)

    @Test
    fun settingsEveryOptionAndModeCanBeSwitched() {
        ActivityScenario.launch(SettingsActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val root = activity.findViewById<ViewGroup>(android.R.id.content)
                val settings = InputSettings(activity)

                // Every mode card: tapping it must select that mode and rebuild the list without crashing.
                for (mode in InputMode.entries) {
                    val cards = allViews(root).filter { it.isClickable && it is ViewGroup && it.hasText(modeTitle(mode)) }
                    assertEquals("one card for $mode", 1, cards.size)
                    cards.first().performClick()
                    assertEquals(mode, settings.mode)
                }

                // Motion style: both segments (the row is rebuilt after each tap).
                for (style in listOf("Tilt", "Air pointer")) {
                    allViews(root).filter { it.hasOwnText(style) && it.isClickable }.forEach { it.performClick() }
                }

                // Every switch.
                allViews(root).filterIsInstance<Switch>().forEach { toggle ->
                    toggle.performClick()
                    toggle.performClick()
                }

                // Every slider: min, max, middle.
                allViews(root).filterIsInstance<SeekBar>().forEach { bar ->
                    val listener = shadowOf(bar).onSeekBarChangeListener
                    for (progress in intArrayOf(0, bar.max, bar.max / 2)) {
                        bar.progress = progress
                        listener?.onProgressChanged(bar, progress, true)
                    }
                }
            }
        }
    }

    private fun modeTitle(mode: InputMode) = when (mode) {
        InputMode.TOUCHPAD -> "Touchpad"
        InputMode.MOTION -> "Motion sensors"
        InputMode.MINORITY_REPORT -> "Minority report"
    }
}
