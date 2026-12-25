package com.example.videocam

import android.graphics.ColorMatrix

/**
 * Subtle background tone-down for portrait blur: the background is desaturated a little, darkened a little, given slightly
 * less contrast and its deepest blacks lifted by +0.015, so a 2 px mistake in the hair matte disappears into a soft,
 * natural falloff. It is applied to the blurred background only and blended by the soft alpha edge.
 * Levels: 0 off, 1 subtle (-15% saturation, -0.4 EV), 2 medium (-30%, -0.6 EV), 3 strong (-45%, -0.8 EV).
 */
object BgTone {
    val NAMES = listOf("Off", "Subtle · −15% colour, −0.4 EV", "Medium · −30% colour, −0.6 EV", "Strong · −45% colour, −0.8 EV")
    private val SAT = floatArrayOf(1f, 0.85f, 0.70f, 0.55f)
    private val EV = floatArrayOf(0f, 0.4f, 0.6f, 0.8f)
    private val CON = floatArrayOf(1f, 0.96f, 0.94f, 0.92f)
    const val LIFT = 0.015f

    fun sat(l: Int) = SAT[l.coerceIn(0, 3)]
    /** Gain in display (gamma 2.2) space that equals the EV drop in linear light. */
    fun gain(l: Int) = Math.pow(2.0, -EV[l.coerceIn(0, 3)] / 2.2).toFloat()
    fun contrast(l: Int) = CON[l.coerceIn(0, 3)]

    /** Same tone-down as one 4x5 colour matrix (for the photo path). */
    fun matrix(l: Int): ColorMatrix? {
        if (l <= 0) return null
        val cm = ColorMatrix().apply { setSaturation(sat(l)) }
        val g = gain(l)
        cm.postConcat(ColorMatrix(floatArrayOf(g, 0f, 0f, 0f, 0f, 0f, g, 0f, 0f, 0f, 0f, 0f, g, 0f, 0f, 0f, 0f, 0f, 1f, 0f)))
        val c = contrast(l); val co = 127.5f * (1f - c)
        cm.postConcat(ColorMatrix(floatArrayOf(c, 0f, 0f, 0f, co, 0f, c, 0f, 0f, co, 0f, 0f, c, 0f, co, 0f, 0f, 0f, 1f, 0f)))
        val s = 1f - LIFT; val lo = LIFT * 255f
        cm.postConcat(ColorMatrix(floatArrayOf(s, 0f, 0f, 0f, lo, 0f, s, 0f, 0f, lo, 0f, 0f, s, 0f, lo, 0f, 0f, 0f, 1f, 0f)))
        return cm
    }
}
