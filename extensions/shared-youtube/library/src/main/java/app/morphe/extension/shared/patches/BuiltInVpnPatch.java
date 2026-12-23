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
import android.system.Os;
import android.system.OsConstants;

import androidx.annotation.Nullable;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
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
 * instead of leaking outside the tunnel. The start is then tried again in the background.
 * Cronet keeps the proxy address it was built with, so the helper must come up at that same
 * address: {@link #holdPort()} keeps the port for this app from before the first start.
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
    private static final String ANSWER_READY = "READY ";
    private static final String ANSWER_ERROR = "ERROR ";
    /** Start of an error message about the configuration itself. */
    private static final String ERROR_DETAIL_CONFIG = "config: ";
    private static final long START_TIMEOUT_SECONDS = 10;
    /** How long the start check waits for the first handshake. */
    private static final long FIRST_HANDSHAKE_TIMEOUT_MILLIS = 15_000;
    private static final long HANDSHAKE_FRESH_SECONDS = 5 * 60;
    private static final long STATUS_TIMEOUT_SECONDS = 3;
    /** The helper gives up on the address lookup after 12 seconds per service. */
    private static final long IP_TIMEOUT_SECONDS = 30;
    /** The helper asks every DNS server at once, for up to 8 seconds. */
    private static final long DNS_TIMEOUT_SECONDS = 15;
    private static final String LOCAL_HOST = "127.0.0.1";
    private static final String PROXY_USERNAME = "morphe";
    /** Nothing listens here, so requests fail when the tunnel could not start. */
    private static final int CLOSED_PORT = 1;
    /** Waits between start attempts. The last one repeats. */
    private static final int[] RETRY_DELAYS_SECONDS = {3, 5, 10, 20, 30, 60};
    /** Linux value of SO_REUSEPORT on every Android ABI. OsConstants does not have it. */
    private static final int SO_REUSEPORT = 15;

    @Nullable
    private static volatile Endpoint endpoint;
    /** Holds the proxy port for the life of the app. See {@link #holdPort()}. */
    @Nullable
    private static FileDescriptor heldPort;
    /** Kept open for the life of the app: the helper exits when it closes. */
    @Nullable
    private static volatile OutputStream helperStdin;
    @Nullable
    private static Process helper;
    /** Why the tunnel did not start, or null if it started or has not been started. */
    @Nullable
    private static volatile String startError;
    /** True while a failed start is being tried again in the background. */
    private static volatile boolean retrying;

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

    /** True when the tunnel did not start and is being started again in the background. */
    public static boolean isRetrying() {
        return retrying;
    }

    private static Endpoint start() {
        final int port = holdPort();
        final String password = randomToken();
        try {
            return new Endpoint(LOCAL_HOST, startHelper(port, password), PROXY_USERNAME, password);
        } catch (Throwable ex) {
            String reason = startFailureReason(ex);
            startError = reason;
            // Without a held port, a later start would listen where Cronet does not look.
            final boolean retry = port != 0 && !(ex instanceof PermanentStartException);
            retrying = retry;
            // Not printException, which can show a second toast with the same failure.
            Logger.printInfo(() -> "Built-in VPN failed to start, blocking traffic. Retry: " + retry + ", " + ex);
            String message = str("morphe_vpn_toast_start_failed", reason);
            Utils.showToastLong(retry ? message + "\n" + str("morphe_vpn_status_retrying") : message);
            if (retry) {
                retryInBackground(port, password);
            }
            return new Endpoint(LOCAL_HOST, port == 0 ? CLOSED_PORT : port, PROXY_USERNAME, password);
        }
    }

    /**
     * Starts the helper again until it runs, at the port Cronet already uses. Until then nothing
     * listens there, so traffic stays blocked. Failures are only logged, as the first one was shown.
     */
    private static void retryInBackground(int port, String password) {
        Thread thread = new Thread(() -> {
            for (int attempt = 0; ; attempt++) {
                try {
                    //noinspection BusyWait
                    Thread.sleep(retryDelaySeconds(attempt) * 1000L);
                    startHelper(port, password);
                    retrying = false;
                    return;
                } catch (InterruptedException | PermanentStartException ex) {
                    startError = startFailureReason(ex);
                    retrying = false;
                    Logger.printInfo(() -> "Built-in VPN will not be started again", ex);
                    return;
                } catch (Throwable ex) {
                    startError = startFailureReason(ex);
                    final int attemptNumber = attempt + 1;
                    Logger.printInfo(() -> "Built-in VPN retry " + attemptNumber + " failed: " + ex);
                }
            }
        }, "morphe-vpn-retry");
        thread.setDaemon(true);
        thread.start();
    }

    private static int retryDelaySeconds(int attempt) {
        return RETRY_DELAYS_SECONDS[Math.min(attempt, RETRY_DELAYS_SECONDS.length - 1)];
    }

    private static String startFailureReason(Throwable ex) {
        return ex instanceof StartException
                ? ex.getMessage()
                : str("morphe_vpn_status_error_other", String.valueOf(ex.getMessage()));
    }

    /**
     * Binds a free port of 127.0.0.1 without listening on it, and keeps it for the life of the app.
     * With SO_REUSEPORT the helper, which runs as the same user, can listen on the port too, but no
     * other app can take it. While the helper does not run, connections to the port are refused.
     *
     * @return The port, or 0 if none could be held. The helper then picks its own.
     */
    private static int holdPort() {
        FileDescriptor socket = null;
        try {
            socket = Os.socket(OsConstants.AF_INET, OsConstants.SOCK_STREAM, 0);
            Os.setsockoptInt(socket, OsConstants.SOL_SOCKET, SO_REUSEPORT, 1);
            Os.bind(socket, InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), 0);
            final int port = ((InetSocketAddress) Os.getsockname(socket)).getPort();
            heldPort = socket;
            return port;
        } catch (Throwable ex) {
            Logger.printInfo(() -> "Could not hold a port for the VPN helper: " + ex);
            if (socket != null) {
                try {
                    Os.close(socket);
                } catch (Exception ignored) {
                }
            }
            return 0;
        }
    }

    /**
     * Starts the helper and waits until its proxy listens.
     *
     * @param port The port to listen on, or 0 for any.
     * @return The port the proxy listens on.
     */
    private static int startHelper(int port, String password) throws Exception {
        String config = VPN_CONFIG.get().trim();
        if (config.isEmpty()) {
            throw new PermanentStartException(str("morphe_vpn_status_error_no_config"));
        }

        Context context = Utils.getContext();
        if (context == null) {
            throw new IllegalStateException("No context");
        }
        File binary = new File(context.getApplicationInfo().nativeLibraryDir, HELPER_FILE_NAME);
        if (!binary.canExecute()) {
            throw new PermanentStartException(str("morphe_vpn_status_error_no_helper"));
        }

        Transport transport = VPN_TRANSPORT.get();
        ProcessBuilder builder = new ProcessBuilder(binary.getAbsolutePath());
        Map<String, String> env = builder.environment();
        env.put("PWG_TRANSPORT", transport.helperName);
        env.put("PWG_PROXY_USER", PROXY_USERNAME);
        env.put("PWG_PROXY_PASS", password);
        if (transport.defaultPort != 0) {
            env.put("PWG_ENDPOINT_PORT", String.valueOf(transport.defaultPort));
        }
        if (port != 0) {
            env.put("PWG_LISTEN_PORT", String.valueOf(port));
        }

        Process process = builder.start();
        boolean started = false;
        try {
            drainErrorStream(process);

            OutputStream stdin = process.getOutputStream();
            stdin.write((config + "\n#END\n").getBytes(StandardCharsets.UTF_8));
            stdin.flush();

            BufferedReader stdout = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
            ExecutorService executor = Executors.newSingleThreadExecutor();
            String answer;
            try {
                Future<String> startAnswer = executor.submit(() -> readStartAnswer(stdout));
                answer = startAnswer.get(START_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException ex) {
                throw new StartException(str("morphe_vpn_status_error_timeout"));
            } finally {
                executor.shutdownNow();
            }

            if (answer == null) {
                throw new StartException(str("morphe_vpn_status_error_other", "VPN helper stopped"));
            }
            if (answer.startsWith(ANSWER_ERROR)) {
                String detail = answer.substring(ANSWER_ERROR.length());
                if (detail.startsWith(ERROR_DETAIL_CONFIG)) {
                    throw new PermanentStartException(str("morphe_vpn_status_error_helper", detail));
                }
                throw new StartException(str("morphe_vpn_status_error_other", detail));
            }

            final int listenPort = Integer.parseInt(answer.substring(ANSWER_READY.length()).trim());
            if (retrying && listenPort != port) {
                // Cronet already uses the held port, so a tunnel at another one is no use.
                throw new StartException(str("morphe_vpn_status_error_other", "port " + port + " in use"));
            }

            helper = process;
            helperStdin = stdin;
            startError = null;
            started = true;
            readAnswers(stdout);
            Logger.printInfo(() -> "Built-in VPN started with " + transport + " on port " + listenPort);
            Utils.runOnBackgroundThread(BuiltInVpnPatch::checkFirstHandshake);
            return listenPort;
        } finally {
            if (!started) {
                process.destroy();
            }
        }
    }

    /**
     * Reads the helper's output up to its answer to the start, "READY &lt;port&gt;" or
     * "ERROR &lt;message&gt;". Any other line, such as a library's log line, is not an answer:
     * "ERROR: ..." is a harmless error that WireGuard logs while the phone has no network yet.
     *
     * @return The answer, or null if the helper stopped without one.
     */
    @Nullable
    private static String readStartAnswer(BufferedReader stdout) throws IOException {
        String line;
        while ((line = stdout.readLine()) != null) {
            if (line.startsWith(ANSWER_READY) || line.startsWith(ANSWER_ERROR)) {
                return line;
            }
            String ignored = line;
            Logger.printDebug(() -> "VPN helper: " + ignored);
        }
        return null;
    }

    /** A failure to start with a reason to show. */
    private static class StartException extends Exception {
        StartException(String message) {
            super(message);
        }
    }

    /** A failure that starting again cannot fix: the app has to be restarted after a change. */
    private static final class PermanentStartException extends StartException {
        PermanentStartException(String message) {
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
