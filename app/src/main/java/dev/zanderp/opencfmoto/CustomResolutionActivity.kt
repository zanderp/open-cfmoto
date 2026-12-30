// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton

/**
 * Match-panel-aspect page: Android Auto reflows to the dash panel's aspect via AAP margins, then the
 * compositor crops to the usable area. Default is Auto (learned panel size / profile); Manual lets
 * the rider type a size; Off restores letterbox/crop. Saved as the rider goes (choice on tap, size
 * fields on leaving the page); applies on the next connect.
 */
class CustomResolutionActivity : AppCompatActivity() {

    private var mode = MatchAspectMode.AUTO

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableLightEdgeToEdge()
        setContentView(R.layout.activity_custom_resolution)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.custom_res_root)) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }

        mode = VideoPrefs.matchAspectMode(this)
        val (mw, mh) = VideoPrefs.aspectTarget(this)
        findViewById<EditText>(R.id.match_w).setText(mw.toString())
        findViewById<EditText>(R.id.match_h).setText(mh.toString())

        findViewById<MaterialButton>(R.id.match_auto).setOnClickListener {
            mode = MatchAspectMode.AUTO
            save()
            refresh()
        }
        findViewById<MaterialButton>(R.id.match_off).setOnClickListener {
            mode = MatchAspectMode.OFF
            save()
            refresh()
        }
        findViewById<MaterialButton>(R.id.match_manual).setOnClickListener {
            mode = MatchAspectMode.MANUAL
            save()
            refresh()
        }
        findViewById<View>(R.id.custom_res_back).setOnClickListener {
            it.navHaptic()
            finish()
        }

        listOf(R.id.match_w, R.id.match_h).forEach { id ->
            findViewById<EditText>(id).addTextChangedListener(SimpleWatcher { refreshMatchNote() })
        }
        refresh()
    }

    override fun onPause() {
        super.onPause()
        save()
    }

    private fun readInt(id: Int, def: Int): Int =
        findViewById<EditText>(id).text.toString().trim().toIntOrNull() ?: def

    private fun save() {
        val (mw0, mh0) = VideoPrefs.aspectTarget(this)
        val w = readInt(R.id.match_w, mw0)
        val h = readInt(R.id.match_h, mh0)
        // Leaving the page untouched writes nothing, so the size keeps following the detected panel.
        if (mode == VideoPrefs.matchAspectMode(this) && w == mw0 && h == mh0) return
        VideoPrefs.setMatchAspect(this, mode, w, h)
    }

    private fun refresh() {
        highlight(
            mode,
            R.id.match_auto to MatchAspectMode.AUTO,
            R.id.match_off to MatchAspectMode.OFF,
            R.id.match_manual to MatchAspectMode.MANUAL,
        )
        val manualRow = findViewById<View>(R.id.match_size_row)
        manualRow.visibility = if (mode == MatchAspectMode.MANUAL) View.VISIBLE else View.GONE
        refreshMatchNote()
    }

    /** Show detected panel + the margins/usable size for the current AA coded resolution. */
    private fun refreshMatchNote() {
        val detected = VideoPrefs.detectedPanelSize(this)
        val detectedNote = if (detected != null) {
            getString(R.string.res_detected_panel, detected.first, detected.second)
        } else {
            getString(R.string.res_no_panel_size_yet)
        }

        val coded = VideoPrefs.resolution(this).spec ?: BikeProfileHolder.aaVideo
        val panel = when (mode) {
            MatchAspectMode.OFF -> null
            MatchAspectMode.AUTO -> detected
            MatchAspectMode.MANUAL -> {
                val (mw0, mh0) = VideoPrefs.aspectTarget(this)
                readInt(R.id.match_w, mw0) to readInt(R.id.match_h, mh0)
            }
        }
        val marginNote = if (panel == null) {
            if (mode == MatchAspectMode.OFF) {
                getString(R.string.res_match_aspect_off_note)
            } else {
                getString(R.string.res_no_margins_until_panel)
            }
        } else {
            val m = AaMargins.forAspect(coded, panel.first, panel.second)
            val uw = coded.width - m.marginW
            val uh = coded.height - m.marginH
            if (!m.any) {
                getString(R.string.res_aa_matches_panel, coded.width, coded.height)
            } else {
                getString(
                    R.string.res_aa_coded_margins,
                    coded.width,
                    coded.height,
                    m.marginW,
                    m.marginH,
                    uw,
                    uh,
                    "%.3f".format(uw.toDouble() / uh),
                )
            }
        }
        findViewById<TextView>(R.id.match_note).text = "$detectedNote\n$marginNote"
    }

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

    private class SimpleWatcher(val onChange: () -> Unit) : android.text.TextWatcher {
        override fun afterTextChanged(s: android.text.Editable?) = onChange()
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
    }

    companion object {
        fun start(ctx: Context) {
            ctx.startActivity(Intent(ctx, CustomResolutionActivity::class.java))
        }
    }
}
