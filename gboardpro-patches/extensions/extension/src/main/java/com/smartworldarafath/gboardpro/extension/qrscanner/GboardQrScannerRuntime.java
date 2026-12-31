/**
 * Gboard Pro - Gboard Enhancement Mod
 *
 * QR Code Scanner Extension
 * Licensed under the GNU General Public License v3.0 (GPLv3)
 */
package com.smartworldarafath.gboardpro.extension.qrscanner;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.inputmethodservice.InputMethodService;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Coordinates launching {@link GboardQrScannerActivity} from the keyboard toolbar and
 * committing the scanned QR value (with optional automatic Enter / editor action) back into
 * the active {@link InputConnection}.
 */
public final class GboardQrScannerRuntime {

    private static final String TAG = "GboardProQR";
    static final long PENDING_SCAN_TTL_MS = 15_000L;
    private static final long INITIAL_FLUSH_DELAY_MS = 220L;
    private static final long FALLBACK_CLIPBOARD_DELAY_MS = 1_500L;

    static final class PendingScan {
        final String text;
        final boolean autoEnter;
        final long createdAtMs;

        PendingScan(String text, boolean autoEnter, long createdAtMs) {
            this.text = text;
            this.autoEnter = autoEnter;
            this.createdAtMs = createdAtMs;
        }

        boolean isExpired(long nowMs) {
            return (nowMs - createdAtMs) > PENDING_SCAN_TTL_MS;
        }
    }

    /**
     * Requires two matching reads within {@link #CONFIRM_WINDOW_MS} before accepting a scan,
     * preventing stray single-frame false positives from auto-closing the camera.
     */
    static final class ScanConfirmation {
        static final long CONFIRM_WINDOW_MS = 1_800L;
        static final int REQUIRED_HITS = 2;

        private String lastText;
        private long lastSeenMs;
        private int hits;

        synchronized boolean accept(String text, long nowMs) {
            if (text == null) {
                return false;
            }
            String trimmed = text.trim();
            if (trimmed.isEmpty()) {
                return false;
            }
            if (trimmed.equals(lastText) && (nowMs - lastSeenMs) <= CONFIRM_WINDOW_MS) {
                hits++;
            } else {
                lastText = trimmed;
                hits = 1;
            }
            lastSeenMs = nowMs;
            return hits >= REQUIRED_HITS;
        }

        synchronized void reset() {
            lastText = null;
            lastSeenMs = 0L;
            hits = 0;
        }
    }

    private static volatile WeakReference<InputMethodService> imsRef = new WeakReference<>(null);
    private static final AtomicReference<PendingScan> pendingScan = new AtomicReference<>(null);

    private GboardQrScannerRuntime() {
    }

    /**
     * Unwraps any {@link ContextWrapper} chain to capture a live {@link InputMethodService}
     * reference for committing scanned QR text after the scanner closes.
     */
    public static void captureInputMethodService(Context context) {
        InputMethodService ims = unwrapInputMethodService(context);
        if (ims != null) {
            imsRef = new WeakReference<>(ims);
        }
    }

    static InputMethodService unwrapInputMethodService(Context context) {
        Context cur = context;
        int guard = 0;
        while (cur instanceof ContextWrapper && !(cur instanceof InputMethodService) && guard < 12) {
            cur = ((ContextWrapper) cur).getBaseContext();
            guard++;
        }
        return cur instanceof InputMethodService ? (InputMethodService) cur : null;
    }

