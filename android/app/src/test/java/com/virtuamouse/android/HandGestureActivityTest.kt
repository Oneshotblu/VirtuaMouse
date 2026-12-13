package com.virtuamouse.android

import android.app.Activity
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.Switch
import android.widget.TextView
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.view.PreviewView
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.virtuamouse.android.TestEnv.allViews
import com.virtuamouse.android.TestEnv.hasOwnText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The hand-gesture screen on the JVM, with a fake tracker (no native MediaPipe here). */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class HandGestureActivityTest {

    private val realFactory = HandDetectors.factory

    @Before
    fun setUp() {
        TestEnv.reset()
    }

    @After
    fun tearDown() {
        HandDetectors.factory = realFactory
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** The tracker is created on a worker thread: pump the main looper until it is there (or time runs out). */
    private fun awaitCreated(factory: FakeDetectorFactory): FakeHandDetector {
        val deadline = System.currentTimeMillis() + 5000
        while (factory.created == null && System.currentTimeMillis() < deadline) {
            idle()
            Thread.sleep(10)
        }
        idle()
        return factory.created ?: throw AssertionError("the tracker was never created")
    }

    private fun awaitClosed(detector: FakeHandDetector) {
        val deadline = System.currentTimeMillis() + 5000
        while (!detector.closed && System.currentTimeMillis() < deadline) {
            idle()
            Thread.sleep(10)
        }
        assertTrue("the tracker was closed", detector.closed)
    }

    private fun root(activity: Activity) = activity.findViewById<ViewGroup>(android.R.id.content)

    private fun texts(activity: Activity): List<TextView> =
        allViews(root(activity)).filterIsInstance<TextView>().filter { it.isShown }

    private fun hasVisibleText(activity: Activity, part: String) =
        allViews(root(activity)).filterIsInstance<TextView>().any { it.isShown && it.text.toString().contains(part) }

    private fun connect() = TestEnv.pushState(ConnectionState.Connected("Office PC", 8))

    /** Feeds one result through the listener the activity gave to the tracker. */
    private fun send(detector: FakeHandDetector, frame: com.virtuamouse.android.gesture.HandFrame?, t: Long) {
        detector.listener.onResult(listOfNotNull(frame), 0.75f, t)
    }

    @Test
    fun launchesAndStartsTheTrackerOffTheMainThread() {
        val factory = FakeDetectorFactory()
        HandDetectors.factory = factory
        val testThread = Thread.currentThread().name
        ActivityScenario.launch(HandGestureActivity::class.java).use { scenario ->
            val detector = awaitCreated(factory)
            assertEquals(1, factory.calls)
            assertNotEquals(testThread, factory.createdOn)
            assertEquals(true, factory.lastAllowGpu)
            scenario.onActivity { assertNotNull(it) }
            assertFalse(detector.closed)
        }
    }

    @Test
    fun theTrackerIsClosedWhenTheScreenPausesAndRecreatedOnResume() {
        val factory = FakeDetectorFactory()
        HandDetectors.factory = factory
        ActivityScenario.launch(HandGestureActivity::class.java).use { scenario ->
            val first = awaitCreated(factory)
            scenario.moveToState(Lifecycle.State.STARTED) // onPause
            awaitClosed(first)
            factory.created = null
            scenario.moveToState(Lifecycle.State.RESUMED)
            val second = awaitCreated(factory)
            assertTrue(second !== first)
            assertFalse(second.closed)
            scenario.moveToState(Lifecycle.State.DESTROYED)
            awaitClosed(second)
        }
    }

    @Test
    fun aTrackerThatFailsToStartShowsAClearMessageAndDoesNotCrash() {
        val factory = FakeDetectorFactory(failWith = "The hand model is missing")
        HandDetectors.factory = factory
        ActivityScenario.launch(HandGestureActivity::class.java).use { scenario ->
            val deadline = System.currentTimeMillis() + 5000
            while (factory.calls == 0 && System.currentTimeMillis() < deadline) { idle(); Thread.sleep(10) }
            Thread.sleep(50)
            idle()
            scenario.onActivity { activity ->
                assertTrue(hasVisibleText(activity, "The hand model is missing"))
            }
            scenario.moveToState(Lifecycle.State.DESTROYED)
        }
    }

    @Test
    fun anUnexpectedErrorInTheFactoryIsAlsoCaught() {
        HandDetectors.factory = HandDetectorFactory { _, _, _, _ -> throw UnsatisfiedLinkError("no native lib") }
        ActivityScenario.launch(HandGestureActivity::class.java).use { scenario ->
            Thread.sleep(200)
            idle()
            scenario.onActivity { activity ->
                assertTrue(hasVisibleText(activity, "Could not start the hand tracker"))
            }
        }
    }

    @Test
    fun noHandIsShownAndTheCameraProblemIsReportedWhenThereIsNoCamera() {
        // Robolectric has no camera: the screen must say so (and keep running) instead of crashing.
        val factory = FakeDetectorFactory()
        HandDetectors.factory = factory
        ActivityScenario.launch(HandGestureActivity::class.java).use { scenario ->
            val detector = awaitCreated(factory)
            scenario.onActivity { activity ->
                connect()
                send(detector, null, 1000L)
                idle()
                assertTrue(allViews(root(activity)).any { it.hasOwnText("No hand") })
            }
            val deadline = System.currentTimeMillis() + 3000
            var shown = false
            while (!shown && System.currentTimeMillis() < deadline) {
                idle()
                Thread.sleep(20)
                scenario.onActivity { shown = hasVisibleText(it, "Could not") || hasVisibleText(it, "Show your open hand") }
            }
            assertTrue("a guidance or camera message is visible", shown)
        }
    }

    @Test
    fun resultsDriveTheBigLabel() {
        val factory = FakeDetectorFactory()
        HandDetectors.factory = factory
        ActivityScenario.launch(HandGestureActivity::class.java).use { scenario ->
            val detector = awaitCreated(factory)
            scenario.onActivity { activity ->
                connect()
                val base = SystemClock.elapsedRealtime()
                var t = base
                repeat(14) { send(detector, TestHands.openPalm(0.5f, 0.5f, t), t); t += 33 }
                idle()
                assertTrue("Move label", allViews(root(activity)).any { it.hasOwnText("Move") })

                repeat(14) { send(detector, TestHands.index(0.5f, 0.5f, t), t); t += 33 }
                idle()
                assertTrue("Left click label", allViews(root(activity)).any { it.hasOwnText("Left click") })

                repeat(14) { send(detector, TestHands.fist(0.5f, 0.5f, t), t); t += 33 }
                idle()
                assertTrue("Fist label", allViews(root(activity)).any { it.hasOwnText("Paused (fist)") })
            }
        }
    }

    @Test
    fun aLegendSwitchIsSavedAndAppliedLive() {
        val factory = FakeDetectorFactory()
        HandDetectors.factory = factory
        ActivityScenario.launch(HandGestureActivity::class.java).use { scenario ->
            val detector = awaitCreated(factory)
            scenario.onActivity { activity ->
                connect()
                val label = allViews(root(activity)).first { it.hasOwnText("Open hand \u00B7 Move") }
                val toggle = allViews(label.parent.parent as View).filterIsInstance<Switch>().first()
                assertTrue(toggle.isChecked)
                toggle.performClick() // Move off
                assertFalse(InputSettings(activity).gestureMoveEnabled)

                var t = SystemClock.elapsedRealtime()
                repeat(14) { send(detector, TestHands.openPalm(0.5f, 0.5f, t), t); t += 33 }
                idle()
                assertFalse("no Move while it is off", allViews(root(activity)).any { it.hasOwnText("Move") })
                assertTrue(allViews(root(activity)).any { it.hasOwnText("Hand ready") })

                toggle.performClick() // Move on again
                assertTrue(InputSettings(activity).gestureMoveEnabled)
                repeat(14) { send(detector, TestHands.openPalm(0.5f, 0.5f, t), t); t += 33 }
                idle()
                assertTrue(allViews(root(activity)).any { it.hasOwnText("Move") })
            }
        }
    }

    @Test
    fun switchesFollowSettingsChangedInTheSettingsScreen() {
        val factory = FakeDetectorFactory()
        HandDetectors.factory = factory
        InputSettings(TestEnv.app()).gestureDragEnabled = false
        ActivityScenario.launch(HandGestureActivity::class.java).use { scenario ->
            awaitCreated(factory)
            scenario.onActivity { activity ->
                val label = allViews(root(activity)).first { it.hasOwnText("Index + little finger \u00B7 Drag") }
                val toggle = allViews(label.parent.parent as View).filterIsInstance<Switch>().first()
                assertFalse(toggle.isChecked)
            }
        }
    }

    private fun awaitCalls(factory: FakeDetectorFactory, calls: Int) {
        val deadline = System.currentTimeMillis() + 5000
        while (factory.calls < calls && System.currentTimeMillis() < deadline) {
            idle()
            Thread.sleep(10)
        }
        idle()
        assertEquals(calls, factory.calls)
    }

    @Test
    fun theTrackerLooksForTwoHandsOnlyWhileATwoHandGestureIsOn() {
        val on = FakeDetectorFactory()
        HandDetectors.factory = on
        ActivityScenario.launch(HandGestureActivity::class.java).use {
            awaitCreated(on)
            assertEquals(2, on.lastNumHands)
        }
        InputSettings(TestEnv.app()).gestureThumbsMinimizeEnabled = false
        val pinchOnly = FakeDetectorFactory()
        HandDetectors.factory = pinchOnly
        ActivityScenario.launch(HandGestureActivity::class.java).use {
            awaitCreated(pinchOnly)
            assertEquals(2, pinchOnly.lastNumHands) // the two-hand pinch still needs both hands
        }
        InputSettings(TestEnv.app()).gestureTwoHandPinchEnabled = false
        val off = FakeDetectorFactory()
        HandDetectors.factory = off
        ActivityScenario.launch(HandGestureActivity::class.java).use {
            awaitCreated(off)
            assertEquals(1, off.lastNumHands)
        }
    }

    @Test
    fun switchingTheLastTwoHandGestureOffRestartsTheTrackerForOneHand() {
        val factory = FakeDetectorFactory()
        HandDetectors.factory = factory
        ActivityScenario.launch(HandGestureActivity::class.java).use { scenario ->
            val first = awaitCreated(factory)
            assertEquals(2, factory.lastNumHands)
            scenario.onActivity { activity ->
                val thumbs = allViews(root(activity)).first { it.hasOwnText("Thumbs together (two hands) = minimize window") }
                allViews(thumbs.parent.parent as View).filterIsInstance<Switch>().first().performClick()
                assertFalse(InputSettings(activity).gestureThumbsMinimizeEnabled)
                idle()
            }
            awaitCalls(factory, 1) // the two-hand pinch is still on: the tracker keeps looking for two hands
            scenario.onActivity { activity ->
                val pinch = allViews(root(activity)).first { it.hasOwnText("Two-hand pinch") }
                allViews(pinch.parent.parent as View).filterIsInstance<Switch>().first().performClick()
                assertFalse(InputSettings(activity).gestureTwoHandPinchEnabled)
            }
            awaitCalls(factory, 2)
            assertEquals(1, factory.lastNumHands)
            awaitClosed(first)
        }
    }

    @Test
    fun twoHandsWithTheThumbsTogetherShowMinimizeWindow() {
        val factory = FakeDetectorFactory()
        HandDetectors.factory = factory
        ActivityScenario.launch(HandGestureActivity::class.java).use { scenario ->
            val detector = awaitCreated(factory)
            scenario.onActivity { activity ->
                connect()
                var t = SystemClock.elapsedRealtime()
                repeat(6) {
                    detector.listener.onResult(
                        listOf(TestHands.openPalm(0.5f, 0.5f, t), TestHands.openPalm(0.51f, 0.5f, t)), 0.75f, t,
                    )
                    t += 33
                }
                idle()
                assertTrue(allViews(root(activity)).any { it.hasOwnText("Minimize window") })
            }
        }
    }

    @Test
    fun theLegendHasThePinchSwitchesAndShowsTheDoublePinchInterval() {
        val factory = FakeDetectorFactory()
        HandDetectors.factory = factory
        ActivityScenario.launch(HandGestureActivity::class.java).use { scenario ->
            awaitCreated(factory)
            scenario.onActivity { activity ->
                val all = allViews(root(activity))
                assertTrue(all.any { it.hasOwnText("Thumb + index = click") })
                assertTrue(all.any { it.hasOwnText("Thumb + index held = right click") })
                assertTrue(all.any { it.hasOwnText("Two-hand pinch") })
                assertTrue(all.any { it.hasOwnText("Show camera image") })
                assertTrue(all.any { it is TextView && it.text.toString().contains("twice within 400 ms = double click") })
                val toggle = allViews((all.first { it.hasOwnText("Two-hand pinch") }).parent.parent as View).filterIsInstance<Switch>().first()
                assertTrue(toggle.isChecked)
                toggle.performClick()
                assertFalse(InputSettings(activity).gestureTwoHandPinchEnabled)
            }
        }
    }

    @Test
    fun showCameraImageSwitchIsSavedAndHidesThePicture() {
        val factory = FakeDetectorFactory()
        HandDetectors.factory = factory
        ActivityScenario.launch(HandGestureActivity::class.java).use { scenario ->
            awaitCreated(factory)
            scenario.onActivity { activity ->
                val label = allViews(root(activity)).first { it.hasOwnText("Show camera image") }
                val toggle = allViews(label.parent.parent as View).filterIsInstance<Switch>().first()
                val preview = allViews(root(activity)).filterIsInstance<PreviewView>().first()
                assertTrue(toggle.isChecked)
                assertEquals(1f, preview.alpha, 0.01f)
                assertEquals(View.VISIBLE, preview.visibility)
                toggle.performClick() // off
                assertFalse(InputSettings(activity).gestureShowCamera)
                assertEquals(0f, preview.alpha, 0.01f)
                assertEquals(View.VISIBLE, preview.visibility)
                toggle.performClick() // on again
                assertTrue(InputSettings(activity).gestureShowCamera)
                assertEquals(1f, preview.alpha, 0.01f)
                assertEquals(View.VISIBLE, preview.visibility)
            }
        }
    }

    @Test
    fun thePreviewIsAlwaysBoundAndAlphaChanges() {
        val factory = FakeDetectorFactory()
        HandDetectors.factory = factory
        ActivityScenario.launch(HandGestureActivity::class.java).use { scenario ->
            awaitCreated(factory)
            scenario.onActivity { activity ->
                // Preview is always bound; only alpha changes.
                val off = activity.buildUseCases(false, null)
                assertEquals(2, off.size)
                assertTrue(off.any { it is Preview })
                assertTrue(off.any { it is ImageAnalysis })
                val previewOff = off.first { it is Preview } as Preview
                // surfaceProvider is always set so the camera session has a valid surface
                assertNotNull(previewOff.surfaceProvider)

                val on = activity.buildUseCases(true, 60 to 60)
                assertEquals(2, on.size)
                assertTrue(on.any { it is Preview })
                assertTrue(on.any { it is ImageAnalysis })
            }
        }
    }

    @Test
    fun pauseButtonPausesAndResumes() {
        val factory = FakeDetectorFactory()
        HandDetectors.factory = factory
        ActivityScenario.launch(HandGestureActivity::class.java).use { scenario ->
            val detector = awaitCreated(factory)
            scenario.onActivity { activity ->
                connect()
                val pause = allViews(root(activity)).first { it.hasOwnText("Pause") }
                pause.performClick()
                var t = SystemClock.elapsedRealtime()
                repeat(14) { send(detector, TestHands.openPalm(0.5f, 0.5f, t), t); t += 33 }
                idle()
                assertTrue(allViews(root(activity)).any { it.hasOwnText("Resume") })
                assertTrue(allViews(root(activity)).any { it.hasOwnText("Paused") })
                allViews(root(activity)).first { it.hasOwnText("Resume") }.performClick()
                assertTrue(allViews(root(activity)).any { it.hasOwnText("Pause") })
            }
        }
    }

    @Test
    fun firstUseTipsShowOnceAndCanBeReopened() {
        val factory = FakeDetectorFactory()
        HandDetectors.factory = factory
        ActivityScenario.launch(HandGestureActivity::class.java).use { scenario ->
            awaitCreated(factory)
            scenario.onActivity { activity ->
                assertTrue(hasVisibleText(activity, "Before you start"))
                allViews(root(activity)).first { it.hasOwnText("Got it") }.performClick()
                assertFalse(hasVisibleText(activity, "Before you start"))
                assertTrue(InputSettings(activity).gestureTipsSeen)
                allViews(root(activity)).first { it.hasOwnText("Tips") }.performClick()
                assertTrue(hasVisibleText(activity, "Before you start"))
            }
        }
        ActivityScenario.launch(HandGestureActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> assertFalse(hasVisibleText(activity, "Before you start")) }
        }
    }

    @Test
    @Config(sdk = [34], qualifiers = "land")
    fun landscapeLayoutLaunchesWithTheSameControls() {
        val factory = FakeDetectorFactory()
        HandDetectors.factory = factory
        ActivityScenario.launch(HandGestureActivity::class.java).use { scenario ->
            val detector = awaitCreated(factory)
            scenario.onActivity { activity ->
                connect()
                send(detector, null, 1000L)
                idle()
                val all = allViews(root(activity))
                assertEquals(7, all.filterIsInstance<Switch>().size)
                assertTrue(all.any { it.hasOwnText("Pause") })
                assertTrue(all.any { it.hasOwnText("Tips") })
            }
        }
    }

    @Test
    fun routedFromTheMainScreenToTheActivityOfTheSelectedMode() {
        val settings = InputSettings(TestEnv.app())
        SecureStore.get(TestEnv.app()).savePairing( // the mouse modes talk to the VirtuaMouse PC (no svc)
            PairedPc(
                pcId = java.util.UUID.randomUUID(), pcName = "Office PC", btAddress = "AA:BB:CC:DD:EE:FF",
                pcPublicKey = ByteArray(65) { if (it == 0) 4 else (it % 250).toByte() }, pairedAt = 1_000L, lastConnected = 2_000L,
            )
        )
        for ((mode, expected) in listOf(
            InputMode.TOUCHPAD to TouchpadActivity::class.java,
            InputMode.MOTION to MotionMouseActivity::class.java,
            InputMode.MINORITY_REPORT to HandGestureActivity::class.java,
        )) {
            settings.mode = mode
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val open = allViews(activity.findViewById(android.R.id.content))
                        .first { it.hasOwnText("Open ${mode.label(activity)}") }
                    open.performClick()
                    val started = shadowOf(activity).nextStartedActivity
                    assertEquals(expected.name, started.component?.className)
                }
            }
        }
    }
}
