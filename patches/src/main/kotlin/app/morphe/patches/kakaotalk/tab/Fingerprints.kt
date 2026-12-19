/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.kakaotalk.tab

import app.morphe.patcher.Fingerprint

/**
 * The lambda of MainTabRepository that makes the main tabs model from
 * `(collector, List<MainTab> tabs, String lastTabKey, Boolean, continuation)`.
 * The tabs are the ones shown in the bottom bar.
 */
internal object MainTabsModelLambdaFingerprint : Fingerprint(
    name = "invoke",
    returnType = "Ljava/lang/Object;",
    parameters = List(5) { "Ljava/lang/Object;" },
    custom = { _, classDef ->
        classDef.sourceFile == "MainTabRepository.kt"
    }
)
