// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.Manifest
import android.content.Context
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.view.doOnLayout
import androidx.core.view.isVisible
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.google.android.material.snackbar.Snackbar
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.Style
import org.maplibre.android.snapshotter.MapSnapshotter
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/**
 * The two cards under the Vehicle tab's shortcuts: where the bike is parked, on a still picture of
 * the map (no live map on the home screen, which stays open while projecting), and the last ride.
 */
class HomeCards(private val activity: AppCompatActivity, private val openMap: () -> Unit) {

    private val mapImage: ImageView = activity.findViewById(R.id.home_map_image)
    private var snapshotter: MapSnapshotter? = null
    /** Position of the picture shown or being drawn, so coming back to the tab doesn't redraw it. */
    private var drawn: String? = null

    /** Street address of the parked bike and the spot it belongs to. */
    private var address: String? = null
    private var addressOf: Pair<Double, Double>? = null

    private var namingHome = false
    /** Waiting for the position the bike is being parked at. */
    private var parkFix: CancellationSignal? = null
    private val locationSwitch = LocationSwitch(activity) { parkHere() }
    private val locationPermission = activity.registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> if (granted) parkHere() else toast(R.string.gpx_need_gps_mark_parking) }

    init {
        activity.findViewById<View>(R.id.btn_park_here).setOnClickListener { parkHere() }
        // Pale streets like the official app's card, so the buttons and the text stand out.
        mapImage.colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0.25f) })
        activity.findViewById<View>(R.id.home_map_card).setOnClickListener { openMap() }
        activity.findViewById<View>(R.id.home_map_search).setOnClickListener { GpxActivity.startTyping(activity) }
        activity.findViewById<View>(R.id.home_map_saved).setOnClickListener { GpxActivity.startSaved(activity) }
        activity.findViewById<View>(R.id.home_find_bike).setOnClickListener {
            MapPlaces.parked(activity)?.let {
                GpxActivity.startPlace(
                    activity,
                    it.copy(name = activity.getString(R.string.home_my_bike), subtitle = address.orEmpty()),
                )
            }
        }
        activity.findViewById<View>(R.id.home_ride_card).setOnClickListener { TripsListActivity.start(activity) }
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                AutoPark.onSaved = { refreshMap() }
            }
            override fun onStop(owner: LifecycleOwner) {
                AutoPark.onSaved = null
                cancelDrawing()
            }
            override fun onDestroy(owner: LifecycleOwner) {
                parkFix?.cancel()
            }
        })
    }

    fun refresh() {
        refreshRide()
        refreshMap()
        nameHome()
    }

    /** Home saved while its address could not be looked up shows as coordinates: name it now. */
    private fun nameHome() {
        val home = MapPlaces.home(activity) ?: return
        if (namingHome || !COORDINATES.matches(home.subtitle)) return
        namingHome = true
        NominatimSearch.reverseAsync(home.lat, home.lon) { found ->
            activity.runOnUiThread {
                namingHome = false
                // Unless home was changed or removed in the meantime.
                if (found != null && MapPlaces.home(activity) == home) {
                    MapPlaces.setHome(activity, home.copy(subtitle = found))
                }
            }
        }
    }

    /** "Park here": remember this spot as the bike's, to walk back to with "Find my bike". */
    private fun parkHere() {
        if (parkFix != null) return
        if (!PhoneLocation.granted(activity)) {
            locationPermission.launch(Manifest.permission.ACCESS_FINE_LOCATION)
            return
        }
        if (!locationSwitch.isOn()) {
            locationSwitch.ask()
            return
        }
        // A position from minutes ago is somewhere along the road: only a fresh one will do.
        val last = PhoneLocation.lastKnown(activity)
        if (last != null && System.currentTimeMillis() - last.time < FRESH_MS && last.accuracy < 30f) {
            savePark(last)
            return
        }
        toast(R.string.map_waiting_fix)
        val signal = CancellationSignal()
        parkFix = signal
        val provider = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            LocationManager.FUSED_PROVIDER
        } else {
            LocationManager.GPS_PROVIDER
        }
        try {
            LocationManagerCompat.getCurrentLocation(
                activity.getSystemService(Context.LOCATION_SERVICE) as LocationManager,
                provider, signal, ContextCompat.getMainExecutor(activity),
            ) { fix ->
                parkFix = null
                if (activity.isDestroyed) return@getCurrentLocation
                if (fix != null) savePark(fix) else toast(R.string.gpx_need_gps_mark_parking)
            }
        } catch (e: SecurityException) {
            parkFix = null
            LogBus.log("[MAP] park here: $e")
        }
    }

    private fun savePark(at: Location) {
        val before = MapPlaces.parked(activity)
        val spot = MapPlace(activity.getString(R.string.dash_parked), at.latitude, at.longitude, "parking")
        MapPlaces.setParked(activity, spot)
        val said = if (MapPlaces.isAtHome(activity, spot)) R.string.home_parked_at_home else R.string.home_parked_saved
        refreshMap()
        Snackbar.make(activity.findViewById(R.id.main), said, Snackbar.LENGTH_LONG)
            .setAnchorView(R.id.bottom_nav)
            .setAction(R.string.home_undo) {
                if (before != null) MapPlaces.setParked(activity, before) else MapPlaces.clearParked(activity)
                refreshMap()
            }
            .show()
    }

    private fun toast(message: Int) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()

    private fun refreshRide() {
        val app = activity.applicationContext
        thread(name = "last-ride") {
            val trip = TripStore.latest(app)
            activity.runOnUiThread { if (!activity.isDestroyed) showRide(trip) }
        }
    }

    private fun showRide(trip: Trip?) {
        val units = MapPrefs.units(activity)
        fun put(id: Int, text: String?) {
            activity.findViewById<TextView>(id).text = text ?: "—"
        }
        put(R.id.home_ride_time, trip?.let { duration(it.movingTimeMs) })
        put(R.id.home_ride_distance, trip?.let { GpxNav.formatDistance(it.distanceMeters, units) })
        put(
            R.id.home_ride_speed,
            trip?.let { GpxNav.formatSpeed(it.avgKmh.toFloat(), units) + " " + GpxNav.speedUnitLabel(units) },
        )
    }

    private fun duration(ms: Long): String {
        val min = (ms / 60_000.0).roundToInt()
        return if (min < 60) "$min min" else String.format(Locale.US, "%d h %02d", min / 60, min % 60)
    }

    private fun refreshMap() {
        val parked = MapPlaces.parked(activity)
        val me = PhoneLocation.lastKnown(activity)
        activity.findViewById<View>(R.id.home_find_bike).isVisible = parked != null
        activity.findViewById<View>(R.id.home_map_marker).isVisible = parked != null
        activity.findViewById<TextView>(R.id.home_map_distance).apply {
            isVisible = parked != null && me != null
            if (parked != null && me != null) {
                val metres = GpxNav.haversineM(me.latitude, me.longitude, parked.lat, parked.lon)
                text = activity.getString(
                    R.string.home_bike_distance, GpxNav.formatDistance(metres, MapPrefs.units(activity)),
                )
            }
        }
        activity.findViewById<TextView>(R.id.home_map_address).text =
            activity.getString(if (parked != null) parkedLabel(parked) else R.string.home_bike_not_parked)
        val atHome = parked != null && MapPlaces.isAtHome(activity, parked)
        val phase = ConnectionState.phase
        val riding = phase.busy || phase == Phase.STREAMING || phase == Phase.MIRRORING
        activity.findViewById<View>(R.id.home_at_home).isVisible = atHome && !riding
        activity.findViewById<ImageView>(R.id.home_map_marker)
            .setImageResource(if (atHome) R.drawable.ic_home else R.drawable.ic_moto)
        // "Parked at home" says it better than the street.
        if (parked != null && !atHome) showAddress(parked.lat to parked.lon)

        val center = parked?.let { LatLng(it.lat, it.lon) }
            ?: me?.let { LatLng(it.latitude, it.longitude) }
            ?: MapPlaces.home(activity)?.let { LatLng(it.lat, it.lon) }
            ?: return
        // The bike's screen comes first: nothing extra is drawn while it is being fed.
        if (riding) return
        mapImage.doOnLayout { draw(center) }
    }

    private fun parkedLabel(spot: MapPlace): Int =
        if (MapPlaces.isAtHome(activity, spot)) R.string.home_parked_at_home else R.string.dash_parked

    private fun showAddress(spot: Pair<Double, Double>) {
        val view = activity.findViewById<TextView>(R.id.home_map_address)
        if (spot == addressOf) {
            address?.let { view.text = it }
            return
        }
        addressOf = spot
        address = null
        NominatimSearch.reverseAsync(spot.first, spot.second) { found ->
            activity.runOnUiThread {
                if (activity.isDestroyed || addressOf != spot) return@runOnUiThread
                // Not found, or no network: the next visit asks again.
                if (found == null) addressOf = null
                address = found
                val now = MapPlaces.parked(activity)
                if (found != null && now != null && !MapPlaces.isAtHome(activity, now)) view.text = found
            }
        }
    }

    private fun draw(center: LatLng) {
        val key = String.format(Locale.US, "%.3f,%.3f", center.latitude, center.longitude)
        if (key == drawn || mapImage.width == 0) return
        cancelDrawing()
        drawn = key
        val density = activity.resources.displayMetrics.density
        val options = MapSnapshotter.Options(
            (mapImage.width / density).roundToInt(), (mapImage.height / density).roundToInt(),
        )
            .withPixelRatio(density)
            .withLogo(false)
            .withStyleBuilder(
                Style.Builder().fromUri(
                    RegionPackStore.localStyleUri(activity, false) ?: MapLibreDashController.STYLE_DAY,
                ),
            )
            .withCameraPosition(CameraPosition.Builder().target(center).zoom(14.5).build())
        try {
            snapshotter = MapSnapshotter(activity, options).also { shot ->
                shot.start(
                    { picture ->
                        snapshotter = null
                        mapImage.setImageBitmap(picture.bitmap)
                    },
                    { error ->
                        // No network, most likely: the next visit tries again.
                        snapshotter = null
                        drawn = null
                        LogBus.log("[MAP] home card not drawn: $error")
                    },
                )
            }
        } catch (e: Throwable) {
            drawn = null
            LogBus.log("[MAP] home card unavailable: $e")
        }
    }

    private fun cancelDrawing() {
        val shot = snapshotter ?: return
        shot.cancel()
        snapshotter = null
        drawn = null
    }

    private companion object {
        const val FRESH_MS = 15_000L
        val COORDINATES = Regex("-?\\d+\\.\\d+, -?\\d+\\.\\d+")
    }
}
