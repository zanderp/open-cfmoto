package dev.zanderp.opencfmoto

import android.view.HapticFeedbackConstants
import android.view.View

/** The short click of the system navigation buttons, for the tab bar and the back arrows. */
fun View.navHaptic() {
    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
}
