package com.virtuamouse.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.UUID

/** Opening SpaceView with the link down: the phone tries the last PC by itself (no PC paired before = nothing is contacted). */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class EnsureConnectedTest {

    @Before
    fun setUp() {
        TestEnv.reset()
        // Robolectric starts with Bluetooth off
        org.robolectric.Shadows.shadowOf(android.bluetooth.BluetoothAdapter.getDefaultAdapter()).setState(android.bluetooth.BluetoothAdapter.STATE_ON)
    }

    @After
    fun tearDown() {
        ConnectionManager.get(TestEnv.app()).disconnect() // stops any retry still waiting
    }

    private fun pc(name: String, lastConnected: Long, revoked: Boolean = false, service: UUID? = null) = PairedPc(
        pcId = UUID.randomUUID(),
        pcName = name,
        btAddress = "AA:BB:CC:DD:EE:FF",
        pcPublicKey = ByteArray(65) { if (it == 0) 4 else (it % 250).toByte() },
        pairedAt = 1_000L,
        lastConnected = lastConnected,
        revoked = revoked,
        serviceUuid = service,
    )

    private fun log() = DiagLog.lastLines().joinToString("\n")

    @Test
    fun withoutAPcPairedBeforeNothingIsContacted() {
        val manager = ConnectionManager.get(TestEnv.app())
        manager.ensureConnected(PcKind.VIRTUAMOUSE)
        assertFalse(log(), log().contains("screen opened without a link"))
    }

    @Test
    fun aPcThatWasNeverConnectedOrWasRevokedIsNotContacted() {
        SecureStore.get(TestEnv.app()).savePairing(pc("Never connected", 0L))
        SecureStore.get(TestEnv.app()).savePairing(pc("Revoked", 5_000L, revoked = true))
        ConnectionManager.get(TestEnv.app()).ensureConnected(PcKind.VIRTUAMOUSE)
        assertFalse(log(), log().contains("screen opened without a link"))
    }

    @Test
    fun theMostRecentlyConnectedPcIsTriedWhenTheLinkIsDown() {
        SecureStore.get(TestEnv.app()).savePairing(pc("Old PC", 1_000L))
        SecureStore.get(TestEnv.app()).savePairing(pc("Office PC", 9_000L))
        val manager = ConnectionManager.get(TestEnv.app())
        manager.ensureConnected(PcKind.VIRTUAMOUSE)
        assertTrue(log(), log().contains("connecting to Office PC"))
    }

    private val svc = UUID.fromString("b2e7f0c4-3a91-4d58-8c16-5e9a7d2b4f03")

    @Test
    fun eachProgramConnectsToItsOwnPcAndSwitchingFollowsTheScreen() {
        SecureStore.get(TestEnv.app()).savePairing(pc("Office VirtuaMouse", 5_000L))
        SecureStore.get(TestEnv.app()).savePairing(pc("Desk SpaceView", 9_000L, service = svc)) // the most recent of the two
        val manager = ConnectionManager.get(TestEnv.app())

        manager.ensureConnected(PcKind.VIRTUAMOUSE)
        assertTrue(log(), log().contains("connecting to Office VirtuaMouse"))
        assertFalse(log(), log().contains("connecting to Desk SpaceView"))

        manager.ensureConnected(PcKind.SPACEVIEW) // the attempt in progress is for the other program: the phone changes target
        assertTrue(log(), log().contains("connecting to Desk SpaceView"))
    }

    @Test
    fun aProgramWithoutAPairedPcContactsNothingEvenWhenAnotherProgramIsPaired() {
        SecureStore.get(TestEnv.app()).savePairing(pc("Office VirtuaMouse", 5_000L))
        ConnectionManager.get(TestEnv.app()).ensureConnected(PcKind.SPACEVIEW)
        assertFalse(log(), log().contains("screen opened without a link"))
    }
}
