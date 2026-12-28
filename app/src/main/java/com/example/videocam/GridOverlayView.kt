package com.example.videocam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Path
import android.view.View
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/** Composition grids, plus letterbox bars that show the frame of a cinematic-ratio resolution drawn over the preview. Not clickable. */
class GridOverlayView(ctx: Context) : View(ctx) {

    companion object {
        val GRID_NAMES = listOf("Off", "Thirds", "Golden ratio", "Golden spiral", "Center cross", "Diagonals", "4\u00D74", "Fibonacci", "Golden triangle", "Harmonic armature", "Dynamic symmetry", "Railman")
                private const val PHI = 1.618034
    }

    var grid = 0
        set(v) {
            if (field != v) {
                field = v
                invalidate()
            }
        }
    var ratio = 0
        set(v) {
            if (field != v) {
                field = v
                invalidate()
            }
        }

    var flip = 0
        set(v) {
            field = v
            invalidate()
        }

    private val density = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xEEFFFFFF.toInt()
        strokeWidth = 0.8f * density
        style = Paint.Style.STROKE
    }
    private val lineShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xAA000000.toInt()
        strokeWidth = 1.8f * density
        style = Paint.Style.STROKE
    }
    private val spiralShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xAA000000.toInt()
        strokeWidth = 2.2f * density
        style = Paint.Style.STROKE
    }
    private val spiral = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Ui.ACCENT
        strokeWidth = 1.1f * density
        style = Paint.Style.STROKE
    }
    // Fibonacci grid uses its own, thinner strokes
    private val fibLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xDDFFFFFF.toInt(); strokeWidth = 0.45f * density; style = Paint.Style.STROKE }
    private val fibLineShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x88000000.toInt(); strokeWidth = 1.0f * density; style = Paint.Style.STROKE }
    private val fibSpiral = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.ACCENT; strokeWidth = 0.6f * density; style = Paint.Style.STROKE }
    private val fibSpiralShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x88000000.toInt(); strokeWidth = 1.3f * density; style = Paint.Style.STROKE }
    private fun fibSeg(c: Canvas, x1: Float, y1: Float, x2: Float, y2: Float) {
        c.drawLine(x1, y1, x2, y2, fibLineShadow)
        c.drawLine(x1, y1, x2, y2, fibLine)
    }
    private val bar = Paint().apply { color = 0xCC000000.toInt() }
    private val edge = Paint().apply {
        color = 0xFFFFFFFF.toInt()
        strokeWidth = 1f * density
    }

    private fun seg(c: Canvas, x1: Float, y1: Float, x2: Float, y2: Float) {
        c.drawLine(x1, y1, x2, y2, lineShadow)
        c.drawLine(x1, y1, x2, y2, line)
    }

    private fun box(c: Canvas, l: Float, t: Float, r: Float, b: Float) {
        c.drawRect(l, t, r, b, lineShadow)
        c.drawRect(l, t, r, b, line)
    }

    private fun vLine(c: Canvas, f: Float, w: Float, h: Float) = seg(c, w * f, 0f, w * f, h)
    private fun hLine(c: Canvas, f: Float, w: Float, h: Float) = seg(c, 0f, h * f, w, h * f)

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w == 0f || h == 0f) return

        when (grid) {
            1 -> {
                vLine(c, 1 / 3f, w, h); vLine(c, 2 / 3f, w, h)
                hLine(c, 1 / 3f, w, h); hLine(c, 2 / 3f, w, h)
            }
            2, 3 -> {
                vLine(c, 0.382f, w, h); vLine(c, 0.618f, w, h)
                hLine(c, 0.382f, w, h); hLine(c, 0.618f, w, h)
                if (grid == 3) drawSpiral(c, w, h)
            }
            4 -> {
                seg(c, w / 2, h * 0.4f, w / 2, h * 0.6f)
                seg(c, w * 0.45f, h / 2, w * 0.55f, h / 2)
            }
            5 -> {
                seg(c, 0f, 0f, w, h)
                seg(c, w, 0f, 0f, h)
            }
            7 -> drawFibonacci(c, w, h)
            8 -> { // one diagonal, with lines from the other two corners meeting it at right angles
                seg(c, 0f, h, w, 0f)
                val d = w * w + h * h
                val a = w * w / d // foot of the perpendicular from the bottom-right corner
                val b = h * h / d // foot of the perpendicular from the top-left corner
                seg(c, w, h, w * a, h * (1 - a))
                seg(c, 0f, 0f, w * b, h * (1 - b))
            }
            9 -> { // harmonic armature: both diagonals, and each corner to the middles of the two far sides
                seg(c, 0f, 0f, w, h); seg(c, w, 0f, 0f, h)
                seg(c, 0f, 0f, w, h / 2); seg(c, 0f, 0f, w / 2, h)
                seg(c, w, 0f, 0f, h / 2); seg(c, w, 0f, w / 2, h)
                seg(c, 0f, h, w, h / 2); seg(c, 0f, h, w / 2, 0f)
                seg(c, w, h, 0f, h / 2); seg(c, w, h, w / 2, 0f)
            }
            10 -> { // dynamic symmetry: both diagonals and the four reciprocals meeting them at right angles
                seg(c, 0f, 0f, w, h); seg(c, w, 0f, 0f, h)
                val t = min(w / h, h / w)
                val dx = h * t
                val dy = w * t
                seg(c, 0f, 0f, dx, dy); seg(c, w, h, w - dx, h - dy)
                seg(c, w, 0f, w - dx, dy); seg(c, 0f, h, dx, h - dy)
            }
            11 -> { // railman: quarters across the frame, with both diagonals
                for (i in 1..3) vLine(c, i / 4f, w, h)
                seg(c, 0f, 0f, w, h); seg(c, w, 0f, 0f, h)
            }
        }

        val ar = Ratios.VALUES.getOrElse(ratio) { 0f }
        if (ar > 0f) {
            val frameAr = w / h
            if (ar > frameAr) {
                val visH = w / ar
                val b = (h - visH) / 2f
                c.drawRect(0f, 0f, w, b, bar)
                c.drawRect(0f, h - b, w, h, bar)
                c.drawLine(0f, b, w, b, edge)
                c.drawLine(0f, h - b, w, h - b, edge)
            } else {
                val visW = h * ar
                val b = (w - visW) / 2f
                c.drawRect(0f, 0f, b, h, bar)
                c.drawRect(w - b, 0f, w, h, bar)
                c.drawLine(b, 0f, b, h, edge)
                c.drawLine(w - b, 0f, w - b, h, edge)
            }
        }
    }

    /**
     * Fibonacci grid: the visible frame is cut again and again at the golden ratio (0.618) and a quarter arc runs
     * through each cut piece, so the spiral fits every aspect ratio (16:9, 2.39:1, 4:3 ...) instead of needing a
     * golden rectangle. Only in horizontal (landscape) mode; vertical mode shows no Fibonacci grid.
     */
    private fun drawFibonacci(c: Canvas, w: Float, h: Float) {
        if (h > w) return
        // visible frame: the full view, or the cinematic-ratio window inside it
        var fl = 0f
        var ft = 0f
        var fr = w
        var fb = h
        val ar = Ratios.VALUES.getOrElse(ratio) { 0f }
        if (ar > 0f) {
            if (ar > w / h) {
                val vh = w / ar
                ft = (h - vh) / 2f; fb = ft + vh
            } else {
                val vw = h * ar
                fl = (w - vw) / 2f; fr = fl + vw
            }
        }
        val k = 0.618034f
        var l = fl
        var t = ft
        var r = fr
        var b = fb
        val path = Path()
        c.save()
        c.scale(if ((flip and 1) != 0) -1f else 1f, if ((flip and 2) != 0) -1f else 1f, (fl + fr) / 2f, (ft + fb) / 2f)
        c.drawRect(l, t, r, b, fibLineShadow)
        c.drawRect(l, t, r, b, fibLine)
        for (i in 0 until 9) {
            when (i % 4) {
                0 -> {
                    val pw = (r - l) * k
                    val ph = b - t
                    fibSeg(c, l + pw, t, l + pw, b)
                    path.arcTo(RectF(l, b - ph, l + 2 * pw, b + ph), 180f, 90f, i == 0)
                    l += pw
                }
                1 -> {
                    val pw = r - l
                    val ph = (b - t) * k
                    fibSeg(c, l, t + ph, r, t + ph)
                    path.arcTo(RectF(l - pw, t, l + pw, t + 2 * ph), 270f, 90f, false)
                    t += ph
                }
                2 -> {
                    val pw = (r - l) * k
                    val ph = b - t
                    fibSeg(c, r - pw, t, r - pw, b)
                    path.arcTo(RectF(r - 2 * pw, t - ph, r, t + ph), 0f, 90f, false)
                    r -= pw
                }
                else -> {
                    val pw = r - l
                    val ph = (b - t) * k
                    fibSeg(c, l, b - ph, r, b - ph)
                    path.arcTo(RectF(r - pw, b - 2 * ph, r + pw, b), 90f, 90f, false)
                    b -= ph
                }
            }
        }
        c.drawPath(path, fibSpiralShadow)
        c.drawPath(path, fibSpiral)
        c.restore()
    }

    /** Logarithmic golden spiral winding clockwise in toward the lower-right phi intersection. */
    private fun drawSpiral(c: Canvas, w: Float, h: Float) {
        val ex = 0.618f * w
        val ey = 0.618f * h
        val r0 = min(ex * 0.95, ey * PHI * 0.98)
        val path = Path()
        var a = PI
        var first = true
        val end = PI + 6 * (PI / 2)
        while (a < end) {
            val r = r0 * PHI.pow(-((a - PI) / (PI / 2)))
            val x = (ex + r * cos(a)).toFloat()
            val y = (ey + r * sin(a)).toFloat()
            if (first) {
                path.moveTo(x, y)
                first = false
            } else {
                path.lineTo(x, y)
            }
            a += 0.04
        }
        c.drawPath(path, spiralShadow)
        c.drawPath(path, spiral)
    }
}
