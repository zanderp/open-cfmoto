// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import org.json.JSONArray
import org.json.JSONObject
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Worldwide place search / autocomplete for Map.
 * Uses Photon (location-biased) + settlement query so short prefixes prefer major
 * nearby cities over tiny locals / far-away name collisions. No region hardcoding.
 */
object NominatimSearch {
    data class PoiChip(val label: String, val query: String)

    /** Chip label in the phone's language (falls back to the English [PoiChip.label]). */
    fun chipLabel(ctx: android.content.Context, chip: PoiChip): String {
        val res = when (chip.query) {
            "amenity=fuel" -> R.string.poi_fuel
            "amenity=cafe" -> R.string.poi_cafe
            "amenity=restaurant" -> R.string.poi_food
            "amenity=parking" -> R.string.poi_parking
            "tourism=hotel" -> R.string.poi_hotel
            "amenity=atm" -> R.string.poi_atm
            "amenity=hospital" -> R.string.poi_hospital
            "tourism=viewpoint" -> R.string.poi_viewpoint
            else -> return chip.label
        }
        return ctx.getString(res)
    }

    val POI_CHIPS = listOf(
        PoiChip("Fuel", "amenity=fuel"),
        PoiChip("Cafe", "amenity=cafe"),
        PoiChip("Food", "amenity=restaurant"),
        PoiChip("Parking", "amenity=parking"),
        PoiChip("Hotel", "tourism=hotel"),
        PoiChip("ATM", "amenity=atm"),
        PoiChip("Hospital", "amenity=hospital"),
        PoiChip("Viewpoint", "tourism=viewpoint"),
    )

    fun searchAsync(
        query: String,
        nearLat: Double? = null,
        nearLon: Double? = null,
        onResult: (List<MapPlace>) -> Unit,
        onError: (String) -> Unit,
    ) {
        thread(name = "place-search") {
            try {
                onResult(search(query, nearLat, nearLon))
            } catch (e: Exception) {
                onError(e.message ?: "Search failed")
            }
        }
    }

    /**
     * As-you-type suggestions: Photon, ranked like [search], in up to two answers. Photon forgives
     * typos ("Dijin" → Dijon, "Lyom" → Lyon); the second, towns-only query finds the city a typo
     * meant even when places nearby look closer to what was typed. Photon only: Nominatim's usage
     * policy forbids autocomplete.
     */
    fun suggestAsync(
        query: String,
        nearLat: Double? = null,
        nearLon: Double? = null,
        /** False once a newer question was asked: the towns-only query is then skipped. */
        isCurrent: () -> Boolean = { true },
        onResult: (List<MapPlace>) -> Unit,
        onError: (String) -> Unit,
    ) {
        thread(name = "place-suggest") {
            val q = query.trim()
            if (q.isEmpty()) {
                onResult(emptyList())
                return@thread
            }
            val key = "s|" + cacheKey(q, nearLat, nearLon)
            cacheGet(key)?.let {
                onResult(it)
                return@thread
            }
            val houses = frenchAddresses(q, nearLat, nearLon)
            if (!isCurrent()) return@thread
            if (houses.isNotEmpty()) onResult(houses)
            // First answer as soon as the general query is back: it is what makes the list live.
            val general = try {
                fetchPhoton(q, nearLat, nearLon, limit = 6, settlementsOnly = false)
            } catch (e: Exception) {
                LogBus.log("[search] Photon failed: $e")
                // Photon is down: French towns and streets rather than an empty list.
                val french = houses.ifEmpty { frenchPlaces(q, nearLat, nearLon) }
                if (!isCurrent()) return@thread
                if (french.isEmpty()) onError(e.message ?: "Search failed") else onResult(french)
                return@thread
            }
            if (!isCurrent()) return@thread
            onResult(withHouses(houses, rankScored(general, q, nearLat, nearLon, typing = true)).take(6))
            // Then the towns-only query refines it; failing, the first answer simply stays.
            val towns = runCatching {
                fetchPhoton(q, nearLat, nearLon, limit = 4, settlementsOnly = true)
            }.getOrNull() ?: return@thread
            val result = withHouses(houses, rankScored(general + towns, q, nearLat, nearLon, typing = true)).take(6)
            if (result.isNotEmpty()) cachePut(key, result)
            if (isCurrent()) onResult(result)
        }
    }

