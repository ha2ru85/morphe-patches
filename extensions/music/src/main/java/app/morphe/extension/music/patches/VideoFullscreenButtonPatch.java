/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches;

import static app.morphe.extension.shared.StringRef.str;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.res.Resources;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.OrientationEventListener;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import java.lang.ref.WeakReference;
import java.util.Locale;

import app.morphe.extension.music.settings.Settings;
import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.ui.Dim;
import app.morphe.extension.shared.ui.WindowTouchInterceptor;

/**
 * A button over the player video, shown only in video mode. It turns the video full screen:
 * the app is locked to landscape and the system bars are hidden. In full screen the button is hidden,
 * because the app shows its own button to leave full screen there. Back returns, and so does the app
 * leaving its full screen layout with its own button: the system bars come back or the video gets smaller.
 * In full screen only this patch gets back, which presses the app's own button, so the app does not also
 * close its player.
 */
@SuppressWarnings("unused")
public final class VideoFullscreenButtonPatch {

    private static final long CHECK_INTERVAL_MS = 400;
    /** Full rescans of the view tree, in checks. Between them, the last video view is reused while shown. */
    private static final int RESCAN_EVERY_CHECKS = 5;
    /**
     * How long song mode or a missing video must last before full screen ends. Longer than the
     * moment 'Prefer music videos' holds a song while it looks for its video, so the next video
     * of the queue keeps playing in full screen.
     */
    private static final long FULLSCREEN_LOST_VIDEO_EXIT_MS = 6000;

    private static final int BUTTON_SIZE_DP = 40;
    private static final int BUTTON_MARGIN_DP = 8;
    private static final int FULLSCREEN_BUTTON_MARGIN_DP = 20;
    /** The video must be this wide, relative to the screen, so the button is not shown on the miniplayer. */
    private static final float MIN_VIDEO_WIDTH_FRACTION = 0.6f;
    private static final int MIN_VIDEO_HEIGHT_DP = 80;
    /** In full screen the video fills at least this much of the screen width or height. */
    private static final float FULLSCREEN_VIDEO_FRACTION = 0.9f;
    /** In full screen the video is centered on the screen, give or take this much of its size. */
    private static final float FULLSCREEN_VIDEO_CENTER_FRACTION = 0.1f;
    /**
     * Checks in a row the app must look out of full screen before ours ends. The system bars count once
     * they stay shown, so a short flash of them does not end it.
     */
    private static final int LEFT_LAYOUT_CHECKS = 2;
    /**
     * How long after leaving full screen the app may not turn back to landscape by itself. When the app
     * leaves its own full screen it can put back the orientation it saw before, which is ours.
     */
    private static final long AFTER_EXIT_PORTRAIT_GUARD_MS = 3000;
    /**
     * How long back waits for the app to leave full screen after its own button was pressed for it.
     * Longer than seeing the app leave its full screen layout takes.
     */
    private static final long BACK_EXIT_FALLBACK_MS = 2500;

    private static final Handler handler = new Handler(Looper.getMainLooper());

    private static WeakReference<Activity> activityRef = new WeakReference<>(null);
    private static WeakReference<Host> hostRef = new WeakReference<>(null);
    private static WeakReference<View> videoRef = new WeakReference<>(null);
    /** The window whose touches and keys go through this patch first. */
    private static WeakReference<Window> interceptedWindowRef = new WeakReference<>(null);

    /** Main thread only. */
    private static boolean fullscreen;
    private static int savedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
    private static int savedCutoutMode = -1;
    private static int savedSystemUiVisibility;
    /** When song mode or no video was first seen in full screen, or 0. */
    private static long lostVideoSince;
    /** If the video filled the screen once in this full screen, so the app's full screen layout is known. */
    private static boolean videoFilledScreen;
    /** Checks in a row the app looked out of its full screen layout. */
    private static int leftLayoutChecks;
    /** When full screen last ended, or 0. */
    private static long exitedAt;
    /** If back pressed the app's own button and full screen has not ended yet. */
    private static boolean backExitPending;
    private static int checkCount;
    @Nullable
    private static Object backCallback;
    @Nullable
    private static OrientationEventListener orientationRestorer;

