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
                performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                slide?.cancel()
                slide = ValueAnimator.ofFloat(at, if (on) 1f else 0f).apply {
                    duration = 240
                    interpolator = android.view.animation.DecelerateInterpolator(1.8f)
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
            val knob = w * (0.56f + 0.09f * stretch)
            paint.color = colours.evaluate(at, 0xFF48484A.toInt(), 0xFF3B7DF6.toInt()) as Int
            c.drawRoundRect(0f, 0f, w, h, h / 2, h / 2, paint)
            paint.color = 0xFFFFFFFF.toInt()
            val x = gap + at * (w - knob - gap * 2)
            c.drawRoundRect(x, gap, x + knob, h - gap, h / 2, h / 2, paint)
        }
    }
}
