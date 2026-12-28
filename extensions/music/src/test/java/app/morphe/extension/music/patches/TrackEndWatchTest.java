/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import app.morphe.extension.music.patches.TrackEndWatch.Playback;
import app.morphe.extension.music.patches.TrackEndWatch.Result;

public class TrackEndWatchTest {
    private static final long LENGTH = 203_000;

    /** Checks once a second with the same position, and returns the second of the first other result than WAIT. */
    private static int secondsUntil(Result expected, TrackEndWatch watch, long position, Playback playback, int from) {
        for (int second = from; second < 100; second++) {
            Result result = watch.check(position, playback, second * 1_000L);
            if (result != Result.WAIT) {
                assertEquals(expected, result);
                return second;
            }
        }
        throw new AssertionError("Always waiting");
    }

    @Test
    public void onlyTheEndOfATrackIsWatched() {
        assertTrue(TrackEndWatch.isNearEnd(199_000, LENGTH));
        assertTrue(TrackEndWatch.isNearEnd(LENGTH + 500, LENGTH));
        assertFalse(TrackEndWatch.isNearEnd(150_000, LENGTH));
        assertFalse(TrackEndWatch.isNearEnd(-1, LENGTH));
        assertFalse(TrackEndWatch.isNearEnd(0, 0));
    }

    @Test
    public void aTrackStandingAtItsEndIsStuckAfterFiveSeconds() {
        TrackEndWatch watch = new TrackEndWatch("id", LENGTH, 0);
        assertEquals(Result.WAIT, watch.check(200_000, Playback.RUNNING, 1_000));
        assertEquals(Result.WAIT, watch.check(202_500, Playback.RUNNING, 2_000));
        assertEquals(7, secondsUntil(Result.STUCK, watch, 202_500, Playback.RUNNING, 3));
        assertEquals(12, secondsUntil(Result.STUCK, watch, 202_500, Playback.RUNNING, 8));
        assertEquals(17, secondsUntil(Result.DONE, watch, 202_500, Playback.RUNNING, 13));
    }

    @Test
    public void aPausedTrackIsNeverStuck() {
        TrackEndWatch watch = new TrackEndWatch("id", LENGTH, 0);
        assertEquals(41, secondsUntil(Result.DONE, watch, 202_500, Playback.NOT_RUNNING, 1));
    }

    @Test
    public void theTimePausedDoesNotCount() {
        TrackEndWatch watch = new TrackEndWatch("id", LENGTH, 0);
        for (int second = 1; second <= 10; second++) {
            assertEquals(Result.WAIT, watch.check(202_500, Playback.NOT_RUNNING, second * 1_000L));
        }
        assertEquals(15, secondsUntil(Result.STUCK, watch, 202_500, Playback.RUNNING, 11));
    }

    @Test
    public void bufferingBeforeTheEndIsNotSkipped() {
        TrackEndWatch watch = new TrackEndWatch("id", LENGTH, 0);
        assertEquals(41, secondsUntil(Result.DONE, watch, 199_000, Playback.RUNNING, 1));
    }

    @Test
    public void seekingBackEndsTheWatch() {
        TrackEndWatch watch = new TrackEndWatch("id", LENGTH, 0);
        assertEquals(Result.DONE, watch.check(30_000, Playback.RUNNING, 1_000));
    }

    @Test
    public void onlyTracksKnownToHaveNoPictureNeedSongMode() {
        assertTrue(EnableAudioVideoSwitchPatch.playsAsSong("", null));
        assertTrue(EnableAudioVideoSwitchPatch.playsAsSong("videoOfSong", null));
        assertTrue(EnableAudioVideoSwitchPatch.playsAsSong(null, true));
        assertFalse(EnableAudioVideoSwitchPatch.playsAsSong(null, null));
        assertFalse(EnableAudioVideoSwitchPatch.playsAsSong("#video", null));
        assertFalse(EnableAudioVideoSwitchPatch.playsAsSong("", false));
    }
}
