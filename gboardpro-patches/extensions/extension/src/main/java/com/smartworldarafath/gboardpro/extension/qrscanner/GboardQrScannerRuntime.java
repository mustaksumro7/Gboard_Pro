/**
 * Gboard Pro - Gboard Enhancement Mod
 *
 * QR Code Scanner Extension
 * Licensed under the GNU General Public License v3.0 (GPLv3)
 */
package com.smartworldarafath.gboardpro.extension.qrscanner;

import android.Manifest;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.inputmethodservice.InputMethodService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.FrameLayout;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Coordinates launching {@link GboardQrScannerActivity} and reliably committing scanned QR
 * values (plus optional Enter / editor action) into the active {@link InputConnection}.
 */
public final class GboardQrScannerRuntime {

    private static final String TAG = "GboardProQR";
    static final long PENDING_SCAN_TTL_MS = 15_000L;
    private static final long POST_IMS_BIND_DELAY_MS = 110L;
    private static final long AUTO_ENTER_DELAY_MS = 100L;
    private static final long HIDE_KEYBOARD_AFTER_COMMIT_DELAY_MS = 180L;
    private static final long HIDE_KEYBOARD_AFTER_ENTER_DELAY_MS = 140L;
    private static final long HIDE_KEYBOARD_RETRY_DELAY_MS = 220L;
    private static final long CLIPBOARD_BACKUP_DELAY_MS = 2_000L;
    private static final long[] RETRY_DELAYS_MS = new long[]{
            150L, 320L, 550L, 850L, 1_250L, 1_750L, 2_400L, 3_400L, 4_800L
    };

    static final class PendingScan {
        final String text;
        final boolean autoEnter;
        final long createdAtMs;
        final int sessionAtLaunch;
        final AtomicBoolean committed = new AtomicBoolean(false);
        final AtomicBoolean backedUpToClipboard = new AtomicBoolean(false);

        PendingScan(String text, boolean autoEnter, long createdAtMs) {
            this(text, autoEnter, createdAtMs, -1);
        }

