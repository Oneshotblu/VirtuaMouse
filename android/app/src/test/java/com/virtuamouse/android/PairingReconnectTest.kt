package com.virtuamouse.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.InvocationTargetException
import java.net.Socket

/**
 * After a pairing the PC accepted, a lost link must come back by itself (autoReconnect true); a pairing the PC refuses, or the
 * user's own Disconnect, must not. The handshake runs against the fake PC of the vector tests.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class PairingReconnectTest {

    @Before
    fun setUp() = TestEnv.reset()

    @After
    fun tearDown() {
        ConnectionManager.get(TestEnv.app()).disconnect()
    }

    private fun pcFor(server: FakePcServer) = PairedPc(server.pcId, server.pcName, "AA:BB:CC:DD:EE:FF", server.pcStaticPublic, 0L, 0L)

    private fun field(manager: ConnectionManager, name: String) =
        ConnectionManager::class.java.getDeclaredField(name).apply { isAccessible = true }

    /** Runs the phone's PAIR handshake against [server] the way connectPairing does (epoch 5, autoReconnect false). */
    private fun pair(manager: ConnectionManager, server: FakePcServer) {
        field(manager, "autoReconnect").set(manager, false)
        field(manager, "sessionEpoch").set(manager, 5)
        val method = ConnectionManager::class.java.getDeclaredMethod(
            "performHandshake", PairedPc::class.java, ByteArray::class.java, Int::class.javaPrimitiveType, ByteArray::class.java,
            Int::class.javaPrimitiveType, InputStream::class.java, OutputStream::class.java
        )
        method.isAccessible = true
        Socket("127.0.0.1", server.port).use { socket ->
            socket.soTimeout = 5000
            try {
                method.invoke(manager, pcFor(server), server.pcStaticPublic, Protocol.MODE_PAIR, server.pairingToken, 5, socket.getInputStream(), socket.getOutputStream())
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }
    }

    @Test
    fun anAcceptedPairingTurnsAutoReconnectOnAndTheUsersDisconnectTurnsItOff() {
        FakePcServer().use { server ->
            val manager = ConnectionManager.get(TestEnv.app())
            pair(manager, server)
            assertEquals(Protocol.MODE_PAIR, server.helloMode)
            assertTrue("a later drop reconnects by itself", field(manager, "autoReconnect").get(manager) as Boolean)

            manager.disconnect()
            assertFalse("the user's Disconnect stops the automatic reconnection", field(manager, "autoReconnect").get(manager) as Boolean)
            assertTrue(field(manager, "manualStop").get(manager) as Boolean)
        }
    }

    @Test
    fun aPairingThePcRefusesDoesNotTurnItOn() {
        FakePcServer(rejectWith = Protocol.REJECT_USER).use { server ->
            val manager = ConnectionManager.get(TestEnv.app())
            try {
                pair(manager, server)
                fail("the PC refused")
            } catch (e: Protocol.ProtocolException) {
                assertEquals(Protocol.rejectReasonText(Protocol.REJECT_USER), e.message)
            }
            assertFalse(field(manager, "autoReconnect").get(manager) as Boolean)
        }
    }

    @Test
    fun connectPairingStartsWithAutoReconnectOffAndCarriesTheUsbPort() {
        val manager = ConnectionManager.get(TestEnv.app())
        org.robolectric.Shadows.shadowOf(android.bluetooth.BluetoothAdapter.getDefaultAdapter()).setState(android.bluetooth.BluetoothAdapter.STATE_ON)
        val offer = Protocol.PairingOffer(
            pcId = java.util.UUID.randomUUID(), pcName = "Desk", btAddress = "AA:BB:CC:DD:EE:FF",
            pcPublicKey = ByteArray(65).also { it[0] = 4 }, token = ByteArray(16), expiresAt = Long.MAX_VALUE,
            serviceUuid = java.util.UUID.fromString("b2e7f0c4-3a91-4d58-8c16-5e9a7d2b4f03"), usbPort = 47822,
        )
        field(manager, "autoReconnect").set(manager, true)
        manager.connectPairing(offer)
        assertFalse("not before the PC accepted", field(manager, "autoReconnect").get(manager) as Boolean)
        val last = field(manager, "lastPc").get(manager) as PairedPc
        assertEquals(47822, last.usbPort)
        assertEquals(PcKind.SPACEVIEW, last.kind)
    }
}
