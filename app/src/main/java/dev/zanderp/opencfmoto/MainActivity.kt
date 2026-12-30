// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.method.LinkMovementMethod
import android.text.method.ScrollingMovementMethod
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.button.MaterialButton
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (RemotePad.consume(this, event)) return true
        return super.dispatchKeyEvent(event)
    }

    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var logPanel: View
    private lateinit var tipsPanel: View
    private lateinit var statusView: TextView
    private lateinit var statusIcon: android.widget.ImageView
    private lateinit var statusProgress: View
    private lateinit var bikeView: TextView
    private lateinit var connectBtn: Button
    private lateinit var toggleLogBtn: Button
    private lateinit var bottomNav: BottomNavigationView
    /** Tab whose page is showing (0 before the first one), so a switch slides toward its side. */
    private var shownTab = 0
    private lateinit var backdrop: android.graphics.drawable.Drawable
    private lateinit var homeCards: HomeCards
    private var heroPhotoKey: String? = null
    private var heroPhoto: Bitmap? = null
    private lateinit var prober: EasyConnProber
    private var bleWakeUp: BleWakeUp? = null
    private val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    /** Suggestions under the Rides tab's search bar. */
    private lateinit var ridesSuggester: PlaceSuggester
    /** True when the pending QR scan should kick off the Android Auto flow (vs the mirror path). */
    private var pendingAaStart = false
    /** Guards the "close the official CFMoto app" prompt so it shows once per error, not every redraw. */
    private var rivalPromptShown = false
    /** Guards the VPN kill-switch prompt so it shows once per error, not every redraw. */
    private var vpnPromptShown = false

    private val scanLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val raw = result.data?.getStringExtra(QrScanActivity.RESULT_QR)
        if (result.resultCode != RESULT_OK || raw == null) {
            log("QR scan cancelled")
            return@registerForActivityResult
        }
        log("QR raw: $raw")
        val qr = QrData.parse(raw)
        if (qr == null) {
            val mismatch = QrData.parseFailure(raw)
            log("QR parse FAILED — missing ssid/pwd?" + (mismatch?.let { " (${it.english})" } ?: ""))
            Toast.makeText(
                this,
                mismatch?.res ?: R.string.main_invalid_qr,
                Toast.LENGTH_LONG,
            ).show()
            return@registerForActivityResult
        }
        log(
            "QR parsed: ssid=${qr.ssid} mac=${qr.mac} action=${qr.action} " +
                "(ap=${qr.supportsAp}, p2p=${qr.supportsP2p}, hotspot=${qr.supportsPhoneHotspot}) " +
                "modelId=${qr.modelId} sn=${qr.sn}"
        )
        // Remember this bike so the next ride is a one-tap reconnect (skips the scan entirely).
        BikeMemory.save(this, raw, qr)
        refreshBikeLabel()

        if (pendingAaStart) {
            pendingAaStart = false
            startAaFlow(qr)
        } else {
            // Mirror path (screen projection already armed): connect straight away.
            applyProfile(qr)
            MirrorOrientationLock.apply(this)
            ConnectionState.set(Phase.MIRRORING, BikeMemory.lastBikeName(this) ?: qr.ssid)
            joinWifi(qr, gateOnAaSteady = false)
            // Same as startMirrorLink: single-app capture needs the shared app visible.
            moveTaskToBack(true)
            Toast.makeText(
                this,
                getString(R.string.main_mirror_leave_shared_app),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    /** Pick the bike profile from the QR up front — it drives the Android Auto resolution/orientation,
     *  which must be set before AA starts. CLIENT_INFO refines it later during the PXC handshake. */
    private fun applyProfile(qr: QrData) {
        AppSettings.applyToHolder(this)
        BikeProfileHolder.active = BikeProfiles.selectByQr(qr, this)
        DashMemory.setLastDashTouch(this, BikeProfileHolder.advertisesScreenTouch)
        val userOverride = VideoPrefs.resolutionOverride(this, BikeProfileHolder.active)
        // In AUTO mode, if a previous session revealed this dash is a different orientation than the
        // profile assumes, flip AA to match. Learned from the dash's REQ_CONFIG_CAPTURE (see DashMemory).
        val autoGeo = if (userOverride == null) DashMemory.specFor(this, qr.ssid, BikeProfileHolder.active) else null
        BikeProfileHolder.aaVideoOverride = userOverride ?: autoGeo
        val spec = BikeProfileHolder.aaVideo
        BikeProfileHolder.aaContentMargins = VideoPrefs.aaMarginsFor(this, spec, qr.ssid)
        val aspectMode = VideoPrefs.matchAspectMode(this)
        val aspectNote = BikeProfileHolder.aaContentMargins.let { m ->
            when {
                m.any -> " [match-aspect ${aspectMode.name}: margins ${m.marginW}x${m.marginH}]"
                aspectMode == MatchAspectMode.OFF -> " [match-aspect OFF]"
                VideoPrefs.detectedPanelSize(this) == null -> " [match-aspect: waiting for panel size]"
                else -> " [match-aspect ${aspectMode.name}: margins 0]"
            }
        }
        val note = when {
            userOverride != null -> " (override: ${VideoPrefs.resolution(this).label})"
            autoGeo != null -> " (auto-orientation from last connect)"
            else -> ""
        }
        val touchNote = when {
            BikeProfileHolder.forceNonTouch -> " [Disable touchscreen ON — focus/knob AA]"
            BikeProfileHolder.forceTouch -> " [Force touchscreen ON — touch AA]"
            else -> ""
        }
        val ov = BikeProfileHolder.profileOverride
        val ovNote = if (ov != ProfileOverride.AUTO) " [profile override: ${ov.shortLabel}]" else ""
        log("→ bike profile (QR ssid=${qr.ssid} modelId=${qr.modelId}): ${BikeProfileHolder.active.name} " +
            "→ AA ${spec.width}x${spec.height} @${spec.dpi}dpi$note$touchNote$ovNote$aspectNote")
    }

    /**
     * Stop the current dash projection so the next mode can open a clean PXC session.
     * Keeps bike Wi‑Fi (fast re-probe). Optionally preserves an armed Map session / mirror token.
     */
    private fun tearDownForModeSwitch(clearMap: Boolean, clearMirror: Boolean) {
        log("→ mode switch: stop previous projection (keep Wi‑Fi)")
        try { AaVideoBridge.onSteadyVideo = null } catch (_: Exception) {}
        AaVideoBridge.pipeline = null
        AaVideoBridge.touchSink = null
        AaVideoBridge.keySink = null
        AaVideoBridge.scrollSink = null
        AaVideoBridge.previewTouchSink = null
        AaVideoBridge.nightSink = null
        try { AndroidAutoService.stop(this) } catch (e: Exception) { log("AA stop: $e") }
        try { BikeLink.prober?.stop() } catch (e: Exception) { log("prober stop: $e") }
        try {
            if (::prober.isInitialized && BikeLink.prober !== prober) prober.stop()
        } catch (_: Exception) {}
        if (clearMirror) {
            ProjectionHolder.projection?.let { try { it.stop() } catch (_: Exception) {} }
            ProjectionHolder.projection = null
            try { ProjectionService.stop(this) } catch (_: Exception) {}
            MirrorOrientationLock.clear(this)
        }
        if (clearMap) {
            try { GpxSession.clear() } catch (_: Exception) {}
            MapInputBridge.clear()
        }
        BikeLink.beginHandoff(this)
    }

    /** Start the Android Auto → bike projection for [qr]. Shared by the one-tap Connect reconnect
     *  and a fresh scan, so both paths behave identically. */
    private fun startAaFlow(qr: QrData) {
        try {
            if (!WifiGate.ensureEnabledOrPrompt(this)) return
            // AA Connect needs Nearby + Bluetooth so HUR (START_WIRELESS_PROJECTION) can run when
            // WirelessStartupActivity is a no-op (common on AA 16.4+/17.4+). Mirror/Map unchanged.
            if (!ensureNearbyBtForAaConnect()) return
            // Map / Mirror / stale PXC must die first — half-switches leave framesSent=0.
            tearDownForModeSwitch(clearMap = true, clearMirror = true)
            applyProfile(qr)
            val bikeName = BikeMemory.lastBikeName(this) ?: qr.ssid
            ConnectionState.set(Phase.STARTING_AA, bikeName)
            log("→ starting Android Auto receiver (loopback self-mode). Ensure Android Auto is installed & set up.")

            // Parallel startup: the two slow steps (AA reaching steady video, and the user accepting the
            // bike Wi-Fi dialog) now overlap. [BikeLink] gates the actual bike probe until BOTH complete,
            // so the bike is never contacted before AA has frames to serve. These callbacks fire against
            // process-global state (applicationContext + BikeLink.prober), NOT this activity: launching
            // Google AA can destroy/recreate MainActivity mid-startup and the hand-off must still finish.
            BikeLink.beginHandoff(this)
            AaVideoBridge.onSteadyVideo = {
                AaVideoBridge.onSteadyVideo = null
                ConnectionState.set(Phase.AA_VIDEO_LIVE)
                LogBus.log("→ Android Auto video is live")
                AndroidAutoService.upgradeForegroundForMicrophone()
                BikeLink.markAaVideoSteady()
            }
            AndroidAutoService.start(this)
            // Trigger Google AA to project from the FOREGROUND activity (background-activity-launch
            // safe on Android 12+/15), after giving the service's :5288 server time to bind.
            // AA 16.4+/17.4+ often need the broadcast fallbacks; retry once if video never arrives
            // (common when the first WirelessStartupReceiver is ignored).
            logView.postDelayed({
                try {
                    dev.zanderp.opencfmoto.aa.AaSelfMode.trigger(this, log = ::log)
                } catch (e: Exception) {
                    log("AA self-mode trigger failed: $e")
                }
            }, 900)
            // Additive retry for AA 16.4+/17.4+ that ignore the first broadcast — skipped if
            // a session is already live (re-firing START_WIRELESS_PROJECTION kills AAP).
            logView.postDelayed({
                if (aaAlreadyLiveOrTerminal()) {
                    if (AaVideoBridge.aaSessionLive || AaVideoBridge.aaDecoding) {
                        log("[AA] skip re-trigger — AA already connected/decoding")
                    }
                    return@postDelayed
                }
                try {
                    log("[AA] no video yet — re-triggering self-mode (AA 16.4+/17.4+ fallbacks)")
                    dev.zanderp.opencfmoto.aa.AaSelfMode.trigger(this, log = ::log)
                } catch (e: Exception) {
                    log("AA self-mode re-trigger failed: $e")
                }
            }, 4_500)
            // Give up the silent black/QR reconnect loop — surface a clear error after several tries.
            logView.postDelayed({
                val p = ConnectionState.phase
                if (p == Phase.IDLE || p == Phase.STOPPED || p == Phase.ERROR ||
                    p == Phase.STREAMING || p == Phase.MIRRORING
                ) return@postDelayed
                if (AaVideoBridge.aaSessionLive || AaVideoBridge.aaDecoding) return@postDelayed
                // Still no AA after retries — stop thrashing (bike SoftAP may already be up).
                log("[AA] Android Auto never attached — stopping silent retry")
                val detail = if (AaVideoBridge.aaSessionSeen) {
                    getString(R.string.conn_detail_aa_dropped)
                } else {
                    getString(R.string.conn_detail_aa_not_started)
                }
                ConnectionState.set(Phase.ERROR, detail)
            }, 18_000)
            // Kick off the Wi-Fi join right away, in parallel with AA boot.
            joinWifi(qr, gateOnAaSteady = true)
        } catch (e: Exception) {
            log("Connect failed (app stays open): $e")
            CrashGuard.persistSession(this)
            ConnectionState.set(Phase.ERROR, getString(R.string.conn_detail_connect_failed))
        }
    }

    private fun aaAlreadyLiveOrTerminal(): Boolean {
        val p = ConnectionState.phase
        return AaVideoBridge.aaSessionLive || AaVideoBridge.aaDecoding ||
            p == Phase.AA_VIDEO_LIVE || p == Phase.PXC_CONNECTING || p == Phase.STREAMING ||
            p == Phase.IDLE || p == Phase.STOPPED || p == Phase.ERROR ||
            p == Phase.MIRRORING
    }

    /**
     * Block AA Connect until Nearby (API 31+) is granted and Bluetooth is on — otherwise HUR
     * never runs and Activity/Receiver alone often leave SoftAP up with no AA on the phone.
     */
    private fun ensureNearbyBtForAaConnect(): Boolean {
        if (dev.zanderp.opencfmoto.aa.AaSelfMode.canAttemptHur(this)) return true
        val needNearby = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        if (needNearby) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_SCAN,
                ),
                REQ_BT_FOR_AA,
            )
            log("→ Nearby/Bluetooth required for AA Connect — waiting for grant + BT on")
        } else {
            log("→ Bluetooth is off — turn it on, then tap Connect again")
        }
        ConnectionState.set(Phase.ERROR, getString(R.string.conn_detail_need_bluetooth))
        showNearbyBtForAaDialog(needNearby)
        return false
    }

    private fun showNearbyBtForAaDialog(needNearby: Boolean) {
        if (isFinishing || isDestroyed) return
        try {
            val msg = if (needNearby) {
                getString(R.string.main_aa_need_nearby_message)
            } else {
                getString(R.string.main_aa_need_bt_on_message)
            }
            com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                .setTitle(R.string.main_aa_need_nearby_title)
                .setMessage(msg)
                .setPositiveButton(R.string.main_aa_need_nearby_settings) { _, _ ->
                    try {
                        if (needNearby) {
                            startActivity(
                                Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                                    .setData(Uri.fromParts("package", packageName, null)),
                            )
                        } else {
                            startActivity(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS))
                        }
                    } catch (_: Exception) {
                        try {
                            startActivity(Intent(android.provider.Settings.ACTION_SETTINGS))
                        } catch (_: Exception) {
                        }
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        } catch (e: Exception) {
            log("Nearby/BT dialog failed: $e")
        }
    }

    /** After a fatal crash, tell the rider logs survived and keep Share Logs useful. */
    private fun maybeShowCrashRecovery() {
        if (CrashGuard.pendingCrashText(this) == null) return
        try {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(R.string.main_crash_title)
                .setMessage(R.string.main_crash_body)
                .setPositiveButton(R.string.main_crash_share) { _, _ -> shareLog() }
                .setNegativeButton(R.string.main_crash_keep) { _, _ -> }
                .setNeutralButton(R.string.main_dismiss) { _, _ -> CrashGuard.clearCrash(this) }
                .show()
        } catch (e: Exception) {
            log("crash recovery UI failed: $e")
        }
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != RESULT_OK || result.data == null) {
            log("screen-capture consent declined")
            MirrorOrientationLock.clear(this)
            return@registerForActivityResult
        }
        // FGS of type mediaProjection must be RUNNING before getMediaProjection() on API 34+.
        // startForegroundService is async, so poll the service's foreground flag (~every 100ms)
        // instead of guessing a fixed delay.
        ProjectionService.start(this)
        val code = result.resultCode
        val data = result.data!!
        val maxTries = 50  // 50 * 100ms = 5s ceiling
        val poll = object : Runnable {
            var tries = 0
            override fun run() {
                if (ProjectionService.isForeground) {
                    try {
                        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                        ProjectionHolder.projection = mpm.getMediaProjection(code, data)
                        GpxSession.clear()
                        log("screen-capture armed (FGS up after ${tries * 100}ms) — pick Entire screen or a single app (Android 14+)")
                        androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                            .setTitle(R.string.main_mirror_ready_title)
                            .setMessage(R.string.main_mirror_ready_body)
                            .setPositiveButton(R.string.ob_continue) { _, _ -> startMirrorLink() }
                            .setCancelable(false)
                            .show()
                    } catch (e: Exception) {
                        log("getMediaProjection failed: $e")
                        ProjectionService.stop(this@MainActivity)
                        MirrorOrientationLock.clear(this@MainActivity)
                    }
                } else if (tries++ < maxTries) {
                    logView.postDelayed(this, 100)
                } else {
                    log("foreground service did not start within 5s — aborting mirror")
                    ProjectionService.stop(this@MainActivity)
                    MirrorOrientationLock.clear(this@MainActivity)
                }
            }
        }
        logView.post(poll)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppSettings.applyToHolder(this)
        enableLightEdgeToEdge()
        setContentView(R.layout.activity_main)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main)) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            // No bottom padding: the tab bar pads itself for the navigation bar.
            v.setPadding(b.left, b.top, b.right, 0)
            insets
        }

        logView = findViewById(R.id.log_view)
        logScroll = findViewById(R.id.log_scroll)
        logPanel = findViewById(R.id.log_panel)
        tipsPanel = findViewById(R.id.tips_panel)
        statusView = findViewById(R.id.status_view)
        statusIcon = findViewById(R.id.status_icon)
        statusProgress = findViewById(R.id.status_progress)
        bikeView = findViewById(R.id.bike_view)
        connectBtn = findViewById(R.id.btn_connect)
        toggleLogBtn = findViewById(R.id.btn_toggle_log)
        logView.movementMethod = ScrollingMovementMethod()

        // Icons are set here rather than in XML: in this AGP/compileSdk setup, library (res-auto)
        // attributes like app:icon don't resolve in layouts, so we assign them programmatically.
        (connectBtn as? MaterialButton)?.setIconResource(R.drawable.ic_power)
        findViewById<android.widget.TextView>(R.id.brand_version).text =
            "v${BuildConfig.VERSION_NAME}"
        // Vehicle-tab shortcuts: an icon-only tile with its label underneath (reference-app look).
        // Tapping the label acts like the tile, unless the tile is disabled for the current phase.
        fun bindTile(tileId: Int, labelId: Int, iconRes: Int) {
            val tile = findViewById<MaterialButton>(tileId)
            val label = findViewById<TextView>(labelId)
            tile.setIconResource(iconRes)
            tile.contentDescription = label.text
            label.setOnClickListener { if (tile.isEnabled) tile.performClick() }
        }
        bindTile(R.id.btn_gpx, R.id.label_gpx, R.drawable.ic_place)
        bindTile(R.id.btn_park_here, R.id.label_park_here, R.drawable.ic_dash_parking)
        bindTile(R.id.btn_go_home, R.id.label_go_home, R.drawable.ic_home)
        (findViewById<View>(R.id.btn_aa_stop) as? MaterialButton)?.setIconResource(R.drawable.ic_stop)

        backdrop = ContextCompat.getDrawable(this, R.drawable.bg_home_gradient)!!.mutate()
        findViewById<View>(R.id.main).background = android.graphics.drawable.LayerDrawable(
            arrayOf(android.graphics.drawable.ColorDrawable(ContextCompat.getColor(this, R.color.bg)), backdrop),
        )
        findViewById<androidx.core.widget.NestedScrollView>(R.id.page_vehicle)
            .setOnScrollChangeListener { _: View, _: Int, _: Int, _: Int, _: Int -> paintBackdrop() }
        homeCards = HomeCards(this, openMap = ::onMapPressed)

        // Bottom tabs (menu inflated here for the same reason as the icons above).
        bottomNav = findViewById(R.id.bottom_nav)
        bottomNav.inflateMenu(R.menu.main_tabs)
        bottomNav.isItemActiveIndicatorEnabled = false
        bottomNav.setOnItemSelectedListener { item ->
            // Taps only: the selection restored in onCreate happens before the first layout.
            if (item.itemId != shownTab && bottomNav.isLaidOut) bottomNav.navHaptic()
            showTab(item.itemId)
            true
        }
        val tab = savedInstanceState?.getInt(STATE_TAB, R.id.tab_vehicle) ?: R.id.tab_vehicle
        bottomNav.selectedItemId = tab
        showTab(tab)

        // All components (bike PXC, Android Auto receiver, video pipeline — including those
        // running in the foreground service) log through LogBus; mirror it into the view.
        LogBus.listener = { line ->
            runOnUiThread {
                logView.append("$line\n")
                logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
            }
        }
        // Application already hydrated a prior session/crash into LogBus — show it in the view.
        val prior = LogBus.snapshot()
        if (prior.isNotBlank()) {
            logView.text = prior
            logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
        }
        maybeShowCrashRecovery()
        // Soft dep check after auto-connect has had time to start — never race Connect.
        // Not on first launch: the guided setup covers it.
        logView.postDelayed({
            if (SetupActivity.hasSeen(this)) DependencyPrompt.showOnLaunchIfNeeded(this)
        }, 2500)
        // Opening the home screen must not resume a killed NAV_TO (looks like "Arrived at X").
        val startingGpx = intent?.getBooleanExtra(EXTRA_START_GPX, false) == true
        val projecting = ConnectionState.phase == Phase.STREAMING ||
            ConnectionState.phase == Phase.MIRRORING
        if (!startingGpx && !projecting) {
            GpxSession.abandonStaleNavigation("app open")
        }
        if (startingGpx) {
            intent.removeExtra(EXTRA_START_GPX)
            logView.post { beginGpxProjection() }
        }

        // Reflect the coarse connection state in the big status header (so users don't read the log).
        ConnectionState.listener = { phase, detail ->
            runOnUiThread { renderStatus(phase, detail) }
        }
        renderStatus(ConnectionState.phase, ConnectionState.detail)
        refreshBikeLabel()

        // Reuse the process-global prober if one already exists (e.g. this activity was recreated
        // while the Android Auto receiver kept running in the foreground service). Constructing a
        // fresh one here would orphan the running instance — leaking its sockets/threads and making
        // the Stop button operate on the wrong object. See [BikeLink].
        prober = BikeLink.prober ?: EasyConnProber(applicationContext, LogBus::log).also { BikeLink.prober = it }

        // Android 13+: request notification permission up front so the mediaProjection
        // foreground-service notification can be posted (some setups gate the FGS on it).
        // On first launch the guided setup asks for it with everything else.
        if (SetupActivity.hasSeen(this) &&
            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 3,
            )
        }

        // Connect while idle; Stop while busy / projecting (merged former Stop button).
        connectBtn.setOnClickListener {
            val phase = ConnectionState.phase
            if (phase.busy || phase == Phase.STREAMING || phase == Phase.MIRRORING) {
                stopEverything()
                return@setOnClickListener
            }
            if (DependencyPrompt.showForConnect(this, forScan = false)) {
                log("→ Connect blocked — missing dependencies (see dialog)")
                return@setOnClickListener
            }
            val saved = BikeMemory.lastQr(this)
            if (saved != null) {
                log("→ Connect: reusing saved bike '${BikeMemory.lastBikeName(this)}' (no scan needed)")
                ProjectionHolder.projection = null
                GpxSession.clear()
                ensureLocationPermission()
                startAaFlow(saved)
            } else {
                log("→ Connect: no saved bike — scan the dash QR.")
                startAaScan()
            }
        }

        findViewById<Button>(R.id.btn_aa_start).setOnClickListener { startAaScan() }

        findViewById<Button>(R.id.btn_mirror_start).setOnClickListener { onMirrorPressed() }
        findViewById<View>(R.id.btn_gpx).setOnClickListener { onMapPressed() }
        findViewById<Button>(R.id.btn_aa_stop).setOnClickListener { stopEverything() }

        toggleLogBtn.setOnClickListener {
            val show = logPanel.visibility != View.VISIBLE
            logPanel.visibility = if (show) View.VISIBLE else View.GONE
            // The tips panel and the log panel share the flexible space, so only one shows at a time.
            tipsPanel.visibility = if (show) View.GONE else View.VISIBLE
            toggleLogBtn.text = if (show) getString(R.string.main_hide_logs) else getString(R.string.main_logs)
        }

        findViewById<View>(R.id.btn_hud_view).setOnClickListener { startActivity(Intent(this, HudViewActivity::class.java)) }
        findViewById<View>(R.id.btn_controls).setOnClickListener { startActivity(Intent(this, ControlsActivity::class.java)) }
        val destField = findViewById<android.widget.EditText>(R.id.et_destination)
        destField?.setOnEditorActionListener { _, _, _ ->
            ridesSuggester.stop()
            navigateToTyped(); true
        }
        // Suggestions while typing, as on the map; picked, the place goes where the search would.
        val ridesBox = findViewById<android.widget.LinearLayout>(R.id.rides_suggest_box)
        fun showRides(on: Boolean) {
            ridesBox.isVisible = on
            findViewById<View>(R.id.rides_suggest_divider).isVisible = on
        }
        ridesSuggester = PlaceSuggester(
            this, destField, near = ::lastKnownLatLon, offerHome = true,
            show = { places ->
                ridesBox.removeAllViews()
                places.forEach { p -> ridesBox.addView(PlaceSuggestionRow.create(this, p) { goToPicked(p) }) }
                showRides(true)
            },
            hide = {
                ridesBox.removeAllViews()
                showRides(false)
            },
        )
        // Bike Search tap → focus this field + show the phone keyboard (Presentation has no IME).
        DashRemote.setTypeOnPhoneHandler {
            runOnUiThread {
                val field = findViewById<android.widget.EditText>(R.id.et_destination)
                    ?: return@runOnUiThread
                // The search box lives on the Rides tab; it can't take focus while hidden.
                bottomNav.selectedItemId = R.id.tab_rides
                try {
                    startActivity(
                        Intent(this, MainActivity::class.java)
                            .addFlags(
                                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                    Intent.FLAG_ACTIVITY_NEW_TASK,
                            ),
                    )
                } catch (_: Exception) {}
                // Make the phone field scream "this is the bike search box".
                field.hint = getString(R.string.main_bike_search_hint)
                field.setText("")
                field.setSelection(0)
                try {
                    field.setBackgroundColor(0x33FF9800)
                    field.postDelayed({
                        try { field.background = null } catch (_: Exception) {}
                    }, 2500)
                } catch (_: Exception) {}
                field.requestFocus()
                field.post {
                    val imm = getSystemService(INPUT_METHOD_SERVICE)
                        as? android.view.inputmethod.InputMethodManager
                    imm?.showSoftInput(
                        field,
                        android.view.inputmethod.InputMethodManager.SHOW_FORCED,
                    )
                }
                try {
                    @Suppress("DEPRECATION")
                    (getSystemService(Context.VIBRATOR_SERVICE) as? android.os.Vibrator)
                        ?.vibrate(40)
                } catch (_: Exception) {}
                Toast.makeText(this, R.string.main_bike_search_open, Toast.LENGTH_LONG).show()
            }
        }
        // Live suggestions on the dash while typing on the phone.
        destField?.addTextChangedListener(object : android.text.TextWatcher {
            private val debounce = android.os.Handler(android.os.Looper.getMainLooper())
            private val run = Runnable {
                val q = destField.text?.toString()?.trim().orEmpty()
                // Live suggestions only while OUR map is on the bike — not while Android Auto is live.
                if (q.length >= 2 && GpxSession.active && DashRemote.isAvailable) DashRemote.submit(q)
            }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                debounce.removeCallbacks(run)
                debounce.postDelayed(run, 350)
            }
        })
        findViewById<View>(R.id.btn_devices).setOnClickListener { GarageActivity.start(this) }
        findViewById<View>(R.id.hero).setOnClickListener { GarageActivity.start(this) }
        findViewById<View>(R.id.btn_home_setup).setOnClickListener { SetupActivity.start(this) }
        findViewById<View>(R.id.row_map).setOnClickListener { onMapPressed() }
        findViewById<View>(R.id.row_saved_trips).setOnClickListener { TripsListActivity.start(this) }
        findViewById<View>(R.id.row_trip_computer).setOnClickListener { TripActivity.start(this) }
        findViewById<View>(R.id.row_button_mapping).setOnClickListener {
            startActivity(Intent(this, ButtonMappingActivity::class.java))
        }
        findViewById<View>(R.id.row_screen_margins).setOnClickListener { ScreenMarginsActivity.start(this) }
        findViewById<View>(R.id.row_upkeep).apply {
            findViewById<ImageView>(R.id.row_icon).setImageResource(R.drawable.ic_wrench)
            findViewById<TextView>(R.id.row_title).setText(R.string.upkeep_title)
            setOnClickListener { UpkeepActivity.start(this@MainActivity) }
        }

        // One tap home: the map opens on the route home; no home yet, its page first.
        findViewById<View>(R.id.btn_go_home).setOnClickListener {
            if (MapPlaces.home(this) == null) {
                HomeAddressActivity.start(this, thenRoute = true)
            } else {
                GpxActivity.startGoHome(this)
            }
        }

        findViewById<Button>(R.id.btn_share_log).setOnClickListener { shareLog() }

        findViewById<Button>(R.id.btn_setup).setOnClickListener { SetupActivity.start(this) }
        findViewById<View>(R.id.brand_title).setOnClickListener { AboutActivity.start(this) }
        findViewById<View>(R.id.btn_about_page).setOnClickListener { AboutActivity.start(this) }
        findViewById<View>(R.id.btn_check_update).setOnClickListener { checkUpdateManual() }
        findViewById<View>(R.id.btn_problem_report).setOnClickListener { reportProblem() }
        findViewById<View>(R.id.btn_donate).setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(AboutActivity.URL_KOFI)))
            } catch (_: Exception) {
                Toast.makeText(this, R.string.main_donate_failed, Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<Button>(R.id.btn_clear).setOnClickListener {
            LogBus.clear()
            CrashGuard.clearSession(this)
            logView.text = ""
            LogBus.logSessionBanner()
        }

        log("Ready. Tap Connect to project Android Auto to your dash.")

        // First launch: walk the user through the one-time prerequisites.
        try {
            if (!SetupActivity.hasSeen(this)) OnboardingActivity.start(this)
            else maybeAutoConnect()
            maybeResumeFromParked(intent)
            maybeStartFromBtTrigger(intent)
            maybeStartScanFromOnboarding(intent)
        } catch (e: Exception) {
            log("startup failed (UI still up): $e")
            CrashGuard.persistSession(this)
        }
    }

    override fun onPause() {
        CrashGuard.persistSession(this)
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        maybeResumeFromParked(intent)
        maybeStartFromBtTrigger(intent)
        maybeStartScanFromOnboarding(intent)
        if (intent.getBooleanExtra(EXTRA_START_GPX, false)) {
            intent.removeExtra(EXTRA_START_GPX)
            beginGpxProjection()
        }
    }

    /** The guided setup ended with "Scan the QR code": open the scanner straight away. */
    private fun maybeStartScanFromOnboarding(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_START_SCAN, false) != true) return
        intent.removeExtra(EXTRA_START_SCAN)
        startAaScan()
    }

    override fun onResume() {
        super.onResume()
        // The active bike (and its name) may have changed in the Garage — reflect it on the label and
        // the Connect button.
        refreshBikeLabel()
        renderStatus(ConnectionState.phase, ConnectionState.detail)
        homeCards.refresh()
        refreshUpkeep()
        if (WifiGate.isWifiEnabled(this)) WifiGate.cancelNotification(this)
        // Retry auto-connect on resume: after finishing first-run setup, or once the bike's Wi-Fi
        // comes into range shortly after launch. Guarded so it only ever starts one attempt.
        if (SetupActivity.hasSeen(this)) maybeAutoConnect()
        maybeCheckUpdate()
        maybeResumeFromParked(intent)
    }

    /**
     * Guaranteed, BAL-safe resume after the service parked Android Auto (long bike outage). Re-launching
     * Google AA needs a foreground Activity, so when the rider taps the "Bike reconnected" notification
     * (or just opens the app while parked and the bike looks in range) we finish the resume here — this
     * `startActivity(gearhead)` is allowed because we're in the foreground.
     */
    private fun maybeResumeFromParked(intent: Intent?) {
        val explicit = intent?.getBooleanExtra(AndroidAutoService.EXTRA_RESUME, false) == true
        if (!explicit && !AndroidAutoService.isParked && ConnectionState.phase != Phase.WAITING_FOR_BIKE) return
        val saved = BikeMemory.lastQr(this) ?: return
        // On a plain open (not an explicit tap), only resume when the bike doesn't look clearly absent.
        if (!explicit && BikeWifi.isSsidInRange(this, saved.ssid) == false) return
        intent?.removeExtra(AndroidAutoService.EXTRA_RESUME)
        log("→ Resuming projection to '${BikeMemory.lastBikeName(this)}' from the foreground")
        autoConnectStarted = true
        AndroidAutoService.notifyForegroundResuming()
        ProjectionHolder.projection = null
        ensureLocationPermission()
        startAaFlow(saved)
    }

    /** Helmet remote / watch ACL → same one-tap Connect as a saved-QR tap. */
    private fun maybeStartFromBtTrigger(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_BT_TRIGGER, false) != true) return
        intent.removeExtra(EXTRA_BT_TRIGGER)
        if (AndroidAutoService.isRunning) return
        if (ConnectionState.phase.busy ||
            ConnectionState.phase == Phase.STREAMING ||
            ConnectionState.phase == Phase.MIRRORING
        ) return
        val saved = BikeMemory.lastQr(this) ?: return
        log("→ Bluetooth trigger: starting Connect for '${BikeMemory.lastBikeName(this)}'")
        autoConnectStarted = true
        ProjectionHolder.projection = null
        ensureLocationPermission()
        startAaFlow(saved)
    }

    /**
     * Auto-connect on launch: if the rider left the feature on, a bike is paired, Android Auto is
     * installed, nothing is already running, and the bike's Wi-Fi looks in range, kick off the same
     * one-tap Connect flow automatically. Fires at most once per process ([autoConnectStarted]) — but
     * only that success latches it, so a "not in range yet" launch is retried from [onResume] once the
     * bike's Wi-Fi appears. Never interrupts an active session or the setup wizard.
     */
    private fun maybeAutoConnect() {
        if (autoConnectStarted) return
        if (!AppSettings.autoConnect(this)) return
        if (AndroidAutoService.isRunning) return
        if (ConnectionState.phase.busy ||
            ConnectionState.phase == Phase.STREAMING ||
            ConnectionState.phase == Phase.MIRRORING) return
        val saved = BikeMemory.lastQr(this)
        if (saved == null) {
            logAutoConnectSkipOnce("no bike paired")
            return
        }
        if (!SetupHelper.isAndroidAutoInstalled(this)) {
            logAutoConnectSkipOnce("Android Auto not installed")
            return
        }
        if (!WifiGate.isWifiEnabled(this)) {
            // Don't latch autoConnectStarted — retry once the rider turns Wi‑Fi back on.
            WifiGate.ensureEnabledOrPrompt(this)
            logAutoConnectSkipOnce("phone Wi‑Fi is off — turn it on to connect")
            return
        }

        val inRange = BikeWifi.isSsidInRange(this, saved.ssid)
        if (inRange == false) {
            logAutoConnectSkipOnce("'${BikeMemory.lastBikeName(this)}' not in range — will retry when its Wi-Fi appears")
            return
        }

        // Committed to connecting — latch so an activity recreation (Google AA foregrounding) or a
        // later onResume doesn't fire a second attempt. Use the main looper (not the view) so a
        // dependency dialog can't cancel the delayed start with the view.
        autoConnectStarted = true
        val why = if (inRange == true) "Wi-Fi in range" else "range unknown — trying anyway"
        log("→ Auto-connect: '${BikeMemory.lastBikeName(this)}' ($why). Disable in Setup ▸ Startup.")
        ProjectionHolder.projection = null   // bike uses the AA pipeline, not mirror
        ensureLocationPermission()
        val activity = this
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            try {
                if (activity.isFinishing || activity.isDestroyed) {
                    // Recreated before we fired — let the new instance retry.
                    autoConnectStarted = false
                    return@postDelayed
                }
                if (!AndroidAutoService.isRunning && !ConnectionState.phase.busy) {
                    activity.startAaFlow(saved)
                }
            } catch (e: Exception) {
                LogBus.log("auto-connect failed (app stays open): $e")
                CrashGuard.persistSession(activity)
                ConnectionState.set(Phase.ERROR, getString(R.string.conn_detail_auto_connect_failed))
            }
        }, 1200)
    }

    /** Log an auto-connect skip reason at most once per process, so onResume retries don't spam. */
    private fun logAutoConnectSkipOnce(reason: String) {
        if (autoConnectSkipLogged) return
        autoConnectSkipLogged = true
        log("→ Auto-connect idle: $reason.")
    }

    override fun onDestroy() {
        DashRemote.setTypeOnPhoneHandler(null)
        LogBus.listener = null
        ConnectionState.listener = null
        // When the Android Auto receiver service is running, the whole AA→bike chain (receiver +
        // encoder in the FGS, plus the Wi-Fi + prober in process globals) must OUTLIVE this activity:
        // launching Google Android Auto can destroy/recreate MainActivity mid-hand-off, and tearing
        // the bike down here is exactly what left the dash on a black screen (the pending
        // onSteadyVideo hand-off was cancelled before it could fire). Only tear down when AA is NOT
        // running — i.e. the mirror path or a genuine exit. Full teardown is the "Stop" button.
        if (!AndroidAutoService.isRunning) {
            AaVideoBridge.onSteadyVideo = null
            prober.stop()
            bleWakeUp?.stop()
            bleWakeUp = null
            ProjectionHolder.projection?.let { try { it.stop() } catch (_: Exception) {} }
            ProjectionHolder.projection = null
            ProjectionService.stop(this)
            // NOTE: AndroidAutoService is intentionally NOT stopped here — it is a foreground service
            // meant to keep running when the phone is backgrounded/locked. Use "Stop Android Auto".
            BikeWifi.leave(this, ::log)
            BikeWifiP2p.stop(::log)
        }
        super.onDestroy()
    }

    /**
     * Launch the QR scanner for the Android Auto path (profile is chosen from the scan result):
     * on its choices (scan, photo, Wi-Fi by hand), or straight on the camera when [cameraOnly].
     */
    private fun startAaScan(cameraOnly: Boolean = false) {
        if (DependencyPrompt.showForConnect(this, forScan = true)) {
            log("→ Scan blocked — missing dependencies (see dialog)")
            return
        }
        log("→ Android Auto: scan the bike QR first so we pick the right screen profile.")
        pendingAaStart = true
        ProjectionHolder.projection = null   // bike uses the AA pipeline, not mirror
        ensureLocationPermission()
        try {
            scanLauncher.launch(
                Intent(this, QrScanActivity::class.java).putExtra(QrScanActivity.EXTRA_CAMERA, cameraOnly),
            )
        } catch (e: Exception) {
            log("scan launch failed ($e)")
            pendingAaStart = false
        }
    }

    /** AA 17.4 HUS banner — riders see it often; don't flood telemetry. */
    private fun isHusConnectNoise(detail: String): Boolean {
        if (detail == getString(R.string.conn_detail_aa_not_started)) return true
        val d = detail.lowercase()
        return d.contains("head unit server") || d.contains("start head unit")
    }

    /** Update the big status header + Connect button label from a [ConnectionState] transition. */
    /**
     * Status details are published in English (they also go to the log and to telemetry, and the
     * rival / VPN prompts match on them); show the known ones in the phone's language.
     */
    private fun localizedDetail(detail: String): String {
        val res = when (detail.replace('‑', '-')) {
            "will resume when the bike is back" -> R.string.conn_d_resume_when_back
            "tap to resume" -> R.string.conn_d_tap_to_resume
            "Map switch failed — Stop, then Map" -> R.string.conn_d_map_switch_failed
            "prober start failed", "prober restart failed" -> R.string.conn_d_link_failed
            "reconnecting" -> R.string.conn_d_reconnecting
            "waiting for bike Wi-Fi" -> R.string.conn_d_waiting_wifi
            "VPN kill-switch blocking bike Wi-Fi" -> R.string.conn_d_vpn
            "close the official CFMoto app, then reconnect" -> R.string.conn_d_rival
            "lost bike link" -> R.string.conn_d_lost_link
            "hotspot scan failed" -> R.string.conn_d_hotspot_failed
            "Wi-Fi Direct failed" -> R.string.conn_d_p2p_failed
            "phone Wi-Fi is off" -> R.string.conn_d_wifi_off
            "Yunmo link dropped" -> R.string.conn_d_yunmo_dropped
            else -> {
                val attempt = detail.removePrefix("attempt ").toIntOrNull()
                return if (detail.startsWith("attempt ") && attempt != null) {
                    getString(R.string.conn_d_attempt, attempt)
                } else {
                    detail
                }
            }
        }
        return getString(res)
    }

    /** The Garage's maintenance line, with a count there and on its tab when something is due. */
    private fun refreshUpkeep() {
        val due = Upkeep.dueCount(this)
        findViewById<View>(R.id.row_upkeep).apply {
            findViewById<TextView>(R.id.row_desc).text = UpkeepActivity.summary(context)
            UpkeepActivity.badge(this, due.takeIf { it > 0 }?.toString())
        }
        if (due > 0) {
            bottomNav.getOrCreateBadge(R.id.tab_garage).apply {
                number = due
                backgroundColor = getColor(R.color.status_error)
                badgeTextColor = getColor(R.color.white)
            }
        } else {
            bottomNav.removeBadge(R.id.tab_garage)
        }
    }

    private fun renderStatus(phase: Phase, detail: String) {
        statusView.text = getString(phase.labelRes)
        bikeView.text = if (detail.isNotBlank()) localizedDetail(detail) else bikeLabelText()
        if (phase == Phase.ERROR && detail.isNotBlank() && !isHusConnectNoise(detail)) {
            try {
                AnonymousTelemetry.reportError(this, detail)
            } catch (_: Exception) {
            }
        }
        val color = when (phase) {
            Phase.STREAMING, Phase.MIRRORING -> ContextCompat.getColor(this, R.color.status_live)
            Phase.ERROR -> ContextCompat.getColor(this, R.color.status_error)
            else -> if (phase.busy) ContextCompat.getColor(this, R.color.status_busy)
                    else ContextCompat.getColor(this, R.color.status_idle)
        }
        statusView.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
        statusIcon.setColorFilter(color)
        // "Ready" / "Stopped" say nothing the Connect button doesn't; show the pill only when something is happening.
        findViewById<View>(R.id.status_pill).visibility =
            if (phase == Phase.IDLE || phase == Phase.STOPPED) View.GONE else View.VISIBLE
        statusProgress.visibility = if (phase.busy) View.VISIBLE else View.GONE

        // The bike's link ports are held by the official CFMoto app — offer to close it (see
        // EasyConnProber's bind-conflict path). Show once per error so we don't nag on every redraw.
        if (phase == Phase.ERROR && detail.contains("CFMoto app", ignoreCase = true)) {
            if (!rivalPromptShown) { rivalPromptShown = true; promptCloseRival() }
        } else {
            rivalPromptShown = false
        }
        // Only a confirmed kill-switch with a live internet VPN — Map↔AA blips can leave a stale
        // "kill-switch" detail without an actual VPN; don't nag in that case.
        if (phase == Phase.ERROR &&
            detail.contains("kill-switch", ignoreCase = true) &&
            BikeWifi.isVpnActive(this)
        ) {
            if (!vpnPromptShown) { vpnPromptShown = true; promptVpnKillSwitch() }
        } else {
            vpnPromptShown = false
        }
        connectBtn.text = when {
            phase.busy -> getString(R.string.main_stop)
            phase == Phase.STREAMING || phase == Phase.MIRRORING -> getString(R.string.main_stop)
            BikeMemory.hasSaved(this) ->
                getString(R.string.main_connect_to, BikeMemory.lastBikeName(this) ?: "")
            else -> getString(R.string.main_connect)
        }
        (connectBtn as? MaterialButton)?.setIconResource(
            if (phase.busy || phase == Phase.STREAMING || phase == Phase.MIRRORING) {
                R.drawable.ic_stop
            } else {
                R.drawable.ic_power
            },
        )
        updateButtonStates(phase)
    }

    /** Enable actions that make sense in the current [phase]. */
    private fun updateButtonStates(phase: Phase) {
        val live = phase == Phase.STREAMING || phase == Phase.MIRRORING
        val busy = phase.busy
        // Connect/Stop always tappable except pure idle race — Stop while busy/live, Connect otherwise.
        connectBtn.isEnabled = true
        // Scan only when not mid-flight.
        setEnabled(R.id.btn_aa_start, !busy)
        // Map / Mirror stay available while live so the rider can switch dash content.
        setEnabled(R.id.btn_mirror_start, !busy || live)
        setEnabled(R.id.btn_gpx, !busy || live)
        setEnabled(R.id.row_map, !busy || live)
        setEnabled(R.id.btn_aa_stop, busy || live)
    }

    private fun setEnabled(id: Int, enabled: Boolean) {
        findViewById<View>(id)?.let {
            it.isEnabled = enabled
            // Vehicle-tab tiles dim together with their label (the column tagged "tile").
            val dimmed = (it.parent as? View)?.takeIf { p -> p.tag == "tile" } ?: it
            dimmed.alpha = if (enabled) 1f else 0.4f
        }
    }

    /** Show which bike (if any) is remembered, under the status header. */
    private fun refreshBikeLabel() {
        bikeView.text = bikeLabelText()
        refreshHero()
    }

    /** Show one tab page; the Vehicle tab gets the soft gradient backdrop, the others plain grey. */
    private fun showTab(itemId: Int) {
        val pages = mapOf(
            R.id.tab_vehicle to R.id.page_vehicle,
            R.id.tab_rides to R.id.page_rides,
            R.id.tab_garage to R.id.page_garage,
            R.id.tab_me to R.id.page_me,
        )
        val shown = if (itemId in pages) itemId else R.id.tab_vehicle
        val previous = pages[shownTab]
        for ((tab, page) in pages) {
            if (tab != shown && page != previous) findViewById<View>(page).visibility = View.GONE
        }
        // Slide toward the tab's side of the bar: a tab on the right comes in from the right.
        val order = pages.keys.toList()
        PageSlide.swap(
            previous?.let { findViewById(it) },
            findViewById(pages.getValue(shown)),
            forward = order.indexOf(shown) >= order.indexOf(shownTab),
        )
        shownTab = shown
        paintBackdrop()
    }

    /** The Vehicle tab's gradient over the page grey, gone once the page has scrolled past the bike. */
    private fun paintBackdrop() {
        val scrolled = findViewById<View>(R.id.page_vehicle).scrollY / (260 * resources.displayMetrics.density)
        backdrop.alpha = if (shownTab == R.id.tab_vehicle) ((1f - scrolled).coerceIn(0f, 1f) * 255).toInt() else 0
    }

    /**
     * Vehicle-tab hero and Garage-tab card: the active bike's name and Garage photo (or a
     * silhouette inviting one). The decoded photo is cached by path + mtime, since the Garage
     * overwrites the same file when the photo changes.
     */
    private fun refreshHero() {
        val bike = BikeMemory.selected(this)
        val path = bike?.photoPath
        val key = path?.let { "$it@${File(it).lastModified()}" }
        if (key != heroPhotoKey) {
            heroPhotoKey = key
            heroPhoto = path?.let { runCatching { BitmapFactory.decodeFile(it) }.getOrNull() }
        }
        val photo = heroPhoto
        val hasPhoto = photo != null
        // With the default picture, the model it shows; the rider's own name for the bike wins.
        val named = bike?.name?.takeIf { hasPhoto || BikeMemory.hasOwnName(bike) }
        findViewById<TextView>(R.id.home_bike_title).text = named ?: DEFAULT_MODEL
        findViewById<TextView>(R.id.hero_name).text = named ?: DEFAULT_MODEL.replace(' ', '\n')
        // A cut-out stands on the backdrop like the default bike; any other photo gets a card.
        val inCard = hasPhoto && path?.endsWith(".png") != true
        findViewById<View>(R.id.hero_name).isVisible = !inCard
        findViewById<ImageView>(R.id.hero_bike).apply {
            isVisible = !inCard
            if (hasPhoto && !inCard) setImageBitmap(photo) else setImageResource(R.drawable.hero_bike)
        }
        findViewById<View>(R.id.hero_photo_card).isVisible = inCard
        findViewById<ImageView>(R.id.hero_photo).setImageBitmap(if (inCard) photo else null)

        findViewById<TextView>(R.id.garage_bike_name).text = bike?.name ?: getString(R.string.main_no_bike_paired_yet)
        findViewById<TextView>(R.id.garage_bike_detail).text = getString(
            if (bike != null) R.string.garage_manage_bikes else R.string.garage_tap_to_add,
        )
        findViewById<ImageView>(R.id.garage_bike_photo).apply {
            if (photo != null) {
                setImageBitmap(photo)
                clearColorFilter()
                scaleType = ImageView.ScaleType.CENTER_CROP
                setPadding(0, 0, 0, 0)
            } else {
                setImageResource(R.drawable.ic_moto)
                setColorFilter(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                scaleType = ImageView.ScaleType.FIT_CENTER
                val pad = (14 * resources.displayMetrics.density).toInt()
                setPadding(pad, pad, pad, pad)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::bottomNav.isInitialized) outState.putInt(STATE_TAB, bottomNav.selectedItemId)
    }

    /**
     * The official CFMoto app is holding the mirroring-link ports. Android won't let us silently
     * force-stop another app, so offer a best-effort background kill and a one-tap jump to its
     * App-info screen (guaranteed Force stop), then reconnect.
     */
    private fun promptCloseRival() {
        val installed = RivalClient.isInstalled(this)
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(R.string.main_rival_title)
            .setMessage(R.string.main_rival_body)
            .setPositiveButton(R.string.main_rival_close_retry) { _, _ ->
                val killed = RivalClient.closeBestEffort(this)
                log(if (killed) "→ asked Android to close the official CFMoto app; retrying…"
                    else "→ couldn't auto-close the official CFMoto app — open its settings to Force stop.")
                connectBtn.postDelayed({ reconnectSavedBike() }, 1500)
            }
            .setNeutralButton(R.string.setup_app_settings) { _, _ ->
                if (!RivalClient.openAppInfo(this)) {
                    Toast.makeText(this, R.string.main_settings_failed, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.main_dismiss, null)
            .setCancelable(true)
            .apply { if (!installed) setMessage(R.string.main_rival_other_body) }
            .show()
    }

    /**
     * Always-on VPN with connection blocking prevents pinning sockets to bike Wi-Fi (EPERM).
     * Offer a shortcut into system VPN settings; the user must disable the kill-switch or VPN.
     */
    private fun promptVpnKillSwitch() {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(R.string.main_vpn_title)
            .setMessage(R.string.main_vpn_body)
            .setPositiveButton(R.string.main_vpn_settings) { _, _ ->
                try {
                    startActivity(Intent("android.net.vpn.SETTINGS"))
                } catch (_: Exception) {
                    try {
                        startActivity(Intent(android.provider.Settings.ACTION_SETTINGS))
                    } catch (_: Exception) {
                        Toast.makeText(this, R.string.main_vpn_manual, Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton(R.string.main_dismiss, null)
            .setCancelable(true)
            .show()
    }

    /** Re-run the one-tap Connect for the saved bike (used after closing the rival app). */
    private fun reconnectSavedBike() {
        val saved = BikeMemory.lastQr(this) ?: return
        ProjectionHolder.projection = null
        ensureLocationPermission()
        startAaFlow(saved)
    }

    private fun bikeLabelText(): String {
        val name = BikeMemory.lastBikeName(this)
        return if (name != null) getString(R.string.main_paired, name)
        else getString(R.string.main_no_bike_paired)
    }

    /**
     * Join the bike Wi-Fi and start the PXC prober.
     *
     * When [gateOnAaSteady] is true (Android Auto path), the prober start is handed to [BikeLink],
     * which waits until AA video is also steady — so this Wi-Fi join can run in parallel with AA
     * boot. When false (mirror path), the prober starts as soon as Wi-Fi is bound.
     *
     * Uses applicationContext + the process-global prober (not this activity) so the hand-off
     * completes even if the activity is destroyed/recreated after it was armed.
     */
    private fun joinWifi(qr: QrData, gateOnAaSteady: Boolean) {
        if (!WifiGate.ensureEnabledOrPrompt(this)) return
        ConnectionState.set(Phase.JOINING_WIFI)
        val transport = AppSettings.transport(this)
        // Phone-hosts-hotspot (Zontes action=128 / no SoftAP pwd): dash joins the phone.
        if (qr.supportsPhoneHotspot && qr.pwd.isEmpty()) {
            joinPhoneHotspot(qr, gateOnAaSteady)
            return
        }
        // AUTO: P2P when the QR is P2P-only (incl. non-DIRECT SSIDs — join by MAC), or DIRECT-*.
        // SoftAP fallback remains in joinWifiP2p.onFailed for SoftAP-capable units.
        // Never force P2P when the QR is SoftAP-only (action bit3 clear) — Setup→P2P on those
        // bikes only burns 25s then falls back (Benelli TRK / bj* SSIDs in the field).
        val useP2p = when (transport) {
            WifiTransport.P2P -> qr.supportsP2p || !qr.supportsAp
            WifiTransport.AP -> false
            WifiTransport.AUTO ->
                (qr.supportsP2p && !qr.supportsAp) ||
                    (qr.ssid.startsWith("DIRECT-", ignoreCase = true) &&
                        (qr.supportsP2p || !qr.supportsAp))
        }
        // Per-bike memory refines AUTO only (an explicit P2P/AP setting is the rider's call): once a
        // transport has produced a live link for THIS bike, use it and skip the dead path. Some dashes
        // advertise DIRECT-* + SoftAP, so AUTO tries P2P first and burns the whole timeout on every
        // connect even when P2P never forms a group on this phone, while SoftAP connects in seconds.
        val remembered = if (transport == WifiTransport.AUTO) BikeMemory.winningTransport(this, qr.ssid) else null
        val effUseP2p = when {
            remembered == "AP" && qr.supportsAp -> false
            remembered == "P2P" && qr.supportsP2p -> true
            else -> useP2p
        }
        if (remembered != null && effUseP2p != useP2p) {
            log("→ transport memory: '$remembered' connected before for '${qr.ssid}' — using it, skipping the dead path")
        }
        if (transport == WifiTransport.P2P && !useP2p) {
            log(
                "→ Setup Wi‑Fi transport is P2P but QR is SoftAP-only " +
                    "(action=${qr.action} ssid=${qr.ssid}) — joining SoftAP instead",
            )
        }
        if (effUseP2p) {
            val isDirect = qr.ssid.startsWith("DIRECT-", ignoreCase = true)
            // P2P-only QRs with a SoftAP-style SSID but no MAC burn ~40s on MAC ERROR
            // (Voge-5G / ZT5G / etc.). Prefer SoftAP immediately when we have a password.
            if (!isDirect && qr.mac.isNullOrBlank() && qr.pwd.isNotEmpty()) {
                log(
                    "→ QR says P2P-only; SSID '${qr.ssid}' has no MAC — " +
                        "joining SoftAP first (skip Wi‑Fi Direct by MAC)",
                )
            } else {
                if (!isDirect) {
                    log(
                        "→ QR says P2P-only; SSID '${qr.ssid}' is not DIRECT-* — " +
                            "trying Wi‑Fi Direct by MAC (then SoftAP fallback)",
                    )
                }
                joinWifiP2p(qr, gateOnAaSteady)
                return
            }
        }
        BikeWifi.reuseOrJoin(
            context = applicationContext,
            ssid = qr.ssid,
            psk = qr.pwd,
            onAvailable = { network ->
                WifiGate.cancelNotification(applicationContext)
                // SoftAP got Wi-Fi up for this bike → remember it so AUTO skips P2P next time.
                BikeMemory.setWinningTransport(applicationContext, qr.ssid, "AP")
                if (gateOnAaSteady) {
                    LogBus.log("→ bike Wi-Fi bound (waiting for AA video to go steady)")
                    BikeLink.markWifiReady(network)
                } else {
                    // Map / Mirror: no AA gating — rebuild PXC immediately on the bound network.
                    ConnectionState.set(Phase.PXC_CONNECTING)
                    LogBus.log("→ Wi-Fi bound; starting EasyConn PXC flow …")
                    try {
                        (BikeLink.prober ?: prober).start(network ?: BikeWifi.currentNetwork)
                    } catch (e: Exception) {
                        LogBus.log("prober start failed: $e")
                    }
                }
            },
            onLost = { LogBus.log("bike network lost") },
            log = LogBus::log,
        )
    }

    /**
     * Dash is the Wi‑Fi client (Carbit `action=128`). Android cannot create a hotspot with the
     * dash SSID/password for us — show assist dialog, open tether settings, then poll for EasyConn.
     */
    private fun joinPhoneHotspot(qr: QrData, gateOnAaSteady: Boolean) {
        LogBus.log(
            "→ phone-hotspot mode (action=${qr.action} mac=${qr.mac}) — " +
                "assist dialog (app cannot create AP; set dash SSID/pwd in system hotspot)",
        )
        ConnectionState.set(Phase.JOINING_WIFI, getString(R.string.main_phone_hotspot_status))
        PhoneHotspotAssist.showSetupDialog(
            activity = this,
            qr = qr,
            onContinue = { startPhoneHotspotScan(gateOnAaSteady) },
            onCancel = {
                ConnectionState.set(Phase.ERROR, getString(R.string.main_phone_hotspot_cancelled))
            },
        )
    }

    /** Poll for tether iface (~45s) then NSD / subnet EasyConn scan. */
    private fun startPhoneHotspotScan(gateOnAaSteady: Boolean) {
        val creds = PhoneHotspotAssist.loadCreds(this)
        if (creds.ssid.isNotEmpty()) {
            Toast.makeText(
                this,
                getString(R.string.main_phone_hotspot_waiting_named, creds.ssid),
                Toast.LENGTH_LONG,
            ).show()
        } else {
            Toast.makeText(this, R.string.main_phone_hotspot_hint, Toast.LENGTH_LONG).show()
        }
        ConnectionState.set(Phase.JOINING_WIFI, getString(R.string.main_phone_hotspot_status))
        Thread({
            try {
                var subnets = emptyList<PhoneHotspotScan.Subnet>()
                val pollRounds = 30 // ~45s at 1.5s
                for (i in 0 until pollRounds) {
                    if (ConnectionState.phase == Phase.STOPPED) return@Thread
                    subnets = PhoneHotspotScan.tetheringSubnets()
                    if (subnets.isNotEmpty()) break
                    if (i == 0 || i % 5 == 0) {
                        LogBus.log(
                            "[HOTSPOT] waiting for tether interface… " +
                                "(${i + 1}/$pollRounds) set Android hotspot" +
                                creds.ssid.takeIf { it.isNotEmpty() }?.let { " SSID='$it'" }.orEmpty(),
                        )
                    }
                    try {
                        Thread.sleep(1_500)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                }
                if (subnets.isEmpty()) {
                    LogBus.log(
                        "[HOTSPOT] no tether interface after wait — open hotspot settings " +
                            "and set the dash SSID/password, then Connect again",
                    )
                    runOnUiThread {
                        ConnectionState.set(Phase.ERROR, getString(R.string.main_phone_hotspot_no_iface))
                        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                            .setTitle(R.string.main_phone_hotspot_dialog_title)
                            .setMessage(R.string.main_phone_hotspot_no_iface)
                            .setPositiveButton(R.string.main_phone_hotspot_open_settings) { _, _ ->
                                PhoneHotspotAssist.openHotspotSettings(this)
                            }
                            .setNegativeButton(android.R.string.ok, null)
                            .show()
                    }
                    return@Thread
                }
                val subnet = subnets.first()
                LogBus.log(
                    "[HOTSPOT] using ${subnet.interfaceName} " +
                        "${subnet.localAddress.hostAddress}/${subnet.prefixLength}",
                )
                // Prefer NSD first (works when multicast reaches the tether iface).
                val nsd = EasyConnDiscovery.discoverNsd(applicationContext, LogBus::log)
                val peer = nsd?.host
                    ?: PhoneHotspotScan.findEasyConnPeer(subnet, LogBus::log)
                if (peer == null) {
                    runOnUiThread {
                        ConnectionState.set(Phase.ERROR, getString(R.string.main_phone_hotspot_no_peer))
                        Toast.makeText(
                            this,
                            getString(R.string.main_phone_hotspot_no_peer),
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    return@Thread
                }
                val bindIp = subnet.localAddress
                runOnUiThread {
                    WifiGate.cancelNotification(applicationContext)
                    if (gateOnAaSteady) {
                        LogBus.log(
                            "→ hotspot peer ${peer.hostAddress} (waiting for AA); " +
                                "bind=${bindIp.hostAddress}",
                        )
                        BikeLink.markP2pReady(bindIp, peer)
                    } else {
                        ConnectionState.set(Phase.PXC_CONNECTING)
                        LogBus.log("→ hotspot peer ${peer.hostAddress}; starting EasyConn PXC …")
                        try {
                            (BikeLink.prober ?: prober).start(
                                network = null,
                                gatewayOverride = peer,
                                bindIpOverride = bindIp,
                            )
                        } catch (e: Exception) {
                            LogBus.log("prober start failed: $e")
                        }
                    }
                }
            } catch (e: Exception) {
                LogBus.log("[HOTSPOT] failed: $e")
                runOnUiThread {
                    ConnectionState.set(Phase.ERROR, "hotspot scan failed")
                }
            }
        }, "phone-hotspot-scan").apply { isDaemon = true }.start()
    }

    /** Wi‑Fi Direct Group Owner path (CL‑C450 / some DIRECT- SSIDs / Zontes MAC join). */
    private fun joinWifiP2p(qr: QrData, gateOnAaSteady: Boolean) {
        if (!WifiGate.ensureEnabledOrPrompt(this)) return
        LogBus.log("→ joining via Wi‑Fi Direct (P2P)")
        // How long to wait for a P2P group before failing over to SoftAP:
        //  - "P2P" remembered  → proven P2P device on this phone; give it the full window.
        //  - SoftAP advertised → a working fallback exists, so bail (12s) when P2P is hopeless
        //    (some phones ERROR on every join attempt in <1s but the group never forms).
        //  - otherwise (P2P-only) → full window; there is nothing to fall back to.
        val known = BikeMemory.winningTransport(this, qr.ssid)
        val p2pTimeout = when {
            known == "P2P" -> BikeWifiP2p.CONNECT_TIMEOUT_MS
            qr.supportsAp && qr.pwd.isNotEmpty() -> 12_000L
            else -> BikeWifiP2p.CONNECT_TIMEOUT_MS
        }
        BikeWifiP2p.connect(
            context = applicationContext,
            qr = qr,
            timeoutMs = p2pTimeout,
            onConnected = { bindIp, gatewayIp ->
                WifiGate.cancelNotification(applicationContext)
                // P2P actually formed a group for this bike → remember it (some DIRECT-* bikes need P2P).
                BikeMemory.setWinningTransport(applicationContext, qr.ssid, "P2P")
                if (gateOnAaSteady) {
                    LogBus.log("→ P2P bound (waiting for AA video); bike=${gatewayIp.hostAddress}")
                    BikeLink.markP2pReady(bindIp, gatewayIp)
                } else {
                    ConnectionState.set(Phase.PXC_CONNECTING)
                    LogBus.log("→ P2P bound; starting EasyConn PXC flow …")
                    try {
                        (BikeLink.prober ?: prober).start(
                            network = null,
                            gatewayOverride = gatewayIp,
                            bindIpOverride = bindIp,
                        )
                    } catch (e: Exception) {
                        LogBus.log("prober start failed: $e")
                    }
                }
            },
            onFailed = { reason ->
                if (qr.pwd.isEmpty() || qr.ssid.startsWith("PHONE-HOTSPOT", ignoreCase = true)) {
                    LogBus.log("P2P join failed: $reason — no SoftAP credentials to fall back to")
                    ConnectionState.set(Phase.ERROR, "Wi‑Fi Direct failed")
                    return@connect
                }
                LogBus.log("P2P join failed: $reason — falling back to AP join")
                if (!WifiGate.ensureEnabledOrNotify(applicationContext)) return@connect
                BikeWifi.join(
                    context = applicationContext,
                    ssid = qr.ssid,
                    psk = qr.pwd,
                    onAvailable = { network ->
                        WifiGate.cancelNotification(applicationContext)
                        // SoftAP fallback connected → remember AP so AUTO goes straight here next time.
                        BikeMemory.setWinningTransport(applicationContext, qr.ssid, "AP")
                        if (gateOnAaSteady) BikeLink.markWifiReady(network)
                        else {
                            ConnectionState.set(Phase.PXC_CONNECTING)
                            try {
                                (BikeLink.prober ?: prober).start(network)
                            } catch (e: Exception) {
                                LogBus.log("prober start failed: $e")
                            }
                        }
                    },
                    onLost = { LogBus.log("bike network lost") },
                    log = LogBus::log,
                )
            },
            log = LogBus::log,
        )
    }

    private fun runBleWakeUpThenProber() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this, arrayOf(
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_SCAN,
                ), 2,
            )
            // The user will need to tap Scan again after granting; keeping it simple for PoC.
            return
        }
        bleWakeUp?.stop()
        bleWakeUp = BleWakeUp(
            context = this,
            log = ::log,
            onUnlocked = {
                log("→ BLE wake-up OK; starting EasyConn prober …")
                try {
                    prober.start(BikeWifi.currentNetwork)
                } catch (e: Exception) {
                    log("prober start failed: $e")
                }
            },
            onFailed = { reason ->
                log("BLE wake-up failed: $reason — TCP probe likely useless, starting anyway")
                try {
                    prober.start(BikeWifi.currentNetwork)
                } catch (e: Exception) {
                    log("prober start failed: $e")
                }
            },
        ).also { it.start() }
    }

    private fun ensureLocationPermission() {
        // Some OEMs require fine location to associate via WifiNetworkSpecifier.
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), 1,
            )
        }
    }

    /**
     * Home search bar — two modes depending on what's on the bike:
     *  1) Our Map projected → Nominatim search on the dash ([DashRemote])
     *  2) Android Auto live → hand off to Google Maps (route should appear on the dash)
     *  3) Nothing projected → open Map hub search on the phone
     */
    private fun navigateToTyped() {
        val field = findViewById<android.widget.EditText>(R.id.et_destination)
        val dest = field.text?.toString()?.trim().orEmpty()
        if (dest.isEmpty()) {
            Toast.makeText(this, R.string.main_type_place, Toast.LENGTH_SHORT).show()
            return
        }
        (getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
            ?.hideSoftInputFromWindow(field.windowToken, 0)

        val aaLive = AaVideoBridge.pipeline != null
        val ourMapOnBike = GpxSession.active && DashRemote.isAvailable

        // 1) Our own map is on the bike — never send AA intents (would crash/steal Maps).
        if (ourMapOnBike && DashRemote.submit(dest)) {
            field.setText("")
            Toast.makeText(this, getString(R.string.main_searching_dash, dest), Toast.LENGTH_SHORT).show()
            return
        }
        // 2) Android Auto is live — resolve place then navigate (free-text google.navigation often
        //    crashes or won't let the rider pick a route on newer Maps / AA).
        if (aaLive && !GpxSession.active) {
            field.setText("")
            sendDestinationToAndroidAuto(dest)
            return
        }
        // Stale DashRemote with no map session: ignore and fall through.
        if (!aaLive && DashRemote.submit(dest)) {
            field.setText("")
            Toast.makeText(this, getString(R.string.main_searching_dash, dest), Toast.LENGTH_SHORT).show()
            return
        }
        // 3) Nothing projected → Map hub on the phone.
        GpxActivity.startSearch(this, dest)
    }

    /**
     * A suggestion picked in the Rides tab, the exact place: its card on the bike when our map is
     * there, straight to Google Maps when Android Auto is, else its card on the phone map.
     */
    private fun goToPicked(place: MapPlace) {
        val field = findViewById<android.widget.EditText>(R.id.et_destination)
        field.clearFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
            ?.hideSoftInputFromWindow(field.windowToken, 0)
        field.setText("")
        val aaLive = AaVideoBridge.pipeline != null
        when {
            GpxSession.active && DashRemote.isAvailable && DashRemote.submitPlace(place) ->
                Toast.makeText(this, getString(R.string.main_searching_dash, place.name), Toast.LENGTH_SHORT).show()
            aaLive && !GpxSession.active -> {
                Toast.makeText(this, getString(R.string.main_sent_aa, place.name), Toast.LENGTH_SHORT).show()
                if (!NavLauncher.navigate(this, place.name, ::log)) {
                    NavLauncher.navigateLatLon(this, place.lat, place.lon, place.name, log = ::log)
                }
            }
            else -> GpxActivity.startPlace(this, place)
        }
    }

    /**
     * Look up [dest] (location-biased when possible), then fire Google Maps navigation with
     * lat/lng so Android Auto gets a clean destination instead of an ambiguous free-text query.
     */
    private fun sendDestinationToAndroidAuto(dest: String) {
        Toast.makeText(this, getString(R.string.main_sent_aa, dest), Toast.LENGTH_SHORT).show()
        log("[search] AA: looking up \"$dest\"…")
        val near = lastKnownLatLon()
        NominatimSearch.searchAsync(
            query = dest,
            nearLat = near?.first,
            nearLon = near?.second,
            onResult = { places ->
                runOnUiThread {
                    val best = places.firstOrNull()
                    if (best != null) {
                        // Prefer the place name (city) so Maps starts guidance to that place;
                        // bare lat/lon with a "(label)" suffix was opening Maps with an empty search.
                        val place = best.name.ifBlank { dest }
                        log("[search] AA: resolved → $place (${best.lat},${best.lon})")
                        if (!NavLauncher.navigate(this, place, ::log)) {
                            NavLauncher.navigateLatLon(this, best.lat, best.lon, place, log = ::log)
                        }
                    } else {
                        log("[search] AA: no geocode hit — free-text navigate \"$dest\"")
                        NavLauncher.navigate(this, dest, ::log)
                    }
                }
            },
            onError = { err ->
                runOnUiThread {
                    log("[search] AA: geocode failed ($err) — free-text navigate \"$dest\"")
                    NavLauncher.navigate(this, dest, ::log)
                }
            },
        )
    }

    private fun lastKnownLatLon(): Pair<Double, Double>? {
        return try {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION)
                != PackageManager.PERMISSION_GRANTED
            ) {
                return null
            }
            val lm = getSystemService(LOCATION_SERVICE) as android.location.LocationManager
            val loc = lm.getLastKnownLocation(android.location.LocationManager.GPS_PROVIDER)
                ?: lm.getLastKnownLocation(android.location.LocationManager.NETWORK_PROVIDER)
            if (loc != null) loc.latitude to loc.longitude else null
        } catch (_: Exception) {
            null
        }
    }

    private fun stopEverything() {
        log("→ stopping everything (Android Auto + bike)")
        try { if (::prober.isInitialized && prober !== BikeLink.prober) prober.stop() } catch (e: Exception) {
            log("prober stop: $e")
        }
        try { bleWakeUp?.stop() } catch (_: Exception) {}
        bleWakeUp = null
        BikeLink.stopProjection(this, ::log)
    }

    /**
     * Map button always opens the Hub — pick free ride / route / search / offline there.
     * Starting a ride projects to the bike (no AA); a "See map on phone" button covers
     * off-bike navigation (e.g. walking back to a parked bike).
     */
    private fun onMapPressed() {
        // Don't carry a killed Campina/etc. NAV_TO into the hub → phone map.
        if (ConnectionState.phase != Phase.STREAMING && ConnectionState.phase != Phase.MIRRORING) {
            GpxSession.abandonStaleNavigation("map hub")
        }
        log("→ Map: open Hub")
        GpxActivity.start(this)
    }

    /**
     * Mirror button: if already projecting, arm screen capture and re-link as mirror;
     * otherwise start mirror flow (consent then connect).
     */
    private fun onMirrorPressed() {
        // parsec82 TRK 702 X (2026-07-30): tapping Mirror again while frames were still flowing
        // tore down a live PXC session (freeze → second tap recovery). Ignore duplicate taps
        // when mirroring and we sent a frame recently; allow retry when stalled/frozen.
        val mirroring =
            ConnectionState.phase == Phase.MIRRORING || ConnectionState.phase == Phase.RECONNECTING
        val ms = BikeLink.prober?.msSinceLastFrame() ?: Long.MAX_VALUE
        if (mirroring && ms < 15_000L) {
            log("→ Mirror: already mirroring (last frame ${ms}ms ago) — ignore duplicate tap")
            Toast.makeText(this, R.string.main_already_mirroring, Toast.LENGTH_SHORT).show()
            return
        }
        // Nothing to show the screen on yet: add the bike first, rather than ask to share the screen.
        if (BikeMemory.lastQr(this) == null && !mirroring && ConnectionState.phase != Phase.STREAMING) {
            Toast.makeText(this, R.string.mirror_need_bike, Toast.LENGTH_LONG).show()
            startAaScan()
            return
        }
        log("→ Mirror: cast phone screen to dash")
        pendingAaStart = false
        MirrorOrientationLock.apply(this)
        ensureLocationPermission()
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val intent = if (Build.VERSION.SDK_INT >= 34) {
                mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForUserChoice())
            } else {
                Toast.makeText(
                    this,
                    R.string.mirror_whole_screen,
                    Toast.LENGTH_LONG,
                ).show()
                mpm.createScreenCaptureIntent()
            }
            projectionLauncher.launch(intent)
        } catch (e: Exception) {
            log("mirror start failed ($e)")
        }
    }

    private fun shareLog() {
        try {
            CrashGuard.persistSession(this)
            val dir = File(cacheDir, "logs").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val file = File(dir, "opencfmoto-$stamp.log")
            file.writeText(LogBus.snapshot())
            val uris = ArrayList<Uri>()
            uris.add(FileProvider.getUriForFile(this, "$packageName.fileprovider", file))

            val crash = CrashGuard.crashFile(this)
            if (crash.exists() && crash.length() > 0L) {
                uris.add(FileProvider.getUriForFile(this, "$packageName.fileprovider", crash))
                log("attaching crash report: ${crash.name} (${crash.length()} bytes)")
            }

            // Attach any diagnostic H.264 dumps (VideoPipeline writes these to <externalFiles>/video).
            val videoDir = File(getExternalFilesDir(null), "video")
            val dumps = videoDir.listFiles { f -> f.name.endsWith(".h264") }?.sortedBy { it.name } ?: emptyList()
            for (d in dumps) {
                uris.add(FileProvider.getUriForFile(this, "$packageName.fileprovider", d))
                log("attaching video dump: ${d.name} (${d.length()} bytes)")
            }

            val send = Intent(if (uris.size > 1) Intent.ACTION_SEND_MULTIPLE else Intent.ACTION_SEND).apply {
                type = if (uris.size > 1) "*/*" else "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "opencfmoto log $stamp")
                if (uris.size > 1) putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                else putExtra(Intent.EXTRA_STREAM, uris[0])
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, getString(R.string.main_share_log_chooser)))
            log("log saved: ${file.absolutePath} (${file.length()} bytes)")
        } catch (e: Exception) {
            log("share failed: $e")
        }
    }

    private fun maybeCheckUpdate() {
        Thread {
            val release = try {
                UpdateChecker.check(this, manual = false)
            } catch (_: Exception) {
                null
            } ?: return@Thread
            runOnUiThread { showUpdateDialog(release) }
        }.start()
    }

    private fun checkUpdateManual() {
        Toast.makeText(this, R.string.main_checking_update, Toast.LENGTH_SHORT).show()
        Thread {
            val release = UpdateChecker.check(this, manual = true)
            runOnUiThread {
                if (release == null) {
                    Toast.makeText(this, R.string.main_up_to_date, Toast.LENGTH_SHORT).show()
                } else {
                    showUpdateDialog(release)
                }
            }
        }.start()
    }

    private fun showUpdateDialog(release: UpdateChecker.Release) {
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.main_update_title, release.version))
            .setMessage(ReleaseNotes.toSpanned(release.notes))
            .setPositiveButton(R.string.main_update_download) { _, _ ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.downloadUrl)))
                } catch (_: Exception) {
                    Toast.makeText(this, R.string.main_download_failed, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.main_update_skip) { _, _ -> UpdateChecker.skip(this, release.version) }
            .setNeutralButton(R.string.ob_later, null)
            .show()
        // Headings/bullets/bold come from [ReleaseNotes]; make markdown links tappable too.
        dialog.findViewById<TextView>(android.R.id.message)?.movementMethod =
            LinkMovementMethod.getInstance()
    }

    private fun reportProblem() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val problem = android.widget.EditText(this).apply {
            hint = context.getString(R.string.main_report_hint_problem)
            minLines = 3
            setPadding(pad, pad, pad, pad)
        }
        val model = android.widget.EditText(this).apply {
            hint = context.getString(R.string.main_report_hint_bike_model)
            setText(BikeMemory.lastBikeName(this@MainActivity).orEmpty())
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        val year = android.widget.EditText(this).apply {
            hint = context.getString(R.string.main_report_hint_year)
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(problem)
            addView(model)
            addView(year)
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.main_report_a_problem)
            .setMessage(R.string.main_report_problem_message)
            .setView(box)
            .setPositiveButton(R.string.main_share) { _, _ ->
                shareProblemReport(
                    problem.text.toString(),
                    model.text.toString(),
                    year.text.toString(),
                )
            }
            .setNegativeButton(R.string.dash_cancel, null)
            .show()
    }

    private fun shareProblemReport(problem: String, model: String, year: String) {
        try {
            val diagnostics = buildString {
                appendLine(
                    "app=${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) " +
                        "git=${BuildConfig.GIT_HASH}",
                )
                appendLine("profile=${BikeProfileHolder.active.name}")
                appendLine("override=${BikeProfileHolder.profileOverride}")
                appendLine("transport=${AppSettings.transport(this@MainActivity).label}")
                appendLine("margins=${ScreenMargins.summary()}")
                appendLine("forceNonTouch=${BikeProfileHolder.forceNonTouch}")
                appendLine("forceTouch=${BikeProfileHolder.forceTouch}")
                appendLine("ssid=${BikeMemory.lastQr(this@MainActivity)?.ssid ?: "—"}")
                appendLine("phase=${ConnectionState.phase} ${ConnectionState.detail}")
            }
            val text = ProblemReport.file(
                problem = problem.ifBlank { "(not specified)" },
                model = model,
                year = year,
                diagnostics = diagnostics,
                log = LogBus.snapshot(),
            )
            val dir = File(cacheDir, "logs").apply { mkdirs() }
            val file = File(dir, "cfliberty-report.txt")
            file.writeText(text)
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, ProblemReport.subject(model, BuildConfig.VERSION_NAME))
                putExtra(Intent.EXTRA_TEXT, ProblemReport.body(problem, model, year, diagnostics))
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, getString(R.string.main_share_problem_report)))
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.main_share_report_failed, e.toString()), Toast.LENGTH_LONG).show()
        }
    }

    private fun log(msg: String) = LogBus.log(msg)

    /** After screen-capture consent: connect using saved bike or scan. */
    private fun startMirrorLink() {
        val saved = BikeMemory.lastQr(this)
        if (saved != null) {
            log("→ Mirror: reusing saved bike '${BikeMemory.lastBikeName(this)}'")
            // Drop AA / Map / old PXC; keep the MediaProjection token we just armed.
            tearDownForModeSwitch(clearMap = true, clearMirror = false)
            applyProfile(saved)
            MirrorOrientationLock.apply(this)
            ConnectionState.set(Phase.MIRRORING, BikeMemory.lastBikeName(this) ?: saved.ssid)
            joinWifi(saved, gateOnAaSteady = false)
            // Single-app MediaProjection only emits while the shared app is visible. Leaving this
            // Activity on top → capture visible=false → black dash / framesSent=0.
            moveTaskToBack(true)
            Toast.makeText(
                this,
                getString(R.string.main_mirror_leave_shared_app),
                Toast.LENGTH_LONG,
            ).show()
        } else {
            log("→ Mirror: scan the dash QR…")
            scanLauncher.launch(Intent(this, QrScanActivity::class.java))
        }
    }

    /**
     * Map / GPX session ready.
     * Always hard-switches: stop previous projection, reopen PXC with Map video (keep Wi‑Fi).
     * Phone Dash preview only when not sending to the bike.
     */
    private fun beginGpxProjection() {
        if (!GpxSession.active) {
            log("→ Map: nothing prepared — open Map / GPX first")
            GpxActivity.start(this)
            return
        }
        pendingAaStart = false
        ensureLocationPermission()
        val live = ConnectionState.phase == Phase.STREAMING ||
            ConnectionState.phase == Phase.MIRRORING ||
            ConnectionState.phase == Phase.RECONNECTING ||
            ConnectionState.phase == Phase.PXC_CONNECTING ||
            ConnectionState.phase == Phase.STARTING_AA ||
            ConnectionState.phase == Phase.AA_VIDEO_LIVE ||
            ConnectionState.phase == Phase.JOINING_WIFI
        val wantBike = intent?.getBooleanExtra(EXTRA_GPX_TO_BIKE, false) == true || live
        if (wantBike) intent?.removeExtra(EXTRA_GPX_TO_BIKE)
        val saved = BikeMemory.lastQr(this)
        if (wantBike && saved != null) {
            log(
                "→ Map: ${GpxSession.mode} '${GpxSession.trackName}' → " +
                    "'${BikeMemory.lastBikeName(this)}' (hard switch)",
            )
            // Stop AA / mirror / old sockets, keep Wi‑Fi + GpxSession, then fresh PXC.
            tearDownForModeSwitch(clearMap = false, clearMirror = true)
            applyProfile(saved)
            ConnectionState.set(Phase.MIRRORING, BikeMemory.lastBikeName(this) ?: saved.ssid)
            joinWifi(saved, gateOnAaSteady = false)
            return
        }
        log("→ Map: phone Dash preview (${GpxSession.mode} '${GpxSession.trackName}')")
        HudViewActivity.startGpxPreview(this)
    }

    companion object {
        const val EXTRA_START_GPX = "start_gpx"
        /** Set by [OnboardingActivity] when the rider chose to scan the dash QR right away. */
        const val EXTRA_START_SCAN = "start_scan"
        const val EXTRA_BT_TRIGGER = "bt_trigger"
        /** When set with [EXTRA_START_GPX], join the bike even if not already live. */
        const val EXTRA_GPX_TO_BIKE = "gpx_to_bike"
        private const val REQ_BT_FOR_AA = 4
        /** Saved bottom-tab selection across recreation. */
        /** The bike in drawable/hero_bike. */
        private const val DEFAULT_MODEL = "450 SR-S"
        private const val STATE_TAB = "tab"
        /** Latched once an auto-connect attempt actually starts, so it fires only once per process. */
        @Volatile private var autoConnectStarted = false
        /** So the "idle/not-in-range" reason is logged once, not on every onResume retry. */
        @Volatile private var autoConnectSkipLogged = false
    }
}
