package com.example.videocam

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.widget.*

/** Full-screen teleprompter on the monitor phone. */
object Prompter {
    fun show(a: Activity) {
        val prefs = a.getSharedPreferences("prompter", 0)
        val d = Dialog(a, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val script = EditText(a).apply {
            setText(prefs.getString("text", "")); hint = "Type or paste your script"
            setTextColor(Color.WHITE); setHintTextColor(Color.GRAY); background = null
            textSize = prefs.getInt("size", 36).toFloat()
        }
        val scroll = ScrollView(a).apply { addView(script); setPadding(32, 32, 32, 32) }
        var playing = false
        var speed = prefs.getInt("speed", 40)
        var position = 0f
        val play = Button(a).apply { text = "Play" }
        val step = object : Runnable {
            override fun run() {
                if (!playing) return
                position += speed * a.resources.displayMetrics.density / 60f
                scroll.scrollTo(0, position.toInt())
                scroll.postDelayed(this, 16)
            }
        }
        var count = 0
        val countdown = object : Runnable {
            override fun run() {
                if (count > 0) { play.text = "${count--}…"; scroll.postDelayed(this, 1000) }
                else { play.text = "Pause"; position = scroll.scrollY.toFloat(); step.run() }
            }
        }
        script.setOnClickListener { if (playing) play.performClick() }
        play.setOnClickListener {
            playing = !playing
            play.text = "Play"
            script.isCursorVisible = !playing
            position = scroll.scrollY.toFloat()
            scroll.removeCallbacks(step)
            scroll.removeCallbacks(countdown)
            count = 3
            if (playing) countdown.run()
        }
        fun slider(label: String, lo: Int, hi: Int, now: Int, change: (Int) -> Unit) = LinearLayout(a).apply {
            addView(TextView(a).apply { text = label; setTextColor(Color.WHITE); setPadding(24, 0, 0, 0) })
            addView(SeekBar(a).apply { Fx.tint(this);
                max = hi - lo; progress = now - lo
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) = change(p + lo)
                    override fun onStartTrackingTouch(s: SeekBar) {}
                    override fun onStopTrackingTouch(s: SeekBar) {}
                })
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        val buttons = LinearLayout(a)
        fun button(b: Button) = buttons.addView(b, LinearLayout.LayoutParams(0, -2, 1f))
        button(play)
        button(Button(a).apply { text = "Restart"; setOnClickListener { position = 0f; scroll.scrollTo(0, 0) } })
        button(Button(a).apply { text = "Mirror"; setOnClickListener { scroll.scaleX = -scroll.scaleX } })
        button(Button(a).apply { text = "Close"; setOnClickListener { d.dismiss() } })
        d.setContentView(LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(slider("Speed", 10, 150, speed) { speed = it })
            addView(slider("Text size", 18, 96, script.textSize.let { prefs.getInt("size", 36) }) { script.textSize = it.toFloat(); prefs.edit().putInt("size", it).apply() })
            addView(buttons)
        })
        d.setOnDismissListener {
            playing = false
            prefs.edit().putString("text", script.text.toString()).putInt("speed", speed).apply()
        }
        d.show()
    }
}
