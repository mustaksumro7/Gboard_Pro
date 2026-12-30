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
import com.google.zxing.MultiFormatReader;
import com.google.zxing.NotFoundException;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lightweight, fully offline Camera2 + ZXing QR/barcode scanner activity launched directly
 * from Gboard Pro's keyboard toolbar or features menu.
 */
public class GboardQrScannerActivity extends Activity {

    private static final String TAG = "GboardProQR";
    private static final int REQUEST_CAMERA_PERMISSION = 4109;
    private static final int TARGET_PREVIEW_WIDTH = 1280;
    private static final int TARGET_PREVIEW_HEIGHT = 720;

    private static final List<BarcodeFormat> SUPPORTED_FORMATS = Arrays.asList(
            BarcodeFormat.QR_CODE,
            BarcodeFormat.AZTEC,
            BarcodeFormat.DATA_MATRIX,
            BarcodeFormat.PDF_417,
            BarcodeFormat.CODE_128,
            BarcodeFormat.CODE_39,
            BarcodeFormat.EAN_13,
            BarcodeFormat.EAN_8,
            BarcodeFormat.UPC_A,
            BarcodeFormat.UPC_E
    );

    private TextureView textureView;
    private TextView torchButton;
    private TextView autoEnterPill;
    private TextView statusLabel;

    private HandlerThread backgroundThread;
    private Handler backgroundHandler;
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private CaptureRequest.Builder previewRequestBuilder;
    private ImageReader imageReader;
    private Size previewSize = new Size(TARGET_PREVIEW_WIDTH, TARGET_PREVIEW_HEIGHT);
    private String selectedCameraId;
    private boolean hasFlashUnit;
    private boolean torchEnabled;
    private int sensorOrientation = 90;

