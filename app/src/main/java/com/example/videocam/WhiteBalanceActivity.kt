package com.example.videocam

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** Everything about white balance on one screen. */
class WhiteBalanceActivity : Activity() {
    private var lenses = arrayOf<String>()

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        LensStore.load(this)
        lenses = intent.getStringArrayExtra("lenses") ?: emptyArray()
    }

    override fun onResume() { super.onResume(); build(true) }

    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); Ui.immersive(this, hasFocus) }

    private fun dp(v: Int) = Ui.dp(this, v)

    private fun card(title: String, sub: String, accent: Boolean = false, icon: CharSequence = "", tap: (() -> Unit)? = null) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(14))
        background = if (accent) Fx.gradient(context, Ui.ACCENT, Ui.ACCENT, 22f)
            else Fx.gradient(context, Ui.CARD, Ui.CARD, 22f, Ui.STROKE)
        if (icon.isNotEmpty()) addView(Ui.text(context, "", 20f, if (accent) Ui.ON_ACCENT else Ui.ACCENT).apply {
            text = icon
            gravity = Gravity.CENTER
            background = Ui.rounded(context, if (accent) 0x33FFFFFF else Ui.TILE, 22f)
        }, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(14) })
        val texts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(Ui.text(context, title, 16f, if (accent) Ui.ON_ACCENT else Ui.TEXT, bold = true))
        texts.addView(Ui.text(context, sub, 13f, if (accent) Ui.ON_ACCENT else Ui.BODY, lineSpacing = 1.2f).apply { setPadding(0, dp(4), 0, 0) })
        addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        if (tap != null) { setOnClickListener { tap() }; Ui.pressFx(this, 0.97f) }
    }

    /** A turning colour wheel that shows the current state at a glance. */
    private class Wheel(c: Context, private val label: String) : View(c) {
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private val turn = android.animation.ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 9000; repeatCount = android.animation.ValueAnimator.INFINITE
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { invalidate() }
        }
        override fun onAttachedToWindow() { super.onAttachedToWindow(); turn.start() }
        override fun onDetachedFromWindow() { turn.cancel(); super.onDetachedFromWindow() }
        override fun onDraw(c: android.graphics.Canvas) {
            val x = width / 2f
            val y = height / 2f
            val r = minOf(x, y) * 0.86f
            paint.shader = android.graphics.SweepGradient(x, y, intArrayOf(0xFFFF6B6B.toInt(), 0xFFFFD166.toInt(), 0xFF7BD88F.toInt(), 0xFF4CC9F0.toInt(), 0xFFB794F6.toInt(), 0xFFFF6B6B.toInt()), null)
            paint.style = android.graphics.Paint.Style.STROKE
            paint.strokeWidth = r * 0.16f
            c.save()
            c.rotate(turn.animatedValue as Float, x, y)
            c.drawCircle(x, y, r, paint)
            c.restore()
            paint.shader = null
            paint.style = android.graphics.Paint.Style.FILL
            paint.color = Ui.TEXT
            paint.textAlign = android.graphics.Paint.Align.CENTER
            paint.textSize = r * 0.34f
            c.drawText(label, x, y + r * 0.12f, paint)
        }
    }

    private fun build(animate: Boolean) {
        val auto = WbStore.auto(this)
        val frame = Ui.screen(this, "White balance", if (auto) "Automatic" else "Your calibration") { finish() }
        fun add(v: View) = frame.content.addView(v, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        val age = WbStore.ageDays(this)
        frame.content.addView(Wheel(this, if (auto) "AUTO" else if (age == null) "SET UP" else "LOCKED"), LinearLayout.LayoutParams(-1, dp(150)).apply { bottomMargin = dp(10) })
        if (age != null && age >= 21) add(card("Time to recalibrate", "The last calibration is $age days old.", tap = { calibrate(lenses) }))
        val switchRow = card("Auto white balance", if (auto) "Turn off to use your own calibration." else "Colours stay locked to your calibration.", icon = "A")
        switchRow.addView(Fx.Toggle(this, auto) { on -> WbStore.setAuto(this, on); build(false) })
        add(switchRow)
        add(card("Calibrate all lenses", "Hold this phone facing a colour checker once; the lenses follow one after another.", accent = true, icon = "◎") { calibrate(lenses) })
        add(card("Show colour checker", "Use this phone's screen as the target for another camera.", icon = Ui.iconText(this, R.drawable.ic_ui_grid, sizeDp = 22, colour = Ui.ACCENT)) { startActivity(Intent(this, ColourCheckerActivity::class.java)) })

        add(Ui.sectionLabel(this, "Lenses (tap to calibrate one)"))
        lenses.forEach { id ->
            val days = WbStore.lensAge(this, id)
            add(card(lensName(this, id), if (days == null) "Not calibrated" else "Calibrated " + if (days == 0L) "today" else "$days days ago", icon = if (days == null) "○" else "✓") { calibrate(arrayOf(id)) })
        }

        add(Ui.sectionLabel(this, "My lighting setups"))
        WbStore.profiles(this).forEach { name ->
            val c = card(name, "Tap to use · hold to delete") { WbStore.load(this, name); build(false) }
            c.setOnLongClickListener {
                MaterialAlertDialogBuilder(this).setTitle("Delete $name?")
                    .setPositiveButton("Delete") { _, _ -> WbStore.delete(this, name); build(false) }
                    .setNegativeButton("Cancel", null).show()
                true
            }
            add(c)
        }
        if (age != null) add(card("＋ Save current calibration", "Name it, for example Studio or Living room.") {
            val input = EditText(this).apply { hint = "Name"; maxLines = 1; inputType = android.text.InputType.TYPE_CLASS_TEXT }
            MaterialAlertDialogBuilder(this).setTitle("Save setup").setView(input)
                .setPositiveButton("Save") { _, _ ->
                    val n = input.text.toString().trim().replace(":", "")
                    if (n.isNotEmpty()) { WbStore.saveProfile(this, n); build(false) }
                }
                .setNegativeButton("Cancel", null).show()
        })
        if (!animate) frame.content.post { for (i in 0 until frame.content.childCount) frame.content.getChildAt(i).animate().cancel(); for (i in 0 until frame.content.childCount) frame.content.getChildAt(i).apply { alpha = 1f; translationY = 0f } }
    }

    private fun calibrate(ids: Array<String>) {
        if (ids.isEmpty()) return
        WbStore.setAuto(this, false)
        startActivity(Intent(this, CalibrateActivity::class.java).putExtra("lenses", ids))
    }

    companion object {
        fun lensName(c: Context, id: String): String {
            val front = runCatching {
                (c.getSystemService(Context.CAMERA_SERVICE) as CameraManager).getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_FRONT
            }.getOrDefault(false)
            return when { front -> "Front camera"; LensStore.customName(id) != null -> LensStore.customName(id)!!; id == LensStore.main -> "Main lens"; id == LensStore.wide -> "Ultra-wide lens"; id == LensStore.tele -> "Telephoto lens"; else -> "Lens $id" }
        }
    }
}
