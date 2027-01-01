package com.example.videocam

import android.animation.ValueAnimator
import android.content.Context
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
            animate().alpha(1f).translationY(0f).setStartDelay(minOf(i, 10) * (stepMs * Themes.speed).toLong()).setDuration((300 * Themes.speed).toLong()).withLayer()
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
        s.splitTrack = false // the look itself comes from the app theme (seekBarStyle)
    }

    /** An on/off switch whose knob slides. */
    class Toggle(c: Context, private var on: Boolean, private val changed: (Boolean) -> Unit) : View(c) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val colours = android.animation.ArgbEvaluator()
        private var at = if (on) 1f else 0f
        private var slide: ValueAnimator? = null
        private var stretch = 0f // 0..1: how far the knob is widened under the finger
        private var squeeze: ValueAnimator? = null
        private var wasPressed = false
        private var reported = on
        private val report = Runnable { if (on != reported) { reported = on; changed(on) } }

        init {
            isClickable = true
            isFocusable = true
            describe()
            setOnClickListener {
                on = !on
                describe()
                Haptics.tick(this@Toggle)
                slide?.cancel()
                slide = ValueAnimator.ofFloat(at, if (on) 1f else 0f).apply {
                    duration = 380
                    interpolator = android.view.animation.PathInterpolator(0.34f, 1.4f, 0.44f, 1f) // lands with a small spring
                    addUpdateListener { at = it.animatedValue as Float; invalidate() }
                    start()
                }
                removeCallbacks(report)
                postDelayed(report, 250)
            }
        }

        override fun drawableStateChanged() {
            super.drawableStateChanged()
            // the parent class can call this before our fields exist
            @Suppress("SENSELESS_COMPARISON")
            if (colours == null || isPressed == wasPressed) return
            wasPressed = isPressed
            squeeze?.cancel()
            squeeze = ValueAnimator.ofFloat(stretch, if (isPressed) 1f else 0f).apply {
                duration = 140
                addUpdateListener { stretch = it.animatedValue as Float; invalidate() }
                start()
            }
        }

        private fun describe() {
            if (android.os.Build.VERSION.SDK_INT >= 30) stateDescription = if (on) "On" else "Off"
            else contentDescription = if (on) "On" else "Off" // Android 10 has no state description
        }

        override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(Ui.dp(context, 56), Ui.dp(context, 28))

        override fun onDraw(c: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val gap = h * 0.09f
            val t = at.coerceIn(0f, 1f)
            val travel = 4f * t * (1f - t) // 0 at the ends, 1 half way: the knob stretches while it moves
            val over = maxOf(at - 1f, -at, 0f) // spring overshoot squashes the knob against the end
            val knob = w * (0.52f + 0.09f * stretch + 0.16f * travel - over * 0.6f)
            paint.color = colours.evaluate(t, 0xFF48484A.toInt(), Ui.FILL) as Int
            c.drawRoundRect(0f, 0f, w, h, h / 2, h / 2, paint)
            paint.color = 0xFFFFFFFF.toInt()
            val x = gap + t * (w - knob - gap * 2)
            c.drawRoundRect(x, gap, x + knob, h - gap, h / 2, h / 2, paint)
            // a tick draws itself inside the knob as the switch turns on
            if (t > 0.02f) {
                paint.color = Ui.FILL
                paint.alpha = (255 * t).toInt()
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = h * 0.09f
                paint.strokeCap = Paint.Cap.ROUND
                val cx = x + knob / 2f
                val s = h * 0.16f * t
                c.drawLine(cx - s, h / 2f, cx - s * 0.3f, h / 2f + s * 0.7f, paint)
                c.drawLine(cx - s * 0.3f, h / 2f + s * 0.7f, cx + s, h / 2f - s * 0.6f, paint)
                paint.style = Paint.Style.FILL
                paint.alpha = 255
            }
        }
    }
}
