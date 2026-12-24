package com.lan.scanlink

import com.google.zxing.BarcodeFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanModeTest {
    private val oneDNames = setOf(
        "EAN_13", "EAN_8", "UPC_A", "UPC_E", "UPC_EAN_EXTENSION", "CODABAR",
        "CODE_39", "CODE_93", "CODE_128", "ITF", "RSS_14", "RSS_EXPANDED",
    )

    @Test
    fun autoKeepsEveryFormatZxingCanVerify() {
        val auto = ScanMode.AUTO.formats()
        for (needed in listOf(
            BarcodeFormat.QR_CODE, BarcodeFormat.CODE_128, BarcodeFormat.CODE_93,
            BarcodeFormat.EAN_13, BarcodeFormat.EAN_8, BarcodeFormat.UPC_A, BarcodeFormat.DATA_MATRIX,
        )) {
            assertTrue("$auto", needed in auto)
        }
    }

    @Test
    fun autoDropsTheFormatsThatNeverCheckAnything() {
        val auto = ScanMode.AUTO.formats()
        for (risky in ScanMode.UNVERIFIED) {
            assertFalse("$risky must not be in auto", risky in auto)
        }
        assertEquals(6, ScanMode.UNVERIFIED.size)
        assertEquals(11, ScanMode.AUTO.formats().size)
    }

    @Test
    fun addOnCodesAreExcludedToo() {
        // Verified against the jar: UPCEANExtension2Reader and UPCEANExtension5Reader contain no
        // ChecksumException at all, so an EAN-2/EAN-5 add-on read is unchecked like ITF.
        assertFalse(BarcodeFormat.UPC_EAN_EXTENSION in ScanMode.AUTO.formats())
        assertTrue(BarcodeFormat.UPC_EAN_EXTENSION in ScanMode.BARCODE.formats())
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
        assertEquals(BarcodeFormat.values().toSet(), (ScanMode.ONE_D + ScanMode.TWO_D).toSet())
    }

    @Test
    fun escapeHatchModesStillOfferTheRiskyTypes() {
        assertTrue(BarcodeFormat.ITF in ScanMode.BARCODE.formats())
        assertTrue(BarcodeFormat.CODABAR in ScanMode.BARCODE.formats())
        assertTrue(BarcodeFormat.CODE_39 in ScanMode.BARCODE.formats())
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
