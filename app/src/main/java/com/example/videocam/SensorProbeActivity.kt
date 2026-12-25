package com.example.videocam

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.DynamicRangeProfiles
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.atan
import kotlin.math.ceil
import kotlin.math.roundToInt

private class Lens(
    val id: String,
    val name: String,
    val role: String,
    val front: Boolean,
    val logical: Boolean,
    val tiles: List<Triple<String, String, String?>>, // label, value, sub
    val features: List<Pair<String, Boolean>>,
    val weaknesses: List<String>
)

private class Scan(val device: String, val lenses: List<Lens>)


/**
 * Sensor Probe (Phone capabilities). A full-screen page that reads every camera the phone reports and
 * shows what the sensor and lens can really do, then explains each lens's weak spots in plain words.
 *
 * The camera is released while this page is open: MainActivity stops it in onPause when this Activity starts,
 * and this page only reads CameraCharacteristics (it never opens a camera device).
 * The page follows the sensor, so it works in portrait and landscape.
 */
class SensorProbeActivity : Activity() {

    // ---------- data ----------

    companion object {
        // Survives rotation, so turning the phone never rescans the cameras.
        @Volatile private var cache: Scan? = null

        private const val BG = 0xFF0F0D13.toInt()
        private const val CARD = 0xFF1C1A22.toInt()
        private const val TILE = 0xFF26232C.toInt()
        private const val STROKE = 0xFF2F2C36.toInt()
        private const val ACCENT = 0xFFD0BCFF.toInt()
        private const val TEXT = 0xFFE6E0E9.toInt()
        private const val MUTED = 0xFF9A94A3.toInt()
        private const val GOOD = 0xFF7BD88F.toInt()
        private const val WARN = 0xFFF2B866.toInt()
    }

    private val dp get() = resources.displayMetrics.density
    private fun px(v: Int) = (v * dp).roundToInt()
    private fun px(v: Float) = (v * dp).roundToInt()

    private lateinit var scroll: ScrollView
    private lateinit var content: LinearLayout
    private lateinit var subtitle: TextView

