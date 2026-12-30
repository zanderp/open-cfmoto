package dev.zanderp.opencfmoto

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator

/**
 * Guided first run: welcome → every permission in one prompt → Android Auto head-unit setup →
 * pair the bike. Replaces the old all-in-one Setup screen on first launch and can be reopened from
 * Settings. Finishing marks [SetupActivity.hasSeen] so it doesn't come back on its own.
 */
class OnboardingActivity : AppCompatActivity() {

    private enum class Page { WELCOME, PERMISSIONS, ANDROID_AUTO, BIKE }

    /** A permissions-page row and the runtime permissions it stands for (asked together). */
    private class PermRow(val rowId: Int, val stateId: Int, val permissions: List<String>)

    private var page = Page.WELCOME
    private lateinit var permRows: List<PermRow>

    /**
     * Permissions already shown in a system prompt. One refused there can be asked again while
     * Android still offers a rationale; after that, the row leads to the app's settings instead.
     */
    private val asked = mutableSetOf<String>()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { refreshPermissions() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableLightEdgeToEdge()
        setContentView(R.layout.activity_onboarding)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.onboarding_root)) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }

        val nearby = SetupHelper.nearbyPermissions()
        permRows = buildList {
            add(
                PermRow(
                    R.id.perm_row_location, R.id.perm_state_location,
                    listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                ),
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(
                    PermRow(
                        R.id.perm_row_notifications, R.id.perm_state_notifications,
                        listOf(Manifest.permission.POST_NOTIFICATIONS),
                    ),
                )
            }
            add(PermRow(R.id.perm_row_camera, R.id.perm_state_camera, SetupHelper.scanPermissions()))
            if (nearby.isNotEmpty()) add(PermRow(R.id.perm_row_nearby, R.id.perm_state_nearby, nearby))
            add(PermRow(R.id.perm_row_mic, R.id.perm_state_mic, listOf(Manifest.permission.RECORD_AUDIO)))
        }
        // Rows for permissions this Android version grants at install time stay hidden.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            hide(R.id.perm_row_notifications, R.id.perm_divider_notifications)
        }
        if (nearby.isEmpty()) hide(R.id.perm_row_nearby, R.id.perm_divider_nearby)

        for (row in permRows) findViewById<View>(row.rowId).setOnClickListener { requestRow(row) }
        findViewById<View>(R.id.perm_row_overlay).setOnClickListener {
            SetupHelper.requestOverlayPermission(this)
        }
        findViewById<View>(R.id.ob_open_settings).setOnClickListener { SetupHelper.openAppSettings(this) }
        findViewById<View>(R.id.ob_aa_install).setOnClickListener { SetupHelper.openAndroidAuto(this) }
        findViewById<View>(R.id.ob_aa_open).setOnClickListener { SetupHelper.openAndroidAutoSettings(this) }
        findViewById<View>(R.id.ob_back).setOnClickListener {
            it.navHaptic()
            goBack()
        }
        findViewById<View>(R.id.ob_primary).setOnClickListener { onPrimary() }
        findViewById<View>(R.id.ob_secondary).setOnClickListener { onSecondary() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = goBack()
        })

        savedInstanceState?.getStringArrayList(STATE_ASKED)?.let { asked.addAll(it) }
        val saved = savedInstanceState?.getString(STATE_PAGE)
        show(Page.entries.firstOrNull { it.name == saved } ?: Page.WELCOME)
    }

    override fun onResume() {
        super.onResume()
        // Back from app settings, the overlay screen or the Play Store: reflect what changed.
        refreshPermissions()
        refreshAndroidAuto()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_PAGE, page.name)
        outState.putStringArrayList(STATE_ASKED, ArrayList(asked))
    }

    private fun show(target: Page) {
        val from = page
        page = target
        val pages = mapOf(
            Page.WELCOME to R.id.ob_page_welcome,
            Page.PERMISSIONS to R.id.ob_page_perms,
            Page.ANDROID_AUTO to R.id.ob_page_aa,
            Page.BIKE to R.id.ob_page_bike,
        )
        for ((p, id) in pages) if (p != target && p != from) findViewById<View>(id).visibility = View.GONE
        PageSlide.swap(
            findViewById(pages.getValue(from)),
            findViewById(pages.getValue(target)),
            forward = target.ordinal >= from.ordinal,
        )
        findViewById<View>(R.id.ob_back).visibility = if (target == Page.WELCOME) View.INVISIBLE else View.VISIBLE
        val count = Page.entries.size
        findViewById<TextView>(R.id.ob_step).text = getString(R.string.ob_step, target.ordinal + 1, count)
        findViewById<LinearProgressIndicator>(R.id.ob_progress)
            .setProgressCompat((target.ordinal + 1) * 100 / count, true)
        refreshPermissions()
        refreshAndroidAuto()
    }

    private fun goBack() {
        if (page == Page.WELCOME) finish() else show(Page.entries[page.ordinal - 1])
    }

    private fun onPrimary() {
        when (page) {
            Page.WELCOME -> show(Page.PERMISSIONS)
            Page.PERMISSIONS -> {
                val fresh = permRows.filter { row -> row.permissions.any { !granted(it) && it !in asked } }
                if (fresh.isNotEmpty()) request(fresh.flatMap { it.permissions }) else show(Page.ANDROID_AUTO)
            }
            Page.ANDROID_AUTO -> show(Page.BIKE)
            Page.BIKE -> finishOnboarding(scan = true)
        }
    }

    private fun onSecondary() {
        if (page == Page.BIKE) finishOnboarding(scan = false) else show(Page.ANDROID_AUTO)
    }

    /** Tap on a row: ask for just that one, or open app settings once Android stops prompting. */
    private fun requestRow(row: PermRow) {
        val missing = row.permissions.filterNot { granted(it) }
        when {
            missing.isEmpty() -> Unit
            missing.any { it !in asked || shouldShowRequestPermissionRationale(it) } -> request(row.permissions)
            else -> SetupHelper.openAppSettings(this)
        }
    }

    private fun request(permissions: List<String>) {
        asked.addAll(permissions)
        permissionLauncher.launch(permissions.distinct().toTypedArray())
    }

    private fun granted(permission: String) = SetupHelper.isGranted(this, permission)

    private fun refreshPermissions() {
        for (row in permRows) setState(row.stateId, row.permissions.all { granted(it) })
        setState(R.id.perm_state_overlay, SetupHelper.canAutoResume(this))
        val refused = permRows.any { row -> row.permissions.any { !granted(it) && it in asked } }
        findViewById<View>(R.id.ob_perm_denied).visibility = if (refused) View.VISIBLE else View.GONE
        findViewById<View>(R.id.ob_open_settings).visibility = if (refused) View.VISIBLE else View.GONE
        updateButtons()
    }

    private fun setState(stateId: Int, ok: Boolean) {
        findViewById<ImageView>(stateId).apply {
            setImageResource(if (ok) R.drawable.ic_check_circle else R.drawable.ic_circle_outline)
            setColorFilter(ContextCompat.getColor(context, if (ok) R.color.status_live else R.color.outline_strong))
            contentDescription = getString(if (ok) R.string.ob_granted else R.string.ob_not_granted)
        }
    }

    private fun refreshAndroidAuto() {
        val installed = SetupHelper.isAndroidAutoInstalled(this)
        findViewById<View>(R.id.ob_aa_missing).visibility = if (installed) View.GONE else View.VISIBLE
    }

    private fun updateButtons() {
        val askAll = page == Page.PERMISSIONS &&
            permRows.any { row -> row.permissions.any { !granted(it) && it !in asked } }
        findViewById<MaterialButton>(R.id.ob_primary).setText(
            when (page) {
                Page.WELCOME -> R.string.ob_start
                Page.PERMISSIONS -> if (askAll) R.string.ob_allow_all else R.string.ob_continue
                Page.ANDROID_AUTO -> R.string.ob_continue
                Page.BIKE -> R.string.ob_scan
            },
        )
        findViewById<MaterialButton>(R.id.ob_secondary).apply {
            visibility = if (askAll || page == Page.BIKE) View.VISIBLE else View.GONE
            setText(if (page == Page.BIKE) R.string.ob_later else R.string.ob_skip)
        }
    }

    private fun hide(vararg ids: Int) {
        for (id in ids) findViewById<View>(id).visibility = View.GONE
    }

    /** Done: remember it, then either open the QR scanner on the home screen or just go home. */
    private fun finishOnboarding(scan: Boolean) {
        SetupActivity.markSeen(this)
        if (scan) {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(MainActivity.EXTRA_START_SCAN, true),
            )
        }
        finish()
    }

    companion object {
        private const val STATE_PAGE = "page"
        private const val STATE_ASKED = "asked"

        fun start(ctx: Context) {
            ctx.startActivity(Intent(ctx, OnboardingActivity::class.java))
        }
    }
}