        PendingScan(String text, boolean autoEnter, long createdAtMs, int sessionAtLaunch) {
            this.text = text;
            this.autoEnter = autoEnter;
            this.createdAtMs = createdAtMs;
            this.sessionAtLaunch = sessionAtLaunch;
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
        static final long CONFIRM_WINDOW_MS = 3_500L;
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
    private static volatile EditorInfo lastEditorInfo;
    private static final AtomicBoolean scannerVisible = new AtomicBoolean(false);
    private static final AtomicInteger inputSessionCounter = new AtomicInteger(0);
    private static final AtomicInteger sessionWhenScannerLaunched = new AtomicInteger(-1);
    private static final AtomicReference<PendingScan> pendingScan = new AtomicReference<>(null);
    private static volatile Handler mainHandler;

    private static Handler getMainHandler() {
        Handler handler = mainHandler;
        if (handler == null) {
            synchronized (GboardQrScannerRuntime.class) {
                handler = mainHandler;
                if (handler == null) {
                    handler = new Handler(Looper.getMainLooper());
                    mainHandler = handler;
                }
            }
        }
        return handler;
    }

    private GboardQrScannerRuntime() {
    }

    public static void setScannerVisible(boolean visible) {
        scannerVisible.set(visible);
    }

    private static final int ID_KEYBOARD_BASE_AREA = 0x7f0b05c3;
    private static final int ID_KEYBOARD_HOLDER = 0x7f0b05e9;
    private static volatile WeakReference<GboardQrInlineScannerView> activeInlineView =
            new WeakReference<>(null);

    /**
     * Direct hook invoked from {@code InputMethodService.onStartInputView(EditorInfo, boolean)}.
     */
    public static void onImsStartInputView(InputMethodService ims, EditorInfo editorInfo) {
        if (ims != null) {
            imsRef = new WeakReference<>(ims);
            GboardQrScannerAccessPointRuntime.ensureTopBarButtonFromIms(ims);
        }
        if (editorInfo != null) {
            lastEditorInfo = editorInfo;
        }
        final int session = inputSessionCounter.incrementAndGet();
        final PendingScan scan = pendingScan.get();
        if (scan != null && !scan.committed.get() && !scan.isExpired(SystemClock.elapsedRealtime())) {
            Log.i(TAG, "onImsStartInputView session=" + session + " — scheduling QR commit");
            getMainHandler().postDelayed(new Runnable() {
                @Override
                public void run() {
                    tryCommitPendingScan(ims, editorInfo, true);
                }
            }, POST_IMS_BIND_DELAY_MS);
        }
    }

    /**
     * Direct hook invoked from {@code InputMethodService.onWindowShown()}.
     */
    public static void onImsWindowShown(InputMethodService ims) {
        if (ims != null) {
            imsRef = new WeakReference<>(ims);
            GboardQrScannerAccessPointRuntime.ensureTopBarButtonFromIms(ims);
        }
        final PendingScan scan = pendingScan.get();
        if (scan != null && !scan.committed.get() && !scan.isExpired(SystemClock.elapsedRealtime())) {
            getMainHandler().postDelayed(new Runnable() {
                @Override
                public void run() {
                    tryCommitPendingScan(ims, lastEditorInfo, true);
                }
            }, POST_IMS_BIND_DELAY_MS);
        }
    }

    public static final String EXTRA_KB_HEIGHT_PX = "kb_height_px";

    /**
     * Direct hook invoked from {@code InputMethodService.onFinishInputView(boolean)}.
     */
    public static void onImsFinishInputView(InputMethodService ims) {
        dismissInlineScanner();
    }

    /**
     * Direct hook invoked from {@code InputMethodService.onWindowHidden()}.
     */
    public static void onImsWindowHidden(InputMethodService ims) {
        dismissInlineScanner();
    }

    public static void dismissInlineScanner() {
        activeInlineView = new WeakReference<>(null);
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
     * Measures the keyboard height and launches the translucent keyboard-height bottom-sheet
     * {@link GboardQrScannerActivity}. Never mounts a Camera2 TextureView directly inside the
     * InputMethodService process window, preventing RenderThread/HAL crashes on OEM ROMs.
     */
    public static void launchScanner(View anchorView) {
        if (anchorView == null) {
            return;
        }
        try {
            Context ctx = anchorView.getContext();
            captureInputMethodService(ctx);
            int kbHeightPx = measureKeyboardHeight(anchorView, imsRef.get());
            launchScannerWithHeight(ctx, kbHeightPx);
        } catch (Throwable t) {
            Log.e(TAG, "launchScanner(View) failed", t);
            try {
                showToast(anchorView.getContext(), "Unable to open scanner: " + t.getClass().getSimpleName());
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * Launches the translucent keyboard-height QR/Barcode scanner activity.
     */
    public static void launchScanner(Context context) {
        if (context == null) {
            return;
        }
        try {
            captureInputMethodService(context);
            int kbHeightPx = measureKeyboardHeight(null, imsRef.get());
            launchScannerWithHeight(context, kbHeightPx);
        } catch (Throwable t) {
            Log.e(TAG, "launchScanner(Context) failed", t);
            showToast(context, "Unable to open scanner: " + t.getClass().getSimpleName());
        }
    }

    private static void launchScannerWithHeight(Context context, int kbHeightPx) {
        sessionWhenScannerLaunched.set(inputSessionCounter.get());
        Context launchContext = context.getApplicationContext();
        if (launchContext == null) {
            launchContext = context;
        }
        Intent intent = new Intent(launchContext, GboardQrScannerActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        if (kbHeightPx > 0) {
            intent.putExtra(EXTRA_KB_HEIGHT_PX, kbHeightPx);
        }
        launchContext.startActivity(intent);
    }

    private static int measureKeyboardHeight(View anchorView, InputMethodService ims) {
        try {
            FrameLayout host = findKeyboardOverlayHost(anchorView, ims);
            if (host != null && host.getHeight() > 0) {
                return host.getHeight();
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private static boolean tryToggleInlineScanner(
            final View anchorView,
            final Context context,
            final InputMethodService ims) {
        return false;
    }

    private static FrameLayout findKeyboardOverlayHost(View anchorView, InputMethodService ims) {
        View root = null;
        if (anchorView != null) {
            root = anchorView.getRootView();
        }
        FrameLayout host = findHostInRoot(root);
        if (host != null) {
            return host;
        }
        if (ims != null) {
            try {
                Dialog dialog = ims.getWindow();
                if (dialog != null) {
                    Window w = dialog.getWindow();
                    if (w != null) {
                        host = findHostInRoot(w.getDecorView());
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return host;
    }

    private static FrameLayout findHostInRoot(View root) {
        if (root == null) {
            return null;
        }
        View base = root.findViewById(ID_KEYBOARD_BASE_AREA);
        if (base instanceof FrameLayout) {
            return (FrameLayout) base;
        }
        View holder = root.findViewById(ID_KEYBOARD_HOLDER);
        if (holder != null && holder.getParent() != null && holder.getParent().getParent() instanceof FrameLayout) {
            return (FrameLayout) holder.getParent().getParent();
        }
        return null;
    }

    private static boolean hasCameraPermission(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return true;
        }
        try {
            return ctx.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Commits a scan directly into the LIVE {@link InputConnection} while the inline keyboard
     * scanner is open (zero Activity transition, zero focus loss). Falls back to clipboard +
     * pending retry queue if no InputConnection is currently bound.
     */
    static boolean commitScanDirectly(
            final InputMethodService ims,
            final Context context,
            final String rawText) {
        if (rawText == null || rawText.isEmpty()) {
            return false;
        }
        final Context appContext = safeAppContext(context);
        boolean autoEnter = GboardQrScannerSettings.isAutoEnterEnabled(appContext);
        boolean copyToo = GboardQrScannerSettings.isCopyToClipboardEnabled(appContext);
        if (copyToo && appContext != null) {
            copyToClipboard(appContext, rawText);
        }
        InputMethodService liveIms = ims != null ? ims : imsRef.get();
        if (liveIms != null) {
            final InputConnection ic = liveIms.getCurrentInputConnection();
            if (ic != null) {
                boolean batched = false;
                try {
                    try {
                        ic.beginBatchEdit();
                        batched = true;
                    } catch (Throwable ignored) {
                    }
                    try {
                        ic.finishComposingText();
                    } catch (Throwable ignored) {
                    }
                    boolean ok = ic.commitText(rawText, 1);
                    if (batched) {
                        try {
                            ic.endBatchEdit();
                        } catch (Throwable ignored) {
                        }
                        batched = false;
                    }
                    if (ok) {
                        if (autoEnter) {
                            final EditorInfo info = liveIms.getCurrentInputEditorInfo() != null
                                    ? liveIms.getCurrentInputEditorInfo()
                                    : lastEditorInfo;
                            getMainHandler().postDelayed(new Runnable() {
                                @Override
                                public void run() {
                                    InputConnection activeIc = liveIms.getCurrentInputConnection();
                                    dispatchEnterOrEditorAction(
                                            liveIms,
                                            activeIc != null ? activeIc : ic,
                                            info);
                                    scheduleHideKeyboard(liveIms, HIDE_KEYBOARD_AFTER_ENTER_DELAY_MS);
                                }
                            }, AUTO_ENTER_DELAY_MS);
                        } else {
                            scheduleHideKeyboard(liveIms, HIDE_KEYBOARD_AFTER_COMMIT_DELAY_MS);
                        }
                        return true;
                    }
                } catch (Throwable t) {
                    if (batched) {
                        try {
                            ic.endBatchEdit();
                        } catch (Throwable ignored) {
                        }
                    }
                    Log.w(TAG, "Direct inline commitText failed; falling back", t);
                }
            }
        }
        if (appContext != null) {
            copyToClipboard(appContext, rawText);
        }
        onQrScanned(context, rawText);
        return false;
    }

    /**
     * Stores a scanned QR payload and attempts reliable insertion across the Activity-to-IME
     * focus transition with clipboard backup if no editor binds in time.
     */
    public static void onQrScanned(Context context, String rawText) {
        if (rawText == null || rawText.isEmpty()) {
            return;
        }
        final Context appContext = safeAppContext(context);
        boolean autoEnter = GboardQrScannerSettings.isAutoEnterEnabled(appContext);
        boolean copyToo = GboardQrScannerSettings.isCopyToClipboardEnabled(appContext);

        final PendingScan current = enqueuePendingScan(
                rawText,
                autoEnter,
                SystemClock.elapsedRealtime(),
                sessionWhenScannerLaunched.get());

        if (copyToo && appContext != null) {
            copyToClipboard(appContext, rawText);
            current.backedUpToClipboard.set(true);
        }

        // Retry across window-transition delays; prefer a fresh onStartInputView session and visible keyboard.
        for (int i = 0; i < RETRY_DELAYS_MS.length; i++) {
            final long delay = RETRY_DELAYS_MS[i];
            final boolean allowExistingSession = delay >= 850L;
            final boolean allowHiddenIme = delay >= 2_400L;
            getMainHandler().postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (pendingScan.get() != current || current.committed.get()) {
                        return;
                    }
                    tryCommitPendingScan(
                            imsRef.get(),
                            lastEditorInfo,
                            allowExistingSession,
                            allowHiddenIme);
                }
            }, delay);
        }

        // Safety net: copy to clipboard after 2s WITHOUT clearing pendingScan so tapping the
        // text box shortly afterward still auto-fills & submits automatically.
        getMainHandler().postDelayed(new Runnable() {
            @Override
            public void run() {
                if (pendingScan.get() == current && !current.committed.get() && appContext != null) {
                    if (current.backedUpToClipboard.compareAndSet(false, true)) {
                        copyToClipboard(appContext, current.text);
                    }
                    showToast(appContext, "Code copied — tap text box to fill");
                }
            }
        }, CLIPBOARD_BACKUP_DELAY_MS);
    }

    /**
     * Called from legacy {@code onStartInputView} clipboard hook as an additional safety path.
     */
    public static void onInputViewStarted(Context context) {
        captureInputMethodService(context);
        final PendingScan scan = pendingScan.get();
        if (scan != null && !scan.committed.get() && !scan.isExpired(SystemClock.elapsedRealtime())) {
            getMainHandler().postDelayed(new Runnable() {
                @Override
                public void run() {
                    tryCommitPendingScan(imsRef.get(), lastEditorInfo, true, false);
                }
            }, POST_IMS_BIND_DELAY_MS);
        }
    }

    public static boolean flushPendingScanIfReady(Context context) {
        captureInputMethodService(context);
        return tryCommitPendingScan(imsRef.get(), lastEditorInfo, true, true);
    }

    private static boolean tryCommitPendingScan(
            final InputMethodService ims,
            final EditorInfo fallbackEditorInfo,
            boolean allowExistingSession) {
        return tryCommitPendingScan(ims, fallbackEditorInfo, allowExistingSession, false);
    }

    private static boolean tryCommitPendingScan(
            final InputMethodService ims,
            final EditorInfo fallbackEditorInfo,
            boolean allowExistingSession,
            boolean allowHiddenIme) {
        PendingScan scan = pendingScan.get();
        if (scan == null || scan.committed.get()) {
            return false;
        }
        long nowMs = SystemClock.elapsedRealtime();
        if (scan.isExpired(nowMs)) {
            pendingScan.compareAndSet(scan, null);
            return false;
        }
        if (ims == null || scannerVisible.get()) {
            return false;
        }
        // Wait for the keyboard view to actually be attached/shown so commitText never lands
        // in a stale pre-scanner dummy InputConnection that silently returns true and drops text.
        boolean inputViewShown;
        try {
            inputViewShown = ims.isInputViewShown();
        } catch (Throwable ignored) {
            inputViewShown = true;
        }
        if (!inputViewShown && !allowHiddenIme) {
            return false;
        }
        // Wait briefly for the post-scanner onStartInputView session before falling back.
        boolean hasFreshSession = scan.sessionAtLaunch < 0
                || inputSessionCounter.get() > scan.sessionAtLaunch;
        if (!hasFreshSession && !allowExistingSession) {
            return false;
        }
        EditorInfo currentEditor = ims.getCurrentInputEditorInfo();
        if (currentEditor != null && currentEditor.inputType == 0 && !allowHiddenIme) {
            return false;
        }
        final InputConnection ic = ims.getCurrentInputConnection();
        if (ic == null) {
            return false;
        }
        if (!scan.committed.compareAndSet(false, true)) {
            return false;
        }
        boolean batched = false;
        try {
            try {
                ic.beginBatchEdit();
                batched = true;
            } catch (Throwable ignored) {
            }
            try {
                ic.finishComposingText();
            } catch (Throwable ignored) {
            }
            boolean ok = ic.commitText(scan.text, 1);
            if (batched) {
                try {
                    ic.endBatchEdit();
                } catch (Throwable ignored) {
                }
                batched = false;
            }
            if (!ok) {
                // Allow a later retry when the real editor finishes attaching.
                scan.committed.set(false);
                Log.w(TAG, "commitText returned false; will retry");
                return false;
            }
            pendingScan.compareAndSet(scan, null);
            Log.i(TAG, "Committed scanned code (autoEnter=" + scan.autoEnter + ", shown=" + inputViewShown + ")");

            if (scan.autoEnter) {
                final EditorInfo info = ims.getCurrentInputEditorInfo() != null
                        ? ims.getCurrentInputEditorInfo()
                        : fallbackEditorInfo;
                // Delay Enter slightly so WebViews/WhatsApp/POS forms register the committed text first.
                getMainHandler().postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        InputConnection activeIc = ims.getCurrentInputConnection();
                        dispatchEnterOrEditorAction(ims, activeIc != null ? activeIc : ic, info);
                        scheduleHideKeyboard(ims, HIDE_KEYBOARD_AFTER_ENTER_DELAY_MS);
                    }
                }, AUTO_ENTER_DELAY_MS);
            } else {
                scheduleHideKeyboard(ims, HIDE_KEYBOARD_AFTER_COMMIT_DELAY_MS);
            }
            return true;
        } catch (Throwable t) {
            if (batched) {
                try {
                    ic.endBatchEdit();
                } catch (Throwable ignored) {
                }
            }
            scan.committed.set(false);
            Log.e(TAG, "Failed to commit scanned code", t);
            return false;
        }
    }

    /**
     * Dismisses the soft keyboard cleanly after a scan has been inserted (and submitted if
     * auto-Enter is on) so the user can immediately view fetched results without pressing Back.
     */
    static void scheduleHideKeyboard(final InputMethodService ims, long delayMs) {
        if (ims == null) {
            return;
        }
        getMainHandler().postDelayed(new Runnable() {
            @Override
            public void run() {
                hideKeyboardNow(ims);
                // One safety retry in case the host app re-asserted focus during search submission.
                getMainHandler().postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            if (ims.isInputViewShown()) {
                                hideKeyboardNow(ims);
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                }, HIDE_KEYBOARD_RETRY_DELAY_MS);
            }
        }, Math.max(0L, delayMs));
    }

    private static void hideKeyboardNow(InputMethodService ims) {
        try {
            ims.requestHideSelf(0);
            Log.i(TAG, "Requested keyboard auto-hide after scan");
        } catch (Throwable t) {
            Log.w(TAG, "requestHideSelf failed", t);
        }
    }

    static void dispatchEnterOrEditorAction(
            InputMethodService ims,
            InputConnection ic,
            EditorInfo editorInfo) {
        if (ic == null) {
            return;
        }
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
        if (ims != null) {
            try {
                ims.sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER);
            } catch (Throwable t) {
                Log.w(TAG, "InputMethodService.sendDownUpKeyEvents failed", t);
            }
        }
    }

    static PendingScan enqueuePendingScan(String text, boolean autoEnter, long nowMs) {
        return enqueuePendingScan(text, autoEnter, nowMs, -1);
    }

    static PendingScan enqueuePendingScan(
            String text,
            boolean autoEnter,
            long nowMs,
            int sessionAtLaunch) {
        PendingScan created = new PendingScan(text, autoEnter, nowMs, sessionAtLaunch);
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
        lastEditorInfo = null;
        scannerVisible.set(false);
        inputSessionCounter.set(0);
        sessionWhenScannerLaunched.set(-1);
    }

    static boolean hasPendingScanForTests() {
        return pendingScan.get() != null;
    }

    /**
     * Copies the luminance (Y) plane into a tightly packed width*height byte array, handling
     * arbitrary Camera2 {@code rowStride} and {@code pixelStride} values with bounds checks.
     */
    static boolean extractYPlane(
            ByteBuffer buffer,
            int width,
            int height,
            int rowStride,
            int pixelStride,
            byte[] out) {
        if (buffer == null || out == null || width <= 0 || height <= 0
                || rowStride <= 0 || pixelStride <= 0) {
            return false;
        }
        int needed = width * height;
        if (out.length < needed) {
            return false;
        }
        int pos = buffer.position();
        int limit = buffer.limit();
        int lastIndex = pos + (height - 1) * rowStride + (width - 1) * pixelStride;
        if (lastIndex < pos || lastIndex >= limit) {
            return false;
        }
        if (pixelStride == 1 && rowStride == width) {
            buffer.get(out, 0, needed);
            buffer.position(pos);
            return true;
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
        return true;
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

    /**
     * Strict sanity filter for 1D barcode reads so background stripes/noise cannot trigger
     * accidental scans while valid EAN/UPC/Code128/Code39/Code93/Codabar/ITF barcodes pass cleanly.
     */
    static boolean isValidBarcodeResult(String formatName, String text) {
        if (formatName == null || text == null) {
            return false;
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        if ("ITF".equals(formatName)) {
            if (trimmed.length() < 6) {
                return false;
            }
            for (int i = 0; i < trimmed.length(); i++) {
                char c = trimmed.charAt(i);
                if (c < '0' || c > '9') {
                    return false;
                }
            }
            return true;
        }
        if ("CODABAR".equals(formatName)) {
            return trimmed.length() >= 4;
        }
        if ("CODE_39".equals(formatName) || "CODE_93".equals(formatName)) {
            return trimmed.length() >= 3;
        }
        if ("CODE_128".equals(formatName)) {
            return trimmed.length() >= 2;
        }
        // EAN_13, EAN_8, UPC_A, UPC_E already pass ZXing's strict check-digit verification.
        return true;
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
            getMainHandler().post(task);
        }
    }
}
