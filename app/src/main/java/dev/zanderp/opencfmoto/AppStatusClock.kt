// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

/**
 * Clock handling for the Voge DS800 Rally dash (CLIENT_INFO channel 37504). Opt-in: Setup → Clock lab.
 *
 * CAR_CTRL carries the dash's requests and our replies. If we start a frame of our own there (a
 * heartbeat or CHECK_SN_RESULT) before the dash asks for the time (0x10450), its hour goes to 00
 * whatever we answer; every logged session fits. The likely reason is that the dash takes the stray
 * frame as the answer. So, like Carbit Ride, phone-initiated frames go on CAR_DATA for this dash.
 */
internal object AppStatusClock {
    const val CMD_APP_STATUS = 0x20020
    const val CMD_APP_STATUS_ACK = 0x20021
    const val FIRST_DELAY_MS = 150L
    const val INTERVAL_MS = 1000L

    /** Carbit Ride answers CHECK_SN after an online check, about this much later. */
    const val SN_RESULT_DELAY_MS = 2300L

    /** Values as captured from Carbit Ride 2.5.0. */
    val appStatusBody: ByteArray =
        ("{\"displayRotation\":0,\"width\":720,\"height\":1560," +
            "\"enableAccessibility\":false,\"enableAOAHid\":true,\"mode\":2}").toByteArray(Charsets.UTF_8)

    fun appliesTo(enabled: Boolean, channel: String?): Boolean = enabled && channel?.trim() == "37504"

    /** The default empty ack becomes a full reply here; an explicit Clock lab choice still wins. */
    fun queryMode(applies: Boolean, selected: ClockQueryMode): ClockQueryMode =
        if (applies && selected == ClockQueryMode.EMPTY) ClockQueryMode.ZONTES else selected

    /** Android's JSONObject writes the zone as `America\/Santiago`; keep the bytes identical. */
    fun escapeSlashes(json: ByteArray): ByteArray =
        String(json, Charsets.UTF_8).replace("/", "\\/").toByteArray(Charsets.UTF_8)
}
