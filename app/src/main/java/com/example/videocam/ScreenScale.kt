package com.example.videocam

import android.content.Context
import android.content.res.Configuration
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The camera layout was drawn for a phone 428 dp wide and about 950 dp long. On other phones the whole interface is
 * scaled by one factor, so every control keeps the same proportions: no overlaps on small screens and no wide empty
 * gaps on large ones. Tablets (600 dp and up) are left alone.
 */
object ScreenScale {
    fun wrap(base: Context): Context {
        val c = base.resources.configuration
        val short = c.smallestScreenWidthDp
        if (short <= 0 || short >= 600) return base
        val long = maxOf(c.screenWidthDp, c.screenHeightDp)
        val k = minOf(short / 428f, long / 880f).coerceIn(0.72f, 1.12f)
        if (abs(k - 1f) < 0.03f && c.fontScale <= 1.15f) return base
        val o = Configuration()
        o.densityDpi = (c.densityDpi * k).roundToInt()
        o.fontScale = minOf(c.fontScale, 1.15f) // very large system fonts would push labels out of their buttons
        return base.createConfigurationContext(o)
    }
}
