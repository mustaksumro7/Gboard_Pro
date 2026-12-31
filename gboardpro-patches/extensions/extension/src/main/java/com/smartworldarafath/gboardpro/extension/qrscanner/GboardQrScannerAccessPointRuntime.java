/**
 * Gboard Pro - Gboard Enhancement Mod
 *
 * QR Code Scanner Extension — One-Click Top Bar Button Injection
 * Licensed under the GNU General Public License v3.0 (GPLv3)
 */
package com.smartworldarafath.gboardpro.extension.qrscanner;

import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.inputmethodservice.InputMethodService;
import android.os.Build;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;

/**
 * Injects a native-styled 1-click QR/Barcode icon button directly into Gboard's TOP toolbar row
 * (next to {@code AccessPointsBar} in {@code res/mqk.xml}'s horizontal {@link LinearLayout}, or
 * inside the header {@link FrameLayout} fallback), and removes the redundant bottom-left pill
 * from {@code AccessPointsPanelV2}.
 */
public final class GboardQrScannerAccessPointRuntime {

    private static final String TAG = "GboardProQR";
    static final String BUTTON_TAG = "gboard_pro_qr_panel_btn";
    static final String TOP_BAR_BUTTON_TAG = "gboard_pro_qr_topbar_btn";
    private static final int ID_ACCESS_POINTS_PANEL_V2 = 0x7f0b0091;

    private static volatile Bitmap cachedIconDark;
    private static volatile Bitmap cachedIconLight;

    private GboardQrScannerAccessPointRuntime() {
    }

    public static void syncAccessPoint(Context context) {
        if (context == null) {
            return;
        }
        GboardQrScannerRuntime.captureInputMethodService(context);
    }

    /**
     * Scans the active IME window for {@code AccessPointsBar} and ensures the 1-click top-bar
     * QR/Barcode button is attached and styled cleanly.
     */
    public static void ensureTopBarButtonFromIms(final InputMethodService ims) {
        if (ims == null) {
            return;
        }
        try {
            Dialog dialog = ims.getWindow();
            if (dialog == null) {
                return;
            }
            Window window = dialog.getWindow();
            if (window == null) {
                return;
            }
            final View decor = window.getDecorView();
            if (decor == null) {
                return;
            }
            View bar = findAccessPointsBar(decor);
            if (bar != null) {
                ensureTopBarButton(bar);
            }
            decor.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        View b = findAccessPointsBar(decor);
                        if (b != null) {
                            ensureTopBarButton(b);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }, 120L);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Direct hook invoked from {@code AccessPointsBar.onFinishInflate()} and
     * {@code AccessPointsBar.onVisibilityChanged(View, int)}.
     */
    public static void ensureTopBarButton(final View barView) {
        if (barView == null) {
            return;
        }
        GboardQrScannerRuntime.captureInputMethodService(barView.getContext());
        try {
            applyTopBarButton(barView);
            barView.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        applyTopBarButton(barView);
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "ensureTopBarButton failed", t);
        }
    }

