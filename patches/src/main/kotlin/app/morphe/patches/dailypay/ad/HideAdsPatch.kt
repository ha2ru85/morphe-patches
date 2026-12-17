/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.dailypay.ad

import app.morphe.patcher.patch.listApkEntries
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceFile
import app.morphe.patches.dailypay.shared.Constants.COMPATIBILITY_DAILY_PAY
import java.util.logging.Logger

/**
 * DAILY PAY is a Cordova app. Its ads are run by the app's JavaScript bundle, a file with a build
 * hash in its name such as `assets/www/assets/index-CauzJC_x.js`.
 */
private const val SCRIPTS_DIR = "assets/www/"

/**
 * Start of the function that starts the AdMob SDK and loads the banner, interstitial,
 * rewarded and app open ads. Matches `admobInit:async function(t,e){` and `async admobInit(t,e){`.
 */
internal val AD_INIT_START = Regex(
    """(?:admobInit\s*:\s*async\s+function\s*\([^)]*\)\s*\{|(?<=[{,])async\s+admobInit\s*\([^)]*\)\s*\{)"""
)

/**
 * The ad state object the app's code expects, with no ad in it. Code elsewhere reads
 * `window.ad.showTime` without checking that `window.ad` exists, and every ad show function
 * gives up when the ad it shows is missing.
 */
internal const val EMPTY_AD_STATE =
    "window.ad=window.ad||{loadTime:{},showTime:{},size:{},retryCnt:{},retryTimer:{}," +
            "isBannerDisplayed:!1,isBannerPending:!1,isStarted:!1};return !1;"

/**
 * Start of the function that waits up to two minutes for the ads to start, used to show the banner.
 */
internal val AD_WHEN_READY_START = Regex(
    """(?:admobWhenReady\s*:\s*(?:async\s+)?function\s*\([^)]*\)\s*\{|(?<=[{,])admobWhenReady\s*\([^)]*\)\s*\{)"""
)

internal const val AD_NEVER_READY = "return Promise.resolve(!1);"

/**
 * The paid check before the "watch an ad to continue" question that comes before a file export:
 * `app.store.state.isPayment?r():app.dialog.confirm(tt.t("watch-ad-to-continue"),...`.
 * Only this condition is changed, so the export starts without the question. The paid state itself
 * is not changed.
 */
internal val EXPORT_AD_QUESTION = Regex(
    """isPayment(\s*\?\s*\w+\(\)\s*:\s*[\w.]+\.dialog\.confirm\(\s*[\w.]+\.t\(\s*["']watch-ad-to-continue["'])"""
)

internal const val EXPORT_AD_QUESTION_REPLACEMENT = "isPayment||!0$1"

/**
 * Changes the app's script so no ad is loaded or shown.
 *
 * @return The changed script, or null if the script has no ad code.
 */
internal fun removeAdsFromScript(script: String): String? {
    if (!AD_INIT_START.containsMatchIn(script)) return null

    var result = AD_INIT_START.replace(script) { it.value + EMPTY_AD_STATE }
    result = AD_WHEN_READY_START.replace(result) { it.value + AD_NEVER_READY }
    result = EXPORT_AD_QUESTION.replace(result, EXPORT_AD_QUESTION_REPLACEMENT)
    return result
}

@Suppress("unused")
val hideAdsPatch = patch(
    name = "Hide ads",
    description = "Stops the banner, full screen and app open ads, and the ad question before a file export. " +
            "Features that unlock after watching an ad stay locked. Paid PRO features are not changed.",
) {
    compatibleWith(COMPATIBILITY_DAILY_PAY)

    execute {
        val logger = Logger.getLogger(this::class.java.name)

        val scripts = listApkEntries(SCRIPTS_DIR).filter { it.endsWith(".js") }

        val changed = scripts.filter { path ->
            val file = resourceFile(path)
            val script = file.readText(Charsets.UTF_8)
            val patched = removeAdsFromScript(script) ?: return@filter false

            if (!EXPORT_AD_QUESTION.containsMatchIn(script)) {
                logger.warning("The ad question before a file export was not found in $path")
            }
            if (!AD_WHEN_READY_START.containsMatchIn(script)) {
                logger.warning("The ad wait for the banner was not found in $path")
            }

            file.writeText(patched, Charsets.UTF_8)
            true
        }

        check(changed.isNotEmpty()) {
            "The ad code of DAILY PAY was not found in ${scripts.size} scripts under $SCRIPTS_DIR"
        }
    }
}
