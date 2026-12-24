package com.lan.scanlink

import com.google.zxing.BarcodeFormat

/**
 * Which code types the viewfinder accepts.
 *
 * AUTO is "every symbology zxing can actually verify". The six left out are the ones whose
 * readers never raise a checksum error, so a run of bars invented out of a textured surface
 * passes straight through - that is where the phantom codes come from. They stay available in
 * BARCODE for the day someone really does need one.
 */
enum class ScanMode {
    AUTO,
    BARCODE,
    QRCODE;

    fun formats(): Collection<BarcodeFormat> = when (this) {
        AUTO -> VERIFIED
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

        /**
         * Checked against the bundled zxing 3.5.3 jar, not against documentation: Code128,
         * Code93 and the EAN/UPC family raise ChecksumException, and every 2D format carries
         * Reed-Solomon. Code39 only checks when ASSUME_CODE_39_CHECK_DIGIT is set; Codabar, ITF,
         * the two RSS symbols and the EAN-2/EAN-5 add-on readers raise nothing at all - verified
         * by counting ChecksumException references in each class.
         */
        val UNVERIFIED = listOf(
            BarcodeFormat.CODE_39, BarcodeFormat.CODABAR, BarcodeFormat.ITF,
            BarcodeFormat.RSS_14, BarcodeFormat.RSS_EXPANDED, BarcodeFormat.UPC_EAN_EXTENSION,
        )

        val VERIFIED = (ONE_D + TWO_D).filter { it !in UNVERIFIED }

        /**
         * The subset allowed for the last-resort histogram stretch. Stretching noise into full
         * contrast hands the binariser a picture that looks like clean bars, and over 200 speckle
         * frames that produced three phantom reads - all of them EAN-8, whose single mod-10 digit
         * is the weakest gate in the set. Restricting this pass to the seven formats with real
         * error correction took those three down to zero.
         */
        val STRETCHED = listOf(
            BarcodeFormat.QR_CODE, BarcodeFormat.DATA_MATRIX, BarcodeFormat.AZTEC,
            BarcodeFormat.PDF_417, BarcodeFormat.MAXICODE, BarcodeFormat.CODE_128, BarcodeFormat.CODE_93,
        )

        /**
         * Formats offered to the transposed pass that rescues one-dimensional codes lying on their
         * side. Two-dimensional readers handle rotation themselves, so only the 1-D set is needed -
         * and EAN-8 / UPC-E are deliberately left out: in a transposed frame a scan row can cross
         * only part of the bars, and because EAN-8 shares its left-hand encodings with EAN-13 that
         * partial read comes out as a checksum-valid short code. Observed on a real Honor against a
         * real EAN-13 label, where the wrong EAN-8 reached the spreadsheet.
         */
        val TURNED = ONE_D.filter { it != BarcodeFormat.EAN_8 && it != BarcodeFormat.UPC_E }

        fun of(key: String): ScanMode = entries.firstOrNull { it.key() == key } ?: AUTO
    }
}
