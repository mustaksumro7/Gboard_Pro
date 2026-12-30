/**
 * Gboard Pro - Gboard Enhancement Mod
 *
 * QR Code Scanner Extension
 * Licensed under the GNU General Public License v3.0 (GPLv3)
 */
package com.smartworldarafath.gboardpro.extension.qrscanner;

import android.content.Context;

import com.smartworldarafath.gboardpro.extension.settings.GboardPatchesSettingsContract;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Settings screen inside Gboard Pro Settings &gt; Pro &gt; QR Code Scanner.
 */
public final class GboardQrScannerSettingsFeature implements GboardPatchesSettingsContract.Feature {

    private final Context context;

    public GboardQrScannerSettingsFeature(Context context) {
        this.context = context;
    }

    @Override
    public String getEntryTitle() {
        return "QR Code Scanner";
    }

    @Override
    public String getEntrySummary() {
        return "Scan QR codes directly from keyboard with auto-fill & Enter";
    }

    @Override
    public boolean isAvailable(Context context) {
        return true;
    }

    @Override
    public GboardPatchesSettingsContract.Screen buildScreen(
            GboardPatchesSettingsContract.FeatureHost host) {
        final Context ctx = host != null && host.getContext() != null ? host.getContext() : context;

        boolean enabled = GboardQrScannerSettings.isEnabled(ctx);
        boolean autoEnter = GboardQrScannerSettings.isAutoEnterEnabled(ctx);
        boolean copyToo = GboardQrScannerSettings.isCopyToClipboardEnabled(ctx);

        List<GboardPatchesSettingsContract.Row> rows = new ArrayList<>();

        rows.add(new GboardPatchesSettingsContract.ToggleRow(
                "Show QR Scanner in Keyboard",
                "Adds a QR Scan button inside the keyboard toolbar and features menu",
                true,
                enabled,
                value -> {
                    GboardQrScannerSettings.writeEnabled(ctx, value);
                    GboardQrScannerAccessPointRuntime.syncAccessPoint(ctx);
                    if (host != null) {
                        host.submit(h -> h.refresh());
                    }
                }));

        rows.add(new GboardPatchesSettingsContract.ToggleRow(
                "Auto-Enter after Scan",
                "Automatically sends Enter / Search / Go action after filling scanned text",
                true,
                autoEnter,
                value -> {
                    GboardQrScannerSettings.writeAutoEnterEnabled(ctx, value);
                    if (host != null) {
                        host.submit(h -> h.refresh());
                    }
                }));

        rows.add(new GboardPatchesSettingsContract.ToggleRow(
                "Also Copy to Clipboard",
                "Save scanned QR values to clipboard history in addition to typing them",
                true,
                copyToo,
                value -> {
                    GboardQrScannerSettings.writeCopyToClipboardEnabled(ctx, value);
                    if (host != null) {
                        host.submit(h -> h.refresh());
                    }
                }));

        rows.add(new GboardPatchesSettingsContract.ActionRow(
                "Test QR Scanner",
                "Open the camera viewfinder to test QR scanning and camera permission",
                true,
                () -> GboardQrScannerRuntime.launchScanner(ctx)));

        List<GboardPatchesSettingsContract.Section> sections = Collections.singletonList(
                new GboardPatchesSettingsContract.Section("KEYBOARD QR SCANNER", rows));

        List<GboardPatchesSettingsContract.StatusBlock> statusBlocks = Collections.singletonList(
                new GboardPatchesSettingsContract.StatusBlock(
                        "How to use",
                        "Tap the QR Scan button in Gboard Pro's toolbar or features menu, point the camera at a QR code or barcode, and the scanned text will be filled directly into the active box and submitted automatically.",
                        GboardPatchesSettingsContract.StatusTone.INFO));

        return new GboardPatchesSettingsContract.Screen(
                "QR Code Scanner",
                "Gboard Pro",
                "QR Code Scanner",
                "Direct camera scan with auto-fill & Enter",
                statusBlocks,
                sections,
                GboardPatchesSettingsContract.RefreshPolicy.none(),
                GboardPatchesSettingsContract.PanelStyle.FLAT,
                null,
                false);
    }
}
