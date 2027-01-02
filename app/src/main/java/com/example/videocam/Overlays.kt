package com.example.videocam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View

/** Thin red line around the screen edges while recording. */
class EdgeLineView(ctx: Context) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFE53935.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2f * resources.displayMetrics.density
    }

    override fun onDraw(c: Canvas) {
        val h = p.strokeWidth / 2f
        c.drawRect(h, h, width - h, height - h, p)
    }
}

/** Small vertical audio level meter (segments, peak hold). Level is 0..100. */
class AudioMeterView(ctx: Context) : View(ctx) {
    private val seg = Paint(Paint.ANTI_ALIAS_FLAG)
    private var level = 0
    private var peak = 0f

    fun setLevel(pct: Int) {
        val l = pct.coerceIn(0, 100)
        if (l == level && peak <= l) return
        level = l
        peak = if (l > peak) l.toFloat() else (peak - 2.5f).coerceAtLeast(l.toFloat())
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val n = 16
        val gap = 2f * resources.displayMetrics.density
        val sh = (height - gap * (n - 1)) / n
        for (i in 0 until n) {
            val frac = (i + 1) / n.toFloat() * 100f
            val on = level >= frac - 3f
            val isPeak = !on && peak >= frac - 3f && peak < frac + 100f / n
            val base = when {
                frac > 88f -> 0xFFE53935.toInt()
                frac > 70f -> Ui.ACCENT
                else -> 0xFF43A047.toInt()
            }
            seg.color = if (on) base else if (isPeak) base else Color.argb(70, 255, 255, 255)
            val bottom = height - i * (sh + gap)
            c.drawRoundRect(0f, bottom - sh, width.toFloat(), bottom, 2f, 2f, seg)
        }
    }
}

/** Small live luma histogram (64 bins, shadows left, highlights right). Fed from a tiny copy of the preview. */
class HistogramView(ctx: Context) : View(ctx) {
    private val bins = 64
    private val hist = FloatArray(bins)
    private val density = resources.displayMetrics.density
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xB31C1F25.toInt() }
    private val bar = Paint().apply { color = 0xE6F3F0E8.toInt() }
    private val clip = Paint().apply { color = 0xFFE53935.toInt() }
    private val guide = Paint().apply {
        color = 0x33FFFFFF
        strokeWidth = 1f * density
    }
    private val tmp = IntArray(bins)
    private val drawn = FloatArray(bins)

    /** [pixels] ARGB of a small preview copy. */
    fun update(pixels: IntArray, count: Int) {
        java.util.Arrays.fill(tmp, 0)
        for (i in 0 until count) {
            val p = pixels[i]
            val y = (77 * ((p shr 16) and 0xFF) + 150 * ((p shr 8) and 0xFF) + 29 * (p and 0xFF)) shr 8
            tmp[(y * bins) shr 8]++
        }
        // slight smoothing over time so the shape does not flicker
        var peak = 1f
        for (i in 0 until bins) hist[i] = hist[i] * 0.4f + tmp[i] * 0.6f
        // a few huge end bins (pure black / clipped white) would flatten everything else: scale to the 2nd highest
        var first = 0f
        var second = 0f
        for (v in hist) if (v > first) { second = first; first = v } else if (v > second) second = v
        peak = maxOf(1f, second)
        for (i in 0 until bins) hist[i] = minOf(hist[i], peak * 1.25f)
        scale = peak * 1.25f
        val clipped = tmp[bins - 1] > count * 0.02f
        var moved = 0f
        for (i in 0 until bins) moved = maxOf(moved, kotlin.math.abs(hist[i] - drawn[i]))
        if (moved < scale * 0.01f && clipped == clipping) return // less than 1% of the height
        hist.copyInto(drawn)
        clipping = clipped
        invalidate()
    }

    private var scale = 1f
    private var clipping = false

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        c.drawRoundRect(0f, 0f, w, h, 6 * density, 6 * density, bg)
        val pad = 4 * density
        val bw = (w - 2 * pad) / bins
        val ph = h - 2 * pad
        for (i in 0 until bins) {
            val bh = (hist[i] / scale).coerceIn(0f, 1f) * ph
            if (bh <= 0f) continue
            val x = pad + i * bw
            c.drawRect(x, h - pad - bh, x + bw * 0.85f, h - pad, if (clipping && i >= bins - 2) clip else bar)
        }
        c.drawLine(pad + (w - 2 * pad) / 2f, pad, pad + (w - 2 * pad) / 2f, h - pad, guide)
    }
}
