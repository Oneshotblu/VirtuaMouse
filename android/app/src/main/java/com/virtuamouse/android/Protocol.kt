package com.virtuamouse.android

import java.io.IOException
import java.io.InputStream
import java.math.BigInteger
import java.net.URLDecoder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPrivateKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Wire protocol v1, phone side. Pure JVM: no android.* imports, so the JVM
 * tests can rebuild every value of the protocol exactly.
 */
object Protocol {

    const val VERSION = 1
    const val SERVICE_UUID = "5f1c9a3e-7d42-4b8e-9c6a-2e3f4d5a6b7c"
    const val SERVICE_NAME = "VirtuaMouse"
    const val HKDF_INFO = "VirtuaMouse v1"
    const val MAX_FRAME = 1024

    const val TYPE_HELLO = 0x01
    const val TYPE_CHALLENGE = 0x02
    const val TYPE_AUTH = 0x03
    const val TYPE_ACCEPT = 0x04
    const val TYPE_REJECT = 0x05
    const val TYPE_PENDING = 0x06
    const val TYPE_DATA = 0x10

    const val OP_MOVE = 0x20
    const val OP_BUTTON = 0x21
    const val OP_SCROLL = 0x22
    const val OP_ZOOM = 0x23
    const val OP_RELEASE_ALL = 0x24
    const val OP_TEXT = 0x25 // [0x25][UTF-8, 1..512 bytes]
    const val OP_KEY = 0x26 // [0x26][mods u8: 1 Ctrl, 2 Shift, 4 Alt, 8 Win][vk u8, Windows virtual-key, never 0]
    const val MAX_TEXT_BYTES = 512
    const val MOD_CTRL = 1
    const val MOD_SHIFT = 2
    const val MOD_ALT = 4
    const val MOD_WIN = 8
    const val OP_PING = 0x30
    const val OP_PONG = 0x31
    const val OP_BYE = 0x32
    const val OP_KEEPALIVE = 0x34
    // 0x40-0x43 (Wi-Fi Direct: WIFI_OFFER, WIFI_UNAVAILABLE, LINK_ACTIVE, LINK_MODE) are gone from the phone since 1.0.19:
    // a PC that still sends them is ignored (unknown opcodes are skipped).

    // Quick launch (task 21): the phone only ever sends a slot NUMBER, the PC decides what runs.
    const val OP_QL_CONFIG = 0x50
    const val OP_QL_ICON = 0x51
    const val OP_QL_LAUNCH = 0x52
    const val OP_QL_RESULT = 0x53
    const val OP_QL_ICON_REQUEST = 0x54
    const val QL_SLOTS = 20
    const val QL_KIND_EMPTY = 0
    const val QL_KIND_PROGRAM = 1
    const val QL_KIND_KEYS = 2

    // Round 12: fixed window action (body: action u8, 1 = minimize the foreground window). Old PCs ignore it.
    const val OP_WINDOW_ACTION = 0x60
    const val WINDOW_MINIMIZE = 1

    // v1.4 (SpaceView): head position from the phone camera. A VirtuaMouse PC without it ignores the opcode.
    const val OP_HEAD_POSE = 0x70
    const val HEAD_POSE_SIZE = 25

    // v1.5 (SpaceView): the hands seen by the phone camera, in the same camera frames as the head. Old PCs ignore the opcode.
    const val OP_HAND_FRAME = 0x71
    const val HAND_FRAME_MAX_HANDS = 2
    const val HAND_POINTS = 21
    const val HAND_SCALE = 10_000f
    private const val HAND_FRAME_HEADER = 6
    private const val HAND_WIRE_SIZE = 1 + 2 + HAND_POINTS * 3 * 2

    const val MODE_PAIR = 0
    const val MODE_RECONNECT = 1

    /** Which link carries the session (local, never on the wire). */
    const val LINK_BLUETOOTH = 0
    const val LINK_USB = 1

    /** SpaceView listens on this loopback port; the PC runs `adb reverse` so the phone reaches it on its own 127.0.0.1. */
    const val USB_DEFAULT_PORT = 47800

    const val REJECT_USER = 1
    const val REJECT_UNKNOWN_PHONE = 2
    const val REJECT_TOKEN = 3
    const val REJECT_BUSY = 4
    const val REJECT_AUTH = 5
    const val REJECT_VERSION = 6
    const val REJECT_WRONG_PC = 7

    const val BUTTON_LEFT = 0
    const val BUTTON_RIGHT = 1
    const val BUTTON_MIDDLE = 2

    const val BYE_USER = 0
    const val BYE_REVOKED = 1
    const val BYE_REMOVED = 2
    const val BYE_PC_CLOSING = 3

    open class ProtocolException(message: String) : IOException(message)

