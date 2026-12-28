/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches;

/**
 * Tells if the playback is stuck at the end of a track. Has no Android code, so it can be tested.
 */
final class TrackEndWatch {

    enum Result {
        /** Look again later. */
        WAIT,
        /** The playback is stuck, and the next track should be played. */
        STUCK,
        /** The track was sought back, or it was watched for too long. */
        DONE
    }

    /** What the media session says about the playback. */
    enum Playback {
        /** Playing, buffering, or stopped because the track ended. */
        RUNNING,
        /** Paused, failed, or closed by the user. */
        NOT_RUNNING
    }

    /** The watch starts when this much of the track is left. */
    static final long WATCH_REMAINING_MILLISECONDS = 5_000;
    /** The last reported position can be a little before the end. */
    static final long END_TOLERANCE_MILLISECONDS = 2_000;
    /** The next track normally starts well within this time. */
    static final long STUCK_MILLISECONDS = 5_000;
    /** A second skip is only tried if the first one did nothing. */
    static final int MAX_SKIPS = 2;
    static final long MAX_WATCH_MILLISECONDS = 40_000;

    final String videoId;
    private final long length;
    private final long startedAt;
    private long lastPosition = -1;
    private long standingSince;
    private int skips;

    TrackEndWatch(String videoId, long length, long now) {
        this.videoId = videoId;
        this.length = length;
        this.startedAt = now;
        this.standingSince = now;
    }

    static boolean isNearEnd(long position, long length) {
        return length > 0 && position >= 0 && length - position <= WATCH_REMAINING_MILLISECONDS;
    }

    Result check(long position, Playback playback, long now) {
        if (!isNearEnd(position, length) || now - startedAt > MAX_WATCH_MILLISECONDS) return Result.DONE;

        if (position != lastPosition || playback == Playback.NOT_RUNNING
                || length - position > END_TOLERANCE_MILLISECONDS) {
            lastPosition = position;
            standingSince = now;
            return Result.WAIT;
        }
        if (now - standingSince < STUCK_MILLISECONDS) return Result.WAIT;
        if (skips >= MAX_SKIPS) return Result.DONE;

        skips++;
        standingSince = now;
        return Result.STUCK;
    }
}
