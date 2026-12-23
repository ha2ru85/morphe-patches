/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.shared.patches;

import static app.morphe.extension.shared.settings.SharedYouTubeSettings.VPN_CONFIG;
import static app.morphe.extension.shared.settings.SharedYouTubeSettings.VPN_ENABLED;
import static app.morphe.extension.shared.settings.SharedYouTubeSettings.VPN_TRANSPORT;

import static app.morphe.extension.shared.StringRef.str;

import android.content.Context;

import androidx.annotation.Nullable;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;

/**
 * Runs a WireGuard tunnel inside the app, with no system VPN, and serves it to the
 * network proxy patch as an HTTP proxy on 127.0.0.1.
 * <p>
 * The tunnel is the helper program libprotonwg.so (Proton's wireguard-go with a user space
 * network stack), which the patch adds to the native libraries of the app. Only this app's
 * Cronet traffic goes through the tunnel; the rest of the device is not affected.
 * <p>
 * If the tunnel cannot start, the proxy points at a closed port, so the app's traffic fails
 * instead of leaking outside the tunnel.
 */
@SuppressWarnings("unused")
public final class BuiltInVpnPatch {

    public enum Transport {
        /** Plain WireGuard over UDP, the fastest. */
        UDP("udp", 0),
        /** WireGuard over TCP. */
        TCP("tcp", 0),
        /** Proton's Stealth: WireGuard over TLS, which looks like HTTPS. */
        STEALTH("tls", 443);

        final String helperName;
        final int defaultPort;

        Transport(String helperName, int defaultPort) {
            this.helperName = helperName;
            this.defaultPort = defaultPort;
        }
    }

    /** Where the network proxy patch connects. */
    public static final class Endpoint {
        public final String host;
        public final int port;
        public final String username;
        public final String password;

        Endpoint(String host, int port, String username, String password) {
            this.host = host;
            this.port = port;
            this.username = username;
            this.password = password;
        }
    }

    /** What the settings status check shows. */
    public static final class Status {
        public final boolean enabled;
        /** Why the tunnel did not start, or null if it started. */
        @Nullable
        public final String startError;
        public final Transport transport;
        /** The VPN server, as IP:port. */
        @Nullable
        public final String endpoint;
        /** Unix seconds of the last completed handshake with the server, or 0 if none yet. */
        public final long lastHandshake;
        public final long rxBytes;
        public final long txBytes;
        /** Last error of the connection to the server, or null. */
        @Nullable
        public final String transportError;
        /** Unix seconds of the transport error, or 0. */
        public final long transportErrorAt;
        /** True when the helper program did not answer. */
        public final boolean helperNotAnswering;
        @Nullable
        public final String publicIp;
        @Nullable
        public final String publicIpCountry;
        @Nullable
        public final String publicIpCity;
        @Nullable
        public final String publicIpOrg;
        @Nullable
        public final String publicIpError;
        /** True when the DNS check ran and the helper answered it. */
        public final boolean dnsChecked;
        /** True when some DNS server answered, through the tunnel. */
        public final boolean dnsOk;
        /** The server that answered, and whether it is a backup server. */
        @Nullable
        public final String dnsServer;
        @Nullable
        public final String dnsProtocol;
        public final boolean dnsFallback;
        /** The configuration's DNS server, and why it did not answer, if it did not. */
        @Nullable
        public final String dnsPrimary;
        @Nullable
        public final String dnsPrimaryError;
        /** Whether a connection to a fixed address, with no DNS, went through the tunnel. */
        public final boolean directOk;
        @Nullable
        public final String directError;

        Status(boolean enabled, @Nullable String startError, Transport transport,
               @Nullable JSONObject tunnel, @Nullable JSONObject ip, boolean helperNotAnswering) {
            this(enabled, startError, transport, tunnel, ip, null, helperNotAnswering);
        }

