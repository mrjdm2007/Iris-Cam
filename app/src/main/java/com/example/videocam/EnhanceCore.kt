package com.example.videocam

import java.io.DataInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * Colour enhancement maths, free of Android classes. Both kinds end as a 33^3 LUT (index (b*33+g)*33+r, RGB).
 *  - auto: levels, white balance, shadow lift and vibrance from simple statistics of a small thumbnail.
 *  - ai: Image-Adaptive-3DLUT (Zeng et al., Apache 2.0): a small network weighs three learned LUTs for this photo.
 */
object EnhanceCore {
    const val N = 33
    const val AI_SIDE = 256

    private fun luma(r: Float, g: Float, b: Float) = 0.2126f * r + 0.7152f * g + 0.0722f * b

    /** Finishes a LUT (in place): richer muted colours, calmer skin, shadows never pulled down. */
    fun vivid(lut: FloatArray, n: Int = N): FloatArray {
        for (node in 0 until n * n * n) {
            val r = (node % n) / (n - 1f)
            val g = (node / n % n) / (n - 1f)
            val b = (node / (n * n)) / (n - 1f)
            val i = node * 3
            var nr = lut[i]; var ng = lut[i + 1]; var nb = lut[i + 2]
            val before = luma(r, g, b)
            val after = luma(nr, ng, nb)
            // gentle toe: give back whatever the model took from dark tones
            if (before < 0.3f && after < before) {
                val back = (before - after) * (1f - before / 0.3f)
                nr += back; ng += back; nb += back
            }
            val y = luma(nr, ng, nb)
            val hi = maxOf(nr, ng, nb)
            val sat = if (hi > 0f) ((hi - minOf(nr, ng, nb)) / hi).coerceIn(0f, 1f) else 0f
            // skin: input hues from red to orange-yellow with moderate saturation
            val top = maxOf(r, g, b)
            val chroma = top - minOf(r, g, b)
            var skin = 0f
            if (top == r && g >= b && chroma > 0.02f) {
                val hue = 60f * (g - b) / chroma
                val s = chroma / top
                skin = (1f - kotlin.math.abs(hue - 25f) / 30f).coerceIn(0f, 1f) * ((0.75f - s) / 0.2f).coerceIn(0f, 1f)
            }
            val boost = 1f + 0.22f * (1f - sat) * (1f - skin)
            val keep = 0.5f * skin // skin goes half way back to the captured colour, at the new brightness
            fun finish(c: Float, src: Float): Float {
                val rich = y + (c - y) * boost
                return (rich + (y + (src - before) - rich) * keep).coerceIn(0f, 1f)
            }
            lut[i] = finish(nr, r)
            lut[i + 1] = finish(ng, g)
            lut[i + 2] = finish(nb, b)
        }
        return lut
    }

