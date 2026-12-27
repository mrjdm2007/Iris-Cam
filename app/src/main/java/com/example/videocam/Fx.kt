package com.example.videocam

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.SeekBar

/** Shared looks and motion, so chat, calibration and sound screens feel like one app. */
object Fx {
    fun gradient(c: Context, from: Int, to: Int, radiusDp: Float, stroke: Int? = null) =
        GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(from, to)).apply {
            cornerRadius = radiusDp * c.resources.displayMetrics.density
            if (stroke != null) setStroke(Ui.dp(c, 1), stroke)
        }

    /** Children rise and fade in one after another. */
    fun stagger(group: ViewGroup, stepMs: Long = 40) {
        if (Themes.speed == 0f) return
        for (i in 0 until group.childCount) group.getChildAt(i).apply {
            alpha = 0f
            translationY = Ui.dp(context, 20).toFloat()
            animate().alpha(1f).translationY(0f).setStartDelay(minOf(i, 10) * (stepMs * Themes.speed).toLong()).setDuration((300 * Themes.speed).toLong())
                .setInterpolator(DecelerateInterpolator(2f)).start()
        }
    }

    fun pop(v: View) {
        if (Themes.speed == 0f) return
        v.scaleX = 0.7f
        v.scaleY = 0.7f
        v.animate().scaleX(1f).scaleY(1f).setDuration(320).setInterpolator(OvershootInterpolator(2.5f)).start()
    }

    fun tint(s: SeekBar) {
        s.progressTintList = ColorStateList.valueOf(Ui.ACCENT)
        s.thumbTintList = ColorStateList.valueOf(Ui.ACCENT)
        s.progressBackgroundTintList = ColorStateList.valueOf(Ui.STROKE)
    }

    /** An on/off switch whose knob slides. */
    class Toggle(c: Context, private var on: Boolean, private val changed: (Boolean) -> Unit) : View(c) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var at = if (on) 1f else 0f

        init {
            isClickable = true
            setOnClickListener {
                on = !on
                ValueAnimator.ofFloat(at, if (on) 1f else 0f).apply {
                    duration = 220
                    addUpdateListener { at = it.animatedValue as Float; invalidate() }
                }.start()
                postDelayed({ changed(on) }, 230)
            }
        }

        override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(Ui.dp(context, 56), Ui.dp(context, 32))

        override fun onDraw(c: Canvas) {
            val h = height.toFloat()
            paint.color = android.animation.ArgbEvaluator().evaluate(at, Ui.STROKE, Ui.ACCENT) as Int
            c.drawRoundRect(0f, 0f, width.toFloat(), h, h / 2, h / 2, paint)
            paint.color = if (on) Ui.ON_ACCENT else Ui.TEXT
            c.drawCircle(h / 2 + at * (width - h), h / 2, h * (0.30f + 0.08f * at), paint)
        }
    }
}
