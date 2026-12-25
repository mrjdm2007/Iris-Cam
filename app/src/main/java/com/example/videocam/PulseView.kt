package com.example.videocam

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import android.view.animation.LinearInterpolator

/** Radar rings while searching; a spinning arc while connecting. */
class PulseView(context: Context) : View(context) {
    var connecting = false
    private var t = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.ACCENT; strokeCap = Paint.Cap.ROUND }
    private val anim = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1600
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { t = it.animatedValue as Float; invalidate() }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); anim.start() }
    override fun onDetachedFromWindow() { anim.cancel(); super.onDetachedFromWindow() }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val max = minOf(cx, cy) * 0.92f
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = max / 30f
        if (connecting) {
            paint.alpha = 255
            val r = max * 0.5f
            c.drawArc(cx - r, cy - r, cx + r, cy + r, t * 720f, 100f, false, paint)
        } else for (i in 0..2) {
            val p = (t + i / 3f) % 1f
            paint.alpha = (220 * (1f - p)).toInt()
            c.drawCircle(cx, cy, max * (0.15f + 0.85f * p), paint)
        }
        paint.style = Paint.Style.FILL
        paint.alpha = 255
        c.drawCircle(cx, cy, max * 0.12f, paint)
    }
}
