package dev.zanderp.opencfmoto

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.ContextCompat

/**
 * Readiness checks for the guided setup ([SetupActivity]).
 *
 * Some prerequisites are programmatically detectable (is Android Auto installed, are runtime
 * permissions granted); others are not (Android Auto "developer mode" + unknown head-unit
 * projection is buried in Gearhead's own settings with no public API), so for those we can only
 * deep-link the user to the right screen and explain what to toggle.
 */
object SetupHelper {
    const val GEARHEAD_PACKAGE = "com.google.android.projection.gearhead"
    const val PLAY_SERVICES_PACKAGE = "com.google.android.gms"

    fun isAndroidAutoInstalled(ctx: Context): Boolean = packageInstalled(ctx, GEARHEAD_PACKAGE)

    fun isPlayServicesPresent(ctx: Context): Boolean = packageInstalled(ctx, PLAY_SERVICES_PACKAGE)

    private fun packageInstalled(ctx: Context, pkg: String): Boolean = try {
        ctx.packageManager.getPackageInfo(pkg, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    } catch (_: Exception) {
        false
    }

    /** Permissions needed to join the bike and run the AA service (reconnect / auto-connect). */
    fun connectPermissions(): List<String> = buildList {
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    /** Camera is only required when scanning a new QR — not for Connect to a saved bike. */
    fun scanPermissions(): List<String> = listOf(Manifest.permission.CAMERA)

    /** Full first-run checklist (Setup screen). */
    fun requiredPermissions(): List<String> = (connectPermissions() + scanPermissions()).distinct()

    fun missingPermissions(ctx: Context): List<String> = requiredPermissions().filter {
        ContextCompat.checkSelfPermission(ctx, it) != PackageManager.PERMISSION_GRANTED
    }

    fun missingConnectPermissions(ctx: Context): List<String> = connectPermissions().filter {
        ContextCompat.checkSelfPermission(ctx, it) != PackageManager.PERMISSION_GRANTED
    }

    fun missingScanPermissions(ctx: Context): List<String> = scanPermissions().filter {
        ContextCompat.checkSelfPermission(ctx, it) != PackageManager.PERMISSION_GRANTED
    }

    fun permissionsGranted(ctx: Context): Boolean = missingPermissions(ctx).isEmpty()

    /** Bluetooth (handlebar buttons, BLE wake, clock) and nearby Wi‑Fi (Wi‑Fi Direct dashes). */
    fun nearbyPermissions(): List<String> = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_CONNECT)
            add(Manifest.permission.BLUETOOTH_SCAN)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.NEARBY_WIFI_DEVICES)
        }
    }

    /**
     * Everything the guided first run asks for in one prompt, so riders aren't interrupted later.
     * Coarse location rides along with fine: Android 12+ ignores a fine-only request.
     */
    fun onboardingPermissions(): List<String> = buildList {
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        add(Manifest.permission.ACCESS_COARSE_LOCATION)
        addAll(requiredPermissions())
        addAll(nearbyPermissions())
        add(Manifest.permission.RECORD_AUDIO)
    }.distinct()

    fun isGranted(ctx: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(ctx, permission) == PackageManager.PERMISSION_GRANTED

    /** Android Auto settings if installed, else its Play Store page. */
    fun openAndroidAuto(activity: Activity) {
        if (isAndroidAutoInstalled(activity)) {
            openAndroidAutoSettings(activity)
            return
        }
        val market = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$GEARHEAD_PACKAGE"))
        try {
            activity.startActivity(market)
        } catch (_: Exception) {
            try {
                activity.startActivity(
                    Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("https://play.google.com/store/apps/details?id=$GEARHEAD_PACKAGE"),
                    ),
                )
            } catch (_: Exception) {
                Toast.makeText(activity, R.string.setup_play_store_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun openAndroidAutoSettings(activity: Activity) {
        try {
            activity.startActivity(
                Intent("android.settings.ANDROID_AUTO_SETTINGS").setPackage(GEARHEAD_PACKAGE),
            )
        } catch (_: Exception) {
            try {
                activity.startActivity(
                    Intent(Intent.ACTION_MAIN).setClassName(
                        GEARHEAD_PACKAGE,
                        "com.google.android.projection.gearhead.companion.settings.DefaultSettingsActivity",
                    ),
                )
            } catch (_: Exception) {
                Toast.makeText(activity, R.string.setup_android_auto_settings_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun openAppSettings(activity: Activity) {
        try {
            activity.startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", activity.packageName, null),
                ),
            )
        } catch (_: Exception) {
            Toast.makeText(activity, R.string.main_settings_failed, Toast.LENGTH_SHORT).show()
        }
    }

    /** Deep-link to "Display over other apps" for this app (overlay = seamless auto-resume). */
    fun requestOverlayPermission(activity: Activity) {
        if (canAutoResume(activity)) return
        try {
            activity.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.fromParts("package", activity.packageName, null),
                ),
            )
            Toast.makeText(activity, R.string.setup_overlay_for_seamless_resume, Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
            try {
                activity.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            } catch (_: Exception) {
                Toast.makeText(activity, R.string.setup_overlay_permission_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * "Display over other apps" (overlay) is granted. Not required for normal use, but it exempts the
     * app from Android's background-activity-launch limits, so [AndroidAutoService] can relaunch Google
     * Android Auto by itself after a long outage — a fully seamless auto-resume with the phone stowed.
     * Without it, resume falls back to a tap-to-resume notification.
     */
    fun canAutoResume(ctx: Context): Boolean = Settings.canDrawOverlays(ctx)

    /** Everything we can verify is in place. Head-unit mode can't be verified, so it isn't gated. */
    fun coreReady(ctx: Context): Boolean =
        isAndroidAutoInstalled(ctx) && isPlayServicesPresent(ctx) && permissionsGranted(ctx)
}
