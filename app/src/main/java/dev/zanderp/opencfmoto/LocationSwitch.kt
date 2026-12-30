// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.content.Context
import android.content.Intent
import android.location.LocationManager
import android.provider.Settings
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import com.google.android.gms.common.api.ResolvableApiException
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.LocationSettingsRequest
import com.google.android.gms.location.Priority

/**
 * Asks to switch the phone's location on with Android's own dialog, over the app (the one Google
 * Maps shows). Without Google Play services there is no such dialog: the system's location page
 * opens instead. Create it as a field of the activity: it registers for the dialog's result.
 * [onSwitchedOn] runs once location is on; a refusal does nothing.
 */
class LocationSwitch(private val activity: AppCompatActivity, private val onSwitchedOn: () -> Unit) {

    /** One dialog at a time, however many places ask for it. */
    private var asking = false

    private val dialog = activity.registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult(),
    ) { answered(accepted = it.resultCode == AppCompatActivity.RESULT_OK) }

    private val settingsPage = activity.registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { answered(accepted = false) }

    fun isOn(): Boolean =
        (activity.getSystemService(Context.LOCATION_SERVICE) as LocationManager).isLocationEnabled

    fun ask() {
        if (asking || isOn()) return
        asking = true
        val request = LocationSettingsRequest.Builder()
            .addLocationRequest(LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 2_000L).build())
            .setAlwaysShow(true)
            .build()
        LocationServices.getSettingsClient(activity).checkLocationSettings(request)
            .addOnSuccessListener { answered(accepted = true) }
            .addOnFailureListener { e ->
                if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    asking = false
                    return@addOnFailureListener
                }
                val shown = e is ResolvableApiException && runCatching {
                    dialog.launch(IntentSenderRequest.Builder(e.resolution).build())
                }.isSuccess
                if (!shown) openSettingsPage(e)
            }
    }

    private fun openSettingsPage(cause: Exception) {
        LogBus.log("[LOCATION] no system dialog ($cause), opening the settings page")
        runCatching { settingsPage.launch(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
            .onFailure { asking = false }
    }

    private fun answered(accepted: Boolean) {
        asking = false
        if (isOn()) {
            onSwitchedOn()
        } else if (accepted) {
            // Accepted, but the switch can take a moment to show as on.
            activity.window.decorView.postDelayed({
                if (!activity.isDestroyed && isOn()) onSwitchedOn()
            }, 700L)
        }
    }
}