    /**
     * Launches the full-screen QR code scanner activity from the keyboard or settings.
     */
    public static void launchScanner(Context context) {
        if (context == null) {
            return;
        }
        captureInputMethodService(context);
        Context launchContext = context.getApplicationContext();
        if (launchContext == null) {
            launchContext = context;
        }
        try {
            Intent intent = new Intent(launchContext, GboardQrScannerActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            launchContext.startActivity(intent);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to launch GboardQrScannerActivity", t);
            showToast(launchContext, "Unable to open QR scanner");
        }
    }

    /**
     * Stores a scanned QR payload for immediate insertion into the active text box.
     */
    public static void onQrScanned(Context context, String rawText) {
        if (rawText == null || rawText.isEmpty()) {
            return;
        }
        final Context appContext = safeAppContext(context);
        boolean autoEnter = GboardQrScannerSettings.isAutoEnterEnabled(appContext);
        boolean copyToo = GboardQrScannerSettings.isCopyToClipboardEnabled(appContext);

        final PendingScan current = enqueuePendingScan(rawText, autoEnter, SystemClock.elapsedRealtime());

        if (copyToo && appContext != null) {
            copyToClipboard(appContext, rawText);
        }

        Handler main = new Handler(Looper.getMainLooper());
        // Attempt flush shortly after scanner Activity closes and focus returns to the EditText.
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                flushPendingScanIfReady(appContext);
            }
        }, INITIAL_FLUSH_DELAY_MS);

        // If no InputConnection becomes active (e.g. launched from Settings), copy to clipboard.
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (pendingScan.compareAndSet(current, null) && appContext != null) {
                    if (!copyToo) {
                        copyToClipboard(appContext, current.text);
                    }
                    showToast(appContext, "QR scanned & copied to clipboard");
                }
            }
        }, FALLBACK_CLIPBOARD_DELAY_MS);
    }

    /**
     * Called when Gboard starts an input session ({@code onStartInputView}). If a fresh QR scan
     * is waiting, it is inserted immediately and followed by Enter/editor action when enabled.
     */
    public static void onInputViewStarted(Context context) {
        captureInputMethodService(context);
        flushPendingScanIfReady(context);
    }

    /**
     * Atomically commits the waiting QR scan into the active {@link InputConnection} if available.
     *
     * @return true if the pending scan was committed into an input field, false otherwise.
     */
    public static boolean flushPendingScanIfReady(Context context) {
        captureInputMethodService(context);
        InputMethodService ims = imsRef.get();
        if (ims == null) {
            return false;
        }
        InputConnection ic = ims.getCurrentInputConnection();
        if (ic == null) {
            return false;
        }
        PendingScan scan = takePendingScan(SystemClock.elapsedRealtime());
        if (scan == null) {
            return false;
        }
        try {
            boolean committed = ic.commitText(scan.text, 1);
            if (!committed) {
                Log.w(TAG, "commitText returned false; copying QR text to clipboard");
                Context appContext = safeAppContext(ims);
                if (appContext != null) {
                    copyToClipboard(appContext, scan.text);
                    showToast(appContext, "QR copied to clipboard");
                }
                return false;
            }
            if (scan.autoEnter) {
                EditorInfo editorInfo = ims.getCurrentInputEditorInfo();
                dispatchEnterOrEditorAction(ims, ic, editorInfo);
            }
            Log.i(TAG, "Committed scanned QR text (autoEnter=" + scan.autoEnter + ")");
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "Failed to commit scanned QR text", t);
            return false;
        }
    }

    static void dispatchEnterOrEditorAction(
            InputMethodService ims,
            InputConnection ic,
            EditorInfo editorInfo) {
        int actionId = resolveEditorAction(editorInfo);
        if (actionId != EditorInfo.IME_ACTION_NONE) {
            boolean handled = false;
            try {
                handled = ic.performEditorAction(actionId);
            } catch (Throwable t) {
                Log.w(TAG, "performEditorAction failed for actionId=" + actionId, t);
            }
            if (handled) {
                return;
            }
        }
        sendEnterKeyEvent(ims, ic);
    }

    /**
     * Resolves whether the focused field supports an explicit IME action (Go/Search/Send/Done/Next)
     * or should receive a raw {@link KeyEvent#KEYCODE_ENTER} event.
     */
    static int resolveEditorAction(EditorInfo editorInfo) {
        if (editorInfo == null) {
            return EditorInfo.IME_ACTION_NONE;
        }
        int imeOptions = editorInfo.imeOptions;
        if ((imeOptions & EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0) {
            return EditorInfo.IME_ACTION_NONE;
        }
        int action = imeOptions & EditorInfo.IME_MASK_ACTION;
        switch (action) {
            case EditorInfo.IME_ACTION_GO:
            case EditorInfo.IME_ACTION_SEARCH:
            case EditorInfo.IME_ACTION_SEND:
            case EditorInfo.IME_ACTION_NEXT:
            case EditorInfo.IME_ACTION_DONE:
            case EditorInfo.IME_ACTION_PREVIOUS:
                return action;
            default:
                return EditorInfo.IME_ACTION_NONE;
        }
    }

    private static void sendEnterKeyEvent(InputMethodService ims, InputConnection ic) {
        try {
            long eventTime = SystemClock.uptimeMillis();
            boolean downSent = ic.sendKeyEvent(new KeyEvent(
                    eventTime, eventTime, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0));
            boolean upSent = ic.sendKeyEvent(new KeyEvent(
                    eventTime, eventTime, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 0));
            if (downSent && upSent) {
                return;
            }
        } catch (Throwable t) {
            Log.w(TAG, "InputConnection.sendKeyEvent failed", t);
        }
        try {
            ims.sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER);
        } catch (Throwable t) {
            Log.w(TAG, "InputMethodService.sendDownUpKeyEvents failed", t);
        }
    }

    static PendingScan enqueuePendingScan(String text, boolean autoEnter, long nowMs) {
        PendingScan created = new PendingScan(text, autoEnter, nowMs);
        pendingScan.set(created);
        return created;
    }

    static PendingScan takePendingScan(long nowMs) {
        PendingScan scan = pendingScan.getAndSet(null);
        if (scan == null || scan.isExpired(nowMs)) {
            return null;
        }
        return scan;
    }

    static void clearPendingScanForTests() {
        pendingScan.set(null);
        imsRef = new WeakReference<>(null);
    }

    static boolean hasPendingScanForTests() {
        return pendingScan.get() != null;
    }

    /**
     * Copies the luminance (Y) plane into a tightly packed width*height byte array, handling
     * arbitrary Camera2 {@code rowStride} and {@code pixelStride} values safely.
     */
    static void extractYPlane(
            ByteBuffer buffer,
            int width,
            int height,
            int rowStride,
            int pixelStride,
            byte[] out) {
        int pos = buffer.position();
        if (pixelStride == 1 && rowStride == width) {
            buffer.get(out, 0, width * height);
            buffer.position(pos);
            return;
        }
        int outOffset = 0;
        for (int row = 0; row < height; row++) {
            int rowStart = pos + row * rowStride;
            if (pixelStride == 1) {
                buffer.position(rowStart);
                buffer.get(out, outOffset, width);
            } else {
                for (int col = 0; col < width; col++) {
                    out[outOffset + col] = buffer.get(rowStart + col * pixelStride);
                }
            }
            outOffset += width;
        }
        buffer.position(pos);
    }

    static void rotate90CW(byte[] src, int width, int height, byte[] dst) {
        int index = 0;
        for (int x = 0; x < width; x++) {
            for (int y = height - 1; y >= 0; y--) {
                dst[index++] = src[y * width + x];
            }
        }
    }

    private static void copyToClipboard(Context context, String text) {
        try {
            ClipboardManager cm =
                    (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("QR Code", text));
            }
        } catch (Throwable t) {
            Log.w(TAG, "Clipboard copy failed", t);
        }
    }

    private static Context safeAppContext(Context context) {
        if (context == null) {
            return null;
        }
        Context app = context.getApplicationContext();
        return app != null ? app : context;
    }

    private static void showToast(final Context context, final String message) {
        if (context == null) {
            return;
        }
        Runnable task = new Runnable() {
            @Override
            public void run() {
                try {
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show();
                } catch (Throwable ignored) {
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run();
        } else {
            new Handler(Looper.getMainLooper()).post(task);
        }
    }
}
