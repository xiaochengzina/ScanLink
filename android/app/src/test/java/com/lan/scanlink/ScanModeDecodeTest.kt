package com.lan.scanlink

import com.google.zxing.BarcodeFormat
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatWriter
import com.google.zxing.RGBLuminanceSource
import com.journeyapps.barcodescanner.DefaultDecoderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Drives the real production decoder, so this proves the mode actually narrows what the
 * viewfinder accepts rather than only what the chip says.
 */
class ScanModeDecodeTest {
    private fun luminance(format: BarcodeFormat, content: String, side: Int = 600): RGBLuminanceSource {
        val matrix = MultiFormatWriter().encode(content, format, side, if (format == BarcodeFormat.QR_CODE) side else 200, null)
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
    fun mixedPolarityReadsALightOnDarkCode() {
        // Reproduced from a real failure: a laser-etched QR on a power adapter is light marks on
        // a dark body, and the shipped scanType 0 never reads it at all. MixedDecoder alternates
        // polarity per frame (odd frames inverted, even frames normal), so a code held in view for
        // several frames is read - which is what a live viewfinder does.
        val content = "https://adapter.asus.com/ARG_Cert"
        val normal = luminance(BarcodeFormat.QR_CODE, content, 420)
        val dark = inverted(normal)
        val strict = DefaultDecoderFactory(ScanMode.AUTO.formats(), null, null, 0)
            .createDecoder(mapOf<DecodeHintType, Any>())
        val mixed = DefaultDecoderFactory(ScanMode.AUTO.formats(), null, null, 2)
            .createDecoder(mapOf<DecodeHintType, Any>())
        assertNull("scanType 0 must not read a reversed code", strict.decode(dark)?.text)
        val frames = listOf(mixed.decode(dark)?.text, mixed.decode(dark)?.text, mixed.decode(dark)?.text)
        assertTrue("mixed should read it on the inverted frames, got $frames", frames.contains(content))
        // A fresh mixed decoder spends its first frame on the inverted polarity, so an ordinary
        // code is read on the second one. In a live viewfinder that costs one frame, not a scan.
        val ordinary = DefaultDecoderFactory(ScanMode.AUTO.formats(), null, null, 2)
            .createDecoder(mapOf<DecodeHintType, Any>())
        val normalFrames = listOf(ordinary.decode(normal)?.text, ordinary.decode(normal)?.text)
        assertTrue("mixed must still read a normal code, got $normalFrames", normalFrames.contains(content))
    }

    private fun inverted(source: RGBLuminanceSource): RGBLuminanceSource {
        val luminance = source.matrix
        val pixels = IntArray(luminance.size)
        for (index in luminance.indices) {
            val grey = 255 - (luminance[index].toInt() and 0xFF)
            pixels[index] = -0x1000000 or (grey shl 16) or (grey shl 8) or grey
        }
        return RGBLuminanceSource(source.width, source.height, pixels)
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
