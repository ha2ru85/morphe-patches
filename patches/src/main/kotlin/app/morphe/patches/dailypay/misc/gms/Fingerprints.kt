package app.morphe.patches.dailypay.misc.gms

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.string
import com.android.tools.smali.dexlib2.AccessFlags

/**
 * GoogleApiAvailabilityLight.isGooglePlayServicesAvailable(Context, int).
 * In DAILY PAY it is an instance method, unlike in the Google apps.
 */
internal object PlayServicesAvailabilityFingerprint : Fingerprint(
    accessFlags = listOf(AccessFlags.PUBLIC),
    returnType = "I",
    parameters = listOf("Landroid/content/Context;", "I"),
    filters = listOf(
        string("MetadataValueReader"),
        string("This should never happen."),
        string("com.google.android.gms")
    )
)

/**
 * GooglePlayServicesUtil.ensurePlayServicesAvailable(Context).
 */
internal object PlayServicesServiceCheckFingerprint : Fingerprint(
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.STATIC),
    returnType = "V",
    parameters = listOf("Landroid/content/Context;"),
    strings = listOf("Google Play Services not available")
)
