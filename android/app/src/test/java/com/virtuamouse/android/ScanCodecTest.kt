package com.virtuamouse.android

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScanCodecTest {

    @Test
    fun rotate90TurnsRowsIntoColumns() {
        // 3 x 2: [1 2 3 / 4 5 6] -> 2 x 3 clockwise: [4 1 / 5 2 / 6 3]
        val src = byteArrayOf(1, 2, 3, 4, 5, 6)
        assertArrayEquals(byteArrayOf(4, 1, 5, 2, 6, 3), ScanCodec.rotate90(src, 3, 2))
    }

    @Test
    fun torchStrengthUsesThirdsRoundedAndAtLeastOne() {
        assertEquals(0, ScanSettings.torchStrength(0, 10))
        assertEquals(1, ScanSettings.torchStrength(1, 2))
        assertEquals(1, ScanSettings.torchStrength(2, 2))
        assertEquals(2, ScanSettings.torchStrength(3, 2))
        assertEquals(3, ScanSettings.torchStrength(1, 10))
        assertEquals(7, ScanSettings.torchStrength(2, 10))
        assertEquals(10, ScanSettings.torchStrength(3, 10))
    }

    @Test
    fun decodesUprightAndRotatedQr() {
        val matrix = QRCodeWriter().encode("hello 123", BarcodeFormat.QR_CODE, 160, 160)
        val w = matrix.width
        val h = matrix.height
        val y = ByteArray(w * h) { i -> if (matrix.get(i % w, i / w)) 0 else 255.toByte() }
        val codec = ScanCodec()
        assertEquals("hello 123", codec.decodeY(y, w, h))
        assertEquals("hello 123", codec.decodeY(ScanCodec.rotate90(y, w, h), h, w))
        assertNull(codec.decodeY(ByteArray(64 * 64) { 255.toByte() }, 64, 64))
    }
}
