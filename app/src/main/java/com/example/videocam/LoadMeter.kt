package com.example.videocam

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View

/** Four small gauges: name, value and a level bar that glides to each new reading. */
class LoadMeter(context: Context) : View(context) {
    class Item(val name: String, val value: String, val unit: String, val level: Float, val colour: Int)

    private val d = resources.displayMetrics.density
    private var items = emptyList<Item>()
    private var from = FloatArray(4)
    private var shown = FloatArray(4)
    private val anim = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 450L
        addUpdateListener { a ->
            val t = a.animatedValue as Float
            items.forEachIndexed { i, m -> shown[i] = from[i] + (m.level - from[i]) * t }
            invalidate()
        }
    }
    private val back = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC121214.toInt() }
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = d * 0.75f; color = 0x1FFFFFFF }
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 2.5f * d; strokeCap = Paint.Cap.ROUND }
    private val name = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF8E8E93.toInt(); textSize = 7.5f * d; letterSpacing = 0.06f }
    private val number = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = -1; textSize = 12.5f * d; fontFeatureSettings = "tnum"
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val unit = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFAEAEB2.toInt(); textSize = 8f * d }

    fun set(next: List<Item>) {
        anim.cancel()
        from = shown.copyOf()
        items = next
        contentDescription = next.joinToString { "${it.name} ${it.value} ${it.unit}" }
        anim.start()
    }

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension((4 * 46 * d + 10 * d).toInt(), (36 * d).toInt())

    override fun onDraw(c: Canvas) {
        val r = 11 * d
        c.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, back)
        c.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, rim)
        items.forEachIndexed { i, m ->
            val x = 10 * d + i * 46 * d
            val long = 36 * d
            c.drawText(m.name, x, 11 * d, name)
            c.drawText(m.value, x, 24 * d, number)
            c.drawText(m.unit, x + number.measureText(m.value) + d, 24 * d, unit)
            bar.color = 0x26FFFFFF
            c.drawLine(x, 30 * d, x + long, 30 * d, bar)
            bar.color = m.colour
            c.drawLine(x, 30 * d, x + long * shown[i].coerceIn(0.02f, 1f), 30 * d, bar)
        }
    }
}
