package com.virtuamouse.android

import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertEquals
import org.junit.Test

class RgbaFrameBufferTest {

    private fun direct(bytes: ByteArray): ByteBuffer = ByteBuffer.allocateDirect(bytes.size).also { it.put(bytes); it.rewind() }

    private fun content(b: ByteBuffer): ByteArray = ByteArray(b.remaining()).also { b.duplicate().get(it) }

    @Test
    fun aTightDirectPlaneIsPassedOnWithoutACopy() {
        val plane = direct(ByteArray(3 * 2 * 4) { it.toByte() })
        val out = RgbaFrameBuffer().pixels(plane, rowStride = 12, width = 3, height = 2)
        assertSame(plane, out)
    }

    @Test
    fun paddedRowsArePackedAndTheLastRowMayBeShort() {
        // 3 pixels per row (12 bytes) but a stride of 16: 4 padding bytes (0xFF) after every row except the last.
        val rows = listOf(ByteArray(12) { 1 }, ByteArray(12) { 2 }, ByteArray(12) { 3 })
        val padded = ByteArray(16 * 2 + 12)
        rows.forEachIndexed { y, r -> r.copyInto(padded, y * 16) }
        for (y in 0..1) for (k in 12..15) padded[y * 16 + k] = -1
        val out = RgbaFrameBuffer().pixels(direct(padded), rowStride = 16, width = 3, height = 3)
        assertEquals(36, out.capacity())
        assertArrayEquals(rows[0] + rows[1] + rows[2], content(out))
    }

    @Test
    fun aHeapBufferIsCopiedIntoADirectOneAndTheBufferIsReused() {
        val heap = ByteBuffer.wrap(ByteArray(2 * 2 * 4) { it.toByte() })
        val frames = RgbaFrameBuffer()
        val a = frames.pixels(heap, rowStride = 8, width = 2, height = 2)
        assertNotSame(heap, a)
        assertEquals(true, a.isDirect)
        assertArrayEquals(ByteArray(16) { it.toByte() }, content(a))
        val b = frames.pixels(heap, rowStride = 8, width = 2, height = 2)
        assertSame(a, b)
    }
}
