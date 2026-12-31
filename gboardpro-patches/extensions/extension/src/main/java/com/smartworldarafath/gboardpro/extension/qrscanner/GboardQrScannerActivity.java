/**
 * Gboard Pro - Gboard Enhancement Mod
 *
 * QR Code Scanner Extension
 * Licensed under the GNU General Public License v3.0 (GPLv3)
 */
package com.smartworldarafath.gboardpro.extension.qrscanner;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.text.TextUtils;
import android.util.Log;
import android.util.Size;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.LuminanceSource;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.NotFoundException;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.GlobalHistogramBinarizer;
import com.google.zxing.common.HybridBinarizer;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Offline Camera2 + ZXing 2D QR/DataMatrix/Aztec scanner with center-crop + full-frame
 * decoding, normal & inverted polarity support, Hybrid & GlobalHistogram binarizers,
 * tap-to-focus, periodic autofocus nudge, 1x/2x zoom, torch toggle, and two-frame confirmation.
 */
public class GboardQrScannerActivity extends Activity {

    private static final String TAG = "GboardProQR";
    private static final int REQUEST_CAMERA_PERMISSION = 4109;
    private static final int TARGET_PREVIEW_WIDTH = 1280;
    private static final int TARGET_PREVIEW_HEIGHT = 960;
    private static final long AUTOFOCUS_PULSE_MS = 2_400L;

    // 2D matrix codes: strong finder + ECC, accept INSTANTLY on the first read (zero delay).
    private static final List<BarcodeFormat> TWO_D_FORMATS = Arrays.asList(
            BarcodeFormat.QR_CODE,
            BarcodeFormat.DATA_MATRIX,
            BarcodeFormat.AZTEC
    );

    // 1D retail/logistics barcodes: scanned on dedicated horizontal strips + 2-read confirmation.
    private static final List<BarcodeFormat> ONE_D_FORMATS = Arrays.asList(
            BarcodeFormat.EAN_13,
            BarcodeFormat.EAN_8,
            BarcodeFormat.UPC_A,
            BarcodeFormat.UPC_E,
            BarcodeFormat.CODE_128,
            BarcodeFormat.CODE_39,
            BarcodeFormat.CODE_93,
            BarcodeFormat.CODABAR,
            BarcodeFormat.ITF
    );

    private static final class ScanHit {
        final String text;
        final String formatName;
        final boolean is2D;

        ScanHit(String text, String formatName, boolean is2D) {
            this.text = text;
            this.formatName = formatName;
            this.is2D = is2D;
        }
    }

    private TextureView textureView;
    private ImageView torchButton;
    private TextView zoomPill;
    private TextView autoEnterPill;
    private TextView statusLabel;
    private TextView retryButton;

    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private HandlerThread decodeThread;
    private Handler decodeHandler;

    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private CaptureRequest.Builder previewRequestBuilder;
    private ImageReader imageReader;
    private Size previewSize = new Size(TARGET_PREVIEW_WIDTH, TARGET_PREVIEW_HEIGHT);
    private Rect activeArraySize;
    private float maxDigitalZoom = 1f;
    private boolean zoom2xEnabled;
    private String selectedCameraId;
    private boolean hasFlashUnit;
    private boolean supportsContinuousAf;
    private boolean supportsAutoAf;
    private int maxAfRegions;
    private boolean torchEnabled;
    private int sensorOrientation = 90;
    private boolean permissionRequested;
    private int frameCounter;

    private final AtomicBoolean hasResult = new AtomicBoolean(false);
    private final AtomicBoolean isDecodingFrame = new AtomicBoolean(false);
    private final AtomicBoolean isOpeningCamera = new AtomicBoolean(false);
    private final GboardQrScannerRuntime.ScanConfirmation barcodeConfirmation =
            new GboardQrScannerRuntime.ScanConfirmation();
    private MultiFormatReader qrFastReader;
    private MultiFormatReader qrHardReader;
    private MultiFormatReader barcodeFastReader;
    private MultiFormatReader barcodeHardReader;
    private byte[] captureBuffer;
    private byte[] decodeBuffer;
    private byte[] rotatedBuffer;