    private val HOUSE_NUMBER = Regex("^(\\d{1,4})\\s*(bis|ter|quater|[a-d])?[\\s,]+\\p{L}.*", RegexOption.IGNORE_CASE)

    /**
     * "12 rue de Paris": house numbers from the French national address base (BAN, no key),
     * as OpenStreetMap often has the street but not the number. Empty for anything that does not
     * start with a number, away from France, or when the service does not answer.
     */
    private fun frenchAddresses(query: String, nearLat: Double?, nearLon: Double?): List<MapPlace> {
        val number = HOUSE_NUMBER.find(query)?.groupValues?.get(1) ?: return emptyList()
        if (!aroundFrance(nearLat, nearLon)) return emptyList()
        return runCatching {
            fetchBan(query, number, nearLat, nearLon).ifEmpty {
                // A town only just begun ("... Paris r") throws it off: ask without that word.
                val words = query.split(Regex("\\s+"))
                if (words.size < 4) emptyList()
                else fetchBan(words.dropLast(1).joinToString(" "), number, nearLat, nearLon)
            }
        }.getOrElse { err ->
            LogBus.log("[search] BAN failed: $err")
            emptyList()
        }
    }

    private fun aroundFrance(lat: Double?, lon: Double?): Boolean =
        lat == null || lon == null || (lat in 41.0..51.5 && lon in -5.5..10.0)

    /** Towns and streets from the same base, for when Photon does not answer. */
    private fun frenchPlaces(query: String, nearLat: Double?, nearLon: Double?): List<MapPlace> =
        if (!aroundFrance(nearLat, nearLon)) emptyList()
        else runCatching { fetchBan(query, null, nearLat, nearLon) }.getOrDefault(emptyList())

    /** House [number]s only; with null, towns first, then streets. */
    private fun fetchBan(query: String, number: String?, nearLat: Double?, nearLon: Double?): List<MapPlace> {
        var url = "https://data.geopf.fr/geocodage/search?q=${AppHttp.encode(query)}" +
            "&index=address&autocomplete=1&limit=${if (number == null) 10 else 5}"
        if (nearLat != null && nearLon != null) url += "&lat=$nearLat&lon=$nearLon"
        AppHttp.throttle("data.geopf.fr", 100)
        val features = JSONObject(AppHttp.getText(url)).optJSONArray("features") ?: return emptyList()
        val found = buildList {
            for (i in 0 until features.length()) {
                val f = features.getJSONObject(i)
                val p = f.getJSONObject("properties")
                val type = p.optString("type")
                // Weak scores are look-alikes, not the address asked for.
                if (p.optDouble("score", 0.0) < 0.5) continue
                if (number != null && (type != "housenumber" ||
                        p.optString("housenumber").takeWhile { it.isDigit() } != number)) continue
                val at = f.getJSONObject("geometry").getJSONArray("coordinates")
                val county = p.optString("context").split(",").getOrNull(1)?.trim().orEmpty()
                add(
                    MapPlace(
                        name = p.optString("name"),
                        lat = at.getDouble(1),
                        lon = at.getDouble(0),
                        category = if (type == "municipality") "town" else "house",
                        subtitle = listOf("${p.optString("postcode")} ${p.optString("city")}".trim(), county)
                            .filter { it.isNotBlank() }.joinToString(", "),
                    ),
                )
            }
        }
        return found.sortedBy { it.category != "town" }.take(6)
    }

