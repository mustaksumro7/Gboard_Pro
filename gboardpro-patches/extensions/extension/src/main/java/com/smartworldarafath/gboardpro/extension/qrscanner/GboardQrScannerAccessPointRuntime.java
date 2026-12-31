/**
 * Gboard Pro - Gboard Enhancement Mod
 *
 * QR Code Scanner Extension
 * Licensed under the GNU General Public License v3.0 (GPLv3)
 */
package com.smartworldarafath.gboardpro.extension.qrscanner;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;

/**
 * Publishes a dedicated QR Code Scanner button inside Gboard's keyboard toolbar and
 * features menu ({@code AccessPointsPanel}), matching the reflection contract used by
 * {@code GboardRamblerVerbatimAccessPointRuntime}.
 */
public final class GboardQrScannerAccessPointRuntime {

    private static final String TAG = "GboardProQR";
    static final String ACCESS_POINT_ID = "gboard_pro_qr_scanner";
    static final String LABEL_SHORT = "QR Scan";
    private static final int MENU_HOLDER_ID_1883 = 0x7f0b2a6b;
    private static final int MENU_HOLDER_ID_1841 = 0x7f0b2a4f;
    private static final int DEFAULT_MENU_HOLDER_ID_18610 = 0x7f0b2a2f;

    private static final String[][] ACCESS_POINT_TARGETS = new String[][]{
            {"mvd", "muy", "mvp"}, // Gboard 18.8.3
            {"pzl", "pzg", "pzw"}, // Gboard 18.6.10
            {"mmm", "mmh", "mmw"}, // Gboard 18.6.3
            {"mtr", "mtm", "mub"}, // Gboard 18.5.3
            {"mng", "mnb", "mnq"}, // Gboard 18.4.1
    };

    private static final String[] WIDGET_MODES_ENUM_TARGETS = new String[]{
            "mkn", // Gboard 18.4.1
            "pwu", // Gboard 18.6.x+
    };

    private static volatile Icon cachedIcon;
    private static volatile ResolvedClasses cachedClasses;
    private static volatile boolean resolutionAttempted;

    private static final class ResolvedClasses {
        final Class<?> defClass;
        final Class<?> builderClass;
        final Class<?> notifyClass;
        final Method builderFactory;
        final Method setId;
        final Method setExtra;
        final Method setOnClick;
        final Method build;
        final Method notifyUpdate;
        final Field builderIconField;
        final Field[] builderStringFields;

        ResolvedClasses(
                Class<?> defClass,
                Class<?> builderClass,
                Class<?> notifyClass,
                Method builderFactory,
                Method setId,
                Method setExtra,
                Method setOnClick,
                Method build,
                Method notifyUpdate,
                Field builderIconField,
                Field[] builderStringFields) {
            this.defClass = defClass;
            this.builderClass = builderClass;
            this.notifyClass = notifyClass;
            this.builderFactory = builderFactory;
            this.setId = setId;
            this.setExtra = setExtra;
            this.setOnClick = setOnClick;
            this.build = build;
            this.notifyUpdate = notifyUpdate;
            this.builderIconField = builderIconField;
            this.builderStringFields = builderStringFields;
        }
    }

    private GboardQrScannerAccessPointRuntime() {
    }

    public static void syncAccessPoint(Context context) {
        if (context == null) {
            return;
        }
        GboardQrScannerRuntime.captureInputMethodService(context);
        try {
            Context appContext = context.getApplicationContext();
            if (appContext == null) {
                appContext = context;
            }
            ResolvedClasses classes = resolveClasses(appContext.getClassLoader());
            if (classes == null) {
                Log.w(TAG, "resolveClasses returned null");
                return;
            }
            boolean enabled = GboardQrScannerSettings.isEnabled(appContext);
            Object accessPointDef = buildAccessPointDef(appContext, classes);
            if (accessPointDef == null) {
                Log.w(TAG, "buildAccessPointDef returned null");
                return;
            }
            int holderId = resolveMenuHolderId(appContext, classes.defClass);
            classes.notifyUpdate.invoke(
                    null,
                    accessPointDef,
                    Boolean.valueOf(enabled),
                    new int[]{0, holderId});
            Log.i(TAG, "QR access point synced: enabled=" + enabled
                    + ", holderIds=[0, 0x" + Integer.toHexString(holderId) + "]");
        } catch (Throwable t) {
            Log.e(TAG, "syncAccessPoint failed", t);
        }
    }

