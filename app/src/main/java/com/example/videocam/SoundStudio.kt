package com.example.videocam

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.roundToInt

/** A full-screen page over the camera (the camera keeps running; Back closes it). */
object FullPage {
    fun dp(c: Context, v: Int) = (v * c.resources.displayMetrics.density).roundToInt()

    fun text(c: Context, s: String, size: Float, colour: Int = 0xFFF3F0E8.toInt()) = TextView(c).apply {
        text = s
        textSize = size
        setTextColor(colour)
    }

    fun row(c: Context, label: String, onClick: () -> Unit) = text(c, label.removePrefix("✓ "), 15f, if (label.startsWith("✓ ")) Ui.ACCENT else Ui.TEXT).apply {
        setPadding(dp(c, 16), dp(c, 14), dp(c, 16), dp(c, 14))
        background = android.graphics.drawable.GradientDrawable().apply { setColor(Ui.CARD); cornerRadius = dp(c, 12).toFloat() }
        isClickable = true
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(c, 8) }
    }

    /** [fill] adds the page's content. It runs again each time a popup opened from the page closes, so labels stay current. */
    fun show(a: Activity, title: String, fill: (LinearLayout, Dialog) -> Unit): Dialog {
        val dlg = Dialog(a, android.R.style.Theme_Material_NoActionBar_Fullscreen)
        val col = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(a, 24), dp(a, 12), dp(a, 24), dp(a, 32)) }
        val scroll = ScrollView(a).apply { setBackgroundColor(0xFF121016.toInt()); fitsSystemWindows = true; addView(col) }
        fun render() {
            val y = scroll.scrollY
            col.removeAllViews()
            col.addView(text(a, title, 22f).apply { setPadding(0, 0, 0, dp(a, 8)) })
            fill(col, dlg)
            scroll.post { scroll.scrollTo(0, y) }
        }
        val page = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(0xFF121016.toInt()); fitsSystemWindows = true }
        scroll.fitsSystemWindows = false
        page.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        page.addView(Ui.backButton(a, dlg))
        dlg.setContentView(page)
        val listener = ViewTreeObserver.OnWindowFocusChangeListener { focused -> if (focused) render() }
        dlg.window?.setWindowAnimations(R.style.SheetPage)
        dlg.show()
        Ui.track(dlg)
        render()
        dlg.window?.decorView?.viewTreeObserver?.addOnWindowFocusChangeListener(listener)
        return dlg
    }
}

/** Saved Sound Studio settings, shared with the recording thread. */
object SoundStudio {
    @Volatile
    var settings = AudioSettings()
        private set

    private fun prefs(c: Context) = c.getSharedPreferences("iris_audio", Context.MODE_PRIVATE)

    fun load(c: Context) {
        val p = prefs(c)
        val saved = p.getString("bands", null)?.split(',')?.mapNotNull { it.toFloatOrNull() }
        settings = AudioSettings(
            p.getBoolean("on", false),
            if (saved?.size == AudioDsp.FREQS.size) saved.toFloatArray() else FloatArray(AudioDsp.FREQS.size),
            p.getFloat("gain", 0f), p.getFloat("ceiling", -1f), p.getInt("lowcut", 0), p.getFloat("gate", -90f)
        )
    }

    fun save(c: Context, s: AudioSettings) {
        settings = s
        prefs(c).edit().putBoolean("on", s.enabled).putString("bands", s.bands.joinToString(","))
            .putFloat("gain", s.gainDb).putFloat("ceiling", s.ceilingDb).putInt("lowcut", s.lowCutHz).putFloat("gate", s.gateDb).apply()
    }

    private fun slider(c: Context, col: LinearLayout, min: Int, max: Int, value: Int, label: (Int) -> String, set: (Int) -> Unit) {
        val t = FullPage.text(c, label(value), 13f).apply { setPadding(0, FullPage.dp(c, 16), 0, FullPage.dp(c, 4)) }
        col.addView(t)
        col.addView(SeekBar(c).apply {
            this.max = max - min
            progress = (value - min).coerceIn(0, max - min)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, v: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    t.text = label(v + min)
                    set(v + min)
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        })
    }