    private static final Runnable checkRunnable = new Runnable() {
        @Override
        public void run() {
            check();
            if (activityRef.get() != null) handler.postDelayed(this, CHECK_INTERVAL_MS);
        }
    };

    /** Back pressed the app's own button, but the app stayed in full screen: ours ends. */
    private static final Runnable backExitFallback = () -> {
        backExitPending = false;
        if (fullscreen) {
            Logger.printDebug(() -> "The app stayed in full screen after back, leaving it");
            exitFullscreen();
        }
    };

    /**
     * Corner of the video, or of the screen in full screen, where the button sits.
     * Left and right are as seen on the screen, also in right-to-left languages.
     */
    public enum ButtonPosition {
        BOTTOM_RIGHT(false, false),
        TOP_RIGHT(true, false),
        BOTTOM_LEFT(false, true),
        TOP_LEFT(true, true);

        final boolean top;
        final boolean left;

        ButtonPosition(boolean top, boolean left) {
            this.top = top;
            this.left = left;
        }
    }

    private VideoFullscreenButtonPatch() {
    }

    private static ButtonPosition buttonPosition() {
        try {
            ButtonPosition position = Settings.VIDEO_FULLSCREEN_BUTTON_POSITION.get();
            if (position != null) return position;
        } catch (Exception ex) {
            Logger.printException(() -> "buttonPosition failure", ex);
        }
        return ButtonPosition.BOTTOM_RIGHT;
    }

    /**
     * Injection point. Called at the start of the onCreate of the main activity.
     */
    public static void onActivityCreated(Activity activity) {
        try {
            // After onCreate, when the content view is set.
            handler.post(() -> install(activity));
        } catch (Exception ex) {
            Logger.printException(() -> "onActivityCreated failure", ex);
        }
    }

    private static void install(Activity activity) {
        try {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            ViewGroup content = activity.findViewById(android.R.id.content);
            if (content == null) return;

            Host old = hostRef.get();
            if (old != null && old.getParent() instanceof ViewGroup oldParent) {
                oldParent.removeView(old);
            }

            Host host = new Host(activity);
            content.addView(host, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            interceptBack(activity.getWindow());
            activityRef = new WeakReference<>(activity);
            hostRef = new WeakReference<>(host);
            videoRef = new WeakReference<>(null);

            // The activity was created again while in full screen.
            if (fullscreen) applyFullscreen(activity, host);

            handler.removeCallbacks(checkRunnable);
            handler.post(checkRunnable);
        } catch (Exception ex) {
            Logger.printException(() -> "install failure", ex);
        }
    }

    /**
     * Back of the window goes to this patch first, whichever view has the focus, so the app does not get
     * the back that leaves full screen.
     */
    private static void interceptBack(Window window) {
        if (interceptedWindowRef.get() == window) return;
        WindowTouchInterceptor.install(window, (source, event) -> false, (source, event) -> {
            if (!fullscreen || event.getKeyCode() != KeyEvent.KEYCODE_BACK) return false;
            if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) {
                handler.post(VideoFullscreenButtonPatch::onBackInFullscreen);
            }
            return true;
        });
        interceptedWindowRef = new WeakReference<>(window);
    }

    /**
     * Leaves full screen the way the app's own button does, which turns the app back properly. If that
     * button is not found, or the app stays in full screen, this patch leaves it alone.
     */
    private static void onBackInFullscreen() {
        if (!fullscreen || backExitPending) return;
        try {
            Host host = hostRef.get();
            View appButton = host == null ? null : findAppFullscreenButton(host);
            if (appButton != null && appButton.performClick()) {
                Logger.printDebug(() -> "Back pressed the app's own full screen button");
                backExitPending = true;
                handler.removeCallbacks(backExitFallback);
                handler.postDelayed(backExitFallback, BACK_EXIT_FALLBACK_MS);
                return;
            }
        } catch (Exception ex) {
            Logger.printException(() -> "onBackInFullscreen failure", ex);
        }
        exitFullscreen();
    }