    private static Object buildAccessPointDef(
            final Context appContext,
            ResolvedClasses classes) throws Exception {
        Object builder = classes.builderFactory.invoke(null);
        classes.setId.invoke(builder, ACCESS_POINT_ID);
        for (Field stringField : classes.builderStringFields) {
            if (!ACCESS_POINT_ID.equals(stringField.get(builder))) {
                stringField.set(builder, LABEL_SHORT);
                break;
            }
        }
        if (classes.builderIconField != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            classes.builderIconField.set(builder, getOrCreateIcon());
        }
        classes.setExtra.invoke(builder, "highlighted", Boolean.FALSE);
        for (String enumName : WIDGET_MODES_ENUM_TARGETS) {
            try {
                Class<?> enumClass = Class.forName(enumName, false, appContext.getClassLoader());
                if (!enumClass.isEnum()) {
                    continue;
                }
                Object[] constants = enumClass.getEnumConstants();
                if (constants != null && constants.length > 0) {
                    classes.setExtra.invoke(
                            builder,
                            "widget_modes",
                            new HashSet<Object>(Arrays.asList(constants)));
                    break;
                }
            } catch (Throwable t) {
                Log.w(TAG, "widget_modes lookup skipped for " + enumName, t);
            }
        }
        classes.setOnClick.invoke(builder, new Runnable() {
            @Override
            public void run() {
                GboardQrScannerRuntime.launchScanner(appContext);
            }
        });
        return classes.build.invoke(builder);
    }

    private static int resolveMenuHolderId(Context context, Class<?> definitionClass) {
        if ("mng".equals(definitionClass.getName())) {
            return MENU_HOLDER_ID_1841;
        }
        if ("mvd".equals(definitionClass.getName())) {
            return MENU_HOLDER_ID_1883;
        }
        try {
            int resolved = context.getResources().getIdentifier(
                    "access_points_menu", "id", context.getPackageName());
            if (resolved != 0) {
                return resolved;
            }
        } catch (Throwable ignored) {
        }
        return DEFAULT_MENU_HOLDER_ID_18610;
    }

