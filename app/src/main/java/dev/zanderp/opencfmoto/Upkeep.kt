// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale
import kotlin.math.roundToLong

/**
 * The maintenance log and the fuel reminder. Both live on the metres [TripRecorder] measures:
 * they move an odometer the rider set once, and a counter that restarts at each fill-up.
 */
object Upkeep {
    enum class State { UNKNOWN, OK, SOON, DUE }

    /** [name] is null for a built-in task (its label is translated). Distances are metres. */
    data class Task(
        val id: String,
        val name: String?,
        val everyM: Long?,
        val months: Int?,
        val doneM: Long? = null,
        val doneAt: Long? = null,
        val warned: Boolean = false,
    ) {
        fun leftM(odoM: Long): Long? = if (everyM != null && doneM != null) doneM + everyM - odoM else null

        fun dueAt(): Long? = if (months != null && doneAt != null) {
            Calendar.getInstance().apply { timeInMillis = doneAt; add(Calendar.MONTH, months) }.timeInMillis
        } else {
            null
        }

        fun state(odoM: Long, now: Long = System.currentTimeMillis()): State {
            if (doneAt == null) return State.UNKNOWN
            val left = leftM(odoM)
            val due = dueAt()
            return when {
                (left != null && left <= 0) || (due != null && due <= now) -> State.DUE
                (left != null && left <= minOf(everyM!! / 10, SOON_M)) ||
                    (due != null && due - now <= SOON_MS) -> State.SOON
                else -> State.OK
            }
        }
    }

    data class Entry(val taskId: String, val label: String, val m: Long, val at: Long)

    data class Fuel(val sinceM: Long, val remindM: Long, val nextM: Long)

    private const val PREFS = "upkeep"
    private const val KEY_ODO = "odo_m"
    private const val KEY_ODO_SET = "odo_set"
    private const val KEY_TASKS = "tasks"
    private const val KEY_LOG = "log"
    private const val KEY_FUEL = "fuel_m"
    private const val KEY_FUEL_REMIND = "fuel_remind_m"
    private const val KEY_FUEL_NEXT = "fuel_next_m"

    private const val SOON_M = 500_000L
    private const val SOON_MS = 14L * 24 * 3600 * 1000
    /** The 450 SR-S does about 311 km on its 14 L: this leaves some 60 km to find a station. */
    private const val DEFAULT_REMIND_M = 250_000L
    private const val REMIND_AGAIN_M = 30_000L
    private const val FLUSH_M = 200.0

    private const val CHANNEL = "upkeep"
    private const val NOTIF_FUEL = 7301
    private const val NOTIF_TASKS = 7302

    /** CFMOTO's schedule for the 450 SR-S; every interval can be changed. */
    private val DEFAULTS = listOf(
        Task("chain_lube", null, 600_000, null),
        Task("chain_tension", null, 1_000_000, null),
        Task("oil", null, 5_000_000, 6),
        Task("service", null, 10_000_000, 12),
        Task("valves", null, 40_000_000, null),
    )

    /** Metres ridden and not written yet. */
    private var pending = 0.0

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---- units ----

    private fun unitM(ctx: Context) = if (MapPrefs.units(ctx) == MapUnits.IMPERIAL) 1609.344 else 1000.0

    fun unitLabel(ctx: Context) = if (MapPrefs.units(ctx) == MapUnits.IMPERIAL) "mi" else "km"

    fun toUnits(ctx: Context, m: Long): Long = (m / unitM(ctx)).roundToLong()

    fun fromUnits(ctx: Context, v: Long): Long = (v * unitM(ctx)).roundToLong()

    fun dist(ctx: Context, m: Long): String =
        String.format(Locale.getDefault(), "%,d", toUnits(ctx, m)) + "\u00A0" + unitLabel(ctx)

    // ---- distance ----

    /** The recorder measured [metres] more on the bike. */
    @Synchronized
    fun ride(ctx: Context, metres: Double) {
        pending += metres
        if (pending >= FLUSH_M) flush(ctx)
    }

    /** The bike stopped (or the ride was saved): a good time to say what is due. */
    @Synchronized
    fun rideOver(ctx: Context) {
        flush(ctx)
        warnTasks(ctx.applicationContext)
    }

    private fun flush(ctx: Context) {
        val add = pending.toLong()
        if (add <= 0) return
        pending -= add
        val p = prefs(ctx)
        p.edit().apply {
            putLong(KEY_ODO, p.getLong(KEY_ODO, 0) + add)
            if (p.contains(KEY_FUEL)) putLong(KEY_FUEL, p.getLong(KEY_FUEL, 0) + add)
        }.apply()
        warnFuel(ctx.applicationContext)
    }

