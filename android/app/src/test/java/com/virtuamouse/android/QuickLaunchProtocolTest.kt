package com.virtuamouse.android

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.UUID

/** Quick launch (task 21) on the JVM: wire format, Rust vectors, per-PC cache and icon reassembly. */
class QuickLaunchProtocolTest {

    private fun slots(): List<Protocol.QlSlot> {
        val list = ArrayList<Protocol.QlSlot>()
        list.add(Protocol.QlSlot(Protocol.QL_KIND_PROGRAM, "Notepad", 0xFFB97C71L))
        list.add(Protocol.QlSlot(Protocol.QL_KIND_KEYS, "Copy", 0))
        list.add(Protocol.QlSlot(Protocol.QL_KIND_KEYS, "Play/Pause", 0))
        while (list.size < Protocol.QL_SLOTS) list.add(Protocol.QlSlot(Protocol.QL_KIND_EMPTY, "", 0))
        return list
    }

    // ------------------------------------------------------------------ codec

    @Test
    fun configRoundTripsAndKeepsEveryField() {
        val plain = Protocol.qlConfig(7, slots())
        assertEquals(Protocol.OP_QL_CONFIG, plain[0].toInt() and 0xFF)
        assertTrue("fits one frame", plain.size <= 990)
        val parsed = Protocol.parseQlConfig(plain)!!
        assertEquals(7L, parsed.revision)
        assertEquals(20, parsed.slots.size)
        assertEquals("Notepad", parsed.slots[0].label)
        assertEquals(Protocol.QL_KIND_PROGRAM, parsed.slots[0].kind)
        assertEquals(0xFFB97C71L, parsed.slots[0].iconCrc)
        assertEquals(Protocol.QL_KIND_KEYS, parsed.slots[2].kind)
        assertEquals(Protocol.QL_KIND_EMPTY, parsed.slots[19].kind)
    }

    @Test
    fun malformedConfigsAreRejected() {
        val good = Protocol.qlConfig(1, slots())
        assertNull(Protocol.parseQlConfig(good.copyOf(good.size - 1)))
        assertNull(Protocol.parseQlConfig(good + byteArrayOf(0)))
        assertNull(Protocol.parseQlConfig(byteArrayOf(Protocol.OP_QL_CONFIG.toByte())))
        assertNull(Protocol.parseQlConfig(good.also { it[0] = 0x51 }.copyOf()))
    }

    @Test
    fun launchRequestIconAndResultMatchTheLayout() {
        assertArrayEquals(byteArrayOf(0x52, 5, 0, 0, 0, 7), Protocol.qlLaunch(5, 7))
        assertArrayEquals(byteArrayOf(0x54, 5), Protocol.qlIconRequest(5))
        val result = Protocol.parseQlResult(Protocol.qlResult(5, true, "Notepad"))!!
        assertEquals(5, result.slot)
        assertTrue(result.ok)
        assertEquals("Notepad", result.message)
        assertFalse(Protocol.parseQlResult(Protocol.qlResult(2, false, "Empty button"))!!.ok)
        assertNull(Protocol.parseQlResult(byteArrayOf(0x53, 1, 1, 9, 65)))
        val icon = Protocol.parseQlIcon(Protocol.qlIcon(3, 0xFFB97C71L, 1, 4, byteArrayOf(1, 2, 3)))!!
        assertEquals(3, icon.slot)
        assertEquals(0xFFB97C71L, icon.iconCrc)
        assertEquals(1, icon.chunk)
        assertEquals(4, icon.chunks)
        assertArrayEquals(byteArrayOf(1, 2, 3), icon.data)
    }

    // ---------------------------------------------------------- Rust vectors