    /** Exact addresses first, then the other places, without the same address twice. */
    private fun withHouses(houses: List<MapPlace>, others: List<MapPlace>): List<MapPlace> =
        houses + others.filterNot { o ->
            houses.any { fold(it.name) == fold(o.name) && haversineKm(it.lat, it.lon, o.lat, o.lon) < 0.3 }
        }

    /**
     * The street address at a point ("12 Rue de la Paix, 75002 Paris") from Photon's reverse
     * lookup, for "home is where I am"; null when it can't tell (offline, nothing mapped there).
     */
    fun reverseAsync(lat: Double, lon: Double, onResult: (String?) -> Unit) {
        thread(name = "place-reverse") {
            onResult(addressAt(lat, lon))
        }
    }

    /** [reverseAsync], for callers already off the main thread. */
    fun addressAt(lat: Double, lon: Double): String? =
        runCatching { reverse(lat, lon) }.getOrNull() ?: runCatching { reverseFrench(lat, lon) }.getOrNull()

    private fun reverse(lat: Double, lon: Double): String? {
        AppHttp.throttle("photon.komoot.io", 300)
        val url = "https://photon.komoot.io/reverse?lat=$lat&lon=$lon&limit=1&lang=default"
        val p = JSONObject(photonText(url)).optJSONArray("features")
            ?.optJSONObject(0)?.optJSONObject("properties") ?: return null
        // The street when there is one: the nearest thing may be a shop or a theatre next door.
        val first = street(p).ifBlank { p.optString("name") }
        val town = listOf(p.optString("postcode"), p.optString("city")).filter { it.isNotBlank() }.joinToString(" ")
        return listOf(first, town).filter { it.isNotBlank() }.joinToString(", ").ifBlank { null }
    }

    /** The same from the French address base, when Photon does not answer. */
    private fun reverseFrench(lat: Double, lon: Double): String? {
        if (!aroundFrance(lat, lon)) return null
        AppHttp.throttle("data.geopf.fr", 100)
        val url = "https://data.geopf.fr/geocodage/reverse?lat=$lat&lon=$lon&limit=1&index=address"
        val p = JSONObject(AppHttp.getText(url)).optJSONArray("features")
            ?.optJSONObject(0)?.optJSONObject("properties") ?: return null
        val town = "${p.optString("postcode")} ${p.optString("city")}".trim()
        return listOf(p.optString("name"), town).filter { it.isNotBlank() }.joinToString(", ").ifBlank { null }
    }

    /** "12 Rue de la Paix": house number then street (just the street without a number). */
    private fun street(p: JSONObject): String =
        listOf(p.optString("housenumber"), p.optString("street")).filter { it.isNotBlank() }.joinToString(" ")

