package com.example.videocam

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.Typeface
import android.view.View

/** Up to four live tiles: name, value and a scrolling history graph whose newest point glides to each new reading. */
class LoadMeter(context: Context) : View(context) {
    class Item(val name: String, val value: String, val unit: String, val level: Float, val colour: Int)

    private val d = resources.displayMetrics.density
    private var items = emptyList<Item>()
    private val points = 24
    private val history = Array(4) { FloatArray(points + 1) }
    private var slide = 1f
    private val anim = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 600L
        addUpdateListener { slide = it.animatedValue as Float; invalidate() }
    }
    private val back = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xD9121214.toInt() }
    private val tile = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x14FFFFFF }
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = d * 0.75f; color = 0x24FFFFFF }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.4f * d; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val area = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val name = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFA1A1A6.toInt(); textSize = 7.5f * d; letterSpacing = 0.1f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val number = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = -1; textSize = 13f * d; fontFeatureSettings = "tnum"
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val unit = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFAEAEB2.toInt(); textSize = 7.5f * d }
    private val path = Path()
    private val fill = Path()
    private val shaders = HashMap<Int, Shader>()

    private val SHRINK = 0.8f
    private var tiles = 15 // bit per tile: CPU, GPU, RAM, TEMP
    private var graphs = true

    /** Which tiles are drawn, and whether they carry their history graph. */
    fun show(tiles: Int, graphs: Boolean) {
        this.tiles = tiles
        this.graphs = graphs
        requestLayout()
        invalidate()
    }

    fun set(next: List<Item>) {
        anim.cancel()
        val first = items.isEmpty()
        items = next
        next.forEachIndexed { i, m ->
            if (i >= history.size) return@forEachIndexed
            val h = history[i]
            val v = m.level.coerceIn(0f, 1f)
            if (first) h.fill(v) else { System.arraycopy(h, 1, h, 0, points); h[points] = v }
        }
        contentDescription = next.joinToString { "${it.name} ${it.value} ${it.unit}" }
        if (graphs) anim.start() else invalidate() // nothing slides without graphs
    }

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(((Integer.bitCount(tiles) * 47 * d + 6 * d) * SHRINK).toInt(), ((if (graphs) 46 else 33) * d * SHRINK).toInt())

    override fun onDraw(c: Canvas) {
        val r = 13 * d
        c.scale(SHRINK, SHRINK)
        val height = this.height / SHRINK // draw in full-size units
        val width = this.width / SHRINK
        c.drawRoundRect(0f, 0f, width, height, r, r, back)
        c.drawRoundRect(0f, 0f, width, height, r, r, rim)
        var slot = 0
        items.forEachIndexed { i, m ->
            if (i >= history.size || tiles and (1 shl i) == 0) return@forEachIndexed
            val x = 4 * d + slot++ * 47 * d
            val right = x + 44 * d
            c.drawRoundRect(x, 3 * d, right, height - 3 * d, 9 * d, 9 * d, tile)
            c.drawText(m.name, x + 4 * d, 12 * d, name)
            c.drawText(m.value, x + 4 * d, 25 * d, number)
            c.drawText(m.unit, x + 4 * d + number.measureText(m.value) + d, 25 * d, unit)

            if (!graphs) return@forEachIndexed

            // history: oldest on the left; the whole line scrolls one step per reading
            val left = x + 3 * d
            val end = right - 4 * d
            val top = 29 * d
            val bottom = height - 6 * d
            val step = (end - left) / (points - 1)
            val h = history[i]
            path.rewind()
            var lastY = bottom
            for (k in 0 until points) {
                val v = if (k == points - 1) h[points - 1] + (h[points] - h[points - 1]) * slide
                        else h[k] + (h[k + 1] - h[k]) * slide
                val y = bottom - (bottom - top) * v
                val px = left + k * step
                if (k == 0) path.moveTo(px, y) else path.lineTo(px, y)
                lastY = y
            }
            fill.set(path)
            fill.lineTo(end, bottom)
            fill.lineTo(left, bottom)
            fill.close()
            area.shader = shaders.getOrPut(m.colour) {
                LinearGradient(0f, top, 0f, bottom, m.colour and 0x00FFFFFF or 0x66000000, m.colour and 0x00FFFFFF, Shader.TileMode.CLAMP)
            }
            c.drawPath(fill, area)
            line.color = m.colour
            c.drawPath(path, line)
            dot.color = m.colour
            c.drawCircle(end, lastY, 1.8f * d, dot)
        }
    }
}
