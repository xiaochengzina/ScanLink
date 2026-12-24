package com.lan.scanlink

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.Result
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.MultiFormatWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RobustDecoderTest {
    private fun render(content: String, format: BarcodeFormat, side: Int): IntArray {
        val matrix = MultiFormatWriter().encode(content, format, side, side, null)
        val width = matrix.width
        val height = matrix.height
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                pixels[y * width + x] = if (matrix.get(x, y)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
            }
        }
        return pixels
    }

    /** Squash the tonal range into a narrow light band and smear it, like a faded print. */
    private fun washedOut(pixels: IntArray, width: Int, height: Int, lo: Int, hi: Int, blur: Int): IntArray {
        val grey = IntArray(pixels.size)
        for (i in pixels.indices) {
            val v = pixels[i] and 0xFF
            grey[i] = lo + (hi - lo) * v / 255
        }
        if (blur <= 0) return IntArray(grey.size) { 0xFF000000.toInt() or (grey[it] shl 16) or (grey[it] shl 8) or grey[it] }
        val out = IntArray(grey.size)
        for (y in 0 until height) {
            for (x in 0 until width) {
                var sum = 0
                var n = 0
                for (dy in -blur..blur) {
                    for (dx in -blur..blur) {
                        val sx = x + dx
                        val sy = y + dy
                        if (sx < 0 || sy < 0 || sx >= width || sy >= height) continue
                        sum += grey[sy * width + sx]
                        n++
                    }
                }
                out[y * width + x] = sum / n
            }
        }
        return IntArray(out.size) { 0xFF000000.toInt() or (out[it] shl 16) or (out[it] shl 8) or out[it] }
    }

    private fun hybridOnly(pixels: IntArray, width: Int, height: Int, formats: List<BarcodeFormat>): Result? {
        val reader = MultiFormatReader()
        val hints = HashMap<DecodeHintType, Any>()
        hints[DecodeHintType.TRY_HARDER] = true
        hints[DecodeHintType.POSSIBLE_FORMATS] = formats
        reader.setHints(hints)
        return try {
            reader.decodeWithState(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(width, height, pixels))))
        } catch (error: Exception) {
            null
        }
    }

    @Test
    fun globalFallbackRescuesALowContrastFrame() {
        val side = 420
        val content = "MP2MEFDXMPNXB3B20003"
        val clean = render(content, BarcodeFormat.QR_CODE, side)
        val degraded = washedOut(clean, side, side, 178, 222, 2)
        // The premise of the change: on this kind of frame the local threshold finds nothing.
        assertNull(hybridOnly(degraded, side, side, ScanMode.AUTO.formats().toList()))
        val decoder = RobustDecoderFactory(ScanMode.AUTO.formats())
            .createDecoder(mapOf<DecodeHintType, Any>())
        val text = decoder.decode(RGBLuminanceSource(side, side, degraded))?.text
        assertEquals(content, text)
        // and a healthy frame still works
        assertNotNull(decoder.decode(RGBLuminanceSource(side, side, clean)))
    }

    @Test
    fun stillHonoursTheFormatRestriction() {
        val side = 400
        val itf = render("12345678", BarcodeFormat.ITF, side)
        val auto = RobustDecoderFactory(ScanMode.AUTO.formats()).createDecoder(mapOf<DecodeHintType, Any>())
        // ITF is excluded from auto: alternating polarity must not smuggle it back in
        val frames = (1..4).map { auto.decode(RGBLuminanceSource(side, side, itf))?.text }
        assertTrue("auto must not read ITF, got $frames", frames.none { it == "12345678" })
        val barcode = RobustDecoderFactory(ScanMode.BARCODE.formats()).createDecoder(mapOf<DecodeHintType, Any>())
        val allowed = (1..4).map { barcode.decode(RGBLuminanceSource(side, side, itf))?.text }
        assertTrue("barcode mode should still read ITF, got $allowed", allowed.contains("12345678"))
    }

    @Test
    fun reversedPolarityStillGetsItsTurn() {
        val side = 420
        val content = "https://adapter.asus.com/ARG_Cert"
        val normal = render(content, BarcodeFormat.QR_CODE, side)
        val dark = IntArray(normal.size) {
            val grey = 255 - (normal[it] and 0xFF)
            0xFF000000.toInt() or (grey shl 16) or (grey shl 8) or grey
        }
        val decoder = RobustDecoderFactory(ScanMode.AUTO.formats()).createDecoder(mapOf<DecodeHintType, Any>())
        val frames = (1..4).map { decoder.decode(RGBLuminanceSource(side, side, dark))?.text }
        assertTrue("reversed code should be read on its polarity turn, got $frames", frames.contains(content))
    }
}