    /** [inputRows] = the input device / source rows, which belong to the camera screen. */
    fun show(a: Activity, inputRows: () -> List<Pair<String, () -> Unit>>) {
        FullPage.show(a, "Sound studio") { col, dlg ->
            val s = settings
            inputRows().forEach { (label, action) -> col.addView(FullPage.row(a, label, action)) }
            fun redraw() {
                val parent = col.parent as? View
                val y = parent?.scrollY ?: 0
                dlg.dismiss()
                show(a, inputRows)
            }
            col.addView(FullPage.row(a, "Processing: ${if (s.enabled) "On" else "Off (audio recorded untouched)"}") {
                save(a, settings.copy(enabled = !settings.enabled)); redraw()
            })
            col.addView(FullPage.text(a, "Quick presets", 13f, Color.GRAY).apply { setPadding(0, FullPage.dp(a, 16), 0, 0) })
            AudioDsp.PRESETS.forEach { (name, bands) ->
                val on = s.enabled && bands.contentEquals(s.bands)
                col.addView(FullPage.row(a, (if (on) "✓ " else "") + name) {
                    save(a, settings.copy(enabled = true, bands = bands.copyOf())); redraw()
                })
            }
            col.addView(FullPage.text(a, "16-band equaliser (±12 dB), drag the bars", 13f, Color.GRAY).apply { setPadding(0, FullPage.dp(a, 16), 0, 0) })
            col.addView(EqView(a, s.bands.copyOf()) { save(a, settings.copy(enabled = true, bands = it.copyOf())) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, FullPage.dp(a, 190)))
            slider(a, col, -12, 24, s.gainDb.roundToInt(), { "Digital input gain: $it dB" }) { save(a, settings.copy(enabled = true, gainDb = it.toFloat())) }
            slider(a, col, -12, 0, s.ceilingDb.roundToInt(), { "Hard peak ceiling: $it dBFS" }) { save(a, settings.copy(enabled = true, ceilingDb = it.toFloat())) }
            slider(a, col, 0, 20, s.lowCutHz / 10, { if (it == 0) "Low cut: Off" else "Low cut: ${it * 10} Hz" }) { save(a, settings.copy(enabled = true, lowCutHz = it * 10)) }
            slider(a, col, -90, -30, s.gateDb.roundToInt(), { if (it <= -90) "Noise gate: Off" else "Noise gate: below $it dBFS" }) { save(a, settings.copy(enabled = true, gateDb = it.toFloat())) }
        }
    }

    private class EqView(c: Context, private val bands: FloatArray, private val changed: (FloatArray) -> Unit) : View(c) {
        private val d = c.resources.displayMetrics.density
        private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF49454F.toInt(); strokeWidth = 3 * d }
        private val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFB300.toInt(); strokeWidth = 5 * d }
        private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.LTGRAY; textSize = 8 * d; textAlign = Paint.Align.CENTER }
        private val top = 16 * d
        private fun bottom() = height - 18 * d

        override fun onDraw(c: Canvas) {
            val w = width / bands.size.toFloat()
            val mid = (top + bottom()) / 2
            for (i in bands.indices) {
                val x = w * i + w / 2
                val y = mid - bands[i] / 12f * (bottom() - top) / 2
                c.drawLine(x, top, x, bottom(), track)
                c.drawLine(x, mid, x, y, bar)
                c.drawCircle(x, y, 5 * d, bar)
                val f = AudioDsp.FREQS[i]
                c.drawText(if (f >= 1000) "${(f / 1000f).toString().removeSuffix(".0")}k" else "$f", x, height - 5 * d, label)
                c.drawText("${bands[i].roundToInt()}", x, 10 * d, label)
            }
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            parent.requestDisallowInterceptTouchEvent(true)
            val i = (e.x / (width / bands.size.toFloat())).toInt().coerceIn(0, bands.size - 1)
            bands[i] = (((top + bottom()) / 2 - e.y) / ((bottom() - top) / 2) * 12f).coerceIn(-12f, 12f).roundToInt().toFloat()
            invalidate()
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) changed(bands)
            return true
        }
    }
}
