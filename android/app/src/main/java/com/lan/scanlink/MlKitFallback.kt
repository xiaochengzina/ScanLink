package com.lan.scanlink

import android.os.SystemClock
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.zxing.BarcodeFormat
import com.google.zxing.LuminanceSource
import com.google.zxing.Result
import com.google.zxing.ResultMetadataType
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Last-resort decoder for frames zxing cannot read. The bundled model is linked into the APK at
 * build time, so this runs with no Google Play Services and no network - which matters both for the
 * phones in the warehouse and for the promise that scanned content never leaves the LAN.
 *
 * Only the luminance plane survives to this point in the pipeline (the library rotates and crops
 * the Y plane and drops the chroma), so a neutral chroma plane is synthesised. Barcode decoding
 * reads luminance only.
 */
object MlKitFallback {
    /** Stamped into Result metadata so the caller can ask for stricter confirmation. */
    const val MODEL_TAG = "mlkit"

    /** android.media.ImageFormat.NV21, spelled out: that framework class is not in the SDK stubs. */
    private const val NV21 = 17
    private const val WAIT_MS = 600L

    /** Formats with no ML Kit reader; zxing stays the only path for these. */
    internal val UNSUPPORTED = setOf(
        BarcodeFormat.MAXICODE, BarcodeFormat.RSS_14, BarcodeFormat.RSS_EXPANDED,
        BarcodeFormat.UPC_EAN_EXTENSION,
    )

    internal val TO_MLKIT = mapOf(
        BarcodeFormat.QR_CODE to Barcode.FORMAT_QR_CODE,
        BarcodeFormat.DATA_MATRIX to Barcode.FORMAT_DATA_MATRIX,
        BarcodeFormat.AZTEC to Barcode.FORMAT_AZTEC,
        BarcodeFormat.PDF_417 to Barcode.FORMAT_PDF417,
        BarcodeFormat.EAN_13 to Barcode.FORMAT_EAN_13,
        BarcodeFormat.EAN_8 to Barcode.FORMAT_EAN_8,
        BarcodeFormat.UPC_A to Barcode.FORMAT_UPC_A,
        BarcodeFormat.UPC_E to Barcode.FORMAT_UPC_E,
        BarcodeFormat.CODE_128 to Barcode.FORMAT_CODE_128,
        BarcodeFormat.CODE_93 to Barcode.FORMAT_CODE_93,
        BarcodeFormat.CODE_39 to Barcode.FORMAT_CODE_39,
        BarcodeFormat.CODABAR to Barcode.FORMAT_CODABAR,
        BarcodeFormat.ITF to Barcode.FORMAT_ITF,
    )

    private val FROM_MLKIT = TO_MLKIT.entries.associate { it.value to it.key }

    private val scanners = ConcurrentHashMap<Int, BarcodeScanner>()

    @Volatile
    private var disabled = false

    fun covers(formats: Collection<BarcodeFormat>): Boolean = formats.any { it in TO_MLKIT }

    /** Bound into the decoder factory so the model only runs after every zxing pass has failed. */
    fun forFormats(formats: Collection<BarcodeFormat>): ((LuminanceSource) -> Result?)? {
        if (disabled || !covers(formats)) return null
        var mask = 0
        for (format in formats) mask = mask or (TO_MLKIT[format] ?: 0)
        return { source -> decode(source, mask) }
    }

    private fun scanner(mask: Int): BarcodeScanner = scanners.getOrPut(mask) {
        BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder().setBarcodeFormats(mask).build(),
        )
    }

    private fun decode(source: LuminanceSource, mask: Int): Result? {
        if (disabled) return null
        return try {
            val width = source.width
            val height = source.height
            if (width < 32 || height < 32) return null
            val plane = source.matrix
            val frame = ByteArray(width * height + width * height / 2)
            System.arraycopy(plane, 0, frame, 0, width * height)
            java.util.Arrays.fill(frame, width * height, frame.size, 128.toByte())
            val image = InputImage.fromByteArray(frame, width, height, 0, NV21)
            val started = SystemClock.uptimeMillis()
            // Blocking is deliberate: this runs on the library's decode thread, never the UI
            // thread, and the wait is bounded so a wedged model cannot stall the frame loop.
            val barcodes = Tasks.await(scanner(mask).process(image), WAIT_MS, TimeUnit.MILLISECONDS)
            val hit = barcodes?.firstOrNull()?.let { barcode ->
                val text = barcode.rawValue ?: barcode.displayValue
                if (text.isNullOrEmpty()) null
                else Result(
                    text,
                    barcode.rawBytes,
                    null,
                    FROM_MLKIT[barcode.format] ?: BarcodeFormat.QR_CODE,
                ).apply {
                    // The UI treats a model-derived answer as less trustworthy than a thresholded
                    // one: it asks for an extra agreeing frame and marks the result. A thresholding
                    // failure is "no answer"; a model failure can be a confident wrong answer.
                    putMetadata(ResultMetadataType.OTHER, MODEL_TAG)
                }
            }
            if (hit != null) {
                // Timing only, never the content: the model runs on every frame zxing gave up on,
                // so this is the number that decides whether the fallback can stay unconditional.
                Log.i("ScanLink", "mlkit pass ${SystemClock.uptimeMillis() - started}ms on ${width}x$height")
            }
            hit
        } catch (error: TimeoutException) {
            Log.w("ScanLink", "mlkit frame timed out")
            null
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (error: Throwable) {
            // A missing native library must cost one log line, not the scan loop.
            if (!disabled) {
                disabled = true
                Log.w("ScanLink", "mlkit fallback switched off: ${error.javaClass.simpleName}")
            }
            null
        }
    }
}