    /**
     * Places of one OSM category ([key]=[value], e.g. amenity=parking) in a box around a point,
     * using Nominatim's category phrases: answers in under a second, even when Overpass is
     * overloaded. Unnamed places (most car parks) go by their brand, else by [unnamed] (the chip
     * label, e.g. "Parking"), with the street in the subtitle.
     */
    fun nearbyCategory(
        key: String,
        value: String,
        lat: Double,
        lon: Double,
        radiusM: Int,
        maxResults: Int,
        unnamed: String? = null,
    ): List<MapPlace> {
        val dLat = radiusM / 111_000.0
        val dLon = radiusM / (111_000.0 * cos(Math.toRadians(lat)).coerceAtLeast(0.2))
        val url = "https://nominatim.openstreetmap.org/search?q=${AppHttp.encode(value.replace('_', ' '))}" +
            "&format=jsonv2&addressdetails=1&extratags=1&limit=${maxResults.coerceIn(1, 50)}&bounded=1" +
            "&viewbox=${lon - dLon},${lat + dLat},${lon + dLon},${lat - dLat}"
        AppHttp.throttle("nominatim.openstreetmap.org", 1_100)
        val arr = JSONArray(AppHttp.getText(url))
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                // The phrase can also match names ("Rue du Parking"): keep the category only.
                if (o.optString("category") != key || o.optString("type") != value) continue
                val addr = o.optJSONObject("address")
                val road = addr?.optString("road").orEmpty()
                val town = listOf("village", "town", "city", "municipality")
                    .map { addr?.optString(it).orEmpty() }
                    .firstOrNull { it.isNotBlank() }
                    .orEmpty()
                val extra = o.optJSONObject("extratags")
                val name = o.optString("name")
                    .ifBlank { extra?.optString("brand").orEmpty() }
                    .ifBlank { unnamed.orEmpty() }
                    .ifBlank { road }
                    .ifBlank { o.optString("display_name").substringBefore(',') }
                val subtitle = listOf(road.takeIf { it != name }.orEmpty(), town)
                    .filter { it.isNotBlank() }
                    .joinToString(", ")
                add(MapPlace(name, o.getDouble("lat"), o.getDouble("lon"), value, subtitle))
            }
        }
    }

    fun search(query: String, nearLat: Double? = null, nearLon: Double? = null): List<MapPlace> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()

        val cacheKey = cacheKey(q, nearLat, nearLon)
        cacheGet(cacheKey)?.let { return it }

        val houses = frenchAddresses(q, nearLat, nearLon)
        val others = if (nearLat != null && nearLon != null) {
            val photon = runCatching { searchPhotonBiased(q, nearLat, nearLon) }.getOrElse { err ->
                LogBus.log("[search] Photon failed: $err")
                emptyList()
            }
            if (photon.isNotEmpty()) photon
            else runCatching { rankScored(searchNominatim(q, nearLat, nearLon), q, nearLat, nearLon) }
                .getOrElse { if (houses.isEmpty()) throw it else emptyList() }
        } else {
            // With the address already found, a failure here must not lose it.
            runCatching { rankScored(searchNominatim(q, nearLat, nearLon), q, nearLat, nearLon) }
                .getOrElse { if (houses.isEmpty()) throw it else emptyList() }
        }
        val result = withHouses(houses, others)
        if (result.isNotEmpty()) cachePut(cacheKey, result)
        return result
    }

    // --- Tiny LRU cache so retyping / re-searching the same thing doesn't re-hit the network. ---
    private const val CACHE_MAX = 64
    private val cache = object : LinkedHashMap<String, List<MapPlace>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<MapPlace>>) =
            size > CACHE_MAX
    }

    private fun cacheKey(q: String, lat: Double?, lon: Double?): String {
        val near = if (lat != null && lon != null) "%.2f,%.2f".format(lat, lon) else "-"
        return "${q.lowercase()}|$near"
    }

    private fun cacheGet(key: String): List<MapPlace>? = synchronized(cache) { cache[key] }
    private fun cachePut(key: String, value: List<MapPlace>) { synchronized(cache) { cache[key] = value } }

    /**
     * Two Photon queries, then one rank:
     * 1) general autocomplete (POIs / streets / everything near you)
     * 2) settlements only (city/town/municipality) so "Cons" → Constanța, not a metro stop
     */
    private fun searchPhotonBiased(query: String, nearLat: Double, nearLon: Double): List<MapPlace> {
        val general = fetchPhoton(query, nearLat, nearLon, limit = 12, settlementsOnly = false)
        val settlements = fetchPhoton(query, nearLat, nearLon, limit = 10, settlementsOnly = true)
        return rankScored(general + settlements, query, nearLat, nearLon)
    }

    /** When Photon last failed: it is then left alone a moment, so each letter doesn't wait on it. */
    @Volatile private var photonDownAt = 0L

    private fun photonText(url: String): String {
        val now = android.os.SystemClock.elapsedRealtime()
        if (photonDownAt != 0L && now - photonDownAt < 30_000) throw java.io.IOException("Photon not answering")
        return try {
            AppHttp.getText(url, connectTimeoutMs = 4_000, readTimeoutMs = 6_000).also { photonDownAt = 0L }
        } catch (e: java.io.IOException) {
            photonDownAt = android.os.SystemClock.elapsedRealtime()
            throw e
        }
    }

    /** Photon places for [query]; biased towards [nearLat]/[nearLon] when they are known. */
    private fun fetchPhoton(
        query: String,
        nearLat: Double?,
        nearLon: Double?,
        limit: Int,
        settlementsOnly: Boolean,
    ): List<ScoredPlace> {
        val enc = AppHttp.encode(query)
        val bias = if (settlementsOnly) 0.12 else 0.2
        var url = "https://photon.komoot.io/api/?q=$enc&limit=$limit&lang=default"
        if (nearLat != null && nearLon != null) {
            url += "&lat=$nearLat&lon=$nearLon&location_bias_scale=$bias"
        }
        if (settlementsOnly) {
            url += "&osm_tag=place:city&osm_tag=place:town&osm_tag=place:municipality"
        }
        AppHttp.throttle("photon.komoot.io", 300)
        run {
            val root = JSONObject(photonText(url))
            val features = root.optJSONArray("features") ?: JSONArray()
            return buildList {
                for (i in 0 until features.length()) {
                    val f = features.getJSONObject(i)
                    val geom = f.getJSONObject("geometry")
                    val coords = geom.getJSONArray("coordinates")
                    val lon = coords.getDouble(0)
                    val lat = coords.getDouble(1)
                    val p = f.getJSONObject("properties")
                    // A house has no name: "12 Rue de la Paix", the number matters for an address.
                    val name = p.optString("name").ifBlank {
                        street(p).ifBlank { "Place" }
                    }
                    val type = p.optString("osm_value").ifBlank { p.optString("type") }
                    add(
                        ScoredPlace(
                            place = MapPlace(
                                name = name,
                                lat = lat,
                                lon = lon,
                                category = type,
                                subtitle = buildPhotonSubtitle(p),
                            ),
                            type = type,
                            importance = extentImportance(p) + p.optDouble("importance", 0.0),
                            nameMatch = name,
                        ),
                    )
                }
            }
        }
    }

    private fun searchNominatim(
        query: String,
        nearLat: Double?,
        nearLon: Double?,
    ): List<ScoredPlace> {
        val enc = AppHttp.encode(query)
        var url =
            "https://nominatim.openstreetmap.org/search?q=$enc&format=jsonv2&addressdetails=1&limit=20"
        if (nearLat != null && nearLon != null) {
            // Soft regional preference (~180 km); bounded=0 still allows farther matches.
            val d = 1.6
            url += "&viewbox=${nearLon - d},${nearLat + d},${nearLon + d},${nearLat - d}&bounded=0"
        }
        // Nominatim usage policy: at most 1 request/second from a single source.
        AppHttp.throttle("nominatim.openstreetmap.org", 1_100)
        run {
            val arr = JSONArray(AppHttp.getText(url))
            return buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val display = o.optString("display_name")
                    val name = o.optString("name").ifBlank {
                        display.substringBefore(',').ifBlank { "Place" }
                    }
                    val type = o.optString("type").ifBlank { o.optString("addresstype") }
                    add(
                        ScoredPlace(
                            place = MapPlace(
                                name = name,
                                lat = o.getDouble("lat"),
                                lon = o.getDouble("lon"),
                                category = type,
                                subtitle = display,
                            ),
                            type = type,
                            importance = o.optDouble("importance", 0.0),
                            nameMatch = name,
                        ),
                    )
                }
            }
        }
    }

    private fun rankScored(
        items: List<ScoredPlace>,
        query: String,
        nearLat: Double?,
        nearLon: Double?,
        typing: Boolean = false,
    ): List<MapPlace> {
        val q = query.trim().lowercase()
        return items
            .map { s ->
                val distKm = if (nearLat != null && nearLon != null) {
                    haversineKm(nearLat, nearLon, s.place.lat, s.place.lon)
                } else {
                    500.0
                }
                val typeW = typeWeight(s.type)
                val name = s.nameMatch.lowercase()
                val nameBonus = when {
                    name == q -> 40.0
                    name.startsWith(q) -> 28.0
                    name.contains(q) -> 10.0
                    else -> 0.0
                }
                // Soft distance: nearby wins ties; major cities a few hundred km away still beat
                // hamlets/POIs next door and same-name cities on other continents.
                val distPenalty = when {
                    distKm < 50 -> distKm * 0.12
                    distKm < 150 -> 6.0 + (distKm - 50) * 0.35
                    distKm < 500 -> 41.0 + (distKm - 150) * 0.55
                    distKm < 2000 -> 233.0 + (distKm - 500) * 0.35
                    else -> 758.0 + distKm * 0.15
                }
                val score = typeW * 12.0 + s.importance * 90.0 + nameBonus - distPenalty
                s to score
            }
            .sortedByDescending { it.second }
            .map { it.first }
            .let(::dropSameAreaTwins)
            // While typing the word isn't finished, and a typo's best guess may not contain it.
            .let { if (typing) it else keepRealMatches(it, query, nearLat, nearLon) }
            .map { it.place }
            .distinctBy { "${it.name.lowercase()}|${"%.3f".format(it.lat)}|${"%.3f".format(it.lon)}" }
            .take(12)
    }

    /**
     * One line per real place:
     *  - a town and what is named after it ("Rennes" and Rennes Métropole, its boundary or a bus
     *    stop called "Rennes") collapse into the better-ranked town;
     *  - the same kind of place mapped twice ("Rennes", Gare, as a node and as an area) shows once.
     * Only a station keeps the town's name as a line of its own. Shops with the same brand a
     * few streets apart (several "Total") stay distinct.
     */
    private fun dropSameAreaTwins(ranked: List<ScoredPlace>): List<ScoredPlace> {
        val kept = ArrayList<ScoredPlace>(ranked.size)
        for (s in ranked) {
            val kind = kindLabel(s.type)
            val namedAfterTown = kept.any { k ->
                k.type.lowercase() in AREA_TYPES && sameName(k, s) && distanceKm(k, s) < 25.0
            }
            val mappedTwice = kind != null && kept.any { k ->
                kindLabel(k.type) == kind && sameName(k, s) && distanceKm(k, s) < 1.0
            }
            val ownLine = kind != null && s.type.lowercase() !in AREA_TYPES && s.type.lowercase() !in STOP_TYPES
            if (mappedTwice || (namedAfterTown && !ownLine)) continue
            kept.add(s)
        }
        return kept
    }

    private fun sameName(a: ScoredPlace, b: ScoredPlace): Boolean =
        a.place.name.equals(b.place.name, ignoreCase = true)

    private fun distanceKm(a: ScoredPlace, b: ScoredPlace): Double =
        haversineKm(a.place.lat, a.place.lon, b.place.lat, b.place.lon)

    /**
     * Photon also guesses far-away look-alikes ("Bruz" → Birmingham, "Pace" → Pačejov). Once a
     * result is named exactly what was typed (accents aside), keep only exact names and what lies
     * near you or near that place; else keep names that contain it, plus what is near you. With a
     * typo (nothing matches) the guesses are all we have, so they stay.
     */
    private fun keepRealMatches(
        ranked: List<ScoredPlace>,
        query: String,
        nearLat: Double?,
        nearLon: Double?,
    ): List<ScoredPlace> {
        val q = fold(query)
        val exact = ranked.firstOrNull { fold(it.nameMatch) == q }
        if (exact == null && ranked.none { fold(it.nameMatch).contains(q) }) return ranked
        fun near(s: ScoredPlace): Boolean =
            (nearLat != null && nearLon != null &&
                haversineKm(nearLat, nearLon, s.place.lat, s.place.lon) < 50.0) ||
                (exact != null && distanceKm(exact, s) < 50.0)
        return ranked.filter { s ->
            val name = fold(s.nameMatch)
            near(s) || if (exact != null) name == q else name.contains(q)
        }
    }

    /** "Saint-Malo" and "saint malo" compare equal: lower case, no accents, no punctuation. */
    private fun fold(s: String): String =
        java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()

    private val AREA_TYPES = setOf(
        "city", "town", "village", "municipality", "administrative", "county", "state", "region",
        "suburb", "hamlet",
    )
    private val STOP_TYPES = setOf(
        "stop", "bus_stop", "bus_station", "platform", "tram_stop", "stop_position", "subway_entrance",
    )

    /**
     * Plain word for the kinds of place people meet in results ("Gare", not "train_station");
     * the raw OSM tags stay out of the list. French on a French phone, like [NavPhrases].
     */
    private fun kindLabel(type: String): String? {
        val fr = java.util.Locale.getDefault().language == "fr"
        return when (type.lowercase()) {
            "city", "town" -> if (fr) "Ville" else "Town"
            "village", "hamlet" -> "Village"
            "municipality", "administrative" -> if (fr) "Commune" else "Municipality"
            "suburb", "quarter", "neighbourhood" -> if (fr) "Quartier" else "Neighbourhood"
            "train_station", "station", "halt" -> if (fr) "Gare" else "Station"
            "bus_station" -> if (fr) "Gare routière" else "Bus station"
            "fuel" -> if (fr) "Station-service" else "Fuel"
            "parking" -> "Parking"
            "restaurant" -> "Restaurant"
            "cafe" -> "Café"
            "hotel" -> if (fr) "Hôtel" else "Hotel"
            "residential", "primary", "secondary", "tertiary", "unclassified", "living_street" ->
                if (fr) "Rue" else "Street"
            else -> null
        }
    }

    /** Place rank: city/municipality ≫ village/hamlet ≫ random POI. */
    private fun typeWeight(type: String): Double = when (type.lowercase()) {
        "city", "municipality" -> 100.0
        "town" -> 88.0
        "administrative", "county", "state", "region" -> 70.0
        "suburb", "borough", "quarter", "neighbourhood", "neighborhood" -> 45.0
        "village" -> 28.0
        "hamlet", "isolated_dwelling", "farm", "allotments" -> 8.0
        "locality" -> 22.0
        "highway", "road", "residential" -> 35.0
        "station", "bus_stop", "tram_stop", "subway_entrance" -> 12.0
        else -> 20.0
    }

    /** Larger Photon extent ≈ bigger settlement — useful worldwide importance proxy. */
    private fun extentImportance(p: JSONObject): Double {
        val ext = p.optJSONArray("extent") ?: return 0.0
        if (ext.length() < 4) return 0.0
        val w = abs(ext.getDouble(2) - ext.getDouble(0))
        val h = abs(ext.getDouble(1) - ext.getDouble(3))
        return min(0.9, w * h * 80.0)
    }

    private fun buildPhotonSubtitle(p: JSONObject): String {
        // A street address keeps its postcode with the town: "75002 Paris".
        val town = if (p.optString("housenumber").isNotBlank()) {
            listOf(p.optString("postcode"), p.optString("city")).filter { it.isNotBlank() }.joinToString(" ")
        } else {
            p.optString("city")
        }
        val parts = listOfNotNull(
            town.takeIf { it.isNotBlank() },
            p.optString("county").takeIf { it.isNotBlank() },
            p.optString("state").takeIf { it.isNotBlank() },
            p.optString("country").takeIf { it.isNotBlank() },
        ).distinct()
        val type = kindLabel(p.optString("osm_value"))
        return buildString {
            if (type != null) append(type)
            if (parts.isNotEmpty()) {
                if (isNotEmpty()) append(" · ")
                append(parts.joinToString(", "))
            }
        }.ifBlank { p.optString("country") }
    }

    private fun haversineKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2).let { it * it } +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon / 2).let { it * it }
        return 2 * r * asin(min(1.0, sqrt(a)))
    }

    private data class ScoredPlace(
        val place: MapPlace,
        val type: String,
        val importance: Double,
        val nameMatch: String,
    )
}
