/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.music.misc.vpn

import app.morphe.patcher.patch.listApkEntries
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceFile
import app.morphe.patcher.patch.resourceXml
import app.morphe.patches.music.misc.proxy.networkProxyPatch
import app.morphe.patches.music.misc.settings.PreferenceScreen
import app.morphe.patches.music.misc.settings.settingsPatch
import app.morphe.patches.music.shared.Constants.COMPATIBILITY_YOUTUBE_MUSIC
import app.morphe.patches.shared.misc.settings.preference.InputType
import app.morphe.patches.shared.misc.settings.preference.ListPreference
import app.morphe.patches.shared.misc.settings.preference.NonInteractivePreference
import app.morphe.patches.shared.misc.settings.preference.PreferenceScreenPreference
import app.morphe.patches.shared.misc.settings.preference.SwitchPreference
import app.morphe.patches.shared.misc.settings.preference.TextPreference
import app.morphe.util.inputStreamFromBundledResource

// The helper program, built from native/protonwg by the build and bundled with the patches.
private const val BUNDLE = "protonwg"
private const val HELPER = "libprotonwg.so"

/**
 * ABIs the helper is built for. armeabi-v7a and x86_64 need the Android NDK to build, so they are
 * added only when the build found them.
 */
private val HELPER_ABIS = listOf("arm64-v8a", "armeabi-v7a", "x86_64")

@Suppress("unused")
val builtInVpnPatch = patch(
    name = "Built-in VPN",
    description = "Adds a WireGuard VPN that runs inside the app, using Proton's WireGuard code. " +
            "Only this app's network requests go through it, with no system VPN or VPN permission. " +
            "Pick or paste a WireGuard configuration file, for example one from your Proton VPN account, in the settings.",
    default = false
) {
    dependsOn(
        settingsPatch,
        // Requests reach the tunnel through the Cronet proxy hooks of this patch.
        networkProxyPatch,
    )

    compatibleWith(COMPATIBILITY_YOUTUBE_MUSIC)

    execute {
        val appAbis = listApkEntries("lib/").mapNotNullTo(mutableSetOf()) { path ->
            path.split('/').getOrNull(1)
        }
        // An app with no native libraries runs on any ABI, so it gets every helper there is.
        val targetAbis = if (appAbis.isEmpty()) HELPER_ABIS else HELPER_ABIS.filter { it in appAbis }

        val added = targetAbis.filter { abi ->
            val path = "lib/$abi/$HELPER"
            val input = inputStreamFromBundledResource(BUNDLE, path) ?: return@filter false
            val file = resourceFile(path, copy = false)
            file.parentFile.mkdirs()
            input.use { file.outputStream().use(it::copyTo) }
            true
        }
        check(added.isNotEmpty()) {
            "The Built-in VPN helper is not built for any ABI of this app ($appAbis)"
        }

        // The helper is a program, not a library. Android runs programs only from the app's native
        // library directory, so the libraries must be extracted there instead of mapped from the APK.
        resourceXml("AndroidManifest.xml").use { manifest ->
            manifest.elements("application").first()
                .setAttribute("android:extractNativeLibs", "true")
        }

        PreferenceScreen.MISC.addPreferences(
            PreferenceScreenPreference(
                key = "morphe_vpn_screen",
                sorting = PreferenceScreenPreference.Sorting.UNSORTED,
                preferences = setOf(
                    SwitchPreference("morphe_vpn_enabled", summary = true),
                    NonInteractivePreference(
                        key = "morphe_vpn_status",
                        tag = "app.morphe.extension.shared.settings.preference.VpnStatusPreference",
                        selectable = true,
                    ),
                    NonInteractivePreference(
                        key = "morphe_vpn_config_file",
                        tag = "app.morphe.extension.shared.settings.preference.VpnConfigFilePreference",
                        selectable = true,
                    ),
                    TextPreference("morphe_vpn_config", inputType = InputType.TEXT_MULTI_LINE),
                    ListPreference("morphe_vpn_transport"),
                )
            )
        )
    }
}
