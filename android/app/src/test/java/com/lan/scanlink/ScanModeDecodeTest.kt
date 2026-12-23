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
        val matrix = MultiFormatWriter().encode(content, format, 600, 200, null)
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
        val decoder = DefaultDecoderFactory(mode.formats()).createDecoder(mapOf<DecodeHintType, Any>())
        return decoder.decode(luminance(format, content))?.text
    }

    @Test
    fun autoStillReadsTheEverydaySet() {
        assertEquals("SCAN-AUTO-42", read(ScanMode.AUTO, BarcodeFormat.QR_CODE, "SCAN-AUTO-42"))
        assertEquals("9781234567897", read(ScanMode.AUTO, BarcodeFormat.EAN_13, "9781234567897"))
        assertEquals("AB-129", read(ScanMode.AUTO, BarcodeFormat.CODE_128, "AB-129"))
        assertEquals("99148768", read(ScanMode.AUTO, BarcodeFormat.EAN_8, "99148768"))
    }

    @Test
    fun autoRefusesTheSymbologiesThatCannotBeVerified() {
        // A phantom numeric string can only come from a reader with no checksum, so refusing
        // these is the whole point of the default mode.
        assertNull(read(ScanMode.AUTO, BarcodeFormat.ITF, "12345678"))
        assertNull(read(ScanMode.AUTO, BarcodeFormat.CODABAR, "A1234567A"))
        assertNull(read(ScanMode.AUTO, BarcodeFormat.CODE_39, "1234567"))
    }

    @Test
    fun barcodeModeStillReadsThemOnDemand() {
        assertEquals("12345678", read(ScanMode.BARCODE, BarcodeFormat.ITF, "12345678"))
        assertEquals("1234567", read(ScanMode.BARCODE, BarcodeFormat.CODE_39, "1234567"))
    }

    @Test
    fun qrcodeModeIgnoresLinearCodes() {
        assertEquals("SCAN-QR-42", read(ScanMode.QRCODE, BarcodeFormat.QR_CODE, "SCAN-QR-42"))
        assertNull(read(ScanMode.QRCODE, BarcodeFormat.EAN_13, "9781234567897"))
    }
}
