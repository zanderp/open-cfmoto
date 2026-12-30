// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.TextUtils
import android.transition.ChangeBounds
import android.transition.Fade
import android.transition.TransitionManager
import android.transition.TransitionSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.ContextCompat
import androidx.core.os.BundleCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.snackbar.Snackbar
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import java.io.File
import java.io.FileOutputStream
import java.util.Collections
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Map screen: a real map on the phone (search, nearby shortcuts, long-press pin, my position) with
 * one bottom panel to ride, pick a result or go to a place — then project to the bike Presentation
 * (no MediaProjection). Places, GPX tracks, offline maps and settings are the "More options" page
 * and its sub-pages, all in the same layout ([showPage]).
 */
class GpxActivity : AppCompatActivity() {

    /** Sub-page → (title, page it goes back to; null = the map). */
    private val pages = mapOf(
        R.id.map_page_more to (R.string.map_more to null),
        R.id.map_page_offline to (R.string.map_offline_row to R.id.map_page_more),
    )
    /** Open sub-page, or null on the map. */
    private var openPage: Int? = null
    private lateinit var pageBack: OnBackPressedCallback

    /** What the panel at the bottom of the map shows. */
    private enum class Sheet { NONE, RESULTS, PLACE, ROUTE }
    private var sheet = Sheet.NONE
    /** Phone map (same MapLibre look as the bike); null when MapLibre couldn't start. */
    private var map: MapLibreDashController? = null
    /** The place shown in the PLACE panel. */
    private var pickedPlace: MapPlace? = null
    /** The list in the RESULTS panel, kept so closing a picked place goes back to it. */
    private var lastResults: List<MapPlace> = emptyList()
    /** Suggestions under the search bar as you type. */
    private lateinit var suggester: PlaceSuggester
    private var placeFromResults = false
    /** Last place picked: the shortcuts search around it, else around the rider. */
    private var chipAnchor: MapPlace? = null
    private var chipsShown = false

    // Route ([Sheet.ROUTE]): its points in order — start, stops, destination; null = my location.
    private val routePoints = mutableListOf<MapPlace?>()
    /** The place whose card the route was opened from (back returns to it). */
    private var routeOrigin: MapPlace? = null
    private var routeFromResults = false
    private var plannedRoute: OsrmRouter.Route? = null
    /** Bumped for each calculation, so a slower, older answer is dropped. */
    private var routeRequest = 0
    /** True while "my position" is the start and no fix has come yet. */
    private var routeWaitingFix = false
    /** Point being chosen with the search bar (its index), or a new stop when [pickingNew]. */
    private var picking: Int? = null
    private var pickingNew = false