    data class PairingOffer(
        val pcId: UUID,
        val pcName: String,
        val btAddress: String,
        val pcPublicKey: ByteArray,
        val token: ByteArray,
        val expiresAt: Long,
        /** v1.6 (SpaceView): RFCOMM service UUID of this PC from the QR (`svc`); null = the standard [SERVICE_UUID]. */
        val serviceUuid: UUID? = null,
        /** Optional QR `usb`: the loopback port of the USB link (SpaceView); 0 = not in the QR, use [USB_DEFAULT_PORT]. */
        val usbPort: Int = 0
    )

    data class Challenge(val pcId: UUID, val ephPublicKey: ByteArray, val noncePc: ByteArray)

    data class AcceptMessage(val tag: ByteArray, val pcName: String)

    data class SessionKeys(
        val th: ByteArray,
        val kP2c: ByteArray,
        val kC2p: ByteArray,
        val ckPhone: ByteArray,
        val ckPc: ByteArray
    ) {
        fun authTag(): ByteArray = hmacSha256(ckPhone, ascii("phone") + th)
        fun acceptTag(): ByteArray = hmacSha256(ckPc, ascii("pc") + th)
        fun sasCode(): Int {
            val mac = hmacSha256(ckPc, ascii("sas") + th)
            val value = ((mac[0].toLong() and 0xFF) shl 24) or
                ((mac[1].toLong() and 0xFF) shl 16) or
                ((mac[2].toLong() and 0xFF) shl 8) or
                (mac[3].toLong() and 0xFF)
            return (value % 1_000_000L).toInt()
        }

        fun sasString(): String = String.format(java.util.Locale.ROOT, "%06d", sasCode())
    }

    // ---------------------------------------------------------------- frames

    fun encodeFrame(payload: ByteArray): ByteArray {
        require(payload.size in 1..MAX_FRAME) { "frame payload out of range" }
        val out = ByteArray(payload.size + 2)
        out[0] = ((payload.size ushr 8) and 0xFF).toByte()
        out[1] = (payload.size and 0xFF).toByte()
        payload.copyInto(out, 2)
        return out
    }

    /** Reads one frame; returns null on a clean EOF, throws on a broken frame. */
    fun readFrame(input: InputStream): ByteArray? {
        val header = readFully(input, 2) ?: return null
        val length = ((header[0].toInt() and 0xFF) shl 8) or (header[1].toInt() and 0xFF)
        if (length !in 1..MAX_FRAME) throw ProtocolException("invalid frame length $length")
        return readFully(input, length) ?: throw ProtocolException("truncated frame")
    }

