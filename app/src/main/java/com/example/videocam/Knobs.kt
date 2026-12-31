package com.example.videocam

import android.animation.ValueAnimator
import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.animation.PathInterpolator

/** A light tick for switches, obeying the app's "Haptic feedback" setting (and the phone's own). */
object Haptics {
    var enabled: () -> Boolean = { true }
    fun tick(v: View) { if (enabled()) v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) }
}

/**
 * The white pill of sliders and switches. It swells smoothly under the finger and springs gently back, redrawn every
 * frame from one value, so a quick tap or a reversal halfway never jumps. Sizes are in dp; the box never changes.
 */
open class KnobDrawable(
    private val boxW: Int, private val boxH: Int,
    private val restW: Int, private val restH: Int,
    private val pressW: Int, private val pressH: Int
) : Drawable() {
    private val d = Resources.getSystem().displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = -1
        setShadowLayer(1.5f * d, 0f, 0.5f * d, 0x55000000)
    }
    private val rect = RectF()
    private var amount = 0f // 0 resting, 1 pressed
    private var pressed = false
    private var checked: Boolean? = null
    private var pressedAt = 0L
    private val anim = ValueAnimator().apply { addUpdateListener { amount = it.animatedValue as Float; invalidateSelf() } }

    override fun isStateful() = true

    override fun onStateChange(state: IntArray): Boolean {
        val down = android.R.attr.state_pressed in state
        val on = android.R.attr.state_checked in state
        paint.color = if (android.R.attr.state_enabled in state) -1 else 0xFF8A8A8E.toInt()
        if (down) pressedAt = SystemClock.uptimeMillis()
        // a flip that follows a touch was made by the user, not by code setting the value
        if (checked != null && checked != on && SystemClock.uptimeMillis() - pressedAt < 700L)
            (callback as? View)?.takeIf { it.isAttachedToWindow }?.let { Haptics.tick(it) }
        checked = on
        if (down != pressed) {
            pressed = down
            anim.cancel()
            anim.setFloatValues(amount, if (down) 1f else 0f)
            anim.duration = if (down) 180L else 380L
            anim.interpolator = if (down) PathInterpolator(0.2f, 0f, 0f, 1f) else PathInterpolator(0.3f, 1.35f, 0.5f, 1f)
            anim.start()
        }
        invalidateSelf()
        return true
    }

    override fun jumpToCurrentState() {
        anim.cancel()
        amount = if (pressed) 1f else 0f
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        val w = (restW + (pressW - restW) * amount) * d
        val h = (restH + (pressH - restH) * amount) * d
        val x = bounds.exactCenterX()
        val y = bounds.exactCenterY()
        rect.set(x - w / 2, y - h / 2, x + w / 2, y + h / 2)
        canvas.drawRoundRect(rect, h / 2, h / 2, paint)
    }

    override fun getIntrinsicWidth() = (boxW * d).toInt()
    override fun getIntrinsicHeight() = (boxH * d).toInt()
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** Referenced by name from res/drawable/seek_thumb.xml and switch_thumb.xml. */
class SeekKnob : KnobDrawable(34, 26, 26, 18, 31, 22)
class SwitchKnob : KnobDrawable(30, 26, 26, 22, 29, 22)
