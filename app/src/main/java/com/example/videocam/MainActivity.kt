package com.example.videocam

import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.content.ContentUris
import android.content.Context
import android.content.res.ColorStateList
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Size
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.Executors
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

class MainActivity : Activity(), CameraController.Callbacks {

    private class Readout(val box: LinearLayout, val value: TextView)

    private companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        val AMBER = 0xFFD0BCFF.toInt()
        val GREY = 0xFF9E9E9E.toInt()
        val RED = 0xFFFF5252.toInt()
        val BITRATES = listOf(20, 35, 50, 80, 100, 150, 200)
        val PULL_SECONDS = listOf(1, 2, 3, 5, 8, 12, 20)
        val TIMERS = listOf(0, 3, 5, 10)
        val ISO_STEPS = listOf(50, 100, 200, 400, 800, 1600, 3200, 6400)
        val ANTIBAND = listOf("Auto", "50 Hz", "60 Hz", "Off")
        val AUDIO = listOf("Camcorder (default)", "Microphone", "Unprocessed (raw)")
        val PEAK = listOf("Off", "Low", "Medium", "High")
        val JPEGQ = listOf(100, 97, 95, 92, 90, 85)
    }

    private lateinit var store: Store
    private lateinit var cfg: Config
    private lateinit var cam: CameraController
    // For logical camera ID 5, Camera2 reports which physical sensor is currently active.
    private var activeCalibrationLensId: String? = null

    private lateinit var root: FrameLayout
    private lateinit var transitionCover: View
    private var transitionStartedAt = 0L
    private val finishCameraTransition = Runnable {
        if (::transitionCover.isInitialized) transitionCover.visibility = View.GONE
    }
    private lateinit var tv: TextureView
    private lateinit var falseView: ImageView
    private lateinit var peakView: ImageView
    private lateinit var eyeView: EyeBoxView
    private var pendingQ14Exit = false
    private val eyeFilter = EyeKalman()
    private var eyeStable = 0
    private lateinit var dropView: TextView
    private var dropCount = 0
    private val eyeTracker by lazy { EyeTracker() }
    private var lastEyeMs = 0L
    private var lastEyeErrorMs = -60_000L

    /** Eye autofocus also looks for animals (head area) when no person is found. */
    private fun eyeAnimals(): Boolean = getSharedPreferences("iris_ui", MODE_PRIVATE).getBoolean("eye_animals", true)
    private var eyeMisses = 0
    private lateinit var falseLegend: TextView
    private lateinit var grid: GridOverlayView
    private lateinit var previewBlink: View
    private lateinit var slider: VerticalSlider
    private lateinit var zoomSlider: ZoomSlider
    private lateinit var expSlider: ZoomSlider
    private lateinit var timecode: TextView
    private lateinit var statusText: TextView
    private lateinit var warn: TextView
    private lateinit var smartIsoWarning: TextView
    private lateinit var facePortraitStatus: TextView
    private lateinit var lockText: TextView
    private lateinit var countdownText: TextView
    private lateinit var meter: ProgressBar
    private lateinit var recBtn: View
    private lateinit var thumb: ImageView
    private lateinit var focusMark: View
    private lateinit var editPanel: LinearLayout
    private lateinit var panelSizeLabel: TextView
    private lateinit var panelSizeSlider: SeekBar
    private var selectedFrame: DragFrame? = null
    private lateinit var rackPanel: LinearLayout
    private lateinit var rackTargetLabel: TextView
    private lateinit var sharedRackA: TextView
    private lateinit var sharedRackB: TextView
    private lateinit var sharedRackRun: TextView
    private lateinit var sharedRackTime: TextView
    private var rackTarget = 0
    private lateinit var toolsCol: LinearLayout
    private lateinit var modeChip: TextView
    private lateinit var zA: TextView
    private lateinit var zB: TextView
    private lateinit var eA: TextView
    private lateinit var eB: TextView
    private lateinit var aChip: TextView
    private lateinit var bChip: TextView

    private lateinit var formatChip: TextView
    private lateinit var imageChip: TextView
    private lateinit var filtersChip: TextView
    private lateinit var gridChip: TextView
    private lateinit var toolsChip: TextView
    private lateinit var afChip: TextView
    private lateinit var rackChip: TextView
    private lateinit var rackTimeChip: TextView
    private lateinit var t2x: TextView
    private lateinit var tTorch: TextView
    private lateinit var tPeak: TextView
    private lateinit var tFalse: TextView
    private lateinit var tTimer: TextView
    private lateinit var recEdge: EdgeLineView
    private lateinit var audioMeter: AudioMeterView
    private var monitor: MonitorServer? = null
    // Preserve the camera flat-profile setting while laptop monitoring is active.
    private var monitorSavedFlat: Boolean? = null
    private var tap: AudioTap? = null
    private val monitorFrameBusy = AtomicBoolean(false)
    private var monitorBmp: Bitmap? = null
    @Volatile
    private var longLeft = -1
    @Volatile
    private var lastMeterAt = 0L
    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null
    private lateinit var chipRow: HorizontalScrollView
    private lateinit var topBar: LinearLayout
    private lateinit var topRow2: FrameLayout
    private lateinit var expLabel: TextView
    private lateinit var exposureSummary: LinearLayout
    private var prevW = 0
    private var prevH = 0
    private var photoOri = -1
    private var videoOri = -1
    private val readBoxes = ArrayList<View>()
    private lateinit var zoomLabel: TextView
    private lateinit var zoomGo: TextView
    private lateinit var zoomTime: TextView
    private lateinit var zoomLink: TextView
    private lateinit var expGo: TextView
    private lateinit var expTime: TextView

    private lateinit var rMode: Readout
    private lateinit var rIso: Readout
    private lateinit var rShutter: Readout
    private lateinit var rEv: Readout
    private lateinit var rAe: Readout
    private lateinit var rWb: Readout
    private lateinit var exposureControlsChip: TextView
    private var exposureControlsExpanded = false
    private var lastLandscapeRatio = 0
    private lateinit var zoomControlsChip: TextView
    private var zoomControlsExpanded = false
    private lateinit var zoomPresetChips: List<Pair<Float, TextView>>
    private lateinit var lensSelectorChip: TextView
    private lateinit var lensOptionChips: List<Pair<String, TextView>>
    private var lensSelectorExpanded = false

    private val frames = ArrayList<DragFrame>()
    private val ui = Handler(Looper.getMainLooper())
    private var recStart = 0L
    private var falseOn = false
    private var editing = false
    private var thermal = 0
    private var batteryPct = 100
    private var rackSeconds = 3
    private var rackToB = true
    private var zoomSeconds = 5
    private var zoomToB = true
    private var zoomLinked = false
    private var expSeconds = 5
    private var expToB = true
    private var expAnim: ValueAnimator? = null
    private var expSliderManual: Boolean? = null
    private var cfgDirty = false
    // Temporary permission to exceed ISO 500; expires automatically.
    private var lastSliderHapticMs = 0L
    private var countdown = 0
    private var askedPerms = false
    private var lastClip: Uri? = null

    private val procExec = Executors.newSingleThreadExecutor()
    private val fcBusy = AtomicBoolean(false)
    private val pkBusy = AtomicBoolean(false)
    private var fcSw = 90
    private var fcSh = 160
    private var pkSw = 180
    private var pkSh = 320
    private var fcBmp = Bitmap.createBitmap(fcSh, fcSw, Bitmap.Config.ARGB_8888)
    private var fcSrc = Bitmap.createBitmap(fcSw, fcSh, Bitmap.Config.ARGB_8888)
    private var fcSrcPx = IntArray(fcSw * fcSh)
    private var fcDst = IntArray(fcSw * fcSh)
    private val fcLut = IntArray(256) { falseColor(it) }
    private var pkOut = Bitmap.createBitmap(pkSh, pkSw, Bitmap.Config.ARGB_8888)
    private var pkSrc = Bitmap.createBitmap(pkSw, pkSh, Bitmap.Config.ARGB_8888)
    private var pkSrcPx = IntArray(pkSw * pkSh)
    private var pkLum = IntArray(pkSw * pkSh)
    private var pkMask = IntArray(pkSw * pkSh)
    private var pkRes = IntArray(pkSw * pkSh)

    /** Preview copies are portrait-shaped; video is 16:9, photos are 4:3. */
    private fun rebuildSamplers() {
        if (cfg.mode == 1) {
            fcSw = 90; fcSh = 120; pkSw = 180; pkSh = 240
        } else {
            fcSw = 90; fcSh = 160; pkSw = 180; pkSh = 320
        }
        val por = isPortrait()
        fcBmp = if (por) Bitmap.createBitmap(fcSw, fcSh, Bitmap.Config.ARGB_8888)
        else Bitmap.createBitmap(fcSh, fcSw, Bitmap.Config.ARGB_8888)
        fcSrc = Bitmap.createBitmap(fcSw, fcSh, Bitmap.Config.ARGB_8888)
        fcSrcPx = IntArray(fcSw * fcSh)
        fcDst = IntArray(fcSw * fcSh)
        pkOut = if (por) Bitmap.createBitmap(pkSw, pkSh, Bitmap.Config.ARGB_8888)
        else Bitmap.createBitmap(pkSh, pkSw, Bitmap.Config.ARGB_8888)
        pkSrc = Bitmap.createBitmap(pkSw, pkSh, Bitmap.Config.ARGB_8888)
        pkSrcPx = IntArray(pkSw * pkSh)
        pkLum = IntArray(pkSw * pkSh)
        pkMask = IntArray(pkSw * pkSh)
        pkRes = IntArray(pkSw * pkSh)
        if (::falseView.isInitialized) falseView.setImageBitmap(fcBmp)
        if (::peakView.isInitialized) peakView.setImageBitmap(pkOut)
    }

    // ---------- lifecycle ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CineLut.customDir = filesDir
        pendingQ14Exit = getSharedPreferences("iris_ui", MODE_PRIVATE).getBoolean("q14_active", false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        store = Store(this)
        cfg = store.load("last") ?: Config()
        if (pendingQ14Exit) {
            // The 1.4x zoom is not kept across launches, so 1.4x mode ends with the app: put the settings back.
            val ui14 = getSharedPreferences("iris_ui", MODE_PRIVATE)
            if (ui14.contains("q14_w")) restoreQ14VideoConfig(ui14)
            ui14.edit().putBoolean("q14_active", false).apply()
        }
        // Retire looks that are no longer part of the deliberately limited Inspired/Cinematic menus.
        if (cfg.filterId !in setOf(0, 2, 3, 4, 5, 6, 7, 8, 9, 27, 28, 29, 31, 32, 33, 34, 35)) {
            cfg.filterId = 0
            cfgDirty = true
            store.save("last", cfg)
        }
        // Retire the old photo upscaling setting; saved photos keep their captured pixel dimensions.
        if (cfg.upscale) {
            cfg.upscale = false
            cfgDirty = true
        }
        val orientationPrefs = getSharedPreferences("videocam", MODE_PRIVATE)
        lastLandscapeRatio = if (cfg.portrait) {
            orientationPrefs.getInt("lastLandscapeRatio", cfg.ratio).coerceIn(0, Ratios.NAMES.lastIndex)
        } else {
            cfg.ratio.also { orientationPrefs.edit().putInt("lastLandscapeRatio", it).apply() }
        }
        applyRequestedOrientation()
        buildUi()
        rebuildSamplers()
        cam = CameraController(this, tv, cfg, store, this)
        // The 1× physical main camera is the default. Migrate the previous logical
        // multi-camera default so the lens-cycle button starts on the real 1× lens.
        if (cfg.cameraId.isBlank() || cfg.cameraId !in cam.cameraIds || cfg.cameraId == "5") {
            val defaultCamera = cam.cameraIds.firstOrNull { it == "0" }
                ?: cam.cameraIds.firstOrNull()
            if (defaultCamera != null) {
                cfg.cameraId = defaultCamera
                cfgDirty = true
                store.save("last", cfg)
            }
        }
        if (cfg.photoFormat == 3 && !cam.ultraHdrAvailable) cfg.photoFormat = 0
        if (cfg.scene == 3) cfg.scene = 0 // retire legacy multi-frame HDR setting
        // Apply the physical 1× default before advancing the schema version.
        if (cfg.ver < 1) {
            if (cfg.cameraId.isBlank() && cam.cameraIds.contains("0")) cfg.cameraId = "0"
            cfg.ver = 1
            store.save("last", cfg)
        }
        if (cfg.ver < 2) {
            cfg.bitrateMbps = 50
            cfg.stab = 2
            cfg.saveDng = false
            cfg.scene = 0
            cfg.ver = 2
            store.save("last", cfg)
        }
        if (cfg.ver < 3) {
            // Standard JPEG by default; preserve the camera capture resolution.
            cfg.photoFormat = 0
            cfg.photoW = 0
            cfg.photoH = 0
            cfg.upscale = false
            cfg.ver = 3
            store.save("last", cfg)
        }
        if (cfg.ver < 15) {
            // Workflow 497 used 1080p as the default; move that untouched default to 720p.
            if (cfg.previewP == 1080) cfg.previewP = 720
            // Preserve the previous global RGB trim for the active lens during migration.
            if (cfg.cameraId.isNotBlank() && cfg.cameraId !in cfg.rgbByLens) {
                cfg.rgbByLens[cfg.cameraId] = "${cfg.rgbRed},${cfg.rgbGreen},${cfg.rgbBlue}"
            }
            cfg.ver = 15
            cfgDirty = true
            store.save("last", cfg)
        }
        if (cfg.cameraId.isNotBlank()) {
            if (cfg.cameraId in cfg.rgbByLens) loadLensRgb(cfg.cameraId)
            else saveActiveLensRgb()
        }
        slider.onChange = { f ->
            cam.cancelRack()
            cam.setFocus(f)
            subtleSliderHaptic(slider)
            refreshUi()
        }
        zoomSlider.onInteraction = { setRackTarget(0) }
        expSlider.onInteraction = { setRackTarget(1) }
        zoomSlider.onChange = { z ->
            cam.cancelZoomPull()
            cam.setZoom(z)
            subtleSliderHaptic(zoomSlider)
        }
        expSlider.onChange = { v ->
            cancelExpPull()
            applyExposureValue(v)
        }
        setupGestures()
        refreshUi()
        registerThermal()
        root.viewTreeObserver.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                if (root.width > 0) {
                    root.viewTreeObserver.removeOnGlobalLayoutListener(this)
                    applyOrientationLayout()
                    root.post { applyPositions() }
                }
            }
        })
    }

    override fun onResume() {
        super.onResume()
        hideBars()
        if (hasPerms()) {
            cam.start()
        } else if (!askedPerms) {
            askedPerms = true
            requestPermissions(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), 1)
        } else {
            toast("Camera and microphone permissions are required")
        }
        loadLatestClip()
        updateOrientationMode()
        updateAudioTap()
        ui.post(ticker)
    }

    override fun onPause() {
        ui.removeCallbacks(ticker)
        cancelCountdown()
        cancelExpPull()
        oriListener.disable()
        stopMonitor() // release the Wi-Fi monitor server when the app leaves the foreground
        tap?.stop() // stop again after stopMonitor updates audio state; never leave mic capture running in background
        if (cfgDirty) store.save("last", cfg)
        cam.stop()
        super.onPause()
    }

    override fun onDestroy() {
        ui.removeCallbacks(finishCameraTransition)
        // Stop all producers before shutting down their worker threads. onPause handles
        // normal backgrounding; this is the final release when the Activity is destroyed.
        ui.removeCallbacks(ticker)
        ui.removeCallbacks(monitorTick)
        cancelCountdown()
        cancelExpPull()
        oriListener.disable()
        stopMonitor()
        tap?.stop()
        tap = null
        if (Build.VERSION.SDK_INT >= 29) {
            thermalListener?.let { listener ->
                (getSystemService(POWER_SERVICE) as PowerManager).removeThermalStatusListener(listener)
            }
        }
        thermalListener = null
        if (::cam.isInitialized) cam.release()
        procExec.shutdownNow()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideBars()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (event.repeatCount == 0) toggleRec()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun hasPerms() =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    @Suppress("DEPRECATION")
    private fun hideBars() {
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
    }

    // ---------- UI helpers ----------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun setT(t: TextView, s: String) {
        if (t.text.toString() != s) t.text = s
    }

    private fun setC(t: TextView, c: Int) {
        if (t.currentTextColor != c) t.setTextColor(c)
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun lp(w: Int, h: Int, g: Int, l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0) =
        FrameLayout.LayoutParams(w, h, g).apply { setMargins(l, t, r, b) }

    private fun roundBg(color: Int, radiusDp: Int, stroke: Int? = null) = GradientDrawable().apply {
        cornerRadius = dp(radiusDp).toFloat()
        setColor(color)
        stroke?.let { setStroke(dp(1), it) }
    }

    /** Material 3 surface with native Android ripple feedback. */
    private fun materialSurface(color: Int, radiusDp: Int, stroke: Int? = null, ripple: Int = 0x33D0BCFF): RippleDrawable {
        val shape = roundBg(color, radiusDp, stroke)
        return RippleDrawable(ColorStateList.valueOf(ripple), shape, null)
    }

    private fun chipBg(active: Boolean) = materialSurface(
        if (active) 0xFFD0BCFF.toInt() else 0xFF2A2830.toInt(),
        18,
        if (active) 0xFFD0BCFF.toInt() else 0xFF49454F.toInt(),
        if (active) 0x33FFFFFF else 0x33D0BCFF
    )

    private fun setActive(t: TextView, on: Boolean) {
        t.background = chipBg(on)
        t.setTextColor(if (on) 0xFF381E72.toInt() else 0xFFF3F0E8.toInt())
        t.elevation = dp(if (on) 2 else 0).toFloat()
    }

    private fun chip(text: String, onLong: (() -> Unit)? = null, onClick: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            setTextColor(0xFFF3F0E8.toInt())
            textSize = 12f
            letterSpacing = 0.015f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            setMinimumHeight(dp(36))
            setMinimumWidth(dp(40))
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = chipBg(false)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            if (onLong != null) setOnLongClickListener {
                onLong()
                true
            }
        }

    private fun readout(label: String, onClick: () -> Unit): Readout {
        val l = TextView(this).apply {
            text = label
            setTextColor(GREY)
            textSize = 9f
            gravity = Gravity.CENTER
        }
        val v = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setMinimumHeight(dp(48))
            background = materialSurface(0xFF211F26.toInt(), 14, 0xFF49454F.toInt())
            elevation = dp(1).toFloat()
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            addView(l)
            addView(v)
        }
        return Readout(box, v)
    }

    private fun row(vararg v: View): HorizontalScrollView {
        val ll = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        v.forEach {
            ll.addView(it, LinearLayout.LayoutParams(WRAP, WRAP).apply { setMargins(dp(3), 0, dp(3), 0) })
        }
        return HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(ll)
        }
    }

    private fun strip(label: TextView, vararg views: View): LinearLayout {
        val s = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = materialSurface(0xE6211F26.toInt(), 20, 0x5549454F)
            elevation = dp(3).toFloat()
            setPadding(dp(8), dp(5), dp(8), dp(5))
        }
        s.addView(label, LinearLayout.LayoutParams(dp(74), WRAP))
        views.forEach { v ->
            val params = if (v is ZoomSlider) LinearLayout.LayoutParams(dp(if (isPortrait()) 210 else 280), dp(52))
            else LinearLayout.LayoutParams(WRAP, WRAP)
            params.setMargins(dp(2), 0, dp(2), 0)
            s.addView(v, params)
        }
        return s
    }

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        setTextColor(GREY)
        textSize = 10f
        letterSpacing = 0.06f
        setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
    }

    /** Wraps a control in a draggable frame (movable in Edit layout mode) and adds it to the screen. */
    private fun drag(
        key: String, child: View, w: Int, h: Int, g: Int,
        l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0
    ): DragFrame {
        val f = DragFrame(this, key)
        f.onSelected = { selectFrameForResize(f) }
        f.addView(
            child,
            FrameLayout.LayoutParams(if (w == WRAP) WRAP else MATCH, if (h == WRAP) WRAP else MATCH)
        )
        root.addView(f, lp(w, h, g, l, t, r, b))
        frames.add(f)
        return f
    }

    private fun popup(anchor: View, items: List<Pair<String, () -> Unit>>) {
        if (items.size > 8) {
            // Long menus (Looks) open as a scrollable list so every item can be reached.
            val title = (anchor as? TextView)?.text?.toString()?.replace("▾", "")?.trim() ?: ""
            MaterialAlertDialogBuilder(this)
                .setTitle(title)
                .setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }
                .show()
            return
        }
        val pm = PopupMenu(this, anchor)
        items.forEachIndexed { i, p -> pm.menu.add(0, i, i, p.first) }
        pm.setOnMenuItemClickListener { mi ->
            items[mi.itemId].second()
            true
        }
        pm.show()
    }

    private fun choose(title: String, labels: List<String>, onPick: (Int) -> Unit) {
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setItems(labels.toTypedArray()) { _, i -> onPick(i) }
            .show()
    }

    /** Minimal monochrome shutter/video glyph used by the photo/video mode switch. */
    private class CameraModeIconDrawable(context: Context, private val photo: Boolean) : android.graphics.drawable.Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = context.resources.displayMetrics.density * 1.8f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val d = context.resources.displayMetrics.density
        override fun draw(canvas: android.graphics.Canvas) {
            val b = bounds
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            val save = canvas.save()
            canvas.translate(cx - 10f * d, cy - 10f * d)
            if (photo) {
                // Camera body + raised viewfinder + centered lens.
                val body = android.graphics.RectF(1f*d, 5f*d, 19f*d, 17f*d)
                canvas.drawRoundRect(body, 2f*d, 2f*d, paint)
                canvas.drawRoundRect(android.graphics.RectF(5f*d, 2f*d, 11f*d, 6f*d), 1f*d, 1f*d, paint)
                canvas.drawCircle(10f*d, 11f*d, 3.2f*d, paint)
            } else {
                // Camcorder body with distinct forward lens hood.
                val body = android.graphics.RectF(1f*d, 5f*d, 14f*d, 16f*d)
                canvas.drawRoundRect(body, 2f*d, 2f*d, paint)
                val lens = Path().apply {
                    moveTo(14f*d, 8f*d); lineTo(20f*d, 5f*d)
                    lineTo(20f*d, 16f*d); lineTo(14f*d, 13f*d); close()
                }
                canvas.drawPath(lens, paint)
            }
            canvas.restoreToCount(save)
        }
        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) { paint.colorFilter = colorFilter }
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
        override fun getIntrinsicWidth(): Int = (24f*d).toInt()
        override fun getIntrinsicHeight(): Int = (24f*d).toInt()
    }

    private fun fmtZoom(z: Float) = if (z == z.toInt().toFloat()) "${z.toInt()}x" else "%.1fx".format(z)

    // ---------- redesigned format and looks panels ----------

    private fun panelAction(title: String, detail: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = if (detail.isBlank()) title else "$title\n$detail"
            textSize = 13f
            setTextColor(0xFFF3F0E8.toInt())
            setPadding(dp(14), dp(11), dp(14), dp(11))
            background = materialSurface(0xFF29262F.toInt(), 14, 0x5549454F)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

    private fun showFormatPanel() {
        val photo = cfg.mode == 1
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(4))
        }
        fun add(title: String, detail: String, action: () -> Unit) {
            box.addView(panelAction(title, detail, action), LinearLayout.LayoutParams(MATCH, WRAP).apply {
                setMargins(0, 0, 0, dp(8))
            })
        }
        if (photo) {
            val size = runCatching { cam.captureSize() }.getOrNull()
            val sizeText = size?.let { "%.1f MP · %d × %d".format(it.width * it.height / 1e6, it.width, it.height) } ?: "Unavailable"
            add("PHOTO SIZE", sizeText) { pickPhotoRes() }
            val effectivePortraitBlur = if (cfg.portraitBlurPercent == 40) 50 else cfg.portraitBlurPercent
            val portraitDetail = if (cfg.portraitPhotoModeEnabled) "ON · Face-triggered blur ${effectivePortraitBlur}%" else "OFF · Auto activates at 50% when a face is detected"
            add("PORTRAIT PHOTO MODE", portraitDetail) { showPortraitPhotoModeDialog() }
            add("CAPTURE FORMAT", when {
                cam.effMode() == 2 -> "Ultra HDR · 4-frame bracket"
                cfg.photoFormat == 3 && cam.ultraHdrAvailable -> "Native Ultra HDR JPEG_R"
                cam.effMode() == 1 -> "RAW develop"
                else -> "Standard JPEG"
            }) { pickCaptureMode() }
            add("JPEG QUALITY", "${cfg.photoQuality}%") { pickQuality() }
            add("SCENE", arrayOf("Normal", "Night", "Astro")[cfg.scene.coerceIn(0, 2)]) { pickScene() }
            add("LENS", runCatching { cam.cameraLabel(cfg.cameraId) }.getOrDefault("Current lens")) { pickLens() }
        } else {
            add("RESOLUTION", resLabel()) { pickRes() }
            add("ASPECT RATIO", Ratios.NAMES[cfg.ratio.coerceIn(0, Ratios.NAMES.lastIndex)]) { pickAspectRatio() }
            add("FRAME RATE", "${cfg.fps} FPS") { pickFps() }
            add("BITRATE", "${cfg.bitrateMbps} Mbps") { pickBitrate() }
            add("CODEC", codecLabel()) { pickCodec() }
            add("LENS", runCatching { cam.cameraLabel(cfg.cameraId) }.getOrDefault("Current lens")) { pickLens() }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(if (photo) "PHOTO SETTINGS" else "VIDEO FORMAT")
            .setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showLooksDialog() {
        val groups = listOf(
            "Natural" to listOf(0),
            "Inspired" to listOf(27, 31, 29, 28),
            "Cinema LUT" to (listOf(33, 34, 35) + if (CineLut.has(CineLut.CUSTOM_ID)) listOf(CineLut.CUSTOM_ID) else emptyList()),
            "Cinematic" to listOf(2, 3, 4, 5, 6, 7, 8, 9)
        )
        val names = Look.FILTER_NAMES
        val intensity = if (cfg.mode == 1) cfg.photoFilterIntensity else cfg.filterIntensity
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(8), dp(18), dp(8)) }
        val currentLut = TextView(this).apply {
            text = "CURRENT LUT · " + names.getOrElse(cfg.filterId) { "Natural" }
            setTextColor(0xFFF3F0E8.toInt()); textSize = 12f; setPadding(0, dp(4), 0, dp(8))
        }
        groups.forEach { (title, ids) ->
            box.addView(panelAction(title, "") {
                choose(title, ids.map { (if (cfg.filterId == it) "✓ " else "") + names[it] }) { index ->
                    applyLook(ids[index])
                    currentLut.text = "CURRENT LUT · " + names.getOrElse(cfg.filterId) { "Natural" }
                }
            }, LinearLayout.LayoutParams(MATCH, WRAP).apply { setMargins(0, 0, 0, dp(8)) })
        }
        if (cfg.mode == 1) {
            val shiftDetail = if (cfg.backgroundColorShiftEnabled) {
                "ON · Hue ${cfg.backgroundHueShift}° · Saturation ${cfg.backgroundSaturation}%"
            } else "OFF · Adjust background colour without changing the subject"
            box.addView(panelAction("BACKGROUND COLOUR SHIFT", shiftDetail) {
                showBackgroundColorShiftDialog()
            }, LinearLayout.LayoutParams(MATCH, WRAP).apply { setMargins(0, dp(8), 0, dp(8)) })
            val bokehDetail = if (cfg.bokehEnhancementEnabled) "ON · Face-only · Strength ${cfg.bokehStrength}% · Glow ${cfg.bokehGlow}%" else "OFF · Auto activates with portrait mode when a face is detected"
            box.addView(panelAction("BOKEH ENHANCEMENT", bokehDetail) {
                showBokehEnhancementDialog()
            }, LinearLayout.LayoutParams(MATCH, WRAP).apply { setMargins(0, 0, 0, dp(8)) })
        }
        box.addView(panelAction("Import .cube LUT…", "Use any free 3D LUT on photos and video") { pickCube() },
            LinearLayout.LayoutParams(MATCH, WRAP).apply { setMargins(0, 0, 0, dp(8)) })
        box.addView(currentLut)
        val label = TextView(this).apply { text = "INTENSITY · " + intensity + "%"; setTextColor(0xFFF3F0E8.toInt()); textSize = 12f }
        box.addView(label)
        box.addView(SeekBar(this).apply {
            max = 100
            progress = intensity
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, value: Int, fromUser: Boolean) {
                    label.text = "INTENSITY · " + value + "%"
                    if (fromUser) {
                        if (cfg.mode == 1) cfg.photoFilterIntensity = value else cfg.filterIntensity = value
                        cfgDirty = true
                        if (cfg.mode == 0) streamChanged() else applyLive()
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }, LinearLayout.LayoutParams(MATCH, WRAP))
        val lensId = if (cfg.cameraId == "5") activeCalibrationLensId ?: "5" else cfg.cameraId
        val lensName = runCatching { cam.cameraLabel(lensId) }.getOrDefault(lensId)
        box.addView(TextView(this).apply {
            text = "RGB · $lensName"
            setTextColor(0xFFF3F0E8.toInt())
            textSize = 12f
            setPadding(0, dp(14), 0, dp(4))
        })
        fun addRgbChannel(name: String, initial: Int, setter: (Int) -> Unit) {
            val channelLabel = TextView(this).apply {
                text = "$name · $initial%"
                setTextColor(0xFFF3F0E8.toInt())
                textSize = 11f
            }
            box.addView(channelLabel, LinearLayout.LayoutParams(MATCH, WRAP))
            box.addView(SeekBar(this).apply {
                max = 200
                progress = initial.coerceIn(0, 200)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                        channelLabel.text = "$name · $value%"
                        if (fromUser) {
                            setter(value.coerceIn(0, 200))
                            saveActiveLensRgb()
                            cfgDirty = true
                            applyBwLook()
                        }
                    }
                    override fun onStartTrackingTouch(bar: SeekBar?) {}
                    override fun onStopTrackingTouch(bar: SeekBar?) {
                        store.save("last", cfg)
                        if (cfg.mode == 0) streamChanged() else applyLive()
                    }
                })
            }, LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(6) })
        }
        addRgbChannel("RED", cfg.rgbRed) { cfg.rgbRed = it }
        addRgbChannel("GREEN", cfg.rgbGreen) { cfg.rgbGreen = it }
        addRgbChannel("BLUE", cfg.rgbBlue) { cfg.rgbBlue = it }
        box.addView(TextView(this).apply {
            text = "100% is neutral · saved independently for each lens"
            setTextColor(0xFFBDB8C5.toInt())
            textSize = 10f
            setPadding(0, dp(2), 0, dp(4))
        })
        MaterialAlertDialogBuilder(this).setTitle("LOOKS")
            .setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton("Done", null).show()
    }

    private fun showPortraitPhotoModeDialog() {
        if (cfg.mode != 1 || !idle()) return
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(8), dp(18), dp(8)) }
        val note = TextView(this).apply {
            text = "Photo-only. When one or two faces are detected, tap the green prompt to enable Portrait Mode. Confirmation lasts five minutes; effects turn off when the face leaves and reactivate if they return during that period. Three or more faces never activate portrait mode. Default blur is 50%."
            setTextColor(0xFFBDB8C7.toInt()); textSize = 12f; setPadding(0, 0, 0, dp(10))
        }
        box.addView(note)
        val enabled = CheckBox(this).apply { text = "Default Portrait Photo Mode"; setTextColor(0xFFF3F0E8.toInt()); isChecked = cfg.portraitPhotoModeEnabled }
        box.addView(enabled)
        val amountLabel = TextView(this).apply { text = if (cfg.portraitBlurPercent == 40) "BACKGROUND BLUR · AUTO" else "BACKGROUND BLUR · MANUAL ${cfg.portraitBlurPercent}%"; setTextColor(0xFFF3F0E8.toInt()); textSize = 12f; setPadding(0, dp(10), 0, 0) }
        box.addView(amountLabel)
        val amount = SeekBar(this).apply { max = 200; progress = cfg.portraitBlurPercent.coerceIn(0,200) }
        box.addView(amount, LinearLayout.LayoutParams(MATCH, WRAP))
        enabled.setOnCheckedChangeListener { _, checked -> cfg.portraitPhotoModeEnabled = checked; cfgDirty = true; amount.isEnabled = checked }
        amount.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, value: Int, fromUser: Boolean) {
                cfg.portraitBlurPercent = value; cfgDirty = true; amountLabel.text = if (value == 40) "BACKGROUND BLUR · AUTO" else "BACKGROUND BLUR · MANUAL $value%"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        amount.isEnabled = enabled.isChecked
        MaterialAlertDialogBuilder(this).setTitle("PORTRAIT PHOTO MODE").setView(box).setNegativeButton("Done", null).show()
    }

    private fun showBokehEnhancementDialog() {
        if (cfg.mode != 1 || !idle()) return
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(8))
        }
        val note = TextView(this).apply {
            text = "Photo-only. Bokeh Enhancement follows the confirmed one/two-face Portrait Mode window. It uses the selected strength, glow and aperture settings, and enhances existing background highlights rather than creating optical bokeh from nothing. Default strength is 25%."
            setTextColor(0xFFBDB8C7.toInt()); textSize = 12f; setPadding(0, 0, 0, dp(10))
        }
        box.addView(note)
        val enabled = CheckBox(this).apply {
            text = "Default Bokeh Enhancement"
            setTextColor(0xFFF3F0E8.toInt())
            isChecked = cfg.bokehEnhancementEnabled
        }
        box.addView(enabled)
        fun addSlider(title: String, initial: Int, onChange: (Int) -> Unit): SeekBar {
            val label = TextView(this).apply {
                text = "$title · $initial%"
                setTextColor(0xFFF3F0E8.toInt()); textSize = 12f; setPadding(0, dp(10), 0, 0)
            }
            box.addView(label)
            val seek = SeekBar(this).apply { max = 100; progress = initial }
            seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, value: Int, fromUser: Boolean) {
                    label.text = "$title · $value%"
                    if (fromUser) onChange(value)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
            box.addView(seek, LinearLayout.LayoutParams(MATCH, WRAP))
            return seek
        }
        val strength = addSlider("BOKEH STRENGTH", cfg.bokehStrength) { cfg.bokehStrength = it; cfgDirty = true }
        val glow = addSlider("GLOW", cfg.bokehGlow) { cfg.bokehGlow = it; cfgDirty = true }
        val shapeNames = listOf("Circular", "Oval", "Polygon", "Swirl")
        val shape = TextView(this).apply {
            text = "BOKEH SHAPE · ${shapeNames[cfg.bokehShape.coerceIn(0, 3)]}"
            setTextColor(0xFFF3F0E8.toInt()); textSize = 12f; setPadding(0, dp(12), 0, dp(6))
        }
        box.addView(shape)
        box.addView(panelAction("CHOOSE SHAPE", "Select the highlight aperture style") {
            choose("Bokeh shape", shapeNames) {
                cfg.bokehShape = it
                cfgDirty = true
                shape.text = "BOKEH SHAPE · ${shapeNames[it]}"
            }
        })
        enabled.setOnCheckedChangeListener { _, checked ->
            cfg.bokehEnhancementEnabled = checked
            cfgDirty = true
            strength.isEnabled = checked
            glow.isEnabled = checked
        }
        strength.isEnabled = enabled.isChecked
        glow.isEnabled = enabled.isChecked
        MaterialAlertDialogBuilder(this).setTitle("BOKEH ENHANCEMENT").setView(box).setNegativeButton("Done", null).show()
    }

    private fun showBackgroundColorShiftDialog() {
        if (cfg.mode != 1 || !idle()) return

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(8))
        }
        val note = TextView(this).apply {
            text = "The original subject colours are protected. These controls affect the background of saved photos only."
            setTextColor(0xFFBDB8C7.toInt())
            textSize = 12f
            setPadding(0, 0, 0, dp(10))
        }
        box.addView(note)

        val enabled = CheckBox(this).apply {
            text = "Enable Background Colour Shift"
            setTextColor(0xFFF3F0E8.toInt())
            isChecked = cfg.backgroundColorShiftEnabled
        }
        box.addView(enabled)

        fun addLabel(text: String): TextView = TextView(this).apply {
            this.text = text
            setTextColor(0xFFF3F0E8.toInt())
            textSize = 12f
            setPadding(0, dp(10), 0, 0)
        }

        val hueLabel = addLabel("BACKGROUND HUE · ${cfg.backgroundHueShift}°")
        val hueSeek = SeekBar(this).apply {
            max = 360
            progress = (cfg.backgroundHueShift + 180).coerceIn(0, 360)
        }
        box.addView(hueLabel)
        box.addView(hueSeek, LinearLayout.LayoutParams(MATCH, WRAP))

        val satLabel = addLabel("BACKGROUND SATURATION · ${cfg.backgroundSaturation}%")
        val satSeek = SeekBar(this).apply {
            max = 200
            progress = cfg.backgroundSaturation.coerceIn(0, 200)
        }
        box.addView(satLabel)
        box.addView(satSeek, LinearLayout.LayoutParams(MATCH, WRAP))

        val tempLabel = addLabel("BACKGROUND TEMPERATURE · ${cfg.backgroundTemperature}")
        val tempSeek = SeekBar(this).apply {
            max = 200
            progress = (cfg.backgroundTemperature + 100).coerceIn(0, 200)
        }
        box.addView(tempLabel)
        box.addView(tempSeek, LinearLayout.LayoutParams(MATCH, WRAP))

        fun updateEnabled() {
            val on = enabled.isChecked
            hueSeek.isEnabled = on
            satSeek.isEnabled = on
            tempSeek.isEnabled = on
        }
        enabled.setOnCheckedChangeListener { _, checked ->
            cfg.backgroundColorShiftEnabled = checked
            cfgDirty = true
            updateEnabled()
            if (cfg.photoFormat == 3) streamChanged() else applyLive()
        }

        hueSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, value: Int, fromUser: Boolean) {
                val v = value - 180
                hueLabel.text = "BACKGROUND HUE · ${if (v > 0) "+" else ""}${v}°"
                cfg.backgroundHueShift = v; cfgDirty = true
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        satSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, value: Int, fromUser: Boolean) {
                satLabel.text = "BACKGROUND SATURATION · ${value}%"
                cfg.backgroundSaturation = value; cfgDirty = true
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        tempSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, value: Int, fromUser: Boolean) {
                val v = value - 100
                tempLabel.text = "BACKGROUND TEMPERATURE · ${if (v > 0) "+" else ""}${v}"
                cfg.backgroundTemperature = v; cfgDirty = true
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        val presets = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
        }
        val natural = panelAction("NATURAL", "Gentle shift") {
            hueSeek.progress = 204
            satSeek.progress = 115
            tempSeek.progress = 104
            enabled.isChecked = true
        }
        val creative = panelAction("CREATIVE", "Stronger colour") {
            hueSeek.progress = 270
            satSeek.progress = 145
            tempSeek.progress = 92
            enabled.isChecked = true
        }
        presets.addView(natural, LinearLayout.LayoutParams(0, WRAP, 1f).apply { setMargins(0, dp(8), dp(4), 0) })
        presets.addView(creative, LinearLayout.LayoutParams(0, WRAP, 1f).apply { setMargins(dp(4), dp(8), 0, 0) })
        box.addView(presets)
        updateEnabled()

        MaterialAlertDialogBuilder(this)
            .setTitle("BACKGROUND COLOUR SHIFT")
            .setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton("Done", null)
            .show()
    }

    private val reqCube = 7301

    private fun pickCube() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            startActivityForResult(i, reqCube)
        } catch (_: Exception) {
            toast("No file picker available")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != reqCube || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        Thread {
            val ok = try {
                val text = contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
                text != null && CineLut.importCube(text)
            } catch (_: Throwable) {
                false
            }
            runOnUiThread {
                if (ok) {
                    applyLook(CineLut.CUSTOM_ID)
                    toast("LUT imported")
                } else {
                    toast("That file isn't a usable 3D .cube LUT")
                }
            }
        }.start()
    }

    /** Looks are off while Portrait video is on. */
    private fun lookLocked(): Boolean {
        if (cfg.portraitVideo && cfg.mode == 0) {
            toast("Looks are off while Portrait video is on")
            return true
        }
        return false
    }

    private fun applyLook(id: Int) {
        if (!idle() || lookLocked()) return
        cfg.filterId = id
        cfg.bw = id == 1
        cfg.blue = false
        cfg.glow = false
        cfg.photoLook = 0
        cfg.flat = false
        cfgDirty = true
        store.save("last", cfg) // the last look is remembered
        if (cfg.mode == 0) streamChanged() else applyLive()
        toast("${Look.FILTER_NAMES[id]} selected")
    }

    private fun toggleExposureControls() {
        if (!exposureControlsExpanded && zoomControlsExpanded) toggleZoomControls()
        exposureControlsExpanded = !exposureControlsExpanded
        exposureControlsChip.text = if (exposureControlsExpanded) "••• ◂" else "•••"
        setActive(exposureControlsChip, exposureControlsExpanded)
        val controls = listOf(rEv.box, rWb.box, rAe.box)
        if (exposureControlsExpanded) {
            controls.forEach { view ->
                view.animate().cancel()
                view.visibility = View.VISIBLE
                view.alpha = 0f
                view.translationX = -dp(18).toFloat()
                view.animate().alpha(1f).translationX(0f).setDuration(180L).start()
            }
        } else {
            controls.forEach { view ->
                view.animate().cancel()
                view.animate().alpha(0f).translationX(-dp(18).toFloat()).setDuration(140L)
                    .withEndAction {
                        view.visibility = View.GONE
                        view.alpha = 1f
                        view.translationX = 0f
                    }.start()
            }
        }
    }

    private fun toggleZoomControls() {
        if (!zoomControlsExpanded && exposureControlsExpanded) toggleExposureControls()
        zoomControlsExpanded = !zoomControlsExpanded
        zoomControlsChip.text = rackIndicator(if (zoomControlsExpanded) fmtZoom(cam.zoom) else "ZOOM", rackTarget == 0)
        setActive(zoomControlsChip, false)
        zoomPresetChips.forEach { (value, chip) ->
            chip.animate().cancel()
            val supported = value >= cam.zoomRange.lower - 0.01f && value <= cam.zoomHi() + 0.01f
            if (zoomControlsExpanded && cfg.mode == 0 && supported) {
                chip.visibility = View.VISIBLE
                chip.alpha = 0f
                chip.translationX = -dp(16).toFloat()
                chip.animate().alpha(1f).translationX(0f).setDuration(180L).start()
            } else {
                chip.animate().alpha(0f).translationX(-dp(16).toFloat()).setDuration(140L)
                    .withEndAction { chip.visibility = View.GONE; chip.alpha = 1f; chip.translationX = 0f }.start()
            }
        }
        (listOf(zA, zB, zoomGo, zoomTime, zoomLink)).forEach { view ->
            view.animate().cancel()
            if (zoomControlsExpanded && cfg.mode == 0) {
                view.visibility = View.VISIBLE
                view.alpha = 0f
                view.translationX = -dp(16).toFloat()
                view.animate().alpha(1f).translationX(0f).setDuration(180L).start()
            } else {
                view.animate().alpha(0f).translationX(-dp(16).toFloat()).setDuration(140L)
                    .withEndAction { view.visibility = View.GONE; view.alpha = 1f; view.translationX = 0f }.start()
            }
        }
    }

    // ---------- UI building ----------

    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        root.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, orr, ob ->
            if (r - l != orr - ol || b - t != ob - ot) root.post { relayoutPreview() }
        }
        tv = TextureView(this)
        root.addView(tv, lp(MATCH, MATCH, Gravity.CENTER))
        tv.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (::cam.isInitialized) cam.refreshTransform()
        }
        falseView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_XY
            setImageBitmap(fcBmp)
            visibility = View.GONE
        }
        root.addView(falseView, lp(MATCH, MATCH, Gravity.CENTER))
        peakView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_XY
            setImageBitmap(pkOut)
            visibility = View.GONE
        }
        root.addView(peakView, lp(MATCH, MATCH, Gravity.CENTER))
        grid = GridOverlayView(this)
        root.addView(grid, lp(MATCH, MATCH, Gravity.CENTER))
        eyeView = EyeBoxView(this)
        root.addView(eyeView, lp(MATCH, MATCH, Gravity.CENTER))
        dropView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                setColor(0xE6B3261E.toInt())
                cornerRadius = dp(14).toFloat()
            }
            visibility = View.GONE
            elevation = dp(6).toFloat()
        }
        root.addView(dropView, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(110)
        })
        // Brief dark dip confirms the instant the captured image is fully received.
        // This layer matches the preview bounds and stays underneath all controls.
        previewBlink = View(this).apply {
            setBackgroundColor(Color.BLACK)
            alpha = 0f
            visibility = View.GONE
            isClickable = false
            isFocusable = false
        }
        root.addView(previewBlink, lp(MATCH, MATCH, Gravity.CENTER))

        falseLegend = TextView(this).apply {
            text = "FALSE COLOUR   purple <2%   blue shadows   green mid-grey   pink skin   yellow 90%+   red clipped"
            setTextColor(0xFFF3F0E8.toInt())
            textSize = 10f
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = materialSurface(0xE6211F26.toInt(), 14, 0x66494D55)
            elevation = dp(3).toFloat()
            visibility = View.GONE
        }
        root.addView(falseLegend, lp(WRAP, WRAP, Gravity.TOP or Gravity.CENTER_HORIZONTAL, 0, dp(48), 0, 0))

        // ----- top bar: timecode, level meter, format + menus, storage/battery -----
        timecode = TextView(this).apply {
            setTextColor(GREY)
            textSize = 15f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            text = "STBY"
        }
        meter = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        formatChip = chip("FORMAT ▾") { showFormatPanel() }
        imageChip = chip("IMAGE \u25BE") { popup(imageChip, imageItems()) }
        filtersChip = chip("LOOKS ▾") { showLooksDialog() }
        gridChip = chip("GRID \u25BE") { popup(gridChip, gridItems()) }
        toolsChip = chip("TOOLS \u25BE") { popup(toolsChip, toolsItems()) }
        statusText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 11f
            setTypeface(Typeface.MONOSPACE, Typeface.NORMAL)
            gravity = Gravity.END
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(0xD91D1B20.toInt())
                cornerRadii = floatArrayOf(0f, 0f, 0f, 0f, dp(22).toFloat(), dp(22).toFloat(), dp(22).toFloat(), dp(22).toFloat())
                setStroke(dp(1), 0x5549454F)
            }
            elevation = dp(4).toFloat()
            setPadding(dp(12), dp(6), dp(12), dp(10))
        }
        top.addView(timecode, LinearLayout.LayoutParams(dp(112), WRAP))
        top.addView(meter, LinearLayout.LayoutParams(dp(70), dp(8)).apply { setMargins(0, 0, dp(8), 0) })
        chipRow = row(formatChip, imageChip, filtersChip, gridChip, toolsChip)
        top.addView(chipRow, LinearLayout.LayoutParams(0, WRAP, 1f))
        top.addView(statusText, LinearLayout.LayoutParams(WRAP, WRAP).apply { setMargins(dp(8), 0, 0, 0) })
        topBar = top
        root.addView(top, lp(MATCH, WRAP, Gravity.TOP))
        topRow2 = FrameLayout(this).apply {
            visibility = View.GONE
            setPadding(dp(8), 0, dp(8), 0)
        }
        root.addView(topRow2, lp(MATCH, WRAP, Gravity.TOP, 0, dp(44), 0, 0))

        warn = TextView(this).apply {
            setTextColor(RED)
            textSize = 13f
            setShadowLayer(4f, 0f, 0f, Color.BLACK)
            visibility = View.GONE
        }
        root.addView(warn, lp(WRAP, WRAP, Gravity.TOP or Gravity.START, dp(14), dp(50), 0, 0))
        smartIsoWarning = TextView(this).apply {
            text = "Surroundings too dark, increasing ISO above 500."
            setTextColor(RED)
            textSize = 11f
            setShadowLayer(3f, 0f, 0f, Color.BLACK)
            visibility = View.GONE
        }
        drag("smartIsoWarning", smartIsoWarning, WRAP, WRAP, Gravity.TOP or Gravity.START, dp(14), dp(94))
        facePortraitStatus = TextView(this).apply {
            text = "Face detected — Tap to enable Portrait Mode."
            setTextColor(Color.rgb(76, 220, 120))
            textSize = 12f
            setShadowLayer(3f, 0f, 0f, Color.BLACK)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(6), dp(10), dp(6))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (cfg.mode == 1 && cam.liveFaceCount in 1..2 && !cam.hasValidAutoPortraitConfirmation()) {
                    cam.confirmAutoPortraitForFiveMinutes()
                    updateSmartIsoWarning()
                }
            }
            visibility = View.GONE
        }
        drag("facePortraitStatus", facePortraitStatus, WRAP, WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, dp(16), 0, dp(16), dp(28))
        lockText = TextView(this).apply {
            setTextColor(AMBER)
            textSize = 13f
            setShadowLayer(4f, 0f, 0f, Color.BLACK)
        }
        root.addView(lockText, lp(WRAP, WRAP, Gravity.TOP or Gravity.START, dp(14), dp(72), 0, 0))

        // ----- left tool strip -----
        t2x = chip(if (quick14()) "1.4x" else "2x") {
            cam.cancelZoomPull()
            if (quick14()) toggleQuick14() else cam.setZoom(if (cam.zoom >= 1.9f) 1f else 2f)
        }
        tTorch = chip("\u26A1") { if (cfg.mode == 1) cycleFlash() else cam.toggleTorch() }
        tTorch.textSize = 18f
        tPeak = chip("PEAK") {
            cfg.peak = if (cfg.peak == 0) 2 else 0
            applyLive()
        }
        tFalse = chip("FALSE") {
            if (cam.recording) {
                toast("False colour is preview-only")
            } else {
                falseOn = !falseOn
                refreshUi()
            }
        }
        tTimer = chip("") {
            cfg.timer = TIMERS[(TIMERS.indexOf(cfg.timer) + 1) % TIMERS.size]
            applyLive()
        }
        toolsCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        listOf(t2x, tPeak, tFalse, tTorch, tTimer).forEachIndexed { index, item ->
            item.maxLines = 1
            if (item !== tTorch) item.textSize = 11f
            item.setPadding(dp(4), dp(6), dp(4), dp(6))
            val key = listOf("tool2x", "toolPeak", "toolFalse", "toolTorch", "toolTimer")[index]
            drag(key, item, dp(70), WRAP, Gravity.START or Gravity.CENTER_VERTICAL, dp(8), dp(20 + index * 58), 0, 0)
        }

        // ----- focus slider + focus tools (right) -----
        slider = VerticalSlider(this)
        drag("focusSlider", slider, dp(56), MATCH, Gravity.END, 0, dp(56), dp(10), dp(14))

        afChip = chip("AF") {
            // AF/MF is a direct toggle. In MF, the focus slider and pull-focus
            // controls become available; the slider itself stays on screen.
            if (cam.manualFocus) {
                cam.setAutoFocus()
            } else {
                cam.setFocus(slider.fraction)
            }
            refreshUi()
        }
        aChip = chip("Set A") {
            slider.markA = slider.fraction
            slider.invalidate()
        }
        bChip = chip("Set B") {
            slider.markB = slider.fraction
            slider.invalidate()
        }
        rackChip = chip("") { doRack() }
        rackTimeChip = chip("") {
            rackSeconds = PULL_SECONDS[(PULL_SECONDS.indexOf(rackSeconds) + 1) % PULL_SECONDS.size]
            refreshUi()
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        listOf(afChip, aChip, bChip, rackChip, rackTimeChip).forEach {
            col.addView(it, LinearLayout.LayoutParams(dp(78), WRAP).apply { setMargins(0, dp(3), 0, dp(3)) })
        }
        drag("focusTools", col, WRAP, WRAP, Gravity.END or Gravity.TOP, 0, dp(56), dp(76), 0)

        // ----- bottom stack: readouts + zoom pull + exposure pull -----
        rMode = readout("AUTO") {
            if (cfg.mode == 1) {
                choose("Photo exposure mode", listOf("AUTO", "SMART", "MANUAL")) { selected ->
                    if (selected == 1 && !cam.smartIsoSupported) {
                        toast("Smart mode needs manual sensor exposure support on this lens")
                    } else {
                        cfg.photoExposureMode = selected
                        cfgDirty = true
                        cam.clearAeLock()
                        applyLive()
                    }
                }
            } else {
                cfg.manualExposure = !cfg.manualExposure
                cam.clearAeLock()
                applyLive()
            }
        }
        rIso = readout("ISO") { if (manualExposureActive()) pickIso() else toast("Switch to MANUAL to edit ISO") }
        rShutter = readout("SHUTTER") { if (manualExposureActive()) pickShutter() else toast("Switch to MANUAL to edit shutter speed") }
        rEv = readout("EV") { pickEv() }
        rAe = readout("AE LOCK") { cam.toggleAeLock() }
        rWb = readout("WB") { cam.toggleAwbLock() }
        exposureControlsChip = chip("•••") { toggleExposureControls() }
        val readRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        listOf(rEv.box, rWb.box, rAe.box).forEach { view ->
            readBoxes.add(view)
            readRow.addView(view, LinearLayout.LayoutParams(WRAP, WRAP).apply { setMargins(dp(3), 0, dp(3), dp(3)) })
        }
        listOf(rEv.box, rWb.box, rAe.box).forEach { it.visibility = View.GONE }
        val readScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(readRow, ViewGroup.LayoutParams(WRAP, WRAP))
        }

        zoomSlider = ZoomSlider(this)
        zoomLabel = label("")
        zA = chip("A") {
            zoomSlider.markA = cam.zoom
            zoomSlider.invalidate()
        }
        zB = chip("B") {
            zoomSlider.markB = cam.zoom
            zoomSlider.invalidate()
        }
        zoomGo = chip("") { doZoomPull() }
        zoomTime = chip("") {
            zoomSeconds = PULL_SECONDS[(PULL_SECONDS.indexOf(zoomSeconds) + 1) % PULL_SECONDS.size]
            refreshUi()
        }
        zoomLink = chip("+FOCUS") {
            zoomLinked = !zoomLinked
            refreshUi()
        }
        lensSelectorChip = chip("1×") { cyclePhysicalLens() }
        lensOptionChips = emptyList()
        zoomControlsChip = chip("•••") { }
        zoomPresetChips = emptyList()
        zoomLabel.visibility = View.GONE
        zoomControlsChip.visibility = View.GONE
        // The single lens button cycles only the three physical rear lenses.
        val zoomStrip = strip(lensSelectorChip, zoomSlider)

        expSlider = ZoomSlider(this)
        expLabel = label("EXPOSURE")
        eA = chip("A") {
            expSlider.markA = expSlider.zoom
            expSlider.invalidate()
        }
        eB = chip("B") {
            expSlider.markB = expSlider.zoom
            expSlider.invalidate()
        }
        expGo = chip("") { doExpPull() }
        expTime = chip("") {
            expSeconds = PULL_SECONDS[(PULL_SECONDS.indexOf(expSeconds) + 1) % PULL_SECONDS.size]
            refreshUi()
        }
        expLabel.setOnClickListener { setRackTarget(1) }
        val expStrip = strip(expLabel, expSlider)

        exposureSummary = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = materialSurface(0xE6211F26.toInt(), 18, 0x5549454F)
            setPadding(dp(8), dp(5), dp(8), dp(5))
            listOf(exposureControlsChip, rMode.box, rIso.box, rShutter.box).forEach { item ->
                addView(item, LinearLayout.LayoutParams(WRAP, WRAP).apply { setMargins(dp(3), dp(2), dp(3), dp(2)) })
            }
        }
        val readouts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(exposureSummary, LinearLayout.LayoutParams(WRAP, WRAP).apply { setMargins(dp(3), 0, dp(3), dp(4)) })
            addView(readScroll, LinearLayout.LayoutParams(WRAP, WRAP))
        }
        drag("readouts", readouts, WRAP, WRAP, Gravity.START or Gravity.BOTTOM, dp(76), 0, 0, dp(132))
        drag("zoomPanel", zoomStrip, WRAP, WRAP, Gravity.START or Gravity.BOTTOM, dp(76), 0, 0, dp(78))
        drag("exposurePanel", expStrip, WRAP, WRAP, Gravity.START or Gravity.BOTTOM, dp(76), 0, 0, dp(8))

        rackTargetLabel = TextView(this).apply { text = "ZOOM"; gravity = Gravity.CENTER; textSize = 10f; setTextColor(0xFFF3F0E8.toInt()) }
        sharedRackA = chip("A") { setSharedRackMark(true) }
        sharedRackB = chip("B") { setSharedRackMark(false) }
        sharedRackRun = chip("▶") { if (rackTarget == 0) doZoomPull() else doExpPull() }
        sharedRackTime = chip("3s") { rackSeconds = PULL_SECONDS[(PULL_SECONDS.indexOf(rackSeconds) + 1) % PULL_SECONDS.size]; sharedRackTime.text = rackSeconds.toString() + "s"; refreshUi() }
        val rackRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            addView(sharedRackA, LinearLayout.LayoutParams(dp(38), dp(34)).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })
            addView(sharedRackB, LinearLayout.LayoutParams(dp(38), dp(34)).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })
        }
        val rackRow2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            addView(sharedRackRun, LinearLayout.LayoutParams(dp(38), dp(34)).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })
            addView(sharedRackTime, LinearLayout.LayoutParams(dp(38), dp(34)).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })
        }
        rackPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            background = materialSurface(0xE6211F26.toInt(), 12, 0x5549454F); elevation = dp(3).toFloat()
            addView(rackTargetLabel, LinearLayout.LayoutParams(MATCH, dp(22))); addView(rackRow1); addView(rackRow2)
        }
        drag("rackPanel", rackPanel, dp(92), dp(104), Gravity.END or Gravity.BOTTOM, 0, 0, dp(240), dp(8))
        setRackTarget(0)

        // ----- record, thumbnail -----
        recBtn = View(this)
        recBtn.setOnClickListener { shutterHaptic(recBtn); toggleRec() }
        setRecLook(false)
        drag("rec", recBtn, dp(64), dp(64), Gravity.END or Gravity.BOTTOM, 0, 0, dp(88), dp(16))

        thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(0x99000000.toInt())
                setStroke(dp(2), Color.WHITE)
            }
            outlineProvider = ViewOutlineProvider.BACKGROUND
            clipToOutline = true
            setOnClickListener { openLast() }
        }
        drag("thumb", thumb, dp(52), dp(52), Gravity.END or Gravity.BOTTOM, 0, 0, dp(166), dp(22))

        modeChip = chip("") { switchMode() }
        drag("mode", modeChip, WRAP, WRAP, Gravity.END or Gravity.BOTTOM, 0, 0, dp(70), dp(88))

        countdownText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 96f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setShadowLayer(12f, 0f, 0f, Color.BLACK)
            visibility = View.GONE
        }
        root.addView(countdownText, lp(WRAP, WRAP, Gravity.CENTER))

        focusMark = View(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                setStroke(dp(2), Color.WHITE)
                cornerRadius = dp(6).toFloat()
            }
            alpha = 0f
        }
        root.addView(focusMark, lp(dp(64), dp(64), Gravity.TOP or Gravity.START))

        // ----- edit layout panel -----
        val done = chip("Done") { setEditing(false) }
        val mirror = chip("Mirror left/right") { mirrorLayout() }
        val reset = chip("Reset") { resetLayout() }
        val editActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            listOf(done, mirror, reset).forEach {
                addView(it, LinearLayout.LayoutParams(WRAP, WRAP).apply { setMargins(dp(4), 0, dp(4), 0) })
            }
        }
        panelSizeLabel = TextView(this).apply {
            text = "PANEL SIZE · 50%"
            setTextColor(0xFFF3F0E8.toInt())
            textSize = 11f
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, dp(8), 0)
        }
        panelSizeSlider = SeekBar(this).apply {
            max = 75
            progress = 25 // 25..100 maps to 0.5x..2.0x; 50% is the original size.
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val percent = progress + 25
                    panelSizeLabel.text = "PANEL SIZE · ${percent}%"
                    if (fromUser) selectedFrame?.setPanelSizePercent(percent)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        val sizeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(panelSizeLabel, LinearLayout.LayoutParams(WRAP, WRAP))
            addView(panelSizeSlider, LinearLayout.LayoutParams(dp(150), WRAP))
        }
        editPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            addView(editActions, LinearLayout.LayoutParams(WRAP, WRAP))
            addView(sizeRow, LinearLayout.LayoutParams(WRAP, WRAP))
        }
        root.addView(editPanel, lp(WRAP, WRAP, Gravity.TOP or Gravity.CENTER_HORIZONTAL, 0, dp(70), 0, 0))

        audioMeter = AudioMeterView(this)
        root.addView(audioMeter, lp(dp(6), dp(120), Gravity.START or Gravity.CENTER_VERTICAL, dp(1), 0, 0, 0))
        recEdge = EdgeLineView(this).apply {
            visibility = View.GONE
            isClickable = false
            isFocusable = false
        }
        root.addView(recEdge, lp(MATCH, MATCH, Gravity.TOP))
        meter.visibility = View.GONE

        transitionCover = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            addView(TextView(this@MainActivity).apply {
                text = "LOADING"
                setTextColor(Color.WHITE)
                textSize = 14f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                letterSpacing = 0.22f
                gravity = Gravity.CENTER
                setShadowLayer(8f, 0f, 0f, Color.BLACK)
            }, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER))
        }
        root.addView(transitionCover, lp(MATCH, MATCH, Gravity.CENTER))
        setContentView(root)
        root.post { showFirstRunLayoutTip() }
    }

    private fun showFirstRunLayoutTip() {
        val prefs = getSharedPreferences("onboarding", MODE_PRIVATE)
        if (prefs.getBoolean("layout_tip_seen", false)) return
        prefs.edit().putBoolean("layout_tip_seen", true).apply()
        MaterialAlertDialogBuilder(this)
            .setTitle("Personalise your layout")
            .setMessage("Edit the controls to fit your screen. Open TOOLS, then choose “Edit layout” to move and resize the panels.")
            .setPositiveButton("Open TOOLS") { _, _ -> popup(toolsChip, toolsItems()) }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun beginCameraTransition() {
        if (!::transitionCover.isInitialized) return
        ui.removeCallbacks(finishCameraTransition)
        transitionStartedAt = SystemClock.elapsedRealtime()
        transitionCover.visibility = View.VISIBLE
        // Never leave the cover up indefinitely if a camera callback is lost.
        ui.postDelayed(finishCameraTransition, 260L)
    }

    private fun completeCameraTransition() {
        if (!::transitionCover.isInitialized || transitionCover.visibility != View.VISIBLE) return
        ui.removeCallbacks(finishCameraTransition)
        val elapsed = SystemClock.elapsedRealtime() - transitionStartedAt
        // A very short minimum masks the surface teardown; readiness ends the transition.
        ui.postDelayed(finishCameraTransition, (100L - elapsed).coerceAtLeast(0L))
    }

    private fun setRecLook(on: Boolean) {
        if (cfg.mode == 1) {
            recBtn.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                val saving = ::cam.isInitialized && (cam.busy || cam.captureCooldownActive || longLeft >= 0)
                setColor(if (saving) 0xFF9E9E9E.toInt() else Color.WHITE)
                setStroke(dp(4), if (saving) 0xFFD0BCFF.toInt() else 0xFF424242.toInt())
            }
            return
        }
        recBtn.background = GradientDrawable().apply {
            if (on) {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
            } else {
                shape = GradientDrawable.OVAL
            }
            setColor(0xFFE53935.toInt())
            setStroke(dp(4), Color.WHITE)
        }
    }

    /** Zoom / exposure sliders: as long as the layout allows (video keeps its extra A/B chips, so it stays shorter). */
    private fun applySliderWidths() {
        if (!::zoomSlider.isInitialized || !::expSlider.isInitialized) return
        val p = isPortrait()
        val photo = cfg.mode == 1
        val available = if (root.width > 0) root.width else resources.displayMetrics.widthPixels
        // Reference screenshots: portrait slider occupies ~42% of the screen width;
        // landscape slider occupies ~22%, leaving room for its label and rack controls.
        val w = if (p) (available * 0.42f).roundToInt().coerceIn(dp(148), dp(190))
                else (available * 0.22f).roundToInt().coerceIn(dp(180), dp(220))
        listOf(zoomSlider, expSlider).forEach {
            val l = it.layoutParams as? LinearLayout.LayoutParams ?: return@forEach
            if (l.width != w) {
                l.width = w
                it.layoutParams = l
            }
        }
    }

    // ---------- portrait / landscape ----------

    private fun isPortrait(): Boolean {
        if (::root.isInitialized && root.width > 0 && root.height > 0) return root.height > root.width
        return resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
    }

    /** Photo mode follows how the phone is held (motion sensor), even with Android's rotation lock on. */
    /**
     * Photo and video follow the physical device orientation, including when system rotation lock is on.
     * Video orientation is fixed once recording begins so a clip cannot change dimensions mid-stream.
     */
    private val oriListener by lazy {
        object : OrientationEventListener(this@MainActivity) {
            override fun onOrientationChanged(o: Int) {
                if (o == OrientationEventListener.ORIENTATION_UNKNOWN) return
                val target = when {
                    o >= 330 || o < 30 -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    o in 60..120 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
                    o in 240..300 -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                    else -> return
                }
                if (cfg.mode == 1) {
                    if (target == photoOri || cam.busy || cam.jobs > 0 || countdown > 0) return
                    val wasPortrait = isPortrait()
                    photoOri = target
                    requestedOrientation = target
                    if (!wasPortrait && target != ActivityInfo.SCREEN_ORIENTATION_PORTRAIT) {
                        root.postDelayed({
                            if (cfg.mode == 1) {
                                cam.refreshPreviewLayout()
                                loadLatestClip()
                            }
                        }, 400)
                    }
                    return
                }
                if (cam.recording || cam.busy || target == videoOri) return
                val wasPortrait = cfg.portrait
                val nowPortrait = target == ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                videoOri = target
                if (wasPortrait != nowPortrait) {
                    if (nowPortrait) {
                        if (cfg.ratio != 0) {
                            lastLandscapeRatio = cfg.ratio
                            getSharedPreferences("videocam", MODE_PRIVATE).edit()
                                .putInt("lastLandscapeRatio", lastLandscapeRatio).apply()
                        }
                        cfg.ratio = 0
                    } else {
                        cfg.ratio = lastLandscapeRatio
                    }
                    cfg.portrait = nowPortrait
                    store.save("last", cfg)
                    refreshUi()
                }
                requestedOrientation = target
            }
        }
    }

    private fun updateOrientationMode() {
        if (oriListener.canDetectOrientation()) oriListener.enable()
        if (cfg.mode == 0) {
            videoOri = -1
        } else {
            photoOri = -1
        }
        applyRequestedOrientation()
    }

    private fun applyRequestedOrientation() {
        if (cfg.mode == 1 && photoOri != -1) {
            requestedOrientation = photoOri
            return
        }
        if (cfg.mode == 0 && videoOri != -1) {
            requestedOrientation = videoOri
            return
        }
        requestedOrientation = if (cfg.portrait) ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!::cam.isInitialized) return
        val l = object : ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                val wantPortrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
                if ((root.height > root.width) != wantPortrait) return // not resized yet
                root.viewTreeObserver.removeOnGlobalLayoutListener(this)
                hideBars()
                applyOrientationLayout()
                rebuildSamplers()
                refreshUi()
                if (cfg.mode == 1) {
                    cam.refreshPreviewLayout() // photo mode: no camera restart needed
                } else if (!cam.recording && !cam.busy) {
                    cam.reconfigure()
                }
                loadLatestClip()
                root.post { applyPositions() }
            }
        }
        root.viewTreeObserver.addOnGlobalLayoutListener(l)
        root.requestLayout()
    }

    private fun setFrameLp(key: String, w: Int, h: Int, g: Int, l: Int, t: Int, r: Int, b: Int) {
        val f = frames.firstOrNull { it.key == key } ?: return
        f.translationX = 0f
        f.translationY = 0f
        f.layoutParams = lp(w, h, g, l, t, r, b)
    }

    /** Default positions for the current orientation (the user's own dragged positions are applied on top). */
    private fun applyOrientationLayout() {
        val p = isPortrait()
        val density = resources.displayMetrics.density
        val screenW = (root.width / density).coerceAtLeast(320f)
        val screenH = (root.height / density).coerceAtLeast(320f)
        fun sx(fraction: Float) = dp((screenW * fraction).roundToInt())
        fun sy(fraction: Float) = dp((screenH * fraction).roundToInt())

        if (p) {
            // Portrait reference: tools form a fixed bottom-left vertical stack.
            // Use BOTTOM gravity so their positions cannot drift with screen centre.
            val portraitTools = if (cfg.mode == 1) {
                listOf("tool2x", "toolPeak", "toolFalse", "toolTorch", "toolTimer")
            } else {
                listOf("tool2x", "toolPeak", "toolFalse", "toolTorch", "toolTimer")
            }
            portraitTools.forEachIndexed { i, key ->
                val bottom = sy(0.218f) + dp((portraitTools.lastIndex - i) * 40)
                setFrameLp(key, dp(70), WRAP, Gravity.START or Gravity.BOTTOM, dp(6), 0, 0, bottom)
            }
            setFrameLp("focusSlider", dp(56), MATCH, Gravity.END, 0, sy(0.16f), dp(6), sy(0.275f))
            setFrameLp("focusTools", WRAP, WRAP, Gravity.END or Gravity.TOP, 0, sy(0.16f), dp(66), 0)

            // Three independent bottom lanes, matching the portrait reference proportions.
            setFrameLp("readouts", WRAP, WRAP, Gravity.START or Gravity.BOTTOM, dp(8), 0, 0, sy(0.38f))
            setFrameLp("zoomPanel", WRAP, WRAP, Gravity.START or Gravity.BOTTOM, dp(4), 0, 0, sy(0.139f))
            setFrameLp("exposurePanel", WRAP, WRAP, Gravity.START or Gravity.BOTTOM, dp(4), 0, 0, sy(0.055f))
            setFrameLp("rackPanel", dp(92), dp(104), Gravity.END or Gravity.BOTTOM, 0, 0, sx(0.067f), sy(0.096f))
            setFrameLp("rec", dp(64), dp(64), Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM, 0, 0, 0, dp(18))
            setFrameLp("thumb", dp(52), dp(52), Gravity.START or Gravity.BOTTOM, dp(20), 0, 0, dp(24))
            setFrameLp("mode", WRAP, WRAP, Gravity.END or Gravity.BOTTOM, 0, 0, dp(14), dp(32))
            setFrameLp("smartIsoWarning", WRAP, WRAP, Gravity.TOP or Gravity.START, dp(14), dp(118), 0, 0)
            setFrameLp("facePortraitStatus", WRAP, WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, dp(16), 0, dp(16), dp(28))
        } else {
            // Landscape reference: tools are pinned below the top bar on the left.
            listOf("tool2x", "toolPeak", "toolFalse", "toolTimer", "toolTorch")
                .forEachIndexed { i, key ->
                    setFrameLp(key, dp(70), WRAP, Gravity.START or Gravity.TOP, dp(8), sy(0.135f) + dp(i * 42), 0, 0)
                }
            setFrameLp("focusSlider", dp(56), MATCH, Gravity.END, 0, sy(0.135f), dp(10), sy(0.034f))
            setFrameLp("focusTools", WRAP, WRAP, Gravity.END or Gravity.TOP, 0, sy(0.135f), dp(76), 0)

            // Landscape lanes are deliberately staggered to mirror the supplied screenshot.
            setFrameLp("readouts", WRAP, WRAP, Gravity.START or Gravity.BOTTOM, sx(0.32f), 0, 0, sy(0.105f))
            setFrameLp("zoomPanel", WRAP, WRAP, Gravity.START or Gravity.BOTTOM, sx(0.145f), 0, 0, sy(0.210f))
            setFrameLp("exposurePanel", WRAP, WRAP, Gravity.START or Gravity.BOTTOM, sx(0.045f), 0, 0, sy(0.070f))
            setFrameLp("rackPanel", dp(92), dp(104), Gravity.END or Gravity.BOTTOM, 0, 0, sx(0.078f), sy(0.180f))
            setFrameLp("rec", dp(64), dp(64), Gravity.END or Gravity.BOTTOM, 0, 0, dp(160), dp(16))
            setFrameLp("thumb", dp(52), dp(52), Gravity.END or Gravity.BOTTOM, 0, 0, dp(84), dp(22))
            setFrameLp("mode", WRAP, WRAP, Gravity.END or Gravity.BOTTOM, 0, 0, sx(0.264f), dp(88))
            setFrameLp("smartIsoWarning", WRAP, WRAP, Gravity.TOP or Gravity.START, dp(14), dp(72), 0, 0)
            setFrameLp("facePortraitStatus", WRAP, WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, dp(16), 0, dp(16), dp(28))
        }

        // The three primary exposure values have fixed, equal widths in both orientations.
        listOf(rMode, rIso, rShutter).forEach {
            val params = it.box.layoutParams as LinearLayout.LayoutParams
            params.width = dp(if (p) 78 else 86)
            params.height = dp(if (p) 42 else 48)
            it.box.layoutParams = params
            it.value.textSize = if (p) 12f else 14f
            it.box.setPadding(dp(if (p) 3 else 8), dp(3), dp(if (p) 3 else 8), dp(3))
        }
        readBoxes.forEach {
            val params = it.layoutParams as LinearLayout.LayoutParams
            params.width = dp(if (p) 58 else 80)
            it.layoutParams = params
        }
        listOf(rEv, rAe, rWb).forEach {
            it.value.textSize = if (p) 12f else 14f
            it.box.setPadding(dp(if (p) 2 else 10), dp(3), dp(if (p) 2 else 10), dp(3))
        }
        exposureSummary.orientation = LinearLayout.HORIZONTAL
        exposureControlsChip.textSize = if (p) 11f else 12f
        exposureControlsChip.setPadding(dp(if (p) 8 else 12), dp(7), dp(if (p) 8 else 12), dp(7))
        if (::zoomControlsChip.isInitialized) {
            zoomControlsChip.textSize = if (p) 11f else 12f
            zoomControlsChip.setPadding(dp(if (p) 8 else 12), dp(7), dp(if (p) 8 else 12), dp(7))
        }
        applySliderWidths()
        zoomLabel.visibility = if (p) View.GONE else View.VISIBLE
        expLabel.visibility = if (p) View.GONE else View.VISIBLE

        // Portrait gets a dedicated second menu row; landscape keeps all five menus in the header.
        val topParams = topBar.layoutParams as FrameLayout.LayoutParams
        topParams.topMargin = if (p) dp(40) else 0
        topBar.layoutParams = topParams
        val secondRowParams = topRow2.layoutParams as FrameLayout.LayoutParams
        secondRowParams.topMargin = if (p) dp(80) else dp(44)
        topRow2.layoutParams = secondRowParams

        val parent = chipRow.parent as? ViewGroup
        if (p && parent !== topRow2) {
            parent?.removeView(chipRow)
            topRow2.addView(chipRow, FrameLayout.LayoutParams(MATCH, WRAP))
            topRow2.visibility = View.VISIBLE
        } else if (!p && parent !== topBar) {
            parent?.removeView(chipRow)
            topBar.addView(chipRow, 2, LinearLayout.LayoutParams(0, WRAP, 1f))
            topRow2.visibility = View.GONE
        }

        (warn.layoutParams as FrameLayout.LayoutParams).topMargin = dp(if (p) 96 else 50)
        (lockText.layoutParams as FrameLayout.LayoutParams).topMargin = dp(if (p) 140 else 94)
        (falseLegend.layoutParams as FrameLayout.LayoutParams).topMargin = dp(if (p) 96 else 48)
        warn.requestLayout()
        lockText.requestLayout()
        falseLegend.requestLayout()
        (timecode.layoutParams as LinearLayout.LayoutParams).width = dp(if (p) 84 else 112)
        (meter.layoutParams as LinearLayout.LayoutParams).width = dp(if (p) 36 else 70)
        timecode.requestLayout()
        meter.requestLayout()
    }

    // ---------- movable layout ----------

    /** Panel positions are saved per orientation, and separately for the 1.4x (clip-on lens) mode. */
    private fun layoutPrefs() = getSharedPreferences(
        (if (isPortrait()) "layout_p" else "layout") + if (q14Active()) "_14" else "", MODE_PRIVATE
    )

    private fun setEditing(on: Boolean) {
        editing = on
        if (!on) {
            selectedFrame?.isSelectedForResize = false
            selectedFrame = null
            savePositions()
        }
        frames.forEach { it.editing = on }
        editPanel.visibility = if (on) View.VISIBLE else View.GONE
        if (on) toast("Drag a panel to move it, tap it to select, then adjust its size.") 
    }

    private fun selectFrameForResize(frame: DragFrame) {
        selectedFrame?.isSelectedForResize = false
        selectedFrame = frame
        frame.isSelectedForResize = true
        val percent = layoutPrefs().getInt("size_${frame.key}", 50).coerceIn(25, 100)
        panelSizeSlider.progress = percent - 25
        panelSizeLabel.text = "PANEL SIZE · ${percent}%"
    }

    private fun savePositions() {
        val ed = layoutPrefs().edit()
        frames.forEach {
            ed.putString(it.key, "${it.x / root.width},${it.y / root.height}")
            ed.putInt("size_${it.key}", it.panelSizePercent)
        }
        ed.apply()
    }

    /**
     * Default panel positions, measured from the reference screenshots (portrait 1158x2576, landscape 2576x1158).
     * Each entry is the panel's rectangle (left, top, right, bottom) in screenshot pixels; the panel keeps its
     * own natural size and is centred on that rectangle. Layouts you move yourself are saved and win.
     */
    private fun defaultTargets(portrait: Boolean): Map<String, IntArray> = if (portrait) mapOf(
        "tool2x" to intArrayOf(17, 1510, 203, 1604),
        "toolPeak" to intArrayOf(17, 1618, 203, 1712),
        "toolFalse" to intArrayOf(17, 1727, 203, 1821),
        "toolTorch" to intArrayOf(17, 1836, 203, 1934),
        "toolTimer" to intArrayOf(17, 1944, 203, 2038),
        "focusSlider" to intArrayOf(992, 509, 1142, 1900),
        "focusTools" to intArrayOf(737, 470, 948, 566),
        "readouts" to intArrayOf(30, 452, 655, 560),
        "zoomPanel" to intArrayOf(22, 2088, 760, 2253),
        "exposurePanel" to intArrayOf(12, 2275, 548, 2440),
        "rackPanel" to intArrayOf(880, 2048, 1127, 2328),
        "rec" to intArrayOf(596, 2272, 800, 2478),
        "thumb" to intArrayOf(898, 2357, 1040, 2497),
        "mode" to intArrayOf(766, 2001, 895, 2130)
    ) else mapOf(
        "tool2x" to intArrayOf(137, 157, 325, 254),
        "toolPeak" to intArrayOf(137, 271, 325, 368),
        "toolFalse" to intArrayOf(137, 385, 325, 482),
        "toolTimer" to intArrayOf(137, 499, 325, 596),
        "toolTorch" to intArrayOf(137, 613, 325, 715),
        "focusSlider" to intArrayOf(2398, 157, 2548, 1117),
        "focusTools" to intArrayOf(2159, 165, 2370, 262),
        "readouts" to intArrayOf(797, 1013, 1397, 1121),
        "zoomPanel" to intArrayOf(119, 823, 911, 990),
        "exposurePanel" to intArrayOf(141, 998, 774, 1131),
        "rackPanel" to intArrayOf(2128, 868, 2375, 1148),
        "rec" to intArrayOf(1730, 951, 1903, 1125),
        "thumb" to intArrayOf(1961, 954, 2102, 1095),
        "mode" to intArrayOf(1970, 788, 2098, 916)
    )

    @Suppress("DEPRECATION")
    private fun applyDefaultTarget(f: DragFrame) {
        val portrait = isPortrait()
        val t = defaultTargets(portrait)[f.key] ?: return
        if (f.width <= 0 || f.height <= 0 || root.width <= 0 || root.height <= 0) return
        val dm = android.util.DisplayMetrics()
        windowManager.defaultDisplay.getRealMetrics(dm)
        val refW = if (portrait) 1158f else 2576f
        val refH = if (portrait) 2576f else 1158f
        val loc = IntArray(2)
        root.getLocationOnScreen(loc)
        val sx = dm.widthPixels / refW
        val sy = dm.heightPixels / refH
        // The readouts panel is shrunk so it never reaches the AF button.
        f.setPanelSizePercent(if (f.key == "readouts") 34 else 50)
        if (f.key == "readouts" || f.key == "zoomPanel" || f.key == "exposurePanel") {
            // These panels change width with the mode (photo readouts are wider): keep their left/top edge
            // where the reference puts it so they only grow to the right. In photo mode the readouts sit
            // below the AF button instead of on top of it.
            val top = if (f.key == "readouts" && portrait && cfg.mode == 1) 590 else t[1]
            // the panel scales around its centre, so compensate to keep its visible left/top edge on the target
            val sc = f.scaleX
            f.x = t[0] * sx - loc[0] - f.width * (1f - sc) / 2f
            f.y = top * sy - loc[1] - f.height * (1f - sc) / 2f
        } else {
            val cx = (t[0] + t[2]) / 2f * sx - loc[0]
            val cy = (t[1] + t[3]) / 2f * sy - loc[1]
            f.x = cx - f.width / 2f
            f.y = cy - f.height / 2f
        }
        f.post { f.clampIntoParent() }
    }

    private var lastLayoutMode = -1

    /** Panels you have not moved yourself follow the reference layout for the current mode. */
    private fun reapplyUnsavedDefaults() {
        val prefs = layoutPrefs()
        frames.forEach { if (prefs.getString(it.key, null) == null) applyDefaultTarget(it) }
    }

    private fun quick14(): Boolean = getSharedPreferences("iris_ui", MODE_PRIVATE).getBoolean("btn14x", true)

    /** Portrait on/off, blur %, bokeh on/off, bokeh strength as they were before the 1.4x button changed them. */
    private var quick14Saved: IntArray? = null

    /** True while 1.4x mode (clip-on lens) is on. */
    private fun q14Active(): Boolean = getSharedPreferences("iris_ui", MODE_PRIVATE).getBoolean("q14_active", false)

    /** Pick a 16:9 video height (native if the camera lists it, otherwise rendered from the next larger size). */
    private fun selectVideoHeight(h: Int): Boolean {
        val native = cam.sizes.firstOrNull { it.height == h && it.width * 9 == it.height * 16 }
        if (native != null) {
            cfg.width = native.width
            cfg.height = native.height
            cfg.outH = 0
            return true
        }
        val src = cam.sizes.filter { it.height > h && it.width * 9 == it.height * 16 }.minByOrNull { it.height } ?: return false
        cfg.width = src.width
        cfg.height = src.height
        cfg.outH = h
        return true
    }

    /** Re-apply panel positions after the layout set changed (normal <-> 1.4x). */
    private fun switchLayoutSet() {
        frames.forEach {
            it.translationX = 0f
            it.translationY = 0f
        }
        applyOrientationLayout()
        root.post { applyPositions() }
    }

    /**
     * 1.4x button = 1.4x mode. Photo: 1.4x crop, Portrait 100%, Bokeh enhancement 60%. Video: 1.4x crop and Portrait
     * video at 10% blur at 1440p 30 fps with looks off. The layout switches to the 1.4x layout (arrange it with
     * TOOLS > Edit layout while 1.4x is on; it is saved for 1.4x). Tap again to go back to everything as it was.
     */
    private fun toggleQuick14() {
        if (!idle()) return
        val ui = getSharedPreferences("iris_ui", MODE_PRIVATE)
        if (!q14Active()) {
            ui.edit().putBoolean("q14_active", true).apply()
            cam.setZoom(1.4f)
            if (cfg.mode == 1) {
                quick14Saved = intArrayOf(
                    if (cfg.portraitPhotoModeEnabled) 1 else 0, cfg.portraitBlurPercent,
                    if (cfg.bokehEnhancementEnabled) 1 else 0, cfg.bokehStrength
                )
                cfg.portraitPhotoModeEnabled = true
                cfg.portraitBlurPercent = 100
                cfg.bokehEnhancementEnabled = true
                cfg.bokehStrength = 60
                cfgDirty = true
                applyLive()
                toast("1.4x mode · Portrait 100% · Bokeh 60%")
            } else {
                toast("1.4x mode")
            }
            switchLayoutSet()
        } else {
            exitQuick14Settings(ui)
            cam.setZoom(1f)
            switchLayoutSet()
        }
        refreshUi()
    }

    /** Put back the portrait / video settings that were changed when 1.4x mode was switched on. */
    private fun exitQuick14Settings(ui: android.content.SharedPreferences) {
        ui.edit().putBoolean("q14_active", false).apply()
        if (cfg.mode == 1) {
            quick14Saved?.let { s ->
                cfg.portraitPhotoModeEnabled = s[0] == 1
                cfg.portraitBlurPercent = s[1]
                cfg.bokehEnhancementEnabled = s[2] == 1
                cfg.bokehStrength = s[3]
                cfgDirty = true
                applyLive()
            }
            quick14Saved = null
        } else if (ui.contains("q14_w")) {
            restoreQ14VideoConfig(ui)
            cfgDirty = true
            store.save("last", cfg)
            streamChanged()
        }
    }

    /** Video settings as they were before 1.4x mode (settings only; the caller restarts the camera if needed). */
    private fun restoreQ14VideoConfig(ui: android.content.SharedPreferences) {
        val wasPortrait = ui.getBoolean("q14_pv", false)
        cfg.portraitVideo = wasPortrait
        cfg.portraitVideoBlur = ui.getInt("q14_blur", cfg.portraitVideoBlur)
        cfg.width = ui.getInt("q14_w", cfg.width)
        cfg.height = ui.getInt("q14_h", cfg.height)
        cfg.outH = ui.getInt("q14_outH", 0)
        cfg.fps = ui.getInt("q14_fps", cfg.fps)
        if (!wasPortrait) {
            val prev = ui.getInt("pv_prev_look", ui.getInt("q14_look", -1))
            if (prev >= 0 && cfg.filterId == 0) {
                cfg.filterId = prev
                cfg.bw = prev == 1
            }
            ui.edit().remove("pv_prev_look").apply()
        }
        ui.edit().remove("q14_w").apply()
    }

    private fun edgeLabel(level: Int) = when (level) {
        0 -> "Off"
        2 -> "High"
        else -> "Standard"
    }

    private fun edgeItem(video: Boolean): Pair<String, () -> Unit> {
        val level = if (video) cfg.edgeLevel else cfg.photoEdgeLevel
        return "Edge enhancement: ${edgeLabel(level)}" to { showEdgeSlider(video) }
    }

    private fun sensorOutputItem(): Pair<String, () -> Unit> =
        "Sensor output: ${if (cfg.sensorOutput) "On" else "Off"}" to {
            if (idle()) {
                cfg.sensorOutput = !cfg.sensorOutput
                cfgDirty = true
                store.save("last", cfg)
                if (cfg.mode == 0) streamChanged() else applyLive()
                refreshUi()
                toast(if (cfg.sensorOutput) "Sensor output on: no looks, contrast, RGB or sharpening" else "Sensor output off")
            }
        }

    private fun videoSaturationItem(): Pair<String, () -> Unit> =
        "Video saturation: ${cfg.videoSaturation}%" to { showVideoSaturationDialog() }

    /** Video saturation (100% = the camera's own colours). Goes through the GPU renderer when it is not 100%. */
    private fun showVideoSaturationDialog() {
        if (!idle()) return
        var value = cfg.videoSaturation
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }
        val label = TextView(this).apply {
            text = "SATURATION · $value%"
            setTextColor(0xFFF3F0E8.toInt())
            textSize = 12f
        }
        val seek = SeekBar(this).apply {
            max = 200
            progress = value
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, v: Int, fromUser: Boolean) {
                    value = v
                    label.text = "SATURATION · $v%"
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        }
        box.addView(label)
        box.addView(seek, LinearLayout.LayoutParams(MATCH, WRAP))
        MaterialAlertDialogBuilder(this)
            .setTitle("Video saturation")
            .setMessage("100% leaves the colours as the camera made them (no extra processing). Lower it if a resolution comes out too colourful.")
            .setView(box)
            .setPositiveButton("Done") { _, _ ->
                cfg.videoSaturation = value
                cfgDirty = true
                store.save("last", cfg)
                streamChanged()
                refreshUi()
            }
            .setNeutralButton("Reset to 100%") { _, _ ->
                cfg.videoSaturation = 100
                cfgDirty = true
                store.save("last", cfg)
                streamChanged()
                refreshUi()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun highlightItem(): Pair<String, () -> Unit> =
        "Highlight-weighted metering: ${if (cfg.highlightMeter) "On" else "Off"}" to {
            cfg.highlightMeter = !cfg.highlightMeter
            cfgDirty = true
            store.save("last", cfg)
            cam.resetHighlightMeter()
            toast(
                if (cfg.highlightMeter) "Highlight metering on: exposure comes down when highlights clip"
                else "Highlight metering off"
            )
        }

    private fun sensorSettingsItem(): Pair<String, () -> Unit> =
        "Sensor output settings…" to { showSensorSettingsDialog() }

    /** Which parts of the camera's processing are switched off in sensor output (stabilization and noise reduction are kept by default). */
    private fun showSensorSettingsDialog() {
        if (!idle()) return
        val light = 0xFFF3F0E8.toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        val info = TextView(this).apply {
            text = "Sensor output always turns off looks, contrast, RGB trim, the flat profile, sharpening and " +
                "colour-fringe correction. Stabilization and noise reduction are kept unless you tick them here."
            setTextColor(0xFFB9B4C0.toInt())
            textSize = 12f
            setPadding(0, 0, 0, dp(8))
        }
        val noStab = CheckBox(this).apply {
            text = "Disable stabilization"
            setTextColor(light)
            isChecked = cfg.sensorDisableStab
        }
        val noNr = CheckBox(this).apply {
            text = "Disable noise reduction"
            setTextColor(light)
            isChecked = cfg.sensorDisableNr
        }
        box.addView(info)
        box.addView(noStab)
        box.addView(noNr)
        MaterialAlertDialogBuilder(this)
            .setTitle("Sensor output settings")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Done") { _, _ ->
                cfg.sensorDisableStab = noStab.isChecked
                cfg.sensorDisableNr = noNr.isChecked
                cfgDirty = true
                store.save("last", cfg)
                if (cfg.mode == 0) streamChanged() else applyLive()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun portraitVideoItem(): Pair<String, () -> Unit> =
        "Portrait video: ${if (cfg.portraitVideo) "On · ${cfg.portraitVideoBlur}%" else "Off"}…" to { showPortraitVideoDialog() }

    private fun showPortraitVideoDialog() {
        if (!idle()) return
        var blur = cfg.portraitVideoBlur
        val light = 0xFFF3F0E8.toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        val info = TextView(this).apply {
            text = "Subtle background blur in the recorded video. Turning it on switches to 1080p 30 fps and " +
                "turns the look off. The blur only starts when a face is detected and eases in over 3 seconds; it eases out " +
                "again when the face is gone. A 256×256 picture is analysed 6 times a second, so the blur is kept light. " +
                "The blur is applied to the recording, not the live preview."
            setTextColor(0xFFB9B4C0.toInt())
            textSize = 12f
            setPadding(0, 0, 0, dp(8))
        }
        val check = CheckBox(this).apply {
            text = "Portrait video (background blur)"
            setTextColor(light)
            isChecked = cfg.portraitVideo
        }
        val label = TextView(this).apply {
            text = "BLUR · $blur%"
            setTextColor(light)
            textSize = 12f
        }
        val seek = SeekBar(this).apply {
            max = 100
            progress = blur
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                    blur = value
                    label.text = "BLUR · $value%"
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        }
        box.addView(info)
        box.addView(check)
        box.addView(label)
        box.addView(seek, LinearLayout.LayoutParams(MATCH, WRAP))
        MaterialAlertDialogBuilder(this)
            .setTitle("Portrait video")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Done") { _, _ ->
                val turningOn = check.isChecked
                val wasOn = cfg.portraitVideo
                cfg.portraitVideo = turningOn
                cfg.portraitVideoSubject = false
                cfg.portraitVideoBlur = blur
                val uiPrefs = getSharedPreferences("iris_ui", MODE_PRIVATE)
                if (turningOn && !wasOn) {
                    // Looks are off in portrait video; the look you had is restored when it is switched off.
                    uiPrefs.edit().putInt("pv_prev_look", cfg.filterId).apply()
                    cfg.filterId = 0
                    cfg.bw = false
                    cfg.blue = false
                    cfg.glow = false
                    cfg.photoLook = 0
                    cfg.flat = false
                } else if (!turningOn && wasOn) {
                    val prev = uiPrefs.getInt("pv_prev_look", -1)
                    if (prev >= 0 && cfg.filterId == 0) {
                        cfg.filterId = prev
                        cfg.bw = prev == 1
                    }
                    uiPrefs.edit().remove("pv_prev_look").apply()
                }
                if (turningOn && !wasOn) {
                    // Portrait video starts at 1080p 30 fps (you can go up to 1440p, or 1080p 60 fps).
                    cam.sizes.firstOrNull { it.height == 1080 && it.width * 9 == it.height * 16 }?.let {
                        cfg.width = it.width
                        cfg.height = it.height
                    }
                    cfg.outH = 0
                    cfg.fps = 30
                }
                cfgDirty = true
                store.save("last", cfg)
                streamChanged()
                refreshUi()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showEdgeSlider(video: Boolean) {
        if (!idle()) return
        val start = if (video) cfg.edgeLevel else cfg.photoEdgeLevel
        val names = listOf("Off", "Standard (camera default)", "High")
        var level = start
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }
        val label = TextView(this).apply {
            text = "EDGE ENHANCEMENT · ${names[start]}"
            setTextColor(0xFFF3F0E8.toInt())
            textSize = 12f
        }
        val seek = SeekBar(this).apply {
            max = 2
            progress = start
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                    level = value.coerceIn(0, 2)
                    label.text = "EDGE ENHANCEMENT · ${names[level]}"
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        }
        box.addView(label)
        box.addView(seek, LinearLayout.LayoutParams(MATCH, WRAP))
        MaterialAlertDialogBuilder(this)
            .setTitle(if (video) "Video edge enhancement" else "Photo edge enhancement")
            .setMessage("How much the camera sharpens edges. Android offers three levels: Off, the camera's own default, and High. Lower looks less processed.")
            .setView(box)
            .setPositiveButton("Done") { _, _ ->
                if (video) cfg.edgeLevel = level else cfg.photoEdgeLevel = level
                cfgDirty = true
                store.save("last", cfg)
                if (cfg.mode == 0) streamChanged() else applyLive()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun applyPositions() {
        // The previous layout schema stored overlapping panel coordinates. Rebase those
        // coordinates once so the new Material control dock starts from a clean layout.
        val prefs = layoutPrefs()
        if (prefs.getInt("layout_schema", 0) < 4) {
            // schema 4: new default layout (the reference portrait / landscape screenshots)
            prefs.edit().clear().putInt("layout_schema", 4).apply()
        }
        frames.forEach { f ->
            f.setPanelSizePercent(prefs.getInt("size_${f.key}", 50))
            val p = prefs.getString(f.key, null)?.split(",") ?: run {
                applyDefaultTarget(f)
                return@forEach
            }
            if (p.size == 2) {
                val fx = p[0].toFloatOrNull()
                val fy = p[1].toFloatOrNull()
                if (fx != null && fy != null) {
                    f.x = fx * root.width
                    f.y = fy * root.height
                }
            }
            f.post { f.clampIntoParent() }
        }
    }

    private fun mirrorLayout() {
        frames.forEach { it.x = root.width - it.x - it.width * it.scaleX; it.clampIntoParent() }
        savePositions()
    }

    private fun resetLayout() {
        layoutPrefs().edit().clear().apply()
        frames.forEach {
            it.translationX = 0f
            it.translationY = 0f
            it.setPanelSizePercent(50)
        }
        selectedFrame?.let { selectFrameForResize(it) }
        applyOrientationLayout()
        root.post { frames.forEach { applyDefaultTarget(it) } }
    }

    // ---------- menus ----------

    private fun resLabel(): String {
        val shownH = if (cfg.outH in 1 until cfg.height) cfg.outH else cfg.height
        val base = heightLabel(shownH)
        val r = if (::cam.isInitialized) cam.effRatio() else 0
        return if (r > 0) "$base ${Ratios.NAMES[r]}" else base
    }

    private fun heightLabel(h: Int) = when (h) {
        2160 -> "4K"
        1728 -> "3K"
        else -> "${h}p"
    }

    private fun codecLabel() = if (cfg.hevc) "H.265" else "H.264"

    private fun videoItems(): List<Pair<String, () -> Unit>> {
        val lens = runCatching { cam.cameraLabel(cfg.cameraId) }.getOrDefault("?")
        val mic = cam.mics().firstOrNull { it.id == cfg.micId }?.let { cam.micLabel(it) } ?: "Auto"
        return buildList<Pair<String, () -> Unit>> {
            add("Resolution: ${resLabel()}" to { pickRes() })
            if (!cfg.portrait) {
                add("Aspect ratio: ${Ratios.NAMES[cfg.ratio.coerceIn(0, Ratios.NAMES.lastIndex)]}" to { pickAspectRatio() })
            }
            add("Frame rate: ${cfg.fps} fps" to { pickFps() })
            add("Bitrate: ${cfg.bitrateMbps} Mbps" to { pickBitrate() })
            add("Codec: ${codecLabel()}" to { pickCodec() })
            add("Lens: $lens" to { pickLens() })
            add("Mic: $mic" to { pickMic() })
            add("Audio source: ${AUDIO[cfg.audioSource.coerceIn(0, 2)]}" to { pickAudio() })
        }
    }

    private fun videoImageItems(): List<Pair<String, () -> Unit>> = listOf(
        videoSaturationItem(),
        highlightItem(),
        sensorOutputItem(),
        sensorSettingsItem(),
        portraitVideoItem(),
        edgeItem(true),
        "Contrast by lens: ${runCatching { cam.cameraLabel(cfg.cameraId) }.getOrDefault(cfg.cameraId)} · ${(cfg.videoContrastByLens[cfg.cameraId] ?: cfg.videoContrast).coerceIn(0, 100)}%" to { showVideoLensContrastPicker() },
        "Stabilization: ${when (cfg.stab) { 3 -> "OIS only"; 2 -> "EIS + OIS"; 1 -> "EIS only"; else -> "Off" }}" to {
            choose("Video stabilization", listOf("Off", "EIS only", "EIS + OIS", "OIS only")) {
                cfg.stab = it
                cfgDirty = true
                applyLive()
            }
        },
        "Flat profile: ${if (cfg.flat) "On" else "Off"}" to {
            cfg.flat = !cfg.flat
            cfgDirty = true
            applyLive()
        },
        "Noise reduction: ${if (cfg.nrOff) "Off" else "On"}" to {
            cfg.nrOff = !cfg.nrOff
            applyLive()
        },
        "Anti-flicker: ${ANTIBAND[cfg.antiband.coerceIn(0, 3)]}" to {
            choose("Anti-flicker (Auto exposure only. In Manual, use 1/50 or 1/100 on 50 Hz lights)", ANTIBAND) {
                cfg.antiband = it
                applyLive()
            }
        }
    )

    private fun imageItems(): List<Pair<String, () -> Unit>> =
        if (cfg.mode == 1) photoImageItems() else videoImageItems()

    /** Dedicated Looks category. Spatial effects are rendered into saved stills and recorded video; the live preview keeps its normal colour-matrix path. */
    private fun filterItems(): List<Pair<String, () -> Unit>> {
        val presets = listOf(
            "Natural" to 0,
            "Film Stocks · Kodak 2383" to 2,
            "Film Stocks · Kodak 250D" to 3,
            "Film Stocks · Kodak 500T" to 4,
            "Film Stocks · Fuji Eterna" to 5,
            "Cinema · Teal & Orange" to 6,
            "Cinema · Bleach Bypass" to 7,
            "Cinema · Noir" to 9,
            "Vintage · Vintage Fade" to 8,
            "Inspired · Sony CineTone" to 27,
            "Inspired · Alexa 35" to 31,
            "Inspired · Nikon" to 29,
            "Inspired · Panasonic" to 28,
            "Cinema LUT · Natural" to 33,
            "Cinema LUT · Rich" to 34,
            "Cinema LUT · Soft" to 35,
        ) + (if (CineLut.has(CineLut.CUSTOM_ID)) listOf("Cinema LUT · Imported .cube" to CineLut.CUSTOM_ID) else emptyList())
        val items = presets.map { (label, id) ->
            val title = (if (cfg.filterId == id) "✓ " else "") + label
            title to {
                if (idle() && !lookLocked()) {
                    cfg.filterId = id
                    cfg.bw = id == 1
                    cfg.blue = false
                    cfg.glow = false
                    cfg.photoLook = 0
                    cfg.flat = false
                    cfgDirty = true
                    store.save("last", cfg) // the last look is remembered
                    // The recording EGL pipeline is created when Camera2 is configured.
                    // Rebuild it whenever the selected video look changes so the encoder
                    // receives the filtered renderer surface, not the raw recorder surface.
                    if (cfg.mode == 0) streamChanged() else applyLive()
                    toast("${Look.FILTER_NAMES[id]} selected")
                }
            }
        }
        val activeIntensity = if (cfg.mode == 1) cfg.photoFilterIntensity else cfg.filterIntensity
        return items + listOf(
            ("Import .cube LUT…" to { pickCube() }),
            ("Intensity: ${activeIntensity}%" to {
                choose("Filter intensity", (0..100 step 10).map { "$it%" }) {
                    if (cfg.mode == 1) cfg.photoFilterIntensity = it * 10 else cfg.filterIntensity = it * 10
                    cfgDirty = true
                    if (cfg.mode == 0) streamChanged() else applyLive()
                }
            }),
        )
    }

    /** Save the active RGB trim under the currently selected camera ID. */
    private fun saveActiveLensRgb() {
        val lensId = if (cfg.cameraId == "5") activeCalibrationLensId ?: "5" else cfg.cameraId
        if (lensId.isBlank()) return
        cfg.rgbByLens[lensId] = "${cfg.rgbRed.coerceIn(0, 200)},${cfg.rgbGreen.coerceIn(0, 200)},${cfg.rgbBlue.coerceIn(0, 200)}"
    }

    /** A lens with no saved adjustment starts neutral rather than inheriting another lens's values. */
    private fun loadLensRgb(lensId: String) {
        if (lensId.isBlank()) return
        val values = cfg.rgbByLens[lensId]?.split(',')?.mapNotNull { it.trim().toIntOrNull() }
        if (values != null && values.size == 3) {
            cfg.rgbRed = values[0].coerceIn(0, 200)
            cfg.rgbGreen = values[1].coerceIn(0, 200)
            cfg.rgbBlue = values[2].coerceIn(0, 200)
        } else {
            cfg.rgbRed = 100
            cfg.rgbGreen = 100
            cfg.rgbBlue = 100
            cfg.rgbByLens[lensId] = "100,100,100"
        }
    }

    private fun showRgbSliders() {
        if (!idle()) return
        val lensId = if (cfg.cameraId == "5") activeCalibrationLensId ?: "5" else cfg.cameraId
        val lensName = runCatching { cam.cameraLabel(lensId) }.getOrDefault(lensId)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        fun addChannel(name: String, initial: Int, setValue: (Int) -> Unit) {
            val label = TextView(this).apply {
                text = "$name · ${initial}%"
                setTextColor(0xFFF3F0E8.toInt())
                textSize = 12f
            }
            val seek = SeekBar(this).apply {
                max = 200
                progress = initial.coerceIn(0, 200)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                        label.text = "$name · ${value}%"
                        if (fromUser) {
                            setValue(value.coerceIn(0, 200))
                            saveActiveLensRgb()
                            cfgDirty = true
                            applyBwLook()
                        }
                    }
                    override fun onStartTrackingTouch(bar: SeekBar?) {}
                    override fun onStopTrackingTouch(bar: SeekBar?) {
                        store.save("last", cfg)
                    }
                })
            }
            box.addView(label, LinearLayout.LayoutParams(MATCH, WRAP))
            box.addView(seek, LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(10) })
        }
        addChannel("RED", cfg.rgbRed) { cfg.rgbRed = it }
        addChannel("GREEN", cfg.rgbGreen) { cfg.rgbGreen = it }
        addChannel("BLUE", cfg.rgbBlue) { cfg.rgbBlue = it }
        MaterialAlertDialogBuilder(this)
            .setTitle("RGB channel controls · $lensName")
            .setMessage("Independent channel intensity · 100% is neutral · range 0–200%. Saved separately for each lens.")
            .setView(box)
            .setPositiveButton("Done") { _, _ ->
                saveActiveLensRgb()
                store.save("last", cfg)
                if (cfg.mode == 0) streamChanged() else applyLive()
            }
            .setNeutralButton("Reset to 100%") { _, _ ->
                cfg.rgbRed = 100
                cfg.rgbGreen = 100
                cfg.rgbBlue = 100
                saveActiveLensRgb()
                cfgDirty = true
                store.save("last", cfg)
                applyBwLook()
                if (cfg.mode == 0) streamChanged() else applyLive()
            }
            .show()
    }

    private fun showVideoContrastSlider(lensId: String = cfg.cameraId) {
        if (!idle()) return
        val lensName = runCatching { cam.cameraLabel(lensId) }.getOrDefault(lensId)
        val currentContrast = (cfg.videoContrastByLens[lensId] ?: cfg.videoContrast).coerceIn(0, 100)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }
        val label = TextView(this).apply {
            text = "$lensName · VIDEO CONTRAST · ${currentContrast}%"
            setTextColor(0xFFF3F0E8.toInt())
            textSize = 12f
        }
        val seek = SeekBar(this).apply {
            max = 100
            progress = currentContrast
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                    label.text = "$lensName · VIDEO CONTRAST · ${value}%"
                    if (fromUser) {
                        cfg.videoContrastByLens[lensId] = value.coerceIn(0, 100)
                        cfgDirty = true
                    }
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        }
        box.addView(label)
        box.addView(seek, LinearLayout.LayoutParams(MATCH, WRAP))
        MaterialAlertDialogBuilder(this)
            .setTitle("Video contrast · $lensName")
            .setMessage("Saved separately for this lens and independently from photo contrast. 0% leaves the image unchanged.")
            .setView(box)
            .setPositiveButton("Done") { _, _ ->
                cfgDirty = true
                store.save("last", cfg)
                if (lensId == cfg.cameraId) streamChanged()
            }
            .setNeutralButton("Reset to 10%") { _, _ ->
                cfg.videoContrastByLens[lensId] = 10
                cfgDirty = true
                store.save("last", cfg)
                if (lensId == cfg.cameraId) streamChanged()
                toast("$lensName video contrast reset to 10%")
            }
            .show()
    }

    private fun showVideoLensContrastPicker() {
        val ids = cam.cameraIds
        if (ids.isEmpty()) return
        choose("Video contrast · choose lens", ids.map { id ->
            val name = runCatching { cam.cameraLabel(id) }.getOrDefault(id)
            "$name · ${(cfg.videoContrastByLens[id] ?: cfg.videoContrast).coerceIn(0, 100)}%"
        }) { index -> showVideoContrastSlider(ids[index]) }
    }

    private fun showPhotoContrastSlider(lensId: String = cfg.cameraId) {
        if (!idle()) return
        val lensName = runCatching { cam.cameraLabel(lensId) }.getOrDefault(lensId)
        val currentContrast = (cfg.photoContrastByLens[lensId] ?: cfg.photoContrast).coerceIn(0, 100)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }
        val label = TextView(this).apply {
            text = "$lensName · PHOTO CONTRAST · ${currentContrast}%"
            setTextColor(0xFFF3F0E8.toInt())
            textSize = 12f
        }
        val seek = SeekBar(this).apply {
            max = 100
            progress = currentContrast
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                    label.text = "$lensName · PHOTO CONTRAST · ${value}%"
                    if (fromUser) {
                        cfg.photoContrastByLens[lensId] = value.coerceIn(0, 100)
                        cfgDirty = true
                    }
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        }
        box.addView(label)
        box.addView(seek, LinearLayout.LayoutParams(MATCH, WRAP))
        MaterialAlertDialogBuilder(this)
            .setTitle("Photo contrast · $lensName")
            .setMessage("Saved separately for this lens. 0% leaves the image unchanged.")
            .setView(box)
            .setPositiveButton("Done") { _, _ ->
                cfgDirty = true
                store.save("last", cfg)
                if (lensId == cfg.cameraId) applyLive()
            }
            .setNeutralButton("Reset to 10%") { _, _ ->
                cfg.photoContrastByLens[lensId] = 10
                cfgDirty = true
                store.save("last", cfg)
                if (lensId == cfg.cameraId) applyLive()
                toast("$lensName photo contrast reset to 10%")
            }
            .show()
    }

    private fun showLensContrastPicker() {
        val ids = cam.cameraIds
        if (ids.isEmpty()) return
        choose("Photo contrast · choose lens", ids.map { id ->
            val name = runCatching { cam.cameraLabel(id) }.getOrDefault(id)
            "$name · ${(cfg.photoContrastByLens[id] ?: cfg.photoContrast).coerceIn(0, 100)}%"
        }) { index -> showPhotoContrastSlider(ids[index]) }
    }

    private fun photoImageItems(): List<Pair<String, () -> Unit>> = listOf(
        highlightItem(),
        sensorOutputItem(),
        sensorSettingsItem(),
        edgeItem(false),
        "Contrast by lens: ${runCatching { cam.cameraLabel(cfg.cameraId) }.getOrDefault(cfg.cameraId)} · ${(cfg.photoContrastByLens[cfg.cameraId] ?: cfg.photoContrast).coerceIn(0, 100)}%" to { showLensContrastPicker() },
        "Fast moving objects: ${if (cfg.fastMovingObjects) "On" else "Off"} · Main lens only" to {
            if (cfg.cameraId != "0") {
                toast("Select the Main 1× lens to use Fast Moving Objects")
            } else if (!cam.manualSensor) {
                toast("Fast Moving Objects requires manual sensor exposure on this lens")
            } else {
                cfg.fastMovingObjects = !cfg.fastMovingObjects
                cfgDirty = true
                toast("Fast Moving Objects ${if (cfg.fastMovingObjects) "enabled" else "disabled"}")
            }
        },
        "Flat profile: ${if (cfg.flat) "On" else "Off"}" to {
            cfg.flat = !cfg.flat
            cfgDirty = true
            applyLive()
        },
        "Noise reduction: ${arrayOf("Minimal", "Standard", "High")[cfg.photoNr.coerceIn(0, 2)]}" to {
            choose("Noise reduction", listOf("Minimal (sharpest, more noise)", "Standard (phone default)", "High (smoother, a bit softer)")) {
                cfg.photoNr = it
                applyLive()
            }
        },
        "Anti-flicker: ${ANTIBAND[cfg.antiband.coerceIn(0, 3)]}" to {
            choose("Anti-flicker (Auto exposure only)", ANTIBAND) {
                cfg.antiband = it
                applyLive()
            }
        },
        "Chromatic aberration correction: ${if (cfg.chromaticAberrationCorrection) "On" else "Off"}" to {
            cfg.chromaticAberrationCorrection = !cfg.chromaticAberrationCorrection
            cfgDirty = true
            applyLive()
            toast("Chromatic aberration correction ${if (cfg.chromaticAberrationCorrection) "enabled" else "disabled"}")
        }
    )

    private fun photoFormatText(): String {
        val sz = runCatching { cam.captureSize() }.getOrNull()
        val mp = if (sz != null) "%.1fMP".format(sz.width * sz.height / 1e6) else "--"
        val m = when {
            cam.effMode() == 2 -> "ULTRA HDR"
            cfg.photoFormat == 3 && cam.ultraHdrAvailable && cfg.filterId == 0 && !cfg.flat && !cfg.upscale -> "ULTRA HDR"
            cfg.scene == 1 -> "NIGHT"
            cfg.scene == 2 -> "ASTRO"
            cfg.scene == 3 -> "HDR"
            cam.effMode() == 1 -> "RAW"
            else -> "JPEG"
        }
        val up = if (cfg.upscale) "\u2192 12.6MP" else ""
        return "$mp$up \u00B7 $m \u00B7 Q${cfg.photoQuality} \u25BE"
    }

    private fun videoFormatText() =
        "${resLabel()} \u00B7 ${cfg.fps}${if (cfg.fps > 60) " HS" else ""} \u00B7 ${codecLabel()}" +
            "\u00B7 ${cfg.bitrateMbps} Mbps \u25BE"

    private fun photoItems(): List<Pair<String, () -> Unit>> {
        val sz = runCatching { cam.captureSize() }.getOrNull()
        val mp = if (sz != null) "%.1f MP".format(sz.width * sz.height / 1e6) else "?"
        val mode = when (cam.effMode()) {
            2 -> "Ultra HDR (4-frame bracket)"
            1 -> "RAW develop"
            else -> if (cfg.photoFormat == 3 && cam.ultraHdrAvailable && cfg.filterId == 0 && !cfg.flat) {
                "Ultra HDR (native JPEG_R)"
            } else {
                "Phone JPEG"
            }
        }
        val lens = runCatching { cam.cameraLabel(cfg.cameraId) }.getOrDefault("?")
        return listOf(
            "Photo size: $mp" to { pickPhotoRes() },
            "Capture mode: $mode" to { pickCaptureMode() },
            "JPEG quality: ${cfg.photoQuality}" to { pickQuality() },
            "Scene: ${arrayOf("Normal", "Night (1 s, ISO 1000)", "Astro (5 min, ISO 100)")[cfg.scene.coerceIn(0, 2)]}" to { pickScene() },
            "Lens: $lens" to { pickLens() }
        )
    }

    private fun gridItems(): List<Pair<String, () -> Unit>> = listOf(
        "Grid: ${GridOverlayView.GRID_NAMES[cfg.grid.coerceIn(0, GridOverlayView.GRID_NAMES.size - 1)]}" to {
            choose("Grid", GridOverlayView.GRID_NAMES) {
                cfg.grid = it
                grid.grid = it
                grid.invalidate()
                applyLive()
                toast("Grid: ${GridOverlayView.GRID_NAMES[it]}")
            }
        },
        "Rotate Fibonacci / spiral" to {
            cfg.gridFlip = (cfg.gridFlip + 1) % 4
            applyLive()
        }
    )

    private fun toolsItems(): List<Pair<String, () -> Unit>> {
        val all = toolsItemsAll()
        if (cfg.mode != 1) return all
        return all.filterNot {
            it.first.startsWith("Preview quality") || it.first.startsWith("2x method") ||
                it.first.startsWith("Autofocus:")
        }
    }

    private fun toolsItemsAll(): List<Pair<String, () -> Unit>> = listOf(
        "Self-timer: ${if (cfg.timer == 0) "Off" else "${cfg.timer} s"}" to {
            choose("Self-timer", TIMERS.map { if (it == 0) "Off" else "$it seconds" }) {
                cfg.timer = TIMERS[it]
                applyLive()
            }
        },
        "Focus peaking: ${PEAK[cfg.peak.coerceIn(0, 3)]}" to {
            choose("Focus peaking sensitivity", PEAK) {
                cfg.peak = it
                applyLive()
            }
        },
        "Preview quality: ${cfg.previewP}p" to { pickPreview() },
        "2x method: ${if (cfg.zoomMethod == 0) "Zoom ratio" else "Crop region"}" to {
            cfg.zoomMethod = 1 - cfg.zoomMethod
            applyLive()
        },
        "Autofocus: ${if (cfg.afFast) "Fast" else "Smooth"}" to {
            cfg.afFast = !cfg.afFast
            applyLive()
        },
        "Eye autofocus for animals (head area): ${if (eyeAnimals()) "On" else "Off"}" to {
            getSharedPreferences("iris_ui", MODE_PRIVATE).edit().putBoolean("eye_animals", !eyeAnimals()).apply()
        },
        "Eye autofocus: ${if (cfg.faceAf) "On" else "Off"}" to {
            cfg.faceAf = !cfg.faceAf
            cfgDirty = true
            if (!cfg.faceAf) {
                eyeView.hide()
                cam.clearEyeFocus()
            }
            applyLive()
        },
        "Laptop monitor (Wi-Fi): ${if (monitor != null) "On — tap for connection" else "Off"}" to { toggleMonitor() },
        "Settings guide" to { SettingsGuide.show(this) },
        "Dolly Zoom (linked zoom + focus): ${if (zoomLinked) "On" else "Off"}" to {
            zoomLinked = !zoomLinked
            refreshUi()
            toast(if (zoomLinked) "Dolly Zoom enabled: set zoom A/B and focus A/B, then run the zoom rack" else "Dolly Zoom disabled")
        },
        "Chromatic aberration correction: ${if (cfg.chromaticAberrationCorrection) "On" else "Off"}" to {
            cfg.chromaticAberrationCorrection = !cfg.chromaticAberrationCorrection
            cfgDirty = true
            applyLive()
            toast("Chromatic aberration ISP correction ${if (cfg.chromaticAberrationCorrection) "enabled" else "disabled"}")
        },
        "Haptic feedback: ${if (cfg.haptics) "On" else "Off"}" to {
            cfg.haptics = !cfg.haptics
            cfgDirty = true
            toast("Haptic feedback ${if (cfg.haptics) "enabled" else "disabled"}")
            refreshUi()
        },
        "1.4x button: ${if (quick14()) "On" else "Off (back to 2x)"}" to {
            getSharedPreferences("iris_ui", MODE_PRIVATE).edit().putBoolean("btn14x", !quick14()).apply()
            refreshUi()
        },
        "Edit layout" to { setEditing(true) },
        "Phone capabilities" to { showCapabilities() }
    )

    // ---------- refresh ----------

    private fun refreshUi() {
        if (::root.isInitialized && cfg.mode != lastLayoutMode) {
            lastLayoutMode = cfg.mode
            root.postDelayed({ reapplyUnsavedDefaults() }, 150L)
        }
        val photo = cfg.mode == 1
        formatChip.text = "FORMAT ▾"
        setActive(formatChip, false)
        setActive(imageChip, cfg.sensorOutput || (cfg.mode == 0 && cfg.portraitVideo))
        setActive(filtersChip, cfg.filterId != 0)
        setActive(gridChip, cfg.grid != 0)
        setActive(toolsChip, false)
        modeChip.text = ""
        modeChip.contentDescription = if (photo) "Switch to video mode" else "Switch to photo mode"
        modeChip.textSize = 25f
        modeChip.setPadding(dp(10), dp(4), dp(10), dp(4))
        modeChip.minWidth = dp(48)
        modeChip.minHeight = dp(48)
        modeChip.gravity = Gravity.CENTER
        modeChip.setCompoundDrawablesRelativeWithIntrinsicBounds(
            null, null,
            if (photo) CameraModeIconDrawable(this, true) else CameraModeIconDrawable(this, false),
            null
        )
        setActive(modeChip, false)
        val pullVis = if (photo) View.GONE else View.VISIBLE
        if (::rackPanel.isInitialized) rackPanel.visibility = pullVis
        zoomPresetChips.forEach { (value, chip) ->
            val supported = value >= cam.zoomRange.lower - 0.01f && value <= cam.zoomHi() + 0.01f
            chip.visibility = if (cfg.mode == 0 && zoomControlsExpanded && supported) View.VISIBLE else View.GONE
        }
        zoomControlsChip.visibility = if (photo) View.GONE else View.VISIBLE
        if (::lensSelectorChip.isInitialized) refreshLensSelector()
        if (photo && zoomControlsExpanded) {
            zoomControlsExpanded = false
            zoomControlsChip.text = rackIndicator("ZOOM", rackTarget == 0)
            setActive(zoomControlsChip, false)
        }
        // Focus tools expand downward from AF only while manual focus is active.
        val mfToolsVis = if (!photo && cam.manualFocus) View.VISIBLE else View.GONE
        listOf(aChip, bChip, rackChip, rackTimeChip).forEach { it.visibility = mfToolsVis }
        val flashBlocked = photo && cfg.photoExposureMode != 0
        tTorch.text = if (flashBlocked) "\u26A1 N/A" else if (photo) "\u26A1 " + arrayOf("OFF", "ON", "AUTO")[cfg.flashMode.coerceIn(0, 2)] else "\u26A1"
        tTorch.alpha = if (flashBlocked) 0.45f else 1f
        tTorch.textSize = if (photo) 11f else 18f
        setRecLook(cam.recording)

        t2x.text = if (quick14()) "1.4x" else "2x"
        setActive(t2x, if (quick14()) q14Active() else cam.zoom >= 1.9f)
        setActive(tPeak, cfg.peak > 0)
        setActive(tFalse, falseOn)
        setActive(tTorch, if (photo) (cfg.flashMode != 0 && !flashBlocked) else cam.torch)
        tTimer.text = if (cfg.timer == 0) "TIMER" else "TIMER ${cfg.timer}s"
        applySliderWidths()
        if (::sharedRackTime.isInitialized) sharedRackTime.text = rackSeconds.toString() + "s"
        applyBwLook()
        recEdge.visibility = if (cam.recording) View.VISIBLE else View.GONE
        audioMeter.visibility = if (cfg.mode == 0) View.VISIBLE else View.GONE
        setActive(tTimer, cfg.timer > 0)

        afChip.text = if (cam.manualFocus) "MF" else if (cam.afLocked) "AF LOCK" else "AF"
        setActive(afChip, !cam.manualFocus)
        rackChip.text = if (rackToB) "RACK A\u2192B" else "RACK B\u2192A"
        setActive(rackChip, false)
        rackTimeChip.text = "${rackSeconds}s"
        setActive(rackTimeChip, false)
        slider.isEnabled = cam.minFocusDiopters > 0f
        slider.alpha = if (slider.isEnabled) 1f else 0.4f
        slider.invalidate()

        zoomGo.text = if (zoomToB) "\u25B6 A\u2192B" else "\u25B6 B\u2192A"
        setActive(zoomGo, false)
        zoomTime.text = "${zoomSeconds}s"
        setActive(zoomTime, false)
        setActive(zoomLink, zoomLinked)
        zoomLabel.text = rackIndicator("ZOOM", rackTarget == 0)
        zoomControlsChip.text = rackIndicator(if (zoomControlsExpanded) fmtZoom(cam.zoom) + " ◂" else "ZOOM", rackTarget == 0)
        setActive(zoomControlsChip, zoomControlsExpanded)
        expGo.text = if (expToB) "\u25B6 A\u2192B" else "\u25B6 B\u2192A"
        setActive(expGo, false)
        expTime.text = "${expSeconds}s"
        setActive(expTime, false)

        lockText.text = listOfNotNull(
            if (cam.aeLock) "AE LOCK" else null,
            if (cam.awbLock) "AWB LOCK" else null
        ).joinToString("   ")

        grid.grid = cfg.grid
        grid.ratio = cam.effRatio()
        grid.flip = cfg.gridFlip
        val showFalse = falseOn && !cam.recording
        val gpuPreview = cam.previewGlActive
        // GPU preview: peaking and false colour are drawn by the shader. Otherwise the CPU overlays are used.
        cam.grade.peak = cfg.peak.coerceIn(0, 3)
        cam.grade.falseColor = showFalse
        cam.grade.portraitPeak = cam.portraitVideoActive()
        cam.grade.clean = monitor != null
        falseView.visibility = if (showFalse && !gpuPreview) View.VISIBLE else View.GONE
        falseLegend.visibility = if (showFalse) View.VISIBLE else View.GONE
        peakView.visibility = if (cfg.peak > 0 && !gpuPreview) View.VISIBLE else View.GONE

        syncExpSlider()
        refreshReadouts()
        updateSmartIsoWarning()
    }

    private fun updateSmartIsoWarning() {
        val show = cfg.mode == 1 && cfg.photoExposureMode == 1 && cam.smartIsoNeedsHigh()
        smartIsoWarning.visibility = if (show) View.VISIBLE else View.GONE
        val eligibleFaceCount = cam.liveFaceCount in 1..2
        val confirmed = cam.hasValidAutoPortraitConfirmation()
        facePortraitStatus.text = if (confirmed) {
            "Face detected, portrait mode at 50% active."
        } else {
            "Face detected — Tap to enable Portrait Mode."
        }
        facePortraitStatus.visibility = if (cfg.mode == 1 && eligibleFaceCount) View.VISIBLE else View.GONE
    }

    private fun refreshReadouts() {
        val manual = manualExposureActive()
        val modeLabel = if (cfg.mode == 1) photoExposureModeLabel() else if (manual) "MANUAL" else "AUTO"
        setT(rMode.value, modeLabel)
        setC(rMode.value, if (modeLabel == "AUTO") Color.WHITE else AMBER)
        val iso = if (manual) cfg.iso else cam.liveIso
        setT(rIso.value, if (iso > 0) "$iso" else "--")
        setC(rIso.value, if (manual) AMBER else Color.WHITE)
        val sd = if (manual) cfg.shutterDenom else cam.liveShutterDenom
        setT(rShutter.value, if (sd > 0) "1/$sd" else "--")
        setC(rShutter.value, if (manual) AMBER else Color.WHITE)
        setT(rEv.value, if (manual) "--" else "%+.1f".format(cfg.ev * cam.evStepEv))
        setT(rAe.value, if (cam.aeLock) "LOCK" else "OFF")
        setC(rAe.value, if (cam.aeLock) AMBER else Color.WHITE)
        setT(rWb.value, if (cam.awbLock) "LOCK" else "AUTO")
        setC(rWb.value, if (cam.awbLock) AMBER else Color.WHITE)
        val shownIso = if (manual) cfg.iso else cam.liveIso
        val shownShutter = if (manual) cfg.shutterDenom else cam.liveShutterDenom
        setT(rMode.value, if (cfg.mode == 1) photoExposureModeLabel() else if (manual) "MANUAL" else "AUTO")
        setC(rMode.value, if (manual || (cfg.mode == 1 && cfg.photoExposureMode == 1)) AMBER else Color.WHITE)
        setT(rIso.value, if (shownIso > 0) shownIso.toString() else "--")
        setC(rIso.value, if (manual) AMBER else Color.WHITE)
        setT(rShutter.value, if (shownShutter > 0) "1/$shownShutter" else "--")
        setC(rShutter.value, if (manual) AMBER else Color.WHITE)
        rIso.box.alpha = if (manual) 1f else 0.72f
        rShutter.box.alpha = if (manual) 1f else 0.72f
        exposureSummary.orientation = LinearLayout.HORIZONTAL
    }

    /** Re-points the exposure slider at EV (Auto) or ISO (Manual). */
    private fun syncExpSlider() {
        val manual = manualExposureActive()
        if (expSliderManual != manual) {
            expSliderManual = manual
            expSlider.markA = null
            expSlider.markB = null
            if (manual) {
                val r = cam.isoRange
                expSlider.configure(
                    r.lower.toFloat(), r.upper.toFloat(), true,
                    listOf(100f, 200f, 400f, 800f, 1600f, 3200f)
                ) { "${it.toInt()}" }
            } else {
                expSlider.configure(-2f, 2f, false, listOf(-2f, -1f, 0f, 1f, 2f)) { "%+.0f".format(it) }
            }
        }
        expSlider.setZoomSilently(if (manual) cfg.iso.toFloat() else cfg.ev * cam.evStepEv)
    }

    private fun refreshZoomSlider() {
        // The visible zoom control is deliberately limited to the requested 1×–7× range.
        val maxZoom = cam.zoomHi().coerceAtLeast(1f).coerceAtMost(7f)
        zoomSlider.configure(
            1f, maxZoom, true, listOf(1f, 2f, 3f, 5f, 7f).filter { it <= maxZoom + 0.01f }
        ) { fmtZoom(it) }
        zoomSlider.setZoomSilently(cam.zoom.coerceIn(1f, maxZoom))
    }

    private fun lensIdForLabel(label: String): String = when (label) {
        "1×" -> "0"
        "2.7×" -> "3"
        "0.7×" -> "2"
        else -> ""
    }

    private fun currentLensLabel(): String = when (cfg.cameraId) {
        "3" -> "2.7×"
        "2" -> "0.7×"
        else -> "1×"
    }

    /** Cycle 1× main → 0.7× ultrawide → 2.7× telephoto, skipping unavailable IDs. */
    private fun cyclePhysicalLens() {
        val order = listOf("0", "2", "3").filter { it in cam.cameraIds }
        if (order.isEmpty()) {
            toast("No supported rear lenses are available")
            return
        }
        val current = order.indexOf(cfg.cameraId)
        val next = if (current < 0) order.first() else order[(current + 1) % order.size]
        switchLens(next)
    }

    private fun refreshLensSelector() {
        if (!::lensSelectorChip.isInitialized) return
        // This control is exclusively for the three physical rear lenses.
        // Hide it while the selfie or logical multi-camera is selected.
        val isCycleLens = cfg.cameraId == "0" || cfg.cameraId == "2" || cfg.cameraId == "3"
        lensSelectorChip.visibility = if (isCycleLens) View.VISIBLE else View.GONE
        if (!isCycleLens) return
        lensSelectorChip.text = currentLensLabel()
        lensSelectorChip.contentDescription = "Current lens " + currentLensLabel() + ". Tap to switch lenses."
    }

    private fun switchLens(id: String) {
        if (!idle() || id !in cam.cameraIds || cfg.cameraId == id) return
        saveActiveLensRgb()
        cfg.cameraId = id
        activeCalibrationLensId = if (id == "5") null else id
        loadLensRgb(cfg.cameraId)
        cfg.photoW = 0
        cfg.photoH = 0
        store.save("last", cfg)
        lensSelectorExpanded = false
        beginCameraTransition()
        cam.reopen()
        refreshLensSelector()
        refreshUi()
    }

    private fun idle(): Boolean {
        if (::transitionCover.isInitialized && transitionCover.visibility == View.VISIBLE) {
            toast("Camera is switching. Please wait.")
            return false
        }
        if (cam.recording || cam.busy || cam.jobs > 0) {
            toast(if (cam.busy || cam.jobs > 0) "Wait for the photo to finish" else "Stop recording first")
            return false
        }
        return true
    }

    private fun applyLive() {
        store.save("last", cfg)
        cam.updateRepeating()
        refreshUi()
    }

    private fun streamChanged() {
        store.save("last", cfg)
        beginCameraTransition()
        cam.reconfigure()
        refreshUi()
    }

    // ---------- pickers ----------

    private fun pickRes() {
        if (!idle()) return
        val available = cam.sizes
        if (available.isEmpty()) return
        // 4K, 3K, 1440p and 1080p. A size the camera lists is recorded natively; 3K and 1440p fall back to
        // being rendered by the GPU from the next larger camera size when the camera doesn't list them.
        val preferred = listOf(2160, 1728, 1440, 1080)
        class ResChoice(val source: android.util.Size, val outH: Int, val label: String)
        val choices = preferred.mapNotNull { h ->
            val native = available.firstOrNull { it.height == h }
            if (native != null) {
                ResChoice(native, 0, "${heightLabel(h)}  (${native.width}\u00D7${native.height})")
            } else {
                val src = available.filter { it.height > h }.minByOrNull { it.height }
                if (src == null) null else {
                    val w = ((h * 16 / 9) / 2) * 2
                    ResChoice(src, h, "${heightLabel(h)}  (${w}\u00D7${h})  \u00B7 rendered from ${heightLabel(src.height)}")
                }
            }
        }
        if (choices.isEmpty()) return
        choose("Resolution", choices.map { it.label }) {
            val c = choices[it]
            cfg.width = c.source.width
            cfg.height = c.source.height
            cfg.outH = c.outH
            streamChanged()
        }
    }

    private fun pickAspectRatio() {
        if (!idle()) return
        choose("Aspect ratio", Ratios.NAMES) {
            cfg.ratio = it
            lastLandscapeRatio = it
            getSharedPreferences("videocam", MODE_PRIVATE).edit().putInt("lastLandscapeRatio", it).apply()
            if (it > 0 && cfg.fps > 60) {
                cfg.fps = 30
                toast("Cinematic aspect ratios record up to 60 fps; switched to 30 fps")
            }
            streamChanged()
        }
    }

    private fun pickFps() {
        if (!idle()) return
        val supportedFps = cam.fpsList
        val l = if (cfg.portrait) listOf(24, 30, 60).filter { supportedFps.contains(it) } else supportedFps
        if (l.isEmpty()) return
        choose("Frame rate", l.map { if (it > 60) "$it fps (high-speed, no audio)" else "$it fps" }) {
            cfg.fps = l[it]
            streamChanged()
        }
    }

    private fun pickBitrate() {
        if (!idle()) return
        choose("Bitrate", BITRATES.map { "$it Mbps" }) {
            cfg.bitrateMbps = BITRATES[it]
            streamChanged()
        }
    }

    private fun switchMode() {
        if (!idle()) return
        cancelCountdown()
        cfg.mode = 1 - cfg.mode
        store.save("last", cfg)
        updateOrientationMode()
        updateAudioTap()
        rebuildSamplers()
        beginCameraTransition()
        cam.reconfigure()
        loadLatestClip()
        refreshUi()
    }

    private fun cycleFlash() {
        if (!cam.flashAvail) {
            toast("This lens has no flash")
            return
        }
        if (cfg.photoExposureMode != 0) {
            toast("Flash is not available in ${if (cfg.photoExposureMode == 1) "Smart" else "Manual"} exposure mode. Switch to Auto to use it.")
            return
        }
        cfg.flashMode = (cfg.flashMode + 1) % 3
        applyLive()
    }

    private fun pickPhotoRes() {
        if (!idle()) return
        if (cfg.photoW > 0 && cfg.photoH > 0 &&
            cfg.photoW.toLong() * cfg.photoH < 6_000_000L && !(cfg.photoW == 1920 && cfg.photoH == 1080)) {
            cfg.photoW = 0
            cfg.photoH = 0
            streamChanged()
        }
        val allSizes = cam.captureSizes()
        // Photo sizes of at least 6 megapixels, plus 2.07 MP (1920x1080).
        val s = allSizes.filter {
            it.width.toLong() * it.height >= 6_000_000L || (it.width == 1920 && it.height == 1080)
        }.sortedByDescending { it.width.toLong() * it.height }
        if (s.isEmpty()) {
            toast("This lens does not report a photo size of 6 MP or higher")
            return
        }
        if (s.size == 1) {
            cfg.photoW = s[0].width
            cfg.photoH = s[0].height
            streamChanged()
            toast("Only one photo size of 6 MP or higher is available")
            return
        }
        choose(
            "Photo size",
            s.map {
                val big = it.width.toLong() * it.height > cam.lensSafeArea
                "%.2f MP  (%d\u00D7%d)%s".format(it.width * it.height / 1e6, it.width, it.height, if (big) "  \u00B7 main lens only" else "")
            }
        ) {
            cfg.photoW = s[it].width
            cfg.photoH = s[it].height
            if (s[it].width.toLong() * s[it].height > cam.lensSafeArea) {
                toast("At this size the zoom lenses can't shoot, so zoomed photos are cropped from the main lens")
            }
            streamChanged()
        }
    }

    private fun pickScene() {
        if (!idle()) return
        choose(
            "Scene",
            listOf(
                "Normal",
                "Night \u2014 1 s, ISO 1000 (use a tripod)",
                "Astro \u2014 5 min, ISO 100 (tripod, stars will trail slightly)"
            )
        ) {
            cfg.scene = arrayOf(0, 1, 2)[it]
            streamChanged()
        }
    }

    private fun pickCaptureMode() {
        if (!idle()) return
        val modes = buildList {
            add("Phone JPEG (+ lens colour trim)" to 0)
            add("RAW develop — true colour (lenses with RAW)" to 1)
            add("Ultra HDR — 4-frame bracket (needs manual exposure on the lens)" to 2)
            if (cam.ultraHdrAvailable) add("Ultra HDR — native JPEG_R with HDR gain map" to 3)
        }
        choose("Capture mode", modes.map { it.first }) {
            cfg.photoFormat = modes[it].second
            if (cfg.photoFormat == 2 || cfg.photoFormat == 3) cfg.scene = 0
            cfg.photoW = 0
            cfg.photoH = 0
            streamChanged()
        }
    }

    private fun pickQuality() {
        choose("JPEG quality", JPEGQ.map { "$it" }) {
            cfg.photoQuality = JPEGQ[it]
            applyLive()
        }
    }

    private fun showTrimDialog() {
        val id = cfg.cameraId
        val t = store.trim(id)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(10))
        }
        fun addSlider(title: String, max: Int, start: Int, fmt: (Int) -> String, set: (Int) -> Unit) {
            val lab = TextView(this).apply {
                text = title + ": " + fmt(start)
                setTextColor(Color.WHITE)
            }
            val sb = SeekBar(this).apply {
                this.max = max
                progress = start
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sk: SeekBar, p: Int, fromUser: Boolean) {
                        lab.text = title + ": " + fmt(p)
                        set(p)
                        store.saveTrim(id, t)
                    }

                    override fun onStartTrackingTouch(sk: SeekBar) {}
                    override fun onStopTrackingTouch(sk: SeekBar) {}
                })
            }
            box.addView(lab)
            box.addView(sb)
        }
        addSlider("Saturation", 80, ((t.sat - 0.6f) * 100).roundToInt().coerceIn(0, 80),
            { "%.2f".format(0.6f + it / 100f) }) { t.sat = 0.6f + it / 100f }
        addSlider("Warmth", 200, ((t.warm + 1f) * 100).roundToInt().coerceIn(0, 200),
            { "%+.2f".format((it - 100) / 100f) }) { t.warm = (it - 100) / 100f }
        addSlider("Tint (green \u2190 \u2192 magenta)", 200, ((t.tint + 1f) * 100).roundToInt().coerceIn(0, 200),
            { "%+.2f".format((it - 100) / 100f) }) { t.tint = (it - 100) / 100f }
        addSlider("Contrast", 40, ((t.contrast - 0.8f) * 100).roundToInt().coerceIn(0, 40),
            { "%.2f".format(0.8f + it / 100f) }) { t.contrast = 0.8f + it / 100f }
        MaterialAlertDialogBuilder(this)
            .setTitle("Colour trim: " + runCatching { cam.cameraLabel(id) }.getOrDefault(id))
            .setView(box)
            .setPositiveButton("Done", null)
            .setNeutralButton("Reset") { _, _ ->
                store.saveTrim(id, Trim())
                toast("Reset")
            }
            .show()
    }

    private fun lensOf(name: String): String? = Regex("_L(\\w+)\\.").find(name)?.groupValues?.get(1)

    private fun smallBitmap(uri: Uri): Bitmap? = try {
        contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = 8 })
        }
    } catch (e: Exception) {
        null
    }

    private fun matchLensColour() {
        val photos = queryPhotos(30)
        if (photos.size < 2) {
            toast("Take one photo of the same scene with each lens first")
            return
        }
        val labels = photos.map { it.second }
        choose("1) Reference photo (the colours you like, e.g. main lens)", labels) { ri ->
            choose("2) Photo to correct (another lens, same scene)", labels) { ti ->
                applyMatch(photos[ri], photos[ti])
            }
        }
    }

    private fun applyMatch(ref: Pair<Uri, String>, tar: Pair<Uri, String>) {
        val lens = lensOf(tar.second)
        if (lens == null) {
            toast("Can't tell which lens took that photo")
            return
        }
        val rb = smallBitmap(ref.first)
        val tb = smallBitmap(tar.first)
        if (rb == null || tb == null) {
            toast("Couldn't read the photos")
            return
        }
        val rs = ColorTrim.stats(rb)
        val ts = ColorTrim.stats(tb)
        val t = store.trim(lens)
        t.sat = (t.sat * rs.sat / ts.sat).coerceIn(0.6f, 1.4f)
        t.warm = (t.warm + (rs.rbLog - ts.rbLog) / 0.24f).coerceIn(-1f, 1f)
        t.tint = (t.tint - (rs.gLog - ts.gLog) / 0.08f).coerceIn(-1f, 1f)
        store.saveTrim(lens, t)
        toast("Lens $lens trim: saturation %.2f, warmth %+.2f, tint %+.2f".format(t.sat, t.warm, t.tint))
    }

    private fun pickCodec() {
        if (!idle()) return
        choose("Codec", listOf("H.264 (easy to edit)", "H.265 (smaller files)")) {
            cfg.hevc = it == 1
            streamChanged()
        }
    }

    private fun pickAudio() {
        if (!idle()) return
        choose("Audio source", AUDIO) {
            cfg.audioSource = it
            streamChanged()
        }
    }

    private fun pickPreview() {
        if (!idle()) return
        choose("Preview quality (recording is unaffected)", listOf("480p (lowest load)", "720p", "1080p")) {
            cfg.previewP = listOf(480, 720, 1080)[it]
            streamChanged()
        }
    }

    private fun pickLens() {
        if (!idle()) return
        val ids = cam.cameraIds
        if (ids.isEmpty()) return
        choose("Lens", ids.map { cam.cameraLabel(it) }) {
            saveActiveLensRgb()
            cfg.cameraId = ids[it]
            activeCalibrationLensId = if (cfg.cameraId == "5") null else cfg.cameraId
            loadLensRgb(cfg.cameraId)
            cfg.photoW = 0
            cfg.photoH = 0
            store.save("last", cfg)
            beginCameraTransition()
            cam.reopen()
            refreshUi()
        }
    }

    private fun pickMic() {
        if (!idle()) return
        val m = cam.mics()
        choose("Microphone", listOf("Auto") + m.map { cam.micLabel(it) }) {
            cfg.micId = if (it == 0) -1 else m[it - 1].id
            streamChanged()
        }
    }

    private fun pickEv() {
        if (manualExposureActive()) {
            toast("EV is unavailable in Manual exposure")
            return
        }
        val o = cam.evOptions()
        choose("Exposure compensation", o.map { it.second }) {
            cfg.ev = o[it].first
            applyLive()
        }
    }

    private fun pickShutter() {
        if (!manualExposureActive()) {
            toast("Switch EXPOSURE to Manual to set the shutter")
            return
        }
        val o = cam.shutterOptions()
        if (o.isEmpty()) return
        choose("Shutter speed", o.map { "1/$it  (${(360.0 * cfg.fps / it).roundToInt()}\u00B0)" }) {
            cfg.shutterDenom = o[it]
            applyLive()
        }
    }

    private fun pickIso() {
        if (!manualExposureActive()) {
            toast("Switch EXPOSURE to Manual to set ISO")
            return
        }
        val r = cam.isoRange
        val o = ISO_STEPS.filter { it >= r.lower && it <= r.upper }
        if (o.isEmpty()) return
        choose("ISO", o.map { "$it" }) {
            cfg.iso = o[it]
            applyLive()
        }
    }

    private fun showCapabilities() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Phone capabilities")
            .setMessage(if (cfg.mode == 1) cam.sensorReport() else cam.capabilitiesReport())
            .setPositiveButton("OK", null)
            .show()
    }

    // ---------- presets / pulls ----------

    private fun savePreset(i: Int) {
        store.save("preset$i", cfg)
        toast("Saved preset P$i")
    }

    private fun loadPreset(i: Int) {
        if (!idle()) return
        val p = store.load("preset$i")
        if (p == null) {
            toast("P$i is empty")
            return
        }
        cfg.copyFrom(p)
        store.save("last", cfg)
        beginCameraTransition()
        cam.reopen()
        refreshUi()
        toast("Loaded P$i")
    }

    private fun doRack() {
        val a = slider.markA
        val b = slider.markB
        if (a == null || b == null) {
            toast("Set focus A and B first")
            return
        }
        if (cam.minFocusDiopters <= 0f) {
            toast("This lens has fixed focus")
            return
        }
        if (rackToB) cam.rack(a, b, rackSeconds * 1000L) else cam.rack(b, a, rackSeconds * 1000L)
        rackToB = !rackToB
        refreshUi()
    }

    private fun rackIndicator(label: String, active: Boolean): CharSequence {
        if (!active) return label
        return SpannableString("$label  ●").apply {
            setSpan(ForegroundColorSpan(0xFFD0BCFF.toInt()), length - 1, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun setRackTarget(target: Int) {
        rackTarget = target.coerceIn(0, 1)
        if (!::rackTargetLabel.isInitialized) return
        rackTargetLabel.text = if (rackTarget == 0) "ZOOM" else "EXPOSURE"
        zoomLabel.text = rackIndicator("ZOOM", rackTarget == 0)
        expLabel.text = rackIndicator("EXPOSURE", rackTarget == 1)
        zoomControlsChip.text = rackIndicator("ZOOM", rackTarget == 0)
        exposureControlsChip.text = "•••"
        setActive(zoomLabel, false)
        setActive(expLabel, false)
    }

    private fun setSharedRackMark(isA: Boolean) {
        if (rackTarget == 0) {
            if (isA) zoomSlider.markA = cam.zoom else zoomSlider.markB = cam.zoom
            zoomSlider.invalidate()
            toast("Zoom " + (if (isA) "A" else "B") + " set")
        } else {
            val value = if (manualExposureActive()) cfg.iso.toFloat() else cfg.ev * cam.evStepEv
            if (isA) expSlider.markA = value else expSlider.markB = value
            expSlider.invalidate()
            toast("Exposure " + (if (isA) "A" else "B") + " set")
        }
        refreshUi()
    }
    private fun doZoomPull() {
        val a = zoomSlider.markA
        val b = zoomSlider.markB
        if (a == null || b == null) {
            toast("Set zoom A and B first")
            return
        }
        val ms = rackSeconds * 1000L
        if (zoomLinked) {
            val fa = slider.markA
            val fb = slider.markB
            if (fa == null || fb == null || cam.minFocusDiopters <= 0f) {
                toast("Set focus A and B first (and use a lens with focus control)")
                return
            }
            if (zoomToB) cam.rack(fa, fb, ms) else cam.rack(fb, fa, ms)
        }
        if (zoomToB) cam.zoomPull(a, b, ms) else cam.zoomPull(b, a, ms)
        zoomToB = !zoomToB
        refreshUi()
    }

    private fun manualExposureActive(): Boolean = if (cfg.mode == 1) cfg.photoExposureMode == 2 else cfg.manualExposure

    private fun photoExposureModeLabel(): String = when (cfg.photoExposureMode) { 1 -> "SMART"; 2 -> "MANUAL"; else -> "AUTO" }

    private fun applyExposureValue(v: Float) {
        if (manualExposureActive()) {
            val ni = v.roundToInt().coerceIn(cam.isoRange.lower, cam.isoRange.upper)
            if (ni == cfg.iso) return
            cfg.iso = ni
        } else {
            val er = cam.evRange
            val ne = (v / cam.evStepEv).roundToInt().coerceIn(er.lower, er.upper)
            if (ne == cfg.ev) return
            cfg.ev = ne
        }
        cfgDirty = true
        cam.updateRepeating()
        refreshReadouts()
    }

    private fun cancelExpPull() {
        expAnim?.cancel()
        expAnim = null
    }

    private fun doExpPull() {
        val a = expSlider.markA
        val b = expSlider.markB
        if (a == null || b == null) {
            toast("Set exposure A and B first")
            return
        }
        val from = if (expToB) a else b
        val to = if (expToB) b else a
        expToB = !expToB
        cancelExpPull()
        val manual = manualExposureActive()
        expAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = rackSeconds * 1000L
            interpolator = LinearInterpolator()
            addUpdateListener {
                val lin = it.animatedValue as Float
                val t = lin * lin * (3f - 2f * lin) // eases in and out, so the start and end of a pull are not abrupt
                val v = if (manual && from > 0f && to > 0f) from * (to / from).pow(t) else from + (to - from) * t
                applyExposureValue(v)
                expSlider.setZoomSilently(v)
            }
            start()
        }
        refreshUi()
    }

    // ---------- record + timer ----------

    private val countdownTick = object : Runnable {
        override fun run() {
            countdown--
            if (countdown <= 0) {
                countdownText.visibility = View.GONE
                fire()
            } else {
                countdownText.text = "$countdown"
                ui.postDelayed(this, 1000)
            }
        }
    }

    private fun cancelCountdown() {
        ui.removeCallbacks(countdownTick)
        countdown = 0
        if (::countdownText.isInitialized) countdownText.visibility = View.GONE
    }

    private fun toggleRec() {
        if (cam.recording) {
            cam.stopRecording()
            return
        }
        if (countdown > 0) {
            cancelCountdown()
            toast("Timer cancelled")
            return
        }
        if (cfg.timer > 0) {
            countdown = cfg.timer
            countdownText.text = "$countdown"
            countdownText.visibility = View.VISIBLE
            ui.postDelayed(countdownTick, 1000)
        } else {
            fire()
        }
    }

    private fun takePhotoWithSmartIso() {
        if (cfg.photoExposureMode != 1) {
            cam.takePhoto(false)
            return
        }
        if (!cam.smartIsoSupported) {
            toast("Smart mode isn't supported on this lens. Switch to AUTO or choose a supported lens.")
            refreshUi()
            return
        }
        if (cfg.scene != 0 || cfg.fastMovingObjects || cfg.flashMode != 0) {
            toast("Smart exposure needs Normal scene, flash off and Fast Moving Objects off")
            cam.takePhoto(false)
            return
        }
        updateSmartIsoWarning()
        // The capture controller raises ISO automatically after reaching 1/33 s.
        cam.takePhoto(false)
    }

    private fun fire() {
        if (cfg.mode == 1) takePhotoWithSmartIso() else cam.startRecording()
    }

    // ---------- gestures ----------

    private fun setupGestures() {
        val gd = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                tapFocus(e, false)
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                tapFocus(e, true)
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (e.x < root.width / 2f) cam.toggleAeLock() else cam.toggleAwbLock()
                return true
            }
        })
        val sd = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                cam.cancelZoomPull()
                cam.setZoom(cam.zoom * d.scaleFactor)
                return true
            }
        })
        root.setOnTouchListener { _, ev ->
            if (!editing) {
                sd.onTouchEvent(ev)
                if (!sd.isInProgress) gd.onTouchEvent(ev)
            }
            true
        }
    }

    private fun tapFocus(e: MotionEvent, lock: Boolean) {
        val nx = (e.x - tv.left) / tv.width
        val ny = (e.y - tv.top) / tv.height
        if (nx !in 0f..1f || ny !in 0f..1f) return
        cam.focusAt(nx, ny, lock)
        showFocusMark(e.x, e.y, lock)
    }

    private fun showFocusMark(x: Float, y: Float, lock: Boolean) {
        val p = focusMark.layoutParams as FrameLayout.LayoutParams
        p.leftMargin = (x - dp(32)).toInt()
        p.topMargin = (y - dp(32)).toInt()
        focusMark.layoutParams = p
        (focusMark.background as GradientDrawable)
            .setStroke(dp(2), if (lock) AMBER else Color.WHITE)
        focusMark.animate().cancel()
        focusMark.alpha = 1f
        focusMark.animate().alpha(0f).setStartDelay(900).setDuration(400).start()
    }

    // ---------- clips ----------

    private fun queryClips(limit: Int): List<Pair<Uri, String>> {
        val res = ArrayList<Pair<Uri, String>>()
        val proj = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DURATION
        )
        try {
            contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, proj,
                "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?", arrayOf("DCIM/Iris Cam/%"),
                "${MediaStore.Video.Media.DATE_ADDED} DESC"
            )?.use { c ->
                while (c.moveToNext() && res.size < limit) {
                    val id = c.getLong(0)
                    val name = c.getString(1)
                    val secs = c.getLong(2) / 1000
                    res.add(
                        ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id) to
                            "$name  \u00B7  ${secs / 60}:${"%02d".format(secs % 60)}"
                    )
                }
            }
        } catch (_: Exception) {
        }
        return res
    }

    private fun queryPhotos(limit: Int): List<Pair<Uri, String>> {
        val res = ArrayList<Pair<Uri, String>>()
        val proj = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME)
        try {
            contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, proj,
                "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ? AND ${MediaStore.Images.Media.MIME_TYPE} LIKE ?",
                arrayOf("DCIM/Iris Cam/%", "image/%"),
                "${MediaStore.Images.Media.DATE_ADDED} DESC"
            )?.use { c ->
                while (c.moveToNext() && res.size < limit) {
                    res.add(
                        ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(0)) to
                            c.getString(1)
                    )
                }
            }
        } catch (_: Exception) {
        }
        return res
    }

    private fun loadLatestClip() {
        val c = (if (cfg.mode == 1) queryPhotos(1) else queryClips(1)).firstOrNull()
        lastClip = c?.first
        if (c == null) {
            thumb.setImageDrawable(null)
            return
        }
        Thread {
            try {
                val bmp = contentResolver.loadThumbnail(c.first, android.util.Size(192, 192), null)
                runOnUiThread { thumb.setImageBitmap(bmp) }
            } catch (_: Exception) {
            }
        }.start()
    }

    private fun openClip(uri: Uri) {
        val mime = contentResolver.getType(uri) ?: if (cfg.mode == 1) "image/jpeg" else "video/mp4"
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
        val photosIntent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .setPackage("com.google.android.apps.photos")
            .addFlags(flags)
        val fallbackIntent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .addFlags(flags)
        try {
            // Prefer Google Photos explicitly; fall back to Android's normal media handler
            // when Google Photos is not installed or cannot handle this particular item.
            if (photosIntent.resolveActivity(packageManager) != null) {
                startActivity(photosIntent)
            } else {
                startActivity(fallbackIntent)
            }
        } catch (_: Exception) {
            try {
                startActivity(fallbackIntent)
            } catch (_: Exception) {
                toast("No gallery or media app found")
            }
        }
    }

    private fun openLast() {
        val u = lastClip
        if (u == null) toast("No clips yet") else openClip(u)
    }

    private fun showClips() {
        val clips = if (cfg.mode == 1) queryPhotos(30) else queryClips(30)
        if (clips.isEmpty()) {
            toast("No clips yet")
            return
        }
        choose(if (cfg.mode == 1) "Recent photos" else "Recent clips", clips.map { it.second }) { openClip(clips[it].first) }
    }

    // ---------- monitoring ----------

    private fun storageText(): String {
        val free = StatFs(Environment.getExternalStorageDirectory().path).availableBytes
        if (cfg.mode == 1) return "%.0f GB free \u00B7 %d%%".format(free / 1e9, batteryPct)
        val audio = if (cfg.fps > 60) 0L else 256_000L
        val bytesPerSec = (cfg.bitrateMbps * 1_000_000L + audio) / 8
        val secs = free / bytesPerSec
        val t = if (secs >= 3600) "${secs / 3600}h${secs % 3600 / 60}m" else "${secs / 60}m"
        return "%.0f GB \u00B7 %s \u00B7 %d%%".format(free / 1e9, t, batteryPct)
    }

    private fun levelPct(): Int {
        val a = cam.level()
        if (a <= 0) return 0
        val db = 20 * log10(a / 32767.0)
        return ((db + 60) / 60 * 100).roundToInt().coerceIn(0, 100)
    }

    private fun falseColor(v: Int): Int {
        val p = v / 255.0 * 100
        return when {
            p < 2 -> 0xFF7B1FA2.toInt()
            p < 8 -> 0xFF1565C0.toInt()
            p in 38.0..48.0 -> 0xFF2E7D32.toInt()
            p in 55.0..68.0 -> 0xFFF48FB1.toInt()
            p in 90.0..97.0 -> 0xFFFDD835.toInt()
            p > 97 -> 0xFFE53935.toInt()
            else -> Color.rgb(v, v, v)
        }
    }

    /** The preview copy comes out portrait-shaped; turn it into the upright landscape picture on screen. */
    private fun rotateToLandscape(src: IntArray, sw: Int, sh: Int, dst: IntArray, ccw: Boolean) {
        for (y in 0 until sh) {
            for (x in 0 until sw) {
                val v = src[y * sw + x]
                if (ccw) dst[(sw - 1 - x) * sh + y] = v else dst[x * sh + (sh - 1 - y)] = v
            }
        }
    }

    private fun isCcw() = (tv.display?.rotation ?: Surface.ROTATION_90) != Surface.ROTATION_270

    private fun sampleFalseColor() {
        if (!tv.isAvailable || !fcBusy.compareAndSet(false, true)) return
        try {
            tv.getBitmap(fcSrc)
            fcSrc.getPixels(fcSrcPx, 0, fcSw, 0, 0, fcSw, fcSh)
            val ccw = isCcw()
            val por = isPortrait()
            procExec.execute {
                try {
                    for (i in fcSrcPx.indices) {
                        val p = fcSrcPx[i]
                        val l = (77 * ((p shr 16) and 0xFF) + 150 * ((p shr 8) and 0xFF) + 29 * (p and 0xFF)) shr 8
                        fcSrcPx[i] = fcLut[l.coerceIn(0, 255)]
                    }
                    if (por) {
                        fcBmp.setPixels(fcSrcPx, 0, fcSw, 0, 0, fcSw, fcSh)
                    } else {
                        rotateToLandscape(fcSrcPx, fcSw, fcSh, fcDst, ccw)
                        fcBmp.setPixels(fcDst, 0, fcSh, 0, 0, fcSh, fcSw)
                    }
                    runOnUiThread { falseView.invalidate() }
                } catch (_: Throwable) {
                } finally {
                    fcBusy.set(false)
                }
            }
        } catch (e: Exception) {
            fcBusy.set(false)
        }
    }

    /** Focus peaking: red outline on pixels with strong local contrast (coarse, from a small preview copy). */
    private fun samplePeaking() {
        if (!tv.isAvailable || !pkBusy.compareAndSet(false, true)) return
        try {
            tv.getBitmap(pkSrc)
            pkSrc.getPixels(pkSrcPx, 0, pkSw, 0, 0, pkSw, pkSh)
            val ccw = isCcw()
            val por = isPortrait()
            val th = when (cfg.peak) {
                1 -> 140
                2 -> 90
                else -> 55
            }
            procExec.execute {
                try {
                    val w = pkSw
                    val h = pkSh
                    for (i in 0 until w * h) {
                        val p = pkSrcPx[i]
                        pkLum[i] = (77 * ((p shr 16) and 0xFF) + 150 * ((p shr 8) and 0xFF) + 29 * (p and 0xFF)) shr 8
                    }
                    java.util.Arrays.fill(pkMask, 0)
                    for (y in 1 until h - 1) {
                        for (x in 1 until w - 1) {
                            val i = y * w + x
                            val gx = pkLum[i + 1] - pkLum[i - 1]
                            val gy = pkLum[i + w] - pkLum[i - w]
                            if (abs(gx) + abs(gy) > th) pkMask[i] = 0xFFFF1744.toInt()
                        }
                    }
                    if (por) {
                        pkOut.setPixels(pkMask, 0, pkSw, 0, 0, pkSw, pkSh)
                    } else {
                        rotateToLandscape(pkMask, w, h, pkRes, ccw)
                        pkOut.setPixels(pkRes, 0, pkSh, 0, 0, pkSh, pkSw)
                    }
                    runOnUiThread { peakView.invalidate() }
                } catch (_: Throwable) {
                } finally {
                    pkBusy.set(false)
                }
            }
        } catch (e: Exception) {
            pkBusy.set(false)
        }
    }

    private fun registerThermal() {
        if (Build.VERSION.SDK_INT >= 29 && thermalListener == null) {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            val listener = PowerManager.OnThermalStatusChangedListener { thermal = it }
            thermalListener = listener
            pm.addThermalStatusListener(mainExecutor, listener)
        }
    }

    private fun updateWarnings() {
        val w = ArrayList<String>()
        val bi = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (bi != null) {
            val lvl = bi.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = bi.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            val status = bi.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            val pct = if (lvl >= 0 && scale > 0) lvl * 100 / scale else 100
            batteryPct = pct
            if (pct <= 15 && !charging) w.add("Low battery: $pct%")
        }
        if (Build.VERSION.SDK_INT >= 29) {
            if (thermal >= PowerManager.THERMAL_STATUS_SEVERE) w.add("Phone is overheating \u2014 recording may stop")
            else if (thermal >= PowerManager.THERMAL_STATUS_MODERATE) w.add("Phone is getting hot")
        }
        warn.text = w.joinToString("\n")
        warn.visibility = if (w.isEmpty()) View.GONE else View.VISIBLE
    }

    private var statusCache = ""
    private var statusTick = -100

    /** Eye autofocus: find the eye on a small copy of the preview, box it in green and point AF at it. */
    private fun sampleEyes() {
        if (!::eyeView.isInitialized) return
        if (!cfg.faceAf || cam.manualFocus || !tv.isAvailable || tv.width <= 0) {
            eyeView.hide()
            eyeFilter.reset()
            eyeStable = 0
            return
        }
        val now = SystemClock.elapsedRealtime()
        // between detections the green box keeps moving along the Kalman prediction
        if (eyeMisses < 3) eyeFilter.predict(now)?.let { eyeView.show(it.first, it.second) }
        // Accurate and quick while recording video and in photo mode; relaxed in video standby.
        val accurate = cam.recording || cfg.mode == 1
        if (now - lastEyeMs < (if (accurate) 200L else 700L) || eyeTracker.isBusy) return
        lastEyeMs = now
        val w = 320
        val h = (w.toFloat() * tv.height / tv.width).toInt().coerceAtLeast(2)
        val bmp = try {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { tv.getBitmap(it) }
        } catch (_: Throwable) {
            return
        }
        // Stage 2 (accurate mode): the face box found here is cut out of a bigger copy and searched again for the eye.
        val refine: (() -> Bitmap?)? = if (!accurate) null else {
            {
                val bw = 640
                val bh = (bw.toFloat() * tv.height / tv.width).toInt().coerceAtLeast(2)
                try {
                    Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888).also { tv.getBitmap(it) }
                } catch (_: Throwable) {
                    null
                }
            }
        }
        eyeTracker.detect(bmp, eyeAnimals(), refine, onError = { msg ->
            // tell the user once in a while why nothing is being tracked
            if (now - lastEyeErrorMs > 30_000L) {
                lastEyeErrorMs = now
                toast("Eye autofocus: $msg")
            }
        }) { det ->
            if (det != null) {
                eyeMisses = 0
                val (ex, ey) = eyeFilter.update(det.eyeX, det.eyeY, SystemClock.elapsedRealtime())
                eyeView.show(ex, ey)
                if (det.animal) {
                    cam.setEyeFocus(ex, ey, 0.12f)
                } else {
                    // Stage 1: focus on the whole face (a big, steady target). Stage 2: once the eye has settled,
                    // aim a small box at the eye inside that face. This stops autofocus hunting for the eye.
                    eyeStable = if (eyeFilter.speed() < 0.12f) eyeStable + 1 else 0
                    if (eyeStable >= 3) cam.setEyeFocus(ex, ey, maxOf(0.04f, det.faceW * 0.45f))
                    else cam.setEyeFocus(det.faceCx, det.faceCy, (det.faceW * 0.8f).coerceIn(0.08f, 0.35f))
                }
            } else if (++eyeMisses >= 3) {
                eyeView.hide()
                cam.clearEyeFocus()
                eyeFilter.reset()
                eyeStable = 0
            }
        }
    }

    private val ticker = object : Runnable {
        var n = 0
        override fun run() {
            n++
            if (cam.recording) {
                val s = (SystemClock.elapsedRealtime() - recStart) / 1000
                setT(timecode, "\u25CF %02d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60))
                setC(timecode, RED)
                if (tap?.running != true) audioMeter.setLevel(levelPct())
            } else {
                val txt = when {
                    longLeft >= 0 -> "%d:%02d".format(longLeft / 60, longLeft % 60)
                    cfg.mode == 1 -> if (cam.busy || cam.jobs > 0) "SAVING" else "PHOTO"
                    else -> "STBY"
                }
                setT(timecode, txt)
                setC(timecode, if (longLeft >= 0) RED else GREY)
                if (tap?.running != true) audioMeter.setLevel(0)
            }
            if (n - statusTick >= 20) {
                statusCache = storageText()
                statusTick = n
            }
            setT(statusText, statusCache)
            if (!cam.manualFocus && cam.minFocusDiopters > 0f && cam.liveFocus >= 0f) {
                slider.setFraction((cam.liveFocus / cam.minFocusDiopters).coerceIn(0f, 1f))
            }
            refreshReadouts()
            updateSmartIsoWarning()
            if (!cam.previewGlActive) {
                if (falseOn && !cam.recording) sampleFalseColor()
                if (cfg.peak > 0) samplePeaking()
            }
            sampleEyes()
            if (n % 8 == 1) updateWarnings()
            if (n % 5 == 0 && cfgDirty) {
                store.save("last", cfg)
                cfgDirty = false
            }
            ui.postDelayed(this, 250)
        }
    }

    // ---------- black & white preview ----------

    private var appliedPreviewFilterId = Int.MIN_VALUE
    private var appliedPreviewFilterIntensity = Int.MIN_VALUE
    private var appliedPreviewRgbRed = Int.MIN_VALUE
    private var appliedPreviewRgbGreen = Int.MIN_VALUE
    private var appliedPreviewRgbBlue = Int.MIN_VALUE
    private var appliedPreviewContrast = Int.MIN_VALUE
    private var previewFilterWarningShown = false
    private var appliedPreviewGl = false
    private var lastGlKey = 0

    private fun applyBwLook() {
        if (!::tv.isInitialized) return
        if (cfg.sensorOutput) {
            // Sensor output: no look, contrast or RGB trim in the preview either.
            runCatching { tv.setLayerPaint(null) }
            if (::cam.isInitialized) {
                cam.grade.matrix = floatArrayOf(
                    1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f
                )
                cam.grade.useLut(null)
            }
            appliedPreviewFilterId = Int.MIN_VALUE
            return
        }
        // Portrait video records without a look, so the preview shows none either.
        val lookId = if (::cam.isInitialized && cam.portraitVideoActive()) 0 else cfg.filterId
        val intensity = if (cfg.mode == 1) cfg.photoFilterIntensity else cfg.filterIntensity
        val calibrationLens = if (cfg.cameraId == "5") activeCalibrationLensId ?: "5" else cfg.cameraId
        val contrast = if (cfg.mode == 1) {
            (cfg.photoContrastByLens[calibrationLens] ?: cfg.photoContrast).coerceIn(0, 100)
        } else {
            (cfg.videoContrastByLens[calibrationLens] ?: cfg.videoContrast).coerceIn(0, 100)
        }
        val gl = ::cam.isInitialized && cam.previewGlActive
        if (gl) {
            // The GPU preview draws the look itself (colour matrix + optional 3D LUT).
            val sat = if (cfg.mode == 0) cfg.videoSaturation / 100f else 1f
            val glKey = listOf(lookId, intensity, cfg.rgbRed, cfg.rgbGreen, cfg.rgbBlue, contrast, cfg.mode, cam.lutFlat(), sat).hashCode()
            if (appliedPreviewGl && glKey == lastGlKey) return
            lastGlKey = glKey
            runCatching { tv.setLayerPaint(null) }
            val g = cam.grade
            g.saturation = sat
            g.matrix = Look.previewMatrix(
                lookId, intensity, cfg.rgbRed, cfg.rgbGreen, cfg.rgbBlue, contrast,
                reduceRedChroma = false,
                postRedChromaReduction = false,
                rgbAfterContrast = cfg.mode == 1
            )
            g.useLut(if (lookId > 0) CineLut.get(lookId, cam.lutFlat()) else null)
            g.lutStrength = intensity.coerceIn(0, 100) / 100f
            appliedPreviewGl = true
            appliedPreviewFilterId = Int.MIN_VALUE
            return
        }
        if (appliedPreviewGl) {
            appliedPreviewGl = false
            appliedPreviewFilterId = Int.MIN_VALUE
        }
        if (appliedPreviewFilterId == lookId &&
            appliedPreviewFilterIntensity == intensity &&
            appliedPreviewRgbRed == cfg.rgbRed &&
            appliedPreviewRgbGreen == cfg.rgbGreen &&
            appliedPreviewRgbBlue == cfg.rgbBlue &&
            appliedPreviewContrast == contrast) return
        try {
            val hasAdjustments = lookId > 0 || cfg.rgbRed != 100 || cfg.rgbGreen != 100 ||
                cfg.rgbBlue != 100 || contrast > 0
            val paint = if (hasAdjustments) Paint().apply {
                colorFilter = Look.previewFilter(
                    lookId, intensity, cfg.rgbRed, cfg.rgbGreen, cfg.rgbBlue, contrast,
                    reduceRedChroma = false,
                    postRedChromaReduction = false,
                    rgbAfterContrast = cfg.mode == 1
                )
            } else null
            tv.setLayerPaint(paint)
            appliedPreviewFilterId = lookId
            appliedPreviewFilterIntensity = intensity
            appliedPreviewRgbRed = cfg.rgbRed
            appliedPreviewRgbGreen = cfg.rgbGreen
            appliedPreviewRgbBlue = cfg.rgbBlue
            appliedPreviewContrast = contrast
        } catch (e: RuntimeException) {
            runCatching { tv.setLayerPaint(null) }
            appliedPreviewFilterId = lookId
            appliedPreviewFilterIntensity = cfg.filterIntensity
            if (!previewFilterWarningShown) {
                previewFilterWarningShown = true
                toast("Preview filter unavailable on this device; camera preview is continuing")
            }
        }
    }

    // ---------- audio level (side meter) and monitor audio ----------

    private var lastMeterPct = 0

    private fun wantTap(): Boolean {
        if (cfg.mode != 0) return false
        if (!cam.recording) return true
        return (monitor?.audioClientCount ?: 0) > 0
    }

    private fun updateAudioTap() {
        if (!::cam.isInitialized) return
        if (wantTap()) {
            val t = tap ?: AudioTap(this) { buf, n, pk -> onAudio(buf, n, pk) }.also { tap = it }
            t.start()
        } else {
            tap?.stop()
        }
    }

    private fun onAudio(buf: ByteArray, n: Int, pk: Int) {
        monitor?.pushAudio(buf, n)
        val now = SystemClock.uptimeMillis()
        if (now - lastMeterAt < 50) return
        lastMeterAt = now
        val db = if (pk > 0) 20f * log10(pk / 32768f) else -90f
        val pct = (((db + 60f) / 60f) * 100f).roundToInt().coerceIn(0, 100)
        ui.post { audioMeter.setLevel(pct) }
    }

    // ---------- Wi-Fi monitor ----------

    private fun localIp(): String? {
        // Advertise only the Wi-Fi interface; other network adapters are not supported.
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback || !ni.name.startsWith("wlan")) continue
                for (a in ni.inetAddresses) {
                    if (a is Inet4Address && !a.isLoopbackAddress) return a.hostAddress
                }
            }
        } catch (_: Exception) {
        }
        return null
    }

    private fun copyToClipboard(label: String, text: String) {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        toast("Copied $label")
    }

    private fun addCopyRow(parent: LinearLayout, title: String, value: String) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(5), dp(4), dp(5))
        }
        val label = TextView(this).apply {
            text = "$title\n$value"
            setTextColor(Color.WHITE)
            textSize = 12f
            maxLines = 3
            setPadding(0, 0, dp(8), 0)
        }
        row.addView(label, LinearLayout.LayoutParams(0, WRAP, 1f))
        val copy = com.google.android.material.button.MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Copy"
            isAllCaps = false
            textSize = 12f
            cornerRadius = dp(12)
            setOnClickListener { copyToClipboard(title, value) }
        }
        row.addView(copy, LinearLayout.LayoutParams(WRAP, WRAP))
        parent.addView(row, LinearLayout.LayoutParams(MATCH, WRAP))
    }

    private fun showMonitorInfo() {
        val m = monitor ?: return
        val ip = localIp()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        TextView(this).apply {
            text = "Laptop camera monitor · PIN ${m.pin}\n\nConnect your Mac and phone to the same Wi-Fi network, then open the URL below in your browser."
            setTextColor(Color.WHITE)
            textSize = 13f
        }.also { content.addView(it) }
        if (ip != null) {
            addCopyRow(content, "Wi-Fi monitor URL", "http://$ip:${m.port}/?pin=${m.pin}")
        } else {
            TextView(this).apply {
                text = "Wi-Fi address unavailable. Connect both devices to the same network."
                setTextColor(Color.LTGRAY)
                textSize = 12f
            }.also { content.addView(it) }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Laptop camera monitor")
            .setView(content)
            .setNegativeButton("Turn off") { _, _ -> stopMonitor() }
            .setPositiveButton("Done", null)
            .show()
    }

    private fun shutterHaptic(view: View) {
        if (cfg.haptics) view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
    }

    private fun subtleSliderHaptic(view: View) {
        if (!cfg.haptics) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastSliderHapticMs >= 65L) {
            lastSliderHapticMs = now
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    private fun toggleMonitor() {
        if (monitor != null) {
            showMonitorInfo()
            return
        }
        val wifiIp = localIp()
        if (wifiIp == null) {
            toast("Connect to Wi-Fi before starting the laptop monitor")
            return
        }
        val pin = (1000 + java.util.Random().nextInt(9000)).toString()
        val m = MonitorServer(monitorHost, pin)
        if (!m.start(InetAddress.getByName(wifiIp))) {
            toast("Couldn't start the Wi-Fi monitor")
            return
        }
        monitor = m
        // Laptop monitoring is deliberately ungraded. Request the camera's flat tone curve while
        // the monitor is active; the laptop applies the user's .cube LUT independently.
        if (cfg.mode == 0) {
            monitorSavedFlat = cfg.flat
            if (!cfg.flat) {
                cfg.flat = true
                cam.updateRepeating()
            }
        }
        ui.post(monitorTick)
        updateAudioTap()
        showMonitorInfo()
        refreshUi()
    }

    private fun stopMonitor() {
        ui.removeCallbacks(monitorTick)
        monitor?.stop()
        monitor = null
        monitorSavedFlat?.let { previous ->
            if (cfg.flat != previous) {
                cfg.flat = previous
                if (::cam.isInitialized) cam.updateRepeating()
            }
        }
        monitorSavedFlat = null
        updateAudioTap()
        refreshUi()
    }

    private val monitorTick = object : Runnable {
        override fun run() {
            val m = monitor ?: return
            if (m.videoClients > 0 && tv.isAvailable) grabMonitorFrame(m)
            // 30 fps target. Frames are dropped automatically if capture/encoding falls behind.
            ui.postDelayed(this, if (m.videoClients > 0) 33L else 300L)
        }
    }

    /**
     * Produce a flat 720p/1080p monitoring image. LUT processing intentionally remains on the laptop;
     * the phone only scales/encodes its current preview. Work is moved off the UI thread and a
     * single reusable bitmap avoids the previous per-frame bitmap copy/allocation.
     */
    private fun grabMonitorFrame(m: MonitorServer) {
        if (prevW == 0 || prevH == 0 || !monitorFrameBusy.compareAndSet(false, true)) return
        procExec.execute {
            var rotated: Bitmap? = null
            try {
                val landscape = prevW >= prevH
                // Preserve native preview detail up to 1080p; use 720p when the selected
                // preview stream is smaller so the monitor never invents extra detail.
                val longEdge = if (landscape) prevW else prevH
                val targetLong = if (longEdge >= 1920) 1920 else 1280
                val targetShort = targetLong * 9 / 16
                val bw = if (landscape) targetLong else targetShort
                val bh = if (landscape) targetShort else targetLong
                var b = monitorBmp
                if (b == null || b.width != bw || b.height != bh || b.isRecycled) {
                    b?.recycle()
                    b = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
                    monitorBmp = b
                }
                if (!tv.isAvailable) return@execute
                tv.getBitmap(b)
                val deg = when (tv.display?.rotation ?: Surface.ROTATION_90) {
                    Surface.ROTATION_90 -> 270
                    Surface.ROTATION_270 -> 90
                    Surface.ROTATION_180 -> 180
                    else -> 0
                }
                val out = if (deg == 0) b else {
                    val mt = Matrix().apply { postRotate(deg.toFloat()) }
                    Bitmap.createBitmap(b, 0, 0, b.width, b.height, mt, false).also { rotated = it }
                }
                val bos = ByteArrayOutputStream(100_000)
                // MJPEG remains compatible with every browser. 1080p is used only when the
                // selected preview itself is at least 1080p; otherwise output remains 720p.
                // H.264/MSE remains a separate encoder/decoder migration.
                out.compress(Bitmap.CompressFormat.JPEG, if (targetLong == 1920) 56 else 60, bos)
                m.pushFrame(bos.toByteArray())
            } catch (_: Throwable) {
            } finally {
                rotated?.recycle()
                monitorFrameBusy.set(false)
            }
        }
    }

    private val monitorHost = object : MonitorServer.Host {
        override fun page(): ByteArray = assets.open("monitor.html").use { it.readBytes() }

        override fun stateJson(): String {
            val manual = manualExposureActive()
            val o = JSONObject()
            o.put("rec", cam.recording)
            val s = if (cam.recording) (SystemClock.elapsedRealtime() - recStart) / 1000 else 0L
            o.put("tc", "%02d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60))
            o.put("mode", if (cfg.mode == 1) "photo" else "video")
            o.put("zoom", cam.zoom.toDouble())
            o.put("manual", manual)
            o.put("iso", if (manual) cfg.iso else cam.liveIso)
            o.put("shutter", if (manual) cfg.shutterDenom else cam.liveShutterDenom)
            o.put("fps", cfg.fps)
            o.put("res", resLabel())
            o.put("manualFocus", cam.manualFocus)
            val ff = if (cam.manualFocus) cam.focusFraction
            else if (cam.minFocusDiopters > 0f && cam.liveFocus >= 0f) (cam.liveFocus / cam.minFocusDiopters) else 0f
            o.put("focus", ff.coerceIn(0f, 1f).toDouble())
            o.put("focusSupported", cam.minFocusDiopters > 0f)
            o.put("zoomMin", cam.zoomRange.lower.toDouble())
            o.put("zoomMax", cam.zoomHi().toDouble())
            o.put("expManual", manual)
            o.put("expValue", expSlider.zoom.toDouble())
            o.put("expMin", if (manual) cam.isoRange.lower.toDouble() else -2.0)
            o.put("expMax", if (manual) cam.isoRange.upper.toDouble() else 2.0)
            o.put("expUnit", if (manual) "ISO" else "EV")
            o.put("expText", if (manual) "ISO ${cfg.iso}" else "EV ${"%+.1f".format(cfg.ev * cam.evStepEv)}")
            o.put("focusA", slider.markA?.toDouble() ?: JSONObject.NULL)
            o.put("focusB", slider.markB?.toDouble() ?: JSONObject.NULL)
            o.put("zoomA", zoomSlider.markA?.toDouble() ?: JSONObject.NULL)
            o.put("zoomB", zoomSlider.markB?.toDouble() ?: JSONObject.NULL)
            o.put("expA", expSlider.markA?.toDouble() ?: JSONObject.NULL)
            o.put("expB", expSlider.markB?.toDouble() ?: JSONObject.NULL)
            o.put("focusSeconds", rackSeconds)
            o.put("zoomSeconds", zoomSeconds)
            o.put("expSeconds", expSeconds)
            o.put("focusToB", rackToB)
            o.put("zoomToB", zoomToB)
            o.put("expToB", expToB)
            o.put("squeeze", 1.0)
            o.put("battery", batteryPct)
            return o.toString()
        }

        override fun command(name: String, arg: String): String {
            ui.post { runRemote(name, arg) }
            return "ok"
        }

        override fun clientsChanged(video: Int, audio: Int) {
            ui.post { updateAudioTap() }
        }
    }

    private fun runRemote(name: String, arg: String) {
        when (name) {
            "rec" -> if (cfg.mode == 0) {
                if (cam.recording) cam.stopRecording() else cam.startRecording()
            } else {
                takePhotoWithSmartIso()
            }
            "af" -> {
                cam.cancelRack()
                cam.setAutoFocus()
                refreshUi()
            }
            "focus" -> arg.toFloatOrNull()?.let {
                if (cam.minFocusDiopters > 0f) {
                    cam.cancelRack()
                    cam.setFocus(it.coerceIn(0f, 1f))
                    slider.setFraction(it.coerceIn(0f, 1f))
                    refreshUi()
                }
            }
            "focusA" -> if (cam.minFocusDiopters > 0f) { slider.markA = cam.focusFraction; slider.invalidate(); refreshUi() }
            "focusB" -> if (cam.minFocusDiopters > 0f) { slider.markB = cam.focusFraction; slider.invalidate(); refreshUi() }
            "focusRack" -> doRack()
            "focusTime" -> arg.toIntOrNull()?.let { rackSeconds = it.coerceIn(1, 12) }
            "zoomA" -> { zoomSlider.markA = cam.zoom; zoomSlider.invalidate(); refreshUi() }
            "zoomB" -> { zoomSlider.markB = cam.zoom; zoomSlider.invalidate(); refreshUi() }
            "zoomPull" -> doZoomPull()
            "zoomTime" -> arg.toIntOrNull()?.let { zoomSeconds = it.coerceIn(1, 12) }
            "exposure" -> arg.toFloatOrNull()?.let { applyExposureValue(it); expSlider.setZoomSilently(it) }
            "expA" -> { expSlider.markA = expSlider.zoom; expSlider.invalidate(); refreshUi() }
            "expB" -> { expSlider.markB = expSlider.zoom; expSlider.invalidate(); refreshUi() }
            "expPull" -> doExpPull()
            "expTime" -> arg.toIntOrNull()?.let { expSeconds = it.coerceIn(1, 12) }
            "zoom" -> arg.toFloatOrNull()?.let { cam.setZoom(it) }
            "manual" -> {
                cfg.manualExposure = !cfg.manualExposure
                cam.clearAeLock()
                applyLive()
            }
            "iso" -> if (cfg.manualExposure) arg.toIntOrNull()?.let {
                cfg.iso = it.coerceIn(cam.isoRange.lower, cam.isoRange.upper)
                cfgDirty = true
                cam.updateRepeating()
            }
            "shutter" -> if (cfg.manualExposure) arg.toIntOrNull()?.let {
                if (it > 0) {
                    cfg.shutterDenom = it
                    cfgDirty = true
                    cam.updateRepeating()
                }
            }
        }
    }

    // ---------- CameraController.Callbacks ----------

    override fun onMessage(msg: String) {
        toast(msg)
        refreshUi()
    }

    override fun onReady() {
        completeCameraTransition()
        store.save("last", cfg)
        refreshZoomSlider()
        expSliderManual = null
        refreshUi()
    }

    override fun onFrameDrop(count: Int) {
        runOnUiThread {
            dropCount += count
            dropView.text = "\u26A0 FRAMES DROPPED  $dropCount"
            dropView.visibility = View.VISIBLE
            dropView.removeCallbacks(hideDropWarning)
            dropView.postDelayed(hideDropWarning, 4000L)
        }
    }

    private val hideDropWarning = Runnable {
        dropView.visibility = View.GONE
        dropCount = 0
    }

    override fun onPreviewGl(active: Boolean) {
        runOnUiThread { applyBwLook() }
    }

    override fun onPreviewSize(w: Int, h: Int) {
        prevW = w
        prevH = h
        root.post { relayoutPreview() }
    }

    /** Fit the camera picture into the screen using the screen's real current shape. */
    private fun relayoutPreview() {
        val rw = root.width
        val rh = root.height
        if (rw == 0 || rh == 0 || prevW == 0 || prevH == 0) return
        var ar = if (rh > rw) prevH.toFloat() / prevW else prevW.toFloat() / prevH

        var vw = rw
        var vh = (rw / ar).toInt()
        if (vh > rh) {
            vh = rh
            vw = (rh * ar).toInt()
        }
        tv.layoutParams = lp(vw, vh, Gravity.CENTER)
        falseView.layoutParams = lp(vw, vh, Gravity.CENTER)
        peakView.layoutParams = lp(vw, vh, Gravity.CENTER)
        grid.layoutParams = lp(vw, vh, Gravity.CENTER)
        if (::eyeView.isInitialized) eyeView.layoutParams = lp(vw, vh, Gravity.CENTER)
        previewBlink.layoutParams = lp(vw, vh, Gravity.CENTER)
        cam.refreshTransform()
    }

    override fun onRecording(on: Boolean) {
        if (on) recStart = SystemClock.elapsedRealtime()
        setRecLook(on)
        if (!on) loadLatestClip()
        updateAudioTap()
        refreshUi()
    }

    override fun onLongExposure(sec: Int) {
        longLeft = sec
        setRecLook(false)
    }

    override fun onBusy(busy: Boolean) {
        setRecLook(false)
        refreshUi()
    }

    override fun onPhotoCaptured() {
        if (!::previewBlink.isInitialized || cfg.mode != 1) return
        previewBlink.animate().cancel()
        previewBlink.visibility = View.VISIBLE
        previewBlink.alpha = 0.62f
        previewBlink.animate()
            .alpha(0f)
            .setDuration(130L)
            .withEndAction { previewBlink.visibility = View.GONE }
            .start()
    }

    override fun onPhotoSaved(uri: Uri?) {
        loadLatestClip()
    }

    override fun onFocusMoved(fraction: Float) {
        slider.setFraction(fraction)
        afChip.text = "MF"
        setActive(afChip, false)
    }

    override fun onStateChanged() {
        refreshUi()
    }

    override fun onZoomChanged(z: Float) {
        zoomLabel.text = rackIndicator("ZOOM", rackTarget == 0)
        zoomSlider.setZoomSilently(z)
        setActive(t2x, if (quick14()) q14Active() else z >= 1.9f)
    }

    override fun onActivePhysicalLensChanged(id: String) {
        if (cfg.cameraId != "5" || id == activeCalibrationLensId) return
        activeCalibrationLensId = id
        loadLensRgb(id)
        cfgDirty = true
        store.save("last", cfg)
        applyBwLook()
    }
}