    /**
     * @return The app's own full screen button, by the name of its view id, or null if there is none.
     */
    @Nullable
    private static View findAppFullscreenButton(Host host) {
        View[] found = new View[2]; // Shown, then any.
        findAppFullscreenButton(host.getRootView(), host, host.getResources(), found);
        return found[0] != null ? found[0] : found[1];
    }

    private static void findAppFullscreenButton(View view, Host host, Resources resources, View[] found) {
        if (view == host || found[0] != null) return;

        final int id = view.getId();
        if (id != View.NO_ID && view.isEnabled() && view.hasOnClickListeners()) {
            String name = null;
            try {
                name = resources.getResourceEntryName(id);
            } catch (Resources.NotFoundException ignored) {
            }
            if (name != null) {
                final String lower = name.toLowerCase(Locale.ROOT);
                if (lower.contains("fullscreen") || lower.contains("full_screen")) {
                    if (view.isShown()) {
                        found[0] = view;
                        return;
                    }
                    if (found[1] == null) found[1] = view;
                }
            }
        }

        if (view instanceof ViewGroup group) {
            for (int i = 0, count = group.getChildCount(); i < count; i++) {
                findAppFullscreenButton(group.getChildAt(i), host, resources, found);
            }
        }
    }

    // region Showing the button

    private static void check() {
        try {
            Activity activity = activityRef.get();
            Host host = hostRef.get();
            if (activity == null || host == null || activity.isDestroyed()) {
                activityRef = new WeakReference<>(null);
                return;
            }

            if (!Settings.VIDEO_FULLSCREEN_BUTTON.get()) {
                if (fullscreen) exitFullscreen();
                host.setButtonShown(false);
                return;
            }

            // Nothing to do while the app is in the background.
            if (host.getWindowVisibility() != View.VISIBLE) return;

            View video = findVideo(host);
            // Unknown until the switch dispatcher is created, then the video surface decides alone.
            final boolean songMode = Boolean.TRUE.equals(EnableAudioVideoSwitchPatch.isAudioModeOrNull());
            final boolean videoPresent = !songMode && video != null && isVisible(video);

            if (fullscreen) {
                // The app asked for another orientation, such as with its own button to leave full screen.
                final int requested = activity.getRequestedOrientation();
                if (requested != ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE) {
                    Logger.printDebug(() -> "Leaving full screen, the app asked for orientation " + requested);
                    exitFullscreen();
                    return;
                }
                host.setButtonShown(false);

                // The app left its full screen layout, such as with its own button: the system bars are
                // shown again, or the video no longer fills the screen. Only once the screen has turned
                // and the video filled it, since the portrait player also fills the width.
                final boolean landscape = isLandscape(activity, host);
                final boolean videoFills = videoPresent && landscape && fillsScreen(video, host);
                if (videoFills) videoFilledScreen = true;
                final boolean barsShown = systemBarsShown(activity);
                if (videoFilledScreen && landscape && (barsShown || (videoPresent && !videoFills))) {
                    if (++leftLayoutChecks >= LEFT_LAYOUT_CHECKS) {
                        Logger.printDebug(() -> "Leaving full screen, the app left its full screen layout"
                                + " (bars shown: " + barsShown + ")");
                        exitFullscreen();
                        return;
                    }
                    // The bars stay as the app put them until the next check decides.
                    return;
                }
                leftLayoutChecks = 0;

                // Any size, as the landscape layout of the app decides it.
                if (videoPresent) {
                    lostVideoSince = 0;
                } else if (lostVideoSince == 0) {
                    lostVideoSince = System.currentTimeMillis();
                } else if (System.currentTimeMillis() - lostVideoSince > FULLSCREEN_LOST_VIDEO_EXIT_MS) {
                    Logger.printDebug(() -> "Leaving full screen, no video is shown");
                    exitFullscreen();
                    return;
                }
                // The app can show the bars again, such as after a dialog.
                hideSystemBars(activity);
                return;
            }

            // When the app leaves its own full screen it can turn back to the landscape that was ours.
            if (exitedAt != 0) {
                if (System.currentTimeMillis() - exitedAt > AFTER_EXIT_PORTRAIT_GUARD_MS) {
                    exitedAt = 0;
                } else if (activity.getRequestedOrientation() == ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE) {
                    Logger.printDebug(() -> "The app turned back to landscape after full screen, portrait again");
                    activity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
                }
            }

            final boolean videoShown = videoPresent && isLarge(video, host);
            host.setButtonShown(videoShown);
            if (videoShown) host.updatePosition();
        } catch (Exception ex) {
            Logger.printException(() -> "check failure", ex);
        }
    }

