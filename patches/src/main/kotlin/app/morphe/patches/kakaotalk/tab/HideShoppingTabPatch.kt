/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.kakaotalk.tab

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.patch
import app.morphe.patches.kakaotalk.shared.Constants.COMPATIBILITY_KAKAOTALK
import app.morphe.patches.kakaotalk.shared.addListFilterMethod

@Suppress("unused")
val hideShoppingTabPatch = patch(
    name = "Hide Shopping tab",
    description = "Removes the Shopping tab from the bottom bar. If the app last showed the Shopping tab, " +
            "it opens on another tab.",
) {
    compatibleWith(COMPATIBILITY_KAKAOTALK)

    execute {
        MainTabsModelLambdaFingerprint.method.apply {
            // The tabs are entries of the MainTab enum. The Shopping tab is the entry named Shopping.
            val filter = addListFilterMethod(
                definingClass,
                "patch_hideShoppingTab",
                """
                    instance-of v3, v2, Ljava/lang/Enum;
                    if-eqz v3, :keep
                    move-object v3, v2
                    check-cast v3, Ljava/lang/Enum;
                    invoke-virtual { v3 }, Ljava/lang/Enum;->name()Ljava/lang/String;
                    move-result-object v3
                    const-string v4, "Shopping"
                    invoke-virtual { v4, v3 }, Ljava/lang/String;->equals(Ljava/lang/Object;)Z
                    move-result v4
                    if-eqz v4, :keep
                """
            )

            // p2 is the list of tabs.
            addInstructions(
                0,
                """
                    check-cast p2, Ljava/util/List;
                    invoke-static { p2 }, $filter
                    move-result-object p2
                """
            )
        }
    }
}
