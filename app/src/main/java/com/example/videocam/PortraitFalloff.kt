package com.example.videocam

import kotlin.math.max
import kotlin.math.min

/**
 * A small map of how "near" each background pixel is to the person: 1 beside them (light blur), falling smoothly
 * to 0 far away (full blur). If their feet are in the picture, the ground around that height counts as near too.
 */
object PortraitFalloff {
    class Near(val map: FloatArray, val w: Int, val h: Int)

    fun nearness(mask: FloatArray, mw: Int, mh: Int): Near {
        val s = min(1f, 256f / max(mw, mh))
        val w = max(2, (mw * s).toInt())
        val h = max(2, (mh * s).toInt())
        val d = FloatArray(w * h) { if (mask[(it / w) * mh / h * mw + (it % w) * mw / w] > 0.5f) 0f else 1e6f }
        var bottom = -1
        for (i in d.indices) if (d[i] == 0f) bottom = i / w
        fun take(i: Int, x: Int, y: Int, cost: Float) {
            if (x in 0 until w && y in 0 until h) d[i] = min(d[i], d[y * w + x] + cost)
        }
        // two-pass distance from the person
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            take(i, x - 1, y, 1f); take(i, x, y - 1, 1f); take(i, x - 1, y - 1, 1.41f); take(i, x + 1, y - 1, 1.41f)
        }
        for (y in h - 1 downTo 0) for (x in w - 1 downTo 0) {
            val i = y * w + x
            take(i, x + 1, y, 1f); take(i, x, y + 1, 1f); take(i, x + 1, y + 1, 1.41f); take(i, x - 1, y + 1, 1.41f)
        }
        fun fade(t: Float): Float { val c = t.coerceIn(0f, 1f); return 1f - c * c * (3f - 2f * c) }
        val reach = 0.22f * max(w, h)
        val feet = bottom >= 0 && bottom < h * 0.95f
        val map = FloatArray(w * h) {
            var n = fade(d[it] / reach)
            if (feet) n = max(n, fade((bottom - it / w) / (0.25f * h)))
            n
        }
        return Near(map, w, h)
    }
}