    private fun readFully(input: InputStream, count: Int): ByteArray? {
        val out = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(out, offset, count - offset)
            if (read < 0) {
                if (offset == 0) return null
                throw ProtocolException("truncated frame")
            }
            offset += read
        }
        return out
    }

    // ------------------------------------------------------------- handshake

    fun buildHello(
        mode: Int,
        targetPcId: UUID,
        phoneId: UUID,
        ephPublicKey: ByteArray,
        staticPublicKey: ByteArray,
        noncePh: ByteArray,
        phoneName: String,
        version: Int = VERSION
    ): ByteArray {
        require(mode == MODE_PAIR || mode == MODE_RECONNECT) { "bad mode" }
        require(ephPublicKey.size == 65 && staticPublicKey.size == 65) { "bad public key" }
        require(noncePh.size == 16) { "bad nonce" }
        val nameBytes = phoneName.toByteArray(Charsets.UTF_8)
        require(nameBytes.size <= 64) { "phone name too long" }
        val out = ByteArray(1 + 1 + 1 + 16 + 16 + 65 + 65 + 16 + 1 + nameBytes.size)
        var p = 0
        out[p++] = TYPE_HELLO.toByte()
        out[p++] = version.toByte()
        out[p++] = mode.toByte()
        uuidToBytes(targetPcId).copyInto(out, p); p += 16
        uuidToBytes(phoneId).copyInto(out, p); p += 16
        ephPublicKey.copyInto(out, p); p += 65
        staticPublicKey.copyInto(out, p); p += 65
        noncePh.copyInto(out, p); p += 16
        out[p++] = nameBytes.size.toByte()
        nameBytes.copyInto(out, p)
        return out
    }

    fun buildChallenge(pcId: UUID, ephPublicKey: ByteArray, noncePc: ByteArray): ByteArray {
        require(ephPublicKey.size == 65 && noncePc.size == 16)
        val out = ByteArray(1 + 16 + 65 + 16)
        var p = 0
        out[p++] = TYPE_CHALLENGE.toByte()
        uuidToBytes(pcId).copyInto(out, p); p += 16
        ephPublicKey.copyInto(out, p); p += 65
        noncePc.copyInto(out, p)
        return out
    }

    fun parseChallenge(payload: ByteArray): Challenge {
        if (payload.size != 98 || payload[0].toInt() != TYPE_CHALLENGE) {
            throw ProtocolException("invalid CHALLENGE")
        }
        return Challenge(
            pcId = bytesToUuid(payload, 1),
            ephPublicKey = payload.copyOfRange(17, 82),
            noncePc = payload.copyOfRange(82, 98)
        )
    }

    fun parseAccept(payload: ByteArray): AcceptMessage {
        if (payload.size < 34 || payload[0].toInt() != TYPE_ACCEPT) {
            throw ProtocolException("invalid ACCEPT")
        }
        val nameLength = payload[33].toInt() and 0xFF
        if (nameLength > 64 || payload.size != 34 + nameLength) {
            throw ProtocolException("invalid ACCEPT name")
        }
        return AcceptMessage(
            tag = payload.copyOfRange(1, 33),
            pcName = String(payload, 34, nameLength, Charsets.UTF_8)
        )
    }

    fun parseReject(payload: ByteArray): Int {
        if (payload.size != 2 || payload[0].toInt() != TYPE_REJECT) {
            throw ProtocolException("invalid REJECT")
        }
        return payload[1].toInt() and 0xFF
    }

    fun isPending(payload: ByteArray): Boolean =
        payload.size == 1 && (payload[0].toInt() and 0xFF) == TYPE_PENDING

    fun rejectReasonText(reason: Int): String = when (reason) {
        REJECT_USER -> "Pairing rejected on the PC"
        REJECT_UNKNOWN_PHONE -> "This phone is unknown or revoked"
        REJECT_TOKEN -> "Pairing code expired or not open"
        REJECT_BUSY -> "Another phone is connected"
        REJECT_AUTH -> "Authentication failed"
        REJECT_VERSION -> "Unsupported protocol version"
        REJECT_WRONG_PC -> "Ha risposto un altro programma sul PC (es. VirtuaMouse per Windows): chiudilo oppure aggiorna SpaceView"
        else -> "Connection rejected (reason $reason)"
    }

    // ---------------------------------------------------------- key schedule

    fun deriveKeys(
        hello: ByteArray,
        challenge: ByteArray,
        phoneEphPrivate: PrivateKey,
        phoneStaticPrivate: PrivateKey,
        pcEphPublic: ByteArray,
        pcStaticPublic: ByteArray,
        token: ByteArray?
    ): SessionKeys {
        val dhEe = ecdh(phoneEphPrivate, p256PublicKey(pcEphPublic))
        val dhEs = ecdh(phoneEphPrivate, p256PublicKey(pcStaticPublic))
        val dhSe = ecdh(phoneStaticPrivate, p256PublicKey(pcEphPublic))
        return deriveKeysFromDh(hello, challenge, dhEe, dhEs, dhSe, token)
    }

    fun deriveKeysFromDh(
        hello: ByteArray,
        challenge: ByteArray,
        dhEe: ByteArray,
        dhEs: ByteArray,
        dhSe: ByteArray,
        token: ByteArray?
    ): SessionKeys {
        require(dhEe.size == 32 && dhEs.size == 32 && dhSe.size == 32)
        val th = sha256(hello, challenge)
        val ikm = dhEe + dhEs + dhSe + (token ?: ByteArray(0))
        val okm = hkdfSha256(ikm, th, ascii(HKDF_INFO), 128)
        return SessionKeys(
            th = th,
            kP2c = okm.copyOfRange(0, 32),
            kC2p = okm.copyOfRange(32, 64),
            ckPhone = okm.copyOfRange(64, 96),
            ckPc = okm.copyOfRange(96, 128)
        )
    }

    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length in 1..(255 * 32))
        val actualSalt = if (salt.isEmpty()) ByteArray(32) else salt
        val prk = hmacSha256(actualSalt, ikm)
        var previous = ByteArray(0)
        var counter = 1
        val out = ByteArray(0)
        var result = out
        while (result.size < length) {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(previous)
            mac.update(info)
            mac.update(counter.toByte())
            previous = mac.doFinal()
            result += previous
            counter++
        }
        return result.copyOf(length)
    }

    fun sha256(vararg parts: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        for (part in parts) digest.update(part)
        return digest.digest()
    }

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].toInt() xor b[i].toInt())
        return diff == 0
    }

    // ------------------------------------------------------------- encrypted

    class SecureSession(private val sendKey: ByteArray, private val receiveKey: ByteArray) {
        private var sendCounter = 0L
        private var receiveCounter = 0L

        @Synchronized
        fun encrypt(plain: ByteArray): ByteArray {
            val frame = encryptData(sendKey, sendCounter, plain)
            sendCounter++
            return frame
        }

        @Synchronized
        fun decrypt(payload: ByteArray): ByteArray {
            val plain = decryptData(receiveKey, receiveCounter, payload)
            receiveCounter++
            return plain
        }

        @Synchronized
        fun reset() {
            sendCounter = 0
            receiveCounter = 0
        }
    }

    fun encryptData(key: ByteArray, counter: Long, plain: ByteArray): ByteArray {
        require(key.size == 32)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonceFor(counter)))
        cipher.updateAAD(byteArrayOf(TYPE_DATA.toByte()))
        val sealed = cipher.doFinal(plain)
        val out = ByteArray(9 + sealed.size)
        out[0] = TYPE_DATA.toByte()
        writeU64(out, 1, counter)
        sealed.copyInto(out, 9)
        return out
    }

    fun decryptData(key: ByteArray, expectedCounter: Long, payload: ByteArray): ByteArray {
        if (payload.size < 25 || payload[0].toInt() != TYPE_DATA) {
            throw ProtocolException("invalid DATA frame")
        }
        val counter = readU64(payload, 1)
        if (counter != expectedCounter) {
            throw ProtocolException("DATA counter mismatch: $counter != $expectedCounter")
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonceFor(counter)))
        cipher.updateAAD(byteArrayOf(TYPE_DATA.toByte()))
        return try {
            cipher.doFinal(payload, 9, payload.size - 9)
        } catch (e: Exception) {
            throw ProtocolException("DATA decryption failed")
        }
    }

    private fun nonceFor(counter: Long): ByteArray {
        val nonce = ByteArray(12)
        writeU64(nonce, 4, counter)
        return nonce
    }

    // -------------------------------------------------------------- messages

    fun move(dx: Int, dy: Int): ByteArray = byteArrayOf(
        OP_MOVE.toByte(), (clampI16(dx) ushr 8).toByte(), clampI16(dx).toByte(),
        (clampI16(dy) ushr 8).toByte(), clampI16(dy).toByte()
    )

    fun button(button: Int, down: Boolean): ByteArray = byteArrayOf(
        OP_BUTTON.toByte(), button.toByte(), if (down) 1 else 0
    )

    fun scroll(vertical: Int, horizontal: Int): ByteArray = byteArrayOf(
        OP_SCROLL.toByte(), (clampI16(vertical) ushr 8).toByte(), clampI16(vertical).toByte(),
        (clampI16(horizontal) ushr 8).toByte(), clampI16(horizontal).toByte()
    )

    fun zoom(delta: Int): ByteArray = byteArrayOf(
        OP_ZOOM.toByte(), (clampI16(delta) ushr 8).toByte(), clampI16(delta).toByte()
    )

    fun releaseAll(): ByteArray = byteArrayOf(OP_RELEASE_ALL.toByte())

    /** TEXT: [utf8] must hold 1..[MAX_TEXT_BYTES] bytes (the caller splits longer text on character boundaries). */
    fun text(utf8: ByteArray): ByteArray {
        require(utf8.size in 1..MAX_TEXT_BYTES) { "text size ${utf8.size}" }
        return byteArrayOf(OP_TEXT.toByte()) + utf8
    }

    fun key(mods: Int, vk: Int): ByteArray {
        require(vk in 1..255) { "vk $vk" }
        return byteArrayOf(OP_KEY.toByte(), (mods and 0x0F).toByte(), vk.toByte())
    }

    fun windowAction(action: Int): ByteArray = byteArrayOf(OP_WINDOW_ACTION.toByte(), action.toByte())

    /**
     * HEAD_POSE (v1.4): `[0x70][x f32][y f32][z f32][confidence f32][yaw f32][t_ms u32]`, big endian. x, y, z in mm in the
     * frame of the phone camera (+x right of the NON mirrored image, +y up, +z distance); [tMs] is the phone's clock
     * (only the low 32 bits are sent).
     */
    fun headPose(x: Float, y: Float, z: Float, confidence: Float, yaw: Float, tMs: Long): ByteArray {
        val out = ByteArray(HEAD_POSE_SIZE)
        out[0] = OP_HEAD_POSE.toByte()
        var offset = 1
        for (v in floatArrayOf(x, y, z, confidence, yaw)) {
            writeU32(out, offset, java.lang.Float.floatToIntBits(v).toLong() and 0xFFFFFFFFL)
            offset += 4
        }
        writeU32(out, offset, tMs and 0xFFFFFFFFL)
        return out
    }

    /** One hand of a HAND_FRAME: [side] 0 unknown / 1 left / 2 right, [score] 0..1, [xyz] = x, y, z of the 21 image landmarks (63 floats). */
    class HandWire(val side: Int, val score: Float, val xyz: FloatArray)

    class HandFrameMsg(val tMs: Long, val hands: List<HandWire>)

    /** The side byte of MediaPipe's handedness label ("Left" / "Right"; anything else = unknown). */
    fun handSide(label: String?): Int = when (label) {
        "Left" -> 1
        "Right" -> 2
        else -> 0
    }

    private fun handQ(v: Float): Int = Math.round(v * HAND_SCALE).coerceIn(-32768, 32767)

    /**
     * HAND_FRAME (v1.5): `[0x71][t_ms u32][count u8]` then per hand `[side u8][score u16][21 x (x i16, y i16, z i16)]`, big endian.
     * Values are `round(v * 10000)` clamped to i16, the score is clamped to 0..10000; at most [HAND_FRAME_MAX_HANDS] hands
     * (264 bytes with two, well below the 1024 byte frame limit); no hand = 6 bytes. [tMs] keeps its low 32 bits.
     */
    fun handFrame(tMs: Long, hands: List<HandWire>): ByteArray {
        val list = hands.take(HAND_FRAME_MAX_HANDS)
        val out = ByteArray(HAND_FRAME_HEADER + list.size * HAND_WIRE_SIZE)
        out[0] = OP_HAND_FRAME.toByte()
        writeU32(out, 1, tMs and 0xFFFFFFFFL)
        out[5] = list.size.toByte()
        var p = HAND_FRAME_HEADER
        for (hand in list) {
            require(hand.xyz.size >= HAND_POINTS * 3) { "a hand needs 21 landmarks" }
            out[p++] = hand.side.coerceIn(0, 2).toByte()
            writeU16(out, p, Math.round(hand.score * HAND_SCALE).coerceIn(0, 10_000))
            p += 2
            for (i in 0 until HAND_POINTS * 3) {
                writeU16(out, p, handQ(hand.xyz[i]) and 0xFFFF)
                p += 2
            }
        }
        return out
    }

    /** The inverse of [handFrame] (PC side of the tests); throws [ProtocolException] on a malformed message. */
    fun decodeHandFrame(plain: ByteArray): HandFrameMsg {
        if (plain.size < HAND_FRAME_HEADER || (plain[0].toInt() and 0xFF) != OP_HAND_FRAME) throw ProtocolException("invalid HAND_FRAME")
        val count = plain[5].toInt() and 0xFF
        if (count > HAND_FRAME_MAX_HANDS || plain.size != HAND_FRAME_HEADER + count * HAND_WIRE_SIZE) throw ProtocolException("invalid HAND_FRAME size")
        fun u16(at: Int) = ((plain[at].toInt() and 0xFF) shl 8) or (plain[at + 1].toInt() and 0xFF)
        val hands = ArrayList<HandWire>(count)
        var p = HAND_FRAME_HEADER
        repeat(count) {
            val side = plain[p++].toInt() and 0xFF
            if (side > 2) throw ProtocolException("invalid HAND_FRAME side")
            val score = u16(p) / HAND_SCALE
            p += 2
            val xyz = FloatArray(HAND_POINTS * 3) { i -> u16(p + i * 2).toShort() / HAND_SCALE }
            p += HAND_POINTS * 3 * 2
            hands.add(HandWire(side, score, xyz))
        }
        return HandFrameMsg(readU32(plain, 1), hands)
    }

    fun ping(timeMs: Long): ByteArray {
        val out = ByteArray(9)
        out[0] = OP_PING.toByte()
        writeU64(out, 1, timeMs)
        return out
    }

    fun pong(timeMs: Long): ByteArray {
        val out = ByteArray(9)
        out[0] = OP_PONG.toByte()
        writeU64(out, 1, timeMs)
        return out
    }

    fun bye(reason: Int): ByteArray = byteArrayOf(OP_BYE.toByte(), reason.toByte())

    fun keepalive(): ByteArray = byteArrayOf(OP_KEEPALIVE.toByte())

    /** If [plain] is a MOVE, returns (dx, dy); otherwise null. */
    fun decodeMove(plain: ByteArray): Pair<Int, Int>? {
        if (plain.size != 5 || (plain[0].toInt() and 0xFF) != OP_MOVE) return null
        return Pair(readI16(plain, 1), readI16(plain, 3))
    }

    fun decodePong(payload: ByteArray): Long? {
        if (payload.size != 9 || payload[0].toInt() != OP_PONG) return null
        return readU64(payload, 1)
    }

    fun decodeBye(payload: ByteArray): Int? {
        if (payload.size != 2 || payload[0].toInt() != OP_BYE) return null
        return payload[1].toInt() and 0xFF
    }

    // ------------------------------------------------------------ quick launch

    class QlSlot(val kind: Int, val label: String, val iconCrc: Long)

    class QlConfig(val revision: Long, val slots: List<QlSlot>)

    class QlIconChunk(val slot: Int, val iconCrc: Long, val chunk: Int, val chunks: Int, val data: ByteArray)

    class QlResult(val slot: Int, val ok: Boolean, val message: String)

    /** CRC-32/IEEE of [data] as an unsigned value (the PNG checksum used by QL_CONFIG / QL_ICON). */
    fun crc32(data: ByteArray): Long = java.util.zip.CRC32().also { it.update(data) }.value

    /** QL_CONFIG plaintext (PC side; used by tests). */
    fun qlConfig(revision: Long, slots: List<QlSlot>): ByteArray {
        require(slots.size == QL_SLOTS) { "QL_CONFIG needs $QL_SLOTS slots" }
        val labels = slots.map { it.label.toByteArray(Charsets.UTF_8) }
        require(labels.all { it.size <= 24 }) { "label too long" }
        val out = ByteArray(1 + 4 + labels.sumOf { 1 + 1 + it.size + 4 })
        var o = 0
        out[o++] = OP_QL_CONFIG.toByte()
        writeU32(out, o, revision); o += 4
        for (i in slots.indices) {
            out[o++] = slots[i].kind.toByte()
            out[o++] = labels[i].size.toByte()
            labels[i].copyInto(out, o); o += labels[i].size
            writeU32(out, o, slots[i].iconCrc); o += 4
        }
        return out
    }

    /** Parses QL_CONFIG, or returns null when the message is malformed. */
    fun parseQlConfig(plain: ByteArray): QlConfig? {
        if (plain.size < 5 || (plain[0].toInt() and 0xFF) != OP_QL_CONFIG) return null
        val revision = readU32(plain, 1)
        var o = 5
        val slots = ArrayList<QlSlot>(QL_SLOTS)
        for (i in 0 until QL_SLOTS) {
            if (o + 2 > plain.size) return null
            val kind = plain[o++].toInt() and 0xFF
            val len = plain[o++].toInt() and 0xFF
            if (o + len + 4 > plain.size) return null
            val label = String(plain, o, len, Charsets.UTF_8); o += len
            val crc = readU32(plain, o); o += 4
            slots.add(QlSlot(if (kind in QL_KIND_EMPTY..QL_KIND_KEYS) kind else QL_KIND_EMPTY, label, crc))
        }
        return if (o == plain.size) QlConfig(revision, slots) else null
    }

    /** QL_ICON plaintext (PC side; used by tests). */
    fun qlIcon(slot: Int, iconCrc: Long, chunk: Int, chunks: Int, data: ByteArray): ByteArray {
        require(data.size <= 900 && slot in 0 until QL_SLOTS && chunks in 1..255 && chunk in 0..255)
        val out = ByteArray(1 + 1 + 4 + 1 + 1 + data.size)
        out[0] = OP_QL_ICON.toByte()
        out[1] = slot.toByte()
        writeU32(out, 2, iconCrc)
        out[6] = chunk.toByte()
        out[7] = chunks.toByte()
        data.copyInto(out, 8)
        return out
    }

    fun parseQlIcon(plain: ByteArray): QlIconChunk? {
        if (plain.size < 8 || (plain[0].toInt() and 0xFF) != OP_QL_ICON) return null
        val slot = plain[1].toInt() and 0xFF
        val chunks = plain[7].toInt() and 0xFF
        if (slot >= QL_SLOTS || chunks == 0) return null
        return QlIconChunk(slot, readU32(plain, 2), plain[6].toInt() and 0xFF, chunks, plain.copyOfRange(8, plain.size))
    }

    fun qlLaunch(slot: Int, revision: Long): ByteArray {
        val out = ByteArray(6)
        out[0] = OP_QL_LAUNCH.toByte()
        out[1] = slot.toByte()
        writeU32(out, 2, revision)
        return out
    }

    fun qlIconRequest(slot: Int): ByteArray = byteArrayOf(OP_QL_ICON_REQUEST.toByte(), slot.toByte())

    /** QL_RESULT plaintext (PC side; used by tests). */
    fun qlResult(slot: Int, ok: Boolean, message: String): ByteArray {
        val text = message.toByteArray(Charsets.UTF_8)
        require(text.size <= 80) { "message too long" }
        val out = ByteArray(4 + text.size)
        out[0] = OP_QL_RESULT.toByte()
        out[1] = slot.toByte()
        out[2] = if (ok) 1 else 0
        out[3] = text.size.toByte()
        text.copyInto(out, 4)
        return out
    }

    fun parseQlResult(plain: ByteArray): QlResult? {
        if (plain.size < 4 || (plain[0].toInt() and 0xFF) != OP_QL_RESULT) return null
        val len = plain[3].toInt() and 0xFF
        if (plain.size != 4 + len) return null
        return QlResult(plain[1].toInt() and 0xFF, plain[2].toInt() != 0, String(plain, 4, len, Charsets.UTF_8))
    }

    private fun clampI16(value: Int): Int = value.coerceIn(-32768, 32767)

    // ------------------------------------------------------------- pairing URI

    fun parsePairUri(text: String): PairingOffer {
        val trimmed = text.trim()
        if (!trimmed.startsWith("vmouse://pair?", ignoreCase = true)) {
            throw IllegalArgumentException("This is not a VirtuaMouse pairing code.")
        }
        val query = trimmed.substringAfter('?', "")
        val fields = HashMap<String, String>()
        for (part in query.split('&')) {
            if (part.isEmpty()) continue
            val key = part.substringBefore('=')
            val value = part.substringAfter('=', "")
            fields[key] = percentDecode(value)
        }
        fun need(key: String): String =
            fields[key] ?: throw IllegalArgumentException("Pairing code is missing '$key'.")

        val version = need("v").toIntOrNull()
            ?: throw IllegalArgumentException("Pairing code has an invalid version.")
        if (version != VERSION) throw IllegalArgumentException("Unsupported pairing code version.")

        val pcId = try {
            UUID.fromString(need("id"))
        } catch (e: Exception) {
            throw IllegalArgumentException("Pairing code has an invalid PC id.")
        }
        val pcName = need("name").takeIf { it.isNotBlank() } ?: "PC"
        val bt = need("bt").uppercase()
        if (!Regex("^([0-9A-F]{2}:){5}[0-9A-F]{2}$").matches(bt)) {
            throw IllegalArgumentException("Pairing code has an invalid Bluetooth address.")
        }
        val pk = try {
            base64UrlDecode(need("pk"))
        } catch (e: Exception) {
            throw IllegalArgumentException("Pairing code has an invalid public key.")
        }
        if (pk.size != 65 || pk[0].toInt() != 0x04) {
            throw IllegalArgumentException("Pairing code has an invalid public key.")
        }
        val token = try {
            base64UrlDecode(need("tk"))
        } catch (e: Exception) {
            throw IllegalArgumentException("Pairing code has an invalid token.")
        }
        if (token.size != 16) throw IllegalArgumentException("Pairing code has an invalid token.")
        val expires = need("exp").toLongOrNull()
            ?: throw IllegalArgumentException("Pairing code has an invalid expiry.")
        // v1.6 (SpaceView): optional. Unknown parameters are ignored (the map above), an unreadable svc too: standard UUID.
        val svc = fields["svc"]?.let { runCatching { UUID.fromString(it.trim()) }.getOrNull() }
        // Optional `usb=<port>` (SpaceView): where the USB link listens on the PC. Missing or invalid = the default port.
        val usb = fields["usb"]?.trim()?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 0
        return PairingOffer(pcId, pcName, bt, pk, token, expires, svc, usb)
    }

    fun buildPairUri(
        pcId: UUID,
        pcName: String,
        btAddress: String,
        pcPublicKey: ByteArray,
        token: ByteArray,
        expiresAt: Long,
        serviceUuid: UUID? = null,
        usbPort: Int = 0
    ): String {
        require(pcPublicKey.size == 65 && token.size == 16)
        return "vmouse://pair?v=1&id=$pcId&name=${percentEncode(pcName)}" +
            "&bt=${btAddress.uppercase()}&pk=${base64UrlEncode(pcPublicKey)}" +
            "&tk=${base64UrlEncode(token)}" +
            (if (serviceUuid != null) "&svc=$serviceUuid" else "") +
            (if (usbPort in 1..65535) "&usb=$usbPort" else "") +
            "&exp=$expiresAt"
    }

    private fun percentDecode(value: String): String =
        URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")

    private fun percentEncode(value: String): String {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder()
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            val c = v.toChar()
            if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '-' || c == '_' || c == '.' || c == '~') {
                sb.append(c)
            } else {
                sb.append('%').append(String.format("%02X", v))
            }
        }
        return sb.toString()
    }

    // --------------------------------------------------------------- P-256 JCA

    private val random = SecureRandom()

    fun randomBytes(count: Int): ByteArray = ByteArray(count).also { random.nextBytes(it) }

    fun newUuid(): UUID = UUID.randomUUID()

    private fun p256Params(): ECParameterSpec {
        val parameters = java.security.AlgorithmParameters.getInstance("EC")
        parameters.init(ECGenParameterSpec("secp256r1"))
        return parameters.getParameterSpec(ECParameterSpec::class.java)
    }

    fun generateP256KeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        return generator.generateKeyPair()
    }

    fun p256PublicBytes(publicKey: PublicKey): ByteArray {
        val ec = publicKey as? java.security.interfaces.ECPublicKey
            ?: throw ProtocolException("not an EC public key")
        val x = bigUnsigned(ec.w.affineX)
        val y = bigUnsigned(ec.w.affineY)
        return byteArrayOf(0x04) + x + y
    }

    fun p256PublicKey(bytes: ByteArray): PublicKey {
        if (bytes.size != 65 || bytes[0].toInt() != 0x04) {
            throw ProtocolException("invalid P-256 public key")
        }
        val x = BigInteger(1, bytes.copyOfRange(1, 33))
        val y = BigInteger(1, bytes.copyOfRange(33, 65))
        return KeyFactory.getInstance("EC")
            .generatePublic(ECPublicKeySpec(ECPoint(x, y), p256Params()))
    }

    fun p256PrivateKey(scalar: ByteArray): PrivateKey {
        require(scalar.size == 32) { "private scalar must be 32 bytes" }
        val s = BigInteger(1, scalar)
        require(s.signum() > 0) { "invalid private scalar" }
        return KeyFactory.getInstance("EC")
            .generatePrivate(ECPrivateKeySpec(s, p256Params()))
    }

    fun p256PrivateScalar(privateKey: PrivateKey): ByteArray {
        val ec = privateKey as? ECPrivateKey ?: throw ProtocolException("not an EC private key")
        return bigUnsigned(ec.s)
    }

    /** Derives the SEC1 public key from a raw 32-byte private scalar (vector tests). */
    fun p256PublicFromScalar(scalar: ByteArray): ByteArray {
        require(scalar.size == 32) { "private scalar must be 32 bytes" }
        val params = p256Params()
        val p = (params.curve.field as java.security.spec.ECFieldFp).p
        val a = params.curve.a
        val order = params.order
        var k = BigInteger(1, scalar).mod(order)
        if (k.signum() == 0) throw ProtocolException("invalid private scalar")

        var result: ECPoint? = null
        var addend: ECPoint? = params.generator
        while (k.signum() > 0) {
            if (k.testBit(0)) result = addPoints(result, addend, a, p)
            addend = addPoints(addend, addend, a, p)
            k = k.shiftRight(1)
        }
        val point = result ?: throw ProtocolException("invalid private scalar")
        return p256PublicBytes(
            KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, params))
        )
    }

    private fun addPoints(first: ECPoint?, second: ECPoint?, a: BigInteger, p: BigInteger): ECPoint? {
        if (first == null) return second
        if (second == null) return first
        val x1 = first.affineX
        val y1 = first.affineY
        val x2 = second.affineX
        val y2 = second.affineY
        val lambda: BigInteger
        if (x1 == x2) {
            if (y1.add(y2).mod(p).signum() == 0) return null
            lambda = x1.multiply(x1).multiply(BigInteger.valueOf(3)).add(a)
                .multiply(y1.shiftLeft(1).modInverse(p)).mod(p)
        } else {
            lambda = y2.subtract(y1).multiply(x2.subtract(x1).modInverse(p)).mod(p)
        }
        val x3 = lambda.multiply(lambda).subtract(x1).subtract(x2).mod(p)
        val y3 = lambda.multiply(x1.subtract(x3)).subtract(y1).mod(p)
        return ECPoint(x3, y3)
    }

    fun ecdh(privateKey: PrivateKey, publicKey: PublicKey): ByteArray {
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(privateKey)
        agreement.doPhase(publicKey, true)
        val secret = agreement.generateSecret()
        if (secret.size == 32) return secret
        return secret.copyOfRange(secret.size - 32, secret.size)
    }

    private fun bigUnsigned(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        return when {
            raw.size == 32 -> raw
            raw.size == 33 && raw[0].toInt() == 0 -> raw.copyOfRange(1, 33)
            raw.size < 32 -> ByteArray(32 - raw.size) + raw
            else -> raw.copyOfRange(raw.size - 32, raw.size)
        }
    }

    // ------------------------------------------------------------------- bytes

    fun uuidToBytes(uuid: UUID): ByteArray {
        val out = ByteArray(16)
        writeU64(out, 0, uuid.mostSignificantBits)
        writeU64(out, 8, uuid.leastSignificantBits)
        return out
    }

    fun bytesToUuid(bytes: ByteArray, offset: Int = 0): UUID {
        require(bytes.size >= offset + 16)
        return UUID(readU64(bytes, offset), readU64(bytes, offset + 8))
    }

    fun writeU16(out: ByteArray, offset: Int, value: Int) {
        out[offset] = ((value ushr 8) and 0xFF).toByte()
        out[offset + 1] = (value and 0xFF).toByte()
    }

    fun writeU32(out: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 4) out[offset + i] = ((value ushr (24 - 8 * i)) and 0xFF).toByte()
    }

    fun readU32(bytes: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 0 until 4) value = (value shl 8) or (bytes[offset + i].toLong() and 0xFF)
        return value
    }

    fun writeU64(out: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) {
            out[offset + i] = ((value ushr (56 - 8 * i)) and 0xFF).toByte()
        }
    }

    fun readU16(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

    fun readI16(bytes: ByteArray, offset: Int): Int = readU16(bytes, offset).toShort().toInt()

    fun readU64(bytes: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 0 until 8) {
            value = (value shl 8) or (bytes[offset + i].toLong() and 0xFF)
        }
        return value
    }

    fun ascii(value: String): ByteArray = value.toByteArray(Charsets.US_ASCII)

    fun hex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append(String.format("%02x", b.toInt() and 0xFF))
        return sb.toString()
    }

    fun unhex(text: String): ByteArray {
        val clean = text.trim()
        require(clean.length % 2 == 0) { "odd hex length" }
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    fun base64UrlEncode(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun base64UrlDecode(text: String): ByteArray =
        Base64.getUrlDecoder().decode(text)
}
