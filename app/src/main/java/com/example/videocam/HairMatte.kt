package com.example.videocam

import android.graphics.Bitmap
import android.os.SystemClock
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Hair-aware matte refinement for stills, run at a 1080p-class working size (about 2 MP, aspect kept).
 *
 * The coarse model mask (ML Kit 1024 px / MODNet 512 px) is refined in three steps:
 *  1. two guided filters on the photo's luminance: a wide one for the outline and a tight one for single strands
 *     (strands only the tight pass sees are kept);
 *  2. a colour model: inside a band around the mask edge the local foreground and background colours are estimated
 *     from the confident pixels on either side, and each pixel's alpha is solved from where its colour lies between
 *     the two (this is what finds hair strands the model missed, outside its mask, against a contrasting background);
 *  3. light shaping that removes the faint halo without hardening the strands.
 * Where foreground and background colours are too close for the colour model, the guided result stands alone.
 */
object HairMatte {
    /** Exact-size scratch arrays reused inside one matte job (was ~25 fresh float arrays of 1080p size per call). Cleared when the job ends. */
    private val pool = ThreadLocal.withInitial { arrayOfNulls<FloatArray>(16) }
    private fun tmpF(slot: Int, n: Int, clear: Boolean = false): FloatArray {
        val p = pool.get()!!
        var a = p[slot]
        if (a == null || a.size != n) { a = FloatArray(n); p[slot] = a } else if (clear) a.fill(0f)
        return a
    }
    private fun clearPool() { java.util.Arrays.fill(pool.get()!!, null) }

    private fun budget(): Int = if (Perf.workers() >= 4) 1920 * 1080 else 1280 * 720

    fun refineCutout(c: CutoutCache.Cutout, photo: Bitmap): CutoutCache.Cutout? =
        if (c.refined) c else refineMask(c.mask, c.w, c.h, photo)

    /** Refines [mask] (mw x mh, any size with the photo's shape) using [photo]; null if anything fails (caller keeps the old path). */
    fun refineMask(mask: FloatArray, mw: Int, mh: Int, photo: Bitmap): CutoutCache.Cutout? {
        if (mw < 2 || mh < 2 || mask.size < mw * mh || photo.isRecycled) return null
        val s = min(1f, sqrt(budget().toFloat() / (photo.width.toFloat() * photo.height)))
        val gw = max(8, (photo.width * s).roundToInt())
        val gh = max(8, (photo.height * s).roundToInt())
        var guide: Bitmap? = null
        return try {
            guide = scaleTo(photo, gw, gh)
            val a = refine(mask, mw, mh, guide)
            // photos bigger than the working size also get a native-resolution matte (no resolution cap)
            val big = photo.width.toLong() * photo.height > gw.toLong() * gh * 12 / 10
            val hi = if (big) runCatching { fullRes(a, gw, gh, photo) }.getOrNull() else null
            CutoutCache.Cutout(a, gw, gh, SystemClock.elapsedRealtime(), true, hi, if (hi != null) photo.width else 0, if (hi != null) photo.height else 0)
        } catch (_: Throwable) {
            null
        } finally {
            if (guide != null && guide !== photo) guide.recycle()
            clearPool()
        }
    }

    /** Halving steps (2x2 averages) then one small bilinear step: no aliasing on strands. */
    internal fun scaleTo(src: Bitmap, gw: Int, gh: Int): Bitmap {
        if (src.width == gw && src.height == gh) return src
        var cur = src
        while (cur.width / 2 >= gw && cur.height / 2 >= gh) {
            val n = Bitmap.createScaledBitmap(cur, cur.width / 2, cur.height / 2, true)
            if (cur !== src) cur.recycle()
            cur = n
        }
        if (cur.width != gw || cur.height != gh) {
            val n = Bitmap.createScaledBitmap(cur, gw, gh, true)
            if (cur !== src) cur.recycle()
            cur = n
        }
        return cur
    }


