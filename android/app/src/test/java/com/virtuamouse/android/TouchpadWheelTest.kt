package com.virtuamouse.android

import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.virtuamouse.android.TestEnv.allViews
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The touchpad activity shows the virtual wheel between the Left and Right buttons. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34, 35])
class TouchpadWheelTest {

    @Before
    fun setUp() = TestEnv.reset()

    @Test
    fun wheelSitsBetweenLeftAndRightButtons() {
        ActivityScenario.launch(TouchpadActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val root = activity.findViewById<ViewGroup>(android.R.id.content)
                val wheel = allViews(root).filterIsInstance<WheelView>().single()
                val row = wheel.parent as ViewGroup

                assertEquals("left, wheel, right", 3, row.childCount)
                assertEquals(1, row.indexOfChild(wheel))
                assertEquals("Left", (row.getChildAt(0) as Button).text.toString())
                assertEquals("Right", (row.getChildAt(2) as Button).text.toString())

                val left = (row.getChildAt(0).layoutParams as LinearLayout.LayoutParams).weight
                val middle = (row.getChildAt(1).layoutParams as LinearLayout.LayoutParams).weight
                val right = (row.getChildAt(2).layoutParams as LinearLayout.LayoutParams).weight
                assertEquals(42f, left, 0.01f)
                assertEquals(16f, middle, 0.01f)
                assertEquals(42f, right, 0.01f)
            }
        }
    }
}
