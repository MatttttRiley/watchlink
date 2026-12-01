package com.philbert.watchlink.ui

import androidx.camera.core.ImageProxy
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer

/**
 * Decodes a QR from a CameraX frame using the Y plane.
 *
 * CameraX 1.3.4 has no ImageProxy.toBitmap(). The Y plane of YUV_420_888 is
 * already luminance, which is the input ZXing's binarizer expects.
 */
object QrDecoder {
    private val hints = mapOf(
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
        DecodeHintType.CHARACTER_SET to "UTF-8",
        DecodeHintType.TRY_HARDER to java.lang.Boolean.TRUE,
    )

    fun decode(image: ImageProxy): String? {
        return try {
            val width = image.width
            val height = image.height
            val y = yPlane(image, width, height) ?: return null
            val source = PlanarYUVLuminanceSource(y, width, height, 0, 0, width, height, false)
            val binary = BinaryBitmap(HybridBinarizer(source))
            MultiFormatReader().apply { setHints(hints) }.decode(binary).text
        } catch (_: Exception) {
            null
        }
    }

    /** Packs plane 0 into a tight width*height luminance buffer, honoring stride. */
    private fun yPlane(image: ImageProxy, width: Int, height: Int): ByteArray? {
        if (width <= 0 || height <= 0 || image.planes.isEmpty()) return null
        val plane = image.planes[0]
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        if (rowStride <= 0 || pixelStride <= 0) return null
        val buffer = plane.buffer.duplicate()
        buffer.rewind()
        val out = ByteArray(width * height)
        val row = ByteArray(rowStride)
        var dst = 0
        for (rowIndex in 0 until height) {
            val readable = minOf(rowStride, buffer.remaining())
            if (readable <= 0) return null
            buffer.get(row, 0, readable)
            var src = 0
            repeat(width) {
                out[dst++] = if (src < readable) row[src] else 0
                src += pixelStride
            }
        }
        return out
    }
}
