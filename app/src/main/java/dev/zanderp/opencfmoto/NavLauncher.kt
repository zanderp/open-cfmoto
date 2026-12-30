// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
// Ported from the ionutradu252/open-cfmoto fork.
package dev.zanderp.opencfmoto

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings

/**
 * Start Google Maps turn-by-turn to a destination. With Android Auto projecting, the route appears
 * on the dash — no interaction with a touchless dash needed.
 *
 * Shared by the "Navigate to…" box and by the handlebar [ButtonAction.NAV_1]/`2`/`3` actions. The
 * handlebar case starts an Activity while the app is in the background, which Android blocks by
 * default since 10 — see [canLaunchFromBackground].
 *
 * Prefer the maps/dir HTTPS link first: [google.navigation] often parks the full route UI on AA only
 * ("showing on car display"). maps/dir keeps the phone Maps screen populated and still hands
 * guidance to Android Auto when Maps is the AA nav app.
 */
object NavLauncher {

    private const val MAPS_PKG = "com.google.android.apps.maps"

    /**
     * Whether a nav action fired from the handlebars can actually start Maps. A foreground service
     * does NOT exempt us from the background-activity-launch block, so "Display over other apps"
     * (SYSTEM_ALERT_WINDOW) is a real requirement for the handlebar nav buttons. The in-app
     * "Navigate to…" box doesn't need it: we're on screen.
     */
    fun canLaunchFromBackground(context: Context): Boolean = Settings.canDrawOverlays(context)

    /** @return true if we handed the destination to a nav app. */
    fun navigate(context: Context, destination: String, log: (String) -> Unit): Boolean {
        val dest = destination.trim()
        if (dest.isEmpty()) {
            log("[NAV] no destination saved for that button — set one in Button mapping")
            return false
        }
        if (!canLaunchFromBackground(context)) {
            log("[NAV] warning: \"Display over other apps\" is off — Android may block this launch")
        }
        val enc = Uri.encode(dest)
        val intents = listOf(
            // Phone + AA: directions UI on the phone, navigate action also feeds Android Auto.
            Intent(
                Intent.ACTION_VIEW,
                Uri.parse(
                    "https://www.google.com/maps/dir/?api=1&destination=$enc" +
                        "&travelmode=driving&dir_action=navigate",
                ),
            ).setPackage(MAPS_PKG),
            Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=$enc&mode=d"))
                .setPackage(MAPS_PKG),
            Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=$enc")).setPackage(MAPS_PKG),
            Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=$enc")),
        )
        return startFirst(context, intents, dest, log)
    }

    /**
     * Navigate to lat/lng. Query is bare "lat,lon" (Maps ignores "lat,lon (Label)" and opens empty).
     * Label is only used in the geo: fallback as the pin title. [waypoints] (lat to lon) are the
     * stops on the way; only the maps/dir link carries them.
     */
    fun navigateLatLon(
        context: Context,
        lat: Double,
        lon: Double,
        label: String? = null,
        waypoints: List<Pair<Double, Double>> = emptyList(),
        log: (String) -> Unit,
    ): Boolean {
        val coord = String.format(java.util.Locale.US, "%.6f,%.6f", lat, lon)
        val via = if (waypoints.isEmpty()) {
            ""
        } else {
            "&waypoints=" + Uri.encode(
                waypoints.joinToString("|") { String.format(java.util.Locale.US, "%.6f,%.6f", it.first, it.second) },
            )
        }
        val pin = if (!label.isNullOrBlank()) {
            Uri.encode("$coord (${label.trim()})")
        } else {
            Uri.encode(coord)
        }
        val intents = listOf(
            Intent(
                Intent.ACTION_VIEW,
                Uri.parse(
                    "https://www.google.com/maps/dir/?api=1&destination=$coord$via" +
                        "&travelmode=driving&dir_action=navigate",
                ),
            ).setPackage(MAPS_PKG),
            Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=$coord&mode=d"))
                .setPackage(MAPS_PKG),
            Intent(Intent.ACTION_VIEW, Uri.parse("geo:$coord?q=$pin")).setPackage(MAPS_PKG),
            Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=$coord")),
        )
        return startFirst(context, intents, label?.takeIf { it.isNotBlank() } ?: coord, log)
    }

    /** The same route in Google Maps, to look at there; [from] null is where the phone is. */
    fun openInMaps(
        context: Context,
        from: Pair<Double, Double>?,
        stops: List<Pair<Double, Double>>,
        to: Pair<Double, Double>,
        log: (String) -> Unit,
    ): Boolean {
        fun at(p: Pair<Double, Double>) = String.format(java.util.Locale.US, "%.6f,%.6f", p.first, p.second)
        val link = Uri.parse("https://www.google.com/maps/dir/").buildUpon()
            .appendQueryParameter("api", "1")
            .appendQueryParameter("destination", at(to))
            .appendQueryParameter("travelmode", "driving")
        if (from != null) link.appendQueryParameter("origin", at(from))
        if (stops.isNotEmpty()) link.appendQueryParameter("waypoints", stops.joinToString("|", transform = ::at))
        val uri = link.build()
        // Without the app, the browser shows the same route.
        return startFirst(
            context,
            listOf(Intent(Intent.ACTION_VIEW, uri).setPackage(MAPS_PKG), Intent(Intent.ACTION_VIEW, uri)),
            "route", log,
        )
    }

    private fun startFirst(
        context: Context,
        intents: List<Intent>,
        label: String,
        log: (String) -> Unit,
    ): Boolean {
        for (intent in intents) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                log("[NAV] → navigating to \"$label\" — phone Maps + dash (AA)")
                return true
            } catch (_: Exception) { /* try next */ }
        }
        log("[NAV] navigation failed — is Google Maps installed?")
        return false
    }

    /** Send the user to the system page where "Display over other apps" can be granted. */
    fun overlayPermissionIntent(context: Context) =
        Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}"),
        )
}
