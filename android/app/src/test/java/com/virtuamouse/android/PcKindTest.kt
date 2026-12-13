package com.virtuamouse.android

import android.content.Context
import android.view.ViewGroup
import android.widget.Button
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.virtuamouse.android.TestEnv.allViews
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.util.UUID

/** One phone, two PC programs: which kind a pairing is, which PC a mode talks to, what a new pairing replaces. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class PcKindTest {

    @Before
    fun setUp() = TestEnv.reset()

    private val svc = UUID.fromString("b2e7f0c4-3a91-4d58-8c16-5e9a7d2b4f03")

    private fun pc(name: String, lastConnected: Long = 5_000L, service: UUID? = null, revoked: Boolean = false) = PairedPc(
        pcId = UUID.randomUUID(),
        pcName = name,
        btAddress = "AA:BB:CC:DD:EE:FF",
        pcPublicKey = ByteArray(65) { if (it == 0) 4 else (it % 250).toByte() },
        pairedAt = 1_000L,
        lastConnected = lastConnected,
        revoked = revoked,
        serviceUuid = service,
    )

    private fun restart(): SecureStore {
        val field = SecureStore::class.java.getDeclaredField("instance")
        field.isAccessible = true
        field.set(null, null)
        return SecureStore.get(TestEnv.app()).also { it.phoneIdentity() }
    }

    // ---------------------------------------------------------------- kind of a pairing

    @Test
    fun noSvcOrTheStandardUuidIsVirtuaMouseAnyOtherSvcIsSpaceView() {
        assertEquals(PcKind.VIRTUAMOUSE, pc("a").kind)
        assertEquals(PcKind.VIRTUAMOUSE, pc("a", service = UUID.fromString(Protocol.SERVICE_UUID)).kind)
        assertEquals(PcKind.SPACEVIEW, pc("a", service = svc).kind)
        assertEquals(PcKind.SPACEVIEW, PcKind.of(Protocol.parsePairUri(
            Protocol.buildPairUri(UUID.randomUUID(), "PC", "00:11:22:33:44:55",
                Protocol.p256PublicBytes(Protocol.generateP256KeyPair().public), Protocol.randomBytes(16), 1_900_000_000L, svc)
        ).serviceUuid))
    }

    @Test
    fun pairingsMadeBeforeThisVersionKeepTheirKindAfterARestart() {
        val old = pc("VirtuaMouse PC") // no svc: made by 1.0.16 or earlier, or by VirtuaMouse for Windows
        val sv = pc("SpaceView PC", service = svc) // made by 1.0.17 from a SpaceView QR
        SecureStore.get(TestEnv.app()).apply { savePairing(old); savePairing(sv) }

        val after = restart()
        assertEquals(2, after.pairedPcs().size)
        assertEquals(PcKind.VIRTUAMOUSE, after.findPc(old.pcId)?.kind)
        assertEquals(PcKind.SPACEVIEW, after.findPc(sv.pcId)?.kind)
        assertEquals(old.pcId, PcSelection.forKind(after.pairedPcs(), PcKind.VIRTUAMOUSE)?.pcId)
        assertEquals(sv.pcId, PcSelection.forKind(after.pairedPcs(), PcKind.SPACEVIEW)?.pcId)
    }

    // ---------------------------------------------------------------- which PC a mode talks to

    @Test
    fun aModeGetsTheMostRecentPcOfItsOwnProgramOnly() {
        val vmOld = pc("VM old", 1_000L)
        val vmNew = pc("VM new", 3_000L)
        val sv = pc("SV", 9_000L, svc) // the most recent of all, but the wrong program for a mouse mode
        val all = listOf(vmOld, sv, vmNew)
        assertEquals("VM new", PcSelection.forKind(all, PcKind.VIRTUAMOUSE)?.pcName)
        assertEquals("SV", PcSelection.forKind(all, PcKind.SPACEVIEW)?.pcName)
    }

    @Test
    fun noPcOfTheProgramMeansNotPairedAndRevokedOrNeverConnectedDoNotCount() {
        assertNull(PcSelection.forKind(emptyList(), PcKind.SPACEVIEW))
        assertNull("a VirtuaMouse PC is not a SpaceView PC", PcSelection.forKind(listOf(pc("VM")), PcKind.SPACEVIEW))
        assertNull(PcSelection.forKind(listOf(pc("SV", service = svc, revoked = true)), PcKind.SPACEVIEW))
        assertNull(PcSelection.forKind(listOf(pc("SV", lastConnected = 0L, service = svc)), PcKind.SPACEVIEW))
    }

    @Test
    fun theMessageToPairFirstNamesTheRightProgram() {
        assertEquals("Abbina prima SpaceView: inquadra il QR nella finestra Telefono di SpaceView", PcKind.SPACEVIEW.pairFirstMessage())
        assertTrue(PcKind.VIRTUAMOUSE.pairFirstMessage().startsWith("Abbina prima VirtuaMouse"))
    }

    // ---------------------------------------------------------------- a new pairing replaces only its own kind

    @Test
    fun aNewPairingReplacesOnlyThePcOfTheSameProgram() {
        val store = SecureStore.get(TestEnv.app())
        val vm1 = pc("VM 1")
        val sv1 = pc("SV 1", service = svc)
        store.savePairing(vm1)
        store.savePairing(sv1)

        val vm2 = pc("VM 2", 6_000L)
        val replaced = store.savePairing(vm2, replaceSameKind = true)
        assertEquals(listOf("VM 1"), replaced.map { it.pcName })
        assertEquals(setOf("VM 2", "SV 1"), store.pairedPcs().map { it.pcName }.toSet())

        val sv2 = pc("SV 2", 7_000L, svc)
        assertEquals(listOf("SV 1"), store.savePairing(sv2, replaceSameKind = true).map { it.pcName })
        assertEquals(setOf("VM 2", "SV 2"), restart().pairedPcs().map { it.pcName }.toSet())
    }

    @Test
    fun anUpdateAfterAConnectionNeverDropsAnotherPcOfTheSameProgram() {
        val store = SecureStore.get(TestEnv.app())
        val a = pc("A", 1_000L)
        val b = pc("B", 2_000L)
        store.savePairing(a)
        store.savePairing(b)
        assertTrue(store.savePairing(a.copy(lastConnected = 9_000L)).isEmpty()) // what a reconnection does
        assertEquals(2, store.pairedPcs().size)
    }

    // ---------------------------------------------------------------- the main screen

    private fun button(root: ViewGroup, text: String) =
        allViews(root).filterIsInstance<Button>().first { it.text.toString() == text }

    @Test
    fun theSpaceViewButtonNeedsASpaceViewPcAndOtherwiseOpensThePairing() {
        SecureStore.get(TestEnv.app()).savePairing(pc("VM only")) // paired with VirtuaMouse, not with SpaceView
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val spaceView = button(activity.findViewById(android.R.id.content), "Minority report (SpaceView)")
                assertTrue(spaceView.isEnabled)
                spaceView.performClick()
                assertEquals(PcKind.SPACEVIEW.pairFirstMessage(), ShadowToast.getTextOfLatestToast())
                val started = shadowOf(activity).nextStartedActivity
                assertNotEquals(HeadTrackActivity::class.java.name, started?.component?.className)

                SecureStore.get(TestEnv.app()).savePairing(pc("SV", service = svc))
                spaceView.performClick()
                assertEquals(HeadTrackActivity::class.java.name, shadowOf(activity).nextStartedActivity.component?.className)
            }
        }
    }

    @Test
    fun theMouseModeNeedsAVirtuaMousePcAndOtherwiseOpensThePairing() {
        SecureStore.get(TestEnv.app()).savePairing(pc("SV only", service = svc))
        InputSettings(TestEnv.app()).mode = InputMode.MINORITY_REPORT
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val open = button(activity.findViewById(android.R.id.content), "Open Minority report")
                assertTrue(open.isEnabled)
                open.performClick()
                assertEquals(PcKind.VIRTUAMOUSE.pairFirstMessage(), ShadowToast.getTextOfLatestToast())
                assertNotEquals(HandGestureActivity::class.java.name, shadowOf(activity).nextStartedActivity?.component?.className)

                SecureStore.get(TestEnv.app()).savePairing(pc("VM"))
                open.performClick()
                assertEquals(HandGestureActivity::class.java.name, shadowOf(activity).nextStartedActivity.component?.className)
            }
        }
    }

    @Test
    fun theCameraMouseIsGoneFromTheSettingsAndFromTheStoredPreferences() {
        val prefs = TestEnv.app().getSharedPreferences(InputSettings.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString("mode", "CAMERA").putBoolean("migrated_r9", true)
            .putFloat("camera_sensitivity", 4f).putString("camera_lens", "BACK").putBoolean("camera_invert_x", true).apply()
        assertEquals(InputMode.TOUCHPAD, InputSettings(TestEnv.app()).mode)
        for (key in listOf("camera_sensitivity", "camera_lens", "camera_invert_x", "camera_invert_y", "camera_swap_axes", "camera_style")) {
            assertTrue("$key must be removed", !prefs.contains(key))
        }
        assertEquals(listOf("TOUCHPAD", "MOTION", "MINORITY_REPORT"), InputMode.entries.map { it.name })
    }
}
