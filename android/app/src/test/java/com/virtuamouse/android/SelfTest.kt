package com.virtuamouse.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/**
 * The phone side talks to a minimal Kotlin PC side: a full PAIR handshake,
 * ACCEPT verification and one DATA frame in each direction.
 */
class SelfTest {

    private class MiniPc(
        val pcId: UUID,
        val name: String,
        private val staticKey: java.security.KeyPair,
        private val ephemeralKey: java.security.KeyPair,
        val noncePc: ByteArray,
        private val token: ByteArray
    ) {
        lateinit var keys: Protocol.SessionKeys

        fun challenge(): ByteArray =
            Protocol.buildChallenge(
                pcId,
                Protocol.p256PublicBytes(ephemeralKey.public),
                noncePc
            )

        fun derive(
            hello: ByteArray,
            challenge: ByteArray,
            phoneEphPublic: ByteArray,
            phoneStaticPublic: ByteArray,
            mode: Int
        ): Protocol.SessionKeys {
            val dhEe = Protocol.ecdh(ephemeralKey.private, Protocol.p256PublicKey(phoneEphPublic))
            val dhEs = Protocol.ecdh(staticKey.private, Protocol.p256PublicKey(phoneEphPublic))
            val dhSe = Protocol.ecdh(ephemeralKey.private, Protocol.p256PublicKey(phoneStaticPublic))
            keys = Protocol.deriveKeysFromDh(
                hello,
                challenge,
                dhEe,
                dhEs,
                dhSe,
                if (mode == Protocol.MODE_PAIR) token else null
            )
            return keys
        }

        fun verifyAuth(auth: ByteArray): Boolean {
            if (auth.size != 33 || auth[0].toInt() != Protocol.TYPE_AUTH) return false
            return Protocol.constantTimeEquals(auth.copyOfRange(1, 33), keys.authTag())
        }

        fun accept(): ByteArray {
            val nameBytes = name.toByteArray(Charsets.UTF_8)
            return byteArrayOf(Protocol.TYPE_ACCEPT.toByte()) +
                keys.acceptTag() +
                byteArrayOf(nameBytes.size.toByte()) +
                nameBytes
        }
    }

    @Test
    fun pairHandshakeAndDataFrames() {
        val phoneStatic = Protocol.generateP256KeyPair()
        val phoneEphemeral = Protocol.generateP256KeyPair()
        val pcStatic = Protocol.generateP256KeyPair()
        val pcEphemeral = Protocol.generateP256KeyPair()

        val phoneId = Protocol.newUuid()
        val pcId = Protocol.newUuid()
        val noncePh = Protocol.randomBytes(16)
        val noncePc = Protocol.randomBytes(16)
        val token = Protocol.randomBytes(16)

        val phoneStaticPub = Protocol.p256PublicBytes(phoneStatic.public)
        val phoneEphPub = Protocol.p256PublicBytes(phoneEphemeral.public)
        val hello = Protocol.buildHello(
            Protocol.MODE_PAIR,
            pcId,
            phoneId,
            phoneEphPub,
            phoneStaticPub,
            noncePh,
            "Test Phone"
        )
        val miniPc = MiniPc(pcId, "Test PC", pcStatic, pcEphemeral, noncePc, token)
        val challenge = miniPc.challenge()

        val phoneKeys = Protocol.deriveKeys(
            hello,
            challenge,
            phoneEphemeral.private,
            phoneStatic.private,
            Protocol.p256PublicBytes(pcEphemeral.public),
            Protocol.p256PublicBytes(pcStatic.public),
            token
        )
        val pcKeys = miniPc.derive(hello, challenge, phoneEphPub, phoneStaticPub, Protocol.MODE_PAIR)

        assertArrayEquals(phoneKeys.th, pcKeys.th)
        assertArrayEquals(phoneKeys.kP2c, pcKeys.kP2c)
        assertArrayEquals(phoneKeys.kC2p, pcKeys.kC2p)
        assertArrayEquals(phoneKeys.ckPhone, pcKeys.ckPhone)
        assertArrayEquals(phoneKeys.ckPc, pcKeys.ckPc)

        val auth = byteArrayOf(Protocol.TYPE_AUTH.toByte()) + phoneKeys.authTag()
        assertTrue(miniPc.verifyAuth(auth))

        val accept = miniPc.accept()
        val parsed = Protocol.parseAccept(accept)
        assertEquals("Test PC", parsed.pcName)
        assertTrue(Protocol.constantTimeEquals(parsed.tag, phoneKeys.acceptTag()))
        assertEquals(phoneKeys.sasString(), pcKeys.sasString())
        assertEquals(6, phoneKeys.sasString().length)

        // Phone -> PC: MOVE(+5,-3), encrypted with k_p2c.
        val phoneSession = Protocol.SecureSession(phoneKeys.kP2c, phoneKeys.kC2p)
        val moveFrame = phoneSession.encrypt(Protocol.move(5, -3))
        assertArrayEquals(Protocol.move(5, -3), Protocol.decryptData(pcKeys.kP2c, 0, moveFrame))

        // PC -> PHONE: PONG(t), encrypted with k_c2p.
        val pongFrame = Protocol.encryptData(pcKeys.kC2p, 0, Protocol.pong(1234567890L))
        val decryptedPong = phoneSession.decrypt(pongFrame)
        assertEquals(1234567890L, Protocol.decodePong(decryptedPong))

        // Counters must be exact.
        assertThrows(Protocol.ProtocolException::class.java) {
            Protocol.decryptData(pcKeys.kP2c, 1, moveFrame)
        }
        assertNotNull(Protocol.rejectReasonText(Protocol.REJECT_BUSY))
    }

    @Test
    fun scalarMultiplierMatchesJca() {
        repeat(3) {
            val keyPair = Protocol.generateP256KeyPair()
            val scalar = Protocol.p256PrivateScalar(keyPair.private)
            assertEquals(32, scalar.size)
            assertArrayEquals(
                Protocol.p256PublicBytes(keyPair.public),
                Protocol.p256PublicFromScalar(scalar)
            )
            val other = Protocol.generateP256KeyPair()
            assertArrayEquals(
                Protocol.ecdh(keyPair.private, other.public),
                Protocol.ecdh(other.private, keyPair.public)
            )
        }
    }

    @Test
    fun connectionRejectsAreParsed() {
        assertEquals(Protocol.REJECT_BUSY, Protocol.parseReject(byteArrayOf(0x05, 0x04)))
        assertEquals(4, Protocol.parseReject(byteArrayOf(0x05, 0x04)))
        assertTrue(Protocol.isPending(byteArrayOf(0x06)))
        assertTrue(!Protocol.isPending(byteArrayOf(0x04)))
    }

    @Test
    fun pairingUriRoundTrip() {
        val account = Protocol.generateP256KeyPair()
        val id = Protocol.newUuid()
        val token = Protocol.randomBytes(16)
        val pub = Protocol.p256PublicBytes(account.public)
        val uri = Protocol.buildPairUri(id, "MY-PC", "AA:BB:CC:DD:EE:01", pub, token, 1_900_000_000L)
        val offer = Protocol.parsePairUri(uri)
        assertEquals(id, offer.pcId)
        assertEquals("MY-PC", offer.pcName)
        assertEquals("AA:BB:CC:DD:EE:01", offer.btAddress)
        assertArrayEquals(pub, offer.pcPublicKey)
        assertArrayEquals(token, offer.token)
        assertEquals(1_900_000_000L, offer.expiresAt)
        assertThrows(IllegalArgumentException::class.java) {
            Protocol.parsePairUri("https://example.com/not-vmouse")
        }
    }
}
