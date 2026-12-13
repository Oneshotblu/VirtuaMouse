package com.virtuamouse.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.OutputStream
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class LinkIoTest {

    /** Records every write(byte[]) call separately. */
    private class RecordingOutput : OutputStream() {
        val writes: MutableList<ByteArray> = Collections.synchronizedList(ArrayList())
        var failWith: IOException? = null
        var gate: CountDownLatch? = null
        val entered = CountDownLatch(1)

        override fun write(b: Int) = throw AssertionError("single-byte write must not be used")

        override fun write(b: ByteArray, off: Int, len: Int) {
            entered.countDown()
            gate?.await(5, TimeUnit.SECONDS)
            failWith?.let { throw it }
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

    /** Plain messages are written as-is (identity "encryption"), framed as u16 length + payload. */
    private fun newWriter(out: OutputStream, onFailure: (Exception) -> Unit = {}) =
        LinkWriter("test", out, { it }, onFailure)

    private fun payloadOf(frame: ByteArray): ByteArray {
        val len = ((frame[0].toInt() and 0xFF) shl 8) or (frame[1].toInt() and 0xFF)
        assertEquals("frame length prefix", frame.size - 2, len)
        return frame.copyOfRange(2, frame.size)
    }

    // ---------------------------------------------------------------- LinkWriter

    @Test
    fun everyFrameIsOneWriteWithLengthAndPayloadTogether() {
        val out = RecordingOutput()
        val writer = newWriter(out)
        writer.start()
        writer.send(Protocol.button(Protocol.BUTTON_LEFT, true))
        writer.send(Protocol.keepalive())
        waitFor { out.writes.size == 2 }
        writer.close()
        assertEquals(2, out.writes.size)
        assertArrayEquals(byteArrayOf(0, 3, 0x21, 0, 1), out.writes[0])
        assertArrayEquals(byteArrayOf(0, 1, 0x34), out.writes[1])
    }

    @Test
    fun framesKeepQueueOrderAndButtonsAreNeverMergedOrDropped() {
        val out = RecordingOutput()
        out.gate = CountDownLatch(1)
        val writer = newWriter(out)
        writer.start()
        writer.send(Protocol.move(1, 1))
        assertTrue(out.entered.await(3, TimeUnit.SECONDS)) // writer thread is now stuck inside write #1
        writer.send(Protocol.move(2, 2))
        writer.send(Protocol.move(3, 3))
        writer.send(Protocol.button(Protocol.BUTTON_LEFT, true))
        writer.send(Protocol.button(Protocol.BUTTON_LEFT, false))
        writer.send(Protocol.move(4, 4))
        out.gate!!.countDown()
        waitFor { out.writes.size == 5 }
        writer.close()
        val payloads = out.writes.map { payloadOf(it) }
        assertArrayEquals(Protocol.move(1, 1), payloads[0])
        assertArrayEquals("queued MOVEs merged, before the BUTTON", Protocol.move(5, 5), payloads[1])
        assertArrayEquals(Protocol.button(Protocol.BUTTON_LEFT, true), payloads[2])
        assertArrayEquals(Protocol.button(Protocol.BUTTON_LEFT, false), payloads[3])
        assertArrayEquals(Protocol.move(4, 4), payloads[4])
    }

    @Test
    fun mergedMoveLargerThanI16IsSplitWithoutLosingMovement() {
        val out = RecordingOutput()
        out.gate = CountDownLatch(1)
        val writer = newWriter(out)
        writer.start()
        writer.send(Protocol.keepalive())
        assertTrue(out.entered.await(3, TimeUnit.SECONDS))
        writer.send(Protocol.move(30000, 0))
        writer.send(Protocol.move(30000, 0))
        out.gate!!.countDown()
        waitFor { out.writes.size == 3 }
        writer.close()
        val moves = out.writes.drop(1).map { Protocol.decodeMove(payloadOf(it))!! }
        assertEquals(60000, moves.sumOf { it.first })
        assertTrue(moves.all { it.first in -32768..32767 })
    }

    @Test
    fun encryptionRunsOnTheWriterInQueueOrder() {
        val out = RecordingOutput()
        val counter = java.util.concurrent.atomic.AtomicInteger()
        val writer = LinkWriter("test", out, { plain -> byteArrayOf(counter.getAndIncrement().toByte()) + plain }, {})
        writer.start()
        for (i in 0 until 20) writer.send(Protocol.button(Protocol.BUTTON_LEFT, i % 2 == 0))
        waitFor { out.writes.size == 20 }
        writer.close()
        for (i in 0 until 20) {
            assertEquals("counter $i", i, payloadOf(out.writes[i])[0].toInt())
        }
    }

    @Test
    fun writeFailureIsReportedOnceAndLaterSendsAreRefused() {
        val out = RecordingOutput()
        out.failWith = IOException("broken pipe")
        val failure = AtomicReference<Exception>()
        val failed = CountDownLatch(1)
        val writer = newWriter(out) {
            failure.set(it)
            failed.countDown()
        }
        writer.start()
        writer.send(Protocol.button(Protocol.BUTTON_LEFT, true))
        assertTrue(failed.await(3, TimeUnit.SECONDS))
        assertEquals("broken pipe", failure.get().message)
        waitFor { !writer.send(Protocol.keepalive()) }
    }

    @Test
    fun closeWritesTheFinalMessageAfterQueuedOnes() {
        val out = RecordingOutput()
        val writer = newWriter(out)
        writer.start()
        writer.send(Protocol.button(Protocol.BUTTON_RIGHT, true))
        writer.close(Protocol.bye(Protocol.BYE_USER))
        val payloads = out.writes.map { payloadOf(it) }
        assertEquals(2, payloads.size)
        assertArrayEquals(Protocol.button(Protocol.BUTTON_RIGHT, true), payloads[0])
        assertArrayEquals(Protocol.bye(Protocol.BYE_USER), payloads[1])
        assertFalse(writer.send(Protocol.keepalive()))
    }

    // ----------------------------------------------------------------- MovePacer

    private class PacerRig {
        var now = 0L
        val emitted = ArrayList<Pair<Int, Int>>()
        val scheduled = ArrayList<Long>()
        val pacer = MovePacer({ now }, { dx, dy -> emitted.add(Pair(dx, dy)) }, { scheduled.add(it) })
        fun ms(value: Long) {
            now = value * 1_000_000L
        }
    }

    @Test
    fun firstMoveGoesOutAtOnce() {
        val rig = PacerRig()
        rig.ms(1000)
        rig.pacer.add(3f, -2f)
        assertEquals(listOf(Pair(3, -2)), rig.emitted)
        assertTrue(rig.scheduled.isEmpty())
    }

    @Test
    fun moveWithinFourMillisecondsIsAccumulatedAndFlushedByTheTimer() {
        val rig = PacerRig()
        rig.ms(1000)
        rig.pacer.add(1f, 0f)
        rig.ms(1002)
        rig.pacer.add(2f, 1f)
        rig.pacer.add(3f, 1f)
        assertEquals("nothing sent inside the 4 ms window", 1, rig.emitted.size)
        assertEquals("a single timer is scheduled", 1, rig.scheduled.size)
        assertEquals("timer fires when 4 ms have passed", 2_000_000L, rig.scheduled[0])
        rig.ms(1004)
        rig.pacer.flush()
        assertEquals(listOf(Pair(1, 0), Pair(5, 2)), rig.emitted)
    }

    @Test
    fun moveAfterFourMillisecondsIsSentAtOnce() {
        val rig = PacerRig()
        rig.ms(1000)
        rig.pacer.add(1f, 1f)
        rig.ms(1004)
        rig.pacer.add(2f, 2f)
        rig.ms(1008)
        rig.pacer.add(3f, 3f)
        assertEquals(listOf(Pair(1, 1), Pair(2, 2), Pair(3, 3)), rig.emitted)
        assertTrue(rig.scheduled.isEmpty())
    }

    @Test
    fun pendingMoveIsFlushedBeforeAButton() {
        val rig = PacerRig()
        rig.ms(1000)
        rig.pacer.add(1f, 0f)
        rig.ms(1001)
        rig.pacer.add(4f, 4f)
        assertEquals(1, rig.emitted.size)
        rig.pacer.flush() // what sendButton/sendScroll/sendZoom do first
        assertEquals(Pair(4, 4), rig.emitted.last())
        rig.pacer.flush()
        assertEquals("a second flush has nothing left", 2, rig.emitted.size)
    }

    @Test
    fun subPixelRemainderIsCarriedNotLost() {
        val rig = PacerRig()
        var total = 0
        for (i in 0 until 100) {
            rig.ms(1000L + i * 10L)
            rig.pacer.add(0.4f, 0f)
        }
        rig.pacer.flush()
        total = rig.emitted.sumOf { it.first }
        assertEquals("100 x 0.4 px", 40, total)
        assertTrue(rig.emitted.all { it.first == 1 })
    }

    @Test
    fun resetDropsPendingMovement() {
        val rig = PacerRig()
        rig.ms(1000)
        rig.pacer.add(1f, 0f)
        rig.ms(1001)
        rig.pacer.add(9f, 9f)
        rig.pacer.reset()
        rig.pacer.flush()
        assertEquals(1, rig.emitted.size)
    }

    // ------------------------------------------------------------ KeepAlivePolicy

    @Test
    fun keepAliveOnlyWhenTouchpadVisibleAndIdleFor100Ms() {
        val ms = 1_000_000L
        assertFalse(KeepAlivePolicy.due(true, 99 * ms))
        assertTrue(KeepAlivePolicy.due(true, 100 * ms))
        assertFalse(KeepAlivePolicy.due(false, 500 * ms))
    }

    // ----------------------------------------------------------- v1.1 messages

    @Test
    fun keepAliveLayoutAndTheMessagesOfTheWifiDirectEraAreNoLongerKnown() {
        assertArrayEquals(byteArrayOf(0x34), Protocol.keepalive())
        // 0x40-0x43 are unknown opcodes now: the PC's LINK_MODE / WIFI_OFFER are skipped, never parsed or answered.
        val unknown = byteArrayOf(0x43, 1)
        assertNull(Protocol.decodeMove(unknown))
        assertNull(Protocol.decodePong(unknown))
        assertNull(Protocol.decodeBye(unknown))
    }
}
