/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.shared.patches;

/**
 * Tells a VPN server that stopped answering from a tunnel that is only idle.
 * <p>
 * An idle tunnel sends little and hears little, so a time without received bytes alone says nothing.
 * WireGuard asks the server for a new handshake when data it sent stays unanswered for 15 seconds,
 * and when the last handshake is 2 minutes old. Only the time since such a request went unanswered,
 * with no byte received at all, counts as silence.
 */
final class VpnSilenceWatch {

    private final long limitMillis;
    private final long maxStepMillis;

    /** Silence counted so far, or -1 while the server is not silent. */
    private long silentMillis = -1;
    private long lastRxBytes = -1;

    /**
     * @param limitMillis   How long the server may be silent.
     * @param maxStepMillis The most that one check may add. A check that comes later than this was
     *                      held up, because the app was frozen or the phone slept, and so was the tunnel.
     */
    VpnSilenceWatch(long limitMillis, long maxStepMillis) {
        this.limitMillis = limitMillis;
        this.maxStepMillis = maxStepMillis;
    }

    /**
     * @param phoneOnline   Whether the phone has a network. Without one, the server cannot answer.
     * @param unanswered    Whether the last request for a handshake went unanswered.
     * @param rxBytes       All bytes received from the server so far.
     * @param elapsedMillis Time since the last check.
     * @return True when the server has been silent for the whole limit.
     */
    boolean update(boolean phoneOnline, boolean unanswered, long rxBytes, long elapsedMillis) {
        boolean received = rxBytes != lastRxBytes;
        lastRxBytes = rxBytes;
        if (!phoneOnline || !unanswered) {
            silentMillis = -1;
            return false;
        }
        if (received || silentMillis < 0) {
            // The silence began at some point since the last check. Count from now.
            silentMillis = 0;
            return false;
        }
        silentMillis += Math.min(elapsedMillis, maxStepMillis);
        return silentMillis >= limitMillis;
    }

    /** Forgets the silence so far, for a tunnel that was started again. */
    void reset() {
        silentMillis = -1;
        lastRxBytes = -1;
    }
}
