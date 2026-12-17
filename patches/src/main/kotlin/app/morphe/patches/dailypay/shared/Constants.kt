/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.dailypay.shared

import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility

internal object Constants {
    val COMPATIBILITY_DAILY_PAY = Compatibility(
        name = "DAILY PAY",
        packageName = "kr.co.yjteam.dailypay",
        apkFileType = ApkFileType.APKS,
        signatures = setOf(
            "3e51c9294f864a24279c37aa0c6ab9cdd053514f2d428c3f008f3086a970108d"
        ),
        targets = listOf(
            AppTarget(
                version = "7.3.1",
                minSdk = 27
            )
        )
    )
}
