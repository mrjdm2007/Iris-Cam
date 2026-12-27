package com.example.videocam

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.view.View
import android.view.WindowManager

/** A full-screen colour checker at maximum brightness, for calibrating another camera. Tap to close. */
class ColourCheckerActivity : Activity() {
    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes = window.attributes.apply { screenBrightness = 1f }
        setContentView(Chart(this).apply { alpha = 0f; setOnClickListener { finish() }; animate().alpha(1f).setDuration(250).start() })
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        Ui.immersive(this, hasFocus)
    }

    private class Chart(c: Context) : View(c) {
        // the classic 24 reference colours, then pure primaries and secondaries
        private val colours = ("735244 C29682 627A9D 576C43 8580B1 67BDAA D67E2C 505BA6 C15A63 5E3C6C 9DBC40 E0A32E " +
            "383D96 469449 AF363C E7C71F BB5695 0885A1 FF0000 00FF00 0000FF 00FFFF FF00FF FFFF00 " +
            "F6D7C3 E8B89A D29B7A B97C5C 9A6246 7C4A33 5C3524 3D2218 FF8000 80FF00 00FF80 0080FF 8000FF FF0080 800000 008000 " +
            "000080 808000 800080 008080 F4B6C2 B6E3F4 C6EFC0 FFF1A8")
            .split(" ").map { Color.parseColor("#$it") }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var shown = 0f
        init {
            android.animation.ValueAnimator.ofFloat(0f, 1f).apply { duration = 700; addUpdateListener { shown = it.animatedValue as Float; invalidate() } }.start()
        }

        override fun onDraw(canvas: Canvas) {
            canvas.drawColor(Color.WHITE) // the whole surround is the white reference
            val wide = width > height
            val cols = if (wide) 9 else 6
            val rows = (colours.size + cols - 1) / cols
            val m = minOf(width, height) * 0.035f
            val cw = (width - 2 * m) / cols
            val ch = (height - 2 * m) / (rows + 1) // one row of grey steps, in the middle
            val gap = minOf(cw, ch) * 0.16f
            fun patch(x: Float, row: Int, w: Float, colour: Int, order: Float) {
                val p = (shown * 2 - order).coerceIn(0f, 1f) // one after another
                val cx = m + x + w / 2
                val cy = m + row * ch + ch / 2
                val hw = (w - gap) / 2 * p
                val hh = (ch - gap) / 2 * p
                paint.color = colour
                canvas.drawRoundRect(cx - hw, cy - hh, cx + hw, cy + hh, gap / 2, gap / 2, paint)
            }
            val middle = rows / 2
            colours.forEachIndexed { i, c ->
                val row = i / cols
                patch(i % cols * cw, if (row >= middle) row + 1 else row, cw, c, i.toFloat() / colours.size)
            }
            val sw = (width - 2 * m) / 10
            for (i in 0 until 10) {
                val v = 230 - i * 230 / 9
                patch(i * sw, middle, sw, Color.rgb(v, v, v), i / 10f)
            }
        }
    }
}
