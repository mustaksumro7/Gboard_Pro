/**
 * Gboard Pro - Gboard Enhancement Mod
 *
 * QR Code Scanner Extension
 * Licensed under the GNU General Public License v3.0 (GPLv3)
 */
package com.smartworldarafath.gboardpro.extension.qrscanner;

import android.content.Context;
import android.content.SharedPreferences;

import com.smartworldarafath.gboardpro.extension.settings.GboardPatchesSettings;

/**
 * Persists user preferences for the integrated QR Code Scanner inside Gboard Pro.
 */
public final class GboardQrScannerSettings {

    public static final String PREF_KEY_ENABLED = "pref_qr_scanner_enabled";
    public static final String PREF_KEY_AUTO_ENTER = "pref_qr_scanner_auto_enter";
    public static final String PREF_KEY_COPY_TO_CLIPBOARD = "pref_qr_scanner_copy_clipboard";

    public static final boolean DEFAULT_ENABLED = true;
    public static final boolean DEFAULT_AUTO_ENTER = true;
    public static final boolean DEFAULT_COPY_TO_CLIPBOARD = false;

    private static volatile SharedPreferences preferencesForTests;

    private GboardQrScannerSettings() {
    }

    static void setPreferencesForTests(SharedPreferences preferences) {
        preferencesForTests = preferences;
    }

    static void resetForTests() {
        preferencesForTests = null;
    }

    public static SharedPreferences preferences(Context context) {
        SharedPreferences override = preferencesForTests;
        if (override != null) {
            return override;
        }
        if (context == null) {
            return null;
        }
        try {
            return GboardPatchesSettings.preferences(context);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean isEnabled(Context context) {
        return readBoolean(preferences(context), PREF_KEY_ENABLED, DEFAULT_ENABLED);
    }

    public static boolean writeEnabled(Context context, boolean enabled) {
        return writeBoolean(preferences(context), PREF_KEY_ENABLED, enabled);
    }

    public static boolean isAutoEnterEnabled(Context context) {
        return readBoolean(preferences(context), PREF_KEY_AUTO_ENTER, DEFAULT_AUTO_ENTER);
    }

    public static boolean writeAutoEnterEnabled(Context context, boolean enabled) {
        return writeBoolean(preferences(context), PREF_KEY_AUTO_ENTER, enabled);
    }

    public static boolean isCopyToClipboardEnabled(Context context) {
        return readBoolean(
                preferences(context),
                PREF_KEY_COPY_TO_CLIPBOARD,
                DEFAULT_COPY_TO_CLIPBOARD);
    }

    public static boolean writeCopyToClipboardEnabled(Context context, boolean enabled) {
        return writeBoolean(preferences(context), PREF_KEY_COPY_TO_CLIPBOARD, enabled);
    }

    private static boolean readBoolean(
            SharedPreferences prefs,
            String key,
            boolean defaultValue) {
        if (prefs == null) {
            return defaultValue;
        }
        try {
            return prefs.getBoolean(key, defaultValue);
        } catch (Throwable ignored) {
            return defaultValue;
        }
    }

    private static boolean writeBoolean(
            SharedPreferences prefs,
            String key,
            boolean value) {
        if (prefs == null) {
            return false;
        }
        try {
            return prefs.edit().putBoolean(key, value).commit();
        } catch (Throwable ignored) {
            return false;
        }
    }
}
