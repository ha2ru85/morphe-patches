/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches;

import app.morphe.extension.music.settings.Settings;
import app.morphe.extension.shared.Logger;

@SuppressWarnings("unused")
public final class DisableContinueWatchingPromptPatch {

    /**
     * Reason the app pauses with when it asks "Video paused. Continue watching?".
     */
    private static final int STOPPAGE_STILL_WATCHING_PROMPT = 43;

    private DisableContinueWatchingPromptPatch() {
    }

    /**
     * Injection point.
     *
     * @return True to ignore the pause. Any other pause, such as from the user, goes through.
     */
    public static boolean ignorePause(int reason) {
        if (reason != STOPPAGE_STILL_WATCHING_PROMPT
                || !Settings.DISABLE_CONTINUE_WATCHING_PROMPT.get()) return false;

        Logger.printDebug(() -> "Ignoring pause of the continue watching prompt");
        return true;
    }
}