    private static ResolvedClasses resolveClasses(ClassLoader classLoader) {
        if (cachedClasses != null) {
            return cachedClasses;
        }
        if (resolutionAttempted || classLoader == null) {
            return null;
        }
        resolutionAttempted = true;
        for (String[] target : ACCESS_POINT_TARGETS) {
            try {
                Class<?> defClass = Class.forName(target[0], false, classLoader);
                Class<?> builderClass = Class.forName(target[1], false, classLoader);
                Class<?> notifyClass = Class.forName(target[2], false, classLoader);

                Method builderFactory = findNoArgStaticMethod(defClass, builderClass);
                Method build = findNoArgMethod(builderClass, defClass);
                Method setId = findMethod(builderClass, String.class);
                Method setExtra = findMethod(builderClass, String.class, Object.class);
                Method setOnClick = findMethod(builderClass, Runnable.class);
                Method notifyUpdate = findStaticNotifyMethod(notifyClass, defClass);

                if (builderFactory == null || build == null || setId == null
                        || setExtra == null || setOnClick == null || notifyUpdate == null) {
                    continue;
                }

                Field[] iconFields = findFieldsByType(builderClass, Icon.class);
                Field iconField = iconFields.length > 0 ? iconFields[0] : null;
                Field[] stringFields = findFieldsByType(builderClass, String.class);

                ResolvedClasses resolved = new ResolvedClasses(
                        defClass,
                        builderClass,
                        notifyClass,
                        builderFactory,
                        setId,
                        setExtra,
                        setOnClick,
                        build,
                        notifyUpdate,
                        iconField,
                        stringFields);
                cachedClasses = resolved;
                return resolved;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static Method findNoArgStaticMethod(Class<?> owner, Class<?> returnType) {
        for (Method m : owner.getDeclaredMethods()) {
            if (Modifier.isStatic(m.getModifiers())
                    && m.getParameterTypes().length == 0
                    && m.getReturnType() == returnType) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    private static Method findNoArgMethod(Class<?> owner, Class<?> returnType) {
        for (Method m : owner.getDeclaredMethods()) {
            if (!Modifier.isStatic(m.getModifiers())
                    && m.getParameterTypes().length == 0
                    && m.getReturnType() == returnType) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    private static Method findMethod(Class<?> owner, Class<?>... paramTypes) {
        for (Method m : owner.getDeclaredMethods()) {
            if (Modifier.isStatic(m.getModifiers()) || m.getReturnType() != void.class) {
                continue;
            }
            Class<?>[] params = m.getParameterTypes();
            if (params.length != paramTypes.length) {
                continue;
            }
            boolean match = true;
            for (int i = 0; i < params.length; i++) {
                if (params[i] != paramTypes[i]) {
                    match = false;
                    break;
                }
            }
            if (match) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    private static Method findStaticNotifyMethod(Class<?> notifyClass, Class<?> defClass) {
        for (Method m : notifyClass.getDeclaredMethods()) {
            if (!Modifier.isStatic(m.getModifiers()) || m.getReturnType() != void.class) {
                continue;
            }
            Class<?>[] params = m.getParameterTypes();
            if (params.length == 3
                    && params[0] == defClass
                    && params[1] == boolean.class
                    && params[2] == int[].class) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    private static Field[] findFieldsByType(Class<?> owner, Class<?> fieldType) {
        List<Field> matches = new ArrayList<>();
        for (Field f : owner.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers()) && f.getType() == fieldType) {
                f.setAccessible(true);
                matches.add(f);
            }
        }
        return matches.toArray(new Field[0]);
    }

    private static Icon getOrCreateIcon() {
        Icon existing = cachedIcon;
        if (existing != null) {
            return existing;
        }
        Bitmap bitmap = Bitmap.createBitmap(72, 72, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);

        Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        stroke.setColor(Color.WHITE);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(4.5f);

        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setColor(Color.WHITE);
        fill.setStyle(Paint.Style.FILL);

        // Top-left, top-right, bottom-left QR finder squares
        drawFinderBox(canvas, stroke, fill, 12f, 12f, 20f);
        drawFinderBox(canvas, stroke, fill, 40f, 12f, 20f);
        drawFinderBox(canvas, stroke, fill, 12f, 40f, 20f);

        // Bottom-right QR data modules
        canvas.drawRoundRect(new RectF(40f, 40f, 48f, 48f), 1.5f, 1.5f, fill);
        canvas.drawRoundRect(new RectF(52f, 40f, 60f, 48f), 1.5f, 1.5f, fill);
        canvas.drawRoundRect(new RectF(46f, 48f, 54f, 54f), 1.5f, 1.5f, fill);
        canvas.drawRoundRect(new RectF(40f, 54f, 48f, 60f), 1.5f, 1.5f, fill);
        canvas.drawRoundRect(new RectF(54f, 52f, 60f, 60f), 1.5f, 1.5f, fill);

        Icon created = Icon.createWithBitmap(bitmap);
        cachedIcon = created;
        return created;
    }

    private static void drawFinderBox(
            Canvas canvas,
            Paint stroke,
            Paint fill,
            float left,
            float top,
            float size) {
        canvas.drawRoundRect(new RectF(left, top, left + size, top + size), 3f, 3f, stroke);
        float inset = 6f;
        canvas.drawRoundRect(
                new RectF(left + inset, top + inset, left + size - inset, top + size - inset),
                1.5f,
                1.5f,
                fill);
    }

    static void resetForTesting() {
        cachedIcon = null;
        cachedClasses = null;
        resolutionAttempted = false;
    }
}