    private final Runnable autofocusPulseRunnable = new Runnable() {
        @Override
        public void run() {
            if (hasResult.get() || cameraDevice == null || captureSession == null) {
                return;
            }
            triggerFocusMetering(null);
            if (cameraHandler != null) {
                cameraHandler.postDelayed(this, AUTOFOCUS_PULSE_MS);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        try {
            Window window = getWindow();
            window.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            window.setGravity(Gravity.BOTTOM);
        } catch (Throwable ignored) {
        }

        qrFastReader = createReader(TWO_D_FORMATS, true, false);
        qrHardReader = createReader(TWO_D_FORMATS, true, true);
        barcodeFastReader = createReader(ONE_D_FORMATS, false, false);
        barcodeHardReader = createReader(ONE_D_FORMATS, false, true);
        setContentView(buildContentView());
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        hasResult.set(false);
        isDecodingFrame.set(false);
        frameCounter = 0;
        barcodeConfirmation.reset();
    }

    @Override
    protected void onResume() {
        super.onResume();
        hasResult.set(false);
        isDecodingFrame.set(false);
        frameCounter = 0;
        barcodeConfirmation.reset();
        GboardQrScannerRuntime.setScannerVisible(true);
        updateAutoEnterPill();
        startBackgroundThreads();
        if (!hasCameraPermission()) {
            if (!permissionRequested) {
                permissionRequested = true;
                requestCameraPermission();
            } else {
                showStatusError("Camera permission required", "Grant Permission");
            }
            return;
        }
        hideRetryButton();
        setStatusText("Starting camera...");
        if (textureView.isAvailable()) {
            openCamera(textureView.getWidth(), textureView.getHeight());
        } else {
            textureView.setSurfaceTextureListener(surfaceTextureListener);
        }
    }

    @Override
    protected void onPause() {
        GboardQrScannerRuntime.setScannerVisible(false);
        stopAutofocusPulse();
        closeCamera();
        stopBackgroundThreads();
        super.onPause();
    }

    @Override
    public void onRequestPermissionsResult(
            int requestCode,
            String[] permissions,
            int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_CAMERA_PERMISSION) {
            return;
        }
        if (grantResults != null
                && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            hideRetryButton();
            setStatusText("Starting camera...");
            if (textureView != null && textureView.isAvailable()) {
                openCamera(textureView.getWidth(), textureView.getHeight());
            } else if (textureView != null) {
                textureView.setSurfaceTextureListener(surfaceTextureListener);
            }
        } else {
            showStatusError(
                    "Camera permission denied. Allow Camera in App Settings.",
                    "Grant Permission");
        }
    }

    @Override
    public void finish() {
        super.finish();
        overridePendingTransition(0, 0);
    }

    @SuppressLint("ClickableViewAccessibility")
    private View buildContentView() {
        final FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.TRANSPARENT);
        // Tapping anywhere on the transparent app area above the scanner closes cleanly.
        root.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });

        int requestedH = getIntent() != null
                ? getIntent().getIntExtra(GboardQrScannerRuntime.EXTRA_KB_HEIGHT_PX, 0)
                : 0;
        // Raise slightly above raw keyboard height so QR & barcode framing feels spacious.
        int desiredPreviewArea = requestedH > 0 ? (requestedH + dp(28)) : dp(330);
        int previewAreaH = Math.max(dp(290), Math.min(dp(390), desiredPreviewArea));

        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setClickable(true);
        GradientDrawable sheetBg = new GradientDrawable();
        sheetBg.setColor(0xFF141820);
        sheetBg.setCornerRadii(new float[]{
                dp(22), dp(22), dp(22), dp(22), 0, 0, 0, 0
        });
        sheet.setBackground(sheetBg);

        // Subtle drag handle pill at the very top of the rounded sheet.
        LinearLayout handleWrap = new LinearLayout(this);
        handleWrap.setGravity(Gravity.CENTER);
        handleWrap.setPadding(0, dp(8), 0, dp(4));
        View handle = new View(this);
        GradientDrawable handleBg = new GradientDrawable();
        handleBg.setColor(0x44FFFFFF);
        handleBg.setCornerRadius(dp(2));
        handle.setBackground(handleBg);
        handleWrap.addView(handle, new LinearLayout.LayoutParams(dp(38), dp(4)));
        sheet.addView(handleWrap, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        // Solid dark header bar ABOVE the camera preview (never overlaps camera feed).
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(12), dp(4), dp(12), dp(10));

        TextView closeBtn = createCircleButton("\u2715", "Close scanner");
        closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        closeBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        topBar.addView(closeBtn, new LinearLayout.LayoutParams(dp(36), dp(36)));

        statusLabel = new TextView(this);
        statusLabel.setText("Starting...");
        statusLabel.setTextColor(0xFFE8EAED);
        statusLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        statusLabel.setSingleLine(true);
        statusLabel.setEllipsize(TextUtils.TruncateAt.END);
        statusLabel.setPadding(dp(10), 0, dp(8), 0);
        topBar.addView(statusLabel, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        zoomPill = new TextView(this);
        zoomPill.setText("1x");
        zoomPill.setTextColor(Color.WHITE);
        zoomPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        zoomPill.setPadding(dp(11), dp(6), dp(11), dp(6));
        zoomPill.setVisibility(View.GONE);
        updateZoomPill();
        zoomPill.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleZoom();
            }
        });
        LinearLayout.LayoutParams zoomLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        zoomLp.rightMargin = dp(6);
        topBar.addView(zoomPill, zoomLp);

        autoEnterPill = new TextView(this);
        autoEnterPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        autoEnterPill.setPadding(dp(11), dp(6), dp(11), dp(6));
        autoEnterPill.setGravity(Gravity.CENTER);
        autoEnterPill.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean next = !GboardQrScannerSettings.isAutoEnterEnabled(GboardQrScannerActivity.this);
                GboardQrScannerSettings.writeAutoEnterEnabled(GboardQrScannerActivity.this, next);
                updateAutoEnterPill();
            }
        });
        LinearLayout.LayoutParams enterLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        enterLp.rightMargin = dp(6);
        topBar.addView(autoEnterPill, enterLp);

        torchButton = new ImageView(this);
        torchButton.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        torchButton.setContentDescription("Toggle flash");
        torchButton.setVisibility(View.INVISIBLE);
        torchButton.setPadding(dp(9), dp(9), dp(9), dp(9));
        styleTorchButton();
        torchButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleTorch();
            }
        });
        topBar.addView(torchButton, new LinearLayout.LayoutParams(dp(36), dp(36)));

        sheet.addView(topBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        // Clean unobstructed camera preview rectangle below the header bar.
        FrameLayout previewWrap = new FrameLayout(this);
        previewWrap.setBackgroundColor(Color.BLACK);

        textureView = new TextureView(this);
        textureView.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (event.getAction() == MotionEvent.ACTION_DOWN) {
                    triggerFocusMetering(event);
                    setStatusText("Focusing...");
                }
                return false;
            }
        });
        previewWrap.addView(textureView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        ViewfinderOverlay overlay = new ViewfinderOverlay(this);
        previewWrap.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        retryButton = new TextView(this);
        retryButton.setText("Retry Camera");
        retryButton.setTextColor(Color.BLACK);
        retryButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        retryButton.setPadding(dp(18), dp(8), dp(18), dp(8));
        GradientDrawable retryBg = new GradientDrawable();
        retryBg.setCornerRadius(dp(18));
        retryBg.setColor(0xFFA8C7FA);
        retryButton.setBackground(retryBg);
        retryButton.setVisibility(View.GONE);
        retryButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!hasCameraPermission()) {
                    requestCameraPermission();
                    return;
                }
                hideRetryButton();
                closeCamera();
                setStatusText("Starting...");
                if (textureView != null && textureView.isAvailable()) {
                    openCamera(textureView.getWidth(), textureView.getHeight());
                } else if (textureView != null) {
                    textureView.setSurfaceTextureListener(surfaceTextureListener);
                }
            }
        });
        FrameLayout.LayoutParams retryLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        retryLp.bottomMargin = dp(16);
        previewWrap.addView(retryButton, retryLp);

        LinearLayout.LayoutParams previewLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                previewAreaH);
        sheet.addView(previewWrap, previewLp);

        // Compact footer strip cleanly separating camera preview from navigation bar.
        TextView hint = new TextView(this);
        hint.setText("Tap preview to focus \u2022 Tap outside to close");
        hint.setTextColor(0xAAFFFFFF);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(dp(12), dp(8), dp(12), dp(8));
        sheet.addView(hint, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        // Seamless bottom spacer matching the exact system navigation bar height so nothing
        // is ever hidden behind 3-button or gesture navigation bars.
        final View navSpacer = new View(this);
        navSpacer.setBackgroundColor(0xFF141820);
        final int fallbackNavPx = getNavigationBarHeightFallback();
        sheet.addView(navSpacer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                fallbackNavPx));

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT_WATCH) {
            root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                @Override
                public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                    int bottom = fallbackNavPx;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        bottom = insets.getInsets(WindowInsets.Type.navigationBars()).bottom;
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        bottom = insets.getSystemWindowInsetBottom();
                    }
                    ViewGroup.LayoutParams lp = navSpacer.getLayoutParams();
                    if (lp != null && lp.height != bottom) {
                        lp.height = Math.max(0, bottom);
                        navSpacer.setLayoutParams(lp);
                    }
                    return insets;
                }
            });
        }

        FrameLayout.LayoutParams sheetLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM);
        root.addView(sheet, sheetLp);

        return root;
    }

    private int getNavigationBarHeightFallback() {
        try {
            int resId = getResources().getIdentifier("navigation_bar_height", "dimen", "android");
            if (resId > 0) {
                return getResources().getDimensionPixelSize(resId);
            }
        } catch (Throwable ignored) {
        }
        return dp(42);
    }

    private void styleTorchButton() {
        if (torchButton == null) {
            return;
        }
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(torchEnabled ? 0xFFA8C7FA : 0xFF282D37);
        torchButton.setBackground(bg);
        torchButton.setImageDrawable(new FlashIconDrawable(torchEnabled ? Color.BLACK : 0xFFE8EAED));
    }

    private TextView createCircleButton(String label, String contentDesc) {
        TextView btn = new TextView(this);
        btn.setText(label);
        btn.setTextColor(0xFFE8EAED);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        btn.setGravity(Gravity.CENTER);
        btn.setContentDescription(contentDesc);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0xFF282D37);
        btn.setBackground(bg);
        return btn;
    }

    private void updateAutoEnterPill() {
        if (autoEnterPill == null) {
            return;
        }
        boolean autoEnter = GboardQrScannerSettings.isAutoEnterEnabled(this);
        autoEnterPill.setText(autoEnter ? "\u21B5 ON" : "\u21B5 OFF");
        autoEnterPill.setTextColor(autoEnter ? Color.BLACK : 0xFFE8EAED);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(18));
        bg.setColor(autoEnter ? 0xFFA8C7FA : 0xFF282D37);
        if (!autoEnter) {
            bg.setStroke(dp(1), 0x44FFFFFF);
        }
        autoEnterPill.setBackground(bg);
    }

    private void updateZoomPill() {
        if (zoomPill == null) {
            return;
        }
        zoomPill.setText(zoom2xEnabled ? "2x" : "1x");
        zoomPill.setTextColor(zoom2xEnabled ? Color.BLACK : 0xFFE8EAED);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(18));
        bg.setColor(zoom2xEnabled ? 0xFFA8C7FA : 0xFF282D37);
        if (!zoom2xEnabled) {
            bg.setStroke(dp(1), 0x44FFFFFF);
        }
        zoomPill.setBackground(bg);
    }

    private void setStatusText(final String text) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (statusLabel != null) {
                    statusLabel.setText(text);
                }
            }
        });
    }

    private void showStatusError(final String message, final String buttonLabel) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (statusLabel != null) {
                    statusLabel.setText(message);
                }
                if (retryButton != null) {
                    retryButton.setText(buttonLabel);
                    retryButton.setVisibility(View.VISIBLE);
                }
            }
        });
    }

    private void hideRetryButton() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (retryButton != null) {
                    retryButton.setVisibility(View.GONE);
                }
            }
        });
    }

    private boolean hasCameraPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return true;
        }
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestCameraPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQUEST_CAMERA_PERMISSION);
        }
    }

    private final TextureView.SurfaceTextureListener surfaceTextureListener =
            new TextureView.SurfaceTextureListener() {
                @Override
                public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
                    openCamera(width, height);
                }

                @Override
                public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
                    configureTransform(width, height);
                }

                @Override
                public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
                    return true;
                }

                @Override
                public void onSurfaceTextureUpdated(SurfaceTexture surface) {
                }
            };

    @SuppressLint("MissingPermission")
    private void openCamera(int viewWidth, int viewHeight) {
        if (!hasCameraPermission() || hasResult.get() || cameraDevice != null) {
            return;
        }
        if (!isOpeningCamera.compareAndSet(false, true)) {
            return;
        }
        CameraManager manager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        if (manager == null) {
            isOpeningCamera.set(false);
            showStatusError("Camera service unavailable", "Retry Camera");
            return;
        }
        try {
            selectedCameraId = selectBackCamera(manager);
            if (selectedCameraId == null) {
                isOpeningCamera.set(false);
                showStatusError("No camera found on this device", "Retry Camera");
                return;
            }
            CameraCharacteristics chars = manager.getCameraCharacteristics(selectedCameraId);
            Boolean flashAvailable = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
            hasFlashUnit = Boolean.TRUE.equals(flashAvailable);

            activeArraySize = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            Float maxZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
            maxDigitalZoom = maxZoom != null ? maxZoom : 1f;

            Integer regions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
            maxAfRegions = regions != null ? regions : 0;

            int[] afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
            supportsContinuousAf = containsInt(afModes, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            supportsAutoAf = containsInt(afModes, CaptureRequest.CONTROL_AF_MODE_AUTO);

            Integer orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = orientation != null ? orientation : 90;

            StreamConfigurationMap map =
                    chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map != null) {
                previewSize = chooseOptimalSize(
                        map.getOutputSizes(SurfaceTexture.class),
                        map.getOutputSizes(ImageFormat.YUV_420_888));
            }

            final boolean showZoom = activeArraySize != null && maxDigitalZoom >= 2.0f;
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (torchButton != null) {
                        torchButton.setVisibility(hasFlashUnit ? View.VISIBLE : View.INVISIBLE);
                    }
                    if (zoomPill != null) {
                        zoomPill.setVisibility(showZoom ? View.VISIBLE : View.GONE);
                    }
                    configureTransform(viewWidth, viewHeight);
                }
            });

            if (imageReader != null) {
                try {
                    imageReader.close();
                } catch (Throwable ignored) {
                }
            }
            imageReader = ImageReader.newInstance(
                    previewSize.getWidth(),
                    previewSize.getHeight(),
                    ImageFormat.YUV_420_888,
                    3);
            imageReader.setOnImageAvailableListener(onImageAvailableListener, cameraHandler);

            manager.openCamera(selectedCameraId, stateCallback, cameraHandler);
        } catch (Throwable t) {
            isOpeningCamera.set(false);
            Log.e(TAG, "Failed to open camera", t);
            showStatusError("Could not start camera: " + safeMsg(t), "Retry Camera");
        }
    }

    private String selectBackCamera(CameraManager manager) throws CameraAccessException {
        String fallback = null;
        for (String id : manager.getCameraIdList()) {
            CameraCharacteristics chars = manager.getCameraCharacteristics(id);
            Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                return id;
            }
            if (fallback == null) {
                fallback = id;
            }
        }
        return fallback;
    }

    private Size chooseOptimalSize(Size[] previewChoices, Size[] yuvChoices) {
        if (previewChoices == null || previewChoices.length == 0) {
            return new Size(TARGET_PREVIEW_WIDTH, TARGET_PREVIEW_HEIGHT);
        }
        Set<String> yuvKeys = new HashSet<>();
        if (yuvChoices != null) {
            for (Size s : yuvChoices) {
                yuvKeys.add(s.getWidth() + "x" + s.getHeight());
            }
        }
        Size bestCommon = null;
        int bestCommonScore = Integer.MAX_VALUE;
        Size bestPreview = previewChoices[0];
        int bestPreviewScore = Integer.MAX_VALUE;

        for (Size size : previewChoices) {
            int w = size.getWidth();
            int h = size.getHeight();
            if (w < 640 || h < 480 || w > 1920 || h > 1440) {
                continue;
            }
            int score = Math.abs(w - TARGET_PREVIEW_WIDTH) + Math.abs(h - TARGET_PREVIEW_HEIGHT);
            if (score < bestPreviewScore) {
                bestPreviewScore = score;
                bestPreview = size;
            }
            if (yuvKeys.contains(w + "x" + h) && score < bestCommonScore) {
                bestCommonScore = score;
                bestCommon = size;
            }
        }
        return bestCommon != null ? bestCommon : bestPreview;
    }

    private void configureTransform(int viewWidth, int viewHeight) {
        if (textureView == null || previewSize == null || viewWidth <= 0 || viewHeight <= 0) {
            return;
        }
        int rotation = getWindowManager().getDefaultDisplay().getRotation();
        Matrix matrix = new Matrix();
        RectF viewRect = new RectF(0, 0, viewWidth, viewHeight);
        float centerX = viewRect.centerX();
        float centerY = viewRect.centerY();

        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            RectF bufferRect = new RectF(0, 0, previewSize.getHeight(), previewSize.getWidth());
            bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY());
            matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL);
            float scale = Math.max(
                    (float) viewHeight / previewSize.getHeight(),
                    (float) viewWidth / previewSize.getWidth());
            matrix.postScale(scale, scale, centerX, centerY);
            matrix.postRotate(90 * (rotation - 2), centerX, centerY);
        } else {
            float previewAspect = (float) previewSize.getHeight() / (float) previewSize.getWidth();
            float viewAspect = (float) viewWidth / (float) viewHeight;
            float scaleX = 1f;
            float scaleY = 1f;
            if (previewAspect > viewAspect) {
                scaleX = previewAspect / viewAspect;
            } else {
                scaleY = viewAspect / previewAspect;
            }
            matrix.setScale(scaleX, scaleY, centerX, centerY);
        }
        textureView.setTransform(matrix);
    }

    private final CameraDevice.StateCallback stateCallback = new CameraDevice.StateCallback() {
        @Override
        public void onOpened(CameraDevice camera) {
            isOpeningCamera.set(false);
            cameraDevice = camera;
            createPreviewSession();
        }

        @Override
        public void onDisconnected(CameraDevice camera) {
            isOpeningCamera.set(false);
            camera.close();
            if (cameraDevice == camera) {
                cameraDevice = null;
            }
            showStatusError("Camera disconnected", "Retry Camera");
        }

        @Override
        public void onError(CameraDevice camera, int error) {
            isOpeningCamera.set(false);
            camera.close();
            if (cameraDevice == camera) {
                cameraDevice = null;
            }
            Log.e(TAG, "CameraDevice.onError: " + error);
            showStatusError("Camera error (" + error + "). Tap Retry.", "Retry Camera");
        }
    };

    private void createPreviewSession() {
        if (cameraDevice == null || imageReader == null
                || textureView == null || !textureView.isAvailable()) {
            return;
        }
        try {
            SurfaceTexture texture = textureView.getSurfaceTexture();
            if (texture == null) {
                showStatusError("Preview surface unavailable", "Retry Camera");
                return;
            }
            texture.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
            Surface previewSurface = new Surface(texture);
            Surface readerSurface = imageReader.getSurface();

            previewRequestBuilder =
                    cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            previewRequestBuilder.addTarget(previewSurface);
            previewRequestBuilder.addTarget(readerSurface);

            if (supportsContinuousAf) {
                previewRequestBuilder.set(
                        CaptureRequest.CONTROL_AF_MODE,
                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            } else if (supportsAutoAf) {
                previewRequestBuilder.set(
                        CaptureRequest.CONTROL_AF_MODE,
                        CaptureRequest.CONTROL_AF_MODE_AUTO);
            }
            if (hasFlashUnit) {
                previewRequestBuilder.set(
                        CaptureRequest.FLASH_MODE,
                        torchEnabled ? CameraMetadata.FLASH_MODE_TORCH : CameraMetadata.FLASH_MODE_OFF);
            }
            applyZoomCrop(previewRequestBuilder);

            cameraDevice.createCaptureSession(
                    Arrays.asList(previewSurface, readerSurface),
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession session) {
                            if (cameraDevice == null) {
                                return;
                            }
                            captureSession = session;
                            try {
                                captureSession.setRepeatingRequest(
                                        previewRequestBuilder.build(),
                                        null,
                                        cameraHandler);
                                barcodeConfirmation.reset();
                                setStatusText("QR / Barcode");
                                startAutofocusPulse();
                            } catch (Throwable t) {
                                Log.e(TAG, "Failed to start preview", t);
                                showStatusError("Preview failed: " + safeMsg(t), "Retry Camera");
                            }
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession session) {
                            Log.e(TAG, "Camera session configuration failed");
                            showStatusError("Camera configuration failed. Tap Retry.", "Retry Camera");
                        }
                    },
                    cameraHandler);
        } catch (Throwable t) {
            Log.e(TAG, "createPreviewSession failed", t);
            showStatusError("Camera session error: " + safeMsg(t), "Retry Camera");
        }
    }

    private void applyZoomCrop(CaptureRequest.Builder builder) {
        if (builder == null || activeArraySize == null) {
            return;
        }
        float zoom = (zoom2xEnabled && maxDigitalZoom >= 2.0f) ? 2.0f : 1.0f;
        int cropW = Math.round(activeArraySize.width() / zoom);
        int cropH = Math.round(activeArraySize.height() / zoom);
        int left = activeArraySize.left + (activeArraySize.width() - cropW) / 2;
        int top = activeArraySize.top + (activeArraySize.height() - cropH) / 2;
        builder.set(CaptureRequest.SCALER_CROP_REGION, new Rect(left, top, left + cropW, top + cropH));
    }

    private void toggleZoom() {
        if (activeArraySize == null || maxDigitalZoom < 2.0f
                || captureSession == null || previewRequestBuilder == null) {
            return;
        }
        zoom2xEnabled = !zoom2xEnabled;
        updateZoomPill();
        try {
            applyZoomCrop(previewRequestBuilder);
            captureSession.setRepeatingRequest(
                    previewRequestBuilder.build(),
                    null,
                    cameraHandler);
        } catch (Throwable t) {
            Log.w(TAG, "toggleZoom failed", t);
        }
    }

    private void toggleTorch() {
        if (!hasFlashUnit || captureSession == null || previewRequestBuilder == null) {
            return;
        }
        torchEnabled = !torchEnabled;
        try {
            previewRequestBuilder.set(
                    CaptureRequest.FLASH_MODE,
                    torchEnabled ? CameraMetadata.FLASH_MODE_TORCH : CameraMetadata.FLASH_MODE_OFF);
            captureSession.setRepeatingRequest(
                    previewRequestBuilder.build(),
                    null,
                    cameraHandler);
            styleTorchButton();
        } catch (Throwable t) {
            Log.w(TAG, "toggleTorch failed", t);
        }
    }

    private void triggerFocusMetering(MotionEvent event) {
        if (captureSession == null || previewRequestBuilder == null || cameraHandler == null) {
            return;
        }
        if (!supportsAutoAf && !supportsContinuousAf) {
            return;
        }
        cameraHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (captureSession == null || previewRequestBuilder == null) {
                        return;
                    }
                    if (activeArraySize != null && maxAfRegions > 0) {
                        int rw = activeArraySize.width() / 4;
                        int rh = activeArraySize.height() / 4;
                        int cx = activeArraySize.centerX();
                        int cy = activeArraySize.centerY();
                        if (event != null && textureView != null
                                && textureView.getWidth() > 0 && textureView.getHeight() > 0) {
                            float nx = Math.max(0.15f, Math.min(0.85f, event.getX() / textureView.getWidth()));
                            float ny = Math.max(0.15f, Math.min(0.85f, event.getY() / textureView.getHeight()));
                            cx = activeArraySize.left + Math.round(ny * activeArraySize.width());
                            cy = activeArraySize.top + Math.round((1f - nx) * activeArraySize.height());
                        }
                        int left = Math.max(activeArraySize.left, cx - rw / 2);
                        int top = Math.max(activeArraySize.top, cy - rh / 2);
                        int w = Math.min(rw, activeArraySize.right - left);
                        int h = Math.min(rh, activeArraySize.bottom - top);
                        if (w > 0 && h > 0) {
                            previewRequestBuilder.set(
                                    CaptureRequest.CONTROL_AF_REGIONS,
                                    new MeteringRectangle[]{new MeteringRectangle(left, top, w, h, 1000)});
                        }
                    }
                    previewRequestBuilder.set(
                            CaptureRequest.CONTROL_AF_TRIGGER,
                            CameraMetadata.CONTROL_AF_TRIGGER_START);
                    captureSession.capture(previewRequestBuilder.build(), null, cameraHandler);
                    previewRequestBuilder.set(
                            CaptureRequest.CONTROL_AF_TRIGGER,
                            CameraMetadata.CONTROL_AF_TRIGGER_IDLE);
                    if (event != null && supportsContinuousAf && cameraHandler != null) {
                        cameraHandler.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    if (captureSession == null || previewRequestBuilder == null || hasResult.get()) {
                                        return;
                                    }
                                    previewRequestBuilder.set(
                                            CaptureRequest.CONTROL_AF_TRIGGER,
                                            CameraMetadata.CONTROL_AF_TRIGGER_CANCEL);
                                    captureSession.capture(previewRequestBuilder.build(), null, cameraHandler);
                                    previewRequestBuilder.set(
                                            CaptureRequest.CONTROL_AF_TRIGGER,
                                            CameraMetadata.CONTROL_AF_TRIGGER_IDLE);
                                    previewRequestBuilder.set(
                                            CaptureRequest.CONTROL_AF_MODE,
                                            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                                    captureSession.setRepeatingRequest(
                                            previewRequestBuilder.build(), null, cameraHandler);
                                } catch (Throwable ignored) {
                                }
                            }
                        }, 1_500L);
                    }
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private void startAutofocusPulse() {
        stopAutofocusPulse();
        // Do not spam AF triggers when CONTINUOUS_PICTURE is active (causes focus hunting on some HALs).
        if (!supportsContinuousAf && supportsAutoAf && cameraHandler != null) {
            cameraHandler.postDelayed(autofocusPulseRunnable, AUTOFOCUS_PULSE_MS);
        }
    }

    private void stopAutofocusPulse() {
        if (cameraHandler != null) {
            cameraHandler.removeCallbacks(autofocusPulseRunnable);
        }
    }

    private final ImageReader.OnImageAvailableListener onImageAvailableListener =
            new ImageReader.OnImageAvailableListener() {
                @Override
                public void onImageAvailable(ImageReader reader) {
                    Image image = null;
                    try {
                        image = reader.acquireLatestImage();
                        if (image == null || hasResult.get() || decodeHandler == null) {
                            return;
                        }
                        if (!isDecodingFrame.compareAndSet(false, true)) {
                            return;
                        }
                        final int width = image.getWidth();
                        final int height = image.getHeight();
                        Image.Plane[] planes = image.getPlanes();
                        if (planes == null || planes.length == 0 || width <= 0 || height <= 0) {
                            isDecodingFrame.set(false);
                            return;
                        }
                        Image.Plane yPlane = planes[0];
                        ByteBuffer buffer = yPlane.getBuffer();
                        int rowStride = yPlane.getRowStride();
                        int pixelStride = yPlane.getPixelStride();
                        int needed = width * height;
                        if (captureBuffer == null || captureBuffer.length < needed) {
                            captureBuffer = new byte[needed];
                        }
                        boolean copied = GboardQrScannerRuntime.extractYPlane(
                                buffer, width, height, rowStride, pixelStride, captureBuffer);
                        image.close();
                        image = null;

                        if (!copied) {
                            isDecodingFrame.set(false);
                            return;
                        }

                        if (decodeBuffer == null || decodeBuffer.length < needed) {
                            decodeBuffer = new byte[needed];
                        }
                        System.arraycopy(captureBuffer, 0, decodeBuffer, 0, needed);
                        final byte[] frameData = decodeBuffer;

                        decodeHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    decodeFrame(frameData, width, height);
                                } catch (Throwable t) {
                                    Log.w(TAG, "Frame decode error", t);
                                } finally {
                                    isDecodingFrame.set(false);
                                }
                            }
                        });
                    } catch (Throwable t) {
                        isDecodingFrame.set(false);
                        Log.w(TAG, "onImageAvailable error", t);
                    } finally {
                        if (image != null) {
                            image.close();
                        }
                    }
                }
            };

    private void decodeFrame(byte[] yData, int width, int height) {
        if (hasResult.get()) {
            return;
        }
        final int idx = frameCounter++;
        final boolean canRotate = (sensorOrientation == 90 || sensorOrientation == 270);
        boolean rotatedReady = false;

        // ---- FAST PATH (runs every frame, ~15-35ms total -> instant response) ----
        // 1. 2D QR / DataMatrix / Aztec on 78% center square crop (NO TRY_HARDER -> ultra fast).
        ScanHit hit = tryDecode2DCrop(qrFastReader, yData, width, height, false, false);

        // 2. 1D Barcode horizontal strip on 90°-rotated portrait frame (normal phone hold).
        if (hit == null && canRotate) {
            int needed = width * height;
            if (rotatedBuffer == null || rotatedBuffer.length < needed) {
                rotatedBuffer = new byte[needed];
            }
            GboardQrScannerRuntime.rotate90CW(yData, width, height, rotatedBuffer);
            rotatedReady = true;
            hit = tryDecode1DStrip(barcodeFastReader, rotatedBuffer, height, width, 0.94f, 0.56f, false);
        }

        // 3. 1D Barcode horizontal strip on raw landscape frame (vertical/sideways barcode).
        if (hit == null) {
            hit = tryDecode1DStrip(barcodeFastReader, yData, width, height, 0.94f, 0.56f, false);
        }

        // 4. 2D GlobalHistogram fast pass (handles glossy screens & low contrast instantly).
        if (hit == null) {
            hit = tryDecode2DCrop(qrFastReader, yData, width, height, true, false);
        }

        // ---- FALLBACK PATH (1 lightweight extra pass per frame so FPS stays 20-30 FPS) ----
        if (hit == null) {
            int slot = idx % 3;
            if (slot == 0) {
                // Full-frame 2D TRY_HARDER (tiny, dense, far-away, or off-center QR codes).
                hit = tryDecode2DFull(qrHardReader, yData, width, height, false);
            } else if (slot == 1) {
                // Inverted 2D (white-on-black / dark-mode QR codes on screens).
                hit = tryDecode2DCrop(qrFastReader, yData, width, height, false, true);
                if (hit == null) {
                    hit = tryDecode2DCrop(qrFastReader, yData, width, height, true, true);
                }
            } else {
                // Tough 1D barcodes with TRY_HARDER (thin, glossy, or slightly angled barcodes).
                if (canRotate && !rotatedReady) {
                    int needed = width * height;
                    if (rotatedBuffer == null || rotatedBuffer.length < needed) {
                        rotatedBuffer = new byte[needed];
                    }
                    GboardQrScannerRuntime.rotate90CW(yData, width, height, rotatedBuffer);
                    rotatedReady = true;
                }
                if (rotatedReady) {
                    hit = tryDecode1DStrip(barcodeHardReader, rotatedBuffer, height, width, 0.96f, 0.68f, true);
                }
                if (hit == null) {
                    hit = tryDecode1DStrip(barcodeHardReader, yData, width, height, 0.96f, 0.68f, true);
                }
            }
        }

        if (hit == null) {
            return;
        }

        // 2D codes have strong ECC/finders -> ACCEPT INSTANTLY on the first read (zero delay!).
        // 1D barcodes require 2 matching reads within 3.5s -> zero background stripe false positives.
        if (!hit.is2D && !barcodeConfirmation.accept(hit.text, SystemClock.elapsedRealtime())) {
            setStatusText("Hold steady...");
            return;
        }

        if (hasResult.compareAndSet(false, true)) {
            stopAutofocusPulse();
            final String finalText = hit.text.trim();
            final String label = hit.is2D ? "QR Scanned: " : "Barcode Scanned: ";
            final String preview = finalText.length() > 36
                    ? finalText.substring(0, 36) + "..."
                    : finalText;
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    triggerHaptic();
                    Toast.makeText(
                            GboardQrScannerActivity.this,
                            label + preview,
                            Toast.LENGTH_SHORT).show();
                    GboardQrScannerRuntime.setScannerVisible(false);
                    GboardQrScannerRuntime.onQrScanned(GboardQrScannerActivity.this, finalText);
                    finish();
                }
            });
        }
    }

    private ScanHit tryDecode2DCrop(
            MultiFormatReader reader,
            byte[] data,
            int width,
            int height,
            boolean useGlobal,
            boolean invert) {
        int cropSize = Math.round(Math.min(width, height) * 0.78f);
        if (cropSize < 120) {
            return null;
        }
        int left = (width - cropSize) / 2;
        int top = (height - cropSize) / 2;
        LuminanceSource source = new PlanarYUVLuminanceSource(
                data, width, height, left, top, cropSize, cropSize, false);
        if (invert) {
            source = source.invert();
        }
        BinaryBitmap bitmap = new BinaryBitmap(
                useGlobal ? new GlobalHistogramBinarizer(source) : new HybridBinarizer(source));
        return decodeWithReader(reader, bitmap, true);
    }

    private ScanHit tryDecode2DFull(
            MultiFormatReader reader,
            byte[] data,
            int width,
            int height,
            boolean invert) {
        LuminanceSource source = new PlanarYUVLuminanceSource(
                data, width, height, 0, 0, width, height, false);
        if (invert) {
            source = source.invert();
        }
        ScanHit hit = decodeWithReader(reader, new BinaryBitmap(new HybridBinarizer(source)), true);
        if (hit != null) {
            return hit;
        }
        return decodeWithReader(reader, new BinaryBitmap(new GlobalHistogramBinarizer(source)), true);
    }

    private ScanHit tryDecode1DStrip(
            MultiFormatReader reader,
            byte[] data,
            int width,
            int height,
            float widthFrac,
            float heightFrac,
            boolean tryBothBinarizers) {
        int cropW = Math.round(width * widthFrac);
        int cropH = Math.round(height * heightFrac);
        if (cropW < 120 || cropH < 60) {
            return null;
        }
        int left = (width - cropW) / 2;
        int top = (height - cropH) / 2;
        LuminanceSource source = new PlanarYUVLuminanceSource(
                data, width, height, left, top, cropW, cropH, false);
        ScanHit hit = decodeWithReader(reader, new BinaryBitmap(new HybridBinarizer(source)), false);
        if (hit != null || !tryBothBinarizers) {
            return hit;
        }
        return decodeWithReader(reader, new BinaryBitmap(new GlobalHistogramBinarizer(source)), false);
    }

    private ScanHit decodeWithReader(MultiFormatReader reader, BinaryBitmap bitmap, boolean is2D) {
        try {
            Result result = reader.decodeWithState(bitmap);
            if (result == null) {
                return null;
            }
            BarcodeFormat format = result.getBarcodeFormat();
            String text = result.getText();
            if (text == null || text.trim().isEmpty()) {
                return null;
            }
            if (is2D) {
                if (!TWO_D_FORMATS.contains(format)) {
                    return null;
                }
            } else {
                if (!ONE_D_FORMATS.contains(format)
                        || !GboardQrScannerRuntime.isValidBarcodeResult(format.name(), text)) {
                    return null;
                }
            }
            return new ScanHit(text, format.name(), is2D);
        } catch (NotFoundException ignored) {
            return null;
        } catch (Throwable ignored) {
            return null;
        } finally {
            reader.reset();
        }
    }

    private MultiFormatReader createReader(
            List<BarcodeFormat> formats,
            boolean utf8,
            boolean tryHarder) {
        MultiFormatReader reader = new MultiFormatReader();
        Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);
        hints.put(DecodeHintType.POSSIBLE_FORMATS, formats);
        if (utf8) {
            hints.put(DecodeHintType.CHARACTER_SET, "UTF-8");
        }
        if (tryHarder) {
            hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        }
        reader.setHints(hints);
        return reader;
    }

    private static boolean containsInt(int[] arr, int target) {
        if (arr == null) {
            return false;
        }
        for (int v : arr) {
            if (v == target) {
                return true;
            }
        }
        return false;
    }

    private static String safeMsg(Throwable t) {
        String m = t.getMessage();
        return (m != null && !m.isEmpty()) ? m : t.getClass().getSimpleName();
    }

    @SuppressLint("MissingPermission")
    private void triggerHaptic() {
        try {
            Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            if (v != null && v.hasVibrator()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v.vibrate(VibrationEffect.createOneShot(45, VibrationEffect.DEFAULT_AMPLITUDE));
                } else {
                    v.vibrate(45);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void closeCamera() {
        isOpeningCamera.set(false);
        try {
            if (captureSession != null) {
                captureSession.close();
                captureSession = null;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (cameraDevice != null) {
                cameraDevice.close();
                cameraDevice = null;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (imageReader != null) {
                imageReader.close();
                imageReader = null;
            }
        } catch (Throwable ignored) {
        }
    }

    private void startBackgroundThreads() {
        if (cameraThread == null) {
            cameraThread = new HandlerThread("GboardProQrCamera");
            cameraThread.start();
            cameraHandler = new Handler(cameraThread.getLooper());
        }
        if (decodeThread == null) {
            decodeThread = new HandlerThread("GboardProQrDecoder");
            decodeThread.start();
            decodeHandler = new Handler(decodeThread.getLooper());
        }
    }

    private void stopBackgroundThreads() {
        if (decodeThread != null) {
            decodeThread.quitSafely();
            try {
                decodeThread.join(400);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                decodeThread = null;
                decodeHandler = null;
            }
        }
        if (cameraThread != null) {
            cameraThread.quitSafely();
            try {
                cameraThread.join(400);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                cameraThread = null;
                cameraHandler = null;
            }
        }
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
    }

    private static final class FlashIconDrawable extends android.graphics.drawable.Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        FlashIconDrawable(int color) {
            paint.setColor(color);
            paint.setStyle(Paint.Style.FILL);
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            float w = b.width();
            float h = b.height();
            float ox = b.left;
            float oy = b.top;
            path.reset();
            path.moveTo(ox + w * 0.56f, oy + h * 0.08f);
            path.lineTo(ox + w * 0.22f, oy + h * 0.56f);
            path.lineTo(ox + w * 0.48f, oy + h * 0.56f);
            path.lineTo(ox + w * 0.40f, oy + h * 0.92f);
            path.lineTo(ox + w * 0.78f, oy + h * 0.44f);
            path.lineTo(ox + w * 0.52f, oy + h * 0.44f);
            path.close();
            canvas.drawPath(path, paint);
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(android.graphics.ColorFilter colorFilter) {
            paint.setColorFilter(colorFilter);
        }

        @Override
        public int getOpacity() {
            return android.graphics.PixelFormat.TRANSLUCENT;
        }
    }

    private final class ViewfinderOverlay extends View {
        private final Paint maskPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint guidePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint cornerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF boxRect = new RectF();
        private final Path cornerPath = new Path();

        ViewfinderOverlay(Context context) {
            super(context);
            maskPaint.setColor(0x55000000);
            guidePaint.setColor(0x44FFFFFF);
            guidePaint.setStyle(Paint.Style.STROKE);
            guidePaint.setStrokeWidth(dp(1));
            cornerPaint.setColor(0xFFA8C7FA);
            cornerPaint.setStyle(Paint.Style.STROKE);
            cornerPaint.setStrokeWidth(dp(3));
            cornerPaint.setStrokeCap(Paint.Cap.ROUND);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth();
            float h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            float pad = dp(20);
            float maxW = Math.max(dp(100), w - pad * 2f);
            float maxH = Math.max(dp(80), h - pad * 2f);
            float boxW = Math.min(maxW * 0.90f, maxH * 1.48f);
            float boxH = Math.min(maxH * 0.88f, boxW * 0.68f);
            float left = (w - boxW) * 0.5f;
            float top = (h - boxH) * 0.5f;
            float right = left + boxW;
            float bottom = top + boxH;
            float radius = dp(14);
            float len = dp(24);

            // 4 pure hardware dim rectangles — zero software layer or PorterDuff CLEAR needed.
            canvas.drawRect(0, 0, w, top, maskPaint);
            canvas.drawRect(0, bottom, w, h, maskPaint);
            canvas.drawRect(0, top, left, bottom, maskPaint);
            canvas.drawRect(right, top, w, bottom, maskPaint);

            boxRect.set(left, top, right, bottom);
            canvas.drawRoundRect(boxRect, radius, radius, guidePaint);

            cornerPath.reset();
            cornerPath.moveTo(left, top + len);
            cornerPath.lineTo(left, top + radius);
            cornerPath.quadTo(left, top, left + radius, top);
            cornerPath.lineTo(left + len, top);
            cornerPath.moveTo(right - len, top);
            cornerPath.lineTo(right - radius, top);
            cornerPath.quadTo(right, top, right, top + radius);
            cornerPath.lineTo(right, top + len);
            cornerPath.moveTo(right, bottom - len);
            cornerPath.lineTo(right, bottom - radius);
            cornerPath.quadTo(right, bottom, right - radius, bottom);
            cornerPath.lineTo(right - len, bottom);
            cornerPath.moveTo(left + len, bottom);
            cornerPath.lineTo(left + radius, bottom);
            cornerPath.quadTo(left, bottom, left, bottom - radius);
            cornerPath.lineTo(left, bottom - len);
            canvas.drawPath(cornerPath, cornerPaint);
        }
    }
}