    /** [px] = ARGB pixels of a thumbnail. */
    fun autoLut(px: IntArray, shadows: Float = 0f, contrast: Float = 0f, colour: Float = 0f, warmth: Float = 0f, n: Int = N): FloatArray {
        val hist = IntArray(256)
        var sumY = 0.0; var sumSat = 0.0
        var wr = 0.0; var wg = 0.0; var wb = 0.0; var wn = 0
        for (p in px) {
            val r = ((p shr 16) and 255) / 255f
            val g = ((p shr 8) and 255) / 255f
            val b = (p and 255) / 255f
            val y = luma(r, g, b)
            hist[(y * 255f).toInt().coerceIn(0, 255)]++
            sumY += y
            val hi = maxOf(r, g, b)
            sumSat += if (hi > 0f) (hi - minOf(r, g, b)) / hi else 0f
            // only near-neutral mid tones say something about the light's colour (not grass, sky or red walls)
            if (y > 0.08f && hi < 0.95f && hi - minOf(r, g, b) < 0.35f * hi) { wr += r; wg += g; wb += b; wn++ }
        }
        fun percentile(q: Double): Float {
            var seen = 0
            for (i in 0..255) { seen += hist[i]; if (seen >= px.size * q) return i / 255f }
            return 1f
        }
        // the limits keep night scenes and flat subjects from being stretched hard
        val black = percentile(0.01).coerceAtMost(0.12f) * 0.8f
        val white = 1f - (1f - percentile(0.99).coerceAtLeast(0.80f)) * 0.8f
        val meanY = (sumY / px.size).toFloat()
        // very dark scenes are night: lifting them fully would mostly raise noise
        val night = ((meanY - 0.05f) / 0.15f).coerceIn(0.35f, 1f)
        val lift = ((0.45f - meanY) * 1.5f).coerceIn(0f, 0.5f) * night
        // a gentle S-curve only for flat pictures
        val spread = percentile(0.95) - percentile(0.05)
        val punch = ((0.65f - spread) * 0.6f).coerceIn(0f, 0.2f)
        val vib = (0.35f - (sumSat / px.size).toFloat()).coerceIn(0f, 0.3f)
        var gr = 1f; var gg = 1f; var gb = 1f
        if (wn > px.size / 10) {
            val grey = (wr + wg + wb) / 3.0
            fun gain(v: Double) = if (v > 0.0) (1.0 + (grey / v - 1.0) * 0.6).toFloat().coerceIn(0.9f, 1.1f) else 1f
            gr = gain(wr); gg = gain(wg); gb = gain(wb)
        }
        // the user's fine tune on top of the measured correction
        gr *= 1f + 0.08f * warmth
        gb *= 1f - 0.08f * warmth
        val open = lift + 0.45f * shadows
        val curve = punch + 0.35f * contrast
        val out = FloatArray(n * n * n * 3)
        var i = 0
        for (bi in 0 until n) for (gi in 0 until n) for (ri in 0 until n) {
            fun level(v: Int, gain: Float) = ((v / (n - 1f) * gain - black) / (white - black)).coerceIn(0f, 1f)
            var r = level(ri, gr); var g = level(gi, gg); var b = level(bi, gb)
            val y = luma(r, g, b)
            if (y > 0f) {
                val lifted = y + open * y * (1f - y) * (1f - y)
                val curved = lifted + curve * (lifted * lifted * (3f - 2f * lifted) - lifted)
                // never scale past white in one channel, which would shift the hue
                val k = minOf(curved / y, 1f / maxOf(r, g, b))
                r *= k; g *= k; b *= k
            }
            val hi = maxOf(r, g, b)
            val sat = if (hi > 0f) (hi - minOf(r, g, b)) / hi else 0f
            val skin = r > g && g > b && sat in 0.15f..0.65f
            val boost = (1f + vib * (1f - sat) * (if (skin) 0.3f else 1f)) * (1f + colour * (if (skin) 0.15f else 0.35f))
            val y2 = luma(r, g, b)
            out[i++] = (y2 + (r - y2) * boost).coerceIn(0f, 1f)
            out[i++] = (y2 + (g - y2) * boost).coerceIn(0f, 1f)
            out[i++] = (y2 + (b - y2) * boost).coerceIn(0f, 1f)
        }
        return out
    }

    private fun toLinear(v: Float) = if (v <= 0.04045f) v / 12.92f else Math.pow((v + 0.055) / 1.055, 2.4).toFloat()
    private fun toSrgb(v: Float) = if (v <= 0.0031308f) v * 12.92f else (1.055 * Math.pow(v.toDouble(), 1.0 / 2.4) - 0.055).toFloat()

