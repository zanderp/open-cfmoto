// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class MapPlace(
    val name: String,
    val lat: Double,
    val lon: Double,
    val category: String = "",
    val subtitle: String = "",
)

/**
 * Favorites, map markers, and recent places/tracks for OpenCfMoto Map / GPX (local only).
 */
object MapPlaces {
    private const val PREFS = "opencfmoto_map_places"
    private const val KEY_FAV = "favorites"
    private const val KEY_MARKERS = "markers"
    private const val KEY_HISTORY = "history"
    private const val KEY_PARKED = "parked"
    private const val AT_HOME_M = 100.0
    private const val KEY_HOME = "home"
    private const val MAX_HISTORY = 30

    /** Bumped on every write so open map UIs can refresh pins/lists live. */
    @Volatile
    var revision: Int = 0
        private set

    fun favorites(ctx: Context): List<MapPlace> = load(ctx, KEY_FAV)
    fun markers(ctx: Context): List<MapPlace> = load(ctx, KEY_MARKERS)
    fun history(ctx: Context): List<MapPlace> = load(ctx, KEY_HISTORY)

    /** Last “parked here” pin (at most one). */
    fun parked(ctx: Context): MapPlace? = load(ctx, KEY_PARKED).firstOrNull()

    /** Saved “Home” pin (navigate back from anywhere). */
    fun home(ctx: Context): MapPlace? = load(ctx, KEY_HOME).firstOrNull()

    /** The address home was chosen as; null for a home saved without one (older versions). */
    fun homeAddress(home: MapPlace): String? =
        home.subtitle.takeUnless { it.isBlank() || it == "Home" || it.startsWith("Set from") }

    /** The bike is within [AT_HOME_M] of home: that is "at home", whatever the GPS says exactly. */
    fun isAtHome(ctx: Context, place: MapPlace): Boolean {
        val home = home(ctx) ?: return false
        return GpxNav.haversineM(home.lat, home.lon, place.lat, place.lon) < AT_HOME_M
    }

    fun setParked(ctx: Context, place: MapPlace) {
        // Replace previous parked pin (only one active parking spot).
        parked(ctx)?.let { old ->
            removeMarker(ctx, old)
            removeHistory(ctx, old)
        }
        val pin = place.copy(category = "parking", name = place.name.ifBlank { "Parked" })
        save(ctx, KEY_PARKED, listOf(pin))
        addMarker(ctx, pin)
        pushHistory(ctx, pin.copy(subtitle = "Parked here"))
    }

    fun clearParked(ctx: Context) {
        val p = parked(ctx)
        p?.let {
            removeMarker(ctx, it)
            removeHistory(ctx, it)
        }
        // Ghost “Parked” rows (history left after an earlier clear / stale snapshot).
        if (p == null) {
            save(ctx, KEY_HISTORY, history(ctx).filterNot { it.category == "parking" })
        }
        save(ctx, KEY_PARKED, emptyList())
    }

    /** True when [place] is the active parked bike pin. */
    fun isParked(ctx: Context, place: MapPlace): Boolean {
        val p = parked(ctx) ?: return false
        return same(p, place)
    }

    /** One home, under its address ([MapPlace.subtitle]); the previous one leaves every list. */
    fun setHome(ctx: Context, place: MapPlace) {
        forgetHome(ctx)
        val home = place.copy(
            category = "home",
            name = place.name.ifBlank { "Home" },
            subtitle = place.subtitle.ifBlank { "Home" },
        )
        save(ctx, KEY_HOME, listOf(home))
        addFavorite(ctx, home)
        addMarker(ctx, home)
        pushHistory(ctx, home)
    }

    fun clearHome(ctx: Context) {
        forgetHome(ctx)
        save(ctx, KEY_HOME, emptyList())
    }

    /** The home pin out of the favourites, markers and recent places it was added to. */
    private fun forgetHome(ctx: Context) {
        home(ctx)?.let { old ->
            removeFavorite(ctx, old)
            removeMarker(ctx, old)
            removeHistory(ctx, old)
        }
    }

    /** Full replace used by [MapDataBackup] import. */
    fun replaceAll(
        ctx: Context,
        favorites: List<MapPlace>,
        markers: List<MapPlace>,
        history: List<MapPlace>,
        parked: MapPlace?,
        home: MapPlace? = home(ctx),
    ) {
        save(ctx, KEY_FAV, favorites.take(100))
        save(ctx, KEY_MARKERS, markers.take(50))
        save(ctx, KEY_HISTORY, history.take(MAX_HISTORY))
        save(ctx, KEY_PARKED, listOfNotNull(parked))
        save(ctx, KEY_HOME, listOfNotNull(home))
    }

    /** [place] is one of the favourites (same spot): it gets a star in lists and on the map. */
    fun isFavorite(ctx: Context, place: MapPlace): Boolean = favorites(ctx).any { same(it, place) }

    fun addFavorite(ctx: Context, place: MapPlace) {
        save(ctx, KEY_FAV, (listOf(place) + favorites(ctx).filterNot { same(it, place) }).take(100))
    }

    fun removeFavorite(ctx: Context, place: MapPlace) {
        save(ctx, KEY_FAV, favorites(ctx).filterNot { same(it, place) })
    }

    fun addMarker(ctx: Context, place: MapPlace) {
        save(ctx, KEY_MARKERS, (listOf(place) + markers(ctx).filterNot { same(it, place) }).take(50))
    }

    fun removeMarker(ctx: Context, place: MapPlace) {
        save(ctx, KEY_MARKERS, markers(ctx).filterNot { same(it, place) })
    }

    fun pushHistory(ctx: Context, place: MapPlace) {
        save(ctx, KEY_HISTORY, (listOf(place) + history(ctx).filterNot { same(it, place) }).take(MAX_HISTORY))
    }

    fun removeHistory(ctx: Context, place: MapPlace) {
        save(ctx, KEY_HISTORY, history(ctx).filterNot { same(it, place) })
    }

    /**
     * Remove a place from parked / home / markers / favorites / history in one shot
     * (search Delete, hub Delete, etc.).
     */
    fun deletePlace(ctx: Context, place: MapPlace) {
        if (isParked(ctx, place) || place.category == "parking") {
            clearParked(ctx)
        }
        home(ctx)?.let { h ->
            if (same(h, place)) clearHome(ctx)
        }
        removeMarker(ctx, place)
        removeFavorite(ctx, place)
        removeHistory(ctx, place)
    }

    private fun same(a: MapPlace, b: MapPlace) =
        kotlin.math.abs(a.lat - b.lat) < 1e-5 && kotlin.math.abs(a.lon - b.lon) < 1e-5

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun load(ctx: Context, key: String): List<MapPlace> {
        val raw = prefs(ctx).getString(key, "[]") ?: "[]"
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(
                        MapPlace(
                            name = o.optString("name"),
                            lat = o.getDouble("lat"),
                            lon = o.getDouble("lon"),
                            category = o.optString("category"),
                            subtitle = o.optString("subtitle"),
                        ),
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun save(ctx: Context, key: String, list: List<MapPlace>) {
        val arr = JSONArray()
        for (p in list) {
            arr.put(
                JSONObject()
                    .put("name", p.name)
                    .put("lat", p.lat)
                    .put("lon", p.lon)
                    .put("category", p.category)
                    .put("subtitle", p.subtitle),
            )
        }
        prefs(ctx).edit().putString(key, arr.toString()).apply()
        revision++
    }
}
