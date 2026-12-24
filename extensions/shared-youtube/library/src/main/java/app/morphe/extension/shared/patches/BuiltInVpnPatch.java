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
import java.util.concurrent.CountDownLatch;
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
 * instead of leaking outside the tunnel. The same holds while a tunnel that ran before is down.
 * <p>
 * After the first start, one background thread, {@link #supervise}, looks after the helper. It
 * starts the helper again when it did not start, when it stopped, and when the server has not
 * answered it for a while. Cronet keeps the proxy address it was built with, so the helper must
 * come up at that same address: {@link #holdPort()} keeps the port for this app from before the
 * first start.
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
        /** Why the helper program does not run, or null if it runs. */
        @Nullable
        public final String startError;
        /** True when the helper does not run now, but did before. */
        public final boolean stopped;
        /** True when the tunnel is down and is brought back automatically. */
        public final boolean recovering;
        /** True when the phone itself has no network. */
        public final boolean phoneOffline;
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
        /** True when the server left the last request for a handshake unanswered. */
        public final boolean serverSilent;

        Status(boolean enabled, @Nullable String startError, Transport transport,
               @Nullable JSONObject tunnel, @Nullable JSONObject ip, @Nullable JSONObject dns,
               boolean helperNotAnswering) {
            this.enabled = enabled;
            this.startError = startError;
            this.stopped = enabled && startError != null && hasRun;
            this.recovering = enabled && outage && !gaveUp;
            this.phoneOffline = enabled && !isPhoneOnline();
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
            this.serverSilent = isUnanswered(tunnel);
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
            // The last handshake can still be fresh when the server has just stopped answering.
            if (serverSilent && !directOk) return str("morphe_vpn_status_error_stale");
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
    /** Waits before the helper is started again. The last one repeats. */
    private static final int[] RETRY_DELAYS_SECONDS = {3, 5, 10, 20, 30, 60};
    /** A helper that ran this long was fine, so the waits start from the first one again. */
    private static final long STABLE_RUN_MILLIS = 60_000;
    /** How long the server may leave the tunnel unanswered before the helper is started again. */
    private static final long SILENCE_LIMIT_MILLIS = 3 * 60_000;
    /**
     * How often the tunnel is looked at. This only asks the helper, and the phone is not woken for
     * it. The tunnel's own keepalive, every 25 seconds, costs far more.
     */
    private static final long WATCH_INTERVAL_MILLIS = 30_000;
    /** The same while the tunnel is down, to tell soon that it is back. */
    private static final long OUTAGE_INTERVAL_MILLIS = 5_000;
    /**
     * While names cannot be looked up, the DNS check is repeated after 1, 2, 4 and 8 looks at the
     * tunnel, and then after this many, at the slower pace.
     */
    private static final int MAX_SKIPPED_DNS_CHECKS = 10;
    /** Linux value of SO_REUSEPORT on every Android ABI. OsConstants does not have it. */
    private static final int SO_REUSEPORT = 15;

    @Nullable
    private static volatile Endpoint endpoint;
    /** Holds the proxy port for the life of the app. See {@link #holdPort()}. */
    @Nullable
    private static FileDescriptor heldPort;
    /** The helper started last. It may have stopped since. */
    @Nullable
    private static volatile Helper helper;
    /** Why the helper does not run, or null if it runs or has not been started. */
    @Nullable
    private static volatile String startError;
    /** True once a helper ran. */
    private static volatile boolean hasRun;
    /** True once a toast said that the tunnel is connected. */
    private static volatile boolean hasConnected;
    /** True from the toast that says the tunnel is down until the one that says it is connected. */
    private static volatile boolean outage;
    /** True when starting the helper again is no use, until the app is restarted. */
    private static volatile boolean gaveUp;

    private static final AtomicInteger nextCommandId = new AtomicInteger(1);

    /** One run of the helper program. */
    private static final class Helper {
        final Process process;
        /** Kept open while the helper is wanted: it exits when this closes. */
        final OutputStream stdin;
        final int port;
        final long startedNanos = System.nanoTime();
        /** Opens when the helper stopped, which closes its output. */
        final CountDownLatch exited = new CountDownLatch(1);
        /** Answers to commands, by command id. An empty answer means that the helper stopped. */
        final Map<Integer, BlockingQueue<String>> pendingAnswers = new ConcurrentHashMap<>();

        Helper(Process process, OutputStream stdin, int port) {
            this.process = process;
            this.stdin = stdin;
            this.port = port;
        }

        boolean hasExited() {
            return exited.getCount() == 0;
        }

        /** Waits, and returns true at once when the helper stops. */
        boolean awaitExit(long millis) throws InterruptedException {
            return exited.await(millis, TimeUnit.MILLISECONDS);
        }

        long runMillis() {
            return (System.nanoTime() - startedNanos) / 1_000_000;
        }

        /** Ends the program and waits until it is gone, so that the next one gets all connections. */
        void stop() throws InterruptedException {
            process.destroyForcibly();
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                Logger.printInfo(() -> "VPN helper is still running after it was stopped");
            }
        }
    }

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
        final int port = holdPort();
        final String password = randomToken();
        try {
            Helper started = startHelper(port, false, password);
            superviseInBackground(started, started.port, password);
            return new Endpoint(LOCAL_HOST, started.port, PROXY_USERNAME, password);
        } catch (Throwable ex) {
            String reason = startFailureReason(ex);
            startError = reason;
            // Without a held port, a later start would listen where Cronet does not look.
            final boolean retry = port != 0 && !(ex instanceof PermanentStartException);
            gaveUp = !retry;
            // Not printException, which can show a second toast with the same failure.
            Logger.printInfo(() -> "Built-in VPN failed to start, blocking traffic. Retry: " + retry + ", " + ex);
            String message = str("morphe_vpn_toast_start_failed", reason);
            showDown(retry ? message + "\n" + str("morphe_vpn_status_retrying") : message);
            if (retry) {
                superviseInBackground(null, port, password);
            }
            return new Endpoint(LOCAL_HOST, port == 0 ? CLOSED_PORT : port, PROXY_USERNAME, password);
        }
    }

    private static void superviseInBackground(@Nullable Helper started, int port, String password) {
        Thread thread = new Thread(() -> {
            try {
                supervise(started, port, password);
            } catch (PermanentStartException ex) {
                gaveUp = true;
                startError = ex.getMessage();
                Logger.printInfo(() -> "Built-in VPN will not be started again: " + ex);
                // Not showDown: the last toast said that the tunnel comes back by itself.
                Utils.showToastLong(str("morphe_vpn_toast_start_failed", ex.getMessage()));
            } catch (Throwable ex) {
                gaveUp = true;
                Logger.printInfo(() -> "Built-in VPN is no longer looked after: " + ex);
            }
        }, "morphe-vpn-supervisor");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * Keeps the helper running for the life of the app, at the port Cronet already uses. While no
     * helper runs, nothing listens there, so traffic stays blocked. This is the only place that
     * starts the helper after the first start, so there are never two attempts at once.
     *
     * @param running The helper to look after, or null if the first start failed.
     */
    private static void supervise(@Nullable Helper running, int port, String password)
            throws InterruptedException, PermanentStartException {
        int attempt = 0;
        while (true) {
            if (running != null) {
                final boolean silent = watchUntilDown(running);
                running.stop();

                final String reason = str(silent
                        ? "morphe_vpn_status_error_silent"
                        : "morphe_vpn_status_error_stopped");
                startError = reason;
                final Helper down = running;
                Logger.printInfo(() -> "Built-in VPN is down after " + down.runMillis() / 1000
                        + " seconds, blocking traffic: " + reason);
                showDown(str("morphe_vpn_toast_dropped", reason));

                if (running.runMillis() >= STABLE_RUN_MILLIS) {
                    attempt = 0;
                }
                running = null;
                if (silent) {
                    // The program itself is fine, so there is nothing to wait for.
                    running = tryStartHelper(port, password);
                    if (running != null) continue;
                }
            }

            //noinspection BusyWait
            Thread.sleep(retryDelaySeconds(attempt++) * 1000L);
            running = tryStartHelper(port, password);
        }
    }

    /**
     * Starts the helper again. A failure is only logged, as a toast already said that the tunnel is down.
     *
     * @return The helper, or null if it did not start.
     */
    @Nullable
    private static Helper tryStartHelper(int port, String password)
            throws InterruptedException, PermanentStartException {
        try {
            return startHelper(port, true, password);
        } catch (InterruptedException | PermanentStartException ex) {
            throw ex;
        } catch (Exception ex) {
            startError = startFailureReason(ex);
            Logger.printInfo(() -> "Built-in VPN did not start again: " + ex);
            return null;
        }
    }

    /**
     * Looks after a running helper, and shows when the tunnel is connected.
     *
     * @return When the helper has to be started again: true because the server went silent,
     *         or false because the helper stopped.
     */
    private static boolean watchUntilDown(Helper running) throws InterruptedException {
        checkFirstHandshake(running);

        VpnSilenceWatch silence = new VpnSilenceWatch(SILENCE_LIMIT_MILLIS, WATCH_INTERVAL_MILLIS);
        long lastLook = System.nanoTime();
        int dnsFailures = 0;
        int skipDnsChecks = 0;
        while (true) {
            // Without a network there is nothing to tell soon.
            boolean lookSoon = outage && dnsFailures < 5 && isPhoneOnline();
            if (running.awaitExit(lookSoon ? OUTAGE_INTERVAL_MILLIS : WATCH_INTERVAL_MILLIS)) {
                return false;
            }
            JSONObject tunnel = sendCommand(running, "STATUS", STATUS_TIMEOUT_SECONDS);
            if (running.hasExited()) {
                return false;
            }

            final long now = System.nanoTime();
            final long elapsedMillis = (now - lastLook) / 1_000_000;
            lastLook = now;
            // A helper that does not answer either is as good as a silent server.
            final boolean unanswered = tunnel == null || isUnanswered(tunnel);
            final long rxBytes = tunnel == null ? -1 : tunnel.optLong("rx_bytes");
            if (silence.update(isPhoneOnline(), unanswered, rxBytes, elapsedMillis)) {
                return true;
            }

            if (outage && !unanswered && tunnel.optLong("last_handshake") > 0) {
                if (skipDnsChecks > 0) {
                    skipDnsChecks--;
                } else if (!showDnsResult(running)) {
                    skipDnsChecks = Math.min(1 << Math.min(dnsFailures++, 4), MAX_SKIPPED_DNS_CHECKS);
                }
            }
        }
    }

    /**
     * Whether the server left the last request for a handshake unanswered. The state is "fail" then,
     * or "init" when the connection was set up anew and has no answer yet, as happens again and
     * again over TCP and Stealth while the server is silent.
     */
    private static boolean isUnanswered(@Nullable JSONObject tunnel) {
        return tunnel != null && !"success".equals(tunnel.optString("handshake_state", ""));
    }

    private static boolean isPhoneOnline() {
        try {
            return Utils.isNetworkConnected();
        } catch (Exception ex) {
            Logger.printDebug(() -> "Cannot tell whether the phone has a network: " + ex);
            return true;
        }
    }

    /** Says that the tunnel is down, once until it is connected again. */
    private static void showDown(String message) {
        if (outage) {
            Logger.printInfo(() -> "Built-in VPN is still down: " + message);
            return;
        }
        outage = true;
        Utils.showToastLong(message);
    }

    /** Says that the tunnel is connected, at the first start and after it was down. */
    private static void showConnected(String message, boolean longToast) {
        outage = false;
        hasConnected = true;
        Logger.printInfo(() -> "Built-in VPN is connected");
        if (longToast) {
            Utils.showToastLong(message);
        } else {
            Utils.showToastShort(message);
        }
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
     * @param port     The port to listen on, or 0 for any.
     * @param onlyPort Whether a helper at another port is no use, because Cronet already uses this one.
     */
    private static Helper startHelper(int port, boolean onlyPort, String password) throws Exception {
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
            if (onlyPort && listenPort != port) {
                throw new StartException(str("morphe_vpn_status_error_other", "port " + port + " in use"));
            }

            Helper running = new Helper(process, stdin, listenPort);
            readAnswers(running, stdout);
            helper = running;
            hasRun = true;
            startError = null;
            started = true;
            Logger.printInfo(() -> "Built-in VPN started with " + transport + " on port " + listenPort);
            return running;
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
    private static void checkFirstHandshake(Helper running) throws InterruptedException {
        long deadline = System.nanoTime() + FIRST_HANDSHAKE_TIMEOUT_MILLIS * 1_000_000;
        JSONObject tunnel = null;
        while (System.nanoTime() < deadline) {
            tunnel = sendCommand(running, "STATUS", STATUS_TIMEOUT_SECONDS);
            if (tunnel != null && tunnel.optLong("last_handshake") > 0) {
                showDnsResult(running);
                return;
            }
            if (running.awaitExit(500)) {
                return;
            }
        }

        String reason;
        if (tunnel == null) {
            reason = str("morphe_vpn_status_error_not_answering");
        } else if (!tunnel.optString("transport_error", "").isEmpty()) {
            reason = str("morphe_vpn_status_error_transport", tunnel.optString("transport_error"));
        } else {
            reason = str("morphe_vpn_status_error_no_handshake");
        }
        showDown(str("morphe_vpn_toast_not_connected", reason));
    }

    /**
     * After a handshake: the server answers, but the app works only if names can be looked up too,
     * so a toast says connected only once a DNS server answered.
     *
     * @return False if names cannot be looked up.
     */
    private static boolean showDnsResult(Helper running) {
        String transport = VPN_TRANSPORT.get().helperName.toUpperCase(java.util.Locale.ENGLISH);
        String connected = str(hasConnected
                ? "morphe_vpn_toast_reconnected"
                : "morphe_vpn_toast_connected", transport);
        JSONObject dns = sendCommand(running, "DNS", DNS_TIMEOUT_SECONDS);
        if (running.hasExited()) {
            return false;
        }
        if (dns == null) {
            // The check did not finish; the handshake alone is what is known.
            showConnected(connected, false);
            return true;
        }
        if (!dns.optBoolean("ok")) {
            showDown(str("morphe_vpn_toast_not_connected",
                    Status.dnsFailureReason(dns.optBoolean("direct_ok"))));
            return false;
        }
        if (dns.optBoolean("fallback")) {
            showConnected(str("morphe_vpn_toast_connected_backup_dns",
                    transport, dns.optString("server"), dns.optString("primary")), true);
            return true;
        }
        showConnected(connected, false);
        return true;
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
            return new Status(false, null, transport, null, null, null, false);
        }
        getEndpoint();
        Helper current = helper;
        String error = startError;
        if (error != null || current == null) {
            return new Status(true, error == null ? str("morphe_vpn_status_error_not_started") : error,
                    transport, null, null, null, false);
        }

        JSONObject tunnel = sendCommand(current, "STATUS", STATUS_TIMEOUT_SECONDS);
        JSONObject dns = lookUpPublicIp && tunnel != null
                ? sendCommand(current, "DNS", DNS_TIMEOUT_SECONDS)
                : null;
        JSONObject ip = lookUpPublicIp && tunnel != null
                ? sendCommand(current, "IP", IP_TIMEOUT_SECONDS)
                : null;
        if (current.hasExited()) {
            error = startError;
            return new Status(true, error == null ? str("morphe_vpn_status_error_stopped") : error,
                    transport, null, null, null, false);
        }
        return new Status(true, null, transport, tunnel, ip, dns, tunnel == null);
    }

    /** Reads the helper's answers until it stops. */
    private static void readAnswers(Helper running, BufferedReader stdout) {
        Thread thread = new Thread(() -> {
            try {
                String line;
                while ((line = stdout.readLine()) != null) {
                    // "<COMMAND> <id> <json>"
                    String[] parts = line.split(" ", 3);
                    if (parts.length < 3) continue;
                    try {
                        BlockingQueue<String> queue = running.pendingAnswers.get(Integer.parseInt(parts[1]));
                        if (queue != null) queue.offer(parts[2]);
                    } catch (NumberFormatException ignored) {
                    }
                }
            } catch (Exception ex) {
                Logger.printDebug(() -> "VPN helper output closed: " + ex);
            }
            running.exited.countDown();
            // Nobody has to wait for these any more.
            for (BlockingQueue<String> queue : running.pendingAnswers.values()) {
                queue.offer("");
            }
        }, "morphe-vpn-answers");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * Sends a command to the helper and waits for its answer.
     *
     * @return The answer, or null if the helper did not answer in time or stopped.
     */
    @Nullable
    private static JSONObject sendCommand(Helper running, String command, long timeoutSeconds) {
        int id = nextCommandId.getAndIncrement();
        BlockingQueue<String> queue = new LinkedBlockingQueue<>(1);
        running.pendingAnswers.put(id, queue);
        try {
            // After the put, so a helper that stops from here on is noticed below.
            if (running.hasExited()) return null;
            // Commands of several threads go on separate lines.
            synchronized (running) {
                running.stdin.write((command + " " + id + "\n").getBytes(StandardCharsets.UTF_8));
                running.stdin.flush();
            }
            String answer = queue.poll(timeoutSeconds, TimeUnit.SECONDS);
            return answer == null || answer.isEmpty() ? null : new JSONObject(answer);
        } catch (IOException ex) {
            Logger.printInfo(() -> "VPN helper does not take commands: " + ex);
            return null;
        } catch (Exception ex) {
            Logger.printException(() -> "VPN helper command failed: " + command, ex);
            return null;
        } finally {
            running.pendingAnswers.remove(id);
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