    /**
     * Rich Colour: all maths in linear light, sRGB encoding only at the end. Levels from the 0.5 / 99.5 percentiles,
     * vibrance plus a little subtractive density, and an overall blend that depends on how flat the scene is.
     */
    fun richLut(px: IntArray, iso: Int, shadows: Float, contrast: Float, colour: Float, warmth: Float, n: Int = N): FloatArray {
        val hist = IntArray(256)
        var sumY = 0.0
        var wr = 0.0; var wg = 0.0; var wb = 0.0; var wn = 0
        for (p in px) {
            val r = ((p shr 16) and 255) / 255f; val g = ((p shr 8) and 255) / 255f; val b = (p and 255) / 255f
            val y = luma(r, g, b)
            hist[(y * 255f).toInt().coerceIn(0, 255)]++
            sumY += y
            val hi = maxOf(r, g, b)
            if (y > 0.08f && hi < 0.95f && hi - minOf(r, g, b) < 0.35f * hi) { wr += toLinear(r); wg += toLinear(g); wb += toLinear(b); wn++ }
        }
        fun percentile(q: Double): Float {
            var seen = 0
            for (i in 0..255) { seen += hist[i]; if (seen >= px.size * q) return i / 255f }
            return 1f
        }
        val meanY = (sumY / px.size).toFloat()
        val low = percentile(0.005)
        val spread = percentile(0.95) - percentile(0.05)
        // 0 = punchy, 1 = flat or hazy
        val flat = maxOf((0.65f - spread) / 0.35f, (low - 0.02f) / 0.08f).coerceIn(0f, 1f)
        // night and high ISO stay closer to the original
        val calm = minOf(((meanY - 0.05f) / 0.20f).coerceIn(0f, 1f), ((3200 - iso) / 2400f).coerceIn(0f, 1f))
        val blend = 0.35f + 0.40f * flat * calm
        val levels = 0.5f + 0.2f * flat * calm
        val black = toLinear(low.coerceAtMost(0.12f)) * levels
        val white = 1f - (1f - toLinear(percentile(0.995).coerceAtLeast(0.80f))) * levels
        var gr = 1f; var gg = 1f; var gb = 1f
        if (wn > px.size / 10) {
            val grey = (wr + wg + wb) / 3.0
            fun gain(v: Double) = if (v > 0.0) (1.0 + (grey / v - 1.0) * 0.5).toFloat().coerceIn(0.85f, 1.15f) else 1f
            gr = gain(wr); gg = gain(wg); gb = gain(wb)
        }
        gr *= 1f + 0.12f * warmth
        gb *= 1f - 0.12f * warmth
        val power = 1.0 + 0.10 * flat + 0.25 * contrast
        val vib = (0.25f + 0.15f * flat) * (1f + colour)
        val out = FloatArray(n * n * n * 3)
        var i = 0
        for (bi in 0 until n) for (gi in 0 until n) for (ri in 0 until n) {
            val sr = ri / (n - 1f); val sg = gi / (n - 1f); val sb = bi / (n - 1f)
            fun level(v: Float, gain: Float) = ((toLinear(v) * gain - black) / (white - black)).coerceIn(0f, 1f)
            var r = level(sr, gr); var g = level(sg, gg); var b = level(sb, gb)
            var y = luma(r, g, b)
            if (y > 0f) {
                // contrast around middle grey with a soft shoulder, so lamps and skies keep their colour
                var v = (0.18 * Math.pow(y / 0.18, power)).toFloat()
                v += shadows * 0.5f * y * (1f - y) * (1f - y)
                if (v > 0.75f) v = 0.75f + 0.25f * (1f - Math.exp(-(v - 0.75) / 0.25).toFloat()) + (v - 0.75f).coerceAtLeast(0f) * 0.1f
                val k = minOf(v.coerceAtLeast(0f) / y, 1f / maxOf(r, g, b))
                r *= k; g *= k; b *= k
                y = luma(r, g, b)
            }
            val hi = maxOf(sr, sg, sb)
            val sat = if (hi > 0f) (hi - minOf(sr, sg, sb)) / hi else 0f
            val skin = sr > sg && sg > sb && sat in 0.15f..0.65f
            val boost = 1f + vib * (1f - sat) * (if (skin) 0.3f else 1f)
            val dense = 1f - 0.12f * ((sat - 0.6f) / 0.4f).coerceIn(0f, 1f)
            fun put(c: Float, src: Float) {
                val e = toSrgb(((y + (c - y) * boost) * dense).coerceIn(0f, 1f))
                out[i++] = (src + (e - src) * blend).coerceIn(0f, 1f)
            }
            put(r, sr); put(g, sg); put(b, sb)
        }
        return out
    }

    private class Conv(val w: FloatArray, val bias: FloatArray, val inC: Int, val outC: Int, val k: Int) {
        var scale: FloatArray? = null
        var shift: FloatArray? = null
    }

