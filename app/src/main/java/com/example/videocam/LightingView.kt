package com.example.videocam

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Full-screen live lighting. The light is soft, so it is drawn at 240p into a small
 * bitmap, 24 times a second, and the screen just scales that bitmap up: very little GPU work and battery. The effect
 * repeats every 15 seconds ([LightingEngine.LOOP]).
 */
class LightingView(context: Context) : View(context) {
    private var engine: LightingEngine? = null
    private var bmp: Bitmap? = null
    private var small: Canvas? = null
    private val paint = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD) }
    private val blit = Paint(Paint.FILTER_BITMAP_FLAG)
    private val stops = floatArrayOf(0f, 0.4f, 0.75f, 1f)
    private val cols = IntArray(4)
    private val dst = android.graphics.Rect()
    private var lastNs = 0L

    init {
        keepScreenOn = true
    }

    fun setMode(mode: Int) {
        engine = LightingEngine(mode)
        lastNs = 0L
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        bmp?.recycle()
        // 240p: the light is soft, so a 240-line picture scaled up looks the same and costs almost nothing
        val lh = 240
        val lw = maxOf(48, (w.toLong() * lh / maxOf(1, h)).toInt())
        bmp = Bitmap.createBitmap(lw, lh, Bitmap.Config.ARGB_8888).also { small = Canvas(it) }
        lastNs = 0L
    }

    private fun renderSmall(e: LightingEngine, c: Canvas, w: Float, h: Float) {
        c.drawColor(Color.rgb(e.baseRgb[0].toInt(), e.baseRgb[1].toInt(), e.baseRgb[2].toInt()))
        val sc = Math.sqrt((w * h).toDouble()).toFloat()
        for (i in 0 until e.count) {
            val s = e.spots[i]
            val x = s.x * w
            val y = s.y * h
            if (s.dot) {
                paint.shader = null
                paint.color = Color.argb((s.a * 255).toInt(), s.cr, s.cg, s.cb)
                c.drawCircle(x, y, Math.max(0.8f, s.r * sc), paint)
            } else {
                val r = s.r * sc * 1.25f
                val a = s.a * 0.75f
                cols[0] = Color.argb((a * 255).toInt(), s.cr, s.cg, s.cb)
                cols[1] = Color.argb((a * 0.8f * 255).toInt(), s.cr, s.cg, s.cb)
                cols[2] = Color.argb((a * 0.35f * 255).toInt(), s.cr, s.cg, s.cb)
                cols[3] = Color.argb(0, s.cr, s.cg, s.cb)
                paint.shader = RadialGradient(x, y, r, cols, stops, Shader.TileMode.CLAMP)
                c.drawCircle(x, y, r, paint)
            }
        }
        paint.shader = null
    }

    override fun onDraw(canvas: Canvas) {
        val e = engine ?: return
        val b = bmp ?: return
        val c = small ?: return
        val now = System.nanoTime()
        if (lastNs == 0L || now - lastNs >= 41_000_000L) {
            lastNs = now
            e.update(now / 1e9)
            renderSmall(e, c, b.width.toFloat(), b.height.toFloat())
        }
        dst.set(0, 0, width, height)
        canvas.drawBitmap(b, null, dst, blit)
        postInvalidateDelayed(42)
    }
}

/** Picker for the 15 lighting conditions: each row shows the photo of the light it produces. */
object LightingPicker {
    private val cache = arrayOfNulls<Bitmap>(LightingModes.all.size)

    fun show(activity: Activity, selected: Int, onPick: (Int) -> Unit) {
        val d = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        var dialog: androidx.appcompat.app.AlertDialog? = null
        LightingModes.all.forEachIndexed { i, m ->
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(6), dp(8), dp(6))
                if (i == selected) setBackgroundColor((Ui.ACCENT and 0x00FFFFFF) or 0x33000000)
                else {
                    val tv = android.util.TypedValue()
                    if (activity.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) setBackgroundResource(tv.resourceId)
                }
                isClickable = true
                setOnClickListener {
                    dialog?.dismiss()
                    onPick(i)
                }
            }
            val img = ImageView(activity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                cache[i]?.let { setImageBitmap(it) }
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, dp(10).toFloat())
                }
            }
            row.addView(img, LinearLayout.LayoutParams(dp(120), dp(84)))
            val texts = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, 0, 0) }
            texts.addView(TextView(activity).apply {
                text = "${i + 1}. ${m.name}"
                setTextColor(Color.WHITE)
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
            })
            texts.addView(TextView(activity).apply {
                text = m.desc
                setTextColor(0xFFC6C6C9.toInt())
                textSize = 12f
                setPadding(0, dp(2), 0, 0)
            })
            row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            col.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        // decode the photos off the main thread, 3 at a time visible first
        val views = (0 until col.childCount).map { (col.getChildAt(it) as LinearLayout).getChildAt(0) as ImageView }
        Thread {
            for (i in views.indices) {
                if (cache[i] == null) {
                    cache[i] = try {
                        val o = BitmapFactory.Options().apply { inSampleSize = 2 }
                        activity.assets.open(LightingModes.all[i].asset).use { BitmapFactory.decodeStream(it, null, o) }
                    } catch (_: Exception) {
                        null
                    }
                }
                val bm = cache[i]
                if (bm != null) activity.runOnUiThread { views[i].setImageBitmap(bm) }
            }
        }.start()
        val scroll = ScrollView(activity).apply { addView(col) }
        dialog = MaterialAlertDialogBuilder(activity)
            .setTitle("Lighting conditions")
            .setView(scroll)
            .setNegativeButton("Cancel", null)
            .show().also { Ui.sheet(it) }
    }
}
