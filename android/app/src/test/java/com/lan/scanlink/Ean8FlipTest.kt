package com.lan.scanlink

import com.google.zxing.BarcodeFormat
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import org.junit.Test

/**
 * Reproduction attempt for the field report: an EAN-13 label scanned at 90 degrees alternates
 * between the correct 13 digits and a checksum-valid EAN-8. Both new passes (the transpose rescue
 * and TRY_HARDER on the live path) give the one-dimensional readers more chances to hit a partial
 * row, so this drives the production decoder across many slightly different frames of one label.
 */
class Ean8FlipTest {

    private fun render(content: String, format: BarcodeFormat, w: Int, h: Int): Pair<IntArray, IntArray> {
        val m = com.google.zxing.MultiFormatWriter().encode(content, format, w, h, null)
        val width = m.width
        val height = m.height
        val grey = IntArray(width * height)
        for (y in 0 until height) for (x in 0 until width) grey[y * width + x] = if (m.get(x, y)) 0 else 255
        return Pair(grey, intArrayOf(width, height))
    }

    private fun greyToArgb(g: IntArray): IntArray =
        IntArray(g.size) { -0x1000000 or (g[it] shl 16) or (g[it] shl 8) or g[it] }

    /** Rotate by an arbitrary angle with nearest-neighbour sampling, on a wider canvas. */
    private fun rotateArbitrary(g: IntArray, w: Int, h: Int, degrees: Double): Pair<IntArray, IntArray> {
        val rad = Math.toRadians(degrees)
        val cos = Math.cos(rad)
        val sin = Math.sin(rad)
        val nw = Math.max(w, h)
        val nh = nw
        val out = IntArray(nw * nh) { 128 }
        for (y in 0 until nh) {
            for (x in 0 until nw) {
                val dx = x - nw / 2.0
                val dy = y - nh / 2.0
                val sx = (dx * cos + dy * sin + w / 2.0).toInt()
                val sy = (-dx * sin + dy * cos + h / 2.0).toInt()
                if (sx in 0 until w && sy in 0 until h) out[y * nw + x] = g[sy * w + sx]
            }
        }
        return Pair(out, intArrayOf(nw, nh))
    }

    private fun box(g: IntArray, w: Int, h: Int, r: Int): IntArray {
        if (r <= 0) return g
        var cur = g
        for (pass in 0 until 2) {
            val out = IntArray(cur.size)
            for (y in 0 until h) for (x in 0 until w) {
                var sum = 0
                var n = 0
                for (d in -r..r) {
                    val s = x + d
                    if (s < 0 || s >= w) continue
                    sum += cur[y * w + s]
                    n++
                }
                out[y * w + x] = sum / n
            }
            cur = out
        }
        return cur
    }

    @Test
    fun reportWhatOneLabelProducesAcrossFrames() {
        val content = "6975666819584"
        val (g, dims) = render(content, BarcodeFormat.EAN_13, 900, 220)
        val seen = LinkedHashMap<String, Int>()
        val formats = ScanMode.BARCODE.formats()
        for (trial in 0 until 60) {
            val angle = 90.0 + (trial % 7) * 1.5 - 4.5
            val blur = trial % 3
            val (rg, rd) = rotateArbitrary(g, dims[0], dims[1], angle)
            val plane = greyToArgb(box(rg, rd[0], rd[1], blur))
            val decoder = RobustDecoderFactory(formats)
                .createDecoder(mapOf<DecodeHintType, Any>())
            val text = (1..2).mapNotNull { decoder.decode(RGBLuminanceSource(rd[0], rd[1], plane))?.text }
                .firstOrNull() ?: "<none>"
            seen[text] = (seen[text] ?: 0) + 1
        }
        println("one EAN-13 label, 60 frames, EAN-8 flip reproduction:")
        seen.entries.sortedByDescending { it.value }.forEach { (k, v) -> println("  $v x  $k") }
    }
}