    fun odometerSet(ctx: Context) = prefs(ctx).getBoolean(KEY_ODO_SET, false)

    fun odometer(ctx: Context): Long = prefs(ctx).getLong(KEY_ODO, 0)

    @Synchronized
    fun setOdometer(ctx: Context, m: Long) {
        pending = 0.0
        prefs(ctx).edit().putLong(KEY_ODO, m).putBoolean(KEY_ODO_SET, true).apply()
    }

    // ---- fuel ----

    /** Null until the first fill-up is noted: without it there is nothing to count from. */
    fun fuel(ctx: Context): Fuel? {
        val p = prefs(ctx)
        if (!p.contains(KEY_FUEL)) return null
        val remind = fuelRemind(ctx)
        return Fuel(p.getLong(KEY_FUEL, 0), remind, p.getLong(KEY_FUEL_NEXT, remind))
    }

    fun fuelRemind(ctx: Context): Long = prefs(ctx).getLong(KEY_FUEL_REMIND, DEFAULT_REMIND_M)

    /** Full tank now. Returns what was there, for [restoreFuel]. */
    @Synchronized
    fun filledUp(ctx: Context): Fuel? {
        flush(ctx)
        val before = fuel(ctx)
        prefs(ctx).edit().putLong(KEY_FUEL, 0).putLong(KEY_FUEL_NEXT, fuelRemind(ctx)).apply()
        notifications(ctx).cancel(NOTIF_FUEL)
        return before
    }

    @Synchronized
    fun restoreFuel(ctx: Context, before: Fuel?) {
        prefs(ctx).edit().apply {
            if (before == null) remove(KEY_FUEL).remove(KEY_FUEL_NEXT)
            else putLong(KEY_FUEL, before.sinceM).putLong(KEY_FUEL_NEXT, before.nextM)
        }.apply()
    }

    @Synchronized
    fun setFuelRemind(ctx: Context, m: Long) {
        prefs(ctx).edit().putLong(KEY_FUEL_REMIND, m).putLong(KEY_FUEL_NEXT, m).apply()
    }

    private fun warnFuel(app: Context) {
        val f = fuel(app) ?: return
        if (f.sinceM < f.nextM) return
        prefs(app).edit().putLong(KEY_FUEL_NEXT, f.sinceM + REMIND_AGAIN_M).apply()
        LogBus.log("[upkeep] fuel reminder")
        val title = app.getString(R.string.upkeep_fuel_notif_title)
        notify(
            app, NOTIF_FUEL, title,
            app.getString(R.string.upkeep_fuel_notif_text, dist(app, f.sinceM)),
            GpxActivity.fuelIntent(app),
        )
        if (MapPrefs.voicePrompts(app)) speakOnce(app, title)
    }

    // ---- maintenance ----

    @Synchronized
    fun tasks(ctx: Context): List<Task> {
        val raw = prefs(ctx).getString(KEY_TASKS, null) ?: return DEFAULTS
        return runCatching {
            val a = JSONArray(raw)
            (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                fun long(k: String) = if (o.has(k)) o.getLong(k) else null
                Task(
                    id = o.getString("id"),
                    name = if (o.has("name")) o.getString("name") else null,
                    everyM = long("every"),
                    months = long("months")?.toInt(),
                    doneM = long("doneM"),
                    doneAt = long("doneAt"),
                    warned = o.optBoolean("warned"),
                )
            }
        }.getOrDefault(DEFAULTS)
    }

    private fun saveTasks(ctx: Context, list: List<Task>) {
        val a = JSONArray()
        list.forEach { t ->
            a.put(
                JSONObject().put("id", t.id).put("warned", t.warned).apply {
                    t.name?.let { put("name", it) }
                    t.everyM?.let { put("every", it) }
                    t.months?.let { put("months", it) }
                    t.doneM?.let { put("doneM", it) }
                    t.doneAt?.let { put("doneAt", it) }
                },
            )
        }
        prefs(ctx).edit().putString(KEY_TASKS, a.toString()).apply()
    }

    /** Add [task], or replace the one with its id. */
    @Synchronized
    fun put(ctx: Context, task: Task) {
        val all = tasks(ctx)
        saveTasks(ctx, if (all.any { it.id == task.id }) all.map { if (it.id == task.id) task else it } else all + task)
    }

    @Synchronized
    fun remove(ctx: Context, id: String) = saveTasks(ctx, tasks(ctx).filter { it.id != id })

