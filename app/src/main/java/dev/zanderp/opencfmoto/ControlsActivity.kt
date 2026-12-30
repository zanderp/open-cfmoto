// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import dev.zanderp.opencfmoto.aa.AaInput

/**
 * On-screen way to drive Android Auto without touching the dash: a "Navigate to…" box, an on-screen
 * D-pad + rotary knob (forwarded over the AAP INPUT channel via [AaVideoBridge.keySink]/[scrollSink]),
 * and the toggle + entry point for handlebar-button control ([MediaButtonBridge]/[ButtonMappingActivity]).
 *
 * Fullscreen pad mode expands the pad for gloved use while riding and holds [FLAG_KEEP_SCREEN_ON]
 * so the phone doesn't dim or lock mid-ride.
 */
class ControlsActivity : AppCompatActivity() {

    private var volumeSeek: SeekBar? = null
    private var volumeValue: TextView? = null
    private var syncingVolumeUi = false
    private var padFullscreen = false
    private lateinit var insetsController: WindowInsetsControllerCompat
    private lateinit var btnPadFullscreen: ImageButton

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableLightEdgeToEdge()
        setContentView(R.layout.activity_controls)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.controls_root)) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }

        insetsController = WindowInsetsControllerCompat(window, findViewById(R.id.controls_root)).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (padFullscreen) setPadFullscreen(false) else finish()
            }
        })

        findViewById<View>(R.id.ctl_back).setOnClickListener {
            it.navHaptic()
            finish()
        }
        // Pill icons are set here, like the other library (res-auto) attributes in this app.
        findViewById<MaterialButton>(R.id.btn_back).setIconResource(R.drawable.ic_back_arrow)
        findViewById<MaterialButton>(R.id.btn_home).setIconResource(R.drawable.ic_home)
        findViewById<MaterialButton>(R.id.btn_assistant).setIconResource(R.drawable.ic_mic)

        // Navigate-to box.
        val nav = findViewById<EditText>(R.id.et_nav)
        findViewById<MaterialButton>(R.id.btn_nav_go).setOnClickListener {
            val dest = nav.text?.toString()?.trim().orEmpty()
            if (dest.isEmpty()) {
                Toast.makeText(this, R.string.ctl_type_destination, Toast.LENGTH_SHORT).show()
            } else {
                NavLauncher.navigate(this, dest, LogBus::log)
            }
        }

        // Volume slider — above the pad so riders can still set media/nav loudness when the bike's
        // ▲/▼ are hijacked for Android Auto navigation.
        volumeSeek = findViewById(R.id.seek_volume)
        volumeValue = findViewById(R.id.tv_volume_value)
        volumeSeek?.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                volumeValue?.text = progress.toString()
                if (!fromUser || syncingVolumeUi) return
                MediaButtonBridge.setVolume(this@ControlsActivity, progress)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar) {}
            override fun onStopTrackingTouch(seekBar: SeekBar) {}
        })
        syncVolumeUi()

        // On-screen pad.
        btnPadFullscreen = findViewById(R.id.btn_pad_fullscreen)
        btnPadFullscreen.setOnClickListener { setPadFullscreen(!padFullscreen) }
        findViewById<View>(R.id.btn_knob_back).setOnClickListener { scroll(-1) }
        findViewById<View>(R.id.btn_knob_fwd).setOnClickListener { scroll(+1) }
        findViewById<View>(R.id.btn_dpad_up).setOnClickListener { key(AaInput.KEY_UP) }
        findViewById<View>(R.id.btn_dpad_down).setOnClickListener { key(AaInput.KEY_DOWN) }
        findViewById<View>(R.id.btn_dpad_left).setOnClickListener { key(AaInput.KEY_LEFT) }
        findViewById<View>(R.id.btn_dpad_right).setOnClickListener { key(AaInput.KEY_RIGHT) }
        findViewById<View>(R.id.btn_select).setOnClickListener { key(AaInput.KEY_ENTER) }
        findViewById<View>(R.id.btn_back).setOnClickListener { key(AaInput.KEY_BACK) }
        findViewById<View>(R.id.btn_home).setOnClickListener { key(AaInput.KEY_HOME) }
        findViewById<View>(R.id.btn_assistant).setOnClickListener {
            ensureMicPermission()
            key(AaInput.KEY_ASSISTANT)
        }

        // Touchscreen dashes (800MT, 1000 MT-X) run Android Auto's touch UI, which has no focus
        // cursor for a rotary knob to move — so handlebar-button navigation can't work there and only
        // costs the rider their music. Warn, and let them just tap the dash. The live profile is
        // authoritative once connected; otherwise fall back to what the last connect remembered.
        AppSettings.applyToHolder(this)
        val live = BikeProfileHolder.active
        val touchDash: Boolean? = if (live !== BikeProfiles.legacy) {
            DashMemory.setLastDashTouch(this, BikeProfileHolder.advertisesScreenTouch)
            BikeProfileHolder.advertisesScreenTouch
        } else {
            DashMemory.lastDashTouch(this)
        }
        if (touchDash == true) {
            findViewById<View>(R.id.tv_touch_hint).visibility = View.VISIBLE
        }

        // Handlebar-button mode toggle (live-applied if the bridge is running).
        val sw = findViewById<MaterialSwitch>(R.id.switch_control_aa)
        sw.isChecked = ButtonMode.isControlAa(this)
        sw.setOnCheckedChangeListener { _, checked ->
            ButtonMode.set(this, checked)
            MediaButtonBridge.instance?.setCaptureActive(checked)
            LogBus.log("→ handlebar buttons ${if (checked) "control Android Auto" else "control media"}")
            if (checked) ensureMicPermission()
        }

        findViewById<MaterialButton>(R.id.btn_customize).setOnClickListener {
            startActivity(Intent(this, ButtonMappingActivity::class.java))
        }

        // Map theme (Maps day/night) — applies live to any running AA session.
        findViewById<MaterialButton>(R.id.theme_auto).setOnClickListener { setMapTheme(MapTheme.AUTO) }
        findViewById<MaterialButton>(R.id.theme_day).setOnClickListener { setMapTheme(MapTheme.DAY) }
        findViewById<MaterialButton>(R.id.theme_night).setOnClickListener { setMapTheme(MapTheme.NIGHT) }
        highlightTheme(NightPrefs.theme(this))
    }

    override fun onResume() {
        super.onResume()
        syncVolumeUi()
    }

    /**
     * Driving mode: pad fills the screen, system bars hide, and [FLAG_KEEP_SCREEN_ON] stops the
     * phone from dimming/locking while the pad is up. Back exits fullscreen first.
     */
    private fun setPadFullscreen(on: Boolean) {
        padFullscreen = on
        val hide = if (on) View.GONE else View.VISIBLE
        for (id in FULLSCREEN_HIDDEN_IDS) findViewById<View>(id).visibility = hide

        // The remote card takes the whole screen…
        val content = findViewById<LinearLayout>(R.id.controls_content)
        content.layoutParams = content.layoutParams.apply {
            height = if (on) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT
        }
        val pad = findViewById<View>(R.id.card_pad)
        val padLp = pad.layoutParams as LinearLayout.LayoutParams
        padLp.height = if (on) 0 else ViewGroup.LayoutParams.WRAP_CONTENT
        padLp.weight = if (on) 1f else 0f
        pad.layoutParams = padLp

        // …and the D-pad grows so it's easy to hit with gloves while riding.
        val metrics = resources.displayMetrics
        val side = if (on) (minOf(metrics.widthPixels, metrics.heightPixels) * 0.62f).toInt() else dp(208)
        resize(R.id.pad_dpad, side)
        for (id in DPAD_KEY_IDS) resize(id, dp(if (on) 84 else 60))
        resize(R.id.btn_select, dp(if (on) 104 else 76))

        btnPadFullscreen.setImageResource(if (on) R.drawable.ic_fullscreen_exit else R.drawable.ic_fullscreen)
        btnPadFullscreen.contentDescription =
            getString(if (on) R.string.ctl_exit_fullscreen else R.string.ctl_fullscreen)

        if (on) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            insetsController.hide(WindowInsetsCompat.Type.systemBars())
            Toast.makeText(this, R.string.ctl_fullscreen_hint, Toast.LENGTH_SHORT).show()
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            insetsController.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun resize(id: Int, size: Int) {
        val view = findViewById<View>(id)
        view.layoutParams = view.layoutParams.apply {
            width = size
            height = size
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /** Match the SeekBar to the live music stream (and bridge pin, when capturing). */
    private fun syncVolumeUi() {
        val seek = volumeSeek ?: return
        val (now, max) = MediaButtonBridge.volumeLevels(this)
        syncingVolumeUi = true
        try {
            if (seek.max != max) seek.max = max
            seek.progress = now
            volumeValue?.text = now.toString()
        } finally {
            syncingVolumeUi = false
        }
    }

    private fun setMapTheme(theme: MapTheme) {
        NightPrefs.setTheme(this, theme)
        AaVideoBridge.nightSink?.invoke(NightPrefs.isNightNow(this))
        highlightTheme(theme)
        Toast.makeText(this, getString(R.string.setup_toast_map_theme, getString(theme.labelRes)), Toast.LENGTH_SHORT).show()
    }

    /** Paint the selected segment in brand color; the rest stay neutral tonal. */
    private fun highlightTheme(selected: MapTheme) {
        val onColor = ContextCompat.getColor(this, R.color.ink)
        val onText = ContextCompat.getColor(this, R.color.on_ink)
        val offColor = ContextCompat.getColor(this, R.color.surface_high)
        val offText = ContextCompat.getColor(this, R.color.text_primary)
        val pairs = listOf(
            R.id.theme_auto to MapTheme.AUTO,
            R.id.theme_day to MapTheme.DAY,
            R.id.theme_night to MapTheme.NIGHT,
        )
        for ((id, theme) in pairs) {
            val btn = findViewById<MaterialButton>(id)
            val on = theme == selected
            btn.backgroundTintList = android.content.res.ColorStateList.valueOf(if (on) onColor else offColor)
            btn.setTextColor(if (on) onText else offText)
        }
    }

    private fun key(code: Int) {
        val map = MapInputBridge.keySink
        if (map != null) {
            map(code)
            return
        }
        val sink = AaVideoBridge.keySink
        if (sink == null) {
            Toast.makeText(this, R.string.ctl_start_first, Toast.LENGTH_SHORT).show()
        } else {
            sink(code)
        }
    }

    private fun scroll(delta: Int) {
        val map = MapInputBridge.scrollSink
        if (map != null) {
            map(delta)
            return
        }
        val sink = AaVideoBridge.scrollSink
        if (sink == null) {
            Toast.makeText(this, R.string.ctl_start_first, Toast.LENGTH_SHORT).show()
        } else {
            sink(delta)
        }
    }

    /** The Assistant needs the mic to hear you — ask for it the first time voice is used. */
    private fun ensureMicPermission() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
        }
    }

    companion object {
        private const val REQ_MIC = 71
        private val DPAD_KEY_IDS = intArrayOf(
            R.id.btn_dpad_up, R.id.btn_dpad_down, R.id.btn_dpad_left, R.id.btn_dpad_right,
        )
        /** Everything but the remote itself, hidden in full-screen pad mode. */
        private val FULLSCREEN_HIDDEN_IDS = intArrayOf(
            R.id.controls_header, R.id.pad_intro, R.id.volume_block,
            R.id.ctl_handlebar_label, R.id.card_handlebar,
        )
    }
}
