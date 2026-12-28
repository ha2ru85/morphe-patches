/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches/pull/3580
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches;

import app.morphe.extension.music.settings.Settings;

@SuppressWarnings("unused")
public final class DisableContinueWatchingPromptPatch {

    private DisableContinueWatchingPromptPatch() {
    }

    /**
     * Injection point.
     *
     * @param comparison Result of comparing the time since the last user interaction with the
     *                   inactivity limit. Positive when the limit has been exceeded.
     */
    public static int adjustInactivityComparison(int comparison) {
        return Settings.DISABLE_CONTINUE_WATCHING_PROMPT.get() ? -1 : comparison;
    }
}
