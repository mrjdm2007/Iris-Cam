package com.example.videocam

import android.app.Dialog
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.TextureView
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.hypot

/**
 * "Portrait blur preview": a full page showing the live camera (540p) with green, focus-peaking style marks on
 * everything that will be blurred. Back closes it and frees everything. Memory stays flat: one input picture,
 * two output pictures and one pixel array are reused, and one face detector serves the whole page.
 */
object BlurPreviewPage {
    class Slider(val title: String, val max: Int, val value: Int, val unit: String, val set: (Int) -> Unit)

    /**
     * [eyeMode]: Eye radial blur, otherwise background blur. [strength] 0..1 = how strong the chosen blur is.
     * [alive] turns false when the camera screen is left.
     */
    fun show(
        a: MainActivity, tv: TextureView, eyeMode: Boolean, eyeStart: FloatArray, sliders: List<Slider>,
        strength: () -> Float, alive: () -> Boolean,
        /** Photo background blur: the percent the saved picture would use now. The preview then runs the photo's own blur. */
        percent: (() -> Int)? = null,
        /** Keep this the last parameter, so a trailing lambda at a call is always this one. */
        closed: () -> Unit
    ) {
        if (!tv.isAvailable || tv.width <= 0 || tv.height <= 0) return
        fun dp(v: Int) = Ui.dp(a, v)
        val short = minOf(tv.width, tv.height)
        val w = 540 * tv.width / short
        val h = 540 * tv.height / short
        val input = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val outputs = Array(2) { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) }
        val px = IntArray(w * h)
        val luma = IntArray(w * h)
        var next = 0

