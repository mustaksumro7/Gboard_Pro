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
import android.util.Log;
import android.util.Size;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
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

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lightweight, fully offline Camera2 + ZXing QR code scanner activity launched directly
 * from Gboard Pro's keyboard features menu or Advanced settings.
 *
 * <p>Uses strict {@link BarcodeFormat#QR_CODE} decoding with two-frame confirmation so stray
 * background textures can never auto-close the camera, and keeps the camera screen open with
 * an inline Retry button instead of closing on transient Camera2 errors.</p>
 */
public class GboardQrScannerActivity extends Activity {

    private static final String TAG = "GboardProQR";
    private static final int REQUEST_CAMERA_PERMISSION = 4109;
    private static final int TARGET_PREVIEW_WIDTH = 1280;
    private static final int TARGET_PREVIEW_HEIGHT = 720;

    // Strict QR_CODE only to eliminate 1D barcode false positives from walls/shadows/fabric.
    private static final List<BarcodeFormat> SUPPORTED_FORMATS =
            Collections.singletonList(BarcodeFormat.QR_CODE);

    private TextureView textureView;
    private TextView torchButton;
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
    private String selectedCameraId;
    private boolean hasFlashUnit;
    private boolean supportsContinuousAf;
    private boolean supportsAutoAf;
    private boolean torchEnabled;
    private int sensorOrientation = 90;
    private boolean permissionRequested;

    private final AtomicBoolean hasResult = new AtomicBoolean(false);
    private final AtomicBoolean isDecodingFrame = new AtomicBoolean(false);
    private final AtomicBoolean isOpeningCamera = new AtomicBoolean(false);
    private final GboardQrScannerRuntime.ScanConfirmation scanConfirmation =
            new GboardQrScannerRuntime.ScanConfirmation();
    private MultiFormatReader qrReader;
    private byte[] captureBuffer;
    private byte[] decodeBuffer;
    private byte[] rotatedBuffer;
    private int frameCounter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        try {
            getWindow().setFlags(
                    WindowManager.LayoutParams.FLAG_FULLSCREEN,
                    WindowManager.LayoutParams.FLAG_FULLSCREEN);
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } catch (Throwable ignored) {
        }

        qrReader = createReader();
        setContentView(buildContentView());
    }

    @Override
    protected void onResume() {
        super.onResume();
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
            showStatusError("Camera permission denied. Allow Camera in App Settings.", "Grant Permission");
        }
    }

    @Override
    public void finish() {
        super.finish();
        overridePendingTransition(0, 0);
    }

    private View buildContentView() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        textureView = new TextureView(this);
        root.addView(textureView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        ViewfinderOverlay overlay = new ViewfinderOverlay(this);
        root.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        // Top controls bar
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(16), dp(36), dp(16), dp(12));

        TextView closeBtn = createCircleButton("\u2715", "Close scanner");
        closeBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        topBar.addView(closeBtn, new LinearLayout.LayoutParams(dp(44), dp(44)));

        TextView title = new TextView(this);
        title.setText("Scan QR Code");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        title.setGravity(Gravity.CENTER);
        topBar.addView(title, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        torchButton = createCircleButton("\u26A1", "Toggle flash");
        torchButton.setVisibility(View.INVISIBLE);
        torchButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleTorch();
            }
        });
        topBar.addView(torchButton, new LinearLayout.LayoutParams(dp(44), dp(44)));

        root.addView(topBar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP));

        // Bottom status + Retry + Auto-Enter toggle pill
        LinearLayout bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.VERTICAL);
        bottomBar.setGravity(Gravity.CENTER_HORIZONTAL);
        bottomBar.setPadding(dp(24), dp(12), dp(24), dp(48));

        statusLabel = new TextView(this);
        statusLabel.setText("Starting camera...");
        statusLabel.setTextColor(Color.WHITE);
        statusLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        statusLabel.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams statusParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        statusParams.bottomMargin = dp(12);
        bottomBar.addView(statusLabel, statusParams);

        retryButton = new TextView(this);
        retryButton.setText("Retry Camera");
        retryButton.setTextColor(Color.BLACK);
        retryButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        retryButton.setPadding(dp(20), dp(10), dp(20), dp(10));
        GradientDrawable retryBg = new GradientDrawable();
        retryBg.setCornerRadius(dp(20));
        retryBg.setColor(Color.WHITE);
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
                setStatusText("Starting camera...");
                if (textureView != null && textureView.isAvailable()) {
                    openCamera(textureView.getWidth(), textureView.getHeight());
                } else if (textureView != null) {
                    textureView.setSurfaceTextureListener(surfaceTextureListener);
                }
            }
        });
        LinearLayout.LayoutParams retryParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        retryParams.bottomMargin = dp(12);
        bottomBar.addView(retryButton, retryParams);

        autoEnterPill = new TextView(this);
        autoEnterPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        autoEnterPill.setPadding(dp(18), dp(10), dp(18), dp(10));
        autoEnterPill.setGravity(Gravity.CENTER);
        autoEnterPill.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean next = !GboardQrScannerSettings.isAutoEnterEnabled(GboardQrScannerActivity.this);
                GboardQrScannerSettings.writeAutoEnterEnabled(GboardQrScannerActivity.this, next);
                updateAutoEnterPill();
            }
        });
        bottomBar.addView(autoEnterPill, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        root.addView(bottomBar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM));

        return root;
    }

    private TextView createCircleButton(String label, String contentDesc) {
        TextView btn = new TextView(this);
        btn.setText(label);
        btn.setTextColor(Color.WHITE);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        btn.setGravity(Gravity.CENTER);
        btn.setContentDescription(contentDesc);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0x66000000);
        btn.setBackground(bg);
        return btn;
    }

    private void updateAutoEnterPill() {
        if (autoEnterPill == null) {
            return;
        }
        boolean autoEnter = GboardQrScannerSettings.isAutoEnterEnabled(this);
        autoEnterPill.setText(autoEnter ? "Auto-Fill & Enter: ON" : "Auto-Fill Only (Enter OFF)");
        autoEnterPill.setTextColor(autoEnter ? Color.BLACK : Color.WHITE);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(20));
        bg.setColor(autoEnter ? 0xFFA8C7FA : 0x66000000);
        if (!autoEnter) {
            bg.setStroke(dp(1), 0x88FFFFFF);
        }
        autoEnterPill.setBackground(bg);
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

            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (torchButton != null) {
                        torchButton.setVisibility(hasFlashUnit ? View.VISIBLE : View.INVISIBLE);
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

    /**
     * Chooses a size supported by both {@link SurfaceTexture} preview and {@link ImageFormat#YUV_420_888}
     * analysis to avoid Camera2 session configuration failures on strict OEM HALs.
     */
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
            if (w < 640 || h < 480 || w > 1920 || h > 1080) {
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
            // Never auto-close the Activity on camera error; let the user see it and retry.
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
                                scanConfirmation.reset();
                                setStatusText("Point camera at a QR code");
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
            if (torchButton != null) {
                GradientDrawable bg = new GradientDrawable();
                bg.setShape(GradientDrawable.OVAL);
                bg.setColor(torchEnabled ? 0xFFA8C7FA : 0x66000000);
                torchButton.setBackground(bg);
                torchButton.setTextColor(torchEnabled ? Color.BLACK : Color.WHITE);
            }
        } catch (Throwable t) {
            Log.w(TAG, "toggleTorch failed", t);
        }
    }

    /**
     * Copies only the Y luminance plane on the camera thread and immediately releases the
     * {@link Image} so Camera2 buffers never stall, then dispatches ZXing decoding onto
     * {@link #decodeHandler}.
     */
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
                        GboardQrScannerRuntime.extractYPlane(
                                buffer, width, height, rowStride, pixelStride, captureBuffer);

                        // Swap buffer so camera thread never overwrites bytes while ZXing decodes.
                        final byte[] frameData;
                        if (decodeBuffer == null || decodeBuffer.length < needed) {
                            decodeBuffer = new byte[needed];
                        }
                        System.arraycopy(captureBuffer, 0, decodeBuffer, 0, needed);
                        frameData = decodeBuffer;
                        final int frameIndex = frameCounter++;

                        image.close();
                        image = null;

                        decodeHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    decodeFrame(frameData, width, height, frameIndex);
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

    private void decodeFrame(byte[] yData, int width, int height, int frameIndex) {
        if (hasResult.get()) {
            return;
        }
        boolean checkInverted = (frameIndex % 3) == 2;

        // First try upright/landscape frame, then rotated portrait frame (common on Android).
        String decoded = tryDecodeVariants(yData, width, height, checkInverted);
        if (decoded == null && (sensorOrientation == 90 || sensorOrientation == 270)) {
            int needed = width * height;
            if (rotatedBuffer == null || rotatedBuffer.length < needed) {
                rotatedBuffer = new byte[needed];
            }
            GboardQrScannerRuntime.rotate90CW(yData, width, height, rotatedBuffer);
            decoded = tryDecodeVariants(rotatedBuffer, height, width, checkInverted);
        }

        if (decoded == null) {
            return;
        }

        // Require 2 matching reads within 1.8s so noise can never auto-close the camera.
        if (!scanConfirmation.accept(decoded, SystemClock.elapsedRealtime())) {
            setStatusText("Hold steady — reading QR...");
            return;
        }

        if (hasResult.compareAndSet(false, true)) {
            final String finalText = decoded.trim();
            final String preview = finalText.length() > 36
                    ? finalText.substring(0, 36) + "..."
                    : finalText;
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    triggerHaptic();
                    Toast.makeText(
                            GboardQrScannerActivity.this,
                            "QR Scanned: " + preview,
                            Toast.LENGTH_SHORT).show();
                    GboardQrScannerRuntime.onQrScanned(GboardQrScannerActivity.this, finalText);
                    finish();
                }
            });
        }
    }

    private String tryDecodeVariants(byte[] data, int width, int height, boolean checkInverted) {
        PlanarYUVLuminanceSource source = new PlanarYUVLuminanceSource(
                data, width, height, 0, 0, width, height, false);
        String text = decodeWithReader(new BinaryBitmap(new HybridBinarizer(source)));
        if (text != null) {
            return text;
        }
        text = decodeWithReader(new BinaryBitmap(new GlobalHistogramBinarizer(source)));
        if (text != null) {
            return text;
        }
        if (checkInverted) {
            LuminanceSource inverted = source.invert();
            text = decodeWithReader(new BinaryBitmap(new HybridBinarizer(inverted)));
            if (text != null) {
                return text;
            }
        }
        return null;
    }

    private String decodeWithReader(BinaryBitmap bitmap) {
        try {
            Result result = qrReader.decodeWithState(bitmap);
            if (result != null && result.getBarcodeFormat() == BarcodeFormat.QR_CODE) {
                String text = result.getText();
                if (text != null && !text.trim().isEmpty()) {
                    return text;
                }
            }
            return null;
        } catch (NotFoundException ignored) {
            return null;
        } catch (Throwable ignored) {
            return null;
        } finally {
            qrReader.reset();
        }
    }

    private MultiFormatReader createReader() {
        MultiFormatReader reader = new MultiFormatReader();
        Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);
        hints.put(DecodeHintType.POSSIBLE_FORMATS, SUPPORTED_FORMATS);
        hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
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

    /**
     * Draws a dimmed mask outside the rounded square QR targeting box with Material-style corners.
     */
    private final class ViewfinderOverlay extends View {
        private final Paint maskPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint clearPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint cornerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF box = new RectF();
        private final Path cornerPath = new Path();

        ViewfinderOverlay(Context context) {
            super(context);
            setLayerType(LAYER_TYPE_SOFTWARE, null);
            maskPaint.setColor(0x88000000);
            clearPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.CLEAR));
            cornerPaint.setColor(0xFFA8C7FA);
            cornerPaint.setStyle(Paint.Style.STROKE);
            cornerPaint.setStrokeWidth(dp(4));
            cornerPaint.setStrokeCap(Paint.Cap.ROUND);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth();
            float h = getHeight();
            float size = Math.min(w, h) * 0.66f;
            float left = (w - size) * 0.5f;
            float top = (h - size) * 0.44f;
            float right = left + size;
            float bottom = top + size;
            float radius = dp(18);
            float len = dp(28);

            canvas.drawRect(0, 0, w, h, maskPaint);
            box.set(left, top, right, bottom);
            canvas.drawRoundRect(box, radius, radius, clearPaint);

            cornerPath.reset();
            // Top-left
            cornerPath.moveTo(left, top + len);
            cornerPath.lineTo(left, top + radius);
            cornerPath.quadTo(left, top, left + radius, top);
            cornerPath.lineTo(left + len, top);
            // Top-right
            cornerPath.moveTo(right - len, top);
            cornerPath.lineTo(right - radius, top);
            cornerPath.quadTo(right, top, right, top + radius);
            cornerPath.lineTo(right, top + len);
            // Bottom-right
            cornerPath.moveTo(right, bottom - len);
            cornerPath.lineTo(right, bottom - radius);
            cornerPath.quadTo(right, bottom, right - radius, bottom);
            cornerPath.lineTo(right - len, bottom);
            // Bottom-left
            cornerPath.moveTo(left + len, bottom);
            cornerPath.lineTo(left + radius, bottom);
            cornerPath.quadTo(left, bottom, left, bottom - radius);
            cornerPath.lineTo(left, bottom - len);
            canvas.drawPath(cornerPath, cornerPaint);
        }
    }
}
