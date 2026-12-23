package com.lan.scanlink

import com.google.zxing.BarcodeFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanModeTest {
    private val oneDNames = setOf(
        "EAN_13", "EAN_8", "UPC_A", "UPC_E", "UPC_EAN_EXTENSION", "CODABAR",
        "CODE_39", "CODE_93", "CODE_128", "ITF", "RSS_14", "RSS_EXPANDED",
    )

    @Test
    fun autoLeavesTheReaderUnrestricted() {
        assertNull(ScanMode.AUTO.formats())
    }

    @Test
    fun theTwoListsDoNotOverlap() {
        assertTrue(ScanMode.ONE_D.intersect(ScanMode.TWO_D.toSet()).isEmpty())
    }

    @Test
    fun barcodeModeListsOnlyLinearTypes() {
        assertEquals(oneDNames, ScanMode.ONE_D.map { it.name }.toSet())
    }

    @Test
    fun theTwoListsTogetherCoverEveryKnownFormat() {
        assertEquals(
            BarcodeFormat.values().toSet(),
            (ScanMode.ONE_D + ScanMode.TWO_D).toSet(),
        )
    }

    @Test
    fun qrcodeModeStillCoversWmsLabels() {
        assertTrue(BarcodeFormat.QR_CODE in ScanMode.TWO_D)
        assertTrue(ScanMode.ONE_D.none { it in ScanMode.TWO_D })
    }

    @Test
    fun unknownStoredKeyFallsBackToAuto() {
        assertEquals(ScanMode.AUTO, ScanMode.of(""))
        assertEquals(ScanMode.AUTO, ScanMode.of("pdf417"))
        assertEquals(ScanMode.BARCODE, ScanMode.of(ScanMode.BARCODE.key()))
        assertEquals(ScanMode.QRCODE, ScanMode.of(ScanMode.QRCODE.key()))
    }
}
