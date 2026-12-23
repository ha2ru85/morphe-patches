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
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.MotionEvent;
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
 * because the app shows its own button to leave full screen there. Back returns, and so does a tap on
 * the app's own button: the tap is kept from the app and full screen ends the same way as with back.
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
    /**
     * The app's own button to leave full screen sits at the bottom right corner, right of the duration.
     * A tapped view counts as that button if its center is this far right and down on the screen and it is
     * button sized, or if its view id name says full screen.
     */
    private static final float APP_EXIT_BUTTON_MIN_X_FRACTION = 0.85f;
    private static final float APP_EXIT_BUTTON_MIN_Y_FRACTION = 0.75f;
    private static final int APP_EXIT_BUTTON_MAX_SIZE_DP = 80;
    /**
     * How long after leaving full screen the app may not turn back to landscape by itself. When the app
     * leaves its own full screen it can put back the orientation it saw before, which is ours.
     */
    private static final long AFTER_EXIT_PORTRAIT_GUARD_MS = 3000;

    private static final Handler handler = new Handler(Looper.getMainLooper());

    private static WeakReference<Activity> activityRef = new WeakReference<>(null);
    private static WeakReference<Host> hostRef = new WeakReference<>(null);
    private static WeakReference<View> videoRef = new WeakReference<>(null);
    /** The window whose touches go through this patch first. */
    private static WeakReference<Window> interceptedWindowRef = new WeakReference<>(null);
    /** The app's own full screen button the current touch began on. */
    private static WeakReference<View> touchedAppButtonRef = new WeakReference<>(null);
    /** If the current touch began on the app's own full screen button and is kept from the app. */
    private static boolean keepingTouch;

    /** Main thread only. */
    private static boolean fullscreen;
    private static int savedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
    private static int savedCutoutMode = -1;
    private static int savedSystemUiVisibility;
    /** When full screen last ended, or 0. */
    private static long exitedAt;
    /** When song mode or no video was first seen in full screen, or 0. */
    private static long lostVideoSince;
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
            interceptTouches(activity.getWindow());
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

    // region The app's own button to leave full screen

    /**
     * Touches of the window are seen by this patch first. All go on to the app, except a tap on the
     * app's own button to leave full screen while in full screen.
     */
    private static void interceptTouches(Window window) {
        if (interceptedWindowRef.get() == window) return;
        WindowTouchInterceptor.install(window,
                (source, event) -> onWindowTouch(event), null);
        interceptedWindowRef = new WeakReference<>(window);
    }

    /**
     * A tap on the app's own button in full screen is kept from the app, which would also close its
     * player, and ends full screen the same way back does.
     *
     * @return If the touch is kept from the app.
     */
    private static boolean onWindowTouch(MotionEvent event) {
        try {
            final int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                View button = null;
                if (fullscreen) {
                    Host host = hostRef.get();
                    if (host != null) button = findAppExitButton(host, event.getRawX(), event.getRawY());
                }
                touchedAppButtonRef = new WeakReference<>(button);
                keepingTouch = button != null;
                return keepingTouch;
            }

            if (!keepingTouch) return false;
            // The app did not see this touch begin, so it gets none of it.

            if (action == MotionEvent.ACTION_UP) {
                keepingTouch = false;
                View button = touchedAppButtonRef.get();
                touchedAppButtonRef = new WeakReference<>(null);
                if (button != null && fullscreen && contains(button, event.getRawX(), event.getRawY())) {
                    Logger.printDebug(() -> "The app's own full screen button was tapped, leaving full screen");
                    handler.post(VideoFullscreenButtonPatch::exitFullscreen);
                }
            } else if (action == MotionEvent.ACTION_CANCEL) {
                keepingTouch = false;
                touchedAppButtonRef = new WeakReference<>(null);
            }
            return true;
        } catch (Exception ex) {
            Logger.printException(() -> "onWindowTouch failure", ex);
            return false;
        }
    }

    /**
     * @return The app's own button to leave full screen under the touch, or null.
     */
    @Nullable
    private static View findAppExitButton(Host host, float rawX, float rawY) {
        View root = host.getRootView();
        final int width = root.getWidth();
        final int height = root.getHeight();
        if (width == 0 || height == 0) return null;
        // The button is in the bottom right corner, so other touches need no search.
        if (rawX < width * APP_EXIT_BUTTON_MIN_X_FRACTION - Dim.dp(APP_EXIT_BUTTON_MAX_SIZE_DP)
                || rawY < height * APP_EXIT_BUTTON_MIN_Y_FRACTION - Dim.dp(APP_EXIT_BUTTON_MAX_SIZE_DP)) {
            return null;
        }

        View[] found = new View[1];
        findTappedClickable(root, host, rawX, rawY, found);
        View view = found[0];
        if (view == null) return null;

        if (nameSaysFullscreen(view)) return view;

        Rect rect = new Rect();
        if (!view.getGlobalVisibleRect(rect)) return null;
        final int maxSize = Dim.dp(APP_EXIT_BUTTON_MAX_SIZE_DP);
        if (rect.width() > maxSize || rect.height() > maxSize) return null;
        if (rect.centerX() < width * APP_EXIT_BUTTON_MIN_X_FRACTION) return null;
        if (rect.centerY() < height * APP_EXIT_BUTTON_MIN_Y_FRACTION) return null;
        return view;
    }

    /**
     * Finds the deepest shown clickable view under the point, the last drawn one first.
     */
    private static void findTappedClickable(View view, Host host, float rawX, float rawY, View[] found) {
        if (view == host || !view.isShown() || !contains(view, rawX, rawY)) return;

        if (view instanceof ViewGroup group) {
            for (int i = group.getChildCount() - 1; i >= 0; i--) {
                findTappedClickable(group.getChildAt(i), host, rawX, rawY, found);
                if (found[0] != null) return;
            }
        }
        if (view.isEnabled() && (view.isClickable() || view.hasOnClickListeners())) found[0] = view;
    }

    private static boolean contains(View view, float rawX, float rawY) {
        Rect rect = new Rect();
        if (!view.getGlobalVisibleRect(rect)) return false;
        // Global rects are in window coordinates, which are screen coordinates in full screen.
        int[] location = new int[2];
        view.getRootView().getLocationOnScreen(location);
        rect.offset(location[0], location[1]);
        return rect.contains((int) rawX, (int) rawY);
    }

    private static boolean nameSaysFullscreen(View view) {
        final int id = view.getId();
        if (id == View.NO_ID) return false;
        try {
            final String name = view.getResources().getResourceEntryName(id).toLowerCase(Locale.ROOT);
            return name.contains("fullscreen") || name.contains("full_screen");
        } catch (Resources.NotFoundException ex) {
            return false;
        }
    }

    // endregion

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
            OnBackInvokedCallback callback = VideoFullscreenButtonPatch::exitFullscreen;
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
                    exitFullscreen();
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
