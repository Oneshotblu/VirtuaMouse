package com.virtuamouse.android

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Rebuilds every protocol value from the private scalars and compares with the
 * Rust-generated vectors. The vector file is optional until TASK 1 supplies it.
 */
class ProtocolVectorsTest {

    @Test
    fun rebuildsEveryVector() {
        val stream = javaClass.classLoader?.getResourceAsStream("protocol_vectors.json")
        assumeTrue("protocol_vectors.json not supplied yet", stream != null)
        val json = stream!!.bufferedReader().use { JSONObject(it.readText()) }

        val phoneStaticScalar = Protocol.unhex(json.getString("phone_static_priv"))
        val phoneEphScalar = Protocol.unhex(json.getString("phone_eph_priv"))
        val pcStaticScalar = Protocol.unhex(json.getString("pc_static_priv"))
        val pcEphScalar = Protocol.unhex(json.getString("pc_eph_priv"))

        val phoneStatic = Protocol.p256PrivateKey(phoneStaticScalar)
        val phoneEph = Protocol.p256PrivateKey(phoneEphScalar)
        val pcStatic = Protocol.p256PrivateKey(pcStaticScalar)
        val pcEph = Protocol.p256PrivateKey(pcEphScalar)

        val phoneStaticPub = Protocol.p256PublicFromScalar(phoneStaticScalar)
        val phoneEphPub = Protocol.p256PublicFromScalar(phoneEphScalar)
        val pcStaticPub = Protocol.p256PublicFromScalar(pcStaticScalar)
        val pcEphPub = Protocol.p256PublicFromScalar(pcEphScalar)

        val phoneId = java.util.UUID.fromString(json.getString("phone_id"))
        val pcId = java.util.UUID.fromString(json.getString("pc_id"))
        val noncePh = Protocol.unhex(json.getString("nonce_ph"))
        val noncePc = Protocol.unhex(json.getString("nonce_pc"))
        val token = Protocol.unhex(json.getString("token"))
        val phoneName = json.getString("phone_name")
        val pcName = json.getString("pc_name")

        val hello = Protocol.buildHello(
            Protocol.MODE_PAIR, pcId, phoneId, phoneEphPub, phoneStaticPub, noncePh, phoneName
        )
        assertArrayEquals("hello_pair", Protocol.unhex(json.getString("hello_pair")), hello)

        val challenge = Protocol.buildChallenge(pcId, pcEphPub, noncePc)
        assertArrayEquals("challenge", Protocol.unhex(json.getString("challenge")), challenge)

        assertArrayEquals("th", Protocol.unhex(json.getString("th")), Protocol.sha256(hello, challenge))

        val phoneKeys = Protocol.deriveKeys(
            hello, challenge, phoneEph, phoneStatic, pcEphPub, pcStaticPub, token
        )
        assertArrayEquals("k_p2c", Protocol.unhex(json.getString("k_p2c")), phoneKeys.kP2c)
        assertArrayEquals("k_c2p", Protocol.unhex(json.getString("k_c2p")), phoneKeys.kC2p)
        assertArrayEquals("ck_phone", Protocol.unhex(json.getString("ck_phone")), phoneKeys.ckPhone)
        assertArrayEquals("ck_pc", Protocol.unhex(json.getString("ck_pc")), phoneKeys.ckPc)

        val auth = byteArrayOf(Protocol.TYPE_AUTH.toByte()) + phoneKeys.authTag()
        assertArrayEquals("auth", Protocol.unhex(json.getString("auth")), auth)

        val accept = byteArrayOf(Protocol.TYPE_ACCEPT.toByte()) +
            phoneKeys.acceptTag() +
            byteArrayOf(pcName.toByteArray(Charsets.UTF_8).size.toByte()) +
            pcName.toByteArray(Charsets.UTF_8)
        assertArrayEquals("accept", Protocol.unhex(json.getString("accept")), accept)
        assertTrue(Protocol.constantTimeEquals(Protocol.parseAccept(accept).tag, phoneKeys.acceptTag()))

        assertEquals("sas", json.getString("sas"), phoneKeys.sasString())

        assertDataVectors(json, "data_p2c", phoneKeys.kP2c, manageCounter = false)
        assertDataVectors(json, "data_c2p", phoneKeys.kC2p, manageCounter = true)

        val helloReconnect = Protocol.buildHello(
            Protocol.MODE_RECONNECT, pcId, phoneId, phoneEphPub, phoneStaticPub, noncePh, phoneName
        )
        assertArrayEquals(
            "hello_reconnect",
            Protocol.unhex(json.getString("hello_reconnect")),
            helloReconnect
        )
        assertArrayEquals(
            "th_reconnect",
            Protocol.unhex(json.getString("th_reconnect")),
            Protocol.sha256(helloReconnect, challenge)
        )
        val reconnectKeys = Protocol.deriveKeys(
            helloReconnect, challenge, phoneEph, phoneStatic, pcEphPub, pcStaticPub, null
        )
        val authReconnect = byteArrayOf(Protocol.TYPE_AUTH.toByte()) + reconnectKeys.authTag()
        assertArrayEquals(
            "auth_reconnect",
            Protocol.unhex(json.getString("auth_reconnect")),
            authReconnect
        )
    }

