package com.example.videocam

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin

/** Sound Studio settings. [bands] are dB per EQ band, [ceilingDb] is the hard peak limit in dBFS. */
data class AudioSettings(
    val enabled: Boolean = false,
    val bands: FloatArray = FloatArray(AudioDsp.FREQS.size),
    val gainDb: Float = 0f,
    val ceilingDb: Float = -1f,
    val lowCutHz: Int = 0,
    val gateDb: Float = -90f,  // -90 = gate off
    val humHz: Int = 0,        // 0 = off, else mains frequency to notch out
    val compressor: Int = 0    // 0 = off, 1..3 = light to strong
)

/**
 * Mono 16-bit chain: low cut, 8-band peaking EQ, input gain, noise gate, limiter with a hard ceiling.
 * No Android classes, so it can be tested on a desktop. One instance per audio stream (it keeps filter state).
 */
class AudioDsp(private val rate: Int) {
    companion object {
        /** Saved bands as 8 values. Settings from the older 16-band EQ are carried over, not reset. */
        fun fit(saved: List<Float>?): FloatArray = when (saved?.size) {
            8 -> saved.toFloatArray()
            16 -> intArrayOf(2, 3, 5, 6, 8, 9, 11, 12).map { saved[it] }.toFloatArray()
            else -> FloatArray(8)
        }

        val FREQS = intArrayOf(63, 125, 250, 500, 1000, 2000, 4000, 8000)

        val PRESETS: List<Pair<String, FloatArray>> = listOf(
            "Flat" to FloatArray(8),
            "Voice / interview" to floatArrayOf(-8f, -3f, -1f, 0f, 2f, 3f, 2f, -1f),
            "Warm podcast" to floatArrayOf(-3f, 2f, 2f, -1f, 0f, 2f, 1f, 0f),
            "Music" to floatArrayOf(3f, 2f, 0f, -1f, 0f, 1f, 2f, 3f),
            "Outdoor / wind cut" to floatArrayOf(-12f, -8f, -2f, 0f, 1f, 2f, 0f, -1f),
            "Bright" to floatArrayOf(0f, 0f, 0f, 0f, 1f, 2f, 3f, 4f),
            "Bass boost" to floatArrayOf(6f, 4f, 2f, 0f, 0f, 0f, 0f, 0f)
        )
    }

    private class Biquad(val b0: Float, val b1: Float, val b2: Float, val a1: Float, val a2: Float) {
        private var z1 = 0f
        private var z2 = 0f
        fun run(x: Float): Float {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }
    }

    private var current: AudioSettings? = null
    private var filters = arrayOf<Biquad>()
    private var gain = 1f
    private var ceiling = 1f
    private var gate = 0f
    private var envelope = 0f
    private var gateGain = 1f
    private var limitGain = 1f
    private val release = exp(-1.0 / (0.12 * rate)).toFloat()
    private val gateRelease = exp(-1.0 / (0.15 * rate)).toFloat()
    private val gateSlew = 1f - exp(-1.0 / (0.01 * rate)).toFloat()

    private fun db(v: Float) = 10f.pow(v / 20f)

    private fun peaking(f: Int, gainDb: Float): Biquad {
        val a = 10.0.pow(gainDb / 40.0)
        val w = 2.0 * Math.PI * f / rate
        val alpha = sin(w) / (2.0 * 1.4) // about one octave wide
        val a0 = 1.0 + alpha / a
        return Biquad(((1.0 + alpha * a) / a0).toFloat(), (-2.0 * cos(w) / a0).toFloat(), ((1.0 - alpha * a) / a0).toFloat(),
            (-2.0 * cos(w) / a0).toFloat(), ((1.0 - alpha / a) / a0).toFloat())
    }

    private fun notch(f: Int): Biquad {
        val w = 2.0 * Math.PI * f / rate
        val alpha = sin(w) / (2.0 * 12.0)
        val a0 = 1.0 + alpha
        val c = (-2.0 * cos(w) / a0).toFloat()
        return Biquad((1.0 / a0).toFloat(), c, (1.0 / a0).toFloat(), c, ((1.0 - alpha) / a0).toFloat())
    }

    private var level = 0f
    private val compAttack = 1f - exp(-1.0 / (0.008 * rate)).toFloat()
    private val compRelease = 1f - exp(-1.0 / (0.2 * rate)).toFloat()

    private fun highPass(f: Int): Biquad {
        val w = 2.0 * Math.PI * f / rate
        val alpha = sin(w) / (2.0 * 0.7071)
        val c = cos(w)
        val a0 = 1.0 + alpha
        return Biquad(((1.0 + c) / 2.0 / a0).toFloat(), (-(1.0 + c) / a0).toFloat(), ((1.0 + c) / 2.0 / a0).toFloat(),
            (-2.0 * c / a0).toFloat(), ((1.0 - alpha) / a0).toFloat())
    }

    private fun configure(s: AudioSettings) {
        current = s
        val list = ArrayList<Biquad>()
        if (s.lowCutHz > 0) list.add(highPass(s.lowCutHz))
        if (s.humHz > 0) for (h in 1..3) list.add(notch(s.humHz * h))
        for (i in FREQS.indices) if (FREQS[i] < rate * 0.45f && abs(s.bands.getOrElse(i) { 0f }) >= 0.25f) list.add(peaking(FREQS[i], s.bands[i]))
        filters = list.toTypedArray()
        gain = db(s.gainDb)
        ceiling = db(s.ceilingDb.coerceAtMost(0f))
        gate = if (s.gateDb > -89f) db(s.gateDb) else 0f
    }

    /** One sample in -1..1. Never returns anything beyond the ceiling. */
    private fun step(input: Float): Float {
        var x = input
        for (f in filters) x = f.run(x)
        x *= gain
        if (gate > 0f) {
            envelope = maxOf(abs(x), envelope * gateRelease)
            gateGain += ((if (envelope >= gate) 1f else 0.1f) - gateGain) * gateSlew
            x *= gateGain
        }
        val comp = current?.compressor ?: 0
        if (comp > 0) {
            val a = abs(x)
            level += (a - level) * (if (a > level) compAttack else compRelease)
            val threshold = db(-14f - 4f * comp) // -18 / -22 / -26 dBFS
            if (level > threshold) x *= (level / threshold).pow(1f / (comp + 1) - 1f) // 2:1 / 3:1 / 4:1
            x *= db(2f * comp) // make-up gain
        }
        // limiter: turns down at once, recovers over about 120 ms
        val level = abs(x) * limitGain
        if (level > ceiling) limitGain = ceiling / abs(x) else limitGain = 1f - (1f - limitGain) * release
        return (x * limitGain).coerceIn(-ceiling, ceiling)
    }

    /** Processes [count] samples of [data] in place. */
    fun process(s: AudioSettings, data: ShortArray, count: Int) {
        if (!s.enabled) return
        if (s !== current) configure(s)
        for (i in 0 until count) data[i] = (step(data[i] / 32768f) * 32767f).toInt().toShort()
    }
}
