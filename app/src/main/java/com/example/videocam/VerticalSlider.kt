package com.example.videocam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View

/** Vertical slider. fraction 0 = top (far / infinity), 1 = bottom (nearest focus). */
class VerticalSlider(ctx: Context) : View(ctx) {

    var onChange: ((Float) -> Unit)? = null
    var fraction = 0f
        private set
    var markA: Float? = null
    var markB: Float? = null

    private val density = resources.displayMetrics.density
    private val pad = 40f * density

    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xD91C1F25.toInt() }
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x99D6D2C8.toInt()
        strokeWidth = 4f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x88FFFFFF.toInt()
        strokeWidth = 1.5f * density
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color_WHITE
        textSize = 12f * density
        textAlign = Paint.Align.CENTER
    }
    private val markPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Ui.ACCENT
        strokeWidth = 2.5f * density
        textSize = 13f * density
        textAlign = Paint.Align.RIGHT
    }
    /** Closest focus of the lens in diopters (set by the activity); ticks and the thumb text are real distances. */
    var nearDiopters = 0f
        set(v) { if (v != field) { field = v; invalidate() } }
    private val thumb = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tickText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xAAFFFFFF.toInt()
        textSize = 8.5f * density
        textAlign = Paint.Align.LEFT
    }
    private val thumbText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF3A2A00.toInt()
        textSize = 10f * density
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    /** Distance in the slider's own scale (metres), "∞" at the far end. */
    private fun distanceText(f: Float): String {
        if (f <= 0.02f) return "\u221E"
        if (nearDiopters <= 0f) return "%.0f".format(f * 100f)
        val m = 1f / (f * nearDiopters)
        return if (m < 1f) "%.0fcm".format(m * 100f) else if (m < 10f) "%.1fm".format(m) else "%.0fm".format(m)
    }

    private fun yFor(f: Float) = pad + f * (height - 2 * pad)

    fun setFraction(f: Float) {
        val next = f.coerceIn(0f, 1f)
        if (next == fraction && nearDiopters == drawnNear) return // autofocus reports 4 times a second, mostly unchanged
        fraction = next
        drawnNear = nearDiopters
        invalidate()
    }

    private var drawnNear = -1f

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f - 3 * density // a little left of centre so the tick labels fit
        val thumbY = yFor(fraction)
        var lastLabelY = -100f * density
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), 28 * density, 28 * density, bg)
        canvas.drawLine(cx, pad, cx, height - pad, track)
        // Distance based: far end = infinity, near end = 1.5 m. Position f is 1.5 / distance (diopters), so ticks sit at real distances.
        for (i in 0..10) {
            val y = yFor(i / 10f)
            canvas.drawLine(cx - 4 * density, y, cx + 4 * density, y, tick)
        }
        if (nearDiopters > 0f) for ((label, metres) in TICKS) {
            val f = 1f / (metres * nearDiopters)
            if (f > 1f || f < 0.03f) continue
            val y = yFor(f)
            canvas.drawLine(cx - 11 * density, y, cx + 11 * density, y, tick)
            // no label under the thumb or on top of the previous one
            if (kotlin.math.abs(y - thumbY) > 21 * density && kotlin.math.abs(y - lastLabelY) > 11 * density) {
                canvas.drawText(label, cx + 13 * density, y + 3 * density, tickText)
                lastLabelY = y
            }
        }
        canvas.drawText("\u221E", cx, pad - 14 * density, text)
        canvas.drawText("NEAR", cx, height - pad + 26 * density, text)

        markA?.let {
            val y = yFor(it)
            canvas.drawLine(cx - 20 * density, y, cx + 20 * density, y, markPaint)
            canvas.drawText("A", cx - 17 * density, y - 4 * density, markPaint)
        }
        markB?.let {
            val y = yFor(it)
            canvas.drawLine(cx - 20 * density, y, cx + 20 * density, y, markPaint)
            canvas.drawText("B", cx - 17 * density, y - 4 * density, markPaint)
        }

        thumb.color = if (isEnabled) Ui.ACCENT else 0xFF777777.toInt()
        canvas.drawCircle(cx, yFor(fraction), 18 * density, thumb)
        if (isEnabled) canvas.drawText(distanceText(fraction), cx, yFor(fraction) + 3.5f * density, thumbText)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                fraction = ((e.y - pad) / (height - 2 * pad)).coerceIn(0f, 1f)
                invalidate()
                onChange?.invoke(fraction)
            }
        }
        return true
    }

    private companion object {
        const val Color_WHITE = -1 // 0xFFFFFFFF
        /** Labelled ticks: distance label and slider position (1.5 m / distance). */
        val TICKS = listOf(".1m" to 0.1f, ".2m" to 0.2f, ".5m" to 0.5f, "1m" to 1f, "2m" to 2f, "5m" to 5f)
    }
}
