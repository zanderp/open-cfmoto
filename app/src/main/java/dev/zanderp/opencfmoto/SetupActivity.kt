// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import java.io.File

/**
 * Settings, laid out like the official app: a hub of categories, each opening a sub-page of the same
 * layout. The first-run checklist moved to [OnboardingActivity]; the hub's "Guided setup" row reopens
 * it and shows what is still missing. Each selector reflects the saved choice (highlighted segment,
 * or a switch for yes/no settings), re-evaluated in [onResume].
 */
class SetupActivity : AppCompatActivity() {

    private lateinit var qualityDesc: TextView
    private lateinit var fitDesc: TextView
    private lateinit var mirrorOrientDesc: TextView
    private lateinit var powerDesc: TextView
    private lateinit var resDesc: TextView
    private lateinit var dpiDesc: TextView
    private lateinit var themeDesc: TextView
    private lateinit var dblTapDesc: TextView
    private lateinit var holdsDesc: TextView
    private lateinit var holdDesc: TextView
    private lateinit var nonTouchDesc: TextView
    private lateinit var forceTouchDesc: TextView
    private lateinit var profileDesc: TextView
    private lateinit var btStatus: TextView
    private lateinit var resumeBtn: MaterialButton

    /** A yes/no setting's switch and how to read its saved value. */
    private class SwitchBinding(val switch: MaterialSwitch, val read: () -> Boolean)
    private val switches = mutableListOf<SwitchBinding>()
    /** True while [refreshOptions] syncs the switches, so their listeners don't write back. */
    private var syncingSwitches = false

    /** Row → (page, title) for every page reachable from the main page or the expert list. */
    private val sections = mapOf(
        R.id.hub_supported to (R.id.section_supported to R.string.setup_supported_bikes),
        R.id.hub_expert to (R.id.settings_expert to R.string.settings_expert),
        R.id.hub_display to (R.id.section_display to R.string.settings_cat_display),
        R.id.hub_map to (R.id.section_map to R.string.settings_cat_map),
        R.id.hub_bike to (R.id.section_bike to R.string.settings_cat_bike),
        R.id.hub_connection to (R.id.section_connection to R.string.settings_cat_connection),
        R.id.hub_battery to (R.id.section_battery to R.string.settings_cat_battery),
        R.id.hub_privacy to (R.id.section_privacy to R.string.settings_cat_logs),
        R.id.hub_advanced to (R.id.section_advanced to R.string.settings_cat_clock),
    )
    /** Rows listed under "Expert settings": going back from them returns to that list. */
    private val expertRows = setOf(
        R.id.hub_display, R.id.hub_map, R.id.hub_bike, R.id.hub_connection,
        R.id.hub_battery, R.id.hub_privacy, R.id.hub_advanced,
    )
    /** Row of the open page, or null on the main page. */
    private var openSection: Int? = null
    private lateinit var sectionBack: OnBackPressedCallback

    /** One level up: an expert category goes back to the expert list, the rest to the main page. */
    private fun parentOf(rowId: Int?): Int? =
        if (rowId != null && rowId in expertRows) R.id.hub_expert else null

    /** How deep [rowId]'s page sits under the main page (0), so a step up slides back. */
    private fun depth(rowId: Int?): Int = if (rowId == null) 0 else 1 + depth(parentOf(rowId))

