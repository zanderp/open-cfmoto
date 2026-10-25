// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton

/** Copyright, license, credits, and project links. */
class AboutActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableLightEdgeToEdge()
        setContentView(R.layout.activity_about)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.about_root)) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }

        findViewById<TextView>(R.id.about_version).text =
            getString(R.string.about_version_fmt, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)

        findViewById<MaterialButton>(R.id.btn_about_website).setOnClickListener {
            openUrl(URL_WEBSITE)
        }
        findViewById<MaterialButton>(R.id.btn_about_github).setOnClickListener {
            openUrl(URL_GITHUB)
        }
        findViewById<MaterialButton>(R.id.btn_about_discord).setOnClickListener {
            openUrl(URL_DISCORD)
        }
        findViewById<MaterialButton>(R.id.btn_about_kofi).setOnClickListener {
            openUrl(URL_KOFI)
        }
        findViewById<MaterialButton>(R.id.btn_about_license).setOnClickListener {
            openUrl(URL_NOTICE)
        }
        findViewById<View>(R.id.about_back).setOnClickListener {
            it.navHaptic()
            finish()
        }
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            Toast.makeText(this, R.string.about_link_failed, Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        private const val URL_WEBSITE = "https://alexandru.rocks"
        private const val URL_GITHUB = "https://github.com/titi21player/cf-liberty"
        private const val URL_DISCORD = "https://discord.gg/KNTjJhmFZ6"
        const val URL_KOFI = "https://ko-fi.com/alexandrupopa"
        private const val URL_NOTICE =
            "https://github.com/titi21player/cf-liberty/blob/main/NOTICE"

        fun start(ctx: Context) {
            ctx.startActivity(Intent(ctx, AboutActivity::class.java))
        }
    }
}
