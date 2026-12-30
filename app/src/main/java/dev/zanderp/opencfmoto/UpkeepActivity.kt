// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.Manifest
import android.app.DatePickerDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import java.text.DateFormat
import java.util.Calendar
import java.util.Date
import java.util.UUID

/** Garage ▸ Maintenance and fuel: the odometer, the tank, what to do on the bike and what was done. */
class UpkeepActivity : AppCompatActivity() {

    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableLightEdgeToEdge()
        setContentView(R.layout.activity_upkeep)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.upkeep_root)) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }
        findViewById<View>(R.id.upkeep_back).setOnClickListener {
            it.navHaptic()
            finish()
        }
        findViewById<View>(R.id.upkeep_odo).setOnClickListener { askOdometer() }
        findViewById<View>(R.id.upkeep_filled).setOnClickListener { filledUp(it) }
        findViewById<View>(R.id.upkeep_stations).setOnClickListener { startActivity(GpxActivity.fuelIntent(this)) }
        findViewById<View>(R.id.upkeep_remind).setOnClickListener { askRemind() }
        findViewById<View>(R.id.upkeep_add).setOnClickListener { editTask(null) }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val odo = Upkeep.odometer(this)
        val odoSet = Upkeep.odometerSet(this)
        bindRow(
            findViewById(R.id.upkeep_odo), R.drawable.ic_speed,
            if (odoSet) Upkeep.dist(this, odo) else getString(R.string.upkeep_odo_unset),
            getString(
                when {
                    !AppSettings.logTrips(this) -> R.string.upkeep_odo_off
                    odoSet -> R.string.upkeep_odo_desc
                    else -> R.string.upkeep_odo_unset_desc
                },
            ),
        )

        val fuel = Upkeep.fuel(this)
        val remind = Upkeep.fuelRemind(this)
        val left = fuel?.let { it.remindM - it.sinceM }
        findViewById<TextView>(R.id.upkeep_fuel_title).text = when {
            left == null -> getString(R.string.upkeep_fuel_none)
            left > 0 -> getString(R.string.upkeep_fuel_left, Upkeep.dist(this, left))
            else -> getString(R.string.upkeep_fuel_now)
        }
        findViewById<TextView>(R.id.upkeep_fuel_title).setTextColor(
            getColor(if (left != null && left <= 0) R.color.status_error else R.color.text_primary),
        )
        findViewById<TextView>(R.id.upkeep_fuel_desc).text =
            if (fuel == null) getString(R.string.upkeep_fuel_none_desc)
            else getString(R.string.upkeep_fuel_since, Upkeep.dist(this, fuel.sinceM))
        findViewById<ProgressBar>(R.id.upkeep_fuel_bar).apply {
            isVisible = left != null
            progress = if (left == null) 0 else (left * 100 / remind).toInt().coerceIn(0, 100)
            progressTintList = ColorStateList.valueOf(
                getColor(if (progress <= 15) R.color.status_error else R.color.ink),
            )
        }
        findViewById<MaterialButton>(R.id.upkeep_remind).text =
            getString(R.string.upkeep_fuel_remind, Upkeep.dist(this, remind))

        val tasks = findViewById<LinearLayout>(R.id.upkeep_tasks)
        tasks.removeAllViews()
        Upkeep.tasks(this).forEach { t ->
            val state = t.state(odo)
            addRow(tasks, R.drawable.ic_wrench, Upkeep.label(this, t), describe(this, t)).apply {
                when (state) {
                    Upkeep.State.DUE -> badge(this, getString(R.string.upkeep_badge_due), R.color.status_error)
                    Upkeep.State.SOON -> badge(this, getString(R.string.upkeep_badge_soon), R.color.status_busy)
                    else -> {}
                }
                setOnClickListener { taskMenu(t) }
            }
        }

        val entries = Upkeep.log(this)
        findViewById<View>(R.id.upkeep_log_label).isVisible = entries.isNotEmpty()
        findViewById<View>(R.id.upkeep_log_card).isVisible = entries.isNotEmpty()
        val log = findViewById<LinearLayout>(R.id.upkeep_log)
        log.removeAllViews()
        entries.forEach { e ->
            addRow(log, R.drawable.ic_check, e.label, "${date(e.at)} · ${Upkeep.dist(this, e.m)}")
                .setOnClickListener { confirmForget(e) }
        }
    }

    private fun addRow(box: LinearLayout, icon: Int, title: String, desc: String): View {
        if (box.childCount > 0) layoutInflater.inflate(R.layout.item_row_divider, box, true)
        val row = layoutInflater.inflate(R.layout.item_upkeep_row, box, false)
        box.addView(row)
        bindRow(row, icon, title, desc)
        return row
    }

    private fun bindRow(row: View, icon: Int, title: String, desc: String) {
        row.findViewById<ImageView>(R.id.row_icon).setImageResource(icon)
        row.findViewById<TextView>(R.id.row_title).text = title
        row.findViewById<TextView>(R.id.row_desc).text = desc
    }

    // ---- fuel ----

    private fun filledUp(button: View) {
        button.navHaptic()
        val before = Upkeep.filledUp(this)
        refresh()
        Snackbar.make(findViewById(R.id.upkeep_root), R.string.upkeep_fuel_noted, Snackbar.LENGTH_LONG)
            .setAction(R.string.upkeep_undo) {
                Upkeep.restoreFuel(this, before)
                refresh()
            }
            .show()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun askRemind() {
        val field = numberField(
            getString(R.string.upkeep_distance_hint, Upkeep.unitLabel(this)),
            Upkeep.toUnits(this, Upkeep.fuelRemind(this)),
        )
        dialog(R.string.upkeep_fuel_remind_title, R.string.upkeep_fuel_remind_help, field) {
            val v = field.number()?.takeIf { it > 0 } ?: return@dialog false
            Upkeep.setFuelRemind(this, Upkeep.fromUnits(this, v))
            true
        }
    }

    // ---- odometer ----

    private fun askOdometer(then: (() -> Unit)? = null) {
        val field = numberField(
            getString(R.string.upkeep_odo_hint, Upkeep.unitLabel(this)),
            if (Upkeep.odometerSet(this)) Upkeep.toUnits(this, Upkeep.odometer(this)) else null,
        )
        dialog(R.string.upkeep_odo_title, R.string.upkeep_odo_help, field) {
            val v = field.number() ?: return@dialog false
            Upkeep.setOdometer(this, Upkeep.fromUnits(this, v))
            then?.invoke()
            true
        }
    }

    // ---- maintenance ----

    private fun taskMenu(t: Upkeep.Task) {
        panel(Upkeep.label(this, t), describe(this, t)) {
            button(R.id.dlg_primary, R.string.upkeep_done) {
                if (Upkeep.odometerSet(this@UpkeepActivity)) markDone(t) else askOdometer { markDone(t) }
                true
            }
            button(R.id.dlg_second, R.string.upkeep_edit) { editTask(t); true }
            button(R.id.dlg_danger, R.string.upkeep_delete) {
                confirm(getString(R.string.upkeep_delete_title, Upkeep.label(this@UpkeepActivity, t)), null) {
                    Upkeep.remove(this@UpkeepActivity, t.id)
                }
                true
            }
        }
    }

    private fun markDone(t: Upkeep.Task) {
        val at = Calendar.getInstance()
        val km = numberField(
            getString(R.string.upkeep_odo_hint, Upkeep.unitLabel(this)),
            Upkeep.toUnits(this, Upkeep.odometer(this)),
        )
        val day = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = getString(R.string.upkeep_done_on, date(at.timeInMillis))
            setTextColor(getColor(R.color.text_primary))
            strokeColor = ColorStateList.valueOf(getColor(R.color.ink))
            setIconResource(R.drawable.ic_calendar)
            iconTint = ColorStateList.valueOf(getColor(R.color.text_primary))
            setOnClickListener {
                DatePickerDialog(
                    this@UpkeepActivity,
                    { _, y, m, d ->
                        at.set(y, m, d)
                        text = getString(R.string.upkeep_done_on, date(at.timeInMillis))
                    },
                    at[Calendar.YEAR], at[Calendar.MONTH], at[Calendar.DAY_OF_MONTH],
                ).apply { datePicker.maxDate = System.currentTimeMillis() }.show()
            }
        }
        dialog(R.string.upkeep_done, R.string.upkeep_done_help, km, day) {
            val v = km.number() ?: return@dialog false
            // Unchanged: keep the exact metres, not the rounded figure shown.
            val odo = Upkeep.odometer(this)
            Upkeep.done(this, t, if (v == Upkeep.toUnits(this, odo)) odo else Upkeep.fromUnits(this, v), at.timeInMillis)
            true
        }
    }

    private fun editTask(t: Upkeep.Task?) {
        val name = EditText(this).apply {
            hint = getString(R.string.upkeep_name_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            t?.let { setText(Upkeep.label(context, it)) }
        }
        val every = numberField(
            getString(R.string.upkeep_every_hint, Upkeep.unitLabel(this)), t?.everyM?.let { Upkeep.toUnits(this, it) },
        )
        val months = numberField(getString(R.string.upkeep_months_hint), t?.months?.toLong())
        dialog(if (t == null) R.string.upkeep_add else R.string.upkeep_edit, R.string.upkeep_edit_help, name, every, months) {
            val label = name.text.toString().trim()
            val m = every.number()?.takeIf { it > 0 }?.let { Upkeep.fromUnits(this, it) }
            val mo = months.number()?.takeIf { it in 1..240 }?.toInt()
            if (label.isEmpty()) {
                name.error = getString(R.string.upkeep_name_needed)
                return@dialog false
            }
            if (m == null && mo == null) {
                every.error = getString(R.string.upkeep_every_needed)
                return@dialog false
            }
            val base = t ?: Upkeep.Task(UUID.randomUUID().toString(), label, m, mo)
            // A built-in name left alone stays translated.
            val kept = if (t != null && label == Upkeep.label(this, t)) t.name else label
            Upkeep.put(this, base.copy(name = kept, everyM = m, months = mo, warned = false))
            true
        }
    }

    private fun confirmForget(e: Upkeep.Entry) {
        confirm(getString(R.string.upkeep_forget_title), "${e.label}\n${date(e.at)} · ${Upkeep.dist(this, e.m)}") {
            Upkeep.forget(this, e)
        }
    }

    // ---- dialogs ----

    private fun numberField(label: String, value: Long?) = EditText(this).apply {
        hint = label
        inputType = InputType.TYPE_CLASS_NUMBER
        filters = arrayOf(android.text.InputFilter.LengthFilter(7))
        value?.let { setText(it.toString()) }
        setSelectAllOnFocus(true)
    }

    private fun EditText.number(): Long? =
        text.toString().trim().toLongOrNull().also { if (it == null) error = getString(R.string.upkeep_number_needed) }

    /** A dialog being built: its fields and its full-width buttons (a button returning true closes it). */
    private inner class Panel(val view: View, val fields: LinearLayout) {
        var close: () -> Unit = {}

        fun button(id: Int, label: Int, onTap: () -> Boolean) {
            view.findViewById<MaterialButton>(id).apply {
                isVisible = true
                setText(label)
                setOnClickListener { if (onTap()) close() }
            }
        }
    }

    private fun panel(title: String, help: String?, build: Panel.() -> Unit) {
        val view = layoutInflater.inflate(R.layout.dialog_upkeep, null)
        view.findViewById<TextView>(R.id.dlg_title).text = title
        view.findViewById<TextView>(R.id.dlg_help).apply {
            text = help
            isVisible = help != null
        }
        val panel = Panel(view, view.findViewById(R.id.dlg_fields)).apply(build)
        val d = MaterialAlertDialogBuilder(this).setView(view).show()
        panel.close = {
            d.dismiss()
            refresh()
        }
    }

    private fun confirm(title: String, text: String?, onDelete: () -> Unit) = panel(title, text) {
        button(R.id.dlg_primary, R.string.upkeep_delete) { onDelete(); true }
        view.findViewById<MaterialButton>(R.id.dlg_primary).backgroundTintList =
            ColorStateList.valueOf(getColor(R.color.status_error))
        button(R.id.dlg_second, R.string.dash_cancel) { true }
    }

    /** [save] returns false to keep the dialog open (a field is missing). */
    private fun dialog(title: Int, help: Int, vararg inputs: View, save: () -> Boolean) = panel(getString(title), getString(help)) {
        val gap = (10 * resources.displayMetrics.density).toInt()
        inputs.forEach {
            // A label above each field: once filled in, a placeholder no longer says what it is.
            if (it is EditText) {
                fields.addView(TextView(this@UpkeepActivity).apply {
                    text = it.hint
                    textSize = 14f
                    setTextColor(getColor(R.color.text_primary))
                    setPadding(gap / 3, gap, 0, 0)
                })
                it.hint = null
            }
            fields.addView(it, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        button(R.id.dlg_primary, R.string.garage_save, save)
        button(R.id.dlg_second, R.string.dash_cancel) { true }
    }

    companion object {
        fun start(ctx: Context) = ctx.startActivity(Intent(ctx, UpkeepActivity::class.java))

        /** Pill at the end of an [R.layout.item_upkeep_row]; null hides it. */
        fun badge(row: View, text: String?, color: Int = R.color.status_error) {
            row.findViewById<TextView>(R.id.row_badge).apply {
                isVisible = text != null
                this.text = text
                backgroundTintList = ColorStateList.valueOf(context.getColor(color))
                setTextColor(context.getColor(if (color == R.color.status_busy) R.color.text_primary else R.color.white))
            }
        }

        private fun date(at: Long): String = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(at))

        private fun describe(ctx: Context, t: Upkeep.Task): String {
            val odo = Upkeep.odometer(ctx)
            val left = t.leftM(odo)
            val due = t.dueAt()
            return when (t.state(odo)) {
                Upkeep.State.UNKNOWN -> ctx.getString(R.string.upkeep_unknown)
                Upkeep.State.DUE -> ctx.getString(
                    R.string.upkeep_due_now,
                    if (left != null && left <= 0) Upkeep.dist(ctx, -left) else date(due!!),
                ).takeIf { left == null || left < -1000 } ?: ctx.getString(R.string.upkeep_due)
                else -> listOfNotNull(
                    left?.let { ctx.getString(R.string.upkeep_in, Upkeep.dist(ctx, it)) },
                    due?.let { ctx.getString(R.string.upkeep_before, date(it)) },
                ).joinToString(" · ").replaceFirstChar { it.uppercase() }
            }
        }

        /** The Garage tab's line: what matters most right now. */
        fun summary(ctx: Context): String {
            val fuel = Upkeep.fuel(ctx)
            if (fuel != null && fuel.sinceM >= fuel.remindM) return ctx.getString(R.string.upkeep_fuel_now)
            val odo = Upkeep.odometer(ctx)
            val tasks = Upkeep.tasks(ctx)
            val next = tasks.firstOrNull { it.state(odo) == Upkeep.State.DUE }
                ?: tasks.firstOrNull { it.state(odo) == Upkeep.State.SOON }
            return when {
                next != null -> Upkeep.label(ctx, next) + " : " + describe(ctx, next).replaceFirstChar { it.lowercase() }
                fuel != null -> ctx.getString(R.string.upkeep_fuel_left, Upkeep.dist(ctx, fuel.remindM - fuel.sinceM))
                tasks.any { it.doneAt != null } -> ctx.getString(R.string.upkeep_all_good)
                else -> ctx.getString(R.string.upkeep_garage_desc)
            }
        }
    }
}
