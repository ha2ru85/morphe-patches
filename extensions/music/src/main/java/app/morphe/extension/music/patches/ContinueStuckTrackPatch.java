/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches;

import android.content.Context;
import android.media.session.MediaController;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

import androidx.annotation.Nullable;

import app.morphe.extension.music.patches.TrackEndWatch.Playback;
import app.morphe.extension.music.settings.Settings;
import app.morphe.extension.music.shared.VideoInformation;
import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.patches.MediaSessionPatch;

/**
 * Keeps the queue going if the playback stops at the end of a track. Seen when a song without
 * video streams follows a music video: the player neither pauses nor starts the next track.
 * <p>
 * Changes to song mode just before such a song, and skips to the next track if that didn't help
 * or something else is the reason. All methods run on the main thread.
 */
@SuppressWarnings("unused")
public final class ContinueStuckTrackPatch {

    private static final long CHECK_INTERVAL_MILLISECONDS = 1_000;
    /** Song mode turns off the picture of the video that still plays, so it is set as late as possible. */
    private static final long MODE_BEFORE_END_MILLISECONDS = 700;

    private static final Handler handler = new Handler(Looper.getMainLooper());
    private static final Runnable checkRunnable = ContinueStuckTrackPatch::check;
    private static final Runnable modeRunnable = ContinueStuckTrackPatch::prepareMode;

    /** Null if no track is about to end. */
    @Nullable
    private static TrackEndWatch watch;
    private static boolean modeChanged;
    /** With the screen off the phone can sleep once the sound stops, and the check would not run. */
    @Nullable
    private static PowerManager.WakeLock wakeLock;

    private ContinueStuckTrackPatch() {
    }

    /**
     * Injection point. Called about every second while a track plays.
     */
    public static void onVideoTime(long position) {
        try {
            if (watch != null || !Settings.CONTINUE_STUCK_TRACK.get()) return;

            final long length = VideoInformation.getVideoLength();
            String id = VideoInformation.getVideoId();
            if (id.isEmpty() || !TrackEndWatch.isNearEnd(position, length)) return;

            watch = new TrackEndWatch(id, length, SystemClock.elapsedRealtime());
            modeChanged = false;
            acquireWakeLock();
            handler.postDelayed(checkRunnable, CHECK_INTERVAL_MILLISECONDS);
            handler.postDelayed(modeRunnable, Math.max(0,
                    (long) ((length - position) / playbackSpeed()) - MODE_BEFORE_END_MILLISECONDS));
        } catch (Exception ex) {
            Logger.printException(() -> "onVideoTime failure", ex);
        }
    }

    private static void prepareMode() {
        try {
            TrackEndWatch current = watch;
            if (current == null || !current.videoId.equals(VideoInformation.getVideoId())
                    // Paused or sought back since the watch started.
                    || !TrackEndWatch.isNearEnd(VideoInformation.getVideoTime(), VideoInformation.getVideoLength())
                    || !isRunning(playbackState())
                    || staysOnCurrentTrack()) return;
            modeChanged = EnableAudioVideoSwitchPatch.prepareModeForNextSong();
        } catch (Exception ex) {
            Logger.printException(() -> "prepareMode failure", ex);
        }
    }

    private static void check() {
        try {
            TrackEndWatch current = watch;
            if (current == null) return;
            if (!current.videoId.equals(VideoInformation.getVideoId())) {
                // The next track started.
                stopWatch();
                return;
            }

            final long position = VideoInformation.getVideoTime();
            PlaybackState state = playbackState();
            Playback playback = isRunning(state) ? Playback.RUNNING : Playback.NOT_RUNNING;
            switch (current.check(position, playback, SystemClock.elapsedRealtime())) {
                case WAIT -> {
                }
                case STUCK -> continueQueue(current, position, state);
                case DONE -> {
                    // The same video goes on, such as after seeking back.
                    if (modeChanged) EnableAudioVideoSwitchPatch.restoreModeOfVideo();
                    stopWatch();
                    return;
                }
            }
            handler.postDelayed(checkRunnable, CHECK_INTERVAL_MILLISECONDS);
        } catch (Exception ex) {
            Logger.printException(() -> "check failure", ex);
            stopWatch();
        }
    }

    private static void continueQueue(TrackEndWatch current, long position, @Nullable PlaybackState state) {
        final boolean stays = staysOnCurrentTrack();
        final boolean hasNext = EnableAudioVideoSwitchPatch.hasNextTrack();
        final boolean skip = !stays && hasNext;
        Logger.printInfo(() -> "Stuck at the end of: " + current.videoId + ", position: " + position
                + ", length: " + VideoInformation.getVideoLength()
                + ", state: " + (state == null ? "none" : state.getState())
                + ", song mode: " + EnableAudioVideoSwitchPatch.isAudioModeOrNull()
                + ", song mode set for the next song: " + modeChanged
                + ", stays on track: " + stays + ", has next: " + hasNext
                + (skip ? ", skipping to the next track" : ", not skipping"));
        if (!skip) return;

        if (!modeChanged) modeChanged = EnableAudioVideoSwitchPatch.prepareModeForNextSong();
        MediaSessionPatch.skipToNext();
    }

    /**
     * @return If the track is meant to be played again, to be the last one, or plays on another device.
     */
    private static boolean staysOnCurrentTrack() {
        return CrossfadePatch.staysOnCurrentTrack() || LoopVideoPatch.isLoopActive()
                || CrossfadePatch.isAudioRoutedToCast();
    }

    @Nullable
    private static PlaybackState playbackState() {
        MediaController controller = MediaSessionPatch.getController();
        return controller == null ? null : controller.getPlaybackState();
    }

    private static float playbackSpeed() {
        PlaybackState state = playbackState();
        final float speed = state == null ? 1 : state.getPlaybackSpeed();
        return speed > 0 ? speed : 1;
    }

    /**
     * The app reports a track that ended as stopped. It also does after the user closed the player,
     * but then with a position of 0.
     */
    private static boolean isRunning(@Nullable PlaybackState state) {
        return MediaSessionPatch.isPlaying(state)
                || state != null && state.getState() == PlaybackState.STATE_STOPPED && state.getPosition() > 0;
    }

    private static void stopWatch() {
        watch = null;
        modeChanged = false;
        handler.removeCallbacks(checkRunnable);
        handler.removeCallbacks(modeRunnable);
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
    }

    private static void acquireWakeLock() {
        if (wakeLock == null) {
            Context context = Utils.getContext();
            if (context == null) return;
            wakeLock = context.getSystemService(PowerManager.class)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "morphe:track_end");
            wakeLock.setReferenceCounted(false);
        }
        wakeLock.acquire(TrackEndWatch.MAX_WATCH_MILLISECONDS + CHECK_INTERVAL_MILLISECONDS);
    }
}
