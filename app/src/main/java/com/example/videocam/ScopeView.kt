package com.example.videocam

import android.content.Context
import android.graphics.*
import android.view.View

/** Histogram, zebras or focus peaking, worked out on the monitor from the picture it received. */
class ScopeView(context: Context) : View(context) {
    var mode = 0 // 0 off, 1 histogram, 2 zebras, 3 peaking
        set(v) { field = v; mask = null; bins = null; invalidate() }
    private var mask: Bitmap? = null
    private var bins: IntArray? = null
    private val paint = Paint()

    /** [picture] is a small, upright copy of what is on screen. */
    fun analyse(picture: Bitmap) {
        val w = picture.width
        val h = picture.height
        val px = IntArray(w * h).also { picture.getPixels(it, 0, w, 0, 0, w, h) }
        val y = IntArray(px.size) { i -> val c = px[i]; (Color.red(c) * 54 + Color.green(c) * 183 + Color.blue(c) * 19) shr 8 }
        bins = if (mode == 1) IntArray(64).also { b -> for (v in y) b[v shr 2]++ } else null
        mask = if (mode < 2) null else {
            val out = IntArray(px.size)
            for (j in 0 until h - 1) for (i in 0 until w - 1) {
                val n = j * w + i
                if (mode == 2 && y[n] >= 242 && (i + j) % 6 < 3) out[n] = Color.WHITE
                if (mode == 2 && y[n] >= 242 && (i + j) % 6 >= 3) out[n] = Color.BLACK
                if (mode == 3 && Math.abs(y[n] - y[n + 1]) + Math.abs(y[n] - y[n + w]) > 40) out[n] = Color.GREEN
            }
            Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
        }
        invalidate()
    }

    private val maskBox = RectF()


    override fun onDraw(c: Canvas) {
        mask?.let {
            val s = minOf(width / it.width.toFloat(), height / it.height.toFloat())
            val x = (width - it.width * s) / 2
            val y = (height - it.height * s) / 2
            maskBox.set(x, y, x + it.width * s, y + it.height * s)
            c.drawBitmap(it, null, maskBox, null)
        }
        bins?.let { b ->
            val d = resources.displayMetrics.density
            val top = maxOf(1, b.maxOrNull() ?: 1)
            val base = height - 12 * d
            paint.color = 0xAA000000.toInt()
            c.drawRect(12 * d, base - 64 * d, 140 * d, base, paint)
            paint.color = Color.WHITE
            for (i in b.indices) c.drawRect((12 + i * 2) * d, base - 64 * d * b[i] / top, (14 + i * 2) * d, base, paint)
        }
    }
}
