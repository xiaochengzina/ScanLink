package com.lan.scanlink

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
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
        val content = "SCANLINKTESTSERIAL01"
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
    fun autoContrastRescuesAnAlmostFlatFrame() {
        // Only about 15 grey levels separate bars from spaces: neither threshold strategy on its
        // own recovers it, so the decoder has to stretch the histogram first.
        val side = 420
        val content = "SCANLINKTESTSERIAL01"
        val clean = render(content, BarcodeFormat.QR_CODE, side)
        val flat = washedOut(clean, side, side, 195, 210, 0)
        assertNull(hybridOnly(flat, side, side, ScanMode.AUTO.formats().toList()))
        val decoder = RobustDecoderFactory(ScanMode.AUTO.formats()).createDecoder(mapOf<DecodeHintType, Any>())
        val frames = (1..2).map { decoder.decode(RGBLuminanceSource(side, side, flat))?.text }
        assertEquals("flat frame should decode on one of $frames", content, frames.firstOrNull { it != null })
    }

    @Test
    fun everyScanModeFormatHasAFallbackDecision() {
        // Adding a code type to a scan mode without deciding whether the model covers it would
        // pass silently otherwise: frames would reach the fallback and that type would never be
        // offered to it.
        val used = (ScanMode.AUTO.formats() + ScanMode.BARCODE.formats() + ScanMode.QRCODE.formats()).toSet()
        val decided = MlKitFallback.TO_MLKIT.keys + MlKitFallback.UNSUPPORTED
        assertTrue("no fallback decision for: ${used - decided}", (used - decided).isEmpty())
    }

    @Test
    fun modelFallbackIsThrottledOnTheLivePath() {
        // "Nothing in view" is the normal state of an open scanner, and zxing fails on every one of
        // those frames - unthrottled, the model runs continuously (measured: 10.9% -> 23.9% CPU).
        val side = 320
        val random = java.util.Random(11L)
        val noise = IntArray(side * side) {
            val v = 40 + random.nextInt(170)
            -0x1000000 or (v shl 16) or (v shl 8) or v
        }
        var calls = 0
        val fake: (LuminanceSource) -> Result? = {
            calls += 1
            Result("from-model", null, null, BarcodeFormat.QR_CODE)
        }
        val decoder = RobustDecoderFactory(ScanMode.AUTO.formats(), fake, 60_000L)
            .createDecoder(mapOf<DecodeHintType, Any>())
        val source = { RGBLuminanceSource(side, side, noise) }
        assertEquals("from-model", decoder.decode(source())?.text)
        assertNull("second frame inside the interval must not reach the model", decoder.decode(source()))
        assertEquals(1, calls)
    }

    @Test
    fun modelFallbackRunsOnlyAfterEveryThresholdStrategyFailed() {
        val side = 420
        val content = "SCANLINKTESTSERIAL01"
        val clean = render(content, BarcodeFormat.QR_CODE, side)
        var calls = 0
        val fake: (LuminanceSource) -> Result? = {
            calls += 1
            Result("from-model", null, null, BarcodeFormat.QR_CODE)
        }
        val decoder = RobustDecoderFactory(ScanMode.AUTO.formats(), fake)
            .createDecoder(mapOf<DecodeHintType, Any>())
        // A readable frame must not pay the model's latency.
        assertEquals(content, decoder.decode(RGBLuminanceSource(side, side, clean))?.text)
        assertEquals("fallback ran on a frame zxing already decoded", 0, calls)
        // A frame with no code in it at all is the only thing that hands the plane over.
        val random = java.util.Random(7L)
        val noise = IntArray(side * side) {
            val v = 40 + random.nextInt(170)
            -0x1000000 or (v shl 16) or (v shl 8) or v
        }
        assertEquals("from-model", decoder.decode(RGBLuminanceSource(side, side, noise))?.text)
        assertTrue("fallback never ran on an undecodable frame", calls > 0)
    }

    @Test
    fun textureFramesProduceNoPhantomCodes() {
        // The regression this guards: the histogram stretch turns noise into manufactured
        // contrast, and with the weak formats allowed it invented an EAN-8 in 3 of 200 frames.
        val side = 480
        val decoder = RobustDecoderFactory(ScanMode.AUTO.formats()).createDecoder(mapOf<DecodeHintType, Any>())
        val phantoms = ArrayList<String>()
        for (trial in 0 until 120) {
            val random = java.util.Random(4000L + trial)
            val grey = IntArray(side * side)
            for (i in grey.indices) grey[i] = 90 + random.nextInt(120)
            val px = IntArray(grey.size)
            // clump it, so it resembles a woven mat rather than TV static
            for (y in 1 until side - 1) {
                for (x in 1 until side - 1) {
                    var sum = 0
                    for (dy in -1..1) for (dx in -1..1) sum += grey[(y + dy) * side + x + dx]
                    val v = sum / 9
                    px[y * side + x] = -0x1000000 or (v shl 16) or (v shl 8) or v
                }
            }
            decoder.decode(RGBLuminanceSource(side, side, px))?.let { phantoms.add("frame $trial: $it") }
        }
        assertTrue("phantom reads on plain texture: $phantoms", phantoms.isEmpty())
    }

    @Test
    fun stretchedPassRefusesTheWeaklyCheckedFormats() {
        // EAN-8 has one mod-10 digit, and stretched noise produced phantom EAN-8 reads in 3 of 200
        // speckle frames. The last-resort pass therefore must not offer it.
        val side = 420
        val content = "99148768"
        val clean = render(content, BarcodeFormat.EAN_8, 420)
        val flat = washedOut(clean, side, side, 195, 210, 2)
        val decoder = RobustDecoderFactory(ScanMode.AUTO.formats()).createDecoder(mapOf<DecodeHintType, Any>())
        val frames = (1..4).map { decoder.decode(RGBLuminanceSource(side, side, flat))?.text }
        assertTrue("EAN-8 must not come back from the stretched pass, got $frames", frames.none { it == content })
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

    @Test
    fun transposedPassDoesNotOfferTheConfusableShortFormats() {
        // Field regression: with the transpose rescue enabled, a real EAN-13 label on a real Honor
        // alternated between the correct 13 digits and a checksum-valid EAN-8, and the wrong value
        // reached the spreadsheet. A scan row in the transposed frame can cross only part of the
        // bars, and EAN-8 reuses EAN-13's left-hand encodings, so the short formats stay out.
        assertTrue("EAN-8 must not be offered to the transposed pass", BarcodeFormat.EAN_8 !in ScanMode.TURNED)
        assertTrue("UPC-E must not be offered to the transposed pass", BarcodeFormat.UPC_E !in ScanMode.TURNED)
        assertTrue(
            "the long codes the rescue exists for must stay in",
            listOf(BarcodeFormat.EAN_13, BarcodeFormat.UPC_A, BarcodeFormat.CODE_128, BarcodeFormat.CODE_93)
                .all { it in ScanMode.TURNED },
        )
        assertEquals(ScanMode.ONE_D.size - 2, ScanMode.TURNED.size)
    }

    @Test
    fun oneDimensionalCodesReadInAnyOrientation() {
        // zxing's one-dimensional readers only scan horizontal rows, so a label whose bars run
        // across the frame used to be unreadable however sharp it was - and in a warehouse the
        // sticker orientation is random. Measured before the fix: Code128, Code93, EAN-13, ITF and
        // Code39 all failed at 90 and 270 degrees while 15 and 45 degrees were fine.
        val cases = listOf(
            Triple("MP2MEFDXMPNXB3B20003", BarcodeFormat.CODE_128, 600),
            Triple("SCANLINK-93-A", BarcodeFormat.CODE_93, 600),
            Triple("6901234567892", BarcodeFormat.EAN_13, 600),
            Triple("1234567890", BarcodeFormat.ITF, 600),
            Triple("SCAN39", BarcodeFormat.CODE_39, 600),
        )
        for ((content, format, side) in cases) {
            val matrix = com.google.zxing.MultiFormatWriter().encode(content, format, side, 240, null)
            val width = matrix.width
            val height = matrix.height
            val base = IntArray(width * height)
            for (y in 0 until height) for (x in 0 until width) {
                base[y * width + x] = if (matrix.get(x, y)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
            }
            val decoder = RobustDecoderFactory(ScanMode.BARCODE.formats())
                .createDecoder(mapOf<DecodeHintType, Any>())
            for (turn in 0..3) {
                var px = base
                var w = width
                var h = height
                repeat(turn) {
                    val out = IntArray(px.size)
                    for (y in 0 until h) for (x in 0 until w) out[x * h + (h - 1 - y)] = px[y * w + x]
                    px = out
                    val t = w
                    w = h
                    h = t
                }
                // Polarity and transpose direction alternate per frame, so a held-still label is
                // covered over successive frames rather than within a single call.
                val read = (1..4).map { decoder.decode(RGBLuminanceSource(w, h, px))?.text }
                assertTrue("$format at ${turn * 90} degrees should read, got $read", read.contains(content))
                val other = read.filterNotNull().filter { it != content }
                assertTrue("$format at ${turn * 90} degrees flip-flopped to $other", other.isEmpty())
            }
        }
    }
}
