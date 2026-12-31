package com.example.videocam

import android.content.Context

object Themes {
    // background, surface container, primary (60-30-10: only the accent), secondary (text, icons), tertiary (assists), recording
    private class T(val name: String, val bg: Long, val card: Long, val accent: Long, val second: Long, val third: Long, val rec: Long = 0xFFE53935)
    private val all = listOf(
        T("Forest Canopy & Sage", 0xFF0E130F, 0xFF18211A, 0xFFA8D5A2, 0xFFBFCBBF, 0xFFE6C280),
        T("Electric Indigo & Lilac", 0xFF110D1A, 0xFF1E182B, 0xFFD0BCFF, 0xFFCCC2DC, 0xFFEFB8C8),
        T("Espresso & Cream", 0xFF161210, 0xFF251E1A, 0xFFE8D5B7, 0xFFB59E8C, 0xFFC97A63),
        T("Material Blue", 0xFF101418, 0xFF1C2024, 0xFFA8C7FA, 0xFFBDC7DC, 0xFFD9BDE3),
        T("Material Green", 0xFF101510, 0xFF1C211C, 0xFF9CD49F, 0xFFB9CCB5, 0xFFA1CED5),
        T("Material Red", 0xFF1A1110, 0xFF271D1C, 0xFFFFB4AB, 0xFFE7BDB8, 0xFFDFC38C),
        T("Material Yellow", 0xFF17130B, 0xFF231F17, 0xFFE8C26C, 0xFFD8C4A0, 0xFFB0CFAA),
        T("Material Teal", 0xFF0E1514, 0xFF1A2120, 0xFF80D5D0, 0xFFB0CCC9, 0xFFB1C8E8),
        T("Sakura Rose", 0xFF1A1114, 0xFF261D20, 0xFFFFB1C8, 0xFFE3BDC6, 0xFFEFBD94),
        T("Sunset Coral", 0xFF1A110F, 0xFF271D1B, 0xFFFFB59A, 0xFFE7BDB0, 0xFFD6C68D),
        T("Olive Grove", 0xFF12140C, 0xFF1E2018, 0xFFBACF80, 0xFFC3C9A9, 0xFFA0D0C4),
        T("Ocean Cyan", 0xFF0F1416, 0xFF1B2023, 0xFF86D2E6, 0xFFB2CBD2, 0xFFBDC5EB),
        T("Orchid Plum", 0xFF161217, 0xFF231E23, 0xFFEBB5FF, 0xFFD2C0D7, 0xFFF5B7B3)
    )
    private fun mix(a: Int, b: Int, t: Float): Int {
        fun ch(s: Int) = (((a shr s) and 255) * (1 - t) + ((b shr s) and 255) * t).toInt() shl s
        return (0xFF shl 24) or ch(16) or ch(8) or ch(0)
    }
    /** Pulls a theme colour toward the grey of the same brightness: 100 = full colour, 0 = neutral. */
    fun tone(colour: Int, percent: Int): Int {
        val y = (((colour shr 16) and 255) * 0.2126f + ((colour shr 8) and 255) * 0.7152f + (colour and 255) * 0.0722f).toInt()
        return mix((0xFF shl 24) or (y shl 16) or (y shl 8) or y, colour, percent.coerceIn(0, 100) / 100f)
    }
    val names get() = all.map { it.name }
    private fun prefs(c: Context) = c.getSharedPreferences("theme", Context.MODE_PRIVATE)
    fun current(c: Context): Int {
        val p = prefs(c)
        if (p.contains("id3")) return p.getInt("id3", 2).coerceIn(0, all.size - 1)
        // old list position -> new position; removed themes fall back to Espresso & Cream
        return mapOf(3 to 0, 4 to 1, 6 to 2, 7 to 3, 8 to 4, 9 to 5, 10 to 6, 11 to 7)[p.getInt("id2", 6)] ?: 2
    }
    fun save(c: Context, i: Int) { prefs(c).edit().putInt("id3", i).commit() }
    fun load(c: Context) = all[current(c)].let {
        val k = get(c, "intensity", 100)
        fun t(v: Long) = tone(v.toInt(), k)
        Ui.ACCENT = t(it.accent); Ui.ON_ACCENT = t(it.bg); Ui.BG = t(it.bg); Ui.BAR = t(it.card)
        Ui.CARD = t(it.card); Ui.TILE = mix(Ui.CARD, t(it.second), 0.08f); Ui.STROKE = mix(Ui.CARD, t(it.second), 0.18f)
        Ui.MUTED = t(it.second); Ui.TERTIARY = t(it.third); Ui.REC = it.rec.toInt()
        corner = get(c, "corner", 1).coerceIn(0, 2); font = get(c, "font", 0).coerceIn(0, 3); motion = get(c, "motion", 1).coerceIn(0, 2)
        black = get(c, "black", 0) == 1
        if (black) { Ui.BG = 0xFF000000.toInt() }
    }

