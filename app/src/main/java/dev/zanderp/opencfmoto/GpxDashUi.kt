// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.Configuration
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import dev.zanderp.opencfmoto.aa.AaInput

/**
 * Shared Map / GPX dash chrome: binds [R.layout.presentation_gpx] for bike Presentation
 * or phone Dash-view preview (no bike required).
 */
class GpxDashUi(
    private val context: Context,
    private val root: View,
    private val log: (String) -> Unit,
    private val isAlive: () -> Boolean,
    /** True when this dash is projected to the bike HUD: hide the phone-only back/Hub chrome. */
    private val projected: Boolean = false,
    /**
     * End tapped by the rider: leave the map (the bike back to its own screen, the phone preview
     * back to the phone's map page). Null keeps the map up in free ride.
     */
    private val onRiderEnd: (() -> Unit)? = null,
) {
    private val main = Handler(Looper.getMainLooper())
    /** Dash text in the phone's language (the voice reads some of it too). */
    private fun tr(@androidx.annotation.StringRes id: Int, vararg args: Any?): String = context.getString(id, *args)
    private var dash: DashMapEngine? = null
    private var voice: GpxVoice? = null
    /** Display cutout / system bar insets — applied to chrome margins, not the map (edge-to-edge). */
    private var insetL = 0
    private var insetT = 0
    private var insetR = 0
    private var insetB = 0
    private var lastNavigating = false
    private var locationListener: LocationListener? = null
    private var locationManager: LocationManager? = null
    private var sensorManager: SensorManager? = null
    private var compassListener: SensorEventListener? = null
    private var released = false
    private val lapTimer = LapTimer()

    /**
     * Inflate-ready [root] must be [R.layout.presentation_gpx].
     * @return false if session/track invalid (caller should show a placeholder).
     */
    fun bind(): Boolean {
        if (!GpxSession.active) {
            log("[GPX] session inactive")
            return false
        }
        val mode = GpxSession.mode
        var track = GpxSession.trackFile?.let { f ->
            runCatching { GpxParser.parse(f) }.getOrElse { err ->
                log("[GPX] parse failed: $err"); null
            }
        }
        if (mode == GpxSession.Mode.GPX && track == null) {
            log("[GPX] no track")
            return false
        }
        var gpxOriented = mode != GpxSession.Mode.GPX

        val voiceLocal = GpxVoice(context).also { voice = it }
        var units = MapPrefs.units(context)
        var showNextStop = MapPrefs.showNextStop(context)
        var voiceOn = MapPrefs.voicePrompts(context)
        var autoFinish = MapPrefs.autoFinishOnArrive(context)
        var buildings3d = MapPrefs.buildings3d(context)
        var destArrivedSpoken = false
        var liveMode = mode
        var liveNav = track?.let { GpxNav(it) }
        var liveDest = GpxSession.destination
        /** Distance to dest when nav first got a GPS fix — blocks fake "Arrived" on reopen. */
        var navStartDistM: Double? = null
        var navEngageElapsedRealtime = if (mode == GpxSession.Mode.NAV_TO && GpxSession.navStartedAtMs > 0L) {
            android.os.SystemClock.elapsedRealtime()
        } else {
            0L
        }
        var lastLoc: Location? = null
        var osrmRequested = false
        var lastSpeedFetchMs = 0L
        var offRouteSinceMs = 0L
        var lastAutoRerouteMs = 0L
        /** Stops planned on the phone still ahead, in order; dropped once ridden past. */
        var remainingStops = GpxSession.stops.toMutableList()
        val statusColorNormal = 0xFFC8D0D8.toInt()
        val statusColorOff = 0xFFFF8A80.toInt()
        /** Handlebar focus hint: "end" | "go" | "default" (filled after focus nav arms). */
        var onChromeFocus: ((prefer: String) -> Unit)? = null

        root.setBackgroundColor(MapPrefs.chrome(context).color)
        // Map goes edge-to-edge; chrome cards get cutout margins so we don't leave a black strip.
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            insetL = bars.left
            insetT = bars.top
            insetR = bars.right
            insetB = bars.bottom
            v.setPadding(0, 0, 0, 0)
            adaptChromeLayout(lastNavigating)
            insets
        }
        ViewCompat.requestApplyInsets(root)
        root.findViewById<View>(R.id.gpx_hud_bottom)?.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) root.post { placeGauge() }
        }
        val mapHost = root.findViewById<FrameLayout>(R.id.gpx_map_host)
        val dashLocal = DashMapEngine(context, mapHost).also { dash = it }
        dashLocal.setBuildings3d(buildings3d)
        // Read at arm's length on the bike: a bigger arrow and pins, a thicker route than the phone's.
        dashLocal.setMarkerScale(1.3f)
        dashLocal.setLineScale(1.8f)
        dashLocal.onCreate(null)
        dashLocal.onResume()

        val titleView = root.findViewById<TextView>(R.id.gpx_title)
        val statusView = root.findViewById<TextView>(R.id.gpx_status)
        val nextView = root.findViewById<TextView>(R.id.gpx_next)
        val cueView = root.findViewById<TextView>(R.id.gpx_cue)
        val cueIcon = root.findViewById<ImageView>(R.id.gpx_cue_icon)
        val cueDist = root.findViewById<TextView>(R.id.gpx_cue_dist)
        val maneuverRow = root.findViewById<View>(R.id.gpx_maneuver_row)
        val laneView = root.findViewById<TextView>(R.id.gpx_lane)
        val lSpeed = root.findViewById<TextView>(R.id.gpx_l_speed)
        val lAlt = root.findViewById<TextView>(R.id.gpx_l_alt)
        val lLimit = root.findViewById<TextView>(R.id.gpx_l_limit)
        val wSpeed = root.findViewById<TextView>(R.id.gpx_w_speed)
        val wTime = root.findViewById<TextView>(R.id.gpx_w_time)
        val wLeft = root.findViewById<TextView>(R.id.gpx_w_left)
        val wEta = root.findViewById<TextView>(R.id.gpx_w_eta)
        val wAlt = root.findViewById<TextView>(R.id.gpx_w_alt)
        val wLimit = root.findViewById<TextView>(R.id.gpx_w_limit)

        fun altitudeText(progAlt: Double?, loc: Location): String = when {
            progAlt != null -> GpxNav.formatAltitude(progAlt, units)
            loc.hasAltitude() -> GpxNav.formatAltitude(loc.altitude, units)
            else -> "—"
        }
        val rideStats = GpxRideStats()

        fun applyUnitLabels() {
            lSpeed.text = GpxNav.speedUnitLabel(units)
            lAlt.text = tr(if (units == MapUnits.IMPERIAL) R.string.dash_alt_ft else R.string.dash_alt_m)
            lLimit.text = tr(if (units == MapUnits.IMPERIAL) R.string.dash_limit_mph else R.string.dash_limit)
            root.findViewById<TextView>(R.id.gpx_chip_speed_unit)?.text = GpxNav.speedUnitLabel(units)
        }
        fun applyMapTheme() {
            dashLocal.applyTheme(NightPrefs.isNightNow(context))
            dashLocal.setBuildings3d(buildings3d)
        }
        fun refreshTitle() {
            val nav = liveNav
            titleView.text = when (liveMode) {
                GpxSession.Mode.FREE_RIDE -> tr(R.string.dash_free_ride)
                GpxSession.Mode.NAV_TO -> "→ ${liveDest?.name ?: GpxSession.trackName}"
                GpxSession.Mode.GPX -> buildString {
                    append(GpxSession.trackName)
                    if (nav != null && nav.totalM > 0) {
                        append(" · ").append(GpxNav.formatDistance(nav.totalM, units))
                    }
                    if (nav != null && nav.hasElevation) {
                        append(" · ").append(GpxNav.formatAscent(nav.totalAscentM, units))
                    }
                }
            }
        }
        fun collectPins(): List<MapPlace> {
            val out = ArrayList<MapPlace>()
            // Always read MapPlaces live so Clear/Delete from hub updates without map restart.
            MapPlaces.home(context)?.let { out.add(it) }
            MapPlaces.parked(context)?.let { out.add(it) }
            out.addAll(MapPlaces.markers(context))
            out.addAll(MapPlaces.favorites(context))
            track?.waypoints?.forEach { w ->
                out.add(MapPlace(w.name ?: tr(R.string.dash_waypoint), w.lat, w.lon, "wpt"))
            }
            // Corridor / session-only overlays. Skip stale MapPlaces snapshots
            // (older builds stuffed home/parked/markers into overlayPlaces).
            for (p in GpxSession.overlayPlaces) {
                if (p.category == "home" || p.category == "pin") continue
                if (p.name == "Parked" || p.name == tr(R.string.dash_parked) || p.subtitle.contains("Parked", ignoreCase = true)) continue
                out.add(p)
            }
            lapTimer.gate?.let { out.add(MapPlace(tr(R.string.dash_lap_gate), it.lat, it.lon, "lap")) }
            out.addAll(remainingStops)
            return out.distinctBy { "${"%.5f".format(it.lat)},${"%.5f".format(it.lon)}|${it.name}" }
        }
        var seenPlacesRev = MapPlaces.revision
        fun refreshPins() {
            seenPlacesRev = MapPlaces.revision
            dashLocal.setPins(collectPins())
            dashLocal.setDestination(liveDest)
        }
        // Reassigned after showIdle exists so hub Clear/Delete updates the open map live.
        var syncPlacesIfChanged: () -> Unit = {
            if (MapPlaces.revision != seenPlacesRev) refreshPins()
        }
        /** Closer chase on the bike HUD (Waze-like); phone keeps the standard ladder. */
        fun followZoom(speedKmh: Float): Double {
            val z = GpxNav.zoomForSpeedKmh(speedKmh)
            return if (projected) (z + 1.1).coerceAtMost(18.6) else z
        }
        applyUnitLabels()
        refreshTitle()
        applyMapTheme()

        fun applyRoadRoute(route: OsrmRouter.Route, name: String) {
            liveNav = GpxNav(OsrmRouter.toTrack(name, route), route.steps)
            val pts = route.points.map { it.lat to it.lon }
            dashLocal.clearPreviewRoute()
            dashLocal.setRouteRemain(pts)
            dashLocal.setRouteDone(emptyList())
            dashLocal.clearToDest()
            // On nav start/reroute go straight into heading-up 3D follow on the
            // rider; only show the whole-route overview when there's no fix yet.
            val loc = lastLoc
            if (loc != null) {
                val moving = loc.hasSpeed() && loc.speed > 1.2f
                val brng = if (loc.hasBearing() && moving) loc.bearing else 0f
                dashLocal.setMe(loc.latitude, loc.longitude, brng)
                dashLocal.follow(
                    loc.latitude, loc.longitude, brng,
                    followZoom(loc.speed * 3.6f),
                    headingUp = true,
                    moving = moving,
                )
            } else {
                dashLocal.zoomToRoute(pts)
            }
            refreshTitle()
        }
        fun requestOsrm(from: Location, reason: String) {
            val dest = liveDest ?: return
            statusView.text = tr(R.string.dash_routing)
            // Through the stops still ahead, so a reroute doesn't skip them.
            OfflineRouter.routeViaAsync(
                context,
                from.latitude, from.longitude,
                remainingStops.map { it.lat to it.lon },
                dest.lat, dest.lon,
                onResult = { route ->
                    main.post {
                        if (!isAlive() || released) return@post
                        applyRoadRoute(route, dest.name)
                        statusView.text =
                            tr(R.string.dash_route_distance, GpxNav.formatDistance(route.distanceM, units))
                        // Don't announce a "ready" trip that's basically already the pin.
                        val worthAnnounce = route.distanceM >= 150.0
                        if (voiceOn && reason == "recalc" && worthAnnounce) {
                            voiceLocal.speak(tr(R.string.dash_v_route_updated))
                        } else if (voiceOn && reason == "start" && worthAnnounce) {
                            voiceLocal.speak(tr(R.string.dash_v_route_ready))
                        }
                        log(
                            "[GPX] route $reason ${route.points.size} pts " +
                                "${route.distanceM.toInt()}m",
                        )
                    }
                },
                onError = { err ->
                    main.post {
                        if (!isAlive() || released) return@post
                        statusView.text = tr(R.string.dash_no_road_route)
                        log("[GPX] route failed ($reason): $err")
                    }
                },
            )
        }
        val arriveCard = root.findViewById<View>(R.id.gpx_arrive_card)
        val arriveTitle = root.findViewById<TextView>(R.id.gpx_arrive_title)
        val arriveMeta = root.findViewById<TextView>(R.id.gpx_arrive_meta)
        fun hideArriveCard() {
            arriveCard?.visibility = View.GONE
        }
        fun showArriveCard(destName: String?) {
            arriveTitle?.text = if (destName.isNullOrBlank()) tr(R.string.dash_you_ve_arrived) else tr(R.string.dash_arrived_at, destName)
            arriveMeta?.text = tr(R.string.dash_arrive_meta)
            arriveCard?.visibility = View.VISIBLE
            root.findViewById<View>(R.id.gpx_preview_card)?.visibility = View.GONE
        }
        fun finishToFreeRideUi(spoken: String, offerParking: Boolean = false) {
            if (liveMode == GpxSession.Mode.FREE_RIDE && !offerParking) return
            val arrivedName = liveDest?.name
            GpxSession.finishToFreeRide()
            // End or arrival: the ride is saved now, the next route starts the next one.
            TripAutoLog.endRide(context)
            liveMode = GpxSession.Mode.FREE_RIDE
            liveNav = null
            liveDest = null
            remainingStops.clear()
            navStartDistM = null
            navEngageElapsedRealtime = 0L
            dashLocal.clearRoutes()
            dashLocal.setDestination(null)
            maneuverRow.visibility = View.GONE
            laneView.visibility = View.GONE
            nextView.visibility = View.GONE
            wTime.text = "—"
            wLeft.text = "—"
            wEta.text = "—"
            statusView.setTextColor(statusColorNormal)
            refreshTitle()
            statusView.text = spoken
            if (voiceOn && spoken != tr(R.string.dash_already_nearby)) voiceLocal.speak(spoken)
            log("[GPX] finished → free ride")
            if (offerParking) showArriveCard(arrivedName) else hideArriveCard()
            // Drop nav chrome immediately (refreshChrome is declared later in bind()).
            root.findViewById<View>(R.id.gpx_hud)?.visibility = View.GONE
            root.findViewById<View>(R.id.gpx_hud_bottom)?.visibility = View.GONE
            root.findViewById<View>(R.id.gpx_preview_card)?.visibility = View.GONE
            root.findViewById<View>(R.id.gpx_search_pill)?.visibility = View.VISIBLE
            if (!offerParking) hideArriveCard()
        }
        /**
         * Real arrival only: we must have started farther away and ridden for a bit.
         * Opening the app / resuming a killed Campina trip while already nearby must NOT flash Arrived.
         */
        fun canDeclareArrival(distM: Double): Boolean {
            if (liveMode != GpxSession.Mode.NAV_TO) return false
            if (navStartDistM == null) {
                navStartDistM = distM
                if (distM < 200.0) {
                    destArrivedSpoken = true // suppress later popups
                    log("[GPX] near dest at nav start (${distM.toInt()}m) — no Arrived sheet")
                    main.post {
                        if (!isAlive() || released) return@post
                        finishToFreeRideUi(tr(R.string.dash_already_nearby), offerParking = false)
                    }
                    return false
                }
            }
            val start = navStartDistM ?: return false
            if (start < 200.0) return false
            val elapsed = android.os.SystemClock.elapsedRealtime() - navEngageElapsedRealtime
            val progressed = start - distM >= 80.0
            if (elapsed < 15_000L && !progressed) return false
            return true
        }
        // A route planned on the phone (with its stops) is used as is: no second request at the
        // first fix.
        val planned = GpxSession.plannedRoute
            ?.takeIf { mode == GpxSession.Mode.NAV_TO && liveDest != null && it.points.size >= 2 }
        if (planned != null) {
            osrmRequested = true
            applyRoadRoute(planned, liveDest!!.name)
            statusView.text = tr(R.string.dash_route_distance, GpxNav.formatDistance(planned.distanceM, units))
        }
        val initialRoutePts = (track?.points ?: planned?.points)
            ?.takeIf { it.isNotEmpty() }
            ?.map { it.lat to it.lon }
        if (initialRoutePts != null && planned == null) {
            dashLocal.setRouteRemain(initialRoutePts)
        }
        refreshPins()
        // Defer camera until MapView is laid out (avoids crash when swapping GPX into preview).
        root.post {
            if (!isAlive() || released) return@post
            try {
                when {
                    initialRoutePts != null -> dashLocal.zoomToRoute(initialRoutePts)
                    liveDest != null -> dashLocal.setCenter(liveDest!!.lat, liveDest!!.lon, 15.5)
                }
            } catch (e: Exception) {
                log("[GPX] initial camera failed: $e")
            }
        }

        var follow = true
        var headingUp = true
        var speedZoom = true
        var inPreview = false
        /** Long-press pin: save/home/marker only — no route / Go until opened from search. */
        var pinSetupOnly = false
        var lastMapBearing = 0f
        // Magnetometer/rotation-vector heading (device facing), used when stopped or
        // when GPS course is unavailable, so the compass reacts to physically turning.
        var deviceHeading = 0f
        var haveDeviceHeading = false
        var pendingPlace: MapPlace? = null
        var pendingRoute: OsrmRouter.Route? = null
        // Route options (Google/Waze-style alternatives) shown in the preview; index 0 = recommended.
        var pendingRoutes: List<OsrmRouter.Route> = emptyList()
        var selectedRouteIdx = 0
        // Assigned once search-result rendering helpers exist below (avoids forward-reference).
        var showIdle: () -> Unit = {}
        val followBtn = root.findViewById<Button>(R.id.gpx_follow)
        val muteBtn = root.findViewById<Button>(R.id.gpx_mute)
        val northBtn = root.findViewById<Button>(R.id.gpx_north)
        val dimmer = root.findViewById<View>(R.id.gpx_dimmer)
        val menuPanel = root.findViewById<View>(R.id.gpx_menu_panel)
        val searchPanel = root.findViewById<View>(R.id.gpx_search_panel)
        val searchPill = root.findViewById<View>(R.id.gpx_search_pill)
        val searchPillText = root.findViewById<TextView>(R.id.gpx_search_pill_text)
        val quickBar = root.findViewById<View>(R.id.gpx_quick_bar)
        val hud = root.findViewById<View>(R.id.gpx_hud)
        val hudBottom = root.findViewById<View>(R.id.gpx_hud_bottom)
        val speedChip = root.findViewById<View>(R.id.gpx_speed_chip)
        val chipSpeed = root.findViewById<TextView>(R.id.gpx_chip_speed)
        val chipSpeedUnit = root.findViewById<TextView>(R.id.gpx_chip_speed_unit)
        val chipLimit = root.findViewById<TextView>(R.id.gpx_chip_limit)
        chipSpeedUnit?.text = GpxNav.speedUnitLabel(units)
        val previewCard = root.findViewById<View>(R.id.gpx_preview_card)
        val previewName = root.findViewById<TextView>(R.id.gpx_preview_name)
        val previewMeta = root.findViewById<TextView>(R.id.gpx_preview_meta)
        val previewAlts = root.findViewById<LinearLayout>(R.id.gpx_preview_alts)
        val searchInput = root.findViewById<EditText>(R.id.gpx_search_input)
        val searchStatus = root.findViewById<TextView>(R.id.gpx_search_status)
        val searchResults = root.findViewById<LinearLayout>(R.id.gpx_search_results)
        val searchChips = root.findViewById<LinearLayout>(R.id.gpx_search_chips)

        fun applyPreviewModeChrome() {
            val go = root.findViewById<View>(R.id.gpx_preview_go)
            val home = root.findViewById<View>(R.id.gpx_preview_home)
            val marker = root.findViewById<View>(R.id.gpx_preview_marker)
            val altsHost = root.findViewById<View>(R.id.gpx_preview_alts)?.parent as? View
            if (pinSetupOnly) {
                // Dropped-pin sheet: Save / Home / Marker / Done only.
                go?.visibility = View.GONE
                home?.visibility = View.VISIBLE
                marker?.visibility = View.VISIBLE
                previewAlts.visibility = View.GONE
                altsHost?.visibility = View.GONE
                root.findViewById<TextView>(R.id.gpx_preview_cancel)?.text = tr(R.string.dash_done)
            } else {
                // Trip preview: Go / Save / Cancel — Home & Marker are pin-only.
                go?.visibility = View.VISIBLE
                home?.visibility = View.GONE
                marker?.visibility = View.GONE
                altsHost?.visibility = View.VISIBLE
                root.findViewById<TextView>(R.id.gpx_preview_cancel)?.text = tr(R.string.dash_cancel)
            }
        }
        fun refreshChrome() {
            syncPlacesIfChanged()
            val navigating = !inPreview && liveMode != GpxSession.Mode.FREE_RIDE
            searchPill.visibility = if (navigating) View.GONE else View.VISIBLE
            hud.visibility = if (navigating) View.VISIBLE else View.GONE
            hudBottom.visibility = if (navigating) View.VISIBLE else View.GONE
            previewCard.visibility = if (inPreview) View.VISIBLE else View.GONE
            if (inPreview) {
                hideArriveCard()
                applyPreviewModeChrome()
            }
            if (!navigating) {
                searchPillText.text = pendingPlace?.name?.takeIf { inPreview } ?: tr(R.string.dash_search_here)
            } else if (maneuverRow.visibility != View.VISIBLE || cueView.text.isNullOrBlank()) {
                // Never leave an empty black top bar while riding — seed destination until GPS fills turns.
                maneuverRow.visibility = View.VISIBLE
                cueIcon.setImageResource(R.drawable.ic_man_arrive)
                if (cueDist.text.isNullOrBlank() || cueDist.text == "…") cueDist.text = "GPS"
                cueView.text = tr(R.string.dash_to, liveDest?.name ?: GpxSession.trackName)
                laneView.visibility = View.GONE
            }
            lastNavigating = navigating
            adaptChromeLayout(navigating)
        }
        /** Menu toggles that say their state: voice, follow, north up. */
        fun refreshSettingsLabels() {
            muteBtn.text = tr(if (voiceOn) R.string.dash_voice_on else R.string.dash_voice_muted)
            followBtn.text = tr(if (follow) R.string.dash_follow_on else R.string.dash_free_pan)
            northBtn.text = tr(if (headingUp) R.string.dash_heading_up else R.string.dash_north_up)
        }
        fun hideSheets() {
            menuPanel.visibility = View.GONE
            searchPanel.visibility = View.GONE
            dimmer.visibility = View.GONE
            quickBar.visibility = View.VISIBLE
            try {
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(searchInput.windowToken, 0)
            } catch (_: Exception) {}
        }
        fun showMenu() {
            searchPanel.visibility = View.GONE
            quickBar.visibility = View.GONE
            syncPlacesIfChanged()
            refreshSettingsLabels()
            dimmer.visibility = View.VISIBLE
            menuPanel.visibility = View.VISIBLE
            menuPanel.bringToFront()
        }
        fun showSearch() {
            menuPanel.visibility = View.GONE
            quickBar.visibility = View.GONE
            dimmer.visibility = View.GONE
            // Keep the search header below the punch-hole / status bar.
            searchPanel.setPadding(0, insetT, 0, 0)
            searchPanel.visibility = View.VISIBLE
            searchPanel.bringToFront()
            syncPlacesIfChanged()
            showIdle()
            if (projected) {
                // Presentation / VirtualDisplay has no IME — type on the phone home field.
                searchInput.hint = tr(R.string.dash_type_on_phone_hint)
                searchInput.isFocusable = false
                searchInput.isFocusableInTouchMode = false
                searchStatus.setTextColor(0xFFE65100.toInt())
                searchStatus.textSize = 16f
                searchStatus.text = tr(R.string.dash_type_on_phone_status)
                if (!DashRemote.requestTypeOnPhone()) {
                    searchStatus.text = tr(R.string.dash_open_phone_then_type)
                } else if (voiceOn) {
                    try { voiceLocal.speak(tr(R.string.dash_v_type_on_phone)) } catch (_: Exception) {}
                }
            } else {
                searchInput.hint = tr(R.string.dash_search_places_or_address)
                searchInput.isFocusable = true
                searchInput.isFocusableInTouchMode = true
                searchStatus.setTextColor(0xFF5F6368.toInt())
                searchStatus.textSize = 13f
                searchInput.requestFocus()
                searchInput.post {
                    try {
                        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                        imm?.showSoftInput(searchInput, InputMethodManager.SHOW_IMPLICIT)
                    } catch (_: Exception) {}
                }
            }
        }
        val recenter = object : Runnable {
            override fun run() {
                if (!isAlive() || released) return
                if (!follow) {
                    follow = true
                    followBtn.text = tr(R.string.dash_follow_on)
                    log("[GPX] auto-recenter (follow on)")
                }
            }
        }
        fun bumpFreePan() {
            follow = false
            followBtn.text = tr(R.string.dash_free_pan)
            main.removeCallbacks(recenter)
            main.postDelayed(recenter, 12_000L)
        }
        fun cancelPreview() {
            inPreview = false
            pinSetupOnly = false
            pendingPlace = null
            pendingRoute = null
            pendingRoutes = emptyList()
            selectedRouteIdx = 0
            previewAlts.removeAllViews()
            previewAlts.visibility = View.GONE
            dashLocal.clearPreviewRoute()
            dashLocal.setDestination(liveDest)
            refreshChrome()
        }
        fun startNavigationTo(place: MapPlace) {
            val cached = pendingRoute
            inPreview = false
            pinSetupOnly = false
            pendingPlace = null
            pendingRoute = null
            pendingRoutes = emptyList()
            selectedRouteIdx = 0
            previewAlts.removeAllViews()
            previewAlts.visibility = View.GONE
            MapPlaces.pushHistory(context, place)
            GpxSession.prepareNavTo(place, GpxSession.overlayPlaces)
            liveMode = GpxSession.Mode.NAV_TO
            liveDest = place
            remainingStops = mutableListOf()
            destArrivedSpoken = false
            navStartDistM = null
            navEngageElapsedRealtime = android.os.SystemClock.elapsedRealtime()
            follow = true
            speedZoom = true
            headingUp = true // Waze-style chase on Go (overview was north-up only for preview)
            hideSheets()
            hideArriveCard()
            refreshPins()
            // Reuse preview route immediately — do NOT wait on a second OSRM round-trip.
            if (cached != null && cached.points.size >= 2) {
                osrmRequested = true
                applyRoadRoute(cached, place.name)
                statusView.text =
                    tr(R.string.dash_route_distance, GpxNav.formatDistance(cached.distanceM, units))
                lastLoc?.let { loc ->
                    val moving = loc.hasSpeed() && loc.speed > 1.2f
                    val brng = if (loc.hasBearing() && moving) loc.bearing else 0f
                    dashLocal.setMe(loc.latitude, loc.longitude, brng)
                    dashLocal.follow(
                        loc.latitude, loc.longitude, brng,
                        followZoom(loc.speed * 3.6f),
                        headingUp = true,
                        moving = moving,
                    )
                }
            } else {
                liveNav = null
                osrmRequested = false
                dashLocal.clearPreviewRoute()
                dashLocal.clearRoutes()
                val loc = lastLoc
                if (loc != null) {
                    requestOsrm(loc, "start")
                } else {
                    statusView.text = tr(R.string.dash_gps_navigate_to, place.name)
                    dashLocal.setCenter(place.lat, place.lon, 16.0)
                }
            }
            refreshTitle()
            refreshChrome()
            onChromeFocus?.invoke("end")
            if (voiceOn) voiceLocal.speak(tr(R.string.dash_v_navigating_to, place.name))
            log("[GPX] Go → ${place.name} (cached=${cached != null})")
        }
        // Pick which route option is shown highlighted; redraw + refresh the summary/chips.
        fun selectRoute(index: Int, loc: android.location.Location, place: MapPlace) {
            val routes = pendingRoutes
            if (routes.isEmpty()) return
            val idx = index.coerceIn(0, routes.lastIndex)
            selectedRouteIdx = idx
            val route = routes[idx]
            pendingRoute = route
            // Freeze follow/3D chase while previewing — otherwise GPS keep-alive zooms back in
            // and you only see a stub of the route (not a Google/Waze overview).
            follow = false
            speedZoom = false
            headingUp = false // overview is ALWAYS north-up
            // Drop the temporary yellow me→dest line once a real (or fallback) geometry lands.
            dashLocal.clearToDest()
            dashLocal.resetNorth()
            val selPts = route.points.map { it.lat to it.lon }
            val altPts = routes.filterIndexed { i, _ -> i != idx }.map { r -> r.points.map { it.lat to it.lon } }
            dashLocal.setPreviewRoutes(selPts, altPts)
            // Fit every alternative + the me→dest pair so start and finish are always on screen.
            val overview = routes.map { r -> r.points.map { it.lat to it.lon } } +
                listOf(listOf(loc.latitude to loc.longitude, place.lat to place.lon))
            dashLocal.zoomToRoutes(overview)
            val etaSec = route.durationSec.toLong().takeIf { it > 0 }
                ?: GpxNav.etaSeconds(route.distanceM, loc.speed)
            val isDirect = route.label.equals("Direct", ignoreCase = true) ||
                route.steps.any { it.roadName.contains("offline", ignoreCase = true) }
            previewMeta.text = buildString {
                if (isDirect) append(tr(R.string.dash_straight_line)).append(" · ")
                append(GpxNav.formatDistance(route.distanceM, units))
                append(" · ")
                append(GpxNav.formatArrival(etaSec))
                if (place.subtitle.isNotBlank()) append(" · ").append(place.subtitle)
            }
            // Chips: Google-style options with mode tag + ETA + distance.
            previewAlts.removeAllViews()
            if (routes.isEmpty()) {
                previewAlts.visibility = View.GONE
            } else {
                previewAlts.visibility = View.VISIBLE
                routes.forEachIndexed { i, r ->
                    val sel = i == idx
                    val eta = r.durationSec.toLong().takeIf { it > 0 }
                        ?: GpxNav.etaSeconds(r.distanceM, loc.speed)
                    val tag = NavPhrases.routeLabel(r.label).ifBlank { tr(if (i == 0) R.string.dash_route_fast else R.string.dash_route_alt) }
                    val label = "$tag · ${GpxNav.formatArrival(eta)} · ${GpxNav.formatDistance(r.distanceM, units)}"
                    val chip = TextView(context).apply {
                        text = if (sel) "★ $label" else label
                        textSize = 13f
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                        setTextColor(if (sel) 0xFFFFFFFF.toInt() else 0xFFC8D0D8.toInt())
                        setBackgroundResource(if (sel) R.drawable.bg_route_chip_sel else R.drawable.bg_route_chip)
                        setPadding(28, 14, 28, 14)
                        isClickable = true
                        isFocusable = true
                        setOnClickListener { selectRoute(i, loc, place) }
                    }
                    val lp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { rightMargin = 16 }
                    previewAlts.addView(chip, lp)
                }
            }
            onChromeFocus?.invoke("go")
        }
        fun showPinSetup(place: MapPlace) {
            pinSetupOnly = true
            pendingPlace = place
            pendingRoute = null
            pendingRoutes = emptyList()
            selectedRouteIdx = 0
            previewAlts.removeAllViews()
            previewAlts.visibility = View.GONE
            inPreview = true
            follow = false
            speedZoom = false
            hideSheets()
            hideArriveCard()
            dashLocal.setDestination(place)
            dashLocal.clearRoutes()
            dashLocal.clearToDest()
            dashLocal.clearPreviewRoute()
            previewName.text = place.name.ifBlank { tr(R.string.dash_dropped_pin) }
            previewMeta.text = place.subtitle.ifBlank {
                String.format("%.5f, %.5f", place.lat, place.lon)
            }
            dashLocal.setCenter(place.lat, place.lon, 16.0)
            refreshChrome()
            onChromeFocus?.invoke("go")
            statusView.text = tr(R.string.dash_save_pin_hint)
        }
        fun previewPlace(place: MapPlace) {
            pinSetupOnly = false
            pendingPlace = place
            pendingRoute = null
            pendingRoutes = emptyList()
            selectedRouteIdx = 0
            previewAlts.removeAllViews()
            previewAlts.visibility = View.GONE
            inPreview = true
            follow = false
            speedZoom = false
            headingUp = false // overview is ALWAYS north-up
            hideSheets()
            hideArriveCard()
            dashLocal.setDestination(place)
            dashLocal.clearRoutes()
            dashLocal.resetNorth()
            previewName.text = place.name
            previewMeta.text = if (place.subtitle.isNotBlank()) place.subtitle else tr(R.string.dash_getting_route)
            if (!AppHttp.hasInternetPin()) {
                previewMeta.text = listOfNotNull(
                    previewMeta.text?.toString()?.takeIf { it.isNotBlank() },
                    tr(R.string.dash_no_mobile_data),
                ).joinToString(" · ")
            }
            refreshChrome()
            onChromeFocus?.invoke("go")
            val loc = lastLoc
            if (loc == null) {
                previewMeta.text = listOfNotNull(
                    place.subtitle.takeIf { it.isNotBlank() },
                    tr(R.string.dash_waiting_gps_route),
                ).joinToString(" · ")
                dashLocal.setCenter(place.lat, place.lon, 16.0)
                return
            }
            // Immediate me→dest frame while the road route loads (so the map isn't stuck on me).
            dashLocal.setToDest(loc.latitude, loc.longitude, place.lat, place.lon)
            dashLocal.zoomToRoutes(
                listOf(listOf(loc.latitude to loc.longitude, place.lat to place.lon)),
            )
            OfflineRouter.routeAlternativesDetailedAsync(
                context,
                loc.latitude, loc.longitude, place.lat, place.lon,
                onResult = { result ->
                    main.post {
                        if (!isAlive() || released || pendingPlace != place || pinSetupOnly) return@post
                        if (result.routes.isEmpty()) return@post
                        pendingRoutes = result.routes
                        selectRoute(0, loc, place)
                        if (!result.avoidHonored || result.warning != null) {
                            val warn = result.warning ?: tr(R.string.dash_avoid_not_applied)
                            previewMeta.text = listOfNotNull(
                                previewMeta.text?.toString()?.takeIf { it.isNotBlank() },
                                warn,
                            ).joinToString(" · ")
                            statusView.text = warn
                            log("[GPX] $warn")
                        }
                    }
                },
                onError = { err ->
                    main.post {
                        if (!isAlive() || released || pendingPlace != place || pinSetupOnly) return@post
                        pendingRoute = null
                        dashLocal.setToDest(loc.latitude, loc.longitude, place.lat, place.lon)
                        dashLocal.setCenter(place.lat, place.lon, 15.0)
                        previewMeta.text = tr(R.string.dash_no_road_route)
                        log("[GPX] preview route failed: $err")
                    }
                },
            )
        }
        fun showSearchResults(list: List<MapPlace>) {
            searchResults.removeAllViews()
            searchResults.clipChildren = true
            searchResults.clipToPadding = true
            if (list.isEmpty()) {
                searchStatus.setTextColor(0xFF5F6368.toInt())
                searchStatus.textSize = 13f
                searchStatus.text = tr(R.string.dash_no_results)
                return
            }
            searchStatus.setTextColor(0xFF5F6368.toInt())
            searchStatus.textSize = 13f
            searchStatus.text = tr(R.string.dash_places_count, list.size)
            for (p in list) {
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(48, 36, 48, 36)
                    setBackgroundColor(0xFFFFFFFF.toInt())
                    isClickable = true
                    isFocusable = true
                    clipChildren = true
                    clipToPadding = true
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    )
                    setOnClickListener { previewPlace(p) }
                }
                row.addView(
                    TextView(context).apply {
                        text = p.name
                        setTextColor(0xFF202124.toInt())
                        textSize = 16f
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        )
                    },
                )
                if (p.subtitle.isNotBlank() || p.category.isNotBlank()) {
                    row.addView(
                        TextView(context).apply {
                            text = listOf(p.category, p.subtitle)
                                .filter { it.isNotBlank() }
                                .joinToString(" · ")
                            setTextColor(0xFF5F6368.toInt())
                            textSize = 13f
                            setPadding(0, 6, 0, 0)
                            maxLines = 2
                            ellipsize = android.text.TextUtils.TruncateAt.END
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                            )
                        },
                    )
                }
                // Save / Marker quick actions (Google-style row affordances).
                val actions = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, 14, 0, 0)
                }
                fun actionChip(label: String, onTap: () -> Unit): TextView =
                    TextView(context).apply {
                        text = label
                        setTextColor(0xFF1A73E8.toInt())
                        textSize = 14f
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                        setPadding(0, 8, 40, 8)
                        isClickable = true
                        isFocusable = true
                        setOnClickListener { onTap() }
                    }
                actions.addView(actionChip(tr(R.string.dash_save)) {
                    MapPlaces.addFavorite(context, p)
                    searchStatus.text = tr(R.string.dash_saved_to_favorites, p.name)
                })
                actions.addView(actionChip(tr(R.string.dash_marker)) {
                    MapPlaces.addMarker(context, p)
                    refreshPins()
                    searchStatus.text = tr(R.string.dash_marker_added_for, p.name)
                })
                val isSavedMarker = MapPlaces.markers(context).any {
                    kotlin.math.abs(it.lat - p.lat) < 1e-5 && kotlin.math.abs(it.lon - p.lon) < 1e-5
                } || p.category == "pin" || p.category == "parking" || p.category == "home"
                val isFav = MapPlaces.favorites(context).any {
                    kotlin.math.abs(it.lat - p.lat) < 1e-5 && kotlin.math.abs(it.lon - p.lon) < 1e-5
                }
                // History ghosts (e.g. cleared Parked) still need a Delete affordance.
                val canDelete = isSavedMarker || isFav || MapPlaces.isParked(context, p) ||
                    p.category == "parking" || p.category == "home" ||
                    MapPlaces.history(context).any {
                        kotlin.math.abs(it.lat - p.lat) < 1e-5 &&
                            kotlin.math.abs(it.lon - p.lon) < 1e-5
                    }
                if (canDelete) {
                    actions.addView(actionChip(tr(R.string.dash_delete)) {
                        MapPlaces.deletePlace(context, p)
                        refreshPins()
                        searchStatus.text = tr(R.string.dash_deleted, p.name)
                        showIdle()
                    }.also { it.setTextColor(0xFFD93025.toInt()) })
                }
                row.addView(actions)
                searchResults.addView(row)
                searchResults.addView(
                    View(context).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, 1,
                        )
                        setBackgroundColor(0xFFDADCE0.toInt())
                    },
                )
            }
        }
        showIdle = {
            val home = listOfNotNull(MapPlaces.home(context))
            val parked = listOfNotNull(MapPlaces.parked(context))
            val favs = MapPlaces.favorites(context)
            val marks = MapPlaces.markers(context)
            val hist = MapPlaces.history(context)
                .filter {
                    it.category != "mode" &&
                        it.category != "parking" && // parked shown via MapPlaces.parked only
                        !(it.lat == 0.0 && it.lon == 0.0)
                }
            val seen = HashSet<String>()
            val idle = (home + parked + favs + marks + hist).filter { p ->
                seen.add("${p.name}|${"%.4f".format(p.lat)}|${"%.4f".format(p.lon)}")
            }.take(12)
            if (idle.isEmpty()) {
                searchResults.removeAllViews()
                searchStatus.setTextColor(0xFF5F6368.toInt())
                searchStatus.textSize = 13f
                searchStatus.text = if (projected) {
                    tr(R.string.dash_type_or_category)
                } else {
                    tr(R.string.dash_search_or_category)
                }
            } else {
                showSearchResults(idle)
                searchStatus.text = tr(R.string.dash_recent_favorites)
            }
        }
        syncPlacesIfChanged = {
            if (MapPlaces.revision != seenPlacesRev) {
                refreshPins()
                if (searchInput.text.isNullOrBlank()) showIdle()
            }
        }
        fun runDashSearch(query: String) {
            val q = query.trim()
            if (q.isEmpty()) {
                showIdle()
                return
            }
            searchStatus.text = tr(R.string.gpx_searching)
            searchResults.removeAllViews()
            val nearLat = lastLoc?.latitude
            val nearLon = lastLoc?.longitude
            // Always hit online (Photon/Nominatim) for place names so big nearby cities
            // rank above offline pack hits / tiny name collisions. Offline is fallback only.
            val offline = OfflinePoiIndex.search(context, q, nearLat, nearLon)
            NominatimSearch.searchAsync(
                q, nearLat, nearLon,
                onResult = { list -> main.post {
                    if (!isAlive() || released) return@post
                    showSearchResults(if (list.isNotEmpty()) list else offline)
                } },
                onError = { err -> main.post {
                    if (!isAlive() || released) return@post
                    if (offline.isNotEmpty()) {
                        showSearchResults(offline)
                    } else {
                        log("[GPX] nearby search failed: $err")
                        searchStatus.text = tr(R.string.dash_search_failed)
                    }
                } },
            )
        }
        // Tag a nearby-POI list with its distance from the rider (nearest first) for display.
        fun withDistance(list: List<MapPlace>, loc: android.location.Location, label: String): List<MapPlace> =
            list.map { p ->
                val dM = OverpassClient.approxMetres(loc.latitude, loc.longitude, p.lat, p.lon)
                val dist = GpxNav.formatDistance(dM, units)
                val sub = listOf(dist, p.subtitle).filter { it.isNotBlank() }.joinToString(" · ")
                p.copy(category = label, subtitle = sub)
            }.sortedBy { OverpassClient.approxMetres(loc.latitude, loc.longitude, it.lat, it.lon) }
        fun runDashPoi(chip: NominatimSearch.PoiChip) {
            val loc = lastLoc
            if (loc == null) {
                searchStatus.text = tr(R.string.gpx_need_gps_nearby_poi)
                return
            }
            searchStatus.text = tr(R.string.dash_finding_nearby, NominatimSearch.chipLabel(context, chip))
            searchResults.removeAllViews()
            // Offline area first (instant, no data). Then a real Overpass "around me" tag search —
            // actual fuel stations / cafes near you, sorted by distance, not a name search.
            val offline = OfflinePoiIndex.nearbyCategory(
                context, chip.label, loc.latitude, loc.longitude,
            )
            if (offline.isNotEmpty()) {
                showSearchResults(withDistance(offline, loc, chip.label))
                return
            }
            OverpassClient.nearbyByTagAsync(
                chip.query, loc.latitude, loc.longitude,
                unnamed = NominatimSearch.chipLabel(context, chip),
                onResult = { list ->
                    main.post {
                        if (!isAlive() || released) return@post
                        if (list.isEmpty()) {
                            searchStatus.text = tr(R.string.dash_none_nearby, NominatimSearch.chipLabel(context, chip).lowercase())
                        } else {
                            searchStatus.text = tr(R.string.dash_count_nearby, list.size, NominatimSearch.chipLabel(context, chip).lowercase())
                            showSearchResults(withDistance(list, loc, chip.label))
                        }
                    }
                },
                onError = { err -> main.post {
                    if (!isAlive() || released) return@post
                    log("[GPX] search failed: $err")
                    searchStatus.text = tr(R.string.dash_search_failed)
                } },
            )
        }

        muteBtn.text = tr(if (voiceOn) R.string.dash_voice_on else R.string.dash_voice_muted)
        refreshSettingsLabels()
        statusView.text = when (liveMode) {
            GpxSession.Mode.FREE_RIDE -> tr(R.string.dash_gps_free_ride)
            GpxSession.Mode.NAV_TO -> tr(R.string.dash_gps_navigate_to, liveDest?.name ?: "?")
            GpxSession.Mode.GPX -> {
                val nav = liveNav
                if (nav != null && nav.totalM > 0) {
                    tr(R.string.dash_gps_track, GpxNav.formatDistance(nav.totalM, units))
                } else "GPS…"
            }
        }
        wLeft.text = when {
            liveNav != null && liveNav!!.totalM > 0 ->
                GpxNav.formatDistance(liveNav!!.totalM, units)
            else -> "—"
        }

        searchChips.removeAllViews()
        for (chip in NominatimSearch.POI_CHIPS) {
            searchChips.addView(
                TextView(context).apply {
                    text = NominatimSearch.chipLabel(context, chip)
                    setTextColor(0xFF3C4043.toInt())
                    textSize = 14f
                    setPadding(36, 18, 36, 18)
                    setBackgroundResource(R.drawable.bg_chip_pill)
                    isClickable = true
                    isFocusable = true
                    val lp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).also { it.marginEnd = 16 }
                    layoutParams = lp
                    setOnClickListener { runDashPoi(chip) }
                },
            )
        }

        root.findViewById<View>(R.id.gpx_open_menu).setOnClickListener { showMenu() }
        searchPill.setOnClickListener { showSearch() }
        val quickMute = root.findViewById<View>(R.id.gpx_btn_mute)
        val quickNorth = root.findViewById<View>(R.id.gpx_btn_north)
        fun syncQuickLabels() {
            quickMute.alpha = if (voiceOn) 1f else 0.4f
            // Compass needle points to true north: rotate opposite the map bearing when heading-up.
            quickNorth.rotation = if (headingUp) -lastMapBearing else 0f
            quickNorth.alpha = if (headingUp) 1f else 0.55f
            northBtn.text = tr(if (headingUp) R.string.dash_heading_up else R.string.dash_north_up)
        }
        // Best available heading: GPS course while riding, else compass, else last known.
        fun bestBearing(): Float {
            val loc = lastLoc
            val moving = loc?.let { it.hasSpeed() && it.speed > 1.2f } ?: false
            return when {
                loc != null && loc.hasBearing() && moving -> loc.bearing
                haveDeviceHeading -> deviceHeading
                else -> lastMapBearing
            }
        }
        // Filled after applyProgress exists — compass ticks refresh off-road turn arrows.
        var onHeadingTick: (() -> Unit)? = null
        syncQuickLabels()

        // Real compass: rotation-vector sensor drives the needle, and (while stopped in
        // heading-up mode) rotates the map to where the device is physically pointing.
        run {
            val smgr = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            val rotSensor = smgr?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            if (smgr != null && rotSensor != null) {
                val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                val rotMat = FloatArray(9)
                val adjusted = FloatArray(9)
                val orient = FloatArray(3)
                var smoothSin = 0.0
                var smoothCos = 0.0
                var haveSmooth = false
                var lastApplyMs = 0L
                val cl = object : SensorEventListener {
                    override fun onSensorChanged(e: SensorEvent) {
                        if (released || !isAlive()) return
                        SensorManager.getRotationMatrixFromVector(rotMat, e.values)
                        @Suppress("DEPRECATION")
                        val disp = wm?.defaultDisplay?.rotation ?: Surface.ROTATION_0
                        val (ax, ay) = when (disp) {
                            Surface.ROTATION_90 ->
                                SensorManager.AXIS_Y to SensorManager.AXIS_MINUS_X
                            Surface.ROTATION_180 ->
                                SensorManager.AXIS_MINUS_X to SensorManager.AXIS_MINUS_Y
                            Surface.ROTATION_270 ->
                                SensorManager.AXIS_MINUS_Y to SensorManager.AXIS_X
                            else -> SensorManager.AXIS_X to SensorManager.AXIS_Y
                        }
                        SensorManager.remapCoordinateSystem(rotMat, ax, ay, adjusted)
                        SensorManager.getOrientation(adjusted, orient)
                        val r = orient[0].toDouble() // azimuth, radians
                        if (!haveSmooth) {
                            smoothSin = Math.sin(r); smoothCos = Math.cos(r); haveSmooth = true
                        } else {
                            val a = 0.15
                            smoothSin += a * (Math.sin(r) - smoothSin)
                            smoothCos += a * (Math.cos(r) - smoothCos)
                        }
                        var az = Math.toDegrees(Math.atan2(smoothSin, smoothCos)).toFloat()
                        if (az < 0f) az += 360f
                        deviceHeading = az
                        haveDeviceHeading = true

                        val now = SystemClock.uptimeMillis()
                        if (now - lastApplyMs < 120) return
                        lastApplyMs = now
                        val moving = lastLoc?.let { it.hasSpeed() && it.speed > 1.2f } ?: false
                        // Off-road arrow follows the phone even while standing still.
                        onHeadingTick?.invoke()
                        if (moving) return // GPS course drives the map/needle while riding
                        if (headingUp) {
                            lastMapBearing = az
                            quickNorth.rotation = -az
                            val loc = lastLoc
                            if (follow && !inPreview && loc != null) {
                                dashLocal.follow(
                                    loc.latitude, loc.longitude, az,
                                    if (speedZoom) followZoom(0f) else if (projected) 17.2 else 16.0,
                                    headingUp = true,
                                    moving = false,
                                )
                            }
                        } else {
                            quickNorth.rotation = 0f
                        }
                    }

                    override fun onAccuracyChanged(s: Sensor?, accuracy: Int) {}
                }
                runCatching {
                    smgr.registerListener(cl, rotSensor, SensorManager.SENSOR_DELAY_UI)
                }
                sensorManager = smgr
                compassListener = cl
            }
        }
        val closePill = root.findViewById<View>(R.id.gpx_pill_close)
        val hubPill = root.findViewById<View>(R.id.gpx_pill_hub)
        if (projected) {
            // On the bike HUD there's no "back" and no Hub — those are phone-only, and starting an
            // Activity from the Presentation's display context crashes. Hide them entirely.
            closePill.visibility = View.GONE
            hubPill.visibility = View.GONE
        } else {
            // On the phone map the back arrow already returns to the hub, so the separate Hub
            // button is redundant — keep just the back arrow.
            hubPill.visibility = View.GONE
            closePill.setOnClickListener { (context as? Activity)?.finish() }
        }
        root.findViewById<View>(R.id.gpx_btn_recenter).setOnClickListener {
            follow = true
            followBtn.text = tr(R.string.dash_follow_on)
            main.removeCallbacks(recenter)
            val loc = lastLoc
            if (loc != null) {
                val moving = loc.hasSpeed() && loc.speed > 1.2f
                val brng = if (headingUp) bestBearing() else 0f
                lastMapBearing = brng
                dashLocal.follow(
                    loc.latitude, loc.longitude, brng,
                    followZoom(loc.speed * 3.6f),
                    headingUp = headingUp,
                    moving = moving,
                )
                syncQuickLabels()
                statusView.text = tr(R.string.dash_centered_gps)
            } else {
                statusView.text = tr(R.string.dash_no_gps_yet)
            }
        }
        root.findViewById<View>(R.id.gpx_btn_overview).setOnClickListener {
            bumpFreePan()
            follow = false
            headingUp = false
            dashLocal.resetNorth()
            syncQuickLabels()
            val remain = liveNav?.let { n ->
                val loc = lastLoc
                if (loc != null) {
                    val prog = n.progress(
                        loc.latitude, loc.longitude, loc.speed,
                        if (loc.hasAltitude()) loc.altitude else null, units,
                    )
                    if (prog != null) n.pointsRemain(prog.nearestIndex).map { it.lat to it.lon }
                    else n.pointsRemain(0).map { it.lat to it.lon }
                } else n.pointsRemain(0).map { it.lat to it.lon }
            } ?: initialRoutePts
            if (remain != null && remain.size >= 2) {
                dashLocal.zoomToRoute(remain)
                statusView.text = tr(R.string.dash_route_overview)
            } else {
                liveDest?.let { dashLocal.setCenter(it.lat, it.lon, 14.0) }
                    ?: lastLoc?.let { dashLocal.setCenter(it.latitude, it.longitude, 14.0) }
                statusView.text = tr(R.string.dash_overview)
            }
        }
        root.findViewById<View>(R.id.gpx_btn_zoom_in).setOnClickListener {
            bumpFreePan()
            speedZoom = false
            dashLocal.zoomBy(1.0)
        }
        root.findViewById<View>(R.id.gpx_btn_zoom_out).setOnClickListener {
            bumpFreePan()
            speedZoom = false
            dashLocal.zoomBy(-1.0)
        }
        root.findViewById<View>(R.id.gpx_btn_mute).setOnClickListener {
            voiceOn = !voiceOn
            MapPrefs.setVoicePrompts(context, voiceOn)
            refreshSettingsLabels()
            syncQuickLabels()
        }
        root.findViewById<View>(R.id.gpx_btn_north).setOnClickListener {
            headingUp = !headingUp
            val loc = lastLoc
            if (!headingUp) {
                dashLocal.resetNorth()
                lastMapBearing = 0f
            } else {
                // Adopt the current heading immediately so the needle and map agree.
                val brng = bestBearing()
                lastMapBearing = brng
                if (follow && loc != null) {
                    val moving = loc.hasSpeed() && loc.speed > 1.2f
                    dashLocal.follow(
                        loc.latitude, loc.longitude, brng,
                        followZoom(loc.speed * 3.6f),
                        headingUp = true,
                        moving = moving,
                    )
                }
            }
            syncQuickLabels()
            statusView.text = tr(if (headingUp) R.string.dash_heading_up else R.string.dash_north_up)
        }
        root.findViewById<View>(R.id.gpx_menu_close).setOnClickListener { hideSheets() }
        root.findViewById<View>(R.id.gpx_search_close).setOnClickListener { hideSheets() }
        dimmer.setOnClickListener { hideSheets() }
        // A suggestion picked on the phone: its card on the dash, no second search.
        DashRemote.setPlaceHandler { place ->
            main.post {
                if (!isAlive() || released) return@post
                hideSheets()
                previewPlace(place)
            }
        }
        // Phone → dash search bridge: the phone keyboard types into this (projected) search.
        DashRemote.setHandler { q ->
            main.post {
                if (!isAlive() || released) return@post
                menuPanel.visibility = View.GONE
                quickBar.visibility = View.GONE
                dimmer.visibility = View.GONE
                searchPanel.visibility = View.VISIBLE
                searchPanel.bringToFront()
                searchInput.setText(q)
                searchInput.setSelection(q.length)
                runDashSearch(q)
            }
        }
        root.findViewById<View>(R.id.gpx_search_go).setOnClickListener {
            runDashSearch(searchInput.text?.toString().orEmpty())
        }
        searchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                runDashSearch(searchInput.text?.toString().orEmpty()); true
            } else false
        }
        val suggestRunnable = Runnable {
            if (!isAlive() || released) return@Runnable
            if (searchPanel.visibility != View.VISIBLE) return@Runnable
            val q = searchInput.text?.toString()?.trim().orEmpty()
            if (q.length >= 2) runDashSearch(q)
        }
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                main.removeCallbacks(suggestRunnable)
                val q = s?.toString()?.trim().orEmpty()
                if (q.length < 2) {
                    showIdle()
                    return
                }
                searchStatus.text = tr(R.string.dash_suggestions)
                main.postDelayed(suggestRunnable, 350)
            }
        })
        root.findViewById<Button>(R.id.gpx_preview_go).setOnClickListener {
            val place = pendingPlace ?: return@setOnClickListener
            startNavigationTo(place)
        }
        fun wirePreviewAction(id: Int, onTap: () -> Unit) {
            root.findViewById<View>(id)?.apply {
                isClickable = true
                isFocusable = true
                setOnClickListener { onTap() }
            }
        }
        wirePreviewAction(R.id.gpx_preview_cancel) { cancelPreview() }
        wirePreviewAction(R.id.gpx_preview_save) {
            val p = pendingPlace ?: return@wirePreviewAction
            MapPlaces.addFavorite(context, p)
            refreshPins()
            statusView.text = tr(R.string.dash_saved_to_favorites, p.name)
            if (voiceOn) voiceLocal.speak(tr(R.string.dash_v_saved))
            if (pinSetupOnly) cancelPreview()
        }
        wirePreviewAction(R.id.gpx_preview_home) {
            val p = pendingPlace ?: return@wirePreviewAction
            MapPlaces.setHome(context, p.copy(name = if (p.name == "Dropped pin" || p.name == tr(R.string.dash_dropped_pin)) tr(R.string.dash_home) else p.name))
            refreshPins()
            statusView.text = tr(R.string.dash_home_set)
            if (voiceOn) voiceLocal.speak(tr(R.string.dash_home_set))
            if (pinSetupOnly) cancelPreview()
        }
        wirePreviewAction(R.id.gpx_preview_marker) {
            val p = pendingPlace ?: return@wirePreviewAction
            MapPlaces.addMarker(context, p)
            refreshPins()
            statusView.text = tr(R.string.dash_marker_added)
            if (voiceOn) voiceLocal.speak(tr(R.string.dash_marker_added))
            if (pinSetupOnly) cancelPreview()
        }
        root.findViewById<Button>(R.id.gpx_arrive_park)?.setOnClickListener {
            val loc = lastLoc
            if (loc == null) {
                statusView.text = tr(R.string.gpx_need_gps_mark_parking)
                return@setOnClickListener
            }
            val place = MapPlace(
                tr(R.string.dash_parked), loc.latitude, loc.longitude, "parking", tr(R.string.dash_marked_on_arrival),
            )
            MapPlaces.setParked(context, place)
            refreshPins()
            hideArriveCard()
            statusView.text = tr(R.string.dash_parking_marked)
            if (voiceOn) voiceLocal.speak(tr(R.string.dash_parking_marked))
        }
        root.findViewById<Button>(R.id.gpx_arrive_find)?.setOnClickListener {
            hideArriveCard()
            showSearch()
            val parking = NominatimSearch.POI_CHIPS.firstOrNull {
                it.label.equals("Parking", ignoreCase = true)
            }
            if (parking != null) runDashPoi(parking)
            else runDashSearch("parking")
        }
        root.findViewById<Button>(R.id.gpx_arrive_done)?.setOnClickListener {
            hideArriveCard()
            statusView.text = tr(R.string.dash_free_ride)
        }
        refreshChrome()

        followBtn.setOnClickListener {
            follow = !follow
            followBtn.text = tr(if (follow) R.string.dash_follow_on else R.string.dash_free_pan)
            main.removeCallbacks(recenter)
        }
        northBtn.setOnClickListener {
            headingUp = !headingUp
            val loc = lastLoc
            if (!headingUp) {
                dashLocal.resetNorth()
                lastMapBearing = 0f
            } else {
                val brng = bestBearing()
                lastMapBearing = brng
                if (follow && loc != null) {
                    val moving = loc.hasSpeed() && loc.speed > 1.2f
                    dashLocal.follow(
                        loc.latitude, loc.longitude, brng,
                        followZoom(loc.speed * 3.6f),
                        headingUp = true,
                        moving = moving,
                    )
                }
            }
            syncQuickLabels()
        }
        muteBtn.setOnClickListener {
            voiceOn = !voiceOn
            MapPrefs.setVoicePrompts(context, voiceOn)
            refreshSettingsLabels()
            syncQuickLabels()
        }
        root.findViewById<Button>(R.id.gpx_zoom_in).setOnClickListener {
            bumpFreePan()
            speedZoom = false
            dashLocal.zoomBy(1.0)
        }
        root.findViewById<Button>(R.id.gpx_zoom_out).setOnClickListener {
            bumpFreePan()
            speedZoom = false
            dashLocal.zoomBy(-1.0)
        }
        fun endRouteNow() {
            if (inPreview) {
                cancelPreview()
                return
            }
            // End by hand leaves the map: the ride is saved, searching happens on the phone.
            onRiderEnd?.let { leave ->
                TripAutoLog.endRide(context)
                hideSheets()
                log("[GPX] End tapped → leaving the map")
                main.post { leave() }
                return
            }
            if (liveMode == GpxSession.Mode.FREE_RIDE) {
                statusView.text = tr(R.string.dash_already_free_ride)
                hideSheets()
                return
            }
            // Manual stop ≠ arrival — never flash "Arrived at …" / parking sheet.
            finishToFreeRideUi(tr(R.string.dash_nav_finished), offerParking = false)
            refreshChrome()
            hideSheets()
            onChromeFocus?.invoke("default")
        }
        root.findViewById<Button>(R.id.gpx_end).setOnClickListener { endRouteNow() }
        root.findViewById<Button>(R.id.gpx_end_bar).setOnClickListener { endRouteNow() }
        root.findViewById<Button>(R.id.gpx_park).setOnClickListener {
            val loc = lastLoc
            if (loc == null) {
                statusView.text = tr(R.string.gpx_need_gps_mark_parking)
                return@setOnClickListener
            }
            val existing = MapPlaces.parked(context)
            if (existing != null &&
                GpxNav.haversineM(loc.latitude, loc.longitude, existing.lat, existing.lon) < 40.0
            ) {
                // Same spot → clear. Farther away → replace with a new parking pin.
                MapPlaces.clearParked(context)
                refreshPins()
                statusView.text = tr(R.string.dash_parked_cleared)
                if (voiceOn) voiceLocal.speak(tr(R.string.dash_v_parking_cleared))
                hideSheets()
                return@setOnClickListener
            }
            val place = MapPlace(
                tr(R.string.dash_parked), loc.latitude, loc.longitude, "parking", tr(R.string.dash_marked_on_dash),
            )
            MapPlaces.setParked(context, place)
            refreshPins()
            statusView.text = tr(if (existing != null) R.string.dash_parking_updated else R.string.dash_parking_marked)
            if (voiceOn) voiceLocal.speak(tr(if (existing != null) R.string.dash_parking_updated else R.string.dash_parking_marked))
            hideSheets()
        }
        root.findViewById<Button>(R.id.gpx_go_home)?.setOnClickListener {
            val home = MapPlaces.home(context)
            if (home == null) {
                statusView.text = tr(R.string.dash_no_home)
                hideSheets()
                return@setOnClickListener
            }
            hideSheets()
            previewPlace(home)
        }
        root.findViewById<Button>(R.id.gpx_recalc).setOnClickListener {
            follow = true
            followBtn.text = tr(R.string.dash_follow_on)
            main.removeCallbacks(recenter)
            units = MapPrefs.units(context)
            showNextStop = MapPrefs.showNextStop(context)
            autoFinish = MapPrefs.autoFinishOnArrive(context)
            buildings3d = MapPrefs.buildings3d(context)
            root.setBackgroundColor(MapPrefs.chrome(context).color)
            applyUnitLabels()
            applyMapTheme()
            refreshTitle()
            refreshSettingsLabels()
            val loc = lastLoc
            when {
                liveMode == GpxSession.Mode.NAV_TO && liveDest != null && loc != null -> {
                    requestOsrm(loc, "recalc")
                }
                liveNav != null && loc != null -> {
                    val prog = liveNav!!.progress(
                        loc.latitude, loc.longitude, loc.speed,
                        if (loc.hasAltitude()) loc.altitude else null, units,
                    )
                    if (prog != null) {
                        val pts = liveNav!!.pointsRemain(prog.nearestIndex)
                        if (pts.isNotEmpty()) {
                            dashLocal.setCenter(pts.first().lat, pts.first().lon, 15.0)
                        }
                        statusView.setTextColor(statusColorNormal)
                        statusView.text = tr(R.string.dash_back_on_track_status)
                        if (voiceOn) voiceLocal.speak(tr(R.string.dash_v_back_on_track))
                    }
                }
                loc != null -> {
                    dashLocal.setCenter(loc.latitude, loc.longitude)
                    statusView.text = tr(R.string.dash_recentered)
                    if (voiceOn) voiceLocal.speak(tr(R.string.dash_v_centered))
                }
                else -> statusView.text = tr(R.string.dash_no_gps)
            }
            hideSheets()
        }

        val lapTick = object : Runnable {
            override fun run() {
                if (released || !lapTimer.isOn) return
                paintLapHud()
                main.postDelayed(this, 100)
            }
            fun paintLapHud() {
                val card = root.findViewById<View>(R.id.gpx_lap_card) ?: return
                val currentTv = root.findViewById<TextView>(R.id.gpx_lap_current) ?: return
                val metaTv = root.findViewById<TextView>(R.id.gpx_lap_meta) ?: return
                val pill = root.findViewById<TextView>(R.id.gpx_pill_lap)
                val h = lapTimer.hud(System.currentTimeMillis())
                if (!h.on) {
                    card.visibility = View.GONE
                    pill?.text = context.getString(R.string.gpx_lap)
                    return
                }
                card.visibility = View.VISIBLE
                pill?.text = context.getString(R.string.gpx_lap_stop)
                currentTv.text = if (h.waiting) context.getString(R.string.gpx_lap_pass_sf)
                else tr(R.string.dash_lap_running, "${h.lap}", LapTimer.formatMs(h.currentMs))
                val last = h.lastMs?.let { LapTimer.formatMs(it) } ?: "—"
                val best = h.bestMs?.let { LapTimer.formatMs(it) } ?: "—"
                metaTv.text = tr(R.string.dash_lap_last_best, last, best)
            }
        }
        fun paintLapHud() = lapTick.paintLapHud()
        root.findViewById<View>(R.id.gpx_pill_lap)?.setOnClickListener {
            if (lapTimer.isOn) {
                lapTimer.stop()
                main.removeCallbacks(lapTick)
                paintLapHud()
                refreshPins()
                statusView.text = tr(R.string.dash_lap_off)
            } else {
                val loc = lastLoc
                if (loc == null) {
                    statusView.text = tr(R.string.dash_need_gps_lap)
                    return@setOnClickListener
                }
                lapTimer.arm(loc.latitude, loc.longitude)
                paintLapHud()
                refreshPins()
                main.removeCallbacks(lapTick)
                main.post(lapTick)
                statusView.text = tr(R.string.dash_lap_armed_status)
                if (voiceOn) voiceLocal.speak(tr(R.string.dash_v_lap_armed))
                log("[LAP] armed at ${loc.latitude},${loc.longitude}")
            }
        }
        dashLocal.setOnLongPress { lat, lon ->
            main.post {
                if (!isAlive() || released) return@post
                hideSheets()
                val place = MapPlace(
                    tr(R.string.dash_dropped_pin), lat, lon, "pin",
                    String.format("%.5f, %.5f", lat, lon),
                )
                if (voiceOn) voiceLocal.speak(tr(R.string.dash_v_pin_dropped))
                showPinSetup(place)
            }
        }

        GpxSession.setTouchTarget(root)

        // Handlebar / Controls pad → same ButtonMap actions as AA (knob = focus, Select = OK).
        if (projected) {
            var focusIdx = 0
            var focusedView: View? = null
            // The app's blue (orange was off-theme).
            val focusColor = ContextCompat.getColor(context, R.color.accent)
            val focusFill = 0x3316BEE8
            val endBar = root.findViewById<View>(R.id.gpx_end_bar)
            fun clearFocusPaint(v: View?) {
                if (v == null) return
                // Never scale focus — 1.18× dragged place names / chips outside the panel.
                v.scaleX = 1f
                v.scaleY = 1f
                v.elevation = 0f
                v.translationZ = 0f
                v.alpha = 1f
                try {
                    v.foreground = null
                } catch (_: Exception) {
                }
            }
            fun paintFocus(v: View) {
                clearFocusPaint(focusedView)
                focusedView = v
                v.scaleX = 1f
                v.scaleY = 1f
                v.elevation = 12f
                v.translationZ = 8f
                v.alpha = 1f
                try {
                    val d = context.resources.displayMetrics.density
                    // Follows the shape: a circle on round buttons, a pill on rows.
                    val ring = android.graphics.drawable.GradientDrawable().apply {
                        setColor(focusFill)
                        setStroke((3 * d).toInt(), focusColor)
                        cornerRadius = minOf(v.width, v.height).coerceAtLeast(1) / 2f
                    }
                    v.foreground = ring
                } catch (_: Exception) {
                }
                try {
                    // Keep focused row inside the ScrollView without expanding past edges.
                    v.requestRectangleOnScreen(
                        android.graphics.Rect(0, 0, v.width.coerceAtLeast(1), v.height.coerceAtLeast(1)),
                        true,
                    )
                } catch (_: Exception) {
                }
            }
            fun collectFocusables(): List<View> {
                val out = ArrayList<View>()
                fun add(v: View?) {
                    if (v == null) return
                    if (v.visibility != View.VISIBLE || !v.isShown || !v.isEnabled) return
                    if (!v.isClickable && !v.isFocusable) return
                    out.add(v)
                }
                fun addChildren(host: ViewGroup?) {
                    if (host == null || host.visibility != View.VISIBLE) return
                    for (i in 0 until host.childCount) add(host.getChildAt(i))
                }
                when {
                    arriveCard.visibility == View.VISIBLE -> {
                        add(root.findViewById(R.id.gpx_arrive_park))
                        add(root.findViewById(R.id.gpx_arrive_find))
                        add(root.findViewById(R.id.gpx_arrive_done))
                    }
                    previewCard.visibility == View.VISIBLE -> {
                        add(root.findViewById(R.id.gpx_preview_go))
                        add(root.findViewById(R.id.gpx_preview_cancel))
                        add(root.findViewById(R.id.gpx_preview_save))
                        add(root.findViewById(R.id.gpx_preview_home))
                        add(root.findViewById(R.id.gpx_preview_marker))
                        addChildren(previewAlts)
                    }
                    searchPanel.visibility == View.VISIBLE -> {
                        addChildren(searchChips)
                        addChildren(searchResults)
                        add(root.findViewById(R.id.gpx_search_go))
                        add(root.findViewById(R.id.gpx_search_close))
                    }
                    menuPanel.visibility == View.VISIBLE -> {
                        add(root.findViewById(R.id.gpx_end))
                        add(root.findViewById(R.id.gpx_park))
                        add(root.findViewById(R.id.gpx_go_home))
                        add(root.findViewById(R.id.gpx_recalc))
                        add(followBtn)
                        add(northBtn)
                        add(muteBtn)
                        add(root.findViewById(R.id.gpx_zoom_out))
                        add(root.findViewById(R.id.gpx_zoom_in))
                        add(root.findViewById(R.id.gpx_menu_close))
                    }
                    else -> {
                        // Navigating: End first so Select stops the route without hunting.
                        if (hudBottom.visibility == View.VISIBLE) add(endBar)
                        if (searchPill.visibility == View.VISIBLE) {
                            add(searchPill)
                        }
                        add(root.findViewById(R.id.gpx_btn_recenter))
                        add(root.findViewById(R.id.gpx_btn_overview))
                        add(root.findViewById(R.id.gpx_btn_zoom_in))
                        add(root.findViewById(R.id.gpx_btn_zoom_out))
                        add(root.findViewById(R.id.gpx_btn_mute))
                        add(root.findViewById(R.id.gpx_btn_north))
                        add(root.findViewById(R.id.gpx_open_menu))
                    }
                }
                return out
            }
            val goBtn = root.findViewById<View>(R.id.gpx_preview_go)
            fun ensureFocus(prefer: String = "default") {
                val list = collectFocusables()
                if (list.isEmpty()) {
                    clearFocusPaint(focusedView)
                    focusedView = null
                    return
                }
                when (prefer) {
                    "go" -> {
                        val i = goBtn?.let { list.indexOf(it) } ?: -1
                        if (i >= 0) focusIdx = i
                    }
                    "end" -> {
                        val i = endBar?.let { list.indexOf(it) } ?: -1
                        if (i >= 0) focusIdx = i
                    }
                    else -> if (focusedView !in list) focusIdx = 0
                }
                focusIdx = focusIdx.coerceIn(0, list.lastIndex)
                paintFocus(list[focusIdx])
            }
            fun moveFocus(delta: Int) {
                val list = collectFocusables()
                if (list.isEmpty()) return
                val cur = focusedView?.let { list.indexOf(it) } ?: -1
                focusIdx = if (cur >= 0) {
                    (cur + delta).mod(list.size)
                } else {
                    0
                }
                paintFocus(list[focusIdx])
            }
            fun defaultPrefer(): String = when {
                previewCard.visibility == View.VISIBLE -> "go"
                liveMode != GpxSession.Mode.FREE_RIDE && !inPreview -> "end"
                else -> "default"
            }
            fun toggleMenu() {
                if (menuPanel.visibility == View.VISIBLE) {
                    hideSheets()
                    ensureFocus(defaultPrefer())
                } else {
                    showMenu()
                    ensureFocus()
                }
            }
            fun toggleSearch() {
                if (searchPanel.visibility == View.VISIBLE) {
                    hideSheets()
                    ensureFocus(defaultPrefer())
                } else {
                    showSearch()
                    ensureFocus()
                }
            }
            fun handleMapKey(code: Int) {
                if (released || !isAlive()) return
                when (code) {
                    AaInput.KEY_ENTER -> {
                        ensureFocus()
                        val v = focusedView
                        if (v != null) v.performClick() else log("[GPX] Select — nothing focused")
                    }
                    AaInput.KEY_BACK -> {
                        when {
                            arriveCard.visibility == View.VISIBLE -> hideArriveCard()
                            previewCard.visibility == View.VISIBLE -> cancelPreview()
                            searchPanel.visibility == View.VISIBLE ||
                                menuPanel.visibility == View.VISIBLE -> hideSheets()
                            else -> log("[GPX] Back — idle")
                        }
                        ensureFocus(defaultPrefer())
                    }
                    // Universal map: ×2 → D-pad ←/→ (focus). HOME (Select hold) = menu.
                    AaInput.KEY_HOME -> toggleMenu()
                    AaInput.KEY_ASSISTANT -> toggleSearch()
                    AaInput.KEY_LEFT, AaInput.KEY_UP -> moveFocus(-1)
                    AaInput.KEY_RIGHT, AaInput.KEY_DOWN -> moveFocus(+1)
                    else -> log("[GPX] unused key $code")
                }
            }
            MapInputBridge.scrollSink = { delta ->
                main.post {
                    if (released || !isAlive()) return@post
                    moveFocus(delta)
                }
            }
            MapInputBridge.keySink = { code ->
                main.post {
                    if (released || !isAlive()) return@post
                    handleMapKey(code)
                }
            }
            onChromeFocus = { prefer ->
                main.post {
                    if (released || !isAlive()) return@post
                    ensureFocus(prefer)
                }
            }
            main.post { ensureFocus(defaultPrefer()) }
            log("[GPX] handlebar focus nav armed (ButtonMap → Map)")
        }

        log(
            "[GPX] dash map — mode=$liveMode " +
                "pts=${track?.points?.size ?: 0} wpt=${track?.waypoints?.size ?: 0} " +
                "len=${liveNav?.let { GpxNav.formatDistance(it.totalM, units) } ?: "—"}",
        )

        fun applyProgress(prog: GpxNav.Progress?, speedKmh: Float, loc: Location) {
            wSpeed.text = GpxNav.formatSpeed(speedKmh, units)
            val nav = liveNav
            val dest = liveDest
            if (prog != null && nav != null) {
                dashLocal.setRouteDone(
                    nav.pointsDone(prog.nearestIndex).map { it.lat to it.lon },
                )
                dashLocal.setRouteRemain(
                    nav.pointsRemain(prog.nearestIndex).map { it.lat to it.lon },
                )
                wTime.text = GpxNav.formatEta(prog.etaSec)
                wEta.text = GpxNav.formatArrival(prog.etaSec)
                wLeft.text = GpxNav.formatDistance(prog.remainM, units)
                wAlt.text = altitudeText(prog.altitudeM, loc)
                statusView.setTextColor(
                    if (prog.offTrackM > 80) statusColorOff else statusColorNormal,
                )
                // The maneuver card always carries content while navigating (Google-style).
                // Off the road: compass vs bearing-to-snap → turn left / right / go ahead
                // until back on the route; then normal turn-by-turn.
                val turn = prog.upcomingTurn
                maneuverRow.visibility = View.VISIBLE
                when {
                    prog.offTrackM > GpxNav.OFF_ROUTE_GUIDE_M -> {
                        val toSnap = GpxNav.bearingDeg(
                            loc.latitude, loc.longitude, prog.snapLat, prog.snapLon,
                        )
                        val dir = GpxNav.dirToFace(bestBearing(), toSnap)
                        cueIcon.setImageResource(GpxNav.iconResFor(dir))
                        cueDist.text = GpxNav.formatDistance(prog.offTrackM, units)
                        cueView.text = GpxNav.joinRouteWord(dir)
                        laneView.visibility = View.GONE
                        if (voiceOn) voiceLocal.onJoinRoute(dir, prog.offTrackM, units)
                    }
                    turn != null -> {
                        cueIcon.setImageResource(GpxNav.iconResFor(turn.dir))
                        cueDist.text = GpxNav.formatDistance(turn.distanceFromRiderM, units)
                        cueView.text = turn.roadName ?: maneuverWord(turn.dir)
                        if (turn.laneLabel != null) {
                            laneView.visibility = View.VISIBLE
                            laneView.text = turn.laneLabel
                        } else {
                            laneView.visibility = View.GONE
                        }
                        if (voiceOn) voiceLocal.onProgress(prog, units, loc.speed)
                    }
                    else -> {
                        // On route, no turn ahead → show the run-in to the destination.
                        cueIcon.setImageResource(R.drawable.ic_man_arrive)
                        cueDist.text = GpxNav.formatDistance(prog.remainM, units)
                        cueView.text = tr(R.string.dash_to, dest?.name ?: GpxSession.trackName)
                        laneView.visibility = View.GONE
                        if (voiceOn) voiceLocal.onProgress(prog, units, loc.speed)
                    }
                }
                nextView.visibility = View.GONE
                if (prog.remainM < 40 && !destArrivedSpoken && canDeclareArrival(prog.remainM)) {
                    destArrivedSpoken = true
                    TripAutoLog.endRide(context)
                    if (voiceOn) voiceLocal.speak(tr(R.string.dash_v_destination_reached))
                    if (autoFinish) {
                        main.postDelayed({
                            finishToFreeRideUi(tr(R.string.dash_arrived), offerParking = true)
                            refreshChrome()
                        }, 2_000L)
                    } else {
                        showArriveCard(dest?.name)
                    }
                }
            } else if (dest != null) {
                val dM = GpxNav.haversineM(loc.latitude, loc.longitude, dest.lat, dest.lon)
                val etaSec = GpxNav.etaSeconds(dM, loc.speed)
                wTime.text = GpxNav.formatEta(etaSec)
                wEta.text = GpxNav.formatArrival(etaSec)
                wLeft.text = GpxNav.formatDistance(dM, units)
                wAlt.text = altitudeText(null, loc)
                dashLocal.setToDest(loc.latitude, loc.longitude, dest.lat, dest.lon)
                // No road polyline yet — compass toward the pin (same left/right/ahead).
                val toDest = GpxNav.bearingDeg(
                    loc.latitude, loc.longitude, dest.lat, dest.lon,
                )
                val dir = GpxNav.dirToFace(bestBearing(), toDest)
                maneuverRow.visibility = View.VISIBLE
                cueIcon.setImageResource(GpxNav.iconResFor(dir))
                cueDist.text = GpxNav.formatDistance(dM, units)
                cueView.text = when (dir) {
                    GpxNav.TurnDir.STRAIGHT, GpxNav.TurnDir.CONTINUE -> NavPhrases.joinRouteWord(dir)
                    else -> GpxNav.joinRouteWord(dir)
                }
                laneView.visibility = View.GONE
                nextView.visibility = View.GONE
                if (voiceOn && dM > GpxNav.OFF_ROUTE_GUIDE_M) {
                    voiceLocal.onJoinRoute(dir, dM, units)
                }
                if (dM < 80 && !destArrivedSpoken && canDeclareArrival(dM)) {
                    destArrivedSpoken = true
                    TripAutoLog.endRide(context)
                    if (voiceOn) voiceLocal.speak(tr(R.string.dash_v_arriving_at, dest.name))
                    if (autoFinish) {
                        main.postDelayed({
                            finishToFreeRideUi(tr(R.string.dash_arrived), offerParking = true)
                            refreshChrome()
                        }, 2_500L)
                    } else {
                        showArriveCard(dest.name)
                    }
                }
            } else {
                wTime.text = "—"
                wLeft.text = "—"
                wEta.text = "—"
                wAlt.text = altitudeText(null, loc)
                maneuverRow.visibility = View.GONE
                laneView.visibility = View.GONE
                nextView.visibility = View.GONE
                statusView.setTextColor(statusColorNormal)
            }
        }

        // Compass turns update the join-route arrow without waiting for a GPS tick.
        onHeadingTick = headingTick@{
            if (released || !isAlive() || inPreview) return@headingTick
            val loc = lastLoc ?: return@headingTick
            val nav = liveNav
            val prog = nav?.progress(
                loc.latitude, loc.longitude, loc.speed,
                if (loc.hasAltitude()) loc.altitude else null, units,
            )
            val needGuide = when {
                prog != null && prog.offTrackM > GpxNav.OFF_ROUTE_GUIDE_M -> true
                prog == null && liveDest != null -> true
                else -> false
            }
            if (needGuide) applyProgress(prog, loc.speed * 3.6f, loc)
        }

        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        locationManager = lm
        val fixFilter = FixFilter()
        val listener = object : LocationListener {
            override fun onLocationChanged(loc: Location) {
                if (!isAlive() || released) return
                if (!fixFilter.accept(
                        loc.provider, loc.latitude, loc.longitude,
                        if (loc.hasAccuracy()) loc.accuracy else null,
                        loc.elapsedRealtimeNanos / 1_000_000L,
                    )
                ) return
                lastLoc = loc
                remainingStops.firstOrNull()?.let { stop ->
                    if (GpxNav.haversineM(loc.latitude, loc.longitude, stop.lat, stop.lon) < 120.0) {
                        remainingStops.removeAt(0)
                        refreshPins()
                        log("[GPX] stop reached: ${stop.name}")
                    }
                }
                syncPlacesIfChanged()
                val speedKmhEarly = loc.speed * 3.6f
                chipSpeed.text = GpxNav.formatSpeed(speedKmhEarly, units)
                chipSpeedUnit?.text = GpxNav.speedUnitLabel(units)
                rideStats.onLocation(loc.latitude, loc.longitude, loc.speed)
                if (lapTimer.onFix(loc.latitude, loc.longitude, loc.time.takeIf { it > 0L }
                        ?: System.currentTimeMillis())
                ) {
                    val h = lapTimer.hud(System.currentTimeMillis())
                    val last = h.lastMs?.let { LapTimer.formatMs(it) } ?: ""
                    statusView.text = tr(R.string.dash_lap_done, "${h.finished}", last)
                    if (voiceOn) voiceLocal.speak(tr(R.string.dash_v_lap, "${h.finished}"))
                    log("[LAP] finished #${h.finished} $last best=${h.bestMs?.let { LapTimer.formatMs(it) }}")
                }
                paintLapHud()
                val alt = if (loc.hasAltitude()) loc.altitude else null
                val dest = liveDest
                if (liveMode == GpxSession.Mode.GPX && !gpxOriented && track != null) {
                    gpxOriented = true
                    val heading = if (loc.hasBearing() && loc.speed > 1.0f) loc.bearing else null
                    val (oriented, flipped) = track!!.orientedForRider(loc.latitude, loc.longitude, heading)
                    if (flipped) {
                        track = oriented
                        liveNav = GpxNav(oriented)
                        log("[GPX] reversed track to match rider heading")
                        if (voiceOn) voiceLocal.speak(tr(R.string.dash_v_reverse_track))
                        refreshTitle()
                    }
                }
                val nav = liveNav
                if (liveMode == GpxSession.Mode.NAV_TO && dest != null && nav == null && !osrmRequested) {
                    osrmRequested = true
                    requestOsrm(loc, "start")
                }
                val now = System.currentTimeMillis()
                if (now - lastSpeedFetchMs > 12_000L) {
                    lastSpeedFetchMs = now
                    OverpassClient.maxspeedAsync(loc.latitude, loc.longitude) { lim ->
                        main.post {
                            if (!isAlive() || released) return@post
                            val label = OverpassClient.formatLimit(lim, units)
                            wLimit.text = label
                            // EU-style round sign: just the number (no yellow "LIMIT" text).
                            if (label.isNotBlank() && label != "—") {
                                chipLimit.visibility = View.VISIBLE
                                chipLimit.text = label
                            } else {
                                chipLimit.visibility = View.GONE
                            }
                        }
                    }
                }
                val prog = nav?.progress(loc.latitude, loc.longitude, loc.speed, alt, units)
                val speedKmh = loc.speed * 3.6f
                statusView.text = when {
                    nav != null -> GpxNav.formatHud(
                        speedKmh, rideStats.avgKmh(), prog, nav.totalM, units, showNextStop,
                    )
                    dest != null -> {
                        val dM = GpxNav.haversineM(
                            loc.latitude, loc.longitude, dest.lat, dest.lon,
                        )
                        "${GpxNav.formatSpeed(speedKmh, units)} ${GpxNav.speedUnitLabel(units)} · " +
                            tr(R.string.dash_dist_to, GpxNav.formatDistance(dM, units), dest.name) + " · " +
                            NavPhrases.hudAverage(GpxNav.formatSpeed(rideStats.avgKmh(), units))
                    }
                    else ->
                        "${GpxNav.formatSpeed(speedKmh, units)} ${GpxNav.speedUnitLabel(units)} · " +
                            tr(R.string.dash_free_ride_lower) + " · " + NavPhrases.hudAverage(GpxNav.formatSpeed(rideStats.avgKmh(), units))
                }
                applyProgress(prog, speedKmh, loc)
                // Auto-reroute: sustained off-route in NAV_TO recalculates from the current spot.
                if (liveMode == GpxSession.Mode.NAV_TO && dest != null && prog != null) {
                    if (prog.offTrackM > 80) {
                        if (offRouteSinceMs == 0L) offRouteSinceMs = now
                        val offForMs = now - offRouteSinceMs
                        val cooledDown = now - lastAutoRerouteMs > 15_000L
                        if (offForMs > 8_000L && cooledDown && loc.hasAccuracy() && loc.accuracy < 60f) {
                            lastAutoRerouteMs = now
                            offRouteSinceMs = 0L
                            log("[GPX] auto-reroute (off ${prog.offTrackM.toInt()}m for ${offForMs / 1000}s)")
                            if (voiceOn) voiceLocal.speak(tr(R.string.dash_v_rerouting))
                            requestOsrm(loc, "recalc")
                        }
                    } else {
                        offRouteSinceMs = 0L
                    }
                }
                val moving = loc.hasSpeed() && loc.speed > 1.2f
                val brng = when {
                    loc.hasBearing() && moving -> loc.bearing
                    headingUp && haveDeviceHeading -> deviceHeading
                    prog != null -> prog.trackBearingDeg
                    dest != null -> GpxNav.bearingDeg(
                        loc.latitude, loc.longitude, dest.lat, dest.lon,
                    )
                    else -> 0f
                }
                // Glue the puck to the route line when we're clearly on it — smooth, no
                // hopping between sparse points or landing ahead/behind the road.
                val onRoute = prog != null && prog.offTrackM < 40.0
                val meLat = if (onRoute) prog!!.snapLat else loc.latitude
                val meLon = if (onRoute) prog!!.snapLon else loc.longitude
                dashLocal.setMe(meLat, meLon, brng)
                if (follow && !inPreview) {
                    val z = if (speedZoom) followZoom(speedKmh) else if (projected) 17.2 else 16.0
                    dashLocal.follow(
                        meLat, meLon, brng, z,
                        headingUp = headingUp,
                        moving = moving,
                    )
                    lastMapBearing = if (headingUp) brng else 0f
                    quickNorth.rotation = if (headingUp) -lastMapBearing else 0f
                }
            }
            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }
        locationListener = listener
        try {
            val ok = ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.ACCESS_FINE_LOCATION,
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (ok) {
                val provider = when {
                    lm.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
                    lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
                    else -> null
                }
                var subscribed = false
                var fused = false
                // Android 12+: the fused provider blends GPS with motion sensors (steadier arrow,
                // keeps tracking in tunnels / urban canyons). It already includes GPS, so we don't
                // also subscribe to raw GPS — two slightly different positions would jitter.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    lm.allProviders.contains(LocationManager.FUSED_PROVIDER) &&
                    lm.isProviderEnabled(LocationManager.FUSED_PROVIDER)
                ) {
                    lm.requestLocationUpdates(
                        LocationManager.FUSED_PROVIDER,
                        LocationRequest.Builder(500L)
                            .setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
                            .build(),
                        ContextCompat.getMainExecutor(context),
                        listener,
                    )
                    subscribed = true
                    fused = true
                    log("[GPX] location: fused provider (high accuracy)")
                } else if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                    lm.requestLocationUpdates(
                        LocationManager.GPS_PROVIDER, 800L, 1.5f, listener, Looper.getMainLooper(),
                    )
                    subscribed = true
                }
                // Network fixes only fill gaps (no GPS yet / indoors) — FixFilter drops them while
                // GPS is answering.
                if (!fused && lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                    lm.requestLocationUpdates(
                        LocationManager.NETWORK_PROVIDER, 2_000L, 5f, listener,
                        Looper.getMainLooper(),
                    )
                    subscribed = true
                }
                if (subscribed) {
                    listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
                        .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
                        .maxByOrNull { it.time }
                        ?.let { listener.onLocationChanged(it) }
                } else {
                    statusView.text = tr(R.string.dash_no_gps)
                }
            } else {
                statusView.text = tr(R.string.dash_location_off)
            }
        } catch (e: Exception) {
            log("[GPX] location failed: $e")
            statusView.text = tr(R.string.dash_gps_error)
        }
        // Same auto-log path as AA projection — rides on the built-in map land in Saved trips.
        TripAutoLog.setMapUiLive(context, true)
        return true
    }

    private fun maneuverWord(dir: GpxNav.TurnDir): String = NavPhrases.maneuverWord(dir)

    fun applyTheme() {
        dash?.applyTheme(NightPrefs.isNightNow(context))
    }

    /** Phone keeps configChanges so layout-land isn't re-inflated on rotate — adapt here. */
    fun onConfigurationChanged() {
        if (released) return
        val navigating = root.findViewById<View>(R.id.gpx_hud)?.visibility == View.VISIBLE
        adaptChromeLayout(navigating)
    }

    /**
     * Waze-style chrome that works on any size:
     * - Portrait: full-width top banner + full-width bottom metrics.
     * - Landscape: compact left cards with a hard max width + FAB lane on the right,
     *   FABs parked bottom-right so they never sit under the bars.
     */
    private fun adaptChromeLayout(navigating: Boolean = false) {
        val hud = root.findViewById<LinearLayout>(R.id.gpx_hud) ?: return
        val bottom = root.findViewById<LinearLayout>(R.id.gpx_hud_bottom) ?: return
        val fabs = root.findViewById<LinearLayout>(R.id.gpx_quick_bar) ?: return
        val searchPill = root.findViewById<View>(R.id.gpx_search_pill)
        val speedChip = root.findViewById<View>(R.id.gpx_speed_chip)
        val cue = root.findViewById<TextView>(R.id.gpx_cue)
        val cueDist = root.findViewById<TextView>(R.id.gpx_cue_dist)
        val cueIcon = root.findViewById<ImageView>(R.id.gpx_cue_icon)
        val altCol = (root.findViewById<View>(R.id.gpx_l_alt)?.parent as? View)
        val wTime = root.findViewById<TextView>(R.id.gpx_w_time)
        val wLeft = root.findViewById<TextView>(R.id.gpx_w_left)
        val wEta = root.findViewById<TextView>(R.id.gpx_w_eta)
        val wAlt = root.findViewById<TextView>(R.id.gpx_w_alt)
        val d = root.resources.displayMetrics.density
        val land = root.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val fabLane = (88 * d).toInt()
        val edge = (8 * d).toInt()

        fun lpOf(v: View): FrameLayout.LayoutParams {
            val cur = v.layoutParams
            val lp = if (cur is FrameLayout.LayoutParams) {
                FrameLayout.LayoutParams(cur) // copy — mutating in place sometimes ignores gravity
            } else {
                FrameLayout.LayoutParams(cur?.width ?: ViewGroup.LayoutParams.WRAP_CONTENT,
                    cur?.height ?: ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            v.layoutParams = lp
            return lp
        }

        // Bottom bar, Google Maps style: time left, distance, arrival time — no altitude and no
        // column titles (speed/limit live on the gauge).
        altCol?.visibility = View.GONE
        listOfNotNull(wTime, wLeft, wEta).forEach { tv ->
            val title = (tv.parent as? ViewGroup)?.getChildAt(0)
            if (title is TextView && title !== tv) title.visibility = View.GONE
        }
        wTime?.setTextColor(ContextCompat.getColor(context, R.color.accent))
        listOfNotNull(wLeft, wEta).forEach { it.setTextColor(Color.WHITE) }
        // Distance before the arrival time: moved once, the views (and what writes them) stay.
        val leftCol = wLeft?.parent as? View
        val etaCol = wEta?.parent as? View
        val metricsCols = leftCol?.parent as? ViewGroup
        if (metricsCols != null && etaCol?.parent === metricsCols &&
            metricsCols.indexOfChild(leftCol) > metricsCols.indexOfChild(etaCol)
        ) {
            metricsCols.removeView(leftCol)
            metricsCols.addView(leftCol, metricsCols.indexOfChild(etaCol))
        }

        // End sits beside the metrics in landscape (one compact row) and on the row under them in
        // portrait (four stats + End never fit a narrow phone). HudViewActivity keeps its views
        // across rotations (configChanges), so move the button rather than rely on layout-land.
        val endBar = root.findViewById<View>(R.id.gpx_end_bar)
        val metricsRow = bottom.getChildAt(0) as? LinearLayout
        val statusRow = bottom.getChildAt(1) as? LinearLayout
        val endHost = if (land) metricsRow else statusRow
        // Landscape: first in the card (Google Maps' red ✕); portrait: after the metrics.
        val endInPlace = endBar?.parent === endHost && (!land || endHost?.indexOfChild(endBar) == 0)
        if (endBar != null && endHost != null && !endInPlace) {
            (endBar.parent as? ViewGroup)?.removeView(endBar)
            endHost.addView(
                endBar,
                if (land) 0 else endHost.childCount,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    if (land) marginEnd = (16 * d).toInt() else marginStart = (12 * d).toInt()
                },
            )
        }
        (endBar as? Button)?.let { styleEndButton(it, round = land) }

        // Keep search pill + search sheet clear of the punch-hole / status bar.
        searchPill?.let {
            lpOf(it).apply {
                gravity = Gravity.TOP or Gravity.START
                marginStart = (12 * d).toInt() + insetL
                topMargin = insetT + edge
                marginEnd = (12 * d).toInt() + insetR
            }
        }
        root.findViewById<View>(R.id.gpx_search_panel)?.setPadding(
            0, insetT, 0, 0,
        )

        if (land) {
            // Bike projection: denser chrome so FABs/speed don't cover TIME/ARRIVE/LEFT.
            // Phones: scale with the screen height so a small 360dp-tall phone gets compact
            // cards and a tablet gets bigger ones, instead of one fixed size for all.
            val k = (root.resources.configuration.screenHeightDp / 400f).coerceIn(0.85f, 1.3f)
            // Time left reads first; distance and arrival time are the detail.
            val timeSp = if (projected) 28f else 26f * k
            val detailSp = if (projected) 22f else 20f * k
            // Directions read at a glance from the saddle: big distance, big street name.
            val cueSp = if (projected) 24f else 19f * k
            val cueDistSp = if (projected) 42f else 30f * k
            val fabEnd = if (projected) (6 * d).toInt() + insetR else (12 * d).toInt() + insetR
            val speedBottom = if (projected) {
                // Clear the metrics card (~72dp) + gap so the gauge sits above TIME/ARRIVE/LEFT.
                (88 * d).toInt() + insetB
            } else {
                (12 * d).toInt() + insetB
            }

            // Left cards — roomy, content centered in each cell; leave FAB lane on the right.
            hud.setBackgroundResource(R.drawable.bg_nav_card)
            bottom.setBackgroundResource(R.drawable.bg_nav_card)
            hud.gravity = Gravity.CENTER_VERTICAL
            // Directions centred over the bottom bar (between the left edge and the round buttons).
            // FrameLayout shifts a centred child by the whole margin difference: half of the
            // bar's offset on the left keeps the card on the bar's axis.
            val barStart = edge + insetL
            val barEnd = fabLane + insetR
            lpOf(hud).apply {
                width = ViewGroup.LayoutParams.WRAP_CONTENT
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                marginStart = (barStart + barEnd) / 2
                topMargin = edge + insetT
                marginEnd = barEnd
                leftMargin = marginStart
                rightMargin = marginEnd
            }
            hud.setPadding(
                (20 * d).toInt(), (14 * d).toInt(), (26 * d).toInt(), (14 * d).toInt(),
            )
            // The turn arrow as big as the distance beside it.
            if (projected) {
                (cueIcon?.layoutParams)?.let { ilp ->
                    ilp.width = (84 * d).toInt()
                    ilp.height = (84 * d).toInt()
                    cueIcon.layoutParams = ilp
                }
            }
            // Plenty of width in landscape — don't clip road names early.
            cue?.maxWidth = (440 * d).toInt()
            cue?.maxEms = 24
            cue?.includeFontPadding = false
            cueDist?.includeFontPadding = false
            cueDist?.textSize = cueDistSp
            cue?.textSize = cueSp
            root.findViewById<View>(R.id.gpx_maneuver_row)?.let { row ->
                if (row is LinearLayout) row.gravity = Gravity.CENTER_VERTICAL
            }

            // Google Maps' bar: the whole width left of the round buttons; End, then time left,
            // distance and arrival time in equal cells split by thin lines.
            lpOf(bottom).apply {
                width = ViewGroup.LayoutParams.MATCH_PARENT
                gravity = Gravity.BOTTOM or Gravity.START
                marginStart = edge + insetL
                bottomMargin = bottomGap() + insetB
                marginEnd = fabLane + insetR
                leftMargin = marginStart
                rightMargin = marginEnd
            }
            bottom.setPadding((10 * d).toInt(), (10 * d).toInt(), (10 * d).toInt(), (10 * d).toInt())
            metricsRow?.let { row ->
                row.layoutParams = row.layoutParams.also { it.width = ViewGroup.LayoutParams.MATCH_PARENT }
                row.gravity = Gravity.CENTER_VERTICAL
                row.showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
                row.dividerDrawable = GradientDrawable().apply {
                    setColor(0xFF3A4352.toInt())
                    setSize((1 * d).toInt().coerceAtLeast(1), (32 * d).toInt())
                }
            }
            wTime?.textSize = timeSp
            listOfNotNull(wLeft, wEta).forEach { it.textSize = detailSp }
            listOfNotNull(wTime, wLeft, wEta).forEach { tv ->
                tv.includeFontPadding = false
                tv.gravity = Gravity.CENTER
                tv.maxLines = 1
                val col = tv.parent as? LinearLayout ?: return@forEach
                col.gravity = Gravity.CENTER
                col.orientation = LinearLayout.VERTICAL
                col.minimumWidth = 0
                val lp = (col.layoutParams as? LinearLayout.LayoutParams)
                    ?: LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT)
                lp.width = 0
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
                lp.weight = 1f
                lp.marginStart = 0
                lp.marginEnd = 0
                col.layoutParams = lp
                tv.layoutParams = tv.layoutParams.also { it.width = ViewGroup.LayoutParams.MATCH_PARENT }
            }
            (endBar?.layoutParams as? LinearLayout.LayoutParams)?.let { elp ->
                elp.marginEnd = (10 * d).toInt()
                endBar.layoutParams = elp
            }
            // Status line under the metrics adds empty vertical space — fold into the row via End.
            root.findViewById<View>(R.id.gpx_status)?.visibility = View.GONE

            // FABs flush END on the bike (same fix as phone portrait); phone landscape keeps a small inset.
            lpOf(fabs).apply {
                width = ViewGroup.LayoutParams.WRAP_CONTENT
                height = ViewGroup.LayoutParams.WRAP_CONTENT
                gravity = Gravity.TOP or Gravity.END
                marginEnd = fabEnd
                rightMargin = fabEnd
                topMargin = edge + insetT
                bottomMargin = 0
                marginStart = 0
                leftMargin = 0
            }
            spreadRoundButtons(fabs, top = edge + insetT, bottom = bottomGap() + insetB)
            // Horizontal speed + limit, flush with the metrics bar bottom, left of the FAB lane.
            speedChip?.visibility = View.VISIBLE
            val gauge = speedChip?.findViewById<View>(R.id.gpx_chip_speed)?.parent as? View
            if (projected && gauge != null) {
                val glp = gauge.layoutParams
                glp.width = (84 * d).toInt()
                glp.height = (84 * d).toInt()
                gauge.layoutParams = glp
            }
            if (!projected && gauge != null) {
                val glp = gauge.layoutParams
                glp.width = (84 * d).toInt()
                glp.height = (84 * d).toInt()
                gauge.layoutParams = glp
            }
            root.findViewById<TextView>(R.id.gpx_chip_speed)?.textSize = 32f
            root.findViewById<TextView>(R.id.gpx_chip_speed_unit)?.textSize = if (projected) 11f else 12f
            val limitTv = root.findViewById<TextView>(R.id.gpx_chip_limit)
            limitTv?.textSize = 26f
            (limitTv?.layoutParams as? ViewGroup.MarginLayoutParams)?.let { mlp ->
                mlp.topMargin = 0
                mlp.marginStart = (10 * d).toInt()
                mlp.width = (66 * d).toInt()
                mlp.height = (66 * d).toInt()
                limitTv.layoutParams = mlp
            }
            (speedChip as? LinearLayout)?.orientation = LinearLayout.HORIZONTAL
            (speedChip as? LinearLayout)?.gravity = Gravity.CENTER_VERTICAL
            speedChip?.let {
                // Bottom-left, just above the bar ([placeGauge] lifts it once the bar is laid out).
                lpOf(it).apply {
                    gravity = Gravity.BOTTOM or Gravity.START
                    marginStart = edge + insetL
                    leftMargin = marginStart
                    bottomMargin = bottomGap() + insetB
                    topMargin = 0
                    marginEnd = 0
                    rightMargin = 0
                }
            }
        } else {
            // Portrait: bar paints under the punch-hole; content padded below the camera.
            hud.setBackgroundResource(R.drawable.bg_nav_top_edge)
            bottom.setBackgroundResource(R.drawable.bg_nav_bottom_edge)
            hud.gravity = Gravity.CENTER
            lpOf(hud).apply {
                width = ViewGroup.LayoutParams.MATCH_PARENT
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                marginStart = 0
                marginEnd = 0
                leftMargin = 0
                rightMargin = 0
                topMargin = 0 // extend under cutout
            }
            hud.setPadding(
                (16 * d).toInt() + insetL,
                insetT + (10 * d).toInt(), // text/icons clear of punch-hole
                (16 * d).toInt() + insetR,
                (12 * d).toInt(),
            )
            cue?.maxWidth = (420 * d).toInt()
            cue?.maxEms = 20
            cueDist?.textSize = 32f
            cue?.textSize = 20f

            lpOf(bottom).apply {
                width = ViewGroup.LayoutParams.MATCH_PARENT
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                marginStart = 0
                marginEnd = 0
                leftMargin = 0
                rightMargin = 0
                bottomMargin = insetB
            }
            bottom.setPadding(
                (12 * d).toInt() + insetL,
                (10 * d).toInt(),
                (12 * d).toInt() + insetR,
                (10 * d).toInt(),
            )
            metricsRow?.showDividers = LinearLayout.SHOW_DIVIDER_NONE
            // Compact metrics so "12.3 km" fits; End lives on the row below.
            listOfNotNull(wTime, wEta, wAlt).forEach {
                it.textSize = 22f
                it.maxLines = 1
                it.ellipsize = android.text.TextUtils.TruncateAt.END
                it.gravity = Gravity.CENTER_HORIZONTAL
                it.includeFontPadding = false
            }
            wLeft?.textSize = 24f
            wLeft?.maxLines = 1
            wLeft?.ellipsize = android.text.TextUtils.TruncateAt.END
            wLeft?.gravity = Gravity.CENTER_HORIZONTAL
            wLeft?.includeFontPadding = false
            listOfNotNull(wTime, wEta, wLeft, wAlt).forEach { tv ->
                val col = tv.parent as? LinearLayout ?: return@forEach
                col.gravity = Gravity.CENTER_HORIZONTAL
                col.minimumWidth = 0
                val lp = (col.layoutParams as? LinearLayout.LayoutParams)
                    ?: LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                lp.width = 0
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
                lp.weight = if (tv === wLeft) 1.2f else 1f
                lp.marginEnd = 0
                col.layoutParams = lp
                tv.layoutParams = tv.layoutParams.also { it.width = ViewGroup.LayoutParams.MATCH_PARENT }
            }
            (bottom.getChildAt(0) as? LinearLayout)?.gravity = Gravity.CENTER_VERTICAL
            root.findViewById<View>(R.id.gpx_status)?.visibility = View.VISIBLE

            // Pin FABs flush to the right edge (clear any leftover left margins from land).
            lpOf(fabs).apply {
                width = ViewGroup.LayoutParams.WRAP_CONTENT
                height = ViewGroup.LayoutParams.WRAP_CONTENT
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                marginStart = 0
                leftMargin = 0
                marginEnd = (8 * d).toInt() + insetR
                rightMargin = marginEnd
                topMargin = 0
                bottomMargin = 0
            }
            fabs.bringToFront()
            // Gauge sits under the top banner while navigating (banner is full-bleed).
            speedChip?.visibility = View.VISIBLE
            (speedChip?.findViewById<View>(R.id.gpx_chip_speed)?.parent as? View)?.let { gauge ->
                val glp = gauge.layoutParams
                glp.width = (80 * d).toInt()
                glp.height = (80 * d).toInt()
                gauge.layoutParams = glp
            }
            root.findViewById<TextView>(R.id.gpx_chip_speed)?.textSize = 30f
            root.findViewById<TextView>(R.id.gpx_chip_speed_unit)?.textSize = 11f
            root.findViewById<TextView>(R.id.gpx_chip_limit)?.textSize = 20f
            speedChip?.let {
                lpOf(it).apply {
                    gravity = Gravity.BOTTOM or Gravity.START
                    marginStart = (12 * d).toInt() + insetL
                    leftMargin = marginStart
                    bottomMargin = (12 * d).toInt() + insetB
                    marginEnd = 0
                    rightMargin = 0
                    topMargin = 0
                }
            }
        }
        hud.requestLayout()
        bottom.requestLayout()
        fabs.requestLayout()
        speedChip?.requestLayout()
        root.post { placeGauge() }
    }

    /**
     * Keep the speed gauge clear of the bottom data card on any screen: portrait sits it just
     * above the card; landscape keeps it beside the card, or lifts it above the card when the
     * screen is too narrow for both side by side. Uses measured sizes, not guesses.
     */
    /**
     * Landscape: the round map buttons share the whole right edge, from [top] to [bottom], each
     * as big as the height allows (at most 72dp), evenly spaced.
     */
    private fun spreadRoundButtons(fabs: LinearLayout, top: Int, bottom: Int) {
        val d = root.resources.displayMetrics.density
        val buttons = (0 until fabs.childCount).map { fabs.getChildAt(it) }.filter { it.visibility != View.GONE }
        if (buttons.isEmpty()) return
        // The screen's own height: the views may not be laid out yet.
        val screenH = root.height.takeIf { it > 0 }
            ?: (root.resources.configuration.screenHeightDp * d).toInt()
        val avail = screenH - top - bottom
        val minGap = (8 * d).toInt()
        val size = ((avail - minGap * (buttons.size - 1)) / buttons.size)
            .coerceIn((48 * d).toInt(), (72 * d).toInt())
        val gap = if (buttons.size > 1) {
            ((avail - size * buttons.size) / (buttons.size - 1)).coerceAtLeast(minGap)
        } else {
            0
        }
        buttons.forEachIndexed { i, b ->
            val lp = b.layoutParams as LinearLayout.LayoutParams
            lp.width = size
            lp.height = size
            lp.topMargin = if (i == 0) 0 else gap
            b.layoutParams = lp
            // The icon about half the button.
            val pad = size / 4
            b.setPadding(pad, pad, pad, pad)
        }
    }

    /**
     * End: in landscape a round dark button with a white ✕, like the round map buttons; in
     * portrait a dark "End" pill. Drawn here: the dash inflates plain Buttons, so the Material
     * style of the layout doesn't apply on the bike.
     */
    private fun styleEndButton(end: Button, round: Boolean) {
        val d = root.resources.displayMetrics.density
        // The map buttons' dark fill and fine edge (bg_fab_circle), not a red that clashes.
        val shape = GradientDrawable().apply {
            setColor(0xF01E2430.toInt())
            setStroke((1 * d).toInt().coerceAtLeast(1), 0x33FFFFFF)
            if (round) shape = GradientDrawable.OVAL else cornerRadius = 24 * d
        }
        val ripple = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), shape, null)
        // Round: the ✕ is an icon laid exactly in the middle (a text glyph sits off-centre).
        val cross = if (round) {
            ContextCompat.getDrawable(context, R.drawable.ic_dash_close)?.mutate()?.apply { setTint(Color.WHITE) }
        } else {
            null
        }
        end.background = if (cross != null) {
            LayerDrawable(arrayOf(ripple, cross)).apply {
                val icon = (34 * d).toInt()
                setLayerSize(1, icon, icon)
                setLayerGravity(1, Gravity.CENTER)
            }
        } else {
            ripple
        }
        end.backgroundTintList = null
        end.stateListAnimator = null
        end.setTextColor(Color.WHITE)
        end.isAllCaps = false
        end.includeFontPadding = false
        end.gravity = Gravity.CENTER
        end.typeface = Typeface.DEFAULT_BOLD
        end.minWidth = 0
        end.minimumWidth = 0
        end.minHeight = 0
        end.minimumHeight = 0
        val lp = end.layoutParams
        if (round) {
            val size = (56 * d).toInt()
            end.text = null
            end.contentDescription = tr(R.string.dash_end)
            end.setPadding(0, 0, 0, 0)
            lp?.width = size
            lp?.height = size
        } else {
            end.text = tr(R.string.dash_end)
            end.textSize = 16f
            end.contentDescription = null
            end.setPadding((20 * d).toInt(), (10 * d).toInt(), (20 * d).toInt(), (10 * d).toInt())
            lp?.width = ViewGroup.LayoutParams.WRAP_CONTENT
            lp?.height = ViewGroup.LayoutParams.WRAP_CONTENT
        }
        end.layoutParams = lp
    }

    /** Space under the bottom card and the speed bubble in landscape: clear of the panel's edge. */
    private fun bottomGap(): Int = (18 * root.resources.displayMetrics.density).toInt()

    private fun placeGauge() {
        val chip = root.findViewById<View>(R.id.gpx_speed_chip) ?: return
        val bottom = root.findViewById<View>(R.id.gpx_hud_bottom) ?: return
        val lp = chip.layoutParams as? FrameLayout.LayoutParams ?: return
        val d = root.resources.displayMetrics.density
        val land = root.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val gap = (12 * d).toInt()
        val card = bottom.visibility == View.VISIBLE && bottom.height > 0
        val want = when {
            !card -> (if (land) bottomGap() else gap) + insetB
            !land -> insetB + bottom.height + gap
            chip.width > 0 && bottom.right + gap > chip.left -> bottomGap() + insetB + bottom.height + gap
            else -> bottomGap() + insetB
        }
        if (lp.bottomMargin != want) {
            lp.bottomMargin = want
            chip.layoutParams = lp
        }
    }

    fun release() {
        if (released) return
        released = true
        lapTimer.stop()
        MapInputBridge.clear()
        DashRemote.setHandler(null)
        DashRemote.setPlaceHandler(null)
        main.removeCallbacksAndMessages(null)
        locationListener?.let { listener ->
            try { locationManager?.removeUpdates(listener) } catch (_: Exception) {}
        }
        locationListener = null
        compassListener?.let { cl ->
            try { sensorManager?.unregisterListener(cl) } catch (_: Exception) {}
        }
        compassListener = null
        sensorManager = null
        try { voice?.shutdown() } catch (_: Exception) {}
        voice = null
        try {
            dash?.onPause()
            dash?.onStop()
            dash?.onDestroy()
        } catch (_: Exception) {}
        dash = null
        GpxSession.clearTouchTarget()
        // End map-side auto-log unless AA is still streaming (shared recorder stays up then).
        TripAutoLog.setMapUiLive(context, false)
    }
}
