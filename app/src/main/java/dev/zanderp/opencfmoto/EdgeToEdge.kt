package dev.zanderp.opencfmoto

import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge

/**
 * Edge-to-edge with dark status/navigation-bar icons. The phone UI is always light, so the default
 * [enableEdgeToEdge] (which follows system dark mode) would draw white icons on a white page.
 */
fun ComponentActivity.enableLightEdgeToEdge() = enableEdgeToEdge(
    statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
    navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
)
