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
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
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
import android.widget.RadioButton
import android.widget.RadioGroup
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
    override fun attachBaseContext(newBase: android.content.Context) = super.attachBaseContext(ScreenScale.wrap(newBase))


    private class Readout(val box: LinearLayout, val value: TextView)

    companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        val AMBER get() = Ui.ACCENT
        val GREY get() = Ui.MUTED
        val RED = 0xFFFF5252.toInt()
        val BITRATES = listOf(20, 35, 50, 80, 100, 150, 200)
        val PULL_SECONDS = listOf(1, 2, 3, 5, 8, 12, 20)
        val TIMERS = listOf(0, 3, 5, 10)
        val ISO_STEPS = listOf(50, 100, 200, 400, 800, 1600, 3200, 6400)
        val ANTIBAND = listOf("Auto", "50 Hz", "60 Hz", "Off")
        const val NO_MIC = -2
        val AUDIO = listOf("Camcorder (default)", "Microphone", "Unprocessed (raw)")
        val PEAK = listOf("Off", "Low", "Medium", "High")
        val JPEGQ = listOf(100, 97, 95, 92, 90, 85)
    }

    private lateinit var store: Store
    lateinit var cfg: Config
    lateinit var cam: CameraController
    // For logical camera ID 5, Camera2 reports which physical sensor is currently active.
    private var activeCalibrationLensId: String? = null

    private lateinit var root: FrameLayout
    private lateinit var transitionCover: View
    private var transitionStartedAt = 0L
    private val finishCameraTransition = Runnable {
        if (::transitionCover.isInitialized) transitionCover.animate().alpha(0f).setDuration((180 * Themes.speed).toLong())
            .withEndAction { transitionCover.visibility = View.GONE; transitionCover.alpha = 1f }.start()
    }
    lateinit var tv: TextureView
    private lateinit var falseView: ImageView
    private lateinit var peakView: ImageView
    private lateinit var eyeView: EyeBoxView
    lateinit var smartFocus: SmartFocus
    private lateinit var shotGuides: ShotGuides
    private var pendingQ14Exit = false
    private val eyeFilter = EyeKalman()
    private var eyeStable = 0
    private lateinit var dropView: TextView
    private var dropCount = 0
    private val eyeTracker by lazy { EyeTracker() }
    private var lastEyeMs = 0L
    private var lastEyeErrorMs = -60_000L
    private var eyeFaceStreak = 0
    private val personConfirm = PersonConfirm()
    private lateinit var tPortrait: TextView
    private lateinit var tLut: TextView
    private lateinit var logChip: TextView
    private lateinit var audioAlert: TextView
    private lateinit var tHdr: TextView
    private lateinit var tPreview: TextView
    private lateinit var tRaw: TextView
    private lateinit var lockChip: TextView
    private lateinit var statsView: LoadMeter
    private val statsTick = object : Runnable {
        override fun run() {
            updateStats()
            watchPreview()
            logSlowPreview()
            ui.postDelayed(this, 1000L)
        }
    }
    private var slowMark = 0L
    private var slowAt = 0L
    private var liveMark = 0L
    private var liveAt = 0L

    /** Restarts the camera if the preview has been still for 3 seconds. */
    private fun watchPreview() {
        val now = SystemClock.elapsedRealtime()
        // a gap in the ticks means the app was in the background, so start counting again
        if (previewFrameNo != liveMark || now - slowAt > 2000 || cam.recording || cam.busy || !tv.isAvailable || !hasWindowFocus()) {
            liveMark = previewFrameNo
            liveAt = now
        } else if (now - liveAt > 3000) {
            android.util.Log.w("IrisCam", "Preview stalled, restarting camera (mode=${cfg.mode} lens=${cfg.cameraId})")
            liveAt = now + 3000
            cam.recover()
        }
    }

    private val BURST_MAX = 30
    private val SWITCH_IN_MS = 220L
    private val SWITCH_OUT_MS = 320L
    private var swap: View? = null
    private var activityResumed = false
    private var lastSwitchMs = 0L
    private var readyNo = 0
    private var readyFrame = 0L

    /** Where the picture actually shows, in [root] coordinates. */
    private fun previewRect(): android.graphics.RectF {
        val r = android.graphics.RectF(0f, 0f, tv.width.toFloat(), tv.height.toFloat())
        tv.getTransform(null).mapRect(r)
        r.intersect(0f, 0f, tv.width.toFloat(), tv.height.toFloat())
        val at = IntArray(2); tv.getLocationInWindow(at)
        val base = IntArray(2); root.getLocationInWindow(base)
        r.offset((at[0] - base[0]).toFloat(), (at[1] - base[1]).toFloat())
        return r
    }

    /** Screen pixels per unit of a 4:3 sensor for a preview of this shape. */
    private fun sensorScale(r: android.graphics.RectF): Float {
        val long = maxOf(r.width(), r.height())
        val aspect = long / minOf(r.width(), r.height()).coerceAtLeast(1f)
        return long / (if (aspect >= 4f / 3f) 4f else 3f * aspect)
    }

    /** Holds a blurred copy of the last picture over a mode or lens switch, then fades into the new one. */
    private fun smoothSwitch(label: String, zoomTo: Float, change: () -> Unit) {
        if (swap != null) return // one switch at a time: fast repeated taps can't stack camera restarts
        // photo / video is quicker; the lens switch keeps its own pace
        val quick = label == "Photo" || label == "Video"
        val inMs = if (quick) 130L else SWITCH_IN_MS
        val outMs = if (quick) 180L else SWITCH_OUT_MS
        val w = tv.width
        val h = tv.height
        // the renderer's own copy of the picture first: getBitmap came out black in the screen recording
        val shot = if (tv.isAvailable && w > 48 && h > 48)
            (if (cam.previewGlActive) PreviewGrab.latest() else null) ?: runCatching { tv.getBitmap(w / 4, h / 4) }.getOrNull()
        else null
        // The frozen frame sits just above the preview and *under* the controls, so the HUD never blinks out.
        // A separate clear view on top swallows taps until the switch is done.
        val cover = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) } // no live strips around the held frame
        val blocker = View(this).apply { isClickable = true }
        fun clear() {
            root.removeView(cover)
            root.removeView(blocker)
            if (swap === cover) swap = null
            releaseModeSwitch()
        }
        var zoomer: android.animation.ValueAnimator? = null
        val oldRect = previewRect()
        // the frame each mode showed last time, so the held picture can take the new shape before the camera restarts
        val shapes = getSharedPreferences("switch_shapes", MODE_PRIVATE)
        fun shapeKey(mode: Int) = "m${mode}_${root.width}x${root.height}"
        fun remember(r: android.graphics.RectF) = shapes.edit().putString(shapeKey(cfg.mode), "${r.left},${r.top},${r.right},${r.bottom}").apply()
        remember(oldRect)
        val expected = if (label != "Photo" && label != "Video") null else runCatching {
            val v = shapes.getString(shapeKey(1 - cfg.mode), null)!!.split(",").map { it.toFloat() }
            android.graphics.RectF(v[0], v[1], v[2], v[3])
        }.getOrNull()
        fun differs(a: android.graphics.RectF, b: android.graphics.RectF) =
            maxOf(Math.abs(a.left - b.left), Math.abs(a.top - b.top), Math.abs(a.right - b.right), Math.abs(a.bottom - b.bottom)) >= dp(4)
        var glide: (android.graphics.RectF, Long, Runnable) -> Unit = { _, _, done -> done.run() }
        var lead = inMs
        if (shot != null) {
            val at = IntArray(2); tv.getLocationInWindow(at)
            val base = IntArray(2); root.getLocationInWindow(base)
            val left = at[0] - base[0]
            val top = at[1] - base[1]
            val clip = android.graphics.Rect(left, top, left + w, top + h)
            val still = android.graphics.Matrix().apply {
                setScale(w.toFloat() / shot.width, h.toFloat() / shot.height)
                postConcat(tv.getTransform(null))
                postTranslate(left.toFloat(), top.toFloat())
            }
            val image = ImageView(this).apply {
                scaleType = ImageView.ScaleType.MATRIX
                imageMatrix = still
                setImageBitmap(shot)
                clipBounds = clip
            }
            cover.addView(image, FrameLayout.LayoutParams(MATCH, MATCH))
            // our own copies: ImageView.getImageMatrix() answers identity until the view has been laid out,
            // which threw the held picture into the top-left corner and left the preview black
            var imageM = android.graphics.Matrix(still)
            // a real GPU blur where the phone has one; older phones get a filtered quarter-size copy
            val blurred = if (Build.VERSION.SDK_INT >= 31) shot else {
                val half = android.graphics.Bitmap.createScaledBitmap(shot, maxOf(2, shot.width / 2), maxOf(2, shot.height / 2), true)
                android.graphics.Bitmap.createScaledBitmap(half, maxOf(2, half.width / 2), maxOf(2, half.height / 2), true)
            }
            val softBase = android.graphics.Matrix(still).apply { preScale(shot.width.toFloat() / blurred.width, shot.height.toFloat() / blurred.height) }
            val soft = ImageView(this).apply {
                scaleType = ImageView.ScaleType.MATRIX
                setImageBitmap(blurred)
                imageMatrix = softBase
                clipBounds = clip
                alpha = 0f
                if (Build.VERSION.SDK_INT >= 31) setRenderEffect(android.graphics.RenderEffect.createBlurEffect(
                    dp(18).toFloat(), dp(18).toFloat(), android.graphics.Shader.TileMode.CLAMP))
            }
            // Blurred backdrop: fills the sides when the held frame shrinks to the wider photo view
            val fill = ImageView(this).apply {
                scaleType = ImageView.ScaleType.MATRIX
                setImageBitmap(blurred)
                imageMatrix = softBase
                clipBounds = clip
                if (Build.VERSION.SDK_INT >= 31) setRenderEffect(android.graphics.RenderEffect.createBlurEffect(
                    dp(24).toFloat(), dp(24).toFloat(), android.graphics.Shader.TileMode.CLAMP))
            }
            cover.addView(fill, 0, FrameLayout.LayoutParams(MATCH, MATCH))
            cover.addView(soft, FrameLayout.LayoutParams(MATCH, MATCH))
            var softM = android.graphics.Matrix(softBase)
            var fillM = android.graphics.Matrix(softBase)
            // photo and video frame the preview differently: glide the held picture to the new shape
            var shown = oldRect
            glide = { to, ms, done ->
                if (!differs(shown, to)) done.run()
                else {
                    val start = shown
                    shown = to
                    val from = android.graphics.Matrix(imageM)
                    val fromSoft = android.graphics.Matrix(softM)
                    val fromFill = android.graphics.Matrix(fillM)
                    // same scene size before and after: photo and video are different crops of one 4:3 sensor
                    val match = if (label == "Photo" || label == "Video") sensorScale(to) / sensorScale(start) else
                        maxOf(to.width() / start.width(), to.height() / start.height())
                    android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                        duration = ms
                        interpolator = android.view.animation.PathInterpolator(0.3f, 0f, 0.1f, 1f)
                        addUpdateListener {
                            val t = it.animatedValue as Float
                            fun mix(a: Float, b: Float) = a + (b - a) * t
                            val r = android.graphics.RectF(mix(start.left, to.left), mix(start.top, to.top),
                                mix(start.right, to.right), mix(start.bottom, to.bottom))
                            fun moveBy(k: Float) = android.graphics.Matrix().apply {
                                setTranslate(-start.centerX(), -start.centerY()); postScale(k, k); postTranslate(r.centerX(), r.centerY())
                            }
                            val move = moveBy(mix(1f, match))
                            fillM = android.graphics.Matrix(fromFill).apply {
                                postConcat(moveBy(maxOf(r.width() / start.width(), r.height() / start.height())))
                            }
                            fill.imageMatrix = fillM
                            val box = android.graphics.Rect(); r.roundOut(box)
                            imageM = android.graphics.Matrix(from).apply { postConcat(move) }
                            softM = android.graphics.Matrix(fromSoft).apply { postConcat(move) }
                            image.imageMatrix = imageM
                            soft.imageMatrix = softM
                            image.clipBounds = box
                            soft.clipBounds = box
                            fill.clipBounds = box
                        }
                        addListener(object : android.animation.AnimatorListenerAdapter() {
                            override fun onAnimationEnd(animation: android.animation.Animator) { done.run() }
                        })
                        start()
                    }
                }
            }
            soft.animate().alpha(1f).setDuration(inMs).start()
            // only ever scale up: shrinking the frame showed a black border around it
            val end = if (zoomTo > 1f) 1.08f else 1.03f
            zoomer = android.animation.ValueAnimator.ofFloat(1f, end).apply {
                duration = inMs
                interpolator = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)
                addUpdateListener {
                    val k = it.animatedValue as Float
                    imageM = android.graphics.Matrix(still).apply { postScale(k, k, clip.exactCenterX(), clip.exactCenterY()) }
                    softM = android.graphics.Matrix(softBase).apply { postScale(k, k, clip.exactCenterX(), clip.exactCenterY()) }
                    image.imageMatrix = imageM
                    soft.imageMatrix = softM
                }
            }
        } else cover.setBackgroundColor(Color.BLACK)
        swap = cover
        root.addView(cover, root.indexOfChild(tv) + 1, lp(MATCH, MATCH, Gravity.CENTER))
        root.addView(blocker, lp(MATCH, MATCH, Gravity.CENTER))
        val begin = Runnable {
            if (!activityResumed) { // left the app during the zoom: never touch the camera now
                clear()
                return@Runnable
            }
            val tapped = SystemClock.elapsedRealtime() // SW times the camera work only, comparable with v83
            val start = previewFrameNo
            val ready = readyNo
            val since = SystemClock.elapsedRealtime()
            if (!cam.recording && !cam.busy) change() // a remote shutter may have fired during the fade
            val wait = object : Runnable {
                override fun run() {
                    val age = SystemClock.elapsedRealtime() - since
                    // reveal once the new session is up and drawing; the other two are safety nets
                    val drawn = readyNo != ready && previewFrameNo > readyFrame + 1
                    if ((age > (if (quick) 40 else 80) && drawn) || (age > 900 && previewFrameNo > start + 3) || age > 2500) {
                        val took = SystemClock.elapsedRealtime() - tapped
                        android.util.Log.i("IrisCam", "SWITCH $label: $took ms")
                        lastSwitchMs = took // shown in the load readout
                        val now = previewRect()
                        remember(now)
                        glide(now, if (quick) 120L else 200L, Runnable {
                            cover.animate().alpha(0f).setDuration(outMs).setInterpolator(android.view.animation.AccelerateDecelerateInterpolator())
                                .withEndAction { clear() }.start()
                        })
                    } else ui.postDelayed(this, 16)
                }
            }
            ui.postDelayed(wait, 16)
            Unit
        }
        if (shot != null && expected != null && differs(oldRect, expected)) {
            lead = if (quick) 170L else 340L
            glide(expected, lead, Runnable {})
        } else zoomer?.start()
        // Restarting the camera can block the UI thread, so let the animation finish first.
        ui.postDelayed(begin, lead + 16)
    }

    /** Writes the state to logcat whenever the preview falls under 10 fps, to find the cause of stalls. */
    private fun logSlowPreview() {
        val now = SystemClock.elapsedRealtime()
        val fps = (previewFrameNo - slowMark) * 1000f / (now - slowAt).coerceAtLeast(1)
        if (now - slowAt < 2000 && fps < 10f) android.util.Log.w("IrisCam", "SLOW preview %.1f fps: exposure=%d ms iso=%d mode=%d %dp@%d rec=%b busy=%b manual=%b wifiMon=%b btMon=%b thermal=%d".format(
            fps, cam.liveExpNs / 1_000_000, cam.liveIso, cfg.mode, cfg.height, cfg.fps, cam.recording, cam.busy, cfg.manualExposure,
            monitor != null, btStream != null, getSystemService(android.os.PowerManager::class.java).currentThermalStatus))
        slowMark = previewFrameNo
        slowAt = now
    }

    /** LUT preview button (video only): the preview shows the look only while this is on. Recording always has the look. */
    private var lutPreviewOn = false
    private val cutoutSeg by lazy { StandbyCutout() }
    private var cutoutFaceMs = 0L
    private var previewFrameNo = 0L
    private lateinit var histView: HistogramView
    private var histBmp: Bitmap? = null
    private val histPx = IntArray(64 * 36)
    private fun histogramOn(): Boolean = getSharedPreferences("iris_ui", MODE_PRIVATE).getBoolean("histogram", true)

    // Gravity direction: Face AF / Eye AF are off while the phone points (nearly) straight up or down.
    private val gravityListener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            if (!::cam.isInitialized) return
            val g = Math.sqrt((e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]).toDouble()).toFloat()
            if (g < 1f) return
            // the camera looks along the device z axis: |gz| near 1 = sky or ground. Hysteresis stops flicker at the edge.
            val limit = if (cam.pointingVertical) 0.84f else 0.90f
            cam.pointingVertical = Math.abs(e.values[2]) / g > limit
        }
        override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    }

    private var eyeMisses = 0
    private lateinit var falseLegend: TextView
    private lateinit var grid: GridOverlayView
    private lateinit var previewBlink: View
    lateinit var slider: VerticalSlider
    lateinit var zoomSlider: ZoomSlider
    lateinit var expSlider: ZoomSlider
    private lateinit var tFast: TextView
    private lateinit var aeButton: android.widget.ImageView
    private lateinit var timecode: TextView
    private lateinit var statusText: TextView
    private lateinit var warn: TextView
    private lateinit var smartIsoWarning: TextView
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
    var monitor: MonitorServer? = null
    private var tap: AudioTap? = null
    val monitorFrameBusy = AtomicBoolean(false)
    val monitorExec = java.util.concurrent.Executors.newSingleThreadExecutor() // never queued behind other work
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
    var prevW = 0
    var prevH = 0
    private var photoOri = -1
    private var videoOri = -1
    private val readBoxes = ArrayList<View>()
    private lateinit var zoomLabel: TextView
    private lateinit var zoomGo: TextView
    lateinit var zoomTime: TextView
    private lateinit var zoomLink: TextView
    private lateinit var expGo: TextView
    lateinit var expTime: TextView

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
    val ui = Handler(Looper.getMainLooper())
    var recStart = 0L
    private var falseOn = false
    private var editing = false
    private var thermal = 0
    var batteryPct = 100
    var rackSeconds = 3
    var rackToB = true
    var zoomSeconds = 5
    var zoomToB = true
    private var zoomLinked = false
    var expSeconds = 5
    var expToB = true
    private var expAnim: ValueAnimator? = null
    private var expSliderManual: Boolean? = null
    var cfgDirty = false
    // Temporary permission to exceed ISO 500; expires automatically.
    var lastSliderHapticMs = 0L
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

    /** Writes any crash to Download/iris_crash_<time>.txt so it can be read without a computer. */
    private fun installCrashLog() {
        val next = Thread.getDefaultUncaughtExceptionHandler()
        val app = applicationContext
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    val values = android.content.ContentValues().apply {
                        put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, "iris_crash_${System.currentTimeMillis()}.txt")
                        put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    }
                    app.contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)?.let { uri ->
                        app.contentResolver.openOutputStream(uri)?.use { it.write(android.util.Log.getStackTraceString(error).toByteArray()) }
                    }
                }
            }
            next?.uncaughtException(thread, error)
        }
    }

    private val HLC_NAMES = listOf("Off", "Low", "Medium", "Strong")
    private val HLC_VALUES = listOf(0f, 0.08f, 0.16f, 0.28f)

    override fun onCreate(savedInstanceState: Bundle?) {
        installCrashLog()
        ToneFx.roll = { cfg.highlightRollOff }
        ToneFx.skin = { cfg.skinLock }
        ToneFx.purk = { cfg.purkinje }
        Haptics.enabled = { cfg.haptics }
        ToneFx.hlc = 0f // video highlight reduction removed
        FilmFx.vignette = { if (FilmFx.isFilm(cfg.filterId)) cfg.vignettePct.coerceIn(0, 100) / 100f else 0f }
        FilmFx.intensity = { (if (cfg.mode == 1) cfg.photoFilterIntensity else cfg.filterIntensity).coerceIn(0, 100) / 100f }
        super.onCreate(savedInstanceState)
        AiModels.ctx = applicationContext
        CineLut.customDir = filesDir
        // read an imported .cube ahead of time, away from the screen's thread
        Thread { CineLut.get(CineLut.CUSTOM_ID) }.apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
        SoundStudio.load(this)
        getSharedPreferences("iris_ui", MODE_PRIVATE).let { ui ->
            if (!ui.getBoolean("layout_v4", false)) {
                listOf("layout", "layout_14").forEach { getSharedPreferences(it, MODE_PRIVATE).edit().clear().apply() }
                ui.edit().putBoolean("layout_v4", true).apply()
            }
        }
        getSharedPreferences("iris_ui", MODE_PRIVATE).let { ui ->
            if (!ui.getBoolean("layout_v5", false)) { // forget an old readout position once, so it moves to its own place
                listOf("layout", "layout_14").forEach { getSharedPreferences(it, MODE_PRIVATE).edit().remove("loadMeter").apply() }
                ui.edit().putBoolean("layout_v5", true).apply()
            }
        }
        getSharedPreferences("iris_ui", MODE_PRIVATE).let { ui ->
            if (!ui.getBoolean("layout_v6", false)) { // old saved positions would keep LOCK away from the slider
                listOf("layout", "layout_14").forEach { getSharedPreferences(it, MODE_PRIVATE).edit().remove("focusLock").remove("focusSlider").remove("loadMeter").apply() }
                ui.edit().putBoolean("layout_v6", true).apply()
            }
        }
        pendingQ14Exit = getSharedPreferences("iris_ui", MODE_PRIVATE).getBoolean("q14_active", false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        store = Store(this)
        cfg = store.load("last") ?: Config()
        // one-time: Fibonacci grid on by default
        getSharedPreferences("iris_ui", MODE_PRIVATE).let { ui ->
            if (!ui.getBoolean("hdr2_default_v1", false)) { cfg.hdrFrames = 2; ui.edit().putBoolean("hdr2_default_v1", true).apply() }
            if (!ui.getBoolean("fib_default_v1", false)) { cfg.grid = 7; ui.edit().putBoolean("fib_default_v1", true).apply() }
        }
        FilmFx.userScale = cfg.filmGrainPct / 100f
        cfg.mode = 1 // the app always opens in photo mode
        cfg.portrait = true
        cfg.ratio = 0
        cfg.faceAf = false // starts 3 s after opening, to keep launch light
        // colour profiles are remembered like the old flat profile was; looks still start off
        if (cfg.filterId != 0 && !ColourProfiles.isLog(cfg.filterId)) getSharedPreferences("iris_ui", MODE_PRIVATE).edit().putInt("look_backup", cfg.filterId).apply()
        if (ColourProfiles.isLog(cfg.filterId)) cfg.logId = cfg.filterId
        cfg.filterId = 0
        cfg.portraitVideo = false
        cfg.portraitPhotoModeEnabled = false
        // Smart blur is the method both portrait modes start with
        cfg.portraitSmart = true
        getSharedPreferences("iris_ui", MODE_PRIVATE).edit().putBoolean("portrait_video_eye", false).putBoolean("portrait_eye", false).apply()
        cfg.superSteady = false
        cfg.fastMovingObjects = false
        if (intent?.action == "android.media.action.VIDEO_CAMERA" || intent?.action == "android.media.action.VIDEO_CAPTURE") cfg.mode = 0
        else if (fastAlways()) {
            cfg.mode = 1
            prepareFast()
        }
        Perf.cores = getSharedPreferences("iris_ui", MODE_PRIVATE).getInt("perf_cores", 0)
        Perf.evGain = Math.pow(2.0, (cfg.evExtra / 2.2f).toDouble()).toFloat()
        if (pendingQ14Exit) {
            // The 1.4x zoom is not kept across launches, so 1.4x mode ends with the app: put the settings back.
            val ui14 = getSharedPreferences("iris_ui", MODE_PRIVATE)
            if (ui14.contains("q14_w")) restoreQ14VideoConfig(ui14)
            ui14.edit().putBoolean("q14_active", false).apply()
        }
        if (getSharedPreferences("iris_ui", MODE_PRIVATE).getBoolean("master_active", false)) restoreMasterCfg() // zoom is not kept across launches
        // Retire looks that are no longer part of the deliberately limited Inspired/Cinematic menus.
        if (cfg.filterId !in setOf(0, 2, 3, 4, 5, 6, 7, 8, 9, 27, 28, 29, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42)) {
            cfg.filterId = 0
            cfgDirty = true
            store.save("last", cfg)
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
        smartFocus = SmartFocus(this, root, tv, slider, cam) { cfg }
        shotGuides = ShotGuides(this, root, tv, thumb, cam) { cfg }
        cam.locationProvider = { currentLocation() }
        // The 1× physical main camera is the default. Migrate the previous logical
        // multi-camera default so the lens-cycle button starts on the real 1× lens.
        if (cfg.cameraId.isBlank() || cfg.cameraId !in cam.cameraIds || cfg.cameraId == LensStore.all) {
            val defaultCamera = cam.cameraIds.firstOrNull { it == LensStore.main }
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
            if (cfg.cameraId.isBlank() && cam.cameraIds.contains(LensStore.main)) cfg.cameraId = LensStore.main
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
            detentHaptic(slider, (f * 20).toInt(), (f * 20).toInt() % 20 == 0)
            refreshUi()
        }
        zoomSlider.onInteraction = { }
        expSlider.onInteraction = { }
        zoomSlider.onChange = { z ->
            cam.cancelZoomPull()
            cam.setZoom(z)
            detentHaptic(zoomSlider, listOf(1f, 2f, 3f, 5f, 7f).count { z >= it - 0.02f }, true)
        }
        expSlider.onChange = { v ->
            cancelExpPull()
            applyExposureValue(v)
            detentHaptic(expSlider, (v * 3).toInt(), (v * 3).toInt() % 3 == 0)
        }
        setupGestures()
        refreshUi()
        registerThermal()
        ui.postDelayed({ afReady = true; cfg.faceAf = true; applyLive() }, 3000L)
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

    private var afReady = false
    private var videoDefaultDone = false
    private var highIsoSince = 0L

    /** Fast Moving Objects on another lens: if 1/250 s would need more than ISO 2000, go to the main lens. */
    private fun fastLensGuard() {
        val dim = cfg.mode == 1 && cfg.fastMovingObjects && cfg.cameraId != LensStore.main && LensStore.main in cam.cameraIds &&
            cam.liveIso.toDouble() * cam.liveExpNs / 4_000_000.0 > 2000.0
        val now = SystemClock.elapsedRealtime()
        if (!dim) highIsoSince = 0L
        else if (highIsoSince == 0L) highIsoSince = now
        else if (now - highIsoSince > 1500L && !cam.recording && !cam.busy && cam.jobs == 0) {
            highIsoSince = 0L
            switchLens(LensStore.main)
            toast("Low light: switched to the main lens")
        }
    }

    override fun onResume() {
        activityResumed = true
        ChatLog.onNew = ::onChatLine
        SmartName.refreshPlace(this)
        if (!wbReminded && !WbStore.auto(this) && (WbStore.ageDays(this) ?: 0) >= 21) {
            wbReminded = true
            toast("White balance was calibrated over 3 weeks ago. Calibrate again from Tools")
        }
        Menu.onSwipe = { title, dir ->
            val order = listOf<Pair<(String) -> Boolean, () -> Unit>>(
                { t: String -> t.endsWith(" format") } to { showFormatPanel() },
                { t: String -> t == "Image" } to { showImageMenu() },
                { t: String -> t == "Grid and assists" } to { showGridMenu() },
                { t: String -> t == "Tools" } to { showToolsMenu() })
            val i = order.indexOfFirst { it.first(title) }
            if (i < 0) null else order[(i + dir + order.size) % order.size].second
        }
        Menu.onVisible = { title -> btStream?.pause = if (title?.startsWith("Settings") == true) "Camera phone is in Settings" else null }
        inFront = true
        ui.post { btStream?.pause = null; startBtStreamIfLinked(); startBtResume(); resumeUrlMonitor(); monitor?.let { if (ble == null) startBle(it) }; updateAudioTap() }
        super.onResume()
        startSpeech()
        if (cfg.mode == 1 && cfg.photoFormat == 2) ZeroDce.warmUp() // HDR was left on
        lastSoundAt = SystemClock.elapsedRealtime()
        ui.removeCallbacks(recordGuard)
        ui.post(recordGuard)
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
        (getSystemService(SENSOR_SERVICE) as SensorManager).let { sm ->
            val s = sm.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            if (s != null) sm.registerListener(gravityListener, s, SensorManager.SENSOR_DELAY_NORMAL)
        }
        ui.post(ticker)
        cam.onPreviewFrame = {
            val n = ++previewFrameNo
            if (n % 15L == 0L) sampleCutout() // every 15th preview frame
            if (cfg.exactPreview && cfg.mode == 1) publishPhotoPreviewCutout()
        }
        ui.post(statsTick)
    }

    override fun onPause() {
        activityResumed = false
        ui.removeCallbacks(speechTick)
        Speech.release(this, 60_000L) // keep the model a minute, for quick app switches
        stopBurst()
        runCatching { (getSystemService(SENSOR_SERVICE) as SensorManager).unregisterListener(gravityListener) }
        ui.removeCallbacks(ticker)
        cam.onPreviewFrame = null
        ui.removeCallbacks(statsTick)
        CutoutCache.standby = null
        cancelCountdown()
        cancelExpPull()
        oriListener.disable()
        btStream?.pause = "Camera phone left the app"
        if (btStream != null) btPrefs().edit().putLong("until", System.currentTimeMillis() + 600_000).apply()
        stopBtResume()
        inFront = false
        if (monitor != null) urlWasOn = localIp()
        stopMonitor() // release the Wi-Fi monitor server when the app leaves the foreground
        tap?.stop() // stop again after stopMonitor updates audio state; never leave mic capture running in background
        if (cfgDirty) store.save("last", cfg)
        cam.stop()
        super.onPause()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN && ::cam.isInitialized && !cam.processing) {
            PhotoGpuProcessor.releaseGl()
            ZeroDce.release()
            CutoutCache.standby = null
        }
    }

    override fun onDestroy() {
        btStream?.stop(); btStream = null; Menu.onVisible = {}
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
        galleryExec.shutdownNow()
        monitorExec.shutdown()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideBars()
        // A settings panel / dialog covers most of the screen: face and eye AF, segmentation and the LUT preview rest.
        if (::cam.isInitialized) {
            cam.setAnalysisPaused(!hasFocus)
            if (!hasFocus) {
                if (::eyeView.isInitialized) eyeView.hide()
                CutoutCache.standby = null
            }
            applyBwLook()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code != KeyEvent.KEYCODE_VOLUME_DOWN && code != KeyEvent.KEYCODE_VOLUME_UP) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            if (burstAllowed()) startBurst() else volumeShutter()
        } else if (event.action == KeyEvent.ACTION_UP) stopBurst()
        return true // swallow both halves so the system volume never moves
    }

    // Fast moving objects: holding the shutter (or a volume key) keeps shooting
    private var burstShots = 0
    private var burstHeld = false
    private var burstAt = 0L

    private fun burstAllowed() = cfg.mode == 1 && cfg.fastMovingObjects && cfg.timer == 0 && cfg.scene == 0 &&
        cfg.flashMode == 0 && longLeft < 0 && cam.preShots() == 1

    private val burstTick: Runnable = object : Runnable {
        override fun run() {
            if (!burstHeld || !activityResumed || !burstAllowed() || burstShots >= BURST_MAX) return
            // one frame at a time, at most about 10 a second; a full queue just waits for room
            if (SystemClock.elapsedRealtime() - burstAt >= 100L && !cam.busy && cam.jobs < cam.photoQueueLimit) burstShot()
            ui.postDelayed(this, 30L)
        }
    }

    private fun burstShot() {
        burstAt = SystemClock.elapsedRealtime()
        fire()
        if (cam.busy) {
            burstShots++
            shutterHaptic(recBtn)
        }
    }

    private fun startBurst() {
        if (burstHeld) return
        burstHeld = true
        burstShots = 0
        burstShot() // at once, so the buffered frame is the one from just before the press
        ui.postDelayed(burstTick, 300L) // a quick tap stays a single photo
    }

    private fun stopBurst() {
        if (!burstHeld) return
        burstHeld = false
        ui.removeCallbacks(burstTick)
        if (burstShots > 1) toast("$burstShots burst photos")
    }

    private var queuedShots = 0
    private var queuedUntil = 0L
    private val pendingShot: Runnable = object : Runnable {
        override fun run() {
            if (!activityResumed || cfg.mode != 1 || SystemClock.elapsedRealtime() > queuedUntil) { queuedShots = 0; return }
            if (!cam.busy) { queuedShots--; toggleRec() }
            if (queuedShots > 0) ui.postDelayed(this, 40L)
        }
    }

    /** Every press takes a photo: ones arriving while the sensor is still exposing are counted and fired in turn. */
    private fun volumeShutter() {
        // a running long exposure keeps the old behaviour: a press cancels it
        if (cfg.mode == 1 && cfg.timer == 0 && longLeft < 0 && (cam.busy || queuedShots > 0)) {
            queuedShots = minOf(queuedShots + 1, 10)
            queuedUntil = SystemClock.elapsedRealtime() + 15_000L
            ui.removeCallbacks(pendingShot)
            ui.postDelayed(pendingShot, 40L)
        } else toggleRec()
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

    fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun setT(t: TextView, s: String) {
        if (t.text.toString() != s) t.text = s
    }

    private fun setC(t: TextView, c: Int) {
        if (t.currentTextColor != c) t.setTextColor(c)
    }

    private var lastToast: Toast? = null
    private var pill: TextView? = null
    private val hidePill = Runnable {
        pill?.let { v -> v.animate().alpha(0f).translationY(-dp(12).toFloat()).setDuration(180)
            .setInterpolator(android.view.animation.AccelerateInterpolator()).withEndAction { v.visibility = View.GONE }.start() }
    }

    /** A message that drops in over the camera. Over menus and dialogs the system toast is used, so it isn't hidden. */
    fun toast(s: String) {
        lastToast?.cancel()
        pill?.let { it.removeCallbacks(hidePill); it.animate().cancel() }
        if (!::root.isInitialized || !hasWindowFocus()) {
            pill?.visibility = View.GONE
            lastToast = Toast.makeText(this, s, Toast.LENGTH_SHORT).also { it.show() }
            return
        }
        val v = pill ?: Ui.text(this, "", 13f, Color.WHITE).apply {
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = Ui.rounded(context, 0xE61C1C1E.toInt(), 20f)
            gravity = Gravity.CENTER
            maxWidth = dp(300)
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            root.addView(this, lp(WRAP, WRAP, Gravity.TOP or Gravity.CENTER_HORIZONTAL, t = dp(96)))
            pill = this
        }
        v.text = s
        v.bringToFront()
        if (v.visibility != View.VISIBLE) {
            v.visibility = View.VISIBLE
            v.alpha = 0f
            v.translationY = -dp(16).toFloat()
        }
        v.animate().alpha(1f).translationY(0f).setDuration(260).setInterpolator(Spring.BOUNCY).start()
        v.postDelayed(hidePill, 2200)
    }

    private fun lp(w: Int, h: Int, g: Int, l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0) =
        FrameLayout.LayoutParams(w, h, g).apply { setMargins(l, t, r, b) }

    private fun roundBg(color: Int, radiusDp: Int, stroke: Int? = null) = GradientDrawable().apply {
        cornerRadius = dp(radiusDp).toFloat()
        setColor(color)
        stroke?.let { setStroke(dp(1), it) }
    }

    /** Material 3 surface with native Android ripple feedback. */
    private fun materialSurface(color: Int, radiusDp: Int, stroke: Int? = null, ripple: Int = 0x33F2B445): RippleDrawable {
        val shape = roundBg(color, if (radiusDp in 14..30) 10 else radiusDp, stroke)
        return RippleDrawable(ColorStateList.valueOf(ripple), shape, null)
    }

    private fun chipBg(active: Boolean) = materialSurface(
        if (active) Ui.ACCENT else 0x99101012.toInt(),
        20,
        if (active) Ui.ACCENT else 0x2EFFFFFF,
        if (active) 0x33FFFFFF else (Ui.ACCENT and 0x00FFFFFF) or 0x33000000
    )

    private fun setActive(t: TextView, on: Boolean) {
        // refreshUi runs on every slider step: skip chips that already look right
        if (t.isSelected == on && t.currentTextColor == (if (on) Ui.ON_ACCENT else 0xFFF3F0E8.toInt())) return
        t.isSelected = on
        val was = t.currentTextColor == Ui.ON_ACCENT
        if (was != on && t.isAttachedToWindow && t.alpha > 0f) { // a small pop when a control switches on or off
            t.animate().scaleX(1.07f).scaleY(1.07f).setDuration(80)
                .withEndAction { t.animate().scaleX(1f).scaleY(1f).setDuration(320).setInterpolator(Spring.BOUNCY).start() }
                .start()
        }
        t.background = chipBg(on)
        t.setTextColor(if (on) Ui.ON_ACCENT else 0xFFF3F0E8.toInt())
        t.elevation = dp(if (on) 2 else 0).toFloat()
    }

    private fun pressAnim() = android.animation.StateListAnimator().apply {
        fun to(v: Float, ms: Long) = android.animation.ObjectAnimator.ofPropertyValuesHolder(null as Any?,
            android.animation.PropertyValuesHolder.ofFloat(View.SCALE_X, v),
            android.animation.PropertyValuesHolder.ofFloat(View.SCALE_Y, v)).setDuration(ms)
        addState(intArrayOf(android.R.attr.state_pressed), to(0.94f, 60))
        addState(intArrayOf(), to(1f, 140))
    }

    private fun chip(text: String, onLong: (() -> Unit)? = null, onClick: () -> Unit): TextView =
        TextView(this).apply {
            stateListAnimator = pressAnim()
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
            setOnClickListener { performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY); onClick() }
            if (onLong != null) setOnLongClickListener {
                onLong()
                true
            }
        }

    private fun readout(label: String, onClick: () -> Unit): Readout {
        val l = TextView(this).apply {
            text = label
            setTextColor(GREY)
            textSize = 9.5f
            letterSpacing = 0.1f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
        }
        val v = TextView(this).apply {
            setTextColor(Ui.TEXT)
            textSize = 14f
            gravity = Gravity.CENTER
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setMinimumHeight(dp(48))
            background = materialSurface(Ui.CARD, 14, Ui.STROKE)
            elevation = dp(1).toFloat()
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            addView(l)
            addView(v)
        }
        return Readout(box, v)
    }

    fun row(vararg v: View): HorizontalScrollView {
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

    private fun strip(label: TextView?, vararg views: View): LinearLayout {
        val s = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = materialSurface((Ui.CARD and 0xE6FFFFFF.toInt()), 20, 0x6638383C)
            elevation = dp(3).toFloat()
            setPadding(dp(8), dp(5), dp(8), dp(5))
        }
        if (label != null) s.addView(label, LinearLayout.LayoutParams(dp(74), WRAP))
        views.forEach { v ->
            val params = if (v is ZoomSlider) LinearLayout.LayoutParams(dp(if (isPortrait()) 210 else 280), dp(52))
            else LinearLayout.LayoutParams(WRAP, WRAP)
            params.setMargins(dp(2), 0, dp(2), 0)
            s.addView(v, params)
        }
        return s
    }

    fun label(text: String) = TextView(this).apply {
        this.text = text
        setTextColor(GREY)
        textSize = 10f
        letterSpacing = 0.1f
        setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
    }

    /** Wraps a control in a draggable frame (movable in Edit layout mode) and adds it to the screen. */
    private fun drag(
        key: String, child: View, w: Int, h: Int, g: Int,
        l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0
    ): DragFrame {
        val f = DragFrame(this, key)
        f.onSelected = { selectFrameForResize(f) }
        f.onSized = { scheduleDefaultsRelayout() }
        f.addView(
            child,
            FrameLayout.LayoutParams(if (w == WRAP) WRAP else MATCH, if (h == WRAP) WRAP else MATCH)
        )
        root.addView(f, lp(w, h, g, l, t, r, b))
        frames.add(f)
        return f
    }


    fun choose(title: String, labels: List<String>, onPick: (Int) -> Unit) {
        Ui.listSheet(this, title, labels, onPick)
    }

    /** Minimal monochrome shutter/video glyph used by the photo/video mode switch. */

    /** Photo / video pill switch: a dark pill with a round amber thumb that slides under the active mode's icon. */
    private class ModeSwitch(context: Context) : TextView(context) {
        private val d = context.resources.displayMetrics.density
        private val pill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = (Ui.CARD and 0xF2FFFFFF.toInt()) }
        private val thumb = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.ACCENT }
        private val dark = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.ON_ACCENT }
        private val cream = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFECECEC.toInt() }
        private val hole = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.ACCENT; style = Paint.Style.STROKE }
        private var pos = 0f // 0 = photo (thumb left) .. 1 = video (thumb right)
        private var target = 0f
        private var anim: android.animation.ValueAnimator? = null
        private val path = android.graphics.Path()
        init { isClickable = true; isFocusable = true }

        private var gliding = false
        var hold = false // true from the tap until the mode switch is over
        private val holeOff = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF222222.toInt(); style = Paint.Style.STROKE }

        fun setPhoto(photo: Boolean, animate: Boolean = true) {
            if (hold) return // cfg.mode still has the old value during the switch
            val t = if (photo) 0f else 1f
            if (t == target) return
            target = t
            anim?.cancel()
            if (!animate) { pos = t; invalidate(); return }
            anim = android.animation.ValueAnimator.ofFloat(pos, t).apply {
                duration = 420
                interpolator = android.view.animation.PathInterpolator(0.34f, 1.35f, 0.44f, 1f)
                addUpdateListener { pos = it.animatedValue as Float; invalidate() }
                start()
            }
        }

        /** Glides to the other side first, then runs [then]: the camera restart would otherwise freeze the animation. */
        fun glide(then: () -> Unit) {
            if (gliding) return
            gliding = true
            setPhoto(target == 1f)
            hold = true
            postDelayed({ gliding = false; then() }, 130L) // the toggle is most of the way across by now
        }

        override fun onMeasure(w: Int, h: Int) = setMeasuredDimension((88 * d).toInt(), (42 * d).toInt())

        private fun camera(c: android.graphics.Canvas, cx: Float, cy: Float, s: Float, body: Paint, lens: Paint) {
            val w = s * 1.15f; val h = s * 0.82f
            c.drawRoundRect(cx - w / 2, cy - h / 2 + s * 0.06f, cx + w / 2, cy + h / 2 + s * 0.06f, s * 0.12f, s * 0.12f, body)
            c.drawRoundRect(cx - s * 0.22f, cy - h / 2 - s * 0.08f, cx + s * 0.22f, cy - h / 2 + s * 0.14f, s * 0.06f, s * 0.06f, body)
            lens.strokeWidth = s * 0.14f
            c.drawCircle(cx, cy + s * 0.08f, s * 0.2f, lens)
        }

        private fun video(c: android.graphics.Canvas, cx: Float, cy: Float, s: Float, p: Paint) {
            val w = s * 0.86f; val h = s * 0.76f
            c.drawRoundRect(cx - s * 0.62f, cy - h / 2, cx - s * 0.62f + w, cy + h / 2, s * 0.14f, s * 0.14f, p)
            path.reset()
            path.moveTo(cx + s * 0.34f, cy - s * 0.12f); path.lineTo(cx + s * 0.62f, cy - s * 0.3f)
            path.lineTo(cx + s * 0.62f, cy + s * 0.3f); path.lineTo(cx + s * 0.34f, cy + s * 0.12f); path.close()
            c.drawPath(path, p)
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            val r = h / 2f
            canvas.drawRoundRect(0f, 0f, w, h, r, r, pill)
            val at = pos.coerceIn(0f, 1f)
            val tx = r + (w - 2 * r) * at
            val stretch = r * 0.5f * (1f - kotlin.math.abs(2f * at - 1f)) // the pill stretches mid-way
            canvas.drawRoundRect(tx - r - stretch, 0f, tx + r + stretch, h, r, r, thumb)
            val ic = h * 0.30f
            val leftC = r; val rightC = w - r
            // photo icon (left): dark on the thumb, cream otherwise; video icon (right) the other way round
            val photoOn = pos < 0.5f
            // the chosen icon grows as the thumb arrives under it
            camera(canvas, leftC, r, ic * (1f + 0.14f * (1f - at)), if (photoOn) dark else cream, if (photoOn) hole else holeOff.also { it.strokeWidth = ic * 0.14f })
            video(canvas, rightC, r, ic * (1f + 0.14f * at), if (photoOn) cream else dark)
        }
    }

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
            textSize = 14f
            setTextColor(Ui.TEXT)
            setLineSpacing(0f, 1.2f)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            minimumHeight = dp(52)
            gravity = Gravity.CENTER_VERTICAL
            background = materialSurface(Ui.CARD, 14, 0x00000000)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

    private fun formatItems(): List<Pair<String, () -> Unit>> {
        val lens = "Lens: ${runCatching { cam.cameraLabel(cfg.cameraId) }.getOrDefault("Current lens")}" to { pickLens() }
        if (cfg.mode == 1) {
            val size = runCatching { cam.captureSize() }.getOrNull()
            val sizeText = size?.let { "%.1f MP".format(it.width * it.height / 1e6) } ?: "Unavailable"
            val raw = cfg.photoFormat == 1
            val hdr = cfg.photoFormat == 2
            val jpeg = !raw
            fun onOff(v: Boolean) = if (v) "On" else "Off"
            return buildList {
                add("Photo size: $sizeText" to { pickPhotoRes() })
                add("File type: ${fileTypeName()}" to { pickFileType() })
                if (jpeg && !hdr) {
                    add("Display P3: ${onOff(cfg.photoP3)}" to { toggleP3() })
                    if (cam.ultraHdrAvailable) add("Ultra HDR (camera): ${onOff(cfg.photoFormat == 3)}" to { toggleUltraHdr() })
                }
                add("HDR: ${onOff(hdr)}" to { toggleHdr() })
                add("Scene: ${arrayOf("Normal", "Night", "Astro")[cfg.scene.coerceIn(0, 2)]}" to { pickScene() })
                add("Portrait photo mode: ${if (cfg.portraitPhotoModeEnabled) if (cfg.portraitSmart) "Smart" else "Manual" else "Off"}" to { showPortraitPhotoModeDialog() })
                add(lens)
            }
        }
        return listOf(
            "Resolution: ${resLabel()}" to { pickRes() },
            "Aspect ratio: ${Ratios.NAMES[cfg.ratio.coerceIn(0, Ratios.NAMES.lastIndex)]}" to { pickAspectRatio() },
            "Frame rate: ${cfg.fps} fps" to { pickFps() },
            "Bitrate: ${cfg.bitrateMbps} Mbps" to { pickBitrate() },
            "Codec: ${codecLabel()}" to { pickCodec() },
            "Bit depth: ${if (cfg.videoTenBit) "10-bit HLG" else "8-bit"}" to { toggleTenBitVideo() },
            lens
        )
    }

    private fun toggleTenBitVideo() {
        if (!idle()) return
        if (!cfg.videoTenBit && !cam.tenBitVideoSupported) {
            toast("This phone or lens cannot record 10-bit: staying on 8-bit")
            return
        }
        cfg.videoTenBit = !cfg.videoTenBit
        streamChanged()
    }

    private fun showFormatPanel() {
        val photo = cfg.mode == 1
        Menu.show(this, if (photo) "Photo format" else "Video format", listOf(
            Menu.Section("Picture", listOf("Resolution", "Aspect ratio", "Frame rate", "Photo size", "File type", "Display P3", "Ultra HDR", "HDR", "Scene", "Portrait")),
            Menu.Section("Encoding", listOf("Bitrate", "Codec", "Bit depth")),
            Menu.Section("Camera", listOf("Lens"))
        ), fullScreen = false, searchable = false, closesMenu = { false }) { formatItems() }
    }

    private fun showGridMenu() {
        Menu.show(this, "Grid and assists", listOf(
            Menu.Section("Framing", listOf("Grid", "Rotate")),
            Menu.Section("Exposure and focus", listOf("Zebra", "Focus peaking", "False colour"))
        ), fullScreen = false, searchable = false, closesMenu = { false }) { gridItems() }
    }

    private fun showLooksDialog() {
        val groups = listOf(
            "Inspired" to listOf(27, 31, 29, 28),
            "Cinema LUT" to (listOf(33, 34, 35, 36, 37, 38, 39) + if (CineLut.has(CineLut.CUSTOM_ID)) listOf(CineLut.CUSTOM_ID) else emptyList()),
            "Infrared & Monochrome" to listOf(40, 41, 42),
            "Cinematic" to listOf(2, 3, 4, 5, 6, 7, 8, 9)
        )
        val names = Look.FILTER_NAMES
        val intensity = if (cfg.mode == 1) cfg.photoFilterIntensity else cfg.filterIntensity
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(8)) }
        val dlgRef = arrayOfNulls<androidx.appcompat.app.AlertDialog>(1)
        val backupLook = getSharedPreferences("iris_ui", MODE_PRIVATE).getInt("look_backup", 0)
        box.addView(android.widget.Switch(this).apply {
            text = "Looks & LUT"
            setTextColor(0xFFF3F0E8.toInt())
            textSize = 15f
            isChecked = cfg.filterId != 0
            isEnabled = cfg.filterId != 0 || backupLook != 0
            setPadding(0, dp(6), 0, dp(10))
            setOnCheckedChangeListener { _, _ ->
                dlgRef[0]?.dismiss()
                toggleLooks() // off remembers the look, on brings it back
            }
        })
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
            box.addView(panelAction("Background colour shift", shiftDetail) {
                showBackgroundColorShiftDialog()
            }, LinearLayout.LayoutParams(MATCH, WRAP).apply { setMargins(0, dp(8), 0, dp(8)) })
            val bokehDetail = if (cfg.bokehEnhancementEnabled) "ON · Face-only · Strength ${cfg.bokehStrength}% · Glow ${cfg.bokehGlow}%" else "OFF · Auto activates with portrait mode when a face is detected"
            box.addView(panelAction("Bokeh enhancement", bokehDetail) {
                showBokehEnhancementDialog()
            }, LinearLayout.LayoutParams(MATCH, WRAP).apply { setMargins(0, 0, 0, dp(8)) })
        }
        if (cfg.mode == 1) {
            val toneDetail = if (cfg.bgToneLevel > 0) "ON · " + BgTone.NAMES[cfg.bgToneLevel] else "OFF · Blends hair edges into the blurred background (portrait blur)"
            box.addView(panelAction("SUBTLE BACKGROUND DESATURATION", toneDetail) {
                choose("Subtle background desaturation", BgTone.NAMES.mapIndexed { i, n -> (if (cfg.bgToneLevel == i) "✓ " else "") + n }) {
                    cfg.bgToneLevel = it
                    cfgDirty = true
                    store.save("last", cfg)
                    dlgRef[0]?.dismiss()
                    showLooksDialog()
                }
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
        val lensId = if (cfg.cameraId == LensStore.all) activeCalibrationLensId ?: LensStore.all else cfg.cameraId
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
        if (FilmFx.isFilm(cfg.filterId)) {
            val grainLabel = TextView(this).apply {
                text = "FILM GRAIN · ${cfg.filmGrainPct}%"
                setTextColor(0xFFF3F0E8.toInt()); textSize = 12f; setPadding(0, dp(10), 0, 0)
            }
            box.addView(grainLabel, LinearLayout.LayoutParams(MATCH, WRAP))
            box.addView(SeekBar(this).apply {
                max = 100
                progress = cfg.filmGrainPct
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                        grainLabel.text = "FILM GRAIN · $value%"
                        if (fromUser) {
                            cfg.filmGrainPct = value
                            FilmFx.userScale = value / 100f
                            cfgDirty = true
                            applyBwLook()
                        }
                    }
                    override fun onStartTrackingTouch(bar: SeekBar?) {}
                    override fun onStopTrackingTouch(bar: SeekBar?) {
                        store.save("last", cfg)
                        if (cfg.mode == 0) streamChanged()
                    }
                })
            }, LinearLayout.LayoutParams(MATCH, WRAP))
            box.addView(TextView(this).apply {
                text = "Lowers the artificial grain of the four Vintage Film looks. Photos, preview and video all follow it."
                setTextColor(Ui.BODY); textSize = 11.5f; setPadding(0, dp(2), 0, dp(6))
            })
        }
        if (FilmFx.isFilm(cfg.filterId)) {
            val vigLabel = TextView(this).apply {
                text = "VIGNETTE · ${cfg.vignettePct}%"
                setTextColor(0xFFF3F0E8.toInt()); textSize = 12f; setPadding(0, dp(10), 0, 0)
            }
            box.addView(vigLabel, LinearLayout.LayoutParams(MATCH, WRAP))
            box.addView(SeekBar(this).apply {
                max = 100
                progress = cfg.vignettePct
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                        vigLabel.text = "VIGNETTE · $value%"
                        if (fromUser) { cfg.vignettePct = value; cfgDirty = true; applyBwLook() }
                    }
                    override fun onStartTrackingTouch(bar: SeekBar?) {}
                    override fun onStopTrackingTouch(bar: SeekBar?) { store.save("last", cfg) }
                })
            }, LinearLayout.LayoutParams(MATCH, WRAP))
        }
        addRgbChannel("RED", cfg.rgbRed) { cfg.rgbRed = it }
        addRgbChannel("GREEN", cfg.rgbGreen) { cfg.rgbGreen = it }
        addRgbChannel("BLUE", cfg.rgbBlue) { cfg.rgbBlue = it }
        box.addView(TextView(this).apply {
            text = "100% is neutral · saved independently for each lens"
            setTextColor(Ui.BODY)
            textSize = 11.5f
            setPadding(0, dp(2), 0, dp(4))
        })
        dlgRef[0] = MaterialAlertDialogBuilder(this).setTitle("Looks")
            .setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton("Done", null).show().also { Ui.sheet(it) }
    }

    private fun showPortraitPhotoModeDialog() {
        if (cfg.mode != 1 || !idle()) return
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(8)) }
        val note = TextView(this).apply {
            text = "Photo-only. When one or two faces are detected and Portrait Mode is switched on, the blur is applied. Confirmation lasts five minutes; effects turn off when the face leaves and reactivate if they return during that period. Three or more faces never activate portrait mode. Smart blur follows the distance on the focus slider: none at 5 m or further, rising to full at 2 m and closer. Manual keeps the blur at the amount you set."
            setTextColor(Ui.BODY); textSize = 12f; setPadding(0, 0, 0, dp(10))
        }
        box.addView(note)
        val enabled = android.widget.Switch(this).apply { text = "Portrait photo mode"; setTextColor(0xFFF3F0E8.toInt()); isChecked = cfg.portraitPhotoModeEnabled }
        box.addView(enabled)
        enabled.setOnCheckedChangeListener { _, checked -> cfg.portraitPhotoModeEnabled = checked; cfgDirty = true }
        addBlurModeControls(box, false)
        MaterialAlertDialogBuilder(this).setTitle("Portrait photo mode").setView(box).setNegativeButton("Done", null).show().also { Ui.sheet(it) }
    }

    private fun showBokehEnhancementDialog() {
        if (cfg.mode != 1 || !idle()) return
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }
        val note = TextView(this).apply {
            text = "Photo-only. Bokeh Enhancement follows the confirmed one/two-face Portrait Mode window. It uses the selected strength, glow and aperture settings, and enhances existing background highlights rather than creating optical bokeh from nothing. Default strength is 25%."
            setTextColor(Ui.BODY); textSize = 12f; setPadding(0, 0, 0, dp(10))
        }
        box.addView(note)
        val enabled = android.widget.Switch(this).apply {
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
        MaterialAlertDialogBuilder(this).setTitle("Bokeh enhancement").setView(box).setNegativeButton("Done", null).show().also { Ui.sheet(it) }
    }

    private fun showBackgroundColorShiftDialog() {
        if (cfg.mode != 1 || !idle()) return

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }
        val note = TextView(this).apply {
            text = "The original subject colours are protected. These controls affect the background of saved photos only."
            setTextColor(Ui.BODY)
            textSize = 12f
            setPadding(0, 0, 0, dp(10))
        }
        box.addView(note)

        val enabled = android.widget.Switch(this).apply {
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
            .setTitle("Background colour shift")
            .setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton("Done", null)
            .show().also { Ui.sheet(it) }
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
        if (requestCode == ShotGuides.PICK) {
            if (resultCode == RESULT_OK) data?.data?.let { shotGuides.onPicked(it) }
            return
        }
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
                    getSharedPreferences("iris_ui", MODE_PRIVATE).edit().putBoolean("master_lut", false).apply()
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
        if (cfg.portraitVideo && cfg.mode == 0 && ::cam.isInitialized && !cam.portraitLooksAllowed()) {
            toast("With Portrait video, Looks work up to 1440p 30 fps")
            return true
        }
        return false
    }

    /** Selects look [id] (0 = none) for photo and video and rebuilds what depends on it. */
    private fun selectLook(id: Int, announce: Boolean) {
        // The vintage film looks default to 1080p video (grain and film artifacts are made for it); 720p stays selectable.
        if (FilmFx.isFilm(id) && cfg.mode == 0 && !cfg.portraitVideo) {
            val shownH = if (cfg.outH in 1 until cfg.height) cfg.outH else cfg.height
            if (shownH > 1080 && selectVideoHeight(1080)) toast("Vintage looks use 1080p video")
        }
        cfg.filterId = id
        cfg.bw = id == 1
        cfg.blue = false
        cfg.glow = false
        cfg.photoLook = 0
        cfgDirty = true
        store.save("last", cfg) // the last look is remembered
        // The recording EGL pipeline is created when Camera2 is configured.
        // Rebuild it whenever the selected video look changes so the encoder
        // receives the filtered renderer surface, not the raw recorder surface.
        if (cfg.mode == 0) streamChanged() else applyLive()
        if (announce) toast(if (id == 0) "Looks off" else "${Look.FILTER_NAMES[id]} selected")
        refreshUi()
    }

    private fun toggleLog() {
        if (!idle() || lookLocked()) return
        if (cfg.logId > 0) { setLog(0); return }
        val last = getSharedPreferences("iris_ui", MODE_PRIVATE).getInt("log_last", 0)
        if (ColourProfiles.isLog(last)) setLog(last) else pickColour()
    }

    /** LOG is independent of the look: the look is applied on top of it. */
    private fun setLog(id: Int) {
        if (id > 0 && cfg.openGate && cfg.mode == 0) { toast("LOG is off in open gate"); return }
        cfg.logId = id
        if (id > 0) explainLogOnce()
        cfgDirty = true
        store.save("last", cfg)
        if (id > 0) getSharedPreferences("iris_ui", MODE_PRIVATE).edit().putInt("log_last", id).apply()
        if (id > 0 && cfg.filterId > 0) lutPreviewOn = true
        if (cfg.mode == 0) streamChanged() else applyLive()
        applyLive()
        applyBwLook()
        toast(if (id == 0) "LOG off" else "${Look.FILTER_NAMES[id]} on")
        refreshUi()
    }

    private fun explainLogOnce() {
        val ui = getSharedPreferences("iris_ui", MODE_PRIVATE)
        if (ui.getBoolean("log_note_seen", false)) return
        ui.edit().putBoolean("log_note_seen", true).apply()
        MaterialAlertDialogBuilder(this)
            .setTitle("Before you use LOG")
            .setMessage(listOf(
                "LOG makes the picture flat and grey on purpose, so that you can colour grade it later.",
                "8-bit video does not need LOG. Here it only gives you a base for some light colour grading.",
                "LOG cannot bring back colours or dynamic range that an 8-bit recording never captured.",
                "LOG works well only with 10-bit video, which has far finer tone steps to stretch.",
                "Heavy grading on 8-bit LOG can cause banding in skies and walls, and more noise in shadows.",
                "Photos are the same: 8-bit LOG gives only slight editing flexibility. Use RAW for real latitude.",
                "For a finished result straight from the camera, leave LOG off."
            ).joinToString("\n\n") { "•  $it" })
            .setPositiveButton("Got it", null)
            .show()
    }

    private fun coloursText() = if (cfg.logId > 0) Look.FILTER_NAMES[cfg.logId] else "Off"

    private fun pickColour() {
        if (!idle() || lookLocked()) return
        val ids = listOf(0, ColourProfiles.LOGC3, ColourProfiles.LOGC4, ColourProfiles.AGX)
        val labels = listOf("Off", "ARRI LogC3 (EI 800)", "ARRI LogC4", "AgX")
        choose("LOG colour", ids.indices.map { (if (ids[it] == cfg.logId) "✓ " else "") + labels[it] }) { setLog(ids[it]) }
    }

    /** Universal looks switch: off remembers the current look, on brings it back. */
    private fun toggleLooks() {
        if (!idle() || lookLocked()) return
        val ui = getSharedPreferences("iris_ui", MODE_PRIVATE)
        if (cfg.filterId != 0) {
            ui.edit().putInt("look_backup", cfg.filterId).apply()
            selectLook(0, true)
        } else {
            val b = ui.getInt("look_backup", 0)
            if (b == 0) toast("No look to switch on. Pick one under LOOKS") else {
                selectLook(b, true)
                if (cfg.mode == 0) {
                    lutPreviewOn = true
                    applyBwLook()
                    refreshUi()
                }
            }
        }
    }

    /** HDR chip (photo): 3-frame HDR on / off; long press opens the capture mode list. */
    private fun dropHdrForFast() {
        if (!cfg.fastMovingObjects || cfg.photoFormat < 2) return
        cfg.photoFormat = 0
        getSharedPreferences("iris_ui", MODE_PRIVATE).edit().putInt("zerodce4", 0).apply()
        streamChanged()
    }

    private fun toggleHdr() {
        if (!idle()) return
        if (cfg.mode != 1) {
            toast("HDR is for photos")
            return
        }
        if (cfg.fastMovingObjects) { toast("HDR is off while Fast moving objects is on"); return }
        val prefs = getSharedPreferences("iris_ui", MODE_PRIVATE)
        if (cfg.photoFormat == 2) {
            val back = prefs.getInt("format_backup", 0)
            cfg.photoFormat = if (back == 2) 0 else back
            prefs.edit().putInt("zerodce4", 0).apply() // shadow lift is off unless HDR is on
            toast("HDR off")
        } else {
            if (!cam.manualSensor) {
                toast("HDR needs manual exposure, which this lens doesn't offer")
                return
            }
            cfg.photoP3 = false
            prefs.edit().putInt("format_backup", cfg.photoFormat).apply()
            cfg.photoFormat = 2
            cfg.scene = 0
            prefs.edit().putInt("zerodce4", prefs.getInt("zerodce_pick", ZeroDce.DEFAULT_PCT)).apply() // shadow lift comes on by itself with HDR
            ZeroDce.warmUp()
            toast("HDR on · ${cfg.hdrFrames} frames")
        }
        cfg.photoW = 0
        cfg.photoH = 0
        streamChanged()
    }

    /** PREVIEW chip: 1080p preview that shows what will be recorded / saved (LUT, portrait cut-out, ...). */
    private fun toggleExactPreview() {
        if (!idle()) return
        cfg.exactPreview = !cfg.exactPreview
        cam.grade.exact = cfg.exactPreview
        if (!cfg.exactPreview) cam.grade.pStrength = 0f
        appliedPreviewGl = false
        toast(if (cfg.exactPreview) "Preview: 1080p, showing exactly what will be ${if (cfg.mode == 0) "recorded" else "saved"}" else "Preview: normal")
        streamChanged()
    }

    private var photoMaskStamp = 0L

    /** Photo preview: hands the live person cut-out to the preview shader so the portrait blur is visible before the shot. */
    private fun publishPhotoPreviewCutout() {
        if (!::cam.isInitialized) return
        val pct = cam.photoPreviewBlurPct()
        val c = CutoutCache.fresh(1200L)
        val g = cam.grade
        if (pct <= 0 || c == null) {
            g.pStrength = 0f
            return
        }
        if (c.atMs != photoMaskStamp) {
            photoMaskStamp = c.atMs
            val b = ByteArray(c.w * c.h)
            for (i in b.indices) b[i] = (c.mask[i].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
            g.publishMask(b, c.w, c.h)
        }
        g.pBlur = (pct / 100f).coerceIn(0f, 1f)
        g.pMatte = false
        val bl = if (cfg.mode == 1) cfg.bgToneLevel else 0
        g.bgTone = if (bl > 0) floatArrayOf(BgTone.sat(bl), BgTone.gain(bl), BgTone.contrast(bl), BgTone.LIFT) else floatArrayOf(1f, 1f, 1f, 0f)
        g.pStrength = 1f
    }

    private fun toggleLutPreview() {
        if (cfg.filterId == 0) {
            toast("No look selected. Pick one under LOOKS first")
            return
        }
        lutPreviewOn = !lutPreviewOn
        applyBwLook()
        refreshUi()
        toast(if (lutPreviewOn) "LUT preview on (recording is unchanged)" else "LUT preview off")
    }

    private fun applyLook(id: Int) {
        if (id > 0 && cfg.openGate && cfg.mode == 0) { toast("Looks are off in open gate"); return }
        if (!idle() || lookLocked()) return
        if (id > 0 && cfg.logId > 0) lutPreviewOn = true
        cfg.filterId = id
        cfg.bw = id == 1
        cfg.blue = false
        cfg.glow = false
        cfg.photoLook = 0
        cfgDirty = true
        store.save("last", cfg) // the last look is remembered
        if (cfg.mode == 0) streamChanged() else applyLive()
        toast("${Look.FILTER_NAMES[id]} selected")
    }

    private val modeTabs = ArrayList<TextView>()

    private fun modeToggle(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        modeTabs.clear()
        listOf("AUTO", "SMART", "MANUAL").forEachIndexed { i, name ->
            val tab = chip(name) { pickExposureMode(i) }
            tab.textSize = 10f
            tab.minWidth = 0; tab.minimumWidth = 0
            tab.setPadding(dp(6), dp(7), dp(6), dp(7))
            modeTabs.add(tab)
            addView(tab, LinearLayout.LayoutParams(WRAP, WRAP).apply { setMargins(dp(2), 0, dp(2), 0) })
        }
    }

    private fun pickExposureMode(i: Int) {
        if (cfg.mode == 1) {
            if (i == 1 && !cam.smartIsoSupported) { toast("Smart mode needs manual sensor exposure support on this lens"); return }
            cfg.photoExposureMode = i
            cfgDirty = true
        } else cfg.manualExposure = i == 2
        cam.clearAeLock()
        applyLive()
        refreshReadouts()
    }

    private fun updateModeTabs() {
        if (modeTabs.size < 3) return
        val on = if (cfg.mode == 1) cfg.photoExposureMode else if (cfg.manualExposure) 2 else 0
        modeTabs[1].visibility = if (cfg.mode == 1) View.VISIBLE else View.GONE
        modeTabs.forEachIndexed { i, t -> setActive(t, i == on) }
    }

    private fun toggleExposureControls() {
        if (!exposureControlsExpanded && zoomControlsExpanded) toggleZoomControls()
        exposureControlsExpanded = !exposureControlsExpanded
        exposureControlsChip.text = if (exposureControlsExpanded) "••• ◂" else "•••"
        setActive(exposureControlsChip, exposureControlsExpanded)
        val controls = listOf(rEv.box, rAe.box)
        if (exposureControlsExpanded) {
            controls.forEach { view ->
                view.animate().cancel()
                view.visibility = View.VISIBLE
                view.alpha = 0f
                view.translationX = -dp(18).toFloat()
                view.animate().alpha(1f).translationX(0f).setDuration(240L).setInterpolator(Spring.BOUNCY).start()
            }
        } else {
            controls.forEach { view ->
                view.animate().cancel()
                view.animate().alpha(0f).translationX(-dp(18).toFloat()).setDuration(140L).setInterpolator(android.view.animation.AccelerateInterpolator())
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
                chip.animate().alpha(1f).translationX(0f).setDuration(240L).setInterpolator(Spring.BOUNCY).start()
            } else {
                chip.animate().alpha(0f).translationX(-dp(16).toFloat()).setDuration(140L).setInterpolator(android.view.animation.AccelerateInterpolator())
                    .withEndAction { chip.visibility = View.GONE; chip.alpha = 1f; chip.translationX = 0f }.start()
            }
        }
        (listOf(zA, zB, zoomGo, zoomTime, zoomLink)).forEach { view ->
            view.animate().cancel()
            if (zoomControlsExpanded && cfg.mode == 0) {
                view.visibility = View.VISIBLE
                view.alpha = 0f
                view.translationX = -dp(16).toFloat()
                view.animate().alpha(1f).translationX(0f).setDuration(240L).setInterpolator(Spring.BOUNCY).start()
            } else {
                view.animate().alpha(0f).translationX(-dp(16).toFloat()).setDuration(140L).setInterpolator(android.view.animation.AccelerateInterpolator())
                    .withEndAction { view.visibility = View.GONE; view.alpha = 1f; view.translationX = 0f }.start()
            }
        }
    }

    // ---------- UI building ----------

    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        // Camera cut-outs (notch / punch hole): the preview fills the screen, the controls keep clear of the cut-out.
        root.setOnApplyWindowInsetsListener { _, ins ->
            var l = 0; var t = 0; var r = 0; var b = 0
            if (Build.VERSION.SDK_INT >= 28) ins.displayCutout?.let { l = it.safeInsetLeft; t = it.safeInsetTop; r = it.safeInsetRight; b = it.safeInsetBottom }
            if (l != insL || t != insT || r != insR || b != insB) {
                insL = l; insT = t; insR = r; insB = b
                if (::cam.isInitialized && root.width > 0) root.post { applyOrientationLayout(); root.post { applyPositions() } }
            }
            ins
        }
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
        // live CPU / GPU / RAM load in the very corner: no padding, tiny, colour coded green / yellow / red
        statsView = LoadMeter(this)
        applyReadoutLook()
        statsView.setOnClickListener { showLoadReadout() }
        drag("loadMeter", statsView, WRAP, WRAP, Gravity.TOP or Gravity.START, 0, 0, 0, 0)
        audioAlert = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 12f
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = materialSurface(0xF2B3261E.toInt(), 12, 0x00000000)
            visibility = View.GONE
            setOnClickListener { openSoundStudio() }
        }
        root.addView(audioAlert, lp(WRAP, WRAP, Gravity.TOP or Gravity.CENTER_HORIZONTAL, 0, dp(78), 0, 0))
        histView = HistogramView(this)
        histView.visibility = if (histogramOn()) View.VISIBLE else View.GONE
        drag("histogram", histView, dp(104), dp(48), Gravity.TOP or Gravity.START, dp(150), dp(80), 0, 0)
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
            background = materialSurface((Ui.CARD and 0xE6FFFFFF.toInt()), 14, 0x66494D55)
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
        imageChip = chip("IMAGE \u25BE") { showImageMenu() }
        filtersChip = chip("LOOKS ▾") { if (cfg.openGate && cfg.mode == 0) toast("Looks are off in open gate") else showLooksDialog() }
        gridChip = chip("GRID \u25BE") { showGridMenu() }
        toolsChip = chip("TOOLS \u25BE") { showToolsMenu() }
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
                setColor(0xE6111112.toInt())
                cornerRadii = floatArrayOf(0f, 0f, 0f, 0f, dp(22).toFloat(), dp(22).toFloat(), dp(22).toFloat(), dp(22).toFloat())
                setStroke(dp(1), 0x6638383C)
            }
            elevation = dp(4).toFloat()
            setPadding(dp(12), dp(6), dp(12), dp(10))
        }
        top.addView(timecode, LinearLayout.LayoutParams(dp(112), WRAP))
        top.addView(meter, LinearLayout.LayoutParams(dp(70), dp(8)).apply { setMargins(0, 0, dp(8), 0) })
        chipRow = row(formatChip, imageChip, filtersChip, gridChip, toolsChip)
        top.addView(chipRow, LinearLayout.LayoutParams(0, WRAP, 1f))
        statusText.isSingleLine = true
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
        // LUT: tap switches the look on / off. Long press: video = LUT preview on / off, photo = pick the look / LUT
        tLut = chip("LUT", { if (cfg.mode == 0) toggleLutPreview() else showLooksDialog() }) { toggleLooks() }
        // HDR (photo): 3-frame Mertens fusion on / off. PREVIEW: 1080p preview that shows exactly what will be saved
        tHdr = chip("HDR", { pickCaptureMode() }) { toggleHdr() }
        // LOG: tap switches the chosen colour profile on / off, long press chooses which one
        logChip = chip("LOG", { pickColour() }) { toggleLog() }
        drag("toolLog", logChip, dp(70), WRAP, Gravity.START or Gravity.CENTER_VERTICAL, dp(82), dp(20), 0, 0)
        tPreview = chip("PREVIEW") { toggleExactPreview() }
        tRaw = chip("JPEG") { toggleRaw() }
        tPortrait = chip("PORTRAIT", { showPortraitBlurDialog() }) { togglePortraitButton() }
        tTorch = chip("") { if (cfg.mode == 1) cycleFlash() else cam.toggleTorch() }
        // Focus peaking and false colour moved into the GRID menu; the chips stay (unattached) so state code is unchanged.
        tPeak = chip("PEAK") { }
        tFalse = chip("FALSE") { }
        tTimer = chip("") {
            cfg.timer = TIMERS[(TIMERS.indexOf(cfg.timer) + 1) % TIMERS.size]
            applyLive()
        }
        toolsCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        tFast = chip("", { showFastSheet() }) {
            if (!cam.manualSensor) toast("Fast Moving Objects needs manual exposure on this lens") else setFast(!cfg.fastMovingObjects)
        }
        tFast.text = iconText(R.drawable.ic_fast, "")
        tFast.contentDescription = "Fast moving objects"
        listOf(tLut, tPortrait, t2x, tTorch, tTimer).forEachIndexed { index, item ->
            item.maxLines = 1
            if (item !== tTorch) item.textSize = 11f
            item.setPadding(dp(4), dp(6), dp(4), dp(6))
            val key = listOf("toolLut", "toolPortrait", "tool2x", "toolTorch", "toolTimer")[index]
            drag(key, item, dp(70), WRAP, Gravity.START or Gravity.CENTER_VERTICAL, dp(8), dp(20 + index * 58), 0, 0)
        }
        // MORE / LESS: one pill that opens and closes the whole tool drawer (LUT, portrait, 1.4x, flash, timer, HDR ...)
        toolsOpen = false // always starts closed
        tMore = chip("") { toggleToolsDrawer() }
        tMore.maxLines = 1
        tMore.textSize = 11f
        tMore.setPadding(dp(4), dp(8), dp(4), dp(8))
        updateMoreLabel()
        drag("toolMore", tMore, dp(52), WRAP, Gravity.START or Gravity.CENTER_VERTICAL, dp(8), dp(20), 0, 0)
        // the LUT button is now in both modes; this one (photo only) sits below the timer
        tFast.setPadding(dp(4), dp(6), dp(4), dp(6))
        drag("toolFast", tFast, dp(70), WRAP, Gravity.START or Gravity.CENTER_VERTICAL, dp(82), dp(20 + 0 * 58), 0, 0)
        listOf(tHdr, tPreview).forEachIndexed { index, item ->
            item.maxLines = 1
            item.textSize = 11f
            item.setPadding(dp(4), dp(6), dp(4), dp(6))
            drag(listOf("toolHdr", "toolPreview")[index], item, dp(70), WRAP, Gravity.START or Gravity.CENTER_VERTICAL, dp(82), dp(20 + (index + 1) * 58), 0, 0)
        }

        tRaw.maxLines = 1
        tRaw.textSize = 11f
        tRaw.setPadding(dp(4), dp(6), dp(4), dp(6))
        drag("toolRaw", tRaw, dp(70), WRAP, Gravity.START or Gravity.CENTER_VERTICAL, dp(82), dp(20 + 3 * 58), 0, 0)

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
        lockChip = chip("LOCK") {
            if (!cam.manualFocus) {
                cam.toggleFocusLock()
                refreshUi()
            }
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
        // FOCUS LOCK sits below the focus slider (smaller text so it is never clipped)
        lockChip.textSize = 10f
        lockChip.letterSpacing = 0f
        lockChip.maxLines = 1
        lockChip.setPadding(dp(2), dp(4), dp(2), dp(4))
        drag("focusLock", lockChip, dp(60), dp(40), Gravity.END or Gravity.BOTTOM, 0, 0, dp(8), dp(8))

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
        rAe = readout("AE LOCK") { toast("Use the lock button beside the exposure slider") }
        rWb = readout("WB") { if (WbStore.active(this, cfg.cameraId)) { if (idle()) showCalibration() } else cam.toggleAwbLock() }
        rWb.box.setOnLongClickListener { if (idle()) showCalibration(); true } // quick way to white balance
        exposureControlsChip = chip("•••") { toggleExposureControls() }
        val readRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        listOf(rEv.box, rAe.box).forEach { view -> // the WB box lives on the readout strip
            readBoxes.add(view)
            readRow.addView(view, LinearLayout.LayoutParams(WRAP, WRAP).apply { setMargins(dp(3), 0, dp(3), dp(3)) })
        }
        listOf(rEv.box, rAe.box).forEach { it.visibility = View.GONE }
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
        aeButton = android.widget.ImageView(this).apply {
            setImageResource(R.drawable.ic_lock)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            contentDescription = "Exposure lock"
            setOnClickListener { cam.toggleAeLock() }
        }
        val expStrip = strip(null, expSlider, aeButton) // no EXPOSURE label: the slider gets the room
        // compact: a shorter wheel and a snug lock button, so the panel leaves room for the shutter
        (expSlider.layoutParams as LinearLayout.LayoutParams).width = dp(if (isPortrait()) 150 else 210)
        aeButton.setPadding(dp(4), dp(8), dp(4), dp(8))

        exposureSummary = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = materialSurface((Ui.CARD and 0xE6FFFFFF.toInt()), 18, 0x6638383C)
            setPadding(dp(4), dp(2), dp(4), dp(2))
            listOf(modeToggle(), rIso.box, rShutter.box, rWb.box).forEach { item ->
                addView(item, LinearLayout.LayoutParams(WRAP, WRAP).apply { setMargins(dp(3), dp(2), dp(3), dp(2)) })
            }
        }
        val readouts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(exposureSummary, LinearLayout.LayoutParams(WRAP, WRAP).apply { setMargins(dp(3), 0, dp(3), dp(4)) })
        }
        drag("readouts", readouts, WRAP, WRAP, Gravity.START or Gravity.BOTTOM, dp(76), 0, 0, dp(132))
        drag("zoomPanel", zoomStrip, WRAP, WRAP, Gravity.START or Gravity.BOTTOM, dp(76), 0, 0, dp(78))
        drag("exposurePanel", expStrip, WRAP, WRAP, Gravity.START or Gravity.BOTTOM, dp(76), 0, 0, dp(8))

        rackTargetLabel = TextView(this).apply { text = "DOLLY ZOOM"; gravity = Gravity.CENTER; textSize = 9f; setTextColor(0xFFF3F0E8.toInt()) }
        sharedRackA = chip("A") { setSharedRackMark(true) }
        sharedRackB = chip("B") { setSharedRackMark(false) }
        sharedRackRun = chip("▶") { doZoomPull() }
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
            background = materialSurface((Ui.CARD and 0xE6FFFFFF.toInt()), 12, 0x6638383C); elevation = dp(3).toFloat()
            addView(rackTargetLabel, LinearLayout.LayoutParams(MATCH, dp(22))); addView(rackRow1); addView(rackRow2)
        }
        drag("rackPanel", rackPanel, dp(92), dp(104), Gravity.END or Gravity.BOTTOM, 0, 0, dp(240), dp(8))
        setRackTarget(0) // the on-screen rack is zoom only; it shows when Tools > Dolly zoom box is on

        // ----- record, thumbnail -----
        recBtn = View(this)
        recBtn.setOnClickListener { shutterHaptic(recBtn); toggleRec() }
        // Fast moving objects: shoot the moment the finger lands and keep shooting while it stays down
        recBtn.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    if (burstAllowed()) { v.isPressed = true; startBurst() }
                    burstHeld
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    val was = burstHeld
                    if (was) { v.isPressed = false; stopBurst() }
                    was
                }
                else -> burstHeld
            }
        }
        setRecLook(false)
        drag("rec", recBtn, dp(64), dp(64), Gravity.END or Gravity.BOTTOM, 0, 0, dp(88), dp(16))

        thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(0x99000000.toInt())
                setStroke(dp(2), Ui.TEXT)
            }
            outlineProvider = ViewOutlineProvider.BACKGROUND
            clipToOutline = true
            setOnClickListener { openLast() }
        }
        drag("thumb", thumb, dp(52), dp(52), Gravity.END or Gravity.BOTTOM, 0, 0, dp(166), dp(22))

        modeChip = ModeSwitch(this).apply { setOnClickListener { if (idle()) PreviewGrab.ask(360); glide { switchMode(); if (swap == null) releaseModeSwitch() } } }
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
            background = materialSurface((Ui.CARD and 0xF2FFFFFF.toInt()), 18, 0x6638383C)
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        // mid-screen, over the picture, so it doesn't sit among the top bars
        root.addView(editPanel, lp(WRAP, WRAP, Gravity.CENTER))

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
        if (Build.VERSION.SDK_INT >= 28) window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        PhotoEyeBlur.amount = getSharedPreferences("iris_ui", MODE_PRIVATE).getInt("eye_blur_pct", 100) / 100f
        PhotoEyeBlur.videoEye = getSharedPreferences("iris_ui", MODE_PRIVATE).getBoolean("portrait_video_eye", false)
        PhotoEyeBlur.eyeTransition = getSharedPreferences("iris_ui", MODE_PRIVATE).getInt("eye_transition", 50)
        PhotoEyeBlur.bgTransition = getSharedPreferences("iris_ui", MODE_PRIVATE).getInt("bg_transition", 0)
        setContentView(root)
        Ui.applyPressFx(root)
        root.post { showFirstRunGuidePrompt() }
    }

    /** First launch only: invite the user to read the settings guide (replaces the old layout tip). */
    private fun showFirstRunGuidePrompt() {
        val prefs = getSharedPreferences("onboarding", MODE_PRIVATE)
        if (prefs.getBoolean("guide_prompt_seen", false)) return
        prefs.edit().putBoolean("guide_prompt_seen", true).apply()
        MaterialAlertDialogBuilder(this)
            .setTitle("Read the settings guide")
            .setMessage("Iris Cam has a lot of controls, and the guide explains each one in plain words. You can search it, and it is always available under Settings › Settings guide.")
            .setPositiveButton("Read the guide") { _, _ -> SettingsGuide.show(this) }
            .setNegativeButton("Later", null)
            .show().also { Ui.sheet(it) }
    }

    private fun beginCameraTransition() {
        if (!::transitionCover.isInitialized || swap != null) return // the blurred cover is already up
        ui.removeCallbacks(finishCameraTransition)
        transitionCover.animate().cancel()
        transitionCover.alpha = 1f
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
                setStroke(dp(4), if (saving) Ui.ACCENT else 0xFF424242.toInt())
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
            setColor(Ui.REC)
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
        // the exposure slider has no label, so it is a little longer and both panels end up equally wide
        listOf(zoomSlider to w, expSlider to w).forEach { (sl, width) ->
            val l = sl.layoutParams as? LinearLayout.LayoutParams ?: return@forEach
            if (l.width != width) {
                l.width = width
                sl.layoutParams = l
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
                    o in 150..210 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT // phone held upside down (low angle)
                    o in 60..120 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
                    o in 240..300 -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                    else -> return
                }
                if (cfg.mode == 1) {
                    if (target == photoOri || cam.busy || countdown > 0) return
                    val wasPortrait = isPortrait()
                    photoOri = target
                    requestedOrientation = target
                    if (!wasPortrait && target != ActivityInfo.SCREEN_ORIENTATION_PORTRAIT && target != ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT) {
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
                val nowPortrait = target == ActivityInfo.SCREEN_ORIENTATION_PORTRAIT || target == ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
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

    private var orientationWait: ViewTreeObserver.OnGlobalLayoutListener? = null

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!::cam.isInitialized) return
        orientationWait?.let { root.viewTreeObserver.removeOnGlobalLayoutListener(it) } // only the latest rotation counts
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
        orientationWait = l
        root.viewTreeObserver.addOnGlobalLayoutListener(l)
        root.requestLayout()
    }

    private fun setFrameLp(key: String, w: Int, h: Int, g: Int, l: Int, t: Int, r: Int, b: Int) {
        val f = frames.firstOrNull { it.key == key } ?: return
        f.translationX = 0f
        f.translationY = 0f
        f.layoutParams = lp(w, h, g, l, t, r, b)
    }

    private lateinit var tMore: TextView
    private var toolsOpen = false
    private val drawerHid = HashSet<String>()
    private val ALWAYS_TOOLS = setOf("toolLog", "toolLut", "toolPortrait", "tool2x", "toolTorch", "toolTimer")

    /** Opens / closes the tool drawer: the buttons fade and scale in one after another (and back out), the gear pops. */
    private fun toggleToolsDrawer() {
        val ui = getSharedPreferences("iris_ui", MODE_PRIVATE)
        tMore.animate().cancel()
        tMore.animate().scaleX(0.9f).scaleY(0.9f).setDuration(70).withEndAction {
            tMore.animate().scaleX(1f).scaleY(1f).setDuration(170).setInterpolator(Spring.BOUNCY).start()
        }.start()
        val gear = frames.firstOrNull { it.key == "toolMore" } ?: return
        fun kids() = frames.filter { it.key in toolOrder && it.key != "toolMore" && it.visibility == View.VISIBLE }
        val ease = android.view.animation.DecelerateInterpolator(1.6f)
        if (drawerBusy) return
        drawerBusy = true
        if (toolsOpen) {
            val vis = kids()
            vis.forEachIndexed { i, f ->
                f.animate().x(gear.x).y(gear.y).alpha(0f).scaleX(0.8f).scaleY(0.8f)
                    .setStartDelay((vis.size - 1 - i) * 12L).setDuration(140).setInterpolator(ease).start()
            }
            drawerBg?.animate()?.alpha(0f)?.scaleX(0.3f)?.scaleY(0.15f)?.setStartDelay(60)?.setDuration(200)?.start()
            root.postDelayed({
                vis.forEach { it.alpha = 1f; it.scaleX = 1f; it.scaleY = 1f }
                toolsOpen = false
                drawerBusy = false
                ui.edit().putBoolean("tools_open", false).apply()
                refreshUi()
            }, 200L + vis.size * 18L)
        } else {
            toolsOpen = true
            ui.edit().putBoolean("tools_open", true).apply()
            refreshUi()
            drawerBusy = false
            layoutDrawer()
            drawerBusy = true
            val vis = kids()
            vis.forEachIndexed { i, f ->
                val tx = f.x; val ty = f.y
                f.x = gear.x; f.y = gear.y; f.alpha = 0f; f.scaleX = 0.8f; f.scaleY = 0.8f
                f.animate().x(tx).y(ty).alpha(1f).scaleX(1f).scaleY(1f)
                    .setStartDelay(i * 14L).setDuration(360).setInterpolator(Spring.SMOOTH).start()
            }
            drawerBg?.let {
                it.alpha = 0f; it.scaleX = 0.3f; it.scaleY = 0.15f
                it.animate().alpha(1f).scaleX(1f).scaleY(1f).setStartDelay(0).setDuration(240).setInterpolator(ease).start()
            }
            root.postDelayed({ drawerBusy = false; layoutDrawer() }, 240L + vis.size * 22L)
        }
    }

    private var drawerBg: View? = null
    private var drawerBusy = false

    /** The gear sits in the top-left corner under the menus; its buttons form a fixed grid below it, above all panels. */
    private fun layoutDrawer() {
        if (!::root.isInitialized || root.width <= 0 || drawerBusy) return
        val gear = frames.firstOrNull { it.key == "toolMore" } ?: return
        val kids = toolOrder.drop(1).mapNotNull { k -> frames.firstOrNull { it.key == k && it.visibility == View.VISIBLE } }
        val w = dp(70)
        val h = (kids + gear).maxOf { planSize(it.key)[1] }.coerceAtLeast(dp(36))
        val gap = dp(6)
        val gw = planSize(gear.key)[0].coerceAtLeast(dp(44))
        val others = frames.filter { it !== gear && it.key !in toolOrder && it.key != "toolFast" && it.visibility == View.VISIBLE && it.width > 0 }
        fun free(x: Int, y: Int) = others.none { o ->
            x < o.x + o.width + gap && x + gw > o.x - gap && y < o.y + o.height + gap && y + h > o.y - gap
        }
        var x0 = insL + dp(8)
        var y0 = root.height - insB - h - dp(8)
        val xMax = (root.width * 3 / 4) - gw
        search@ while (y0 > root.height / 3) {
            var x = insL + dp(8)
            while (x <= xMax) {
                if (free(x, y0)) { x0 = x; break@search }
                x += dp(8)
            }
            y0 -= dp(8)
        }
        val top = chromeBottomPx + dp(if (isPortrait()) 54 else 8)
        fun place(f: DragFrame, x: Int, y: Int) {
            f.setPanelSizePercent(50)
            f.translationZ = dp(10).toFloat()
            f.x = x.toFloat(); f.y = y.toFloat()
        }
        // same spot on every lens: taken from the default plan, not from whatever space this lens leaves free
        (defaultPlan ?: computePlan().also { defaultPlan = it })["toolMore"]?.let { x0 = it[0]; y0 = it[1] }
        place(gear, x0, y0)
        frames.firstOrNull { it.key == "toolFast" && it.visibility == View.VISIBLE }?.let { place(it, x0 + gw + gap, y0) }
        val rows = ((y0 - top) / (h + gap)).coerceAtLeast(1)
        val cols = ((kids.size + rows - 1) / rows).coerceAtLeast(1)
        // keep the whole grid on screen when the button sits towards the right
        val gx = kotlin.math.min(x0, root.width - insR - cols * (w + gap) - gap).coerceAtLeast(insL + gap)
        kids.forEachIndexed { i, f -> place(f, gx + (i / rows) * (w + gap), y0 - (i % rows + 1) * (h + gap)) }
        val bg = drawerBg ?: View(this).also {
            it.background = android.graphics.drawable.GradientDrawable().apply { setColor(0xE6121214.toInt()); cornerRadius = dp(22).toFloat() }
            it.isClickable = true // touches between the buttons do not reach the preview
            it.translationZ = dp(9).toFloat()
            root.addView(it, FrameLayout.LayoutParams(0, 0, Gravity.TOP or Gravity.START))
            drawerBg = it
        }
        bg.visibility = if (toolsOpen && kids.isNotEmpty() && gear.visibility == View.VISIBLE) View.VISIBLE else View.GONE
        val bw = cols * (w + gap) + gap
        val bh = (minOf(rows, kids.size) + 1) * (h + gap) + gap
        val lp = bg.layoutParams
        if (lp.width != bw || lp.height != bh) { lp.width = bw; lp.height = bh; bg.layoutParams = lp }
        bg.x = (gx - gap).toFloat(); bg.y = (y0 - minOf(rows, kids.size) * (h + gap) - gap).toFloat()
        bg.pivotX = 0f; bg.pivotY = bh.toFloat()
    }
    /** Something in the drawer is switched on: the closed settings button shows a small amber dot. */
    private fun toolsActive(): Boolean = cfg.filterId > 0 || cfg.logId > 0 || (if (cfg.mode == 0) cfg.portraitVideo else cfg.portraitPhotoModeEnabled)

    private fun updateMoreLabel() {
        if (!::tMore.isInitialized) return
        val sb = android.text.SpannableStringBuilder(iconText(R.drawable.ic_settings, ""))
        if (!toolsOpen && toolsActive()) {
            val at = sb.length
            sb.append(" ●")
            sb.setSpan(android.text.style.ForegroundColorSpan(Ui.ACCENT), at, sb.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(android.text.style.RelativeSizeSpan(0.6f), at, sb.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        tMore.text = sb
        tMore.background = chipBg(toolsOpen)
        tMore.contentDescription = if (toolsOpen) "Close settings tools" else "Open settings tools"
    }
    private val toolOrder = listOf("toolMore", "toolLog", "toolLut", "toolPortrait", "tool2x", "toolTorch", "toolTimer", "toolHdr", "toolPreview", "toolRaw")
    private var chromeBottomPx = 0
    private var statusBlockPx = 0
    private var defaultPlan: Map<String, IntArray>? = null
    private var insL = 0
    private var insT = 0
    private var insR = 0
    private var insB = 0

    /**
     * Anchors every default-positioned control top-left with no margin and its natural size. Where each one actually sits
     * is then worked out from the real screen size, the cutout insets and the measured size of every panel (see
     * [computePlan]), so nothing depends on one phone's resolution or aspect ratio. Panels you moved yourself are kept.
     */
    private fun applyOrientationLayout() {
        val p = isPortrait()
        val tl = Gravity.TOP or Gravity.START
        toolOrder.forEach { setFrameLp(it, dp(70), WRAP, tl, 0, 0, 0, 0) }
        setFrameLp("histogram", dp(72), dp(30), tl, 0, 0, 0, 0)
        setFrameLp("focusSlider", dp(56), dp(300), tl, 0, 0, 0, 0) // real height comes from the plan
        setFrameLp("focusLock", dp(60), dp(40), tl, 0, 0, 0, 0)
        listOf("focusTools", "readouts", "zoomPanel", "exposurePanel", "mode").forEach { setFrameLp(it, WRAP, WRAP, tl, 0, 0, 0, 0) }
        setFrameLp("rackPanel", dp(92), dp(104), tl, 0, 0, 0, 0)
        setFrameLp("rec", dp(64), dp(64), tl, 0, 0, 0, 0)
        setFrameLp("thumb", dp(52), dp(52), tl, 0, 0, 0, 0)

        // The three primary exposure values have fixed, equal widths in both orientations.
        listOf(rIso, rShutter).forEach {
            val params = it.box.layoutParams as? LinearLayout.LayoutParams ?: return@forEach
            params.width = WRAP
            params.height = WRAP
            it.box.minimumWidth = dp(52)
            it.box.layoutParams = params
            it.value.textSize = 12f
            it.value.maxLines = 1
            (it.box.getChildAt(0) as? TextView)?.let { label -> label.maxLines = 1; label.textSize = 8f }
            it.box.setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        (rWb.box.layoutParams as? LinearLayout.LayoutParams)?.let {
            // small AWB lock: wide enough for "AWB" / "LOCK" at these sizes, so nothing is clipped and it never touches its neighbours
            it.width = WRAP; it.height = WRAP
            rWb.box.minimumWidth = dp(46)
            it.setMargins(dp(4), dp(2), dp(3), dp(2))
            rWb.box.layoutParams = it
            rWb.value.textSize = 9.5f; rWb.value.maxLines = 1; rWb.value.setSingleLine(true); rWb.value.ellipsize = null
            rWb.value.includeFontPadding = false
            (rWb.box.getChildAt(0) as? TextView)?.let { l ->
                l.maxLines = 1; l.setSingleLine(true); l.ellipsize = null; l.textSize = 8f; l.text = "AWB"; l.includeFontPadding = false
            }
            rWb.box.setMinimumHeight(dp(40))
            rWb.box.setPadding(dp(2), dp(3), dp(2), dp(3))
        }
        readBoxes.forEach {
            val params = it.layoutParams as LinearLayout.LayoutParams
            params.width = dp(if (p) 58 else 80)
            it.layoutParams = params
        }
        listOf(rEv, rAe).forEach {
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
        (timecode.layoutParams as LinearLayout.LayoutParams).width = dp(if (p) 84 else 112)
        (meter.layoutParams as LinearLayout.LayoutParams).width = dp(if (p) 36 else 70)

        // The menus start below the camera cut-out / notch (portrait) and clear of it on the sides (landscape).
        val rootW = if (root.width > 0) root.width else resources.displayMetrics.widthPixels
        val topParams = topBar.layoutParams as FrameLayout.LayoutParams
        topParams.topMargin = if (p) insT + dp(8) else 0
        topBar.layoutParams = topParams
        topBar.setPadding(dp(12) + insL, dp(6), dp(12) + insR, dp(10))
        topRow2.setPadding(dp(8) + insL, 0, dp(8) + insR, 0)
        topBar.measure(View.MeasureSpec.makeMeasureSpec(rootW, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        val barH = topBar.measuredHeight
        val secondRowParams = topRow2.layoutParams as FrameLayout.LayoutParams
        secondRowParams.topMargin = topParams.topMargin + barH
        topRow2.layoutParams = secondRowParams
        var chrome = topParams.topMargin + barH
        if (p) {
            topRow2.measure(View.MeasureSpec.makeMeasureSpec(rootW, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            chrome += topRow2.measuredHeight
        }
        chromeBottomPx = chrome
        val strip = if (p) dp(46) else 0
        statusBlockPx = chrome + strip + dp(4) + dp(66) // three short status lines sit here, 22 dp apart

        // status lines under the menus (warnings, lock text, smart-ISO note, false-colour legend)
        (warn.layoutParams as FrameLayout.LayoutParams).apply { topMargin = chrome + strip + dp(4); leftMargin = dp(14) + insL }
        setFrameLp("smartIsoWarning", WRAP, WRAP, Gravity.TOP or Gravity.START, dp(14) + insL, chrome + strip + dp(26), 0, 0)
        (lockText.layoutParams as FrameLayout.LayoutParams).apply { topMargin = chrome + strip + dp(48) }
        (falseLegend.layoutParams as FrameLayout.LayoutParams).topMargin = chrome + dp(4)
        warn.requestLayout()
        lockText.requestLayout()
        falseLegend.requestLayout()
        timecode.requestLayout()
        meter.requestLayout()
        defaultPlan = null
    }

    /** Size in pixels that a default-positioned panel will occupy (its natural size times its default scale). */
    private fun planSize(key: String): IntArray {
        val f = frames.firstOrNull { it.key == key } ?: return intArrayOf(0, 0)
        if (f.visibility != View.VISIBLE || root.width <= 0) return intArrayOf(0, 0)
        val lpf = f.layoutParams
        f.measure(
            if (lpf.width > 0) View.MeasureSpec.makeMeasureSpec(lpf.width, View.MeasureSpec.EXACTLY) else View.MeasureSpec.makeMeasureSpec(root.width, View.MeasureSpec.AT_MOST),
            if (lpf.height > 0) View.MeasureSpec.makeMeasureSpec(lpf.height, View.MeasureSpec.EXACTLY) else View.MeasureSpec.makeMeasureSpec(root.height, View.MeasureSpec.AT_MOST)
        )
        val sc = 1f
        return intArrayOf((f.measuredWidth * sc).roundToInt(), (f.measuredHeight * sc).roundToInt())
    }

    /**
     * Default layout for this screen: key -> [left, top, width, height] in pixels. Built from the safe area, the measured
     * size of each panel and a collision check, so panels stack and never overlap on any screen shape or size.
     */
    private fun computePlan(): Map<String, IntArray> {
        val out = HashMap<String, IntArray>()
        val W = root.width
        val H = root.height
        if (W <= 0 || H <= 0) return out
        val p = isPortrait()
        val g = dp(8)
        val left = insL + dp(8)
        val right = insR + dp(8)
        val topLimit = insT
        val bottomEdge = H - insB - dp(if (p) 16 else 10)
        val placed = ArrayList<IntArray>()

        fun put(key: String, wantL: Int, wantTop: Int, up: Boolean): IntArray? {
            val sz = planSize(key)
            val w = sz[0]
            val h = sz[1]
            if (w <= 0 || h <= 0) return null
            fun hits(l: Int, t: Int) = placed.firstOrNull { l < it[2] + g && l + w > it[0] - g && t < it[3] + g && t + h > it[1] - g }
            val minT = topLimit
            val maxT = maxOf(topLimit, H - insB - h)
            val maxL = maxOf(left, W - right - w)
            var l = wantL.coerceIn(left, maxL)
            var bestL = l
            var bestT = wantTop.coerceIn(minT, maxT)
            var found = false
            // try the wanted column first; when the column is full, move one panel width to the right and try again
            var shift = 0
            while (!found && l <= maxL && shift++ < 12) {
                var t = wantTop
                var n = 0
                while (n++ < 60) {
                    val hit = hits(l, t.coerceIn(minT, maxT)) ?: break
                    t = if (up) hit[1] - g - h else hit[3] + g
                    if (t < minT || t > maxT) break
                }
                val tc = t.coerceIn(minT, maxT)
                if (t in minT..maxT && hits(l, tc) == null) { bestL = l; bestT = tc; found = true } else l += w + g
            }
            if (!found) { // nothing free: keep the closest position (the overlap safety pass will sort it out)
                bestL = wantL.coerceIn(left, maxL)
                bestT = wantTop.coerceIn(minT, maxT)
            }
            placed.add(intArrayOf(bestL, bestT, bestL + w, bestT + h))
            val r = intArrayOf(bestL, bestT, w, h)
            out[key] = r
            return r
        }
        fun topOf(k: String, d: Int) = out[k]?.get(1) ?: d
        fun botOf(k: String, d: Int) = out[k]?.let { it[1] + it[3] } ?: d
        fun leftOf(k: String, d: Int) = out[k]?.get(0) ?: d
        fun rightOf(k: String, d: Int) = out[k]?.let { it[0] + it[2] } ?: d

        val sliderW = dp(56)
        val gearTop = (if (p) statusBlockPx else chromeBottomPx) + g

        if (p) {
            val th = planSize("thumb")
            put("thumb", W - right - th[0] - dp(12), bottomEdge - th[1], true)
            put("zoomPanel", left, bottomEdge - planSize("zoomPanel")[1], true)
            val laneBottom = topOf("zoomPanel", bottomEdge) - g
            put("exposurePanel", left, laneBottom - planSize("exposurePanel")[1], true)
            // gear above the exposure wheel, the same on every lens
            put("toolMore", left, topOf("exposurePanel", laneBottom) - g - planSize("toolMore")[1], true)
            val rc = planSize("rec")
            put("rec", (W * 0.655f - rc[0] / 2f).roundToInt(), laneBottom - rc[1], true)
            val md = planSize("mode")
            put("mode", W - right - md[0] - dp(6), laneBottom - md[1], true)
            val lane1Top = minOf(topOf("exposurePanel", laneBottom), topOf("rec", laneBottom), topOf("mode", laneBottom))
            // LOCK sits directly under the focus slider; its place is reserved first
            val fl = planSize("focusLock")
            val lockW = if (fl[0] > 0) fl[0] else dp(60)
            val lockH = if (fl[1] > 0) fl[1] else dp(40)
            val lockL = minOf(W - right - sliderW / 2 - lockW / 2, W - right - lockW)
            val lockT = lane1Top - g - lockH
            out["focusLock"] = intArrayOf(lockL, lockT, lockW, lockH)
            placed.add(intArrayOf(lockL, lockT, lockL + lockW, lockT + lockH))
            val rk = planSize("rackPanel")
            put("rackPanel", W - right - sliderW - g - rk[0], lane1Top - g - rk[1], true)

            put("readouts", left, chromeBottomPx + dp(4), false)
            val ft = planSize("focusTools")
            val ro = planSize("readouts")
            val clash = left + ro[0] + g > W - right - ft[0]
            put("focusTools", W - right - ft[0], if (clash) botOf("readouts", chromeBottomPx) + g else chromeBottomPx + g, false)
            val sTop = botOf("focusTools", chromeBottomPx) + g
            // CPU / GPU / RAM / TEMP: the free strip beside the gear and Fast button, left of the focus LOCK
            run {
                val lm = planSize("loadMeter")
                if (lm[0] > 0) {
                    val gearRow = out["toolMore"]
                    val x = (gearRow?.let { it[0] + it[2] } ?: left) + g + (if (frames.any { it.key == "toolFast" && it.visibility == View.VISIBLE }) planSize("toolFast")[0] + g else 0)
                    val room = (out["focusLock"]?.get(0) ?: (W - right)) - g - x
                    val fit = (room / lm[0].toFloat()).coerceIn(0.6f, 1f)
                    val w = (lm[0] * fit).roundToInt()
                    val h = (lm[1] * fit).roundToInt()
                    if (gearRow != null && room >= (lm[0] * 0.6f)) out["loadMeter"] = intArrayOf(x, gearRow[1] + (gearRow[3] - h) / 2, w, h)
                    else out["loadMeter"] = intArrayOf(left, botOf("readouts", chromeBottomPx) + g, lm[0], lm[1])
                }
            }
            val hs = planSize("histogram")
            put("histogram", W - right - hs[0] - dp(8), insT + dp(11), false)
            frames.firstOrNull { it.key == "histogram" }?.translationZ = dp(8).toFloat()
            // the slider fills all the height between the AF button and LOCK, whatever the screen size
            val sHeight = (lockT - g - sTop).coerceAtLeast(dp(120))
            out["focusSlider"] = intArrayOf(W - right - sliderW, lockT - g - sHeight, sliderW, sHeight)
        } else {
            val top = chromeBottomPx + g
            // bottom row first, so nothing can push the photo / video switch out of its corner
            val md = planSize("mode")
            put("mode", W - right - md[0], (H * 0.952f).roundToInt() - md[1], true)
            val rc = planSize("rec")
            put("rec", leftOf("mode", W - right) - dp(14) - rc[0], (H * 0.966f).roundToInt() - rc[1], true)
            val sliderBottom = minOf((H * 0.838f).roundToInt(), topOf("mode", bottomEdge) - g)
            // the slider takes the free height and LOCK sits directly under it
            val fl = planSize("focusLock")
            val lockW = if (fl[0] > 0) fl[0] else dp(60)
            val lockH = if (fl[1] > 0) fl[1] else dp(40)
            val lockT = sliderBottom - lockH
            val slider = intArrayOf(W - right - sliderW, top, sliderW, (lockT - g - top).coerceAtLeast(dp(120)))
            out["focusSlider"] = slider
            val lockL = minOf(W - right - sliderW / 2 - lockW / 2, W - right - lockW)
            out["focusLock"] = intArrayOf(lockL, lockT, lockW, lockH)
            placed.add(intArrayOf(lockL, lockT, lockL + lockW, lockT + lockH))
            placed.add(intArrayOf(slider[0], slider[1], slider[0] + slider[2], slider[1] + slider[3]))
            val colRight = slider[0] - g // right edge of the AF / LOCK / gallery column

            put("histogram", left, top, false)
            put("focusTools", colRight - planSize("focusTools")[0], top, false)
            // the load readout has its own corner at the top right, well away from the histogram
            put("loadMeter", colRight - planSize("focusTools")[0] - g - planSize("loadMeter")[0], top, false)

            val th = planSize("thumb")
            put("thumb", colRight - th[0], topOf("mode", bottomEdge) - dp(12) - th[1], true)
            val rk = planSize("rackPanel")
            put("rackPanel", leftOf("thumb", colRight) - g - rk[0], topOf("rec", bottomEdge) - g - rk[1], true)

            put("zoomPanel", left, (H * 0.977f).roundToInt() - planSize("zoomPanel")[1], true)
            put("exposurePanel", left, topOf("zoomPanel", bottomEdge) - g - planSize("exposurePanel")[1], true)
            // gear above the exposure wheel (LOG is inside it)
            val gr = planSize("toolMore")
            val rowBottom = topOf("exposurePanel", bottomEdge) - g - dp(2)
            put("toolMore", left, rowBottom - gr[1], true)

            // readouts sit beside the zoom bar, shrunk if needed to fit before the record button
            val rd = planSize("readouts")
            if (rd[0] > 0) {
                val x = rightOf("zoomPanel", left) + g
                val room = leftOf("rec", W - right) - g - x
                val scale = (room / rd[0].toFloat()).coerceIn(0.6f, 1f)
                val zoomMid = (topOf("zoomPanel", bottomEdge) + botOf("zoomPanel", bottomEdge)) / 2
                out["readouts"] = intArrayOf(x, zoomMid - (rd[1] * scale / 2).roundToInt(), (rd[0] * scale).roundToInt(), (rd[1] * scale).roundToInt())
            }
        }
        return out
    }

    private val defaultsRelayout = Runnable { defaultPlan = null; reapplyUnsavedDefaults() }

    /** A panel changed size (a mode switch, an opened control): put the panels you have not moved back in order. */
    private fun scheduleDefaultsRelayout() {
        if (!::root.isInitialized || frames.any { it.editing }) return
        root.removeCallbacks(defaultsRelayout)
        root.postDelayed(defaultsRelayout, 120L)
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
        editPanel.animate().cancel()
        if (on) {
            editPanel.visibility = View.VISIBLE
            editPanel.translationZ = dp(32).toFloat(); editPanel.bringToFront()
            editPanel.alpha = 0f; editPanel.scaleX = 0.92f; editPanel.scaleY = 0.92f
            editPanel.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(220).withEndAction(null).start()
        } else editPanel.animate().alpha(0f).scaleX(0.92f).scaleY(0.92f).setDuration(160).withEndAction { editPanel.visibility = View.GONE }.start()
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
        // reference portrait screenshot (1158 x 2576)
        "toolLut" to intArrayOf(40, 1566, 226, 1660),
        "toolPortrait" to intArrayOf(38, 1675, 226, 1769),
        "tool2x" to intArrayOf(37, 1783, 225, 1878),
        "toolTorch" to intArrayOf(37, 1891, 225, 1986),
        "toolTimer" to intArrayOf(36, 2002, 224, 2097),
        "toolFast" to intArrayOf(250, 2006, 437, 2100),
        "toolHdr" to intArrayOf(462, 2004, 650, 2099),
        "toolPreview" to intArrayOf(671, 1997, 858, 2092),
        "histogram" to intArrayOf(33, 571, 314, 700),
        "focusSlider" to intArrayOf(997, 613, 1147, 1995),
        "focusLock" to intArrayOf(992, 2002, 1152, 2108),
        "focusTools" to intArrayOf(938, 463, 1149, 560),
        "readouts" to intArrayOf(42, 441, 616, 541),
        "zoomPanel" to intArrayOf(36, 2310, 713, 2462),
        "exposurePanel" to intArrayOf(41, 2130, 620, 2279),
        "rackPanel" to intArrayOf(760, 1750, 960, 1940),
        "rec" to intArrayOf(658, 2103, 852, 2297),
        "thumb" to intArrayOf(875, 2298, 1015, 2440),
        "mode" to intArrayOf(875, 2130, 1123, 2248)
    ) else mapOf(
        // reference landscape screenshot (2576 x 1158)
        "toolFast" to intArrayOf(160, 257, 347, 352),
        "toolPortrait" to intArrayOf(157, 369, 345, 465),
        "tool2x" to intArrayOf(152, 481, 340, 577),
        "toolTorch" to intArrayOf(150, 590, 338, 686),
        "toolTimer" to intArrayOf(145, 702, 333, 798),
        "toolPreview" to intArrayOf(352, 472, 540, 568),
        "toolHdr" to intArrayOf(354, 586, 542, 682),
        "toolLut" to intArrayOf(353, 698, 541, 794),
        "histogram" to intArrayOf(2143, 424, 2391, 538),
        "focusSlider" to intArrayOf(2398, 115, 2548, 1055),
        "focusLock" to intArrayOf(2193, 288, 2353, 395),
        "focusTools" to intArrayOf(2159, 165, 2370, 262),
        "readouts" to intArrayOf(884, 1007, 1448, 1108),
        "zoomPanel" to intArrayOf(141, 965, 838, 1110),
        "exposurePanel" to intArrayOf(141, 810, 726, 950),
        "rackPanel" to intArrayOf(2128, 868, 2375, 1148),
        "rec" to intArrayOf(1715, 935, 1919, 1139),
        "thumb" to intArrayOf(1962, 955, 2102, 1095),
        "mode" to intArrayOf(1960, 800, 2208, 918)
    )

    private fun applyDefaultTarget(f: DragFrame) {
        if (f.width <= 0 || f.height <= 0 || root.width <= 0 || root.height <= 0) return
        if (f.key in toolOrder) { layoutDrawer(); return }
        val plan = defaultPlan ?: computePlan().also { defaultPlan = it }
        val t = plan[f.key] ?: return
        f.setPanelSizePercent(50)
        if (f.key == "focusSlider") { // its height follows the free space between the top and bottom controls
            val lpp = f.layoutParams
            if (lpp.height != t[3] || lpp.width != t[2]) { lpp.width = t[2]; lpp.height = t[3]; f.layoutParams = lpp }
        }
        if (f.key == "loadMeter" && f.width > 0) {
            val fit = (t[2] / f.width.toFloat()).coerceIn(0.6f, 1f)
            f.scaleX = fit
            f.scaleY = fit
        }
        if (f.key == "readouts" && !isPortrait() && f.width > 0) {
            val fit = (t[2] / f.width.toFloat()).coerceIn(0.6f, 1f)
            f.scaleX = fit
            f.scaleY = fit
        }
        val sc = f.scaleX // the panel scales around its centre: compensate so its visible top-left lands on the target
        f.x = t[0] - f.width * (1f - sc) / 2f
        f.y = t[1] - f.height * (1f - sc) / 2f
        f.post { f.clampIntoParent() }
    }

    private var lastLayoutMode = -1

    /** The slider's height depends on this screen, not on whether you moved it, so it is set every time. */
    private fun sizeFocusSlider() {
        val f = frames.firstOrNull { it.key == "focusSlider" } ?: return
        if (root.width <= 0) return
        val t = (defaultPlan ?: computePlan().also { defaultPlan = it })["focusSlider"] ?: return
        val lpp = f.layoutParams
        if (lpp.height != t[3] || lpp.width != t[2]) { lpp.width = t[2]; lpp.height = t[3]; f.layoutParams = lpp }
    }

    /** Panels you have not moved yourself follow the reference layout for the current mode. */
    private fun reapplyUnsavedDefaults() {
        defaultPlan = null
        val prefs = layoutPrefs()
        sizeFocusSlider()
        frames.forEach { if (it.key in toolOrder || prefs.getString(it.key, null) == null) applyDefaultTarget(it) }
    }


    // ---------- standby cut-outs (photo portrait speed-up) ----------

    /** Every 15th preview frame in photo mode with Portrait on: cut out the person in the live preview, but only while a face is found. */
    private fun sampleCutout() {
        if (!::cam.isInitialized || !::tv.isInitialized) return
        val want = cfg.mode == 1 && hasWindowFocus() && !cam.busy && !cam.processing && !cam.pointingVertical && tv.isAvailable && tv.width > 0 &&
            cfg.portraitPhotoModeEnabled
        val now = SystemClock.elapsedRealtime()
        val noScan = !cam.faceAfGateOpen()
        val face = !noScan && (cam.liveFaceCount > 0 || (now - cam.mlFaceCountAtMs < 1500L && cam.mlFaceCount > 0))
        if (face) cutoutFaceMs = now
        if (!want || now - cutoutFaceMs > 400L) {
            CutoutCache.standby = null // no face: no cut-out
            return
        }
        if (cutoutSeg.isBusy) return
        val w = 256
        val h = (w.toFloat() * tv.height / tv.width).toInt().coerceIn(64, 512)
        val bmp = try {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { PreviewGrab.fill(tv, it) }
        } catch (_: Throwable) {
            return
        }
        cutoutSeg.submit(bmp)
    }

    // ---------- super steady ----------

    /**
     * Super steady. Subtle: 1440p from the camera's own EIS + OIS, cropped in to 1080p. Heavy: 3K, stabilized with the
     * gyro including rolling shutter correction (camera EIS / OIS off), cropped in to 1080p. Portrait video, looks / LUT
     * and eye tracking are off meanwhile.
     */
    private fun pickSuperSteady() {
        if (!idle()) return
        choose("Super steady", listOf("Off", "Subtle · 1440p crop, camera EIS + OIS", "Heavy · 3K crop, gyro + rolling shutter")) { i ->
            when (i) {
                0 -> superSteadyOff()
                1 -> superSteadyOn(false)
                else -> superSteadyOn(true)
            }
        }
    }

    private fun superSteadyOff() {
        val ui = getSharedPreferences("iris_ui", MODE_PRIVATE)
        if (!cfg.superSteady) return
        cfg.superSteady = false
        cfg.width = ui.getInt("ss_w", cfg.width)
        cfg.height = ui.getInt("ss_h", cfg.height)
        cfg.outH = ui.getInt("ss_outH", 0)
        cfg.fps = ui.getInt("ss_fps", cfg.fps)
        cfg.stab = ui.getInt("ss_stab", cfg.stab)
        cfg.portraitVideo = ui.getBoolean("ss_pv", false)
        cfgDirty = true
        store.save("last", cfg)
        if (cfg.mode == 0) streamChanged() else applyLive()
        refreshUi()
        toast("Super steady off")
    }

    private fun superSteadyOn(heavy: Boolean) {
        if (cfg.mode != 0) {
            toast("Super steady is for video. Switch to video first")
            return
        }
        val ui = getSharedPreferences("iris_ui", MODE_PRIVATE)
        // source size: Subtle = 1440p, Heavy = 3K (1620-1800 high, else 4K)
        val src = if (heavy) cam.sizes.filter { it.height in 1600..1800 && it.width * 9 == it.height * 16 }.maxByOrNull { it.height }
            ?: cam.sizes.firstOrNull { it.height == 2160 && it.width * 9 == it.height * 16 }
        else cam.sizes.firstOrNull { it.height == 1440 && it.width * 9 == it.height * 16 }
        if (src == null) {
            toast(if (heavy) "This camera has no 3K or 4K video size" else "This camera has no 1440p video size")
            return
        }
        if (!cfg.superSteady) {
            ui.edit().putInt("ss_w", cfg.width).putInt("ss_h", cfg.height).putInt("ss_outH", cfg.outH)
                .putInt("ss_fps", cfg.fps).putInt("ss_stab", cfg.stab).putBoolean("ss_pv", cfg.portraitVideo).apply()
        }
        cfg.width = src.width
        cfg.height = src.height
        cfg.outH = 1080
        if (cfg.fps > 30) cfg.fps = 30
        cfg.portraitVideo = false
        if (!heavy) cfg.stab = 2 // the camera's EIS + OIS output is what gets cropped
        cfg.superSteady = true
        cfg.superSteadyHeavy = heavy
        cfgDirty = true
        store.save("last", cfg)
        streamChanged()
        refreshUi()
        val problem = cam.superSteadyProblem()
        toast(if (problem == null) "Super steady ${if (heavy) "Heavy" else "Subtle"} on" else "Super steady can't run: $problem")
    }

    // ---------- live stats, performance ----------

    private fun statsOn(): Boolean = getSharedPreferences("iris_ui", MODE_PRIVATE).getBoolean("stats_on", true) // load readout: on unless switched off in TOOLS
    private fun locationOn(): Boolean = getSharedPreferences("iris_ui", MODE_PRIVATE).getBoolean("location_on", false)

    private fun loadColor(pct: Int): Int = when {
        pct < 60 -> 0xFF4CD964.toInt()
        pct < 85 -> 0xFFFFD60A.toInt()
        else -> 0xFFFF453A.toInt()
    }

    private fun updateStats() {
        if (!::statsView.isInitialized) return
        if (::slider.isInitialized && ::cam.isInitialized) slider.nearDiopters = cam.minFocusDiopters
        if (!statsOn()) {
            statsView.visibility = View.GONE
            return
        }
        if (statsView.visibility != View.VISIBLE) {
            statsView.visibility = View.VISIBLE
            statsView.alpha = 0f
            statsView.animate().alpha(1f).setDuration(220).start()
            scheduleDefaultsRelayout() // the panel takes its place in the layout now that it has a size
        }
        SysStats.update(this)
        val hot = SysStats.temp >= 43f || thermal >= 3
        val warm = SysStats.temp >= 39f || thermal >= 2
        val total = android.app.ActivityManager.MemoryInfo().also {
            getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(it) }.totalMem / 1048576f
        statsView.set(listOf(
            LoadMeter.Item("CPU", "${SysStats.cpu}", "%", SysStats.cpu / 100f, loadColor(SysStats.cpu)),
            LoadMeter.Item("GPU", "${if (SysStats.gpuEstimated) "~" else ""}${SysStats.gpu}", "%", SysStats.gpu / 100f, loadColor(SysStats.gpu)),
            LoadMeter.Item("RAM", "${SysStats.ram}", "MB", if (total > 0f) SysStats.ram / total else 0f, Ui.ACCENT),
            LoadMeter.Item("TEMP", "${SysStats.temp.toInt()}", "°C", (SysStats.temp - 20f) / 30f,
                if (hot) 0xFFFF453A.toInt() else if (warm) 0xFFFFD60A.toInt() else 0xFF4CD964.toInt())))
    }

    private fun applyReadoutLook() {
        val p = getSharedPreferences("iris_ui", MODE_PRIVATE)
        statsView.show(p.getInt("stats_tiles", 15), p.getBoolean("stats_graphs", true))
    }

    /** Load readout menu: live details, and what the on-screen panel shows. Opened by tapping the panel or from Settings. */
    private fun showLoadReadout() {
        val p = getSharedPreferences("iris_ui", MODE_PRIVATE)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(4), dp(20), dp(16)) }
        fun card(title: String): LinearLayout {
            box.addView(Ui.sectionLabel(this, title))
            return LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = Ui.rounded(this@MainActivity, Ui.CARD, 18f)
                box.addView(this, LinearLayout.LayoutParams(MATCH, WRAP))
            }
        }
        fun row(into: LinearLayout, name: String, tap: (() -> Unit)? = null): TextView {
            val line = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(48)
                setPadding(dp(16), dp(8), dp(16), dp(8))
                if (tap != null) { setOnClickListener { tap() }; Ui.pressFx(this) }
            }
            line.addView(Ui.text(this, name, 15f, Ui.TEXT), LinearLayout.LayoutParams(0, WRAP, 1f))
            val value = Ui.text(this, "", 14f, Ui.ACCENT, bold = true).apply { gravity = Gravity.END }
            line.addView(value)
            into.addView(line)
            return value
        }

        val live = card("NOW")
        val cpu = row(live, "Processor (CPU)")
        val gpu = row(live, "Graphics (GPU)")
        val ram = row(live, "Memory used by Iris Cam")
        val temp = row(live, "Battery temperature")
        val switched = row(live, "Last camera switch")
        fun fill() {
            cpu.text = "${SysStats.cpu}%"
            gpu.text = "${SysStats.gpu}%" + if (SysStats.gpuEstimated) " (estimate)" else ""
            ram.text = "${SysStats.ram} MB"
            val state = if (SysStats.temp >= 43f || thermal >= 3) "Hot" else if (SysStats.temp >= 39f || thermal >= 2) "Warm" else "Normal"
            temp.text = "${SysStats.temp.toInt()}°C · $state"
            switched.text = if (lastSwitchMs > 0L) "$lastSwitchMs ms" else "None yet"
        }

        val options = card("ON THE CAMERA SCREEN")
        val renders = ArrayList<() -> Unit>()
        fun toggle(name: String, on: () -> Boolean, flip: () -> Unit) {
            var value: TextView? = null
            fun render() {
                value?.text = if (on()) "On" else "Off"
                value?.setTextColor(if (on()) Ui.ACCENT else Ui.MUTED)
            }
            value = row(options, name) { flip(); applyReadoutLook(); updateStats(); renders.forEach { it() } }
            renders.add { render() }
            render()
        }
        toggle("Show readout", { statsOn() }) { p.edit().putBoolean("stats_on", !statsOn()).apply() }
        toggle("History graphs", { p.getBoolean("stats_graphs", true) }) {
            p.edit().putBoolean("stats_graphs", !p.getBoolean("stats_graphs", true)).apply()
        }
        listOf("CPU", "GPU", "RAM", "Temperature").forEachIndexed { i, name ->
            toggle(name, { p.getInt("stats_tiles", 15) and (1 shl i) != 0 }) {
                val next = p.getInt("stats_tiles", 15) xor (1 shl i)
                if (next != 0) p.edit().putInt("stats_tiles", next).apply() // one tile always stays
            }
        }

        val tick = object : Runnable {
            override fun run() {
                if (!statsOn()) SysStats.update(this@MainActivity) // the panel's own timer does this when it is on
                fill()
                ui.postDelayed(this, 1000L)
            }
        }
        Ui.stagger(box)
        val dialog = MaterialAlertDialogBuilder(this).setTitle("Load readout")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Done", null).create()
        dialog.setOnDismissListener { ui.removeCallbacks(tick); refreshUi() }
        dialog.show()
        Ui.sheet(dialog)
        ui.post(tick)
    }

    private fun setFast(on: Boolean) {
        cfg.fastMovingObjects = on
        if (on) cfg.scene = 0 // a scene mode would silently stop the pre-capture
        cfgDirty = true
        dropHdrForFast()
        applyLive()
        refreshUi()
        toast(if (on) "Fast Moving Objects on · ${cam.preMs() / 1000f} s look-back" else "Fast Moving Objects off")
    }

    /** Asks how many photos a press should save and how far back they may come from. */
    private fun showFastSheet() {
        if (!cam.manualSensor) { toast("Fast Moving Objects needs manual exposure on this lens"); return }
        val p = getSharedPreferences("iris_ui", MODE_PRIVATE)
        var ms = cam.preMs()
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(4), dp(20), dp(12)) }
        fun full() = LinearLayout.LayoutParams(MATCH, WRAP)
        val timeTitle = Ui.sectionLabel(this, "Look back")
        box.addView(timeTitle, full())
        val bar = SeekBar(this).apply { max = 5; progress = ms / 100 - 1; Fx.tint(this); contentDescription = "Look back time" }
        box.addView(bar, full())
        // a picture of the choice: one dot per photo on the time line that ends at the press
        val line = object : View(this) {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(c: android.graphics.Canvas) {
                val pad = dp(10).toFloat()
                val y = height / 2f
                val span = width - 2 * pad
                paint.color = Ui.STROKE
                c.drawRect(pad, y - dp(1), pad + span, y + dp(1), paint)
                paint.color = Ui.ACCENT
                val shots = ms / 100
                for (i in 1..shots) {
                    val at = if (shots == 1) 1f else (600 - ms + ms * (i - 0.5f) / shots) / 600f
                    c.drawCircle(pad + span * at, y, dp(6).toFloat(), paint)
                }
            }
        }
        box.addView(line, LinearLayout.LayoutParams(MATCH, dp(32)))
        val summary = Ui.text(this, "", 13f, Ui.TEXT)
        box.addView(summary, full())
        val warning = Ui.text(this, "", 13f, 0xFFFFD60A.toInt(), bold = true).apply { setPadding(0, dp(8), 0, 0) }
        box.addView(warning, full())
        // exposure choices: a row of buttons each, kept only if Save is pressed
        fun pickRow(title: String, key: String, def: Int, options: List<Pair<String, Int>>, hint: String): () -> Int {
            var chosen = p.getInt(key, def)
            box.addView(Ui.sectionLabel(this, title), full())
            val row = LinearLayout(this)
            val views = ArrayList<TextView>()
            fun paint() = views.forEachIndexed { i, v ->
                val on = options[i].second == chosen
                v.background = Ui.surface(this, if (on) Ui.ACCENT else Ui.TILE, 18f)
                v.setTextColor(if (on) Ui.ON_ACCENT else Ui.TEXT)
            }
            options.forEach { (name, value) ->
                val v = Ui.text(this, name, 14f, Ui.TEXT, bold = true).apply {
                    gravity = Gravity.CENTER
                    minimumHeight = dp(44)
                    setOnClickListener { chosen = value; paint() }
                    Ui.pressFx(this)
                }
                views.add(v)
                row.addView(v, LinearLayout.LayoutParams(0, WRAP, 1f).apply { setMargins(dp(3), 0, dp(3), 0) })
            }
            paint()
            box.addView(row, full())
            box.addView(Ui.text(this, hint, 12f, Ui.MUTED), full())
            return { chosen }
        }
        val maxIso = pickRow("Highest ISO", "fast_max_iso", 3200,
            listOf("1600" to 1600, "3200" to 3200),
            "1600 has less noise, but photos can be darker in low light.")
        fun render() {
            val shots = ms / 100
            timeTitle.text = "LOOK BACK · ${ms / 1000f} s"
            summary.text = if (shots == 1) "One photo: the sharpest frame from the moment you press."
                else "$shots photos spread over the ${ms / 1000f} s before your press."
            warning.visibility = if (ms > 300) View.VISIBLE else View.GONE
            warning.text = "High memory use: up to about ${minOf(360, (ms / 33 + 2) * 18)} MB. Other apps may close, and a phone low on memory keeps fewer frames."
            line.invalidate()
        }
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(b: SeekBar?, v: Int, fromUser: Boolean) { ms = (v + 1) * 100; render() }
            override fun onStartTrackingTouch(b: SeekBar?) {}
            override fun onStopTrackingTouch(b: SeekBar?) {}
        })
        render()
        Ui.stagger(box)
        MaterialAlertDialogBuilder(this).setTitle("Fast moving objects")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Save") { _, _ ->
                p.edit().putInt("pre_ms", ms).putInt("fast_max_iso", maxIso()).apply()
                refreshUi()
                if (cfg.fastMovingObjects) cam.reconfigure()
            }
            .setNegativeButton("Cancel", null)
            .show().also { Ui.sheet(it) }
    }

    override fun onRestart() { // coming back to the app counts as opening it
        super.onRestart()
        if (fastAlways() && cfg.mode == 1 && !cfg.fastMovingObjects) {
            prepareFast()
            cfgDirty = true
            refreshUi() // light the Fast button to match
        }
    }

    private fun showFocusPullSheet() {
        val p = getSharedPreferences("iris_ui", MODE_PRIVATE)
        var mode = cfg.smartFocus.coerceIn(0, 3)
        var time = cfg.smartFocusSec
        var curve = p.getInt("pull_curve", 0)
        var auto = if (p.getBoolean("pull_auto", true)) 1 else 0
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(4), dp(20), dp(16)) }
        fun group(title: String, across: Boolean, options: List<Pair<String, Int>>, get: () -> Int, set: (Int) -> Unit) {
            box.addView(Ui.sectionLabel(this, title), LinearLayout.LayoutParams(MATCH, WRAP))
            val holder = LinearLayout(this).apply { orientation = if (across) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL }
            val views = ArrayList<TextView>()
            fun paint() = views.forEachIndexed { i, v ->
                val on = options[i].second == get()
                v.background = Ui.surface(this, if (on) Ui.ACCENT else Ui.TILE, 18f, if (on) Ui.ACCENT else Ui.STROKE)
                v.setTextColor(if (on) Ui.ON_ACCENT else Ui.TEXT)
            }
            options.forEach { (name, value) ->
                val v = Ui.text(this, name, 14f, Ui.TEXT, bold = true).apply {
                    gravity = Gravity.CENTER
                    minimumHeight = dp(48)
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    setOnClickListener { set(value); paint() }
                    Ui.pressFx(this)
                }
                views.add(v)
                val lp = if (across) LinearLayout.LayoutParams(0, WRAP, 1f) else LinearLayout.LayoutParams(MATCH, WRAP)
                holder.addView(v, lp.apply { setMargins(dp(3), dp(3), dp(3), dp(3)) })
            }
            paint()
            box.addView(holder, LinearLayout.LayoutParams(MATCH, WRAP))
        }
        group("Focus on", false, listOf("Off" to 0, "Faces · pull from face to face" to 1, "Subject and landscape" to 2, "Detect automatically" to 3), { mode }) { mode = it }
        group("Pull time (video)", true, SmartFocus.TIMES.map { "$it s" to it }, { time }) { time = it }
        group("Pull style", true, listOf("Smooth" to 0, "Even speed" to 1, "Soft landing" to 2), { curve }) { curve = it }
        group("Focus the first target by itself", true, listOf("Yes" to 1, "Only when I tap" to 0), { auto }) { auto = it }
        Ui.stagger(box)
        MaterialAlertDialogBuilder(this).setTitle("Smart focus pull")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Save") { _, _ ->
                smartFocus.reset()
                cfg.smartFocus = mode
                cfg.smartFocusSec = time
                cfgDirty = true
                p.edit().putInt("pull_curve", curve).putBoolean("pull_auto", auto == 1).apply()
                refreshUi()
            }
            .setNegativeButton("Cancel", null)
            .show().also { Ui.sheet(it) }
    }

    /** Fast mode plus everything that would stop it working: HDR (with its shadow lift) and scene modes. */
    private fun prepareFast() {
        cfg.fastMovingObjects = true
        cfg.scene = 0
        if (cfg.photoFormat >= 2) {
            cfg.photoFormat = 0
            cfg.photoW = 0
            cfg.photoH = 0
            getSharedPreferences("iris_ui", MODE_PRIVATE).edit().putInt("zerodce4", 0).apply()
        }
    }

    private var subtitleView: TextView? = null
    private var voiceChip: VoiceChip? = null

    private fun speechMaster() = !getSharedPreferences("iris_ui", MODE_PRIVATE).getBoolean("speech_off", false)

    private fun showVoiceChip(on: Boolean) {
        if (voiceChip == null) {
            if (!on) return
            val made = VoiceChip(this)
            made.alpha = 0.55f
            root.addView(made, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
            voiceChip = made
        }
        val chip = voiceChip ?: return
        val top = chromeBottomPx + dp(8)
        val lp = chip.layoutParams as FrameLayout.LayoutParams
        if (lp.topMargin != top) { lp.topMargin = top; chip.layoutParams = lp }
        chip.visibility = if (on) View.VISIBLE else View.GONE
    }
    private val subtitleClear = Runnable { subtitleView?.visibility = View.GONE }
    private val speechTick = object : Runnable {
        override fun run() {
            if (!::cam.isInitialized) return
            Speech.sync(this@MainActivity, cam.recording)
            showVoiceChip(Speech.commands && Speech.ready(this@MainActivity))
            if (Speech.commands || Speech.subtitles) ui.postDelayed(this, 700L)
        }
    }

    private fun micAllowed() = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun startSpeech() {
        val p = getSharedPreferences("iris_ui", MODE_PRIVATE)
        Speech.commands = speechMaster() && p.getBoolean("voice_commands", false) && micAllowed()
        Speech.subtitles = speechMaster() && p.getBoolean("subtitles", false) && micAllowed()
        Speech.onVoice = { voiceChip?.listening(it) }
        val language = if (Speech.subtitles) subtitleLanguage() else "en"
        if (language != Speech.language) Speech.stop(this) // the next tick starts again with the new model
        Speech.language = language
        Speech.burnIn = Speech.subtitles && p.getBoolean("sub_burn", false) && Speech.ready(this)
        Speech.onError = { toast(it) }
        Speech.onText = { showSubtitle(it) }
        Speech.onCommand = { command ->
            voiceChip?.heard(when (command) { Speech.Command.RECORD -> "Record"; Speech.Command.STOP -> "Stop"; Speech.Command.PHOTO -> "Photo" })
            when (command) {
                Speech.Command.STOP -> if (cam.recording) cam.stopRecording()
                Speech.Command.RECORD -> if (!cam.recording && countdown == 0) {
                    if (cfg.mode == 0) toggleRec() else { switchMode(); ui.postDelayed({ if (cfg.mode == 0 && !cam.recording && countdown == 0) toggleRec() }, 1500L) }
                }
                Speech.Command.PHOTO -> if (!cam.recording && countdown == 0) {
                    if (cfg.mode == 1) toggleRec() else toast("Switch to photo mode first")
                }
            }
        }
        ui.removeCallbacks(speechTick)
        ui.post(speechTick)
        if (!Speech.commands && !Speech.subtitles) { showSubtitle(""); showVoiceChip(false); Speech.release(this) }
        else if (!Speech.commands) showVoiceChip(false)
    }

    private fun subtitleLanguage() = getSharedPreferences("iris_ui", MODE_PRIVATE).getString("sub_lang", "en") ?: "en"

    private fun subtitleStyle(view: TextView) {
        val p = getSharedPreferences("iris_ui", MODE_PRIVATE)
        view.textSize = floatArrayOf(14f, 17f, 21f)[p.getInt("sub_size", 1).coerceIn(0, 2)]
        view.setTextColor(Color.WHITE)
        view.typeface = android.graphics.Typeface.DEFAULT_BOLD
        view.gravity = Gravity.CENTER
        view.setLineSpacing(0f, 1.15f)
        view.setPadding(dp(16), dp(9), dp(16), dp(9))
        val boxed = p.getBoolean("sub_box", true)
        view.background = if (boxed) Ui.rounded(this, 0xA6000000.toInt(), 16f, 0x33FFFFFF) else null
        view.setShadowLayer(if (boxed) 0f else 8f, 0f, 2f, Color.BLACK)
    }

    private fun showSubtitle(line: String) {
        val old = subtitleView
        if (line.isEmpty()) {
            old?.animate()?.alpha(0f)?.setDuration(180)?.withEndAction { old.visibility = View.GONE }?.start()
            return
        }
        val view = old ?: TextView(this).apply {
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.START
            subtitleStyle(this)
            visibility = View.GONE
            root.addView(this, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
            subtitleView = this
        }
        val wide = root.width > root.height
        val bottom = if (wide) dp(24) else root.height / 5 // above the shutter row
        val lp = view.layoutParams as FrameLayout.LayoutParams
        if (lp.bottomMargin != bottom) {
            lp.bottomMargin = bottom
            lp.leftMargin = dp(if (wide) 120 else 16); lp.rightMargin = lp.leftMargin
            view.layoutParams = lp
        }
        view.text = line
        if (view.visibility != View.VISIBLE || view.alpha < 1f) {
            view.animate().cancel()
            if (view.visibility != View.VISIBLE) { view.alpha = 0f; view.translationY = dp(14).toFloat() }
            view.visibility = View.VISIBLE
            view.animate().withEndAction(null).alpha(1f).translationY(0f).setDuration(260).setInterpolator(Spring.SMOOTH).start()
        }
        ui.removeCallbacks(subtitleClear)
        ui.postDelayed(subtitleClear, 4000L)
    }

    /** Makes sure the microphone is allowed and the language model is on the phone, then runs [then]. */
    private fun needSpeech(code: String, then: () -> Unit) {
        if (!micAllowed()) { requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 91); toast("Allow the microphone, then try again"); return }
        if (Speech.ready(this, code)) { then(); return }
        MaterialAlertDialogBuilder(this).setTitle("Download ${Speech.languageName(code)}?")
            .setMessage("About ${Speech.downloadMb(this, code)} MB, downloaded once. After that it works offline and your audio stays on the phone.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Download") { _, _ ->
                var last = -25
                toast("Downloading speech model")
                Speech.download(this, code, { pct -> if (pct >= last + 25) { last = pct; toast("Speech model $pct%") } }) { error ->
                    if (error != null) toast(error) else then()
                }
            }
            .show().also { Ui.sheet(it) }
    }

    /** Voice commands switch. */
    private fun toggleSpeech(key: String) {
        val p = getSharedPreferences("iris_ui", MODE_PRIVATE)
        fun save(on: Boolean) { p.edit().putBoolean(key, on).apply { if (on) putBoolean("speech_off", false) }.apply(); startSpeech() }
        if (speechMaster() && p.getBoolean(key, false)) save(false) else needSpeech("en") {
            save(true)
            if (p.getBoolean("subtitles", false) && subtitleLanguage() != "en") toast("Voice commands need English subtitles or subtitles off")
        }
    }

    private fun askBurnIn(done: () -> Unit) {
        val p = getSharedPreferences("iris_ui", MODE_PRIVATE)
        fun save(burn: Boolean) { p.edit().putBoolean("sub_burn", burn).apply(); startSpeech(); done() }
        MaterialAlertDialogBuilder(this).setTitle("Burn subtitles into the video?")
            .setMessage("Burned-in words are part of the picture and can't be removed later. They appear a moment after they are spoken. This records in 8-bit, and doesn't work in slow motion.\n\nA separate .srt subtitle file is saved either way.")
            .setNegativeButton("File only") { _, _ -> save(false) }
            .setPositiveButton("Burn in") { _, _ -> save(true) }
            .show().also { Ui.sheet(it) }
    }

    private fun showSubtitleSettings() {
        val p = getSharedPreferences("iris_ui", MODE_PRIVATE)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(4), dp(20), dp(16)) }
        val preview = TextView(this).apply { text = "This is how subtitles look" }
        val stage = FrameLayout(this).apply {
            background = Ui.rounded(this@MainActivity, 0xFF3A4450.toInt(), 18f)
            addView(preview, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER))
        }
        box.addView(stage, LinearLayout.LayoutParams(MATCH, dp(96)))
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(rows, LinearLayout.LayoutParams(MATCH, WRAP))
        fun render() {
            rows.removeAllViews()
            subtitleStyle(preview)
            fun row(name: String, value: String, tap: () -> Unit) {
                val line = LinearLayout(this).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(52)
                    setPadding(dp(16), dp(8), dp(16), dp(8))
                    background = Ui.surface(this@MainActivity, Ui.CARD, 16f, Ui.STROKE)
                    setOnClickListener { tap() }
                    Ui.pressFx(this, 0.98f)
                }
                line.addView(Ui.text(this, name, 15f, Ui.TEXT), LinearLayout.LayoutParams(0, WRAP, 1f))
                line.addView(Ui.text(this, value, 14f, Ui.ACCENT, bold = true))
                rows.addView(line, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
            }
            val on = speechMaster() && p.getBoolean("subtitles", false)
            row("Subtitles", if (on) "On" else "Off") {
                if (on) { p.edit().putBoolean("subtitles", false).apply(); startSpeech(); render() }
                else needSpeech(subtitleLanguage()) { p.edit().putBoolean("subtitles", true).putBoolean("speech_off", false).apply(); askBurnIn { render() }; render() }
            }
            row("Language", Speech.languageName(subtitleLanguage())) {
                val all = Speech.languages(this)
                MaterialAlertDialogBuilder(this).setTitle("Subtitle language")
                    .setSingleChoiceItems(all.map { it.second }.toTypedArray(), all.indexOfFirst { it.first == subtitleLanguage() }) { picker, i ->
                        picker.dismiss()
                        val code = all[i].first
                        needSpeech(code) { p.edit().putString("sub_lang", code).apply(); startSpeech(); render() }
                    }
                    .show().also { Ui.sheet(it) }
            }
            row("Burn into video", if (p.getBoolean("sub_burn", false)) "Yes" else "No, file only") { askBurnIn { render() } }
            val size = p.getInt("sub_size", 1).coerceIn(0, 2)
            row("Text size on screen", arrayOf("Small", "Medium", "Large")[size]) {
                p.edit().putInt("sub_size", (size + 1) % 3).apply(); subtitleView?.let { subtitleStyle(it) }; render()
            }
            val boxed = p.getBoolean("sub_box", true)
            row("Background box on screen", if (boxed) "On" else "Off") {
                p.edit().putBoolean("sub_box", !boxed).apply(); subtitleView?.let { subtitleStyle(it) }; render()
            }
        }
        render()
        Ui.stagger(box)
        MaterialAlertDialogBuilder(this).setTitle("Subtitles")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Done", null)
            .show().also { Ui.sheet(it) }
    }

    private fun deleteSpeechModels() {
        val mb = Speech.storedMb(this)
        if (mb == 0) { toast("No speech models downloaded"); return }
        MaterialAlertDialogBuilder(this).setTitle("Delete speech models?")
            .setMessage("Frees $mb MB. Subtitles and voice commands will be switched off.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                getSharedPreferences("iris_ui", MODE_PRIVATE).edit().putBoolean("subtitles", false).putBoolean("voice_commands", false).apply()
                Speech.delete(this)
                startSpeech()
            }
            .show().also { Ui.sheet(it) }
    }

    private fun speechOn(key: String) = if (speechMaster() && getSharedPreferences("iris_ui", MODE_PRIVATE).getBoolean(key, false)) "On" else "Off"

    private fun fastAlways() = getSharedPreferences("iris_ui", MODE_PRIVATE).getBoolean("fast_always", false)

    /** TOOLS > Performance: Auto, or a fixed number of worker cores for the heavy work. */
    private fun showPerformanceDialog() {
        val total = Perf.total()
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(4)) }
        val label = TextView(this).apply { setTextColor(0xFFF3F0E8.toInt()); textSize = 14f }
        val bar = SeekBar(this).apply { max = total; progress = Perf.cores.coerceIn(0, total) }
        fun refresh() {
            label.text = if (bar.progress == 0) "AUTO · all $total cores when needed" else "${bar.progress} of $total cores"
        }
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, value: Int, fromUser: Boolean) {
                Perf.cores = value
                getSharedPreferences("iris_ui", MODE_PRIVATE).edit().putInt("perf_cores", value).apply()
                refresh()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        val note = TextView(this).apply {
            setTextColor(0xFFB8B4AA.toInt()); textSize = 12f; setPadding(0, dp(8), 0, 0)
            text = "More cores make photo processing and portrait video faster and warmer; fewer run cooler and slower. Applies to the next photo or recording."
        }
        box.addView(label); box.addView(bar, LinearLayout.LayoutParams(MATCH, WRAP)); box.addView(note)
        refresh()
        MaterialAlertDialogBuilder(this).setTitle("Performance").setView(box).setPositiveButton("Done", null).show().also { Ui.sheet(it) }
    }

    // ---------- TOOLS > App UI: choose which main-screen buttons are shown ----------

    private val uiItems = listOf(
        "toolLog" to "LOG", "toolLut" to "LUT", "toolFast" to "Fast moving objects", "toolHdr" to "HDR", "toolPreview" to "Preview (video)", "toolRaw" to "JPEG / RAW",
        "toolPortrait" to "Portrait", "tool2x" to "1.4x", "toolTorch" to "Flash", "toolTimer" to "Timer",
        "histogram" to "Histogram", "readouts" to "Readouts (AUTO / ISO / shutter)", "zoomPanel" to "Zoom slider",
        "exposurePanel" to "Exposure wheel", "focusTools" to "AF button", "focusSlider" to "Focus slider",
        "focusLock" to "Focus lock", "mode" to "Photo / video switch", "thumb" to "Last photo thumbnail"
    )

    private fun hiddenUiKeys(): Set<String> = cfg.hiddenUi.split(',').filter { it.isNotBlank() }.toSet()

    /** Hidden buttons stay GONE whatever the mode refresh decides. */
    private fun applyHiddenUi() {
        val hidden = hiddenUiKeys()
        updateMoreLabel()
        frames.forEach {
            if (it.key in hidden) it.visibility = View.GONE
            // drawer closed: only the gear stays on screen (remember which buttons were showing)
            else if (!toolsOpen && it.key != "toolMore" && it.key in toolOrder) {
                if (it.visibility != View.GONE) drawerHid.add(it.key)
                it.visibility = View.GONE
            } else if (toolsOpen && it.key in drawerHid) {
                // drawer open again: buttons that are always available come back (mode-specific ones were just re-decided by refreshUi)
                drawerHid.remove(it.key)
                if (it.key in ALWAYS_TOOLS) it.visibility = View.VISIBLE
            }
        }
        frames.firstOrNull { it.key == "toolMore" }?.let { if (it.key !in hidden) it.visibility = View.VISIBLE }
        if (!toolsOpen) drawerBg?.visibility = View.GONE
        if (::root.isInitialized) root.post { if (!drawerBusy) layoutDrawer() }
    }

    private fun showAppUiDialog() {
        val hidden = hiddenUiKeys().toMutableSet()
        val amber = ColorStateList.valueOf(Ui.ACCENT)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), dp(8)) }
        uiItems.forEach { (key, label) ->
            box.addView(android.widget.Switch(this).apply {
                text = label
                textSize = 16f
                setTextColor(Color.WHITE)
                buttonTintList = amber // a clearly visible tick on the dark dialog
                isChecked = key !in hidden
                setPadding(dp(8), dp(10), dp(8), dp(10))
                setOnCheckedChangeListener { _, on ->
                    if (on) { hidden.remove(key); frames.firstOrNull { it.key == key }?.visibility = View.VISIBLE } else hidden.add(key)
                    cfg.hiddenUi = hidden.joinToString(",")
                    cfgDirty = true
                    store.save("last", cfg)
                    refreshUi() // re-applies the per-mode visibility, then hides the unticked ones
                }
            })
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("App UI")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Done", null)
            .show().also { Ui.sheet(it) }
    }

    private fun toggleLocation() {
        val ui = getSharedPreferences("iris_ui", MODE_PRIVATE)
        val turnOn = !locationOn()
        ui.edit().putBoolean("location_on", turnOn).apply()
        if (turnOn && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 2)
        }
        toast(if (turnOn) "Location tag on" else "Location tag off")
    }

    /** Last known location for the photo / video GPS tag, or null when off, not allowed or unknown. */
    private fun currentLocation(): android.location.Location? {
        if (!locationOn() || checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED) return null
        val lm = getSystemService(LOCATION_SERVICE) as android.location.LocationManager
        return runCatching {
            lm.getProviders(true).mapNotNull { lm.getLastKnownLocation(it) }
                .filter { System.currentTimeMillis() - it.time < 10 * 60_000L }
                .maxByOrNull { it.time }
        }.getOrNull()
    }

    // ---------- master portrait mode ----------

    private fun masterActive(): Boolean = getSharedPreferences("iris_ui", MODE_PRIVATE).getBoolean("master_active", false)

    /** Settings as they were before Master portrait (settings only, no camera restart). */
    private fun restoreMasterCfg() {
        val ui = getSharedPreferences("iris_ui", MODE_PRIVATE)
        if (!ui.contains("m_filter")) {
            ui.edit().putBoolean("master_active", false).apply()
            return
        }
        cfg.filterId = ui.getInt("m_filter", 0)
        cfg.bw = cfg.filterId == 1
        cfg.filterIntensity = ui.getInt("m_vint", 100)
        cfg.photoFilterIntensity = ui.getInt("m_pint", 100)
        cfg.portraitPhotoModeEnabled = ui.getBoolean("m_pp", false)
        cfg.bokehEnhancementEnabled = ui.getBoolean("m_bk", false)
        cfg.bokehStrength = ui.getInt("m_bks", 25)
        cfg.portraitVideo = ui.getBoolean("m_pv", false)
        cfg.width = ui.getInt("m_w", cfg.width)
        cfg.height = ui.getInt("m_h", cfg.height)
        cfg.outH = ui.getInt("m_outH", cfg.outH)
        cfg.fps = ui.getInt("m_fps", cfg.fps)
        cfg.stab = ui.getInt("m_stab", cfg.stab)
        ui.edit().remove("m_filter").putBoolean("master_active", false).apply()
        cfgDirty = true
    }

    // ---------- portrait blur: Smart / Manual ----------

    /** Smart blur / Manual radio choice plus the fixed amount for Manual. [video] picks the 0-100 video amount or the 0-200 photo amount. */
    private fun addBlurModeControls(box: LinearLayout, video: Boolean, eyePicked: () -> Unit = {}) {
        val light = 0xFFF3F0E8.toInt()
        val group = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        val smart = RadioButton(this).apply {
            id = View.generateViewId()
            text = if (video) "Smart blur: follows the subject's distance (0-25%, selfie 0-17%)" else "Smart blur: follows the subject's distance"
            setTextColor(light)
        }
        val manual = RadioButton(this).apply {
            id = View.generateViewId()
            text = "Manual: the blur stays at the amount below"
            setTextColor(light)
        }
        group.addView(smart)
        group.addView(manual)
        val eye = RadioButton(this).apply {
            id = View.generateViewId()
            text = if (video) "Eye radial blur: centred on the eye, no background blur" else "Eye radial blur: automatic, centred on the eye autofocus box"
            setTextColor(light)
        }
        group.addView(eye)
        fun eyeSelected() = if (video) PhotoEyeBlur.videoEye else portraitEye()
        group.check(if (eyeSelected()) eye.id else if (cfg.portraitSmart) smart.id else manual.id)
        val label = TextView(this).apply { setTextColor(light); textSize = 12f; setPadding(0, dp(8), 0, 0) }
        val bar = SeekBar(this).apply {
            max = 100 // photo: 0-100%, 100% = the strongest blur (stored internally as 0-200)
            progress = if (video) cfg.portraitVideoBlur.coerceIn(0, 100) else (cfg.portraitBlurPercent / 2).coerceIn(0, 100)
        }
        val eyeLabel = TextView(this).apply { setTextColor(light); textSize = 12f; setPadding(0, dp(12), 0, 0) }
        val eyeBar = SeekBar(this).apply {
            max = 200
            progress = getSharedPreferences("iris_ui", MODE_PRIVATE).getInt("eye_blur_pct", 100)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, value: Int, fromUser: Boolean) {
                    eyeLabel.text = "EYE RADIAL BLUR INTENSITY · $value%"
                    if (!fromUser) return
                    PhotoEyeBlur.amount = value / 100f
                    getSharedPreferences("iris_ui", MODE_PRIVATE).edit().putInt("eye_blur_pct", value).apply()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        eyeLabel.text = "EYE RADIAL BLUR INTENSITY · ${eyeBar.progress}%"
        val previewButton = Ui.text(this, "Portrait blur preview", 14f, Ui.ACCENT, bold = true).apply {
            gravity = Gravity.CENTER
            minimumHeight = dp(48)
            background = Ui.surface(this@MainActivity, Ui.TILE, 16f, Ui.STROKE)
            Ui.pressFx(this)
        }
        fun refresh() {
            val v = bar.progress
            // one effect at a time: Eye radial blur shows only its intensity, the others only the amount
            val eyeOn = eyeSelected()
            eyeLabel.visibility = if (eyeOn) View.VISIBLE else View.GONE
            eyeBar.visibility = eyeLabel.visibility
            label.visibility = if (eyeOn) View.GONE else View.VISIBLE
            bar.visibility = label.visibility
            label.text = if (cfg.portraitSmart) "MANUAL AMOUNT · off while Smart blur is on" else "MANUAL AMOUNT · $v%"
            bar.isEnabled = !cfg.portraitSmart
        }
        group.setOnCheckedChangeListener { _, id ->
            if (video) {
                PhotoEyeBlur.videoEye = id == eye.id
                getSharedPreferences("iris_ui", MODE_PRIVATE).edit().putBoolean("portrait_video_eye", id == eye.id).apply()
                if (id == eye.id) eyePicked()
            } else {
                val e = getSharedPreferences("iris_ui", MODE_PRIVATE).edit().putBoolean("portrait_eye", id == eye.id)
                if (id == eye.id) { e; cfg.eyeRadialBlur = false }
                e.apply()
            }
            if (id != eye.id) cfg.portraitSmart = id == smart.id
            cfgDirty = true
            refresh()
        }
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, value: Int, fromUser: Boolean) {
                if (video) cfg.portraitVideoBlur = value else cfg.portraitBlurPercent = value * 2
                cfgDirty = true
                refresh()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        box.addView(group)
        box.addView(label)
        box.addView(bar, LinearLayout.LayoutParams(MATCH, WRAP))
        box.addView(eyeLabel)
        box.addView(eyeBar, LinearLayout.LayoutParams(MATCH, WRAP))
        box.addView(previewButton, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(12) })
        var pageOpen = false
        previewButton.setOnClickListener {
            if (pageOpen) return@setOnClickListener
            val ui = getSharedPreferences("iris_ui", MODE_PRIVATE)
            val eyeOn = if (video) PhotoEyeBlur.videoEye else portraitEye()
            val sliders = ArrayList<BlurPreviewPage.Slider>()
            if (eyeOn) sliders.add(BlurPreviewPage.Slider("Intensity", 200, eyeBar.progress, "%") {
                eyeBar.progress = it
                PhotoEyeBlur.amount = it / 100f
                ui.edit().putInt("eye_blur_pct", it).apply()
            }) else if (!cfg.portraitSmart) sliders.add(BlurPreviewPage.Slider("Amount", 100, bar.progress, "%") { bar.progress = it
                if (video) cfg.portraitVideoBlur = it else cfg.portraitBlurPercent = it * 2
                cfgDirty = true
            })
            sliders.add(BlurPreviewPage.Slider("Transition", 100, if (eyeOn) PhotoEyeBlur.eyeTransition else PhotoEyeBlur.bgTransition, "") {
                if (eyeOn) PhotoEyeBlur.eyeTransition = it else PhotoEyeBlur.bgTransition = it
                ui.edit().putInt(if (eyeOn) "eye_transition" else "bg_transition", it).apply()
            })
            pageOpen = true
            BlurPreviewPage.show(
                this, tv, eyeOn, cam.lastEye() ?: floatArrayOf(0.5f, 0.4f), sliders,
                { if (eyeOn) PhotoEyeBlur.amount / 2f else if (cfg.portraitSmart) 1f else bar.progress / 100f },
                { activityResumed },
                percent = if (eyeOn || video) null else ({
                    // same rule as the saved photo: Smart follows the focus distance, Manual uses the slider
                    if (cfg.portraitSmart) cam.previewBlurPercent() else bar.progress.let { if (it == 40) 41 else it }
                }),
                closed = { pageOpen = false; refresh() }
            )
            if (!tv.isAvailable) pageOpen = false
        }
        refresh()
    }

    /** Long-press on PORTRAIT: the blur options of the current mode. */
    private fun showPortraitBlurDialog() {
        if (cfg.mode == 1) showPortraitPhotoModeDialog() else showPortraitVideoDialog()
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
            // Portrait is no longer switched on automatically: use the PORTRAIT button above this one.
            toast("1.4x mode")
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
            .show().also { Ui.sheet(it) }
    }

    private fun meteringItem(): Pair<String, () -> Unit> =
        "Metering: ${listOf("Matrix", "Spot", "Centre weighted", "Highlight")[cfg.metering]}" to {
            choose("Metering", listOf("Matrix", "Spot", "Centre weighted", "Highlight")) {
                cfg.metering = it
                cfgDirty = true
                store.save("last", cfg)
                cam.resetHighlightMeter()
            }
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
            text = "Sensor output always turns off looks, contrast, RGB trim, colour profiles, sharpening and " +
                "colour-fringe correction. Stabilization and noise reduction are kept unless you tick them here."
            setTextColor(Ui.BODY)
            textSize = 12f
            setPadding(0, 0, 0, dp(8))
        }
        val noStab = android.widget.Switch(this).apply {
            text = "Disable stabilization"
            setTextColor(light)
            isChecked = cfg.sensorDisableStab
        }
        val noNr = android.widget.Switch(this).apply {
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
            .show().also { Ui.sheet(it) }
    }

    private fun portraitVideoItem(): Pair<String, () -> Unit> =
        "Portrait video: ${if (cfg.portraitVideo) "On · follows focus" else "Off"}…" to { showPortraitVideoDialog() }

    private fun showPortraitVideoDialog() {
        if (!idle()) return
        val light = 0xFFF3F0E8.toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        val info = TextView(this).apply {
            text = "Portrait effect in the recorded video (the PORTRAIT button does the same). Pick one: Smart or Manual " +
                "background blur, or Eye radial blur. Smart blur follows the " +
                "distance on the focus slider: 0% at 5 m or further, rising to 16% at 2 m and closer. Max 16% on the main lens, " +
                "10.7% on the telephoto, 0% on the 0.5x ultrawide, up to 11% on the selfie camera, 0% with more than 2 faces. " +
                "Manual keeps the blur at the amount you set. It starts only when a face is detected and rolls in and out over " +
                "2 seconds. Looks and stabilization work together up to 1440p 30 fps; 1080p 60 fps keeps stabilization but " +
                "records without a look. The blur is applied to the recording, not the live preview."
            setTextColor(Ui.BODY)
            textSize = 12f
            setPadding(0, 0, 0, dp(8))
        }
        val check = android.widget.Switch(this).apply {
            text = "Portrait video"
            setTextColor(light)
            isChecked = cfg.portraitVideo
        }
        box.addView(info)
        box.addView(check)
        addBlurModeControls(box, true) { check.isChecked = true } // the effect needs Portrait video on
        val fpsLabel = TextView(this).apply { setTextColor(light); textSize = 12f; text = "SEGMENTATION · ${cfg.segFps} fps"; setPadding(0, dp(8), 0, 0) }
        val fpsBar = SeekBar(this).apply { max = 25; progress = cfg.segFps - 5 }
        fpsBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, value: Int, fromUser: Boolean) {
                cfg.segFps = value + 5
                cfgDirty = true
                fpsLabel.text = "SEGMENTATION · ${cfg.segFps} fps"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        box.addView(fpsLabel)
        box.addView(fpsBar, LinearLayout.LayoutParams(MATCH, WRAP))
        MaterialAlertDialogBuilder(this)
            .setTitle("Portrait video")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Done") { _, _ -> setPortraitVideo(check.isChecked) }
            .setNegativeButton("Cancel", null)
            .show().also { Ui.sheet(it) }
    }

    /** Portrait video on/off. Turning it on starts at 1080p 30 fps; the look is kept (allowed at 1080p 30 fps). */
    private fun setPortraitVideo(on: Boolean) {
        if (!idle()) return
        val was = cfg.portraitVideo
        cfg.portraitVideo = on
        cfg.portraitVideoSubject = false
        if (on && !was) {
            selectVideoHeight(1440)
            cfg.fps = 30
        }
        cfgDirty = true
        store.save("last", cfg)
        if (cfg.mode == 0) streamChanged()
        refreshUi()
        toast(if (on) "Portrait video on · 1440p 30 fps" else "Portrait video off")
    }

    /** The PORTRAIT button above 1.4x: Portrait video in video mode, Portrait photo mode in photo mode. */
    private fun togglePortraitButton() {
        if (!idle()) return
        if (cfg.mode == 1) {
            cfg.portraitPhotoModeEnabled = !cfg.portraitPhotoModeEnabled
            if (cfg.portraitPhotoModeEnabled) cam.confirmAutoPortraitForFiveMinutes()
            cfgDirty = true
            applyLive()
            toast(if (cfg.portraitPhotoModeEnabled) "Portrait photo on" else "Portrait photo off")
        } else {
            if (cfg.superSteady && !cfg.portraitVideo) {
                toast("Portrait video is off while Super steady is on")
                return
            }
            setPortraitVideo(!cfg.portraitVideo)
        }
    }

    private fun dollyOn(): Boolean = getSharedPreferences("iris_ui", MODE_PRIVATE).getBoolean("dolly_box", false)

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
            .show().also { Ui.sheet(it) }
    }

    private fun applyPositions() {
        defaultPlan = null
        // The previous layout schema stored overlapping panel coordinates. Rebase those
        // coordinates once so the new Material control dock starts from a clean layout.
        val prefs = layoutPrefs()
        if (prefs.getInt("layout_schema", 0) < 15) {
            // schema 4: new default layout (the reference portrait / landscape screenshots)
            prefs.edit().clear().putInt("layout_schema", 15).apply()
        }
        sizeFocusSlider()
        frames.forEach { f ->
            f.setPanelSizePercent(prefs.getInt("size_${f.key}", 50))
            if (f.key in toolOrder) { applyDefaultTarget(f); return@forEach }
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
        root.postDelayed({ resolveOverlaps() }, 250L)
    }

    private val PANEL_PRIORITY = listOf("rec", "thumb", "mode", "focusSlider", "focusLock", "focusTools", "zoomPanel", "exposurePanel", "rackPanel", "readouts", "histogram", "loadMeter")

    /** Safety net for saved / odd layouts: when two visible panels overlap, the less important one goes back to its default slot. */
    private fun resolveOverlaps() {
        if (editing || !::root.isInitialized || root.width <= 0) return
        val vis = frames.filter { it.key !in toolOrder && it.key != "toolFast" && it.visibility == View.VISIBLE && it.width > 0 }
        fun rect(f: DragFrame): android.graphics.RectF {
            val sw = f.width * f.scaleX; val sh = f.height * f.scaleY
            val l = f.x + (f.width - sw) / 2f; val t = f.y + (f.height - sh) / 2f
            return android.graphics.RectF(l, t, l + sw, t + sh).also { it.inset(dp(3).toFloat(), dp(3).toFloat()) }
        }
        val prefs = layoutPrefs()
        defaultPlan = null
        for (i in vis.indices) for (j in i + 1 until vis.size) {
            val a = vis[i]; val b = vis[j]
            if (!android.graphics.RectF.intersects(rect(a), rect(b))) continue
            val pa = PANEL_PRIORITY.indexOf(a.key).let { if (it < 0) 99 else it }
            val pb = PANEL_PRIORITY.indexOf(b.key).let { if (it < 0) 99 else it }
            val loser = if (pa >= pb) a else b
            if (prefs.getString(loser.key, null) != null) {
                prefs.edit().remove(loser.key).apply()
                applyDefaultTarget(loser)
            }
        }
    }

    private fun mirrorLayout() {
        frames.filter { it.key !in toolOrder }.forEach { it.x = root.width - it.x - it.width * it.scaleX; it.clampIntoParent() }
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
        root.post { defaultPlan = null; frames.forEach { applyDefaultTarget(it) } }
    }

    // ---------- menus ----------

    fun resLabel(): String {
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
        val mic = cam.mics().firstOrNull { it.id == cfg.micId }?.let { cam.micLabel(it) } ?: if (cfg.micId == NO_MIC) "None" else "Auto"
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
        meteringItem(),
        sensorOutputItem(),
        sensorSettingsItem(),
        "Shutter angle: ${shutterAngleLabel()}" to { pickShutterAngle() },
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
        "Colours: ${coloursText()}" to { pickColour() },
        "Noise reduction: ${if (cfg.nrOff) "Off" else if (cfg.videoNr == 1) "Standard" else "High"}" to {
            choose("Noise reduction", listOf("Off (sharpest, most noise)", "Standard (lighter)", "High quality (smoothest)")) {
                cfg.nrOff = it == 0
                if (it > 0) cfg.videoNr = it
                cfgDirty = true
                store.save("last", cfg)
                applyLive()
            }
        },
        "Anti-flicker: ${ANTIBAND[cfg.antiband.coerceIn(0, 3)]}" to {
            choose("Anti-flicker (Auto exposure only. In Manual, use 1/50 or 1/100 on 50 Hz lights)", ANTIBAND) {
                cfg.antiband = it
                if (it != 1 && it != 2) cfg.gentleExposure = false
                applyLive()
            }
        }
    )

    private val photoOnly = listOf("Fast moving objects", "Double exposure", "Portrait photo model", "Eye radial blur (photo)", "HDR frames", "Colour enhance")
    private val videoOnly = listOf(
        "Video saturation", "Shutter angle", "Portrait video", "Stabilization", "Super steady", "Sensor output settings", "Match Cut Guide",
        "Dolly zoom", "Gentle exposure", "Focus pull time", "Auto LUT strength", "Photo preview", "Video preview", "2x method", "Autofocus:"
    )

    /** Keeps what the current mode can use; options common to both stay. */
    private fun forMode(items: List<Pair<String, () -> Unit>>) = items.filterNot { (name, _) ->
        (if (cfg.mode == 1) videoOnly else photoOnly).any { name.startsWith(it) }
    }

    private fun imageItems(): List<Pair<String, () -> Unit>> = forMode(
        (if (cfg.mode == 1) photoImageItems() else videoImageItems()) + listOf<Pair<String, () -> Unit>>(
            "Smart focus pull: ${SmartFocus.MODES[cfg.smartFocus.coerceIn(0, 3)]}" to {
                choose("Smart focus pull", SmartFocus.MODES) {
                    smartFocus.reset()
                    cfg.smartFocus = it
                    cfgDirty = true
                }
            },
            "Focus pull time: ${cfg.smartFocusSec} s" to {
                choose("Focus pull time", SmartFocus.TIMES.map { "$it s" }) {
                    cfg.smartFocusSec = SmartFocus.TIMES[it]
                    cfgDirty = true
                }
            }
        ))

    /** Dedicated Looks category. Spatial effects are rendered into saved stills and recorded video; the live preview keeps its normal colour-matrix path. */
    private fun filterItems(): List<Pair<String, () -> Unit>> {
        val presets = listOf(
            "Film Stocks · Kodak 2383 (inspired)" to 2,
            "Film Stocks · Kodak 250D (inspired)" to 3,
            "Film Stocks · Kodak 500T (inspired)" to 4,
            "Film Stocks · Fuji Eterna (inspired)" to 5,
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
            "Cinema LUT · Vintage Faded Rose" to 36,
            "Cinema LUT · Vintage Teal Cross-Process" to 37,
            "Cinema LUT · Vintage Sea Mist" to 38,
            "Cinema LUT · Vintage Lavender Haze" to 39,
            "Infrared · False Colour" to 40,
            "Infrared · Black and White" to 41,
            "RAW Monochrome (photo)" to 42,
        ) + (if (CineLut.has(CineLut.CUSTOM_ID)) listOf("Cinema LUT · Imported .cube" to CineLut.CUSTOM_ID) else emptyList())
        val items = presets.map { (label, id) ->
            val title = (if (cfg.filterId == id) "✓ " else "") + label
            title to {
                if (idle() && !lookLocked()) selectLook(id, true)
            }
        }
        val activeIntensity = if (cfg.mode == 1) cfg.photoFilterIntensity else cfg.filterIntensity
        val backup = getSharedPreferences("iris_ui", MODE_PRIVATE).getInt("look_backup", 0)
        val toggle = (if (cfg.filterId != 0) "Looks: ON · tap to switch all looks off"
            else if (backup != 0) "Looks: OFF · tap to switch ${Look.FILTER_NAMES[backup.coerceIn(0, Look.FILTER_NAMES.lastIndex)]} back on"
            else "Looks: OFF · pick a look below") to { toggleLooks() }
        return listOf(toggle) + items + listOf(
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
        val lensId = if (cfg.cameraId == LensStore.all) activeCalibrationLensId ?: LensStore.all else cfg.cameraId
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
        val lensId = if (cfg.cameraId == LensStore.all) activeCalibrationLensId ?: LensStore.all else cfg.cameraId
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
            .show().also { Ui.sheet(it) }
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
            .show().also { Ui.sheet(it) }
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
            .show().also { Ui.sheet(it) }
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
        meteringItem(),
        sensorOutputItem(),
        sensorSettingsItem(),
        edgeItem(false),
        "Contrast by lens: ${runCatching { cam.cameraLabel(cfg.cameraId) }.getOrDefault(cfg.cameraId)} · ${(cfg.photoContrastByLens[cfg.cameraId] ?: cfg.photoContrast).coerceIn(0, 100)}%" to { showLensContrastPicker() },
        "Colours: ${coloursText()}" to { pickColour() },
        "Noise reduction: ${arrayOf("Off", "Standard", "Heavy")[cfg.photoNr.coerceIn(0, 2)]}" to {
            choose("Noise reduction", listOf("Off (sharpest, most noise)", "Standard (phone default)", "Heavy (smoother, a bit softer)")) {
                cfg.photoNr = it
                applyLive()
            }
        },
        "Anti-flicker: ${ANTIBAND[cfg.antiband.coerceIn(0, 3)]}" to {
            choose("Anti-flicker (Auto exposure only)", ANTIBAND) {
                cfg.antiband = it
                if (it != 1 && it != 2) cfg.gentleExposure = false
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
            cfg.photoFormat == 3 && cam.ultraHdrAvailable && cfg.filterId == 0 && !cfg.upscale -> "ULTRA HDR"
            cfg.scene == 1 -> "NIGHT"
            cfg.scene == 2 -> "ASTRO"
            cfg.scene == 3 -> "HDR"
            cam.displayP3 -> "JPEG P3"
            else -> fileTypeName()
        }
        val up = if (cfg.upscale) "\u2192 ${cfg.upscaleMp}MP" else ""
        return "$mp$up \u00B7 $m \u00B7 Q${cfg.photoQuality} \u25BE"
    }

    private fun videoFormatText() =
        "${resLabel()} \u00B7 ${cfg.fps}${if (cfg.fps > 60) " HS" else ""} \u00B7 ${codecLabel()}" +
            "\u00B7 ${cfg.bitrateMbps} Mbps \u25BE"

    private fun photoItems(): List<Pair<String, () -> Unit>> {
        val sz = runCatching { cam.captureSize() }.getOrNull()
        val mp = if (sz != null) "%.1f MP".format(sz.width * sz.height / 1e6) else "?"
        val mode = when (cam.effMode()) {
            2 -> "HDR (3-frame Mertens fusion + Ultra HDR)"
            1 -> "RAW develop"
            else -> if (cfg.photoFormat == 3 && cam.ultraHdrAvailable && cfg.filterId == 0) {
                "Ultra HDR (native JPEG_R)"
            } else {
                "Phone JPEG"
            }
        }
        val lens = runCatching { cam.cameraLabel(cfg.cameraId) }.getOrDefault("?")
        return listOf(
            "Photo size: $mp" to { pickPhotoRes() },
            "Format: ${fileTypeName()} · $mode" to { pickCaptureMode() },
            "JPEG quality: ${cfg.photoQuality}" to { pickQuality() },
            "Scene: ${arrayOf("Normal", "Night (1 s, ISO 1000)", "Astro (5 min, ISO 100)")[cfg.scene.coerceIn(0, 2)]}" to { pickScene() },
            "Lens: $lens" to { pickLens() }
        )
    }

    private fun gridItems(): List<Pair<String, () -> Unit>> = listOf(
        "Zebra: ${if (cfg.zebra == 0) "Off" else "${cfg.zebra}%"}" to {
            val levels = listOf(0, 70, 75, 80, 85, 90, 95, 100)
            choose("Zebra: mark highlights at or above", levels.map { if (it == 0) "Off" else "$it%" }) { cfg.zebra = levels[it]; applyLive(); refreshUi() }
        },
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
        },
        "Focus peaking: ${PEAK[cfg.peak.coerceIn(0, 3)]}" to {
            choose("Focus peaking sensitivity", PEAK) {
                cfg.peak = it
                applyLive()
            }
        },
        "False colour: ${if (falseOn) "On" else "Off"}" to {
            if (cam.recording) {
                toast("False colour is preview-only")
            } else {
                falseOn = !falseOn
                refreshUi()
                toast("False colour ${if (falseOn) "on" else "off"}")
            }
        }
    )

    /** Items that live on the Settings page instead of in the IMAGE / TOOLS menus. */
    private val SETTINGS_KEYS = listOf(
        "JPEG quality", "Photo preview", "Video preview", "Autofocus:", "Autofocus eye", "Anti-flicker", "ZSL", "2x method",
        "Portrait photo model", "Edge enhancement", "Contrast by lens", "Skin-tone protection", "Chromatic aberration", "Auto LUT strength",
        "Photo frame", "App UI", "1.4x button", "Histogram", "Load readout", "Haptic feedback", "Screen Light", "Lighting conditions",
        "Performance", "Phone capabilities", "Location tag", "Settings guide", "Check for updates"
    )

    private fun inSettings(label: String) = SETTINGS_KEYS.any { label.startsWith(it) }

    private fun settingsItems(): List<Pair<String, () -> Unit>> {
        val pool = listOf<Pair<String, () -> Unit>>("JPEG quality: ${cfg.photoQuality}%" to { pickQuality() }) +
            (if (cfg.mode == 1) photoImageItems() else videoImageItems()) + toolsItemsRaw()
        return SETTINGS_KEYS.mapNotNull { key -> pool.firstOrNull { it.first.startsWith(key) } }
    }

    /** Puts only the video (or only the photo) settings back to default, then restarts. Shared ones stay. */
    private fun confirmModeReset(video: Boolean) {
        if (!idle()) return
        val what = if (video) "video" else "photo"
        choose("Reset $what settings? Shared settings, layout and your files are kept.", listOf("Cancel", "Reset $what settings and restart")) {
            if (it != 1) return@choose
            if (video) cfg.resetVideo() else cfg.resetPhoto()
            val ui = getSharedPreferences("iris_ui", MODE_PRIVATE).edit()
            if (video) {
                ui.remove("ss_fps").remove("ss_pv").remove("ss_stab").remove("dolly_box")
                getSharedPreferences("iris_audio", MODE_PRIVATE).edit().clear().commit()
            } else ui.remove("zerodce4").remove("zerodce_pick").remove(Enhance.LIFT_PREF)
            ui.commit()
            // written at once: the process ends right after
            getSharedPreferences("videocam", MODE_PRIVATE).edit().putString("last", cfg.toJson()).commit()
            startActivity(Intent.makeRestartActivityTask(componentName))
            Runtime.getRuntime().exit(0)
        }
    }

    private fun confirmReset() {
        if (!idle()) return
        choose("Reset everything? Settings, layout, presets, sound, imported LUT. Photos and videos are kept.",
            listOf("Cancel", "Reset and restart")) {
            if (it != 1) return@choose
            listOf("videocam", "iris_ui", "iris_audio", "onboarding").forEach { name ->
                getSharedPreferences(name, MODE_PRIVATE).edit().clear().commit()
            }
            filesDir.listFiles()?.forEach { f -> f.deleteRecursively() }
            cacheDir.listFiles()?.forEach { f -> f.deleteRecursively() }
            // end the process at once so nothing in memory is written back
            startActivity(Intent.makeRestartActivityTask(componentName))
            Runtime.getRuntime().exit(0)
        }
    }

    private fun showSettings() {
        Menu.show(this, "Settings", listOf(
            Menu.Section("Photo and video quality", listOf("JPEG quality", "Ultra HDR gain map", "Photo preview", "Video preview")),
            Menu.Section("Focus and exposure", listOf("Autofocus:", "Autofocus eye", "Highlight-weighted", "Anti-flicker", "ZSL")),
            Menu.Section("Lenses and zoom", listOf("Lens names and IDs", "2x method")),
            Menu.Section("Image processing", listOf("Portrait photo model", "Edge enhancement", "Contrast by lens", "Skin-tone", "Chromatic", "Auto LUT")),
            Menu.Section("Flash and double exposure", listOf("Flash brightness", "Double exposure opacity", "Double exposure blend")),
            Menu.Section("Screen and controls", listOf("Appearance", "Photo frame", "App UI", "1.4x button", "Histogram", "Load readout", "Haptic")),
            Menu.Section("Lighting tools", listOf("Screen Light", "Lighting conditions")),
            Menu.Section("Device", listOf("Performance", "Phone capabilities")),
            Menu.Section("Privacy", listOf("Location tag", "Privacy policy")),
            Menu.Section("Subtitles and voice", listOf("Speech", "Subtitles", "Voice commands")),
            Menu.Section("Focus", listOf("Smart focus pull settings")),
            Menu.Section("Fast moving objects", listOf("Fast moving", "Always open")),
            Menu.Section("Help and about", listOf("Settings guide", "Check for updates", "Credits")),
            Menu.Section("Reset", listOf("Reset photo", "Reset video", "Reset everything"))
        ), fullScreen = true, searchable = true, closesMenu = { it.startsWith("App UI") || it.startsWith("Appearance") }) {
            settingsItems() + listOf<Pair<String, () -> Unit>>(
                "Voice commands (“record video”): ${speechOn("voice_commands")}" to { toggleSpeech("voice_commands") },
                "Subtitles: ${if (speechOn("subtitles") == "On") "On · " + Speech.languageName(subtitleLanguage()) else "Off"}" to { showSubtitleSettings() },
                "Speech model: ${if (speechMaster()) "On" else "Off"}" to {
                    getSharedPreferences("iris_ui", MODE_PRIVATE).edit().putBoolean("speech_off", speechMaster()).apply()
                    startSpeech()
                    toast(if (speechMaster()) "Speech model on" else "Speech model off: nothing listens and its memory is freed")
                },
                "Speech downloads: ${Speech.storedMb(this)} MB" to { deleteSpeechModels() },
                "Smart focus pull settings: ${SmartFocus.MODES[cfg.smartFocus.coerceIn(0, 3)]}" to { showFocusPullSheet() },
                "Fast moving objects settings: ${cam.preMs() / 1000f} s look-back" to { showFastSheet() },
                "Always open with Fast moving objects on: ${if (fastAlways()) "On" else "Off"}" to {
                    getSharedPreferences("iris_ui", MODE_PRIVATE).edit().putBoolean("fast_always", !fastAlways()).apply()
                    if (fastAlways() && !cfg.fastMovingObjects && cam.manualSensor) setFast(true)
                },
                "Lens names and IDs…" to { if (idle()) LensManagerDialog.show(this) { old, new -> onLensesChanged(old, new) } },
                "Ultra HDR gain map: ${if (cam.gainMapOn) "On" else "Off"}" to {
                    if (Build.VERSION.SDK_INT < 34) toast("Ultra HDR needs Android 14 or later")
                    else if (idle()) {
                        val on = !cam.gainMapOn
                        getSharedPreferences("iris_ui", MODE_PRIVATE).edit().putBoolean("hdr_gain_map", on).apply()
                        refreshUi()
                        toast(if (on) "Ultra HDR gain map on" else "Ultra HDR gain map off")
                    }
                },
                "Privacy policy" to { AboutPages.privacy(this) },
                "Credits" to { AboutPages.credits(this) },
                "Flash brightness: ${getSharedPreferences("iris_ui", MODE_PRIVATE).getInt("flash_level", 100)}%" to {
                    val levels = listOf(25, 40, 50, 60, 70, 80, 90, 100)
                    if (cam.flashBrightnessAdjustable || cam.torchBrightnessAdjustable) choose("Flash and torch brightness", levels.map { "$it%" }) {
                        getSharedPreferences("iris_ui", MODE_PRIVATE).edit().putInt("flash_level", levels[it]).apply()
                        applyLive() // a lit torch changes straight away
                    } else toast("This phone's camera does not let apps change flash brightness, so the flash fires at 100%")
                },
                "Double exposure opacity: ${getSharedPreferences("iris_ui", MODE_PRIVATE).getInt("dx_alpha", 50)}%" to {
                    val levels = listOf(20, 30, 40, 50, 60, 70, 80)
                    choose("Opacity of the second photo", levels.map { "$it%" }) {
                        getSharedPreferences("iris_ui", MODE_PRIVATE).edit().putInt("dx_alpha", levels[it]).apply()
                    }
                },
                "Double exposure blend: ${ShotGuides.BLENDS[getSharedPreferences("iris_ui", MODE_PRIVATE).getInt("dx_blend", 0).coerceIn(0, ShotGuides.BLENDS.lastIndex)].first}" to {
                    choose("Blend type", ShotGuides.BLENDS.map { it.first }) {
                        getSharedPreferences("iris_ui", MODE_PRIVATE).edit().putInt("dx_blend", it).apply()
                    }
                },
                "Appearance" to { Themes.show(this) },
                "Photo frame…" to { PhotoFrame.show(this) },
                "Reset video settings" to { confirmModeReset(true) },
                "Reset photo settings" to { confirmModeReset(false) },
                "Reset everything to defaults" to { confirmReset() }
            )
        }
    }

    private fun showCalibration() {
        val lenses = cam.cameraIds.filter { it != LensStore.all }.ifEmpty { cam.cameraIds }
        startActivity(Intent(this, WhiteBalanceActivity::class.java).putExtra("lenses", lenses.toTypedArray()))
    }

    private var chatUnread = 0
    private var chatBubble: TextView? = null
    private val chatSheet by lazy { ChatSheet(this, "Camera") { ChatLog.add("Camera", it) } }

    fun openChat() {
        chatUnread = 0
        chatSheet.show(ChatLog.lines)
        updateChatBubble()
    }

    private fun updateChatBubble() {
        val wanted = monitor != null || btStream != null || chatUnread > 0
        var b = chatBubble
        if (b == null) {
            if (!wanted) return
            b = Ui.text(this, "", 13f, Ui.ON_ACCENT, bold = true).apply {
                setPadding(Ui.dp(context, 14), Ui.dp(context, 9), Ui.dp(context, 14), Ui.dp(context, 9))
                background = Ui.surface(context, Ui.ACCENT, 20f)
                setOnClickListener { openChat() }
                Ui.pressFx(this)
            }
            root.addView(b, FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.CENTER_VERTICAL).apply { marginStart = Ui.dp(this@MainActivity, 10) })
            chatBubble = b
        }
        b.text = Ui.iconText(this, R.drawable.ic_ui_chat, if (chatUnread > 0) "$chatUnread" else "", 18, Ui.ON_ACCENT)
        b.contentDescription = "Crew chat"
        b.visibility = if (wanted) View.VISIBLE else View.GONE
        b.bringToFront()
    }

    private fun onChatLine(line: ChatLog.Line) {
        if (chatSheet.isOpen) { chatSheet.update(ChatLog.lines); return }
        if (line.from == "Camera") return
        chatUnread++
        updateChatBubble()
        chatBubble?.apply {
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            scaleX = 1.35f; scaleY = 1.35f
            animate().scaleX(1f).scaleY(1f).setDuration(300).setInterpolator(Spring.BOUNCY).start()
        }
        toast("${line.from}: ${line.text}")
    }

    private var wbReminded = false

    private fun showToolsMenu() {
        Menu.show(this, "Tools", listOf(
            Menu.Section("Open", listOf("Settings", "Sound studio", "Edit layout")),
            Menu.Section("Capture", listOf("Smart file naming", "Super steady:", "Super steady direction", "HDR frames", "Shadow lift", "Dolly zoom", "Gentle exposure")),
            Menu.Section("Colour", listOf("Auto white balance", "Calibrate White Balance", "Highlight roll-off", "Purkinje")),
            Menu.Section("Device", listOf("Monitoring"))
        ), fullScreen = false, searchable = false,
            closesMenu = { l -> listOf("Edit layout", "Dolly zoom box").any { l == it || l.startsWith("$it:") } }) { toolsItems() }
    }

    private fun showImageMenu() {
        Menu.show(this, "Image", listOf(
            Menu.Section("Noise reduction", listOf("Noise")),
            Menu.Section("Colour and tone", listOf("Colours", "Video saturation", "Contrast by lens")),
            Menu.Section("Exposure", listOf("Metering", "Shutter angle", "Anti-flicker", "Fast moving")),
            Menu.Section("Detail and stability", listOf("Stabilization", "Video stabilization", "Edge", "Chromatic")),
            Menu.Section("Sensor", listOf("Sensor")),
            Menu.Section("Portrait", listOf("Portrait"))
        ), fullScreen = false, searchable = false, closesMenu = { it.startsWith("Sensor") }) { imageItems().filterNot { inSettings(it.first) } }
    }

    private fun eyeQuality() = getSharedPreferences("iris_ui", MODE_PRIVATE).getInt("eye_q", 2).coerceIn(0, 3)
    private var eyePoint = floatArrayOf(0.5f, 0.38f)
    private fun portraitEye() = getSharedPreferences("iris_ui", MODE_PRIVATE).getBoolean("portrait_eye", false)

    private fun toolsItems(): List<Pair<String, () -> Unit>> = listOf<Pair<String, () -> Unit>>(
        "Settings" to { showSettings() },
        "Sound studio" to { openSoundStudio() }
    ) + forMode(toolsItemsAll()).filter { (cfg.mode == 1 || !it.first.startsWith("Shadow lift")) && !inSettings(it.first) }

    private fun toolsItemsAll() = toolsItemsRaw().filterNot { it.first.startsWith("Super steady") || (cfg.mode == 1 && it.first.startsWith("Gentle exposure")) } +
        shotGuides.menu { title, labels, pick -> choose(title, labels, pick) }

    private fun toolsItemsRaw(): List<Pair<String, () -> Unit>> = listOf(
        "Super steady: ${if (!cfg.superSteady) "Off" else if (cfg.superSteadyHeavy) "Heavy" else "Subtle"}" to { pickSuperSteady() },
        "Super steady direction: ${if (cfg.superSteadyInvert) "Inverted" else "Normal"}" to {
            cfg.superSteadyInvert = !cfg.superSteadyInvert
            cfgDirty = true
            store.save("last", cfg)
            toast(if (cfg.superSteadyInvert) "Super steady correction inverted" else "Super steady correction normal")
        },
        "Portrait photo model: ${when (cfg.portraitPhotoModel) { 1 -> "MODNet"; else -> "Basic" }}" to {
            choose("Portrait photo model", listOf("Basic (ML Kit)", "MODNet · soft alpha matte (LiteRT)")) {
                if (it == 1 && !AiModels.hasModnet()) toast("MODNet model file missing from the app; using Basic")
                cfg.portraitPhotoModel = it
                cfgDirty = true
                store.save("last", cfg)
            }
        },
        "Shadow lift (Zero-DCE): ${getSharedPreferences("iris_ui", MODE_PRIVATE).getInt("zerodce4", ZeroDce.DEFAULT_PCT).let { v -> if (cfg.photoFormat == 2) v else 0 }.let { if (it == 0) "Off" else "$it%" }}" to {
            val levels = listOf(0, 15, 20, 25, 30, 35, 45)
            if (!ZeroDce.available()) toast("Add models/zerodce_512_fp16.tflite to use shadow lift")
            else choose("Shadow lift after HDR: how much of the AI-suggested brightening of dark areas is applied", levels.map {
                when (it) { 0 -> "Off"; 15 -> "15% · very subtle"; 25 -> "25% · natural"; ZeroDce.DEFAULT_PCT -> "$it% · recommended"; 35 -> "35% · strong"; 45 -> "45% · very strong (can look flat)"; else -> "$it%" }
            }) {
                getSharedPreferences("iris_ui", MODE_PRIVATE).edit().putInt("zerodce4", levels[it]).putInt("zerodce_pick", levels[it]).apply()
            }
        },
        "HDR frames: ${cfg.hdrFrames}" to {
            choose("HDR frames (Mertens)", listOf("2 frames (-0.8, 0 EV)", "3 frames (-0.9, 0, +0.7 EV)")) {
                cfg.hdrFrames = it + 2
                cfgDirty = true
                store.save("last", cfg)
            }
        },
        "App UI…" to { showAppUiDialog() },
        "Highlight roll-off: ${ToneFx.ROLL_NAMES[cfg.highlightRollOff.coerceIn(0, 2)]}" to {
            choose("Highlight roll-off (before the LUT)", ToneFx.ROLL_NAMES) { cfg.highlightRollOff = it; cfgDirty = true; store.save("last", cfg); streamChanged() }
        },
        "Skin-tone protection: ${ToneFx.SKIN_NAMES[cfg.skinLock.coerceIn(0, 3)]}" to {
            choose("Skin-tone protection (hue lock)", ToneFx.SKIN_NAMES) { cfg.skinLock = it; cfgDirty = true; store.save("last", cfg); streamChanged() }
        },
        "Purkinje shift: ${ToneFx.PURK_NAMES[cfg.purkinje.coerceIn(0, 3)]}" to {
            choose("Purkinje shift (low-light colour)", ToneFx.PURK_NAMES) { cfg.purkinje = it; cfgDirty = true; store.save("last", cfg); streamChanged() }
        },
        "Performance: ${if (Perf.cores == 0) "Auto" else "${Perf.cores} of ${Perf.total()} cores"}…" to { showPerformanceDialog() },
        "Colour enhance: ${Enhance.label(cfg.enhanceMode)}…" to { showEnhanceDialog() },
        "Upscale photos: ${if (cfg.upscale) "${cfg.upscaleMp} MP" else "Off"}…" to { showUpscaleDialog() },
        "Location tag: ${if (locationOn()) "On" else "Off"}" to { toggleLocation() },
        "Auto LUT strength: ${if (cfg.autoLut) "On" else "Off"}" to {
            cfg.autoLut = !cfg.autoLut
            cfgDirty = true
            applyBwLook()
            toast(if (cfg.autoLut) "LUT strength follows the scene" else "LUT strength stays at the slider value")
        },
        "Photo preview: ${cfg.previewPhotoP}p" to { pickPreview(true) },
        "Video preview: ${cfg.previewP}p" to { pickPreview(false) },
        "2x method: ${if (cfg.zoomMethod == 0) "Zoom ratio" else "Crop region"}" to {
            cfg.zoomMethod = 1 - cfg.zoomMethod
            applyLive()
        },
        "ZSL (zero shutter lag): ${if (cfg.zsl) "On" else "Off"}" to {
            cfg.zsl = !cfg.zsl
            cfgDirty = true
            applyLive()
            toast(
                if (cfg.zsl) "ZSL on: photos use the frames the camera already buffered, so the shutter feels instant"
                else "ZSL off: each photo is exposed fresh when you press the shutter"
            )
        },
        "Autofocus eye quality: ${if (cfg.mode == 1 && cfg.fastMovingObjects) "Excellent (Fast moving objects)" else listOf("Low", "Medium", "High", "Excellent")[eyeQuality()]}" to {
            choose("Eye autofocus quality", listOf("Low", "Medium", "High", "Excellent")) {
                getSharedPreferences("iris_ui", MODE_PRIVATE).edit().putInt("eye_q", it).apply()
            }
        },
        "Autofocus: ${if (cfg.afFast) "Fast" else "Smooth"}" to {
            cfg.afFast = !cfg.afFast
            applyLive()
        },
        (if (monitor != null || btStream != null) "Monitoring: Active" else "Monitoring") to { showMonitoringMenu() },
        "Settings guide" to { SettingsGuide.show(this) },
        "Screen Light" to {
            if (cam.recording || cam.busy) toast("Finish recording or saving first")
            else startActivity(Intent(this, LightActivity::class.java))
        }, "Lighting conditions…" to {
            if (cam.recording || cam.busy) toast("Finish recording or saving first")
            else LightingPicker.show(this, -1) { mode ->
                startActivity(Intent(this, LightActivity::class.java).putExtra(LightActivity.EXTRA_MODE, mode))
            }
        },
        "Auto white balance: ${if (WbStore.auto(this)) "On" else "Off"}" to {
            val on = !WbStore.auto(this)
            WbStore.setAuto(this, on)
            cam.updateRepeating()
            refreshUi()
            if (!on && WbStore.ageDays(this) == null) toast("Now open Calibrate White Balance")
        },
        "Calibrate White Balance" to { if (idle()) showCalibration() },
        "Smart file naming: ${if (SmartName.on(this)) "On" else "Off"}" to {
            val on = !SmartName.on(this)
            SmartName.set(this, on)
            if (on && checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 2)
            SmartName.refreshPlace(this)
            toast(if (on) "Files are now named by date, place and mode" else "Smart file naming off")
        },
        "Dolly zoom box: ${if (dollyOn()) "On" else "Off"}" to {
            if (cfg.mode != 0) {
                toast("Dolly zoom is for video")
            } else {
                getSharedPreferences("iris_ui", MODE_PRIVATE).edit().putBoolean("dolly_box", !dollyOn()).apply()
                zoomLinked = false // focus stays on autofocus
                refreshUi()
                toast(if (dollyOn()) "Dolly zoom box on screen: set A and B, then run" else "Dolly zoom box hidden")
            }
        },
        "Gentle exposure shift: ${if (cfg.gentleExposure) "On" else "Off"}" to {
            if (cfg.gentleExposure) {
                cfg.gentleExposure = false
                cfgDirty = true
                applyLive()
                toast("Exposure changes jump as before")
            } else choose("Choose your mains frequency to turn on Gentle exposure shift", listOf("50 Hz (India, Europe)", "60 Hz (Americas)")) {
                cfg.antiband = it + 1
                cfg.gentleExposure = true
                cfgDirty = true
                applyLive()
                toast("Gentle exposure shift on, locked to ${ANTIBAND[cfg.antiband]}")
            }
        },
        "Histogram: ${if (histogramOn()) "On" else "Off"}" to {
            val on = !histogramOn()
            getSharedPreferences("iris_ui", MODE_PRIVATE).edit().putBoolean("histogram", on).apply()
            histView.visibility = if (on) View.VISIBLE else View.GONE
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
        "1.4x button: ${if (quick14()) "On" else "Off"}" to {
            getSharedPreferences("iris_ui", MODE_PRIVATE).edit().putBoolean("btn14x", !quick14()).apply()
            refreshUi()
        },
        "Load readout (CPU/GPU/RAM): ${if (statsOn()) "On" else "Off"}" to {
            showLoadReadout()
        },
        "Edit layout" to { setEditing(true) },
        "Phone capabilities" to { showCapabilities() },
        "Check for updates" to { if (idle()) Updater.check(this) }
    )

    // ---------- refresh ----------

    fun refreshUi() {
        if (::root.isInitialized && cfg.mode != lastLayoutMode) {
            lastLayoutMode = cfg.mode
            root.postDelayed({ reapplyUnsavedDefaults() }, 150L)
        }
        val photo = cfg.mode == 1
        formatChip.text = "FORMAT ▾"
        setActive(formatChip, false)
        setActive(imageChip, cfg.sensorOutput || (cfg.mode == 0 && cfg.portraitVideo))
        setActive(filtersChip, cfg.filterId != 0)
        setActive(logChip, cfg.logId > 0)
        updateAudioAlert()
        setActive(gridChip, cfg.grid != 0)
        setActive(toolsChip, false)
        modeChip.contentDescription = if (photo) "Switch to video mode" else "Switch to photo mode"
        (modeChip as ModeSwitch).setPhoto(photo)
        val pullVis = if (photo || !dollyOn()) View.GONE else View.VISIBLE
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
        tTorch.text = if (flashBlocked) "N/A" else if (photo) arrayOf("OFF", "ON", "AUTO")[cfg.flashMode.coerceIn(0, 2)] else ""
        tTorch.text = iconText(R.drawable.ic_flash, tTorch.text.toString())
        aeButton.setColorFilter(if (cam.aeLock) Ui.TERTIARY else Color.WHITE)
        tTorch.alpha = if (flashBlocked) 0.45f else 1f
        ((tFast.parent as? View)?.takeIf { it !== (tTorch.parent) } ?: tFast).visibility = if (photo) View.VISIBLE else View.GONE
        setActive(tFast, cfg.fastMovingObjects)
        tFast.text = iconText(R.drawable.ic_fast, "")
        ((tHdr.parent as? View) ?: tHdr).visibility = if (photo) View.VISIBLE else View.GONE
        setActive(tHdr, cfg.photoFormat == 2 && cam.effMode() == 2)
        tHdr.alpha = if (cfg.photoFormat == 2 && cam.effMode() != 2) 0.55f else 1f
        setActive(tPreview, cfg.exactPreview)
        ((tRaw.parent as? View) ?: tRaw).visibility = if (photo) View.VISIBLE else View.GONE
        tRaw.text = if (cfg.photoFormat == 1) "RAW" else "JPEG"
        setActive(tRaw, cfg.photoFormat == 1)
        ((tPreview.parent as? View) ?: tPreview).visibility = if (photo) View.GONE else View.VISIBLE // no PREVIEW button in photo mode
        if (photo && cfg.exactPreview) { cfg.exactPreview = false; cam.grade.exact = false; cam.grade.pStrength = 0f }
        tTorch.textSize = if (photo) 11f else 18f
        setRecLook(cam.recording)

        t2x.text = if (quick14()) "1.4x" else "2x"
        setActive(t2x, if (quick14()) (q14Active() || masterActive()) else cam.zoom >= 1.9f)
        (tLut.parent as? View)?.visibility = View.VISIBLE
        setActive(tLut, cfg.filterId != 0 && (photo || lutPreviewOn))
        tLut.alpha = if (cfg.filterId == 0) 0.55f else 1f
        setActive(tPortrait, if (photo) cfg.portraitPhotoModeEnabled else cfg.portraitVideo)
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

        afChip.text = if (cam.manualFocus) "MF" else "AF"
        setActive(afChip, !cam.manualFocus)
        (lockChip.parent as? View)?.visibility = if (cam.manualFocus) View.GONE else View.VISIBLE
        if (::histView.isInitialized) histView.visibility = if (histogramOn() && !(cfg.mode == 0 && cam.portraitHeavy())) View.VISIBLE else View.GONE
        lockChip.text = if (cam.afLocked) "LOCKED" else "LOCK"
        setActive(lockChip, cam.afLocked)
        rackChip.text = if (rackToB) "RACK A\u2192B" else "RACK B\u2192A"
        setActive(rackChip, false)
        rackTimeChip.text = "${rackSeconds}s"
        setActive(rackTimeChip, false)
        val lensKnown = cam.loadedLensId == cfg.cameraId
        slider.isEnabled = !lensKnown || cam.minFocusDiopters > 0f
        slider.alpha = if (slider.isEnabled) 1f else 0.4f
        if (!slider.isEnabled && fixedToldFor != cfg.cameraId) {
            fixedToldFor = cfg.cameraId
            toast("Android reports no focus control for this lens, so the slider is off")
        }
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
            if (WbStore.active(this, cfg.cameraId)) "WB CAL" else if (cam.awbLock || cam.awbHeld) "AWB LOCK" else null
        ).joinToString("   ")

        grid.grid = cfg.grid
        applyHiddenUi()
        grid.ratio = cam.effRatio()
        grid.flip = cfg.gridFlip
        val showFalse = falseOn && !cam.recording
        val gpuPreview = cam.previewGlActive
        // GPU preview: peaking and false colour are drawn by the shader. Otherwise the CPU overlays are used.
        cam.grade.peak = cfg.peak.coerceIn(0, 3)
        cam.grade.falseColor = showFalse
        cam.grade.zebra = if (cfg.zebra > 0) minOf(cfg.zebra / 100f, 0.995f) else 0f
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
    }

    private fun refreshReadouts() {
        updateModeTabs()
        val manual = manualExposureActive()
        val modeLabel = if (cfg.mode == 1) photoExposureModeLabel() else if (manual) "MANUAL" else "AUTO"
        setT(rMode.value, modeLabel)
        setC(rMode.value, if (modeLabel == "AUTO") Color.WHITE else AMBER)
        val iso = if (manual) cfg.iso else cam.liveIso
        setT(rIso.value, if (iso > 0) "$iso" else "--")
        setC(rIso.value, if (manual) AMBER else Color.WHITE)
        val sd = if (manual) cfg.shownShutterDenom() else cam.liveShutterDenom
        setT(rShutter.value, if (sd > 0) "1/$sd" else "--")
        setC(rShutter.value, if (manual) AMBER else Color.WHITE)
        setT(rEv.value, if (manual) "--" else "%+.1f".format(cfg.ev * cam.evStepEv))
        setT(rAe.value, if (cam.aeLock) "LOCK" else "OFF")
        setC(rAe.value, if (cam.aeLock) Ui.TERTIARY else Color.WHITE)
        updateChatBubble()
        setT(rWb.value, if (WbStore.active(this, cfg.cameraId)) "CAL" else if (cam.awbLock || cam.awbHeld) "LOCK" else "AUTO")
        setC(rWb.value, if (WbStore.active(this, cfg.cameraId) || cam.awbLock || cam.awbHeld) AMBER else Color.WHITE)
        val shownIso = if (manual) cfg.iso else cam.liveIso
        val shownShutter = if (manual) cfg.shownShutterDenom() else cam.liveShutterDenom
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
                    listOf(100f, 200f, 400f, 800f, 1600f, 3200f, 6400f, 12800f)
                ) { if (it >= 1000f) "${(it / 100).toInt() / 10f}".removeSuffix(".0") + "k" else "${it.toInt()}" }
            } else {
                expSlider.configureWheel(-8f, 8f) // spinning wheel, -8 to +8 EV
            }
        }
        expSlider.setZoomSilently(if (manual) cfg.iso.toFloat() else cfg.ev * cam.evStepEv + cfg.evExtra)
    }

    private fun refreshZoomSlider() {
        // The visible zoom control is deliberately limited to the requested 1×–7× range.
        val minZoom = cam.zoomLo()
        val maxZoom = cam.zoomHi().coerceAtLeast(1f).coerceAtMost(10f)
        zoomSlider.configure(
            minZoom, maxZoom, true, listOf(0.5f, 1f, 2f, 3f, 5f, 7f, 10f).filter { it >= minZoom - 0.01f && it <= maxZoom + 0.01f }
        ) { fmtZoom(it) }
        zoomSlider.setZoomSilently(cam.zoom.coerceIn(minZoom, maxZoom))
    }

    private fun lensIdForLabel(label: String): String = when (label) {
        "1×" -> LensStore.main
        "2.7×" -> LensStore.tele
        "0.7×" -> LensStore.wide
        else -> ""
    }

    private fun currentLensLabel(): String = when (cfg.cameraId) {
        LensStore.tele -> "2.7×"
        LensStore.wide -> "0.7×"
        else -> "1×"
    }

    /** Cycle 1× main → 0.7× ultrawide → 2.7× telephoto, skipping unavailable IDs. */
    private fun cyclePhysicalLens() {
        val order = listOf(LensStore.main, LensStore.wide, LensStore.tele).filter { it in cam.cameraIds }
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
        val isCycleLens = cfg.cameraId == LensStore.main || cfg.cameraId == LensStore.wide || cfg.cameraId == LensStore.tele
        lensSelectorChip.visibility = if (isCycleLens) View.VISIBLE else View.GONE
        if (!isCycleLens) return
        lensSelectorChip.text = currentLensLabel()
        lensSelectorChip.contentDescription = "Current lens " + currentLensLabel() + ". Tap to switch lenses."
    }

    /** Sensor width over focal length: larger means a wider view. */
    private fun viewWidth(id: String): Float = runCatching {
        val c = getSystemService(android.hardware.camera2.CameraManager::class.java).getCameraCharacteristics(id)
        c.get(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)!!.width /
            c.get(android.hardware.camera2.CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)!![0]
    }.getOrDefault(1f)

    private fun switchLens(id: String) {
        if (!idle() || id !in cam.cameraIds || cfg.cameraId == id) return
        smoothSwitch("Switching lens", if (viewWidth(id) < viewWidth(cfg.cameraId)) 0.86f else 1.16f) { applyLens(id) }
    }

    private fun applyLens(id: String) {
        saveActiveLensRgb()
        cfg.cameraId = id
        activeCalibrationLensId = if (id == LensStore.all) null else id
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

    fun idle(): Boolean {
        if (swap != null) return false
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

    fun applyLive() {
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
        // 4K, 3K, 1440p, 1080p and 720p. A size the camera lists is recorded natively; 3K and 1440p fall back to
        // being rendered by the GPU from the next larger camera size when the camera doesn't list them.
        val preferred = listOf(2160, 1728, 1440, 1080, 720)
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
        val uhd = available.firstOrNull { it.height == 2160 }
        val all = choices.toMutableList()
        if (uhd != null && available.any { it.height == 1080 }) {
            val at = all.indexOfFirst { it.source.height == 1080 && it.outH == 0 }
            all.add(if (at >= 0) at else all.size, ResChoice(uhd, 1080, "1080p  (1920\u00D71080)  \u00B7 rendered from 4K, sharper"))
        }
        val qhd = all.indexOfFirst { (it.outH == 0 && it.source.height == 1440) || it.outH == 1440 }
        if (uhd != null && qhd >= 0 && all.none { it.outH == 1440 && it.source.height == 2160 }) {
            // listed after the default (native or from 1836p), which stays as it was
            all.add(qhd + 1, ResChoice(uhd, 1440, "1440p  (2560\u00D71440)  \u00B7 rendered from 4K, sharper"))
        }
        if (all.isEmpty()) return
        val og = cam.openGateSize
        val extra = listOf(if (og != null) "Open gate ${og.width}x${og.height} (4:3, no looks)" else "Open gate (not detected on this lens)")
        choose("Resolution", extra + all.map { it.label }) { picked ->
            if (picked == 0 && og == null) {
                val back = uhd ?: available.first()
                cfg.openGate = false; cfg.outH = 0
                cfg.width = back.width; cfg.height = back.height
                toast("Open gate isn't available on this lens: using ${heightLabel(back.height)}")
                streamChanged()
                return@choose
            }
            if (og != null && picked == 0) {
                cfg.openGate = true; cfg.filterId = 0; cfg.outH = 0
                cfg.width = og.width; cfg.height = og.height
                if (cfg.fps > 30) cfg.fps = 30
                streamChanged()
                return@choose
            }
            cfg.openGate = false
            val c = all[picked - extra.size]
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

    private fun releaseModeSwitch() {
        val s = modeChip as? ModeSwitch ?: return
        if (!s.hold) return
        s.hold = false
        refreshUi()
    }

    private fun switchMode() {
        if (!idle()) return
        cancelCountdown()
        smoothSwitch(if (cfg.mode == 0) "Photo" else "Video", 1.16f) { applyModeSwitch() }
    }

    private fun applyModeSwitch() {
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
        if (cfg.flashMode != 0 && cfg.photoFormat >= 2) toast("HDR with flash: the flash fires once for every HDR frame")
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
        val prefs = getSharedPreferences("iris_ui", MODE_PRIVATE)
        val eight = if (s[0].width.toLong() * s[0].height > 9_000_000L)
            listOf("8 MP  \u00B7 rendered from %.0f MP, cleaner".format(s[0].width * s[0].height / 1e6)) else emptyList()
        choose(
            "Photo size",
            eight + s.map {
                val big = it.width.toLong() * it.height > cam.lensSafeArea
                "%.2f MP  (%d\u00D7%d)%s".format(it.width * it.height / 1e6, it.width, it.height, if (big) "  \u00B7 main lens only" else "")
            }
        ) { picked ->
            val it = if (picked < eight.size) 0 else picked - eight.size
            prefs.edit().putBoolean("photo8", picked < eight.size).apply()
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
            if (cfg.scene != 0 && cfg.fastMovingObjects) {
                cfg.fastMovingObjects = false
                toast("Fast Moving Objects turned off for this scene mode")
            }
            streamChanged()
        }
    }

    /** The capture choices live in the format panel now (HDR chip long press, menu entry). */
    private fun pickCaptureMode() {
        if (!idle()) return
        showFormatPanel()
    }

    private fun fileTypeName() = if (cfg.photoFormat != 1) "JPEG" else if (cfg.saveDng) "JPEG+RAW" else "RAW"

    /** Restarts the photo stream after a format change (RAW and JPEG use different camera outputs). */
    private fun photoFormatChanged() {
        cfg.photoW = 0
        cfg.photoH = 0
        cfgDirty = true
        streamChanged()
    }

    /** HDR off through the same switch the chip uses, so shadow lift follows. */
    private fun dropHdr() {
        if (cfg.photoFormat != 2) return
        cfg.photoFormat = 0
        getSharedPreferences("iris_ui", MODE_PRIVATE).edit().putInt("zerodce4", 0).apply()
    }

    /** The drawer's JPEG <-> RAW switch: RAW saves the DNG alone. */
    private fun toggleRaw() {
        if (!idle()) return
        if (cfg.photoFormat == 1) cfg.photoFormat = 0
        else {
            if (!cam.rawAvail) { toast("This lens has no RAW"); return }
            dropHdr()
            cfg.photoFormat = 1
            cfg.saveDng = false
            cfg.scene = 0
        }
        photoFormatChanged()
        refreshUi()
        toast(if (cfg.photoFormat == 1) "RAW (DNG)" else "JPEG")
    }

    private fun settingBox() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), dp(4)) }

    private fun settingNote(t: String) = Ui.text(this, t, 12f, Ui.MUTED, lineSpacing = 1.2f).apply { setPadding(dp(2), dp(8), dp(2), 0) }

    /** Title on the left, live value on the right, themed slider below. */
    private fun settingSlider(title: String, lo: Int, hi: Int, value: Int, show: (Int) -> String, changed: (Int) -> Unit): LinearLayout {
        val number = Ui.text(this, show(value), 13f, Ui.ACCENT, bold = true)
        val head = LinearLayout(this).apply {
            addView(Ui.text(this@MainActivity, title, 13f, Ui.TEXT), LinearLayout.LayoutParams(0, WRAP, 1f))
            addView(number)
        }
        val bar = SeekBar(this).apply {
            max = hi - lo
            progress = value - lo
            splitTrack = false
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(b: SeekBar?, v: Int, fromUser: Boolean) {
                    number.text = show(v + lo)
                    if (fromUser) changed(v + lo)
                }
                override fun onStartTrackingTouch(b: SeekBar?) {}
                override fun onStopTrackingTouch(b: SeekBar?) {}
            })
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(12), dp(2), 0)
            addView(head)
            addView(bar, LinearLayout.LayoutParams(MATCH, dp(36)))
        }
    }

    private fun showSettingDialog(title: String, box: LinearLayout) {
        val scroll = android.widget.ScrollView(this).apply { addView(box) }
        MaterialAlertDialogBuilder(this).setTitle(title).setView(scroll).setPositiveButton("Done", null)
            .setOnDismissListener { cfgDirty = true; store.save("last", cfg); refreshUi() }
            .show().also { Ui.sheet(it) }
    }

    private fun showEnhanceDialog() {
        val box = settingBox()
        val modes = listOf(Enhance.OFF, Enhance.PRO)
        val about = listOf("Photos are saved as captured", "Two passes: recovers shadows, then adds rich colour and protects skin tones")
        val cards = ArrayList<LinearLayout>()
        val controls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun paint() {
            cards.forEachIndexed { i, card ->
                val on = modes[i] == cfg.enhanceMode
                card.background = Ui.surface(this, Ui.TILE, 18f, if (on) Ui.ACCENT else Ui.STROKE)
                (card.getChildAt(0) as TextView).setTextColor(if (on) Ui.ACCENT else Ui.TEXT)
                card.isSelected = on
            }
            controls.visibility = if (cfg.enhanceMode == Enhance.OFF) View.GONE else View.VISIBLE
        }
        modes.forEachIndexed { i, mode ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(12), dp(16), dp(12))
                addView(Ui.text(this@MainActivity, Enhance.label(mode), 15f, Ui.TEXT, bold = true))
                addView(Ui.text(this@MainActivity, about[i], 12f, Ui.MUTED).apply { setPadding(0, dp(2), 0, 0) })
                setOnClickListener {
                    cfg.enhanceMode = mode
                    paint()
                }
            }
            Ui.pressFx(card)
            cards.add(card)
            box.addView(card, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
        }
        val ui = getSharedPreferences("iris_ui", MODE_PRIVATE)
        val presets = LinearLayout(this)
        val sliders = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun fillSliders() {
            sliders.removeAllViews()
            sliders.addView(settingSlider("Strength", 10, 100, cfg.enhanceStrength, { "$it%" }) { cfg.enhanceStrength = it })
            sliders.addView(settingSlider("Shadow lifting", 0, 100, ui.getInt(Enhance.LIFT_PREF, Enhance.LIFT_DEFAULT), { "$it%" }) {
                ui.edit().putInt(Enhance.LIFT_PREF, it).apply()
            })
        }
        listOf(Triple("Gentle", 40, 10), Triple("Balanced", 70, Enhance.LIFT_DEFAULT), Triple("Rich", 100, 30)).forEach { (name, strength, lift) ->
            presets.addView(Ui.text(this, name, 14f, Ui.TEXT, bold = true).apply {
                gravity = Gravity.CENTER
                minimumHeight = dp(44)
                background = Ui.surface(this@MainActivity, Ui.TILE, 20f, Ui.STROKE)
                setOnClickListener {
                    cfg.enhanceStrength = strength
                    cfgDirty = true
                    ui.edit().putInt(Enhance.LIFT_PREF, lift).apply()
                    fillSliders()
                    Ui.stagger(sliders)
                }
                Ui.pressFx(this)
            }, LinearLayout.LayoutParams(0, WRAP, 1f).apply { setMargins(dp(3), dp(10), dp(3), dp(4)) })
        }
        fillSliders()
        controls.addView(presets)
        controls.addView(sliders)
        box.addView(controls)
        box.addView(settingNote("Applies to saved photos only."))
        paint()
        Ui.stagger(box)
        showSettingDialog("Colour enhance", box)
    }

    /** Slider: Off, then 16 to 36 MP in steps of 4. */
    private fun showUpscaleDialog() {
        val box = settingBox()
        val big = Ui.text(this, "", 30f, Ui.TEXT, bold = true)
        val size = Ui.text(this, "", 12f, Ui.MUTED)
        fun step() = if (cfg.upscale) ((cfg.upscaleMp - 12) / 4).coerceIn(1, 6) else 0
        fun paint() {
            big.text = if (cfg.upscale) "${cfg.upscaleMp} MP" else "Off"
            val wide = Math.sqrt(cfg.upscaleMp * 1e6 * 4 / 3).toInt()
            size.text = if (cfg.upscale) "About $wide × ${wide * 3 / 4} at 4:3" else "Photos keep their captured size"
        }
        box.addView(big)
        box.addView(size)
        box.addView(settingSlider("Output size", 0, 6, step(), { if (it == 0) "Off" else "${12 + it * 4} MP" }) {
            cfg.upscale = it > 0
            if (it > 0) cfg.upscaleMp = 12 + it * 4
            paint()
        })
        box.addView(settingNote("Bigger sizes make larger files and save more slowly. Upscaling sharpens edges; it cannot add real detail."))
        paint()
        showSettingDialog("Upscale photos", box)
    }

    private fun pickFileType() {
        if (!idle()) return
        val types = listOf("JPEG", "RAW (DNG only)", "JPEG + RAW")
        choose("File type", types) {
            if (it == 0) {
                if (cfg.photoFormat == 1) cfg.photoFormat = 0
            } else {
                if (!cam.rawAvail) { toast("This lens has no RAW"); return@choose }
                dropHdr()
                cfg.photoFormat = 1
                cfg.saveDng = it == 2
                cfg.scene = 0
            }
            photoFormatChanged()
        }
    }

    private fun toggleP3() {
        if (!idle()) return
        if (!cfg.photoP3) {
            if (!cam.rawAvail) { toast("Display P3 needs a lens with RAW"); return }
            cfg.photoFormat = 0 // native Ultra HDR is sRGB only
            cfg.scene = 0
        }
        cfg.photoP3 = !cfg.photoP3
        photoFormatChanged()
    }

    private fun toggleUltraHdr() {
        if (!idle()) return
        if (cfg.photoFormat == 3) cfg.photoFormat = 0
        else {
            if (cfg.fastMovingObjects) { toast("HDR is off while Fast moving objects is on"); return }
            cfg.photoFormat = 3
            cfg.photoP3 = false
            cfg.scene = 0
        }
        photoFormatChanged()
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
            .show().also { Ui.sheet(it) }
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
            choose("Bitrate mode", listOf("VBR (default, best quality per size)", "CBR (constant, for streaming/editing)", "CQ (constant quality, big files)")) { m ->
                cfg.encMode = m
                streamChanged()
            }
        }
    }

    private fun openSoundStudio() {
        if (!idle()) return
        SoundStudio.show(this) {
            val mic = cam.mics().firstOrNull { it.id == cfg.micId }?.let { cam.micLabel(it) } ?: if (cfg.micId == NO_MIC) "None" else "Auto"
            listOf<Pair<String, () -> Unit>>(
                "Audio input: $mic" to { pickMic() },
                "Audio source: ${AUDIO[cfg.audioSource.coerceIn(0, 2)]}" to { pickAudio() },
                "Channels: ${if (SoundStudio.stereo) "Stereo" else "Mono"}" to {
                    if (idle()) {
                        SoundStudio.setStereo(this, !SoundStudio.stereo)
                        tap?.stop()
                        streamChanged()
                        updateAudioTap()
                        toast(if (SoundStudio.stereo) "Stereo recording on" else "Mono recording")
                    }
                }
            )
        }
    }

    /** Video screen warning when the next clip would have no sound. */
    private fun updateAudioAlert() {
        if (!::audioAlert.isInitialized) return
        val why = when {
            lowStorage -> "STORAGE LOW: STOPS AT 700 MB"
            cfg.mode != 0 -> null
            silentMic -> "NO SOUND FROM THE MICROPHONE"
            cfg.micId == NO_MIC -> "NO AUDIO INPUT SELECTED"
            cfg.fps > 60 -> "NO SOUND AT ${cfg.fps} FPS"
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED -> "MICROPHONE PERMISSION IS OFF"
            cam.mics().isEmpty() -> "NO MICROPHONE FOUND"
            else -> null
        }
        audioAlert.visibility = if (why == null) View.GONE else View.VISIBLE
        audioAlert.text = Ui.iconText(this, R.drawable.ic_ui_warning, why.orEmpty(), 16, audioAlert.currentTextColor)
    }

    private fun pickAudio() {
        if (!idle()) return
        choose("Audio source", AUDIO) {
            cfg.audioSource = it
            cfgDirty = true
            tap?.stop()
            streamChanged()
            updateAudioTap()
        }
    }

    private fun pickPreview(photo: Boolean) {
        if (!idle()) return
        val sizes = listOf(240, 360, 480, 540, 720, 1080)
        choose(if (photo) "Photo preview quality (default 720p)" else "Video preview quality (default 540p)",
            listOf("240p (lightest)", "360p", "480p", "540p", "720p", "1080p")) {
            if (photo) cfg.previewPhotoP = sizes[it] else cfg.previewP = sizes[it]
            streamChanged()
        }
    }

    /** Re-reads the lens list; if the lens in use had its ID changed, moves to the new one. */
    private fun onLensesChanged(old: String?, new: String?) {
        cam.refreshLenses()
        val target = when {
            old != null && new != null && cfg.cameraId == old && new in cam.cameraIds -> new
            cfg.cameraId !in cam.cameraIds -> cam.cameraIds.firstOrNull { it == LensStore.main } ?: cam.cameraIds.firstOrNull()
            else -> null
        }
        if (target != null && target != cfg.cameraId) applyLens(target) else { refreshLensSelector(); refreshUi() }
    }

    private fun pickLens() {
        if (!idle()) return
        val ids = cam.cameraIds
        if (ids.isEmpty()) return
        choose("Lens", ids.map { cam.cameraLabel(it) }) {
            saveActiveLensRgb()
            cfg.cameraId = ids[it]
            activeCalibrationLensId = if (cfg.cameraId == LensStore.all) null else cfg.cameraId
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
        choose("Audio input", listOf("Auto") + m.map { cam.micLabel(it) } + "None (record without sound)") {
            cfg.micId = if (it == 0) -1 else if (it > m.size) NO_MIC else m[it - 1].id
            cfgDirty = true
            store.save("last", cfg)
            tap?.stop()
            streamChanged()
            updateAudioTap()
            refreshUi()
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
            cfg.shutterAngle = 0f
            applyLive()
        }
    }

    private fun shutterAngleLabel() = if (cfg.shutterAngle <= 0f) "Off" else "${cfg.shutterAngle.toString().removeSuffix(".0")}\u00B0"

    /** Video: exposure time given as an angle, so it follows the frame rate. Needs manual exposure. */
    private fun pickShutterAngle() {
        if (!idle()) return
        if (!cam.manualSensor) { toast("Shutter angle needs manual exposure on this lens"); return }
        val angles = listOf(0f, 45f, 90f, 144f, 172.8f, 180f, 270f, 360f)
        choose("Shutter angle", angles.map {
            if (it == 0f) "Off (set the shutter by speed)"
            else "${it.toString().removeSuffix(".0")}\u00B0  (1/${Math.round(360f * cfg.fps / it)} at ${cfg.fps} fps)"
        }) {
            cfg.shutterAngle = angles[it]
            if (angles[it] > 0f && !cfg.manualExposure) {
                cfg.manualExposure = true
                toast("Manual exposure on: set ISO for brightness")
            }
            cfgDirty = true
            store.save("last", cfg)
            applyLive()
            refreshUi()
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

    /** Full-screen Sensor Probe. Leaving this screen pauses MainActivity, which releases the camera until we return. */
    private fun showCapabilities() {
        startActivity(Intent(this, SensorProbeActivity::class.java))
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
        FilmFx.userScale = cfg.filmGrainPct / 100f
        store.save("last", cfg)
        beginCameraTransition()
        cam.reopen()
        refreshUi()
        toast("Loaded P$i")
    }

    fun doRack() {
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
            setSpan(ForegroundColorSpan(Ui.ACCENT), length - 1, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun setRackTarget(target: Int) {
        rackTarget = target.coerceIn(0, 1)
        if (!::rackTargetLabel.isInitialized) return
        rackTargetLabel.text = "DOLLY ZOOM"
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
    fun doZoomPull() {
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

    fun manualExposureActive(): Boolean = if (cfg.mode == 1) cfg.photoExposureMode == 2 else cfg.manualExposure

    private fun photoExposureModeLabel(): String = when (cfg.photoExposureMode) { 1 -> "SMART"; 2 -> "MANUAL"; else -> "AUTO" }

    /** An icon (and optional word) that sits centred in a chip. */
    private fun iconText(res: Int, label: String): CharSequence {
        val d = getDrawable(res)!!.mutate()
        d.setBounds(0, 0, dp(18), dp(18))
        val text = android.text.SpannableString(if (label.isEmpty()) " " else "  $label")
        text.setSpan(android.text.style.ImageSpan(d, if (android.os.Build.VERSION.SDK_INT >= 29) 2 else 0), 0, 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return text
    }

    fun applyExposureValue(v: Float) {
        cam.snapUntil = SystemClock.elapsedRealtime() + 600L
        if (manualExposureActive()) {
            val ni = ((v / 2f).roundToInt() * 2).coerceIn(cam.isoRange.lower, cam.isoRange.upper)
            if (ni == cfg.iso) return
            cfg.iso = ni
        } else {
            // The camera's own compensation covers what it can; stops beyond its range are added digitally (preview, video, photo).
            val er = cam.evRange
            val step = cam.evStepEv
            val total = v.coerceIn(-8f, 8f)
            val hw = (total / step).roundToInt().coerceIn(er.lower, er.upper)
            var extra = total - hw * step
            if (Math.abs(extra) < 0.05f) extra = 0f
            if (hw == cfg.ev && Math.abs(extra - cfg.evExtra) < 0.01f) return
            cfg.ev = hw
            cfg.evExtra = extra
            Perf.evGain = Math.pow(2.0, (extra / 2.2f).toDouble()).toFloat()
        }
        cfgDirty = true
        cam.updateRepeating()
        refreshReadouts()
    }

    private fun cancelExpPull() {
        expAnim?.cancel()
        expAnim = null
    }

    fun doExpPull() {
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

    fun fire() {
        cam.eyeAuto = cfg.mode == 1 && cfg.portraitPhotoModeEnabled && portraitEye()
        if (cfg.mode != 1) cam.startRecording()
        else takePhotoWithSmartIso()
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
                // exposure is locked only by the lock button, never by a gesture
                if (e.x >= root.width / 2f) cam.toggleAwbLock()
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

    private val galleryExec = Executors.newSingleThreadExecutor()
    private var galleryRequest = 0
    private val thumbCache = java.util.concurrent.ConcurrentHashMap<Boolean, Pair<Uri, android.graphics.Bitmap>>()

    /** Finds the newest photo or clip and its thumbnail without holding up the screen. */
    private fun loadLatestClip() {
        val request = ++galleryRequest
        val photo = cfg.mode == 1
        if (galleryExec.isShutdown) return
        thumbCache[photo]?.let { thumb.setImageBitmap(it.second) } // shown at once, then checked below
        galleryExec.execute {
            val file = java.io.File(cacheDir, if (photo) "thumb_photo.png" else "thumb_video.png")
            // after a restart the last thumbnail comes from disk while the library is searched
            if (thumbCache[photo] == null) android.graphics.BitmapFactory.decodeFile(file.path)?.let { saved ->
                runOnUiThread { if (request == galleryRequest && !isDestroyed) thumb.setImageBitmap(saved) }
            }
            val c = (if (photo) queryPhotos(1) else queryClips(1)).firstOrNull()
            val bmp = c?.let { found ->
                thumbCache[photo]?.takeIf { it.first == found.first }?.second
                    ?: runCatching { contentResolver.loadThumbnail(found.first, android.util.Size(192, 192), null) }.getOrNull()?.also { fresh ->
                        thumbCache[photo] = found.first to fresh
                        runCatching { file.outputStream().use { fresh.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } }
                    }
            }
            if (c == null) { thumbCache.remove(photo); file.delete() }
            runOnUiThread {
                if (request != galleryRequest || isDestroyed) return@runOnUiThread // a newer lookup has started
                val fresh = lastClip != null && c != null && lastClip != c.first
                lastClip = c?.first
                if (c == null) thumb.setImageDrawable(null) else if (bmp != null) thumb.setImageBitmap(bmp)
                if (fresh && bmp != null && Themes.speed > 0f) { // a new shot lands in the gallery button
                    thumb.scaleX = 0.7f; thumb.scaleY = 0.7f
                    thumb.animate().scaleX(1f).scaleY(1f).setDuration(460).setInterpolator(Spring.BOUNCY).start()
                }
            }
        }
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

    private var lastSoundAt = 0L
    var silentMic = false
    private var lowStorage = false

    /** While recording: stops at 700 MB free, and warns after 5 seconds without sound. */
    private var freeAt = -5000L
    private var freeBytes = Long.MAX_VALUE
    private val recordGuard = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            var silent = false
            if (::cam.isInitialized && cam.recording) {
                if (now - freeAt >= 5000L) { freeAt = now; freeBytes = StatFs(Environment.getExternalStorageDirectory().path).availableBytes }
                if (freeBytes <= 700_000_000L) {
                    cam.stopRecording()
                    toast("Recording stopped: only 700 MB of storage left")
                } else if (cfg.mode == 0 && cfg.micId != NO_MIC && cfg.fps <= 60) {
                    levelPct()
                    silent = now - lastSoundAt > 5000
                }
            } else { lastSoundAt = now; freeAt = -5000L }
            val low = ::cam.isInitialized && cam.recording && freeBytes <= 1_500_000_000L
            if (silent != silentMic || low != lowStorage) { silentMic = silent; lowStorage = low; updateAudioAlert() }
            ui.postDelayed(this, 500)
        }
    }

    private fun levelPct(): Int {
        val a = cam.level()
        if (a > 100) lastSoundAt = SystemClock.elapsedRealtime()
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
            PreviewGrab.fill(tv, fcSrc)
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
            PreviewGrab.fill(tv, pkSrc)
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
            val listener = PowerManager.OnThermalStatusChangedListener { thermal = it; AiModels.thermal = it }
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
    private val eyeKick = Runnable { if (afReady && !cam.analysisPaused) sampleEyes() }
    // two pictures kept for eye detection instead of new ones up to 30 times a second
    private var eyeSmall: Bitmap? = null
    private var eyeBig: Bitmap? = null
    private fun sized(old: Bitmap?, w: Int, h: Int): Bitmap =
        if (old != null && old.width == w && old.height == h) old else Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)

    private fun sampleEyes() {
        if (!::eyeView.isInitialized) return
        val vertical = cam.pointingVertical
        // Face / eye AF only while the focus slider is 40-90% from macro towards infinity (so none for macro or landscapes),
        // none while FOCUS LOCK holds the lens, and none in 1080p 60 portrait video.
        val videoEyeBlur = cfg.mode == 0 && PhotoEyeBlur.videoEye && PhotoEyeBlur.amount > 0f && cam.portraitVideoActive()
        // while recording with eye blur the eyes are needed whatever the focus settings are
        val forBlur = videoEyeBlur && cam.recording
        val noScan = !forBlur && (cam.afLocked || !hasWindowFocus() || (cfg.mode == 0 && (cam.portraitHeavy() || cam.superSteadyActive())))
        if ((!cfg.faceAf && !videoEyeBlur && !(cfg.mode == 1 && portraitEye())) || (cam.manualFocus && !forBlur) || !tv.isAvailable || tv.width <= 0 || (vertical && !forBlur) || noScan) {
            cam.mlFaceCount = 0
            eyeView.hide()
            eyeFilter.reset()
            eyeStable = 0
            eyeFaceStreak = 0
            cam.mlKitActive = false
            // phone pointing at the sky / ground: no Face AF and no Eye AF, the camera's own AF takes over
            if ((vertical || noScan) && cfg.faceAf) cam.clearEyeFocus()
            return
        }
        cam.mlKitActive = true
        val now = SystemClock.elapsedRealtime()
        // between detections the green box keeps moving along the Kalman prediction (only while Eye AF is on)
        if (eyeFaceStreak > 3 && eyeMisses < 3) eyeFilter.predict(now)?.let { eyeView.show(it.first, it.second) }
        // Accurate and quick while recording video and in photo mode; relaxed in video standby.
        val fast = cfg.mode == 1 && cfg.fastMovingObjects
        val q = if (fast) 3 else eyeQuality() // Fast moving objects always runs at Excellent, whatever is picked in the menu
        val accurate = q == 3 || (q == 2 && (cam.recording || cfg.mode == 1))
        eyeTracker.quality = q
        cam.eyeQuality = q
        val gap = if (thermal >= 3) 1000L else if (thermal >= 2) 400L else if (q == 3) (if (eyeFaceStreak > 0) 33L else 120L) else if (accurate) (if (cam.recording || eyeFaceStreak > 0) 60L else 200L) else if (q == 0) 500L else if (q == 1) (if (cam.recording) 110L else 300L) else 300L // no face in view: scan slowly (cooler standby)
        if (now - lastEyeMs < gap || eyeTracker.isBusy) return
        lastEyeMs = now
        // blur only (no focusing on the eye): a rough position is enough, so look at less
        val blurOnly = videoEyeBlur && !cfg.faceAf
        val w = if (blurOnly) 480 else if (q == 3) 640 else if (q == 0) 360 else 480
        val h = (w.toFloat() * tv.height / tv.width).toInt().coerceAtLeast(2)
        val bmp = try {
            sized(eyeSmall, w, h).also { eyeSmall = it; PreviewGrab.fill(tv, it) }
        } catch (_: Throwable) {
            return
        }
        // Stage 2 (accurate mode): the face box found here is cut out of a bigger copy and searched again for the eye.
        val refine: (() -> Bitmap?)? = if (!accurate || blurOnly) null else {
            {
                val bw = if (q == 3) 960 else 640
                val bh = (bw.toFloat() * tv.height / tv.width).toInt().coerceAtLeast(2)
                try {
                    sized(eyeBig, bw, bh).also { eyeBig = it; PreviewGrab.fill(tv, it) }
                } catch (_: Throwable) {
                    null
                }
            }
        }
        // Eye AF is never used on the 0.5x ultrawide (Face AF still is).
        val eyeLensOk = cam.eyeAfAllowedOnLens()
        eyeTracker.detect(bmp, refine, onError = { msg ->
            // tell the user once in a while why nothing is being tracked
            if (now - lastEyeErrorMs > 30_000L) {
                lastEyeErrorMs = now
                toast("Eye autofocus: $msg")
            }
        }, allowEye = eyeLensOk) { det ->
            val t = SystemClock.elapsedRealtime()
            if (videoEyeBlur) {
                if (det != null && det.faceCount >= 1) {
                    if (det.hasEye) cam.noteVideoEye(det.eyeX, det.eyeY)
                    else cam.noteVideoEye(det.faceCx, (det.faceCy - det.faceW * 0.10f).coerceAtLeast(0f))
                }
                // the 250 ms screen tick alone is too slow to follow a moving face
                if (cam.recording && thermal < 2) { ui.removeCallbacks(eyeKick); ui.postDelayed(eyeKick, 100L) }
            }
            if (det != null) {
                eyeMisses = 0
                cam.mlFaceCount = det.faceCount
                cam.mlFaceCountAtMs = t
                // Eye AF turns on once a face has been seen in more than 3 frames in a row.
                eyeFaceStreak++
                // don't wait for the 250 ms UI tick while the face is being confirmed
                if (eyeFaceStreak <= 3) { ui.removeCallbacks(eyeKick); ui.postDelayed(eyeKick, 70L) }
                val faceBox = (det.faceW * 0.8f).coerceIn(0.08f, 0.35f)
                if (det.hasEye && eyeLensOk && eyeFaceStreak > 3 && cam.eyeInFace(det.eyeX, det.eyeY)) {
                    // person check for the eye radial blur: this same eye-AF detection in 10 consecutive frames, barely moving
                    val person = personConfirm.push(det.faceCx, det.faceCy, det.faceW)
                    // Face AF first (a big, steady target); once the eye has settled, a small box on the eye.
                    val (sx, sy) = eyeFilter.update(det.eyeX, det.eyeY, t)
                    // aim where the eye will be by the time the lens gets there
                    val lead = if (fast) eyeFilter.predict(t + 120L) else null
                    val ex = lead?.first ?: sx
                    val ey = lead?.second ?: sy
                    eyeView.show(ex, ey)
                    cam.noteEyeBox(ex, ey)
                    cam.noteEye(if (person) ex else -1f, ey) // eye radial blur is photo-only now (video recorder no longer blurs)
                    eyeStable = if (eyeFilter.speed() < 0.12f) eyeStable + 1 else 0
                    cam.setEyeFocus(ex, ey, det.faceW * 0.28f)
                } else {
                    // Eye AF off (ultrawide, more than 1 face, face too small / large, or not yet 3 frames): Face AF only.
                    // The eye radial blur still has a target: the eye line of a single steady face (a little above its centre).
                    if (det.faceCount == 1 && eyeFaceStreak >= 3 && personConfirm.push(det.faceCx, det.faceCy, det.faceW))
                        cam.noteEye(det.faceCx, (det.faceCy - det.faceW * 0.10f).coerceAtLeast(0f))
                    if (det.faceCount >= 1) cam.noteEyeBox(det.faceCx, (det.faceCy - det.faceW * 0.10f).coerceAtLeast(0f))
                    eyeView.hide()
                    eyeFilter.reset()
                    eyeStable = 0
                    if (det.faceCount != 1) personConfirm.reset()
                    cam.setEyeFocus(det.faceCx, det.faceCy, faceBox)
                }
            } else {
                // up to 3 missed frames (blink, turned head) keep the eye and its focus box
                if (++eyeMisses <= 3 && eyeFaceStreak > 3) return@detect
                eyeFaceStreak = 0
                personConfirm.reset()
                eyeView.hide()
                eyeFilter.reset()
                eyeStable = 0
                cam.mlFaceCount = 0
                if (eyeMisses >= 3) cam.clearEyeFocus()
            }
        }
    }

    /** About twice a second: a tiny copy of the preview feeds the small live histogram. */
    private var lastHistMs = 0L
    private fun sampleHistogram() {
        if (!::histView.isInitialized || histView.visibility != View.VISIBLE || !tv.isAvailable) return
        if (cfg.mode == 0 && cam.portraitHeavy()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastHistMs < 400L) return
        lastHistMs = now
        val b = histBmp ?: Bitmap.createBitmap(64, 36, Bitmap.Config.ARGB_8888).also { histBmp = it }
        try {
            PreviewGrab.fill(tv, b)
            b.getPixels(histPx, 0, 64, 0, 0, 64, 36)
            histView.update(histPx, 64 * 36)
        } catch (_: Throwable) {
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
                slider.nearDiopters = cam.minFocusDiopters
                slider.setFraction((cam.liveFocus / cam.focusRangeDiopters).coerceIn(0f, 1f))
            }
            refreshReadouts()
            updateSmartIsoWarning()
            if (!cam.previewGlActive) {
                if (falseOn && !cam.recording) sampleFalseColor()
                if (cfg.peak > 0) samplePeaking()
            }
            if (afReady && !cam.analysisPaused) { sampleEyes(); smartFocus.tick() }
            fastLensGuard()
            shotGuides.tick()
            if (!videoDefaultDone && cam.sizes.isNotEmpty()) {
                videoDefaultDone = true
                if (selectVideoHeight(1440)) { cfg.fps = 30; if (cfg.mode == 0) streamChanged() }
            }
            sampleHistogram()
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
        if (::cam.isInitialized) cam.grade.exact = cfg.exactPreview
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
        var lookId = if (::cam.isInitialized && cam.portraitVideoActive() && !cam.portraitLooksAllowed()) 0 else cfg.filterId
        // Video: the look is only drawn in the preview while the LUT button is on (the recording always has it).
        if ((cfg.mode == 0 && ((!lutPreviewOn && !cfg.exactPreview) || (::cam.isInitialized && cam.superSteadyActive()))) || !hasWindowFocus()) lookId = 0
        val intensity = CineLut.strength(lookId, if (cfg.mode == 1) cfg.photoFilterIntensity else cfg.filterIntensity)
        // LOG shows in the preview whenever it is on; the LUT button only governs the look on top of it
        val logShow = if (!hasWindowFocus() || cfg.sensorOutput || (cfg.mode == 0 && cfg.openGate) ||
            (::cam.isInitialized && (cam.superSteadyActive() || (cam.portraitVideoActive() && !cam.portraitLooksAllowed())))) 0 else cfg.logId
        // with a look showing, flat log is converted back first, so the look has normal contrast and colour
        val logUnderLook = if (ColourProfiles.isFlatLog(logShow) && lookId > 0) 0 else logShow
        val calibrationLens = if (cfg.cameraId == LensStore.all) activeCalibrationLensId ?: LensStore.all else cfg.cameraId
        val contrast = if (cfg.mode == 1) {
            (cfg.photoContrastByLens[calibrationLens] ?: cfg.photoContrast).coerceIn(0, 100)
        } else {
            (cfg.videoContrastByLens[calibrationLens] ?: cfg.videoContrast).coerceIn(0, 100)
        }
        val gl = ::cam.isInitialized && cam.previewGlActive
        if (gl) {
            // The GPU preview draws the look itself (colour matrix + optional 3D LUT).
            val sat = if (cfg.mode == 0) cfg.videoSaturation / 100f else 1f
            val glKey = listOf(lookId, intensity, cfg.rgbRed, cfg.rgbGreen, cfg.rgbBlue, contrast, cfg.mode, cam.lutFlat(), sat, cfg.exactPreview, logUnderLook).hashCode()
            if (appliedPreviewGl && glKey == lastGlKey) return
            lastGlKey = glKey
            runCatching { tv.setLayerPaint(null) }
            val g = cam.grade
            g.saturation = sat
            g.matrix = Look.previewMatrix(
                if (logUnderLook > 0) 0 else lookId, intensity, cfg.rgbRed, cfg.rgbGreen, cfg.rgbBlue, contrast,
                reduceRedChroma = false,
                postRedChromaReduction = false,
                rgbAfterContrast = cfg.mode == 1
            )
            g.useLut(
                if (logUnderLook > 0) CineLut.stack(logUnderLook, lookId, intensity / 100f,
                    if (lookId > 0) Look.videoFilterMatrix(lookId, intensity, 100, 100, 100) else null)
                else if (lookId > 0) CineLut.get(lookId, cam.lutFlat())
                else null
            )
            g.filmGrain = if (lookId > 0) FilmFx.grain(lookId) else 0f
            g.filmArt = if (lookId > 0 && cfg.mode == 0) FilmFx.artifacts(lookId) else 0f
            g.lutStrength = if (logUnderLook > 0) 1f else intensity.coerceIn(0, 100) / 100f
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
        if ((cfg.mode != 0 && btStream == null) || cfg.micId == NO_MIC) return false
        if (!cam.recording || btStream != null) return true
        return (monitor?.audioClientCount ?: 0) > 0
    }

    fun updateAudioTap() {
        if (!::cam.isInitialized) return
        if (wantTap()) {
            val t = tap ?: AudioTap(this, { cam.audioInput() }) { buf, n, pk -> onAudio(buf, n, pk) }.also { tap = it }
            t.start()
        } else {
            tap?.stop()
        }
    }

    private fun onAudio(buf: ByteArray, n: Int, pk: Int) {
        monitor?.pushAudio(buf, n)
        btStream?.pushAudio(buf, n)
        val now = SystemClock.uptimeMillis()
        if (now - lastMeterAt < 50) return
        lastMeterAt = now
        val db = if (pk > 0) 20f * log10(pk / 32768f) else -90f
        val pct = (((db + 60f) / 60f) * 100f).roundToInt().coerceIn(0, 100)
        ui.post { audioMeter.setLevel(pct) }
    }

    // ---------- monitor state (behaviour is in MainMonitoring.kt) ----------
    var lastDetent = HashMap<View, Int>()

    var btStream: BtStreamer? = null

    var btWifi: android.net.wifi.WifiManager.WifiLock? = null
    var btFinder: BtFinder? = null
    var inFront = false
    var urlWasOn: String? = null // its address, if the monitor should return with the app

    var mdns: MdnsName? = null
    var unannounce: (() -> Unit)? = null
    var fastWifi: android.net.wifi.WifiManager.WifiLock? = null
    var ble: BleRemote? = null

    private var fixedToldFor = ""

    val monitorTick = object : Runnable {
        override fun run() {
            val m = monitor ?: return
            if (m.videoClients > 0 && tv.isAvailable) grabMonitorFrame(m)
            // 30 fps target. Frames are dropped automatically if capture/encoding falls behind.
            ui.postDelayed(this, if (m.videoClients > 0) 33L else 300L)
        }
    }

    val urlFeed by lazy { PreviewJpeg(tv, { previewShape() }) }

    internal val monitorHost = newMonitorHost()

    @Volatile var monitorHd = false
    private var turnedBmp: Bitmap? = null

    // ---------- CameraController.Callbacks ----------

    override fun onMessage(msg: String) {
        toast(msg)
        refreshUi()
    }

    override fun onReady() {
        readyNo++; readyFrame = previewFrameNo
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

    /** Closes the settings drawer (tap elsewhere, recording starts). */
    private fun closeToolsDrawer() {
        if (!toolsOpen) return
        if (drawerBusy) { root.postDelayed({ closeToolsDrawer() }, 120L); return }
        toggleToolsDrawer()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && toolsOpen && !drawerBusy && ::root.isInitialized) {
            val loc = IntArray(2); root.getLocationOnScreen(loc)
            val x = ev.rawX - loc[0]; val y = ev.rawY - loc[1]
            fun inside(v: View?) = v != null && v.visibility == View.VISIBLE && x >= v.x && x <= v.x + v.width && y >= v.y && y <= v.y + v.height
            val onDrawer = inside(drawerBg) || frames.any { it.key in toolOrder && inside(it) }
            if (!onDrawer) closeToolsDrawer()
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onRecording(on: Boolean) {
        if (on) closeToolsDrawer()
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

    override fun onClipSaved() {
        loadLatestClip()
    }

    // ---------- "Processing...27%" pills: one per photo that is waiting / being processed ----------

    private class ProcJob(val view: TextView, var target: Int = 0, var shown: Int = 0)
    private val procJobs = LinkedHashMap<Int, ProcJob>()
    private var procBox: LinearLayout? = null
    private var procTicks = 0
    private val procTicker = object : Runnable {
        override fun run() {
            procTicks++
            procJobs.values.forEach { j ->
                if (j.shown < j.target) j.shown = minOf(j.target, j.shown + maxOf(1, (j.target - j.shown) / 3))
                else if (j.shown < j.target + 12 && j.shown < 96 && j.target > 0 && procTicks % 3 == 0) j.shown++ // creeps on between the real steps
                j.view.text = "Processing...${j.shown}%"
            }
            if (procJobs.isNotEmpty()) root.postDelayed(this, 250L)
        }
    }

    override fun onProcessing(id: Int, percent: Int) {
        runOnUiThread {
            if (percent < 0) {
                procJobs.remove(id)?.let { procBox?.removeView(it.view) }
                return@runOnUiThread
            }
            var box = procBox
            if (box == null) {
                box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
                root.addView(box, lp(WRAP, WRAP, Gravity.TOP or Gravity.CENTER_HORIZONTAL, 0, dp(150), 0, 0))
                procBox = box
            }
            val boxView: LinearLayout = box!!
            val job = procJobs.getOrPut(id) {
                val tv = TextView(this).apply {
                    textSize = 12f
                    setTextColor(Color.WHITE)
                    text = "Processing...0%"
                    setPadding(dp(12), dp(5), dp(12), dp(5))
                    background = roundBg(0xCC1E1E22.toInt(), 14, 0x55FFFFFF)
                }
                boxView.translationY = dp(110).toFloat()
                boxView.addView(tv, LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = dp(4) })
                val wasIdle = procJobs.isEmpty()
                ProcJob(tv).also { if (wasIdle) root.postDelayed(procTicker, 250L) }
            }
            job.target = maxOf(job.target, percent)
            job.view.text = "Processing...${job.shown}%"
            if (procJobs.size == 1 && percent >= 0) root.removeCallbacks(procTicker).also { root.postDelayed(procTicker, 250L) }
        }
    }

    override fun onPhotoSaved(uri: Uri?) {
        uri?.let { shotGuides.onPhotoSaved(it) }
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
        if (cfg.cameraId != LensStore.all || id == activeCalibrationLensId) return
        activeCalibrationLensId = id
        loadLensRgb(id)
        cfgDirty = true
        store.save("last", cfg)
        applyBwLook()
    }
}
