/**
 * Gboard Pro - Gboard Enhancement Mod
 *
 * QR Code Scanner Extension
 * Licensed under the GNU General Public License v3.0 (GPLv3)
 */
package com.smartworldarafath.gboardpro.extension.qrscanner;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.os.Build;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Injects a native-styled "QR Scan" pill button directly into Gboard's features panel
 * ({@code AccessPointsPanelV2}, a {@link FrameLayout}) at the bottom-left opposite the
 * edit pencil icon, bypassing version-specific obfuscated access-point filtering.
 */
public final class GboardQrScannerAccessPointRuntime {

    private static final String TAG = "GboardProQR";
    static final String BUTTON_TAG = "gboard_pro_qr_panel_btn";
    private static final int ID_ACCESS_POINTS_PANEL_V2 = 0x7f0b0091;

    private static volatile Bitmap cachedIconDark;
    private static volatile Bitmap cachedIconLight;

    private GboardQrScannerAccessPointRuntime() {
    }

    /**
     * Kept for call-site compatibility when only a {@link Context} is available (e.g.
     * {@code onStartInputView}); actual button injection happens via {@link #ensurePanelButton(View)}.
     */
    public static void syncAccessPoint(Context context) {
        if (context == null) {
            return;
        }
        GboardQrScannerRuntime.captureInputMethodService(context);
    }

    /**
     * Finds {@code AccessPointsPanelV2} from any child/self view and inserts or updates the
     * bottom-left "QR Scan" pill button cleanly without overlapping existing controls.
     */
    public static void ensurePanelButton(final View panelView) {
        if (panelView == null) {
            return;
        }
        GboardQrScannerRuntime.captureInputMethodService(panelView.getContext());
        try {
            final FrameLayout panel = findPanelV2(panelView);
            if (panel == null) {
                return;
            }
            applyButtonToPanel(panel);
            panel.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        applyButtonToPanel(panel);
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "ensurePanelButton failed", t);
        }
    }

    private static void applyButtonToPanel(final FrameLayout panel) {
        final Context ctx = panel.getContext();
        if (ctx == null) {
            return;
        }
        boolean enabled = GboardQrScannerSettings.isEnabled(ctx);
        View existing = panel.findViewWithTag(BUTTON_TAG);
        if (!enabled) {
            if (existing != null) {
                existing.setVisibility(View.GONE);
            }
            return;
        }
        if (existing != null) {
            styleButton(existing, ctx);
            existing.setVisibility(View.VISIBLE);
            existing.bringToFront();
            return;
        }

        LinearLayout pill = new LinearLayout(ctx);
        pill.setTag(BUTTON_TAG);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setClickable(true);
        pill.setFocusable(true);
        pill.setContentDescription("Scan QR Code");
        pill.setPadding(dp(ctx, 14), dp(ctx, 8), dp(ctx, 14), dp(ctx, 8));

        ImageView icon = new ImageView(ctx);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(ctx, 18), dp(ctx, 18));
        iconLp.rightMargin = dp(ctx, 6);
        pill.addView(icon, iconLp);

        TextView label = new TextView(ctx);
        label.setText("QR Scan");
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        label.setSingleLine(true);
        pill.addView(label, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        styleButton(pill, ctx);

        pill.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                GboardQrScannerRuntime.captureInputMethodService(v.getContext());
                GboardQrScannerRuntime.launchScanner(v.getContext());
            }
        });

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(ctx, 36),
                Gravity.BOTTOM | Gravity.START);
        lp.leftMargin = dp(ctx, 16);
        lp.bottomMargin = dp(ctx, 10);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            pill.setElevation(dp(ctx, 2));
        }

        panel.addView(pill, lp);
        pill.bringToFront();
        Log.i(TAG, "Injected QR Scan pill button into AccessPointsPanelV2");
    }

    private static void styleButton(View buttonView, Context ctx) {
        if (!(buttonView instanceof LinearLayout)) {
            return;
        }
        LinearLayout pill = (LinearLayout) buttonView;
        boolean dark = isNightMode(ctx);
        int bgColor = dark ? 0xFF282D37 : 0xFFE3E8F1;
        int strokeColor = dark ? 0x55A8C7FA : 0x551A73E8;
        int fgColor = dark ? 0xFFE8EAED : 0xFF1F1F1F;
        int rippleColor = dark ? 0x33A8C7FA : 0x221A73E8;

        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(dp(ctx, 18));
        shape.setColor(bgColor);
        shape.setStroke(dp(ctx, 1), strokeColor);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            pill.setBackground(new RippleDrawable(
                    ColorStateList.valueOf(rippleColor), shape, null));
        } else {
            pill.setBackground(shape);
        }

        if (pill.getChildCount() >= 2) {
            View c0 = pill.getChildAt(0);
            View c1 = pill.getChildAt(1);
            if (c0 instanceof ImageView) {
                ((ImageView) c0).setImageBitmap(getOrCreateIcon(dark ? Color.WHITE : 0xFF1F1F1F, dark));
            }
            if (c1 instanceof TextView) {
                ((TextView) c1).setTextColor(fgColor);
            }
        }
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
        String name = view.getClass().getName();
        return name.endsWith("AccessPointsPanelV2");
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