    private val importSettingsLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        importSettingsFromUri(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableLightEdgeToEdge()
        setContentView(R.layout.activity_setup)

        // Draw content clear of the status/navigation bars (edge-to-edge is enforced on newer Android).
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.setup_root)) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(v.paddingLeft, b.top, v.paddingRight, b.bottom)
            insets
        }

        qualityDesc = findViewById(R.id.quality_desc)
        fitDesc = findViewById(R.id.fit_desc)
        mirrorOrientDesc = findViewById(R.id.mirror_orient_desc)
        powerDesc = findViewById(R.id.power_desc)
        resDesc = findViewById(R.id.res_desc)
        dpiDesc = findViewById(R.id.dpi_desc)
        themeDesc = findViewById(R.id.theme_desc)
        dblTapDesc = findViewById(R.id.dbltap_desc)
        holdsDesc = findViewById(R.id.holds_desc)
        holdDesc = findViewById(R.id.hold_desc)
        nonTouchDesc = findViewById(R.id.nontouch_desc)
        forceTouchDesc = findViewById(R.id.forcetouch_desc)
        profileDesc = findViewById(R.id.profile_desc)
        btStatus = findViewById(R.id.bt_status)
        resumeBtn = findViewById(R.id.resume_perm_btn)

        // Hub ⇄ sub-pages: toolbar arrow and system back return to the hub before leaving.
        for ((rowId, _) in sections) findViewById<View>(rowId).setOnClickListener { showSection(rowId) }
        findViewById<View>(R.id.hub_guided).setOnClickListener { OnboardingActivity.start(this) }
        findViewById<View>(R.id.settings_back).setOnClickListener {
            it.navHaptic()
            if (openSection != null) showSection(parentOf(openSection)) else finish()
        }
        sectionBack = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() = showSection(parentOf(openSection))
        }
        onBackPressedDispatcher.addCallback(this, sectionBack)
        findViewById<View>(R.id.row_settings_button_mapping).setOnClickListener {
            startActivity(Intent(this, ButtonMappingActivity::class.java))
        }

        bindSwitch(R.id.autoconnect_row, R.id.autoconnect_switch, { AppSettings.autoConnect(this) }, ::setAutoConnect)
        bindSwitch(R.id.recovery_row, R.id.recovery_switch, { AppSettings.autoRecovery(this) }, ::setAutoRecovery)
        bindSwitch(R.id.keepwifi_row, R.id.keepwifi_switch, { AppSettings.keepWifiAfterDisconnect(this) }, ::setKeepWifi)
        bindSwitch(R.id.holds_row, R.id.holds_switch, { ButtonTimingPrefs.holdsEnabled(this) }, ::setHoldsEnabled)
        bindSwitch(R.id.logtrips_row, R.id.logtrips_switch, { AppSettings.logTrips(this) }, ::setLogTrips)
        bindSwitch(R.id.autopark_row, R.id.autopark_switch, { AppSettings.autoPark(this) }) { on ->
            AppSettings.setAutoPark(this, on)
            refreshOptions()
        }
        bindSwitch(R.id.telemetry_row, R.id.telemetry_switch, { AppSettings.anonymousTelemetry(this) }, ::setTelemetry)
        // Builds without a telemetry endpoint never upload, so the switch would do nothing.
        if (BuildConfig.TELEMETRY_URL.isBlank()) {
            findViewById<View>(R.id.privacy_label).visibility = View.GONE
            findViewById<View>(R.id.privacy_card).visibility = View.GONE
        }
        bindSwitch(R.id.secrets_row, R.id.secrets_switch, { AppSettings.includeSecretsInLogs(this) }, ::setSecrets)
        bindSwitch(R.id.nontouch_row, R.id.nontouch_switch, { AppSettings.forceNonTouch(this) }, ::setForceNonTouch)
        bindSwitch(R.id.forcetouch_row, R.id.forcetouch_switch, { AppSettings.forceTouch(this) }, ::setForceTouch)
        bindSwitch(R.id.btclock_row, R.id.btclock_switch, { AppSettings.bluetoothClockSync(this) }, ::setBtClock)
        wireNavigation()

        findViewById<MaterialButton>(R.id.quality_smooth).setOnClickListener { setQuality(VideoQuality.SMOOTH) }
        findViewById<MaterialButton>(R.id.quality_balanced).setOnClickListener { setQuality(VideoQuality.BALANCED) }
        findViewById<MaterialButton>(R.id.quality_sharp).setOnClickListener { setQuality(VideoQuality.SHARP) }
        findViewById<MaterialButton>(R.id.fit_fill).setOnClickListener { setFit(ScreenFit.FILL) }
        findViewById<MaterialButton>(R.id.fit_fit).setOnClickListener { setFit(ScreenFit.FIT) }
        findViewById<MaterialButton>(R.id.fit_stretch).setOnClickListener { setFit(ScreenFit.STRETCH) }
        findViewById<MaterialButton>(R.id.mirror_orient_dash).setOnClickListener {
            setMirrorOrientation(MirrorOrientation.MATCH_DASH)
        }
        findViewById<MaterialButton>(R.id.mirror_orient_follow).setOnClickListener {
            setMirrorOrientation(MirrorOrientation.FOLLOW)
        }
        findViewById<MaterialButton>(R.id.mirror_orient_land).setOnClickListener {
            setMirrorOrientation(MirrorOrientation.LANDSCAPE)
        }
        findViewById<MaterialButton>(R.id.mirror_orient_port).setOnClickListener {
            setMirrorOrientation(MirrorOrientation.PORTRAIT)
        }
        findViewById<MaterialButton>(R.id.power_auto).setOnClickListener { setPower(PowerMode.AUTO) }
        findViewById<MaterialButton>(R.id.power_smooth).setOnClickListener { setPower(PowerMode.SMOOTH) }
        findViewById<MaterialButton>(R.id.power_balanced).setOnClickListener { setPower(PowerMode.BALANCED) }
        findViewById<MaterialButton>(R.id.power_saver).setOnClickListener { setPower(PowerMode.SAVER) }
        findViewById<MaterialButton>(R.id.res_auto).setOnClickListener { setResolution(ResolutionMode.AUTO) }
        findViewById<MaterialButton>(R.id.res_land_sd).setOnClickListener { setResolution(ResolutionMode.LANDSCAPE_SD) }
        findViewById<MaterialButton>(R.id.res_land_hd).setOnClickListener { setResolution(ResolutionMode.LANDSCAPE_HD) }
        findViewById<MaterialButton>(R.id.res_port_sd).setOnClickListener { setResolution(ResolutionMode.PORTRAIT_SD) }
        findViewById<MaterialButton>(R.id.res_port_hd).setOnClickListener { setResolution(ResolutionMode.PORTRAIT_HD) }
        findViewById<MaterialButton>(R.id.dpi_auto).setOnClickListener { setAaDpi(null) }
        findViewById<MaterialButton>(R.id.dpi_160).setOnClickListener { setAaDpi(160) }
        findViewById<MaterialButton>(R.id.dpi_180).setOnClickListener { setAaDpi(180) }
        findViewById<MaterialButton>(R.id.dpi_240).setOnClickListener { setAaDpi(240) }
        findViewById<MaterialButton>(R.id.dpi_320).setOnClickListener { setAaDpi(320) }
        findViewById<MaterialButton>(R.id.btn_bt_trigger).setOnClickListener { pickBtTrigger() }
        findViewById<MaterialButton>(R.id.theme_auto).setOnClickListener { setMapTheme(MapTheme.AUTO) }
        findViewById<MaterialButton>(R.id.theme_day).setOnClickListener { setMapTheme(MapTheme.DAY) }
        findViewById<MaterialButton>(R.id.theme_night).setOnClickListener { setMapTheme(MapTheme.NIGHT) }
        findViewById<MaterialButton>(R.id.dbltap_fast).setOnClickListener { setDoubleTap(DoubleTapDelay.FAST) }
        findViewById<MaterialButton>(R.id.dbltap_normal).setOnClickListener { setDoubleTap(DoubleTapDelay.NORMAL) }
        findViewById<MaterialButton>(R.id.dbltap_slow).setOnClickListener { setDoubleTap(DoubleTapDelay.SLOW) }
        findViewById<MaterialButton>(R.id.dbltap_very_slow).setOnClickListener {
            setDoubleTap(DoubleTapDelay.VERY_SLOW)
        }
        findViewById<MaterialButton>(R.id.hold_short).setOnClickListener { setLongPress(LongPressDelay.SHORT) }
        findViewById<MaterialButton>(R.id.hold_normal).setOnClickListener { setLongPress(LongPressDelay.NORMAL) }
        findViewById<MaterialButton>(R.id.hold_long).setOnClickListener { setLongPress(LongPressDelay.LONG) }
        findViewById<MaterialButton>(R.id.clocklab_preset_latest).setOnClickListener {
            setClockLabPreset(ClockLabPreset.LATEST)
        }
        findViewById<MaterialButton>(R.id.clocklab_preset_2012).setOnClickListener {
            setClockLabPreset(ClockLabPreset.V2012)
        }
        findViewById<MaterialButton>(R.id.clocklab_preset_zontes).setOnClickListener {
            setClockLabPreset(ClockLabPreset.ZONTES)
        }
        findViewById<MaterialButton>(R.id.clocklab_preset_phone).setOnClickListener {
            setClockLabPreset(ClockLabPreset.PHONE_SYNC)
        }
        findViewById<MaterialButton>(R.id.clocklab_preset_bt).setOnClickListener {
            setClockLabPreset(ClockLabPreset.BT_LISTEN)
        }
        findViewById<MaterialButton>(R.id.clocklab_query_empty).setOnClickListener {
            setClockLabQuery(ClockQueryMode.EMPTY)
        }
        findViewById<MaterialButton>(R.id.clocklab_query_carbit).setOnClickListener {
            setClockLabQuery(ClockQueryMode.CARBIT)
        }
        findViewById<MaterialButton>(R.id.clocklab_query_zontes).setOnClickListener {
            setClockLabQuery(ClockQueryMode.ZONTES)
        }
        findViewById<MaterialButton>(R.id.clocklab_query_none).setOnClickListener {
            setClockLabQuery(ClockQueryMode.NO_ACK)
        }
        findViewById<MaterialButton>(R.id.clocklab_sync_echo).setOnClickListener {
            setClockLabTimeSync(ClockTimeSyncMode.ECHO)
        }
        findViewById<MaterialButton>(R.id.clocklab_sync_phone).setOnClickListener {
            setClockLabTimeSync(ClockTimeSyncMode.PHONE)
        }
        findViewById<MaterialButton>(R.id.profile_auto).setOnClickListener { setProfileOverride(ProfileOverride.AUTO) }
        findViewById<MaterialButton>(R.id.profile_legacy).setOnClickListener { setProfileOverride(ProfileOverride.LEGACY) }
        findViewById<MaterialButton>(R.id.profile_nk800).setOnClickListener { setProfileOverride(ProfileOverride.NK800) }
        findViewById<MaterialButton>(R.id.profile_800mt).setOnClickListener { setProfileOverride(ProfileOverride.CFDL26_LAND) }
        findViewById<MaterialButton>(R.id.profile_1000mtx).setOnClickListener { setProfileOverride(ProfileOverride.CFDL26_PORT) }
        findViewById<MaterialButton>(R.id.profile_nk_adv).setOnClickListener { setProfileOverride(ProfileOverride.NK_ADV) }
        findViewById<MaterialButton>(R.id.profile_clc450).setOnClickListener { setProfileOverride(ProfileOverride.CLC450) }
        findViewById<MaterialButton>(R.id.btn_screen_margins).setOnClickListener { ScreenMarginsActivity.start(this) }
        findViewById<MaterialButton>(R.id.btn_custom_resolution).setOnClickListener { CustomResolutionActivity.start(this) }
        findViewById<MaterialButton>(R.id.transport_auto).setOnClickListener { setTransport(WifiTransport.AUTO) }
        findViewById<MaterialButton>(R.id.transport_ap).setOnClickListener { setTransport(WifiTransport.AP) }
        findViewById<MaterialButton>(R.id.transport_p2p).setOnClickListener { setTransport(WifiTransport.P2P) }
        findViewById<MaterialButton>(R.id.settings_share).setOnClickListener { shareSettingsJson() }
        findViewById<MaterialButton>(R.id.settings_import).setOnClickListener {
            importSettingsLauncher.launch(arrayOf("application/json", "text/*", "*/*"))
        }
        findViewById<MaterialButton>(R.id.bt_settings_btn).setOnClickListener { BluetoothHelper.openBluetoothSettings(this) }
        resumeBtn.setOnClickListener { requestOverlayPermission() }

        val saved = savedInstanceState?.getString(STATE_SECTION)
        showSection(sections.keys.firstOrNull { resources.getResourceEntryName(it) == saved })
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        openSection?.let { outState.putString(STATE_SECTION, resources.getResourceEntryName(it)) }
    }

    /** Show the sub-page behind hub row [rowId], or the hub itself when null. */
    private fun showSection(rowId: Int?) {
        val target = rowId?.let { sections[it] }
        val section = if (target != null) rowId else null
        val fromId = openSection?.let { sections[it]?.first } ?: R.id.settings_hub
        val toId = target?.first ?: R.id.settings_hub
        val forward = depth(section) >= depth(openSection)
        openSection = section
        for (id in sections.values.map { it.first } + R.id.settings_hub) {
            if (id != fromId && id != toId) findViewById<View>(id).visibility = View.GONE
        }
        PageSlide.swap(findViewById(fromId), findViewById(toId), forward)
        findViewById<TextView>(R.id.settings_title).setText(target?.second ?: R.string.settings_title)
        sectionBack.isEnabled = target != null
    }

    /** Yes/no setting as a switch row: the row toggles it, [write] persists the new value. */
    private fun bindSwitch(rowId: Int, switchId: Int, read: () -> Boolean, write: (Boolean) -> Unit) {
        val switch = findViewById<MaterialSwitch>(switchId)
        findViewById<View>(rowId).setOnClickListener { switch.toggle() }
        switch.setOnCheckedChangeListener { _, checked ->
            if (!syncingSwitches && checked != read()) write(checked)
        }
        switches += SwitchBinding(switch, read)
    }

    /**
     * Navigation (main page) and "Map and guidance" (expert): the same map preferences the map and
     * the bike read when a ride starts, so nothing on the map itself needs a setting.
     */
    private fun wireNavigation() {
        findViewById<View>(R.id.nav_home_row).setOnClickListener { HomeAddressActivity.start(this) }
        fun choice(id: Int, write: () -> Unit) = findViewById<MaterialButton>(id).setOnClickListener {
            write()
            refreshOptions()
        }
        choice(R.id.nav_route_fast) { MapPrefs.setRouteMode(this, RouteMode.FAST) }
        choice(R.id.nav_route_fun) { MapPrefs.setRouteMode(this, RouteMode.FUN) }
        choice(R.id.nav_units_metric) { MapPrefs.setUnits(this, MapUnits.METRIC) }
        choice(R.id.nav_units_imperial) { MapPrefs.setUnits(this, MapUnits.IMPERIAL) }
        choice(R.id.mapx_chrome_dark) { MapPrefs.setChrome(this, MapChrome.DARK) }
        choice(R.id.mapx_chrome_black) { MapPrefs.setChrome(this, MapChrome.BLACK) }
        choice(R.id.mapx_chrome_slate) { MapPrefs.setChrome(this, MapChrome.SLATE) }
        choice(R.id.mapx_chrome_forest) { MapPrefs.setChrome(this, MapChrome.FOREST) }
        bindSwitch(R.id.nav_tolls_row, R.id.nav_tolls_switch, { MapPrefs.avoidTolls(this) }) {
            MapPrefs.setAvoidTolls(this, it)
        }
        bindSwitch(R.id.nav_hwy_row, R.id.nav_hwy_switch, { MapPrefs.avoidHighways(this) }) {
            MapPrefs.setAvoidHighways(this, it)
        }
        bindSwitch(R.id.nav_voice_row, R.id.nav_voice_switch, { MapPrefs.voicePrompts(this) }) {
            MapPrefs.setVoicePrompts(this, it)
        }
        bindSwitch(R.id.mapx_next_stop_row, R.id.mapx_next_stop_switch, { MapPrefs.showNextStop(this) }) {
            MapPrefs.setShowNextStop(this, it)
        }
        bindSwitch(R.id.mapx_auto_finish_row, R.id.mapx_auto_finish_switch, { MapPrefs.autoFinishOnArrive(this) }) {
            MapPrefs.setAutoFinishOnArrive(this, it)
        }
        bindSwitch(R.id.mapx_buildings_row, R.id.mapx_buildings_switch, { MapPrefs.buildings3d(this) }) {
            MapPrefs.setBuildings3d(this, it)
        }
        bindSwitch(R.id.mapx_classic_row, R.id.mapx_classic_switch, { MapPrefs.bikeClassicMap(this) }) {
            MapPrefs.setBikeClassicMap(this, it)
        }
        val orsKey = findViewById<EditText>(R.id.mapx_ors_key)
        orsKey.setText(MapPrefs.orsApiKey(this))
        findViewById<MaterialButton>(R.id.mapx_ors_save).setOnClickListener {
            val key = orsKey.text?.toString()?.trim().orEmpty()
            MapPrefs.setOrsApiKey(this, key)
            val msg = if (key.isEmpty()) {
                "ORS key cleared — Avoid still works via free Valhalla routing"
            } else {
                "ORS key saved — stricter avoid highways/tolls enabled"
            }
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .hideSoftInputFromWindow(orsKey.windowToken, 0)
        }
    }

    /** Write the portable settings JSON and open the system share sheet (Discord, Drive, …). */
    private fun shareSettingsJson() {
        try {
            val json = SettingsBackup.exportJson(this)
            val dir = File(cacheDir, "settings").apply { mkdirs() }
            val file = File(dir, SettingsBackup.suggestedFileName(this))
            file.writeText(json, Charsets.UTF_8)
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val profile = ProfilePrefs.get(this).shortLabel
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_SUBJECT, "OpenCfMoto bike tuning — $profile")
                putExtra(
                    Intent.EXTRA_TEXT,
                    "OpenCfMoto bike tuning ($profile) — profile / resolution / margins / buttons " +
                        "(no passwords, no bike name/SSID).\n" +
                        "Import via Settings → Expert settings → Logs & backup → Import…",
                )
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                clipData = android.content.ClipData.newUri(contentResolver, file.name, uri)
            }
            startActivity(Intent.createChooser(send, getString(R.string.setup_share_settings_chooser)))
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.setup_share_failed, e.message), Toast.LENGTH_LONG).show()
        }
    }

    private fun importSettingsFromUri(uri: Uri) {
        try {
            val text = contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
            if (text.isNullOrBlank()) {
                Toast.makeText(this, R.string.setup_import_empty, Toast.LENGTH_SHORT).show()
                return
            }
            val onto = BikeMemory.lastBikeName(this) ?: getString(R.string.setup_import_selected_bike)
            AlertDialog.Builder(this)
                .setTitle(R.string.setup_import_title)
                .setMessage(getString(R.string.setup_import_message, onto))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.setup_import_ok) { _, _ ->
                    val result = SettingsBackup.importJson(this, text)
                    refreshOptions()
                    Toast.makeText(this, result.message, Toast.LENGTH_LONG).show()
                }
                .show()
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.setup_import_failed, e.message), Toast.LENGTH_LONG).show()
        }
    }

    private fun setQuality(q: VideoQuality) {
        VideoPrefs.set(this, q)
        refreshOptions()
        toast(getString(R.string.setup_toast_video_quality, getString(q.labelRes)))
    }

    private fun setFit(f: ScreenFit) {
        VideoPrefs.setFit(this, f)
        refreshOptions()
        toast(getString(R.string.setup_toast_screen_fit, getString(f.labelRes)))
    }

    private fun setMirrorOrientation(m: MirrorOrientation) {
        VideoPrefs.setMirrorOrientation(this, m)
        refreshOptions()
        toast(getString(R.string.setup_toast_mirror_orient, getString(m.labelRes)))
    }

    private fun setPower(m: PowerMode) {
        VideoPrefs.setPower(this, m)
        refreshOptions()
        toast(getString(R.string.setup_toast_power_mode, getString(m.labelRes)))
    }

    private fun setResolution(m: ResolutionMode) {
        VideoPrefs.setResolution(this, m)
        refreshOptions()
        toast(getString(R.string.setup_toast_resolution, getString(m.labelRes)))
    }

    private fun setAaDpi(dpi: Int?) {
        VideoPrefs.setDpiOverride(this, dpi)
        refreshOptions()
        toast(
            if (dpi == null) getString(R.string.setup_aa_dpi_auto)
            else getString(R.string.setup_aa_dpi) + ": $dpi",
        )
    }

    private fun pickBtTrigger() {
        val bonded = BluetoothHelper.bondedDevices(this)
        val labels = mutableListOf(getString(R.string.setup_bt_trigger_none))
        val macs = mutableListOf<String?>(null)
        val names = mutableListOf<String?>(null)
        for ((mac, name) in bonded) {
            labels.add("$name ($mac)")
            macs.add(mac)
            names.add(name)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.setup_bt_trigger_pick)
            .setItems(labels.toTypedArray()) { _, which ->
                AppSettings.setBtTrigger(this, macs[which], names[which])
                refreshOptions()
                val toast = if (macs[which] == null) getString(R.string.setup_bt_trigger_none)
                else getString(R.string.setup_bt_trigger_set, names[which])
                Toast.makeText(this, toast, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Map day/night applies live (no reconnect needed) — push it to any running AA session. */
    private fun setMapTheme(theme: MapTheme) {
        NightPrefs.setTheme(this, theme)
        AaVideoBridge.nightSink?.invoke(NightPrefs.isNightNow(this))
        refreshOptions()
        Toast.makeText(this, getString(R.string.setup_toast_map_theme, getString(theme.labelRes)), Toast.LENGTH_SHORT).show()
    }

    /** Button timing applies live — the next press uses the new window. */
    private fun setDoubleTap(delay: DoubleTapDelay) {
        ButtonTimingPrefs.setDoubleTap(this, delay)
        refreshOptions()
        Toast.makeText(this, getString(R.string.setup_toast_dbl_tap, getString(delay.labelRes)), Toast.LENGTH_SHORT).show()
    }

    private fun setLongPress(delay: LongPressDelay) {
        ButtonTimingPrefs.setLongPress(this, delay)
        refreshOptions()
        Toast.makeText(this, getString(R.string.setup_toast_hold, getString(delay.labelRes)), Toast.LENGTH_SHORT).show()
    }

    // Switches and choices show their state on the row, so plain on/off changes need no toast;
    // only changes that wait for the next connection say so.
    private fun setHoldsEnabled(on: Boolean) {
        ButtonTimingPrefs.setHoldsEnabled(this, on)
        refreshOptions()
    }

    private fun setAutoConnect(on: Boolean) {
        AppSettings.setAutoConnect(this, on)
        refreshOptions()
    }

    private fun setAutoRecovery(on: Boolean) {
        AppSettings.setAutoRecovery(this, on)
        refreshOptions()
    }

    private fun setBtClock(on: Boolean) {
        AppSettings.setBluetoothClockSync(this, on)
        refreshOptions()
    }

    private fun setClockLabPreset(preset: ClockLabPreset) {
        AppSettings.applyClockLabPreset(this, preset)
        refreshOptions()
    }

    private fun setClockLabQuery(mode: ClockQueryMode) {
        AppSettings.setClockLabQuery(this, mode)
        refreshOptions()
    }

    private fun setClockLabTimeSync(mode: ClockTimeSyncMode) {
        AppSettings.setClockLabTimeSync(this, mode)
        refreshOptions()
    }

    private fun setKeepWifi(on: Boolean) {
        AppSettings.setKeepWifiAfterDisconnect(this, on)
        refreshOptions()
    }

    private fun setLogTrips(on: Boolean) {
        AppSettings.setLogTrips(this, on)
        refreshOptions()
    }

    private fun setForceNonTouch(on: Boolean) {
        AppSettings.setForceNonTouch(this, on)
        refreshOptions()
        toast(getString(if (on) R.string.setup_toast_nontouch_on else R.string.setup_toast_nontouch_off))
    }

    private fun setForceTouch(on: Boolean) {
        AppSettings.setForceTouch(this, on)
        refreshOptions()
        toast(getString(if (on) R.string.setup_toast_forcetouch_on else R.string.setup_toast_forcetouch_off))
    }

    private fun setProfileOverride(ov: ProfileOverride) {
        ProfilePrefs.set(this, ov)
        refreshOptions()
        toast(getString(R.string.setup_toast_profile, ov.shortLabel))
    }

    private fun setTransport(t: WifiTransport) {
        AppSettings.setTransport(this, t)
        refreshOptions()
        toast(getString(R.string.setup_toast_transport, getString(t.labelRes)))
    }

    private fun setSecrets(on: Boolean) {
        AppSettings.setIncludeSecretsInLogs(this, on)
        refreshOptions()
        Toast.makeText(
            this,
            if (on) R.string.setup_secrets_on else R.string.setup_secrets_off,
            Toast.LENGTH_SHORT,
        ).show()
    }

    private fun setTelemetry(on: Boolean) {
        AppSettings.setAnonymousTelemetry(this, on)
        refreshOptions()
        if (on) AnonymousTelemetry.onAppStart(this)
        Toast.makeText(
            this,
            if (on) getString(R.string.setup_anonymous_telemetry_on)
            else getString(R.string.setup_anonymous_telemetry_off),
            Toast.LENGTH_SHORT,
        ).show()
    }

    private fun toast(msg: String) =
        Toast.makeText(this, getString(R.string.setup_toast_next_connect, msg), Toast.LENGTH_SHORT).show()

    /** Update every selector's description + highlight the active segment. */
    private fun refreshOptions() {
        val quality = VideoPrefs.get(this)
        val fit = VideoPrefs.fit(this)
        val mirrorOrient = VideoPrefs.mirrorOrientation(this)
        val power = VideoPrefs.power(this)
        val res = VideoPrefs.resolution(this)
        val theme = NightPrefs.theme(this)
        val dbl = ButtonTimingPrefs.doubleTap(this)
        val holdsOn = ButtonTimingPrefs.holdsEnabled(this)
        val hold = ButtonTimingPrefs.longPress(this)
        qualityDesc.text = getString(quality.labelRes)
        fitDesc.text = getString(fit.labelRes)
        mirrorOrientDesc.text = getString(R.string.setup_mirror_orientation_desc) +
            "\n" + getString(mirrorOrient.labelRes)
        powerDesc.text = getString(power.labelRes)
        resDesc.text = getString(res.labelRes)
        val dpi = VideoPrefs.dpiOverride(this)
        dpiDesc.text = if (dpi == null) getString(R.string.setup_aa_dpi_desc)
        else getString(R.string.setup_aa_dpi) + ": $dpi"
        val trigName = AppSettings.btTriggerName(this)
        findViewById<MaterialButton>(R.id.btn_bt_trigger).text =
            if (trigName != null) getString(R.string.setup_bt_trigger_set, trigName)
            else getString(R.string.setup_bt_trigger_none)
        themeDesc.text = getString(theme.labelRes)
        dblTapDesc.text = getString(dbl.labelRes)
        holdsDesc.text = if (holdsOn) {
            getString(R.string.setup_on_press_and_hold_can_fire_hold_gestures)
        } else {
            getString(R.string.setup_holds_off_desc)
        }
        holdDesc.text = if (holdsOn) getString(hold.labelRes) else getString(R.string.pref_hold_ignored)
        nonTouchDesc.text = if (AppSettings.forceNonTouch(this))
            getString(R.string.setup_nontouch_on_desc)
        else
            getString(R.string.setup_off_use_the_bike_profile_touch_dashes_stay_touch)
        forceTouchDesc.text = if (AppSettings.forceTouch(this))
            getString(R.string.setup_forcetouch_on_desc)
        else
            getString(R.string.setup_off_use_the_bike_profile_1000_mt_x_stays_focus_k)
        val pov = ProfilePrefs.get(this)
        profileDesc.text = "${pov.shortLabel} — ${getString(pov.detailRes)}"

        highlight(quality,
            R.id.quality_smooth to VideoQuality.SMOOTH,
            R.id.quality_balanced to VideoQuality.BALANCED,
            R.id.quality_sharp to VideoQuality.SHARP)
        highlight(fit,
            R.id.fit_fill to ScreenFit.FILL,
            R.id.fit_fit to ScreenFit.FIT,
            R.id.fit_stretch to ScreenFit.STRETCH)
        highlight(mirrorOrient,
            R.id.mirror_orient_dash to MirrorOrientation.MATCH_DASH,
            R.id.mirror_orient_follow to MirrorOrientation.FOLLOW,
            R.id.mirror_orient_land to MirrorOrientation.LANDSCAPE,
            R.id.mirror_orient_port to MirrorOrientation.PORTRAIT)
        highlight(power,
            R.id.power_auto to PowerMode.AUTO,
            R.id.power_smooth to PowerMode.SMOOTH,
            R.id.power_balanced to PowerMode.BALANCED,
            R.id.power_saver to PowerMode.SAVER)
        highlight(res,
            R.id.res_auto to ResolutionMode.AUTO,
            R.id.res_land_sd to ResolutionMode.LANDSCAPE_SD,
            R.id.res_land_hd to ResolutionMode.LANDSCAPE_HD,
            R.id.res_port_sd to ResolutionMode.PORTRAIT_SD,
            R.id.res_port_hd to ResolutionMode.PORTRAIT_HD)
        highlight<Int?>(
            dpi,
            R.id.dpi_auto to null,
            R.id.dpi_160 to 160,
            R.id.dpi_180 to 180,
            R.id.dpi_240 to 240,
            R.id.dpi_320 to 320,
        )
        highlight(theme,
            R.id.theme_auto to MapTheme.AUTO,
            R.id.theme_day to MapTheme.DAY,
            R.id.theme_night to MapTheme.NIGHT)
        val home = MapPlaces.home(this)
        findViewById<TextView>(R.id.nav_home_desc).text = when {
            home == null -> getString(R.string.settings_home_none)
            else -> MapPlaces.homeAddress(home) ?: getString(R.string.home_no_address)
        }
        val routeMode = MapPrefs.routeMode(this)
        highlight(routeMode,
            R.id.nav_route_fast to RouteMode.FAST,
            R.id.nav_route_fun to RouteMode.FUN)
        findViewById<TextView>(R.id.nav_route_desc).setText(
            if (routeMode == RouteMode.FUN) R.string.map_route_fun_desc else R.string.map_route_fast_desc,
        )
        highlight(MapPrefs.units(this),
            R.id.nav_units_metric to MapUnits.METRIC,
            R.id.nav_units_imperial to MapUnits.IMPERIAL)
        highlight(MapPrefs.chrome(this),
            R.id.mapx_chrome_dark to MapChrome.DARK,
            R.id.mapx_chrome_black to MapChrome.BLACK,
            R.id.mapx_chrome_slate to MapChrome.SLATE,
            R.id.mapx_chrome_forest to MapChrome.FOREST)
        highlight(dbl,
            R.id.dbltap_fast to DoubleTapDelay.FAST,
            R.id.dbltap_normal to DoubleTapDelay.NORMAL,
            R.id.dbltap_slow to DoubleTapDelay.SLOW,
            R.id.dbltap_very_slow to DoubleTapDelay.VERY_SLOW)
        highlight(hold,
            R.id.hold_short to LongPressDelay.SHORT,
            R.id.hold_normal to LongPressDelay.NORMAL,
            R.id.hold_long to LongPressDelay.LONG)

        highlight(AppSettings.clockLabQuery(this),
            R.id.clocklab_query_empty to ClockQueryMode.EMPTY,
            R.id.clocklab_query_carbit to ClockQueryMode.CARBIT,
            R.id.clocklab_query_zontes to ClockQueryMode.ZONTES,
            R.id.clocklab_query_none to ClockQueryMode.NO_ACK)
        highlight(AppSettings.clockLabTimeSync(this),
            R.id.clocklab_sync_echo to ClockTimeSyncMode.ECHO,
            R.id.clocklab_sync_phone to ClockTimeSyncMode.PHONE)
        highlight(ClockLab.matchingPreset(),
            R.id.clocklab_preset_latest to ClockLabPreset.LATEST,
            R.id.clocklab_preset_2012 to ClockLabPreset.V2012,
            R.id.clocklab_preset_zontes to ClockLabPreset.ZONTES,
            R.id.clocklab_preset_phone to ClockLabPreset.PHONE_SYNC,
            R.id.clocklab_preset_bt to ClockLabPreset.BT_LISTEN)
        highlight(ProfilePrefs.get(this),
            R.id.profile_auto to ProfileOverride.AUTO,
            R.id.profile_legacy to ProfileOverride.LEGACY,
            R.id.profile_nk800 to ProfileOverride.NK800,
            R.id.profile_800mt to ProfileOverride.CFDL26_LAND,
            R.id.profile_1000mtx to ProfileOverride.CFDL26_PORT,
            R.id.profile_nk_adv to ProfileOverride.NK_ADV,
            R.id.profile_clc450 to ProfileOverride.CLC450)
        val transport = AppSettings.transport(this)
        findViewById<android.widget.TextView>(R.id.transport_desc).setText(transport.labelRes)
        highlight(transport,
            R.id.transport_auto to WifiTransport.AUTO,
            R.id.transport_ap to WifiTransport.AP,
            R.id.transport_p2p to WifiTransport.P2P)
        val secrets = AppSettings.includeSecretsInLogs(this)
        findViewById<android.widget.TextView>(R.id.secrets_desc).text =
            if (secrets) getString(R.string.setup_secrets_on_desc)
            else getString(R.string.setup_off_passwords_and_serials_are_redacted_recommend)
        findViewById<android.widget.TextView>(R.id.telemetry_id).text =
            getString(R.string.setup_anonymous_id, AnonymousTelemetry.anonUuidForDisplay(this))

        syncingSwitches = true
        for (binding in switches) binding.switch.isChecked = binding.read()
        syncingSwitches = false
    }

    /** Refresh the Bluetooth pairing status line shown in the helper card. */
    private fun refreshBluetooth() {
        btStatus.text = BluetoothHelper.status(this).describe(this)
    }

    /**
     * Paint the segment matching [selected] in ink; the rest stay pale. TalkBack also hears which
     * one is selected, so the choice doesn't rely on colour alone.
     */
    private fun <T> highlight(selected: T, vararg pairs: Pair<Int, T>) {
        val onColor = ContextCompat.getColor(this, R.color.ink)
        val onText = ContextCompat.getColor(this, R.color.on_ink)
        val offColor = ContextCompat.getColor(this, R.color.surface_high)
        val offText = ContextCompat.getColor(this, R.color.text_primary)
        val selectedLabel = getString(R.string.settings_selected)
        for ((id, value) in pairs) {
            val btn = findViewById<MaterialButton>(id)
            val on = value == selected
            btn.backgroundTintList = ColorStateList.valueOf(if (on) onColor else offColor)
            btn.setTextColor(if (on) onText else offText)
            btn.isSelected = on
            ViewCompat.setStateDescription(btn, if (on) selectedLabel else null)
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
        refreshOptions()
        refreshBluetooth()
    }

    private fun refresh() {
        // Guided-setup row: Android Auto installed + the permissions the app can't work without.
        val todo = (if (SetupHelper.isAndroidAutoInstalled(this)) 0 else 1) +
            SetupHelper.missingPermissions(this).size
        findViewById<TextView>(R.id.hub_guided_summary).text =
            if (todo == 0) getString(R.string.settings_guided_ready)
            else resources.getQuantityString(R.plurals.settings_guided_todo, todo, todo)
        findViewById<android.widget.ImageView>(R.id.hub_guided_icon)
            .setImageResource(if (todo == 0) R.drawable.ic_check else R.drawable.ic_settings)

        val resumeOk = SetupHelper.canAutoResume(this)
        resumeBtn.text = if (resumeOk) getString(R.string.setup_seamless_resume_enabled)
            else getString(R.string.setup_enable_seamless_resume)
        resumeBtn.isEnabled = !resumeOk
    }

    private fun requestOverlayPermission() = SetupHelper.requestOverlayPermission(this)

    companion object {
        private const val STATE_SECTION = "section"
        private const val PREFS = "opencfmoto_bike"
        private const val KEY_SEEN = "setup_seen"

        fun hasSeen(ctx: android.content.Context): Boolean =
            ctx.getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_SEEN, false)

        fun markSeen(ctx: android.content.Context) {
            ctx.getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_SEEN, true).apply()
        }

        fun start(ctx: android.content.Context) {
            ctx.startActivity(Intent(ctx, SetupActivity::class.java))
        }
    }
}