    /**
     * Hides the redundant bottom-left pill inside {@code AccessPointsPanelV2} now that the
     * 1-click button lives directly in the top bar (keeps fallback only if top bar not attached).
     */
    public static void ensurePanelButton(final View panelView) {
        if (panelView == null) {
            return;
        }
        GboardQrScannerRuntime.captureInputMethodService(panelView.getContext());
        try {
            View root = panelView.getRootView();
            if (root != null) {
                View bar = findAccessPointsBar(root);
                if (bar != null) {
                    ensureTopBarButton(bar);
                }
            }
            FrameLayout panel = findPanelV2(panelView);
            if (panel != null) {
                View oldPill = panel.findViewWithTag(BUTTON_TAG);
                if (oldPill != null) {
                    oldPill.setVisibility(View.GONE);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void applyTopBarButton(View barView) {
        Context ctx = barView.getContext();
        if (ctx == null) {
            return;
        }
        ViewParent p1 = barView.getParent();
        if (!(p1 instanceof ViewGroup)) {
            return;
        }
        ViewGroup managedFrame = (ViewGroup) p1;
        ViewParent p2 = managedFrame.getParent();

        // Preferred path (res/mqk.xml): insert as a sibling inside the horizontal LinearLayout
        // between [:::]/[X] and [Mic]. Android automatically gives the toolbar/candidates the
        // exact remaining width (weight=1) so ZERO icons or suggestions ever overlap!
        ViewGroup targetContainer;
        boolean insideHorizontalLinear = false;
        if (p2 instanceof LinearLayout && ((LinearLayout) p2).getOrientation() == LinearLayout.HORIZONTAL) {
            targetContainer = (LinearLayout) p2;
            insideHorizontalLinear = true;
        } else {
            targetContainer = managedFrame;
        }

        boolean enabled = GboardQrScannerSettings.isEnabled(ctx);
        View existing = targetContainer.findViewWithTag(TOP_BAR_BUTTON_TAG);
        if (!enabled) {
            if (existing != null) {
                existing.setVisibility(View.GONE);
            }
            return;
        }
        if (existing != null) {
            styleTopBarButton(existing, ctx);
            existing.setVisibility(View.VISIBLE);
            if (!insideHorizontalLinear) {
                existing.bringToFront();
            }
            return;
        }

        FrameLayout btn = new FrameLayout(ctx);
        btn.setTag(TOP_BAR_BUTTON_TAG);
        btn.setClickable(true);
        btn.setFocusable(false);
        btn.setFocusableInTouchMode(false);
        btn.setContentDescription("Scan QR or Barcode");

        ImageView icon = new ImageView(ctx);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        FrameLayout.LayoutParams iconLp = new FrameLayout.LayoutParams(
                dp(ctx, 21),
                dp(ctx, 21),
                Gravity.CENTER);
        btn.addView(icon, iconLp);

        styleTopBarButton(btn, ctx);

        btn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    GboardQrScannerRuntime.captureInputMethodService(v.getContext());
                    GboardQrScannerRuntime.launchScanner(v);
                } catch (Throwable t) {
                    Log.e(TAG, "Top bar QR click failed", t);
                }
            }
        });

        if (insideHorizontalLinear) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    dp(ctx, 40),
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    0f);
            lp.gravity = Gravity.CENTER_VERTICAL;
            // Index 0 puts the QR button right beside [:::]/[X] for instant 1-tap thumb access.
            targetContainer.addView(btn, 0, lp);
        } else {
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    dp(ctx, 36),
                    dp(ctx, 36),
                    Gravity.END | Gravity.CENTER_VERTICAL);
            lp.rightMargin = dp(ctx, 4);
            targetContainer.addView(btn, lp);
            btn.bringToFront();
        }
        Log.i(TAG, "Injected 1-click QR icon into top bar (linear=" + insideHorizontalLinear + ")");
    }

    private static void styleTopBarButton(View btnView, Context ctx) {
        if (!(btnView instanceof FrameLayout)) {
            return;
        }
        FrameLayout btn = (FrameLayout) btnView;
        boolean dark = isNightMode(ctx);
        int rippleColor = dark ? 0x33A8C7FA : 0x221A73E8;
        int iconColor = dark ? 0xFFE8EAED : 0xFF3C4043;

        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(Color.TRANSPARENT);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            btn.setBackground(new RippleDrawable(
                    ColorStateList.valueOf(rippleColor), circle, null));
        } else {
            btn.setBackground(circle);
        }

        if (btn.getChildCount() > 0 && btn.getChildAt(0) instanceof ImageView) {
            ((ImageView) btn.getChildAt(0)).setImageBitmap(getOrCreateIcon(iconColor, dark));
        }
    }

    private static View findAccessPointsBar(View root) {
        if (root == null) {
            return null;
        }
        String name = root.getClass().getName();
        if (name.endsWith(".AccessPointsBar")) {
            return root;
        }
        if (root instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) root;
            int count = vg.getChildCount();
            for (int i = 0; i < count; i++) {
                View found = findAccessPointsBar(vg.getChildAt(i));
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static FrameLayout findPanelV2(View view) {
        if (isPanelV2(view)) {
            return (FrameLayout) view;
        }
        ViewParent parent = view.getParent();
        int guard = 0;
        while (parent != null && guard < 12) {
            if (parent instanceof View && isPanelV2((View) parent)) {
                return (FrameLayout) parent;
            }
            parent = parent.getParent();
            guard++;
        }
        View root = view.getRootView();
        if (root != null) {
            View found = root.findViewById(ID_ACCESS_POINTS_PANEL_V2);
            if (found instanceof FrameLayout) {
                return (FrameLayout) found;
            }
        }
        return null;
    }

    private static boolean isPanelV2(View view) {
        if (!(view instanceof FrameLayout)) {
            return false;
        }
        if (view.getId() == ID_ACCESS_POINTS_PANEL_V2) {
            return true;
        }
        return view.getClass().getName().endsWith("AccessPointsPanelV2");
    }

    private static boolean isNightMode(Context ctx) {
        try {
            int mask = ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
            return mask == Configuration.UI_MODE_NIGHT_YES;
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static Bitmap getOrCreateIcon(int color, boolean dark) {
        Bitmap existing = dark ? cachedIconDark : cachedIconLight;
        if (existing != null) {
            return existing;
        }
        Bitmap bitmap = Bitmap.createBitmap(72, 72, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);

        Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        stroke.setColor(color);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(5f);

        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setColor(color);
        fill.setStyle(Paint.Style.FILL);

        drawFinderBox(canvas, stroke, fill, 10f, 10f, 22f);
        drawFinderBox(canvas, stroke, fill, 40f, 10f, 22f);
        drawFinderBox(canvas, stroke, fill, 10f, 40f, 22f);

        canvas.drawRoundRect(new RectF(40f, 40f, 49f, 49f), 1.5f, 1.5f, fill);
        canvas.drawRoundRect(new RectF(53f, 40f, 62f, 49f), 1.5f, 1.5f, fill);
        canvas.drawRoundRect(new RectF(46f, 49f, 55f, 55f), 1.5f, 1.5f, fill);
        canvas.drawRoundRect(new RectF(40f, 54f, 49f, 62f), 1.5f, 1.5f, fill);
        canvas.drawRoundRect(new RectF(53f, 53f, 62f, 62f), 1.5f, 1.5f, fill);

        if (dark) {
            cachedIconDark = bitmap;
        } else {
            cachedIconLight = bitmap;
        }
        return bitmap;
    }

    private static void drawFinderBox(
            Canvas canvas,
            Paint stroke,
            Paint fill,
            float left,
            float top,
            float size) {
        canvas.drawRoundRect(new RectF(left, top, left + size, top + size), 3f, 3f, stroke);
        float inset = 6.5f;
        canvas.drawRoundRect(
                new RectF(left + inset, top + inset, left + size - inset, top + size - inset),
                1.5f,
                1.5f,
                fill);
    }

    private static int dp(Context ctx, int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, ctx.getResources().getDisplayMetrics()));
    }

    static void resetForTesting() {
        cachedIconDark = null;
        cachedIconLight = null;
    }
}
