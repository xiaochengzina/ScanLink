package com.lan.scanlink

import com.google.zxing.BarcodeFormat
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatWriter
import com.google.zxing.RGBLuminanceSource
import com.journeyapps.barcodescanner.DefaultDecoderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Drives the real production decoder, so this proves the mode actually narrows what the
 * viewfinder accepts rather than only what the chip says.
 */
class ScanModeDecodeTest {
    private fun luminance(format: BarcodeFormat, content: String): RGBLuminanceSource {
        val matrix = MultiFormatWriter().encode(content, format, 400, 400, null)
        val width = matrix.width
        val height = matrix.height
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                pixels[y * width + x] = if (matrix.get(x, y)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
            }
        }
        return RGBLuminanceSource(width, height, pixels)
    }

    private fun read(mode: ScanMode, format: BarcodeFormat, content: String): String? {
        val factory = mode.formats()?.let { DefaultDecoderFactory(it) } ?: DefaultDecoderFactory()
        return factory.createDecoder(mapOf<DecodeHintType, Any>()).decode(luminance(format, content))?.text
    }

    @Test
    fun autoReadsBothFamilies() {
        assertEquals("SCAN-AUTO-42", read(ScanMode.AUTO, BarcodeFormat.QR_CODE, "SCAN-AUTO-42"))
        assertEquals("9781234567897", read(ScanMode.AUTO, BarcodeFormat.EAN_13, "9781234567897"))
    }

    @Test
    fun barcodeModeIgnoresQrCodes() {
        assertNull(read(ScanMode.BARCODE, BarcodeFormat.QR_CODE, "SCAN-BAR-42"))
        assertEquals("9781234567897", read(ScanMode.BARCODE, BarcodeFormat.EAN_13, "9781234567897"))
    }

    @Test
    fun qrcodeModeIgnoresLinearCodes() {
        assertEquals("SCAN-QR-42", read(ScanMode.QRCODE, BarcodeFormat.QR_CODE, "SCAN-QR-42"))
        assertNull(read(ScanMode.QRCODE, BarcodeFormat.EAN_13, "9781234567897"))
    }
}
