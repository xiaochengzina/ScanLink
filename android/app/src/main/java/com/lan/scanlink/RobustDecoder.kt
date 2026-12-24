package com.lan.scanlink

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.MultiFormatReader
import com.google.zxing.Reader
import com.google.zxing.Result
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.journeyapps.barcodescanner.Decoder
import com.journeyapps.barcodescanner.DecoderFactory

/**
 * The library only ever uses HybridBinarizer, which thresholds inside small local blocks. That
 * is the right call against glare, but a uniformly washed-out label - light grey print, slightly
 * out of focus - collapses: every block looks like one tone, so the bars dissolve and the frame
 * yields nothing. A real asset tag photographed off a desk decoded at every scale under
 * GlobalHistogramBinarizer and never once under Hybrid, which is why this exists.
 *
 * Polarity still alternates per frame the way MixedDecoder does, so the light-on-dark engraved
 * codes stay reachable. The global pass only runs after the local one failed, and it is the
 * cheaper of the two algorithms.
 */
class RobustDecoder(
    reader: Reader,
    private val stretchReader: Reader,
    private val turnedReader: Reader? = null,
    private val fallback: ((LuminanceSource) -> Result?)? = null,
    private val fallbackEveryMs: Long = 0L,
    private val hasOneD: Boolean = false,
) : Decoder(reader) {
    private var invertedNext = true
    private var turnNext = false
    private var lastFallback = 0L

    override fun decode(source: LuminanceSource): Result? {
        val startInverted = invertedNext
        invertedNext = !invertedNext
        val primary = flip(source, startInverted)
        val other = flip(source, !startInverted)
        // The normal-polarity pass gets both thresholds: a washed-out label is a contrast
        // problem, not a polarity problem, so alternating polarity alone would miss it on every
        // other frame. The opposite polarity only gets the cheap global attempt.
        attempt(primary) { HybridBinarizer(it) }?.let { return it }
        attempt(primary) { GlobalHistogramBinarizer(it) }?.let { return it }
        attempt(other) { GlobalHistogramBinarizer(it) }?.let { return it }
        // Last resort for a print so faint that only a dozen grey levels separate bars from
        // spaces - beyond what either thresholding strategy recovers. The histogram stretch is
        // only attempted when the frame really is that narrow, so an ordinary frame pays nothing.
        val stretched = stretchContrast(primary)
        if (stretched != null) {
            // Only the strongly-checked formats: a stretched frame is manufactured contrast, and the
            // formats with a single mod-10 digit read phantoms out of texture once they are given it.
            attempt(stretched, stretchReader) { GlobalHistogramBinarizer(it) }?.let { return it }
        }
        // One-dimensional readers only scan horizontal rows, so a label whose bars run across the
        // frame - which is random in a warehouse, since nobody orients a sticker - is unreadable no
        // matter how sharp it is. Measured: Code128 / Code93 / EAN-13 / ITF / Code39 all fail at 90
        // degrees while 15 and 45 degrees are fine. Transposing the plane turns columns into rows.
        if (hasOneD) {
            // Both transposes are needed: one of them reads the bars reversed left-to-right, which
            // the one-dimensional readers reject. Alternating them per frame costs one extra pass
            // instead of two, and a held-still label is covered within two frames.
            val turned = rotated90(primary, turnNext)
            turnNext = !turnNext
            if (turned != null) {
                // Deliberately a narrower format set - see ScanMode.TURNED.
                val handle = turnedReader ?: reader
                attempt(turned, handle) { HybridBinarizer(it) }?.let { return it }
                attempt(turned, handle) { GlobalHistogramBinarizer(it) }?.let { return it }
            }
        }
        // A model-based decoder sees structures neither thresholding strategy can produce. But
        // "nothing in view" is the normal state of an open scanner, and on those frames zxing
        // always fails - so an unthrottled fallback runs the model continuously. Measured with a
        // blank viewfinder: 10.9% -> 23.9% CPU. The interval keeps the model off most idle frames
        // while two of its reads still land well inside the 700ms confirmation window.
        if (fallback == null) return null
        // Monotonic and JVM-testable, unlike SystemClock.uptimeMillis().
        val now = System.nanoTime()
        if (now - lastFallback < fallbackEveryMs * 1_000_000L) return null
        lastFallback = now
        return fallback.invoke(primary)
    }

    /**
     * Maps the 5th-to-95th percentile band onto full range. Returns null when the frame already
     * has a usable range (nothing to gain) or is so flat that stretching would only amplify
     * noise.
     */
    private fun stretchContrast(source: LuminanceSource): LuminanceSource? {
        val matrix = try {
            source.matrix
        } catch (error: Exception) {
            return null
        }
        val width = source.width
        val height = source.height
        val histogram = IntArray(256)
        for (value in matrix) histogram[value.toInt() and 0xFF]++
        val share = matrix.size / 20
        var low = 0
        var acc = 0
        while (low < 255 && acc < share) {
            acc += histogram[low]
            low++
        }
        var high = 255
        acc = 0
        while (high > low && acc < share) {
            acc += histogram[high]
            high--
        }
        val span = high - low
        if (span >= 96 || span < 6) return null
        val out = ByteArray(matrix.size)
        for (i in matrix.indices) {
            val v = matrix[i].toInt() and 0xFF
            val scaled = ((v - low) * 255 / span).coerceIn(0, 255)
            out[i] = scaled.toByte()
        }
        return object : LuminanceSource(width, height) {
            override fun getRow(row: Int, pixels: ByteArray?): ByteArray {
                val start = row * width
                val slice = out.copyOfRange(start, start + width)
                return if (pixels == null || pixels.size < width) slice else {
                    System.arraycopy(slice, 0, pixels, 0, width)
                    pixels
                }
            }

            override fun getMatrix() = out.copyOf()
        }
    }

    /**
     * Neither PlanarYUVLuminanceSource nor RGBLuminanceSource supports rotation, so the transpose
     * is built here: column y of the original becomes row y of the result.
     */
    private fun rotated90(source: LuminanceSource, reverse: Boolean): LuminanceSource? {
        val matrix = try {
            source.matrix
        } catch (error: Exception) {
            return null
        }
        val width = source.width
        val height = source.height
        val out = ByteArray(matrix.size)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                val value = matrix[row + x]
                out[if (reverse) (width - 1 - x) * height + y else x * height + y] = value
            }
        }
        return object : LuminanceSource(height, width) {
            override fun getRow(row: Int, pixels: ByteArray?): ByteArray {
                val start = row * height
                val slice = out.copyOfRange(start, start + height)
                return if (pixels == null || pixels.size < height) slice else {
                    System.arraycopy(slice, 0, pixels, 0, height)
                    pixels
                }
            }

            override fun getMatrix() = out.copyOf()
        }
    }

    private fun flip(source: LuminanceSource, inverted: Boolean): LuminanceSource = try {
        if (inverted) source.invert() else source
    } catch (error: Exception) {
        source
    }

    private fun attempt(
        source: LuminanceSource,
        binarizer: (LuminanceSource) -> com.google.zxing.Binarizer,
    ): Result? = attempt(BinaryBitmap(binarizer(source)), reader)

    private fun attempt(
        source: LuminanceSource,
        handle: Reader,
        binarizer: (LuminanceSource) -> com.google.zxing.Binarizer,
    ): Result? = attempt(BinaryBitmap(binarizer(source)), handle)

    private fun attempt(bitmap: BinaryBitmap, handle: Reader = reader): Result? = try {
        // decodeWithState is the only form that honours the hints set on MultiFormatReader;
        // the plain decode() path silently ignores POSSIBLE_FORMATS.
        if (handle is MultiFormatReader) handle.decodeWithState(bitmap) else handle.decode(bitmap)
    } catch (error: Exception) {
        null
    }
}