    /**
     * @return The largest shown video surface of the app, or null if there is none.
     */
    @Nullable
    private static View findVideo(Host host) {
        View last = videoRef.get();
        if (++checkCount % RESCAN_EVERY_CHECKS != 0 && last != null
                && last.isAttachedToWindow() && last.isShown()) {
            return last;
        }

        View root = host.getRootView();
        View[] best = new View[1];
        findVideo(root, host, best);
        videoRef = new WeakReference<>(best[0]);
        return best[0];
    }

    private static void findVideo(View view, Host host, View[] best) {
        if (view == host || view.getVisibility() != View.VISIBLE) return;

        if (view instanceof SurfaceView || view instanceof TextureView) {
            // Views added by patches, such as the animated artwork, are not the player video.
            if (!view.getClass().getName().startsWith("app.morphe.") && view.getWidth() > 0
                    && view.getHeight() > 0) {
                View current = best[0];
                if (current == null || area(view) > area(current)) best[0] = view;
            }
            return;
        }

        if (view instanceof ViewGroup group) {
            for (int i = 0, count = group.getChildCount(); i < count; i++) {
                findVideo(group.getChildAt(i), host, best);
            }
        }
    }

    private static long area(View view) {
        return (long) view.getWidth() * view.getHeight();
    }

    private static boolean isVisible(View video) {
        if (!video.isShown()) return false;

        float alpha = 1;
        for (View view = video; view != null; ) {
            alpha *= view.getAlpha();
            ViewParent parent = view.getParent();
            view = parent instanceof View parentView ? parentView : null;
        }
        return alpha >= 0.5f;
    }

    /**
     * @return If the video is the one of the full player, not of the miniplayer.
     */
    private static boolean isLarge(View video, Host host) {
        Rect visible = new Rect();
        if (!video.getGlobalVisibleRect(visible)) return false;
        return visible.width() >= host.getWidth() * MIN_VIDEO_WIDTH_FRACTION
                && visible.height() >= Dim.dp(MIN_VIDEO_HEIGHT_DP);
    }

    private static boolean isLandscape(Activity activity, Host host) {
        return activity.getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE
                && host.getWidth() > host.getHeight();
    }

    /**
     * @return If the video fills the screen width or height and is centered, as in the full screen layout
     * of the app. A layout with the video beside other views does not count.
     */
    private static boolean fillsScreen(View video, Host host) {
        Rect visible = new Rect();
        if (!video.getGlobalVisibleRect(visible)) return false;
        View root = host.getRootView();
        final int width = root.getWidth();
        final int height = root.getHeight();
        if (width == 0 || height == 0) return false;
        final boolean fills = visible.width() >= width * FULLSCREEN_VIDEO_FRACTION
                || visible.height() >= height * FULLSCREEN_VIDEO_FRACTION;
        final boolean centered = Math.abs(visible.centerX() - width / 2f) <= width * FULLSCREEN_VIDEO_CENTER_FRACTION
                && Math.abs(visible.centerY() - height / 2f) <= height * FULLSCREEN_VIDEO_CENTER_FRACTION;
        return fills && centered;
    }

