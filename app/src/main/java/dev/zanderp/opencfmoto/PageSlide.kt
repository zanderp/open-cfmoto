package dev.zanderp.opencfmoto

import android.view.View
import android.view.animation.PathInterpolator

/**
 * Slides between two pages of the same screen (tabs, Settings and Map sub-pages, onboarding
 * steps, scanner steps). Forward, the new page comes in from the right while the old one leaves
 * to the left; back, the reverse — the same push as opening a screen. Both pages must share a
 * FrameLayout; they move side by side, so neither needs a background. Before the parent is laid
 * out (first show, restored state) the pages are just swapped. Follows the system animation
 * scale, so "remove animations" turns it into a plain swap too.
 */
object PageSlide {
    private const val DURATION_MS = 280L
    private val easing = PathInterpolator(0.4f, 0f, 0.2f, 1f)

    fun swap(from: View?, to: View, forward: Boolean) {
        val width = (to.parent as? View)?.width ?: 0
        if (from == null || from === to || width == 0 || from.visibility != View.VISIBLE) {
            if (from != null && from !== to) settle(from, visible = false)
            settle(to, visible = true)
            return
        }
        val rtl = to.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val dir = if (forward != rtl) 1f else -1f
        from.animate().cancel()
        to.animate().cancel()
        to.translationX = dir * width
        to.visibility = View.VISIBLE
        to.animate().translationX(0f).setDuration(DURATION_MS).setInterpolator(easing)
            .withEndAction { settle(to, visible = true) }
            .start()
        from.animate().translationX(-dir * width).setDuration(DURATION_MS).setInterpolator(easing)
            .withEndAction { settle(from, visible = false) }
            .start()
    }

    private fun settle(page: View, visible: Boolean) {
        page.animate().cancel()
        page.translationX = 0f
        page.visibility = if (visible) View.VISIBLE else View.GONE
    }
}