        Status(boolean enabled, @Nullable String startError, Transport transport,
               @Nullable JSONObject tunnel, @Nullable JSONObject ip, @Nullable JSONObject dns,
               boolean helperNotAnswering) {
            this.enabled = enabled;
            this.startError = startError;
            this.transport = transport;
            this.helperNotAnswering = helperNotAnswering;
            this.endpoint = optString(tunnel, "endpoint");
            this.lastHandshake = tunnel == null ? 0 : tunnel.optLong("last_handshake");
            this.rxBytes = tunnel == null ? 0 : tunnel.optLong("rx_bytes");
            this.txBytes = tunnel == null ? 0 : tunnel.optLong("tx_bytes");
            this.transportError = optString(tunnel, "transport_error");
            this.transportErrorAt = tunnel == null ? 0 : tunnel.optLong("transport_error_at");
            this.publicIp = optString(ip, "ip");
            this.publicIpCountry = optString(ip, "country");
            this.publicIpCity = optString(ip, "city");
            this.publicIpOrg = optString(ip, "org");
            this.publicIpError = optString(ip, "error");
            this.dnsChecked = dns != null;
            this.dnsOk = dns != null && dns.optBoolean("ok");
            this.dnsServer = optString(dns, "server");
            this.dnsProtocol = optString(dns, "protocol");
            this.dnsFallback = dns != null && dns.optBoolean("fallback");
            this.dnsPrimary = optString(dns, "primary");
            this.dnsPrimaryError = optString(dns, "primary_error");
            this.directOk = dns != null && dns.optBoolean("direct_ok");
            this.directError = optString(dns, "direct_error");
        }

        /** Seconds since the last handshake, or -1 if none has completed. */
        public long secondsSinceHandshake() {
            if (lastHandshake <= 0) return -1;
            return Math.max(0, System.currentTimeMillis() / 1000 - lastHandshake);
        }

        /**
         * WireGuard renews the session every 2 minutes while traffic flows, and the keepalive
         * sends traffic every 25 seconds, so a working tunnel has a handshake from the last few minutes.
         */
        public boolean isConnected() {
            return isHandshakeFresh() && (!dnsChecked || dnsOk);
        }

        /** True when the server answered WireGuard recently, whatever DNS does. */
        public boolean isHandshakeFresh() {
            long age = secondsSinceHandshake();
            return startError == null && !helperNotAnswering && age >= 0 && age <= HANDSHAKE_FRESH_SECONDS;
        }

        /**
         * Why names cannot be looked up, for a tunnel whose server answers WireGuard
         * but no DNS server answers. Null when DNS works or was not checked.
         */
        @Nullable
        public String dnsFailureReason() {
            if (!dnsChecked || dnsOk) return null;
            return dnsFailureReason(directOk);
        }

        static String dnsFailureReason(boolean directOk) {
            return directOk
                    ? str("morphe_vpn_status_error_dns")
                    : str("morphe_vpn_status_error_no_traffic");
        }

        @Nullable
        private static String optString(@Nullable JSONObject json, String key) {
            if (json == null) return null;
            String value = json.optString(key, "");
            return value.isEmpty() ? null : value;
        }
    }

    private static final String HELPER_FILE_NAME = "libprotonwg.so";
    private static final long START_TIMEOUT_SECONDS = 10;
    /** How long the start check waits for the first handshake. */
    private static final long FIRST_HANDSHAKE_TIMEOUT_MILLIS = 15_000;
    private static final long HANDSHAKE_FRESH_SECONDS = 5 * 60;
    private static final long STATUS_TIMEOUT_SECONDS = 3;
    /** The helper gives up on the address lookup after 12 seconds per service. */
    private static final long IP_TIMEOUT_SECONDS = 30;
    /** The helper asks every DNS server at once, for up to 8 seconds. */
    private static final long DNS_TIMEOUT_SECONDS = 15;
    /** Nothing listens here, so requests fail when the tunnel could not start. */
    private static final Endpoint CLOSED_ENDPOINT = new Endpoint("127.0.0.1", 1, "", "");

    @Nullable
    private static volatile Endpoint endpoint;
    /** Kept open for the life of the app: the helper exits when it closes. */
    @Nullable
    private static OutputStream helperStdin;
    @Nullable
    private static Process helper;
    /** Why the tunnel did not start, or null if it started or has not been started. */
    @Nullable
    private static volatile String startError;

    /** Answers of the helper to STATUS and IP commands, by command id. */
    private static final Map<Integer, BlockingQueue<String>> pendingAnswers = new ConcurrentHashMap<>();
    private static final AtomicInteger nextCommandId = new AtomicInteger(1);
    /** Keeps commands written from several threads on separate lines. */
    private static final Object COMMAND_LOCK = new Object();

    private BuiltInVpnPatch() {
    }

    public static boolean isEnabled() {
        return VPN_ENABLED.get();
    }

    /**
     * Starts the tunnel on first use and returns where to send proxied requests.
     * Never returns null while the VPN is enabled.
     */
    public static Endpoint getEndpoint() {
        Endpoint current = endpoint;
        if (current != null) {
            return current;
        }
        synchronized (BuiltInVpnPatch.class) {
            if (endpoint == null) {
                endpoint = start();
            }
            return endpoint;
        }
    }

