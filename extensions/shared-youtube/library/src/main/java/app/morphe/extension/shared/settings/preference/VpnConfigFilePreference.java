/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.shared.settings.preference;

import static app.morphe.extension.shared.StringRef.str;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.preference.Preference;
import android.util.AttributeSet;

import androidx.annotation.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.settings.SharedYouTubeSettings;
import app.morphe.extension.shared.utils.DocumentPicker;

/**
 * Picks a WireGuard configuration file, such as one downloaded from a Proton VPN account,
 * and saves its text as the configuration of the built-in VPN.
 */
@SuppressWarnings({"unused", "deprecation"})
public class VpnConfigFilePreference extends Preference {

    public static final int PICK_CONFIG_REQUEST_CODE = 0xC0A1;

    /**
     * A WireGuard configuration is a few hundred bytes. Larger files are not configurations.
     */
    private static final int MAX_CONFIG_BYTES = 64 * 1024;

    private static WeakReference<VpnConfigFilePreference> shownPreference = new WeakReference<>(null);

    public VpnConfigFilePreference(Context context, AttributeSet attrs, int defStyleAttr, int defStyleRes) {
        super(context, attrs, defStyleAttr, defStyleRes);
        initialize();
    }

    public VpnConfigFilePreference(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        initialize();
    }

    public VpnConfigFilePreference(Context context, AttributeSet attrs) {
        super(context, attrs);
        initialize();
    }

    public VpnConfigFilePreference(Context context) {
        super(context);
        initialize();
    }

    private void initialize() {
        shownPreference = new WeakReference<>(this);
        updateSummary(null);
        setOnPreferenceClickListener(preference -> {
            openPicker();
            return true;
        });
    }

    private void updateSummary(@Nullable String importedFileName) {
        if (importedFileName != null) {
            setSummary(str("morphe_vpn_config_file_summary_imported", importedFileName));
        } else if (SharedYouTubeSettings.VPN_CONFIG.get().trim().isEmpty()) {
            setSummary(str("morphe_vpn_config_file_summary"));
        } else {
            setSummary(str("morphe_vpn_config_file_summary_set"));
        }
    }

    static void openPicker() {
        AbstractPreferenceFragment fragment = AbstractPreferenceFragment.instance.get();
        if (fragment == null) {
            Logger.printException(() -> "No settings fragment to open the file picker");
            return;
        }

        // Document providers report .conf files with many MIME types, or none,
        // so any file can be picked and its text is checked after.
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        try {
            fragment.startActivityForResult(intent, PICK_CONFIG_REQUEST_CODE);
        } catch (ActivityNotFoundException ex) {
            Logger.printException(() -> "No file picker found", ex);
        }
    }

    /**
     * Called by the settings fragment with the result of the file picker.
     */
    public static void handleActivityResult(Context context, int resultCode, @Nullable Intent data) {
        try {
            if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
                return;
            }

            Uri uri = data.getData();
            String config = readConfig(context, uri);
            if (config == null || !isWireGuardConfig(config)) {
                Utils.showToastLong(str("morphe_vpn_config_file_invalid"));
                return;
            }

            // The settings screen shows the saved text in the configuration preference.
            SharedYouTubeSettings.VPN_CONFIG.save(config.trim());

            String fileName = DocumentPicker.getFileName(context, uri);
            if (fileName == null) fileName = "";
            Utils.showToastShort(str("morphe_vpn_config_file_imported"));

            VpnConfigFilePreference preference = shownPreference.get();
            if (preference != null) {
                preference.updateSummary(fileName);
            }

            // The tunnel reads the configuration when it starts.
            AbstractPreferenceFragment.setRestartNeeded();
        } catch (Exception ex) {
            Logger.printException(() -> "handleActivityResult failure", ex);
        }
    }

    @Nullable
    private static String readConfig(Context context, Uri uri) {
        try (InputStream in = context.getContentResolver().openInputStream(uri)) {
            if (in == null) return null;
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (bytes.size() + read > MAX_CONFIG_BYTES) {
                    Logger.printInfo(() -> "VPN configuration file is too large");
                    return null;
                }
                bytes.write(buffer, 0, read);
            }
            String text = new String(bytes.toByteArray(), StandardCharsets.UTF_8);
            // A byte order mark from some editors would hide the first section header.
            if (text.startsWith("﻿")) text = text.substring(1);
            return text;
        } catch (Exception ex) {
            Logger.printException(() -> "Could not read VPN configuration file", ex);
            return null;
        }
    }

    /**
     * Checks for the parts the tunnel needs, so a wrong file does not replace a working configuration.
     */
    static boolean isWireGuardConfig(String config) {
        String lower = config.toLowerCase(Locale.ENGLISH);
        return lower.contains("[interface]")
                && lower.contains("[peer]")
                && lower.contains("privatekey")
                && lower.contains("publickey")
                && lower.contains("endpoint");
    }
}