    /**
     * @return If the app shows the status bar. Bars shown for a moment with a swipe do not count.
     */
    @SuppressWarnings("deprecation")
    private static boolean systemBarsShown(Activity activity) {
        View decorView = activity.getWindow().getDecorView();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsets insets = decorView.getRootWindowInsets();
            return insets != null && insets.isVisible(WindowInsets.Type.statusBars());
        }
        return (decorView.getSystemUiVisibility() & View.SYSTEM_UI_FLAG_FULLSCREEN) == 0;
    }

    // endregion

    // region Full screen

    private static void toggleFullscreen() {
        if (fullscreen) exitFullscreen();
        else enterFullscreen();
    }

    private static void enterFullscreen() {
        Activity activity = activityRef.get();
        Host host = hostRef.get();
        if (activity == null || host == null || fullscreen) return;
        try {
            stopOrientationRestorer();
            fullscreen = true;
            lostVideoSince = 0;
            videoFilledScreen = false;
            leftLayoutChecks = 0;
            exitedAt = 0;
            savedOrientation = activity.getRequestedOrientation();
            applyFullscreen(activity, host);
            Logger.printDebug(() -> "Entered full screen");
        } catch (Exception ex) {
            Logger.printException(() -> "enterFullscreen failure", ex);
        }
    }

    @SuppressLint("SourceLockedOrientationActivity")
    private static void applyFullscreen(Activity activity, Host host) {
        activity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);

        Window window = activity.getWindow();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            WindowManager.LayoutParams attributes = window.getAttributes();
            if (savedCutoutMode < 0) savedCutoutMode = attributes.layoutInDisplayCutoutMode;
            attributes.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            window.setAttributes(attributes);
        }
        savedSystemUiVisibility = window.getDecorView().getSystemUiVisibility();
        hideSystemBars(activity);

        if (Build.VERSION.SDK_INT >= 33) {
            backCallback = BackCallback.register(activity);
        }

        host.setFullscreenLook(true);
        // The app shows its own button to leave full screen, so ours is hidden to not cover it.
        host.setButtonShown(false);
        host.setFocusableInTouchMode(true);
        host.requestFocus();
    }

    private static void exitFullscreen() {
        if (!fullscreen) return;
        fullscreen = false;
        lostVideoSince = 0;
        videoFilledScreen = false;
        leftLayoutChecks = 0;
        backExitPending = false;
        handler.removeCallbacks(backExitFallback);
        try {
            Activity activity = activityRef.get();
            Host host = hostRef.get();
            if (host != null) {
                host.clearFocus();
                host.setFocusableInTouchMode(false);
                host.setFocusable(false);
                host.setFullscreenLook(false);
                host.setButtonShown(false);
            }
            if (activity == null) return;

            if (Build.VERSION.SDK_INT >= 33 && backCallback != null) {
                BackCallback.unregister(activity, backCallback);
            }
            backCallback = null;

            Window window = activity.getWindow();
            showSystemBars(activity);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && savedCutoutMode >= 0) {
                WindowManager.LayoutParams attributes = window.getAttributes();
                attributes.layoutInDisplayCutoutMode = savedCutoutMode;
                window.setAttributes(attributes);
            }
            savedCutoutMode = -1;

            // Portrait, then as before once the device is upright.
            restoreOrientation(activity);
            exitedAt = System.currentTimeMillis();
            Logger.printDebug(() -> "Left full screen");
            // The button comes back with the next check, if the video is shown.
            handler.removeCallbacks(checkRunnable);
            handler.postDelayed(checkRunnable, CHECK_INTERVAL_MS);
        } catch (Exception ex) {
            Logger.printException(() -> "exitFullscreen failure", ex);
        }
    }

    /**
     * Returns to portrait. If the app could rotate before, it may rotate again once the device is held upright,
     * so the app does not turn back to landscape while the device is still held sideways.
     */
    @SuppressLint("SourceLockedOrientationActivity")
    private static void restoreOrientation(Activity activity) {
        final int saved = savedOrientation;
        if (!followsSensor(saved)) {
            activity.setRequestedOrientation(saved);
            return;
        }

        activity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        stopOrientationRestorer();
        WeakReference<Activity> ref = new WeakReference<>(activity);
        OrientationEventListener listener = new OrientationEventListener(activity) {
            @Override
            public void onOrientationChanged(int degrees) {
                if (degrees == ORIENTATION_UNKNOWN) return;
                // Upright, give or take 30 degrees.
                if (degrees > 30 && degrees < 330) return;
                stopOrientationRestorer();
                Activity current = ref.get();
                if (current != null && !fullscreen && !current.isDestroyed()) {
                    current.setRequestedOrientation(saved);
                }
            }
        };
        if (listener.canDetectOrientation()) {
            orientationRestorer = listener;
            listener.enable();
        } else {
            activity.setRequestedOrientation(saved);
        }
    }

    private static boolean followsSensor(int orientation) {
        return switch (orientation) {
            case ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
                 ActivityInfo.SCREEN_ORIENTATION_USER,
                 ActivityInfo.SCREEN_ORIENTATION_SENSOR,
                 ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR,
                 ActivityInfo.SCREEN_ORIENTATION_FULL_USER -> true;
            default -> false;
        };
    }

    private static void stopOrientationRestorer() {
        OrientationEventListener listener = orientationRestorer;
        orientationRestorer = null;
        if (listener != null) listener.disable();
    }

    @SuppressWarnings("deprecation")
    private static void hideSystemBars(Activity activity) {
        View decorView = activity.getWindow().getDecorView();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController controller = decorView.getWindowInsetsController();
            if (controller != null) {
                WindowInsets insets = decorView.getRootWindowInsets();
                if (insets != null && !insets.isVisible(WindowInsets.Type.systemBars())) return;
                controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                controller.hide(WindowInsets.Type.systemBars());
                return;
            }
        }

        final int flags = View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
        final int current = decorView.getSystemUiVisibility();
        if ((current & flags) != flags) decorView.setSystemUiVisibility(current | flags);
    }

    @SuppressWarnings("deprecation")
    private static void showSystemBars(Activity activity) {
        View decorView = activity.getWindow().getDecorView();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController controller = decorView.getWindowInsetsController();
            if (controller != null) {
                controller.show(WindowInsets.Type.systemBars());
                return;
            }
        }
        decorView.setSystemUiVisibility(savedSystemUiVisibility);
    }

    // endregion

    /**
     * Back while in full screen, for apps that use predictive back. Other apps send the back key to the
     * focused view, see {@link Host#dispatchKeyEvent(KeyEvent)}.
     */
    @RequiresApi(33)
    private static final class BackCallback {
        static Object register(Activity activity) {
            OnBackInvokedCallback callback = VideoFullscreenButtonPatch::onBackInFullscreen;
            activity.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_OVERLAY, callback);
            return callback;
        }

        static void unregister(Activity activity, Object callback) {
            activity.getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback((OnBackInvokedCallback) callback);
        }
    }

    /**
     * Covers the app without taking its touches, and holds the button.
     */
    @SuppressLint("ViewConstructor")
    private static final class Host extends FrameLayout implements ViewTreeObserver.OnPreDrawListener {
        private final ButtonView button;
        private final Rect videoRect = new Rect();
        private final int[] hostLocation = new int[2];
        private final int[] videoLocation = new int[2];
        private boolean buttonShown;

        Host(Context context) {
            super(context);
            setClickable(false);
            setFocusable(false);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);

            button = new ButtonView(context);
            button.setVisibility(GONE);
            button.setOnClickListener(v -> toggleFullscreen());
            final int size = Dim.dp(BUTTON_SIZE_DP);
            addView(button, new LayoutParams(size, size));
            updateDescription();
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            getViewTreeObserver().addOnPreDrawListener(this);
        }

        @Override
        protected void onDetachedFromWindow() {
            getViewTreeObserver().removeOnPreDrawListener(this);
            super.onDetachedFromWindow();
        }

        @Override
        public boolean onPreDraw() {
            // Follows the video while the player is dragged or rotated.
            if (buttonShown) updatePosition();
            return true;
        }

        @Override
        public boolean dispatchKeyEvent(KeyEvent event) {
            if (fullscreen && event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
                if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) {
                    onBackInFullscreen();
                }
                return true;
            }
            return super.dispatchKeyEvent(event);
        }

        void setButtonShown(boolean shown) {
            if (shown == buttonShown) return;
            buttonShown = shown;
            button.animate().cancel();
            if (shown) {
                bringToFront();
                button.setAlpha(0);
                button.setVisibility(VISIBLE);
                button.animate().alpha(1).setDuration(150).start();
            } else {
                button.animate().alpha(0).setDuration(150)
                        .withEndAction(() -> {
                            if (!buttonShown) button.setVisibility(GONE);
                        }).start();
            }
        }

        void setFullscreenLook(boolean fullscreenLook) {
            button.setExitIcon(fullscreenLook);
            updateDescription();
            updatePosition();
        }

        private void updateDescription() {
            button.setContentDescription(str(fullscreen
                    ? "morphe_music_video_fullscreen_button_exit"
                    : "morphe_music_video_fullscreen_button_enter"));
        }

        /**
         * Puts the button at the chosen corner of the video, or of the screen in full screen.
         */
        void updatePosition() {
            final int width = getWidth();
            final int height = getHeight();
            final int size = button.getLayoutParams().width;
            if (width == 0 || height == 0) return;

            final ButtonPosition position = buttonPosition();
            // The area the button sits in a corner of: the screen in full screen, else the video.
            int areaLeft = 0;
            int areaTop = 0;
            int areaWidth = width;
            int areaHeight = height;
            int margin = Dim.dp(FULLSCREEN_BUTTON_MARGIN_DP);
            View video = videoRef.get();
            if (!fullscreen && video != null && video.isAttachedToWindow()) {
                getLocationInWindow(hostLocation);
                video.getLocationInWindow(videoLocation);
                videoRect.set(0, 0, video.getWidth(), video.getHeight());
                areaLeft = videoLocation[0] - hostLocation[0];
                areaTop = videoLocation[1] - hostLocation[1];
                areaWidth = videoRect.width();
                areaHeight = videoRect.height();
                margin = Dim.dp(BUTTON_MARGIN_DP);
            }
            float x = position.left
                    ? areaLeft + margin
                    : areaLeft + areaWidth - size - margin;
            float y = position.top
                    ? areaTop + margin
                    : areaTop + areaHeight - size - margin;
            x = Math.max(0, Math.min(x, width - size));
            y = Math.max(0, Math.min(y, height - size));
            if (button.getTranslationX() != x) button.setTranslationX(x);
            if (button.getTranslationY() != y) button.setTranslationY(y);
        }
    }

    /**
     * Round button with the full screen icon: four corners pointing out, or in to leave full screen.
     */
    private static final class ButtonView extends View {
        private final Paint background = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint icon = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private boolean exitIcon;

        ButtonView(Context context) {
            super(context);
            setClickable(true);
            background.setColor(0x80000000);
            icon.setColor(Color.WHITE);
            icon.setStyle(Paint.Style.STROKE);
            icon.setStrokeWidth(Dim.dp(2));
            icon.setStrokeCap(Paint.Cap.ROUND);
            icon.setStrokeJoin(Paint.Join.ROUND);
        }

        void setExitIcon(boolean exitIcon) {
            if (this.exitIcon == exitIcon) return;
            this.exitIcon = exitIcon;
            invalidate();
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            final float w = getWidth();
            final float h = getHeight();
            canvas.drawCircle(w / 2, h / 2, Math.min(w, h) / 2, background);

            // The icon square, half the button.
            final float half = Math.min(w, h) / 4;
            final float cx = w / 2;
            final float cy = h / 2;
            final float l = cx - half;
            final float t = cy - half;
            final float r = cx + half;
            final float b = cy + half;
            final float arm = half * 0.7f;

            path.reset();
            if (!exitIcon) {
                corner(l, t, arm, arm);
                corner(r, t, -arm, arm);
                corner(l, b, arm, -arm);
                corner(r, b, -arm, -arm);
            } else {
                // The corners point inward, bending at the inner points.
                corner(l + arm, t + arm, -arm, -arm);
                corner(r - arm, t + arm, arm, -arm);
                corner(l + arm, b - arm, -arm, arm);
                corner(r - arm, b - arm, arm, arm);
            }
            canvas.drawPath(path, icon);
        }

        /**
         * An L with its bend at (x, y), its arms going dx and dy.
         */
        private void corner(float x, float y, float dx, float dy) {
            path.moveTo(x + dx, y);
            path.lineTo(x, y);
            path.lineTo(x, y + dy);
        }
    }
}
