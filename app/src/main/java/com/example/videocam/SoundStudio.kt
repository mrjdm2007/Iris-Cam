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
        background = Ui.surface(c, Ui.CARD, 12f, Ui.STROKE)
        minimumHeight = dp(c, 50)
        gravity = android.view.Gravity.CENTER_VERTICAL
        Ui.pressFx(this, 0.98f)
        val colon = text.indexOf(": ")
        if (colon > 0) text = android.text.SpannableString(text).apply {
            setSpan(android.text.style.ForegroundColorSpan(Ui.ACCENT), colon + 2, length, 0)
        }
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
            col.addView(text(a, title, 24f).apply { typeface = android.graphics.Typeface.DEFAULT_BOLD; setPadding(0, 0, 0, dp(a, 8)) })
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
            AudioDsp.fit(saved),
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
        val name = FullPage.text(c, "", 14f)
        val amount = FullPage.text(c, "", 14f, Ui.ACCENT).apply { typeface = android.graphics.Typeface.DEFAULT_BOLD }
        fun show(v: Int) {
            val s = label(v)
            name.text = s.substringBefore(": ")
            amount.text = s.substringAfter(": ", "")
        }
        show(value)
        col.addView(LinearLayout(c).apply {
            setPadding(0, FullPage.dp(c, 16), 0, FullPage.dp(c, 4))
            addView(name, LinearLayout.LayoutParams(0, -2, 1f))
            addView(amount)
        })
        col.addView(SeekBar(c).apply {
            Fx.tint(this)
            this.max = max - min
            contentDescription = label(value).substringBefore(": ")
            progress = (value - min).coerceIn(0, max - min)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, v: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    show(v + min)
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
            var redraw: () -> Unit = {}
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
                line.addView(Fx.Toggle(a, now.enabled) { on -> save(a, settings.copy(enabled = on)); redraw() })
                head.addView(line)
                head.addView(Ui.text(a, "Reset all sound settings", 14f, Ui.ACCENT, bold = true).apply {
                    gravity = Gravity.CENTER
                    minimumHeight = dp(44)
                    background = Ui.surface(a, Ui.TILE, 20f, Ui.STROKE)
                    setOnClickListener {
                        save(a, AudioSettings())
                        if (stereo) inputRows().firstOrNull { it.first.startsWith("Channels") }?.second?.invoke()
                        redraw()
                    }
                    Ui.pressFx(this)
                }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })

                val inputs = section("Input")
                val all = inputRows()
                val channels = all.firstOrNull { it.first.startsWith("Channels") }
                all.filter { it !== channels }.forEach { (label, action) -> inputs.addView(FullPage.row(a, label, action)) }
                inputs.addView(FullPage.text(a, "Channels (stereo needs a mic with two channels)", 13f).apply { setPadding(0, dp(8), 0, dp(6)) })
                val pair = LinearLayout(a)
                listOf("Mono" to false, "Stereo" to true).forEach { (name, two) ->
                    pair.addView(Ui.text(a, name, 14f, if (stereo == two) Ui.ON_ACCENT else Ui.TEXT, bold = true).apply {
                        gravity = Gravity.CENTER
                        minimumHeight = dp(44)
                        background = Ui.surface(a, if (stereo == two) Ui.ACCENT else Ui.TILE, 20f)
                        setOnClickListener { if (stereo != two) channels?.second?.invoke(); redraw() }
                        Ui.pressFx(this)
                    }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6) })
                }
                inputs.addView(pair)

                val tone = section("Tone")
                val chips = LinearLayout(a)
                AudioDsp.PRESETS.forEach { (name, bands) ->
                    val on = now.enabled && bands.contentEquals(now.bands)
                    chips.addView(Ui.text(a, name, 13f, if (on) Ui.ON_ACCENT else Ui.TEXT, bold = true).apply {
                        setPadding(dp(14), dp(10), dp(14), dp(10))
                        background = Ui.surface(a, if (on) Ui.ACCENT else Ui.TILE, 20f)
                        setOnClickListener { previous = settings.bands.copyOf(); save(a, settings.copy(enabled = true, bands = bands.copyOf())); redraw() }
                        Ui.pressFx(this)
                    }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })
                }
                tone.addView(android.widget.HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(chips) })
                tone.addView(EqView(a, now.bands.copyOf(), previous) { previous = it.copyOf(); save(a, settings.copy(enabled = true, bands = it.copyOf())); redraw() },
                    LinearLayout.LayoutParams(-1, dp(230)).apply { topMargin = dp(12) })
                previous = now.bands.copyOf()

                val level = section("Level")
                // moving a slider switches processing on: redraw on release so the header says so
                val showOn = { if (!now.enabled && settings.enabled) redraw() }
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
                            setOnClickListener { set(values[i]); redraw() }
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
                if (animateAll) Fx.stagger(rows, 70)
            }
            // rebuilding while a touch is still being handled crashes, so redraws wait for the next frame
            redraw = { rows.post { draw(false) } }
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
        private fun paint(colour: Int, width: Float = 0f) = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = colour; strokeWidth = width * d; strokeCap = Paint.Cap.ROUND }
        private val track = paint(0xFF3A3A3C.toInt(), 4f)
        private val zero = paint(0xFF55555A.toInt(), 1f)
        private val level = paint(Ui.FILL, 4f)
        private val line = paint((Ui.ACCENT and 0x00FFFFFF) or (0x99 shl 24), 2f).apply { style = Paint.Style.STROKE }
        private val knob = paint(Color.WHITE)
        private val freq = paint(0xFFB0B0B4.toInt()).apply { textSize = 11 * d; textAlign = Paint.Align.CENTER }
        private val gain = paint(Color.WHITE).apply { textSize = 11 * d; textAlign = Paint.Align.CENTER; isFakeBoldText = true }
        private val curve = android.graphics.Path()
        private val pill = android.graphics.RectF()
        private val names = AudioDsp.FREQS.map { if (it >= 1000) "${it / 1000}k" else "$it" }
        private val top = 26 * d
        private fun bottom() = height - 26 * d

        override fun onDraw(c: Canvas) {
            val w = width / bands.size.toFloat()
            val mid = (top + bottom()) / 2
            val half = (bottom() - top) / 2
            fun x(i: Int) = w * i + w / 2
            fun y(i: Int) = mid - (from[i] + (bands[i] - from[i]) * grow) / 12f * half
            c.drawLine(0f, mid, width.toFloat(), mid, zero)
            curve.rewind()
            curve.moveTo(x(0), y(0))
            for (i in 1 until bands.size) curve.cubicTo(x(i - 1) + w / 2, y(i - 1), x(i) - w / 2, y(i), x(i), y(i))
            for (i in bands.indices) {
                c.drawLine(x(i), top, x(i), bottom(), track)
                c.drawLine(x(i), mid, x(i), y(i), level)
            }
            c.drawPath(curve, line)
            for (i in bands.indices) {
                // the same white pill as the sliders
                val grown = if (i == held) 1.25f else 1f
                pill.set(x(i) - 11 * d * grown, y(i) - 8 * d * grown, x(i) + 11 * d * grown, y(i) + 8 * d * grown)
                c.drawRoundRect(pill, 8 * d * grown, 8 * d * grown, knob)
                val db = bands[i].roundToInt()
                c.drawText(if (db > 0) "+$db" else "$db", x(i), 12 * d, gain)
                c.drawText(names[i], x(i), height - 6 * d, freq)
            }
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            parent.requestDisallowInterceptTouchEvent(true)
            val i = (e.x / (width / bands.size.toFloat())).toInt().coerceIn(0, bands.size - 1)
            bands[i] = (((top + bottom()) / 2 - e.y) / ((bottom() - top) / 2) * 12f).coerceIn(-12f, 12f).roundToInt().toFloat()
            grow = 1f
            held = if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) -1 else i
            invalidate()
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) { val done = bands.copyOf(); post { changed(done) } }
            return true
        }
    }
}
