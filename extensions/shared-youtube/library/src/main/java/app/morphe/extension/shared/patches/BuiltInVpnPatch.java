/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.shared.patches;

import static app.morphe.extension.shared.settings.SharedYouTubeSettings.VPN_CONFIG;
import static app.morphe.extension.shared.settings.SharedYouTubeSettings.VPN_ENABLED;
import static app.morphe.extension.shared.settings.SharedYouTubeSettings.VPN_TRANSPORT;

import android.content.Context;

import androidx.annotation.Nullable;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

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

    private static final String HELPER_FILE_NAME = "libprotonwg.so";
    private static final long START_TIMEOUT_SECONDS = 10;
    /** Nothing listens here, so requests fail when the tunnel could not start. */
    private static final Endpoint CLOSED_ENDPOINT = new Endpoint("127.0.0.1", 1, "", "");

    @Nullable
    private static volatile Endpoint endpoint;
    /** Kept open for the life of the app: the helper exits when it closes. */
    @Nullable
    private static OutputStream helperStdin;
    @Nullable
    private static Process helper;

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
                throw new IllegalStateException("No WireGuard configuration is set");
            }

            Context context = Utils.getContext();
            if (context == null) {
                throw new IllegalStateException("No context");
            }
            File binary = new File(context.getApplicationInfo().nativeLibraryDir, HELPER_FILE_NAME);
            if (!binary.canExecute()) {
                throw new IllegalStateException("Helper not found or not executable: " + binary);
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
            } finally {
                executor.shutdownNow();
            }

            if (line == null || !line.startsWith("READY ")) {
                process.destroy();
                throw new IllegalStateException("Helper failed: " + line);
            }

            int port = Integer.parseInt(line.substring("READY ".length()).trim());
            helper = process;
            helperStdin = stdin;
            Logger.printInfo(() -> "Built-in VPN started with " + transport + " on port " + port);
            return new Endpoint("127.0.0.1", port, username, password);
        } catch (Throwable ex) {
            Logger.printException(() -> "Built-in VPN failed to start, blocking traffic", ex);
            Utils.showToastLong("Built-in VPN failed to start. Check the WireGuard configuration.");
            return CLOSED_ENDPOINT;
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
