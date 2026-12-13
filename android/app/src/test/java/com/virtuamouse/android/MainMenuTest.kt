package com.virtuamouse.android

import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.virtuamouse.android.TestEnv.allViews
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.UUID

/** The main screen follows the PC the phone is linked to: SpaceView PC = only the SpaceView mode, VirtuaMouse PC = the mouse modes. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class MainMenuTest {

    private val spaceViewService = UUID.fromString("b2e7f0c4-3a91-4d58-8c16-5e9a7d2b4f03")

    @Before
    fun setUp() = TestEnv.reset()

    private fun pc(name: String, spaceView: Boolean) = PairedPc(
        pcId = UUID.randomUUID(),
        pcName = name,
        btAddress = "AA:BB:CC:DD:EE:FF",
        pcPublicKey = ByteArray(65) { if (it == 0) 4 else (it % 250).toByte() },
        pairedAt = 1_000L,
        lastConnected = 2_000L,
        serviceUuid = if (spaceView) spaceViewService else null,
    )

    private fun setField(target: Any, name: String, value: Any?) {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        field.set(target, value)
    }

    /** The phone is connected to [pc] (as the manager would say it). */
    private fun linkTo(pc: PairedPc) {
        val manager = ConnectionManager.get(TestEnv.app())
        setField(manager, "currentPc", pc)
        setField(manager, "lastPc", pc)
        TestEnv.pushState(ConnectionState.Connected(pc.pcName, 5))
    }

    private fun visible(root: View, text: String): Boolean =
        allViews(root).any { (it is Button || it is TextView) && it.visibility == View.VISIBLE && (it as TextView).text.toString() == text }

    private fun present(root: View, text: String): Boolean = allViews(root).any { it is TextView && it.text.toString() == text }

    @Test
    fun theMenuByProgram() {
        assertTrue(MainMenu.forPc(PcKind.SPACEVIEW).spaceView)
        assertEquals(false, MainMenu.forPc(PcKind.SPACEVIEW).mouseModes)
        assertEquals(false, MainMenu.forPc(PcKind.VIRTUAMOUSE).spaceView)
        assertTrue(MainMenu.forPc(PcKind.VIRTUAMOUSE).mouseModes)
        assertTrue(MainMenu.forPc(null).spaceView && MainMenu.forPc(null).mouseModes)
    }

    @Test
    fun notLinkedShowsEverythingAndSaysWhichPcEachEntryNeeds() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val root = activity.findViewById<ViewGroup>(android.R.id.content)
                assertTrue(visible(root, "Open Touchpad"))
                assertTrue(visible(root, "Minority report (SpaceView)"))
                assertTrue(visible(root, "Needs the SpaceView PC"))
                assertTrue(visible(root, "Mode: Touchpad · needs the VirtuaMouse PC"))
            }
        }
    }

    @Test
    fun linkedToASpaceViewPcOnlyTheSpaceViewModeIsThere() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val root = activity.findViewById<ViewGroup>(android.R.id.content)
                linkTo(pc("Desk SpaceView", spaceView = true))
                assertTrue(visible(root, "Minority report (SpaceView)"))
                assertEquals("the mouse modes are hidden", false, visible(root, "Open Touchpad"))
                assertEquals(false, visible(root, "Mode: Touchpad"))
                assertEquals("no 'needs' line once a PC is linked", false, visible(root, "Needs the SpaceView PC"))
            }
        }
    }

    @Test
    fun linkedToAVirtuaMousePcEveryModeExceptSpaceViewIsThere() {
        InputSettings(TestEnv.app()).mode = InputMode.MINORITY_REPORT
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val root = activity.findViewById<ViewGroup>(android.R.id.content)
                linkTo(pc("Office VirtuaMouse", spaceView = false))
                assertTrue(visible(root, "Open Minority report"))
                assertTrue(visible(root, "Mode: Minority report"))
                assertEquals(false, visible(root, "Minority report (SpaceView)"))
                assertTrue("Settings is always there", present(root, "Settings"))
            }
        }
    }

    @Test
    fun theMenuComesBackWhenTheLinkIsGone() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val root = activity.findViewById<ViewGroup>(android.R.id.content)
                linkTo(pc("Desk SpaceView", spaceView = true))
                assertEquals(false, visible(root, "Open Touchpad"))
                TestEnv.pushState(ConnectionState.Idle("Disconnected"))
                assertTrue(visible(root, "Open Touchpad"))
                assertTrue(visible(root, "Minority report (SpaceView)"))
            }
        }
    }

    @Test
    fun settingsCallTheModeJustMinorityReport() {
        val app = TestEnv.app()
        assertEquals("Minority report", InputMode.MINORITY_REPORT.label(app))
        assertEquals("Minority report (SpaceView)", app.getString(R.string.mode_minority_report_spaceview))
    }
}