    @Test
    fun quickLaunchVectorsMatchTheRustCore() {
        val stream = javaClass.classLoader?.getResourceAsStream("protocol_vectors.json")
        assumeTrue("protocol_vectors.json not supplied", stream != null)
        val json = stream!!.bufferedReader().use { JSONObject(it.readText()) }
        assumeTrue("no quick_launch vectors yet", json.has("quick_launch"))
        val quick = json.getJSONObject("quick_launch")

        val phoneStaticScalar = Protocol.unhex(json.getString("phone_static_priv"))
        val phoneEphScalar = Protocol.unhex(json.getString("phone_eph_priv"))
        val pcStaticScalar = Protocol.unhex(json.getString("pc_static_priv"))
        val pcEphScalar = Protocol.unhex(json.getString("pc_eph_priv"))
        val pcId = UUID.fromString(json.getString("pc_id"))
        val hello = Protocol.buildHello(
            Protocol.MODE_PAIR, pcId, UUID.fromString(json.getString("phone_id")),
            Protocol.p256PublicFromScalar(phoneEphScalar), Protocol.p256PublicFromScalar(phoneStaticScalar),
            Protocol.unhex(json.getString("nonce_ph")), json.getString("phone_name")
        )
        val challenge = Protocol.buildChallenge(
            pcId, Protocol.p256PublicFromScalar(pcEphScalar), Protocol.unhex(json.getString("nonce_pc"))
        )
        val keys = Protocol.deriveKeys(
            hello, challenge, Protocol.p256PrivateKey(phoneEphScalar), Protocol.p256PrivateKey(phoneStaticScalar),
            Protocol.p256PublicFromScalar(pcEphScalar), Protocol.p256PublicFromScalar(pcStaticScalar),
            Protocol.unhex(json.getString("token"))
        )

        // PC -> phone (c2p, session counters 1..) is read with the phone's receive key, phone -> PC (p2c, 4..) is sent with kP2c.
        var seen = 0
        for ((list, key) in listOf("data_c2p" to keys.kC2p, "data_p2c" to keys.kP2c)) {
            val array = quick.getJSONArray(list)
            for (i in 0 until array.length()) {
                val entry = array.getJSONObject(i)
                val counter = entry.getLong("counter")
                val plain = Protocol.unhex(entry.getString("plain"))
                val frame = Protocol.unhex(entry.getString("frame"))
                assertArrayEquals("$list[$i] frame", frame, Protocol.encryptData(key, counter, plain))
                assertArrayEquals("$list[$i] decrypt", plain, Protocol.decryptData(key, counter, frame))
                when (plain[0].toInt() and 0xFF) {
                    Protocol.OP_QL_CONFIG -> {
                        val config = Protocol.parseQlConfig(plain)!!
                        assertEquals(7L, config.revision)
                        assertEquals(
                            setOf("Notepad", "Copy", "Play/Pause"),
                            config.slots.filter { it.kind != Protocol.QL_KIND_EMPTY }.map { it.label }.toSet()
                        )
                        assertEquals("Notepad", config.slots[0].label)
                        assertEquals(quick.getLong("icon_crc"), config.slots[0].iconCrc)
                        assertEquals(
                            "rebuilt QL_CONFIG",
                            Protocol.hex(plain),
                            Protocol.hex(Protocol.qlConfig(config.revision, config.slots))
                        )
                    }
                    Protocol.OP_QL_ICON -> {
                        val chunk = Protocol.parseQlIcon(plain)!!
                        assertEquals(quick.getLong("icon_crc"), chunk.iconCrc)
                        assertEquals(chunk.iconCrc, Protocol.crc32(chunk.data))
                        assertEquals(
                            Protocol.hex(plain),
                            Protocol.hex(Protocol.qlIcon(chunk.slot, chunk.iconCrc, chunk.chunk, chunk.chunks, chunk.data))
                        )
                        assertNotNull(QuickIconAssembler().add(chunk))
                    }
                    Protocol.OP_QL_RESULT -> {
                        val result = Protocol.parseQlResult(plain)!!
                        assertEquals(5, result.slot)
                        assertTrue(result.ok)
                        assertEquals("Notepad", result.message)
                    }
                    Protocol.OP_QL_LAUNCH -> assertArrayEquals(Protocol.qlLaunch(5, 7), plain)
                    Protocol.OP_QL_ICON_REQUEST -> assertArrayEquals(Protocol.qlIconRequest(5), plain)
                    else -> throw AssertionError("unexpected opcode in $list[$i]")
                }
                seen++
            }
        }
        assertEquals("all five quick launch messages", 5, seen)
    }

