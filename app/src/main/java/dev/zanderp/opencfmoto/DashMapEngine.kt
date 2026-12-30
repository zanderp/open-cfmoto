// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.view.Choreographer
import android.view.ViewGroup
import android.widget.FrameLayout
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView as LibreMapView

/**
 * Dash map: MapLibre vector (sharp at any zoom, real night style, 3D tilt) on the phone preview
 * and on the bike Presentation / VirtualDisplay.
 *
 * On the bike MapLibre runs in TextureView mode. Its default GLSurfaceView is a separate surface
 * the VirtualDisplay composites on its own clock, so the H.264 encoder sometimes grabbed half-drawn
 * frames (block artifacts while moving, or a blank map). A TextureView draws inside the normal view
 * hierarchy, in step with the rest of the dash. [MapPrefs.bikeClassicMap] switches the bike back
 * to the old osmdroid raster engine for dashes where that still misbehaves.
 *
 * The rider arrow glides between GPS fixes (see [glideTo]) instead of hopping once per fix.
 */
class DashMapEngine(
    private val context: Context,
    host: FrameLayout,
) {
    private val onPhone = context is Activity
    private val useLibre: Boolean = onPhone || !MapPrefs.bikeClassicMap(context)
    private val libreView: LibreMapView?
    private val libre: MapLibreDashController?
    private val osm: DashMapController?

    init {
        if (useLibre) {
            AppHttp.ensureCellularUplink()
            try {
                org.maplibre.android.module.http.HttpRequestUtil.setOkHttpClient(AppHttp.mapLibreOkHttpClient())
            } catch (_: Exception) {
            }
            val mv = if (onPhone) {
                LibreMapView(context)
            } else {
                LibreMapView(context, MapLibreMapOptions.createFromAttributes(context).textureMode(true))
            }
            host.addView(
                mv, 0,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            libreView = mv
            libre = MapLibreDashController(context, mv)
            osm = null
            LogBus.log(
                if (onPhone) "[MAP] engine=MapLibre (phone preview)"
                else "[MAP] engine=MapLibre texture mode (bike)",
            )
        } else {
            libreView = null
            libre = null
            osm = DashMapController(context, host)
            LogBus.log("[MAP] engine=osmdroid (bike, classic map setting)")
        }
    }

    // --- Rider arrow glide ---------------------------------------------------------------------
    // A fix arrives every ~0.5-1 s. Drawing it as-is makes the arrow (and the followed camera)
    // hop; like Waze / Google Maps we slide from what's on screen to each new fix over about one
    // fix interval.

    private class FollowCam(val zoom: Double, val headingUp: Boolean, val moving: Boolean)

    private var shownLat = Double.NaN
    private var shownLon = 0.0
    private var shownBrg = 0f
    private var shownZoom = Double.NaN
    private var fromLat = 0.0
    private var fromLon = 0.0
    private var fromBrg = 0f
    private var fromZoom = 0.0
    private var toLat = Double.NaN
    private var toLon = 0.0
    private var toBrg = 0f
    private var glideStartMs = 0L
    private var glideMs = 1L
    private var lastTargetMs = 0L
    private var lastDrawNs = 0L
    private var cam: FollowCam? = null
    private var gliding = false
    private val choreographer = Choreographer.getInstance()

    private val frame = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!gliding) return
            val t = ((SystemClock.uptimeMillis() - glideStartMs).toDouble() / glideMs).coerceIn(0.0, 1.0)
            // ~30 fps is plenty for a map and keeps the bike's video encoder relaxed.
            if (t >= 1.0 || frameTimeNanos - lastDrawNs >= FRAME_NS) {
                lastDrawNs = frameTimeNanos
                val zoom = cam?.let { fromZoom + (it.zoom - fromZoom) * t }
                draw(
                    fromLat + (toLat - fromLat) * t,
                    fromLon + (toLon - fromLon) * t,
                    fromBrg + angleDelta(fromBrg, toBrg) * t.toFloat(),
                    zoom,
                )
            }
            if (t >= 1.0) gliding = false else choreographer.postFrameCallback(this)
        }
    }

    private fun glideTo(lat: Double, lon: Double, bearingDeg: Float, follow: FollowCam?) {
        val now = SystemClock.uptimeMillis()
        if (lat == toLat && lon == toLon && bearingDeg == toBrg) {
            // Same fix again (setMe then follow on one GPS tick): just pick up the camera mode.
            if (follow != null && cam == null) fromZoom = if (shownZoom.isNaN()) follow.zoom else shownZoom
            cam = follow
            if (!gliding) draw(lat, lon, bearingDeg, follow?.zoom)
            return
        }
        val far = shownLat.isNaN() ||
            GpxNav.haversineM(shownLat, shownLon, lat, lon) > SNAP_M
        cam = follow
        toLat = lat
        toLon = lon
        toBrg = bearingDeg
        if (far) {
            stopGlide()
            lastTargetMs = now
            draw(lat, lon, bearingDeg, follow?.zoom)
            return
        }
        fromLat = shownLat
        fromLon = shownLon
        fromBrg = shownBrg
        fromZoom = if (shownZoom.isNaN()) follow?.zoom ?: 0.0 else shownZoom
        glideStartMs = now
        glideMs = (now - lastTargetMs).coerceIn(GLIDE_MIN_MS, GLIDE_MAX_MS)
        lastTargetMs = now
        if (!gliding) {
            gliding = true
            choreographer.postFrameCallback(frame)
        }
    }

    private fun draw(lat: Double, lon: Double, bearingDeg: Float, zoom: Double?) {
        shownLat = lat
        shownLon = lon
        shownBrg = bearingDeg
        val c = cam
        if (c != null && zoom != null) {
            shownZoom = zoom
            libre?.follow(lat, lon, bearingDeg, zoom, c.headingUp, c.moving, easeMs = 0)
            osm?.follow(lat, lon, bearingDeg, zoom, c.headingUp, c.moving)
        } else {
            libre?.setMe(lat, lon, bearingDeg)
            osm?.setMe(lat, lon, bearingDeg)
        }
    }

    private fun stopGlide() {
        gliding = false
        choreographer.removeFrameCallback(frame)
    }

    /** Another camera move (overview, recenter, zoom buttons): stop steering the camera. */
    private fun releaseCamera() {
        cam = null
        shownZoom = Double.NaN
    }

    private fun angleDelta(from: Float, to: Float): Float = ((to - from + 540f) % 360f) - 180f

    fun onCreate(savedInstanceState: Bundle?) {
        libre?.onCreate(savedInstanceState)
        osm?.onCreate(savedInstanceState)
    }

    fun onResume() {
        libre?.onResume()
        osm?.onResume()
    }

    fun onPause() {
        stopGlide()
        libre?.onPause()
        osm?.onPause()
    }

    fun onStop() {
        libre?.onStop()
        osm?.onStop()
    }

    fun onDestroy() {
        stopGlide()
        try { libre?.onDestroy() } catch (_: Exception) {}
        try { osm?.onDestroy() } catch (_: Exception) {}
    }

    fun setBuildings3d(enabled: Boolean) {
        libre?.setBuildings3d(enabled)
        osm?.setBuildings3d(enabled)
    }

    /** Bigger rider arrow, pins and stops (MapLibre; the classic map keeps its own). */
    fun setMarkerScale(scale: Float) {
        libre?.setMarkerScale(scale)
    }

    /** Thicker route lines (MapLibre; the classic map keeps its own). */
    fun setLineScale(scale: Float) {
        libre?.setLineScale(scale)
    }

    fun applyTheme(night: Boolean) {
        libre?.applyTheme(night)
        osm?.applyTheme(night)
    }

    fun setRouteRemain(points: List<Pair<Double, Double>>) {
        libre?.setRouteRemain(points)
        osm?.setRouteRemain(points)
    }

    fun setRouteDone(points: List<Pair<Double, Double>>) {
        libre?.setRouteDone(points)
        osm?.setRouteDone(points)
    }

    fun setPreviewRoute(points: List<Pair<Double, Double>>) {
        libre?.setPreviewRoute(points)
        osm?.setPreviewRoute(points)
    }

    fun setPreviewRoutes(
        selected: List<Pair<Double, Double>>,
        alternatives: List<List<Pair<Double, Double>>>,
    ) {
        libre?.setPreviewRoutes(selected, alternatives)
        osm?.setPreviewRoutes(selected, alternatives)
    }

    fun clearPreviewRoute() {
        libre?.clearPreviewRoute()
        osm?.clearPreviewRoute()
    }

    fun setToDest(fromLat: Double, fromLon: Double, toLat: Double, toLon: Double) {
        libre?.setToDest(fromLat, fromLon, toLat, toLon)
        osm?.setToDest(fromLat, fromLon, toLat, toLon)
    }

    fun clearToDest() {
        libre?.clearToDest()
        osm?.clearToDest()
    }

    fun clearRoutes() {
        libre?.clearRoutes()
        osm?.clearRoutes()
    }

    fun setMe(lat: Double, lon: Double, bearingDeg: Float = 0f) {
        glideTo(lat, lon, bearingDeg, follow = null)
    }

    fun setDestination(place: MapPlace?) {
        libre?.setDestination(place)
        osm?.setDestination(place)
    }

    fun setPins(places: List<MapPlace>) {
        libre?.setPins(places)
        osm?.setPins(places)
    }

    fun follow(
        lat: Double,
        lon: Double,
        bearingDeg: Float,
        zoom: Double,
        headingUp: Boolean = true,
        moving: Boolean = true,
    ) {
        glideTo(lat, lon, bearingDeg, FollowCam(zoom, headingUp, moving))
    }

    fun setCenter(lat: Double, lon: Double, zoom: Double = 16.0) {
        releaseCamera()
        libre?.setCenter(lat, lon, zoom)
        osm?.setCenter(lat, lon, zoom)
    }

    fun zoomToRoute(points: List<Pair<Double, Double>>, padPx: Int = 72) {
        releaseCamera()
        libre?.zoomToRoute(points, padPx)
        osm?.zoomToRoute(points, padPx)
    }

    fun zoomToRoutes(routes: List<List<Pair<Double, Double>>>) {
        releaseCamera()
        libre?.zoomToRoutes(routes)
        osm?.zoomToRoutes(routes)
    }

    fun zoomBy(delta: Double) {
        releaseCamera()
        libre?.zoomBy(delta)
        osm?.zoomBy(delta)
    }

    fun resetNorth() {
        releaseCamera()
        libre?.resetNorth()
        osm?.resetNorth()
    }

    fun setOnLongPress(cb: (Double, Double) -> Unit) {
        libre?.setOnLongPress(cb)
        osm?.setOnLongPress(cb)
    }

    private companion object {
        const val FRAME_NS = 30_000_000L
        const val GLIDE_MIN_MS = 250L
        const val GLIDE_MAX_MS = 1_100L

        /** Further than this (first fix, recenter after a long pan) we jump instead of sliding. */
        const val SNAP_M = 250.0
    }
}
