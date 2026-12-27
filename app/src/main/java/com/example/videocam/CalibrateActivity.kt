package com.example.videocam

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.RggbChannelVector
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import kotlin.math.abs
import kotlin.math.pow

/**
 * Calibrates white balance lens by lens. ML Kit cuts out the checker, only its neutral (white and grey)
 * patches are measured, and the colour gains are tuned until those come out neutral.
 */
class CalibrateActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var manager: CameraManager
    private lateinit var tv: TextureView
    private lateinit var guide: Guide
    private lateinit var title: android.widget.TextView
    private lateinit var hint: android.widget.TextView
    private lateinit var bar: ProgressBar
    private var lenses = arrayOf<String>()
    private var index = 0

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var request: CaptureRequest.Builder? = null
    private var surface: Surface? = null
    private var generation = 0 // callbacks from an earlier lens are ignored
    private var tries = 0

    private var gains: RggbChannelVector? = null
    private var matrix: ColorSpaceTransform? = null
    private var manual: RggbChannelVector? = null // set once tuning starts
    private var heldSince = 0L
    private var lostBoxSince = 0L
    private var steps = 0
    private var paper = false // white paper lit by the room, instead of the checker screen
    private var misses = 0
    private lateinit var chips: LinearLayout
    private lateinit var done: android.widget.TextView
    private val calibrated = HashSet<Int>()

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        lenses = intent.getStringArrayExtra("lenses") ?: emptyArray()
        index = s?.getInt("index") ?: 0

        tv = TextureView(this)
        guide = Guide(this)
        title = Ui.text(this, "", 18f, Color.WHITE, bold = true)
        hint = Ui.text(this, "", 14f, Ui.BODY, lineSpacing = 1.3f)
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = android.content.res.ColorStateList.valueOf(Ui.GOOD)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Ui.STROKE)
        }

        val preview = FrameLayout(this)
        preview.addView(tv, FrameLayout.LayoutParams(-1, -1))
        preview.addView(guide, FrameLayout.LayoutParams(-1, -1))
        done = Ui.text(this, "✓", 96f, Ui.GOOD, bold = true).apply { gravity = Gravity.CENTER; alpha = 0f }
        preview.addView(done, FrameLayout.LayoutParams(-1, -1))
        val width = resources.displayMetrics.widthPixels
        fun button(t: String, tap: () -> Unit) = Ui.text(this, t, 15f, Ui.TEXT, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(0, Ui.dp(context, 14), 0, Ui.dp(context, 14))
            background = Ui.surface(context, Ui.TILE, 24f)
            setOnClickListener { tap() }
            Ui.pressFx(this)
        }
        val buttons = LinearLayout(this)
        buttons.addView(button("Skip this lens") { next() }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = Ui.dp(this@CalibrateActivity, 12) })
        buttons.addView(button("Close") { finish() }, LinearLayout.LayoutParams(0, -2, 1f))

        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Ui.BG)
            val pad = Ui.dp(context, 16)
            setPadding(pad, pad, pad, pad)
        }
        page.addView(title)
        val target = button("") {}
        fun label() { target.text = if (paper) "Target: white paper (true room colours)  ⇄" else "Target: checker screen  ⇄" }
        label()
        target.setOnClickListener { paper = !paper; label(); close(); openLens() }
        page.addView(target, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@CalibrateActivity, 8) })
        chips = LinearLayout(this).apply { gravity = Gravity.CENTER }
        page.addView(chips, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@CalibrateActivity, 8) })
        // 3:4 like the sensor picture, but never so tall that the buttons leave the screen
        val h = minOf((width - Ui.dp(this, 32)) * 4 / 3, resources.displayMetrics.heightPixels * 52 / 100)
        page.addView(preview, LinearLayout.LayoutParams(h * 3 / 4, h).apply { topMargin = Ui.dp(this@CalibrateActivity, 12) })
        page.addView(bar, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@CalibrateActivity, 8) })
        page.addView(hint, LinearLayout.LayoutParams(-1, 0, 1f))
        page.addView(buttons, LinearLayout.LayoutParams(-1, -2))
        setContentView(page)
        Fx.stagger(page, 60)

        tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) = openLens()
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { close(); return true }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
    }

    override fun onSaveInstanceState(out: Bundle) {
        out.putInt("index", index)
        super.onSaveInstanceState(out)
    }

    override fun onResume() {
        super.onResume()
        tries = 0
        if (tv.isAvailable) openLens()
    }

    override fun onPause() {
        close()
        super.onPause()
    }

    private fun name(id: String) = WhiteBalanceActivity.lensName(this, id)

    private fun drawChips() {
        chips.removeAllViews()
        lenses.forEachIndexed { i, id ->
            val chip = Ui.text(this, (if (i in calibrated) "✓ " else "") + name(id).substringBefore(' '), 12f, if (i == index) Ui.ON_ACCENT else Ui.TEXT, bold = true).apply {
                setPadding(Ui.dp(context, 10), Ui.dp(context, 6), Ui.dp(context, 10), Ui.dp(context, 6))
                background = Ui.rounded(context, if (i == index) Ui.ACCENT else Ui.TILE, 14f)
            }
            chips.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(this@CalibrateActivity, 4) })
            if (i == index) { chip.scaleX = 0.8f; chip.scaleY = 0.8f; chip.animate().scaleX(1f).scaleY(1f).setDuration(250).start() }
        }
    }

    private fun next() {
        close()
        index++
        tries = 0
        openLens()
    }

    @SuppressLint("MissingPermission")
    private fun openLens() {
        if (device != null) return
        if (index >= lenses.size) {
            android.widget.Toast.makeText(this, "Calibration finished", android.widget.Toast.LENGTH_SHORT).show()
            return finish()
        }
        val id = lenses[index]
        title.text = "${name(id)}  (${index + 1} of ${lenses.size})"
        hint.text = if (paper) "Fill the frame with plain white paper, lit by the same light as your subject. Hold still."
            else "Fill the frame with the colour checker and hold still.\n\nThis matches the camera to that screen, not to your room light. For true room colours, switch the target to white paper."
        misses = 0
        bar.setProgress(0, true)
        drawChips()
        done.animate().alpha(0f).setDuration(200).start()
        gains = null; matrix = null; manual = null; heldSince = 0; lostBoxSince = 0; steps = 0
        val mine = ++generation
        try {
            val chars = manager.getCameraCharacteristics(id)
            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
            if (CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING !in caps) {
                hint.text = "This lens can't hold a custom white balance. Tap Skip."
                return
            }
            val sizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!.getOutputSizes(SurfaceTexture::class.java)
            val size = sizes.filter { it.width * 3 == it.height * 4 && it.width <= 1440 }.maxByOrNull { it.width } ?: sizes.first()
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(cd: CameraDevice) {
                    if (mine != generation) return cd.close()
                    device = cd
                    try {
                        val st = tv.surfaceTexture ?: return
                        st.setDefaultBufferSize(size.width, size.height)
                        val s = Surface(st)
                        surface = s
                        val b = cd.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                        b.addTarget(s)
                        // a bright screen clips easily, so expose a stop darker
                        val step = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f
                        val range = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
                        if (step > 0f && range != null) b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, (-1f / step).toInt().coerceIn(range.lower, range.upper))
                        request = b
                        @Suppress("DEPRECATION")
                        cd.createCaptureSession(listOf(s), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(cs: CameraCaptureSession) {
                                if (mine != generation) return
                                session = cs
                                repeat()
                                ui.postDelayed(::look, 500)
                            }
                            override fun onConfigureFailed(cs: CameraCaptureSession) { hint.text = "This lens didn't start. Tap Skip." }
                        }, ui)
                    } catch (e: Exception) {
                        hint.text = "This lens didn't start. Tap Skip."
                    }
                }
                override fun onDisconnected(cd: CameraDevice) { if (mine == generation) close() else cd.close() }
                override fun onError(cd: CameraDevice, error: Int) {
                    cd.close()
                    if (mine == generation) retry()
                }
            }, ui)
        } catch (e: Exception) {
            retry()
        }
    }

    /** The main screen may still be letting go of the camera, so try a few more times. */
    private fun retry() {
        close()
        if (tries++ < 4) ui.postDelayed({ if (!isFinishing && !isDestroyed && tv.isAvailable) openLens() }, 500)
        else hint.text = "Couldn't open this lens. Tap Skip."
    }

    private fun close() {
        generation++
        ui.removeCallbacksAndMessages(null)
        runCatching { session?.close() }
        runCatching { device?.close() }
        session = null; device = null; request = null
        surface?.release(); surface = null
    }

    private val results = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
            if (manual != null) return
            gains = result.get(CaptureResult.COLOR_CORRECTION_GAINS) ?: gains
            matrix = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM) ?: matrix
        }
    }

    private fun repeat() {
        val b = request ?: return
        try {
            manual?.let {
                b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
                b.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
                b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, matrix)
                b.set(CaptureRequest.COLOR_CORRECTION_GAINS, it)
            }
            session?.setRepeatingRequest(b.build(), results, ui)
        } catch (e: Exception) {
            hint.text = "The camera stopped. Tap Skip."
        }
    }

    /** Neutral pixels (linear light) plus how much of the area is neutral or strongly coloured. */
    private class Reading(val r: Double, val g: Double, val b: Double, val neutral: Double, val colour: Double)

    private fun linear(v: Int) = (v / 255.0).let { if (it <= 0.04045) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) }

    private fun read(bmp: Bitmap, area: Rect): Reading {
        var r = 0.0; var g = 0.0; var b = 0.0; var n = 0; var c = 0; var all = 0
        var bright = 0
        for (y in area.top until area.bottom step 6) for (x in area.left until area.right step 6)
            bmp.getPixel(x, y).let { bright = maxOf(bright, Color.red(it), Color.green(it), Color.blue(it)) }
        val floor = maxOf(60, bright * 45 / 100) // dim surroundings are not the target
        for (y in area.top until area.bottom step 3) for (x in area.left until area.right step 3) {
            val p = bmp.getPixel(x, y)
            val pr = Color.red(p); val pg = Color.green(p); val pb = Color.blue(p)
            val top = maxOf(pr, pg, pb)
            val chroma = if (top == 0) 0f else (top - minOf(pr, pg, pb)).toFloat() / top
            all++
            if (top > 40 && chroma > 0.45f) c++
            if (top in floor..248 && chroma < 0.22f) { r += linear(pr); g += linear(pg); b += linear(pb); n++ }
        }
        val k = n.coerceAtLeast(1)
        return Reading(r / k, g / k, b / k, n.toDouble() / all.coerceAtLeast(1), c.toDouble() / all.coerceAtLeast(1))
    }

    private fun look() {
        if (session == null || !tv.isAvailable) return
        val bmp = tv.getBitmap(360, 480) ?: return
        if (paper) {
            judge(measure(bmp, Rect(90, 140, 270, 340)))
            return
        }
        judge(cutOut(bmp)?.let { measure(bmp, it) } ?: run { guide.found(null); null })
    }

    /**
     * The checker, edge to edge: the biggest cluster of strong colours that has many different hues.
     * A curtain or wooden wall has one or two hues, so the surroundings are left out.
     */
    private fun cutOut(bmp: Bitmap): Rect? {
        val step = 8
        val cols = bmp.width / step
        val rows = bmp.height / step
        val hsv = FloatArray(3)
        val hue = IntArray(cols * rows) { -1 }
        for (y in 0 until rows) for (x in 0 until cols) {
            Color.colorToHSV(bmp.getPixel(x * step + step / 2, y * step + step / 2), hsv)
            if (hsv[1] > 0.45f && hsv[2] > 0.25f) hue[y * cols + x] = (hsv[0] / 60f).toInt() % 6
        }
        val seen = BooleanArray(cols * rows)
        var best: Rect? = null
        var bestSize = 0
        for (start in hue.indices) {
            if (hue[start] < 0 || seen[start]) continue
            val todo = ArrayDeque<Int>()
            todo.add(start)
            seen[start] = true
            val box = Rect(cols, rows, 0, 0)
            var count = 0
            var hues = 0
            while (todo.isNotEmpty()) {
                val at = todo.removeLast()
                val x = at % cols
                val y = at / cols
                count++
                hues = hues or (1 shl hue[at])
                box.set(minOf(box.left, x), minOf(box.top, y), maxOf(box.right, x + 1), maxOf(box.bottom, y + 1))
                // patches have gaps between them, so look a few cells across
                for (dy in -3..3) for (dx in -3..3) {
                    val nx = x + dx
                    val ny = y + dy
                    if (nx in 0 until cols && ny in 0 until rows) {
                        val next = ny * cols + nx
                        if (!seen[next] && hue[next] >= 0) { seen[next] = true; todo.add(next) }
                    }
                }
            }
            if (Integer.bitCount(hues) >= 4 && count > bestSize && box.width() > cols / 4 && box.height() > rows / 6) {
                bestSize = count
                best = Rect(box.left * step, box.top * step, box.right * step, box.bottom * step)
            }
        }
        return best
    }

    private fun measure(bmp: Bitmap, area: Rect): Reading? {
        guide.found(area)
        area.inset(area.width() / 50, area.height() / 50) // stay just inside the checker's edges
        return read(bmp, area).takeIf { if (paper) it.neutral > 0.6 else it.neutral > 0.06 && it.colour > 0.1 }
    }

    private fun judge(m: Reading?) {
        val now = SystemClock.elapsedRealtime()
        if (manual == null) {
            if (m == null) {
                if (heldSince != 0L && ++misses < 4) { ui.postDelayed(::look, 150); return } // one bad frame isn't a restart
                heldSince = 0
                bar.setProgress(0, true)
            } else {
                misses = 0
                if (heldSince == 0L) heldSince = now
                bar.setProgress(((now - heldSince) * 70 / 1000).toInt().coerceAtMost(70), true)
                val start = gains
                val hold = 1000L
                if (now - heldSince >= hold && start != null && matrix != null) {
                    manual = start
                    hint.text = "Calibrating, keep holding still…"
                    repeat()
                    ui.postDelayed(::look, 350)
                    return
                }
            }
            ui.postDelayed(::look, 150)
            return
        }
        if (m == null) { // checker lost while tuning: start this lens again
            if (++misses < 4) { ui.postDelayed(::look, 200); return }
            val again = index
            close(); index = again; openLens()
            return
        }
        val g = manual!!
        val red = m.g / m.r.coerceAtLeast(1e-4)
        val blue = m.g / m.b.coerceAtLeast(1e-4)
        steps++
        bar.setProgress(70 + steps * 3, true)
        if ((abs(red - 1) < 0.025 && abs(blue - 1) < 0.025) || steps >= 8) {
            if (abs(red - 1) > 0.08 || abs(blue - 1) > 0.08) {
                hint.text = "Couldn't get a neutral result. Reduce reflections, then tap Skip or Close and try again."
                return
            }
            WbStore.save(this, lenses[index], g, matrix!!)
            bar.setProgress(100, true)
            hint.text = "${name(lenses[index])} calibrated ✓"
            calibrated.add(index)
            drawChips()
            bar.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            done.scaleX = 0.3f; done.scaleY = 0.3f
            done.animate().alpha(1f).scaleX(1f).scaleY(1f).setInterpolator(android.view.animation.OvershootInterpolator()).setDuration(350).start()
            ui.postDelayed(::next, 900)
            return
        }
        var r = g.red * red.coerceIn(0.7, 1.4).pow(0.95).toFloat()
        var b = g.blue * blue.coerceIn(0.7, 1.4).pow(0.95).toFloat()
        var even = g.greenEven
        var odd = g.greenOdd
        val low = minOf(r, even, odd, b) // keep the smallest gain at 1
        r /= low; even /= low; odd /= low; b /= low
        manual = RggbChannelVector(r, even, odd, b)
        repeat()
        ui.postDelayed(::look, 350)
    }

    /** The frame to fill, turning green around what ML Kit cut out. */
    private class Guide(c: Context) : View(c) {
        private var box: RectF? = null
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3 * c.resources.displayMetrics.density }
        fun found(r: Rect?) {
            box = r?.let { RectF(it.left / 360f, it.top / 480f, it.right / 360f, it.bottom / 480f) }
            invalidate()
        }
        override fun onDraw(canvas: Canvas) {
            val l = width * 0.1f; val t = height * 0.15f; val r = width * 0.9f; val b = height * 0.85f
            val arm = width * 0.09f
            paint.color = box?.let { Ui.GOOD } ?: 0xFFFFFFFF.toInt()
            for (x in listOf(l, r)) for (y in listOf(t, b)) { // corner brackets
                canvas.drawLine(x, y, x + if (x == l) arm else -arm, y, paint)
                canvas.drawLine(x, y, x, y + if (y == t) arm else -arm, paint)
            }
            // a scan line sweeps while we look
            val phase = (SystemClock.uptimeMillis() % 1800) / 900f
            val y = t + (b - t) * (if (phase < 1) phase else 2 - phase)
            paint.alpha = 130
            canvas.drawLine(l + arm / 3, y, r - arm / 3, y, paint)
            paint.alpha = 255
            box?.let {
                paint.color = Ui.GOOD
                canvas.drawRoundRect(it.left * width, it.top * height, it.right * width, it.bottom * height, 16f, 16f, paint)
            }
            postInvalidateDelayed(32)
        }
    }
}