/** Same format restriction the library's own factory applies, just with the sturdier decoder. */
class RobustDecoderFactory(
    private val formats: Collection<BarcodeFormat>,
    private val fallback: ((LuminanceSource) -> Result?)? = null,
    private val fallbackEveryMs: Long = 0L,
) : DecoderFactory {
    override fun createDecoder(hints: Map<DecodeHintType, *>): Decoder {
        val merged = HashMap<DecodeHintType, Any>()
        for ((key, value) in hints) {
            if (value != null) merged[key] = value
        }
        // The library hands the factory only NEED_RESULT_POINT_CALLBACK, while still images have
        // always been decoded with TRY_HARDER - so after the two paths were unified onto this
        // decoder, the live view was still the weaker one on exactly the degraded frames that need
        // the extra search. Worst case measured on an undecodable 885x895 frame: 10ms -> 13ms.
        merged[DecodeHintType.TRY_HARDER] = true
        val oneD = formats.filter { it in ScanMode.TURNED }
        return RobustDecoder(
            readerFor(merged, formats),
            readerFor(HashMap(merged), ScanMode.STRETCHED),
            if (oneD.isEmpty()) null else readerFor(HashMap(merged), oneD),
            fallback,
            fallbackEveryMs,
            formats.any { it in ScanMode.ONE_D },
        )
    }

    private fun readerFor(hints: MutableMap<DecodeHintType, Any>, allowed: Collection<BarcodeFormat>): MultiFormatReader {
        hints[DecodeHintType.POSSIBLE_FORMATS] = allowed
        val reader = MultiFormatReader()
        reader.setHints(hints)
        return reader
    }
}
