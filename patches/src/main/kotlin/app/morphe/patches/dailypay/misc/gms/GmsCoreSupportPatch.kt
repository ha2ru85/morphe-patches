package app.morphe.patches.dailypay.misc.gms

import app.morphe.patcher.StringComparisonType
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.replaceStrings
import app.morphe.patcher.patch.resourceXml
import app.morphe.patcher.string
import app.morphe.patcher.util.returnEarly
import app.morphe.patches.dailypay.shared.Constants.COMPATIBILITY_DAILY_PAY
import app.morphe.patches.shared.misc.gms.GooglePlayUtilityFingerprint
import app.morphe.patches.shared.misc.gms.ServiceCheckFingerprint

private const val DAILY_PAY_PACKAGE_NAME = "kr.co.yjteam.dailypay"

/**
 * SHA-1 of the original DAILY PAY signing certificate, as hex.
 */
private const val DAILY_PAY_PACKAGE_SIGNATURE = "838ec2c270f8ca934e03b4894f4c15b6a4a4f3fd"

private const val GMS_CORE_VENDOR_GROUP_ID = "app.revanced"
private const val GMS_CORE_PACKAGE_NAME = "$GMS_CORE_VENDOR_GROUP_ID.android.gms"

/**
 * The Google Play services intent actions that DAILY PAY uses for
 * Google sign-in and Google Drive authorization.
 */
private val ACTIONS = setOf(
    "com.google.android.gms.auth.GOOGLE_SIGN_IN",
    "com.google.android.gms.auth.api.credentials.service.START",
    "com.google.android.gms.auth.api.identity.service.authorization.START",
    "com.google.android.gms.auth.api.identity.service.signin.START",
    "com.google.android.gms.auth.api.signin.service.START",
    "com.google.android.gms.auth.service.START",
    "com.google.android.gms.common.telemetry.service.START",
    "com.google.android.gms.signin.service.START",
)

private val AUTHORITIES = setOf(
    "com.google.android.gms.auth.accounts",
    "com.google.android.gms.chimera",
    "com.google.android.gms.phenotype",
)

/**
 * Makes Google sign-in and Google Drive backup work after the app is patched,
 * by talking to MicroG RE instead of Google Play services.
 *
 * Google only accepts sign-in requests from the app with its original signature,
 * so MicroG RE is told to present the original package name and signature.
 * The package name is kept, so the patched app installs over an earlier patched install.
 */
@Suppress("unused")
val gmsCoreSupportPatch = patch(
    name = "GmsCore support",
    description = "Makes Google sign-in and Google Drive backup work with MicroG RE " +
            "instead of Google Play services. MicroG RE must be installed.",
    default = false,
) {
    compatibleWith(COMPATIBILITY_DAILY_PAY)

    execute {
        // Both checks look for the Play services package, so resolve them before the strings change.
        // Report Play services as available, since MicroG RE is not signed by Google.
        GooglePlayUtilityFingerprint.method.returnEarly(0)
        // Do not show the "Google Play Services not available" error.
        ServiceCheckFingerprint.method.returnEarly()

        val exactReplacements = listOf(
            "com.google" to GMS_CORE_VENDOR_GROUP_ID,
            "com.google.android.gms" to GMS_CORE_PACKAGE_NAME,
        ) + (ACTIONS + AUTHORITIES).map { fromString ->
            fromString to fromString.replace("com.google", GMS_CORE_VENDOR_GROUP_ID)
        }

        replaceStrings(exactReplacements.map { (fromString, toString) -> string(fromString) to toString })

        replaceStrings(string("content://", StringComparisonType.STARTS_WITH)) { _, _, value ->
            AUTHORITIES.firstOrNull { value.startsWith("content://$it") }?.let { authority ->
                value.replace(
                    "content://$authority",
                    "content://${authority.replace("com.google", GMS_CORE_VENDOR_GROUP_ID)}",
                )
            }
        }

        resourceXml("AndroidManifest.xml").use { manifest ->
            val application = manifest.elements("application").first()

            // MicroG RE reads these to sign in as the original app.
            application.appendChild("meta-data") {
                setAttribute("android:name", "$GMS_CORE_PACKAGE_NAME.SPOOFED_PACKAGE_NAME")
                setAttribute("android:value", DAILY_PAY_PACKAGE_NAME)
            }
            application.appendChild("meta-data") {
                setAttribute("android:name", "$GMS_CORE_PACKAGE_NAME.SPOOFED_PACKAGE_SIGNATURE")
                setAttribute("android:value", DAILY_PAY_PACKAGE_SIGNATURE)
            }
            application.appendChild("meta-data") {
                setAttribute("android:name", "$GMS_CORE_VENDOR_GROUP_ID.MICROG_PACKAGE_NAME")
                setAttribute("android:value", GMS_CORE_PACKAGE_NAME)
            }

            // Android 11 and later hide other apps unless the manifest asks to see them.
            val queries = manifest.elements("queries").firstOrNull()
                ?: manifest.root.appendChild("queries")
            queries.appendChild("package") {
                setAttribute("android:name", GMS_CORE_PACKAGE_NAME)
            }
        }
    }
}
