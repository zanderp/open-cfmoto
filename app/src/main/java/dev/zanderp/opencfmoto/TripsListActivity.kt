// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.content.Context
import android.content.Intent
import android.graphics.Outline
import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Saved rides grouped by calendar day. Prev/Next flips the day like a day calendar;
 * each trip card can open the map, export GPX, or long-press delete.
 */
class TripsListActivity : AppCompatActivity() {

    private lateinit var container: LinearLayout
    private lateinit var empty: TextView
    private lateinit var dayLabel: TextView
    private lateinit var daySummary: TextView
    private lateinit var todayBtn: MaterialButton

    /** Local midnight of the day currently shown. */
    private var dayStartMs: Long = 0L
    private var allTrips: List<Trip> = emptyList()
    private var didInitialDayPick = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableLightEdgeToEdge()
        setContentView(R.layout.activity_trips)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.trips_root)) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }
        container = findViewById(R.id.trips_container)
        empty = findViewById(R.id.trips_empty)
        dayLabel = findViewById(R.id.trips_day_label)
        daySummary = findViewById(R.id.trips_day_summary)
        todayBtn = findViewById(R.id.trips_today)

        findViewById<View>(R.id.trips_back).setOnClickListener {
            it.navHaptic()
            finish()
        }
        findViewById<MaterialButton>(R.id.trips_day_prev).apply {
            setIconResource(R.drawable.ic_chevron_left)
            setOnClickListener { shiftDay(-1) }
        }
        findViewById<MaterialButton>(R.id.trips_day_next).apply {
            setIconResource(R.drawable.ic_chevron_right)
            setOnClickListener { shiftDay(1) }
        }
        todayBtn.setOnClickListener {
            dayStartMs = startOfDay(System.currentTimeMillis())
            renderDay()
        }

        dayStartMs = startOfDay(System.currentTimeMillis())
    }

    override fun onResume() {
        super.onResume()
        allTrips = TripStore.list(this)
        // First open: if today has no rides, land on the most recent ride day.
        if (!didInitialDayPick) {
            didInitialDayPick = true
            val today = startOfDay(System.currentTimeMillis())
            if (allTrips.none { startOfDay(it.start) == today }) {
                allTrips.firstOrNull()?.let { dayStartMs = startOfDay(it.start) }
            }
        }
        renderDay()
    }

    private fun shiftDay(delta: Int) {
        val cal = Calendar.getInstance().apply { timeInMillis = dayStartMs }
        cal.add(Calendar.DAY_OF_YEAR, delta)
        if (cal.timeInMillis > System.currentTimeMillis()) return
        dayStartMs = startOfDay(cal.timeInMillis)
        renderDay()
    }

    private fun renderDay() {
        container.removeAllViews()
        val dayEnd = dayStartMs + 24L * 60L * 60L * 1000L
        val dayTrips = allTrips.filter { it.start in dayStartMs until dayEnd }
            .sortedByDescending { it.start }

        dayLabel.text = DAY_FMT.format(Date(dayStartMs))
        val today = startOfDay(System.currentTimeMillis())
        // No rides to look for in the future.
        findViewById<MaterialButton>(R.id.trips_day_next).apply {
            isEnabled = dayStartMs < today
            alpha = if (isEnabled) 1f else 0.3f
        }
        todayBtn.visibility = if (dayStartMs == today) View.GONE else View.VISIBLE

        if (dayTrips.isEmpty()) {
            empty.visibility = View.VISIBLE
            empty.text = if (allTrips.isEmpty()) {
                getString(R.string.trips_no_trips_yet)
            } else {
                getString(R.string.trips_no_rides_browse_days)
            }
            daySummary.text = getString(R.string.trips_no_rides_summary)
        } else {
            empty.visibility = View.GONE
            val km = dayTrips.sumOf { it.distanceKm }
            val n = dayTrips.size
            daySummary.text = resources.getQuantityString(
                R.plurals.trips_day_summary,
                n,
                n,
                km,
            )
            for (trip in dayTrips) container.addView(buildCard(trip))
        }
    }

    /**
     * One ride, like the official app's history: time range (with export / delete behind ⋮), a
     * small route thumbnail, then distance and duration in big numbers. Tap opens the map.
     */
    private fun buildCard(trip: Trip): View {
        val card = MaterialCardView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) }
            radius = dp(16).toFloat()
            cardElevation = 0f
            strokeWidth = 0
            setCardBackgroundColor(color(R.color.surface))
            setContentPadding(dp(16), dp(6), dp(4), dp(16))
            isClickable = true
            isFocusable = true
            setOnClickListener { TripMapActivity.start(this@TripsListActivity, trip.id) }
            setOnLongClickListener { confirmDelete(trip); true }
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = trip.timeRangeText()
            setTextColor(color(R.color.text_secondary))
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(ImageButton(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            setBackgroundResource(themeRes(android.R.attr.selectableItemBackgroundBorderless))
            setImageResource(R.drawable.ic_more_vert)
            setColorFilter(color(R.color.text_secondary))
            contentDescription = getString(R.string.map_more)
            setOnClickListener { anchor ->
                PopupMenu(this@TripsListActivity, anchor).apply {
                    menu.add(0, MENU_EXPORT, 0, R.string.trips_export_gpx)
                    menu.add(0, MENU_DELETE, 1, R.string.trips_delete)
                    setOnMenuItemClickListener { item ->
                        if (item.itemId == MENU_EXPORT) exportGpx(trip) else confirmDelete(trip)
                        true
                    }
                }.show()
            }
        })
        col.addView(header)

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(2) }
        }
        if (trip.points.size >= 2) {
            val side = dp(84)
            body.addView(ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(side, side).apply { marginEnd = dp(16) }
                scaleType = ImageView.ScaleType.FIT_XY
                contentDescription = getString(R.string.trips_route_preview)
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, dp(12).toFloat())
                    }
                }
                setImageBitmap(
                    TripRouteThumb.render(
                        trip = trip,
                        widthPx = side,
                        heightPx = side,
                        strokeColor = color(R.color.accent_dark),
                        bgColor = color(R.color.accent_container),
                        startColor = color(R.color.status_live),
                        endColor = color(R.color.status_error),
                    ),
                )
            })
        }
        val numbers = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val big = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        big.addView(bigNumber(String.format(Locale.getDefault(), "%.1f", trip.distanceKm), "km").apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(20) }
        })
        val minutes = (trip.movingTimeMs / 60_000L).coerceAtLeast(0)
        big.addView(
            if (minutes < 60) bigNumber(minutes.toString(), "min")
            else bigNumber(String.format(Locale.getDefault(), "%d h %02d", minutes / 60, minutes % 60), ""),
        )
        numbers.addView(big)
        numbers.addView(TextView(this).apply {
            text = getString(R.string.trips_avg_max, trip.avgKmh, trip.maxKmh)
            setTextColor(color(R.color.text_secondary))
            textSize = 13f
        })
        body.addView(numbers)
        col.addView(body)

        card.addView(col)
        return card
    }

    /** "8,4 km": the number big and bold, the unit smaller and grey. */
    private fun bigNumber(value: String, unit: String): TextView = TextView(this).apply {
        text = SpannableStringBuilder(value).apply {
            if (unit.isNotEmpty()) {
                val start = length
                append(" ").append(unit)
                setSpan(RelativeSizeSpan(0.55f), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(
                    ForegroundColorSpan(color(R.color.text_secondary)),
                    start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        }
        setTextColor(color(R.color.text_primary))
        textSize = 28f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private fun color(res: Int): Int = ContextCompat.getColor(this, res)

    private fun themeRes(attr: Int): Int =
        TypedValue().also { theme.resolveAttribute(attr, it, true) }.resourceId

    private fun exportGpx(trip: Trip) {
        try {
            if (trip.points.isEmpty()) {
                Toast.makeText(this, getString(R.string.trips_no_gps_points), Toast.LENGTH_SHORT).show()
                return
            }
            val dir = File(cacheDir, "trip-export").apply { mkdirs() }
            val file = File(dir, TripGpx.suggestedFileName(trip))
            file.writeText(TripGpx.toXml(trip), Charsets.UTF_8)
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "application/gpx+xml"
                putExtra(Intent.EXTRA_SUBJECT, file.name)
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                clipData = android.content.ClipData.newUri(contentResolver, file.name, uri)
            }
            startActivity(Intent.createChooser(send, getString(R.string.trips_export_gpx)))
            LogBus.log("→ Trip GPX exported: ${file.name}")
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.trips_export_failed, e.toString()), Toast.LENGTH_LONG).show()
        }
    }

    private fun confirmDelete(trip: Trip) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.trips_delete_trip_title)
            .setMessage("${trip.dateText()} · ${trip.distanceText()}")
            .setPositiveButton(R.string.trips_delete) { _, _ ->
                TripStore.delete(this, trip.id)
                allTrips = TripStore.list(this)
                renderDay()
            }
            .setNegativeButton(R.string.dash_cancel, null)
            .show()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val MENU_EXPORT = 1
        private const val MENU_DELETE = 2
        private val DAY_FMT = SimpleDateFormat("EEE d MMM yyyy", Locale.getDefault())

        fun start(ctx: Context) {
            ctx.startActivity(Intent(ctx, TripsListActivity::class.java))
        }

        fun startOfDay(epochMs: Long): Long {
            val cal = Calendar.getInstance().apply {
                timeInMillis = epochMs
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            return cal.timeInMillis
        }
    }
}
