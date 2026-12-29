package com.example.videocam

/** Bicubic (Catmull-Rom) enlargement with a halo-limited sharpen. Free of Android classes. */
object Upscaler {
    private class Taps(src: Int, dst: Int) {
        val index = IntArray(dst * 4)
        val weight = FloatArray(dst * 4)
        init {
            for (d in 0 until dst) {
                val at = (d + 0.5f) * src / dst - 0.5f
                val i = kotlin.math.floor(at).toInt()
                val t = at - i
                weight[d * 4] = ((-0.5f * t + 1f) * t - 0.5f) * t
                weight[d * 4 + 1] = (1.5f * t - 2.5f) * t * t + 1f
                weight[d * 4 + 2] = ((-1.5f * t + 2f) * t + 0.5f) * t
                weight[d * 4 + 3] = (0.5f * t - 0.5f) * t * t
                for (k in 0..3) index[d * 4 + k] = (i + k - 1).coerceIn(0, src - 1)
            }
        }
    }

    private fun mix(p0: Int, p1: Int, p2: Int, p3: Int, w: FloatArray, o: Int): Int {
        var out = 0xFF shl 24
        var sh = 16
        while (sh >= 0) {
            val v = ((p0 shr sh) and 255) * w[o] + ((p1 shr sh) and 255) * w[o + 1] +
                ((p2 shr sh) and 255) * w[o + 2] + ((p3 shr sh) and 255) * w[o + 3]
            out = out or ((v + 0.5f).toInt().coerceIn(0, 255) shl sh)
            sh -= 8
        }
        return out
    }

    class Plan(private val sw: Int, private val sh: Int, val dw: Int, val dh: Int) {
        private val xs = Taps(sw, dw)
        private val ys = Taps(sh, dh)

        /**
         * Renders output rows [y0, y0 + rows). [read] fills a buffer with source rows [top, top + count).
         * Returns dw * rows pixels. Safe to call from several threads.
         */
        fun band(y0: Int, rows: Int, amount: Float, read: (top: Int, count: Int, into: IntArray) -> Unit): IntArray {
            val first = maxOf(0, y0 - 1)
            val last = minOf(dh, y0 + rows + 1) // one extra row on each side for the sharpen
            val top = ys.index[first * 4]
            val bottom = ys.index[(last - 1) * 4 + 3]
            val src = IntArray(sw * (bottom - top + 1)).also { read(top, bottom - top + 1, it) }
            val wide = IntArray(dw * (bottom - top + 1))
            for (r in 0..bottom - top) {
                val row = r * sw
                for (x in 0 until dw) {
                    val o = x * 4
                    wide[r * dw + x] = mix(src[row + xs.index[o]], src[row + xs.index[o + 1]],
                        src[row + xs.index[o + 2]], src[row + xs.index[o + 3]], xs.weight, o)
                }
            }
            val tall = IntArray(dw * (last - first))
            for (y in first until last) {
                val o = y * 4
                val a = (ys.index[o] - top) * dw
                val b = (ys.index[o + 1] - top) * dw
                val c = (ys.index[o + 2] - top) * dw
                val d = (ys.index[o + 3] - top) * dw
                for (x in 0 until dw) tall[(y - first) * dw + x] = mix(wide[a + x], wide[b + x], wide[c + x], wide[d + x], ys.weight, o)
            }
            val out = IntArray(dw * rows)
            for (r in 0 until rows) {
                val y = y0 + r - first
                val up = maxOf(0, y - 1) * dw
                val down = minOf(last - first - 1, y + 1) * dw
                for (x in 0 until dw) {
                    val c = tall[y * dw + x]
                    val l = tall[y * dw + maxOf(0, x - 1)]
                    val rt = tall[y * dw + minOf(dw - 1, x + 1)]
                    val u = tall[up + x]
                    val dn = tall[down + x]
                    var px = 0xFF shl 24
                    var sh = 16
                    while (sh >= 0) {
                        val v = (c shr sh) and 255
                        val n0 = (l shr sh) and 255
                        val n1 = (rt shr sh) and 255
                        val n2 = (u shr sh) and 255
                        val n3 = (dn shr sh) and 255
                        val detail = v - (n0 + n1 + n2 + n3) / 4f
                        // flat areas and noise (tiny differences) are left alone; edges may overshoot only slightly
                        val boost = if (kotlin.math.abs(detail) < 2f) 0f else detail * amount
                        val lo = minOf(v, n0, n1, minOf(n2, n3)) - 4
                        val hi = maxOf(v, n0, n1, maxOf(n2, n3)) + 4
                        px = px or ((v + boost).toInt().coerceIn(lo, hi).coerceIn(0, 255) shl sh)
                        sh -= 8
                    }
                    out[r * dw + x] = px
                }
            }
            return out
        }
    }
}
