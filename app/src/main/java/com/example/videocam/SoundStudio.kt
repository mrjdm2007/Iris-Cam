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
        val scroll = ScrollView(a).apply { setBackgroundColor(Ui.BAR); fitsSystemWindows = true; addView(col) }
        fun render() {
            val y = scroll.scrollY
            col.removeAllViews()
            col.addView(text(a, title, 22f).apply { setPadding(0, 0, 0, dp(a, 8)) })
            fill(col, dlg)
            scroll.post { scroll.scrollTo(0, y) }
        }
        val page = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.BAR); fitsSystemWindows = true }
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

    @Volatile
    var stereo = false
        private set

    fun setStereo(c: Context, on: Boolean) {
        stereo = on
        prefs(c).edit().putBoolean("stereo", on).apply()
    }

    fun load(c: Context) {
        val p = prefs(c)
        stereo = p.getBoolean("stereo", false)
        val saved = p.getString("bands", null)?.split(',')?.mapNotNull { it.toFloatOrNull() }
        settings = AudioSettings(
            p.getBoolean("on", false),
            if (saved?.size == AudioDsp.FREQS.size) saved.toFloatArray() else FloatArray(AudioDsp.FREQS.size),
            p.getFloat("gain", 0f), p.getFloat("ceiling", -1f), p.getInt("lowcut", 0), p.getFloat("gate", -90f),
            p.getInt("hum", 0), p.getInt("comp", 0)
        )
    }

    fun save(c: Context, s: AudioSettings) {
        settings = s
        prefs(c).edit().putBoolean("on", s.enabled).putString("bands", s.bands.joinToString(","))
            .putFloat("gain", s.gainDb).putFloat("ceiling", s.ceilingDb).putInt("lowcut", s.lowCutHz).putFloat("gate", s.gateDb).putInt("hum", s.humHz).putInt("comp", s.compressor).apply()
    }

    private fun slider(c: Context, col: LinearLayout, min: Int, max: Int, value: Int, label: (Int) -> String, released: () -> Unit = {}, set: (Int) -> Unit) {
        val t = FullPage.text(c, label(value), 13f).apply { setPadding(0, FullPage.dp(c, 16), 0, FullPage.dp(c, 4)) }
        col.addView(t)
        col.addView(SeekBar(c).apply {
            Fx.tint(this)
            this.max = max - min
            progress = (value - min).coerceIn(0, max - min)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, v: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    t.text = label(v + min)
                    set(v + min)
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) { released() }
            })
        })
    }

    /** [inputRows] = the input device / source rows, which belong to the camera screen. */
    fun show(a: Activity, inputRows: () -> List<Pair<String, () -> Unit>>) {
        var entered = false // the entrance plays once, not after every popup
        FullPage.show(a, "Sound studio") { col, dlg ->
            val s = settings
            val rows = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
            col.addView(rows)
            var previous = s.bands.copyOf()
            fun draw(animateAll: Boolean) {
                val now = settings
                rows.removeAllViews()
                fun dp(v: Int) = FullPage.dp(a, v)
                fun section(title: String) = LinearLayout(a).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(16), dp(14), dp(16), dp(14))
                    background = Fx.gradient(a, Ui.CARD, Ui.CARD, 22f, Ui.STROKE)
                    addView(Ui.text(a, title.uppercase(), 11f, Ui.ACCENT, bold = true, spacing = 0.14f).apply { setPadding(0, 0, 0, dp(10)) })
                    rows.addView(this, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
                }
                val head = section("Processing")
                val line = LinearLayout(a).apply { gravity = Gravity.CENTER_VERTICAL }
                line.addView(Ui.text(a, if (now.enabled) "On: your settings shape the recording" else "Off: audio is recorded untouched", 14f, Ui.TEXT, lineSpacing = 1.2f), LinearLayout.LayoutParams(0, -2, 1f))
                line.addView(Fx.Toggle(a, now.enabled) { on -> save(a, settings.copy(enabled = on)); draw(false) })
                head.addView(line)

                val inputs = section("Input")
                inputRows().forEach { (label, action) -> inputs.addView(FullPage.row(a, label, action)) }

                val tone = section("Tone")
                val chips = LinearLayout(a)
                AudioDsp.PRESETS.forEach { (name, bands) ->
                    val on = now.enabled && bands.contentEquals(now.bands)
                    chips.addView(Ui.text(a, name, 13f, if (on) Ui.ON_ACCENT else Ui.TEXT, bold = true).apply {
                        setPadding(dp(14), dp(10), dp(14), dp(10))
                        background = Ui.surface(a, if (on) Ui.ACCENT else Ui.TILE, 20f)
                        setOnClickListener { previous = settings.bands.copyOf(); save(a, settings.copy(enabled = true, bands = bands.copyOf())); rows.post { draw(false) } }
                        Ui.pressFx(this)
                    }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })
                }
                tone.addView(android.widget.HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(chips) })
                tone.addView(EqView(a, now.bands.copyOf(), previous) { previous = it.copyOf(); save(a, settings.copy(enabled = true, bands = it.copyOf())); rows.post { draw(false) } },
                    LinearLayout.LayoutParams(-1, dp(210)).apply { topMargin = dp(12) })
                previous = now.bands.copyOf()

                val level = section("Level")
                // moving a slider switches processing on: redraw on release so the header says so
                val showOn = { if (!now.enabled && settings.enabled) draw(false) }
                slider(a, level, -12, 24, now.gainDb.roundToInt(), { "Digital input gain: $it dB" }, showOn) { save(a, settings.copy(enabled = true, gainDb = it.toFloat())) }
                slider(a, level, -12, 0, now.ceilingDb.roundToInt(), { "Hard peak ceiling: $it dBFS" }, showOn) { save(a, settings.copy(enabled = true, ceilingDb = it.toFloat())) }
                slider(a, level, 0, 20, now.lowCutHz / 10, { if (it == 0) "Low cut: Off" else "Low cut: ${it * 10} Hz" }, showOn) { save(a, settings.copy(enabled = true, lowCutHz = it * 10)) }
                slider(a, level, -90, -30, now.gateDb.roundToInt(), { if (it <= -90) "Noise gate: Off" else "Noise gate: below $it dBFS" }, showOn) { save(a, settings.copy(enabled = true, gateDb = it.toFloat())) }
                fun choices(box: LinearLayout, title: String, names: List<String>, values: List<Int>, value: Int, set: (Int) -> Unit) {
                    box.addView(FullPage.text(a, title, 13f).apply { setPadding(0, dp(8), 0, dp(6)) })
                    val r = LinearLayout(a)
                    names.forEachIndexed { i, n ->
                        val on = values[i] == value
                        r.addView(Ui.text(a, n, 13f, if (on) Ui.ON_ACCENT else Ui.TEXT, bold = true).apply {
                            gravity = Gravity.CENTER
                            setPadding(0, dp(10), 0, dp(10))
                            background = Ui.surface(a, if (on) Ui.ACCENT else Ui.TILE, 20f)
                            setOnClickListener { set(values[i]); draw(false) }
                        }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6) })
                    }
                    box.addView(r)
                }
                val clean = section("Clean-up")
                choices(clean, "Mains hum removal (India: 50 Hz)", listOf("Off", "50 Hz", "60 Hz"), listOf(0, 50, 60), now.humHz) {
                    save(a, settings.copy(enabled = true, humHz = it))
                }
                choices(clean, "Compressor: evens out quiet and loud sounds", listOf("Off", "Light", "Medium", "Strong"), listOf(0, 1, 2, 3), now.compressor) {
                    save(a, settings.copy(enabled = true, compressor = it))
                }
                rows.addView(FullPage.row(a, "Reset sound settings") { save(a, AudioSettings()); draw(false) })
                if (animateAll) Fx.stagger(rows, 70)
            }
            draw(!entered)
            entered = true
        }
    }

    private class EqView(c: Context, private val bands: FloatArray, private val from: FloatArray, private val changed: (FloatArray) -> Unit) : View(c) {
        private var grow = 0f // the curve glides from the previous preset to this one
        private var held = -1
        init {
            android.animation.ValueAnimator.ofFloat(0f, 1f).apply { duration = 350; addUpdateListener { grow = it.animatedValue as Float; invalidate() } }.start()
        }
        private val d = c.resources.displayMetrics.density
        private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF47474B.toInt(); strokeWidth = 3 * d }
        private val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.ACCENT; strokeWidth = 5 * d }
        private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.LTGRAY; textSize = 8 * d; textAlign = Paint.Align.CENTER }
        private val top = 16 * d
        private fun bottom() = height - 18 * d

        override fun onDraw(c: Canvas) {
            val w = width / bands.size.toFloat()
            val mid = (top + bottom()) / 2
            val curve = android.graphics.Path()
            val xs = FloatArray(bands.size) { w * it + w / 2 }
            val ys = FloatArray(bands.size) { mid - (from[it] + (bands[it] - from[it]) * grow) / 12f * (bottom() - top) / 2 }
            curve.moveTo(xs[0], ys[0])
            for (i in 1 until bands.size) curve.cubicTo(xs[i - 1] + w / 2, ys[i - 1], xs[i] - w / 2, ys[i], xs[i], ys[i])
            for (i in bands.indices) c.drawLine(xs[i], top, xs[i], bottom(), track)
            c.drawLine(0f, mid, width.toFloat(), mid, track)
            val area = android.graphics.Path(curve).apply { lineTo(xs.last(), bottom()); lineTo(xs[0], bottom()); close() }
            val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = android.graphics.LinearGradient(0f, top, 0f, bottom(), 0x88F2B445.toInt(), 0x00F2B445, android.graphics.Shader.TileMode.CLAMP) }
            c.drawPath(area, fill)
            c.drawPath(curve, Paint(bar).apply { style = Paint.Style.STROKE; strokeWidth = 3 * d })
            for (i in bands.indices) {
                if (i == held) c.drawCircle(xs[i], ys[i], 11 * d, Paint(bar).apply { alpha = 70 })
                c.drawCircle(xs[i], ys[i], 4.5f * d, bar)
                val f = AudioDsp.FREQS[i]
                c.drawText(if (f >= 1000) "${(f / 1000f).toString().removeSuffix(".0")}k" else "$f", xs[i], height - 5 * d, label)
                c.drawText("${bands[i].roundToInt()}", xs[i], 10 * d, label)
            }
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (width == 0 || bottom() <= top) return false
            parent.requestDisallowInterceptTouchEvent(true)
            val i = (e.x / (width / bands.size.toFloat())).toInt().coerceIn(0, bands.size - 1)
            bands[i] = (((top + bottom()) / 2 - e.y) / ((bottom() - top) / 2) * 12f).coerceIn(-12f, 12f).roundToInt().toFloat()
            grow = 1f
            held = if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) -1 else i
            invalidate()
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) changed(bands)
            return true
        }
    }
}
