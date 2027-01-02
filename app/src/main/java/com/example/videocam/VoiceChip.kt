package com.example.videocam

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.abs
import kotlin.math.sin

/**
 * The voice command indicator: a small pill with three bars. The bars move only while a voice is heard (no work
 * otherwise), and the pill springs open to name a command it understood.
 */
class VoiceChip(context: Context) : View(context) {
    private val d = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 14 * d; isFakeBoldText = true }
    private var label = ""
    private var phase = 0f
    private var voice = false
    private val wave = ValueAnimator.ofFloat(0f, 6.2832f).apply {
        duration = 700
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { phase = it.animatedValue as Float; invalidate() }
    }
    private val close = Runnable { label = ""; requestLayout(); pop(0.9f) }

    fun listening(on: Boolean) {
        if (on == voice) return
        voice = on
        if (on && Themes.speed > 0f) wave.start() else wave.cancel()
        animate().alpha(if (on || label.isNotEmpty()) 1f else 0.55f).setDuration(200).start()
        invalidate()
    }

    fun heard(command: String) {
        label = command
        alpha = 1f
        requestLayout()
        pop(0.6f)
        removeCallbacks(close)
        postDelayed(close, 1800L)
    }

    private fun pop(from: Float) {
        if (Themes.speed <= 0f) return
        scaleX = from; scaleY = from
        animate().scaleX(1f).scaleY(1f).alpha(if (voice || label.isNotEmpty()) 1f else 0.55f).setDuration(420).setInterpolator(Spring.BOUNCY).start()
    }

    override fun onMeasure(w: Int, h: Int) {
        val text = if (label.isEmpty()) 0f else paint.measureText(label) + 10 * d
        setMeasuredDimension((44 * d + text).toInt(), (32 * d).toInt())
    }

    override fun onDraw(c: Canvas) {
        paint.color = 0xB3000000.toInt()
        c.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), height / 2f, height / 2f, paint)
        paint.color = if (label.isEmpty()) 0xFFFFFFFF.toInt() else Ui.ACCENT
        for (i in 0..2) {
            val tall = d * if (voice) 5 + 11 * abs(sin(phase + i * 1.1f)) else 5f
            val x = (14 + i * 7) * d
            c.drawRoundRect(x, (height - tall) / 2, x + 4 * d, (height + tall) / 2, 2 * d, 2 * d, paint)
        }
        if (label.isNotEmpty()) c.drawText(label, 40 * d, height / 2f - (paint.ascent() + paint.descent()) / 2, paint)
    }

    override fun onDetachedFromWindow() {
        wave.cancel()
        super.onDetachedFromWindow()
    }
}
