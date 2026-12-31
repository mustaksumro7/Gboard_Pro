package com.smartworldarafath.gboardpro.extension.qrscanner;

import android.view.inputmethod.EditorInfo;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.ByteBuffer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class GboardQrScannerRuntimeTest {

    @Before
    public void setUp() {
        GboardQrScannerRuntime.clearPendingScanForTests();
        GboardQrScannerSettings.resetForTests();
    }

    @After
    public void tearDown() {
        GboardQrScannerRuntime.clearPendingScanForTests();
        GboardQrScannerSettings.resetForTests();
    }

    @Test
    public void pendingScanIsConsumedOnce() {
        GboardQrScannerRuntime.enqueuePendingScan("https://example.com", true, 1000L);
        assertTrue(GboardQrScannerRuntime.hasPendingScanForTests());

        GboardQrScannerRuntime.PendingScan first = GboardQrScannerRuntime.takePendingScan(2000L);
        assertNotNull(first);
        assertEquals("https://example.com", first.text);
        assertTrue(first.autoEnter);
        assertFalse(GboardQrScannerRuntime.hasPendingScanForTests());

        assertNull(GboardQrScannerRuntime.takePendingScan(2001L));
    }

    @Test
    public void pendingScanExpiresAfterTtl() {
        GboardQrScannerRuntime.enqueuePendingScan("STALE", true, 1000L);
        assertNull(GboardQrScannerRuntime.takePendingScan(
                1000L + GboardQrScannerRuntime.PENDING_SCAN_TTL_MS + 1L));
        assertFalse(GboardQrScannerRuntime.hasPendingScanForTests());
    }

    @Test
    public void resolveEditorActionRespectsNoEnterActionFlag() {
        EditorInfo search = new EditorInfo();
        search.imeOptions = EditorInfo.IME_ACTION_SEARCH;
        assertEquals(EditorInfo.IME_ACTION_SEARCH, GboardQrScannerRuntime.resolveEditorAction(search));

        EditorInfo multiline = new EditorInfo();
        multiline.imeOptions = EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_ENTER_ACTION;
        assertEquals(EditorInfo.IME_ACTION_NONE, GboardQrScannerRuntime.resolveEditorAction(multiline));

        EditorInfo unspecified = new EditorInfo();
        unspecified.imeOptions = EditorInfo.IME_ACTION_UNSPECIFIED;
        assertEquals(EditorInfo.IME_ACTION_NONE, GboardQrScannerRuntime.resolveEditorAction(unspecified));

        assertEquals(EditorInfo.IME_ACTION_NONE, GboardQrScannerRuntime.resolveEditorAction(null));
    }

    @Test
    public void extractYPlaneHandlesRowStrideAndPixelStride() {
        // 3x2 image with rowStride=5 and pixelStride=1
        byte[] stride1 = new byte[]{
                1, 2, 3, 99, 99,
                4, 5, 6, 99, 99
        };
        byte[] out1 = new byte[6];
        GboardQrScannerRuntime.extractYPlane(ByteBuffer.wrap(stride1), 3, 2, 5, 1, out1);
        assertArrayEquals(new byte[]{1, 2, 3, 4, 5, 6}, out1);

        // 2x2 image with rowStride=5 and pixelStride=2
        byte[] stride2 = new byte[]{
                10, 0, 20, 0, 99,
                30, 0, 40, 0, 99
        };
        byte[] out2 = new byte[4];
        assertTrue(GboardQrScannerRuntime.extractYPlane(ByteBuffer.wrap(stride2), 2, 2, 5, 2, out2));
        assertArrayEquals(new byte[]{10, 20, 30, 40}, out2);

        // Truncated buffer returns false cleanly instead of throwing.
        assertFalse(GboardQrScannerRuntime.extractYPlane(ByteBuffer.wrap(new byte[]{1, 2}), 2, 2, 5, 2, out2));
    }

    @Test
    public void rotate90CWRotatesCorrectly() {
        // 3x2 -> 2x3
        byte[] src = new byte[]{
                1, 2, 3,
                4, 5, 6
        };
        byte[] dst = new byte[6];
        GboardQrScannerRuntime.rotate90CW(src, 3, 2, dst);
        assertArrayEquals(new byte[]{
                4, 1,
                5, 2,
                6, 3
        }, dst);
    }

    @Test
    public void scanConfirmationRequiresTwoMatchingReadsWithinWindow() {
        GboardQrScannerRuntime.ScanConfirmation confirmation =
                new GboardQrScannerRuntime.ScanConfirmation();
        assertFalse(confirmation.accept("   ", 1000L));
        assertFalse(confirmation.accept("QR-123", 1000L));
        assertFalse(confirmation.accept("QR-456", 1200L));
        assertTrue(confirmation.accept("QR-456", 1500L));

        confirmation.reset();
        assertFalse(confirmation.accept("QR-999", 1000L));
        assertFalse(confirmation.accept("QR-999",
                1000L + GboardQrScannerRuntime.ScanConfirmation.CONFIRM_WINDOW_MS + 1L));
        assertTrue(confirmation.accept("QR-999",
                1000L + GboardQrScannerRuntime.ScanConfirmation.CONFIRM_WINDOW_MS + 200L));
    }

    @Test
    public void isValidBarcodeResultRejectsNoiseAndAcceptsValidCodes() {
        assertTrue(GboardQrScannerRuntime.isValidBarcodeResult("EAN_13", "8901058000290"));
        assertTrue(GboardQrScannerRuntime.isValidBarcodeResult("UPC_A", "012345678905"));
        assertTrue(GboardQrScannerRuntime.isValidBarcodeResult("CODE_128", "AB-123"));
        assertTrue(GboardQrScannerRuntime.isValidBarcodeResult("CODE_39", "SKU1"));
        assertTrue(GboardQrScannerRuntime.isValidBarcodeResult("ITF", "123456"));
        assertTrue(GboardQrScannerRuntime.isValidBarcodeResult("CODABAR", "A123B"));

        assertFalse(GboardQrScannerRuntime.isValidBarcodeResult("ITF", "1234"));
        assertFalse(GboardQrScannerRuntime.isValidBarcodeResult("ITF", "12A456"));
        assertFalse(GboardQrScannerRuntime.isValidBarcodeResult("CODABAR", "12"));
        assertFalse(GboardQrScannerRuntime.isValidBarcodeResult("CODE_39", "12"));
        assertFalse(GboardQrScannerRuntime.isValidBarcodeResult("CODE_128", "1"));
        assertFalse(GboardQrScannerRuntime.isValidBarcodeResult("EAN_13", "   "));
        assertFalse(GboardQrScannerRuntime.isValidBarcodeResult(null, "123456"));
    }
}
