package com.example.videocam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.animation.ValueAnimator
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.animation.DecelerateInterpolator
import android.view.View
import kotlin.math.ln
import kotlin.math.pow

/**
 * Horizontal slider used for zoom (log scale) and exposure (EV linear / ISO log) with A/B marks.
 * Class name kept as ZoomSlider so the file replaces the old one on GitHub.
 */
class ZoomSlider(ctx: Context) : View(ctx) {

    var onChange: ((Float) -> Unit)? = null
    var onInteraction: (() -> Unit)? = null
    var markA: Float? = null
    var markB: Float? = null
    var minZ = 1f
        private set
    var maxZ = 1f
        private set
    var zoom = 1f
        private set

    private var log = true
    /** Wheel mode (exposure compensation): a ruler that spins under a fixed centre mark. */
    var wheel = false
        private set
    private var lastX = 0f
    private var vt: VelocityTracker? = null
    private var fling: ValueAnimator? = null
    private var ticks: List<Float> = emptyList()
    private var fmt: (Float) -> String = { "$it" }

    private val d = resources.displayMetrics.density
    private val pad = 20f * d

    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xD91C1F25.toInt() }
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x99D6D2C8.toInt()
        strokeWidth = 3f * d
        strokeCap = Paint.Cap.ROUND
    }
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x88FFFFFF.toInt()
        strokeWidth = 1.5f * d
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = -1
        textSize = 9f * d
        textAlign = Paint.Align.CENTER
    }
    private val mark = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Ui.ACCENT
        strokeWidth = 2.5f * d
        textSize = 10f * d
        textAlign = Paint.Align.CENTER
    }
    private val thumb = Paint(Paint.ANTI_ALIAS_FLAG)

    private fun frac(z: Float): Float {
        if (maxZ <= minZ) return 0f
        val f = if (log) ln(z.coerceAtLeast(minZ) / minZ) / ln(maxZ / minZ) else (z - minZ) / (maxZ - minZ)
        return f.coerceIn(0f, 1f)
    }

    private fun xFor(f: Float) = pad + f * (width - 2 * pad)

    fun configure(lo: Float, hi: Float, logScale: Boolean, tickValues: List<Float>, formatter: (Float) -> String) {
        wheel = false
        minZ = lo
        maxZ = hi
        log = logScale
        ticks = tickValues
        fmt = formatter
        isEnabled = hi > lo * (if (logScale) 1.02f else 1f) + (if (logScale) 0f else 0.01f)
        invalidate()
    }

    /** Spinning-wheel ruler from [lo] to [hi] with a tick every 1/3 step; about 5 steps are visible at a time. */
    fun configureWheel(lo: Float, hi: Float) {
        wheel = true
        minZ = lo
        maxZ = hi
        log = false
        isEnabled = true
        invalidate()
    }

    private val wheelBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF202020.toInt() }
    private val wheelTick = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 2f * d
        strokeCap = Paint.Cap.ROUND
    }
    private val wheelIcon = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Ui.ACCENT
        style = Paint.Style.STROKE
        strokeWidth = 2f * d
        strokeCap = Paint.Cap.ROUND
    }
    private val wheelFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.ACCENT }

    private val wheelLabel = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 10f * d
        isFakeBoldText = true
    }

    private fun drawWheel(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        c.drawRoundRect(0f, 0f, w, h, h / 2f, h / 2f, wheelBg)
        val x0 = h * 0.45f
        val x1 = w - h * 0.45f
        val xc = (x0 + x1) / 2f
        val half = (x1 - x0) / 2f
        val perUnit = (x1 - x0) / 5f // five EV across the wheel
        val labelY = h * 0.36f
        val tickMid = h * 0.70f
        val iLo = Math.ceil((minZ * 3f).toDouble()).toInt()
        val iHi = Math.floor((maxZ * 3f).toDouble()).toInt()
        for (i in iLo..iHi) {
            val v = i / 3f
            val x = xc + (v - zoom) * perUnit
            if (x < x0 || x > x1) continue
            val fade = (1f - Math.pow((Math.abs(x - xc) / half).toDouble(), 2.0).toFloat() * 0.7f).coerceIn(0.25f, 1f)
            val major = i % 3 == 0
            val len = if (major) h * 0.30f else h * 0.18f
            wheelTick.color = if (major) Ui.ACCENT else 0xFFE8E4DA.toInt()
            wheelTick.alpha = (255 * fade).toInt()
            c.drawLine(x, tickMid - len / 2f, x, tickMid + len / 2f, wheelTick)
            if (major) {
                // EV number above every whole stop: -5 ... 0 ... +5
                val n = i / 3
                wheelLabel.color = Ui.ACCENT
                wheelLabel.alpha = (255 * fade).toInt()
                c.drawText(if (n == 0) "0" else "%+d".format(n), x, labelY + wheelLabel.textSize * 0.35f, wheelLabel)
            }
        }
        // fixed centre mark
        wheelTick.color = 0xFFF2C14E.toInt()
        wheelTick.alpha = 255
        wheelTick.strokeWidth = 4f * d
        c.drawLine(xc, tickMid - h * 0.24f, xc, tickMid + h * 0.24f, wheelTick)
        wheelTick.strokeWidth = 2f * d
    }

    private fun wheelPerUnit(): Float = (width - 0.9f * height) / 5f

    private fun wheelSet(v: Float, snap: Boolean) {
        val nv = v.coerceIn(minZ, maxZ).let { if (snap) Math.round(it * 3f) / 3f else it }
        if (nv == zoom) return
        val before = Math.round(zoom * 3f)
        zoom = nv
        invalidate()
        // the camera is only told when the value really changes, not on every touch move
        if (snap || Math.round(nv * 3f) != before) onChange?.invoke(Math.round(nv * 3f) / 3f)
    }

    private fun wheelTouch(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                fling?.cancel()
                onInteraction?.invoke()
                parent?.requestDisallowInterceptTouchEvent(true)
                requestUnbufferedDispatch(e) // touch moves arrive as they happen
                lastX = e.x
                vt?.recycle()
                vt = VelocityTracker.obtain().also { it.addMovement(e) }
            }
            MotionEvent.ACTION_MOVE -> {
                vt?.addMovement(e)
                val dx = e.x - lastX
                lastX = e.x
                wheelSet(zoom - dx / wheelPerUnit(), false)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                vt?.addMovement(e)
                vt?.computeCurrentVelocity(1000)
                val vx = vt?.xVelocity ?: 0f
                vt?.recycle()
                vt = null
                val travel = -vx * 0.2f / wheelPerUnit() // value units the wheel coasts
                val start = zoom
                val target = (start + travel).coerceIn(minZ, maxZ)
                fling?.cancel()
                fling = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = if (Math.abs(travel) > 0.3f) 600L else 140L
                    interpolator = DecelerateInterpolator(1.5f) // starts at the finger's own speed
                    addUpdateListener { wheelSet(start + (target - start) * (it.animatedValue as Float), it.animatedFraction >= 1f) }
                    start()
                }
            }
        }
        return true
    }

    fun setZoomSilently(z: Float) {
        zoom = z
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        if (wheel) { drawWheel(c); return }
        val w = width.toFloat()
        val h = height.toFloat()
        val cy = h * 0.66f
        c.drawRoundRect(0f, 0f, w, h, 14 * d, 14 * d, bg)
        c.drawLine(pad, cy, w - pad, cy, track)
            c.drawLine(pad, cy, xFor(frac(zoom)), cy, Paint(track).apply { color = 0xFF3B7DF6.toInt() })
        var labelEnd = 0f // right edge of the last number drawn
        for (z in ticks) {
            if (z < minZ - 0.01f || z > maxZ + 0.01f) continue
            val x = xFor(frac(z))
            c.drawLine(x, cy - 5 * d, x, cy + 5 * d, tick)
            val label = fmt(z)
            val half = text.measureText(label) / 2f
            val at = x.coerceIn(half + 2 * d, maxOf(half + 2 * d, w - half - 2 * d))
            if (at - half >= labelEnd + 6 * d) { // crowded numbers are skipped, their tick stays
                c.drawText(label, at, cy - 15 * d, text) // above the thumb, never under it
                labelEnd = at + half
            }
        }
        markA?.let {
            val x = xFor(frac(it))
            c.drawLine(x, cy - 11 * d, x, cy + 11 * d, mark)
            c.drawText("A", x, h - 2 * d, mark)
        }
        markB?.let {
            val x = xFor(frac(it))
            c.drawLine(x, cy - 11 * d, x, cy + 11 * d, mark)
            c.drawText("B", x, h - 2 * d, mark)
        }
        thumb.color = if (isEnabled) Ui.ACCENT else 0xFF777777.toInt()
        thumb.color = 0xFFFFFFFF.toInt()
        c.drawRoundRect(xFor(frac(zoom)) - 13 * d, cy - 10 * d, xFor(frac(zoom)) + 13 * d, cy + 10 * d, 10 * d, 10 * d, thumb)
        if (isEnabled) {
            thumb.color = 0xFFFFF1CC.toInt()
            c.drawCircle(xFor(frac(zoom)), cy, 4 * d, thumb)
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (wheel) return wheelTouch(e)
        if (!isEnabled) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                if (e.actionMasked == MotionEvent.ACTION_DOWN) onInteraction?.invoke()
                parent?.requestDisallowInterceptTouchEvent(true)
                val f = ((e.x - pad) / (width - 2 * pad)).coerceIn(0f, 1f)
                zoom = if (log) minZ * (maxZ / minZ).pow(f) else minZ + f * (maxZ - minZ)
                invalidate()
                onChange?.invoke(zoom)
            }
        }
        return true
    }
}