    // --------------------------------------------------------- per-PC cache

    private fun tempStore(): QuickLaunchStore =
        QuickLaunchStore(Files.createTempDirectory("quicklaunch-test").toFile())

    @Test
    fun twoPcsKeepSeparateConfigsAndIcons() {
        val store = tempStore()
        val pcA = UUID.randomUUID()
        val pcB = UUID.randomUUID()
        assertNull("nothing cached yet", store.load(pcA))
        store.save(pcA, Protocol.QlConfig(7, slots()))
        val other = slots().toMutableList().also { it[0] = Protocol.QlSlot(Protocol.QL_KIND_KEYS, "Mute", 0) }
        store.save(pcB, Protocol.QlConfig(3, other))
        store.saveIcon(pcA, 0xFFB97C71L, byteArrayOf(9, 9))

        assertEquals(7L, store.load(pcA)!!.revision)
        assertEquals("Notepad", store.load(pcA)!!.slots[0].label)
        assertEquals(3L, store.load(pcB)!!.revision)
        assertEquals("Mute", store.load(pcB)!!.slots[0].label)
        assertNotNull(store.icon(pcA, 0xFFB97C71L))
        assertNull("icons are per PC", store.icon(pcB, 0xFFB97C71L))

        store.delete(pcA)
        assertNull(store.load(pcA))
        assertEquals("the other PC is untouched", 3L, store.load(pcB)!!.revision)
    }

    @Test
    fun savingANewConfigDropsIconsNoSlotUsesAnyMore() {
        val store = tempStore()
        val pc = UUID.randomUUID()
        store.save(pc, Protocol.QlConfig(1, slots()))
        store.saveIcon(pc, 0xFFB97C71L, byteArrayOf(1))
        store.saveIcon(pc, 0x11111111L, byteArrayOf(2))
        store.save(pc, Protocol.QlConfig(2, slots()))
        assertNotNull(store.icon(pc, 0xFFB97C71L))
        assertNull("unused icon removed", store.icon(pc, 0x11111111L))
    }

    @Test
    fun corruptCacheFileIsTreatedAsMissing() {
        val dir = Files.createTempDirectory("quicklaunch-test").toFile()
        val pc = UUID.randomUUID()
        File(dir, pc.toString()).mkdirs()
        File(File(dir, pc.toString()), "config.json").writeText("{not json")
        assertNull(QuickLaunchStore(dir).load(pc))
    }

    // --------------------------------------------------------- icon chunks

    @Test
    fun iconChunksAreReassembledInOrder() {
        val png = ByteArray(2500) { (it * 7).toByte() }
        val crc = Protocol.crc32(png)
        val parts = png.toList().chunked(900).map { it.toByteArray() }
        assertEquals(3, parts.size)
        val assembler = QuickIconAssembler()
        for (i in 0 until parts.size - 1) {
            assertNull("incomplete after chunk $i", assembler.add(Protocol.QlIconChunk(4, crc, i, parts.size, parts[i])))
        }
        val done = assembler.add(Protocol.QlIconChunk(4, crc, parts.size - 1, parts.size, parts.last()))
        assertArrayEquals(png, done)
        assertEquals(crc, Protocol.crc32(done!!))
    }

    @Test
    fun aNewIconRestartsTheBufferAndBadChunkNumbersAreIgnored() {
        val assembler = QuickIconAssembler()
        assertNull(assembler.add(Protocol.QlIconChunk(1, 111, 0, 2, byteArrayOf(1))))
        // A different icon starts: the half-finished one is dropped.
        assertNull(assembler.add(Protocol.QlIconChunk(2, 222, 0, 2, byteArrayOf(5))))
        assertArrayEquals(byteArrayOf(5, 6), assembler.add(Protocol.QlIconChunk(2, 222, 1, 2, byteArrayOf(6))))
        assertNull("chunk number beyond the count", assembler.add(Protocol.QlIconChunk(2, 222, 9, 2, byteArrayOf(1))))
    }
}
