package com.example.videocam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceLandmark
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import kotlin.math.abs
import kotlin.math.hypot

/** Smart focus pull: buttons beside the focus slider for up to 3 faces, or Subject / Landscape. */
class SmartFocus(
    context: Context, root: FrameLayout, private val tv: TextureView, private val slider: View,
    private val cam: CameraController, private val cfg: () -> Config
) {
    companion object {
        const val OFF = 0; const val FACES = 1; const val SUBJECT = 2; const val AUTO = 3
        val MODES = listOf("Off", "Face - Face", "Subject - Landscape", "Detect automatically")
        val TIMES = listOf(1, 2, 3, 5)
        private const val LANDSCAPE = -2
        private const val NONE = -1
    }

    /** id >= 0 is a tracked face or the subject; box is 0..1 across the preview. */
    private class Target(val id: Int, var label: String, var x: Float, var y: Float, var w: Float, var h: Float, val face: Boolean, var thumb: Bitmap? = null) { var ex = x; var ey = y; var seen = 0L; var thumbAt = 0L }

    private val ctx = context
    private val host = root
    private val handler = Handler(Looper.getMainLooper())
    private val faces = FaceDetection.getClient(FaceDetectorOptions.Builder()
        .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE).setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL).enableTracking().setMinFaceSize(0.05f).build())
    private val person = Segmentation.getClient(SelfieSegmenterOptions.Builder()
        .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE).build())
    private val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
    private var targets = listOf<Target>()
    private var selected = NONE
    private var nextId = 0
    private var busy = false
    private var lastScan = 0L
    private var lastSeen = 0L
    private var pull: Runnable? = null
    private var shownIds = emptySet<Int>()
    private var progress: View? = null // bar on the chosen card, filled while focus travels
    private fun prefs() = ctx.getSharedPreferences("iris_ui", Context.MODE_PRIVATE)
    private var pulling = false
    private var sent = -1f
    /** Remembers how far the user's slider correction was from the estimate, per target. */
    private val correction = HashMap<Int, Float>()
    private var estimate = 0f
    private var wantTrack = false
    private var aimX = -1f
    private var aimY = -1f
    private var aimedAt = 0L
    private var lensScale = 1f
    private var shown = ""
    private var stillSince = 0L
    private var lastPose = listOf<Float>()
    private var frame: Bitmap? = null
    private var pending = listOf<Pair<Float, Float>>()

    init { root.addView(column, FrameLayout.LayoutParams(dp(72), FrameLayout.LayoutParams.WRAP_CONTENT)) }

    private fun dp(v: Int) = (v * ctx.resources.displayMetrics.density).toInt()

    /** What a monitor can tap to pull focus to. */
    fun remote() = org.json.JSONArray().also { a -> targets.forEach { a.put(org.json.JSONObject().put("id", it.id).put("label", it.label).put("on", it.id == selected)) } }
    fun pick(id: Int) { targets.firstOrNull { it.id == id }?.let { select(it) } }

    /** 2 when Android reports the phone as throttling, so face scans run half as often. */
    private var heatValue = 1L
    private var heatAt = -5000L
    private fun heat(): Long {
        val now = SystemClock.elapsedRealtime()
        if (now - heatAt >= 5000L) { heatAt = now; heatValue = readHeat() }
        return heatValue
    }
    private fun readHeat(): Long = if (android.os.Build.VERSION.SDK_INT >= 29 &&
        (ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).currentThermalStatus >= android.os.PowerManager.THERMAL_STATUS_MODERATE) 2L else 1L

    /** Called from the UI loop. */
    fun tick() {
        val mode = cfg().smartFocus
        if (mode == OFF || cam.minFocusDiopters <= 0f || !tv.isAvailable || tv.width <= 0) { reset(); return }
        // The person touched the slider or AF after a pull.
        if (selected != NONE && !pulling && wantTrack) {
            if (cam.tracking) follow()
            else { wantTrack = false; if (!cam.manualFocus) { selected = NONE; render() } else sent = cam.focusFraction }
        } else if (selected != NONE && !pulling) {
            if (!cam.manualFocus) { selected = NONE; render() }
            else if (abs(cam.focusFraction - sent) > 0.002f && estimate > 0.05f && selected >= 0) {
                sent = cam.focusFraction
                correction[selected] = (sent * cam.focusRangeDiopters / estimate).coerceIn(0.4f, 2.5f)
            }
        }
        place()
        val now = SystemClock.elapsedRealtime()
        if (busy || pulling || now - lastScan < (if (now - stillSince > 3000L) 800L else if (wantTrack) 250L else 500L) * heat()) return
        lastScan = now
        val w = 640
        val h = (w * tv.height / tv.width).coerceAtLeast(2)
        val bmp = frame?.takeIf { it.width == w && it.height == h } ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { frame = it }
        try { PreviewGrab.fill(tv, bmp) } catch (_: Throwable) { return }
        busy = true
        faces.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { found ->
                when {
                    mode == FACES -> { publishFaces(bmp, found); busy = false }
                    mode == AUTO && found.size >= 2 -> { publishFaces(bmp, found); busy = false }
                    else -> findSubject(bmp)
                }
            }
            .addOnFailureListener { busy = false }
    }

    private fun publishFaces(bmp: Bitmap, found: List<Face>) {
        if (found.size > 3) { publish(emptyList()); return }
        val now = SystemClock.elapsedRealtime()
        val free = targets.filter { it.face }.toMutableList()
        val seenNow = ArrayList<Pair<Float, Float>>()
        val list = found.filter { it.boundingBox.width() > bmp.width * 0.035f }.mapNotNull { face ->
            val bx = face.boundingBox
            val x = bx.exactCenterX() / bmp.width
            val y = bx.exactCenterY() / bmp.height
            val old = free.firstOrNull { it.id == face.trackingId }
                ?: free.minByOrNull { hypot(it.x - x, it.y - y) }?.takeIf { hypot(it.x - x, it.y - y) < 0.15f }
            if (old != null) free.remove(old)
            // a new face must show up in two scans in a row, which drops one-off false detections
            if (old == null) {
                seenNow.add(x to y)
                if (pending.none { hypot(it.first - x, it.second - y) < 0.12f }) return@mapNotNull null
            }
            Target(old?.id ?: face.trackingId ?: nextId++, "", x, y, bx.width().toFloat() / bmp.width, bx.height().toFloat() / bmp.height, true, old?.thumb).also { t ->
                val eye = face.getLandmark(FaceLandmark.LEFT_EYE) ?: face.getLandmark(FaceLandmark.RIGHT_EYE)
                t.ex = eye?.let { it.position.x / bmp.width } ?: x
                t.ey = eye?.let { it.position.y / bmp.height } ?: (y - t.h * 0.12f)
                if (old != null) { // damp detector jitter
                    t.x = (x + old.x) / 2; t.y = (y + old.y) / 2
                    t.ex = (t.ex + old.ex) / 2; t.ey = (t.ey + old.ey) / 2
                }
                t.seen = now
                t.thumbAt = old?.thumbAt ?: 0L
                if (t.thumb == null || now - t.thumbAt >= 4000L) { t.thumb = crop(bmp, bx); t.thumbAt = now }
            }
        }
        pending = seenNow
        // keep a briefly lost face (blink, turned head) so focus doesn't jump to someone else
        val held = free.filter { now - it.seen < 2000L }.take(3 - list.size)
        val all = (list + held).sortedBy { it.x }
        all.forEachIndexed { i, t ->
            t.label = when { all.size == 1 -> "Face"; i == 0 -> "Left"; i == all.size - 1 -> "Right"; else -> "Middle" }
        }
        publish(all)
    }

    private fun follow() {
        val t = targets.firstOrNull { it.id == selected } ?: return
        val now = SystemClock.elapsedRealtime()
        if (abs(t.ex - aimX) > 0.02f || abs(t.ey - aimY) > 0.02f) aim(t)
        else if (now - aimedAt > 1200L && cam.liveFocus > 0.05f) {
            // what autofocus measured on this face calibrates the estimate for the others
            estimate = dioptersFor(t)
            if (estimate > 0.05f) {
                lensScale = (cam.liveFocus / estimate).coerceIn(0.4f, 2.5f)
                correction[t.id] = lensScale
            }
        }
    }

    /** Face autofocus region on the selected person's eye. */
    private fun aim(t: Target) {
        aimX = t.ex; aimY = t.ey
        aimedAt = SystemClock.elapsedRealtime()
        cam.trackFocus(t.ex, t.ey, (t.w * 0.3f).coerceIn(0.02f, 0.08f))
        wantTrack = true
    }

    private fun findSubject(bmp: Bitmap) {
        person.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { m ->
                val buf = m.buffer.apply { rewind() }.asFloatBuffer()
                var l = m.width; var t = m.height; var r = 0; var b = 0; var n = 0
                for (y in 0 until m.height step 4) for (x in 0 until m.width step 4) {
                    if (buf.get(y * m.width + x) > 0.7f) {
                        n++; l = minOf(l, x); r = maxOf(r, x); t = minOf(t, y); b = maxOf(b, y)
                    }
                }
                if (n < m.width * m.height / 16 / 50) publish(emptyList()) else {
                    val box = Rect(l * bmp.width / m.width, t * bmp.height / m.height, (r + 1) * bmp.width / m.width, (b + 1) * bmp.height / m.height)
                    val old = targets.firstOrNull { it.id == 1_000_000 }
                    val stale = old == null || SystemClock.elapsedRealtime() - old.thumbAt >= 4000L
                    publish(listOf(
                        Target(1_000_000, "Subject", box.exactCenterX() / bmp.width, box.exactCenterY() / bmp.height,
                            box.width().toFloat() / bmp.width, box.height().toFloat() / bmp.height, false, if (stale) crop(bmp, box) else null),
                        Target(LANDSCAPE, "Landscape", 0.5f, 0.3f, 0f, 0f, false, if (stale) Bitmap.createScaledBitmap(bmp, 192, 192 * bmp.height / bmp.width, true) else null)
                    ))
                }
                busy = false
            }
            .addOnFailureListener { busy = false }
    }

    private fun crop(bmp: Bitmap, b: Rect): Bitmap? {
        val r = Rect(b)
        return if (r.intersect(0, 0, bmp.width, bmp.height)) Bitmap.createBitmap(bmp, r.left, r.top, r.width(), r.height()) else null
    }

    private fun publish(list: List<Target>) {
        if (cfg().smartFocus == OFF) return
        val now = SystemClock.elapsedRealtime()
        if (list.isEmpty()) {
            // Hold the buttons through short dropouts, then hand focus back to autofocus.
            if (now - lastSeen > 3000L) reset()
            return
        }
        lastSeen = now
        val pose = list.flatMap { listOf(it.x, it.y, it.w) }
        if (pose.size != lastPose.size || pose.indices.any { abs(pose[it] - lastPose[it]) > 0.025f }) {
            stillSince = now
            lastPose = pose
        }
        list.filter { !it.face }.forEach { t ->
            val old = targets.firstOrNull { it.id == t.id }
            if (old != null && now - old.thumbAt < 4000L) { t.thumb = old.thumb; t.thumbAt = old.thumbAt } else t.thumbAt = now
        }
        targets = list
        render()
        // Focus the first choice automatically (largest face, or the subject).
        if (prefs().getBoolean("pull_auto", true) && (selected == NONE || list.none { it.id == selected })) {
            val first = list.filter { it.face }.maxByOrNull { it.w * it.h } ?: list.first()
            select(first)
        }
    }

    private fun render() {
        val key = targets.joinToString { "${it.id}/${it.thumbAt}/${it.label}" } + selected
        if (key == shown) return
        shown = key
        column.removeAllViews()
        progress = null
        targets.forEach { t ->
            val on = t.id == selected
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(4), dp(4), dp(4), dp(4))
                background = Ui.surface(ctx, 0xE6141318.toInt(), 16f, if (on) Ui.ACCENT else 0x55FFFFFF)
                contentDescription = "Focus on ${t.label}"
                setOnClickListener { performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY); select(t) }
                Ui.pressFx(this)
            }
            box.addView(ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setImageBitmap(t.thumb)
                background = Ui.surface(ctx, Ui.TILE, 12f)
                clipToOutline = true
            }, LinearLayout.LayoutParams(dp(64), dp(48)))
            box.addView(Ui.text(ctx, t.label, 11f, if (on) Ui.ON_ACCENT else Color.WHITE, bold = true).apply {
                gravity = Gravity.CENTER
                if (on) background = Ui.surface(ctx, Ui.ACCENT, 10f)
            }, LinearLayout.LayoutParams(dp(64), LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(3) })
            if (on) {
                val bar = View(ctx).apply { setBackgroundColor(Ui.ACCENT); pivotX = 0f }
                box.addView(bar, LinearLayout.LayoutParams(dp(64), dp(3)).apply { topMargin = dp(3) })
                progress = bar
            }
            column.addView(box, LinearLayout.LayoutParams(dp(72), LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
            if (t.id !in shownIds && Themes.speed > 0f) { // only a newly found target pops in
                box.alpha = 0f; box.scaleX = 0.75f; box.scaleY = 0.75f
                box.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration((220 * Themes.speed).toLong())
                    .setInterpolator(Spring.BOUNCY).start()
            }
        }
        shownIds = targets.map { it.id }.toSet()
        column.visibility = if (targets.isEmpty()) View.GONE else View.VISIBLE
        column.bringToFront()
    }

    private val sliderAt = IntArray(2)
    private val hostAt = IntArray(2)

    /** Sit just left of the focus slider, wherever the layout has put it. */
    private fun place() {
        val s = sliderAt; val h = hostAt
        slider.getLocationInWindow(s); host.getLocationInWindow(h)
        column.x = (s[0] - h[0] - column.width - dp(6)).coerceAtLeast(0).toFloat()
        column.y = (s[1] - h[1] + (slider.height - column.height) / 2).coerceAtLeast(0).toFloat()
    }

    /** Estimated lens position in diopters from the size of the target in the picture. */
    private fun dioptersFor(t: Target): Float {
        if (t.id == LANDSCAPE) return 0f
        if (cam.focalPerSensorWidth <= 0f) return cam.liveFocus
        val f = cam.focalPerSensorWidth * cam.zoom.coerceAtLeast(1f)
        val aspect = tv.height.toFloat() / tv.width
        val d = when {
            t.face -> t.w / (f * 0.16f)                       // face box about 16 cm wide
            t.y + t.h / 2 > 0.96f -> t.w / (f * 0.48f)        // body cut off: shoulders about 48 cm
            else -> t.h * aspect / (f * 1.7f)                 // whole person about 1.7 m
        }
        return d.coerceIn(0f, cam.minFocusDiopters)
    }

    private fun select(t: Target) {
        stopPull()
        cam.cancelRack()
        wantTrack = false
        selected = t.id
        render()
        val from = if (cam.manualFocus) cam.focusFraction * cam.focusRangeDiopters else cam.liveFocus.coerceAtLeast(0f)
        estimate = dioptersFor(t)
        val to = (estimate * (correction[t.id] ?: if (t.face) lensScale else 1f)).coerceIn(0f, cam.minFocusDiopters)
        // Photo mode: no timed pull, just focus.
        if (cfg().mode == 1 && t.face) { aim(t); return }
        val ms = if (cfg().mode == 1) 1f else cfg().smartFocusSec * 1000f
        val start = SystemClock.elapsedRealtime()
        pulling = true
        cam.setFocus(from / cam.focusRangeDiopters)
        sent = cam.focusFraction
        pull = object : Runnable {
            override fun run() {
                if (!cam.manualFocus || abs(cam.focusFraction - sent) > 0.002f) { pulling = false; return } // taken over by hand
                val p = ((SystemClock.elapsedRealtime() - start) / ms).coerceIn(0f, 1f)
                val eased = when (prefs().getInt("pull_curve", 0)) { 1 -> p; 2 -> 1f - (1f - p) * (1f - p) * (1f - p); else -> p * p * (3 - 2 * p) }
                cam.setFocus((from + (to - from) * eased) / cam.focusRangeDiopters)
                progress?.scaleX = p
                sent = cam.focusFraction
                if (p < 1f) handler.postDelayed(this, 33L)
                else if (t.face) { pulling = false; aim(t) }
                else if (t.id >= 0 && !cam.recording && correction[t.id] == null) refine(t) else pulling = false
            }
        }.also { handler.post(it) }
    }

    /** Not recording: let autofocus measure the target once, then keep that distance on the slider. */
    private fun refine(t: Target) {
        cam.focusAt(t.x, if (t.face) t.y else t.y - t.h * 0.2f, true)
        pull = Runnable {
            val d = cam.liveFocus
            if (d >= 0f) {
                if (estimate > 0.05f) correction[t.id] = (d / estimate).coerceIn(0.4f, 2.5f)
                cam.setFocus(d / cam.focusRangeDiopters)
            } else cam.setFocus(sent)
            sent = cam.focusFraction
            pulling = false
        }.also { handler.postDelayed(it, 900L) }
    }

    private fun stopPull() {
        pull?.let { handler.removeCallbacks(it) }
        pull = null
        pulling = false
    }

    fun reset() {
        if (targets.isEmpty() && selected == NONE) return
        stopPull()
        val wasSelected = selected != NONE
        wantTrack = false
        selected = NONE
        targets = emptyList()
        correction.clear()
        render()
        if (wasSelected && (cam.manualFocus || cam.tracking)) cam.setAutoFocus()
    }
}
