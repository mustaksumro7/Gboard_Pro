/**
 * Gboard Pro - Gboard Enhancement Mod
 *
 * Inline Keyboard QR & Barcode Scanner Overlay
 * Licensed under the GNU General Public License v3.0 (GPLv3)
 */
package com.smartworldarafath.gboardpro.extension.qrscanner;

import android.annotation.SuppressLint;
import android.content.Context;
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
import android.inputmethodservice.InputMethodService;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Log;
import android.util.Size;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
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

import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Compact Camera2 + ZXing QR & 1D barcode scanner rendered directly inside Gboard's keyboard
 * area ({@code .keyboard-base-area}) so the active app and text field remain visible and focused.
 */
final class GboardQrInlineScannerView extends FrameLayout {

    static final String OVERLAY_TAG = "gboard_pro_qr_inline_overlay";
    private static final String TAG = "GboardProQR";
    private static final int TARGET_PREVIEW_WIDTH = 1280;
    private static final int TARGET_PREVIEW_HEIGHT = 960;
    private static final long AUTOFOCUS_PULSE_MS = 2_400L;

    private static final List<BarcodeFormat> TWO_D_FORMATS = Arrays.asList(
            BarcodeFormat.QR_CODE,
            BarcodeFormat.DATA_MATRIX,
            BarcodeFormat.AZTEC
    );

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
        final boolean is2D;

