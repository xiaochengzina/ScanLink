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
class RobustDecoder(reader: Reader) : Decoder(reader) {
    private var invertedNext = true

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
        return attempt(other) { GlobalHistogramBinarizer(it) }
    }

    private fun flip(source: LuminanceSource, inverted: Boolean): LuminanceSource = try {
        if (inverted) source.invert() else source
    } catch (error: Exception) {
        source
    }

    private fun attempt(source: LuminanceSource, binarizer: (LuminanceSource) -> com.google.zxing.Binarizer): Result? =
        attempt(BinaryBitmap(binarizer(source)))

    private fun attempt(bitmap: BinaryBitmap): Result? = try {
        val handle = reader
        // decodeWithState is the only form that honours the hints set on MultiFormatReader;
        // the plain decode() path silently ignores POSSIBLE_FORMATS.
        if (handle is MultiFormatReader) handle.decodeWithState(bitmap) else handle.decode(bitmap)
    } catch (error: Exception) {
        null
    }
}

/** Same format restriction the library's own factory applies, just with the sturdier decoder. */
class RobustDecoderFactory(private val formats: Collection<BarcodeFormat>) : DecoderFactory {
    override fun createDecoder(hints: Map<DecodeHintType, *>): Decoder {
        val reader = MultiFormatReader()
        val merged = HashMap<DecodeHintType, Any>()
        for ((key, value) in hints) {
            if (value != null) merged[key] = value
        }
        merged[DecodeHintType.POSSIBLE_FORMATS] = formats
        reader.setHints(merged)
        return RobustDecoder(reader)
    }
}
