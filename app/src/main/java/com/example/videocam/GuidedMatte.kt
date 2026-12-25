package com.example.videocam

import android.graphics.Bitmap
import kotlin.math.max

/**
 * Edge-aware upscale of a coarse alpha matte (MODNet 512) to g x g using the photo itself as the guide
 * (He et al. guided filter, luminance guide). Hair and shoulder edges snap to the real edges of the picture,
 * and the work is limited to the band around the edge, so a busy background can't leak into the mask.
 */
object GuidedMatte {
    fun refine(alpha: FloatArray, s: Int, guide: Bitmap, g: Int): FloatArray {
        val n = g * g
        val px = IntArray(n); guide.getPixels(px, 0, g, 0, 0, g, g)
        val gI = FloatArray(n)
        for (i in 0 until n) { val p = px[i]; gI[i] = (0.299f * ((p shr 16) and 255) + 0.587f * ((p shr 8) and 255) + 0.114f * (p and 255)) / 255f }
        val p0 = up(alpha, s, g)
        val r = max(3, g / 120)
        val eps = 6e-4f
        val scratch = FloatArray(n) // shared by every box filter below
        val mI = box(gI, g, r, scratch); val mP = box(p0, g, r, scratch)
        val ip = FloatArray(n) { gI[it] * p0[it] }; val ii = FloatArray(n) { gI[it] * gI[it] }
        val mIP = box(ip, g, r, scratch); val mII = box(ii, g, r, scratch)
        val a = FloatArray(n); val b = FloatArray(n)
        for (i in 0 until n) {
            val va = (mIP[i] - mI[i] * mP[i]) / (mII[i] - mI[i] * mI[i] + eps)
            a[i] = va; b[i] = mP[i] - va * mI[i]
        }
        val mA = box(a, g, r, scratch); val mB = box(b, g, r, scratch)
        // band around the soft edge: only there the filtered value replaces the plain upscale
        val unc = FloatArray(n) { if (p0[it] > 0.03f && p0[it] < 0.97f) 1f else 0f }
        val band = box(unc, g, r * 2, scratch)
        for (i in 0 until n) {
            val f = (mA[i] * gI[i] + mB[i]).coerceIn(0f, 1f)
            val w = (band[i] * 6f).coerceIn(0f, 1f)
            ip[i] = p0[i] + (f - p0[i]) * w // reuse ip as the output
        }
        return ip
    }

    private fun up(a: FloatArray, s: Int, g: Int): FloatArray {
        val out = FloatArray(g * g); val k = s.toFloat() / g
        val x0 = IntArray(g); val x1 = IntArray(g); val wx = FloatArray(g)
        for (x in 0 until g) { val f = ((x + 0.5f) * k - 0.5f).coerceIn(0f, s - 1f); x0[x] = f.toInt(); x1[x] = minOf(x0[x] + 1, s - 1); wx[x] = f - x0[x] }
        for (y in 0 until g) {
            val f = ((y + 0.5f) * k - 0.5f).coerceIn(0f, s - 1f); val y0 = f.toInt(); val y1 = minOf(y0 + 1, s - 1); val wy = f - y0
            for (x in 0 until g) {
                val t = a[y0 * s + x0[x]] * (1 - wx[x]) + a[y0 * s + x1[x]] * wx[x]
                val u = a[y1 * s + x0[x]] * (1 - wx[x]) + a[y1 * s + x1[x]] * wx[x]
                out[y * g + x] = t * (1 - wy) + u * wy
            }
        }
        return out
    }

    /** Mean over a (2r+1)^2 window (edges clamped), separable running sums. */
    private fun box(src: FloatArray, g: Int, r: Int, tmp: FloatArray): FloatArray {
        val out = FloatArray(g * g)
        val inv = 1f / (2 * r + 1)
        Perf.parallelFor(g) { y ->
            val o = y * g
            var sum = 0f
            for (k in -r..r) sum += src[o + k.coerceIn(0, g - 1)]
            for (x in 0 until g) {
                tmp[o + x] = sum * inv
                sum += src[o + (x + r + 1).coerceAtMost(g - 1)] - src[o + (x - r).coerceAtLeast(0)]
            }
        }
        // vertical pass in 64-column strips: rows are read in order (cache friendly) and strips run in parallel
        val strip = 64
        Perf.parallelFor((g + strip - 1) / strip) { s ->
            val x0 = s * strip; val wdt = minOf(g, x0 + strip) - x0
            val sum = FloatArray(wdt)
            for (k in -r..r) { val o = k.coerceIn(0, g - 1) * g + x0; for (i in 0 until wdt) sum[i] += tmp[o + i] }
            for (y in 0 until g) {
                val o = y * g + x0
                for (i in 0 until wdt) out[o + i] = sum[i] * inv
                val a = (y + r + 1).coerceAtMost(g - 1) * g + x0; val b = (y - r).coerceAtLeast(0) * g + x0
                for (i in 0 until wdt) sum[i] += tmp[a + i] - tmp[b + i]
            }
        }
        return out
    }
}
