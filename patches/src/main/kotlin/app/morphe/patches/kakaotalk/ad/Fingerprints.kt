/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.kakaotalk.ad

import app.morphe.patcher.Fingerprint

internal const val TALK_NATIVE_AD_PROVIDER_CLASS = "Lcom/kakao/adfit/ads/talk/TalkNativeAdProvider;"

/**
 * TalkNativeAdProvider.load(), part of the public API of the Kakao AdFit SDK.
 * It loads the Bizboard ads of the chat list and the friends tab.
 */
internal object TalkNativeAdLoadFingerprint : Fingerprint(
    definingClass = TALK_NATIVE_AD_PROVIDER_CLASS,
    name = "load",
    returnType = "V",
    parameters = listOf(),
)

/**
 * TalkNativeAdProvider.firstLoad().
 */
internal object TalkNativeAdFirstLoadFingerprint : Fingerprint(
    definingClass = TALK_NATIVE_AD_PROVIDER_CLASS,
    name = "firstLoad",
    returnType = "V",
    parameters = listOf(),
)

private const val CHAT_LIST_AD_HELPER_SOURCE = "ChatListAdHelper.kt"

/**
 * The suspend function of ChatListAdHelper that adds the Bizboard ad item to the top of the
 * chat list: `(controller, list, enabled, oldItem, onFeedback, onHide, onReport, continuation)`.
 * It returns a Boolean that tells whether the ad was added.
 */
internal object ChatListBizboardItemFingerprint : Fingerprint(
    returnType = "Ljava/lang/Object;",
    custom = { method, classDef ->
        classDef.sourceFile == CHAT_LIST_AD_HELPER_SOURCE &&
                method.parameterTypes.size == 8 &&
                method.parameterTypes[1].toString() == "Ljava/util/List;"
    }
)

/**
 * The suspend function of ChatListAdHelper that adds the global ad item to the top of the
 * chat list: `(context, list, int, tab, int, boolean, settings, String, continuation)`.
 * It returns a Boolean that tells whether the ad was added.
 */
internal object ChatListGlobalAdItemFingerprint : Fingerprint(
    returnType = "Ljava/lang/Object;",
    custom = { method, classDef ->
        classDef.sourceFile == CHAT_LIST_AD_HELPER_SOURCE &&
                method.parameterTypes.size == 9 &&
                method.parameterTypes[0].toString() == "Landroid/content/Context;" &&
                method.parameterTypes[1].toString() == "Ljava/util/List;"
    }
)
