// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.content.Context
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import kotlin.math.roundToInt

/**
 * One suggestion under a search field (the map, the Rides tab, the Home page): a grey pin (a
 * house for home, a blue star for a favourite), the name, and where it is on one line.
 */
object PlaceSuggestionRow {
    /** Height of a line; a list caps at four and a half of them, so the half hints at the rest. */
    const val HEIGHT_DP = 56

    /** How a place reads in a suggestion: home is "Home", whatever it was saved as. */
    fun label(ctx: Context, place: MapPlace): String =
        if (place.category == "home") ctx.getString(R.string.dash_home) else place.name

    fun create(ctx: Context, place: MapPlace, onClick: () -> Unit): View = LinearLayout(ctx).apply {
        val home = place.category == "home"
        fun dp(v: Int) = (v * ctx.resources.displayMetrics.density).roundToInt()
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(HEIGHT_DP)
        setPadding(dp(20), dp(6), dp(16), dp(6))
        val ripple = TypedValue()
        ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
        setBackgroundResource(ripple.resourceId)
        setOnClickListener { onClick() }
        // Home a house, a favourite a blue star, anything else a grey pin.
        val favorite = !home && MapPlaces.isFavorite(ctx, place)
        addView(ImageView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
            setImageResource(
                when {
                    home -> R.drawable.ic_home
                    favorite -> R.drawable.ic_star
                    else -> R.drawable.ic_place
                },
            )
            setColorFilter(ContextCompat.getColor(ctx, if (favorite) R.color.accent else R.color.text_secondary))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })
        val texts = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(18) }
        }
        texts.addView(TextView(ctx).apply {
            text = label(ctx, place)
            textSize = 15f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
        })
        val sub = if (home) MapPlaces.homeAddress(place).orEmpty() else place.subtitle
        if (sub.isNotBlank()) {
            texts.addView(TextView(ctx).apply {
                text = sub
                textSize = 13f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
            })
        }
        addView(texts)
    }
}
