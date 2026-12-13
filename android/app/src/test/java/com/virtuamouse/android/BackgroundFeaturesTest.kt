package com.virtuamouse.android

import android.app.Notification
import android.app.Service
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.virtuamouse.android.TestEnv.allViews
import com.virtuamouse.android.TestEnv.hasOwnText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** Crash dialog, diagnostics screen, foreground service and the one-time battery offer, on the JVM. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34, 35])
class BackgroundFeaturesTest {

    @Before
    fun setUp() = TestEnv.reset()

    private fun clipboardText(): String? {
        val clipboard = TestEnv.app().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        return clipboard.primaryClip?.getItemAt(0)?.text?.toString()
    }

    private fun latestDialog(): AlertDialog? = ShadowDialog.getLatestDialog() as? AlertDialog

    private fun AlertDialog.titleText(): String? =
        findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.text?.toString()

    // ------------------------------------------------------------- crash report

    @Test
    fun previousCrashIsShownOnStartWithCopyAndThenForgotten() {
        val app = TestEnv.app()
        CrashReporter.write(
            CrashReporter.crashFile(app),
            CrashReporter.format(0L, "1.0.1", "Samsung SM-S936B", "main", IllegalStateException("settings exploded"))
        )
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity {
                val dialog = latestDialog()
                assertNotNull("crash dialog shown", dialog)
                dialog!!
                assertTrue(dialog.isShowing)
                assertEquals("VirtuaMouse closed unexpectedly", dialog.titleText())
                assertTrue(allViews(dialog.window!!.decorView).any {
                    it is TextView && it.text.contains("settings exploded")
                })

                dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                assertTrue("Copy puts the details on the clipboard", clipboardText()!!.contains("settings exploded"))
                assertTrue("Copy keeps the dialog open", dialog.isShowing)
                assertNotNull("not forgotten yet", CrashReporter.pending(app))

                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
                org.robolectric.shadows.ShadowLooper.idleMainLooper() // the dialog dismisses through a posted message
                assertFalse(dialog.isShowing)
                assertNull("forgotten after closing", CrashReporter.pending(app))
            }
        }
    }

    @Test
    fun noCrashDialogWithoutAPreviousCrash() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity {
                val dialog = latestDialog()
                assertTrue(dialog == null || dialog.titleText() != "VirtuaMouse closed unexpectedly")
            }
        }
    }

    // -------------------------------------------------------------- diagnostics

    @Test
    fun settingsShowsTheLast200DiagnosticLinesAndCopiesThem() {
        for (i in 1..250) DiagLog.log("connect", "event $i")
        ActivityScenario.launch(SettingsActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val root = activity.findViewById<android.view.ViewGroup>(android.R.id.content)
                assertTrue("section title", allViews(root).any { it.hasOwnText("DIAGNOSTICS") })
                val log = allViews(root).filterIsInstance<TextView>().first { it.text.contains("event 250") }
                assertTrue(log.text.contains("event 51"))
                assertFalse("only the newest 200 lines", log.text.contains("event 50\n") || log.text.endsWith("event 50"))
                assertEquals(200, log.text.lines().size)

                allViews(root).first { it.hasOwnText("Copy") }.performClick()
                assertTrue(clipboardText()!!.contains("event 250"))
            }
        }
    }

    @Test
    fun settingsDiagnosticsSaysSoWhenThereIsNothingYet() {
        ActivityScenario.launch(SettingsActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val root = activity.findViewById<android.view.ViewGroup>(android.R.id.content)
                assertTrue(allViews(root).any { it.hasOwnText("No events recorded yet.") })
            }
        }
    }

    // ------------------------------------------------------ foreground service

    private fun startedServiceIntent(): Intent? = shadowOf(TestEnv.app()).nextStartedService

    @Test
    fun connectedStateStartsTheForegroundServiceAndIdleStopsIt() {
        val app = TestEnv.app()
        ConnectionService.sync(app, ConnectionState.Connected("Office PC", 12))
        val started = startedServiceIntent()
        assertNotNull(started)
        assertEquals(ConnectionService::class.java.name, started!!.component!!.className)

        ConnectionService.sync(app, ConnectionState.Idle("Disconnected"))
        assertNotNull("service stopped", shadowOf(app).nextStoppedService)
    }

    @Test
    fun reconnectingKeepsTheServiceAndTheNotificationSaysSo() {
        val app = TestEnv.app()
        ConnectionService.sync(app, ConnectionState.Reconnecting("Office PC", 0, "No answer from Office PC"))
        assertNotNull(startedServiceIntent())
        assertEquals("Reconnecting to Office PC…", ConnectionNotification.title(ConnectionState.Reconnecting("Office PC", 0), true))
        assertNull("no service for a plain connect that is not a reconnect", ConnectionNotification.title(ConnectionState.Connecting("Office PC"), false))
        assertEquals("Connecting to Office PC…", ConnectionNotification.title(ConnectionState.Connecting("Office PC"), true))
        assertNull(ConnectionNotification.title(ConnectionState.Failed("x"), true))
        assertNull(ConnectionNotification.title(ConnectionState.BluetoothOff, true))
    }

    @Test
    fun serviceGoesForegroundWithConnectedDeviceNotificationAndDisconnectButton() {
        val app = TestEnv.app()
        val manager = ConnectionManager.get(app)
        TestEnv.pushState(ConnectionState.Connected("Office PC", 5))
        val intent = shadowOf(app).nextStartedService ?: Intent(app, ConnectionService::class.java)
        val controller = Robolectric.buildService(ConnectionService::class.java, intent).create().startCommand(0, 1)
        val notification: Notification = shadowOf(controller.get()).lastForegroundNotification
        assertEquals("Connected to Office PC", notification.extras.getString(Notification.EXTRA_TITLE))
        assertTrue("ongoing", notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals(1, notification.actions.size)
        assertEquals("Disconnect", notification.actions[0].title.toString())
        assertTrue(ConnectionService.running)
        assertEquals(ConnectionState.Connected("Office PC", 5), manager.currentState())
        controller.destroy()
        assertFalse(ConnectionService.running)
    }

    @Test
    fun disconnectActionEndsTheSessionAndStopsTheService() {
        val app = TestEnv.app()
        val manager = ConnectionManager.get(app)
        val intent = Intent(app, ConnectionService::class.java).setAction(ConnectionService.ACTION_DISCONNECT)
        val controller = Robolectric.buildService(ConnectionService::class.java, intent).create().startCommand(0, 1)
        assertTrue(manager.currentState() is ConnectionState.Idle)
        assertTrue("service stops itself", shadowOf(controller.get() as Service).isStoppedBySelf)
        assertTrue(DiagLog.lastLines().any { it.contains("Disconnect pressed in the notification") })
    }

    // ------------------------------------------------- reconnecting status text

    @Test
    fun reconnectingStatusShowsTheLastDisconnectReason() {
        assertEquals(
            "Reconnecting… (No answer from Office PC)",
            ConnectionState.Reconnecting("Office PC", 0, "No answer from Office PC").statusText()
        )
        assertEquals("Reconnecting…", ConnectionState.Reconnecting("Office PC", 2).statusText())
    }

    // -------------------------------------------------- battery optimisation offer

    @Test
    fun batteryOptimisationIsOfferedOnceAfterTheFirstConnection() {
        TestEnv.reset(grantNotifications = true)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity {
                TestEnv.pushState(ConnectionState.Connected("Office PC", 5))
                val dialog = latestDialog()
                assertNotNull("offer shown", dialog)
                assertEquals("Keep the connection alive", dialog!!.titleText())
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick() // "Not now" is allowed
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                assertFalse(dialog.isShowing)
                assertTrue(AppFlags(TestEnv.app()).batteryOffered)
            }
        }
        // a new start of the app does not ask again
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity {
                TestEnv.pushState(ConnectionState.Connected("Office PC", 5))
                val dialog = latestDialog()
                assertTrue(dialog == null || !dialog.isShowing)
            }
        }
    }

    @Test
    fun noBatteryOfferWhenAlreadyExempt() {
        TestEnv.reset(grantNotifications = true)
        shadowOf(TestEnv.app().getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
            .setIgnoringBatteryOptimizations(TestEnv.app().packageName, true)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity {
                TestEnv.pushState(ConnectionState.Connected("Office PC", 5))
                val dialog = latestDialog()
                assertTrue(dialog == null || !dialog.isShowing)
            }
        }
    }
}
