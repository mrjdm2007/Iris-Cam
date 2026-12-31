package com.example.videocam

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.*
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.*

/** A printed-style frame, saved as a second copy so the original photo is never changed. */
object PhotoFrame {
    private val STYLES = listOf("Gallery", "Noir", "Instant", "Cinema", "Overlay")
    private val FONTS = listOf("Sans" to "sans-serif-medium", "Serif" to "serif", "Mono" to "monospace",
        "Condensed" to "sans-serif-condensed", "Light" to "sans-serif-light")
    private val FIELDS = listOf("fr_model" to "Camera", "fr_exif" to "Exposure", "fr_date" to "Date")

    private fun prefs(c: Context) = c.getSharedPreferences("iris_ui", Context.MODE_PRIVATE)
    fun enabled(c: Context) = prefs(c).getBoolean("fr_on", false)

    private val samples by lazy { sample(900, 675) to sample(240, 180) }

    class Info(val model: String, val exif: String, val date: String)

    private fun compose(c: Context, src: Bitmap, i: Info, pick: Int? = null): Bitmap {
        val p = prefs(c)
        val style = (pick ?: p.getInt("fr_style", 0)).coerceIn(0, STYLES.lastIndex)
        val w = src.width.toFloat(); val h = src.height.toFloat(); val u = minOf(w, h)
        val side = u * floatArrayOf(.035f, .035f, .055f, 0f, 0f)[style]
        val top = if (style == 3) u * .09f else side
        val bottom = u * floatArrayOf(.14f, .14f, .22f, .13f, 0f)[style]
        val out = Bitmap.createBitmap((w + side * 2).toInt(), (h + top + bottom).toInt(),
            Bitmap.Config.ARGB_8888, false, src.colorSpace ?: ColorSpace.get(ColorSpace.Named.SRGB))
        val cv = Canvas(out)
        val light = style == 0 || style == 2
        cv.drawColor(if (style == 2) 0xFFF6F3EC.toInt() else if (light) Color.WHITE else Color.BLACK)
        cv.drawBitmap(src, side, top, Paint(Paint.FILTER_BITMAP_FLAG))
        if (style == 4) cv.drawRect(0f, h * .78f, w, h, Paint().apply {
            shader = LinearGradient(0f, h * .78f, 0f, h, Color.TRANSPARENT, 0xB0000000.toInt(), Shader.TileMode.CLAMP) })

        val title = p.getString("fr_title", "")!!.trim().ifEmpty { if (p.getBoolean("fr_model", true)) i.model else "" }
        val detail = listOf(if (p.getBoolean("fr_exif", true)) i.exif else "",
            if (p.getBoolean("fr_date", true)) i.date else "").filter { it.isNotEmpty() }.joinToString("    ")
        val face = Typeface.create(FONTS[p.getInt("fr_font", 0).coerceIn(0, FONTS.lastIndex)].second, Typeface.NORMAL)
        val band = if (style == 4) u * .14f else bottom
        val mid = out.height - band / 2
        val lines = listOf(title to u * .036f, detail to u * .024f).filter { it.first.isNotEmpty() }
        var y = mid - lines.sumOf { (it.second * 1.5f).toDouble() }.toFloat() / 2
        lines.forEachIndexed { n, (text, size) ->
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = face; textSize = size; textAlign = Paint.Align.CENTER
                color = if (light) (if (n == 0 && title.isNotEmpty()) 0xFF161616.toInt() else 0xFF6E6E70.toInt())
                    else (if (n == 0 && title.isNotEmpty()) Color.WHITE else 0xFFB4B4B8.toInt())
            }
            val room = out.width * .92f
            val wide = paint.measureText(text)
            if (wide > room) paint.textSize = size * room / wide
            y += size * 1.5f
            cv.drawText(text, out.width / 2f, y - size * .35f, paint)
        }
        return out
    }

    /** The framed version of a saved photo, or null when the frame is off. */
    fun render(c: Context, uri: Uri): Bitmap? {
        if (!enabled(c) || Build.VERSION.SDK_INT < 28) return null
        val exif = c.contentResolver.openInputStream(uri)!!.use { ExifInterface(it) }
        val src = ImageDecoder.decodeBitmap(ImageDecoder.createSource(c.contentResolver, uri)) { d, info, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            // very large photos are framed at about 24 MP to stay within memory
            val k = kotlin.math.sqrt(24_000_000.0 / (info.size.width.toLong() * info.size.height))
            if (k < 1) d.setTargetSize((info.size.width * k).toInt(), (info.size.height * k).toInt())
        }
        val f = exif.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0.0)
        val t = exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0)
        @Suppress("DEPRECATION")
        val iso = exif.getAttributeInt(ExifInterface.TAG_ISO_SPEED_RATINGS, 0)
        val shot = listOfNotNull(if (f > 0) "f/%.1f".format(f) else null,
            if (t <= 0) null else if (t < 1) "1/${Math.round(1 / t)} s" else "%.1f s".format(t),
            if (iso > 0) "ISO $iso" else null).joinToString("  ")
        val date = exif.getAttribute(ExifInterface.TAG_DATETIME)?.take(10)?.split(":")?.reversed()?.joinToString(".") ?: ""
        return compose(c, src, Info(Build.MODEL, shot, date)).also { src.recycle() }
    }

    private fun sample(w: Int, h: Int): Bitmap {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val cv = Canvas(b)
        cv.scale(w / 900f, h / 675f)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader = LinearGradient(0f, 0f, 0f, 675f, 0xFF31518C.toInt(), 0xFFF2A766.toInt(), Shader.TileMode.CLAMP)
        cv.drawRect(0f, 0f, 900f, 675f, p); p.shader = null
        p.color = 0xFFFFE2A8.toInt(); cv.drawCircle(620f, 400f, 60f, p)
        p.color = 0xFF27364A.toInt()
        cv.drawPath(Path().apply { moveTo(0f, 500f); quadTo(260f, 330f, 560f, 520f); quadTo(740f, 430f, 900f, 490f)
            lineTo(900f, 675f); lineTo(0f, 675f); close() }, p)
        return b
    }

    fun show(a: Activity) {
        val d = Dialog(a, android.R.style.Theme_Black_NoTitleBar)
        val p = prefs(a)
        fun dp(v: Int) = Ui.dp(a, v)
        val (big, small) = samples
        val info = Info(Build.MODEL, "f/1.8  1/250 s  ISO 100", "31.12.2026")
        val preview = ImageView(a).apply { setPadding(dp(24), dp(12), dp(24), dp(12)) }
        val thumbs = STYLES.map { ImageView(a).apply { setPadding(dp(5), dp(5), dp(5), dp(5)) } }
        val names = STYLES.map { Ui.text(a, it, 12f, Ui.MUTED).apply { gravity = Gravity.CENTER; setPadding(0, dp(6), 0, 0) } }

        fun mark() = thumbs.forEachIndexed { n, v ->
            val on = n == p.getInt("fr_style", 0)
            v.background = Ui.rounded(a, 0, 10f, if (on) Ui.ACCENT else null)
            names[n].setTextColor(if (on) Ui.TEXT else Ui.MUTED)
            v.isSelected = on
        }
        fun redraw(fade: Boolean = true) {
            preview.setImageBitmap(compose(a, big, info))
            thumbs.forEachIndexed { n, v -> v.setImageBitmap(compose(a, small, info, n)) }
            mark()
            if (fade) { preview.alpha = .7f; preview.animate().alpha(1f).setDuration(220).start() }
        }
        fun heading(t: String) = Ui.text(a, t, 13f, Ui.MUTED).apply { setPadding(dp(16), dp(20), 0, dp(8)) }
        fun card() = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; background = Ui.rounded(a, Ui.CARD, 20f); clipToOutline = true }
        fun toggle(into: LinearLayout, key: String, label: String, default: Boolean) {
            if (into.childCount > 0) into.addView(View(a).apply { setBackgroundColor(Ui.STROKE) },
                LinearLayout.LayoutParams(-1, 1).apply { leftMargin = dp(16) })
            val sw = Switch(a).apply { isChecked = p.getBoolean(key, default); isClickable = false }
            into.addView(LinearLayout(a).apply {
                gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(52); setPadding(dp(16), 0, dp(14), 0)
                background = Ui.surface(a, 0, 0f)
                addView(Ui.text(a, label, 15f, Ui.TEXT), LinearLayout.LayoutParams(0, -2, 1f))
                addView(sw)
                setOnClickListener {
                    sw.isChecked = !sw.isChecked; Haptics.tick(this)
                    p.edit().putBoolean(key, sw.isChecked).apply(); redraw()
                }
            })
        }

        val options = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), 0, dp(16), dp(32)) }
        options.addView(card().also { toggle(it, "fr_on", "Save a framed copy", false) })

        options.addView(heading("Style"))
        val strip = LinearLayout(a)
        thumbs.forEachIndexed { n, v ->
            val cell = LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                addView(v, LinearLayout.LayoutParams(dp(84), dp(84)))
                addView(names[n], LinearLayout.LayoutParams(dp(84), -2))
                setOnClickListener { Haptics.tick(this); p.edit().putInt("fr_style", n).apply(); redraw() }
                Ui.pressFx(this)
            }
            strip.addView(cell, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
        }
        options.addView(HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(strip) })

        // segmented control: each font is written in itself
        options.addView(heading("Font"))
        val segments = LinearLayout(a).apply { background = Ui.rounded(a, Ui.CARD, 10f); setPadding(dp(3), dp(3), dp(3), dp(3)) }
        val fonts = FONTS.map { (name, family) -> Ui.text(a, name, 12f, Ui.TEXT).apply {
            typeface = Typeface.create(family, Typeface.NORMAL); gravity = Gravity.CENTER; isSingleLine = true
            setPadding(0, dp(10), 0, dp(10))
        } }
        fun markFont() = fonts.forEachIndexed { n, v -> v.background = if (n == p.getInt("fr_font", 0)) Ui.rounded(a, Ui.TILE, 8f) else null }
        fonts.forEachIndexed { n, v ->
            segments.addView(v, LinearLayout.LayoutParams(0, -2, 1f))
            v.setOnClickListener { Haptics.tick(v); p.edit().putInt("fr_font", n).apply(); markFont(); redraw() }
        }
        markFont()
        options.addView(segments)

        options.addView(heading("Show on frame"))
        options.addView(card().also { c -> FIELDS.forEach { toggle(c, it.first, it.second, true) } })

        options.addView(heading("Title"))
        options.addView(EditText(a).apply {
            hint = "Your name, instead of camera"; setText(p.getString("fr_title", "")); isSingleLine = true
            textSize = 15f; setTextColor(Ui.TEXT); setHintTextColor(Ui.MUTED)
            background = Ui.rounded(a, Ui.CARD, 20f); setPadding(dp(16), dp(14), dp(16), dp(14))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, af: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { p.edit().putString("fr_title", s.toString()).apply(); redraw(false) }
            })
        })

        val bar = FrameLayout(a).apply {
            addView(Ui.text(a, "Photo frame", 17f, Ui.TEXT, bold = true), FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            addView(Ui.text(a, "Done", 16f, Ui.ACCENT, bold = true).apply {
                setPadding(dp(18), dp(16), dp(18), dp(16)); setOnClickListener { d.dismiss() }; Ui.pressFx(this)
            }, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.CENTER_VERTICAL))
        }
        val column = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.BG); fitsSystemWindows = true }
        column.addView(bar, LinearLayout.LayoutParams(-1, dp(56)))
        column.addView(preview, LinearLayout.LayoutParams(-1, 0, 1f))
        column.addView(ScrollView(a).apply { isVerticalScrollBarEnabled = false; addView(options) }, LinearLayout.LayoutParams(-1, 0, 1.25f))
        d.setContentView(column)
        redraw(false)
        d.show()
        Ui.stagger(options)
    }
}