        ScanHit(String text, boolean is2D) {
            this.text = text;
            this.is2D = is2D;
        }
    }

    private final WeakReference<InputMethodService> imsRef;
    private final Runnable onCloseCallback;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    private TextureView textureView;
    private TextView statusLabel;
    private TextView retryButton;
    private TextView zoomPill;
    private TextView autoEnterPill;
    private TextView torchButton;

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
    private boolean hasFlashUnit;
    private boolean supportsContinuousAf;
    private boolean supportsAutoAf;
    private int maxAfRegions;
    private boolean torchEnabled;
    private int sensorOrientation = 90;
    private int frameCounter;

    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean hasResult = new AtomicBoolean(false);
    private final AtomicBoolean isDecodingFrame = new AtomicBoolean(false);
    private final AtomicBoolean isOpeningCamera = new AtomicBoolean(false);
    private final GboardQrScannerRuntime.ScanConfirmation barcodeConfirmation =
            new GboardQrScannerRuntime.ScanConfirmation();

    private final MultiFormatReader qrFastReader;
    private final MultiFormatReader qrHardReader;
    private final MultiFormatReader barcodeFastReader;
    private final MultiFormatReader barcodeHardReader;

    private byte[] captureBuffer;
    private byte[] decodeBuffer;
    private byte[] rotatedBuffer;

    private final Runnable autofocusPulseRunnable = new Runnable() {
        @Override
        public void run() {
            if (closed.get() || hasResult.get() || cameraDevice == null || captureSession == null) {
                return;
            }
            triggerFocusMetering(null);
            if (cameraHandler != null) {
                cameraHandler.postDelayed(this, AUTOFOCUS_PULSE_MS);
            }
        }
    };

    GboardQrInlineScannerView(
            Context context,
            InputMethodService ims,
            Runnable onCloseCallback) {
        super(context);
        this.imsRef = new WeakReference<>(ims);
        this.onCloseCallback = onCloseCallback;
        setTag(OVERLAY_TAG);
        setClickable(true);
        setFocusable(false);
        setFocusableInTouchMode(false);

        qrFastReader = createReader(TWO_D_FORMATS, true, false);
        qrHardReader = createReader(TWO_D_FORMATS, true, true);
        barcodeFastReader = createReader(ONE_D_FORMATS, false, false);
        barcodeHardReader = createReader(ONE_D_FORMATS, false, true);

        buildUi(context);
    }

    @SuppressLint("ClickableViewAccessibility")
    private void buildUi(Context ctx) {
        GradientDrawable rootBg = new GradientDrawable();
        rootBg.setColor(0xFF101318);
        rootBg.setCornerRadii(new float[]{
                dp(18), dp(18), dp(18), dp(18), 0, 0, 0, 0
        });
        setBackground(rootBg);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            setClipToOutline(true);
            setElevation(dp(8));
        }

        // Camera preview layer (keeps EditText focus intact).
        textureView = new TextureView(ctx);
        textureView.setFocusable(false);
        textureView.setOnTouchListener(new OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (event.getAction() == MotionEvent.ACTION_DOWN) {
                    triggerFocusMetering(event);
                    setStatusText("Focusing...");
                }
                return false;
            }
        });
        addView(textureView, new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        // Sleek wide QR + Barcode viewfinder mask.
        addView(new InlineViewfinderOverlay(ctx), new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        // Slim top control bar inside the keyboard area.
        LinearLayout topBar = new LinearLayout(ctx);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(10), dp(6), dp(10), dp(6));
        topBar.setBackgroundColor(0x990B0E13);

        TextView closeBtn = createCompactCircleButton(ctx, "\u2715", "Close scanner");
        closeBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                closeAndRemove();
            }
        });
        topBar.addView(closeBtn, new LinearLayout.LayoutParams(dp(34), dp(34)));

        statusLabel = new TextView(ctx);
        statusLabel.setText("Starting camera...");
        statusLabel.setTextColor(Color.WHITE);
        statusLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        statusLabel.setSingleLine(true);
        statusLabel.setPadding(dp(10), 0, dp(6), 0);
        topBar.addView(statusLabel, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        zoomPill = new TextView(ctx);
        zoomPill.setText("1x");
        zoomPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        zoomPill.setPadding(dp(10), dp(5), dp(10), dp(5));
        zoomPill.setVisibility(GONE);
        zoomPill.setOnClickListener(new OnClickListener() {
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
        updateZoomPill();

        autoEnterPill = new TextView(ctx);
        autoEnterPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        autoEnterPill.setPadding(dp(10), dp(5), dp(10), dp(5));
        autoEnterPill.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                Context c = getContext();
                boolean next = !GboardQrScannerSettings.isAutoEnterEnabled(c);
                GboardQrScannerSettings.writeAutoEnterEnabled(c, next);
                updateAutoEnterPill();
            }
        });
        LinearLayout.LayoutParams enterLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        enterLp.rightMargin = dp(6);
        topBar.addView(autoEnterPill, enterLp);
        updateAutoEnterPill();

        torchButton = createCompactCircleButton(ctx, "\u26A1", "Toggle flash");
        torchButton.setVisibility(INVISIBLE);
        torchButton.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleTorch();
            }
        });
        topBar.addView(torchButton, new LinearLayout.LayoutParams(dp(34), dp(34)));

        addView(topBar, new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP));

        // Retry button shown only if Camera2 reports an error.
        retryButton = new TextView(ctx);
        retryButton.setText("Retry Camera");
        retryButton.setTextColor(Color.BLACK);
        retryButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        retryButton.setPadding(dp(18), dp(8), dp(18), dp(8));
        GradientDrawable retryBg = new GradientDrawable();
        retryBg.setCornerRadius(dp(18));
        retryBg.setColor(0xFFA8C7FA);
        retryButton.setBackground(retryBg);
        retryButton.setVisibility(GONE);
        retryButton.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                hideRetryButton();
                closeCamera();
                setStatusText("Starting camera...");
                if (textureView != null && textureView.isAvailable()) {
                    openCamera(textureView.getWidth(), textureView.getHeight());
                } else if (textureView != null) {
                    textureView.setSurfaceTextureListener(surfaceTextureListener);
                }
            }
        });
        LayoutParams retryLp = new LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        retryLp.bottomMargin = dp(14);
        addView(retryButton, retryLp);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        closed.set(false);
        hasResult.set(false);
        isDecodingFrame.set(false);
        frameCounter = 0;
        barcodeConfirmation.reset();
        updateAutoEnterPill();
        startBackgroundThreads();
        if (textureView.isAvailable()) {
            openCamera(textureView.getWidth(), textureView.getHeight());
        } else {
            textureView.setSurfaceTextureListener(surfaceTextureListener);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        shutdownInternal();
        super.onDetachedFromWindow();
    }

    void closeAndRemove() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        shutdownInternal();
        uiHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (getParent() instanceof ViewGroup) {
                        ((ViewGroup) getParent()).removeView(GboardQrInlineScannerView.this);
                    }
                } catch (Throwable ignored) {
                }
                if (onCloseCallback != null) {
                    onCloseCallback.run();
                }
            }
        });
    }

    private void shutdownInternal() {
        stopAutofocusPulse();
        closeCamera();
        stopBackgroundThreads();
    }

    private final TextureView.SurfaceTextureListener surfaceTextureListener =
            new TextureView.SurfaceTextureListener() {
                @Override
                public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
                    if (!closed.get()) {
                        openCamera(width, height);
                    }
                }

                @Override
                public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
                    configureTransform(width, height);
                }

                @Override
                public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
                    closeCamera();
                    return true;
                }

                @Override
                public void onSurfaceTextureUpdated(SurfaceTexture surface) {
                }
            };

    @SuppressLint("MissingPermission")
    private void openCamera(final int viewWidth, final int viewHeight) {
        if (closed.get() || cameraDevice != null || !isOpeningCamera.compareAndSet(false, true)) {
            return;
        }
        CameraManager manager = (CameraManager) getContext().getSystemService(Context.CAMERA_SERVICE);
        if (manager == null) {
            isOpeningCamera.set(false);
            showError("Camera unavailable");
            return;
        }
        try {
            String cameraId = selectBackCamera(manager);
            if (cameraId == null) {
                isOpeningCamera.set(false);
                showError("No camera found");
                return;
            }
            CameraCharacteristics chars = manager.getCameraCharacteristics(cameraId);
            hasFlashUnit = Boolean.TRUE.equals(chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE));
            activeArraySize = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            Float maxZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
            maxDigitalZoom = maxZoom != null ? maxZoom : 1f;
            Integer regions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
            maxAfRegions = regions != null ? regions : 0;
            int[] afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
            supportsContinuousAf = containsInt(afModes, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            supportsAutoAf = containsInt(afModes, CaptureRequest.CONTROL_AF_MODE_AUTO);
            Integer orient = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = orient != null ? orient : 90;

            StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map != null) {
                previewSize = chooseOptimalSize(
                        map.getOutputSizes(SurfaceTexture.class),
                        map.getOutputSizes(ImageFormat.YUV_420_888));
            }

            final boolean showZoom = activeArraySize != null && maxDigitalZoom >= 2.0f;
            uiHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (torchButton != null) {
                        torchButton.setVisibility(hasFlashUnit ? VISIBLE : INVISIBLE);
                    }
                    if (zoomPill != null) {
                        zoomPill.setVisibility(showZoom ? VISIBLE : GONE);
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

            manager.openCamera(cameraId, stateCallback, cameraHandler);
        } catch (Throwable t) {
            isOpeningCamera.set(false);
            Log.e(TAG, "Inline openCamera failed", t);
            showError("Camera error: " + safeMsg(t));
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
        // Center-crop portrait camera feed nicely inside the keyboard rectangle without distortion.
        float displayedW = (sensorOrientation == 90 || sensorOrientation == 270)
                ? previewSize.getHeight()
                : previewSize.getWidth();
        float displayedH = (sensorOrientation == 90 || sensorOrientation == 270)
                ? previewSize.getWidth()
                : previewSize.getHeight();
        float previewAspect = displayedW / displayedH;
        float viewAspect = (float) viewWidth / (float) viewHeight;
        float scaleX = 1f;
        float scaleY = 1f;
        if (previewAspect > viewAspect) {
            scaleX = previewAspect / viewAspect;
        } else {
            scaleY = viewAspect / previewAspect;
        }
        Matrix matrix = new Matrix();
        matrix.setScale(scaleX, scaleY, viewWidth * 0.5f, viewHeight * 0.5f);
        textureView.setTransform(matrix);
    }

    private final CameraDevice.StateCallback stateCallback = new CameraDevice.StateCallback() {
        @Override
        public void onOpened(CameraDevice camera) {
            if (closed.get()) {
                camera.close();
                return;
            }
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
            showError("Camera disconnected");
        }

        @Override
        public void onError(CameraDevice camera, int error) {
            isOpeningCamera.set(false);
            camera.close();
            if (cameraDevice == camera) {
                cameraDevice = null;
            }
            Log.e(TAG, "Inline CameraDevice.onError: " + error);
            showError("Camera error (" + error + ")");
        }
    };

    private void createPreviewSession() {
        if (closed.get() || cameraDevice == null || imageReader == null
                || textureView == null || !textureView.isAvailable()) {
            return;
        }
        try {
            SurfaceTexture texture = textureView.getSurfaceTexture();
            if (texture == null) {
                showError("Preview unavailable");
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
                            if (closed.get() || cameraDevice == null) {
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
                                Log.e(TAG, "Inline preview failed", t);
                                showError("Preview failed");
                            }
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession session) {
                            showError("Camera config failed");
                        }
                    },
                    cameraHandler);
        } catch (Throwable t) {
            Log.e(TAG, "Inline createPreviewSession failed", t);
            showError("Session error");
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
                    previewRequestBuilder.build(), null, cameraHandler);
        } catch (Throwable ignored) {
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
                    previewRequestBuilder.build(), null, cameraHandler);
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.OVAL);
            bg.setColor(torchEnabled ? 0xFFA8C7FA : 0x66000000);
            torchButton.setBackground(bg);
            torchButton.setTextColor(torchEnabled ? Color.BLACK : Color.WHITE);
        } catch (Throwable ignored) {
        }
    }

    private void triggerFocusMetering(final MotionEvent event) {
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
                    if (closed.get() || captureSession == null || previewRequestBuilder == null) {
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
                                    if (closed.get() || hasResult.get()
                                            || captureSession == null || previewRequestBuilder == null) {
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
                        if (image == null || closed.get() || hasResult.get() || decodeHandler == null) {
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
                        int needed = width * height;
                        if (captureBuffer == null || captureBuffer.length < needed) {
                            captureBuffer = new byte[needed];
                        }
                        boolean copied = GboardQrScannerRuntime.extractYPlane(
                                yPlane.getBuffer(),
                                width,
                                height,
                                yPlane.getRowStride(),
                                yPlane.getPixelStride(),
                                captureBuffer);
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
                                    Log.w(TAG, "Inline decode error", t);
                                } finally {
                                    isDecodingFrame.set(false);
                                }
                            }
                        });
                    } catch (Throwable t) {
                        isDecodingFrame.set(false);
                    } finally {
                        if (image != null) {
                            image.close();
                        }
                    }
                }
            };

    private void decodeFrame(byte[] yData, int width, int height) {
        if (closed.get() || hasResult.get()) {
            return;
        }
        final int idx = frameCounter++;
        final boolean canRotate = (sensorOrientation == 90 || sensorOrientation == 270);
        boolean rotatedReady = false;

        // 1. Ultra-fast 2D QR / DataMatrix / Aztec on center square crop (1st read = instant!).
        ScanHit hit = tryDecode2DCrop(qrFastReader, yData, width, height, false, false);

        // 2. Fast 1D Barcode horizontal strip on 90°-rotated portrait frame.
        if (hit == null && canRotate) {
            int needed = width * height;
            if (rotatedBuffer == null || rotatedBuffer.length < needed) {
                rotatedBuffer = new byte[needed];
            }
            GboardQrScannerRuntime.rotate90CW(yData, width, height, rotatedBuffer);
            rotatedReady = true;
            hit = tryDecode1DStrip(barcodeFastReader, rotatedBuffer, height, width, 0.94f, 0.56f, false);
        }

        // 3. Fast 1D Barcode horizontal strip on raw landscape frame.
        if (hit == null) {
            hit = tryDecode1DStrip(barcodeFastReader, yData, width, height, 0.94f, 0.56f, false);
        }

        // 4. Fast 2D GlobalHistogram (screen glare / low contrast).
        if (hit == null) {
            hit = tryDecode2DCrop(qrFastReader, yData, width, height, true, false);
        }

        // Alternating fallback pass so FPS stays high while catching tough/inverted codes.
        if (hit == null) {
            int slot = idx % 3;
            if (slot == 0) {
                hit = tryDecode2DFull(qrHardReader, yData, width, height, false);
            } else if (slot == 1) {
                hit = tryDecode2DCrop(qrFastReader, yData, width, height, false, true);
                if (hit == null) {
                    hit = tryDecode2DCrop(qrFastReader, yData, width, height, true, true);
                }
            } else {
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

        if (!hit.is2D && !barcodeConfirmation.accept(hit.text, SystemClock.elapsedRealtime())) {
            setStatusText("Hold steady — barcode...");
            return;
        }

        if (hasResult.compareAndSet(false, true)) {
            stopAutofocusPulse();
            final String finalText = hit.text.trim();
            final String label = hit.is2D ? "QR Scanned: " : "Barcode Scanned: ";
            final String preview = finalText.length() > 32
                    ? finalText.substring(0, 32) + "..."
                    : finalText;
            uiHandler.post(new Runnable() {
                @Override
                public void run() {
                    triggerHaptic();
                    Context ctx = getContext();
                    InputMethodService ims = imsRef.get();
                    boolean committed = GboardQrScannerRuntime.commitScanDirectly(ims, ctx, finalText);
                    if (committed) {
                        Toast.makeText(ctx, label + preview, Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(ctx, "Copied: " + preview, Toast.LENGTH_SHORT).show();
                    }
                    closeAndRemove();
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
        return decodeWithReader(
                reader,
                new BinaryBitmap(useGlobal ? new GlobalHistogramBinarizer(source) : new HybridBinarizer(source)),
                true);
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
            return new ScanHit(text, is2D);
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

    private TextView createCompactCircleButton(Context ctx, String text, String desc) {
        TextView btn = new TextView(ctx);
        btn.setText(text);
        btn.setTextColor(Color.WHITE);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        btn.setGravity(Gravity.CENTER);
        btn.setContentDescription(desc);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0x66000000);
        btn.setBackground(bg);
        return btn;
    }

    private void updateZoomPill() {
        if (zoomPill == null) {
            return;
        }
        zoomPill.setText(zoom2xEnabled ? "2x" : "1x");
        zoomPill.setTextColor(zoom2xEnabled ? Color.BLACK : Color.WHITE);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(14));
        bg.setColor(zoom2xEnabled ? 0xFFA8C7FA : 0x55000000);
        if (!zoom2xEnabled) {
            bg.setStroke(dp(1), 0x88FFFFFF);
        }
        zoomPill.setBackground(bg);
    }

    private void updateAutoEnterPill() {
        if (autoEnterPill == null) {
            return;
        }
        boolean autoEnter = GboardQrScannerSettings.isAutoEnterEnabled(getContext());
        autoEnterPill.setText(autoEnter ? "\u21B5 ON" : "\u21B5 OFF");
        autoEnterPill.setTextColor(autoEnter ? Color.BLACK : Color.WHITE);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(14));
        bg.setColor(autoEnter ? 0xFFA8C7FA : 0x55000000);
        if (!autoEnter) {
            bg.setStroke(dp(1), 0x88FFFFFF);
        }
        autoEnterPill.setBackground(bg);
    }

    private void setStatusText(final String text) {
        uiHandler.post(new Runnable() {
            @Override
            public void run() {
                if (statusLabel != null) {
                    statusLabel.setText(text);
                }
            }
        });
    }

    private void showError(final String message) {
        uiHandler.post(new Runnable() {
            @Override
            public void run() {
                if (statusLabel != null) {
                    statusLabel.setText(message);
                }
                if (retryButton != null) {
                    retryButton.setVisibility(VISIBLE);
                }
            }
        });
    }

    private void hideRetryButton() {
        uiHandler.post(new Runnable() {
            @Override
            public void run() {
                if (retryButton != null) {
                    retryButton.setVisibility(GONE);
                }
            }
        });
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
            cameraThread = new HandlerThread("GboardProQrInlineCam");
            cameraThread.start();
            cameraHandler = new Handler(cameraThread.getLooper());
        }
        if (decodeThread == null) {
            decodeThread = new HandlerThread("GboardProQrInlineDec");
            decodeThread.start();
            decodeHandler = new Handler(decodeThread.getLooper());
        }
    }

    private void stopBackgroundThreads() {
        if (decodeThread != null) {
            decodeThread.quitSafely();
            try {
                decodeThread.join(350);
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
                cameraThread.join(350);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                cameraThread = null;
                cameraHandler = null;
            }
        }
    }

    @SuppressLint("MissingPermission")
    private void triggerHaptic() {
        try {
            Vibrator v = (Vibrator) getContext().getSystemService(Context.VIBRATOR_SERVICE);
            if (v != null && v.hasVibrator()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v.vibrate(VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE));
                } else {
                    v.vibrate(40);
                }
            }
        } catch (Throwable ignored) {
        }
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

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
    }

    private final class InlineViewfinderOverlay extends View {
        private final Paint maskPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint clearPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint cornerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF box = new RectF();
        private final Path cornerPath = new Path();

        InlineViewfinderOverlay(Context context) {
            super(context);
            setLayerType(LAYER_TYPE_SOFTWARE, null);
            maskPaint.setColor(0x66000000);
            clearPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.CLEAR));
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
            float topOffset = dp(46);
            float availH = Math.max(dp(80), h - topOffset - dp(16));
            float boxW = Math.min(w * 0.78f, availH * 1.45f);
            float boxH = Math.min(availH * 0.76f, boxW * 0.68f);
            float left = (w - boxW) * 0.5f;
            float top = topOffset + (availH - boxH) * 0.5f;
            float right = left + boxW;
            float bottom = top + boxH;
            float radius = dp(14);
            float len = dp(22);

            canvas.drawRect(0, topOffset, w, h, maskPaint);
            box.set(left, top, right, bottom);
            canvas.drawRoundRect(box, radius, radius, clearPaint);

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
