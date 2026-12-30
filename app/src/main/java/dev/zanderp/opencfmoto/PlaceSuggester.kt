// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.app.Activity
import android.widget.EditText
import androidx.core.widget.doAfterTextChanged
import java.text.Normalizer
import java.util.Locale

/**
 * Suggestions for a search field, as you type (the map, the Rides tab, the Home page): the places
 * you already have that match, at once from the first letter; then Photon's, from
 * [ONLINE_MIN_CHARS] letters, as soon as typing pauses. Photon's first answer shows as soon as it
 * comes, its towns-only one then refines it. The list stays until the next one is ready, so it
 * never flickers, and an older answer is dropped.
 *
 * It owns the field's focus listener: losing focus hides the list, an empty focused field offers
 * home (when [offerHome]).
 */
class PlaceSuggester(
    private val activity: Activity,
    private val field: EditText,
    /** Where to search around: the rider, or a picked place. */
    private val near: () -> Pair<Double, Double>?,
    private val offerHome: Boolean,
    private val show: (List<MapPlace>) -> Unit,
    private val hide: () -> Unit,
) {
    /** Bumped on each change and each lookup; read from the lookup thread. */
    @Volatile private var request = 0
    /** Photon's latest places, shown under the known ones until a newer answer replaces them. */
    private var online: List<MapPlace> = emptyList()
    private val lookup = Runnable { lookUpOnline() }

    init {
        field.doAfterTextChanged { refresh() }
        field.setOnFocusChangeListener { _, focused -> if (focused) refresh() else stop() }
    }

    /** The list for what the field holds now. */
    fun refresh() {
        field.removeCallbacks(lookup)
        request++
        // Text set by the screen itself (a cleared field, a restored state) asks for nothing.
        if (!field.hasFocus()) {
            stop()
            return
        }
        val q = query()
        if (q.isEmpty()) {
            online = emptyList()
            val home = MapPlaces.home(activity)?.takeIf { offerHome }
            if (home != null) show(listOf(home)) else hide()
            return
        }
        render(q)
        if (q.length >= ONLINE_MIN_CHARS) field.postDelayed(lookup, ONLINE_DELAY_MS)
    }

    /** No more answers (a full search starts, a place was picked); the list goes. */
    fun stop() {
        field.removeCallbacks(lookup)
        request++
        online = emptyList()
        hide()
    }

    private fun query(): String = field.text?.toString()?.trim().orEmpty()

    private fun render(q: String) {
        val list = (known(q) + online)
            .distinctBy { String.format(Locale.US, "%.4f,%.4f", it.lat, it.lon) }
            .take(MAX_PLACES)
        if (list.isEmpty()) hide() else show(list)
    }

    /** Home, favourites and recent places whose name starts like [q] (or a word in it does). */
    private fun known(q: String): List<MapPlace> {
        val key = fold(q)
        fun matches(p: MapPlace): Boolean {
            val name = fold(PlaceSuggestionRow.label(activity, p))
            return name.startsWith(key) || name.contains(" $key")
        }
        val home = listOfNotNull(MapPlaces.home(activity)?.takeIf { offerHome })
        return (home + MapPlaces.favorites(activity) + MapPlaces.history(activity))
            .filter { it.category != "home" || offerHome }
            // Recent "Free ride" entries are a ride, not a place (no position).
            .filterNot { it.lat == 0.0 && it.lon == 0.0 }
            .filter(::matches)
            .take(MAX_KNOWN)
    }

    private fun lookUpOnline() {
        val q = query()
        if (q.length < ONLINE_MIN_CHARS || !field.hasFocus()) return
        val id = ++request
        val around = near()
        // Without a connection, the places of the downloaded areas.
        fun offline() = OfflinePoiIndex.search(activity, q, around?.first, around?.second, limit = MAX_PLACES)
        NominatimSearch.suggestAsync(
            q, around?.first, around?.second,
            isCurrent = { id == request },
            onResult = { list ->
                val places = list.ifEmpty { offline() }
                activity.runOnUiThread { deliver(id, q, places) }
            },
            onError = {
                val places = offline()
                activity.runOnUiThread { deliver(id, q, places) }
            },
        )
    }

    /** Only the answer to what the field holds right now. */
    private fun deliver(id: Int, q: String, places: List<MapPlace>) {
        if (activity.isDestroyed || id != request || !field.hasFocus() || query() != q) return
        online = places
        render(q)
    }

    companion object {
        private const val ONLINE_MIN_CHARS = 2
        private const val ONLINE_DELAY_MS = 180L
        private const val MAX_PLACES = 8
        private const val MAX_KNOWN = 3

        /** "Saint-Étienne" and "saint etienne" compare equal: lower case, no accents. */
        private fun fold(s: String): String =
            Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD)
                .replace(Regex("\\p{M}+"), "")
                .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
                .trim()
    }
}