        val dlg = Dialog(a, android.R.style.Theme_Material_NoActionBar_Fullscreen)
        val original = AtomicBoolean(false) // true while the picture is held: show it without the green
        val mode = if (eyeMode) "Eye radial blur" else if (sliders.any { it.title == "Amount" }) "Manual blur" else "Smart blur"
        fun full(top: Int = 0) = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP).apply { topMargin = dp(top) }
        val page = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.BAR)
            fitsSystemWindows = true
        }

        // header: back, title, which effect is being previewed
        val header = LinearLayout(a).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), dp(8), dp(16), dp(8)) }
        header.addView(Ui.text(a, "", 30f, Ui.TEXT).apply {
            text = Ui.iconText(a, R.drawable.ic_ui_back, sizeDp = 28)
            gravity = Gravity.CENTER
            contentDescription = "Back"
            setOnClickListener { dlg.dismiss() }
            Ui.pressFx(this)
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        val titles = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(4), 0, 0, 0) }
        titles.addView(Ui.text(a, "Portrait blur preview", 18f, Ui.TEXT, bold = true))
        titles.addView(Ui.text(a, mode, 12f, Ui.ACCENT, bold = true))
        header.addView(titles, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        page.addView(header, full())

        // the picture: as large as fits, rounded, with a legend on top of it
        val stage = FrameLayout(a)
        val frame = FrameLayout(a).apply {
            background = Ui.surface(a, Ui.TILE, 20f, Ui.STROKE)
            clipToOutline = true
        }
        val picture = ImageView(a).apply { scaleType = ImageView.ScaleType.FIT_XY; alpha = 0f }
        frame.addView(picture, FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH))
        val note = Ui.text(a, "● Green = blurred", 12f, 0xFF5CFF7A.toInt(), bold = true).apply {
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = Ui.surface(a, 0xB3000000.toInt(), 14f)
        }
        frame.addView(note, FrameLayout.LayoutParams(Ui.WRAP, Ui.WRAP, Gravity.TOP or Gravity.START).apply { setMargins(dp(10), dp(10), 0, 0) })
        frame.addView(Ui.text(a, "Hold to see without green", 11f, Ui.TEXT).apply {
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = Ui.surface(a, 0x99000000.toInt(), 12f)
        }, FrameLayout.LayoutParams(Ui.WRAP, Ui.WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(10) })
        frame.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> original.set(true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> original.set(false)
            }
            true
        }
        stage.addView(frame, FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH, Gravity.CENTER))
        stage.addOnLayoutChangeListener { _, l, t, r, bottom, _, _, _, _ ->
            val k = minOf((r - l).toFloat() / w, (bottom - t).toFloat() / h)
            val lp = frame.layoutParams as FrameLayout.LayoutParams
            val fw = (w * k).toInt(); val fh = (h * k).toInt()
            if (fw > 0 && (lp.width != fw || lp.height != fh)) {
                lp.width = fw; lp.height = fh
                stage.post { frame.layoutParams = lp }
            }
        }
        val views = LinearLayout(a).apply { setPadding(dp(4), dp(4), dp(4), dp(4)); background = Ui.surface(a, Ui.CARD, 18f, Ui.STROKE) }
        page.addView(stage, LinearLayout.LayoutParams(Ui.MATCH, 0, 1f).apply { setMargins(dp(12), 0, dp(12), 0) })

        if (percent != null) page.addView(views, full(10).apply { setMargins(dp(12), dp(10), dp(12), 0) })

        // controls
        val panel = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(6), dp(16), dp(16))
            background = Ui.surface(a, Ui.CARD, 24f, Ui.STROKE)
        }
        val resets = ArrayList<() -> Unit>()
        sliders.forEach { s ->
            val row = LinearLayout(a).apply { gravity = Gravity.CENTER_VERTICAL }
            row.addView(Ui.text(a, s.title, 14f, Ui.TEXT, bold = true), LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
            val value = Ui.text(a, "${s.value}${s.unit}", 14f, Ui.ACCENT, bold = true)
            row.addView(value)
            panel.addView(row, full(12))
            val bar = SeekBar(a).apply {
                Fx.tint(this)
                max = s.max
                progress = s.value
                contentDescription = s.title
                setPadding(dp(16), dp(10), dp(16), dp(10))
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar?, v: Int, fromUser: Boolean) {
                        value.text = "$v${s.unit}"
                        if (fromUser) s.set(v)
                    }
                    override fun onStartTrackingTouch(bar: SeekBar?) {}
                    override fun onStopTrackingTouch(bar: SeekBar?) {}
                })
            }
            panel.addView(bar, full(2))
            if (s.title == "Amount" || s.title == "Intensity") {
                val presets = LinearLayout(a)
                listOf("Soft" to 1, "Medium" to 2, "Strong" to 3).forEach { (name, quarter) ->
                    presets.addView(Ui.text(a, name, 13f, Ui.TEXT, bold = true).apply {
                        gravity = Gravity.CENTER
                        minimumHeight = dp(40)
                        background = Ui.surface(a, Ui.TILE, 20f, Ui.STROKE)
                        setOnClickListener {
                            performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                            bar.setProgress(s.max * quarter / 4, true)
                            s.set(s.max * quarter / 4)
                        }
                        Ui.pressFx(this)
                    }, LinearLayout.LayoutParams(0, Ui.WRAP, 1f).apply { setMargins(dp(4), 0, dp(4), 0) })
                }
                panel.addView(presets, full(4))
            }
            if (s.title == "Transition") {
                val ends = LinearLayout(a)
                ends.addView(Ui.text(a, "Crisp", 11f, Ui.MUTED), LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
                ends.addView(Ui.text(a, "Gradual", 11f, Ui.MUTED))
                panel.addView(ends, full())
            }
            resets.add { bar.progress = s.value; s.set(s.value) }
        }
        val buttons = LinearLayout(a)
        fun button(label: String, fill: Int, colour: Int, action: () -> Unit) = Ui.text(a, label, 14f, colour, bold = true).apply {
            gravity = Gravity.CENTER
            minimumHeight = dp(48)
            background = Ui.surface(a, fill, 16f, Ui.STROKE)
            setOnClickListener { action() }
            Ui.pressFx(this)
        }
        buttons.addView(button("Reset", Ui.TILE, Ui.TEXT) { resets.forEach { it() } },
            LinearLayout.LayoutParams(0, Ui.WRAP, 1f).apply { rightMargin = dp(10) })
        buttons.addView(button("Done", Ui.ACCENT, Ui.ON_ACCENT) { dlg.dismiss() }, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        panel.addView(buttons, full(14))
        page.addView(panel, full(12).apply { setMargins(dp(12), dp(12), dp(12), dp(12)) })

        val ui = Handler(Looper.getMainLooper())
        val painter = Executors.newSingleThreadExecutor()
        val finder = Executors.newSingleThreadExecutor()
        val painting = AtomicBoolean(false)
        val finding = AtomicBoolean(false)
        var open = true
        var foundAt = 0L
        val eye = java.util.concurrent.atomic.AtomicReference(eyeStart)
        val subject = java.util.concurrent.atomic.AtomicReference<CutoutCache.Cutout?>(null)
        val detector = if (!eyeMode) null else FaceDetection.getClient(
            FaceDetectorOptions.Builder().setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL).build()
        )
        // the softened mask is only rebuilt when the subject or the Transition slider changes
        var softFor: CutoutCache.Cutout? = null
        var softAt = -1
        var soft: FloatArray? = null

        fun find(small: Bitmap) {
            if (detector != null) {
                val face = Tasks.await(detector.process(InputImage.fromBitmap(small, 0)), 3, TimeUnit.SECONDS)
                    .maxByOrNull { it.boundingBox.width() * it.boundingBox.height() } ?: return
                val p = face.getLandmark(FaceLandmark.LEFT_EYE)?.position
                val x = p?.x ?: face.boundingBox.exactCenterX()
                val y = p?.y ?: (face.boundingBox.top + face.boundingBox.height() * 0.4f)
                eye.set(floatArrayOf(x / small.width, y / small.height))
            } else {
                subject.set(CutoutCache.segmentSmall(small))
            }
        }

        // one byte of blur weight per pixel, kept until the eye, the subject or Transition changes
        val weights = ByteArray(w * h)
        var key = ""
        val smallW = 384
        val smallH = (384 * h / w).coerceAtLeast(2)
        val small = Bitmap.createBitmap(smallW, smallH, Bitmap.Config.ARGB_8888)
        val shrink = android.graphics.Canvas(small)
        val smooth = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
        val whole = android.graphics.Rect(0, 0, smallW, smallH)

        val marks = AtomicBoolean(true)
        val choices = ArrayList<TextView>()
        fun select(area: Boolean) {
            marks.set(area)
            choices.forEachIndexed { i, v ->
                val on = (i == 0) == area
                v.background = Ui.surface(a, if (on) Ui.ACCENT else 0, 14f)
                v.setTextColor(if (on) Ui.ON_ACCENT else Ui.TEXT)
            }
        }
        listOf("Show blurred area", "Final photo").forEachIndexed { i, name ->
            val v = Ui.text(a, name, 13f, Ui.TEXT, bold = true).apply {
                gravity = Gravity.CENTER
                minimumHeight = dp(40)
                setOnClickListener { select(i == 0) }
                Ui.pressFx(this)
            }
            choices.add(v)
            views.addView(v, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        }
        select(true)
        var usedPercent = -1

        /** Draws exactly what the photo code would do to this frame, with the blurred part tinted. False = not available yet. */
        fun paintReal(out: Bitmap): Boolean {
            if (eyeMode || percent == null) return false
            val cut = subject.get() ?: return false
            val pct = percent()
            usedPercent = pct
            if (original.get() || pct <= 0) { input.getPixels(px, 0, w, 0, 0, w, h); out.setPixels(px, 0, w, 0, 0, w, h); return true }
            val done = PhotoPortraitBlur.apply(input, pct, 1, CutoutCache.Cutout(cut.mask, cut.w, cut.h, cut.atMs, true)) ?: return false
            done.getPixels(px, 0, w, 0, 0, w, h)
            done.recycle()
            if (marks.get()) {
                val m = cut.mask.copyOf().also { if (PhotoEyeBlur.bgTransition > 0) PhotoEyeBlur.soften(it, cut.w, cut.h) }
                for (y in 0 until h) for (x in 0 until w) {
                    val k = 1f - ((m[(y * cut.h / h) * cut.w + x * cut.w / w] - 0.05f) / 0.9f).coerceIn(0f, 1f)
                    val t = (k * 56f).toInt() // a light tint that follows the softness of the edge
                    if (t <= 1) continue
                    val i = y * w + x
                    val c = px[i]
                    val keep = 256 - t
                    val r = (((c shr 16) and 255) * keep) shr 8
                    val g = (((c shr 8) and 255) * keep + 255 * t) shr 8
                    val bl = ((c and 255) * keep) shr 8
                    px[i] = -0x1000000 or (r shl 16) or (g shl 8) or bl
                }
            }
            out.setPixels(px, 0, w, 0, 0, w, h)
            return true
        }

        fun paint(out: Bitmap) {
            if (paintReal(out)) return
            input.getPixels(px, 0, w, 0, 0, w, h)
            for (i in px.indices) {
                val c = px[i]
                luma[i] = (((c shr 16) and 255) * 3 + ((c shr 8) and 255) * 6 + (c and 255)) / 10
            }
            val cut = subject.get()
            if (!eyeMode && cut != null && (cut !== softFor || PhotoEyeBlur.bgTransition != softAt)) {
                softFor = cut
                softAt = PhotoEyeBlur.bgTransition
                soft = cut.mask.copyOf().also { PhotoEyeBlur.soften(it, cut.w, cut.h) }
            }
            val mask = soft
            val e = eye.get()
            val amount = if (original.get()) 0f else strength().coerceIn(0f, 1f)
            val now = if (eyeMode) "${(e[0] * 200).toInt()},${(e[1] * 200).toInt()},${PhotoEyeBlur.eyeTransition}"
                else "${System.identityHashCode(mask)}"
            if (now != key) {
                key = now
                val m = softFor
                for (y in 0 until h) for (x in 0 until w) {
                    var k = 0f
                    if (eyeMode) k = PhotoEyeBlur.eyeWeight(hypot(x.toFloat() / w - e[0], y.toFloat() / h - e[1]))
                    else if (mask != null && m != null) k = 1f - ((mask[(y * m.h / h) * m.w + x * m.w / w] - 0.05f) / 0.9f).coerceIn(0f, 1f)
                    weights[y * w + x] = (k * 255f).toInt().toByte()
                }
            }
            if (amount > 0f) {
                // whole-number blending: 0..256 instead of 0..1
                val wash = ((0.08f + 0.17f * amount) * 256f).toInt()
                for (y in 0 until h) for (x in 0 until w) {
                    val i = y * w + x
                    val k = weights[i].toInt() and 255
                    if (k <= 5) continue
                    // focus-peaking look: bright green on edges and texture, a faint wash so plain areas still read
                    val edge = x + 1 < w && y + 1 < h && abs(luma[i] - luma[i + 1]) + abs(luma[i] - luma[i + w]) > 14
                    val t = if (edge) k + 1 else (k * wash) shr 8
                    val c = px[i]
                    val keep = 256 - t
                    val r = (((c shr 16) and 255) * keep) shr 8
                    val g = (((c shr 8) and 255) * keep + 255 * t) shr 8
                    val bl = ((c and 255) * keep) shr 8
                    px[i] = -0x1000000 or (r shl 16) or (g shl 8) or bl
                }
            }
            out.setPixels(px, 0, w, 0, 0, w, h)
        }

        val tick = object : Runnable {
            override fun run() {
                if (!open) return
                if (!alive()) { dlg.dismiss(); return }
                ui.postDelayed(this, 66L)
                if (painting.get() || !tv.isAvailable) return
                runCatching { PreviewGrab.fill(tv, input) }.onFailure { return }
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - foundAt >= (if (eyeMode) 150L else 300L) && finding.compareAndSet(false, true)) {
                    foundAt = now
                    shrink.drawBitmap(input, null, whole, smooth) // same picture object every time; free because no search is running
                    finder.execute {
                        runCatching { find(small) }
                        finding.set(false)
                    }
                }
                painting.set(true)
                val out = outputs[next]
                next = 1 - next
                painter.execute {
                    val ok = runCatching { paint(out) }.isSuccess
                    ui.post {
                        if (open && ok) {
                            picture.setImageBitmap(out)
                            if (picture.alpha == 0f) picture.animate().alpha(1f).setDuration(180).start()
                            picture.invalidate()
                            note.text = when {
                                !eyeMode && subject.get() == null -> "● Looking for the subject…"
                                percent != null && usedPercent == 0 -> "● No blur right now: no face, or the subject is too far"
                                percent != null -> if (marks.get()) "● Green = blurred · $usedPercent%" else "Final photo · blur $usedPercent%"
                                else -> "● Green = blurred"
                            }
                        }
                        painting.set(false)
                    }
                }
            }
        }

        dlg.setContentView(page)
        dlg.setOnDismissListener {
            open = false
            ui.removeCallbacks(tick)
            picture.setImageDrawable(null)
            // close the detector after any search still running on it
            finder.execute { detector?.close() }
            finder.shutdown()
            painter.shutdown()
            closed()
        }
        dlg.show()
        Ui.track(dlg)
        Ui.enter(page)
        ui.post(tick)
    }
}
