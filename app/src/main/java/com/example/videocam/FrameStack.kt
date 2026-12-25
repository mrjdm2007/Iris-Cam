package com.example.videocam

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlin.math.pow

/** Adds several frames together in linear light (for astro: many long exposures making up one very long one). */
object FrameStack {
    private const val ONE = 16384 // 1.0 in linear light

    private val LIN = IntArray(256) { i ->
        val v = i / 255f
        val l = if (v <= 0.04045f) v / 12.92f else ((v + 0.055f) / 1.055f).pow(2.4f)
        (l * ONE + 0.5f).toInt()
    }

    private val SRGB = IntArray(ONE + 1) { i ->
        val l = i / ONE.toFloat()
        val v = if (l <= 0.0031308f) l * 12.92f else 1.055f * l.pow(1f / 2.4f) - 0.055f
        (v * 255f + 0.5f).toInt().coerceIn(0, 255)
    }

    fun sum(jpegs: List<ByteArray>, deghost: Boolean = false): Bitmap? {
        if (jpegs.isEmpty()) return null
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpegs[0], 0, jpegs[0].size, o)
        val w = o.outWidth
        val h = o.outHeight
        if (w <= 0 || h <= 0) return null
        val acc = ShortArray(w * h * 3)
        var used = 0
        var ref: Bitmap? = null
        val base = IntArray(w)
        val row = IntArray(w)
        for (j in jpegs) {
            val b = BitmapFactory.decodeByteArray(j, 0, j.size) ?: continue
            if (b.width != w || b.height != h) {
                b.recycle()
                continue
            }
            val r = ref
            val (dx, dy) = if (r != null) shift(r, b) else 0 to 0
            for (y in 0 until h) {
                b.getPixels(row, 0, w, 0, (y + dy).coerceIn(0, h - 1), w, 1)
                r?.getPixels(base, 0, w, 0, y, w, 1)
                var k = y * w * 3
                for (x in 0 until w) {
                    var p = row[(x + dx).coerceIn(0, w - 1)]
                    // something moved here: take the first frame's pixel instead, so no ghost is added
                    if (r != null && kotlin.math.abs(((p shr 8) and 0xFF) - ((base[x] shr 8) and 0xFF)) > 36) p = base[x]
                    acc[k] = minOf(ONE, acc[k] + LIN[(p shr 16) and 0xFF]).toShort()
                    acc[k + 1] = minOf(ONE, acc[k + 1] + LIN[(p shr 8) and 0xFF]).toShort()
                    acc[k + 2] = minOf(ONE, acc[k + 2] + LIN[p and 0xFF]).toShort()
                    k += 3
                }
            }
            if (deghost && ref == null) ref = b else b.recycle()
            used++
        }
        ref?.recycle()
        if (used == 0) return null
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        for (y in 0 until h) {
            var k = y * w * 3
            for (x in 0 until w) {
                row[x] = (0xFF shl 24) or (SRGB[acc[k].toInt()] shl 16) or (SRGB[acc[k + 1].toInt()] shl 8) or SRGB[acc[k + 2].toInt()]
                k += 3
            }
            out.setPixels(row, 0, w, 0, y, w, 1)
        }
        return out
    }

    /** Hand-shake offset of [b] against [a], found on a 160 px copy. */
    private fun shift(a: Bitmap, b: Bitmap): Pair<Int, Int> {
        val w = 160
        val h = maxOf(16, 160 * a.height / a.width)
        fun green(s: Bitmap): IntArray {
            val small = Bitmap.createScaledBitmap(s, w, h, true)
            val px = IntArray(w * h)
            small.getPixels(px, 0, w, 0, 0, w, h)
            if (small !== s) small.recycle()
            return IntArray(px.size) { (px[it] shr 8) and 0xFF }
        }
        val p = green(a)
        val q = green(b)
        var best = Long.MAX_VALUE
        var at = 0 to 0
        for (dy in -4..4) for (dx in -4..4) {
            var e = 0L
            for (y in 4 until h - 4) for (x in 4 until w - 4) e += kotlin.math.abs(p[y * w + x] - q[(y + dy) * w + x + dx])
            if (e < best) { best = e; at = dx to dy }
        }
        return refine(a, b, at.first * a.width / w, at.second * a.height / h)
    }

    /** Narrows the coarse offset to single pixels on a full-resolution centre patch. */
    private fun refine(a: Bitmap, b: Bitmap, cx: Int, cy: Int): Pair<Int, Int> {
        val size = 384
        val r = a.width / 160 + 2
        val span = size + 2 * r
        val x0 = (a.width - size) / 2
        val y0 = (a.height - size) / 2
        val bx = x0 + cx - r
        val by = y0 + cy - r
        if (x0 < 0 || y0 < 0 || bx < 0 || by < 0 || bx + span > b.width || by + span > b.height) return cx to cy
        val p = IntArray(size * size)
        a.getPixels(p, 0, size, x0, y0, size, size)
        val q = IntArray(span * span)
        b.getPixels(q, 0, span, bx, by, span, span)
        var best = Long.MAX_VALUE
        var at = 0 to 0
        fun tryAt(dx: Int, dy: Int) {
            if (dx < -r || dx > r || dy < -r || dy > r) return
            var e = 0L
            for (y in 0 until size step 3) for (x in 0 until size step 3) {
                val g = (p[y * size + x] shr 8) and 0xFF
                val h = (q[(y + dy + r) * span + x + dx + r] shr 8) and 0xFF
                e += kotlin.math.abs(g - h)
            }
            if (e < best) { best = e; at = dx to dy }
        }
        for (dy in -r..r step 3) for (dx in -r..r step 3) tryAt(dx, dy)
        val (mx, my) = at
        for (dy in my - 2..my + 2) for (dx in mx - 2..mx + 2) tryAt(dx, dy)
        return cx + at.first to cy + at.second
    }
}
