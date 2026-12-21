package com.virtuamouse.android

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.nio.ByteBuffer

/** Decodes barcodes and QR codes from the camera Y plane with zxing core (upright and rotated 90°). */
class ScanCodec {

    private val reader = MultiFormatReader()
    private val hints: Map<DecodeHintType, Any> = mapOf(
        DecodeHintType.TRY_HARDER to java.lang.Boolean.TRUE,
        DecodeHintType.POSSIBLE_FORMATS to FORMATS
    )

    /** Reads the Y plane of a YUV_420_888 frame into a compact width x height array. */
    fun readY(buffer: ByteBuffer, rowStride: Int, pixelStride: Int, width: Int, height: Int): ByteArray {
        val out = ByteArray(width * height)
        val dup = buffer.duplicate()
        dup.rewind()
        val limit = dup.limit()
        if (pixelStride == 1 && rowStride >= width) {
            for (row in 0 until height) {
                val start = row * rowStride
                if (start >= limit) break
                val count = minOf(width, limit - start)
                dup.position(start)
                dup.get(out, row * width, count)
            }
        } else {
            for (row in 0 until height) {
                val rowStart = row * rowStride
                if (rowStart >= limit) break
                for (col in 0 until width) {
                    val index = rowStart + col * pixelStride
                    if (index >= limit) break
                    out[row * width + col] = dup.get(index)
                }
            }
        }
        return out
    }

    /** Decodes a luminance frame, trying it upright first and then rotated 90° (vertical barcodes). */
    fun decodeY(y: ByteArray, width: Int, height: Int): String? {
        if (width < 8 || height < 8) return null
        decodeOne(y, width, height)?.let { return it }
        if (width == height) return null
        return decodeOne(rotate90(y, width, height), height, width)
    }

    private fun decodeOne(y: ByteArray, width: Int, height: Int): String? {
        return try {
            val source = PlanarYUVLuminanceSource(y, width, height, 0, 0, width, height, false)
            val bitmap = BinaryBitmap(HybridBinarizer(source))
            reader.setHints(hints)
            reader.decodeWithState(bitmap).text
        } catch (e: Exception) {
            null
        } finally {
            reader.reset()
        }
    }

    companion object {
        private val FORMATS = listOf(
            BarcodeFormat.QR_CODE,
            BarcodeFormat.DATA_MATRIX,
            BarcodeFormat.EAN_13,
            BarcodeFormat.EAN_8,
            BarcodeFormat.UPC_A,
            BarcodeFormat.UPC_E,
            BarcodeFormat.CODE_128,
            BarcodeFormat.CODE_39,
            BarcodeFormat.CODE_93,
            BarcodeFormat.ITF,
            BarcodeFormat.CODABAR,
            BarcodeFormat.PDF_417,
            BarcodeFormat.AZTEC
        )

        /** Rotates a width x height luminance array 90° clockwise (result is height x width). */
        fun rotate90(src: ByteArray, width: Int, height: Int): ByteArray {
            val dst = ByteArray(width * height)
            for (y in 0 until height) {
                val row = y * width
                for (x in 0 until width) {
                    dst[x * height + (height - 1 - y)] = src[row + x]
                }
            }
            return dst
        }
    }
}