    private static Endpoint start() {
        try {
            String config = VPN_CONFIG.get().trim();
            if (config.isEmpty()) {
                throw new StartException(str("morphe_vpn_status_error_no_config"));
            }

            Context context = Utils.getContext();
            if (context == null) {
                throw new IllegalStateException("No context");
            }
            File binary = new File(context.getApplicationInfo().nativeLibraryDir, HELPER_FILE_NAME);
            if (!binary.canExecute()) {
                throw new StartException(str("morphe_vpn_status_error_no_helper"));
            }

            String username = "morphe";
            String password = randomToken();
            Transport transport = VPN_TRANSPORT.get();

            ProcessBuilder builder = new ProcessBuilder(binary.getAbsolutePath());
            Map<String, String> env = builder.environment();
            env.put("PWG_TRANSPORT", transport.helperName);
            env.put("PWG_PROXY_USER", username);
            env.put("PWG_PROXY_PASS", password);
            if (transport.defaultPort != 0) {
                env.put("PWG_ENDPOINT_PORT", String.valueOf(transport.defaultPort));
            }

            Process process = builder.start();
            drainErrorStream(process);

            OutputStream stdin = process.getOutputStream();
            stdin.write((config + "\n#END\n").getBytes(StandardCharsets.UTF_8));
            stdin.flush();

            BufferedReader stdout = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
            ExecutorService executor = Executors.newSingleThreadExecutor();
            String line;
            try {
                Future<String> firstLine = executor.submit(stdout::readLine);
                line = firstLine.get(START_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException ex) {
                process.destroy();
                throw new StartException(str("morphe_vpn_status_error_timeout"));
            } finally {
                executor.shutdownNow();
            }

            if (line == null || !line.startsWith("READY ")) {
                process.destroy();
                String detail = line == null ? "" : line.startsWith("ERROR ")
                        ? line.substring("ERROR ".length()) : line;
                throw new StartException(str("morphe_vpn_status_error_helper", detail));
            }

            int port = Integer.parseInt(line.substring("READY ".length()).trim());
            helper = process;
            helperStdin = stdin;
            startError = null;
            readAnswers(stdout);
            Logger.printInfo(() -> "Built-in VPN started with " + transport + " on port " + port);
            Utils.runOnBackgroundThread(BuiltInVpnPatch::checkFirstHandshake);
            return new Endpoint("127.0.0.1", port, username, password);
        } catch (Throwable ex) {
            String reason = ex instanceof StartException
                    ? ex.getMessage()
                    : str("morphe_vpn_status_error_other", String.valueOf(ex.getMessage()));
            startError = reason;
            Logger.printException(() -> "Built-in VPN failed to start, blocking traffic", ex);
            Utils.showToastLong(str("morphe_vpn_toast_start_failed", reason));
            return CLOSED_ENDPOINT;
        }
    }

    /** A failure to start with a reason to show. */
    private static final class StartException extends Exception {
        StartException(String message) {
            super(message);
        }
    }

    /**
     * Shows whether the server answered, after the tunnel starts. The tunnel is up as soon as
     * the helper listens, but traffic flows only once WireGuard completes a handshake with the server.
     */
    private static void checkFirstHandshake() {
        try {
            long deadline = System.currentTimeMillis() + FIRST_HANDSHAKE_TIMEOUT_MILLIS;
            JSONObject tunnel = null;
            while (System.currentTimeMillis() < deadline) {
                tunnel = sendCommand("STATUS", STATUS_TIMEOUT_SECONDS);
                if (tunnel != null && tunnel.optLong("last_handshake") > 0) {
                    showDnsResult();
                    return;
                }
                //noinspection BusyWait
                Thread.sleep(500);
            }

            String reason;
            if (tunnel == null) {
                reason = str("morphe_vpn_status_error_not_answering");
            } else if (!tunnel.optString("transport_error", "").isEmpty()) {
                reason = str("morphe_vpn_status_error_transport", tunnel.optString("transport_error"));
            } else {
                reason = str("morphe_vpn_status_error_no_handshake");
            }
            Utils.showToastLong(str("morphe_vpn_toast_not_connected", reason));
        } catch (Exception ex) {
            Logger.printException(() -> "checkFirstHandshake failure", ex);
        }
    }

    /**
     * After the first handshake: the server answers, but the app works only if names can be
     * looked up too, so the start toast says connected only once a DNS server answered.
     */
    private static void showDnsResult() {
        String transport = VPN_TRANSPORT.get().helperName.toUpperCase(java.util.Locale.ENGLISH);
        JSONObject dns = sendCommand("DNS", DNS_TIMEOUT_SECONDS);
        if (dns == null) {
            // The check did not finish; the handshake alone is what is known.
            Utils.showToastShort(str("morphe_vpn_toast_connected", transport));
            return;
        }
        if (!dns.optBoolean("ok")) {
            Utils.showToastLong(str("morphe_vpn_toast_not_connected",
                    Status.dnsFailureReason(dns.optBoolean("direct_ok"))));
            return;
        }
        if (dns.optBoolean("fallback")) {
            Utils.showToastLong(str("morphe_vpn_toast_connected_backup_dns",
                    transport, dns.optString("server"), dns.optString("primary")));
            return;
        }
        Utils.showToastShort(str("morphe_vpn_toast_connected", transport));
    }

    /**
     * Checks the tunnel for the settings screen, starting it if it has not started yet.
     * Runs network requests, so call it off the main thread.
     *
     * @param lookUpPublicIp Also checks the DNS servers, and asks an address lookup service,
     *                       through the tunnel, which address the internet sees.
     */
    public static Status checkStatus(boolean lookUpPublicIp) {
        Utils.verifyOffMainThread();
        Transport transport = VPN_TRANSPORT.get();
        if (!isEnabled()) {
            return new Status(false, null, transport, null, null, false);
        }
        getEndpoint();
        String error = startError;
        if (error != null || helperStdin == null) {
            return new Status(true, error == null ? str("morphe_vpn_status_error_not_started") : error,
                    transport, null, null, false);
        }

        JSONObject tunnel = sendCommand("STATUS", STATUS_TIMEOUT_SECONDS);
        JSONObject dns = lookUpPublicIp && tunnel != null
                ? sendCommand("DNS", DNS_TIMEOUT_SECONDS)
                : null;
        JSONObject ip = lookUpPublicIp && tunnel != null
                ? sendCommand("IP", IP_TIMEOUT_SECONDS)
                : null;
        return new Status(true, null, transport, tunnel, ip, dns, tunnel == null);
    }

    /** Reads the helper's answers for the life of the app. */
    private static void readAnswers(BufferedReader stdout) {
        Thread thread = new Thread(() -> {
            try {
                String line;
                while ((line = stdout.readLine()) != null) {
                    // "<COMMAND> <id> <json>"
                    String[] parts = line.split(" ", 3);
                    if (parts.length < 3) continue;
                    try {
                        BlockingQueue<String> queue = pendingAnswers.get(Integer.parseInt(parts[1]));
                        if (queue != null) queue.offer(parts[2]);
                    } catch (NumberFormatException ignored) {
                    }
                }
            } catch (Exception ex) {
                Logger.printDebug(() -> "VPN helper output closed: " + ex);
            }
            Logger.printInfo(() -> "VPN helper stopped");
        }, "morphe-vpn-answers");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * Sends a command to the helper and waits for its answer.
     *
     * @return The answer, or null if the helper did not answer in time.
     */
    @Nullable
    private static JSONObject sendCommand(String command, long timeoutSeconds) {
        OutputStream stdin = helperStdin;
        if (stdin == null) return null;
        int id = nextCommandId.getAndIncrement();
        BlockingQueue<String> queue = new LinkedBlockingQueue<>(1);
        pendingAnswers.put(id, queue);
        try {
            synchronized (COMMAND_LOCK) {
                stdin.write((command + " " + id + "\n").getBytes(StandardCharsets.UTF_8));
                stdin.flush();
            }
            String answer = queue.poll(timeoutSeconds, TimeUnit.SECONDS);
            return answer == null ? null : new JSONObject(answer);
        } catch (Exception ex) {
            Logger.printException(() -> "VPN helper command failed: " + command, ex);
            return null;
        } finally {
            pendingAnswers.remove(id);
        }
    }

    private static void drainErrorStream(Process process) {
        Thread thread = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String message = line;
                    Logger.printDebug(() -> message);
                }
            } catch (Exception ignored) {
            }
        }, "morphe-vpn-log");
        thread.setDaemon(true);
        thread.start();
    }

    private static String randomToken() {
        byte[] bytes = new byte[24];
        new SecureRandom().nextBytes(bytes);
        StringBuilder builder = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            builder.append(String.format("%02x", b));
        }
        return builder.toString();
    }
}