    // ---------- lifecycle ----------

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        buildFrame()
        val cached = cache
        if (cached != null) {
            render(cached)
        } else {
            showMessage("Scanning cameras…")
            Thread {
                val scan = try { scanCameras(this) } catch (e: Throwable) { null }
                if (scan != null) cache = scan
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (scan != null) render(scan) else showMessage("Could not read the camera list on this phone.")
                }
            }.start()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        Ui.immersive(this, hasFocus)
    }

    // ---------- frame (shared page chrome from Ui) ----------

    private fun buildFrame() {
        val f = Ui.screen(this, "Sensor Probe", "Phone capabilities") { finish() }
        scroll = f.scroll
        content = f.content
        subtitle = f.subtitle
    }

    private fun showMessage(msg: String) {
        content.removeAllViews()
        content.addView(text(msg, 14f, MUTED).apply { setPadding(px(4), px(24), px(4), px(24)) })
    }

    // ---------- rendering ----------

    private fun render(scan: Scan) {
        val widthDp = resources.displayMetrics.widthPixels / dp
        val cardCols = when {
            widthDp >= 1000f -> 3
            widthDp >= 640f -> 2
            else -> 1
        }
        subtitle.text = "${scan.device} · ${scan.lenses.size} camera${if (scan.lenses.size == 1) "" else "s"} found"
        content.removeAllViews()

        content.addView(text(
            "Read straight from the phone's camera driver (Camera2). Nothing here is guessed or looked up online.",
            13f, MUTED, lineSpacing = 1.3f
        ).apply { setPadding(px(4), 0, px(4), px(20)) })

        content.addView(sectionLabel("LENSES"))
        grid(content, scan.lenses.map { lensCard(it) }, cardCols, 12)

        content.addView(sectionLabel("WEAKNESSES BY LENS").apply { setPadding(px(4), px(28), px(4), px(10)) })
        content.addView(text(
            "Worked out from the numbers above. They tell you when to switch lens or change a setting.",
            13f, MUTED, lineSpacing = 1.3f
        ).apply { setPadding(px(4), 0, px(4), px(12)) })
        grid(content, scan.lenses.map { weaknessCard(it) }, cardCols, 12)

        content.addView(text(
            "A phone that bins pixels (for example 4-in-1) reports the binned size, so pixel pitch is the size of a combined pixel. " +
                "Aperture and focal length are the values the camera driver publishes.",
            11.5f, MUTED, lineSpacing = 1.3f
        ).apply { setPadding(px(4), px(24), px(4), 0) })
        scroll.scrollTo(0, 0)
    }

    /** Lays views into rows of [cols] equal columns. */
    private fun grid(parent: LinearLayout, views: List<View>, cols: Int, gapDp: Int) {
        val gap = px(gapDp)
        var i = 0
        while (i < views.size) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in 0 until cols) {
                val v = views.getOrNull(i + c)
                val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (c < cols - 1) rightMargin = gap
                }
                if (v != null) row.addView(v, lp) else row.addView(View(this), lp)
            }
            parent.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = gap
            })
            i += cols
        }
    }

    private fun lensCard(l: Lens): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), px(16), px(16), px(16))
            background = rounded(CARD, 20f, STROKE)
        }
        // Header
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val names = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        names.addView(text(l.name, 17f, TEXT, bold = true))
        names.addView(text("Camera ID ${l.id}${if (l.logical) " · switches between lenses" else ""}", 12f, MUTED).apply { setPadding(0, px(2), 0, 0) })
        head.addView(names, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(text(l.role.uppercase(), 10.5f, 0xFF381E72.toInt(), bold = true, spacing = 0.1f).apply {
            setPadding(px(10), px(5), px(10), px(5))
            background = rounded(ACCENT, 12f)
        })
        card.addView(head)

        // Spec tiles, two per row
        val tiles = l.tiles.map { specTile(it.first, it.second, it.third) }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, px(14), 0, 0) }
        grid(body, tiles, 2, 8)
        card.addView(body)

        // Feature pills
        card.addView(text("FEATURES", 10.5f, MUTED, bold = true, spacing = 0.12f).apply { setPadding(px(2), px(6), 0, px(8)) })
        card.addView(pillFlow(l.features))
        return card
    }

    private fun specTile(label: String, value: String, sub: String?): View {
        val t = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(12), px(10), px(12), px(10))
            background = rounded(TILE, 12f)
            minimumHeight = px(70)
        }
        t.addView(text(label.uppercase(), 10f, MUTED, bold = true, spacing = 0.1f))
        t.addView(text(value, 15f, TEXT, bold = true).apply { setPadding(0, px(4), 0, 0) })
        if (sub != null) t.addView(text(sub, 11f, MUTED, lineSpacing = 1.2f).apply { setPadding(0, px(2), 0, 0) })
        return t
    }

    /** Wrapping row of ✓ / ✕ pills (simple manual flow, no extra library needed). */
    private fun pillFlow(items: List<Pair<String, Boolean>>): View {
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val avail = (resources.displayMetrics.widthPixels / dp)
        val cardCols = when { avail >= 1000f -> 3; avail >= 640f -> 2; else -> 1 }
        val usable = (avail - 32 - 12 * (cardCols - 1)) / cardCols - 32 // card inner width in dp
        var row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        var used = 0f
        for ((label, on) in items) {
            val w = label.length * 7f + 40f
            if (used + w > usable && used > 0f) {
                wrap.addView(row)
                row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                used = 0f
            }
            val pill = text((if (on) "✓ " else "✕ ") + label, 12f, if (on) GOOD else MUTED).apply {
                setPadding(px(10), px(6), px(10), px(6))
                background = rounded(if (on) 0x1F7BD88F else 0x14FFFFFF, 14f, if (on) 0x557BD88F else STROKE)
            }
            row.addView(pill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = px(6); bottomMargin = px(6)
            })
            used += w + 6f
        }
        wrap.addView(row)
        return wrap
    }

    private fun weaknessCard(l: Lens): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), px(16), px(16), px(12))
            background = rounded(CARD, 20f, STROKE)
        }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(View(this).apply { background = rounded(WARN, 4f) }, LinearLayout.LayoutParams(px(8), px(8)).apply { rightMargin = px(10) })
        head.addView(text(l.name, 15f, TEXT, bold = true))
        card.addView(head)
        l.weaknesses.forEach { w ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, px(10), 0, 0) }
            row.addView(text("•", 14f, WARN).apply { setPadding(px(2), 0, px(10), 0) })
            row.addView(text(w, 13.5f, 0xFFCFC9D6.toInt(), lineSpacing = 1.35f),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            card.addView(row)
        }
        return card
    }

    // ---------- view helpers ----------

    private fun sectionLabel(t: String) = text(t, 11f, ACCENT, bold = true, spacing = 0.16f).apply { setPadding(px(4), 0, px(4), px(10)) }

    private fun text(
        t: String, sp: Float, color: Int, bold: Boolean = false, spacing: Float = 0f, lineSpacing: Float = 1f
    ) = TextView(this).apply {
        text = t
        textSize = sp
        setTextColor(color)
        if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        if (spacing != 0f) letterSpacing = spacing
        if (lineSpacing != 1f) setLineSpacing(0f, lineSpacing)
        includeFontPadding = false
    }

    private fun rounded(fill: Int, radiusDp: Float, stroke: Int? = null) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = radiusDp * dp
        if (stroke != null) setStroke(px(1), stroke)
    }

    // ---------- scanning ----------

    private fun scanCameras(ctx: Context): Scan {
        val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val ids = (mgr.cameraIdList.toList() + listOf("0", "1", "2", "3", "5")).distinct().filter { usable(mgr, it) }
        val lenses = ids.mapNotNull { id -> runCatching { probe(mgr, id) }.getOrNull() }
            .sortedWith(compareBy({ if (it.front) 1 else 0 }, { it.id.toIntOrNull() ?: 99 }))
        return Scan("${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}", lenses)
    }

    private fun usable(mgr: CameraManager, id: String): Boolean = try {
        val c = mgr.getCameraCharacteristics(id)
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        val m = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sz = m?.getOutputSizes(MediaRecorder::class.java) ?: m?.getOutputSizes(SurfaceTexture::class.java)
        caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE) && sz != null && sz.isNotEmpty()
    } catch (e: Exception) {
        false
    }

    private fun probe(mgr: CameraManager, id: String): Lens {
        val c = mgr.getCameraCharacteristics(id)
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val front = c.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_FRONT
        val logical = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)

        // Sensor
        val phys = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val pix = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val diag = phys?.let { hypot(it.width, it.height) }
        val mp = pix?.let { it.width.toLong() * it.height / 1e6 }
        val pitch = if (phys != null && pix != null && pix.width > 0) phys.width / pix.width * 1000f else null
        val fl = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull()
        val eq = if (fl != null && diag != null) fl * 43.27f / diag else null
        val fov = if (fl != null && phys != null) Math.toDegrees(2.0 * atan(phys.width / (2.0 * fl))) else null
        val apertures = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
        val ap = apertures?.minOrNull()
        val iso = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val exp = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val level = c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
        val levelName = when (level) {
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "Legacy"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "Limited"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "Full"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "Level 3"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "External"
            else -> "Unknown"
        }
        val manual = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
        val rawSize = map?.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width * it.height }
        val raw = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW) && rawSize != null
        val white = c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 0
        val bits = if (white > 0) ceil(ln(white + 1.0) / ln(2.0)).toInt() else 0
        val minFocusD = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val afModes = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
        val hasAf = minFocusD > 0f && afModes.any { it != CameraMetadata.CONTROL_AF_MODE_OFF }
        val ois = (c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: intArrayOf())
            .contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
        val eis = (c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: intArrayOf())
            .contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON)
        val flash = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        val maxVideo = map?.getOutputSizes(MediaRecorder::class.java)?.maxByOrNull { it.width * it.height }
        val highSpeed = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO)
        val ultraHdr = Build.VERSION.SDK_INT >= 34 && (map?.getOutputSizes(ImageFormat.JPEG_R)?.isNotEmpty() == true)
        val tenBit = Build.VERSION.SDK_INT >= 33 && runCatching {
            val p = c.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)?.supportedProfiles ?: emptySet<Long>()
            p.contains(DynamicRangeProfiles.HLG10) || p.contains(DynamicRangeProfiles.HDR10) || p.contains(DynamicRangeProfiles.HDR10_PLUS)
        }.getOrDefault(false)
        val faces = c.get(CameraCharacteristics.STATISTICS_INFO_MAX_FACE_COUNT) ?: 0

        // Role from the real field of view, not from the camera id.
        val role = when {
            logical -> "Auto switch"
            front -> "Front"
            eq == null -> "Back"
            eq < 18f -> "Ultra-wide"
            eq < 40f -> "Main"
            eq < 85f -> "Telephoto"
            else -> "Long tele"
        }
        val name = when {
            logical -> "All lenses"
            front -> "Selfie camera"
            eq == null -> "Back camera"
            eq < 18f -> "Ultra-wide lens"
            eq < 40f -> "Main lens"
            else -> "Telephoto lens"
        }

        fun f1(v: Float) = "%.1f".format(v)
        val sizeValue = if (phys != null) "%.2f × %.2f mm".format(phys.width, phys.height) else "Not reported"
        val typeSub = diag?.let { "1/%.2f″ type".format(16f / it) }
        val resValue = if (mp != null) "%.1f MP".format(mp) else "Not reported"
        val resSub = pix?.let { "${it.width} × ${it.height}" }
        val shutter = if (exp != null) {
            val fast = (1e9 / exp.lower).roundToInt()
            val slow = exp.upper / 1e9
            "1/$fast – ${if (slow >= 1.0) "%.0f".format(slow) else "%.2f".format(slow)} s"
        } else "Not reported"
        val closest = when {
            minFocusD <= 0f -> "Fixed focus"
            else -> { val cm = 100f / minFocusD; if (cm >= 100f) "%.1f m".format(cm / 100f) else "${cm.roundToInt()} cm" }
        }
        val stab = when { ois -> "Optical (OIS)"; eis -> "Electronic only"; else -> "None" }

        val tiles = listOf(
            Triple("Physical size", sizeValue, typeSub),
            Triple("Resolution", resValue, resSub),
            Triple("Pixel pitch", pitch?.let { "%.2f µm".format(it) } ?: "Not reported", null),
            Triple("Aperture", ap?.let { "f/" + "%.2f".format(it).trimEnd('0').trimEnd('.') } ?: "Not reported",
                if (apertures != null && apertures.size > 1) "Adjustable" else "Fixed"),
            Triple("Focal length", fl?.let { f1(it) + " mm" } ?: "Not reported",
                if (eq != null && fov != null) "${eq.roundToInt()} mm equiv. · ${fov.roundToInt()}° view" else null),
            Triple("ISO range", iso?.let { "${it.lower} – ${it.upper}" } ?: "Not reported", null),
            Triple("Shutter range", shutter, null),
            Triple("RAW support", if (raw) "Yes" else "No",
                if (raw && rawSize != null) "${rawSize.width} × ${rawSize.height}" + (if (bits > 0) " · $bits-bit" else "") else null),
            Triple("Hardware level", levelName, if (manual) "Manual ISO and shutter" else "No manual exposure"),
            Triple("Closest focus", closest, null),
            Triple("Stabilisation", stab, null),
            Triple("Biggest video", maxVideo?.let { "${it.width} × ${it.height}" } ?: "Not reported", null)
        )

        val features = listOf(
            "Manual controls" to manual,
            "RAW" to raw,
            "Autofocus" to hasAf,
            "OIS" to ois,
            "Flash" to flash,
            "Ultra HDR" to ultraHdr,
            "10-bit video" to tenBit,
            "High-speed video" to highSpeed,
            "Face detection" to (faces > 0)
        )

        // ----- weaknesses, worked out from the numbers above -----
        val w = ArrayList<String>()
        when (role) {
            "Ultra-wide" -> w.add("Wide view stretches objects at the edges and corners, and the outer part of the picture is usually softer than the centre.")
            "Telephoto", "Long tele" -> w.add("Narrow view with a small sensor behind it, so it struggles as soon as the light drops. Camera shake is also magnified.")
            "Front" -> w.add("Made for arm's length. Distant scenes look softer and it falls behind the back cameras in dim light.")
            "Main" -> w.add("The strongest lens here. What still limits it is the sensor: very bright scenes can clip and very dark ones lose shadow detail unless you use HDR or Night.")
            "Auto switch" -> w.add("Hands over between lenses as you zoom, so colour, brightness and focus can jump slightly at the switch points.")
        }
        if (pitch != null && pitch < 0.9f) w.add("Very small pixels (%.2f µm): it works best when pixels are combined, and full-resolution shots look noisier in dim light.".format(pitch))
        else if (diag != null && diag < 5.5f) w.add("Small sensor (about 1/%.1f″): noise rises quickly above ISO 800 and dynamic range is limited.".format(16f / diag))
        if (ap != null && ap >= 2.2f) w.add("Slow aperture (f/%s): it needs a longer shutter or higher ISO indoors, so night shots get noisy or blurry.".format(f1(ap)))
        if (!hasAf) w.add("Fixed focus: anything close to the lens stays soft, so keep your subject at a normal distance.")
        else if (minFocusD > 0f && 100f / minFocusD > 25f) w.add("Cannot focus closer than about ${(100f / minFocusD).roundToInt()} cm, so skip close-ups with this one.")
        if (!ois && !front) w.add("No optical stabilisation: use a faster shutter or a support for sharp photos, and video relies on electronic stabilisation, which crops the picture.")
        if (!raw) w.add("No RAW capture: photos always come out processed by the phone.")
        if (!manual) w.add("No manual ISO or shutter control on this camera.")
        if (level == CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY || level == CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED)
            w.add("$levelName hardware level: the phone exposes only part of its camera controls, so some Iris Cam features may be missing.")
        if (iso != null && iso.upper < 1600) w.add("Top ISO is only ${iso.upper}, so it cannot brighten very dark scenes.")
        if (exp != null && exp.upper < 1_000_000_000L) w.add("Longest shutter is %.2f s, which is too short for star trails or very dark scenes.".format(exp.upper / 1e9))
        if (w.isEmpty()) w.add("No clear weak spot from the data the phone reports.")

        return Lens(id, name, role, front, logical, tiles, features, w.take(5))
    }
}