    private final AtomicBoolean hasResult = new AtomicBoolean(false);
    private final AtomicBoolean isDecodingFrame = new AtomicBoolean(false);
    private MultiFormatReader qrReader;
    private byte[] reusableYBuffer;
    private byte[] reusableRotatedBuffer;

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
        startBackgroundThread();
        if (!hasCameraPermission()) {
            requestCameraPermission();
            return;
        }
        if (textureView.isAvailable()) {
            openCamera(textureView.getWidth(), textureView.getHeight());
        } else {
            textureView.setSurfaceTextureListener(surfaceTextureListener);
        }
    }

    @Override
    protected void onPause() {
        closeCamera();
        stopBackgroundThread();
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
            if (textureView != null && textureView.isAvailable()) {
                openCamera(textureView.getWidth(), textureView.getHeight());
            } else if (textureView != null) {
                textureView.setSurfaceTextureListener(surfaceTextureListener);
            }
        } else {
            if (statusLabel != null) {
                statusLabel.setText("Camera permission is required to scan QR codes");
            }
            Toast.makeText(
                    this,
                    "Allow Camera permission in App Settings to scan QR codes",
                    Toast.LENGTH_LONG).show();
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
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        topBar.addView(title, titleParams);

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

        // Bottom status + Auto-Enter toggle pill
        LinearLayout bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.VERTICAL);
        bottomBar.setGravity(Gravity.CENTER_HORIZONTAL);
        bottomBar.setPadding(dp(24), dp(12), dp(24), dp(48));

        statusLabel = new TextView(this);
        statusLabel.setText("Point camera at a QR code");
        statusLabel.setTextColor(Color.WHITE);
        statusLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        statusLabel.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams statusParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        statusParams.bottomMargin = dp(14);
        bottomBar.addView(statusLabel, statusParams);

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
        if (!hasCameraPermission() || hasResult.get()) {
            return;
        }
        CameraManager manager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        if (manager == null) {
            return;
        }
        try {
            selectedCameraId = selectBackCamera(manager);
            if (selectedCameraId == null) {
                Toast.makeText(this, "No camera found", Toast.LENGTH_SHORT).show();
                finish();
                return;
            }
            CameraCharacteristics chars = manager.getCameraCharacteristics(selectedCameraId);
            Boolean flashAvailable = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
            hasFlashUnit = Boolean.TRUE.equals(flashAvailable);
            Integer orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = orientation != null ? orientation : 90;

            StreamConfigurationMap map =
                    chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map != null) {
                previewSize = chooseOptimalSize(map.getOutputSizes(SurfaceTexture.class));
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

            imageReader = ImageReader.newInstance(
                    previewSize.getWidth(),
                    previewSize.getHeight(),
                    ImageFormat.YUV_420_888,
                    2);
            imageReader.setOnImageAvailableListener(onImageAvailableListener, backgroundHandler);

            manager.openCamera(selectedCameraId, stateCallback, backgroundHandler);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to open camera", t);
            Toast.makeText(this, "Could not start camera", Toast.LENGTH_SHORT).show();
            finish();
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

    private Size chooseOptimalSize(Size[] choices) {
        if (choices == null || choices.length == 0) {
            return new Size(TARGET_PREVIEW_WIDTH, TARGET_PREVIEW_HEIGHT);
        }
        Size best = choices[0];
        int bestScore = Integer.MAX_VALUE;
        for (Size size : choices) {
            int w = size.getWidth();
            int h = size.getHeight();
            if (w < 640 || h < 480 || w > 1920 || h > 1080) {
                continue;
            }
            int score = Math.abs(w - TARGET_PREVIEW_WIDTH) + Math.abs(h - TARGET_PREVIEW_HEIGHT);
            if (score < bestScore) {
                bestScore = score;
                best = size;
            }
        }
        return best;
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
            cameraDevice = camera;
            createPreviewSession();
        }

        @Override
        public void onDisconnected(CameraDevice camera) {
            camera.close();
            cameraDevice = null;
        }

        @Override
        public void onError(CameraDevice camera, int error) {
            camera.close();
            cameraDevice = null;
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Toast.makeText(
                            GboardQrScannerActivity.this,
                            "Camera error (" + error + ")",
                            Toast.LENGTH_SHORT).show();
                    finish();
                }
            });
        }
    };

    private void createPreviewSession() {
        if (cameraDevice == null || textureView == null || !textureView.isAvailable()) {
            return;
        }
        try {
            SurfaceTexture texture = textureView.getSurfaceTexture();
            if (texture == null) {
                return;
            }
            texture.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
            Surface previewSurface = new Surface(texture);
            Surface readerSurface = imageReader.getSurface();

            previewRequestBuilder =
                    cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            previewRequestBuilder.addTarget(previewSurface);
            previewRequestBuilder.addTarget(readerSurface);
            previewRequestBuilder.set(
                    CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            previewRequestBuilder.set(
                    CaptureRequest.FLASH_MODE,
                    torchEnabled ? CameraMetadata.FLASH_MODE_TORCH : CameraMetadata.FLASH_MODE_OFF);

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
                                        backgroundHandler);
                            } catch (CameraAccessException e) {
                                Log.e(TAG, "Failed to start preview", e);
                            }
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession session) {
                            Log.e(TAG, "Camera session configuration failed");
                        }
                    },
                    backgroundHandler);
        } catch (Throwable t) {
            Log.e(TAG, "createPreviewSession failed", t);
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
                    backgroundHandler);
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

    private final ImageReader.OnImageAvailableListener onImageAvailableListener =
            new ImageReader.OnImageAvailableListener() {
                @Override
                public void onImageAvailable(ImageReader reader) {
                    Image image = null;
                    try {
                        image = reader.acquireLatestImage();
                        if (image == null || hasResult.get()) {
                            return;
                        }
                        if (!isDecodingFrame.compareAndSet(false, true)) {
                            return;
                        }
                        decodeImage(image);
                    } catch (Throwable t) {
                        Log.w(TAG, "Frame decode error", t);
                    } finally {
                        isDecodingFrame.set(false);
                        if (image != null) {
                            image.close();
                        }
                    }
                }
            };

    private void decodeImage(Image image) {
        int width = image.getWidth();
        int height = image.getHeight();
        Image.Plane[] planes = image.getPlanes();
        if (planes == null || planes.length == 0) {
            return;
        }
        Image.Plane yPlane = planes[0];
        ByteBuffer buffer = yPlane.getBuffer();
        int rowStride = yPlane.getRowStride();
        int pixelStride = yPlane.getPixelStride();

        int needed = width * height;
        if (reusableYBuffer == null || reusableYBuffer.length < needed) {
            reusableYBuffer = new byte[needed];
        }
        GboardQrScannerRuntime.extractYPlane(
                buffer, width, height, rowStride, pixelStride, reusableYBuffer);

        String decoded = tryDecode(reusableYBuffer, width, height);
        if (decoded == null && (sensorOrientation == 90 || sensorOrientation == 270)) {
            if (reusableRotatedBuffer == null || reusableRotatedBuffer.length < needed) {
                reusableRotatedBuffer = new byte[needed];
            }
            GboardQrScannerRuntime.rotate90CW(reusableYBuffer, width, height, reusableRotatedBuffer);
            decoded = tryDecode(reusableRotatedBuffer, height, width);
        }

        if (decoded != null && !decoded.isEmpty() && hasResult.compareAndSet(false, true)) {
            final String finalText = decoded;
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    triggerHaptic();
                    GboardQrScannerRuntime.onQrScanned(GboardQrScannerActivity.this, finalText);
                    finish();
                }
            });
        }
    }

    private String tryDecode(byte[] data, int width, int height) {
        try {
            PlanarYUVLuminanceSource source = new PlanarYUVLuminanceSource(
                    data, width, height, 0, 0, width, height, false);
            BinaryBitmap bitmap = new BinaryBitmap(new HybridBinarizer(source));
            Result result = qrReader.decodeWithState(bitmap);
            return result != null ? result.getText() : null;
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

    private void startBackgroundThread() {
        if (backgroundThread != null) {
            return;
        }
        backgroundThread = new HandlerThread("GboardProQrDecoder");
        backgroundThread.start();
        backgroundHandler = new Handler(backgroundThread.getLooper());
    }

    private void stopBackgroundThread() {
        if (backgroundThread == null) {
            return;
        }
        backgroundThread.quitSafely();
        try {
            backgroundThread.join(500);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } finally {
            backgroundThread = null;
            backgroundHandler = null;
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
