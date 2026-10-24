// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.location.LocationManager

/**
 * Decides which location fixes reach the dash map.
 *
 * The dash listens to several providers at once. Without a filter, a network fix (cell / Wi-Fi,
 * often 50–500 m off) landed every couple of seconds on top of a good GPS fix and made the rider
 * arrow jump around. Rules:
 *  - GPS / fused fixes are primary; a network fix only counts when no primary fix came recently.
 *  - A very inaccurate fix is dropped while we still hold a recent, better one.
 *  - Out-of-order fixes are dropped.
 *  - A jump faster than any bike can ride is dropped, unless it keeps happening (we really moved,
 *    e.g. after a tunnel or a long gap) — then it's accepted so the arrow can't get stuck.
 */
class FixFilter {
    private var lastLat = 0.0
    private var lastLon = 0.0
    private var lastAccM = 0f
    private var lastMs = -1L
    private var lastPrimaryMs = -1L
    private var jumpsInARow = 0

    /** [elapsedMs] = fix time on the elapsed-realtime clock; [accuracyM] null when unknown. */
    fun accept(provider: String?, lat: Double, lon: Double, accuracyM: Float?, elapsedMs: Long): Boolean {
        val primary = provider == LocationManager.GPS_PROVIDER || provider == FUSED
        if (lastMs < 0) {
            remember(lat, lon, accuracyM, elapsedMs, primary)
            return true
        }
        if (elapsedMs <= lastMs) return false
        if (!primary && lastPrimaryMs >= 0 && elapsedMs - lastPrimaryMs < PRIMARY_HOLD_MS) return false
        val acc = accuracyM ?: POOR_ACCURACY_M
        val recent = elapsedMs - lastMs < STALE_MS
        if (recent && acc > POOR_ACCURACY_M && acc > lastAccM * 2) return false
        val dist = GpxNav.haversineM(lastLat, lastLon, lat, lon)
        val speed = dist / ((elapsedMs - lastMs) / 1000.0)
        if (speed > MAX_SPEED_MS && dist > acc + lastAccM) {
            jumpsInARow++
            if (jumpsInARow < JUMPS_BEFORE_ACCEPT) return false
        }
        remember(lat, lon, accuracyM, elapsedMs, primary)
        return true
    }

    private fun remember(lat: Double, lon: Double, accuracyM: Float?, elapsedMs: Long, primary: Boolean) {
        lastLat = lat
        lastLon = lon
        lastAccM = accuracyM ?: POOR_ACCURACY_M
        lastMs = elapsedMs
        if (primary) lastPrimaryMs = elapsedMs
        jumpsInARow = 0
    }

    companion object {
        /** LocationManager.FUSED_PROVIDER (API 31) — spelled out so older SDK levels compile it. */
        const val FUSED = "fused"
        private const val PRIMARY_HOLD_MS = 10_000L
        private const val STALE_MS = 10_000L
        private const val POOR_ACCURACY_M = 100f
        private const val MAX_SPEED_MS = 85.0 // ~300 km/h
        private const val JUMPS_BEFORE_ACCEPT = 3
    }
}
