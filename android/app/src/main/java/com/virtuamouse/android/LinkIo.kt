package com.virtuamouse.android

import java.io.OutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.roundToInt

/**
 * Pure JVM send-path pieces (no android.*), so they can be unit tested.
 */

/** Writes one frame (u16 length + payload) with a SINGLE write call, then flushes. */
fun writeFrameOnce(output: OutputStream, payload: ByteArray) {
    output.write(Protocol.encodeFrame(payload))
    output.flush()
}

/**
 * Timing and sizing rules of the link, in one place (and pure JVM, so unit tested).
 */
object LinkPolicy {
    /** The phone sends a PING this often; the PC answers with a PONG. */
    const val PING_INTERVAL_MS = 1000L

    /** No PONG and no other frame from the PC for this long = the link is lost (the PC uses 8 s too). */
    const val LINK_TIMEOUT_MS = 8000L

    /** A socket write that has been blocked this long means the link is dead: do not wait for the OS. */
    const val WRITE_STALL_MS = 3000L

    /** Round trips slower than this are written to the diagnostic log. */
    const val RTT_SPIKE_MS = 200L

    /** MOVE spacing: 125 Hz on Bluetooth, 250 Hz on USB. */
    const val BLUETOOTH_MOVE_INTERVAL_NANOS = 8_000_000L
    const val USB_MOVE_INTERVAL_NANOS = 4_000_000L

    /** Reconnect delays: the first retry is immediate, then 0.5, 1, 2, 4, 8 and 15 s (15 s from then on). */
    val RECONNECT_DELAYS_MS = longArrayOf(0L, 500L, 1000L, 2000L, 4000L, 8000L, 15000L)

    fun reconnectDelayMs(attempt: Int): Long =
        RECONNECT_DELAYS_MS[attempt.coerceIn(0, RECONNECT_DELAYS_MS.size - 1)]

    fun moveIntervalNanos(usbActive: Boolean): Long =
        if (usbActive) USB_MOVE_INTERVAL_NANOS else BLUETOOTH_MOVE_INTERVAL_NANOS

    fun linkTimedOut(nowMs: Long, lastReceivedMs: Long): Boolean = nowMs - lastReceivedMs > LINK_TIMEOUT_MS

    fun writeStalled(blockedNanos: Long): Boolean = blockedNanos > TimeUnit.MILLISECONDS.toNanos(WRITE_STALL_MS)
}

/**
 * One writer thread per link. Plain messages are queued; the writer thread encrypts them (so the
 * AES-GCM counter order is the wire order) and writes each frame with one write + flush.
 *
 * The queue is bounded and never blocks the caller: an incoming MOVE is merged into a MOVE that is
 * already last in the queue (BUTTON/SCROLL/ZOOM are never merged or dropped). When the writer is stuck in
 * a blocked socket write and the queue is full, further MOVEs are folded into the newest queued MOVE (or
 * dropped when there is none) and the two oldest queued MOVEs are folded together to make room for a
 * BUTTON/SCROLL/ZOOM.
 * [blockedNanos] tells the owner how long the writer thread has been inside one write.
 */
