// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.Manifest
import android.content.Context
import android.content.Intent
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import org.maplibre.android.maps.MapView
import java.util.Locale

/**
 * Home, on a page of its own (Settings ▸ Navigation ▸ Home, or the Home tile before there is
 * one): type the address, with suggestions as you type, or keep the place where you are now.
 * Once set, a small map shows it, with Change and Remove.
 */
class HomeAddressActivity : AppCompatActivity() {

    private lateinit var search: EditText
    private lateinit var suggestBox: LinearLayout
    private lateinit var useHereBtn: MaterialButton
    private var map: MapLibreDashController? = null
    /** Bumped for each search, so a slower, older answer is dropped. */
    private var request = 0
    private val suggestRunnable = Runnable { find(all = false) }
    /** Finding where you are (the fix, then its address): one at a time. */
    private var locating = false
    private var fixSignal: CancellationSignal? = null

    /** While changing a home that exists, back returns to it unchanged. */
    private val backToHome = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = showHome()
    }

    private val locationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> if (granted) useWhereIAm() else toast(R.string.map_need_gps_home) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableLightEdgeToEdge()
        setContentView(R.layout.activity_home_address)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.home_root)) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(b.left, b.top, b.right, maxOf(b.bottom, ime.bottom))
            insets
        }
        search = findViewById(R.id.home_search)
        suggestBox = findViewById(R.id.home_suggest_box)
        useHereBtn = findViewById(R.id.home_use_here)
        findViewById<View>(R.id.home_back).setOnClickListener {
            it.navHaptic()
            onBackPressedDispatcher.onBackPressed()
        }
        onBackPressedDispatcher.addCallback(this, backToHome)
        // Icons in code: library attributes like app:icon don't resolve in this project's layouts.
        useHereBtn.setIconResource(R.drawable.ic_fab_gps)
        useHereBtn.setOnClickListener { useWhereIAm() }
        findViewById<View>(R.id.home_change).setOnClickListener { showChoose(editing = true, typeNow = true) }
        findViewById<View>(R.id.home_delete).setOnClickListener { confirmRemove() }
        findViewById<View>(R.id.home_cancel).setOnClickListener { showHome() }
        search.doAfterTextChanged { onTyped() }
        search.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                search.removeCallbacks(suggestRunnable)
                find(all = true)
                true
            } else {
                false
            }
        }
        if (MapPlaces.home(this) != null) showHome() else showChoose(editing = false, typeNow = true)
    }

    override fun onResume() {
        super.onResume()
        map?.onResume()
    }

    override fun onPause() {
        map?.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        fixSignal?.cancel()
        map?.onDestroy()
        map = null
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        super.onLowMemory()
        map?.onLowMemory()
    }

    /** Home is set: on the map, its address, Change and Remove. */
    private fun showHome() {
        val home = MapPlaces.home(this) ?: return showChoose(editing = false, typeNow = false)
        backToHome.isEnabled = false
        hideKeyboard()
        findViewById<View>(R.id.home_choose).isVisible = false
        findViewById<View>(R.id.home_set).isVisible = true
        findViewById<TextView>(R.id.home_address).text =
            MapPlaces.homeAddress(home) ?: getString(R.string.home_no_address)
        val ctl = map ?: createMap() ?: return
        ctl.setDestination(home)
        ctl.setCenter(home.lat, home.lon, 15.5)
    }

    /**
     * Choosing home: type it or keep where you are. [editing] a home that exists offers Cancel;
     * [typeNow] opens the keyboard (not after Remove, which may be all that was wanted).
     */
    private fun showChoose(editing: Boolean, typeNow: Boolean) {
        backToHome.isEnabled = editing
        findViewById<View>(R.id.home_set).isVisible = false
        findViewById<View>(R.id.home_choose).isVisible = true
        findViewById<View>(R.id.home_cancel).isVisible = editing
        search.text = null
        showPlaces(emptyList())
        if (typeNow) {
            search.requestFocus()
            WindowCompat.getInsetsController(window, search).show(WindowInsetsCompat.Type.ime())
        }
    }

    /** The small map of home: still (the page scrolls under the finger), the phone map's look. */
    private fun createMap(): MapLibreDashController? {
        val holder = findViewById<FrameLayout>(R.id.home_map)
        val ctl = try {
            val view = MapView(this)
            holder.addView(view)
            MapLibreDashController(this, view).also {
                it.onCreate(null)
                it.applyTheme(NightPrefs.isNightForPhoneMap(this))
                it.setBuildings3d(false)
                it.setGesturesEnabled(false)
            }
        } catch (e: Throwable) {
            LogBus.log("[MAP] home map unavailable: $e")
            holder.isVisible = false
            return null
        }
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) ctl.onResume()
        map = ctl
        return ctl
    }

    private fun onTyped() {
        search.removeCallbacks(suggestRunnable)
        request++
        val q = search.text?.toString()?.trim().orEmpty()
        if (q.length >= SUGGEST_MIN_CHARS) search.postDelayed(suggestRunnable, SUGGEST_DELAY_MS) else showPlaces(emptyList())
    }

    /** Suggestions while typing; the keyboard's search key asks for everything that matches. */
    private fun find(all: Boolean) {
        val q = search.text?.toString()?.trim().orEmpty()
        if (q.isEmpty()) return
        val id = ++request
        val near = PhoneLocation.lastKnown(this)
        val done = { list: List<MapPlace> ->
            runOnUiThread {
                if (!isDestroyed && id == request) showPlaces(list, nothingFound = all)
            }
        }
        if (all) {
            NominatimSearch.searchAsync(q, near?.latitude, near?.longitude, onResult = done, onError = { done(emptyList()) })
        } else {
            NominatimSearch.suggestAsync(q, near?.latitude, near?.longitude, onResult = done, onError = { done(emptyList()) })
        }
    }

    /** The places under the field; a full search that finds nothing says so. */
    private fun showPlaces(list: List<MapPlace>, nothingFound: Boolean = false) {
        suggestBox.removeAllViews()
        list.take(MAX_PLACES).forEach { place -> suggestBox.addView(PlaceSuggestionRow.create(this, place) { save(place) }) }
        if (list.isEmpty() && nothingFound) {
            suggestBox.addView(TextView(this).apply {
                setText(R.string.gpx_no_results)
                textSize = 14f
                setTextColor(ContextCompat.getColor(this@HomeAddressActivity, R.color.text_secondary))
                val pad = (20 * resources.displayMetrics.density).toInt()
                setPadding(pad, pad / 2, pad, pad)
            })
        }
        findViewById<View>(R.id.home_suggest_divider).isVisible = suggestBox.childCount > 0
    }

    /** [place] becomes home, under the address it was found as, without its kind ("Town · …"). */
    private fun save(place: MapPlace) {
        val address = listOf(place.name, place.subtitle.substringAfter(" · "))
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(", ")
        saveHome(place.lat, place.lon, address)
    }

    private fun saveHome(lat: Double, lon: Double, address: String) {
        MapPlaces.setHome(this, MapPlace(getString(R.string.dash_home), lat, lon, "home", address))
        toast(R.string.map_home_saved)
        // From the Home tile: on to the route home, which is what the tile was tapped for.
        if (intent.getBooleanExtra(EXTRA_THEN_ROUTE, false)) {
            GpxActivity.startGoHome(this)
            finish()
            return
        }
        showHome()
    }

    /** Home is where you are now: the latest position, named by its street address. */
    private fun useWhereIAm() {
        if (locating) return
        if (!PhoneLocation.granted(this)) {
            locationPermission.launch(Manifest.permission.ACCESS_FINE_LOCATION)
            return
        }
        val lm = getSystemService(LOCATION_SERVICE) as LocationManager
        if (!lm.isLocationEnabled) {
            Snackbar.make(findViewById(R.id.home_root), R.string.home_location_off, Snackbar.LENGTH_LONG)
                .setAction(R.string.map_turn_on) {
                    runCatching { startActivity(Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
                }
                .show()
            return
        }
        setLocating(true)
        val recent = PhoneLocation.lastKnown(this)?.takeIf { System.currentTimeMillis() - it.time < RECENT_FIX_MS }
        if (recent != null) {
            nameAndSave(recent)
            return
        }
        val signal = CancellationSignal()
        fixSignal = signal
        val provider = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            LocationManager.FUSED_PROVIDER
        } else {
            LocationManager.GPS_PROVIDER
        }
        LocationManagerCompat.getCurrentLocation(lm, provider, signal, ContextCompat.getMainExecutor(this)) { loc ->
            fixSignal = null
            if (isDestroyed) return@getCurrentLocation
            if (loc == null) {
                setLocating(false)
                toast(R.string.map_need_gps_home)
            } else {
                nameAndSave(loc)
            }
        }
    }

    /** The street address of [loc] when Photon knows it, else its coordinates. */
    private fun nameAndSave(loc: Location) {
        NominatimSearch.reverseAsync(loc.latitude, loc.longitude) { address ->
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                setLocating(false)
                saveHome(
                    loc.latitude, loc.longitude,
                    address ?: String.format(Locale.US, "%.5f, %.5f", loc.latitude, loc.longitude),
                )
            }
        }
    }

    private fun setLocating(on: Boolean) {
        locating = on
        useHereBtn.isEnabled = !on
        useHereBtn.setText(if (on) R.string.map_waiting_fix else R.string.home_use_here)
    }

    private fun confirmRemove() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.home_delete_title)
            .setMessage(R.string.home_delete_message)
            .setNegativeButton(R.string.dash_cancel, null)
            .setPositiveButton(R.string.home_delete) { _, _ ->
                MapPlaces.clearHome(this)
                toast(R.string.home_deleted)
                showChoose(editing = false, typeNow = false)
            }
            .show()
    }

    private fun hideKeyboard() {
        WindowCompat.getInsetsController(window, search).hide(WindowInsetsCompat.Type.ime())
        search.clearFocus()
    }

    private fun toast(res: Int) = Toast.makeText(this, res, Toast.LENGTH_SHORT).show()

    companion object {
        private const val EXTRA_THEN_ROUTE = "then_route"
        private const val SUGGEST_MIN_CHARS = 3
        private const val SUGGEST_DELAY_MS = 350L
        private const val MAX_PLACES = 8
        /** A fix this recent is where you are; older, ask for a new one. */
        private const val RECENT_FIX_MS = 2 * 60_000L

        /** Settings ▸ Home; [thenRoute] (the Home tile, no home yet) goes on to the route home. */
        fun start(ctx: Context, thenRoute: Boolean = false) {
            ctx.startActivity(Intent(ctx, HomeAddressActivity::class.java).putExtra(EXTRA_THEN_ROUTE, thenRoute))
        }
    }
}