    /** v1.1 vectors: the KEEPALIVE frame. (The Wi-Fi attach handshake vectors stay in the shared file: the phone no longer uses them.) */
    @Test
    fun rebuildsV11VectorsWhenPresent() {
        val stream = javaClass.classLoader?.getResourceAsStream("protocol_vectors.json")
        assumeTrue("protocol_vectors.json not supplied yet", stream != null)
        val json = stream!!.bufferedReader().use { JSONObject(it.readText()) }
        assumeTrue("no v1.1 vectors in protocol_vectors.json yet", json.has("data_p2c_v11"))

        val phoneStaticScalar = Protocol.unhex(json.getString("phone_static_priv"))
        val phoneEphScalar = Protocol.unhex(json.getString("phone_eph_priv"))
        val pcStaticScalar = Protocol.unhex(json.getString("pc_static_priv"))
        val pcEphScalar = Protocol.unhex(json.getString("pc_eph_priv"))
        val phoneStatic = Protocol.p256PrivateKey(phoneStaticScalar)
        val phoneEph = Protocol.p256PrivateKey(phoneEphScalar)
        val pcStaticPub = Protocol.p256PublicFromScalar(pcStaticScalar)
        val pcEphPub = Protocol.p256PublicFromScalar(pcEphScalar)
        val pcId = java.util.UUID.fromString(json.getString("pc_id"))
        val noncePc = Protocol.unhex(json.getString("nonce_pc"))
        val challenge = Protocol.buildChallenge(pcId, pcEphPub, noncePc)

        val helloPair = Protocol.unhex(json.getString("hello_pair"))
        val pairKeys = Protocol.deriveKeys(
            helloPair, challenge, phoneEph, phoneStatic, pcEphPub, pcStaticPub,
            Protocol.unhex(json.getString("token"))
        )
        val array = json.getJSONArray("data_p2c_v11")
        for (i in 0 until array.length()) {
            val entry = array.getJSONObject(i)
            val counter = entry.getLong("counter")
            val plain = Protocol.unhex(entry.getString("plain"))
            val frame = Protocol.unhex(entry.getString("frame"))
            assertTrue(
                "data_p2c_v11[$i] frame matches the session key",
                Protocol.encryptData(pairKeys.kP2c, counter, plain).contentEquals(frame)
            )
            if ((plain[0].toInt() and 0xFF) == Protocol.OP_KEEPALIVE) assertArrayEquals("KEEPALIVE", Protocol.keepalive(), plain)
        }
    }

    @Test
    fun dataMessagesMatchTheProtocolLayout() {
        assertArrayEquals(
            "MOVE(+5,-3)",
            byteArrayOf(0x20, 0x00, 0x05, 0xFF.toByte(), 0xFD.toByte()),
            Protocol.move(5, -3)
        )
        assertArrayEquals(
            "BUTTON(left, down)",
            byteArrayOf(0x21, 0x00, 0x01),
            Protocol.button(Protocol.BUTTON_LEFT, true)
        )
        assertArrayEquals("WINDOW_ACTION(minimize)", byteArrayOf(0x60, 0x01), Protocol.windowAction(Protocol.WINDOW_MINIMIZE))
        assertArrayEquals(
            "PONG layout",
            byteArrayOf(0x31, 0x00, 0x00, 0x00, 0x00, 0x49, 0x96.toByte(), 0x02, 0xD2.toByte()),
            Protocol.pong(1234567890L)
        )
    }

    /** Same bytes as `head_pose_codec` in vendor/vm-core (Rust): the two sides must agree to the last bit. */
    @Test
    fun headPoseMatchesTheSharedVector() {
        val plain = Protocol.headPose(100.5f, -20.25f, 600.0f, 0.75f, -0.125f, 123_456L)
        assertEquals("7042c90000c1a20000441600003f400000be0000000001e240", plain.joinToString("") { "%02x".format(it) })
        assertEquals(Protocol.HEAD_POSE_SIZE, plain.size)
        assertEquals(0x70, plain[0].toInt() and 0xFF)
        // t_ms keeps only its low 32 bits (the phone clock wraps).
        assertArrayEquals(
            plain.copyOfRange(21, 25),
            Protocol.headPose(0f, 0f, 0f, 0f, 0f, (1L shl 32) + 123_456L).copyOfRange(21, 25)
        )
    }

