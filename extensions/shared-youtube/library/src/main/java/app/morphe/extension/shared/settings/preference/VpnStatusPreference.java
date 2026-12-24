/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.shared.settings.preference;

import static app.morphe.extension.shared.StringRef.str;

import android.content.Context;
import android.preference.Preference;
import android.util.AttributeSet;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.patches.BuiltInVpnPatch;
import app.morphe.extension.shared.ui.CustomDialog;

/**
 * Checks the built-in VPN: whether the tunnel is up, when the server last answered,
 * and which public address the internet sees through it.
 */
@SuppressWarnings({"unused", "deprecation"})
public class VpnStatusPreference extends Preference {

    private static final AtomicBoolean checking = new AtomicBoolean();

    public VpnStatusPreference(Context context, AttributeSet attrs, int defStyleAttr, int defStyleRes) {
        super(context, attrs, defStyleAttr, defStyleRes);
        initialize();
    }

    public VpnStatusPreference(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        initialize();
    }

    public VpnStatusPreference(Context context, AttributeSet attrs) {
        super(context, attrs);
        initialize();
    }

    public VpnStatusPreference(Context context) {
        super(context);
        initialize();
    }

    private void initialize() {
        setOnPreferenceClickListener(preference -> {
            runCheck();
            return true;
        });
    }

    private void runCheck() {
        if (!checking.compareAndSet(false, true)) return;
        Context context = getContext();
        Utils.showToastShort(str("morphe_vpn_status_checking"));
        Utils.runOnBackgroundThread(() -> {
            try {
                BuiltInVpnPatch.Status status = BuiltInVpnPatch.checkStatus(true);
                String message = describe(status);
                Utils.runOnMainThread(() -> {
                    try {
                        new CustomDialog.Builder(context)
                                .setTitle(str(status.isConnected()
                                        ? "morphe_vpn_status_title_connected"
                                        : "morphe_vpn_status_title_not_connected"))
                                .setMessage(message)
                                .setMessageSelectable()
                                .setOkButton()
                                .show();
                    } catch (Exception ex) {
                        Logger.printException(() -> "VPN status dialog failure", ex);
                    }
                });
            } catch (Exception ex) {
                Logger.printException(() -> "VPN status check failure", ex);
            } finally {
                checking.set(false);
            }
        });
    }

    private static String describe(BuiltInVpnPatch.Status status) {
        if (!status.enabled) {
            return str("morphe_vpn_status_disabled");
        }
        StringBuilder text = new StringBuilder();
        if (status.startError != null) {
            line(text, status.stopped ? "morphe_vpn_status_reason" : "morphe_vpn_status_start_failed",
                    status.startError);
            describeRecovery(text, status);
            return text.toString();
        }
        if (status.helperNotAnswering) {
            line(text, "morphe_vpn_status_reason", str("morphe_vpn_status_error_not_answering"));
            describeRecovery(text, status);
            return text.toString();
        }

        long age = status.secondsSinceHandshake();
        line(text, "morphe_vpn_status_handshake", age < 0
                ? str("morphe_vpn_status_handshake_never")
                : formatAge(age));
        if (!status.isHandshakeFresh()) {
            String reason = status.phoneOffline
                    ? str("morphe_vpn_status_error_offline")
                    : status.transportError != null
                    ? str("morphe_vpn_status_error_transport", status.transportError)
                    : age < 0
                    ? str("morphe_vpn_status_error_no_handshake")
                    : str("morphe_vpn_status_error_stale");
            line(text, "morphe_vpn_status_reason", reason);
            if (status.recovering) {
                line(text, "morphe_vpn_status_retrying");
            }
        } else if (status.dnsFailureReason() != null) {
            line(text, "morphe_vpn_status_reason", status.phoneOffline
                    ? str("morphe_vpn_status_error_offline")
                    : status.dnsFailureReason());
        }

        line(text, "morphe_vpn_status_protocol", status.transport.name());
        if (status.endpoint != null) {
            line(text, "morphe_vpn_status_server", status.endpoint);
        }
        line(text, "morphe_vpn_status_traffic", formatBytes(status.rxBytes), formatBytes(status.txBytes));
        line(text, "morphe_vpn_status_dns", describeDns(status));

        if (status.publicIp != null) {
            StringBuilder where = new StringBuilder(status.publicIp);
            StringBuilder details = new StringBuilder();
            append(details, status.publicIpCity);
            append(details, status.publicIpCountry);
            append(details, status.publicIpOrg);
            if (details.length() > 0) where.append(" (").append(details).append(')');
            line(text, "morphe_vpn_status_public_ip", where.toString());
        } else if (status.publicIpError != null) {
            line(text, "morphe_vpn_status_public_ip",
                    str("morphe_vpn_status_public_ip_failed", status.publicIpError));
        } else {
            line(text, "morphe_vpn_status_public_ip", str("morphe_vpn_status_public_ip_no_answer"));
        }
        // Remove the last line break.
        if (text.length() > 0) text.setLength(text.length() - 1);
        return text.toString();
    }

    /** For a tunnel with nothing more to tell: whether it comes back by itself. */
    private static void describeRecovery(StringBuilder text, BuiltInVpnPatch.Status status) {
        if (status.phoneOffline) {
            line(text, "morphe_vpn_status_error_offline");
        }
        if (status.recovering) {
            line(text, "morphe_vpn_status_retrying");
        }
    }

    private static String describeDns(BuiltInVpnPatch.Status status) {
        if (!status.dnsChecked) {
            return str("morphe_vpn_status_dns_not_checked");
        }
        String protocol = status.dnsProtocol == null
                ? ""
                : status.dnsProtocol.toUpperCase(Locale.ENGLISH);
        if (!status.dnsOk) {
            String detail = status.dnsPrimaryError != null ? status.dnsPrimaryError : "";
            return str("morphe_vpn_status_dns_failed", String.valueOf(status.dnsPrimary), detail);
        }
        if (status.dnsFallback) {
            return str("morphe_vpn_status_dns_backup", status.dnsServer, protocol,
                    String.valueOf(status.dnsPrimary));
        }
        return str("morphe_vpn_status_dns_ok", status.dnsServer, protocol);
    }

    private static void line(StringBuilder text, String key, Object... args) {
        text.append(str(key, args)).append('\n');
    }

    private static void append(StringBuilder text, String value) {
        if (value == null) return;
        if (text.length() > 0) text.append(", ");
        text.append(value);
    }

    private static String formatAge(long seconds) {
        if (seconds < 60) return str("morphe_vpn_status_seconds_ago", seconds);
        return str("morphe_vpn_status_minutes_ago", seconds / 60);
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024));
        return String.format(Locale.ROOT, "%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }
}
