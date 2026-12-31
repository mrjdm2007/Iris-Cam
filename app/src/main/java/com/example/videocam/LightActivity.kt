package com.example.videocam

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.ln
import kotlin.math.pow

/**
 * Screen Light: the whole display as a light at full brightness. The camera is released while this is open.
 * Static mode is the plain colour-temperature light; a lighting condition (thunder, campfire, ...) turns the same screen
 * into a live, moving multi-colour light.
 */
class LightActivity : Activity() {
    companion object {
        const val EXTRA_MODE = "light_mode"
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_FULLSCREEN)
        if (android.os.Build.VERSION.SDK_INT >= 28) window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        val prefs = getSharedPreferences("iris_ui", MODE_PRIVATE)
        var kelvin = prefs.getInt("light_k", 5600)
        var level = prefs.getInt("light_level", 100)
        val dp = resources.displayMetrics.density

        var mode = intent.getIntExtra(EXTRA_MODE, -1)
        val root = FrameLayout(this)
        val lightView = LightingView(this)
        root.addView(lightView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        val staticControls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val modeControls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.rounded(this@LightActivity, 0xF0161618.toInt(), 24f, Ui.STROKE)
            val p = (20 * dp).toInt()
            setPadding(p, p, p, (16 * dp).toInt())
        }
        val label = TextView(this).apply {
            setTextColor(Ui.TEXT)
            textSize = 15f
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, (12 * dp).toInt())
        }

        fun apply() {
            if (mode < 0) {
                lightView.visibility = View.GONE
                staticControls.visibility = View.VISIBLE
                modeControls.visibility = View.GONE
                root.setBackgroundColor(colorFor(kelvin))
                window.attributes = window.attributes.apply { screenBrightness = level / 100f }
                label.text = "$kelvin K · $level%   (tap the screen to hide)"
            } else {
                lightView.visibility = View.VISIBLE
                staticControls.visibility = View.GONE
                modeControls.visibility = View.VISIBLE
                root.setBackgroundColor(Color.BLACK)
                lightView.setMode(mode)
                // Lighting conditions always use the full brightness of the screen.
                window.attributes = window.attributes.apply { screenBrightness = 1f }
                label.text = "${mode + 1}. ${LightingModes.all[mode].name}   (tap the screen to hide)"
            }
        }
        fun slider(max: Int, value: Int, onChange: (Int) -> Unit) = SeekBar(this).apply {
            this.max = max
            progress = value
            splitTrack = false
            setPadding((16 * dp).toInt(), (6 * dp).toInt(), (16 * dp).toInt(), (10 * dp).toInt())
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, v: Int, byUser: Boolean) { onChange(v); apply() }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {
                    prefs.edit().putInt("light_k", kelvin).putInt("light_level", level).apply()
                }
            })
        }
        fun title(t: String) = TextView(this).apply {
            text = t.uppercase()
            textSize = 10.5f
            letterSpacing = 0.12f
            setTextColor(Ui.MUTED)
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
            setPadding((4 * dp).toInt(), (8 * dp).toInt(), 0, (2 * dp).toInt())
        }

        fun button(t: String, onClick: () -> Unit) = Button(this).apply {
            text = t
            isAllCaps = false
            textSize = 14f
            setTextColor(Ui.ON_ACCENT)
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
            background = Ui.surface(this@LightActivity, Ui.ACCENT, 20f)
            stateListAnimator = null
            minimumHeight = (44 * dp).toInt()
            setPadding((18 * dp).toInt(), 0, (18 * dp).toInt(), 0)
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { setMargins((4 * dp).toInt(), (10 * dp).toInt(), (4 * dp).toInt(), 0) }
        }
        fun openPicker() = LightingPicker.show(this, mode) {
            mode = it
            apply()
            panel.visibility = View.GONE
        }

        panel.addView(label)
        staticControls.addView(title("Temperature (warm to cool)"))
        staticControls.addView(slider(65, (kelvin - 2500) / 100) { kelvin = 2500 + it * 100 })
        staticControls.addView(title("Brightness"))
        staticControls.addView(slider(95, level - 5) { level = it + 5 })
        staticControls.addView(button("Lighting conditions…") { openPicker() })
        panel.addView(staticControls)
        modeControls.addView(button("") { mode = (mode + LightingModes.all.size - 1) % LightingModes.all.size; apply() }.apply { text = Ui.iconText(this@LightActivity, R.drawable.ic_ui_back, colour = Ui.ON_ACCENT); contentDescription = "Previous" })
        modeControls.addView(button("Lighting conditions…") { openPicker() })
        modeControls.addView(button("") { mode = (mode + 1) % LightingModes.all.size; apply() }.apply { text = Ui.iconText(this@LightActivity, R.drawable.ic_ui_next, colour = Ui.ON_ACCENT); contentDescription = "Next" })
        modeControls.addView(button("Static light") { mode = -1; apply() })
        panel.addView(modeControls)
        root.addView(panel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
            val m = (24 * dp).toInt()
            setMargins(m, m, m, m * 2)
        })
        root.setOnClickListener { panel.visibility = if (panel.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
        setContentView(root)
        apply()
        if (mode >= 0) {
            panel.visibility = View.GONE
            android.widget.Toast.makeText(this, "Tap the screen for the lighting controls", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        @Suppress("DEPRECATION")
        if (hasFocus) window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    }

    /** Approximate colour of white light at a given temperature. */
    private fun colorFor(k: Int): Int {
        val t = k / 100.0
        val r = if (t <= 66) 255.0 else 329.7 * (t - 60).pow(-0.1332)
        val g = if (t <= 66) 99.47 * ln(t) - 161.12 else 288.12 * (t - 60).pow(-0.0755)
        val b = if (t >= 66) 255.0 else 138.52 * ln(t - 10) - 305.04
        fun c(v: Double) = v.toInt().coerceIn(0, 255)
        return Color.rgb(c(r), c(g), c(b))
    }
}
