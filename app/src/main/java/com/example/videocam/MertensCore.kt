package com.example.videocam

import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Mertens-Kautz-Van Reeth exposure fusion ("Exposure Fusion", 2007), written without Android classes so the maths
 * can be unit-tested on a plain JVM.
 *
 * What is implemented:
 *  - per-pixel quality weights: local contrast x colour saturation x well-exposedness (each with its own exponent),
 *  - a Gaussian pyramid of the weights and a Laplacian pyramid of every exposure, blended level by level and collapsed,
 *    so the hand-over between exposures happens at the right spatial scale (no halos, no visible seams),
 *  - sub-pixel hand-shake alignment (median-threshold-bitmap search, then a Lucas-Kanade refinement),
 *  - ghost suppression for moving subjects (brightness-transfer-function consistency test against the reference frame),
 *  - a gentle tone finish (black/white point, soft S-curve, saturation) so the result does not look flat or "HDR-ish",
 *  - an Ultra HDR gain map that is consistent with the finished SDR picture.
 *
 * Memory: the pyramid runs at a working resolution (~2 MP). Full resolution is produced in horizontal strips:
 *   out = sum_k Wk * Ik(full)  +  upsample( fusedPyramidResult - sum_k Wk * Ik(work) )
 * which keeps the pyramid's smooth tonal result (the low frequencies, where halos come from) and takes the fine
 * detail from the best-exposed frames, with a few hundred MB less memory than a full-size pyramid would need
 * (a 50 MP pyramid does not fit on a phone). If all frames are identical the formula returns that frame exactly.
 */

/** Source of one exposure at full resolution (ARGB ints, row-major, [width] ints per row). */
interface MertensSource {
    val width: Int
    val height: Int

    /** Fills [dst] with rows [y0, y1) (y1 exclusive). */
    fun readRows(y0: Int, y1: Int, dst: IntArray)
}

/** Receives finished rows (ARGB ints) in the same orientation as the sources. */
interface MertensSink {
    fun writeRows(y0: Int, y1: Int, rows: IntArray)
}

class MertensParams(
    val contrastExp: Float = 1f,
    /** Below 1: strongly saturated frames (usually the dark ones) win less often, which stops the over-colourful "HDR" look. */
    val saturationExp: Float = 0.6f,
    val exposureExp: Float = 1f,
    /** Width of the well-exposedness bell (0.2 in the paper). */
    val sigma: Float = 0.2f,
    /** Added to the contrast / saturation measures so flat or grey areas (sky, walls) are decided by exposure alone. */
    val contrastFloor: Float = 0.012f,
    val saturationFloor: Float = 0.03f,
    val deghost: Boolean = true,
    /** Box-blur radius (working pixels, applied twice) of the weights that choose fine detail. */
    val weightBlur: Int = 3,
    /** Strength of the soft S-curve in the finish (0 = none). */
    val sCurve: Float = 0.2f,
    val saturation: Float = 1.0f,
    /** 0..1: how strongly colour is pulled back to what the unclipped frames actually show (fixes washed-out / tinted highlights). */
    val chromaRestore: Float = 0.6f,
    /**
     * Extra weight for the reference (0 EV) frame wherever it is well exposed: the result keeps the mood and contrast of
     * the picture you framed, and the other frames only repair what the reference clipped or buried. 0 = textbook Mertens.
     */
    val refBias: Float = 1.6f,
    /** Half-size (working pixels) of the safety margin grown around every moving object before it is cut out of the frame. */
    val ghostMargin: Int = 9,
    /** Largest gain-map boost (linear). 8 = three stops, matching the -3 EV frame. */
    val hdrFactor: Float = 8f,
    /**
     * The paper uses every pyramid level. The deepest ones average the weights over the whole picture, which makes
     * skies hazy and pulls everything towards one grey ("HDR look"). Stopping when the coarsest level is about this
     * many pixels across keeps colours local while still hiding transitions between exposures.
     */
    val minTopSize: Int = 8,
    val maxLevels: Int = 99,
    /** Frames with more exposure have better signal-to-noise in the shadows: their weight is raised there by (exposure ratio)^snrExp. */
    val snrExp: Float = 0.35f,
    /** The contrast measure ignores this many times the frame's own noise level (so noise is never mistaken for detail). */
    val noiseFloor: Float = 1.5f,
    /** GPU finish: edge-preserving noise reduction (1 = normal, 0 = off) and gentle detail sharpening (0..1). */
    val denoise: Float = 1f,
    val chromaDenoise: Float = 0f,
    val sharpen: Float = 0.25f,
    /** Working-size masks in sensor orientation, 0..1: faces / people and sky. Null = none. */
    val faceMask: FloatArray? = null,
    val skyMask: FloatArray? = null,
    /** 0..1: how far brighter frames are kept out of faces (no over-lifted faces). */
    val faceLiftCap: Float = 0.85f,
    /** 0..1: how firmly the sky keeps its own colour (dark frame preferred, colour restored, no bright-frame wash-out). */
    val skyHold: Float = 0.7f,
    /** Colour fidelity: 0..1 share of the (colour-true) weighted average's chromaticity kept in the pyramid result. */
    val chromaKeep: Float = 0.6f,
    /** Match each frame's tint and saturation to the reference before fusing. */
    val colorMatch: Boolean = true,
    /** false = raw Mertens result, no tone finish (used to compare against reference implementations). */
    val finish: Boolean = true,
    /** keeps the ghost masks in the result (tests only) */
    val debug: Boolean = false
)

/** Everything computed at working resolution that the full-resolution pass needs. */
class MertensPrepared internal constructor(
    val w: Int,
    val h: Int,
    val count: Int,
    val ref: Int,
    /** Shift (working pixels) at which frame k is read so it lines up with the reference. */
    val shifts: Array<FloatArray>,
    internal val weights: Array<FloatArray>,
    /** Low-frequency correction, 0..255 units, 3 planes. */
    internal val corr: Array<FloatArray>,
    internal val tone: MertensTone,
    /** Fused picture at working resolution (ARGB, tone finish applied). */
    val preview: IntArray,
    /** Gain map for Ultra HDR, 0..1 (= log gain / log hdrFactor); null when no exposure ratios were given. */
    val gain: FloatArray?,
    val gainW: Int,
    val gainH: Int,
    /** Fraction of pixels where a ghost was suppressed (diagnostic). */
    val ghostFraction: Float,
    val debugGhost: Array<FloatArray?>? = null
) {
    /** GPU finish settings (set by [Mertens.prepare]). */
    var denoise = 0f
    var sharpen = 0f
    /** How much of the plain weighted-average chromaticity is kept on top of the fused luminance (0..1). */
    var chromaKeep = 0f
    /** Chroma-only micro-denoise strength 0..0.5 (Heavy HDR denoise; scaled by ISO). */
    var chromaDn = 0f
    /** Per frame: channel gains and saturation factor that bring its colours to the reference frame's. */
    var colorGain: Array<FloatArray>? = null
    /** Working-size luminance (0..255) of the reference frame: guide for the edge-aware weight upsampling. */
    var refLuma: ByteArray? = null
    var colorSat: FloatArray? = null
    /** w*h RGBA: R = face / person, G = sky. Null = none. */
    var maskBytes: ByteArray? = null
}

internal class MertensTone(
    val lut: FloatArray, val sat: Float,
    /** The same curve in closed form (for the GPU): black / white point and S-curve strength. */
    val black: Float = 0f, val white: Float = 1f, val sCurve: Float = 0f
) {
    /** r,g,b in 0..1. Returns packed ARGB with a tiny dither so lifted shadows do not band. */
    fun argb(r0: Float, g0: Float, b0: Float, x: Int, y: Int): Int {
        val y0 = 0.299f * r0 + 0.587f * g0 + 0.114f * b0
        val yc = if (y0 < 0f) 0f else if (y0 > 1f) 1f else y0
        val f = yc * (lut.size - 2)
        val i = f.toInt()
        val t = f - i
        val y1 = lut[i] * (1f - t) + lut[i + 1] * t
        var dr = (r0 - y0) * sat
        var dg = (g0 - y0) * sat
        var db = (b0 - y0) * sat
        // keep the colour inside the gamut by shrinking chroma, not by clipping channels (keeps hue)
        val hi = max(dr, max(dg, db))
        val lo = min(dr, min(dg, db))
        var s = 1f
        if (y1 + hi > 1f && hi > 1e-6f) s = min(s, (1f - y1) / hi)
        if (y1 + lo < 0f && lo < -1e-6f) s = min(s, y1 / -lo)
        if (s < 1f) {
            dr *= s; dg *= s; db *= s
        }
        var hs = x * -0x61c88647 xor y * -0x7a143595
        hs = hs xor (hs ushr 15)
        hs *= 0x2c1b3c6d
        hs = hs xor (hs ushr 12)
        val n = ((hs and 0xFFFF) / 65535f - 0.5f)
        val rr = ((y1 + dr) * 255f + 0.5f + n).toInt().coerceIn(0, 255)
        val gg = ((y1 + dg) * 255f + 0.5f + n).toInt().coerceIn(0, 255)
        val bb = ((y1 + db) * 255f + 0.5f + n).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
    }
}

