// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.net.Uri
import java.net.HttpURLConnection

/** What a shared text points at. */
sealed interface Shared {
    /** An exact spot: straight to its route. */
    data class Place(val place: MapPlace) : Shared
    /** Only words: the rider picks from the results. */
    data class Words(val query: String) : Shared
}

/**
 * Reads what Google Maps shares: a name and a short link. The link leads to a longer address that
 * holds the coordinates, or only the place's name and street address.
 */
object SharedPlace {
    private const val NUM = "(-?\\d{1,3}\\.\\d+)"
    private val LINK = Regex("https?://\\S+")
    private val PAIR = Regex("^\\s*$NUM\\s*,\\s*\\+?$NUM\\s*$")
    /** The place itself; "@lat,lon" is only where the map was looking, so it is not used. */
    private val PIN = Regex("!3d$NUM!4d$NUM")
    private val GOOGLE = Regex("(^|\\.)(goo\\.gl|google\\.[a-z]{2,3}(\\.[a-z]{2})?)$")
    private val QUERY_KEYS = listOf("q", "query", "destination", "daddr", "ll")
    private val TOWN = Regex("^\\d{5}\\s+")
    private const val MAX_HOPS = 6

    /** Blocking; null when there is nothing to look for. */
    fun read(text: String, near: Pair<Double, Double>?): Shared? {
        val words = text.replace(LINK, " ").lines().map { it.trim() }.filter { it.isNotEmpty() }
        val name = words.firstOrNull().orEmpty()
        val link = LINK.find(text)?.value
        if (link == null) {
            pair(text)?.let { return Shared.Place(MapPlace(text.trim(), it.first, it.second, "")) }
            return words.joinToString(" ").takeIf { it.isNotBlank() }?.let { Shared.Words(it) }
        }
        val found = runCatching { follow(link) }
            .onFailure { LogBus.log("[share] link not read: ${it.javaClass.simpleName}") }
            .getOrNull()
        found?.at?.let { (lat, lon) ->
            val label = name.ifBlank { found.words?.substringBefore(',').orEmpty() }
                .ifBlank { NominatimSearch.addressAt(lat, lon) ?: String.format(java.util.Locale.US, "%.5f, %.5f", lat, lon) }
            return Shared.Place(MapPlace(label, lat, lon, ""))
        }
        // "Name, 5 Rue X, 75007 Paris": the street address after the name finds the exact door.
        val full = found?.words?.takeIf { it.isNotBlank() } ?: words.joinToString(", ")
        val parts = full.split(',').map { it.trim() }
        val door = parts.indexOfFirst { it.firstOrNull()?.isDigit() == true && it.any(Char::isLetter) }
        if (door >= 0) {
            val address = parts.drop(door).joinToString(" ")
            runCatching { NominatimSearch.search(address, near?.first, near?.second) }.getOrNull()
                ?.firstOrNull { it.category == "house" }
                ?.let { hit ->
                    val label = name.ifBlank { if (door > 0) parts[0] else hit.name }
                    return Shared.Place(hit.copy(name = label, subtitle = "${hit.name}, ${hit.subtitle}"))
                }
        }
        // The whole text first, then the name in its town, then the address alone: the first that
        // finds something (its results are kept, the screen shows them at once).
        val town = parts.firstOrNull { TOWN.containsMatchIn(it) }?.replace(TOWN, "").orEmpty()
        val tries = listOf(full, "${name.ifBlank { parts[0] }} $town".trim(), parts.drop(1).joinToString(" "))
            .filter { it.isNotBlank() }.distinct()
        val query = tries.firstOrNull { q ->
            runCatching { NominatimSearch.search(q, near?.first, near?.second) }.getOrDefault(emptyList()).isNotEmpty()
        } ?: tries.firstOrNull()
        return query?.let { Shared.Words(it) }
    }

    private class Found(val at: Pair<Double, Double>?, val words: String?)

    /** Goes from redirect to redirect, only between Google's own addresses, until one tells the place. */
    private fun follow(link: String): Found? {
        var uri = Uri.parse(link)
        var best: Found? = null
        for (hop in 0..MAX_HOPS) {
            // The cookie question stands in front of the address wanted.
            if (uri.host.orEmpty().startsWith("consent.")) {
                uri = uri.getQueryParameter("continue")?.let(Uri::parse) ?: return best
            }
            if (uri.scheme == "http") uri = uri.buildUpon().scheme("https").build()
            if (uri.scheme != "https" || !GOOGLE.containsMatchIn(uri.host.orEmpty())) return best
            read(uri)?.let { found ->
                if (found.at != null) return found
                best = found
            }
            val next = redirect(uri.toString()) ?: return best
            uri = if (Uri.parse(next).isAbsolute) Uri.parse(next) else uri.buildUpon().encodedPath(null).encodedQuery(null).build()
                .let { Uri.parse(it.toString().trimEnd('/') + next) }
        }
        return best
    }

    private fun redirect(url: String): String? {
        val conn = AppHttp.openUrl(url)
        return try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 6_000
            conn.readTimeout = 6_000
            if (conn.responseCode in 300..399) conn.getHeaderField("Location") else null
        } finally {
            (conn as HttpURLConnection).disconnect()
        }
    }

    private fun read(uri: Uri): Found? {
        val query = QUERY_KEYS.firstNotNullOfOrNull { k ->
            runCatching { uri.getQueryParameter(k) }.getOrNull()?.takeIf { it.isNotBlank() }
        }
        val path = uri.pathSegments
        val named = path.indexOfFirst { it == "place" || it == "search" }
            .takeIf { it >= 0 }?.let { path.getOrNull(it + 1) }
            ?.replace('+', ' ')?.takeUnless { it.startsWith("@") || it.startsWith("data=") }
        val at = PIN.findAll(uri.toString()).lastOrNull()?.let(::coordinates)
            ?: query?.let(::pair) ?: named?.let(::pair)
        val words = named ?: query
        return if (at == null && words == null) null else Found(at, words?.takeIf { pair(it) == null })
    }

    private fun pair(text: String): Pair<Double, Double>? = PAIR.find(text)?.let(::coordinates)

    private fun coordinates(m: MatchResult): Pair<Double, Double>? {
        val lat = m.groupValues[1].toDoubleOrNull() ?: return null
        val lon = m.groupValues[2].toDoubleOrNull() ?: return null
        return if (lat in -90.0..90.0 && lon in -180.0..180.0) lat to lon else null
    }
}