    var corner = 1; var black = false; var font = 0; var motion = 1
    val corners = listOf("Sharp", "Soft", "Round"); val fonts = listOf("Default", "Condensed", "Serif", "Mono"); val motions = listOf("Off", "Normal", "Relaxed")
    val radius get() = floatArrayOf(0.3f, 1f, 1.8f)[corner]
    val speed get() = floatArrayOf(0f, 1f, 1.6f)[motion]
    val family get() = arrayOf("sans-serif", "sans-serif-condensed", "serif", "monospace")[font]
    fun get(c: Context, key: String, def: Int) = prefs(c).getInt(key, def)
    fun put(c: Context, key: String, v: Int) { prefs(c).edit().putInt(key, v).commit(); load(c) }

    /** Colours the framework widgets (dialogs, sliders, switches) of one screen. */
    fun apply(a: android.app.Activity) {
        a.theme.applyStyle(a.resources.getIdentifier("Pal${current(a)}", "style", a.packageName), true)
        a.window.statusBarColor = Ui.BG
        a.window.navigationBarColor = Ui.BG
        a.window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Ui.BG))
    }

    /** The laptop page follows the phone's theme. */
    fun web(page: ByteArray): ByteArray {
        fun hex(c: Int) = "#%06X".format(c and 0xFFFFFF)
        var s = String(page)
        mapOf("#0B0B0C" to Ui.BG, "#111112" to Ui.BAR, "#161618" to Ui.CARD, "#222225" to Ui.TILE, "#2C2C2F" to Ui.STROKE, "#F2B445" to Ui.ACCENT, "#929296" to Ui.MUTED)
            .entries.forEachIndexed { i, e -> s = s.replace(e.key, "@@$i", true) }
        listOf(Ui.BG, Ui.BAR, Ui.CARD, Ui.TILE, Ui.STROKE, Ui.ACCENT, Ui.MUTED).forEachIndexed { i, c -> s = s.replace("@@$i", hex(c)) }
        return s.toByteArray()
    }

    var reopen = false
    private var scrolled = 0

    /** One place for every look option; each theme is drawn in its own colours. */
    fun show(a: android.app.Activity) {
        val dlg = android.app.Dialog(a, android.R.style.Theme_Material_NoActionBar)
        fun dp(v: Int) = Ui.dp(a, v)
        val col = android.widget.LinearLayout(a).apply { orientation = android.widget.LinearLayout.VERTICAL; setPadding(dp(16), dp(16), dp(16), dp(16)) }
        val scroll = android.widget.ScrollView(a).apply { addView(col) }
        fun row() = android.widget.LinearLayout(a).also { col.addView(it) }
        fun cell(weight: Boolean = true) = android.widget.LinearLayout.LayoutParams(if (weight) 0 else Ui.MATCH, Ui.WRAP, if (weight) 1f else 0f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) }
        fun redraw() { scrolled = scroll.scrollY; reopen = true; dlg.dismiss(); a.recreate() }
        fun heading(t: String) = col.addView(Ui.text(a, t, 13f, Ui.ACCENT, bold = true).apply { setPadding(dp(4), dp(12), 0, dp(6)) })
        col.addView(Ui.text(a, "Appearance", 22f, Ui.TEXT, bold = true))
        heading("Colour intensity")
        val start = get(a, "intensity", 100)
        val raw = all[current(a)].accent.toInt()
        val value = Ui.text(a, "$start%", 13f, Ui.MUTED).apply { gravity = android.view.Gravity.END; minWidth = dp(44) }
        val swatch = android.view.View(a).apply { background = Ui.rounded(a, tone(raw, start), 10f) }
        val bar = android.widget.SeekBar(a).apply {
            max = 100; progress = start
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: android.widget.SeekBar, v: Int, user: Boolean) {
                    value.text = "$v%"
                    swatch.background = Ui.rounded(a, tone(raw, v), 10f)
                    if (user && v % 25 == 0) Haptics.tick(s)
                }
                override fun onStartTrackingTouch(s: android.widget.SeekBar) {}
                override fun onStopTrackingTouch(s: android.widget.SeekBar) {
                    if (s.progress != start) { put(a, "intensity", s.progress); redraw() }
                }
            })
        }
        row().apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(swatch, android.widget.LinearLayout.LayoutParams(dp(26), dp(26)).apply { leftMargin = dp(4) })
            addView(bar, android.widget.LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
            addView(value)
        }
        heading("Theme")
        var line = row()
        all.forEachIndexed { i, t ->
            if (i % 2 == 0 && i > 0) line = row()
            val chosen = i == current(a)
            val card = android.widget.LinearLayout(a).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setPadding(dp(8), dp(8), dp(8), dp(8))
                background = Ui.rounded(a, t.bg.toInt(), 14f, if (chosen) t.accent.toInt() else mix(t.card.toInt(), t.second.toInt(), 0.3f))
                setOnClickListener { if (!chosen) { save(a, i); load(a); redraw() } }
            }
            val panel = android.widget.LinearLayout(a).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(10))
                background = Ui.rounded(a, t.card.toInt(), 10f)
            }
            panel.addView(Ui.text(a, "1/60  ISO 100", 11f, t.second.toInt()))
            panel.addView(android.view.View(a).apply { background = Ui.rounded(a, tone(t.accent.toInt(), get(a, "intensity", 100)), 3f) },
                android.widget.LinearLayout.LayoutParams(dp(72), dp(6)).apply { topMargin = dp(8) })
            val dots = android.widget.LinearLayout(a)
            listOf(t.accent, t.second, t.third, t.rec).map { if (it == t.rec) it else tone(it.toInt(), get(a, "intensity", 100)).toLong() }.forEach { c ->
                dots.addView(android.view.View(a).apply { background = Ui.rounded(a, c.toInt(), 8f) },
                    android.widget.LinearLayout.LayoutParams(dp(14), dp(14)).apply { topMargin = dp(8); rightMargin = dp(6) })
            }
            panel.addView(dots)
            Ui.pressFx(card)
            card.addView(panel)
            card.addView(Ui.text(a, (if (chosen) "✓ " else "") + t.name, 12f, 0xFFECECEC.toInt()).apply { setPadding(dp(2), dp(6), 0, 0); minLines = 2 })
            line.addView(card, cell())
        }
        if (all.size % 2 == 1) line.addView(android.view.View(a), cell())
        fun pick(title: String, key: String, options: List<String>, now: Int) {
            heading(title)
            val r = row()
            options.forEachIndexed { i, name ->
                r.addView(Ui.text(a, name, 13f, if (i == now) Ui.ON_ACCENT else Ui.TEXT).apply {
                    gravity = android.view.Gravity.CENTER
                    setPadding(0, dp(11), 0, dp(11))
                    background = Ui.rounded(a, if (i == now) Ui.ACCENT else Ui.CARD, 10f)
                    setOnClickListener { if (i != now) { put(a, key, i); redraw() } }
                    Ui.pressFx(this)
                }, cell())
            }
        }
        pick("Corners", "corner", corners, corner)
        pick("Font", "font", fonts, font)
        pick("Animations", "motion", motions, motion)
        pick("Pure black background", "black", listOf("Off", "On"), if (black) 1 else 0)
        dlg.setContentView(scroll)
        dlg.show()
        Ui.sheet(dlg)
        if (!reopen && scrolled == 0) Ui.stagger(col)
        scroll.post { scroll.scrollTo(0, scrolled) }
    }
}
