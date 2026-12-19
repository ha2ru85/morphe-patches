/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.kakaotalk.ad

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.patch
import app.morphe.patches.kakaotalk.shared.Constants.COMPATIBILITY_KAKAOTALK

@Suppress("unused")
val hideBizboardAdsPatch = patch(
    name = "Hide Bizboard ads",
    description = "Stops the Bizboard ad banners from loading, such as the one at the top of the chat list " +
            "and the ones in the friends tab. Nothing else in the lists is changed.",
) {
    compatibleWith(COMPATIBILITY_KAKAOTALK)

    execute {
        // The ad provider never asks the ad server for an ad, so no ad is ready to show.
        listOf(TalkNativeAdLoadFingerprint, TalkNativeAdFirstLoadFingerprint).forEach {
            it.method.addInstructions(0, "return-void")
        }

        // The chat list never adds an ad item, even if an ad was loaded before.
        // The functions return a Boolean (ad added) as the result of a suspend function.
        listOf(ChatListBizboardItemFingerprint, ChatListGlobalAdItemFingerprint).forEach {
            it.method.addInstructions(
                0,
                """
                    sget-object p0, Ljava/lang/Boolean;->FALSE:Ljava/lang/Boolean;
                    return-object p0
                """
            )
        }
    }
}