    class Model(stream: InputStream) {
        private val data = DataInputStream(stream)
        private fun floats(n: Int): FloatArray {
            val bytes = ByteArray(n * 4).also { data.readFully(it) }
            return FloatArray(n).also { ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(it) }
        }
        private fun conv(i: Int, o: Int, k: Int, norm: Boolean): Conv {
            val c = Conv(floats(o * i * k * k), floats(o), i, o, k)
            if (norm) { c.scale = floats(o); c.shift = floats(o) }
            return c
        }
        private val layers = listOf(conv(3, 16, 3, true), conv(16, 32, 3, true), conv(32, 64, 3, true),
            conv(64, 128, 3, true), conv(128, 128, 3, false))
        private val head = conv(128, 3, 8, false)
        private val luts = Array(3) { floats(3 * N * N * N) }

        /** The three LUT weights for a [AI_SIDE] x [AI_SIDE] ARGB picture. */
        fun weights(px: IntArray): FloatArray {
            require(px.size == AI_SIDE * AI_SIDE)
            var side = AI_SIDE
            var x = FloatArray(3 * side * side)
            for (i in px.indices) {
                x[i] = ((px[i] shr 16) and 255) / 255f
                x[side * side + i] = ((px[i] shr 8) and 255) / 255f
                x[2 * side * side + i] = (px[i] and 255) / 255f
            }
            for (c in layers) {
                val os = side / 2
                val out = FloatArray(c.outC * os * os)
                for (o in 0 until c.outC) {
                    val base = o * os * os
                    for (i in 0 until os * os) out[base + i] = c.bias[o]
                    for (ic in 0 until c.inC) for (ky in 0..2) for (kx in 0..2) {
                        val w = c.w[((o * c.inC + ic) * 3 + ky) * 3 + kx]
                        val src = ic * side * side
                        for (y in 0 until os) {
                            val sy = y * 2 + ky - 1
                            if (sy < 0 || sy >= side) continue
                            val row = src + sy * side
                            for (xx in (if (kx == 0) 1 else 0) until os) out[base + y * os + xx] += w * x[row + xx * 2 + kx - 1]
                        }
                    }
                    for (i in 0 until os * os) if (out[base + i] < 0f) out[base + i] *= 0.2f // leaky ReLU
                    val s = c.scale
                    if (s != null) { // instance norm
                        var mean = 0.0
                        for (i in 0 until os * os) mean += out[base + i]
                        mean /= os * os
                        var variance = 0.0
                        for (i in 0 until os * os) { val d = out[base + i] - mean; variance += d * d }
                        val inv = (1.0 / sqrt(variance / (os * os) + 1e-5)).toFloat()
                        val m = mean.toFloat()
                        for (i in 0 until os * os) out[base + i] = (out[base + i] - m) * inv * s[o] + c.shift!![o]
                    }
                }
                x = out
                side = os
            }
            return FloatArray(3) { o ->
                var v = head.bias[o]
                val n = head.inC * side * side
                for (i in 0 until n) v += head.w[o * n + i] * x[i]
                v
            }
        }

        /** The photo's LUT: the weighted sum of the three, re-ordered from [channel][b][g][r] to interleaved RGB. */
        fun lut(px: IntArray): FloatArray {
            val w = weights(px)
            val n3 = N * N * N
            val out = FloatArray(n3 * 3)
            val step = 1f / (N - 1)
            for (i in 0 until n3) {
                val input = floatArrayOf((i % N) * step, (i / N % N) * step, (i / (N * N)) * step)
                // ease off in the brightest tones so skies and lamps keep their detail
                val t = ((maxOf(input[0], input[1], input[2]) - 0.8f) / 0.2f).coerceIn(0f, 1f)
                val keep = 1f - 0.6f * t * t * (3f - 2f * t)
                for (c in 0..2) {
                    val v = (w[0] * luts[0][c * n3 + i] + w[1] * luts[1][c * n3 + i] + w[2] * luts[2][c * n3 + i]).coerceIn(0f, 1f)
                    out[i * 3 + c] = input[c] + (v - input[c]) * keep
                }
            }
            return out
        }
    }
}