    /**
     * Native-resolution alpha (8 bit, one byte per photo pixel) from the 1080p-class matte [a].
     * The wide colour / outline work was done at working size; here only the strand-scale guided filter runs again, on the
     * photo's own full-size luminance, so every hair keeps its real position and width. Only tiles that touch the matte
     * edge are filtered (1024 px tiles, so memory stays small whatever the photo size, 12 MP or 200 MP).
     */
    private fun fullRes(a: FloatArray, gw: Int, gh: Int, photo: Bitmap): ByteArray {
        val bw = photo.width
        val bh = photo.height
        val out = ByteArray(bw * bh)
        val s = sqrt(bw.toFloat() * bh / (gw.toFloat() * gh))
        val r = max(2, (s * 1.2f).roundToInt()).coerceAtMost(12) // strand-scale window in photo pixels
        val m = 2 * r + 2                                       // tile margin
        val ng = gw * gh
        val unc = tmpF(11, ng)
        for (i in 0 until ng) unc[i] = if (a[i] > 0.01f && a[i] < 0.99f) 1f else 0f
        val band = tmpF(12, ng)
        box(unc, gw, gh, 3, tmpF(13, ng), band)
        val tile = 1024
        var ty = 0
        while (ty < bh) {
            val th = min(tile, bh - ty)
            var tx = 0
            while (tx < bw) {
                val tw = min(tile, bw - tx)
                val ex0 = max(0, tx - m); val ey0 = max(0, ty - m)
                val ex1 = min(bw, tx + tw + m); val ey1 = min(bh, ty + th + m)
                val ew = ex1 - ex0; val eh = ey1 - ey0
                // does the coarse matte have an edge anywhere in this tile?
                val cx0 = (ex0.toLong() * gw / bw).toInt().coerceIn(0, gw - 1)
                val cx1 = ((ex1.toLong() * gw + bw - 1) / bw).toInt().coerceIn(cx0 + 1, gw)
                val cy0 = (ey0.toLong() * gh / bh).toInt().coerceIn(0, gh - 1)
                val cy1 = ((ey1.toLong() * gh + bh - 1) / bh).toInt().coerceIn(cy0 + 1, gh)
                var edge = false
                loop@ for (y in cy0 until cy1) { val o = y * gw; for (x in cx0 until cx1) if (band[o + x] > 0.0005f) { edge = true; break@loop } }
                val p = upRegion(a, gw, gh, bw, bh, ex0, ey0, ew, eh)
                var q = p
                if (edge) {
                    val px = IntArray(ew * eh)
                    photo.getPixels(px, 0, ew, ex0, ey0, ew, eh)
                    val lum = tmpF(6, ew * eh)
                    for (i in lum.indices) {
                        val c = px[i]
                        lum[i] = (0.299f * ((c shr 16) and 255) + 0.587f * ((c shr 8) and 255) + 0.114f * (c and 255)) / 255f
                    }
                    q = guided(p, lum, ew, eh, r, 1.5e-4f, tmpF(7, ew * eh))
                    for (i in q.indices) {
                        val v = ((q[i] - 0.03f) / 0.94f).coerceIn(0f, 1f)   // same light shaping as the working-size matte
                        val sm = v * v * (3f - 2f * v)
                        q[i] = 0.25f * sm + 0.75f * v
                    }
                }
                for (y in 0 until th) {
                    val src = (ty - ey0 + y) * ew + (tx - ex0)
                    val dst = (ty + y) * bw + tx
                    for (x in 0 until tw) out[dst + x] = (q[src + x] * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
                }
                tx += tile
            }
            ty += tile
        }
        return out
    }

    /** Bilinear lift of the working-size matte to the photo region (rx, ry, rw x rh) in photo pixels. */
    private fun upRegion(a: FloatArray, gw: Int, gh: Int, bw: Int, bh: Int, rx: Int, ry: Int, rw: Int, rh: Int): FloatArray {
        val o = FloatArray(rw * rh)
        val x0 = IntArray(rw); val x1 = IntArray(rw); val wx = FloatArray(rw)
        for (x in 0 until rw) {
            val f = ((rx + x + 0.5f) * gw / bw - 0.5f).coerceIn(0f, gw - 1f)
            x0[x] = f.toInt(); x1[x] = min(x0[x] + 1, gw - 1); wx[x] = f - x0[x]
        }
        for (y in 0 until rh) {
            val f = ((ry + y + 0.5f) * gh / bh - 0.5f).coerceIn(0f, gh - 1f)
            val y0 = f.toInt(); val y1 = min(y0 + 1, gh - 1); val wy = f - y0
            for (x in 0 until rw) {
                val t = a[y0 * gw + x0[x]] * (1 - wx[x]) + a[y0 * gw + x1[x]] * wx[x]
                val u = a[y1 * gw + x0[x]] * (1 - wx[x]) + a[y1 * gw + x1[x]] * wx[x]
                o[y * rw + x] = t * (1 - wy) + u * wy
            }
        }
        return o
    }

    private fun smooth(a: Float, b: Float, x: Float): Float {
        val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun refine(alpha: FloatArray, aw: Int, ah: Int, guide: Bitmap): FloatArray {
        val w = guide.width
        val h = guide.height
        val n = w * h
        val px = IntArray(n)
        guide.getPixels(px, 0, w, 0, 0, w, h)
        val p0 = up(alpha, aw, ah, w, h)
        val tmp = tmpF(7, n)

        // 1. guided filters (outline + strands)
        val g = run {
            val lum = tmpF(6, n)
            for (i in 0 until n) {
                val p = px[i]
                lum[i] = (0.299f * ((p shr 16) and 255) + 0.587f * ((p shr 8) and 255) + 0.114f * (p and 255)) / 255f
            }
            val wide = guided(p0, lum, w, h, max(3, w / 190), 8e-4f, tmp)
            val fine = guided(p0, lum, w, h, 2, 1.5e-4f, tmp)
            for (i in 0 until n) {
                val a = wide[i]; val f = fine[i]
                // strands: where the tight pass sees more subject than the wide pass, keep it
                wide[i] = max(a, 0.5f * (a + f) + 0.5f * max(0f, f - a) * 1.4f).coerceIn(0f, 1f)
            }
            wide
        }

        // 2. trimap flags: 1 = sure foreground, 2 = sure background, 4 = near the mask edge (where hair can be)
        val kind = ByteArray(n)
        run {
            val unc = tmpF(11, n)
            val band = tmpF(12, n)
            for (i in 0 until n) unc[i] = if (p0[i] > 0.03f && p0[i] < 0.97f) 1f else 0f
            box(unc, w, h, max(3, w / 110), tmp, band)
            for (i in 0 until n) {
                val near = band[i] > 0.0005f
                var k = if (near) 4 else 0
                if (p0[i] > 0.94f) k = k or 1 else if (p0[i] < 0.06f && !near) k = k or 2
                kind[i] = k.toByte()
            }
        }

        // 3. colour model: local F and B colours, alpha = position of the pixel colour between them
        val rc = max(8, w / 45)
        val fwB = tmpF(8, n)
        val bwB = tmpF(9, n)
        val w1 = tmpF(10, n)
        for (i in 0 until n) w1[i] = if ((kind[i].toInt() and 1) != 0) 1f else 0f
        box(w1, w, h, rc, tmp, fwB)
        for (i in 0 until n) w1[i] = if ((kind[i].toInt() and 2) != 0) 1f else 0f
        box(w1, w, h, rc, tmp, bwB)
        val num = tmpF(11, n, true)
        val den = tmpF(12, n, true)
        val cF = tmpF(13, n)
        val cB = tmpF(14, n)
        for (c in 0..2) {
            val sh = 16 - 8 * c
            for (i in 0 until n) w1[i] = if ((kind[i].toInt() and 1) != 0) ((px[i] shr sh) and 255) / 255f else 0f
            box(w1, w, h, rc, tmp, cF)
            for (i in 0 until n) w1[i] = if ((kind[i].toInt() and 2) != 0) ((px[i] shr sh) and 255) / 255f else 0f
            box(w1, w, h, rc, tmp, cB)
            for (i in 0 until n) {
                val fb = fwB[i]; val bb = bwB[i]
                if (fb < 0.02f || bb < 0.02f) continue
                val d = cF[i] / fb - cB[i] / bb
                val ic = ((px[i] shr sh) and 255) / 255f
                num[i] += (ic - cB[i] / bb) * d
                den[i] += d * d
            }
        }
        // per-pixel alpha + confidence (colour distance), then a 3x3 weighted smooth against JPEG noise
        for (i in 0 until n) {
            val dd = den[i]
            if (dd > 0.015f) {
                val ac = (num[i] / dd).coerceIn(0f, 1f)
                val cf = smooth(0.015f, 0.09f, dd)
                w1[i] = ac * cf
                den[i] = cf
            } else {
                w1[i] = 0f
                den[i] = 0f
            }
        }
        box(w1, w, h, 1, tmp, cF) // sum(ac*conf)
        box(den, w, h, 1, tmp, cB) // sum(conf)

        for (i in 0 until n) {
            var a = g[i]
            if ((kind[i].toInt() and 4) != 0 && fwB[i] >= 0.02f && bwB[i] >= 0.02f && cB[i] > 0.001f) {
                val ac = (cF[i] / cB[i]).coerceIn(0f, 1f)
                a += (ac - a) * min(1f, cB[i]) * 0.8f
            }
            // 4. shaping: trim the faint halo, keep strands soft
            val v = ((a - 0.03f) / 0.94f).coerceIn(0f, 1f)
            val s = v * v * (3f - 2f * v)
            g[i] = 0.25f * s + 0.75f * v
        }
        return g
    }

    private fun guided(p: FloatArray, g: FloatArray, w: Int, h: Int, r: Int, eps: Float, tmp: FloatArray): FloatArray {
        val n = w * h
        val mI = tmpF(0, n); val mP = tmpF(1, n); val mIP = tmpF(2, n); val mII = tmpF(3, n)
        val prod = FloatArray(n)
        box(g, w, h, r, tmp, mI)
        box(p, w, h, r, tmp, mP)
        for (i in 0 until n) prod[i] = g[i] * p[i]
        box(prod, w, h, r, tmp, mIP)
        for (i in 0 until n) prod[i] = g[i] * g[i]
        box(prod, w, h, r, tmp, mII)
        for (i in 0 until n) {
            val a = (mIP[i] - mI[i] * mP[i]) / (mII[i] - mI[i] * mI[i] + eps)
            mIP[i] = a
            mP[i] = mP[i] - a * mI[i]
        }
        box(mIP, w, h, r, tmp, mI)
        box(mP, w, h, r, tmp, mII)
        for (i in 0 until n) prod[i] = (mI[i] * g[i] + mII[i]).coerceIn(0f, 1f)
        return prod
    }

    private fun up(a: FloatArray, s0: Int, s1: Int, w: Int, h: Int): FloatArray {
        val out = FloatArray(w * h)
        val x0 = IntArray(w); val x1 = IntArray(w); val wx = FloatArray(w)
        for (x in 0 until w) {
            val f = ((x + 0.5f) * s0 / w - 0.5f).coerceIn(0f, s0 - 1f)
            x0[x] = f.toInt(); x1[x] = min(x0[x] + 1, s0 - 1); wx[x] = f - x0[x]
        }
        for (y in 0 until h) {
            val f = ((y + 0.5f) * s1 / h - 0.5f).coerceIn(0f, s1 - 1f)
            val y0 = f.toInt(); val y1 = min(y0 + 1, s1 - 1); val wy = f - y0
            for (x in 0 until w) {
                val t = a[y0 * s0 + x0[x]] * (1 - wx[x]) + a[y0 * s0 + x1[x]] * wx[x]
                val u = a[y1 * s0 + x0[x]] * (1 - wx[x]) + a[y1 * s0 + x1[x]] * wx[x]
                out[y * w + x] = t * (1 - wy) + u * wy
            }
        }
        return out
    }

    /** Mean over a (2r+1)^2 window (edges clamped), separable running sums, rows / column strips in parallel. */
    private fun box(src: FloatArray, w: Int, h: Int, r: Int, tmp: FloatArray, out: FloatArray) {
        val inv = 1f / (2 * r + 1)
        Perf.parallelFor(h) { y ->
            val o = y * w
            var sum = 0f
            for (k in -r..r) sum += src[o + k.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                tmp[o + x] = sum * inv
                sum += src[o + (x + r + 1).coerceAtMost(w - 1)] - src[o + (x - r).coerceAtLeast(0)]
            }
        }
        val strip = 64
        Perf.parallelFor((w + strip - 1) / strip) { s ->
            val x0 = s * strip
            val wd = min(w, x0 + strip) - x0
            val sum = FloatArray(wd)
            for (k in -r..r) { val o = k.coerceIn(0, h - 1) * w + x0; for (i in 0 until wd) sum[i] += tmp[o + i] }
            for (y in 0 until h) {
                val o = y * w + x0
                for (i in 0 until wd) out[o + i] = sum[i] * inv
                val a = (y + r + 1).coerceAtMost(h - 1) * w + x0
                val b = (y - r).coerceAtLeast(0) * w + x0
                for (i in 0 until wd) sum[i] += tmp[a + i] - tmp[b + i]
            }
        }
    }
}
