package com.example.videocam

import android.animation.TimeInterpolator
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The motion of a real damped spring, as an animation curve. [damping] below 1 overshoots and settles (lower is
 * bouncier). The curve starts at rest at 0 and ends exactly at 1.
 */
class Spring(damping: Float) : TimeInterpolator {
    private val z = damping.coerceIn(0.1f, 0.99f)
    private val w = 6.9f / z // stiff enough that the swing has died away by the end of the animation
    private val wd = w * sqrt(1f - z * z)
    private val rest = 1f - at(1f)

    private fun at(t: Float) = 1f - exp(-z * w * t) * (cos(wd * t) + z * w / wd * sin(wd * t))

    override fun getInterpolation(input: Float) = at(input) + rest * input

    companion object {
        val BOUNCY = Spring(0.45f) // buttons and things that pop in
        val SMOOTH = Spring(0.8f) // panels and lists: barely overshoots
    }
}
