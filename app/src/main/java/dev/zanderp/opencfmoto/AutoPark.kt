// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat

/**
 * Remembers where the bike is parked without being asked: once the dash has really shown a picture,
 * losing it (ignition off, Stop) means the bike stays here. Watches [ConnectionState].
 *
 * The link also drops for a moment now and then while riding. Moving, nothing is saved and the next
 * change of state tries again; standing still, the spot is simply replaced at the next stop.
 */
object AutoPark {
    private const val FRESH_MS = 20_000L
    /** Underground there is no new position: the last one, at the entrance, is the useful one. */
    private const val USABLE_MS = 5 * 60_000L
    private const val MOVING_MPS = 5f

    private val main = Handler(Looper.getMainLooper())
    private var app: Context? = null
    /** The dash was live since the last spot saved. */
    private var linked = false
    private var pending: CancellationSignal? = null

    /** The home page, to show the new spot at once. */
    var onSaved: (() -> Unit)? = null

    fun init(context: Context) {
        app = context.applicationContext
    }

    /** Any thread. */
    fun onPhase(phase: Phase) {
        val ctx = app ?: return
        val lost = phase == Phase.RECONNECTING || phase == Phase.WAITING_FOR_BIKE ||
            phase == Phase.STOPPED || phase == Phase.ERROR
        if (!lost && phase != Phase.STREAMING) return
        // Read now: a moment later the service may be gone, and with it the right to a position.
        val last = if (lost) runCatching { PhoneLocation.lastKnown(ctx) }.getOrNull() else null
        main.post { if (lost) onLost(ctx, last) else onLive() }
    }

    private fun onLive() {
        linked = true
        pending?.cancel()
        pending = null
    }

    private fun onLost(ctx: Context, last: Location?) {
        if (!linked || pending != null || !AppSettings.autoPark(ctx) || !PhoneLocation.granted(ctx)) return
        if (last != null && age(last) < FRESH_MS && last.accuracy <= 50f) {
            save(ctx, last)
            return
        }
        val signal = CancellationSignal()
        pending = signal
        val provider = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            LocationManager.FUSED_PROVIDER
        } else {
            LocationManager.GPS_PROVIDER
        }
        try {
            LocationManagerCompat.getCurrentLocation(
                ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager,
                provider, signal, ContextCompat.getMainExecutor(ctx),
            ) { fix ->
                if (pending !== signal) return@getCurrentLocation
                pending = null
                val at = fix ?: last?.takeIf { age(it) < USABLE_MS && it.accuracy <= 150f }
                if (at != null) save(ctx, at) else LogBus.log("[park] bike left, but no position to save")
            }
        } catch (e: Exception) {
            pending = null
            LogBus.log("[park] no position: $e")
        }
    }

    private fun save(ctx: Context, at: Location) {
        if (at.hasSpeed() && at.speed > MOVING_MPS && age(at) < FRESH_MS) {
            LogBus.log("[park] link lost while riding: not parked")
            return
        }
        linked = false
        MapPlaces.setParked(ctx, MapPlace(ctx.getString(R.string.dash_parked), at.latitude, at.longitude, "parking"))
        LogBus.log("[park] bike parked where the link ended")
        onSaved?.invoke()
    }

    private fun age(at: Location) = System.currentTimeMillis() - at.time
}