internal object MPar {
    /** Follows TOOLS > Performance (number of cores); read on every call so a change applies to the next photo. */
    private fun want(): Int = Perf.workers().coerceIn(1, 4)
    private var poolSize = 0
    private var poolRef: java.util.concurrent.ExecutorService? = null

    @get:Synchronized
    private val pool: java.util.concurrent.ExecutorService
        get() {
            val n = want()
            val cur = poolRef
            if (cur != null && poolSize == n) return cur
            cur?.shutdown()
            return Executors.newFixedThreadPool(n) { r -> Thread(r, "mertens").also { it.isDaemon = true } }.also { poolRef = it; poolSize = n }
        }
    private val threads: Int get() = want()

    /** Runs body(k) for k in [0, n) concurrently (one task each, for a handful of heavy independent jobs such as JPEG decodes). */
    fun each(n: Int, body: (Int) -> Unit) {
        if (threads == 1 || n < 2) {
            for (k in 0 until n) body(k)
            return
        }
        val fs = ArrayList<Future<*>>()
        for (k in 0 until n) fs.add(pool.submit { body(k) })
        for (f in fs) f.get()
    }

    /** Runs body(from, toExclusive) over [0, n) on several threads. Bodies must not call [rows] themselves. */
    fun rows(n: Int, body: (Int, Int) -> Unit) {
        if (threads == 1 || n < 32) {
            body(0, n)
            return
        }
        val chunks = threads * 3
        val step = (n + chunks - 1) / chunks
        val fs = ArrayList<Future<*>>()
        var s = 0
        while (s < n) {
            val a = s
            val b = min(n, s + step)
            fs.add(pool.submit { body(a, b) })
            s = b
        }
        for (f in fs) f.get()
    }
}

object Mertens {
    private val LIN = FloatArray(256) { i ->
        val v = i / 255f
        if (v <= 0.04045f) v / 12.92f else ((v + 0.055f) / 1.055f).pow(2.4f)
    }

    private fun gammaEnc(v: Float): Float = if (v <= 0.0031308f) v * 12.92f else 1.055f * v.pow(1f / 2.4f) - 0.055f

    private fun pw(x: Float, e: Float): Float = if (e == 1f) x else x.pow(e)

    private fun snap(v: Float): Float {
        val r = Math.round(v).toFloat()
        return if (abs(v - r) < 0.12f) r else v
    }

