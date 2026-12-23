package com.lan.scanlink

import com.google.zxing.BarcodeFormat

/**
 * Which code types the viewfinder accepts.
 *
 * AUTO passes no format hint at all, which keeps it the decoder the app shipped with
 * before this option existed. The two lists follow zxing's own 1D/2D classification.
 */
enum class ScanMode {
    AUTO,
    BARCODE,
    QRCODE;

    fun formats(): Collection<BarcodeFormat>? = when (this) {
        AUTO -> null
        BARCODE -> ONE_D
        QRCODE -> TWO_D
    }

    /** The stored form, kept stable because it lives in SharedPreferences. */
    fun key(): String = name.lowercase()

    companion object {
        val ONE_D = listOf(
            BarcodeFormat.EAN_13, BarcodeFormat.EAN_8, BarcodeFormat.UPC_A, BarcodeFormat.UPC_E,
            BarcodeFormat.UPC_EAN_EXTENSION, BarcodeFormat.CODABAR,
            BarcodeFormat.CODE_39, BarcodeFormat.CODE_93, BarcodeFormat.CODE_128,
            BarcodeFormat.ITF, BarcodeFormat.RSS_14, BarcodeFormat.RSS_EXPANDED,
        )

        val TWO_D = listOf(
            BarcodeFormat.QR_CODE, BarcodeFormat.DATA_MATRIX, BarcodeFormat.AZTEC,
            BarcodeFormat.PDF_417, BarcodeFormat.MAXICODE,
        )

        fun of(key: String): ScanMode = entries.firstOrNull { it.key() == key } ?: AUTO
    }
}
