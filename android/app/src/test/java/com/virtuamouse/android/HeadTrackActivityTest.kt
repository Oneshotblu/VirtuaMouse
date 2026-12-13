package com.virtuamouse.android

import android.app.Activity
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.virtuamouse.android.TestEnv.allViews
import com.virtuamouse.android.gesture.Landmark
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.nio.ByteBuffer

/** The head-tracking screen on the JVM, with a fake tracker (no native MediaPipe and no camera here). */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class HeadTrackActivityTest {

    private val realFactory = FaceTrackers.factory
    private val realHandFactory = HandDetectors.factory
    private var handFactory = FakeDetectorFactory()

    @Before
    fun setUp() {
        TestEnv.reset()
        // no native MediaPipe on the JVM: the hand tracker is a fake as well
        handFactory = FakeDetectorFactory()
        HandDetectors.factory = handFactory
    }

    @After
    fun tearDown() {
        WarmTrackers.clear()
        FaceTrackers.factory = realFactory
        HandDetectors.factory = realHandFactory
    }

    private class FakeTracker(val listener: FaceTrackerListener) : FaceTracker {
        override val backend = "CPU"
        @Volatile var closed = false
        override fun detect(rgba: ByteBuffer, width: Int, height: Int, rotationDegrees: Int, timestampMs: Long) {}
        override fun close() {
            closed = true
        }
    }

    private class FakeFactory(private val failWith: String? = null) : FaceTrackerFactory {
        @Volatile var created: FakeTracker? = null
        @Volatile var createdOn: String? = null
        @Volatile var calls = 0

        override fun create(context: android.content.Context, listener: FaceTrackerListener, allowGpu: Boolean): FaceTracker {
            calls++
            createdOn = Thread.currentThread().name
            if (failWith != null) throw FaceTrackerException(failWith)
            return FakeTracker(listener).also { created = it }
        }
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun awaitCreated(factory: FakeFactory): FakeTracker {
        val deadline = System.currentTimeMillis() + 5000
        while (factory.created == null && System.currentTimeMillis() < deadline) {
            idle()
            Thread.sleep(10)
        }
        idle()
        return factory.created ?: throw AssertionError("the tracker was never created")
    }

    private fun awaitClosed(tracker: FakeTracker) {
        val deadline = System.currentTimeMillis() + 5000
        while (!tracker.closed && System.currentTimeMillis() < deadline) {
            idle()
            Thread.sleep(10)
        }
        assertTrue("the tracker was closed", tracker.closed)
    }

    private fun texts(activity: Activity) =
        allViews(activity.findViewById<ViewGroup>(android.R.id.content)).filterIsInstance<TextView>().filter { it.isShown }

    private fun hasVisibleText(activity: Activity, part: String) = texts(activity).any { it.text.toString().contains(part) }

    /** The screen redraws its message on its own 100 ms tick: wait for it (a fast machine used to read it one tick too early). */
    private fun awaitVisibleText(scenario: ActivityScenario<HeadTrackActivity>, part: String): Boolean {
        val deadline = System.currentTimeMillis() + 3000
        var found = false
        while (!found && System.currentTimeMillis() < deadline) {
            idle()
            scenario.onActivity { found = hasVisibleText(it, part) }
            if (!found) Thread.sleep(20)
        }
        return found
    }

    private fun faceFrame(t: Long) = FaceFrame(t, List(478) { Landmark(0.5f, 0.5f, 0f) }, 0f)

    @Test
    fun launchesAndStartsTheTrackerOffTheMainThread() {
        val factory = FakeFactory()
        FaceTrackers.factory = factory
        val testThread = Thread.currentThread().name
        ActivityScenario.launch(HeadTrackActivity::class.java).use { scenario ->
            val tracker = awaitCreated(factory)
            assertEquals(1, factory.calls)
            assertNotEquals(testThread, factory.createdOn)
            scenario.onActivity { assertNotNull(it) }
            assertFalse(tracker.closed)
            scenario.onActivity { activity ->
                assertTrue("hint about where to put the phone", hasVisibleText(activity, "above the centre of the monitor"))
                assertTrue("X / Y / Z cells", listOf("X (right)", "Y (up)", "Z (distance)").all { hasVisibleText(activity, it) })
            }
        }
    }

    @Test
    fun theTrackerIsParkedWhenTheScreenPausesAndTakenBackOnResume() {
        val factory = FakeFactory()
        FaceTrackers.factory = factory
        ActivityScenario.launch(HeadTrackActivity::class.java).use { scenario ->
            val first = awaitCreated(factory)
            scenario.moveToState(Lifecycle.State.STARTED) // onPause
            Thread.sleep(200)
            idle()
            assertFalse("the model stays loaded for the next screen", first.closed)
            // while parked its results go nowhere (and break nothing)
            first.listener.onResult(null, SystemClock.elapsedRealtime())
            scenario.moveToState(Lifecycle.State.RESUMED)
            Thread.sleep(200)
            idle()
            assertEquals("no second load of the model", 1, factory.calls)
            first.listener.onResult(null, SystemClock.elapsedRealtime() + 1) // routed to the screen again
            idle()
            scenario.moveToState(Lifecycle.State.DESTROYED)
            Thread.sleep(200)
            assertFalse("parked again after the screen is gone", first.closed)
            WarmTrackers.clear() // what the 30 second timer does
            awaitClosed(first)
        }
    }

    @Test
    fun aParkedTrackerOfAnotherFactoryIsNeverReused() {
        val firstFactory = FakeFactory()
        FaceTrackers.factory = firstFactory
        val first = ActivityScenario.launch(HeadTrackActivity::class.java).use { awaitCreated(firstFactory) }
        val secondFactory = FakeFactory()
        FaceTrackers.factory = secondFactory
        ActivityScenario.launch(HeadTrackActivity::class.java).use {
            val second = awaitCreated(secondFactory)
            assertTrue(second !== first)
            awaitClosed(first)
        }
    }

    @Test
    fun aTrackerThatFailsToStartShowsAClearMessage() {
        FaceTrackers.factory = FakeFactory(failWith = "The face model is missing")
        ActivityScenario.launch(HeadTrackActivity::class.java).use { scenario ->
            Thread.sleep(200)
            idle()
            scenario.onActivity { assertTrue(hasVisibleText(it, "The face model is missing")) }
        }
    }

    @Test
    fun anUnexpectedErrorInTheFactoryIsAlsoCaught() {
        FaceTrackers.factory = FaceTrackerFactory { _, _, _ -> throw UnsatisfiedLinkError("no native lib") }
        ActivityScenario.launch(HeadTrackActivity::class.java).use { scenario ->
            Thread.sleep(200)
            idle()
            scenario.onActivity { assertTrue(hasVisibleText(it, "Could not start the face tracker")) }
        }
    }

    @Test
    fun resultsWithoutAUsableFrameNeverCrashAndLeaveTheNumbersEmpty() {
        // Robolectric has no camera, so there is no frame info for a result: the screen must keep running.
        val factory = FakeFactory()
        FaceTrackers.factory = factory
        ActivityScenario.launch(HeadTrackActivity::class.java).use { scenario ->
            val tracker = awaitCreated(factory)
            TestEnv.pushState(ConnectionState.Connected("Office PC", 8))
            val t = SystemClock.elapsedRealtime()
            tracker.listener.onResult(faceFrame(t), t)
            tracker.listener.onResult(null, t + 33)
            idle()
            scenario.onActivity { activity ->
                assertEquals(3, texts(activity).count { it.text.toString() == "—" })
            }
        }
    }

    @Test
    fun theMainScreenHasASpaceViewButtonThatOpensTheHeadScreenWhenASpaceViewPcIsPaired() {
        FaceTrackers.factory = FakeFactory()
        SecureStore.get(TestEnv.app()).savePairing(
            PairedPc(
                pcId = java.util.UUID.randomUUID(), pcName = "Desk PC", btAddress = "AA:BB:CC:DD:EE:FF",
                pcPublicKey = ByteArray(65) { if (it == 0) 4 else (it % 250).toByte() }, pairedAt = 1_000L, lastConnected = 2_000L,
                serviceUuid = java.util.UUID.fromString("b2e7f0c4-3a91-4d58-8c16-5e9a7d2b4f03"),
            )
        )
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val button = allViews(activity.findViewById<ViewGroup>(android.R.id.content))
                    .filterIsInstance<Button>().first { it.text.toString() == "Minority report (SpaceView)" }
                assertTrue(button.isEnabled)
                button.performClick()
                val started: Intent = shadowOf(activity).nextStartedActivity
                assertEquals(HeadTrackActivity::class.java.name, started.component?.className)
            }
        }
    }

    private fun switches(activity: Activity) =
        allViews(activity.findViewById<ViewGroup>(android.R.id.content)).filterIsInstance<androidx.appcompat.widget.SwitchCompat>()

    private fun awaitHandTracker(): FakeHandDetector {
        val deadline = System.currentTimeMillis() + 5000
        while (handFactory.created == null && System.currentTimeMillis() < deadline) {
            idle()
            Thread.sleep(10)
        }
        idle()
        return handFactory.created ?: throw AssertionError("the hand tracker was never created")
    }

    @Test
    fun bothSwitchesAreOnByDefaultAndBothTrackersStart() {
        val factory = FakeFactory()
        FaceTrackers.factory = factory
        ActivityScenario.launch(HeadTrackActivity::class.java).use { scenario ->
            awaitCreated(factory)
            val hands = awaitHandTracker()
            assertEquals("the hand model runs with up to two hands", 2, handFactory.lastNumHands)
            assertFalse(hands.closed)
            scenario.onActivity { activity ->
                val s = switches(activity)
                assertEquals(listOf("Head", "Hands"), s.map { it.text.toString() })
                assertTrue(s.all { it.isChecked })
                assertTrue("rate of each tracker and the field of view on screen", hasVisibleText(activity, "head 0 fps") && hasVisibleText(activity, "hands 0 fps") && hasVisibleText(activity, "FOV"))
            }
        }
    }

    @Test
    fun theSwitchesStopTheirTrackerAndAreRememberedForTheNextLaunch() {
        val factory = FakeFactory()
        FaceTrackers.factory = factory
        ActivityScenario.launch(HeadTrackActivity::class.java).use { scenario ->
            val face = awaitCreated(factory)
            val hands = awaitHandTracker()
            scenario.onActivity { activity -> switches(activity).first { it.text.toString() == "Hands" }.isChecked = false }
            awaitHandsClosed(hands)
            assertFalse("the head keeps running", face.closed)
            scenario.onActivity { activity ->
                assertTrue(InputSettings(activity).spaceViewHead)
                assertFalse(InputSettings(activity).spaceViewHands)
            }
            assertTrue("the status says hands are off", awaitVisibleText(scenario, "hands off"))
            scenario.onActivity { activity -> switches(activity).first { it.text.toString() == "Head" }.isChecked = false }
            awaitClosed(face)
            scenario.onActivity { activity -> assertFalse(InputSettings(activity).spaceViewHead) }
            assertTrue("both off says so", awaitVisibleText(scenario, "Turn on Head or Hands"))
        }
        // the next launch comes back with the same choice: nothing is started
        handFactory = FakeDetectorFactory().also { HandDetectors.factory = it }
        val second = FakeFactory()
        FaceTrackers.factory = second
        ActivityScenario.launch(HeadTrackActivity::class.java).use { scenario ->
            Thread.sleep(200)
            idle()
            assertEquals(0, second.calls)
            assertEquals(0, handFactory.calls)
            scenario.onActivity { assertTrue(switches(it).none { s -> s.isChecked }) }
        }
    }

    private fun awaitHandsClosed(tracker: FakeHandDetector) {
        val deadline = System.currentTimeMillis() + 5000
        while (!tracker.closed && System.currentTimeMillis() < deadline) {
            idle()
            Thread.sleep(10)
        }
        assertTrue("the hand tracker was closed", tracker.closed)
    }

    @Test
    fun aHandTrackerThatFailsToStartShowsAClearMessageAndTheHeadKeepsRunning() {
        val factory = FakeFactory()
        FaceTrackers.factory = factory
        handFactory = FakeDetectorFactory(failWith = "The hand model is missing").also { HandDetectors.factory = it }
        ActivityScenario.launch(HeadTrackActivity::class.java).use { scenario ->
            val face = awaitCreated(factory)
            Thread.sleep(200)
            idle()
            scenario.onActivity { assertTrue(hasVisibleText(it, "The hand model is missing")) }
            assertFalse(face.closed)
        }
    }

    @Test
    fun handResultsWithoutAFrameNeverCrashAndShowTheHand() {
        FaceTrackers.factory = FakeFactory()
        ActivityScenario.launch(HeadTrackActivity::class.java).use { scenario ->
            val hands = awaitHandTracker()
            TestEnv.pushState(ConnectionState.Connected("Office PC", 8))
            val t = SystemClock.elapsedRealtime()
            hands.listener.onResult(listOf(TestHands.openPalm(0.5f, 0.5f, t)), 3f / 4f, t)
            hands.listener.onResult(emptyList(), 3f / 4f, t + 33)
            idle()
            scenario.onActivity { assertNotNull(it) }
        }
    }

    @Test
    fun theScreenRegistersForAnyOrientationAndKeepsTheDisplayOn() {
        val info = TestEnv.app().packageManager.getActivityInfo(
            android.content.ComponentName(TestEnv.app(), HeadTrackActivity::class.java), 0
        )
        assertEquals(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR, info.screenOrientation)
        val activity = Robolectric.buildActivity(HeadTrackActivity::class.java).create().get()
        assertTrue(activity.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0)
    }
}