    private fun smooth(e0: Float, e1: Float, v: Float): Float {
        val t = ((v - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    // ------------------------------------------------------------------ pyramid primitives

    private fun reflect(i0: Int, n: Int): Int {
        if (n == 1) return 0
        var i = i0
        while (i < 0 || i >= n) {
            if (i < 0) i = -i
            if (i >= n) i = 2 * n - 2 - i
        }
        return i
    }

    /** 5-tap binomial blur + decimate by two (same kernel and border rule as OpenCV pyrDown). */
    internal fun reduce(src: FloatArray, w: Int, h: Int): FloatArray {
        val dw = (w + 1) / 2
        val dh = (h + 1) / 2
        val xi = IntArray(dw * 5)
        for (xo in 0 until dw) for (k in 0 until 5) xi[xo * 5 + k] = reflect(2 * xo - 2 + k, w)
        val tmp = FloatArray(dw * h)
        MPar.rows(h) { a, b ->
            for (y in a until b) {
                val row = y * w
                val o = y * dw
                for (xo in 0 until dw) {
                    val j = xo * 5
                    tmp[o + xo] = (src[row + xi[j]] + 4f * src[row + xi[j + 1]] + 6f * src[row + xi[j + 2]] +
                        4f * src[row + xi[j + 3]] + src[row + xi[j + 4]]) * (1f / 16f)
                }
            }
        }
        val dst = FloatArray(dw * dh)
        MPar.rows(dh) { a, b ->
            for (yo in a until b) {
                val yc = 2 * yo
                val r0 = reflect(yc - 2, h) * dw
                val r1 = reflect(yc - 1, h) * dw
                val r2 = yc * dw
                val r3 = reflect(yc + 1, h) * dw
                val r4 = reflect(yc + 2, h) * dw
                val o = yo * dw
                for (x in 0 until dw) {
                    dst[o + x] = (tmp[r0 + x] + 4f * tmp[r1 + x] + 6f * tmp[r2 + x] + 4f * tmp[r3 + x] + tmp[r4 + x]) * (1f / 16f)
                }
            }
        }
        return dst
    }

    /** Inverse of [reduce]: zero-insert + the same kernel (x4), so flat areas keep their value. */
    internal fun expand(src: FloatArray, sw: Int, sh: Int, dw: Int, dh: Int): FloatArray {
        val tmp = FloatArray(dw * sh)
        val i0 = IntArray(dw)
        val i1 = IntArray(dw)
        val i2 = IntArray(dw)
        for (xd in 0 until dw) {
            val i = xd / 2
            if (xd and 1 == 0) {
                i0[xd] = reflect(i - 1, sw); i1[xd] = i; i2[xd] = reflect(i + 1, sw)
            } else {
                i0[xd] = -1; i1[xd] = i; i2[xd] = reflect(i + 1, sw)
            }
        }
        MPar.rows(sh) { a, b ->
            for (y in a until b) {
                val row = y * sw
                val o = y * dw
                for (xd in 0 until dw) {
                    tmp[o + xd] = if (i0[xd] >= 0) {
                        (src[row + i0[xd]] + 6f * src[row + i1[xd]] + src[row + i2[xd]]) * 0.125f
                    } else {
                        (src[row + i1[xd]] + src[row + i2[xd]]) * 0.5f
                    }
                }
            }
        }
        val dst = FloatArray(dw * dh)
        MPar.rows(dh) { a, b ->
            for (yd in a until b) {
                val i = yd / 2
                val o = yd * dw
                if (yd and 1 == 0) {
                    val r0 = reflect(i - 1, sh) * dw
                    val r1 = i * dw
                    val r2 = reflect(i + 1, sh) * dw
                    for (x in 0 until dw) dst[o + x] = (tmp[r0 + x] + 6f * tmp[r1 + x] + tmp[r2 + x]) * 0.125f
                } else {
                    val r1 = i * dw
                    val r2 = reflect(i + 1, sh) * dw
                    for (x in 0 until dw) dst[o + x] = (tmp[r1 + x] + tmp[r2 + x]) * 0.5f
                }
            }
        }
        return dst
    }

    private fun boxBlur(a: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        if (r <= 0) return a.copyOf()
        val t = FloatArray(w * h)
        val inv = 1f / (2 * r + 1)
        MPar.rows(h) { y0, y1 ->
            for (y in y0 until y1) {
                val row = y * w
                var s = 0f
                for (k in -r..r) s += a[row + k.coerceIn(0, w - 1)]
                for (x in 0 until w) {
                    t[row + x] = s * inv
                    s += a[row + min(w - 1, x + r + 1)] - a[row + max(0, x - r)]
                }
            }
        }
        val o = FloatArray(w * h)
        MPar.rows(w) { x0, x1 ->
            for (x in x0 until x1) {
                var s = 0f
                for (k in -r..r) s += t[k.coerceIn(0, h - 1) * w + x]
                for (y in 0 until h) {
                    o[y * w + x] = s * inv
                    s += t[min(h - 1, y + r + 1) * w + x] - t[max(0, y - r) * w + x]
                }
            }
        }
        return o
    }

    // ------------------------------------------------------------------ alignment

    private fun lumaOf(px: IntArray): ByteArray = ByteArray(px.size) { i ->
        val p = px[i]
        ((77 * ((p shr 16) and 255) + 150 * ((p shr 8) and 255) + 29 * (p and 255)) shr 8).toByte()
    }

    private fun halve(a: ByteArray, w: Int, h: Int): ByteArray {
        val dw = w / 2
        val dh = h / 2
        val o = ByteArray(dw * dh)
        for (y in 0 until dh) for (x in 0 until dw) {
            val i = 2 * y * w + 2 * x
            o[y * dw + x] = ((((a[i].toInt() and 255) + (a[i + 1].toInt() and 255) + (a[i + w].toInt() and 255) +
                (a[i + w + 1].toInt() and 255)) + 2) shr 2).toByte()
        }
        return o
    }

    /** bit0 = above the median, bit1 = far enough from the median to be trusted (not noise). */
    private fun mtbBits(a: ByteArray): ByteArray {
        val hist = IntArray(256)
        for (v in a) hist[v.toInt() and 255]++
        var acc = 0
        var med = 127
        val half = a.size / 2
        for (i in 0 until 256) {
            acc += hist[i]
            if (acc >= half) { med = i; break }
        }
        val o = ByteArray(a.size)
        for (i in a.indices) {
            val v = a[i].toInt() and 255
            var bits = 0
            if (v > med) bits = bits or 1
            if (abs(v - med) > 4) bits = bits or 2
            o[i] = bits.toByte()
        }
        return o
    }

    private val CAND = arrayOf(
        intArrayOf(0, 0), intArrayOf(-1, 0), intArrayOf(1, 0), intArrayOf(0, -1), intArrayOf(0, 1),
        intArrayOf(-1, -1), intArrayOf(1, -1), intArrayOf(-1, 1), intArrayOf(1, 1)
    )

    /** Ward's median-threshold-bitmap search: integer (dx,dy) such that other(x+dx, y+dy) lines up with ref(x, y). */
    private fun mtbShift(ref: ByteArray, oth: ByteArray, w: Int, h: Int): IntArray {
        val lr = ArrayList<ByteArray>()
        val lo = ArrayList<ByteArray>()
        val lw = ArrayList<Int>()
        val lh = ArrayList<Int>()
        lr.add(ref); lo.add(oth); lw.add(w); lh.add(h)
        var cw = w
        var ch = h
        while (lr.size < 8 && min(cw, ch) >= 96) {
            lr.add(halve(lr.last(), cw, ch))
            lo.add(halve(lo.last(), cw, ch))
            cw /= 2
            ch /= 2
            lw.add(cw); lh.add(ch)
        }
        var sx = 0
        var sy = 0
        for (lvl in lr.size - 1 downTo 0) {
            if (lvl != lr.size - 1) {
                sx *= 2
                sy *= 2
            }
            val a = mtbBits(lr[lvl])
            val b = mtbBits(lo[lvl])
            val ww = lw[lvl]
            val hh = lh[lvl]
            var best = Long.MAX_VALUE
            var bx = sx
            var by = sy
            for (c in CAND) {
                val tx = sx + c[0]
                val ty = sy + c[1]
                var err = 0L
                val ys = max(0, -ty)
                val ye = min(hh, hh - ty)
                val xs = max(0, -tx)
                val xe = min(ww, ww - tx)
                for (y in ys until ye) {
                    val ra = y * ww
                    val rb = (y + ty) * ww + tx
                    for (x in xs until xe) {
                        val pa = a[ra + x].toInt()
                        val pb = b[rb + x].toInt()
                        if ((pa and pb and 2) != 0 && ((pa xor pb) and 1) != 0) err++
                    }
                }
                // pixels pushed out of frame count as partial errors so wild shifts are not rewarded
                err += (ww.toLong() * hh - (xe - xs).toLong() * (ye - ys)) / 8
                if (err < best) { best = err; bx = tx; by = ty }
            }
            sx = bx
            sy = by
        }
        return intArrayOf(sx, sy)
    }

    /** Brightness transfer function other -> reference (both 8-bit luma), from pixels clipped in neither frame. */
    private class Btf(val lut: FloatArray, val valid: BooleanArray)

    private fun estimateBtf(ref: ByteArray, oth: ByteArray, w: Int, h: Int, dx: Int, dy: Int): Btf {
        val hist = IntArray(256 * 256)
        val ys = max(0, -dy)
        val ye = min(h, h - dy)
        val xs = max(0, -dx)
        val xe = min(w, w - dx)
        var y = ys
        while (y < ye) {
            var x = xs
            while (x < xe) {
                val zr = ref[y * w + x].toInt() and 255
                val zo = oth[(y + dy) * w + x + dx].toInt() and 255
                if (zr in 6..249 && zo in 6..249) hist[zo * 256 + zr]++
                x += 2
            }
            y += 2
        }
        val lut = FloatArray(256)
        val ok = BooleanArray(256)
        for (zo in 0 until 256) {
            var n = 0
            for (zr in 0 until 256) n += hist[zo * 256 + zr]
            if (n < 30) continue
            var acc = 0
            for (zr in 0 until 256) {
                acc += hist[zo * 256 + zr]
                if (acc * 2 >= n) { lut[zo] = zr.toFloat(); ok[zo] = true; break }
            }
        }
        // interpolate small gaps, enforce a monotonic curve, smooth it a little
        var first = -1
        var last = -1
        for (i in 0 until 256) if (ok[i]) { if (first < 0) first = i; last = i }
        val valid = BooleanArray(256)
        if (first >= 0 && last - first >= 8) {
            var prev = first
            for (i in first..last) {
                if (ok[i]) {
                    if (i - prev > 1) {
                        for (j in prev + 1 until i) lut[j] = lut[prev] + (lut[i] - lut[prev]) * (j - prev) / (i - prev)
                    }
                    prev = i
                }
                valid[i] = true
            }
            var run = lut[first]
            for (i in first..last) { if (lut[i] < run) lut[i] = run else run = lut[i] }
            val sm = lut.copyOf()
            for (i in first..last) {
                sm[i] = (lut[max(first, i - 2)] + 2f * lut[i] + lut[min(last, i + 2)]) * 0.25f
            }
            System.arraycopy(sm, 0, lut, 0, 256)
            // Beyond the measured range (e.g. a bright object that only one frame sees) extend the curve with the
            // exposure ratio seen at its ends, in linear light, so movers outside the overlap are still detected.
            val rLo = LIN[lut[first].toInt().coerceIn(0, 255)] / max(LIN[first], 1e-4f)
            val rHi = LIN[lut[last].toInt().coerceIn(0, 255)] / max(LIN[last], 1e-4f)
            for (i in 0 until first) { lut[i] = (255f * gammaEnc(min(1f, LIN[i] * rLo))); valid[i] = true }
            for (i in last + 1 until 256) { lut[i] = (255f * gammaEnc(min(1f, LIN[i] * rHi))); valid[i] = true }
        }
        return Btf(lut, valid)
    }

    private fun blur3(a: ByteArray, w: Int, h: Int): FloatArray {
        val o = FloatArray(w * h)
        MPar.rows(h) { y0, y1 ->
            for (y in y0 until y1) {
                val ym = max(0, y - 1) * w
                val yc = y * w
                val yp = min(h - 1, y + 1) * w
                for (x in 0 until w) {
                    val xm = max(0, x - 1)
                    val xp = min(w - 1, x + 1)
                    val s = (a[ym + xm].toInt() and 255) + (a[ym + x].toInt() and 255) + (a[ym + xp].toInt() and 255) +
                        (a[yc + xm].toInt() and 255) + (a[yc + x].toInt() and 255) + (a[yc + xp].toInt() and 255) +
                        (a[yp + xm].toInt() and 255) + (a[yp + x].toInt() and 255) + (a[yp + xp].toInt() and 255)
                    o[yc + x] = s / 9f
                }
            }
        }
        return o
    }

    /** 3x3 box blur of one colour channel (shift 16 = R, 8 = G, 0 = B) of an ARGB image. */
    private fun blurChan(px: IntArray, shift: Int, w: Int, h: Int): FloatArray {
        val o = FloatArray(w * h)
        MPar.rows(h) { y0, y1 ->
            for (y in y0 until y1) {
                val ym = max(0, y - 1) * w
                val yc = y * w
                val yp = min(h - 1, y + 1) * w
                for (x in 0 until w) {
                    val xm = max(0, x - 1)
                    val xp = min(w - 1, x + 1)
                    val s = ((px[ym + xm] shr shift) and 255) + ((px[ym + x] shr shift) and 255) + ((px[ym + xp] shr shift) and 255) +
                        ((px[yc + xm] shr shift) and 255) + ((px[yc + x] shr shift) and 255) + ((px[yc + xp] shr shift) and 255) +
                        ((px[yp + xm] shr shift) and 255) + ((px[yp + x] shr shift) and 255) + ((px[yp + xp] shr shift) and 255)
                    o[yc + x] = s / 9f
                }
            }
        }
        return o
    }

    private fun bil(a: FloatArray, w: Int, h: Int, x: Float, y: Float): Float {
        val xi = floor(x).toInt()
        val yi = floor(y).toInt()
        val fx = x - xi
        val fy = y - yi
        val x0 = xi.coerceIn(0, w - 1)
        val x1 = (xi + 1).coerceIn(0, w - 1)
        val y0 = yi.coerceIn(0, h - 1)
        val y1 = (yi + 1).coerceIn(0, h - 1)
        val t = a[y0 * w + x0] * (1f - fx) + a[y0 * w + x1] * fx
        val b = a[y1 * w + x0] * (1f - fx) + a[y1 * w + x1] * fx
        return t * (1f - fy) + b * fy
    }

    /** Lucas-Kanade translation refinement (sub-pixel) on brightness-matched luma. */
    private fun refineShift(ref: ByteArray, oth: ByteArray, w: Int, h: Int, btf: Btf, ix: Int, iy: Int): FloatArray {
        val fallback = floatArrayOf(ix.toFloat(), iy.toFloat())
        if (!btf.valid.any { it }) return fallback
        val rf = blur3(ref, w, h)
        val ob = blur3(oth, w, h)
        val om = FloatArray(w * h)
        val okm = BooleanArray(w * h)
        for (i in om.indices) {
            val z = ob[i]
            val zi = (z + 0.5f).toInt().coerceIn(0, 255)
            if (btf.valid[zi] && z in 8f..247f) {
                val z0 = z.toInt().coerceIn(0, 255)
                val z1 = min(255, z0 + 1)
                val f = z - z0
                om[i] = btf.lut[z0] * (1f - f) + btf.lut[z1] * f
                okm[i] = true
            }
        }
        var dx = ix.toFloat()
        var dy = iy.toFloat()
        val m = 6
        for (iter in 0 until 8) {
            var a11 = 0.0
            var a12 = 0.0
            var a22 = 0.0
            var b1 = 0.0
            var b2 = 0.0
            var cnt = 0
            var y = m
            while (y < h - m) {
                var x = m
                while (x < w - m) {
                    val sx = x + dx
                    val sy = y + dy
                    val fx0 = floor(sx).toInt()
                    val fy0 = floor(sy).toInt()
                    if (fx0 >= 1 && fy0 >= 1 && fx0 < w - 2 && fy0 < h - 2) {
                        val r = rf[y * w + x]
                        if (r in 10f..245f && okm[fy0 * w + fx0] && okm[fy0 * w + fx0 + 1] &&
                            okm[(fy0 + 1) * w + fx0] && okm[(fy0 + 1) * w + fx0 + 1]
                        ) {
                            val v = bil(om, w, h, sx, sy)
                            val gx = (bil(om, w, h, sx + 1f, sy) - bil(om, w, h, sx - 1f, sy)) * 0.5f
                            val gy = (bil(om, w, h, sx, sy + 1f) - bil(om, w, h, sx, sy - 1f)) * 0.5f
                            val e = (r - v).toDouble()
                            if (abs(e) < 40.0) {
                                a11 += gx * gx; a12 += gx * gy; a22 += gy * gy
                                b1 += gx * e; b2 += gy * e
                                cnt++
                            }
                        }
                    }
                    x += 2
                }
                y += 2
            }
            if (cnt < 500) break
            val det = a11 * a22 - a12 * a12
            if (det < 1e-3 * cnt) break
            val ddx = ((a22 * b1 - a12 * b2) / det).toFloat()
            val ddy = ((a11 * b2 - a12 * b1) / det).toFloat()
            dx += ddx
            dy += ddy
            if (abs(ddx) < 0.01f && abs(ddy) < 0.01f) break
        }
        if (dx.isNaN() || dy.isNaN() || abs(dx - ix) > 1.5f || abs(dy - iy) > 1.5f) return fallback
        return floatArrayOf(dx, dy)
    }

    /** Resamples [src] so that out(x,y) = src(x+dx, y+dy) (bilinear, edge replicated). */
    private fun warp(src: IntArray, w: Int, h: Int, dx: Float, dy: Float): IntArray {
        if (abs(dx) < 1e-4f && abs(dy) < 1e-4f) return src
        val out = IntArray(w * h)
        val ix = floor(dx).toInt()
        val iy = floor(dy).toInt()
        val fx = dx - ix
        val fy = dy - iy
        val w00 = (1f - fx) * (1f - fy)
        val w01 = fx * (1f - fy)
        val w10 = (1f - fx) * fy
        val w11 = fx * fy
        MPar.rows(h) { a, b ->
            for (y in a until b) {
                val ya = (y + iy).coerceIn(0, h - 1) * w
                val yb = (y + iy + 1).coerceIn(0, h - 1) * w
                for (x in 0 until w) {
                    val xa = (x + ix).coerceIn(0, w - 1)
                    val xb = (x + ix + 1).coerceIn(0, w - 1)
                    val p00 = src[ya + xa]; val p01 = src[ya + xb]; val p10 = src[yb + xa]; val p11 = src[yb + xb]
                    val r = ((p00 shr 16) and 255) * w00 + ((p01 shr 16) and 255) * w01 + ((p10 shr 16) and 255) * w10 + ((p11 shr 16) and 255) * w11
                    val g = ((p00 shr 8) and 255) * w00 + ((p01 shr 8) and 255) * w01 + ((p10 shr 8) and 255) * w10 + ((p11 shr 8) and 255) * w11
                    val bl = (p00 and 255) * w00 + (p01 and 255) * w01 + (p10 and 255) * w10 + (p11 and 255) * w11
                    out[y * w + x] = (0xFF shl 24) or ((r + 0.5f).toInt() shl 16) or ((g + 0.5f).toInt() shl 8) or (bl + 0.5f).toInt()
                }
            }
        }
        return out
    }

    // ------------------------------------------------------------------ ghost detection

    /**
     * 1 where [oth] agrees with [ref] after brightness matching, 0 where something moved. Null = nothing moved.
     *
     * A moved object is cut out with a generous margin: the edge of a mover is where it is faintest, and a mask that stops
     * on the edge leaves a see-through copy of the object ("ghost ring") behind. So the detected core is dilated by
     * [margin] pixels and only then softened. Differences that a sub-pixel alignment error could explain (steep edges)
     * are discounted, and isolated noisy pixels are ignored, so the margin does not eat static, detailed areas.
     */
    private fun ghostMask(ref: ByteArray, oth: ByteArray, refPx: IntArray, othPx: IntArray, w: Int, h: Int, btf: Btf, margin: Int): FloatArray? {
        if (!btf.valid.any { it }) return null
        val rb = blur3(ref, w, h)
        val ob = blur3(oth, w, h)
        // colour check: chromaticity (R, B share of the total) does not change with exposure, so a mover of the same
        // brightness as its background but another colour still shows up
        val rr = blurChan(refPx, 16, w, h); val rg = blurChan(refPx, 8, w, h); val rbl = blurChan(refPx, 0, w, h)
        val or0 = blurChan(othPx, 16, w, h); val og = blurChan(othPx, 8, w, h); val obl = blurChan(othPx, 0, w, h)
        // only a frame darker than the reference can contradict a clipped reference pixel ("at least this bright")
        val clipRule = btf.lut[255] >= 215f
        val score = FloatArray(w * h)
        MPar.rows(h) { a, b ->
            for (y in a until b) {
                val ym = max(0, y - 1) * w
                val yc = y * w
                val yp = min(h - 1, y + 1) * w
                for (x in 0 until w) {
                    val i = yc + x
                    val zr = rb[i]
                    val zo = ob[i]
                    // a dark reference pixel is noisy but a large disagreement is still real; a clipped one tells us nothing
                    if (zo < 10f) continue
                    val refClipped = zr > 243f
                    if (refClipped && !clipRule) continue
                    val zi = (zo + 0.5f).toInt().coerceIn(0, 255)
                    if (!btf.valid[zi]) continue
                    val z0 = zo.toInt().coerceIn(0, 255)
                    val z1 = min(255, z0 + 1)
                    val f = zo - z0
                    val mapped = btf.lut[z0] * (1f - f) + btf.lut[z1] * f
                    val slope = (btf.lut[min(255, zi + 8)] - btf.lut[max(0, zi - 8)]) / 16f
                    val sc = max(1f, sqrt(max(slope, 0.01f)))
                    // a clipped pixel only says "at least this bright": it contradicts the reference only if the reference is darker
                    // The reverse holds for a clipped reference ("at least this bright"): the other frame contradicts it only if it
                    // is clearly darker, e.g. an object that moved over a blown window. The generous gap keeps the BTF's
                    // imprecise bright end from flagging real highlights.
                    var d = if (refClipped) max(0f, 200f - mapped) else if (zo > 243f) max(0f, mapped - zr) else abs(mapped - zr)
                    // forgive what half a pixel of residual misalignment does on a steep edge
                    val gx = abs(rb[yc + min(w - 1, x + 1)] - rb[yc + max(0, x - 1)]) * 0.5f
                    val gy = abs(rb[yp + x] - rb[ym + x]) * 0.5f
                    d = max(0f, d - 0.75f * max(gx, gy))
                    var sco = smooth(12f * sc, 34f * sc, d)
                    val sr = rr[i] + rg[i] + rbl[i]
                    val so = or0[i] + og[i] + obl[i]
                    if (sr > 120f && so > 120f && max(rr[i], max(rg[i], rbl[i])) < 236f && max(or0[i], max(og[i], obl[i])) < 236f) {
                        val dc = max(abs(rr[i] / sr - or0[i] / so), abs(rbl[i] / sr - obl[i] / so))
                        val edge = 1f - smooth(8f, 24f, max(gx, gy)) // colour fringes on steep edges are alignment, not motion
                        sco = max(sco, smooth(0.07f, 0.15f, dc) * edge)
                    }
                    score[i] = sco
                }
            }
        }
        // a real mover covers an area; lone pixels are noise
        val density = boxBlur(score, w, h, 2)
        val core = FloatArray(w * h)
        var coreCount = 0
        for (i in core.indices) {
            if (score[i] > 0.5f && density[i] > 0.28f) { core[i] = 1f; coreCount++ }
        }
        if (coreCount < 12) return null
        // hysteresis: weaker evidence counts too, but only right next to something that clearly moved (the faint rim of an
        // object whose colour or brightness is close to its background would otherwise be left behind)
        val wide = boxBlur(core, w, h, max(2, margin * 2))
        for (i in core.indices) {
            if (core[i] == 0f && score[i] > 0.1f && density[i] > 0.18f && wide[i] > 5e-4f) core[i] = 1f
        }
        // dilate (one box blur of a 0/1 image is non-zero exactly within the box), then soften the edge
        val r = max(1, margin)
        val spread = boxBlur(core, w, h, r)
        val dil = FloatArray(w * h)
        var cnt = 0L
        for (i in dil.indices) if (spread[i] > 5e-4f) { dil[i] = 1f; cnt++ }
        // a mask over half the frame means alignment or brightness matching failed, not that everything moved
        if (cnt * 2 > w.toLong() * h) return null
        val soft = boxBlur(boxBlur(dil, w, h, 3), w, h, 3)
        val m = FloatArray(w * h)
        for (i in m.indices) m[i] = 1f - (soft[i] * 1.5f).coerceIn(0f, 1f)
        return m
    }

    private fun inpaintGhost(frame: IntArray, ref: IntArray, m: FloatArray, btf: Btf): IntArray {
        // inverse brightness transfer function: reference luma -> this frame's luma
        val inv = FloatArray(256)
        var zk = 0
        for (v in 0 until 256) {
            while (zk < 255 && btf.lut[zk] < v) zk++
            inv[v] = zk.toFloat()
        }
        val out = frame.copyOf()
        MPar.rows(frame.size) { a, b ->
            for (i in a until b) {
                val t = 1f - m[i]
                if (t < 0.01f) continue
                val q = ref[i]
                val r = (q shr 16) and 255
                val g = (q shr 8) and 255
                val bl = q and 255
                val lr = (77 * r + 150 * g + 29 * bl) shr 8
                val s = min(6f, inv[lr] / max(lr, 3))
                val p = frame[i]
                val nr = ((p shr 16) and 255) * (1f - t) + min(255f, r * s) * t
                val ng = ((p shr 8) and 255) * (1f - t) + min(255f, g * s) * t
                val nb = (p and 255) * (1f - t) + min(255f, bl * s) * t
                out[i] = (0xFF shl 24) or ((nr + 0.5f).toInt() shl 16) or ((ng + 0.5f).toInt() shl 8) or (nb + 0.5f).toInt()
            }
        }
        return out
    }

    // ------------------------------------------------------------------ weights

    private fun rawWeights(px: IntArray, w: Int, h: Int, ghost: FloatArray?, p: MertensParams, bias: Float, gray: FloatArray, out: FloatArray,
                           snrGain: Float, brighter: Boolean) {
        MPar.rows(h) { a, b ->
            for (y in a until b) for (x in 0 until w) {
                val q = px[y * w + x]
                gray[y * w + x] = (0.299f * ((q shr 16) and 255) + 0.587f * ((q shr 8) and 255) + 0.114f * (q and 255)) * (1f / 255f)
            }
        }
        // contrast measure (Laplacian), then take the frame's own noise level off it: noise must not win the fine-detail weight
        val lapArr = FloatArray(w * h)
        MPar.rows(h) { a, b ->
            for (y in a until b) {
                val ym = reflect(y - 1, h) * w
                val yc = y * w
                val yp = reflect(y + 1, h) * w
                for (x in 0 until w) {
                    val xm = reflect(x - 1, w)
                    val xp = reflect(x + 1, w)
                    val g = gray[yc + x]
                    lapArr[yc + x] = abs(gray[ym + x] + gray[yp + x] + gray[yc + xm] + gray[yc + xp] - 4f * g)
                }
            }
        }
        val hist = IntArray(1024)
        for (v in lapArr) hist[min(1023, (v * 4096f).toInt())]++
        var acc = 0
        var med = 0
        val half = lapArr.size / 2
        while (med < 1023 && acc + hist[med] < half) { acc += hist[med]; med++ }
        val noise = (med + 0.5f) / 4096f
        val floorLap = p.noiseFloor * noise
        val fm = p.faceMask
        val sk = p.skyMask
        val inv2s2 = 1f / (2f * p.sigma * p.sigma)
        MPar.rows(h) { a, b ->
            for (y in a until b) {
                val yc = y * w
                for (x in 0 until w) {
                    val lap = max(0f, lapArr[yc + x] - floorLap)
                    val q = px[yc + x]
                    val r = ((q shr 16) and 255) * (1f / 255f)
                    val gg = ((q shr 8) and 255) * (1f / 255f)
                    val bb = (q and 255) * (1f / 255f)
                    val mean = (r + gg + bb) * (1f / 3f)
                    val sat = sqrt((r - mean) * (r - mean) + (gg - mean) * (gg - mean) + (bb - mean) * (bb - mean))
                    val e = exp(-(((r - 0.5f) * (r - 0.5f) + (gg - 0.5f) * (gg - 0.5f) + (bb - 0.5f) * (bb - 0.5f)) * inv2s2))
                    val face = if (fm != null) fm[yc + x] else 0f
                    val sky = if (sk != null) sk[yc + x] else 0f
                    var wgt = 1f
                    if (p.contrastExp > 0f) wgt *= pw(lap + p.contrastFloor, p.contrastExp)
                    if (p.saturationExp > 0f) wgt *= pw(sat + p.saturationFloor, p.saturationExp)
                    if (p.exposureExp > 0f) wgt *= pw(e, p.exposureExp)
                    if (bias > 0f) wgt *= 1f + bias * e * (1f + face) // reference frame: preferred wherever it is well exposed (more so on faces)
                    // shadows: the frame with more signal is cleaner
                    if (snrGain != 1f) wgt *= 1f + (snrGain - 1f) * (1f - smooth(0.25f, 0.6f, gray[yc + x]))
                    if (brighter) { // faces are not lifted, skies are not washed out by the bright frame
                        wgt *= (1f - p.faceLiftCap * face) * (1f - 0.6f * p.skyHold * sky)
                    }
                                if (ghost != null) wgt *= ghost[yc + x]
                    out[yc + x] = wgt + 1e-12f
                }
            }
        }
    }

    // ------------------------------------------------------------------ stage A: fusion at working resolution

    /**
     * [work]: exposures at working resolution (ARGB), any order; [ref] is the one that defines the geometry and mood
     * (normally the 0 EV frame). [exposure] = relative exposure of each frame (shutter x ISO, ref = 1), used only to
     * build the Ultra HDR gain map; pass null to skip it.
     */
    fun prepare(work: Array<IntArray>, w: Int, h: Int, ref: Int, exposure: FloatArray?, p: MertensParams = MertensParams()): MertensPrepared {
        val count = work.size
        require(count >= 2 && ref in 0 until count)
        val n = w * h
        val luma = Array(count) { lumaOf(work[it]) }

        // ---- alignment ----
        val shifts = Array(count) { floatArrayOf(0f, 0f) }
        for (k in 0 until count) {
            if (k == ref) continue
            val ms = mtbShift(luma[ref], luma[k], w, h)
            val btf = estimateBtf(luma[ref], luma[k], w, h, ms[0], ms[1])
            val rs = refineShift(luma[ref], luma[k], w, h, btf, ms[0], ms[1])
            // within 0.12 px of a whole pixel the sub-pixel estimate is noise: keep the frame un-resampled (sharper)
            shifts[k] = floatArrayOf(snap(rs[0]), snap(rs[1]))
        }
        val al = Array(count) { if (it == ref) work[it] else warp(work[it], w, h, shifts[it][0], shifts[it][1]) }
        val alLuma = Array(count) { if (al[it] === work[it]) luma[it] else lumaOf(al[it]) }

        // ---- ghost masks ----
        val ghost = arrayOfNulls<FloatArray>(count)
        var ghostPix = 0L
        if (p.deghost) {
            for (k in 0 until count) {
                if (k == ref) continue
                val btf = estimateBtf(alLuma[ref], alLuma[k], w, h, 0, 0)
                val m = ghostMask(alLuma[ref], alLuma[k], al[ref], al[k], w, h, btf, p.ghostMargin)
                ghost[k] = m
                if (m != null) {
                    for (v in m) if (v < 0.5f) ghostPix++
                    // Swap the moved pixels for the reference's content at this frame's brightness. Zero weight alone is not
                    // enough: the object would still leak into the coarse pyramid levels around it.
                    al[k] = inpaintGhost(al[k], al[ref], m, btf)
                    alLuma[k] = lumaOf(al[k])
                }
            }
        }

        // ---- colour match: wide brackets (5-6 frames) otherwise drift in tint / saturation between frames ----
        val cGain = Array(count) { floatArrayOf(1f, 1f, 1f) }
        val cSat = FloatArray(count) { 1f }
        if (p.colorMatch && count > 2) {
            for (k in 0 until count) {
                if (k == ref) continue
                matchColours(al[ref], al[k], n, cGain[k], cSat, k)
                alLuma[k] = lumaOf(al[k])
            }
        }

        // ---- weights: pass 1 (sum over frames, for the per-pixel normalisation) ----
        val gray = FloatArray(n)
        val raw = FloatArray(n)
        val sumW = FloatArray(n)
        val rawK = Array(count) { FloatArray(n) } // kept so the second pass does not recompute them
        val meanL = FloatArray(count) { k -> var t = 0L; for (v in alLuma[k]) t += (v.toInt() and 255); t.toFloat() / n }
        for (k in 0 until count) {
            val brighter = k != ref && meanL[k] > meanL[ref] * 1.06f
            val snrGain = if (k == ref || p.snrExp <= 0f) 1f
                else if (exposure != null && exposure.size == count && exposure[ref] > 0f) (exposure[k] / exposure[ref]).toDouble().pow(p.snrExp.toDouble()).toFloat().coerceIn(0.6f, 1.6f)
                else if (brighter) 1.2f else 0.85f
            rawWeights(al[k], w, h, ghost[k], p, if (k == ref) p.refBias else 0f, gray, rawK[k], snrGain, brighter)
            val rk = rawK[k]
            MPar.rows(n) { a, b -> for (i in a until b) sumW[i] += rk[i] }
        }

        // ---- pyramids (levels as in the paper / OpenCV: floor(log2(min side)) + 1) ----
        val maxLevel = (ln(min(w, h).toFloat() / max(1, p.minTopSize)) / ln(2f)).toInt().coerceAtLeast(2)
        val levels = min(maxLevel + 1, p.maxLevels)
        val lw = IntArray(levels)
        val lh = IntArray(levels)
        lw[0] = w; lh[0] = h
        for (l in 1 until levels) { lw[l] = (lw[l - 1] + 1) / 2; lh[l] = (lh[l - 1] + 1) / 2 }
        val acc = Array(levels) { l -> Array(3) { FloatArray(lw[l] * lh[l]) } }
        val wb = Array(count) { FloatArray(0) }

        for (k in 0 until count) {
            val rk = rawK[k]
            MPar.rows(n) { a, b -> for (i in a until b) raw[i] = rk[i] / sumW[i] }
            wb[k] = boxBlur(boxBlur(raw, w, h, p.weightBlur), w, h, p.weightBlur) // ~gaussian; still sums to 1 over k
            val wp = ArrayList<FloatArray>(levels)
            wp.add(raw.copyOf())
            for (l in 1 until levels) wp.add(reduce(wp[l - 1], lw[l - 1], lh[l - 1]))
            val px = al[k]
            for (c in 0 until 3) {
                val sh = 16 - 8 * c
                val plane = FloatArray(n)
                for (i in 0 until n) plane[i] = ((px[i] shr sh) and 255) * (1f / 255f)
                val gp = ArrayList<FloatArray>(levels)
                gp.add(plane)
                for (l in 1 until levels) gp.add(reduce(gp[l - 1], lw[l - 1], lh[l - 1]))
                for (l in 0 until levels - 1) { // Laplacian band = G_l - expand(G_{l+1}); G_{l+1} is still Gaussian here
                    val up = expand(gp[l + 1], lw[l + 1], lh[l + 1], lw[l], lh[l])
                    val g = gp[l]
                    MPar.rows(g.size) { a, b -> for (i in a until b) g[i] -= up[i] }
                }
                for (l in 0 until levels) {
                    val g = gp[l]
                    val wl = wp[l]
                    val ac = acc[l][c]
                    MPar.rows(g.size) { a, b -> for (i in a until b) ac[i] += g[i] * wl[i] }
                }
            }
        }
        // collapse
        var res = acc[levels - 1]
        for (l in levels - 2 downTo 0) {
            val r0 = res
            res = Array(3) { c ->
                val up = expand(r0[c], lw[l + 1], lh[l + 1], lw[l], lh[l])
                val a = acc[l][c]
                MPar.rows(a.size) { s, e -> for (i in s until e) up[i] += a[i] }
                up
            }
            acc[l + 1] = Array(3) { FloatArray(0) }
        }
        val fused = res
        for (c in 0 until 3) { val f = fused[c]; for (i in 0 until n) f[i] = f[i].coerceIn(0f, 1f) }
        // Exposure fusion is a weighted average of the frames: a pixel can never be brighter than the brightest frame or
        // darker than the darkest one there. Pyramid ringing at hard edges breaks that and gets clipped into white / black specks.
        for (c in 0 until 3) {
            val sh = 16 - 8 * c
            val f = fused[c]
            MPar.rows(n) { a0, b0 ->
                for (i in a0 until b0) {
                    var lo = 255; var hi = 0
                    for (k in 0 until count) { val v = (al[k][i] shr sh) and 255; if (v < lo) lo = v; if (v > hi) hi = v }
                    f[i] = f[i].coerceIn(maxOf(0f, lo / 255f - 0.03f), minOf(1f, hi / 255f + 0.03f))
                }
            }
        }

        if (p.chromaRestore > 0f || p.skyMask != null) chromaRestore(fused, al, wb, n, p.chromaRestore, p.skyMask, p.skyHold)

        // ---- low-frequency correction for the full-resolution pass: B = F - sum_k Wk * Ik ----
        val corr = Array(3) { FloatArray(n) }
        for (c in 0 until 3) {
            val sh = 16 - 8 * c
            val cc = corr[c]
            val f = fused[c]
            for (i in 0 until n) cc[i] = f[i] * 255f
            for (k in 0 until count) {
                val px = al[k]
                val wk = wb[k]
                MPar.rows(n) { a, b -> for (i in a until b) cc[i] -= wk[i] * ((px[i] shr sh) and 255) }
            }
        }

        // ---- tone finish from the fused picture's own statistics ----
        val tone = buildTone(fused, n, p)
        val preview = IntArray(n)
        MPar.rows(h) { a, b ->
            for (y in a until b) for (x in 0 until w) {
                val i = y * w + x
                preview[i] = tone.argb(fused[0][i], fused[1][i], fused[2][i], x, y)
            }
        }

        // ---- Ultra HDR gain map (relative to the finished SDR picture) ----
        var gain: FloatArray? = null
        var gw = 0
        var gh = 0
        if (exposure != null && exposure.size == count && p.hdrFactor > 1.04f) {
            val g = gainMap(alLuma, ghost, preview, exposure, w, h, p)
            val ds = max(1, (max(w, h) / 1024.0).roundToInt())
            if (ds > 1) {
                gw = w / ds
                gh = h / ds
                val o = FloatArray(gw * gh)
                val inv = 1f / (ds * ds)
                for (y in 0 until gh) for (x in 0 until gw) {
                    var s = 0f
                    for (yy in 0 until ds) for (xx in 0 until ds) s += g[(y * ds + yy) * w + x * ds + xx]
                    o[y * gw + x] = s * inv
                }
                gain = o
            } else {
                gain = g; gw = w; gh = h
            }
        }

        val prepared = MertensPrepared(w, h, count, ref, shifts, wb, corr, tone, preview, gain, gw, gh, ghostPix.toFloat() / max(1, n), if (p.debug) ghost else null)
        prepared.denoise = p.denoise
        prepared.sharpen = p.sharpen
        prepared.chromaKeep = p.chromaKeep
        prepared.chromaDn = p.chromaDenoise
        prepared.colorGain = cGain
        prepared.refLuma = alLuma[ref]
        prepared.colorSat = cSat
        if (p.faceMask != null || p.skyMask != null) {
            val mb = ByteArray(n * 4)
            for (i in 0 until n) {
                mb[i * 4] = ((p.faceMask?.get(i) ?: 0f).coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
                mb[i * 4 + 1] = ((p.skyMask?.get(i) ?: 0f).coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
            }
            prepared.maskBytes = mb
        }
        return prepared
    }

    /**
     * Blending clipped / near-white frames into a region washes its colour out and tints it. Chromaticity (channel / luma)
     * does not change with exposure, so where frames are not clipped we take the colour they agree on and give it to the
     * fused luminance. Luma-neutral: only chroma moves, so the tone the pyramid produced is untouched.
     */
    /**
     * Estimates, on pixels that are well exposed in both frames, per-channel gains (tint) and a saturation factor that make
     * [frame] look like [ref], then applies them to [frame] in place. The gains / factor are returned for the full-size GPU pass.
     */
    private fun matchColours(ref: IntArray, frame: IntArray, n: Int, gains: FloatArray, sats: FloatArray, k: Int) {
        val step = max(1, n / 80000)
        var cnt = 0
        var y0s = 0.0; var r0s = 0.0; var g0s = 0.0; var b0s = 0.0
        var y1s = 0.0; var r1s = 0.0; var g1s = 0.0; var b1s = 0.0
        var i = 0
        while (i < n) {
            val a = ref[i]; val b = frame[i]
            val ar = ((a shr 16) and 255) / 255f; val ag = ((a shr 8) and 255) / 255f; val ab = (a and 255) / 255f
            val br = ((b shr 16) and 255) / 255f; val bg = ((b shr 8) and 255) / 255f; val bb = (b and 255) / 255f
            val ya = 0.299f * ar + 0.587f * ag + 0.114f * ab
            val yb = 0.299f * br + 0.587f * bg + 0.114f * bb
            if (ya in 0.12f..0.88f && yb in 0.12f..0.88f) {
                cnt++
                y0s += ya; r0s += ar; g0s += ag; b0s += ab
                y1s += yb; r1s += br; g1s += bg; b1s += bb
            }
            i += step
        }
        if (cnt < 1500) return
        gains[0] = ((r0s * y1s) / (y0s * r1s)).toFloat().coerceIn(0.85f, 1.18f)
        gains[1] = ((g0s * y1s) / (y0s * g1s)).toFloat().coerceIn(0.85f, 1.18f)
        gains[2] = ((b0s * y1s) / (y0s * b1s)).toFloat().coerceIn(0.85f, 1.18f)
        var c0 = 0.0; var c1 = 0.0
        i = 0
        while (i < n) {
            val a = ref[i]; val b = frame[i]
            val ar = ((a shr 16) and 255) / 255f; val ag = ((a shr 8) and 255) / 255f; val ab = (a and 255) / 255f
            val br = ((b shr 16) and 255) / 255f * gains[0]; val bg = ((b shr 8) and 255) / 255f * gains[1]; val bb = (b and 255) / 255f * gains[2]
            val ya = 0.299f * ar + 0.587f * ag + 0.114f * ab
            val yb = 0.299f * br + 0.587f * bg + 0.114f * bb
            if (ya in 0.12f..0.88f && yb in 0.12f..0.88f) {
                c0 += abs(ar - ya) + abs(ag - ya) + abs(ab - ya)
                c1 += abs(br - yb) + abs(bg - yb) + abs(bb - yb)
            }
            i += step
        }
        sats[k] = if (c1 > 1e-6) (c0 / c1).toFloat().coerceIn(0.9f, 1.6f) else 1f
        val s = sats[k]
        MPar.rows(n) { s0, e0 ->
            for (j in s0 until e0) {
                val q = frame[j]
                val r = ((q shr 16) and 255) * (1f / 255f) * gains[0]
                val g = ((q shr 8) and 255) * (1f / 255f) * gains[1]
                val b = (q and 255) * (1f / 255f) * gains[2]
                val y = 0.299f * r + 0.587f * g + 0.114f * b
                val rr = ((y + (r - y) * s) * 255f + 0.5f).toInt().coerceIn(0, 255)
                val gg = ((y + (g - y) * s) * 255f + 0.5f).toInt().coerceIn(0, 255)
                val bb2 = ((y + (b - y) * s) * 255f + 0.5f).toInt().coerceIn(0, 255)
                frame[j] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb2
            }
        }
    }

    private fun chromaRestore(fused: Array<FloatArray>, al: Array<IntArray>, wb: Array<FloatArray>, n: Int, strength: Float, sky: FloatArray?, skyHold: Float) {
        val fr = fused[0]
        val fg = fused[1]
        val fb = fused[2]
        MPar.rows(n) { a, b ->
            for (i in a until b) {
                val yf = 0.299f * fr[i] + 0.587f * fg[i] + 0.114f * fb[i]
                if (yf < 0.03f) continue
                var sr = 0f
                var sg = 0f
                var sb = 0f
                var sw = 0f
                for (k in al.indices) {
                    val q = al[k][i]
                    val r = ((q shr 16) and 255) * (1f / 255f)
                    val g = ((q shr 8) and 255) * (1f / 255f)
                    val bl = (q and 255) * (1f / 255f)
                    if (max(r, max(g, bl)) > 0.96f || min(r, min(g, bl)) < 0.03f) continue // a clipped channel hides the true colour
                    val yk = 0.299f * r + 0.587f * g + 0.114f * bl
                    if (yk < 0.06f) continue
                    val wk = wb[k][i]
                    val inv = wk / yk
                    sr += (r - yk) * inv
                    sg += (g - yk) * inv
                    sb += (bl - yk) * inv
                    sw += wk
                }
                if (sw < 0.2f) continue
                val st = if (sky != null) strength + (1f - strength) * sky[i] * skyHold else strength // sky: colour restored almost fully
                val conf = smooth(0.2f, 0.6f, sw) * smooth(0.03f, 0.12f, yf) * st
                val k = yf / sw
                val dr = (sr * k - (fr[i] - yf)) * conf
                val dg = (sg * k - (fg[i] - yf)) * conf
                val db = (sb * k - (fb[i] - yf)) * conf
                fr[i] = (fr[i] + dr).coerceIn(0f, 1f)
                fg[i] = (fg[i] + dg).coerceIn(0f, 1f)
                fb[i] = (fb[i] + db).coerceIn(0f, 1f)
            }
        }
    }

    private fun buildTone(fused: Array<FloatArray>, n: Int, p: MertensParams): MertensTone {
        val hist = IntArray(1024)
        for (i in 0 until n) {
            val y = 0.299f * fused[0][i] + 0.587f * fused[1][i] + 0.114f * fused[2][i]
            hist[(y * 1023f).toInt().coerceIn(0, 1023)]++
        }
        fun pct(q: Float): Float {
            val target = (n * q).toLong()
            var acc = 0L
            for (i in 0 until 1024) { acc += hist[i]; if (acc >= target) return i / 1023f }
            return 1f
        }
        if (!p.finish) return MertensTone(FloatArray(1025) { it / 1024f }, 1f)
        // black / white points: only ever stretch, and only a little (a natural picture keeps true blacks and a real top end)
        val black = pct(0.002f).coerceIn(0f, 0.06f)
        val white = pct(0.998f).coerceIn(0.94f, 1f)
        val size = 1025
        val lut = FloatArray(size)
        val twoPi = (2.0 * Math.PI).toFloat()
        for (i in 0 until size) {
            val y = i / (size - 1f)
            var v = ((y - black) / (white - black)).coerceIn(0f, 1f)
            v = (v - p.sCurve * sin(twoPi * v) / twoPi).coerceIn(0f, 1f) // soft S-curve
            lut[i] = v
        }
        return MertensTone(lut, p.saturation, black, white, p.sCurve)
    }

    private fun gainMap(
        alLuma: Array<ByteArray>, ghost: Array<FloatArray?>, sdr: IntArray,
        expo: FloatArray, w: Int, h: Int, p: MertensParams
    ): FloatArray {
        val n = w * h
        val count = alLuma.size
        val off = 0.015625f
        val lf = ln(p.hdrFactor)
        val g = FloatArray(n)
        MPar.rows(n) { a, b ->
            for (i in a until b) {
                val q = sdr[i]
                val y = 0.2126f * LIN[(q shr 16) and 255] + 0.7152f * LIN[(q shr 8) and 255] + 0.0722f * LIN[q and 255]
                // scene radiance (0 EV frame = 1.0) from every frame that is neither clipped nor buried in noise
                var num = 0f
                var den = 0f
                for (k in 0 until count) {
                    val zi = alLuma[k][i].toInt() and 255
                    val z = zi / 255f
                    var v = 1f - abs(2f * z - 1f).pow(4)
                    if (z < 0.02f || z > 0.985f) v = 0f
                    val gk = ghost[k]
                    if (gk != null) v *= gk[i]
                    num += v * LIN[zi] / expo[k]
                    den += v
                }
                val rad = if (den > 1e-4f) num / den else y
                // only genuinely bright scene areas are boosted; shadows keep the lifted look of the SDR picture
                val wgt = smooth(0.55f, 0.95f, gammaEnc(min(rad, 1f)))
                val target = y + (max(rad, y) - y) * wgt
                val gain = ((target + off) / (y + off)).coerceIn(1f, p.hdrFactor)
                g[i] = ln(gain) / lf
            }
        }
        return boxBlur(boxBlur(g, w, h, 2), w, h, 2)
    }

    // ------------------------------------------------------------------ stage B: full resolution in strips

    /** Streams the finished full-resolution picture to [sink]. [src] must be in the same order as [work] given to [prepare]. */
    fun render(src: Array<MertensSource>, prep: MertensPrepared, sink: MertensSink, stripBudgetInts: Int = 14_000_000) {
        val count = prep.count
        require(src.size == count)
        val fw = src[0].width
        val fh = src[0].height
        val w = prep.w
        val h = prep.h
        val sx = fw.toFloat() / w
        val sy = fh.toFloat() / h
        val bilinearFrames = fw.toLong() * fh <= 20_000_000L
        val fdx = FloatArray(count) { prep.shifts[it][0] * sx }
        val fdy = FloatArray(count) { prep.shifts[it][1] * sy }
        val wts = prep.weights
        val c0 = prep.corr[0]
        val c1 = prep.corr[1]
        val c2 = prep.corr[2]
        val tone = prep.tone

        var stripRows = (stripBudgetInts / (count.toLong() * fw)).toInt().coerceIn(16, fh)
        if (stripRows > 16) stripRows = (stripRows / 16) * 16
        val bufs = Array(count) { IntArray((stripRows + 8) * fw) }
        val outRows = IntArray(stripRows * fw)

        val xi = IntArray(fw)
        val xf = FloatArray(fw)
        for (x in 0 until fw) {
            val fx = ((x + 0.5f) / sx - 0.5f).coerceIn(0f, w - 1.001f)
            xi[x] = fx.toInt()
            xf[x] = fx - xi[x]
        }

        var y0 = 0
        while (y0 < fh) {
            val y1 = min(fh, y0 + stripRows)
            val rowLo = IntArray(count)
            val rowHi = IntArray(count)
            for (k in 0 until count) {
                rowLo[k] = (y0 + floor(fdy[k]).toInt() - 1).coerceIn(0, fh - 1)
                rowHi[k] = (y1 + floor(fdy[k]).toInt() + 3).coerceIn(rowLo[k] + 1, fh)
            }
            // the frames are separate JPEGs with separate decoders: decode them side by side
            MPar.each(count) { k -> src[k].readRows(rowLo[k], rowHi[k], bufs[k]) }
            val sy0 = y0
            MPar.rows(y1 - sy0) { ra, rb ->
                for (r in ra until rb) {
                    val y = sy0 + r
                    val fy = ((y + 0.5f) / sy - 0.5f).coerceIn(0f, h - 1.001f)
                    val yi = fy.toInt()
                    val yf = fy - yi
                    val rowA = yi * w
                    val rowB = rowA + w
                    for (x in 0 until fw) {
                        val a = rowA + xi[x]
                        val b = rowB + xi[x]
                        val f = xf[x]
                        var cr = 0f
                        var cg = 0f
                        var cb = 0f
                        for (k in 0 until count) {
                            val wk = wts[k]
                            val wt = (wk[a] * (1f - f) + wk[a + 1] * f) * (1f - yf) + (wk[b] * (1f - f) + wk[b + 1] * f) * yf
                            if (wt < 1e-4f) continue
                            val buf = bufs[k]
                            val lo = rowLo[k]
                            val hiR = rowHi[k] - 1
                            val sxk = x + fdx[k]
                            val syk = y + fdy[k]
                            val pr: Float
                            val pg: Float
                            val pb: Float
                            if (bilinearFrames) {
                                val x0f = floor(sxk).toInt()
                                val y0f = floor(syk).toInt()
                                val ax = sxk - x0f
                                val ay = syk - y0f
                                val xa = x0f.coerceIn(0, fw - 1)
                                val xb = (x0f + 1).coerceIn(0, fw - 1)
                                val ya = (y0f.coerceIn(0, fh - 1).coerceIn(lo, hiR) - lo) * fw
                                val yb = ((y0f + 1).coerceIn(0, fh - 1).coerceIn(lo, hiR) - lo) * fw
                                val p00 = buf[ya + xa]; val p01 = buf[ya + xb]; val p10 = buf[yb + xa]; val p11 = buf[yb + xb]
                                val w00 = (1f - ax) * (1f - ay); val w01 = ax * (1f - ay); val w10 = (1f - ax) * ay; val w11 = ax * ay
                                pr = ((p00 shr 16) and 255) * w00 + ((p01 shr 16) and 255) * w01 + ((p10 shr 16) and 255) * w10 + ((p11 shr 16) and 255) * w11
                                pg = ((p00 shr 8) and 255) * w00 + ((p01 shr 8) and 255) * w01 + ((p10 shr 8) and 255) * w10 + ((p11 shr 8) and 255) * w11
                                pb = (p00 and 255) * w00 + (p01 and 255) * w01 + (p10 and 255) * w10 + (p11 and 255) * w11
                            } else {
                                val xx = (sxk + 0.5f).toInt().coerceIn(0, fw - 1)
                                val yy = ((syk + 0.5f).toInt().coerceIn(0, fh - 1).coerceIn(lo, hiR) - lo) * fw
                                val q = buf[yy + xx]
                                pr = ((q shr 16) and 255).toFloat(); pg = ((q shr 8) and 255).toFloat(); pb = (q and 255).toFloat()
                            }
                            cr += wt * pr; cg += wt * pg; cb += wt * pb
                        }
                        cr += (c0[a] * (1f - f) + c0[a + 1] * f) * (1f - yf) + (c0[b] * (1f - f) + c0[b + 1] * f) * yf
                        cg += (c1[a] * (1f - f) + c1[a + 1] * f) * (1f - yf) + (c1[b] * (1f - f) + c1[b + 1] * f) * yf
                        cb += (c2[a] * (1f - f) + c2[a + 1] * f) * (1f - yf) + (c2[b] * (1f - f) + c2[b + 1] * f) * yf
                        outRows[r * fw + x] = tone.argb(cr * (1f / 255f), cg * (1f / 255f), cb * (1f / 255f), x, y)
                    }
                }
            }
            sink.writeRows(y0, y1, outRows)
            y0 = y1
        }
    }

    /** Convenience for tests / small images: prepare + render with in-memory sources. */
    fun fuseInMemory(
        frames: Array<IntArray>, fw: Int, fh: Int, work: Array<IntArray>, ww: Int, wh: Int,
        ref: Int, exposure: FloatArray?, p: MertensParams = MertensParams()
    ): Pair<MertensPrepared, IntArray> {
        val prep = prepare(work, ww, wh, ref, exposure, p)
        val out = IntArray(fw * fh)
        val srcs = Array<MertensSource>(frames.size) { k ->
            object : MertensSource {
                override val width = fw
                override val height = fh
                override fun readRows(y0: Int, y1: Int, dst: IntArray) {
                    System.arraycopy(frames[k], y0 * fw, dst, 0, (y1 - y0) * fw)
                }
            }
        }
        render(srcs, prep, object : MertensSink {
            override fun writeRows(y0: Int, y1: Int, rows: IntArray) {
                System.arraycopy(rows, 0, out, y0 * fw, (y1 - y0) * fw)
            }
        }, 2_000_000)
        return Pair(prep, out)
    }
}