    private fun sampleHand(side: Int, score: Float): Protocol.HandWire {
        // Landmark i = (0.1 + 0.01 i, 0.9 - 0.005 i, (i - 10) * 0.0007): the quantised values are 1000 + 100 i, 9000 - 50 i, (i - 10) * 7.
        val xyz = FloatArray(63)
        for (i in 0 until 21) {
            xyz[i * 3] = (1000 + 100 * i) / 10_000f
            xyz[i * 3 + 1] = (9000 - 50 * i) / 10_000f
            xyz[i * 3 + 2] = (i - 10) * 7 / 10_000f
        }
        return Protocol.HandWire(side, score, xyz)
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    /** Same bytes as `hand_frame_codec` in vendor/vm-core (Rust): the two sides must agree to the last bit. */
    @Test
    fun handFrameMatchesTheSharedVector() {
        val vector = "710001e2400101251c03e82328ffba044c22f6ffc104b022c4ffc805142292ffcf05782260ffd605dc222effdd064021fcffe406a421caffeb07082198fff2076c2166fff907d021340000083421020007089820d0000e08fc209e00150960206c001c09c4203a00230a282008002a0a8c1fd600310af01fa400380b541f72003f0bb81f400046"
        val plain = Protocol.handFrame(123_456L, listOf(sampleHand(1, 0.95f)))
        assertEquals(vector, hex(plain))
        assertEquals(0x71, plain[0].toInt() and 0xFF)
        val back = Protocol.decodeHandFrame(Protocol.unhex(vector))
        assertEquals(123_456L, back.tMs)
        assertEquals(1, back.hands.size)
        assertEquals(1, back.hands[0].side)
        assertEquals(0.95f, back.hands[0].score, 1e-6f)
        assertEquals(0.1f, back.hands[0].xyz[0], 1e-6f)
        assertEquals(0.8f, back.hands[0].xyz[61], 1e-6f)
        assertEquals(-0.007f, back.hands[0].xyz[2], 1e-6f)

        // no hand: 6 bytes, the same as the Rust side
        assertEquals("710001e24000", hex(Protocol.handFrame(123_456L, emptyList())))
        assertEquals(0, Protocol.decodeHandFrame(Protocol.handFrame(5L, emptyList())).hands.size)
        // t_ms keeps only its low 32 bits (the phone clock wraps)
        assertEquals(123_456L, Protocol.decodeHandFrame(Protocol.handFrame((1L shl 32) + 123_456L, emptyList())).tMs)
    }

    @Test
    fun handFrameWithTwoHandsFitsTheFrameLimitAndClampsOddValues() {
        val two = Protocol.handFrame(1L, listOf(sampleHand(1, 0.9f), sampleHand(2, 0.8f), sampleHand(0, 0.7f)))
        assertEquals("at most two hands", 6 + 2 * 129, two.size)
        assertTrue("plaintext + the DATA header and tag stay below the frame limit", two.size + 40 < Protocol.MAX_FRAME)
        val back = Protocol.decodeHandFrame(two)
        assertEquals(listOf(1, 2), back.hands.map { it.side })

        val wild = FloatArray(63) { 100f } // far outside the i16 range
        wild[1] = Float.NaN
        wild[2] = -100f
        val clamped = Protocol.decodeHandFrame(Protocol.handFrame(0L, listOf(Protocol.HandWire(Protocol.handSide("Right"), 7f, wild)))).hands[0]
        assertEquals(2, clamped.side)
        assertEquals(1f, clamped.score, 1e-6f)
        assertEquals(32767 / 10_000f, clamped.xyz[0], 1e-6f)
        assertEquals(0f, clamped.xyz[1], 1e-6f)
        assertEquals(-32768 / 10_000f, clamped.xyz[2], 1e-6f)
        assertEquals(0, Protocol.handSide(null))
        assertEquals(1, Protocol.handSide("Left"))
    }

    @Test
    fun malformedHandFramesAreRejected() {
        val good = Protocol.handFrame(1L, listOf(sampleHand(1, 0.9f)))
        for (bad in listOf(good.copyOf(good.size - 1), good + byteArrayOf(0), byteArrayOf(0x71, 0, 0, 0), good.copyOf().also { it[5] = 3 }, good.copyOf().also { it[6] = 9 })) {
            try {
                Protocol.decodeHandFrame(bad)
                throw AssertionError("accepted a malformed HAND_FRAME of ${bad.size} bytes")
            } catch (expected: Protocol.ProtocolException) {
            }
        }
    }

    private fun assertDataVectors(json: JSONObject, key: String, aesKey: ByteArray, manageCounter: Boolean) {
        val array = json.getJSONArray(key)
        for (i in 0 until array.length()) {
            val entry = array.getJSONObject(i)
            val counter = entry.getLong("counter")
            val plain = Protocol.unhex(entry.getString("plain"))
            val frame = Protocol.unhex(entry.getString("frame"))
            assertArrayEquals("$key[$i] plaintext", expectedPlain(key, i), plain)
            assertArrayEquals("$key[$i] frame", frame, Protocol.encryptData(aesKey, counter, plain))
            assertArrayEquals(
                "$key[$i] decrypt",
                plain,
                Protocol.decryptData(aesKey, counter, frame)
            )
            if (manageCounter) {
                // counter continuity is covered by the SecureSession tests
            }
        }
    }

    private fun expectedPlain(list: String, index: Int): ByteArray = when {
        list == "data_p2c" && index == 0 -> Protocol.move(5, -3)
        list == "data_p2c" && index == 1 -> Protocol.button(Protocol.BUTTON_LEFT, true)
        list == "data_c2p" && index == 0 -> Protocol.pong(1234567890L)
        else -> throw AssertionError("unexpected vector entry $list[$index]")
    }
}