class LinkWriter(
    name: String,
    private val output: OutputStream,
    private val encrypt: (ByteArray) -> ByteArray,
    private val onFailure: (Exception) -> Unit,
    private val nanoClock: () -> Long = System::nanoTime,
    private val maxQueued: Int = DEFAULT_MAX_QUEUED
) {
    companion object {
        const val DEFAULT_MAX_QUEUED = 256
    }

    private sealed class Item {
        class Msg(val plain: ByteArray) : Item()
        class Move(var dx: Int, var dy: Int) : Item()
        object Stop : Item()
    }

    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()
    private val items = ArrayDeque<Item>()
    private val thread = Thread({ runLoop() }, "vm-writer-$name").apply { isDaemon = true }

    @Volatile
    private var closed = false

    @Volatile
    private var failed = false

    @Volatile
    private var writeStartedNanos = 0L

    @Volatile
    var lastWriteNanos: Long = nanoClock()
        private set

    @Volatile
    var framesWritten: Long = 0
        private set

    fun start() {
        lastWriteNanos = nanoClock()
        thread.start()
    }

    /** Queues a plaintext message. Never blocks. */
    fun send(plain: ByteArray): Boolean {
        if (closed || failed) return false
        val move = Protocol.decodeMove(plain)
        lock.withLock {
            if (closed || failed) return false
            if (move != null) {
                val tail = items.lastOrNull()
                if (tail is Item.Move) {
                    tail.dx += move.first
                    tail.dy += move.second
                    return true
                }
                if (items.size >= maxQueued) {
                    // Writer stuck and queue full: keep the movement by folding it into the newest queued MOVE.
                    val newest = items.lastOrNull { it is Item.Move } as? Item.Move
                    if (newest != null) {
                        newest.dx += move.first
                        newest.dy += move.second
                    }
                    return true
                }
                items.addLast(Item.Move(move.first, move.second))
            } else {
                // Never drop a BUTTON/SCROLL/ZOOM: when full, make room by folding the two oldest MOVEs into one.
                if (items.size >= maxQueued) mergeTwoOldestMoves()
                items.addLast(Item.Msg(plain))
            }
            notEmpty.signal()
        }
        return true
    }

    private fun mergeTwoOldestMoves() {
        val first = items.indexOfFirst { it is Item.Move }
        if (first < 0) return
        val second = (first + 1 until items.size).firstOrNull { items[it] is Item.Move } ?: return
        val a = items[first] as Item.Move
        val b = items[second] as Item.Move
        b.dx += a.dx
        b.dy += a.dy
        items.removeAt(first)
    }

    fun idleNanos(): Long = nanoClock() - lastWriteNanos

    /** Messages queued and not yet taken by the writer thread. */
    fun pending(): Int = lock.withLock { items.size }

    /** How long the writer thread has been blocked inside the current write (0 when it is not writing). */
    fun blockedNanos(): Long {
        val started = writeStartedNanos
        return if (started == 0L) 0L else (nanoClock() - started).coerceAtLeast(0L)
    }

    /**
     * Stops the writer. An optional final message (BYE) is written first. Waits briefly for the
     * thread so the final frame leaves before the caller closes the socket.
     */
    fun close(finalPlain: ByteArray? = null, waitMs: Long = 250) {
        if (closed) return
        lock.withLock {
            if (finalPlain != null && !failed) items.addLast(Item.Msg(finalPlain))
            closed = true
            items.addLast(Item.Stop)
            notEmpty.signal()
        }
        if (Thread.currentThread() !== thread && thread.isAlive) {
            try {
                thread.join(waitMs)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun takeBatch(): List<Item> {
        lock.withLock {
            while (items.isEmpty()) notEmpty.await()
            val batch = ArrayList<Item>(items)
            items.clear()
            return batch
        }
    }

    private fun runLoop() {
        try {
            while (true) {
                for (item in takeBatch()) {
                    when (item) {
                        is Item.Stop -> return
                        is Item.Move -> writeMove(item.dx, item.dy)
                        is Item.Msg -> writePlain(item.plain)
                    }
                }
            }
        } catch (e: InterruptedException) {
            // closed
        } catch (e: Exception) {
            val wasClosed = closed
            failed = true
            closed = true
            lock.withLock { items.clear() }
            // A write that fails because the owner closed the socket on purpose is not a new failure.
            if (!wasClosed) onFailure(e)
        }
    }

    private fun writeMove(dxIn: Int, dyIn: Int) {
        // A merged MOVE can exceed i16: split so no movement is lost to clamping.
        var dx = dxIn
        var dy = dyIn
        while (dx != 0 || dy != 0) {
            val cx = dx.coerceIn(-32768, 32767)
            val cy = dy.coerceIn(-32768, 32767)
            writePlain(Protocol.move(cx, cy))
            dx -= cx
            dy -= cy
        }
    }

    private fun writePlain(plain: ByteArray) {
        val frame = encrypt(plain)
        writeStartedNanos = nanoClock().let { if (it == 0L) 1L else it }
        try {
            writeFrameOnce(output, frame)
        } finally {
            writeStartedNanos = 0L
        }
        lastWriteNanos = nanoClock()
        framesWritten++
    }
}

/**
 * MOVE pacing: a MOVE goes out at once when at least [intervalNanos] passed since the last one, otherwise
 * the movement is accumulated and flushed by a timer. Sub-pixel remainders are kept. The interval is read on
 * every call so the owner can change it when the active link changes (8 ms Bluetooth, 4 ms USB).
 */
class MovePacer(
    private val nanoClock: () -> Long,
    private val emit: (dx: Int, dy: Int) -> Unit,
    private val scheduleFlush: (delayNanos: Long) -> Unit,
    private val intervalNanos: () -> Long = { MIN_INTERVAL_NANOS }
) {
    companion object {
        const val MIN_INTERVAL_NANOS = 4_000_000L
    }

    private val lock = Any()
    private var accDx = 0.0
    private var accDy = 0.0
    private var lastMoveAt = Long.MIN_VALUE / 2
    private var flushScheduled = false

    fun add(dx: Float, dy: Float) {
        synchronized(lock) {
            accDx += dx
            accDy += dy
            val interval = intervalNanos()
            val elapsed = nanoClock() - lastMoveAt
            if (elapsed >= interval) {
                emitLocked()
            } else if (!flushScheduled) {
                flushScheduled = true
                scheduleFlush((interval - elapsed).coerceAtLeast(1_000_000L))
            }
        }
    }

    /** Timer flush, or "flush the pending MOVE before a BUTTON/SCROLL/ZOOM". */
    fun flush() {
        synchronized(lock) {
            flushScheduled = false
            emitLocked()
        }
    }

    fun reset() {
        synchronized(lock) {
            accDx = 0.0
            accDy = 0.0
            flushScheduled = false
        }
    }

    private fun emitLocked() {
        val dx = accDx.roundToInt()
        val dy = accDy.roundToInt()
        if (dx == 0 && dy == 0) return
        accDx -= dx
        accDy -= dy
        lastMoveAt = nanoClock()
        emit(dx, dy)
    }
}

/**
 * Decides when a KEEPALIVE is due: a mouse screen is visible, the link is Bluetooth (never USB) and
 * nothing at all was written for [INTERVAL_MS].
 */
object KeepAlivePolicy {
    const val INTERVAL_MS = 100L

    fun due(touchpadVisible: Boolean, idleNanos: Long, usbActive: Boolean = false): Boolean =
        touchpadVisible && !usbActive && idleNanos >= TimeUnit.MILLISECONDS.toNanos(INTERVAL_MS)
}
