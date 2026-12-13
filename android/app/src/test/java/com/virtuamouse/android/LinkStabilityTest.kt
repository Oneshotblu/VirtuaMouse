package com.virtuamouse.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.OutputStream
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Bluetooth stability rules that live in pure JVM code: policies, bounded writer queue, pacing. */
class LinkStabilityTest {

    private class GatedOutput : OutputStream() {
        val writes: MutableList<ByteArray> = Collections.synchronizedList(ArrayList())
        val gate = CountDownLatch(1)
        val entered = CountDownLatch(1)

        override fun write(b: Int) = throw AssertionError("single-byte write must not be used")

        override fun write(b: ByteArray, off: Int, len: Int) {
            entered.countDown()
            gate.await(10, TimeUnit.SECONDS)
            writes.add(b.copyOfRange(off, off + len))
        }
    }

    private fun waitFor(timeoutMs: Long = 3000, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > end) throw AssertionError("condition not reached in time")
            Thread.sleep(5)
        }
    }

    private fun payloadOf(frame: ByteArray): ByteArray = frame.copyOfRange(2, frame.size)

    // ------------------------------------------------------------------- policies

    @Test
    fun reconnectDelaysAreImmediateThenHalfSecondUpTo15Seconds() {
        val delays = (0..9).map { LinkPolicy.reconnectDelayMs(it) }
        assertEquals(listOf(0L, 500L, 1000L, 2000L, 4000L, 8000L, 15000L, 15000L, 15000L, 15000L), delays)
        assertEquals("negative attempts are treated as the first", 0L, LinkPolicy.reconnectDelayMs(-3))
    }

    @Test
    fun linkIsLostAfterMoreThanEightSecondsOfSilence() {
        assertEquals(1000L, LinkPolicy.PING_INTERVAL_MS)
        assertFalse(LinkPolicy.linkTimedOut(nowMs = 108_000L, lastReceivedMs = 100_000L))
        assertTrue(LinkPolicy.linkTimedOut(nowMs = 108_001L, lastReceivedMs = 100_000L))
    }

    @Test
    fun writeIsStalledAfterMoreThanThreeSeconds() {
        val ms = 1_000_000L
        assertFalse(LinkPolicy.writeStalled(0))
        assertFalse(LinkPolicy.writeStalled(3000 * ms))
        assertTrue(LinkPolicy.writeStalled(3001 * ms))
    }

    @Test
    fun moveIntervalIs8MsOnBluetoothAnd4MsOnUsb() {
        assertEquals(8_000_000L, LinkPolicy.moveIntervalNanos(usbActive = false))
        assertEquals(4_000_000L, LinkPolicy.moveIntervalNanos(usbActive = true))
    }

    @Test
    fun keepAliveNeverOnUsb() {
        val ms = 1_000_000L
        assertTrue(KeepAlivePolicy.due(true, 100 * ms, usbActive = false))
        assertFalse(KeepAlivePolicy.due(true, 500 * ms, usbActive = true))
        assertFalse(KeepAlivePolicy.due(true, 99 * ms, usbActive = false))
    }

    // ------------------------------------------------------------------ MovePacer

    @Test
    fun pacerHonoursA8MsInterval() {
        var now = 0L
        val emitted = ArrayList<Pair<Int, Int>>()
        val scheduled = ArrayList<Long>()
        val pacer = MovePacer({ now }, { dx, dy -> emitted.add(Pair(dx, dy)) }, { scheduled.add(it) },
            intervalNanos = { LinkPolicy.BLUETOOTH_MOVE_INTERVAL_NANOS })
        now = 1000L * 1_000_000L
        pacer.add(1f, 0f)
        now = 1005L * 1_000_000L
        pacer.add(2f, 0f)
        assertEquals("5 ms after the last MOVE is still inside the 8 ms window", 1, emitted.size)
        assertEquals("timer waits the remaining 3 ms", listOf(3_000_000L), scheduled)
        now = 1008L * 1_000_000L
        pacer.add(3f, 0f)
        assertEquals(listOf(Pair(1, 0), Pair(5, 0)), emitted)
    }

    @Test
    fun pacerIntervalFollowsTheActiveLink() {
        var usb = false
        var now = 0L
        val emitted = ArrayList<Pair<Int, Int>>()
        val pacer = MovePacer({ now }, { dx, dy -> emitted.add(Pair(dx, dy)) }, {},
            intervalNanos = { LinkPolicy.moveIntervalNanos(usb) })
        now = 1000L * 1_000_000L
        pacer.add(1f, 0f)
        now = 1004L * 1_000_000L
        pacer.add(1f, 0f)
        assertEquals("Bluetooth: 4 ms is too soon", 1, emitted.size)
        pacer.flush()
        usb = true
        now = 1008L * 1_000_000L
        pacer.add(1f, 0f)
        now = 1012L * 1_000_000L
        pacer.add(1f, 0f)
        assertEquals("USB: 4 ms is enough", 4, emitted.size)
    }

    // ----------------------------------------------------------------- LinkWriter

    @Test
    fun blockedWriteIsReportedAndClearsWhenItReturns() {
        val out = GatedOutput()
        val writer = LinkWriter("t", out, { it }, {})
        writer.start()
        assertEquals(0L, writer.blockedNanos())
        writer.send(Protocol.button(Protocol.BUTTON_LEFT, true))
        assertTrue(out.entered.await(3, TimeUnit.SECONDS))
        Thread.sleep(80)
        assertTrue("blocked for at least ~50 ms", writer.blockedNanos() > 50_000_000L)
        out.gate.countDown()
        waitFor { writer.blockedNanos() == 0L && out.writes.size == 1 }
        writer.close()
    }

    @Test
    fun moveFloodStaysBoundedWhileTheWriterIsStuckAndNoMovementOrButtonIsLost() {
        val out = GatedOutput()
        val writer = LinkWriter("t", out, { it }, {}, maxQueued = 8)
        writer.start()
        writer.send(Protocol.keepalive())
        assertTrue(out.entered.await(3, TimeUnit.SECONDS)) // writer is now stuck inside write #1

        var sentDx = 0
        var buttons = 0
        for (i in 0 until 5000) {
            writer.send(Protocol.move(1, 0))
            sentDx += 1
            if (i % 100 == 0) { // a click now and then between the MOVEs (never droppable)
                writer.send(Protocol.button(Protocol.BUTTON_LEFT, (i / 100) % 2 == 0))
                buttons++
            }
            assertTrue("queue bounded (was ${writer.pending()})", writer.pending() <= 8 + buttons)
        }
        out.gate.countDown()
        waitFor { writer.pending() == 0 && out.writes.size > 1 }
        Thread.sleep(50)
        writer.close()

        val payloads = out.writes.drop(1).map { payloadOf(it) }
        val movedDx = payloads.mapNotNull { Protocol.decodeMove(it)?.first }.sum()
        val buttonFrames = payloads.count { it[0].toInt() == Protocol.OP_BUTTON }
        assertEquals("every MOVE delta survived the folding", sentDx, movedDx)
        assertEquals("no BUTTON dropped", buttons, buttonFrames)
    }

    @Test
    fun adjacentMovesAreMergedAtTheTailSoAFloodUsesOneSlot() {
        val out = GatedOutput()
        val writer = LinkWriter("t", out, { it }, {})
        writer.start()
        writer.send(Protocol.keepalive())
        assertTrue(out.entered.await(3, TimeUnit.SECONDS))
        for (i in 0 until 1000) writer.send(Protocol.move(1, 1))
        assertEquals(1, writer.pending())
        out.gate.countDown()
        waitFor { out.writes.size == 2 }
        writer.close()
        assertArrayEquals(Protocol.move(1000, 1000), payloadOf(out.writes[1]))
    }

    @Test
    fun buttonOrderIsKeptWhenTheQueueOverflows() {
        val out = GatedOutput()
        val writer = LinkWriter("t", out, { it }, {}, maxQueued = 4)
        writer.start()
        writer.send(Protocol.keepalive())
        assertTrue(out.entered.await(3, TimeUnit.SECONDS))
        val expected = ArrayList<ByteArray>()
        for (i in 0 until 12) {
            val down = i % 2 == 0
            writer.send(Protocol.move(1, 1))
            val message = Protocol.button(Protocol.BUTTON_LEFT, down)
            writer.send(message)
            expected.add(message)
        }
        out.gate.countDown()
        waitFor { writer.pending() == 0 && out.writes.size > 1 }
        Thread.sleep(50)
        writer.close()
        val buttonsOut = out.writes.drop(1).map { payloadOf(it) }.filter { it[0].toInt() == Protocol.OP_BUTTON }
        assertEquals(expected.size, buttonsOut.size)
        for (i in expected.indices) assertArrayEquals("button $i", expected[i], buttonsOut[i])
    }
}
