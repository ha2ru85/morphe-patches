/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.music.interaction.continuewatching

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patches.music.interaction.crossfade.PauseVideoFingerprint
import app.morphe.patches.music.misc.extension.sharedExtensionPatch
import app.morphe.patches.music.misc.settings.PreferenceScreen
import app.morphe.patches.music.misc.settings.settingsPatch
import app.morphe.patches.music.shared.Constants.COMPATIBILITY_YOUTUBE_MUSIC
import app.morphe.patches.shared.misc.settings.preference.SwitchPreference

private const val EXTENSION_CLASS =
    "Lapp/morphe/extension/music/patches/DisableContinueWatchingPromptPatch;"

private lateinit var pauseVideoMethod: MutableMethod

@Suppress("unused")
val disableContinueWatchingPromptPatch = patch(
    name = "Disable continue watching prompt",
    description = "Adds an option to keep playing instead of pausing with a " +
            "\"Continue watching?\" prompt after a period of inactivity.",
) {
    dependsOn(
        sharedExtensionPatch,
        settingsPatch,
    )

    compatibleWith(COMPATIBILITY_YOUTUBE_MUSIC)

    execute {
        PreferenceScreen.PLAYER_PLAYBACK.addPreferences(
            SwitchPreference("morphe_music_disable_continue_watching_prompt", summary = true)
        )

        pauseVideoMethod = PauseVideoFingerprint.method
    }

    // Added last, so it runs before the hook of the Crossfade patch. Otherwise a pause that is
    // ignored here would already have faded the volume out.
    finalize {
        pauseVideoMethod.addInstructions(
            0,
            """
                invoke-static { p1 }, $EXTENSION_CLASS->ignorePause(I)Z
                move-result v0
                if-eqz v0, :continue
                return-void
                :continue
                nop
            """
        )
    }
}
