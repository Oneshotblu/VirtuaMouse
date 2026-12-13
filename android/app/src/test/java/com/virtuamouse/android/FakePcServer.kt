package com.virtuamouse.android

import org.json.JSONObject
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A PC for the JVM tests: a TCP server on 127.0.0.1 that speaks the PC side of the handshake with the PC identity of
 * protocol_vectors.json (id, static and ephemeral keys, nonce, token: the same values the vector tests check) and then
 * records every message the phone sends. With [rejectWith] it answers the HELLO with that REJECT reason instead.
 * Serves one connection at a time, forever, until [close].
 */
class FakePcServer(private val rejectWith: Int? = null) : AutoCloseable {

    private val json = JSONObject(
        javaClass.classLoader!!.getResourceAsStream("protocol_vectors.json")!!.bufferedReader().use { it.readText() }
    )
    private val pcStaticScalar = Protocol.unhex(json.getString("pc_static_priv"))
    private val pcEphScalar = Protocol.unhex(json.getString("pc_eph_priv"))
    private val noncePc = Protocol.unhex(json.getString("nonce_pc"))
    private val token = Protocol.unhex(json.getString("token"))

    val pcId: java.util.UUID = java.util.UUID.fromString(json.getString("pc_id"))
    val pcName: String = json.getString("pc_name")
    val pcStaticPublic: ByteArray = Protocol.p256PublicFromScalar(pcStaticScalar)
    val pairingToken: ByteArray = token

    private val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = server.localPort

    /** HELLO mode of the last connection (-1 = none yet), and whether its handshake was accepted. */
    @Volatile
    var helloMode = -1
    @Volatile
    var accepted = false

    /** Decrypted messages of the phone, in order. */
    val received = CopyOnWriteArrayList<ByteArray>()

    @Volatile
    private var current: Socket? = null
    @Volatile
    private var session: Protocol.SecureSession? = null

    private val thread = Thread({ serve() }, "fake-pc").apply {
        isDaemon = true
        start()
    }

    private fun serve() {
        while (!server.isClosed) {
            val socket = try {
                server.accept()
            } catch (e: Exception) {
                return
            }
            current = socket
            try {
                handle(socket)
            } catch (ignored: Exception) {
            } finally {
                accepted = false
                try {
                    socket.close()
                } catch (ignored: Exception) {
                }
            }
        }
    }

    private fun handle(socket: Socket) {
        val input = socket.getInputStream()
        val output = socket.getOutputStream()
        val hello = Protocol.readFrame(input) ?: return
        helloMode = hello[2].toInt()
        if (rejectWith != null) {
            writeFrameOnce(output, byteArrayOf(Protocol.TYPE_REJECT.toByte(), rejectWith.toByte()))
            return
        }
        val phoneEphPublic = hello.copyOfRange(35, 100)
        val phoneStaticPublic = hello.copyOfRange(100, 165)
        val pcEph = Protocol.p256PrivateKey(pcEphScalar)
        val pcStatic = Protocol.p256PrivateKey(pcStaticScalar)
        val challenge = Protocol.buildChallenge(pcId, Protocol.p256PublicFromScalar(pcEphScalar), noncePc)
        writeFrameOnce(output, challenge)
        val auth = Protocol.readFrame(input) ?: return
        val keys = Protocol.deriveKeysFromDh(
            hello,
            challenge,
            Protocol.ecdh(pcEph, Protocol.p256PublicKey(phoneEphPublic)),
            Protocol.ecdh(pcStatic, Protocol.p256PublicKey(phoneEphPublic)),
            Protocol.ecdh(pcEph, Protocol.p256PublicKey(phoneStaticPublic)),
            if (helloMode == Protocol.MODE_PAIR) token else null
        )
        if (!Protocol.constantTimeEquals(auth, byteArrayOf(Protocol.TYPE_AUTH.toByte()) + keys.authTag())) return
        val name = pcName.toByteArray(Charsets.UTF_8)
        writeFrameOnce(output, byteArrayOf(Protocol.TYPE_ACCEPT.toByte()) + keys.acceptTag() + byteArrayOf(name.size.toByte()) + name)
        val secure = Protocol.SecureSession(keys.kC2p, keys.kP2c)
        session = secure
        accepted = true
        while (true) {
            val payload = Protocol.readFrame(input) ?: return
            if ((payload[0].toInt() and 0xFF) != Protocol.TYPE_DATA) continue
            val plain = secure.decrypt(payload)
            received.add(plain)
            if ((plain[0].toInt() and 0xFF) == Protocol.OP_PING) send(Protocol.pong(Protocol.readU64(plain, 1)))
        }
    }

    /** Sends one message to the phone (after the handshake). */
    fun send(plain: ByteArray) {
        val socket = current ?: return
        val secure = session ?: return
        synchronized(secure) {
            writeFrameOnce(socket.getOutputStream(), secure.encrypt(plain))
        }
    }

    fun waitFor(timeoutMs: Long = 5000, condition: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (condition()) return true
            Thread.sleep(20)
        }
        return condition()
    }

    override fun close() {
        try {
            server.close()
        } catch (ignored: Exception) {
        }
        try {
            current?.close()
        } catch (ignored: Exception) {
        }
    }
}
