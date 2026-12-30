// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Outline
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File

/**
 * The garage: manage every remembered motorcycle. Pick the active bike (one-tap Connect uses it),
 * rename it, give it a photo, or remove it. Each bike carries its own projection + button settings
 * (see [BikeScope]); switching the active bike here switches those too.
 */
class GarageActivity : AppCompatActivity() {

    private lateinit var container: LinearLayout
    private lateinit var empty: View

    /** The bike a pending photo pick is for (photo picker is async). */
    private var photoTargetRaw: String? = null

    private val scanLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val raw = result.data?.getStringExtra(QrScanActivity.RESULT_QR)
        if (result.resultCode != RESULT_OK || raw == null) return@registerForActivityResult
        val qr = QrData.parse(raw)
        if (qr == null) {
            Toast.makeText(this, R.string.main_invalid_qr, Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        BikeMemory.save(this, raw, qr)
        Toast.makeText(this, getString(R.string.garage_added, BikeMemory.lastBikeName(this).orEmpty()), Toast.LENGTH_SHORT).show()
        refresh()
    }

    private val photoLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        val raw = photoTargetRaw ?: return@registerForActivityResult
        photoTargetRaw = null
        if (uri == null) return@registerForActivityResult
        val before = BikeMemory.devices(this).firstOrNull { it.raw == raw }?.photoPath
        val path = importPhoto(uri, raw)
        if (path != null) {
            if (before != path) deletePhotoFile(before)
            BikeMemory.setPhoto(this, raw, path)
            refresh()
        } else {
            Toast.makeText(this, R.string.garage_image_failed, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableLightEdgeToEdge()
        setContentView(R.layout.activity_garage)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.garage_root)) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }
        container = findViewById(R.id.garage_container)
        empty = findViewById(R.id.garage_empty)
        findViewById<View>(R.id.garage_back).setOnClickListener {
            it.navHaptic()
            finish()
        }
        findViewById<MaterialButton>(R.id.garage_scan).apply {
            setIconResource(R.drawable.ic_qr)
            setOnClickListener {
                scanLauncher.launch(Intent(this@GarageActivity, QrScanActivity::class.java))
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        container.removeAllViews()
        val bikes = BikeMemory.devices(this)
        val selected = BikeMemory.selected(this)
        val none = bikes.isEmpty()
        empty.visibility = if (none) View.VISIBLE else View.GONE
        findViewById<View>(R.id.garage_intro).visibility = if (none) View.GONE else View.VISIBLE
        findViewById<View>(R.id.garage_list).visibility = if (none) View.GONE else View.VISIBLE
        for (bike in bikes) container.addView(buildCard(bike, bike.raw == selected?.raw))
    }

    /** One bike: rounded photo (or silhouette), name, and whether it's the active one. */
    private fun buildCard(bike: SavedBike, isActive: Boolean): View {
        val card = MaterialCardView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
            radius = dp(16).toFloat()
            cardElevation = 0f
            setCardBackgroundColor(ContextCompat.getColor(this@GarageActivity, R.color.surface))
            setContentPadding(dp(14), dp(14), dp(10), dp(14))
            isClickable = true
            isFocusable = true
            strokeWidth = if (isActive) dp(2) else 0
            strokeColor = ContextCompat.getColor(this@GarageActivity, R.color.accent)
            setOnClickListener { showActions(bike, isActive) }
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        row.addView(ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(64))
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(12).toFloat())
                }
            }
            setBackgroundColor(ContextCompat.getColor(this@GarageActivity, R.color.surface_high))
            val bmp = bike.photoPath?.let { loadPhoto(it) }
            if (bmp != null) {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setImageBitmap(bmp)
            } else {
                scaleType = ImageView.ScaleType.FIT_CENTER
                setImageResource(R.drawable.ic_moto)
                setColorFilter(ContextCompat.getColor(this@GarageActivity, R.color.text_secondary))
                setPadding(dp(14), dp(14), dp(14), dp(14))
            }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(14) }
        }
        col.addView(TextView(this).apply {
            text = bike.name
            setTextColor(ContextCompat.getColor(this@GarageActivity, R.color.text_primary))
            textSize = 17f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        col.addView(TextView(this).apply {
            setText(if (isActive) R.string.garage_active_bike else R.string.garage_tap_to_choose)
            setTextColor(
                ContextCompat.getColor(
                    this@GarageActivity,
                    if (isActive) R.color.accent_dark else R.color.text_secondary
                )
            )
            textSize = 14f
        })
        row.addView(col)

        row.addView(ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
            setImageResource(R.drawable.ic_chevron_right)
            setColorFilter(ContextCompat.getColor(this@GarageActivity, R.color.outline_strong))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })

        card.addView(row)
        return card
    }

    private fun showActions(bike: SavedBike, isActive: Boolean) {
        val hasPhoto = bike.photoPath != null
        val actions = buildList<Pair<Int, () -> Unit>> {
            if (!isActive) add(R.string.garage_use_bike to {
                BikeMemory.select(this@GarageActivity, bike.raw)
                Toast.makeText(
                    this@GarageActivity, getString(R.string.garage_selected, bike.name), Toast.LENGTH_SHORT,
                ).show()
                refresh()
            })
            add(R.string.garage_rename to { promptRename(bike) })
            add((if (hasPhoto) R.string.garage_change_photo else R.string.garage_add_photo) to {
                photoTargetRaw = bike.raw
                photoLauncher.launch("image/*")
            })
            if (hasPhoto) add(R.string.garage_remove_photo to {
                deletePhotoFile(bike.photoPath)
                BikeMemory.setPhoto(this@GarageActivity, bike.raw, null)
                refresh()
            })
            add(R.string.garage_remove_bike to { confirmRemove(bike) })
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(bike.name)
            .setItems(actions.map { getString(it.first) }.toTypedArray()) { _, which ->
                actions[which].second()
            }
            .show()
    }

    private fun promptRename(bike: SavedBike) {
        val input = EditText(this).apply {
            setText(bike.name)
            setSelection(text.length)
            setHint(R.string.garage_bike_name)
        }
        val pad = dp(20)
        val wrap = LinearLayout(this).apply {
            setPadding(pad, dp(8), pad, 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.garage_rename_title)
            .setView(wrap)
            .setPositiveButton(R.string.garage_save) { _, _ ->
                BikeMemory.rename(this, bike.raw, input.text.toString())
                refresh()
            }
            .setNegativeButton(R.string.dash_cancel, null)
            .show()
    }

    private fun confirmRemove(bike: SavedBike) {
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.garage_remove_title, bike.name))
            .setMessage(R.string.garage_remove_message)
            .setPositiveButton(R.string.garage_remove) { _, _ ->
                deletePhotoFile(bike.photoPath)
                BikeMemory.remove(this, bike.raw)
                refresh()
            }
            .setNegativeButton(R.string.dash_cancel, null)
            .show()
    }

    // ---- photo storage: downscale into app-private files so we don't hold a content Uri permission ----

    private fun photosDir(): File = File(filesDir, "bike_photos").apply { mkdirs() }

    private fun importPhoto(uri: Uri, raw: String): String? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight, 720)
        }
        val bmp = contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, opts)
        } ?: return null
        // A cut-out keeps its transparency: the Vehicle tab shows it straight on its backdrop.
        val cutOut = hasSeeThrough(bmp)
        val out = File(photosDir(), BikeScope.idFor(raw) + if (cutOut) ".png" else ".jpg")
        out.outputStream().use {
            if (cutOut) bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
            else bmp.compress(Bitmap.CompressFormat.JPEG, 85, it)
        }
        bmp.recycle()
        out.absolutePath
    } catch (_: Exception) {
        null
    }

    /** Really transparent somewhere along its edge: many opaque PNGs (screenshots) carry alpha too. */
    private fun hasSeeThrough(bmp: Bitmap): Boolean {
        if (!bmp.hasAlpha()) return false
        val right = bmp.width - 1
        val bottom = bmp.height - 1
        return listOf(0 to 0, right to 0, 0 to bottom, right to bottom, bmp.width / 2 to 0)
            .any { (x, y) -> bmp.getPixel(x, y) ushr 24 < 128 }
    }

    private fun loadPhoto(path: String): Bitmap? =
        runCatching { BitmapFactory.decodeFile(path) }.getOrNull()

    private fun deletePhotoFile(path: String?) {
        if (path != null) runCatching { File(path).delete() }
    }

    private fun sampleSizeFor(w: Int, h: Int, target: Int): Int {
        var sample = 1
        var mx = maxOf(w, h)
        while (mx > target * 2) { sample *= 2; mx /= 2 }
        return sample
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        fun start(ctx: Context) {
            ctx.startActivity(Intent(ctx, GarageActivity::class.java))
        }
    }
}
