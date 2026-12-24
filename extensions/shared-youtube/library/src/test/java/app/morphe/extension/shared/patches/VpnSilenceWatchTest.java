/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.shared.patches;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class VpnSilenceWatchTest {

    private static final long LIMIT = 180_000;
    private static final long STEP = 30_000;

    private final VpnSilenceWatch watch = new VpnSilenceWatch(LIMIT, STEP);

    /** Number of 30 second checks until the watch asks for a restart, or -1 if it does not. */
    private int checksUntilRestart(int most, boolean online, boolean unanswered, long rxBytes) {
        for (int i = 1; i <= most; i++) {
            if (watch.update(online, unanswered, rxBytes, STEP)) return i;
        }
        return -1;
    }

    @Test
    public void silentServerIsReportedAfterMoreThanTheLimit() {
        // The first check only shows that the silence began some time before it.
        assertEquals(7, checksUntilRestart(20, true, true, 500));
    }

    @Test
    public void idleTunnelIsLeftAlone() {
        // Nothing asked of the server is unanswered, though no byte comes in for hours.
        assertEquals(-1, checksUntilRestart(500, true, false, 500));
    }

    @Test
    public void anyAnswerStartsTheCountAgain() {
        assertEquals(-1, checksUntilRestart(6, true, true, 500));
        // The last handshake attempt still reads as failed, but bytes came in since.
        assertEquals(-1, checksUntilRestart(6, true, true, 501));
        assertFalse(watch.update(true, false, 501, STEP));
        assertEquals(7, checksUntilRestart(20, true, true, 501));
    }

    @Test
    public void timeWithoutInternetDoesNotCount() {
        assertEquals(-1, checksUntilRestart(6, true, true, 500));
        assertEquals(-1, checksUntilRestart(500, false, true, 500));
        // Back online, the tunnel gets the whole limit to connect by itself.
        assertEquals(7, checksUntilRestart(20, true, true, 500));
    }

    @Test
    public void lateCheckCountsAsOneStep() {
        assertFalse(watch.update(true, true, 500, STEP));
        // The app was frozen in the background for an hour, so it sent nothing in that time.
        assertFalse(watch.update(true, true, 500, 3_600_000));
        assertEquals(5, checksUntilRestart(20, true, true, 500));
    }

    @Test
    public void shorterChecksReachTheSameLimit() {
        int seconds = 0;
        while (!watch.update(true, true, 500, 5_000) && seconds < 1000) seconds += 5;
        assertEquals(LIMIT / 1000, seconds);
    }

    @Test
    public void countStartsAgainAfterReset() {
        assertEquals(7, checksUntilRestart(20, true, true, 500));
        watch.reset();
        assertEquals(7, checksUntilRestart(20, true, true, 500));
        assertTrue(watch.update(true, true, 500, STEP));
    }
}