    /** How many things to do now: overdue tasks, and the fill-up. */
    fun dueCount(ctx: Context): Int {
        val odo = odometer(ctx)
        return tasks(ctx).count { it.state(odo) == State.DUE } + (if (fuel(ctx)?.let { it.sinceM >= it.remindM } == true) 1 else 0)
    }

    fun label(ctx: Context, t: Task): String = t.name ?: ctx.getString(
        when (t.id) {
            "chain_lube" -> R.string.upkeep_task_chain_lube
            "chain_tension" -> R.string.upkeep_task_chain_tension
            "oil" -> R.string.upkeep_task_oil
            "service" -> R.string.upkeep_task_service
            else -> R.string.upkeep_task_valves
        },
    )

    @Synchronized
    fun done(ctx: Context, task: Task, m: Long, at: Long) {
        // More than the odometer shows: the odometer was behind.
        if (m > odometer(ctx)) setOdometer(ctx, m)
        saveLog(ctx, log(ctx) + Entry(task.id, label(ctx, task), m, at))
        refreshDone(ctx, task.id)
    }

    @Synchronized
    fun forget(ctx: Context, entry: Entry) {
        saveLog(ctx, log(ctx) - entry)
        refreshDone(ctx, entry.taskId)
    }

    /** A task counts from the furthest entry of the log, whatever order they were noted in. */
    private fun refreshDone(ctx: Context, id: String) {
        val task = tasks(ctx).firstOrNull { it.id == id } ?: return
        val last = log(ctx).filter { it.taskId == id }.maxWithOrNull(compareBy({ it.m }, { it.at }))
        put(ctx, task.copy(doneM = last?.m, doneAt = last?.at, warned = false))
    }

    /** What was done, most recent first. */
    fun log(ctx: Context): List<Entry> = runCatching {
        val a = JSONArray(prefs(ctx).getString(KEY_LOG, "[]"))
        (0 until a.length()).map { i ->
            a.getJSONObject(i).let { Entry(it.getString("id"), it.getString("label"), it.getLong("m"), it.getLong("at")) }
        }
    }.getOrDefault(emptyList()).sortedWith(compareByDescending<Entry> { it.at }.thenByDescending { it.m })

    private fun saveLog(ctx: Context, list: List<Entry>) {
        val a = JSONArray()
        list.forEach { a.put(JSONObject().put("id", it.taskId).put("label", it.label).put("m", it.m).put("at", it.at)) }
        prefs(ctx).edit().putString(KEY_LOG, a.toString()).apply()
    }

    private fun warnTasks(app: Context) {
        val odo = odometer(app)
        val due = tasks(app).filter { it.state(odo) == State.DUE }
        if (due.none { !it.warned }) return
        due.forEach { put(app, it.copy(warned = true)) }
        LogBus.log("[upkeep] maintenance due: ${due.size}")
        notify(
            app, NOTIF_TASKS, app.getString(R.string.upkeep_task_notif_title),
            due.joinToString(", ") { label(app, it) },
            Intent(app, UpkeepActivity::class.java),
        )
    }

    // ---- telling the rider ----

    private fun notifications(ctx: Context) = ctx.getSystemService(NotificationManager::class.java)

    private fun notify(app: Context, id: Int, title: String, text: String, open: Intent) {
        try {
            val nm = notifications(app)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, app.getString(R.string.upkeep_channel), NotificationManager.IMPORTANCE_HIGH),
            )
            val pi = PendingIntent.getActivity(
                app, id, open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            nm.notify(
                id,
                Notification.Builder(app, CHANNEL)
                    .setSmallIcon(if (id == NOTIF_FUEL) R.drawable.ic_fuel else R.drawable.ic_wrench)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(Notification.BigTextStyle().bigText(text))
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build(),
            )
        } catch (e: Exception) {
            LogBus.log("[upkeep] notification failed: $e")
        }
    }

    /** One sentence in the helmet, then the voice is released. */
    private fun speakOnce(app: Context, text: String) {
        var tts: TextToSpeech? = null
        tts = TextToSpeech(app) { status ->
            val t = tts ?: return@TextToSpeech
            if (status != TextToSpeech.SUCCESS) {
                t.shutdown()
                return@TextToSpeech
            }
            t.language = Locale.getDefault()
            t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) = t.shutdown()
                @Deprecated("Deprecated in Java")
                override fun onError(id: String?) = t.shutdown()
            })
            t.speak(text, TextToSpeech.QUEUE_ADD, null, "upkeep")
        }
    }
}
