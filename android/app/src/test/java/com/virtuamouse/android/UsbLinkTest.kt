package com.virtuamouse.android

import android.bluetooth.BluetoothAdapter
import android.provider.Settings
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID

/**
 * The USB link of SpaceView, on the JVM: a fake PC (the PC identity of protocol_vectors.json) listens on 127.0.0.1 like SpaceView
 * behind `adb reverse`, and the phone must reach it with the same handshake as over Bluetooth, fall back to Bluetooth when the
 * cable is not there, and leave the VirtuaMouse programs alone.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class UsbLinkTest {

    private val spaceViewService = UUID.fromString("b2e7f0c4-3a91-4d58-8c16-5e9a7d2b4f03")

    @Before
    fun setUp() {
        TestEnv.reset()
        shadowOf(BluetoothAdapter.getDefaultAdapter()).setState(BluetoothAdapter.STATE_ON)
    }

    @After
    fun tearDown() {
        ConnectionManager.get(TestEnv.app()).disconnect() // stops any retry still waiting
    }

    private fun pcFor(server: FakePcServer, spaceView: Boolean = true, port: Int = server.port) = PairedPc(
        pcId = server.pcId,
        pcName = server.pcName,
        btAddress = "AA:BB:CC:DD:EE:FF",
        pcPublicKey = server.pcStaticPublic,
        pairedAt = 1_000L,
        lastConnected = 2_000L,
        serviceUuid = if (spaceView) spaceViewService else null,
        usbPort = port,
    )

    private fun waitUntil(timeoutMs: Long = 6000, condition: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (condition()) return true
            Thread.sleep(20)
        }
        return condition()
    }

    private fun log() = DiagLog.lastLines().joinToString("\n")

    private fun setField(target: Any, name: String, value: Any?) {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        field.set(target, value)
    }

    private fun closedPort(): Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

    // ------------------------------------------------------------------ the session over the cable

    @Test
    fun aSpaceViewPcIsReachedOverUsbWithTheBluetoothHandshake() {
        FakePcServer().use { server ->
            val pc = pcFor(server)
            SecureStore.get(TestEnv.app()).savePairing(pc)
            val manager = ConnectionManager.get(TestEnv.app())

            manager.connect(pc)

            assertTrue(log(), waitUntil { manager.currentState() is ConnectionState.Connected })
            val state = manager.currentState() as ConnectionState.Connected
            assertEquals(Protocol.LINK_USB, state.link)
            assertEquals("USB", linkName(state.link))
            assertEquals("USB · tap to open", ConnectionNotification.detail(state))
            assertEquals(Protocol.LINK_USB, manager.activeLink())
            assertEquals(Protocol.MODE_RECONNECT, server.helloMode)
            assertEquals(PcKind.SPACEVIEW, manager.linkedKind())
            assertTrue("the PC accepted the handshake", server.accepted)

            // Head pose and hands travel over the cable, encrypted like on Bluetooth, and the PC's answers are read.
            assertTrue(manager.sendHeadPose(10f, 20f, 600f, 0.9f, 0f, 5L))
            assertTrue(server.waitFor { server.received.any { (it[0].toInt() and 0xFF) == Protocol.OP_HEAD_POSE } })
            assertTrue("a fresh session starts with every button up", server.received.any { (it[0].toInt() and 0xFF) == Protocol.OP_RELEASE_ALL })
            assertTrue("the heartbeat PINGs over the cable", server.waitFor { server.received.any { (it[0].toInt() and 0xFF) == Protocol.OP_PING } })
            assertTrue("and the PONG gives the round trip", waitUntil { (manager.currentState() as? ConnectionState.Connected)?.rttMs != null })

            // The PC's list reaches the Quick launch cache over the same link.
            val slots = List(Protocol.QL_SLOTS) {
                if (it == 0) Protocol.QlSlot(Protocol.QL_KIND_PROGRAM, "Notepad", 0) else Protocol.QlSlot(Protocol.QL_KIND_EMPTY, "", 0)
            }
            server.send(Protocol.qlConfig(4, slots))
            assertTrue(waitUntil { manager.quickConfig()?.slots?.get(0)?.label == "Notepad" })
            assertTrue(manager.sendQuickLaunch(0))
            assertTrue(server.waitFor { server.received.any { it.contentEquals(Protocol.qlLaunch(0, 4)) } })
        }
    }

    @Test
    fun theUsbPortOfThePcIsUsedAndTheSessionGoesBackToBluetoothWhenTheCableGoes() {
        val server = FakePcServer()
        val pc = pcFor(server)
        SecureStore.get(TestEnv.app()).savePairing(pc)
        val manager = ConnectionManager.get(TestEnv.app())
        manager.connect(pc)
        assertTrue(log(), waitUntil { (manager.currentState() as? ConnectionState.Connected)?.link == Protocol.LINK_USB })

        server.close() // the cable is pulled: the socket dies and nothing listens any more

        assertTrue(log(), waitUntil { log().contains("no USB link") })
        assertTrue("the next attempt is Bluetooth", waitUntil { log().contains("looking up Bluetooth service") })
        assertFalse(manager.currentState() is ConnectionState.Connected && (manager.currentState() as ConnectionState.Connected).link == Protocol.LINK_USB)
    }

    @Test
    fun withoutTheCableTheSessionGoesStraightToBluetooth() {
        val server = FakePcServer()
        val port = server.port
        server.close()
        val pc = pcFor(server, port = port)
        SecureStore.get(TestEnv.app()).savePairing(pc)

        ConnectionManager.get(TestEnv.app()).connect(pc)

        assertTrue(log(), waitUntil { log().contains("looking up Bluetooth service") })
        assertTrue(log(), log().contains("no USB link on $port"))
    }

    @Test
    fun aPcThatRefusesOverUsbIsNotTriedAgainForAWhileAndBluetoothFollows() {
        FakePcServer(rejectWith = Protocol.REJECT_UNKNOWN_PHONE).use { server ->
            val pc = pcFor(server)
            SecureStore.get(TestEnv.app()).savePairing(pc)
            val manager = ConnectionManager.get(TestEnv.app())

            manager.connect(pc)

            assertTrue(log(), waitUntil { log().contains("looking up Bluetooth service") })
            assertTrue(log(), log().contains("handshake over USB failed"))
            assertEquals(Protocol.MODE_RECONNECT, server.helloMode)
            val backoff = ConnectionManager::class.java.getDeclaredField("usbBackoffUntil").apply { isAccessible = true }
            assertTrue("USB is left alone for a while", (backoff.get(manager) as Long) > System.currentTimeMillis())
        }
    }

    @Test
    fun aVirtuaMousePcNeverUsesUsb() {
        FakePcServer().use { server ->
            val pc = pcFor(server, spaceView = false)
            SecureStore.get(TestEnv.app()).savePairing(pc)

            ConnectionManager.get(TestEnv.app()).connect(pc)

            assertTrue(log(), waitUntil { log().contains("looking up Bluetooth service") })
            assertEquals("nobody connected to the port", -1, server.helloMode)
            assertFalse(log(), log().contains("USB"))
            assertFalse(UsbLink.wanted(PcKind.VIRTUAMOUSE))
            assertTrue(UsbLink.wanted(PcKind.SPACEVIEW))
        }
    }

    // ------------------------------------------------- from Bluetooth to the cable, and what to tell the user

    @Test
    fun aBluetoothSessionMovesToUsbWhenTheCableAnswers() {
        FakePcServer().use { server ->
            val pc = pcFor(server)
            SecureStore.get(TestEnv.app()).savePairing(pc)
            val manager = ConnectionManager.get(TestEnv.app())
            // As if a Bluetooth session of epoch 7 were running.
            setField(manager, "sessionEpoch", 7)
            setField(manager, "active", true)
            setField(manager, "currentPc", pc)
            setField(manager, "lastPc", pc)
            setField(manager, "autoReconnect", true)

            val tick = ConnectionManager::class.java.getDeclaredMethod("usbWatchTick", Int::class.javaPrimitiveType, PairedPc::class.java)
            tick.isAccessible = true
            tick.invoke(manager, 7, pc)

            assertTrue(log(), waitUntil { (manager.currentState() as? ConnectionState.Connected)?.link == Protocol.LINK_USB })
            assertTrue(log(), log().contains("moving the session from Bluetooth to USB"))
            assertTrue(server.accepted)
        }
    }

    @Test
    fun withoutTheCableTheWatcherOnlyLeavesTheHelpLine() {
        val server = FakePcServer()
        val pc = pcFor(server, port = server.port)
        server.close()
        val manager = ConnectionManager.get(TestEnv.app())
        Settings.Global.putInt(TestEnv.app().contentResolver, Settings.Global.ADB_ENABLED, 0)
        setField(manager, "sessionEpoch", 3)
        setField(manager, "active", true)
        setField(manager, "currentPc", pc)
        setField(manager, "lastPc", pc)

        val tick = ConnectionManager::class.java.getDeclaredMethod("usbWatchTick", Int::class.javaPrimitiveType, PairedPc::class.java)
        tick.isAccessible = true
        tick.invoke(manager, 3, pc)

        val state = manager.currentState() as ConnectionState.Connected
        assertEquals(Protocol.LINK_BLUETOOTH, state.link)
        assertEquals(UsbLink.helpLine(false, false), state.note)
        assertTrue(state.note!!.contains("USB debugging"))
    }

    @Test
    fun theWifiDirectMessagesOfAnOldPcAreSkipped() {
        val manager = ConnectionManager.get(TestEnv.app())
        val pc = PairedPc(UUID.randomUUID(), "PC", "AA:BB:CC:DD:EE:FF", ByteArray(65), 0L, 0L)
        val handle = ConnectionManager::class.java.getDeclaredMethod("handleMessage", ByteArray::class.java, PairedPc::class.java)
        handle.isAccessible = true
        // LINK_MODE, LINK_ACTIVE, WIFI_UNAVAILABLE and a WIFI_OFFER: nothing is parsed, answered or ended.
        val old = listOf(byteArrayOf(0x43, 1), byteArrayOf(0x42, 1), byteArrayOf(0x41, 2, 65, 66), byteArrayOf(0x40, 1, 65, 1, 66, 1, 2, 3, 4, 0x1F, 0x90.toByte()))
        for (message in old) assertNull(handle.invoke(manager, message, pc))
        assertTrue("still idle, no Wi-Fi attempt", manager.currentState() is ConnectionState.Idle)
    }

    @Test
    fun theHelpLineSaysWhatIsMissing() {
        assertTrue(UsbLink.helpLine(false, true)!!.contains("USB debugging"))
        assertTrue(UsbLink.helpLine(false, false)!!.contains("USB debugging"))
        assertTrue("debugging is on and the cable is in: the prompt on the phone", UsbLink.helpLine(true, true)!!.contains("prompt"))
        assertNull("debugging on, no cable: nothing to say", UsbLink.helpLine(true, false))
        assertNull("the phone does not say", UsbLink.helpLine(null, false))
    }

    // ----------------------------------------------------------------------------- the probe and the port

    @Test
    fun theProbeSeesAPcThatKeepsTheConnectionOpenAndNothingElse() {
        ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { quiet ->
            val accepted = ArrayList<java.net.Socket>()
            val acceptor = Thread {
                try {
                    while (true) accepted.add(quiet.accept())
                } catch (ignored: Exception) {
                }
            }.apply { isDaemon = true; start() }
            assertTrue("PC waiting for the HELLO", UsbLink.probe(quiet.localPort))
            quiet.close()
            acceptor.join(1000)
            accepted.forEach { it.close() }
        }
        assertFalse("nothing listens", UsbLink.probe(closedPort()))

        // adb reverse is set but SpaceView is not running: the connection opens and is closed at once.
        ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { closing ->
            val acceptor = Thread {
                try {
                    while (true) closing.accept().close()
                } catch (ignored: Exception) {
                }
            }.apply { isDaemon = true; start() }
            assertFalse(UsbLink.probe(closing.localPort))
            closing.close()
            acceptor.join(1000)
        }
    }

    @Test
    fun thePortComesFromTheQrOrIsTheStandardOne() {
        val pc = PairedPc(UUID.randomUUID(), "PC", "AA:BB:CC:DD:EE:FF", ByteArray(65), 0L, 0L)
        assertEquals(47800, UsbLink.port(pc))
        assertEquals(47811, UsbLink.port(pc.copy(usbPort = 47811)))
        assertEquals(47800, UsbLink.port(pc.copy(usbPort = 70000)))

        val base = Protocol.buildPairUri(UUID.randomUUID(), "Desk", "AA:BB:CC:DD:EE:FF", ByteArray(65).also { it[0] = 4 }, ByteArray(16), 99L, spaceViewService)
        assertEquals("no usb in the QR", 0, Protocol.parsePairUri(base).usbPort)
        assertEquals(47855, Protocol.parsePairUri(base.replace("&exp=", "&usb=47855&exp=")).usbPort)
        assertEquals("an invalid port is ignored", 0, Protocol.parsePairUri(base.replace("&exp=", "&usb=banana&exp=")).usbPort)
        assertEquals(0, Protocol.parsePairUri(base.replace("&exp=", "&usb=0&exp=")).usbPort)
        val built = Protocol.buildPairUri(UUID.randomUUID(), "Desk", "AA:BB:CC:DD:EE:FF", ByteArray(65).also { it[0] = 4 }, ByteArray(16), 99L, spaceViewService, usbPort = 47866)
        assertEquals(47866, Protocol.parsePairUri(built).usbPort)
    }
}