    /** Latest position from [fixListener] while the screen is open. */
    private var myFix: Pair<Double, Double>? = null
    /** False until the camera has jumped to the rider once, so later fixes don't fight panning. */
    private var centeredOnMe = false
    // All four methods are overridden: on Android 10 the others are still abstract.
    private val fixListener = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            val first = myFix == null
            myFix = loc.latitude to loc.longitude
            map?.setMe(loc.latitude, loc.longitude, if (loc.hasBearing()) loc.bearing else 0f)
            if (!centeredOnMe) {
                centeredOnMe = true
                map?.setCenter(loc.latitude, loc.longitude, 15.0)
            }
            if (first) updateChips()
            if (routeWaitingFix && sheet == Sheet.ROUTE && picking == null) computeRoute()
        }
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    /** True while [restorePanel] puts the screen back after a rotation. */
    private var restoring = false
    /** Android's "turn on location" dialog; once on, pick up what was waiting for it. */
    private val locationSwitch = LocationSwitch(this) {
        startFixUpdates()
        if (sheet == Sheet.ROUTE) {
            if (picking == null) computeRoute()
        } else {
            centerOnMe()
        }
    }

    private lateinit var fileLabel: TextView
    private lateinit var progressLabel: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var projectBtn: MaterialButton
    private lateinit var offlineBtn: MaterialButton
    private lateinit var resultsBox: LinearLayout
    private lateinit var resultsHeading: TextView
    private lateinit var favBox: LinearLayout
    private lateinit var historyBox: LinearLayout
    private lateinit var searchEdit: EditText
    private lateinit var goParkedBtn: MaterialButton
    private lateinit var packStatus: TextView
    private lateinit var corridorBtn: MaterialButton
    private lateinit var offlineHereBtn: MaterialButton
    private lateinit var offlineTrackBtn: MaterialButton
    private lateinit var offlineAreaProgress: ProgressBar
    private lateinit var offlineList: LinearLayout
    private lateinit var offlineClearRasterBtn: MaterialButton
    private var cachedFile: File? = null
    private var displayName: String = ""
    private var parsed: GpxTrack? = null
    private var offlineReady = false
    private var corridorPois: List<MapPlace> = emptyList()
    private var offlineHighDetail = false
    private var offlineRadiusKm = 25
    private var offlineBusy = false

    private val pickLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        try {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        } catch (_: Exception) { }
        val name = queryDisplayName(uri) ?: "track.gpx"
        val dest = File(cacheDir, "gpx-import-${System.currentTimeMillis()}.gpx")
        contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(dest).use { output -> input.copyTo(output) }
        } ?: run {
            Toast.makeText(this, R.string.gpx_read_failed, Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        val track = runCatching { GpxParser.parse(dest) }.getOrElse {
            Toast.makeText(this, getString(R.string.gpx_invalid, it.message), Toast.LENGTH_LONG).show()
            dest.delete()
            return@registerForActivityResult
        }
        if (track.points.isEmpty() && track.waypoints.isEmpty()) {
            Toast.makeText(this, R.string.gpx_empty_track, Toast.LENGTH_LONG).show()
            dest.delete()
            return@registerForActivityResult
        }
        cachedFile = dest
        parsed = track
        displayName = track.name.ifBlank { name }
        offlineReady = false
        val nav = GpxNav(track)
        fileLabel.text = buildString {
            append(displayName)
            append("  ·  ").append(getString(R.string.gpx_points_waypoints, track.points.size, track.waypoints.size))
            if (nav.totalM > 0) {
                append(" · ").append(GpxNav.formatDistance(nav.totalM, MapPrefs.units(this@GpxActivity)))
            }
        }
        projectBtn.isEnabled = true
        findViewById<MaterialButton>(R.id.gpx_open_map).isEnabled = true
        offlineBtn.isEnabled = track.points.isNotEmpty()
        corridorBtn.isEnabled = track.points.isNotEmpty()
        offlineTrackBtn.isEnabled = track.points.isNotEmpty() && !offlineBusy
        corridorPois = emptyList()
        // The ride / preview / download actions only make sense once a track is loaded.
        findViewById<View>(R.id.map_gpx_actions).visibility = View.VISIBLE
        progressLabel.text = ""
        progressBar.isVisible = false
        MapPlaces.pushHistory(
            this,
            MapPlace(displayName, track.points.first().lat, track.points.first().lon, "gpx", "GPX track"),
        )
        refreshLists()
        LogBus.log("→ GPX loaded: $displayName (${track.points.size} points)")
        Toast.makeText(this, R.string.gpx_loaded_hint, Toast.LENGTH_LONG).show()
    }

    private val importMapLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val text = runCatching {
            contentResolver.openInputStream(uri)?.bufferedReader()?.readText()
        }.getOrNull()
        if (text.isNullOrBlank()) {
            Toast.makeText(this, R.string.gpx_read_failed, Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        val result = MapDataBackup.importJson(this, text)
        Toast.makeText(this, result.message, Toast.LENGTH_LONG).show()
        if (result.ok) {
            refreshSettingsUi()
            refreshLists()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableLightEdgeToEdge()
        setContentView(R.layout.activity_gpx)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.gpx_activity_root)) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            // Edge to edge nothing resizes for the keyboard: lift the screen so it can't cover
            // the panel (e.g. "My location" while choosing a start).
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(b.left, b.top, b.right, maxOf(b.bottom, ime.bottom))
            insets
        }
        // Map ⇄ pages: the toolbar arrow and system back step up one level; on the map, back first
        // closes the results or the picked place, then leaves.
        findViewById<View>(R.id.map_menu).setOnClickListener { showMapMenu(it) }
        findViewById<View>(R.id.map_row_offline).setOnClickListener { showPage(R.id.map_page_offline) }
        findViewById<View>(R.id.map_back).setOnClickListener {
            it.navHaptic()
            val page = openPage
            if (page != null) showPage(pages[page]?.second) else finish()
        }
        findViewById<View>(R.id.map_main_back).setOnClickListener {
            it.navHaptic()
            if (picking != null) cancelPicking() else finish()
        }
        findViewById<View>(R.id.map_route_back).setOnClickListener {
            it.navHaptic()
            exitRoute()
        }
        findViewById<View>(R.id.map_pick_me).setOnClickListener { fillSlot(null) }
        setupRouteList()
        pageBack = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                val page = openPage
                when {
                    page != null -> showPage(pages[page]?.second)
                    suggestionsShown() -> hideKeyboard()
                    else -> closePanel()
                }
            }
        }
        onBackPressedDispatcher.addCallback(this, pageBack)
        findViewById<View>(R.id.map_results_close).setOnClickListener { showSheet(Sheet.NONE) }
        findViewById<View>(R.id.map_place_close).setOnClickListener { closePanel() }
        findViewById<View>(R.id.map_place_go).setOnClickListener {
            if (sheet == Sheet.ROUTE) startRoute() else pickedPlace?.let { goTo(it) }
        }
        findViewById<View>(R.id.map_open_google).setOnClickListener { openInGoogleMaps() }
        findViewById<View>(R.id.map_place_preview).setOnClickListener {
            pickedPlace?.let { enterRoute(it) }
        }
        findViewById<View>(R.id.map_locate).setOnClickListener { centerOnMe() }
        setupMap(savedInstanceState)
        GpxOsmdroid.configure(this)
        fileLabel = findViewById(R.id.gpx_file_label)
        progressLabel = findViewById(R.id.gpx_progress_label)
        progressBar = findViewById(R.id.gpx_progress)
        projectBtn = findViewById(R.id.gpx_project)
        offlineBtn = findViewById(R.id.gpx_offline)
        resultsBox = findViewById(R.id.gpx_results)
        resultsHeading = findViewById(R.id.map_results_heading)
        favBox = findViewById(R.id.gpx_favorites)
        historyBox = findViewById(R.id.gpx_history)
        searchEdit = findViewById(R.id.gpx_search)
        goParkedBtn = findViewById(R.id.gpx_go_parked)
        packStatus = findViewById(R.id.gpx_pack_status)
        corridorBtn = findViewById(R.id.gpx_corridor_poi)
        offlineHereBtn = findViewById(R.id.gpx_offline_here)
        offlineTrackBtn = findViewById(R.id.gpx_offline_track)
        offlineAreaProgress = findViewById(R.id.gpx_offline_progress)
        offlineList = findViewById(R.id.gpx_offline_list)
        offlineClearRasterBtn = findViewById(R.id.gpx_offline_clear_raster)

        findViewById<MaterialButton>(R.id.gpx_see_phone).setOnClickListener { seeMapOnPhone() }
        findViewById<MaterialButton>(R.id.gpx_pick).setOnClickListener {
            pickLauncher.launch(arrayOf("application/gpx+xml", "application/xml", "text/xml", "*/*"))
        }
        offlineBtn.setOnClickListener { downloadOffline() }
        findViewById<MaterialButton>(R.id.gpx_open_map).setOnClickListener { openGpxOnPhoneMap() }
        projectBtn.setOnClickListener { startGpxProjection() }
        searchEdit.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                runSearch(); true
            } else false
        }
        // Suggestions while typing, Google Maps style; the keyboard's search key still searches all.
        suggester = PlaceSuggester(
            this, searchEdit, near = ::searchCenter, offerHome = true,
            show = ::showSuggestions, hide = ::hideSuggestions,
        )
        wireOfflineSegments()
        findViewById<MaterialButton>(R.id.gpx_park_here).setOnClickListener { markParkingHere() }
        goParkedBtn.setOnClickListener {
            // Walking back to the bike → navigate on the phone, not the (parked) bike screen.
            val p = MapPlaces.parked(this) ?: return@setOnClickListener
            navigateTo(p, toBike = false)
        }
        findViewById<MaterialButton>(R.id.gpx_clear_parked).setOnClickListener {
            if (MapPlaces.parked(this) == null) return@setOnClickListener
            MapPlaces.clearParked(this)
            refreshSettingsUi()
            refreshLists()
            Toast.makeText(this, R.string.map_parked_cleared, Toast.LENGTH_SHORT).show()
        }
        findViewById<MaterialButton>(R.id.gpx_go_home_hub).setOnClickListener {
            val home = MapPlaces.home(this) ?: return@setOnClickListener
            navigateTo(home, toBike = true)
        }
        corridorBtn.setOnClickListener { downloadCorridorPois() }
        offlineHereBtn.setOnClickListener { downloadAreaAroundMe() }
        offlineTrackBtn.setOnClickListener { downloadAreaAroundTrack() }
        offlineClearRasterBtn.setOnClickListener { clearRasterCache() }

        findViewById<MaterialButton>(R.id.gpx_export_map).setOnClickListener { exportMapData() }
        findViewById<MaterialButton>(R.id.gpx_import_map).setOnClickListener {
            importMapLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
        }

        val chips = findViewById<ChipGroup>(R.id.gpx_poi_chips)
        val flatSurface = android.view.ContextThemeWrapper(this, R.style.ThemeOverlay_OpenCfMoto_FlatSurface)
        for (chip in NominatimSearch.POI_CHIPS) {
            chips.addView(
                Chip(flatSurface).apply {
                    text = NominatimSearch.chipLabel(this@GpxActivity, chip)
                    isClickable = true
                    isCheckable = false
                    // Solid white with a small shadow so the shortcuts read over the map.
                    chipBackgroundColor = ColorStateList.valueOf(
                        ContextCompat.getColor(this@GpxActivity, R.color.surface),
                    )
                    chipStrokeWidth = 0f
                    elevation = dp(2).toFloat()
                    setOnClickListener { runPoi(chip) }
                },
            )
        }
        refreshSettingsUi()
        refreshLists()
        showSheet(Sheet.NONE)
        if (savedInstanceState != null) {
            restoring = true
            restorePanel(savedInstanceState)
            restoring = false
        } else {
            intent.getStringExtra(EXTRA_SEARCH)?.takeIf { it.isNotBlank() }?.let { q ->
                searchEdit.setText(q)
                searchEdit.post { runSearch() }
            }
            intent.getStringExtra(EXTRA_SHARED)?.let { text -> searchEdit.post { openShared(text) } }
            if (intent.getBooleanExtra(EXTRA_FUEL, false)) searchEdit.post { runPoi(NominatimSearch.POI_CHIPS.first()) }
            // Once the screen is set up (the map page shown below would undo the route chrome).
            if (intent.getBooleanExtra(EXTRA_GO_HOME, false)) searchEdit.post { goHome() }
            intent.getBundleExtra(EXTRA_PLACE)?.let(::bundlePlace)?.let { searchEdit.post { routeToSearched(it, fromResults = false) } }
        }
        val saved = savedInstanceState?.getString(STATE_PAGE)
        showPage(
            if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_SAVED, false)) R.id.map_page_more
            else pages.keys.firstOrNull { resources.getResourceEntryName(it) == saved },
        )
        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_TYPE_NOW, false)) {
            searchEdit.requestFocus()
            WindowCompat.getInsetsController(window, searchEdit).show(WindowInsetsCompat.Type.ime())
        }
        // A map screen is about where you are: ask for the permission if the rider skipped it, and
        // for location to be switched on.
        if (savedInstanceState == null) askLocationOn()
    }

    override fun onResume() {
        super.onResume()
        map?.onResume()
        startFixUpdates()
    }

    override fun onPause() {
        stopFixUpdates()
        map?.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        map?.onDestroy()
        map = null
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        super.onLowMemory()
        map?.onLowMemory()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_LOCATION && grantResults.any { it == PackageManager.PERMISSION_GRANTED }) {
            startFixUpdates()
            when {
                !locationOn() -> askLocationOn()
                // A route is on screen: it frames the map itself, once the first fix is in.
                sheet == Sheet.ROUTE -> if (picking == null) computeRoute()
                else -> centerOnMe()
            }
        }
    }

    /** Phone map in [R.id.map_container]; a long press drops a pin you can ride to. */
    private fun setupMap(savedInstanceState: Bundle?) {
        val ctl = try {
            // Map credits (OpenStreetMap) top right, under the shortcuts: the bottom panel would hide them.
            val options = MapLibreMapOptions.createFromAttributes(this, null)
                .attributionGravity(Gravity.TOP or Gravity.END)
                .attributionMargins(intArrayOf(0, dp(132), dp(16), 0))
            val view = MapView(this, options)
            findViewById<FrameLayout>(R.id.map_container).addView(view)
            MapLibreDashController(this, view).also {
                it.onCreate(savedInstanceState)
                it.applyTheme(NightPrefs.isNightForPhoneMap(this))
            }
        } catch (e: Throwable) {
            LogBus.log("[MAP] phone map unavailable: $e")
            findViewById<View>(R.id.map_unavailable).isVisible = true
            null
        } ?: return
        map = ctl
        // Flat, north-up map for planning; the tilted 3D view is for riding.
        ctl.setBuildings3d(false)
        ctl.overviewPadding = ::framePadding
        // A pin opens its place (Route / Go), so places can be picked by looking at the map.
        ctl.setOnPinClick { selectPlace(it) }
        ctl.setOnLongPress { lat, lon ->
            val coords = String.format(Locale.US, "%.5f, %.5f", lat, lon)
            selectPlace(MapPlace(getString(R.string.dash_dropped_pin), lat, lon, "pin", coords), fromList = false)
        }
        val last = lastKnownLocation()
        if (last != null) {
            ctl.setMe(last.latitude, last.longitude)
            ctl.setCenter(last.latitude, last.longitude, 15.0)
            centeredOnMe = true
            // A fix from the last few minutes already says where you are: shortcuts show at once.
            if (System.currentTimeMillis() - last.time < RECENT_FIX_MS) myFix = last.latitude to last.longitude
        } else {
            (MapPlaces.home(this) ?: MapPlaces.parked(this))?.let { ctl.setCenter(it.lat, it.lon, 13.0) }
        }
    }

    /**
     * Where results and routes may sit: below the search bar (or route card) and shortcuts, above
     * the panel, with room for a pin's height. Shrunk evenly if the cards leave too little map.
     */
    private fun framePadding(): IntArray {
        fun windowY(v: View) = IntArray(2).also { v.getLocationInWindow(it) }[1]
        val mapView = findViewById<View>(R.id.map_container)
        val mapTop = windowY(mapView)
        val mapBottom = mapTop + mapView.height
        val chips = findViewById<View>(R.id.map_chips)
        val above = if (chips.isVisible) chips else findViewById(R.id.map_top_cards)
        var top = windowY(above) + above.height - mapTop + dp(44)
        val panel = findViewById<View>(R.id.map_panel)
        var bottom = if (panel.isVisible && panel.height > 0) mapBottom - windowY(panel) + dp(16) else dp(96)
        val room = mapView.height - dp(120)
        if (top + bottom > room && top + bottom > 0) {
            val scale = room.toFloat() / (top + bottom)
            top = (top * scale).toInt()
            bottom = (bottom * scale).toInt()
        }
        return intArrayOf(dp(32), top.coerceAtLeast(0), dp(32), bottom.coerceAtLeast(0))
    }

    /** Live position while the map is on screen (fused on Android 12+, else GPS). */
    private fun startFixUpdates() {
        if (map == null) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) return
        val lm = getSystemService(LOCATION_SERVICE) as LocationManager
        val provider = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            lm.hasProvider(LocationManager.FUSED_PROVIDER)
        ) LocationManager.FUSED_PROVIDER else LocationManager.GPS_PROVIDER
        try {
            lm.requestLocationUpdates(provider, 2_000L, 5f, fixListener, mainLooper)
        } catch (e: Exception) {
            LogBus.log("[MAP] phone map location updates failed: $e")
        }
    }

    private fun stopFixUpdates() {
        (getSystemService(LOCATION_SERVICE) as LocationManager).removeUpdates(fixListener)
    }

    /** Jump the camera to the rider, asking for location (or for it to be switched on) first. */
    private fun centerOnMe() {
        if (!locationOn()) {
            askLocationOn()
            return
        }
        val here = myFix ?: lastKnown()
        if (here == null) {
            ensureLocationPermission()
            Toast.makeText(this, R.string.map_waiting_fix, Toast.LENGTH_SHORT).show()
            return
        }
        map?.setMe(here.first, here.second)
        map?.setCenter(here.first, here.second, 15.0)
        centeredOnMe = true
    }

    private fun locationOn(): Boolean =
        locationSwitch.isOn()

    /** The permission first (its answer comes back here), then Android's dialog if location is off. */
    private fun askLocationOn() {
        if (PhoneLocation.granted(this)) locationSwitch.ask() else ensureLocationPermission()
    }

    /** No bike yet: the map can't go to the bike screen, so say so and offer the QR scan. */
    private fun askToPairBike() {
        snack(R.string.map_no_bike_paired, R.string.map_pair_bike) {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(MainActivity.EXTRA_START_SCAN, true),
            )
            finish()
        }
    }

    /** Ink bar just above the panel (or the locate button) with one action. */
    private fun snack(message: Int, actionText: Int, action: () -> Unit) {
        Snackbar.make(findViewById(R.id.map_page_main), message, Snackbar.LENGTH_LONG)
            .setAction(actionText) { action() }
            .setAnchorView(if (sheet == Sheet.NONE) R.id.map_locate else R.id.map_panel)
            .apply {
                view.findViewById<TextView>(com.google.android.material.R.id.snackbar_text).maxLines = 3
            }
            .show()
    }

    /**
     * Bottom panel of the map: hidden ([Sheet.NONE], just the map), [Sheet.RESULTS] (search list),
     * [Sheet.PLACE] (one place to go to) or [Sheet.ROUTE] (the same card with the route's time and
     * Start). Back on the map closes the panel first.
     */
    private fun showSheet(target: Sheet) {
        sheet = target
        findViewById<View>(R.id.map_panel).isVisible = target != Sheet.NONE
        // Locate sits well clear of the gesture bar on the bare map, just above the panel otherwise.
        findViewById<View>(R.id.map_locate).updateLayoutParams<LinearLayout.LayoutParams> {
            bottomMargin = dp(if (target == Sheet.NONE) 36 else 12)
        }
        findViewById<View>(R.id.map_sheet_results).isVisible = target == Sheet.RESULTS
        findViewById<View>(R.id.map_sheet_place).isVisible = target == Sheet.PLACE || target == Sheet.ROUTE
        if (target != Sheet.PLACE && target != Sheet.ROUTE) {
            map?.clearPreviewRoute()
            pickedPlace = null
            placeFromResults = false
            map?.setDestination(null)
        }
        if (target == Sheet.NONE) {
            chipAnchor = null
            showSavedPins()
        }
        updateChips()
        updateBack()
    }

    /** Back or ✕: out of a choice, out of the route, back to the list, then the bare map. */
    private fun closePanel() {
        when {
            picking != null -> cancelPicking()
            sheet == Sheet.ROUTE -> exitRoute()
            sheet == Sheet.PLACE && placeFromResults && lastResults.isNotEmpty() -> backToResults()
            else -> showSheet(Sheet.NONE)
        }
    }

    /**
     * Nearby shortcuts (fuel, parking…) only once a place is picked, not as soon as the map
     * opens. They slide in and out instead of popping.
     */
    private fun updateChips() {
        val view = findViewById<View>(R.id.map_chips)
        val want = sheet != Sheet.ROUTE && picking == null && !suggestionsShown() && chipAnchor != null
        if (want == chipsShown) return
        chipsShown = want
        view.animate().cancel()
        val lift = -dp(8).toFloat()
        if (want) {
            view.alpha = 0f
            view.translationY = lift
            view.isVisible = true
            view.animate().alpha(1f).translationY(0f).setDuration(200).start()
        } else {
            view.animate().alpha(0f).translationY(lift).setDuration(150)
                .withEndAction { if (!chipsShown) view.isVisible = false }
                .start()
        }
    }

    /** Favourites, markers, home and the parked bike. */
    private fun savedPins(): List<MapPlace> =
        MapPlaces.favorites(this) + MapPlaces.markers(this) +
            listOfNotNull(MapPlaces.home(this), MapPlaces.parked(this))

    private fun showSavedPins() {
        map?.setPins(savedPins())
    }

    /**
     * Show [place] on the map with Go / Route, from a result, a saved place or a long press. While
     * a route point is being chosen, the place fills it instead. [fromList] overrides whether
     * closing the card goes back to the results. A search result skips the card: straight to its route.
     */
    private fun selectPlace(place: MapPlace, fromList: Boolean? = null) {
        if (picking != null) {
            fillSlot(place)
            return
        }
        if (fromList == null && sheet == Sheet.RESULTS && openPage == null) {
            routeToSearched(place, fromResults = true)
            return
        }
        // Picked from the suggestions: the card needs the room the keyboard took.
        hideKeyboard()
        if (openPage != null) showPage(null)
        if (sheet == Sheet.ROUTE) clearRoute()
        val fromResults = fromList ?: (sheet == Sheet.RESULTS || (sheet == Sheet.PLACE && placeFromResults))
        pickedPlace = place
        chipAnchor = place
        map?.clearPreviewRoute()
        findViewById<TextView>(R.id.map_place_name).text = place.name
        setPlaceDetail(place.subtitle)
        showSheet(Sheet.PLACE)
        placeFromResults = fromResults
        // The big pin replaces the place's own one; the other results stay around it.
        map?.setPins(
            (if (fromResults) lastResults else savedPins())
                .filterNot { it.lat == place.lat && it.lon == place.lon },
        )
        map?.setDestination(place)
        map?.setCenter(place.lat, place.lon, 15.0)
    }

    /** A place found by searching: its route at once, with Start, no Go / Route card in between. */
    private fun routeToSearched(place: MapPlace, fromResults: Boolean) {
        hideKeyboard()
        if (openPage != null) showPage(null)
        if (sheet == Sheet.ROUTE) clearRoute()
        openRoute(null, listOf(null, place), fromResults)
    }

    /** ⋮ in the search bar: what the map screen does besides going to a place. */
    private fun showMapMenu(anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.add(0, 1, 1, R.string.map_show_on_bike)
            menu.add(0, 3, 3, R.string.map_more)
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    // Without a paired bike this used to fall back to the phone preview silently.
                    1 -> if (BikeMemory.lastQr(this@GpxActivity) == null) askToPairBike() else startFreeRide()
                    else -> showPage(R.id.map_page_more)
                }
                true
            }
        }.show()
    }

    private fun setPlaceDetail(text: CharSequence) {
        findViewById<TextView>(R.id.map_place_sub).apply {
            this.text = text
            isVisible = text.isNotBlank()
        }
    }

    /**
     * "Route" (Google Maps style): the search bar becomes the route — start, stops, destination —
     * the Route button fades away and Go stretches into Start. Nothing rides until Start.
     */
    private fun enterRoute(dest: MapPlace) = openRoute(dest, listOf(null, dest), placeFromResults)

    private fun openRoute(origin: MapPlace?, points: List<MapPlace?>, fromResults: Boolean) {
        routeFromResults = fromResults
        routeOrigin = origin
        routePoints.clear()
        routePoints += points
        plannedRoute = null
        setRouteChrome(true)
        showSheet(Sheet.ROUTE)
        computeRoute()
    }

    /** Back from the route to where it was opened: the place's card, the search results or the map. */
    private fun exitRoute() {
        val origin = routeOrigin
        val fromList = routeFromResults
        clearRoute()
        when {
            origin != null -> selectPlace(origin, fromList)
            fromList && lastResults.isNotEmpty() -> backToResults()
            else -> showSheet(Sheet.NONE)
        }
    }

    private fun backToResults() {
        showSheet(Sheet.RESULTS)
        map?.setPins(lastResults)
        frameResults(lastResults)
    }

    private fun clearRoute() {
        routeRequest++
        routeOrigin = null
        routePoints.clear()
        plannedRoute = null
        routeWaitingFix = false
        picking = null
        map?.setStops(emptyList())
        map?.clearPreviewRoute()
        setRouteChrome(false)
    }

    /** The route on screen, in Google Maps. "My position" at the start is left for Maps to find. */
    private fun openInGoogleMaps() {
        if (routePoints.size < 2) return
        val to = routePoints.last() ?: myPositionPlace() ?: return
        val stops = routePoints.drop(1).dropLast(1).mapNotNull { it ?: myPositionPlace() }
        val opened = NavLauncher.openInMaps(
            this,
            from = routePoints.first()?.let { it.lat to it.lon },
            stops = stops.map { it.lat to it.lon },
            to = to.lat to to.lon,
        ) { LogBus.log(it) }
        if (!opened) Toast.makeText(this, R.string.map_google_missing, Toast.LENGTH_SHORT).show()
    }

    /** A place shared from Google Maps: its route, or the results for its name. */
    private fun openShared(text: String) {
        Toast.makeText(this, R.string.map_shared_reading, Toast.LENGTH_SHORT).show()
        val near = PhoneLocation.lastKnown(this)?.let { it.latitude to it.longitude }
        kotlin.concurrent.thread(name = "shared-place") {
            val shared = SharedPlace.read(text, near)
            runOnUiThread {
                // Unless the rider already went on to something else.
                if (isDestroyed || sheet != Sheet.NONE || searchEdit.text.isNotEmpty()) return@runOnUiThread
                when (shared) {
                    is Shared.Place -> routeToSearched(shared.place, fromResults = false)
                    is Shared.Words -> {
                        searchEdit.setText(shared.query)
                        runSearch()
                    }
                    null -> Toast.makeText(this, R.string.map_shared_failed, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /**
     * Route card instead of the search bar, Start instead of Go / Route; animated both ways. In
     * the route the name and the time / distance keep to one line each, so the answer of the
     * calculation doesn't resize the panel after the animation.
     */
    private fun setRouteChrome(on: Boolean) {
        animateMapChrome()
        findViewById<View>(R.id.map_place_preview).isVisible = !on
        findViewById<View>(R.id.map_open_google).isVisible = on
        findViewById<MaterialButton>(R.id.map_place_go).setText(if (on) R.string.map_start else R.string.map_go)
        findViewById<TextView>(R.id.map_place_name).maxLines = if (on) 1 else 2
        findViewById<TextView>(R.id.map_place_sub).maxLines = if (on) 1 else 2
        findViewById<View>(R.id.map_search_card).isVisible = !on
        findViewById<View>(R.id.map_route_card).isVisible = on
    }

    /**
     * One short move for the whole map screen, started before its changes: the top cards and the
     * panel move together, a button fades while its neighbour stretches. The map, the shortcuts
     * (they slide on their own) and the route lines (the list animates them) stay out of it.
     */
    private fun animateMapChrome() {
        val move = TransitionSet().apply {
            ordering = TransitionSet.ORDERING_TOGETHER
            addTransition(ChangeBounds())
            addTransition(Fade())
            duration = 220
            interpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)
            excludeChildren(R.id.map_container, true)
            excludeTarget(R.id.map_container, true)
            excludeChildren(R.id.map_chips, true)
            excludeTarget(R.id.map_chips, true)
            excludeChildren(RecyclerView::class.java, true)
        }
        TransitionManager.beginDelayedTransition(findViewById(R.id.map_page_main), move)
    }

    /** "My location" as a place, at the latest fix (null while there is none). */
    private fun myPositionPlace(): MapPlace? {
        val here = (if (locationOn()) myFix ?: lastKnown() else null) ?: return null
        return MapPlace(getString(R.string.map_route_start_me), here.first, here.second, "me")
    }

    /** The route's points with "my location" filled in; null while it has no fix. */
    private fun resolvedPoints(): List<MapPlace>? {
        val me by lazy { myPositionPlace() }
        return routePoints.map { it ?: me ?: return null }
    }

    /** Draw the route's points, then ask for the road route through them. */
    private fun computeRoute() {
        if (routePoints.size < 2) return
        renderRouteCard()
        plannedRoute = null
        map?.clearPreviewRoute()
        drawRoutePoints()
        val request = ++routeRequest
        val go = findViewById<View>(R.id.map_place_go)
        val points = resolvedPoints()
        routeWaitingFix = points == null && locationOn()
        if (points == null) {
            go.isEnabled = false
            if (routeWaitingFix) {
                setPlaceDetail(getString(R.string.map_waiting_fix))
                ensureLocationPermission()
            } else {
                setPlaceDetail(getString(R.string.map_route_no_start))
                // Turning the phone redraws the route: that is no reason to ask again.
                if (!restoring) askLocationOn()
            }
            return
        }
        val from = points.first()
        val dest = points.last()
        go.isEnabled = false
        setPlaceDetail(getString(R.string.map_route_computing))
        OfflineRouter.routeViaAsync(
            this, from.lat, from.lon,
            points.subList(1, points.lastIndex).map { it.lat to it.lon },
            dest.lat, dest.lon,
            onResult = { route ->
                runOnUiThread {
                    if (isDestroyed || request != routeRequest) return@runOnUiThread
                    plannedRoute = route
                    drawRoutePoints()
                    go.isEnabled = true
                }
            },
            onError = { err ->
                runOnUiThread {
                    if (isDestroyed || request != routeRequest) return@runOnUiThread
                    // Start still works: the bike works the route out itself.
                    setPlaceDetail(dest.subtitle)
                    go.isEnabled = true
                    Toast.makeText(this, err, Toast.LENGTH_LONG).show()
                }
            },
        )
    }

    /**
     * Rings on the start and stops (my location is the rider arrow), the destination pin, and
     * the line once it is known.
     */
    private fun drawRoutePoints() {
        if (routePoints.size < 2) return
        val me = myPositionPlace()
        val last = routePoints.last() ?: me
        findViewById<TextView>(R.id.map_place_name).text =
            routePoints.last()?.name ?: getString(R.string.map_route_start_me)
        map?.setPins(emptyList())
        map?.setStops(routePoints.dropLast(1).filterNotNull().map { it.lat to it.lon })
        map?.setDestination(last)
        val route = plannedRoute
        if (route != null) {
            val pts = route.points.map { it.lat to it.lon }
            map?.setPreviewRoute(pts)
            map?.zoomToRoute(pts)
            val units = MapPrefs.units(this)
            setPlaceDetail(
                getString(
                    R.string.map_route_summary,
                    GpxNav.formatDistance(route.distanceM, units),
                    rideTime(route.durationSec),
                ),
            )
        } else {
            map?.zoomToRoute(routePoints.mapNotNull { it ?: me }.map { it.lat to it.lon })
        }
    }

    /** "28 min", "1 h 05": how long the ride takes, written like Google Maps does. */
    private fun rideTime(seconds: Double): String {
        val min = (seconds / 60).roundToInt().coerceAtLeast(1)
        return if (min < 60) "$min min" else String.format(Locale.US, "%d h %02d", min / 60, min % 60)
    }

    /**
     * The route card's list: start, stops, "Add a stop", destination. Each point can be dragged,
     * and removed while there are more than two; past four lines the list scrolls instead of
     * covering the map.
     */
    private fun setupRouteList() {
        val list = findViewById<RecyclerView>(R.id.map_route_list)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = routeAdapter
        list.addItemDecoration(RouteDots())
        routeDrag.attachToRecyclerView(list)
    }

    /** The card's lines in order: an index in [routePoints], or [ADD_ROW] for "Add a stop". */
    private val routeRows = mutableListOf<Int>()

    /** Points in order, "Add a stop" just before the destination while stops can still be added. */
    private fun buildRouteRows() {
        routeRows.clear()
        routeRows += routePoints.indices
        if (routePoints.size >= 2 && routePoints.size - 2 < MAX_STOPS) routeRows.add(routeRows.lastIndex, ADD_ROW)
    }

    private fun renderRouteCard() {
        buildRouteRows()
        @Suppress("NotifyDataSetChanged") // icons depend on each line's place in the list
        routeAdapter.notifyDataSetChanged()
        findViewById<View>(R.id.map_route_list).updateLayoutParams<LinearLayout.LayoutParams> {
            // Four whole lines at most, then it scrolls: no half line cut at the bottom.
            height = if (routeRows.size > 4) dp(ROUTE_ROW_DP * 4) else LinearLayout.LayoutParams.WRAP_CONTENT
        }
    }

    private inner class RoutePointHolder(row: LinearLayout) : RecyclerView.ViewHolder(row) {
        val icon = row.getChildAt(0) as ImageView
        val name = row.getChildAt(1) as TextView
        val remove = row.getChildAt(2) as ImageButton
        val handle = row.getChildAt(3) as ImageView
    }

    /** "Add a stop": a grey line, not draggable; a point can still be dragged across it. */
    private inner class AddStopHolder(row: View) : RecyclerView.ViewHolder(row)

    /** The point a line shows, or null for "Add a stop" (or a line on its way out). */
    private fun pointAt(holder: RecyclerView.ViewHolder): Int? {
        val pos = holder.bindingAdapterPosition
        if (pos == RecyclerView.NO_POSITION) return null
        return routeRows.getOrNull(pos)?.takeIf { it != ADD_ROW }
    }

    private val routeAdapter: RecyclerView.Adapter<RecyclerView.ViewHolder> =
        object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun getItemCount() = routeRows.size

            override fun getItemViewType(position: Int) = if (routeRows[position] == ADD_ROW) VIEW_ADD else VIEW_POINT

            @android.annotation.SuppressLint("ClickableViewAccessibility") // the row itself stays clickable
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                if (viewType == VIEW_ADD) {
                    val row = routeRow(R.drawable.ic_fab_plus, getString(R.string.map_route_add_stop)) {
                        startPicking(routePoints.lastIndex, new = true)
                    }.apply {
                        layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ROUTE_ROW_DP))
                        setBackgroundColor(ContextCompat.getColor(this@GpxActivity, R.color.surface))
                        foreground = ContextCompat.getDrawable(this@GpxActivity, themeRes(android.R.attr.selectableItemBackground))
                        val grey = ContextCompat.getColor(this@GpxActivity, R.color.text_secondary)
                        (getChildAt(0) as ImageView).setColorFilter(grey)
                        (getChildAt(1) as TextView).setTextColor(grey)
                    }
                    return AddStopHolder(row)
                }
                val row = routeRow(R.drawable.ic_route_stop, "") {}.apply {
                    layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ROUTE_ROW_DP))
                    // Solid so the line being dragged lifts with its shadow over the others.
                    setBackgroundColor(ContextCompat.getColor(this@GpxActivity, R.color.surface))
                    foreground = ContextCompat.getDrawable(this@GpxActivity, themeRes(android.R.attr.selectableItemBackground))
                    addView(ImageButton(this@GpxActivity).apply {
                        layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
                        setBackgroundResource(themeRes(android.R.attr.selectableItemBackgroundBorderless))
                        setImageResource(R.drawable.ic_dash_close)
                        setColorFilter(ContextCompat.getColor(this@GpxActivity, R.color.text_secondary))
                    })
                    addView(ImageView(this@GpxActivity).apply {
                        layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
                        scaleType = ImageView.ScaleType.CENTER_INSIDE
                        setImageResource(R.drawable.ic_drag_handle)
                        setColorFilter(ContextCompat.getColor(this@GpxActivity, R.color.text_secondary))
                    })
                }
                val holder = RoutePointHolder(row)
                row.setOnClickListener { pointAt(holder)?.let { startPicking(it) } }
                holder.remove.setOnClickListener {
                    val i = pointAt(holder) ?: return@setOnClickListener
                    if (routePoints.size <= 2) return@setOnClickListener
                    routePoints.removeAt(i)
                    computeRoute()
                }
                // The grip drags at once; a long press anywhere on the line does too.
                holder.handle.setOnTouchListener { _, ev ->
                    if (ev.actionMasked == MotionEvent.ACTION_DOWN) routeDrag.startDrag(holder)
                    false
                }
                return holder
            }

            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                if (holder !is RoutePointHolder) return
                val index = routeRows[position]
                val point = routePoints[index]
                val label = point?.name ?: getString(R.string.map_route_start_me)
                holder.icon.setImageResource(
                    when {
                        index == routePoints.lastIndex -> R.drawable.ic_map_pin
                        point == null -> R.drawable.ic_route_me
                        index == 0 -> R.drawable.ic_route_start
                        else -> R.drawable.ic_route_stop
                    },
                )
                holder.name.text = label
                holder.remove.isVisible = routePoints.size > 2
                holder.remove.contentDescription = getString(R.string.map_route_remove_stop, label)
                holder.handle.contentDescription = getString(R.string.map_route_reorder, label)
            }
        }

    /**
     * Drag a point up or down to change the order, across "Add a stop" too. On release the points
     * are read in their new order, "Add a stop" goes back before the destination, and the route
     * is worked out again.
     */
    private val routeDrag: ItemTouchHelper = ItemTouchHelper(
        object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
            var moved = false

            override fun getDragDirs(rv: RecyclerView, vh: RecyclerView.ViewHolder): Int =
                if (vh is AddStopHolder) 0 else super.getDragDirs(rv, vh)

            override fun onMove(
                rv: RecyclerView,
                vh: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder,
            ): Boolean {
                val from = vh.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
                Collections.swap(routeRows, from, to)
                routeAdapter.notifyItemMoved(from, to)
                moved = true
                return true
            }

            override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) = Unit

            override fun clearView(rv: RecyclerView, vh: RecyclerView.ViewHolder) {
                super.clearView(rv, vh)
                if (!moved) return
                moved = false
                val order = routeRows.filter { it != ADD_ROW }.map { routePoints[it] }
                routePoints.clear()
                routePoints += order
                // After the drop settles: icons follow the new order, then the new route.
                rv.post { computeRoute() }
            }
        },
    )

    /** The dotted link between the icons of two lines, drawn so it follows a dragged line. */
    private inner class RouteDots : RecyclerView.ItemDecoration() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ContextCompat.getColor(this@GpxActivity, R.color.outline_strong)
        }

        override fun onDraw(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
            val x = dp(4 + 12).toFloat()
            val r = dp(2) / 1.5f
            for (i in 0 until parent.childCount) {
                val child = parent.getChildAt(i)
                if (parent.getChildAdapterPosition(child) == routeRows.lastIndex) continue
                val y = child.bottom + child.translationY
                for (k in -1..1) c.drawCircle(child.left + x, y + k * dp(7), r, paint)
            }
        }
    }

    /**
     * Choose a route point with the search bar: point [index], or a new stop just before the
     * destination when [new]. No panel until something is searched; "my location" is the ⌖ in
     * the bar (and the first result) while no point is already there.
     */
    private fun startPicking(index: Int, new: Boolean = false) {
        picking = index
        pickingNew = new
        animateMapChrome()
        findViewById<View>(R.id.map_route_card).isVisible = false
        findViewById<View>(R.id.map_search_card).isVisible = true
        findViewById<View>(R.id.map_menu).isVisible = false
        findViewById<View>(R.id.map_pick_me).isVisible = canPickMe()
        searchEdit.text = null
        searchEdit.setHint(
            when {
                new -> R.string.map_route_pick_stop
                index == 0 -> R.string.map_route_pick_start
                index == routePoints.lastIndex -> R.string.map_search_hint
                else -> R.string.map_route_pick_stop
            },
        )
        lastResults = emptyList()
        resultsBox.removeAllViews()
        showSheet(Sheet.NONE)
        searchEdit.requestFocus()
        // Shown as soon as the window has focus, even right after the screen opens.
        WindowCompat.getInsetsController(window, searchEdit).show(WindowInsetsCompat.Type.ime())
    }

    /** "My location" is offered for an existing point while the route doesn't use it already. */
    private fun canPickMe(): Boolean = picking != null && !pickingNew && routePoints.none { it == null }

    private fun myPositionRow(): View =
        routeRow(R.drawable.ic_route_me, getString(R.string.map_route_start_me)) { fillSlot(null) }.apply {
            minimumHeight = dp(56)
            setPadding(dp(18), 0, dp(18), 0)
        }

    /** The place chosen for the point being picked (null = my location). */
    private fun fillSlot(place: MapPlace?) {
        val index = picking ?: return
        when {
            // A new stop goes after the others, the destination always stays last.
            pickingNew -> if (place != null) routePoints.add(routePoints.lastIndex, place)
            index in routePoints.indices -> routePoints[index] = place
        }
        endPicking()
        computeRoute()
    }

    private fun cancelPicking() {
        endPicking()
        renderRouteCard()
        drawRoutePoints()
    }

    private fun endPicking() {
        picking = null
        pickingNew = false
        hideKeyboard()
        searchEdit.text = null
        searchEdit.setHint(R.string.map_search_hint)
        findViewById<View>(R.id.map_menu).isVisible = true
        findViewById<View>(R.id.map_pick_me).isVisible = false
        setRouteChrome(true)
        showSheet(Sheet.ROUTE)
    }

    /**
     * Home tile: the route from here to home, worked out and waiting for Start; without a home
     * yet, its page first.
     */
    private fun goHome() {
        val home = MapPlaces.home(this)
        if (home == null) {
            HomeAddressActivity.start(this, thenRoute = true)
            finish()
            return
        }
        map?.setCenter(home.lat, home.lon, 13.0)
        openRoute(home, listOf(null, home), fromResults = false)
    }

    /**
     * Start: from my location the planned route is ridden as is; from anywhere else the start
     * becomes the first stop, so the ride leads there first.
     */
    private fun startRoute() {
        val points = resolvedPoints() ?: return
        val dest = points.last()
        val middle = points.subList(1, points.lastIndex)
        if (routePoints.first() == null) {
            goTo(dest, route = plannedRoute, stops = middle)
        } else {
            goTo(dest, route = null, stops = listOf(points.first()) + middle)
        }
    }

    /** A line of the route card: icon, then the label; also "My location" in the results. */
    private fun routeRow(icon: Int, label: String, onClick: () -> Unit): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(44)
            setPadding(dp(4), 0, 0, 0)
            setBackgroundResource(themeRes(android.R.attr.selectableItemBackground))
            setOnClickListener { onClick() }
            addView(ImageView(this@GpxActivity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setImageResource(icon)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
            addView(TextView(this@GpxActivity).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginStart = dp(14) }
                text = label
                textSize = 15f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(ContextCompat.getColor(this@GpxActivity, R.color.text_primary))
            })
        }

    /**
     * Go to [place] (through [stops]): Google Maps when Android Auto is already on the dash, else
     * our own map on the bike, or on the phone when no bike is paired yet. [route] is the road
     * route already worked out here, used as is.
     */
    private fun goTo(
        place: MapPlace,
        route: OsrmRouter.Route? = null,
        stops: List<MapPlace> = emptyList(),
    ) {
        if (AaVideoBridge.pipeline != null && !GpxSession.active) {
            Toast.makeText(this, getString(R.string.main_sent_aa, place.name), Toast.LENGTH_SHORT).show()
            NavLauncher.navigateLatLon(
                this, place.lat, place.lon, place.name,
                waypoints = stops.map { it.lat to it.lon },
            ) { LogBus.log(it) }
            finish()
            return
        }
        val live = ConnectionState.phase == Phase.STREAMING || ConnectionState.phase == Phase.MIRRORING
        val toBike = live || BikeMemory.lastQr(this) != null
        if (!toBike) Toast.makeText(this, R.string.map_no_bike_preview, Toast.LENGTH_LONG).show()
        navigateTo(place, toBike, route, stops)
    }

    private fun updateBack() {
        pageBack.isEnabled = openPage != null || sheet != Sheet.NONE || picking != null || suggestionsShown()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        openPage?.let { outState.putString(STATE_PAGE, resources.getResourceEntryName(it)) }
        // The panel too, so turning the phone keeps the results, the place or the route.
        outState.putString(STATE_SHEET, sheet.name)
        outState.putParcelableArrayList(STATE_RESULTS, ArrayList(lastResults.map(::placeBundle)))
        outState.putCharSequence(STATE_RESULTS_HEADING, resultsHeading.text)
        pickedPlace?.let { outState.putBundle(STATE_PLACE, placeBundle(it)) }
        outState.putBoolean(STATE_FROM_RESULTS, if (sheet == Sheet.ROUTE) routeFromResults else placeFromResults)
        // "My location" is an empty bundle.
        outState.putParcelableArrayList(STATE_ROUTE, ArrayList(routePoints.map { it?.let(::placeBundle) ?: Bundle() }))
        routeOrigin?.let { outState.putBundle(STATE_ROUTE_ORIGIN, placeBundle(it)) }
    }

    /** Back to the panel saved by [onSaveInstanceState]; a point being chosen goes back to the route. */
    private fun restorePanel(state: Bundle) {
        fun places(key: String) = BundleCompat.getParcelableArrayList(state, key, Bundle::class.java).orEmpty()
        lastResults = places(STATE_RESULTS).mapNotNull(::bundlePlace)
        val fromResults = state.getBoolean(STATE_FROM_RESULTS)
        when (state.getString(STATE_SHEET)) {
            Sheet.RESULTS.name -> {
                showResults(lastResults)
                state.getCharSequence(STATE_RESULTS_HEADING)?.let { resultsHeading.text = it }
            }
            Sheet.PLACE.name -> state.getBundle(STATE_PLACE)?.let(::bundlePlace)?.let { selectPlace(it, fromResults) }
            Sheet.ROUTE.name -> {
                val points = places(STATE_ROUTE).map(::bundlePlace)
                if (points.size < 2) return
                openRoute(state.getBundle(STATE_ROUTE_ORIGIN)?.let(::bundlePlace), points, fromResults)
            }
        }
    }

    /** Show sub-page [pageId], or the main page when null. */
    private fun showPage(pageId: Int?) {
        val target = pageId?.takeIf { it in pages }
        val fromId = openPage ?: R.id.map_page_main
        val toId = target ?: R.id.map_page_main
        val forward = depth(target) >= depth(openPage)
        openPage = target
        for (id in pages.keys + R.id.map_page_main) {
            if (id != fromId && id != toId) findViewById<View>(id).visibility = View.GONE
        }
        PageSlide.swap(findViewById(fromId), findViewById(toId), forward)
        findViewById<TextView>(R.id.map_title).setText(target?.let { pages[it]?.first } ?: R.string.gpx_map)
        // The map has its own back button in the search bar; pages use the title bar.
        findViewById<View>(R.id.map_toolbar).isVisible = target != null
        if (target == null) hideKeyboard()
        updateBack()
    }

    private fun hideKeyboard() {
        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
            .hideSoftInputFromWindow(searchEdit.windowToken, 0)
        searchEdit.clearFocus()
    }

    /** How deep [pageId] sits under the main page (0), so a step up slides back. */
    private fun depth(pageId: Int?): Int = if (pageId == null) 0 else 1 + depth(pages[pageId]?.second)

    /** Offline area size and detail. */
    private fun wireOfflineSegments() {
        findViewById<MaterialButton>(R.id.gpx_offline_detail_std).setOnClickListener {
            offlineHighDetail = false
            refreshOfflineControls()
        }
        findViewById<MaterialButton>(R.id.gpx_offline_detail_high).setOnClickListener {
            offlineHighDetail = true
            refreshOfflineControls()
        }
        findViewById<MaterialButton>(R.id.gpx_offline_radius_10).setOnClickListener {
            offlineRadiusKm = 10
            refreshOfflineControls()
        }
        findViewById<MaterialButton>(R.id.gpx_offline_radius_25).setOnClickListener {
            offlineRadiusKm = 25
            refreshOfflineControls()
        }
        findViewById<MaterialButton>(R.id.gpx_offline_radius_50).setOnClickListener {
            offlineRadiusKm = 50
            refreshOfflineControls()
        }
    }

    /** Paint the segment matching [selected] in brand orange; the rest stay neutral. */
    private fun <T> highlight(selected: T, vararg pairs: Pair<Int, T>) {
        val onColor = ContextCompat.getColor(this, R.color.ink)
        val onText = ContextCompat.getColor(this, R.color.on_ink)
        val offColor = ContextCompat.getColor(this, R.color.surface_high)
        val offText = ContextCompat.getColor(this, R.color.text_primary)
        for ((id, value) in pairs) {
            val btn = findViewById<MaterialButton>(id)
            val on = value == selected
            btn.backgroundTintList = ColorStateList.valueOf(if (on) onColor else offColor)
            btn.setTextColor(if (on) onText else offText)
            if (id in OFFLINE_SEGMENT_IDS) {
                btn.isEnabled = !offlineBusy
                btn.alpha = if (offlineBusy) 0.45f else 1f
            }
        }
    }

    private fun refreshSettingsUi() {
        refreshOfflineControls()
        refreshOfflineList()
        corridorBtn.text = if (corridorPois.isEmpty()) {
            getString(R.string.gpx_download_roadside_poi_track)
        } else {
            getString(R.string.gpx_roadside_poi_ready, corridorPois.size)
        }
        val parked = MapPlaces.parked(this)
        // "Go home" / "back to my bike" only show once there's a place to go to.
        goParkedBtn.isVisible = parked != null
        findViewById<View>(R.id.map_parked_divider).isVisible = parked != null
        findViewById<View>(R.id.gpx_go_home_hub).isVisible = MapPlaces.home(this) != null
        findViewById<View>(R.id.map_home_divider).isVisible = MapPlaces.home(this) != null
        goParkedBtn.isEnabled = parked != null
        goParkedBtn.setText(R.string.gpx_navigate_to_parked_bike)
        findViewById<MaterialButton>(R.id.gpx_clear_parked).apply {
            isVisible = parked != null
        }
        findViewById<MaterialButton>(R.id.gpx_park_here).text =
            if (parked != null) getString(R.string.gpx_update_parking_here)
            else getString(R.string.gpx_mark_parking_here)
        val home = MapPlaces.home(this)
        findViewById<MaterialButton>(R.id.gpx_go_home_hub).apply {
            isEnabled = home != null
            text = getString(R.string.gpx_navigate_home)
        }
    }

    private fun markParkingHere() {
        ensureLocationPermission()
        val near = lastKnown()
        if (near == null) {
            Toast.makeText(this, getString(R.string.gpx_need_gps_mark_parking), Toast.LENGTH_SHORT).show()
            return
        }
        val replacing = MapPlaces.parked(this) != null
        MapPlaces.setParked(
            this,
            MapPlace(getString(R.string.dash_parked), near.first, near.second, "parking"),
        )
        refreshSettingsUi()
        refreshLists()
        Toast.makeText(
            this,
            if (replacing) getString(R.string.gpx_parking_spot_updated)
            else getString(R.string.gpx_parking_spot_saved),
            Toast.LENGTH_SHORT,
        ).show()
    }

    /** Session overlays that are not re-read live from [MapPlaces] (corridor POI cache). */
    private fun overlays(): List<MapPlace> = corridorPois

    private fun downloadCorridorPois() {
        val track = parsed ?: return
        corridorBtn.isEnabled = false
        progressLabel.text = getString(R.string.gpx_downloading_roadside_poi)
        OverpassClient.corridorPoisAsync(
            track.points,
            onResult = { list ->
                runOnUiThread {
                    corridorPois = list
                    OfflinePoiIndex.setCorridorCache(list)
                    corridorBtn.isEnabled = true
                    refreshSettingsUi()
                    progressLabel.text = if (list.isEmpty()) {
                        getString(R.string.gpx_no_roadside_poi_in_corridor)
                    } else {
                        getString(R.string.gpx_roadside_poi_count, list.size)
                    }
                    Toast.makeText(this, progressLabel.text, Toast.LENGTH_LONG).show()
                }
            },
            onError = { err ->
                runOnUiThread {
                    corridorBtn.isEnabled = true
                    progressLabel.text = err
                    Toast.makeText(this, err, Toast.LENGTH_LONG).show()
                }
            },
        )
    }

    private fun exportMapData() {
        try {
            val json = MapDataBackup.exportJson(this)
            val dir = File(cacheDir, "map-backup").apply { mkdirs() }
            val file = File(dir, MapDataBackup.suggestedFileName())
            file.writeText(json, Charsets.UTF_8)
            val uri = androidx.core.content.FileProvider.getUriForFile(
                this, "$packageName.fileprovider", file,
            )
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_SUBJECT, getString(R.string.gpx_export_map_subject))
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                clipData = android.content.ClipData.newUri(contentResolver, file.name, uri)
            }
            startActivity(Intent.createChooser(send, getString(R.string.gpx_export_map_chooser)))
            LogBus.log("→ Map data exported: ${file.name}")
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.gpx_export_failed, e.toString()), Toast.LENGTH_LONG).show()
        }
    }

    /** Primary Start: free ride projected to the bike (own-content, no Android Auto). */
    private fun startFreeRide() {
        if (DependencyPrompt.showForConnect(this, forScan = false)) return
        ensureLocationPermission()
        ProjectionHolder.projection?.let { try { it.stop() } catch (_: Exception) {} }
        ProjectionHolder.projection = null
        GpxSession.prepareFreeRide(overlays())
        MapPlaces.pushHistory(
            this,
            MapPlace(
                getString(R.string.gpx_free_ride_place),
                0.0,
                0.0,
                "mode",
                getString(R.string.gpx_free_ride_started),
            ),
        )
        launchSession(toBike = true)
    }

    /** See the map on the phone (no bike) — free explore. Never auto-starts a route. */
    private fun seeMapOnPhone() {
        ensureLocationPermission()
        ProjectionHolder.projection?.let { try { it.stop() } catch (_: Exception) {} }
        ProjectionHolder.projection = null
        // Walk-back to the bike is explicit: use "Navigate to parked", not this button.
        GpxSession.prepareFreeRide(overlays())
        launchSession(toBike = false)
    }

    private fun openGpxOnPhoneMap() {
        val file = cachedFile ?: return
        ensureLocationPermission()
        ProjectionHolder.projection?.let { try { it.stop() } catch (_: Exception) {} }
        ProjectionHolder.projection = null
        GpxSession.prepareGpx(file, displayName, overlays())
        launchSession(toBike = false)
    }

    private fun startGpxProjection() {
        val file = cachedFile ?: return
        if (DependencyPrompt.showForConnect(this, forScan = false)) return
        if (BikeMemory.lastQr(this) == null) {
            Toast.makeText(this, getString(R.string.gpx_no_bike_open_phone_map), Toast.LENGTH_LONG).show()
            openGpxOnPhoneMap()
            return
        }
        if (!offlineReady) {
            Toast.makeText(
                this,
                getString(R.string.gpx_tip_download_offline_first),
                Toast.LENGTH_LONG,
            ).show()
        }
        ProjectionHolder.projection?.let { try { it.stop() } catch (_: Exception) {} }
        ProjectionHolder.projection = null
        GpxSession.prepareGpx(file, displayName, overlays())
        launchSession(toBike = true)
    }

    /** Navigate to a searched place. [toBike] projects to the bike; false keeps it on the phone. */
    private fun navigateTo(
        place: MapPlace,
        toBike: Boolean = true,
        route: OsrmRouter.Route? = null,
        stops: List<MapPlace> = emptyList(),
    ) {
        if (toBike && DependencyPrompt.showForConnect(this, forScan = false)) return
        ensureLocationPermission()
        ProjectionHolder.projection?.let { try { it.stop() } catch (_: Exception) {} }
        ProjectionHolder.projection = null
        MapPlaces.pushHistory(this, place)
        GpxSession.prepareNavTo(place, overlays(), route, stops)
        launchSession(toBike = toBike)
    }

    /** Phone Dash preview by default; [toBike] joins the bike when a QR is saved. */
    private fun launchSession(toBike: Boolean) {
        val live = ConnectionState.phase == Phase.STREAMING ||
            ConnectionState.phase == Phase.MIRRORING
        if (!toBike && !live) {
            HudViewActivity.startGpxPreview(this)
            finish()
            return
        }
        startActivity(
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(MainActivity.EXTRA_START_GPX, true)
                putExtra(MainActivity.EXTRA_GPX_TO_BIKE, toBike)
            },
        )
        finish()
    }

    private fun downloadOffline() {
        // Compliant offline = MapLibre vector region for the track corridor (OpenFreeMap).
        downloadAreaAroundTrack()
    }

    private fun zoomMax(): Int =
        if (offlineHighDetail) GpxOsmdroid.AREA_ZOOM_HIGH_MAX else GpxOsmdroid.AREA_ZOOM_STANDARD_MAX

    private fun refreshOfflineControls() {
        offlineHereBtn.isEnabled = !offlineBusy
        offlineTrackBtn.isEnabled = !offlineBusy && (parsed?.points?.isNotEmpty() == true)
        offlineClearRasterBtn.isEnabled = !offlineBusy
        highlight(
            offlineHighDetail,
            R.id.gpx_offline_detail_std to false,
            R.id.gpx_offline_detail_high to true,
        )
        highlight(
            offlineRadiusKm,
            R.id.gpx_offline_radius_10 to 10,
            R.id.gpx_offline_radius_25 to 25,
            R.id.gpx_offline_radius_50 to 50,
        )
    }

    private fun refreshOfflineList() {
        val areas = OfflineAreasStore.list(this)
        offlineList.removeAllViews()
        val rasterMb = GpxOsmdroid.rasterCacheBytes(this) / (1024 * 1024)
        offlineClearRasterBtn.text = getString(R.string.gpx_clear_cached_bike_tiles_mb, rasterMb)
        if (areas.isEmpty()) {
            offlineList.addView(TextView(this).apply {
                text = getString(R.string.gpx_no_offline_areas_yet)
                setTextColor(ContextCompat.getColor(this@GpxActivity, R.color.text_secondary))
                textSize = 13f
            })
        } else {
            for (a in areas) offlineList.addView(offlineRow(a))
        }
        // Fill in real vector sizes asynchronously.
        MapOfflineManager.listAreas(this) { summaries ->
            runOnUiThread {
                val byName = summaries.associateBy { it.name }
                offlineList.removeAllViews()
                if (areas.isEmpty()) {
                    offlineList.addView(TextView(this).apply {
                        text = getString(R.string.gpx_no_offline_areas_yet)
                        setTextColor(ContextCompat.getColor(this@GpxActivity, R.color.text_secondary))
                        textSize = 13f
                    })
                } else {
                    for (a in areas) offlineList.addView(offlineRow(a, byName[a.name]?.sizeBytes ?: 0L))
                }
            }
        }
    }

    private fun offlineAreaDetailText(
        quality: String,
        area: OfflineAreasStore.Area,
        vectorMb: Long,
    ): String = when {
        area.vector && area.raster ->
            getString(R.string.gpx_offline_area_detail_vector_raster, quality, vectorMb)
        area.vector ->
            getString(R.string.gpx_offline_area_detail_vector, quality, vectorMb)
        area.raster ->
            getString(R.string.gpx_offline_area_detail_raster, quality)
        else ->
            getString(R.string.gpx_offline_area_detail, quality)
    }

    private fun offlineRow(a: OfflineAreasStore.Area, vectorBytes: Long = 0L): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 8, 0, 8)
        }
        row.addView(TextView(this).apply {
            text = a.name
            setTextColor(ContextCompat.getColor(this@GpxActivity, R.color.text_primary))
            textSize = 15f
        })
        val detail = if (a.zoomMax >= GpxOsmdroid.AREA_ZOOM_HIGH_MAX) {
            getString(R.string.gpx_high)
        } else {
            getString(R.string.gpx_standard)
        }
        val vmb = vectorBytes / (1024 * 1024)
        row.addView(TextView(this).apply {
            text = offlineAreaDetailText(detail, a, vmb)
            setTextColor(ContextCompat.getColor(this@GpxActivity, R.color.text_secondary))
            textSize = 12f
        })
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        actions.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = getString(R.string.gpx_delete)
            textSize = 12f
            isEnabled = !offlineBusy
            setOnClickListener { deleteOfflineArea(a) }
        })
        row.addView(actions)
        return row
    }

    private fun deleteOfflineArea(a: OfflineAreasStore.Area) {
        MapOfflineManager.deleteArea(this, a.name) { ok ->
            runOnUiThread {
                OfflineAreasStore.remove(this, a.name)
                OfflineRoadGraph.deleteForArea(this, a.name)
                refreshOfflineList()
                Toast.makeText(
                    this,
                    if (ok) getString(R.string.gpx_offline_area_deleted, a.name)
                    else getString(R.string.gpx_offline_area_partial_delete),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    private fun clearRasterCache() {
        if (offlineBusy) return
        GpxOsmdroid.clearRasterCache(this)
        refreshOfflineList()
        Toast.makeText(this, getString(R.string.gpx_cached_bike_tiles_cleared), Toast.LENGTH_SHORT).show()
    }

    private fun downloadAreaAroundMe() {
        ensureLocationPermission()
        val near = lastKnown()
        if (near == null) {
            Toast.makeText(this, getString(R.string.gpx_need_gps_pick_area), Toast.LENGTH_SHORT).show()
            return
        }
        val (lat, lon) = near
        val dLat = offlineRadiusKm / 111.32
        val dLon = offlineRadiusKm / (111.32 * Math.cos(Math.toRadians(lat)).coerceAtLeast(0.01))
        val name = getString(R.string.gpx_near_me_area_name, offlineRadiusKm)
        downloadOfflineArea(name, lat + dLat, lat - dLat, lon + dLon, lon - dLon)
    }

    private fun downloadAreaAroundTrack() {
        val track = parsed ?: return
        if (track.points.isEmpty()) return
        var north = -90.0
        var south = 90.0
        var east = -180.0
        var west = 180.0
        for (p in track.points) {
            if (p.lat > north) north = p.lat
            if (p.lat < south) south = p.lat
            if (p.lon > east) east = p.lon
            if (p.lon < west) west = p.lon
        }
        // Pad ~2 km so junctions just off the line are covered.
        val pad = 2.0 / 111.32
        val name = "GPX · ${displayName.take(24)}"
        downloadOfflineArea(name, north + pad, south - pad, east + pad, west - pad)
    }

    /** Google-style offline: download the MapLibre vector region (OpenFreeMap) for this bbox. */
    private fun downloadOfflineArea(
        name: String,
        north: Double,
        south: Double,
        east: Double,
        west: Double,
    ) {
        if (offlineBusy) return
        val zMax = zoomMax()
        offlineBusy = true
        refreshOfflineControls()
        offlineAreaProgress.isVisible = true
        offlineAreaProgress.isIndeterminate = true
        progressLabel.text = getString(R.string.gpx_downloading_offline_map, name)

        val bounds = LatLngBounds.Builder()
            .include(LatLng(north, east))
            .include(LatLng(south, west))
            .build()
        val styles = listOf(
            MapLibreDashController.STYLE_DAY to false,
            MapLibreDashController.STYLE_NIGHT to true,
        )
        MapOfflineManager.downloadArea(
            this,
            name,
            bounds,
            GpxOsmdroid.AREA_ZOOM_MIN.toDouble(),
            zMax.toDouble(),
            styles,
            onProgress = { percent, bytes ->
                runOnUiThread {
                    offlineAreaProgress.isIndeterminate = false
                    offlineAreaProgress.max = 100
                    offlineAreaProgress.progress = percent.coerceIn(0, 100)
                    progressLabel.text = getString(
                        R.string.gpx_offline_map_progress,
                        percent.coerceIn(0, 100),
                        bytes / (1024 * 1024),
                    )
                }
            },
            onDone = { ok, message ->
                if (!ok) {
                    runOnUiThread {
                        finishOfflineArea(name, north, south, east, west, zMax, vector = false, raster = false, message = message)
                    }
                } else {
                    // Map tiles done → also build the free on-device routing graph for this area.
                    runOnUiThread {
                        offlineAreaProgress.isIndeterminate = true
                        progressLabel.text = getString(R.string.gpx_offline_map_building_routing)
                    }
                    kotlin.concurrent.thread(name = "offline-route-build") {
                        val routed = runCatching {
                            OfflineRoadGraph.buildForArea(
                                this, name, south, west, north, east,
                                onProgress = { s -> runOnUiThread { progressLabel.text = s } },
                            )
                            true
                        }.getOrElse { e ->
                            LogBus.log("[route] offline routing build failed: ${e.message}")
                            false
                        }
                        runOnUiThread {
                            val msg = if (routed) {
                                getString(R.string.gpx_offline_map_routing_ready, name)
                            } else {
                                getString(R.string.gpx_offline_map_routing_unavailable, name)
                            }
                            finishOfflineArea(name, north, south, east, west, zMax, vector = true, raster = false, message = msg)
                        }
                    }
                }
            },
        )
    }

    private fun finishOfflineArea(
        name: String,
        north: Double,
        south: Double,
        east: Double,
        west: Double,
        zMax: Int,
        vector: Boolean,
        raster: Boolean,
        message: String,
    ) {
        offlineBusy = false
        offlineAreaProgress.isVisible = false
        progressLabel.text = message
        if (vector || raster) {
            OfflineAreasStore.add(
                this,
                OfflineAreasStore.Area(
                    name = name,
                    north = north, south = south, east = east, west = west,
                    zoomMax = zMax, vector = vector, raster = raster,
                    createdAt = System.currentTimeMillis(),
                ),
            )
            offlineReady = true
        }
        refreshOfflineControls()
        refreshOfflineList()
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun runSearch() {
        suggester.stop()
        val q = searchEdit.text?.toString().orEmpty()
        if (q.isBlank()) {
            Toast.makeText(this, getString(R.string.gpx_type_place_name), Toast.LENGTH_SHORT).show()
            return
        }
        hideKeyboard()
        lastResults = emptyList()
        resultsBox.removeAllViews()
        resultsBox.addView(emptyLabel(R.string.gpx_searching))
        resultsHeading.setText(R.string.map_results_title)
        showSheet(Sheet.RESULTS)
        val near = searchCenter()
        val offline = OfflinePoiIndex.search(this, q, near?.first, near?.second)
        // Prefer online location-biased results (Photon) so "Plo"/"Cons" surface major cities.
        NominatimSearch.searchAsync(
            q, near?.first, near?.second,
            onResult = { list -> runOnUiThread {
                showResults(if (list.isNotEmpty()) list else offline)
            } },
            onError = { err -> runOnUiThread {
                if (offline.isNotEmpty()) {
                    showResults(offline)
                } else {
                    showSheet(Sheet.NONE)
                    Toast.makeText(this, err, Toast.LENGTH_LONG).show()
                }
            } },
        )
    }

    /**
     * Where "nearby" means: around the place you picked (parking where you are going), else
     * around you.
     */
    private fun searchCenter(): Pair<Double, Double>? =
        chipAnchor?.let { it.lat to it.lon } ?: myFix ?: lastKnown()

    private fun runPoi(chip: NominatimSearch.PoiChip) {
        val near = searchCenter()
        if (near == null) {
            if (!locationOn()) {
                askLocationOn()
            } else {
                Toast.makeText(this, R.string.map_waiting_fix, Toast.LENGTH_SHORT).show()
                ensureLocationPermission()
            }
            return
        }
        val label = NominatimSearch.chipLabel(this, chip)
        hideKeyboard()
        // The list is about the shortcut now, not about what was typed before.
        searchEdit.text = null
        lastResults = emptyList()
        resultsBox.removeAllViews()
        resultsBox.addView(emptyLabel(getString(R.string.gpx_finding_poi, label)))
        resultsHeading.text = label
        showSheet(Sheet.RESULTS)
        val units = MapPrefs.units(this)
        fun withDistance(list: List<MapPlace>): List<MapPlace> =
            list.map { p ->
                val dM = OverpassClient.approxMetres(near.first, near.second, p.lat, p.lon)
                val sub = listOf(GpxNav.formatDistance(dM, units), p.subtitle)
                    .filter { it.isNotBlank() }.joinToString(" · ")
                p.copy(category = chip.label, subtitle = sub)
            }.sortedBy { OverpassClient.approxMetres(near.first, near.second, it.lat, it.lon) }
        val offline = OfflinePoiIndex.nearbyCategory(
            this, chip.label, near.first, near.second,
        )
        if (offline.isNotEmpty()) {
            showResults(withDistance(offline))
            return
        }
        // Real "around me" tag search (nearest first), not a text search for the word.
        OverpassClient.nearbyByTagAsync(
            chip.query, near.first, near.second,
            unnamed = label,
            onResult = { list -> runOnUiThread { showResults(withDistance(list)) } },
            onError = { err -> runOnUiThread {
                showSheet(Sheet.NONE)
                Toast.makeText(this, err, Toast.LENGTH_LONG).show()
            } },
        )
    }

    /** Results in the map panel (about four rows tall at most, then it scrolls) and as pins. */
    private fun showResults(list: List<MapPlace>) {
        if (isFinishing || isDestroyed) return
        lastResults = list
        resultsBox.removeAllViews()
        showSheet(Sheet.RESULTS)
        findViewById<View>(R.id.map_results_scroll).layoutParams.height =
            if (list.size > 4) dp(288) else LinearLayout.LayoutParams.WRAP_CONTENT
        if (canPickMe()) resultsBox.addView(myPositionRow())
        if (list.isEmpty()) {
            resultsBox.addView(emptyLabel(R.string.gpx_no_results))
            return
        }
        for (p in list) {
            resultsBox.addView(placeRow(p, showFav = true, showMarker = true, showGo = true))
        }
        map?.setPins(list)
        frameResults(list)
    }

    private fun suggestionsShown(): Boolean = findViewById<View>(R.id.map_suggest_scroll).isVisible

    /** The list under the search bar, in the same card; past four lines it scrolls. */
    private fun showSuggestions(list: List<MapPlace>) {
        val scroll = findViewById<View>(R.id.map_suggest_scroll)
        if (!scroll.isVisible) animateMapChrome()
        val box = findViewById<LinearLayout>(R.id.map_suggest_box)
        box.removeAllViews()
        list.forEach { box.addView(suggestionRow(it)) }
        scroll.updateLayoutParams<LinearLayout.LayoutParams> {
            // Four whole lines (and the list's bottom padding), then it scrolls.
            height = if (list.size > 4) dp(PlaceSuggestionRow.HEIGHT_DP * 4 + 8) else LinearLayout.LayoutParams.WRAP_CONTENT
        }
        scroll.scrollTo(0, 0)
        scroll.isVisible = true
        findViewById<View>(R.id.map_suggest_divider).isVisible = true
        updateChips()
        updateBack()
    }

    private fun hideSuggestions() {
        val scroll = findViewById<View>(R.id.map_suggest_scroll)
        if (!scroll.isVisible) return
        animateMapChrome()
        scroll.isVisible = false
        findViewById<View>(R.id.map_suggest_divider).isVisible = false
        findViewById<LinearLayout>(R.id.map_suggest_box).removeAllViews()
        updateChips()
        updateBack()
    }

    /** One suggestion; picked, the bar then names the place, not the few letters typed. */
    private fun suggestionRow(place: MapPlace): View = PlaceSuggestionRow.create(this, place) {
        // A route point clears the bar instead.
        val fillsPoint = picking != null
        if (fillsPoint) selectPlace(place) else routeToSearched(place, fromResults = false)
        if (!fillsPoint) searchEdit.setText(PlaceSuggestionRow.label(this, place))
    }

    /** A place's round icon: a house for home, a blue star for a favourite, else a pin. */
    private fun paintPlaceIcon(icon: ImageView, place: MapPlace) {
        val home = place.category == "home"
        val favorite = !home && MapPlaces.isFavorite(this, place)
        icon.setImageResource(
            when {
                home -> R.drawable.ic_home
                favorite -> R.drawable.ic_star
                else -> R.drawable.ic_place
            },
        )
        icon.setColorFilter(ContextCompat.getColor(this, if (favorite) R.color.accent else R.color.text_primary))
    }

    /** The star follows at once: on this row, in the saved lists, and on the map's pins. */
    private fun favoritesChanged(icon: ImageView, place: MapPlace) {
        paintPlaceIcon(icon, place)
        refreshLists()
        map?.refreshPins()
    }

    /**
     * Frame the best result and its neighbours; a namesake an ocean away keeps its pin but
     * doesn't zoom the map out to the whole world.
     */
    private fun frameResults(list: List<MapPlace>) {
        val best = list.firstOrNull() ?: return
        map?.zoomToRoute(
            list.filter { GpxNav.haversineM(best.lat, best.lon, it.lat, it.lon) < 100_000.0 }
                .map { it.lat to it.lon },
        )
    }

    private fun refreshLists() {
        favBox.removeAllViews()
        // Home and the parked bike are also favourites, pins and recent places: they already have
        // their own line in "My places", so they stay out of these lists.
        fun List<MapPlace>.others() = filterNot { it.category == "home" || it.category == "parking" }
        val favs = MapPlaces.favorites(this).others()
        // A favourite that is pinned too shows once.
        val marks = MapPlaces.markers(this).others()
            .filterNot { m -> favs.any { it.lat == m.lat && it.lon == m.lon } }
        // Empty lists stay out of the way: their section only appears once it has something.
        val hasFavs = favs.isNotEmpty() || marks.isNotEmpty()
        findViewById<View>(R.id.map_fav_label).isVisible = hasFavs
        findViewById<View>(R.id.map_fav_card).isVisible = hasFavs
        if (!hasFavs) {
            favBox.addView(emptyLabel(R.string.gpx_no_favorites_yet))
        } else {
            for (p in favs) favBox.addView(placeRow(p, showFav = false, showMarker = true, showGo = true, unfav = true))
            for (p in marks) {
                favBox.addView(placeRow(p.copy(name = "📌 ${p.name}"), showFav = true, showMarker = false, showGo = true, unmark = true, place = p))
            }
        }
        historyBox.removeAllViews()
        val hist = MapPlaces.history(this).others().filter { it.category != "mode" }
        findViewById<View>(R.id.map_recent_label).isVisible = hist.isNotEmpty()
        findViewById<View>(R.id.map_recent_card).isVisible = hist.isNotEmpty()
        if (hist.isEmpty()) {
            historyBox.addView(emptyLabel(R.string.gpx_no_history_yet))
        } else {
            for (p in hist.take(12)) {
                historyBox.addView(placeRow(p, showFav = true, showMarker = true, showGo = true))
            }
        }
        if (sheet == Sheet.NONE) showSavedPins()
    }

    /**
     * One place in a list: tapping the row shows it on the map; the ⋮ button holds the rest (go,
     * favourite, pin, remove), so each place is one clean line instead of a strip of buttons.
     */
    private fun placeRow(
        display: MapPlace,
        showFav: Boolean,
        showMarker: Boolean,
        showGo: Boolean,
        unfav: Boolean = false,
        unmark: Boolean = false,
        place: MapPlace = display,
    ): LinearLayout {
        val canGo = showGo && !(place.lat == 0.0 && place.lon == 0.0)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(64)
            setPadding(dp(18), dp(10), dp(6), dp(10))
            if (canGo) {
                setBackgroundResource(themeRes(android.R.attr.selectableItemBackground))
                // Show it on the map first; Go is one tap away in the panel.
                setOnClickListener { selectPlace(place) }
            }
        }
        val icon = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            setBackgroundResource(R.drawable.bg_icon_circle)
            setPadding(dp(9), dp(9), dp(9), dp(9))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        paintPlaceIcon(icon, place)
        row.addView(icon)
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(14) }
        }
        texts.addView(TextView(this).apply {
            text = display.name
            setTextColor(ContextCompat.getColor(this@GpxActivity, R.color.text_primary))
            textSize = 15f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        if (place.subtitle.isNotBlank()) {
            texts.addView(TextView(this).apply {
                text = place.subtitle.take(90)
                setTextColor(ContextCompat.getColor(this@GpxActivity, R.color.text_secondary))
                textSize = 13f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
        }
        row.addView(texts)

        // Built when the menu opens: a place can become a favourite in the meantime.
        fun actions() = buildList<Pair<Int, () -> Unit>> {
            if (canGo) add(R.string.map_go to { goTo(place) })
            // Already a favourite: offer to remove it rather than to add it again.
            val favorite = MapPlaces.isFavorite(this@GpxActivity, place)
            if (showFav && !favorite) add(R.string.map_add_favorite to {
                MapPlaces.addFavorite(this@GpxActivity, place)
                Toast.makeText(this@GpxActivity, getString(R.string.gpx_favorite_saved), Toast.LENGTH_SHORT).show()
                favoritesChanged(icon, place)
            })
            if (unfav || (showFav && favorite)) add(R.string.map_remove_favorite to {
                MapPlaces.removeFavorite(this@GpxActivity, place)
                favoritesChanged(icon, place)
            })
            if (showMarker) add(R.string.map_pin to {
                MapPlaces.addMarker(this@GpxActivity, place)
                Toast.makeText(this@GpxActivity, getString(R.string.gpx_marker_saved), Toast.LENGTH_SHORT).show()
                refreshLists()
            })
            if (unmark) add(R.string.map_delete to {
                MapPlaces.deletePlace(this@GpxActivity, place)
                Toast.makeText(this@GpxActivity, getString(R.string.gpx_deleted), Toast.LENGTH_SHORT).show()
                refreshSettingsUi()
                refreshLists()
            })
        }
        row.addView(ImageButton(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            setBackgroundResource(themeRes(android.R.attr.selectableItemBackgroundBorderless))
            setImageResource(R.drawable.ic_more_vert)
            setColorFilter(ContextCompat.getColor(this@GpxActivity, R.color.text_secondary))
            contentDescription = getString(R.string.map_more)
            setOnClickListener { anchor ->
                val actions = actions()
                PopupMenu(this@GpxActivity, anchor).apply {
                    actions.forEachIndexed { i, (label, _) -> menu.add(0, i, i, label) }
                    setOnMenuItemClickListener { item -> actions[item.itemId].second(); true }
                }.show()
            }
        })
        return row
    }

    /** Grey one-liner shown in an empty list (inset like the rows). */
    private fun emptyLabel(textRes: Int): TextView = emptyLabel(getString(textRes))

    private fun emptyLabel(message: CharSequence): TextView = TextView(this).apply {
        text = message
        setTextColor(ContextCompat.getColor(this@GpxActivity, R.color.text_secondary))
        textSize = 14f
        setPadding(dp(18), dp(14), dp(18), dp(14))
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun themeRes(attr: Int): Int =
        TypedValue().also { theme.resolveAttribute(attr, it, true) }.resourceId

    private fun lastKnown(): Pair<Double, Double>? =
        lastKnownLocation()?.let { it.latitude to it.longitude }

    private fun lastKnownLocation(): Location? = PhoneLocation.lastKnown(this)

    private fun ensureLocationPermission() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), REQ_LOCATION)
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) return c.getString(idx)
            }
        }
        return uri.lastPathSegment
    }

    companion object {
        const val EXTRA_SEARCH = "search_query"
        private const val EXTRA_SHARED = "shared_text"
        private const val EXTRA_FUEL = "fuel_stations"
        private const val EXTRA_TYPE_NOW = "type_now"
        private const val EXTRA_SAVED = "saved_places"
        private const val EXTRA_GO_HOME = "go_home"
        private const val EXTRA_PLACE = "place"
        private const val STATE_PAGE = "page"
        private const val STATE_SHEET = "sheet"
        private const val STATE_RESULTS = "results"
        private const val STATE_RESULTS_HEADING = "results_heading"
        private const val STATE_PLACE = "place"
        private const val STATE_FROM_RESULTS = "from_results"
        private const val STATE_ROUTE = "route"
        private const val STATE_ROUTE_ORIGIN = "route_origin"
        private const val REQ_LOCATION = 41
        /** Stops in the route card; more turns it into a list nobody reads on a bike. */
        private const val MAX_STOPS = 8
        /** Height of a line in the route card. */
        private const val ROUTE_ROW_DP = 48
        /** [routeRows] entry for the "Add a stop" line, and the route card's two kinds of line. */
        private const val ADD_ROW = -1
        private const val VIEW_POINT = 0
        private const val VIEW_ADD = 1
        private const val RECENT_FIX_MS = 5 * 60_000L

        private val OFFLINE_SEGMENT_IDS = setOf(
            R.id.gpx_offline_detail_std,
            R.id.gpx_offline_detail_high,
            R.id.gpx_offline_radius_10,
            R.id.gpx_offline_radius_25,
            R.id.gpx_offline_radius_50,
        )

        fun start(ctx: Context) {
            ctx.startActivity(Intent(ctx, GpxActivity::class.java))
        }

        /** Home tile: the route home, ready to start (or choose home first). */
        fun startGoHome(ctx: Context) {
            ctx.startActivity(Intent(ctx, GpxActivity::class.java).putExtra(EXTRA_GO_HOME, true))
        }

        /** The map with the keyboard open on its search bar. */
        fun startTyping(ctx: Context) {
            ctx.startActivity(Intent(ctx, GpxActivity::class.java).putExtra(EXTRA_TYPE_NOW, true))
        }

        /** The map on what another app shared; in our own task, not the other app's. */
        /** Open the map on the fuel stations around. */
        fun fuelIntent(ctx: Context): Intent = Intent(ctx, GpxActivity::class.java).putExtra(EXTRA_FUEL, true)

        fun startShared(ctx: Context, text: String) {
            ctx.startActivity(
                Intent(ctx, GpxActivity::class.java).putExtra(EXTRA_SHARED, text)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }

        /** Saved places and recent ones. */
        fun startSaved(ctx: Context) {
            ctx.startActivity(Intent(ctx, GpxActivity::class.java).putExtra(EXTRA_SAVED, true))
        }

        /** The map on the route to [place] (picked in the Rides tab, or the parked bike). */
        fun startPlace(ctx: Context, place: MapPlace) {
            ctx.startActivity(Intent(ctx, GpxActivity::class.java).putExtra(EXTRA_PLACE, placeBundle(place)))
        }

        fun startSearch(ctx: Context, query: String) {
            ctx.startActivity(
                Intent(ctx, GpxActivity::class.java).putExtra(EXTRA_SEARCH, query),
            )
        }
    }
}

/** A place as saved state or an extra (the map's results, route, card). */
private fun placeBundle(p: MapPlace) = Bundle().apply {
    putString("name", p.name)
    putDouble("lat", p.lat)
    putDouble("lon", p.lon)
    putString("category", p.category)
    putString("subtitle", p.subtitle)
}

private fun bundlePlace(b: Bundle): MapPlace? {
    val name = b.getString("name") ?: return null
    return MapPlace(
        name, b.getDouble("lat"), b.getDouble("lon"),
        b.getString("category").orEmpty(), b.getString("subtitle").orEmpty(),
    )
}
