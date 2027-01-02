package com.example.videocam

import android.media.MediaFormat
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.DngCreator
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.StreamConfigurationMap
import android.hardware.camera2.params.TonemapCurve
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.LinearInterpolator
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenter
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class CameraController(
    private val ctx: Context,
    private val tv: TextureView,
    private val cfg: Config,
    private val store: Store,
    private val ui: Callbacks
) {
    interface Callbacks {
        fun onMessage(msg: String)
        fun onReady()
        fun onPreviewSize(w: Int, h: Int)

        /** Frames were lost while recording ([count] since the last call). */
        fun onFrameDrop(count: Int) {}
        /** The clip is written and visible in the gallery (a moment after the stop button). */
        fun onClipSaved() {}

        /** The preview switched between the GPU renderer and the plain TextureView (so the look must be re-applied). */
        fun onPreviewGl(active: Boolean) {}
        fun onRecording(on: Boolean)
        fun onFocusMoved(fraction: Float)
        fun onStateChanged()
        fun onZoomChanged(z: Float)
        fun onBusy(busy: Boolean)
        fun onPhotoCaptured()
        fun onPhotoSaved(uri: Uri?)
        /** A photo is waiting / being processed: [percent] 0..100, or -1 when it is finished. */
        fun onProcessing(id: Int, percent: Int) {}
        fun onLongExposure(sec: Int)
        fun onActivePhysicalLensChanged(id: String)
    }

    private class Output(val uri: Uri, val pfd: ParcelFileDescriptor)

    private class Shot(
        val lens: String,
        val format: Int,
        val chars: CameraCharacteristics,
        var rotDeg: Int,
        val quality: Int,
        var expected: Int,
        val bw: Boolean,
        val photoLook: Int,
        val hdr: Boolean,
        val upscale: Boolean,
        val glow: Boolean,
        val blue: Boolean,
        val filterId: Int,
        val filterIntensity: Int,
        val contrast: Int,
        val rgbRed: Int,
        val rgbGreen: Int,
        val rgbBlue: Int,
        val backgroundColorShift: Boolean,
        val backgroundHueShift: Int,
        val backgroundSaturation: Int,
        val backgroundTemperature: Int,
        val portraitPhotoMode: Boolean,
        var portraitBlurPercent: Int,
        var bokehEnhancement: Boolean,
        val bokehStrength: Int,
        val bokehGlow: Int,
        val bokehShape: Int,
        var autoPortraitConfirmed: Boolean,
        val hdrFactor: Float = 1f
    ) {
        var image: Image? = null // RAW only
        var result: TotalCaptureResult? = null
        var logId = 0 // LOG layer applied before the look
        var fast = false // Fast moving objects: skip the extra detail pass
        var eight = false // save at 8 MP, rendered from the full-size capture
        var tenBit = false // 10-bit RAW pipeline
        var p3 = false // picture values are Display P3
        var dng = false // save the sensor data as a DNG
        var rawOnly = false // RAW: the DNG alone, without a developed JPEG
        var fromBuffer = false // taken from the frame buffer: not yet turned upright
        val jpegs = ArrayList<ByteArray>()
        var started = false
        var detectedFaceCount: Int = 0
        /** Relative exposure (shutter x ISO, 0 EV frame = 1) of each HDR bracket frame; feeds the Ultra HDR gain map. */
        var hdrExposure: FloatArray? = null
        var upscaleMp = 24
        var enhanceMode = 0
        var enhanceStrength = 70
        var enhanceTune = IntArray(4) // shadows, contrast, colour, warmth
        /** Index of the 0 EV (reference) frame in [jpegs]. */
        var hdrRef: Int = 1
        var id: Int = 0 // processing-queue number
        /** ISO of the (reference) frame, and the Denoise setting at the shutter (0 Off, 1 Basic, 2 Heavy). */
        var iso: Int = 0
        var denoiseMode: Int = 1
        var completedResults: Int = 0
        /** Cut-out taken from the live preview just before the shutter (null = segment the photo after the shot). */
        var cutout: CutoutCache.Cutout? = null
        var eye: FloatArray? = null
        var eyeWanted = false
        /** Settings as they were when the shutter was pressed: a photo waiting in the queue must not see later changes. */
        var scene = 0
        var photoNr = 1
        var sensorOutput = false
        var gainMap = false
        var nameMode = ""
    }

    private class ScenePlan(val expNs: Long, val iso: Int, val frames: Int)

    companion object {
        /** 3-frame bracket EVs. The 2-frame bracket is fixed (see hdrEvs). The 0 EV frame is the reference. */
        private val HDR_EV3 = doubleArrayOf(-0.9, 0.0, 0.7)
        /** Largest gain-map boost: at least one stop, more if the bracket reaches further. */
        private fun hdrGainRange(ev: DoubleArray): Float = maxOf(2.0, Math.pow(2.0, ev.maxOrNull() ?: 0.0)).toFloat()
        const val SPLIT_BYTES = 3_900_000_000L
    }

    private val manager = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val handler = Handler(Looper.getMainLooper())
    private val cbThread = HandlerThread("cam-results").apply { start() }
    private val cbHandler = Handler(cbThread.looper)

    private val charsCache = java.util.concurrent.ConcurrentHashMap<String, CameraCharacteristics>()

    /** Camera facts never change, so they are read once: faster, and later lookups can't fail. */
    private fun charsOf(id: String): CameraCharacteristics = charsCache[id] ?: manager.getCameraCharacteristics(id).also { charsCache[id] = it }

    var cameraIds: List<String> = cachedCameraIds()
        private set

    /**
     * Which lens IDs open only changes with a system or app update or an edit to the lens list, so the search (one slow
     * system call per candidate) is remembered. Settings > Lens names and IDs searches again.
     */
    private fun cachedCameraIds(): List<String> {
        LensStore.load(ctx)
        val saved = ctx.getSharedPreferences("iris_lenses_cache", Context.MODE_PRIVATE).getString("ids", null)
        val parts = saved?.split('|')
        if (parts?.size == 2 && parts[0] == lensKey() && parts[1].isNotEmpty()) return parts[1].split(',')
        return findCameraIds().also { rememberCameraIds(it) }
    }

    private fun lensKey() = "${Build.FINGERPRINT}/${ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime}/${LensStore.allIds().joinToString(".")}"

    private fun rememberCameraIds(ids: List<String>) {
        // a list without the main lens means the search went wrong: do not keep it
        if (LensStore.main in ids) ctx.getSharedPreferences("iris_lenses_cache", Context.MODE_PRIVATE).edit()
            .putString("ids", "${lensKey()}|${ids.joinToString(",")}").apply()
    }

    private fun findCameraIds(): List<String> = try {
        LensStore.load(ctx)
        (manager.cameraIdList.toList() + listOf("0", "1", "2", "3", "5") + LensStore.allIds()).distinct()
            .filter { usable(it) }
            .sortedWith(compareBy({ lensRank(it) }, { it }))
    } catch (e: Exception) {
        emptyList()
    }

    /** Call after the user adds, edits or resets lens IDs. */
    fun refreshLenses() {
        cameraIds = findCameraIds()
        rememberCameraIds(cameraIds)
    }

    /** True if this phone can actually open a camera with this ID. */
    fun lensAvailable(id: String): Boolean = usable(id)

    private lateinit var chars: CameraCharacteristics
    private var map: StreamConfigurationMap? = null

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewSurface: Surface? = null

    /** Live preview look / peaking / false-colour settings, drawn by [PreviewRenderer] on the GPU. */
    val grade = PreviewGrade()
    private var previewGl: PreviewRenderer? = null

    /** True while the preview is drawn by the GPU renderer (otherwise the old CPU preview paths are used). */
    val previewGlActive: Boolean get() = previewGl != null
    private var recSurface: Surface? = null
    private var recorder: GlVideoRecorder? = null
    private var out: Output? = null
    private var nextOut: Output? = null
    private var started = false
    private var reconfigurePosted = false
    // Keep exactly one asynchronous Camera2 session configuration in flight.
    private var configurationInFlight = false
    private var configurationPending = false
    @Volatile
    private var released = false
    private var gen = 0
    private var rackAnim: ValueAnimator? = null
    private var lastPreview = Size(1920, 1080)
    private var reader: ImageReader? = null
    private var shot: Shot? = null
    @Volatile private var lastCaptureStartedAt = 0L
    /**
     * The 2 s gap between photos only protects the ML Kit work that follows a shot (face detection, portrait
     * cut-out, bokeh, colour shift). With no ML Kit running there is nothing to protect, so no gap.
     */
    @Volatile var mlKitActive = false
    /** Length of the pause that follows the last photo (0 = none); set when a shot starts. */
    @Volatile private var lastCooldownMs = 0L
    @Volatile var mlFaceCount = 0
    @Volatile var mlFaceCountAtMs = 0L
    /** True while the phone points (nearly) straight up or down; Face AF and Eye AF are off then. */
    @Volatile var pointingVertical = false
    /** Portrait photo, background colour shift and bokeh enhancement all need a cut-out of the person. */
    private fun cutoutEffectsOn(): Boolean =
        cfg.portraitPhotoModeEnabled || cfg.backgroundColorShiftEnabled || cfg.bokehEnhancementEnabled

    /**
     * Pause before the next photo. Eye autofocus alone needs none. With portrait / colour shift on it is 1.25 s,
     * and 0.75 s when a standby cut-out of the live preview was ready for the shot (half of the work was already done).
     */
    /** No forced pause between shots: processing runs in its own queue. */
    private fun cooldownFor(@Suppress("UNUSED_PARAMETER") haveCutout: Boolean): Long = 0L

    val captureCooldownActive: Boolean
        get() = lastCooldownMs > 0L && SystemClock.elapsedRealtime() - lastCaptureStartedAt < lastCooldownMs

    @Volatile
    private var autoPortraitConsentUntilMs = 0L

    fun confirmAutoPortraitForFiveMinutes() {
        autoPortraitConsentUntilMs = SystemClock.elapsedRealtime() + 5 * 60 * 1000L
    }

    fun hasValidAutoPortraitConfirmation(): Boolean =
        SystemClock.elapsedRealtime() < autoPortraitConsentUntilMs
    private var warnedLens: String? = null
    private val procExec = Executors.newSingleThreadExecutor()
    private val subjectSegmenter by lazy<SubjectSegmenter> {
        SubjectSegmentation.getClient(
            SubjectSegmenterOptions.Builder().enableForegroundConfidenceMask().build()
        )
    }
    private val lock = Any()
    private var crop: CropRenderer? = null
    @Volatile private var activePhysicalLensId: String? = null
    private val jobCount = java.util.concurrent.atomic.AtomicInteger(0)

    @Volatile
    var busy = false
        private set
    /** RAW images still being developed: the session (and its reader) must not be rebuilt under them. */
    private val rawJobs = java.util.concurrent.atomic.AtomicInteger()
    val jobs: Int get() = jobCount.get()

    /** A few seconds after the last photo is saved, give back what only photo processing needs. */
    private val releaseIdle = Runnable {
        if (jobCount.get() == 0 && !busy && !recording) {
            ZeroDce.release() // the shadow model (GPU memory); it loads again with the next photo
            PhotoGpuProcessor.releaseGl()
            // lets the freed full-size pictures leave the process; off the main thread so the preview never hitches
            Thread { Runtime.getRuntime().gc() }.apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
        }
    }

    /** How many photos may wait for processing. RAW frames stay in the 8-image reader, so fewer of those. */
    val photoQueueLimit: Int get() = if (effMode() == 1) 4 else if (cfg.fastMovingObjects) 20 else 12
    /** True while a photo is still being processed (standby cut-outs pause so they don't compete with it). */
    val processing: Boolean get() = jobCount.get() > 0
    var manualSensor = false
        private set
    /** Largest still (in pixels) that every physical lens behind this camera can shoot; bigger stills get cropped from the main lens. */
    var lensSafeArea = Long.MAX_VALUE
        private set
    @Volatile
    var liveExpNs = 0L
        private set
    var rawSize: Size? = null
        private set
    var jpegSizes: List<Size> = emptyList()
        private set
    var jprSizes: List<Size> = emptyList()
        private set

    var recording = false
        private set
    var manualFocus = false
        private set
    var focusFraction = 0f
        private set
    var minFocusDiopters = 0f
        private set
    /** Camera id whose characteristics are loaded; empty until the first camera has been read. */
    var loadedLensId = ""
        private set
    /** The focus slider runs from the closest focus (macro, bottom) to infinity (top): its whole range is the lens's own. */
    val focusRangeDiopters: Float
        get() = minFocusDiopters.coerceAtLeast(0f)
    var isoRange: Range<Int> = Range(50, 3200)
        private set
    var sizes: List<Size> = emptyList()
    var openGateSize: Size? = null // largest 4:3 recording size above 4K height
        private set
    var fpsList: List<Int> = listOf(30)
        private set

    var zoom = 1f
        private set
    var zoomRange: Range<Float> = Range(1f, 1f)
        private set
    var aeLock = false
        private set
    var awbLock = false
        private set
    var aeLockAvail = false
        private set
    var awbLockAvail = false
        private set
    var afLocked = false
    /** Focus distance (diopters) held by FOCUS LOCK; -1 = the lock came from tap-and-hold and uses AF-auto instead. */
    private var afLockDiopters = -1f
        private set
    var faceAfSupported = false
        private set
    var evStepEv = 0.33f
        private set
    var torch = false
        private set
    @Volatile
    var liveIso = 0
        private set
    @Volatile
    var liveFaceCount = 0
        private set
    @Volatile
    var liveShutterDenom = 0
        private set
    @Volatile
    var liveFocus = -1f
        private set
    var evRange: Range<Int> = Range(0, 0)
        private set
    var flashAvail = false
        private set
    var monoSupported = false
        private set
    var lastClipUri: Uri? = null
    var lastPhotoUri: Uri? = null

    private var zoomAnim: ValueAnimator? = null

    private var afRegion: MeteringRectangle? = null
    @Volatile
    private var faceRegion: MeteringRectangle? = null

    private val highSpeed get() = cfg.mode == 0 && cfg.fps > 60

    /** Called on the UI thread for every preview frame (photo standby cut-outs count frames here). */
    @Volatile var onPreviewFrame: (() -> Unit)? = null

    /**
     * Position on the ORIGINAL focus slider (fraction of the lens's whole focus range, 0 = infinity, 1 = closest focus),
     * not the distance-based slider that is drawn on screen. Null when the lens reports no focus information.
     */
    /** Face and eye autofocus run only while the slider is 40-90% of the way from macro to infinity (no macro, no landscapes). */
    fun faceAfGateOpen(): Boolean {
        val f = oldSliderFraction() ?: return true
        return (1f - f) in 0.40f..0.90f
    }

    fun oldSliderFraction(): Float? = when {
        minFocusDiopters <= 0f -> null
        manualFocus -> (focusFraction * focusRangeDiopters / minFocusDiopters)
        liveFocus >= 0f -> liveFocus / minFocusDiopters
        else -> null
    }?.coerceIn(0f, 1f)

    /** Artificial blur exists only while the focus slider is 50-90% of the way from macro (0%) to infinity (100%). */
    private fun portraitFraction(): Float? {
        if (minFocusDiopters <= 0f) return null
        val uncalibrated = chars.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION) ==
            CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED
        val diopters = if (manualFocus) focusFraction * focusRangeDiopters else liveFocus
        // no usable distance from this lens: a middle value, so the blur still works at moderate strength
        if (uncalibrated || diopters < 0f) return 0.3f
        // A lens that focuses very close (large dioptre range) would push a person 1 m away outside the window,
        // so the range is measured against at most 5 dioptres (20 cm).
        return (diopters / minOf(minFocusDiopters, 5f)).coerceIn(0f, 1f)
    }

    /** True when the lens says the focused subject is more than 1.5 m away: photo portrait blur is then off. */
    fun subjectTooFar(): Boolean {
        if (minFocusDiopters <= 0f) return false
        val d = if (manualFocus) focusFraction * focusRangeDiopters else liveFocus
        return d >= 0f && d < 1f / 1.5f
    }

    private fun portraitGateOpen(): Boolean {
        val f = portraitFraction() ?: return true
        val p = 1f - f
        return p in 0.50f..0.90f
    }

    init {
        tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                if (started && device == null) openCamera()
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                releasePreviewGl()
                return true
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) { onPreviewFrame?.invoke() }
        }
    }

    // ---------- camera info ----------

    private fun usable(id: String): Boolean = try {
        val c = charsOf(id)
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        val m = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sz = m?.getOutputSizes(MediaRecorder::class.java) ?: m?.getOutputSizes(SurfaceTexture::class.java)
        caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE) &&
            sz != null && sz.isNotEmpty()
    } catch (e: Exception) {
        false
    }

    private fun lensRank(id: String): Int = when (id) {
        LensStore.main -> 0
        LensStore.wide -> 1
        LensStore.tele -> 2
        LensStore.all -> 3
        else -> if (isFront(id)) 9 else 4
    }

    private fun isFront(id: String): Boolean =
        runCatching { charsOf(id).get(CameraCharacteristics.LENS_FACING) }.getOrNull() ==
            CameraMetadata.LENS_FACING_FRONT

    fun isFrontCamera(id: String): Boolean = runCatching {
        runCatching { charsOf(id).get(CameraCharacteristics.LENS_FACING) }.getOrNull() == CameraMetadata.LENS_FACING_FRONT
    }.getOrDefault(false)

    fun supportsFps(id: String, fps: Int): Boolean = runCatching {
        val c = charsOf(id)
        if (fps <= 60) {
            c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.any { it.upper == fps } == true
        } else {
            val m = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return@runCatching false
            m.highSpeedVideoSizes?.any { size ->
                m.getHighSpeedVideoFpsRangesFor(size).any { it.upper >= fps }
            } == true
        }
    }.getOrDefault(false)

    /** Upscaling is only useful on auxiliary focal lengths; the main sensor already outputs 12.6 MP. */
    private fun currentLensNeedsUpscale(): Boolean = runCatching {
        val c = charsOf(cfg.cameraId)
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        if (caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)) {
            zoom < 0.90f || zoom > 1.60f
        } else {
            val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return@runCatching false
            val size = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return@runCatching false
            val eq = f * 43.27f / hypot(size.width, size.height)
            eq < 20f || eq > 40f
        }
    }.getOrDefault(false)

    fun cameraLabel(id: String): String {
        LensStore.customName(id)?.let { return "$it (ID $id)" }
        when (id) {
            LensStore.main -> return "Main 1x (ID $id)"
            LensStore.wide -> return "Wide 0.7x (ID $id)"
            LensStore.tele -> return "Tele 2.7x (ID $id)"
            LensStore.all -> return "All lenses, auto switch (ID $id)"
        }
        val c = charsOf(id)
        val side = if (isFront(id)) "Front" else "Back"
        val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val sz = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        if (f != null && sz != null) {
            val eq = (f * 43.27f / hypot(sz.width, sz.height)).roundToInt()
            return "$side ${eq}mm (ID $id)"
        }
        return "$side (ID $id)"
    }

    fun mics(): List<AudioDeviceInfo> =
        (ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager)
            .getDevices(AudioManager.GET_DEVICES_INPUTS).toList()

    fun micLabel(d: AudioDeviceInfo): String {
        val kind = when (d.type) {
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Built-in"
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired headset"
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth"
            else -> "Mic"
        }
        return "$kind ${d.productName}"
    }

    /** Source and preferred device the level meter should listen to (same choice as the recording). */
    fun audioInput(): Pair<Int, AudioDeviceInfo?> = Pair(audioSourceId(), findMic())

    private fun findMic(): AudioDeviceInfo? = mics().firstOrNull { it.id == cfg.micId }

    private fun loadChars(id: String) {
        val c = charsOf(id)
        chars = c
        map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val reported = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        // some phones leave this blank for lenses that do focus: assume about 10 cm for those
        minFocusDiopters = if (reported > 0f) reported
            else if (c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.contains(CameraMetadata.CONTROL_AF_MODE_AUTO) == true) 10f else 0f
        loadedLensId = id
        isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(100, 800)
        aeLockAvail = c.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true
        awbLockAvail = c.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true
        flashAvail = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        evRange = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
        monoSupported = c.get(CameraCharacteristics.CONTROL_AVAILABLE_EFFECTS)
            ?.contains(CameraMetadata.CONTROL_EFFECT_MODE_MONO) == true
        c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.let {
            evStepEv = it.numerator.toFloat() / it.denominator.toFloat()
        }
        zoomRange = if (Build.VERSION.SDK_INT >= 30) {
            c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) ?: Range(1f, 1f)
        } else {
            Range(1f, max(1f, c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f))
        }
        zoom = zoom.coerceIn(zoomRange.lower, zoomRange.upper)
        val fd = c.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)
        faceAfSupported = fd?.contains(CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE) == true &&
            (c.get(CameraCharacteristics.STATISTICS_INFO_MAX_FACE_COUNT) ?: 0) > 0

        val all = LinkedHashSet<Size>()
        (map?.getOutputSizes(MediaRecorder::class.java) ?: map?.getOutputSizes(SurfaceTexture::class.java))
            ?.let { all.addAll(it) }
        map?.highSpeedVideoSizes?.let { all.addAll(it) }
        openGateSize = all.filter { it.width * 3 == it.height * 4 && it.height in 2161..3120 }.maxByOrNull { it.width.toLong() * it.height }
        sizes = all.filter { it.width * 9 == it.height * 16 && it.height in 1080..2160 }
            .sortedByDescending { it.width * it.height }

        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        jpegSizes = areaDesc(map?.getOutputSizes(ImageFormat.JPEG))
        rawSize = if (caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)) {
            areaDesc(map?.getOutputSizes(ImageFormat.RAW_SENSOR)).firstOrNull()
        } else {
            null
        }
        jprSizes = if (Build.VERSION.SDK_INT >= 34) areaDesc(map?.getOutputSizes(ImageFormat.JPEG_R)) else emptyList()
        manualSensor = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
        var safe = Long.MAX_VALUE
        if (Build.VERSION.SDK_INT >= 28) {
            for (pid in c.physicalCameraIds) {
                try {
                    val pm = charsOf(pid).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    val mx = pm?.getOutputSizes(ImageFormat.JPEG)?.maxOfOrNull { it.width.toLong() * it.height }
                    if (mx != null && mx > 0L) safe = min(safe, mx)
                } catch (_: Exception) {
                }
            }
        }
        lensSafeArea = safe
    }

    private fun fpsFor(size: Size): List<Int> {
        val m = map ?: return listOf(30)
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?: emptyArray()
        val l = mutableListOf<Int>()
        // 60 fps is exposed only on the primary rear camera and the selfie camera.
        // Auxiliary wide/telephoto cameras and the all-lenses logical switch stay capped at 30.
        val allow60 = cfg.cameraId == LensStore.main || isFrontCamera(cfg.cameraId)
        for (f in listOf(24, 25, 30, 60)) {
            if ((f != 60 || allow60) && ranges.any { it.upper == f }) l.add(f)
        }
        val hs = m.highSpeedVideoSizes
        if (hs != null && hs.contains(size)) {
            for (r in m.getHighSpeedVideoFpsRangesFor(size)) {
                if (r.upper >= 120 && !l.contains(r.upper)) l.add(r.upper)
            }
        }
        if (l.isEmpty()) l.add(30)
        return l.sorted()
    }

    private fun validateConfig() {
        if (openGateSize == null && cfg.openGate) {
            cfg.openGate = false
            sizes.firstOrNull { it.height == 2160 }?.let { cfg.width = it.width; cfg.height = it.height; cfg.outH = 0 }
            ui.onMessage("Open gate not detected on this lens: switched to 4K")
        }
        if (cfg.openGate) cfg.filterId = if (cfg.mode == 0) 0 else cfg.filterId
        if (ColourProfiles.isLog(cfg.filterId)) { cfg.logId = cfg.filterId; cfg.filterId = 0 } // saved before LOG had its own setting
        val s = (if (cfg.openGate) openGateSize else sizes.firstOrNull { it.width == cfg.width && it.height == cfg.height })
            ?: sizes.firstOrNull { it.height == 1080 }
            ?: sizes.firstOrNull { it.height <= 2160 }
            ?: sizes.firstOrNull()
            ?: Size(1920, 1080)
        cfg.width = s.width
        cfg.height = s.height
        // A rendered output height only makes sense below the camera size (and not for high-speed video).
        if (cfg.outH >= s.height || cfg.fps > 60) cfg.outH = 0
        fpsList = fpsFor(s)
        if (cfg.fps !in fpsList) cfg.fps = fpsList.lastOrNull { it <= 30 } ?: fpsList.first()
        cfg.iso = cfg.iso.coerceIn(isoRange.lower, isoRange.upper)
        chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)?.let {
            cfg.ev = cfg.ev.coerceIn(it.lower, it.upper)
        }
    }

    private fun previewSize(): Size {
        if (highSpeed) return Size(cfg.width, cfg.height)
        // PREVIEW button: always 1080p. Otherwise 1080p60 portrait keeps a 240p preview to save work.
        val maxH = if (cfg.exactPreview) 1080 else if (portraitHeavy()) 240 else cfg.previewP.coerceIn(240, 1080)
        val all = map?.getOutputSizes(SurfaceTexture::class.java)?.filter { if (cfg.openGate && cfg.mode == 0) it.width * 3 == it.height * 4 else it.width * 9 == it.height * 16 } ?: emptyList()
        val opts = all.filter { it.height <= maxH }
        return opts.maxByOrNull { it.width } ?: all.minByOrNull { it.width } ?: Size(1280, 720)
    }

    /** Shutter speeds (as 1/x) this camera can do at the current frame rate. */
    fun shutterOptions(): List<Int> {
        val er = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        if (cfg.mode == 1) {
            return listOf(1, 2, 4, 8, 15, 20, 30, 60, 100, 125, 250, 500, 1000, 2000, 4000, 8000).filter { d ->
                val ns = 1e9 / d
                er == null || (ns >= er.lower && ns <= er.upper)
            }
        }
        return listOf(24, 25, 30, 48, 50, 60, 96, 100, 120, 125, 240, 250, 500, 1000, 2000, 4000, 8000)
            .filter { d ->
                val ns = 1e9 / d
                d >= cfg.fps && (er == null || (ns >= er.lower && ns <= er.upper))
            }
    }

    /** Exposure compensation choices within +/-2 EV as (camera steps, label). */
    fun evOptions(): List<Pair<Int, String>> {
        val r = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: return listOf(0 to "+0.0")
        val out = ArrayList<Pair<Int, String>>()
        for (s in r.lower..r.upper) {
            val ev = s * evStepEv
            if (abs(ev) <= 2.01f) out.add(s to "%+.1f EV".format(ev))
        }
        return out
    }

    /** Zoom shortcut buttons that fit this camera's zoom range. */
    fun zoomPresets(): List<Float> =
        listOf(0.5f, 1f, 2f, 3f, 5f, 7f, 10f).filter { it <= zoomHi() + 0.01f && it >= zoomRange.lower - 0.01f && it <= zoomRange.upper + 0.01f }

    /** Highest zoom offered in the app: 10x on the all-lenses camera (ID 5), 7x elsewhere. */
    fun zoomHi(): Float = max(zoomRange.lower, min(zoomRange.upper, if (cfg.cameraId == LensStore.all) 10f else 7f))

    /** Lowest zoom the app offers on the slider (ID 5 can start at 0.5x when the camera reports it). */
    fun zoomLo(): Float = if (cfg.cameraId == LensStore.all) zoomRange.lower.coerceIn(0.5f, 1f) else 1f

    /** Cinematic shape actually being recorded (0 = the camera's own 16:9). Landscape, normal-speed video only. */
    fun effRatio(): Int {
        if (cfg.mode != 0 || highSpeed || cfg.openGate) return 0
        val r = tv.display?.rotation ?: Surface.ROTATION_90
        if (r == Surface.ROTATION_0 || r == Surface.ROTATION_180) return 0
        return cfg.ratio.coerceIn(0, Ratios.NAMES.size - 1)
    }

    /** Size of the recorded file. */
    fun outSize(): Size {
        val r = effRatio()
        // Rendered output (1440p / 3K from a larger camera size): same 16:9 picture, scaled by the GPU.
        val bh = if (cfg.outH in 1 until cfg.height) cfg.outH else cfg.height
        val bw = if (bh == cfg.height) cfg.width else ((bh * 16 / 9) / 2) * 2
        if (r == 0) return if (cfg.portrait) Size(bh, bw) else Size(bw, bh)
        return Size(bw, min(Ratios.heightFor(bw, r), bh))
    }

    // ---------- lifecycle ----------

    fun start() {
        if (released) return
        started = true
        if (device == null && tv.isAvailable) openCamera()
    }

    @Volatile private var openGen = 0 // also read by cameraExec
    private var openingAt = 0L

    /** Forgets any open or session setup still in progress, so its late or missing callback can't block the next one. */
    private fun dropPending() {
        openGen++
        openingAt = 0L
        configurationInFlight = false
        configurationPending = false
    }

    /** Full restart of a preview that has stopped delivering frames. */
    fun recover() {
        if (released || !started || recording || busy || rawJobs.get() > 0 || stopping || SystemClock.elapsedRealtime() - openingAt < 3000) return
        dropPending()
        closeSession()
        releaseRecorder()
        pendingOpen?.let { handler.removeCallbacks(it) }
        val open = Runnable { pendingOpen = null; if (started && device == null && tv.isAvailable) openCamera() }
        pendingOpen = open
        closeDeviceAsync()
        handler.postDelayed(open, 1500) // fallback if the close callback never comes
    }

    fun stop() {
        started = false
        dropPending()
        rackAnim?.cancel()
        cancelZoomPull()
        if (recording) stopRecordingBlocking()
        else if (stopping) try { stopExec.submit {}.get(4, TimeUnit.SECONDS) } catch (_: Exception) {}
        closeSession()
        releaseRecorder()
        // going to the background: wait for an open or close that is still running
        runCatching { cameraExec.submit {}.get(2, TimeUnit.SECONDS) }
        device?.close()
        device = null
        previewSurface?.release()
        previewSurface = null
        releasePreviewGl()
    }

    /**
     * Final Activity teardown. stop() is intentionally reusable across onPause/onResume;
     * release() is terminal and closes the controller-owned worker resources as well.
     */
    fun release() {
        if (released) return
        released = true
        stop()
        procExec.shutdown()
        zslEncoder.shutdown()
        segExec.shutdown()
        stopExec.shutdown()
        cameraExec.shutdown()
        cbThread.quitSafely()
    }

    /**
     * The blocking camera calls (open, and close on a lens change) run here, one at a time and in order, so an open can
     * never overtake a close. Camera callbacks are still delivered on the main thread, which owns all the state.
     */
    private val cameraExec = java.util.concurrent.Executors.newSingleThreadExecutor()

    private fun closeDeviceAsync() {
        val old = device ?: return
        device = null
        cameraExec.execute { runCatching { old.close() } }
    }

    /** Opens the next camera as soon as the old one reports closed. */
    @Volatile private var pendingOpen: Runnable? = null

    fun reopen() {
        if (recording || busy || rawJobs.get() > 0 || stopping) return
        manualFocus = false
        afLocked = false
        afRegion = null
        faceRegion = null
        zoom = 1f
        torch = false
        cancelZoomPull()
        dropPending()
        closeSession()
        releaseRecorder()
        pendingOpen?.let { handler.removeCallbacks(it) }
        val open = Runnable { pendingOpen = null; if (started && device == null && tv.isAvailable) openCamera() }
        pendingOpen = open
        closeDeviceAsync()
        handler.postDelayed(open, 1500) // fallback if the close callback never comes
    }

    fun reconfigure() {
        // Serialize asynchronous session changes. If Camera2 is still configuring, remember
        // only the latest requested settings and apply them after the current callback settles.
        if (recording || busy || rawJobs.get() > 0 || stopping || released || !started || reconfigurePosted) return
        reconfigurePosted = true
        handler.post {
            reconfigurePosted = false
            if (!started || recording || busy || stopping || released) return@post
            try {
                configureAndStart()
            } catch (e: Exception) {
                ui.onMessage("Camera reconfiguration failed: ${e.message}")
            }
        }
    }

    private var retries = 0
    private var retriedAt = 0L

    private fun retryOpen() {
        val now = SystemClock.elapsedRealtime()
        if (now - retriedAt > 15_000) retries = 0
        if (retries++ >= 3) { ui.onMessage("The camera keeps failing. Close other camera apps or restart the phone"); return }
        retriedAt = now
        handler.postDelayed({ if (started && device == null && tv.isAvailable) openCamera() }, 500L * retries)
    }

    private fun openCamera() {
        // only one open at a time: a second one makes the camera service report an error
        if (released || device != null || SystemClock.elapsedRealtime() - openingAt < 3000) return
        activePhysicalLensId = null
        if (cameraIds.isEmpty()) {
            ui.onMessage("No usable camera found")
            return
        }
        if (cfg.cameraId !in cameraIds) cfg.cameraId = cameraIds.firstOrNull { it == LensStore.main } ?: cameraIds.first()
        try {
            loadChars(cfg.cameraId)
            val mine = openGen
            openingAt = SystemClock.elapsedRealtime()
            val id = cfg.cameraId
            val callback = object : CameraDevice.StateCallback() {
                override fun onOpened(cd: CameraDevice) {
                    if (!started || mine != openGen) {
                        cd.close()
                        return
                    }
                    openingAt = 0L
                    device = cd
                    try {
                        configureAndStart()
                    } catch (e: Exception) {
                        ui.onMessage("Camera setup failed, retrying")
                        cd.close()
                        device = null
                        retryOpen()
                    }
                }

                override fun onClosed(cd: CameraDevice) {
                    pendingOpen?.let { handler.removeCallbacks(it); handler.post(it) }
                }

                override fun onDisconnected(cd: CameraDevice) {
                    if (mine == openGen) openingAt = 0L
                    cd.close()
                    if (device === cd) device = null
                    if (recording) stopRecording { } // keep what was filmed; the camera comes back with the next open
                }

                override fun onError(cd: CameraDevice, error: Int) {
                    cd.close()
                    if (device === cd) device = null
                    if (mine == openGen) {
                        openingAt = 0L
                        dropPending()
                        ui.onMessage("Camera error $error, restarting")
                        // stop and save the clip first: retrying would otherwise release and delete it
                        if (recording) stopRecording { retryOpen() } else retryOpen()
                    }
                }
            }
            cameraExec.execute {
                if (mine != openGen) return@execute // stopped or switched again while waiting
                try {
                    manager.openCamera(id, callback, handler)
                } catch (e: Exception) {
                    handler.post {
                        if (mine == openGen) {
                            openingAt = 0L
                            ui.onMessage("Couldn't open camera: ${e.message}")
                        }
                    }
                }
            }
        } catch (e: Exception) {
            openingAt = 0L
            ui.onMessage("Couldn't open camera: ${e.message}")
        }
    }

    // ---------- output files ----------

    private fun newOutput(): Output {
        val plain = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val smart = if (SmartName.on(tv.context)) SmartName.build(tv.context, SmartName.mode(cfg)) else null
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, (smart ?: "VID_$plain") + ".mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/Iris Cam/")
            put(MediaStore.Video.Media.DATE_TAKEN, System.currentTimeMillis())
            put(MediaStore.Video.Media.TITLE, smart ?: "VID_$plain")
            put(MediaStore.Video.Media.DESCRIPTION, "Iris Cam ${cfg.width}x${cfg.height} ${cfg.fps}fps")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = ctx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("MediaStore insert failed")
        val pfd = ctx.contentResolver.openFileDescriptor(uri, "rw")
            ?: throw IllegalStateException("Can't open output file")
        return Output(uri, pfd)
    }

    private fun finalizeOutput(o: Output) {
        lastClipUri = o.uri
        try {
            o.pfd.close()
        } catch (_: Exception) {
        }
        val v = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
        try {
            ctx.contentResolver.update(o.uri, v, null, null)
        } catch (_: Exception) {
        }
    }

    private fun discardOutput(o: Output) {
        try {
            o.pfd.close()
        } catch (_: Exception) {
        }
        try {
            ctx.contentResolver.delete(o.uri, null, null)
        } catch (_: Exception) {
        }
    }

    // ---------- recorder ----------

    private fun displayDegrees(): Int = when (tv.display?.rotation ?: Surface.ROTATION_90) {
        Surface.ROTATION_0 -> 0
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        else -> 270
    }

    private fun orientationHint(): Int {
        val sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val deg = displayDegrees()
        return if (isFront(cfg.cameraId)) (sensor + deg) % 360 else (sensor - deg + 360) % 360
    }

    private fun audioSourceId(): Int = when (cfg.audioSource) {
        1 -> MediaRecorder.AudioSource.MIC
        2 -> {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true") {
                MediaRecorder.AudioSource.UNPROCESSED
            } else {
                ui.onMessage("Unprocessed audio isn't supported here, using Camcorder")
                MediaRecorder.AudioSource.CAMCORDER
            }
        }
        else -> MediaRecorder.AudioSource.CAMCORDER
    }

    @Suppress("DEPRECATION") // Required for API 29–30; API 31+ uses the Context constructor.
    private fun prepareRecorder() {
        var rec: GlVideoRecorder? = null
        try {
            val audio = !highSpeed && cfg.micId != -2
            val os = outSize()
            val cropIt = effRatio() > 0
            // When GL is active in portrait mode, rotate the camera's landscape buffer
            // into a real portrait-sized encoder surface. Do not depend on MP4 rotation
            // metadata: some playback/inspection paths ignore it for Surface-input recordings.
            val initialPhysicalId = activePhysicalLensId
        val initialRgb = initialPhysicalId?.let { cfg.rgbByLens[it]?.split(',')?.mapNotNull { value -> value.trim().toIntOrNull() } }
        val gradeRed = initialRgb?.getOrNull(0)?.coerceIn(0, 200) ?: cfg.rgbRed
        val gradeGreen = initialRgb?.getOrNull(1)?.coerceIn(0, 200) ?: cfg.rgbGreen
        val gradeBlue = initialRgb?.getOrNull(2)?.coerceIn(0, 200) ?: cfg.rgbBlue
        val gradeLensId = initialPhysicalId ?: cfg.cameraId
        val sensorOut = cfg.sensorOutput
        // Portrait video records without a look.
        val pvEligible = portraitVideoActive()
        // Looks work together with Portrait video only at 1080p 30 fps (the heaviest load that still keeps up).
        val look = if (sensorOut || superSteadyActive() || (pvEligible && !portraitLooksAllowed())) 0 else cfg.filterId
        val fId = cfg.lookInFile(look)
        recFId = fId
        val logV = if (sensorOut || superSteadyActive() || cfg.openGate || (pvEligible && !portraitLooksAllowed())) 0 else cfg.logInFile(look)
        val rgbActive = !sensorOut && (gradeRed != 100 || gradeGreen != 100 || gradeBlue != 100)
            val videoContrast = if (sensorOut) 0 else (cfg.videoContrastByLens[gradeLensId] ?: cfg.videoContrast).coerceIn(0, 100)
            val renderedOut = cfg.outH in 1 until cfg.height
            val videoSat = if (sensorOut) 1f else cfg.videoSaturation / 100f
            val satOn = Math.abs(videoSat - 1f) > 0.001f
            if (pvEligible && !portraitLooksAllowed() && cfg.filterId > 0 && !sensorOut) {
                ui.onMessage("Portrait video: Looks work up to 1440p 30 fps; recording without the look")
            }
            if (cfg.portraitVideo && !pvEligible) {
                ui.onMessage("Portrait video works up to 4K at 30 fps, or 1080p at 60 fps; recording without it.")
            } else if (portraitLean()) {
                ui.onMessage("Portrait video at this size/frame rate: stabilization and noise reduction are switched off.")
            }
            val useGlRenderer = ToneFx.hlc > 0f || cropIt || superSteadyActive() || (cfg.gentleExposure && !cfg.manualExposure) || fId > 0 || logV > 0 || Perf.evGain != 1f || cfg.portrait || rgbActive || videoContrast > 0 ||
                renderedOut || pvEligible || satOn ||
                (Speech.burnIn && !highSpeed) // subtitles are drawn by the renderer
            // outSize() already returns swapped dimensions for gyro-selected portrait mode.
            // Keep the GL input in sensor landscape dimensions and the encoder target portrait.
            val portraitOutput = cfg.portrait && !cropIt
            val recorderSize = os
            if (portraitOutput && recorderSize.width >= recorderSize.height) {
                throw IllegalStateException("Portrait GL recording requires portrait encoder dimensions")
            }
            if (cfg.videoTenBit && !tenBitVideoSupported) {
                cfg.videoTenBit = false
                ui.onMessage("This phone or lens cannot record 10-bit: switched to 8-bit")
                ui.onStateChanged()
            }
            recTenBit = cfg.videoTenBit && !useGlRenderer && !highSpeed
            if (cfg.videoTenBit && !recTenBit) ui.onMessage("10-bit needs landscape, normal speed and no looks or effects: recording 8-bit")
            val gl = GlVideoRecorder(
                recorderSize.width, recorderSize.height, cfg.fps, cfg.bitrateMbps * 1_000_000, cfg.hevc || recTenBit, cfg.encMode,
                if (!forceDefaultProfile && !recTenBit) pickProfileLevel(cfg.hevc) else null,
                if (audio) audioSourceId() else -1, if (audio) findMic() else null,
                // GL output is physically upright (portrait too): keep metadata at zero so players don't rotate twice
                if (cropIt || portraitOutput) 0 else orientationHint(),
                locationProvider?.invoke()?.let { Pair(it.latitude.toFloat(), it.longitude.toFloat()) },
                SPLIT_BYTES,
                firstOutput = { newOutput().also { out = it }.pfd.fileDescriptor },
                nextOutput = {
                    try {
                        val n = newOutput(); synchronized(outLock) { nextOut = n }; n.pfd.fileDescriptor
                    } catch (e: Exception) {
                        handler.post { ui.onMessage("Auto-split failed: ${e.message}") }
                        null
                    }
                },
                onSplit = {
                    // swap at once on the encoder thread (a stop right now must see the new file); finish the old one later
                    val done = synchronized(outLock) { val d = out; out = nextOut; nextOut = null; d }
                    handler.post {
                        done?.let { finalizeOutput(it) }
                        ui.onMessage("Auto-split: new file started")
                    }
                },
                onError = { msg ->
                    handler.post {
                        ui.onMessage(msg)
                        if (recording && recorder === rec) stopRecording()
                    }
                },
                tenBit = recTenBit
            )
            gl.onAudioLost = { msg -> handler.post { ui.onMessage(msg) } }
            gl.prepare()
            rec = gl
            recorder = gl
            if (useGlRenderer) {
                val rot = tv.display?.rotation ?: Surface.ROTATION_90
                val stab = if (superSteadyGyro()) {
                    val so = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                    GyroStabilizer(
                        ctx, cfg.width, cfg.height, focalPixels(cfg.width), so, superSteadyCrop(), cfg.superSteadyInvert, 0.8,
                        { if (liveSkewNs > 0L) liveSkewNs else 18_000_000L } // typical readout time when the camera doesn't report it
                    ).takeIf { it.available }?.also { it.start(); gyroStab = it }
                } else null
                val matrix = if (fId > 0 || rgbActive) Look.videoFilterMatrix(
                    if (logV > 0) 0 else fId, CineLut.strength(fId, cfg.filterIntensity), gradeRed, gradeGreen, gradeBlue
                ) else null
                crop = CropRenderer(
                    gl.surface, recorderSize.width, recorderSize.height, cfg.width, cfg.height, rot,
                    fullFrame = !cropIt, filterMatrix = matrix,
                    effectId = if (fId > 0) fId else 0,
                    effectStrength = CineLut.strength(fId, cfg.filterIntensity) / 100f,
                    contrastStrength = videoContrast / 100f,
                    // Match workflow #497: rely on SurfaceTexture's upright transform.
                    portraitOutput = portraitOutput,
                    // Route GL failures back to the UI thread so a failed portrait frame path
                    // cannot leave a seemingly active recording that contains frozen/black video.
                    onRenderError = { reason ->
                        handler.post {
                            if (recording) stopRecording()
                            ui.onMessage("Video rendering failed; recording stopped to avoid a corrupted clip. $reason")
                        }
                    },
                    lut = if (logV > 0) CineLut.stack(logV, fId, CineLut.strength(fId, cfg.filterIntensity) / 100f,
                        if (fId > 0) Look.videoFilterMatrix(fId, cfg.filterIntensity, 100, 100, 100) else null)
                    else if (fId > 0) CineLut.get(fId, lutFlat())
                    else null,
                    filmGrain = FilmFx.grain(fId),
                    filmArt = FilmFx.artifacts(fId),
                    lutStrength = if (logV > 0) 1f else if (adaptiveLutOn()) lutStrengthNow else CineLut.strength(fId, cfg.filterIntensity) / 100f,
                    // Blur radius is fixed at the 12% maximum; the live strength (0..1 of that) follows the focus
                    // slider, lens and face count (see tickPortraitRamp).
                    portraitBlur = if (pvEligible && !PhotoEyeBlur.videoEye) portraitMaxPct() / 100f else 0f,
                    portraitSubject = false,
                    saturation = videoSat,
                    expectedFps = cfg.fps,
                    onFrameDrop = { n -> onDropped(n) },
                    segmentWhen = { !analysisPaused && (recording || grade.exact || (grade.portraitPeak && grade.peak > 0)) },
                    maskSink = { m, w, h -> grade.publishMask(m, w, h) },
                    stabilizer = stab,
                    centerCrop = if (stab == null) superSteadyCrop() else 1f,
                    midExposureNs = { liveExpNs / 2 + liveSkewNs / 2 }
                )
            }
        } catch (e: Exception) {
            recorder = null
            try {
                rec?.release()
            } catch (_: Exception) {
            }
            out?.let { discardOutput(it) }
            out = null
            throw e
        }
    }

    private var recFId = 0
    private var forceDefaultProfile = false
    private var recTenBit = false // the recorder that is set up now takes 10-bit HLG

    val tenBitVideoSupported: Boolean get() = Build.VERSION.SDK_INT >= 33 &&
        chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT) == true &&
        chars.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)
            ?.supportedProfiles?.contains(DynamicRangeProfiles.HLG10) == true &&
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { c ->
            c.isEncoder && c.supportedTypes.any { it.equals("video/hevc", true) } &&
                c.getCapabilitiesForType("video/hevc").profileLevels.any { it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 }
        }

    /** Best profile/level pair the phone's hardware encoder offers: H.264 High or H.265 Main, highest level. */
    private fun pickProfileLevel(hevc: Boolean): Pair<Int, Int>? = try {
        val mime = if (hevc) "video/hevc" else "video/avc"
        val want = if (hevc) MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
        else MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
        var level = -1
        for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
            if (!info.isEncoder || info.isSoftwareOnly || !info.supportedTypes.any { it.equals(mime, true) }) continue
            for (pl in info.getCapabilitiesForType(mime).profileLevels) {
                if (pl.profile != want) continue
                // H.265: Main tier levels only (the High tier is a different, bigger bit-rate class)
                if (hevc && (pl.level and 0xAAAAAAAA.toInt()) != 0) continue
                if (pl.level > level) level = pl.level
            }
            if (level > 0) break
        }
        if (level > 0) Pair(want, level) else null
    } catch (_: Throwable) {
        null
    }

    fun lutFlat(): Boolean = false

    /** Edge enhancement: 0 = Off, 1 = camera default (left alone), 2 = High quality. */
    private fun applyEdgeMode(b: CaptureRequest.Builder, level: Int) {
        when (level) {
            0 -> pick(
                b, CaptureRequest.EDGE_MODE, CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES,
                listOf(CameraMetadata.EDGE_MODE_OFF)
            )
            2 -> pick(
                b, CaptureRequest.EDGE_MODE, CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES,
                listOf(CameraMetadata.EDGE_MODE_HIGH_QUALITY, CameraMetadata.EDGE_MODE_FAST)
            )
            else -> {}
        }
    }

    /**
     * Image > Sensor output: asks the camera for the least processed frames it will give an app
     * (no chromatic-aberration correction and a plain sRGB tone curve instead of the phone's own).
     * Noise reduction, edge enhancement and EIS are switched off where they are requested.
     */
    private fun applySensorOutputRequest(b: CaptureRequest.Builder) {
        if (!cfg.sensorOutput) return
        pick(
            b, CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE,
            CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES,
            listOf(CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_OFF)
        )
        val modes = chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)
        if (modes?.contains(CameraMetadata.TONEMAP_MODE_PRESET_CURVE) == true) {
            b.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_PRESET_CURVE)
            b.set(CaptureRequest.TONEMAP_PRESET_CURVE, CameraMetadata.TONEMAP_PRESET_CURVE_SRGB)
        }
    }

    /** A colour profile expects plain sRGB from the camera, not the phone's own tone curve. */
    private fun applyColourCurve(b: CaptureRequest.Builder) {
        if (cfg.sensorOutput || (cfg.logInFile(cfg.filterId) == 0 && !ColourProfiles.isColour(cfg.filterId))) return
        val modes = chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)
        if (modes?.contains(CameraMetadata.TONEMAP_MODE_PRESET_CURVE) == true) {
            b.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_PRESET_CURVE)
            b.set(CaptureRequest.TONEMAP_PRESET_CURVE, CameraMetadata.TONEMAP_PRESET_CURVE_SRGB)
        }
    }

    /** Portrait video is on and the format allows it (1080p or below, 30 fps or less). */
    fun portraitVideoActive(): Boolean {
        val outH = if (cfg.outH in 1 until cfg.height) cfg.outH else cfg.height
        // 4K / 3K / 1440p / 1080p at 30 fps, or 1080p at 60 fps
        return cfg.portraitVideo && cfg.mode == 0 && !highSpeed && !cfg.superSteady && outH <= 2160 &&
            (cfg.fps <= 30 || (cfg.fps <= 60 && outH <= 1080))
    }

    /** Looks (and LUTs) stay available with Portrait video up to 1440p at 30 fps. 1080p 60 fps records without a look. */
    fun portraitLooksAllowed(): Boolean {
        val outH = if (cfg.outH in 1 until cfg.height) cfg.outH else cfg.height
        return outH <= 1440 && cfg.fps <= 30
    }

    /** Only above 1440p does portrait video run with stabilization and noise reduction fully off. 1440p30 and 1080p60 keep stabilization. */
    /** 1080p 60 fps portrait video: noise reduction, face autofocus and eye autofocus are switched off to keep up. */
    fun portraitHeavy(): Boolean = cfg.mode == 0 && portraitVideoActive() && cfg.fps > 30

    fun portraitLean(): Boolean {
        val outH = if (cfg.outH in 1 until cfg.height) cfg.outH else cfg.height
        return portraitVideoActive() && outH > 1440
    }

    /** Sensor output with "Disable stabilization" ticked. */
    private fun stabOffForSensor(): Boolean = (cfg.sensorOutput && cfg.sensorDisableStab) || portraitLean() || superSteadyGyro()

    private fun releasePreviewGl() {
        val r = previewGl
        previewGl = null
        grade.srcW = 0; grade.srcH = 0 // the Bluetooth monitor must not wait on a renderer that is gone
        try {
            r?.release()
        } catch (_: Throwable) {
        }
    }

    /**
     * The camera's preview target. Normally the GPU preview renderer's input (which draws the look,
     * focus peaking and false colour onto the TextureView); if that can't be created, or for
     * constrained high-speed sessions, the TextureView's own surface as before.
     */
    private fun makePreviewSurface(st: SurfaceTexture, ps: Size): Surface {
        releasePreviewGl()
        if (!highSpeed) {
            try {
                // The camera's buffers are rotated to upright by the SurfaceTexture transform while they are
                // sampled, so the picture drawn onto the TextureView has width and height swapped.
                val sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                val swap = sensor == 90 || sensor == 270
                val outW = if (swap) ps.height else ps.width
                val outH = if (swap) ps.width else ps.height
                st.setDefaultBufferSize(outW, outH)
                val r = PreviewRenderer(st, ps.width, ps.height, grade, outW, outH)
                val s = r.input
                if (s != null) {
                    previewGl = r
                    // Drop any colour filter left on the TextureView by the plain preview, otherwise the look
                    // would be applied twice (filter + shader) and the picture looks over-saturated.
                    ui.onPreviewGl(true)
                    return s
                }
                r.release()
            } catch (_: Throwable) {
            }
        }
        // Plain preview: the camera writes straight into the TextureView in its own size.
        st.setDefaultBufferSize(ps.width, ps.height)
        ui.onPreviewGl(false)
        return Surface(st)
    }

    private fun releaseRecorder() {
        if (recording) { // a clip is still being written: stop and save it instead of deleting it
            stopRecordingBlocking()
            return
        }
        recorder?.let {
            // stopping the encoders and the microphone takes a moment: keep that off the main thread
            releaseExec.execute {
                try { it.reset() } catch (_: Exception) { }
                try { it.release() } catch (_: Exception) { }
            }
        }
        recorder = null
        recSurface = null
        crop?.release()
        crop = null
        gyroStab?.stop()
        gyroStab = null
        val (o, n) = synchronized(outLock) { val a = out; val b = nextOut; out = null; nextOut = null; a to b }
        o?.let { discardOutput(it) }
        n?.let { discardOutput(it) }
    }

    private fun closeSession() {
        // Invalidate callbacks before tearing down the old mode's outputs.
        gen++
        val oldSession = session
        session = null
        try {
            oldSession?.stopRepeating()
        } catch (_: Exception) {
        }
        try {
            oldSession?.abortCaptures()
        } catch (_: Exception) {
        }
        try {
            oldSession?.close()
        } catch (_: Exception) {
        }

        // Release outputs only after asking Camera2 to stop using the old session.
        try {
            previewSurface?.release()
        } catch (_: Exception) {
        }
        previewSurface = null
        releasePreviewGl()
        try {
            reader?.close()
        } catch (_: Exception) {
        }
        reader = null
        val waiting = preQueue.isNotEmpty()
        dropPreFrames()
        zsl?.let { old -> zsl = null; cbHandler.post { old.close() } }
        synchronized(lock) {
            val dropped = shot != null || waiting
            try {
                shot?.image?.close()
            } catch (_: Exception) {
            }
            shot = null
            // the pending picture is gone, so the shutter and lens switching must not wait for it
            if (dropped) {
                busy = false
                handler.post { releaseFlashFocus(); ui.onBusy(false) }
            }
        }
    }

    // ---------- session ----------

    private fun configureAndStart() {
        if (configurationInFlight) {
            configurationPending = true
            return
        }
        configurationInFlight = true
        try {
            configureAndStartInternal()
        } catch (e: Exception) {
            finishConfiguration()
            ui.onMessage("Camera setup failed: ${e.message}")
        }
    }

    private fun finishConfiguration() {
        configurationInFlight = false
        if (configurationPending && started && !released) {
            configurationPending = false
            handler.post { configureAndStart() }
        } else if (!started || released) {
            configurationPending = false
        }
    }

    private fun configureAndStartInternal() {
        if (!started) {
            finishConfiguration()
            return
        }
        val cd = device ?: run {
            finishConfiguration()
            return
        }
        closeSession()
        releaseRecorder()
        resetRamps()
        aeLock = false
        awbLock = false
        afLocked = false
        afRegion = null
        faceRegion = null
        if (cfg.mode == 1) {
            configurePhoto(cd)
            return
        }
        try {
            validateConfig()
        } catch (e: Exception) {
            ui.onMessage("Config error: ${e.message}")
            finishConfiguration()
            return
        }
        val st = tv.surfaceTexture ?: run {
            finishConfiguration()
            return
        }

        forceDefaultProfile = false
        try {
            prepareRecorder()
        } catch (e: Exception) {
            var ok = false
            if (cfg.videoTenBit) {
                cfg.videoTenBit = false
                ui.onMessage("10-bit recording could not start: switched to 8-bit")
                ui.onStateChanged()
            }
            // The explicit profile/level can be refused by some encoders: retry once with the phone's own default.
            forceDefaultProfile = true
            try {
                prepareRecorder()
                ok = true
            } catch (_: Exception) {
            }
            if (!ok && cfg.hevc) {
                cfg.hevc = false
                ui.onMessage("H.265 isn't available with these settings, using H.264")
                try {
                    prepareRecorder()
                    ok = true
                } catch (_: Exception) {
                }
            }
            if (!ok) {
                val hint = if (cfg.fps > 30 && cfg.height >= 2160) " (try 4K30, this phone's encoder may not do 4K60)" else ""
                ui.onMessage("Recorder setup failed: ${e.message}$hint")
                finishConfiguration()
                return
            }
        }

        val ps = previewSize()
        lastPreview = ps
        st.setDefaultBufferSize(ps.width, ps.height)
        val preview = makePreviewSurface(st, ps)
        previewSurface = preview
        val rs = (crop?.input ?: recorder?.surface) ?: run {
            finishConfiguration()
            return
        }
        recSurface = rs
        ui.onPreviewSize(ps.width, ps.height)

        startVideoSession(cd, preview, rs, ++gen)
    }

    @Suppress("DEPRECATION")
    private fun startVideoSession(cd: CameraDevice, preview: Surface, rs: Surface, my: Int) {
        if (my != gen) return
        val cb = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (my != gen || device !== cd) {
                    s.close()
                    finishConfiguration()
                    return
                }
                session = s
                try {
                    refreshTransform()
                    updateRepeating()
                    ui.onReady()
                } catch (e: Exception) {
                    ui.onMessage("Preview setup failed: ${e.message}")
                } finally {
                    finishConfiguration()
                }
            }

            override fun onConfigureFailed(s: CameraCaptureSession) {
                s.close()
                if (recTenBit) {
                    cfg.videoTenBit = false
                    ui.onMessage("The camera refused 10-bit: switched to 8-bit. Reopen the camera to continue")
                    ui.onStateChanged()
                } else ui.onMessage("Camera rejected this resolution / fps / lens combo")
                finishConfiguration()
            }
        }
        try {
            if (highSpeed) {
                cd.createConstrainedHighSpeedCaptureSession(listOf(preview, rs), cb, handler)
            } else if (recTenBit && Build.VERSION.SDK_INT >= 33) {
                val profiles = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)!!
                val allowed = profiles.getProfileCaptureRequestConstraints(DynamicRangeProfiles.HLG10)
                val video = OutputConfiguration(rs).apply { dynamicRangeProfile = DynamicRangeProfiles.HLG10 }
                val view = OutputConfiguration(preview).apply {
                    if (allowed.isNotEmpty() && DynamicRangeProfiles.STANDARD !in allowed) dynamicRangeProfile = DynamicRangeProfiles.HLG10
                }
                cd.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(view, video),
                    { handler.post(it) }, cb))
            } else {
                cd.createCaptureSession(listOf(preview, rs), cb, handler)
            }
        } catch (e: Exception) {
            ui.onMessage("Session error: ${e.message}")
            finishConfiguration()
        }
    }

    /**
     * TextureView shows camera buffers as if the phone were held in portrait, so in landscape the
     * picture comes out turned 90 degrees. This is the standard Camera2 correction.
     */
    /** Re-fit the preview after the screen turned, without restarting the camera. */
    fun refreshPreviewLayout() {
        ui.onPreviewSize(lastPreview.width, lastPreview.height)
        refreshTransform()
    }

    fun refreshTransform() {
        val vw = tv.width.toFloat()
        val vh = tv.height.toFloat()
        if (vw == 0f || vh == 0f) return
        val rot = tv.display?.rotation ?: Surface.ROTATION_90
        val m = Matrix()
        val viewRect = RectF(0f, 0f, vw, vh)
        val bufferRect = RectF(0f, 0f, lastPreview.height.toFloat(), lastPreview.width.toFloat())
        val cx = viewRect.centerX()
        val cy = viewRect.centerY()
        if (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) {
            bufferRect.offset(cx - bufferRect.centerX(), cy - bufferRect.centerY())
            m.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
            val scale = max(vh / lastPreview.height, vw / lastPreview.width)
            m.postScale(scale, scale, cx, cy)
            m.postRotate(90f * (rot - 2), cx, cy)
        } else if (rot == Surface.ROTATION_180) {
            m.postRotate(180f, cx, cy)
        }
        tv.setTransform(m)
    }

    // ---------- capture request ----------

    private fun pickRange(): Range<Int>? {
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?: return null
        return ranges.filter { it.upper == (if (cfg.mode == 1) minOf(cfg.fps, 30) else cfg.fps) }.maxByOrNull { it.lower }
    }

    private fun hsRange(): Range<Int>? {
        val m = map ?: return null
        return m.getHighSpeedVideoFpsRangesFor(Size(cfg.width, cfg.height))
            .filter { it.upper == cfg.fps }.maxByOrNull { it.lower }
    }

    private fun pick(
        b: CaptureRequest.Builder,
        key: CaptureRequest.Key<Int>,
        avail: CameraCharacteristics.Key<IntArray>,
        prefs: List<Int>
    ) {
        val a = chars.get(avail) ?: return
        prefs.firstOrNull { a.contains(it) }?.let { b.set(key, it) }
    }

    private fun buildRequest(): CaptureRequest.Builder? {
        val cd = device ?: return null
        val preview = previewSurface ?: return null
        val rs = recSurface ?: return null
        val b = cd.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        WbStore.apply(tv.context, b, cfg.cameraId)
        b.addTarget(preview)
        b.addTarget(rs)

        (if (highSpeed) hsRange() else pickRange())?.let {
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
        }

        // ----- focus -----
        if (manualFocus && minFocusDiopters > 0f) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focusFraction * focusRangeDiopters)
        } else if (afLocked && afLockDiopters >= 0f && minFocusDiopters > 0f) {
            // FOCUS LOCK: the lens is parked at the distance it had; no autofocus can move it
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, afLockDiopters)
        } else {
            val modes = when {
                afLocked -> listOf(CameraMetadata.CONTROL_AF_MODE_AUTO)
                // While recording, always use the video AF mode: it moves the lens gently instead of snapping
                // (the "fast" picture mode hunts, which shows as focus pulses when a subject turns).
                (cfg.afFast || (cfg.fastMovingObjects && cfg.mode == 1)) && !recording -> listOf(
                    CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
                    CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                )
                else -> listOf(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            }
            pick(b, CaptureRequest.CONTROL_AF_MODE, CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES, modes)
            if (!highSpeed && (chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0) {
                (afRegion ?: if (cfg.faceAf && !pointingVertical && !portraitHeavy() && !superSteadyActive() && !analysisPaused) faceRegion else null)?.let {
                    b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(it))
                }
            }
        }
        if (highSpeed) return b // constrained high-speed sessions only accept a small set of keys

        // ----- zoom -----
        if (Build.VERSION.SDK_INT >= 30 && cfg.zoomMethod == 0) {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
        } else {
            chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.let { a ->
                val w = (a.width() / max(zoom, 1f)).toInt()
                val h = (a.height() / max(zoom, 1f)).toInt()
                val l = a.left + (a.width() - w) / 2
                val t = a.top + (a.height() - h) / 2
                b.set(CaptureRequest.SCALER_CROP_REGION, Rect(l, t, l + w, t + h))
            }
        }

        // ----- exposure -----
        if (cfg.manualExposure) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            var ns = cfg.shutterNs()
            chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let {
                ns = ns.coerceIn(it.lower, it.upper)
            }
            var isoNow = cfg.iso.coerceIn(isoRange.lower, isoRange.upper)
            if (cfg.gentleExposure) {
                // Gentle Exposure Shift: shutter and ISO glide (in log space, like stops) to their new values over 3 s.
                val wanted = ns
                ns = Math.exp(ramp(rampNs, Math.log(ns.toDouble()))).toLong()
                if (abs(ns - wanted) > wanted / 100) ns = flickerSafe(ns)
                isoNow = Math.round(Math.exp(ramp(rampIso, Math.log(isoNow.toDouble()))) / 2.0).toInt() * 2
                chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let { ns = ns.coerceIn(it.lower, it.upper) }
                isoNow = isoNow.coerceIn(isoRange.lower, isoRange.upper)
            }
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, ns)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, isoNow)
        } else if (gaOn && recording) {
            // gentle auto exposure: the app glides the exposure itself (see gaStep)
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            val (gns, giso) = gaValues()
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, gns)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, giso)
        } else {
            val evTarget = effectiveEv()
            val evNow = if (cfg.gentleExposure) ramp(rampEv, evTarget.toDouble()).roundToInt().coerceIn(evRange.lower, evRange.upper) else evTarget
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evNow)
            applyMetering(b)
            // Auto exposure stays live while recording; only the user's exposure lock button holds it.
            if (aeLock && aeLockAvail) b.set(CaptureRequest.CONTROL_AE_LOCK, true)
        }
        // White balance is fixed for the whole clip once recording has started
        if ((awbLock || recAwbHold) && awbLockAvail) b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
        if (torch && flashAvail) applyTorch(b) // at the chosen brightness
        pick(
            b, CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,
            CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES,
            listOf(
                when (cfg.antiband) {
                    1 -> CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_50HZ
                    2 -> CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_60HZ
                    3 -> CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_OFF
                    else -> CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO
                }
            )
        )

        // Keep the selected noise-reduction behaviour. Edge enhancement follows the Image > Edge
        // enhancement setting (default Off, as before). Sensor output switches both off.
        pick(
            b, CaptureRequest.NOISE_REDUCTION_MODE,
            CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES,
            if (cfg.nrOff || (cfg.sensorOutput && cfg.sensorDisableNr) || portraitLean() || portraitHeavy()) listOf(CameraMetadata.NOISE_REDUCTION_MODE_OFF, CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL)
            else if (cfg.videoNr == 1) listOf(CameraMetadata.NOISE_REDUCTION_MODE_FAST, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
            else listOf(CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY, CameraMetadata.NOISE_REDUCTION_MODE_FAST)
        )
        applyEdgeMode(b, if (cfg.sensorOutput) 0 else if (zoom > 5f && cfg.edgeLevel == 0) 1 else cfg.edgeLevel)
        applySensorOutputRequest(b)
        if (portraitHeavy()) {
            // 1080p 60 portrait: chromatic aberration correction is switched off to save processing time
            pick(
                b, CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE,
                CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES,
                listOf(CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_OFF)
            )
        }

        // 0 = Off, 1 = EIS only, 2 = EIS + OIS, 3 = OIS only. Each mode is requested independently.
        pick(
            b, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
            CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION,
            listOf(if ((cfg.stab == 2 || cfg.stab == 3) && !stabOffForSensor()) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF)
        )
        pick(
            b, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES,
            listOf(if ((cfg.stab == 1 || cfg.stab == 2) && !stabOffForSensor()) CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                else CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        )

        applyColourCurve(b)

        // ----- face detection for face-priority AF -----
        if ((cfg.faceAf || cfg.mode == 1 || cfg.portraitVideo) && faceAfSupported) {
            b.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE)
        }

        return b
    }

    // ---- scene aware LUT strength: outdoors 25%, indoors 35% ----
    /** Master portrait is on (set by the UI): its LUT adapts in photo and video. */
    @Volatile var masterOn = false
    @Volatile var lutStrengthNow = 0.35f
    private var sceneEv = Double.NaN
    private var sceneOutdoor = false
    private var lutTickMs = 0L
    val sceneIsOutdoor: Boolean get() = sceneOutdoor


    /** True when the current look is a LUT whose strength follows the scene. */
    fun adaptiveLutOn(): Boolean {
        if (cfg.logInFile(cfg.filterId) > 0 || cfg.filterId <= 0 || ColourProfiles.isColour(cfg.filterId) || CineLut.get(cfg.filterId, lutFlat()) == null) return false
        return masterOn || (cfg.mode == 0 && cfg.autoLut)
    }

    /**
     * Indoor / outdoor from the exposure the camera chose: EV100 = log2(N^2 / t) - log2(ISO / 100). Daylight outdoors
     * is above about EV 11, a lit room below about EV 9.5; between the two the last answer stays (no flicker).
     */
    private fun sceneTick(res: TotalCaptureResult) {
        val exp = res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return
        val iso = res.get(CaptureResult.SENSOR_SENSITIVITY) ?: return
        if (exp <= 0L || iso <= 0) return
        val ap = (res.get(CaptureResult.LENS_APERTURE) ?: 1.8f).toDouble()
        val ev = Math.log(ap * ap / (exp / 1e9)) / Math.log(2.0) - Math.log(iso / 100.0) / Math.log(2.0)
        sceneEv = if (sceneEv.isNaN()) ev else sceneEv + (ev - sceneEv) * 0.05
        if (!sceneOutdoor && sceneEv > 11.0) sceneOutdoor = true
        else if (sceneOutdoor && sceneEv < 9.5) sceneOutdoor = false
        val now = SystemClock.elapsedRealtime()
        if (now - lutTickMs < 100L) return
        lutTickMs = now
        val target = if (sceneOutdoor) 0.25f else 0.35f
        lutStrengthNow += (target - lutStrengthNow) * 0.04f // eases over a few seconds, never jumps
        if (adaptiveLutOn()) {
            crop?.lutStrength = lutStrengthNow
            grade.lutStrength = lutStrengthNow
        }
    }

    // ---- super steady: gyro stabilization (record 4K, stabilize, output 1080p) ----
    private var gyroStab: GyroStabilizer? = null
    @Volatile private var liveSkewNs = 0L

    /**
     * Why Super steady cannot run with the current camera / format, or null when it can.
     * Subtle: the camera's own EIS + OIS output at 1440p, cropped in to 1080p. Heavy: 3K, gyro stabilization with rolling
     * shutter correction (camera EIS / OIS off), cropped in to 1080p.
     */
    fun superSteadyProblem(): String? {
        if (cfg.mode != 0) return "Super steady is for video"
        if (cfg.outH != 1080 || cfg.height <= 1080) return "Super steady records a larger picture and saves 1080p"
        if (cfg.fps > 30) return "Super steady works up to 30 fps"
        if (cfg.superSteadyHeavy) {
            if (isFrontCamera(cfg.cameraId)) return "Heavy needs a rear camera"
            val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as android.hardware.SensorManager
            if (sm.getDefaultSensor(android.hardware.Sensor.TYPE_GYROSCOPE) == null) return "This phone has no gyroscope"
            if (chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) != CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME)
                return "This camera's clock cannot be matched to the gyro"
        }
        return null
    }

    fun superSteadyActive(): Boolean = false // removed for now

    /** Heavy: the app stabilizes with the gyro, so the camera's own stabilization must be off. */
    fun superSteadyGyro(): Boolean = superSteadyActive() && cfg.superSteadyHeavy

    /** Subtle: the camera's EIS + OIS picture, cropped in. */
    private fun superSteadyCrop(): Float = if (superSteadyActive()) cfg.height / 1080f else 1f

    /** Focal length in pixels of the recorded stream (including zoom), from the lens intrinsics or focal length + sensor size. */
    private fun focalPixels(streamW: Int): Float {
        val active = chars.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)
            ?: chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val aw = (active?.width() ?: streamW).toFloat()
        var fx = chars.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)?.getOrNull(0) ?: 0f
        if (fx <= 1f) {
            val fl = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 5f
            val sw = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width ?: 6.4f
            fx = fl / sw * aw
        }
        return fx * (streamW / aw) * max(1f, zoom)
    }

    /** True while a settings panel covers the screen: face / eye AF, segmentation and the LUT preview rest meanwhile. */
    @Volatile var analysisPaused = false
        private set

    fun setAnalysisPaused(p: Boolean) {
        if (analysisPaused == p) return
        analysisPaused = p
        if (!released && session != null && !recording) updateRepeating()
    }

    // ---- white balance: fixed from the moment recording starts ----
    @Volatile private var recAwbHold = false
    /** True while white balance is held because a clip is recording (shown as AWB LOCK). */
    val awbHeld: Boolean get() = recAwbHold

    // ---- gentle auto exposure (Tools > Gentle exposure shift) ----
    // While recording in auto exposure the picture is not frozen at one exposure: the preview's average brightness is
    // watched, and when the scene gets brighter or darker the exposure follows it, easing in over about 3 seconds
    // (exponential glide, time constant 1 s), with a dead band so small changes are ignored and nothing hunts.
    private var gaOn = false
    private var gaApplied = 0.0      // ln(exposure time ns * ISO) currently sent
    private var gaFrom = 0.0
    private var gaTo = 0.0
    private var gaRampStart = 0L     // 0 = holding, otherwise start of the current 3 s move
    private var gaNsBase = 0L        // shutter at the start of the clip; ISO moves first, the shutter only when ISO runs out
    private var gaRefLuma = -1f
    private var gaMeasureAt = 0L
    private var gaEvRef = 0f         // hardware EV the slider showed when the current exposure was set
    private var gaRefReset = false
    private var gaTickPosted = false

    private fun gaStart() {
        gaOn = cfg.mode == 0 && cfg.gentleExposure && cfg.antiband in 1..2 && !cfg.manualExposure && !highSpeed && liveExpNs > 0L && liveIso > 0
        if (!gaOn) return
        gaApplied = Math.log(liveExpNs.toDouble() * liveIso)
        gaFrom = gaApplied
        gaTo = gaApplied
        gaRampStart = 0L
        gaNsBase = flickerSafe(liveExpNs)
        gaRefLuma = -1f
        gaMeasureAt = 0L
        gaEvRef = cfg.ev * evStepEv
        gaRefReset = false
        grade.wantClipStats = true
        gaScheduleTick()
    }

    private fun gaScheduleTick() {
        if (gaTickPosted || !gaOn) return
        gaTickPosted = true
        handler.postDelayed({
            gaTickPosted = false
            if (!released && recording && gaOn) {
                gaStep()
                updateRepeating()
                gaScheduleTick()
            }
        }, 33L)
    }

    private fun gaBeginMove(toLn: Double) {
        val range = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        var t = toLn
        if (range != null) {
            val lo = Math.log(range.lower.toDouble() * isoRange.lower)
            val hi = Math.log(range.upper.toDouble().coerceAtMost(1e9 / cfg.fps.coerceAtLeast(1)) * isoRange.upper)
            t = t.coerceIn(lo, hi)
        }
        if (Math.abs(t - gaApplied) < 0.02) return
        gaFrom = gaApplied
        gaTo = t
        gaRampStart = SystemClock.elapsedRealtime()
    }

    /**
     * Every change of exposure is ONE move of exactly 2 seconds with an ease-in / ease-out curve, like the focus and zoom
     * racks. A move starts when the exposure slider is changed, or when the scene brightness (watched through the
     * preview statistics) has drifted by about half a stop from what it was; while a move runs nothing new starts.
     */
    private fun gaStep() {
        if (aeLock) return // exposure lock holds the current values
        val now = SystemClock.elapsedRealtime()
        if (gaRampStart != 0L) {
            val t = ((now - gaRampStart) / 500.0).coerceIn(0.0, 1.0)
            val e = t * t * (3.0 - 2.0 * t)
            gaApplied = gaFrom + (gaTo - gaFrom) * e
            if (t >= 1.0) {
                gaRampStart = 0L
                gaApplied = gaTo
                gaMeasureAt = now + 250L // let the new exposure show in the statistics before measuring again
                if (gaRefReset) {
                    gaRefLuma = -1f // after a slider move the new brightness becomes the reference
                    gaRefReset = false
                }
            }
            return
        }
        // 1) the exposure slider (compensation) moved: go there in one 3 s move
        val evNow = cfg.ev * evStepEv
        if (Math.abs(evNow - gaEvRef) > 0.01f) {
            gaApplied += (evNow - gaEvRef) * Math.log(2.0) // the slider is applied at once
            gaMeasureAt = now + 600L
            gaEvRef = evNow
            gaRefReset = true
            return
        }
        // 2) the scene got brighter or darker: follow it in one 2 s move (needs the preview statistics)
        if (grade.meanLuma < 0f || now - gaMeasureAt < 400L) return
        gaMeasureAt = now
        val luma = grade.meanLuma.coerceAtLeast(0.01f) // near black must still be able to brighten
        if (gaRefLuma < 0f) {
            gaRefLuma = luma
            return
        }
        // brightness is display-referred, so convert the ratio to linear light (about gamma 2.2) in stops
        val errStops = 2.2 * Math.log((gaRefLuma / luma).toDouble()) / Math.log(2.0)
        if (Math.abs(errStops) >= 0.3) gaBeginMove(gaApplied + errStops.coerceIn(-3.0, 3.0) * Math.log(2.0))
    }

    /** Exposure time and ISO for the current glide value: ISO moves first, the shutter only once ISO hits its limit. */
    private fun gaValues(): Pair<Long, Int> {
        val total = Math.exp(gaApplied)
        var ns = gaNsBase.toDouble()
        var iso = total / ns
        val maxIso = isoRange.upper.toDouble()
        val minIso = isoRange.lower.toDouble()
        // The shutter only ever moves in whole flicker periods; ISO absorbs the rest.
        ns = flickerSafe(ns.toLong()).toDouble()
        iso = total / ns
        if (iso > maxIso) {
            iso = maxIso; ns = flickerSafe((total / iso).toLong()).toDouble()
        } else if (iso < minIso) {
            ns = flickerSafe((total / minIso).toLong()).toDouble()
            iso = total / ns
            // brighter than one light period allows at base ISO (daylight): a shorter shutter is the only option
            if (iso < minIso) { iso = minIso; ns = total / iso }
        }
        // The sensor applies ISO in coarse steps. Send ISO on a 1/6 EV grid and make up the small remainder with a
        // matching digital gain in the GL pass, so the picture brightens in a continuous glide instead of in steps.
        val isoQ = (Math.round(iso / 2.0) * 2.0).coerceIn(minIso, maxIso)
        Perf.gentleGain = Math.pow(iso / isoQ, 1.0 / 2.2).toFloat().coerceIn(0.85f, 1.18f)
        iso = isoQ
        var nsL = ns.toLong()
        chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let {
            nsL = nsL.coerceIn(it.lower, min(it.upper, (1e9 / cfg.fps.coerceAtLeast(1)).toLong()))
        }
        return nsL to iso.roundToInt().coerceIn(isoRange.lower, isoRange.upper)
    }

    // ---- recording exposure hold + gentle exposure shift ----
    private class Ramp {
        var started = false
        var from = 0.0
        var to = 0.0
        var t0 = 0L
    }

    private val rampEv = Ramp()
    private val rampNs = Ramp()
    private val rampIso = Ramp()
    private var rampTickPosted = false

    private fun resetRamps() {
        rampEv.started = false
        rampNs.started = false
        rampIso.started = false
    }

    private fun rampValue(r: Ramp, now: Long): Double {
        val t = ((now - r.t0) / 500.0).coerceIn(0.0, 1.0)
        if (t >= 1.0) return r.to
        val s = t * t * (3.0 - 2.0 * t) // smoothstep: eases in and out
        return r.from + (r.to - r.from) * s
    }

    /** Value to send now for [target]: jumps become 3-second glides while Gentle Exposure Shift is on. */
    @Volatile var snapUntil = 0L // while the person drags exposure, nothing glides

    private fun ramp(r: Ramp, target: Double): Double {
        if (!cfg.gentleExposure || cfg.mode != 0 || highSpeed || SystemClock.elapsedRealtime() < snapUntil) {
            r.started = false
            return target
        }
        val now = SystemClock.elapsedRealtime()
        if (!r.started) {
            r.started = true
            r.from = target
            r.to = target
            r.t0 = now
            return target
        }
        if (target != r.to) {
            r.from = rampValue(r, now)
            r.to = target
            r.t0 = now
        }
        val v = rampValue(r, now)
        if (v != target && !rampTickPosted) {
            rampTickPosted = true
            handler.postDelayed({
                rampTickPosted = false
                if (!released && session != null) updateRepeating()
            }, 100L)
        }
        return v
    }

    private val resultCb = object : CameraCaptureSession.CaptureCallback() {
        private var last = 0L

        override fun onCaptureCompleted(
            s: CameraCaptureSession,
            r: CaptureRequest,
            res: TotalCaptureResult
        ) {
            lastResult = res
            res.get(CaptureResult.SENSOR_TIMESTAMP)?.let { trackSensorDrops(it) }
            if ((cfg.metering == 3)) {
                if (!cfg.manualExposure && !aeLock) adjustHighlights()
            } else if (highlightOffset != 0) {
                highlightOffset = 0
                handler.post { updateRepeating() }
            }
            liveIso = res.get(CaptureResult.SENSOR_SENSITIVITY) ?: liveIso
            liveSkewNs = res.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: liveSkewNs
            sceneTick(res)
            res.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let {
                if (it > 0) {
                    liveExpNs = it
                    liveShutterDenom = (1e9 / it).roundToInt()
                }
            }
            liveFocus = res.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: -1f
            afStateNow = res.get(CaptureResult.CONTROL_AF_STATE) ?: -1
            aeStateNow = res.get(CaptureResult.CONTROL_AE_STATE) ?: -1
            val seen = res.get(CaptureResult.STATISTICS_FACES)
            liveFaceCount = seen?.size ?: 0
            if (!seen.isNullOrEmpty()) {
                hwFaces = seen.map { Rect(it.bounds) }
                hwFacesAtMs = SystemClock.elapsedRealtime()
            }
            grade.wantClipStats = (cfg.metering == 3) || gaOn
            tickPortraitRamp()
            if (cfg.cameraId == LensStore.all && Build.VERSION.SDK_INT >= 28) {
                val physicalId = res.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
                if (!physicalId.isNullOrBlank() && physicalId != activePhysicalLensId && physicalId in cameraIds) {
                    activePhysicalLensId = physicalId
                    val rgb = cfg.rgbByLens[physicalId]?.split(',')?.mapNotNull { it.trim().toIntOrNull() }
                    val red = rgb?.getOrNull(0)?.coerceIn(0, 200) ?: 100
                    val green = rgb?.getOrNull(1)?.coerceIn(0, 200) ?: 100
                    val blue = rgb?.getOrNull(2)?.coerceIn(0, 200) ?: 100
                    val contrast = (if (cfg.mode == 1) cfg.photoContrastByLens[physicalId] else cfg.videoContrastByLens[physicalId])
                        ?: if (cfg.mode == 1) cfg.photoContrast else cfg.videoContrast
                    // Use the look the recorder was built with (none for Sensor output, or Portrait video above
                    // 1080p30), so switching lenses never adds a second look on top of the frame.
                    if (!cfg.sensorOutput) crop?.updateColorGrade(
                        Look.videoFilterMatrix(recFId, cfg.filterIntensity, red, green, blue),
                        contrast.coerceIn(0, 100) / 100f
                    )
                    handler.post { ui.onActivePhysicalLensChanged(physicalId) }
                }
            }
            // Face-box autofocus was replaced by eye autofocus: the eye tracker sets the AF region
            // through setEyeFocus() (see below); the face statistics above are only used for the face count.
        }
    }

    private fun faceCountNow(): Int {
        val ml = if (SystemClock.elapsedRealtime() - mlFaceCountAtMs < 1_500L) mlFaceCount else 0
        return max(liveFaceCount, ml)
    }

    /** Where the focus slider sits (0 = far, 1 = nearest), also while autofocus is moving it. Null = fixed focus. */
    private fun focusSliderFraction(): Float? = when {
        manualFocus -> focusFraction
        minFocusDiopters > 0f && liveFocus >= 0f -> (liveFocus / focusRangeDiopters).coerceIn(0f, 1f)
        else -> null
    }

    /**
     * SMART blur, in percent (0..12), from the position of the focus slider alone (not the distance):
     * 0% outside 50-90% of the way from macro towards infinity; 12% at 50% (nearest), falling in a straight line
     * to 0% at 90%. 0% on the ultrawide and with more than 2 faces; capped at 12% (main) / 8% (telephoto); a fixed 7%
     * on the selfie camera.
     */
    private fun smartTargetPct(): Float {
        if (faceCountNow() > 2) return 0f
        if (isFrontCamera(cfg.cameraId)) return 11f
        if (isUltrawideActive() && cfg.cameraId != LensStore.all) return 0f
        val f = portraitFraction() ?: return 0f
        val p = 1f - f
        if (p < 0.50f || p > 0.90f) return 0f
        var pct = 25f * ((0.90f - p) / 0.40f).coerceIn(0f, 1f)
        pct = min(pct, if (isTeleActive()) 16.7f else 25f)
        // ID 5: 0% at 0.5x, easing into the normal behaviour by 1x
        if (cfg.cameraId == LensStore.all) pct *= ((zoom - 0.5f) / 0.5f).coerceIn(0f, 1f)
        return pct
    }

    /** Blur in percent for portrait video: Smart = the algorithm above (0..12%), Manual = the fixed amount from the dialog. */
    /** Largest portrait-video blur: 25% on the rear cameras, 17% on the selfie camera. */
    private fun portraitMaxPct(): Float = if (isFrontCamera(cfg.cameraId)) 17f else 25f

    /** Better edge refinement (finer cut-out pass + hair-aware matte) switches on above 6% blur and off again below 5.5%. */
    private var edgeRefine = false

    private fun portraitTargetPct(): Float {
        if (!portraitGateOpen()) return 0f
        if (PhotoEyeBlur.videoEye) return 0f // eye radial blur replaces the background blur
        if (!cfg.portraitSmart) return if (faceCountNow() > 2) 0f else cfg.portraitVideoBlur.coerceIn(0, 100).toFloat()
        return smartTargetPct()
    }

    /** Photo preview (PREVIEW button): blur percent the saved photo would get right now, 0 = no portrait effect. */
    fun photoPreviewBlurPct(): Int =
        if (cfg.mode == 1 && cfg.portraitPhotoModeEnabled && hasValidAutoPortraitConfirmation() && liveFaceCount in 1..2) photoPortraitBlurPercent() else 0

    /**
     * Portrait photo blur in percent for the shot being taken: the same focus-slider / lens / face-count rules as video,
     * but scaled to 30..100% instead of 0..12% (the video value 0 stays 0 = no blur outside the 50-85% range).
     */
    /** What the next portrait photo would use (0 = no blur), for the blur preview page. */
    fun previewBlurPercent(): Int = photoPortraitBlurPercent()

    private fun photoPortraitBlurPercent(): Int {
        if (!portraitGateOpen() || subjectTooFar()) return 0
        // Manual: the fixed amount from the dialog (41 instead of 40, which the blur code reads as its "auto" marker).
        if (!cfg.portraitSmart) return cfg.portraitBlurPercent.coerceIn(0, 200).let { if (it == 40) 41 else it }
        val v = smartTargetPct()
        // photo blur keeps its own scale: the old 0..12% video scale (selfie was a fixed 7%)
        val frac = if (isFrontCamera(cfg.cameraId)) 1f else v / 25f
        return if (v <= 0f) 0 else (54f + 126f * frac.coerceIn(0f, 1f)).roundToInt()
    }

    // ---- portrait video: starts only when a face is present, rolls in and out over 2 seconds ----
    private var recStartMs = 0L
    private var pvStrength = 0f
    private var pvTarget = 0f
    private var pvLastMs = 0L
    private var faceSeenMs = 0L
    private var faceLostMs = 0L

    private fun tickPortraitRamp() {
        val c = crop ?: return
        val now = SystemClock.elapsedRealtime()
        val dt = if (pvLastMs == 0L) 0f else ((now - pvLastMs) / 1000f).coerceIn(0f, 0.25f)
        pvLastMs = now
        if (!portraitVideoActive()) {
            pvStrength = 0f
            pvTarget = 0f
            grade.pStrength = 0f
            c.portraitStrength = 0f
            c.portraitFace = false
            c.segAllowed = false
            c.forcePeakMask = grade.portraitPeak && grade.peak > 0
            return
        }
        // without face detection on this camera the portrait effect simply stays on
        val face = if (faceAfSupported) liveFaceCount > 0 else true
        if (face) {
            faceLostMs = 0L
            if (faceSeenMs == 0L) faceSeenMs = now
        } else {
            faceSeenMs = 0L
            if (faceLostMs == 0L) faceLostMs = now
        }
        // a face must be there for a moment before it starts, and gone for a second before it fades out.
        // pvTarget is the wanted blur as a fraction of the 12% maximum.
        val wantPct = portraitTargetPct()
        // segmentation runs 5 times a second when the wanted blur is under 3%, otherwise 7 times a second
        c.segIntervalNs = if (wantPct < 3f) 200_000_000L else 1_000_000_000L / cfg.segFps.coerceIn(5, 30)
        // hair detail: at 1080p or below (30 fps or less) the finer cut-out pass + hair-aware matte starts at 2.5% blur
        // (it used to start at 6.5%, so most Smart-blur footage got the hard thresholded mask and blurred hair strands)
        val hairOutH = if (cfg.outH in 1 until cfg.height) cfg.outH else cfg.height
        edgeRefine = if (hairOutH <= 1080 && cfg.fps <= 30) (if (edgeRefine) wantPct > 2f else wantPct > 2.5f)
            else (if (edgeRefine) wantPct > 5.5f else wantPct > 6.5f)
        c.matting = edgeRefine
        val maxPct = portraitMaxPct()
        // Smart: blur radius fixed at the 12% maximum, strength 0..1 of it. Manual: the radius is the chosen amount
        // and the strength is simply on (1) whenever a face is there.
        c.bgToneLevel = if (cfg.mode == 1) cfg.bgToneLevel else 0
        c.blurAmount = if (cfg.portraitSmart) maxPct / 100f else (cfg.portraitVideoBlur.coerceIn(1, 100) / 100f)
        val wantStrength = if (cfg.portraitSmart) (wantPct / maxPct).coerceIn(0f, 1f) else if (wantPct > 0f) 1f else 0f
        // right after the record button the usual 250 ms "face seen" wait is skipped and the blur rolls in quickly (the gates stay)
        val justStarted = recording && now - recStartMs < 2000L
        if (face && (justStarted || now - faceSeenMs >= 250)) pvTarget = wantStrength
        else if (!face && now - faceLostMs >= 1000) pvTarget = 0f
        // 2-second roll-in / roll-off (full range in 2 s), both directions
        pvStrength = if (pvTarget > pvStrength) minOf(pvTarget, pvStrength + dt / (if (justStarted) 0.35f else 2f))
        else maxOf(pvTarget, pvStrength - dt / 2f)
        c.portraitStrength = pvStrength
        // PREVIEW button: the preview draws the same cut-out and blur that the recording gets
        grade.pStrength = if (grade.exact) pvStrength else 0f
        grade.pBlur = c.blurAmount
        grade.pMatte = edgeRefine
        val bl = if (cfg.mode == 1) cfg.bgToneLevel else 0
        grade.bgTone = if (bl > 0) floatArrayOf(BgTone.sat(bl), BgTone.gain(bl), BgTone.contrast(bl), BgTone.LIFT) else floatArrayOf(1f, 1f, 1f, 0f)
        c.portraitFace = pvTarget > 0f
        // No cut-out analysis at all while the wanted blur is 0%
        c.segAllowed = pvTarget > 0.001f
        c.forcePeakMask = grade.portraitPeak && grade.peak > 0
    }

    // ---- frame drops ----
    private var lastSensorTs = 0L
    private var dropsInClip = 0

    private fun onDropped(n: Int) {
        if (recording) {
            dropsInClip += n
            ui.onFrameDrop(n)
        }
    }

    /** Camera-side drops (used when the recorder is fed straight from the camera; the GPU recorder counts its own). */
    private fun trackSensorDrops(ts: Long) {
        val prev = lastSensorTs
        lastSensorTs = ts
        if (prev == 0L || !recording || crop != null) return
        val expected = 1_000_000_000L / cfg.fps.coerceAtLeast(1)
        val delta = ts - prev
        if (delta > expected * 3 / 2) onDropped(((delta / expected) - 1).toInt().coerceAtLeast(1))
    }

    // ---- highlight-weighted metering ----
    /** Exposure steps taken off by highlight metering (0 or negative). */
    @Volatile
    var highlightOffset = 0
    private var hlLastAdjust = 0L
    private var hlLastRelax = 0L

    private fun effectiveEv(): Int =
        (cfg.ev + if ((cfg.metering == 3)) highlightOffset else 0).coerceIn(evRange.lower, evRange.upper)

    /** AE regions for spot and centre-weighted metering. Matrix and highlight leave the camera's own metering. */
    private fun applyMetering(b: CaptureRequest.Builder) {
        val max = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
        if (highSpeed || max <= 0 || cfg.metering !in 1..2) return
        val a = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val crop = if (zoom > 1f && (Build.VERSION.SDK_INT < 30 || cfg.zoomMethod != 0)) zoom else 1f
        fun box(f: Float, weight: Int): MeteringRectangle {
            val w = (a.width() * f / crop).toInt()
            val h = (a.height() * f / crop).toInt()
            return MeteringRectangle((a.width() - w) / 2, (a.height() - h) / 2, w, h, weight)
        }
        val regions = when {
            cfg.metering == 1 -> arrayOf(box(0.09f, 1000))
            max >= 2 -> arrayOf(box(0.4f, 800), box(0.95f, 200))
            else -> arrayOf(box(0.55f, 1000))
        }
        b.set(CaptureRequest.CONTROL_AE_REGIONS, regions)
    }

    fun resetHighlightMeter() {
        highlightOffset = 0
        hlLastRelax = 0L
        handler.post { updateRepeating() }
    }

    /**
     * Highlight-weighted metering: the preview renderer reports how much of the picture is at white. If more than
     * about 2% is clipped, exposure comes down a step (two when it is a lot); once almost nothing is clipped it
     * creeps back up slowly, so the highlights are protected without leaving the picture dark.
     */
    private var hlLastReduce = 0L
    private var hlCalmCount = 0

    /**
     * Highlight-weighted metering. The preview statistics say how much of the (unlooked) camera frame is clipped.
     * Too much clipping pulls the exposure down in steps of about 1/3 EV (bigger steps for bigger clipping), and the
     * loop then WAITS for the camera's auto exposure to settle before it looks again, so it does not overshoot.
     * When the highlights stay clean for a few seconds it lets the exposure come back up one step at a time, never
     * sooner than 5 s after the last reduction, so it does not hunt. Reduction is limited to -3 EV.
     */
    private fun adjustHighlights() {
        val now = SystemClock.elapsedRealtime()
        if (now - hlLastAdjust < 600) return // the camera needs a few frames to converge after every change
        hlLastAdjust = now
        val clip = grade.clipFraction
        if (clip < 0f) return // no statistics (the GPU preview is off)
        val unit = Math.max(1, Math.round(0.33f / evStepEv)) // hardware steps per ~1/3 EV
        val maxDown = -Math.round(0.67f / evStepEv)
        var off = highlightOffset
        when {
            // only a large blown area counts; a lamp or small window is left to clip
            clip > 0.12f -> { off -= unit; hlCalmCount = 0; hlLastReduce = now }
            clip < 0.05f && off < 0 -> {
                hlCalmCount++
                if (hlCalmCount >= 2 && now - hlLastReduce > 1500L) {
                    off += unit
                    hlCalmCount = 0
                }
            }
            else -> hlCalmCount = 0
        }
        off = off.coerceIn(maxDown, 0)
        if (off != highlightOffset) {
            highlightOffset = off
            handler.post { updateRepeating() }
        }
    }

    /** Eye autofocus: point AF at an eye given in view coordinates (0..1). Ignored while focus is manual or tapped. */
    private var smX = 0f
    private var smY = 0f
    private var smValid = false
    private var lastRegionMs = 0L
    private var clearPending = false

    @Volatile var eyeQuality = 2
    fun setEyeRadial(x: Float, y: Float) { crop?.setEyeRadial(x, y) }

    fun setEyeFocus(nx0: Float, ny0: Float, sizeFrac: Float = 0.05f) {
        if (highSpeed || session == null || manualFocus || afLocked) return
        if (cfg.mode == 0 && !cfg.faceAf) return // eyes are then only tracked for the radial blur
        if (pointingVertical) return
        if (afRegion != null) {
            // a tap holds focus for 3 s, then a detected face takes over again (smart-focus tracking is left alone)
            if (afRegion === trackRegion || SystemClock.elapsedRealtime() - tapMs < 3_000L) return
            afRegion = null
            faceRegion = null
        }
        if ((chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) <= 0) return
        var nx = nx0
        var ny = ny0
        val nowMs = SystemClock.elapsedRealtime()
        if (recording) {
            // Smooth focus transitions: while recording the target is low-pass filtered and re-aimed at most once
            // every 0.35 s, so a subject turning toward the camera never makes the lens snap or hunt.
            if (nowMs - lastRegionMs < (if (eyeQuality == 3) 200L else 350L)) return
            if (smValid) {
                nx = smX + (nx0 - smX) * 0.55f
                ny = smY + (ny0 - smY) * 0.55f
            }
            smX = nx
            smY = ny
            smValid = true
        } else {
            smValid = false
        }
        val p = toSensor(nx, ny) ?: return
        val a = p.array
        var cx = p.x
        var cy = p.y
        // face stage: a box about the size of the face; eye stage: a smaller box on the eye inside the face
        // sizeFrac is a share of the preview's width, which is the sensor's short side in portrait
        var half = (p.across * sizeFrac.coerceIn(0.03f, 0.60f) / 2f).toInt()
        trustedFaces()?.let { faces ->
            // a target outside every face the camera sees (a shoulder) is never focused on
            if (faces.isEmpty()) return
            val inside = faces.firstOrNull { it.contains(cx, cy) }
            if (inside != null) half = min(half, inside.width() / 2)
            else {
                val big = faces.maxByOrNull { it.width() * it.height() } ?: return
                cx = big.centerX()
                cy = big.centerY()
                half = (big.width() * 0.4f).toInt()
            }
        }
        val r = Rect(
            max(cx - half, a.left), max(cy - half, a.top),
            min(cx + half, a.right - 1), min(cy + half, a.bottom - 1)
        )
        if (r.width() <= 0 || r.height() <= 0) return
        val old = faceRegion
        // only re-aim when the target has really moved (half a box), so autofocus doesn't hunt
        val thr = maxOf(a.width() * 0.012f, half * (if (cfg.fastMovingObjects) 0.15f else if (eyeQuality == 3) 0.3f else 0.5f)) * (if (recording) 1.5f else 1f)
        val moved = old == null ||
            abs(old.rect.centerX() - r.centerX()) > thr ||
            abs(old.rect.centerY() - r.centerY()) > thr ||
            abs(old.rect.width() - r.width()) > half * 0.6f
        if (moved) {
            faceRegion = MeteringRectangle(r, 1000)
            lastRegionMs = nowMs
            handler.post {
                updateRepeating()
                // restarting the scan on every move makes continuous AF hunt on a fast subject
                if (!cfg.fastMovingObjects || old == null) rescanAf()
            }
        }
    }

    @Volatile private var hwFaces: List<Rect> = emptyList()
    @Volatile private var hwFacesAtMs = 0L

    /** The camera's face boxes: current ones, empty just after they vanish, null when it reports none (then ML Kit alone decides). */
    private fun trustedFaces(): List<Rect>? {
        val age = SystemClock.elapsedRealtime() - hwFacesAtMs
        return when {
            age < 600L -> hwFaces
            age < 2_500L -> emptyList()
            else -> null
        }
    }

    private class SensorPoint(val x: Int, val y: Int, val array: Rect, val across: Int)

    /** A point of the preview (fractions) in sensor coordinates. The selfie preview is mirrored. */
    private fun toSensor(nx0: Float, ny: Float): SensorPoint? {
        val full = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return null
        val a = if (cfg.mode == 0 && zoom > 1f && (Build.VERSION.SDK_INT < 30 || cfg.zoomMethod != 0)) {
            val zw = (full.width() / zoom).toInt()
            val zh = (full.height() / zoom).toInt()
            Rect((full.width() - zw) / 2, (full.height() - zh) / 2, (full.width() + zw) / 2, (full.height() + zh) / 2)
        } else full
        val sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val front = chars.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_FRONT
        val nx = if (front) 1f - nx0 else nx0
        val turn = (sensor + (if (front) displayDegrees() else -displayDegrees()) + 360) % 360
        val x: Float
        val y: Float
        when (turn) {
            180 -> { x = 1f - nx; y = 1f - ny }
            90 -> { x = ny; y = 1f - nx }
            270 -> { x = 1f - ny; y = nx }
            else -> { x = nx; y = ny }
        }
        val ar = lastPreview.width.toFloat() / lastPreview.height
        val aa = a.width().toFloat() / a.height()
        val cw = if (ar >= aa) a.width() else (a.height() * ar).toInt()
        val chh = if (ar >= aa) (a.width() / ar).toInt() else a.height()
        val cx = a.left + (a.width() - cw) / 2 + (x * cw).toInt()
        val cy = a.top + (a.height() - chh) / 2 + (y * chh).toInt()
        return SensorPoint(cx, cy, a, if (turn % 180 == 90) chh else cw)
    }

    /** True when this preview point lies in the upper part of a face box the camera sees (or it reports none). */
    fun eyeInFace(nx: Float, ny: Float): Boolean {
        val faces = trustedFaces() ?: return true
        val p = toSensor(nx, ny) ?: return true
        return faces.any { it.contains(p.x, p.y) }
    }

    private var tapMs = 0L
    private var lastRescanMs = 0L

    /** Many phones keep the old focus when only the AF box moves; cancelling restarts the continuous scan on it. */
    private fun rescanAf() {
        val now = SystemClock.elapsedRealtime()
        if (recording || busy || flashPreLight || flashArm || now - lastRescanMs < 1_200L) return
        val s = session ?: return
        try {
            val b = currentBuilder() ?: return
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
            s.capture(b.build(), null, handler)
            lastRescanMs = now
        } catch (_: Exception) {
        }
    }

    fun clearEyeFocus() {
        smValid = false
        if (faceRegion == null) return
        if (recording) {
            // Don't drop the AF region the instant a face blinks out of detection; wait 1.5 s.
            if (clearPending) return
            clearPending = true
            handler.postDelayed({
                clearPending = false
                if (SystemClock.elapsedRealtime() - lastRegionMs >= 1_400L && faceRegion != null) {
                    faceRegion = null
                    updateRepeating()
                }
            }, 1_500L)
            return
        }
        faceRegion = null
        handler.post { updateRepeating() }
    }

    /** The 0.5x ultrawide is in use (ID 2, or the all-lenses camera when its ultrawide is the active lens). */
    fun isUltrawideActive(): Boolean = when (cfg.cameraId) {
        LensStore.wide -> true
        LensStore.all -> activePhysicalLensId == LensStore.wide || (activePhysicalLensId == null && zoom < 0.95f)
        else -> false
    }

    private fun isTeleActive(): Boolean = when (cfg.cameraId) {
        LensStore.tele -> true
        LensStore.all -> activePhysicalLensId == LensStore.tele
        else -> false
    }

    /** Eye AF is off on the 0.5x ultrawide; Face AF stays on there. */
    fun eyeAfAllowedOnLens(): Boolean = !isUltrawideActive()

    private fun currentBuilder(): CaptureRequest.Builder? =
        if (cfg.mode == 1) buildPhotoPreview() else buildRequest()

    fun updateRepeating() {
        val s = session ?: return
        if (cfg.mode == 1 && (zsl != null) != zslWanted()) { reconfigure(); return }
        try {
            val b = currentBuilder() ?: return
            if (s is CameraConstrainedHighSpeedCaptureSession) {
                s.setRepeatingBurst(s.createHighSpeedRequestList(b.build()), null, handler)
            } else {
                s.setRepeatingRequest(b.build(), resultCb, cbHandler)
            }
        } catch (e: Exception) {
            ui.onMessage("Camera: ${e.message}")
        }
    }


    // ---------- photo mode ----------

    private fun areaDesc(l: Array<Size>?): List<Size> = l?.sortedByDescending { it.width * it.height } ?: emptyList()

    val rawAvail get() = rawSize != null
    val fourFrameHdrAvailable get() = manualSensor && jpegSizes.isNotEmpty()

    /** 0 = phone JPEG, 1 = RAW develop, 2 = Ultra HDR (three-frame bracket), 3 = native Ultra HDR JPEG_R. */
    fun effMode(): Int = when {
        // 10-bit and Display P3 are both developed from the sensor's RAW data
        (tenBit || displayP3) -> 1
        // RAW Monochrome look: always shoot the raw sensor data (the picture is built from it without colour processing)
        cfg.filterId == CineLut.RAW_MONO && rawAvail && cfg.scene == 0 -> 1
        cfg.photoFormat == 1 && rawAvail && cfg.scene == 0 -> 1
        cfg.photoFormat == 2 && fourFrameHdrAvailable && cfg.scene == 0 && !cfg.fastMovingObjects -> 2
        else -> 0
    }

    /** 10-bit needs a RAW stream and Android 13 (10-bit JPEG XL input and HEVC P010). */
    val tenBitSupported: Boolean get() = Build.VERSION.SDK_INT >= 33 && rawAvail
    val tenBit: Boolean get() = false // photos are JPEG and/or DNG, both written without the 10-bit pipeline
    val displayP3: Boolean get() = cfg.photoP3 && rawAvail && cfg.scene == 0 && cfg.photoFormat == 0

    val ultraHdrAvailable: Boolean get() = Build.VERSION.SDK_INT >= 34 && jprSizes.isNotEmpty()

    /** Settings switch for the gain map on merged (Mertens) HDR photos. Off by default: it can show halos. */
    val gainMapOn: Boolean get() = tv.context.getSharedPreferences("iris_ui", Context.MODE_PRIVATE).getBoolean("hdr_gain_map", false)

    private fun captureFormat(): Int = when {
        effMode() == 1 -> ImageFormat.RAW_SENSOR
        // JPEG_R must be saved byte-for-byte to preserve its gain map. If a pixel filter
        // is selected, use ordinary JPEG so the requested look is actually rendered.
        cfg.photoFormat == 3 && ultraHdrAvailable && !cfg.fastMovingObjects &&
            (cfg.sensorOutput || (cfg.filterId == 0 && cfg.logId == 0 && !cfg.backgroundColorShiftEnabled &&
                (cfg.photoContrastByLens[cfg.cameraId] ?: cfg.photoContrast).coerceIn(0, 100) == 0 &&
                cfg.rgbRed == 100 && cfg.rgbGreen == 100 && cfg.rgbBlue == 100)) &&
            !cfg.portraitPhotoModeEnabled && !cfg.bokehEnhancementEnabled -> ImageFormat.JPEG_R
        else -> ImageFormat.JPEG
    }

    /** Sizes the user can pick for the current capture mode. */
    fun captureSizes(): List<Size> = when {
        effMode() == 1 -> listOfNotNull(rawSize)
        captureFormat() == ImageFormat.JPEG_R -> jprSizes
        else -> jpegSizes
    }

    /** With nothing picked, about 12 MP: far quicker to shoot and save than the 50 MP mode. */
    fun captureSize(): Size {
        val l = captureSizes()
        if (l.isEmpty()) return Size(4000, 3000)
        l.firstOrNull { it.width == cfg.photoW && it.height == cfg.photoH }?.let { return it }
        if (effMode() == 1 || captureFormat() == ImageFormat.JPEG_R) return l.first()
        // Default to the largest JPEG size reported by the currently selected lens.
        // Explicit user-selected dimensions above continue to take precedence.
        return l.first()
    }

    private fun previewSizeForPhoto(cap: Size): Size {
        val maxHeight = if (cfg.exactPreview) 1080 else cfg.previewPhotoP.coerceIn(240, 1080)
        val allSizes = map?.getOutputSizes(SurfaceTexture::class.java)?.toList() ?: emptyList()
        val opts = allSizes.filter { it.height <= maxHeight }.ifEmpty { allSizes.sortedBy { it.width * it.height }.take(1) }
        val ar = cap.width.toFloat() / cap.height
        val same = opts.filter { abs(it.width.toFloat() / it.height - ar) < 0.03f }
        return same.maxByOrNull { it.width * it.height }
            ?: opts.minByOrNull { abs(it.width.toFloat() / it.height - ar) }
            ?: Size(1280, 720)
    }

    private fun needRotation(): Int {
        val sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val deg = displayDegrees()
        return if (isFront(cfg.cameraId)) (sensor + deg) % 360 else (sensor - deg + 360) % 360
    }

    // ---------- Fast moving objects: zero shutter lag from a rolling full-size frame ----------
    @Volatile private var zsl: ZslBuffer? = null
    private val zslEncoder = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var zslFailed = HashSet<String>() // lenses that refused the full-size stream
    private var lastResult: TotalCaptureResult? = null
    private var zslExpNs = 4_000_000L
    private var zslIso = 400

    private fun zslWanted(): Boolean = cfg.mode == 1 && cfg.fastMovingObjects && effMode() == 0 && cfg.scene == 0 &&
        cfg.filterId != CineLut.RAW_MONO && cfg.cameraId !in zslFailed

    /** True when a press can be served from the frame buffer. */
    val zslReady: Boolean get() = zsl != null && zslWanted()

    private fun zslSize(): Size {
        val cap = captureSize()
        val all = map?.getOutputSizes(ImageFormat.YUV_420_888)?.toList() ?: emptyList()
        val fits = all.filter { it.width.toLong() * it.height <= 16_500_000L }
        val ar = cap.width.toFloat() / cap.height
        return fits.firstOrNull { it == cap }
            ?: fits.filter { abs(it.width.toFloat() / it.height - ar) < 0.03f }.maxByOrNull { it.width.toLong() * it.height }
            ?: fits.maxByOrNull { it.width.toLong() * it.height }
            ?: cap
    }

    private fun openZsl(): ZslBuffer {
        val size = zslSize()
        val light = (liveIso.takeIf { it > 0 } ?: 400).toDouble() * (liveExpNs.takeIf { it > 0L } ?: 8_000_000L)
        setZslExposure(light)
        // the cache is sized from free memory, so a long look-back on a small phone keeps fewer frames instead of failing
        val info = android.app.ActivityManager.MemoryInfo()
        (tv.context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(info)
        val frameBytes = size.width.toLong() * size.height * 3 / 2
        val budget = if (info.lowMemory) 0L else min(info.availMem / 5, 360L shl 20)
        val windowNs = preMs() * 1_000_000L
        val wanted = if (preShots() == 1) 3 else (preMs() / 33 + 2)
        val capacity = min(wanted.toLong(), budget / frameBytes).toInt().coerceAtLeast(3)
        val spacing = if (preShots() == 1) 0L else windowNs / (capacity - 1)
        return ZslBuffer(size.width, size.height, cbHandler, capacity, spacing) { meterZsl(it) }
    }

    private fun prePrefs() = tv.context.getSharedPreferences("iris_ui", Context.MODE_PRIVATE)
    fun preShots(): Int = preMs() / 100 // one photo for every 0.1 s looked back
    fun preMs(): Int = prePrefs().getInt("pre_ms", 100).coerceIn(100, 600)

    /** Frames of the last press still waiting to be saved, one after another. */
    private val preQueue = java.util.concurrent.ConcurrentLinkedQueue<() -> ZslBuffer.Frame?>()

    private fun savePreFrame(allowHighIso: Boolean) {
        val next = preQueue.poll() ?: return finishBusy()
        cbHandler.post {
            val frame = runCatching { next() }.getOrNull()
            handler.post {
                if (frame == null && preQueue.isNotEmpty()) savePreFrame(allowHighIso)
                else if (frame == null) {
                    ui.onMessage("No frame yet: press again")
                    finishBusy()
                } else doCapture(allowHighIso, frame)
            }
        }
    }

    private fun dropPreFrames() {
        if (preQueue.isEmpty()) return
        cbHandler.post { while (true) { val next = preQueue.poll() ?: break; runCatching { next() } } }
    }

    /**
     * Fast moving objects exposure for [light] (ISO x nanoseconds): ISO stays between 400 and 800 and the shutter is as short as
     * the scene allows. ISO never goes below 400. In dim light the shutter stops at
     * 1/250 s and ISO rises to [maxIso]. The shutter is never slower than 1/250 s.
     */
    private fun fastExposure(light: Double, er: Range<Long>, maxIso: Int): Pair<Int, Long> {
        val limit = prePrefs().getInt("fast_max_iso", 3200)
        val top = minOf(maxIso, limit, isoRange.upper).coerceAtLeast(isoRange.lower)
        val floor = 400.coerceIn(isoRange.lower, top) // never below ISO 400 in this mode
        val slowest = 4_000_000L.coerceIn(er.lower, er.upper) // 1/250 s
        // 1/250 s at ISO 400 or above. Only a scene too bright for that gets a faster shutter, to avoid blown photos.
        val exp = (light / floor).toLong().coerceIn(er.lower, slowest)
        val iso = (light / exp).roundToInt().coerceIn(floor, top)
        return iso to exp
    }

    private fun setZslExposure(light: Double) {
        val er = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: return
        val (iso, exp) = fastExposure(light, er, 3200)
        zslIso = iso
        zslExpNs = exp
    }

    /** The camera's auto exposure can't hold a fast shutter, so brightness is steered from the frames. */
    private fun meterZsl(mean: Float) {
        if (photoManualExposure() || aeLock) return
        val target = (110.0 * Math.pow(2.0, cfg.ev * evStepEv / 2.2)).coerceIn(25.0, 225.0)
        val factor = Math.pow(target / mean.coerceAtLeast(2f), 1.1).coerceIn(0.5, 2.0)
        if (abs(factor - 1.0) < 0.08) return
        val before = Pair(zslIso, zslExpNs)
        setZslExposure(zslIso.toDouble() * zslExpNs * factor)
        if (before != Pair(zslIso, zslExpNs)) handler.post { updateRepeating() }
    }

    private fun configurePhoto(cd: CameraDevice) {
        cfg.iso = cfg.iso.coerceIn(isoRange.lower, isoRange.upper)
        cfg.ev = cfg.ev.coerceIn(evRange.lower, evRange.upper)
        if (cfg.scene == 0 && cfg.photoFormat == 1 && effMode() != 1 && warnedLens != cfg.cameraId) {
            warnedLens = cfg.cameraId
            ui.onMessage("This lens has no RAW: using phone JPEG with this lens's colour trim")
        }
        if (cfg.photoFormat == 2 && effMode() != 2 && warnedLens != cfg.cameraId) {
            warnedLens = cfg.cameraId
            ui.onMessage("HDR needs manual exposure, which this lens doesn't offer: using phone JPEG")
        }
        val st = tv.surfaceTexture ?: run {
            finishConfiguration()
            return
        }
        val cap = captureSize()
        val ps = previewSizeForPhoto(cap)
        lastPreview = ps
        st.setDefaultBufferSize(ps.width, ps.height)
        val preview = makePreviewSurface(st, ps)
        previewSurface = preview

        val rd = ImageReader.newInstance(cap.width, cap.height, captureFormat(), 8)
        rd.setOnImageAvailableListener({ r -> onImage(r) }, cbHandler)
        reader = rd
        val buffer = if (zslWanted()) runCatching { openZsl() }.onFailure { zslFailed.add(cfg.cameraId) }.getOrNull() else null
        zsl = buffer
        ui.onPreviewSize(ps.width, ps.height)

        val my = ++gen
        val cb = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (my != gen || device !== cd) {
                    s.close()
                    finishConfiguration()
                    return
                }
                session = s
                try {
                    refreshTransform()
                    updateRepeating()
                    ui.onReady()
                } catch (e: Exception) {
                    ui.onMessage("Photo preview setup failed: ${e.message}")
                } finally {
                    finishConfiguration()
                }
            }

            override fun onConfigureFailed(s: CameraCaptureSession) {
                s.close()
                if (buffer != null) {
                    // this lens can't stream full-size frames: go back to the normal photo session
                    zslFailed.add(cfg.cameraId)
                    ui.onMessage("This lens can't buffer frames: using the normal shutter")
                    finishConfiguration()
                    handler.post { reconfigure() }
                    return
                }
                ui.onMessage("Camera rejected this lens / photo format combination")
                finishConfiguration()
            }
        }
        try {
            @Suppress("DEPRECATION")
            cd.createCaptureSession(listOf(preview, buffer?.surface ?: rd.surface), cb, handler)
        } catch (e: Exception) {
            ui.onMessage("Session error: ${e.message}")
            finishConfiguration()
        }
    }

    private fun photoManualExposure(): Boolean = cfg.photoExposureMode == 2

    private fun applyPhotoControls(b: CaptureRequest.Builder, capture: Boolean) {
        if (Build.VERSION.SDK_INT >= 23 && cfg.chromaticAberrationCorrection) {
            // Request real lateral chromatic-aberration correction from the camera ISP.
            // Only request modes advertised by the active camera HAL.
            pick(
                b, CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE,
                CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES,
                listOf(
                    CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY,
                    CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_FAST
                )
            )
        }
        if (Build.VERSION.SDK_INT >= 30) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)

        // focus
        if (manualFocus && minFocusDiopters > 0f) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focusFraction * focusRangeDiopters)
        } else if (afLocked && afLockDiopters >= 0f && minFocusDiopters > 0f) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, afLockDiopters)
        } else {
            pick(
                b, CaptureRequest.CONTROL_AF_MODE, CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES,
                listOf(
                    if (afLocked) CameraMetadata.CONTROL_AF_MODE_AUTO
                    else CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                )
            )
            if ((chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0) {
                (afRegion ?: if (cfg.faceAf && !pointingVertical && !portraitHeavy() && !superSteadyActive() && !analysisPaused) faceRegion else null)?.let {
                    b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(it))
                }
            }
        }

        // exposure and flash
        val flash = (capture || flashArm) && flashAvail && cfg.flashMode != 0 && !cfg.fastMovingObjects
        val forceStrobe = flash && (cfg.flashMode == 1 || flashArm)
        if (photoManualExposure()) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            var ns = cfg.shutterNs()
            chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let { ns = ns.coerceIn(it.lower, it.upper) }
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, ns)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, cfg.iso.coerceIn(isoRange.lower, isoRange.upper))
        } else {
            b.set(
                CaptureRequest.CONTROL_AE_MODE,
                when {
                    forceStrobe -> CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                    flash && cfg.flashMode == 2 -> CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH
                    // preview with flash on AUTO: lets the camera report FLASH_REQUIRED; no flash fires from a preview request
                    !capture && flashAvail && cfg.flashMode == 2 && cfg.mode == 1 && !cfg.fastMovingObjects && cfg.photoExposureMode == 0 -> CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH
                    else -> CameraMetadata.CONTROL_AE_MODE_ON
                }
            )
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, effectiveEv())
            applyMetering(b)
            if (aeLock && aeLockAvail) b.set(CaptureRequest.CONTROL_AE_LOCK, true)
        }
        if (capture && forceStrobe) b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_SINGLE)
        // below 100%: fixed exposure with a single flash at the chosen strength (100% = the camera's own metered flash)
        if (capture && flash && flashPercent() < 100 && manualSensor) flashStrength()?.let { (key, max) ->
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            val times = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, 16_600_000L.let { t -> times?.let { t.coerceIn(it.lower, it.upper) } ?: t })
            b.set(CaptureRequest.SENSOR_SENSITIVITY, 200.coerceIn(isoRange.lower, isoRange.upper))
            b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_SINGLE)
            b.set(key, (max * flashPercent() / 100).coerceIn(1, max))
        }
        if (!capture && flashPreLight && flashAvail) { // dim focus light of the two-stage flash
            b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH)
            if (flashFull) flashStrength()?.let { (k, max) -> runCatching { b.set(k, (max * flashPercent() / 100).coerceIn(1, max)) } }
            else dimTorchKey()?.let { (k, level) -> try { b.set(k, level) } catch (_: Exception) {} }
        }
        if (fastTorch()) applyTorch(b)
        // Keep the preview's ZSL ring buffer active when this camera supports it.
        if (zeroShutterLagEligible()) {
            b.set(CaptureRequest.CONTROL_ENABLE_ZSL, true)
        }
        if (awbLock && awbLockAvail) b.set(CaptureRequest.CONTROL_AWB_LOCK, true)

        pick(
            b, CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,
            CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES,
            listOf(
                when (cfg.antiband) {
                    1 -> CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_50HZ
                    2 -> CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_60HZ
                    3 -> CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_OFF
                    else -> CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO
                }
            )
        )
        applyPhotoNr(b)
        applyEdgeMode(b, if (cfg.sensorOutput) 0 else cfg.photoEdgeLevel)
        applySensorOutputRequest(b)
        applyColourCurve(b)
        if ((cfg.faceAf || cfg.mode == 1 || cfg.portraitVideo) && faceAfSupported) {
            b.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE)
        }
        if (capture) {
            b.set(CaptureRequest.JPEG_QUALITY, cfg.photoQuality.coerceIn(50, 100).toByte())
            b.set(CaptureRequest.JPEG_ORIENTATION, if (effMode() == 1) 0 else needRotation())
            if (effMode() == 1) {
                val modes = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES)
                if (modes?.contains(CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON) == true) {
                    b.set(
                        CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE,
                        CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON
                    )
                }
            }
        }
    }

    private var autoTorch = false

    /**
     * Fast moving objects saves frames taken before the press, so a flash pulse can't be in them: the flash setting
     * runs the light continuously instead. Auto switches it on in a dim scene and keeps it on (otherwise its own light
     * would switch it off again) until the flash setting changes.
     */
    private fun fastTorch(): Boolean {
        if (!flashAvail || cfg.mode != 1 || !cfg.fastMovingObjects || cfg.flashMode == 0) { autoTorch = false; return false }
        if (cfg.flashMode == 1) { autoTorch = false; return true }
        if (liveIso > 800 || liveExpNs > 25_000_000L) autoTorch = true
        return autoTorch
    }

    private fun applyTorch(b: CaptureRequest.Builder) {
        b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH)
        // strength is only honoured with plain AE on (or off), not with the auto-flash modes
        if (b.get(CaptureRequest.CONTROL_AE_MODE) != CameraMetadata.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
        torchStrength()?.let { (k, max) -> runCatching { b.set(k, (max * flashPercent() / 100f).roundToInt().coerceIn(1, max)) } }
    }

    /** The request key and top level for torch brightness, if this phone's camera offers it. */
    @Suppress("UNCHECKED_CAST")
    private fun torchStrength(): Pair<CaptureRequest.Key<Int>, Int>? = runCatching {
        val key = chars.availableCaptureRequestKeys.firstOrNull { it.name == "android.flash.strengthLevel" } as? CaptureRequest.Key<Int>
        val max = listOf("android.flash.torchStrengthMaxLevel", "android.flash.info.strengthMaximumLevel").firstNotNullOfOrNull { n ->
            (chars.keys.firstOrNull { it.name == n } as? CameraCharacteristics.Key<Int>)?.let { chars.get(it) }?.takeIf { it > 1 }
        }
        if (key != null && max != null) key to max else null
    }.getOrNull()

    val torchBrightnessAdjustable: Boolean get() = torchStrength() != null

    /**
     * ZSL is safe only for ordinary JPEG photos with automatic exposure and no flash.
     * Use the camera's dedicated ZSL request template as well as CONTROL_ENABLE_ZSL.
     */
    private fun zeroShutterLagEligible(): Boolean =
        Build.VERSION.SDK_INT >= 23 &&
            cfg.zsl &&
            effMode() == 0 &&
            cfg.scene == 0 &&
            cfg.photoExposureMode == 0 &&
            cfg.flashMode == 0 &&
            zoom <= 1.01f &&
            chars.availableCaptureRequestKeys.contains(CaptureRequest.CONTROL_ENABLE_ZSL)

    private fun buildPhotoPreview(): CaptureRequest.Builder? {
        val cd = device ?: return null
        val preview = previewSurface ?: return null
        val b = cd.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        WbStore.apply(tv.context, b, cfg.cameraId)
        b.addTarget(preview)
        zsl?.let { b.addTarget(it.surface) }
        applyPhotoControls(b, false)
        if (zsl != null && !photoManualExposure()) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, zslExpNs)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, zslIso)
        }
        // The saved picture comes from this stream: ask for the still-grade processing made for buffered frames.
        if (zsl != null && !(cfg.sensorOutput && cfg.sensorDisableNr) && cfg.photoNr > 0) {
            pick(b, CaptureRequest.NOISE_REDUCTION_MODE, CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES,
                listOf(CameraMetadata.NOISE_REDUCTION_MODE_ZERO_SHUTTER_LAG, CameraMetadata.NOISE_REDUCTION_MODE_FAST))
            pick(b, CaptureRequest.EDGE_MODE, CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES,
                listOf(CameraMetadata.EDGE_MODE_ZERO_SHUTTER_LAG, CameraMetadata.EDGE_MODE_FAST))
        }
        return b
    }

    /** Seconds left of a long exposure (night / astro), or -1 when none is running. */
    @Volatile
    var longLeftSec = -1
        private set
    private var longEndAt = 0L

    private val longTick = object : Runnable {
        override fun run() {
            if (longEndAt == 0L) return
            val left = ((longEndAt - SystemClock.elapsedRealtime() + 999) / 1000).toInt()
            longLeftSec = left.coerceAtLeast(0)
            ui.onLongExposure(longLeftSec)
            if (left > 0) handler.postDelayed(this, 500)
        }
    }

    private fun endLong() {
        longEndAt = 0L
        longLeftSec = -1
        handler.removeCallbacks(longTick)
        ui.onLongExposure(-1)
    }

    /** Stops a night / astro exposure that is still running. */
    fun cancelCapture() {
        if (longEndAt == 0L) return
        try {
            session?.abortCaptures()
        } catch (_: Exception) {
        }
        synchronized(lock) {
            shot?.image?.close()
            shot = null
        }
        endLong()
        finishBusy()
    }

    fun takePhoto(allowHighIso: Boolean = false) {
        if (cfg.mode != 1) return
        if (busy) {
            if (longEndAt != 0L) cancelCapture()
            return
        }
        // Fast moving objects: queued shots are only JPEG data in memory, so more can wait their turn
        // RAW frames stay in the camera's 8-image reader until developed, so fewer of them may wait
        val queueLimit = photoQueueLimit
        if (jobCount.get() >= queueLimit) {
            ui.onMessage("$queueLimit photos are still processing: wait a moment")
            return
        }
        val s = session ?: return
        if (reader == null) return
        val now = SystemClock.elapsedRealtime()
        val sinceLastShot = now - lastCaptureStartedAt
        if (lastCaptureStartedAt != 0L && lastCooldownMs > 0L && sinceLastShot < lastCooldownMs) {
            val left = lastCooldownMs - sinceLastShot
            ui.onMessage("Please wait ${"%.1f".format(left / 1000f)} s before the next photo.")
            return
        }
        // Cut-out of the live preview from the last few hundred milliseconds (only exists while a face was found).
        pendingCutout = if (cutoutEffectsOn()) CutoutCache.fresh() else null
        lastCooldownMs = cooldownFor(pendingCutout != null)
        lastCaptureStartedAt = now
        busy = true
        ui.onBusy(true)
        handler.postDelayed({ if (!busy) ui.onBusy(false) }, if (lastCooldownMs > 0L) lastCooldownMs else 250L)
        val useFlash = !cfg.fastMovingObjects && flashAvail && cfg.flashMode != 0 && cfg.photoExposureMode == 0 && cfg.scene == 0 &&
            (cfg.flashMode == 1 || sceneNeedsFlash()) // AUTO: only when the scene is dark enough to need it
        val buffer = zsl
        if (!useFlash && buffer != null && zslReady) { // a buffered frame can never contain the flash
            // frame timestamps use the realtime clock on some phones and the uptime clock on others
            val realtime = chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
            val pressNs = if (realtime) SystemClock.elapsedRealtimeNanos() else System.nanoTime()
            val shots = min(preShots(), (queueLimit - jobCount.get()).coerceAtLeast(1))
            val windowNs = if (shots == 1) 86_000_000L else preMs() * 1_000_000L // one photo: sharpest of the last 120 ms
            cbHandler.post {
                val claimed = runCatching { buffer.claim(pressNs, shots, windowNs) }.getOrDefault(emptyList())
                handler.post {
                    preQueue.addAll(claimed)
                    if (claimed.isEmpty()) {
                        ui.onMessage("No frame yet: press again")
                        finishBusy()
                    } else {
                        if (claimed.size > 1) ui.onMessage("Saving ${claimed.size} photos")
                        savePreFrame(allowHighIso)
                    }
                }
            }
            return
        }
        if (useFlash) runFlashSequence(allowHighIso) else doCapture(allowHighIso)
    }

    /**
     * Flash AUTO: is the scene dark? The camera's own judgement (AE says the flash is required) counts first; the metered
     * exposure backs it up: a high ISO, a slow shutter, or a high ISO x shutter product (about ISO 400 at 1/50 s and darker).
     */
    private fun sceneNeedsFlash(): Boolean {
        if (aeStateNow == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED) return true
        val iso = liveIso
        val exp = liveExpNs
        if (iso <= 0 && exp <= 0L) return false
        return iso >= 320 || exp > 20_000_000L || iso * (exp / 1e9) >= 8.0
    }

    // ---------- two-stage flash ----------
    @Volatile private var flashPreLight = false
    @Volatile private var flashRestoreFocus = false
    @Volatile var afStateNow = -1

    /** (key, level) for a DIM torch when the phone supports torch strength (Android 15+), else null (full torch is used). */
    @Suppress("UNCHECKED_CAST")
    private fun flashPercent() = tv.context.getSharedPreferences("iris_ui", Context.MODE_PRIVATE).getInt("flash_level", 100)

    /** The request key and top level for the strength of a single flash, if this phone offers it. */
    @Suppress("UNCHECKED_CAST")
    /** True when this phone lets an app change the brightness of the flash pulse (Android 15+ and the camera's support). */
    val flashBrightnessAdjustable: Boolean get() = flashStrength() != null && manualSensor

    private fun flashStrength(): Pair<CaptureRequest.Key<Int>, Int>? = runCatching {
        val key = chars.availableCaptureRequestKeys.firstOrNull { it.name == "android.flash.strengthLevel" } as? CaptureRequest.Key<Int>
        val max = listOf("android.flash.singleStrengthMaxLevel").firstNotNullOfOrNull { n -> // the pulse's own range, not the torch's
            (chars.keys.firstOrNull { it.name == n } as? CameraCharacteristics.Key<Int>)?.let { chars.get(it) }?.takeIf { it > 1 }
        }
        if (key != null && max != null) key to max else null
    }.getOrNull()

    private fun dimTorchKey(): Pair<CaptureRequest.Key<Int>, Int>? =
        torchStrength()?.let { (k, max) -> k to (max * 0.18f).toInt().coerceAtLeast(1) }

    /**
     * 1. a dim light comes on and autofocus runs in it (AE pre-capture runs at the same time, so the camera's own pre-flash
     *    happens now and not as an extra blink later);
     * 2. as soon as focus is found it is locked (the focus control stays where it is) and the light goes off;
     * 3. one bright flash takes the picture; afterwards the focus lock is released.
     * It repeats for every flash photo.
     */
    private fun runFlashSequence(allowHighIso: Boolean) {
        val s = session
        if (s == null) { doCapture(allowHighIso); return }
        val wasLocked = afLocked
        val canLock = !manualFocus && !wasLocked && minFocusDiopters > 0f
        if (dimTorchKey() == null && !flashHintShown) {
            flashHintShown = true
            handler.post { ui.onMessage("This phone cannot dim its flash: the focus light is at full power") }
        }
        flashPreLight = true
        updateRepeating()
        handler.postDelayed({
            try {
                val b = buildPhotoPreview() ?: throw IllegalStateException("no preview")
                applyPhotoControls(b, false)
                if (!manualFocus && !wasLocked) b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                s.capture(b.build(), null, handler)
            } catch (_: Exception) {
            }
            val deadline = SystemClock.elapsedRealtime() + 2400L
            val poll = object : Runnable {
                override fun run() {
                    val st = afStateNow
                    val settled = st == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED || st == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
                    if (!settled && !wasLocked && !manualFocus && SystemClock.elapsedRealtime() < deadline) {
                        handler.postDelayed(this, 70L)
                        return
                    }
                    // 2. hold the focus where the lens is now, light off
                    if (canLock && liveFocus >= 0f) {
                        afLockDiopters = liveFocus.coerceIn(0f, minFocusDiopters)
                        afLocked = true
                        flashRestoreFocus = true
                    }
                    // 3. the light goes to full power and stays on, so there is no flash pulse to mistime
                    ui.onStateChanged()
                    // Always the real flash pulse. A lower brightness setting is applied to the pulse itself with a fixed
                    // exposure (see applyPhotoControls), so the picture really gets less flash light.
                    fireStrobe(s, allowHighIso)
                }
            }
            handler.postDelayed(poll, 150L)
        }, 220L)
    }
    /** Focus light off, AE pre-capture meters the flash, then the still fires it at full power. */
    private fun fireStrobe(s: CameraCaptureSession, allowHighIso: Boolean) {
        flashPreLight = false
        flashArm = true
        updateRepeating()
        try {
            val b = buildPhotoPreview() ?: throw IllegalStateException("no preview")
            applyPhotoControls(b, false)
            b.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START)
            s.capture(b.build(), null, handler)
        } catch (_: Exception) {
        }
        val deadline = SystemClock.elapsedRealtime() + 1800L
        handler.postDelayed(object : Runnable {
            override fun run() {
                val ready = aeStateNow == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED || aeStateNow == CaptureResult.CONTROL_AE_STATE_CONVERGED
                if (!ready && SystemClock.elapsedRealtime() < deadline) { handler.postDelayed(this, 60L); return }
                doCapture(allowHighIso)
            }
        }, 350L)
    }

    @Volatile private var flashShot: Pair<Long, Int>? = null // exposure and ISO for the bright light
    @Volatile private var flashFull = false

    /** Same brightness the preview measured under the full light, with the shutter the mode asks for. */
    private fun meterUnderFullLight(): Pair<Long, Int>? {
        if (!manualSensor || liveExpNs <= 0L || liveIso <= 0) return null
        val times = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: return null
        val want = if (cfg.fastMovingObjects) 4_000_000L else 16_600_000L
        val time = want.coerceIn(times.lower, times.upper)
        val iso = (liveExpNs.toDouble() * liveIso / time).toInt()
        return time to iso.coerceIn(isoRange.lower, minOf(6400, isoRange.upper))
    }

    @Volatile private var flashArm = false
    @Volatile private var aeStateNow = -1
    private var flashHintShown = false

    /** Called when a shot ends: releases the focus lock that the flash sequence set. */
    private fun releaseFlashFocus() {
        flashPreLight = false
        flashFull = false
        if (flashArm) { flashArm = false; updateRepeating() }
        if (flashRestoreFocus) {
            flashRestoreFocus = false
            afLocked = false
            afLockDiopters = -1f
            updateRepeating()
            ui.onStateChanged()
        }
    }

    @Volatile private var pendingCutout: CutoutCache.Cutout? = null

    private fun finishBusy() {
        dropPreFrames()
        busy = false
        handler.post { releaseFlashFocus() }
        handler.post { ui.onBusy(false) }
    }

    /** Night = 1 s at ISO 1000. Astro = 5 min at ISO 100 (several shorter frames if the phone's longest exposure is shorter). */
    private fun scenePlan(): ScenePlan? {
        if (cfg.scene !in 1..2 || !manualSensor) return null
        val er = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: return null
        val maxFrame = chars.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION) ?: er.upper
        val cap = min(er.upper, maxFrame)
        val wantNs = if (cfg.scene == 1) 1_000_000_000L else 300_000_000_000L
        val iso = (if (cfg.scene == 1) 1000 else 100).coerceIn(isoRange.lower, isoRange.upper)
        val per = min(wantNs, cap).coerceAtLeast(er.lower)
        val n = ((wantNs + per - 1) / per).toInt().coerceIn(1, 60)
        return ScenePlan(per, iso, n)
    }

    /** HDR bracket of 2 or 3 frames (see HDR_EV3). */
    private class HdrPlan(val exp: LongArray, val iso: IntArray, val ev: DoubleArray)


    /** Two frames are always -0.8 EV and 0 EV. */
    private fun hdrEvs(): DoubleArray = if (cfg.hdrFrames >= 3) HDR_EV3 else doubleArrayOf(-0.8, 0.0)

    private fun hdrPlan(allowHighIso: Boolean, flash: Boolean = false): HdrPlan? {
        val er = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: return null
        if (!manualSensor) return null
        var e0: Long
        var s0: Int
        if (photoManualExposure()) {
            e0 = cfg.shutterNs()
            s0 = cfg.iso
        } else {
            e0 = liveExpNs
            s0 = liveIso
        }
        if (flash && !photoManualExposure()) {
            // The flash lights the subject: meter the middle frame for flash-lit exposure (short shutter, low ISO),
            // not for the dark room the preview sees. The other frames bracket around it.
            e0 = 16_600_000L
            s0 = maxOf(isoRange.lower, 100)
        }
        if (e0 <= 0L || s0 <= 0) return null
        e0 = e0.coerceIn(er.lower, er.upper)
        s0 = s0.coerceIn(isoRange.lower, isoRange.upper)

        // Three-frame bracket: -1 EV, 0 EV and +1 EV (close enough together to blend without halos or patchy highlights).
        // Keep the dark frame's shutter short; ISO carries the bracket where possible.
        val ev = hdrEvs()
        val nFrames = ev.size
        val steps = ev.map { Math.pow(2.0, it) }
        val targets = steps.map { e0.toDouble() * s0 * it }
        // Camera ID 0 is the physical Main 1x lens; ID 5 is the all-lenses logical switch.
        val fastMain = cfg.fastMovingObjects
        val maxFrame = chars.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION) ?: er.upper
        val exposureLimit = min(er.upper, maxFrame)
        val smartIsoActive = cfg.photoExposureMode == 1 && !fastMain
        val smartIsoHighAllowed = allowHighIso || smartIsoNeedsHigh()
        // Smart ISO never lets the shutter fall below 1/33 s. Higher ISO is used when needed.
        val maxExposure = when {
            fastMain -> min(4_000_000L, exposureLimit)
            smartIsoActive -> min(30_303_030L, exposureLimit)
            else -> exposureLimit
        }
        val isoCeiling = if (smartIsoActive && !smartIsoHighAllowed) min(500, isoRange.upper).coerceAtLeast(isoRange.lower) else isoRange.upper
        val preferredTimes = steps.map { (e0.toDouble() * it).toLong().coerceIn(er.lower, maxExposure) }
        val exposures = LongArray(nFrames)
        val sensitivities = IntArray(nFrames)
        for (i in 0 until nFrames) {
            val preferred = preferredTimes[i]
            val iso = (targets[i] / preferred).roundToInt().coerceIn(isoRange.lower, isoCeiling)
            val exposure = (targets[i] / iso).toLong().coerceIn(er.lower, maxExposure)
            exposures[i] = exposure
            sensitivities[i] = iso
        }
        return HdrPlan(exposures, sensitivities, ev)
    }

    private fun setHdrManual(b: CaptureRequest.Builder, e: Long, iso: Int) {
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, e)
        b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
        b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF)
        if (awbLockAvail) b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
        // every bracket frame goes through the phone ISP's own noise reduction, set by Image > Noise reduction
        applyPhotoNr(b)
    }

    /** Smart ISO is available only when this active camera can enforce ISO <= 500 manually. */
    val smartIsoSupported: Boolean
        get() = manualSensor && isoRange.lower <= 500 && isoRange.upper >= 500 &&
            (chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.upper ?: 0L) > 0L

    private fun smartIsoMaxExposure(): Long {
        val er = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            ?: return 0L
        val maxFrame = chars.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION) ?: er.upper
        return min(30_303_030L, min(er.upper, maxFrame))
    }

    /** True when the scene needs ISO above 500 even at the 1/33 s shutter limit. */
    fun smartIsoNeedsHigh(): Boolean {
        if (!smartIsoSupported || photoManualExposure() || cfg.photoExposureMode != 1 || cfg.fastMovingObjects) return false
        val maxExposure = smartIsoMaxExposure()
        val currentIso = liveIso.takeIf { it > 0 } ?: return false
        val currentExposure = liveExpNs.takeIf { it > 0L } ?: return false
        val baseIso = currentIso.coerceAtMost(500).coerceIn(isoRange.lower, 500)
        val requiredExposure = currentExposure.toDouble() * currentIso / baseIso
        return requiredExposure > maxExposure.toDouble()
    }

    private fun applySmartIsoExposure(b: CaptureRequest.Builder) {
        if (!smartIsoSupported) return
        val er = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: return
        val maxExposure = smartIsoMaxExposure()
        if (maxExposure < er.lower) return
        val currentIso = liveIso.takeIf { it > 0 } ?: 100
        val currentExposure = liveExpNs.takeIf { it > 0L } ?: 33_333_333L
        val baseIso = currentIso.coerceAtMost(500).coerceIn(isoRange.lower, 500)
        val requiredExposure = currentExposure.toDouble() * currentIso / baseIso
        val targetExposure = requiredExposure.toLong().coerceIn(er.lower, maxExposure)
        // At 1/33 s, raise ISO only as far as the metered scene requires.
        val targetIso = if (requiredExposure > maxExposure.toDouble()) {
            (currentExposure.toDouble() * currentIso / maxExposure).roundToInt()
                .coerceIn(isoRange.lower, isoRange.upper)
        } else {
            baseIso
        }
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.CONTROL_AE_LOCK, false)
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, targetExposure)
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, targetExposure.coerceAtLeast(er.lower).coerceAtMost(maxExposure))
        b.set(CaptureRequest.SENSOR_SENSITIVITY, targetIso)
        b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF)
    }

    private fun applyFastMotionExposure(b: CaptureRequest.Builder) {
        if (!manualSensor) return
        val er = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: return
        val currentIso = (liveIso.takeIf { it > 0 } ?: 100).coerceIn(isoRange.lower, isoRange.upper)
        val currentExposure = liveExpNs.takeIf { it > 0L } ?: 8_000_000L
        val maxFrame = chars.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION) ?: er.upper
        val limits = Range(er.lower, maxOf(er.lower, min(er.upper, maxFrame)))
        val (targetIso, shutter) = fastExposure(currentIso.toDouble() * currentExposure, limits, 3200) // the "Highest ISO" setting lowers this
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, shutter)
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, shutter.coerceAtLeast(er.lower))
        b.set(CaptureRequest.SENSOR_SENSITIVITY, targetIso)
        b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF)
    }

    /** Fast moving objects: no still, with or without flash, may use a shutter slower than 1/250 s. */
    private fun enforceFastShutter(b: CaptureRequest.Builder) {
        if (!manualSensor) return
        val er = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: return
        val limit = 4_000_000L.coerceIn(er.lower, er.upper)
        if (b.get(CaptureRequest.CONTROL_AE_MODE) == CameraMetadata.CONTROL_AE_MODE_OFF) {
            val exp = b.get(CaptureRequest.SENSOR_EXPOSURE_TIME) ?: limit
            if (exp > limit) {
                // same brightness with the shorter shutter: ISO takes up the difference
                val iso = (b.get(CaptureRequest.SENSOR_SENSITIVITY) ?: 800).toDouble() * exp / limit
                b.set(CaptureRequest.SENSOR_SENSITIVITY, iso.roundToInt().coerceIn(400.coerceIn(isoRange.lower, isoRange.upper), isoRange.upper))
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, limit)
                b.set(CaptureRequest.SENSOR_FRAME_DURATION, limit)
            }
        } else {
            applyFastMotionExposure(b)
        }
    }

    private fun doCapture(allowHighIso: Boolean, buffered: ZslBuffer.Frame? = null) {
        val cd = device
        val s = session
        val rd = reader
        if (cd == null || s == null || rd == null) {
            finishBusy()
            return
        }
        try {
            val fmt = if (buffered != null) ImageFormat.JPEG else captureFormat()
            if (buffered == null && cfg.photoFormat == 3 && ultraHdrAvailable && !cfg.fastMovingObjects && fmt != ImageFormat.JPEG_R) {
                handler.post { ui.onMessage("Photo processing is active; using standard JPEG for this shot instead of native Ultra HDR.") }
            }
            val plan = scenePlan()
            if (cfg.scene in 1..2 && plan == null) {
                handler.post { ui.onMessage("This lens has no manual exposure, so night / astro can't be used on it") }
                finishBusy()
                return
            }
            val flashHdr = effMode() == 2 && flashArm
            val bracket = if (effMode() == 2) hdrPlan(allowHighIso, flashHdr) else null
            if (effMode() == 2 && bracket == null) {
                handler.post { ui.onMessage("Not enough exposure range for HDR here, saving a normal JPEG") }
            }
            val reqs = ArrayList<CaptureRequest>()
            val count = bracket?.exp?.size ?: plan?.frames ?: 1
            for (i in 0 until count) {
                // The three-frame HDR bracket uses still-capture requests in a fixed exposure order (-1, 0, +1 EV).
                // Ordinary JPEG photos retain the existing ZSL path.
                val template = if (zeroShutterLagEligible() && bracket == null) {
                    CameraDevice.TEMPLATE_ZERO_SHUTTER_LAG
                } else {
                    CameraDevice.TEMPLATE_STILL_CAPTURE
                }
                val b = cd.createCaptureRequest(template)
                WbStore.apply(tv.context, b, cfg.cameraId)
                b.addTarget(rd.surface)
                applyPhotoControls(b, true)
                if (bracket == null && plan == null && !photoManualExposure() && cfg.flashMode == 0) {
                    if (cfg.fastMovingObjects) {
                        applyFastMotionExposure(b)
                    } else if (cfg.photoExposureMode == 1) {
                        applySmartIsoExposure(b)
                    }
                }
                if (bracket != null) {
                    setHdrManual(b, bracket.exp[i], bracket.iso[i])
                    if (flashHdr) {
                        // every bracket frame carries its own flash pulse, fired by the camera with that frame's exposure
                        b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_SINGLE)
                        if (flashPercent() < 100) flashStrength()?.let { (k, max) -> runCatching { b.set(k, (max * flashPercent() / 100).coerceIn(1, max)) } }
                    }
                } else if (plan != null) {
                    b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                    b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, plan.expNs)
                    b.set(CaptureRequest.SENSOR_FRAME_DURATION, plan.expNs)
                    b.set(CaptureRequest.SENSOR_SENSITIVITY, plan.iso)
                    b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF)
                    if (awbLockAvail) b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
                }
                if (cfg.fastMovingObjects) enforceFastShutter(b)
                if (fastTorch()) applyTorch(b) // the exposure steps above switch the light off
                flashShot?.let { (time, iso) ->
                    b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                    b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, time)
                    b.set(CaptureRequest.SENSOR_FRAME_DURATION, time)
                    b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                    b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH)
                    flashStrength()?.let { (k, max) -> runCatching { b.set(k, (max * flashPercent() / 100).coerceIn(1, max)) } }
                    b.set(CaptureRequest.CONTROL_ENABLE_ZSL, false)
                }
                reqs.add(b.build())
            }
            val shotCalibrationLens = if (cfg.cameraId == LensStore.all) activePhysicalLensId ?: LensStore.all else cfg.cameraId
            val shotRgb = cfg.rgbByLens[shotCalibrationLens]?.split(',')?.mapNotNull { it.trim().toIntOrNull() }
            val shotRed = shotRgb?.getOrNull(0)?.coerceIn(0, 200) ?: cfg.rgbRed
            val shotGreen = shotRgb?.getOrNull(1)?.coerceIn(0, 200) ?: cfg.rgbGreen
            val shotBlue = shotRgb?.getOrNull(2)?.coerceIn(0, 200) ?: cfg.rgbBlue
            val sh = Shot(
                cfg.cameraId, fmt, chars, needRotation(), cfg.photoQuality, reqs.size,
                cfg.bw && !cfg.sensorOutput,
                if (cfg.sensorOutput) 0 else cfg.photoLook, bracket != null, cfg.upscale && !cfg.sensorOutput,
                cfg.glow && !cfg.sensorOutput, cfg.blue && !cfg.sensorOutput,
                if (cfg.sensorOutput) 0 else cfg.lookInFile(cfg.filterId), if (adaptiveLutOn() && cfg.mode == 1) (lutStrengthNow * 100f).roundToInt() else CineLut.strength(cfg.filterId, cfg.photoFilterIntensity),
                if (cfg.sensorOutput) 0 else (cfg.photoContrastByLens[shotCalibrationLens] ?: cfg.photoContrast).coerceIn(0, 100),
                if (cfg.sensorOutput) 100 else shotRed, if (cfg.sensorOutput) 100 else shotGreen, if (cfg.sensorOutput) 100 else shotBlue,
                cfg.backgroundColorShiftEnabled && !cfg.sensorOutput, cfg.backgroundHueShift, cfg.backgroundSaturation, cfg.backgroundTemperature,
                cfg.portraitPhotoModeEnabled, photoPortraitBlurPercent(),
                cfg.bokehEnhancementEnabled, cfg.bokehStrength, cfg.bokehGlow, cfg.bokehShape,
                hasValidAutoPortraitConfirmation(),
                if (bracket != null) hdrGainRange(bracket.ev) else 1f
            )
            if (modnetPhoto() && sh.autoPortraitConfirmed && sh.portraitBlurPercent > 0) ModNetMatte.preload() // compile while the shot is taken
            sh.denoiseMode = cfg.denoiseMode
            sh.scene = cfg.scene
            sh.photoNr = cfg.photoNr.coerceIn(0, 2)
            sh.sensorOutput = cfg.sensorOutput
            sh.gainMap = gainMapOn
            sh.nameMode = SmartName.mode(cfg)
            val raw = fmt == ImageFormat.RAW_SENSOR
            sh.tenBit = raw && tenBit
            // tone-profile and HDR shots come from the phone's sRGB JPEGs, so only RAW developed shots are P3
            sh.p3 = raw && (tenBit || displayP3)
            sh.dng = raw && cfg.photoFormat == 1
            sh.rawOnly = sh.dng && !cfg.saveDng
            if (!raw && cfg.photoP3 && cfg.photoFormat == 0)
                handler.post { ui.onMessage("Display P3 needs RAW on this lens and Normal scene: saving sRGB") }
            sh.fast = cfg.fastMovingObjects
            sh.eight = tv.context.getSharedPreferences("iris_ui", Context.MODE_PRIVATE).getBoolean("photo8", false)
            sh.logId = if (cfg.sensorOutput) 0 else cfg.logInFile(cfg.filterId)
            sh.upscaleMp = cfg.upscaleMp
            sh.enhanceMode = if (cfg.sensorOutput) 0 else cfg.enhanceMode
            sh.enhanceStrength = cfg.enhanceStrength
            sh.enhanceTune = intArrayOf(cfg.enhanceShadows, cfg.enhanceContrast, cfg.enhanceColour, cfg.enhanceWarmth)
            sh.iso = if (bracket != null) bracket.iso[bracket.ev.indexOfFirst { it == 0.0 }] else if (photoManualExposure()) cfg.iso else liveIso
            sh.eyeWanted = cfg.mode == 1 && (cfg.eyeRadialBlur || eyeAuto)
            if (cfg.eyeRadialBlur && cfg.mode == 1 && eyeNx >= 0f && SystemClock.elapsedRealtime() - eyeAtMs < 4_000L) sh.eye = floatArrayOf(eyeNx, eyeNy)
            if (eyeAuto && cfg.mode == 1) {
                sh.autoPortraitConfirmed = false; sh.bokehEnhancement = false // eye radial only: no subject models
                if (SystemClock.elapsedRealtime() - boxAtMs < 1_500L) sh.eye = floatArrayOf(boxX, boxY)
                else sh.eye = null
            }
            if (bracket != null && bracket.exp.size >= 2) {
                val rIdx = bracket.ev.indexOfFirst { it == 0.0 }
                val base = bracket.exp[rIdx].toDouble() * bracket.iso[rIdx]
                sh.hdrRef = rIdx
                sh.hdrExposure = FloatArray(bracket.exp.size) { ((bracket.exp[it].toDouble() * bracket.iso[it]) / base).toFloat().coerceIn(0.02f, 50f) }
            }
            sh.cutout = pendingCutout?.takeIf { SystemClock.elapsedRealtime() - it.atMs < 2_500L }
            pendingCutout = null
            synchronized(lock) { shot = sh }
            if (plan != null && plan.expNs * reqs.size >= 1_500_000_000L) {
                longEndAt = SystemClock.elapsedRealtime() + (plan.expNs * reqs.size) / 1_000_000L + 800L
                handler.post(longTick)
            }
            if (buffered != null) {
                // the picture is already here: hand it to the normal pipeline without asking the camera for another
                val quality = cfg.photoQuality.coerceIn(50, 100)
                sh.fromBuffer = true
                sh.iso = if (photoManualExposure()) cfg.iso else zslIso
                zslEncoder.execute {
                    // turn the raw frame upright BEFORE encoding, so the picture is compressed only once
                    val turn = if (!needsPixelWork(sh) && !wantsGainMap(sh)) ((sh.rotDeg % 360) + 360) % 360 else 0
                    val bytes = runCatching { buffered.rotated(turn).jpeg(maxOf(quality, 95)) }.getOrNull()
                    if (bytes != null && turn != 0) sh.rotDeg = 0
                    synchronized(lock) {
                        val res = lastResult
                        if (bytes == null || res == null || shot !== sh) {
                            if (shot === sh) shot = null
                            handler.post { ui.onMessage("Couldn't save that frame") }
                            finishBusy()
                        } else {
                            sh.jpegs.add(bytes)
                            sh.result = res
                            sh.completedResults = 1
                            maybeProcess()
                        }
                    }
                }
                return
            }
            if (reqs.size == 1) s.capture(reqs[0], captureCb, cbHandler) else s.captureBurst(reqs, captureCb, cbHandler)
        } catch (e: Exception) {
            synchronized(lock) { shot = null }
            endLong()
            ui.onMessage("Couldn't take photo: ${e.message}")
            finishBusy()
        }
    }

    private val captureCb = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
            handler.post { releaseFlashFocus() } // the flash picture is taken: the focus lock set for it is released
            synchronized(lock) {
                shot?.let {
                    it.result = res
                    it.detectedFaceCount = max(it.detectedFaceCount, res.get(CaptureResult.STATISTICS_FACES)?.size ?: 0)
                    it.completedResults++
                }
                maybeProcess()
            }
        }

        override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
            synchronized(lock) {
                val sh = shot
                // Night / Astro burst: one lost frame only shortens the sum; keep the frames that did arrive
                if (sh != null && !sh.started && sh.expected > 1 && !sh.hdr && sh.format != ImageFormat.RAW_SENSOR) {
                    sh.expected--
                    handler.post { ui.onMessage("A frame was lost; saving the rest") }
                    maybeProcess()
                    return
                }
                shot?.image?.close()
                shot = null
            }
            handler.post {
                endLong()
                ui.onMessage("Capture failed")
            }
            finishBusy()
        }
    }

    private fun onImage(r: ImageReader) {
        val img = try {
            r.acquireNextImage()
        } catch (e: Exception) {
            null
        } ?: return
        synchronized(lock) {
            val sh = shot
            if (sh == null) {
                img.close()
            } else if (sh.format == ImageFormat.RAW_SENSOR) {
                if (sh.image != null) img.close() else sh.image = img
                maybeProcess()
            } else {
                // copy the JPEG out straight away so the reader is free for the next shot
                try {
                    val buf = img.planes[0].buffer
                    val bytes = ByteArray(buf.remaining())
                    buf.get(bytes)
                    sh.jpegs.add(bytes)
                } catch (_: Exception) {
                }
                img.close()
                maybeProcess()
            }
        }
    }

    /** Must be called while holding [lock]. */
    private fun maybeProcess() {
        val sh = shot ?: return
        if (sh.started) return
        if (sh.format == ImageFormat.RAW_SENSOR) {
            if (sh.image == null || sh.result == null) return
        } else if (sh.jpegs.size < sh.expected || sh.completedResults < sh.expected || sh.result == null) {
            // Wait for every capture result as well as every JPEG so the face count is final
            // before deciding whether to run portrait and bokeh processing.
            return
        }
        sh.started = true
        shot = null
        handler.post {
            endLong()
            ui.onPhotoCaptured()
        }
        // the picture is in memory: the shutter is free again while it is processed
        if (sh.format == ImageFormat.RAW_SENSOR) rawJobs.incrementAndGet()
        if (sh.fromBuffer && preQueue.isNotEmpty()) handler.post { savePreFrame(false) } // shutter stays busy until all are handed over
        else {
            busy = false
            handler.post { ui.onBusy(false) }
        }
        sh.id = jobIds.incrementAndGet()
        prog(sh, 0)
        jobCount.incrementAndGet()
        procExec.execute { processShot(sh) }
    }

    private val jobIds = java.util.concurrent.atomic.AtomicInteger(0)

    /** Reports processing progress of a shot to the UI ("Processing...27%"). */
    private fun prog(sh: Shot, percent: Int) { handler.post { ui.onProcessing(sh.id, percent) } }

    /** ISO of the shot: planned value, else the one the camera reported. */
    private fun effectiveIso(sh: Shot): Int {
        if (sh.iso > 0) return sh.iso
        val r = runCatching { sh.result?.get(CaptureResult.SENSOR_SENSITIVITY) }.getOrNull()
        return r ?: 800
    }

    private fun autoPortraitSubject(sh: Shot): Boolean =
        sh.autoPortraitConfirmed && sh.detectedFaceCount in 1..2


    private fun modnetPhoto() = cfg.portraitPhotoModel == 1 && ModNetMatte.available()

    /** Eye position (fraction of the upright picture) for the photo-only eye radial blur; set by MainActivity's eye tracker. */
    @Volatile var eyeAuto = false // eye radial blur is selected: centre it on the eye autofocus box
    @Volatile private var boxX = 0f
    @Volatile private var boxY = 0f
    @Volatile private var boxAtMs = 0L
    fun noteEyeBox(x: Float, y: Float) { boxX = x; boxY = y; boxAtMs = SystemClock.elapsedRealtime() }
    @Volatile private var eyeNx = -1f
    @Volatile private var eyeNy = 0f
    @Volatile private var eyeAtMs = 0L
    /** The eye seen in the last few seconds as view fractions, or null (for the dialog's preview). */
    fun lastEye(): FloatArray? = if (eyeNx >= 0f && SystemClock.elapsedRealtime() - eyeAtMs < 3000L) floatArrayOf(eyeNx, eyeNy) else null

    fun noteEye(x: Float, y: Float) {
        eyeNx = x; eyeNy = y; eyeAtMs = SystemClock.elapsedRealtime()
    }

    /** Portrait video eye blur: fed by every detection (the recorder wants y going up, and smooths it itself). */
    fun noteVideoEye(x: Float, y: Float) {
        noteEye(x, y)
        crop?.setEyeRadial(x, 1f - y)
    }

    /** Portrait blur subject rule: 1-2 faces,. */
    private fun portraitBlurSubject(sh: Shot): Boolean =
        sh.autoPortraitConfirmed && (sh.detectedFaceCount in 1..2 || (modnetPhoto() && sh.detectedFaceCount == 0))

    /** Apply the selected filter; Natural otherwise stays untouched. */
    private val segExec = Executors.newSingleThreadExecutor()

    /** Stock ISP noise reduction for stills and HDR frames, from Image > Noise reduction: Off / Standard / Heavy. */
    private fun applyPhotoNr(b: CaptureRequest.Builder) {
        val level = if (cfg.sensorOutput && cfg.sensorDisableNr) 0 else if (cfg.scene in 1..2) 2 else cfg.photoNr.coerceIn(0, 2)
        val modes = when (level) {
            0 -> listOf(CameraMetadata.NOISE_REDUCTION_MODE_OFF, CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL)
            1 -> listOf(CameraMetadata.NOISE_REDUCTION_MODE_FAST, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
            else -> listOf(CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY, CameraMetadata.NOISE_REDUCTION_MODE_FAST)
        }
        pick(b, CaptureRequest.NOISE_REDUCTION_MODE, CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, modes)
    }

    private fun finishLook(bmp0: Bitmap, sh: Shot): Bitmap {
        var bmp = bmp0
        prog(sh, 66)
        // The person cut-out only depends on the picture's shape, not its colours, so it is made on another thread
        // WHILE the look / detail / contrast passes run below (a standby cut-out from the preview skips the model entirely).
        val needsCutout = sh.backgroundColorShift || sh.bokehEnhancement || (autoPortraitSubject(sh) && !modnetPhoto())
        var cut: CutoutCache.Cutout? = sh.cutout?.takeIf { needsCutout && CutoutCache.matches(it, bmp.width, bmp.height) }
        var cutFuture: java.util.concurrent.Future<CutoutCache.Cutout?>? = null
        if (needsCutout && cut == null) {
            val small = CutoutCache.scaledForSeg(bmp)
            cutFuture = segExec.submit<CutoutCache.Cutout?> {
                try { CutoutCache.segmentSmall(small) } finally { small.recycle() }
            }
        }
        // MODNet photo matte: started now, in parallel with the look / detail passes (model load + inference overlap them)
        var modnetFuture: java.util.concurrent.Future<FloatArray?>? = null
        if (modnetPhoto() && portraitBlurSubject(sh) && sh.portraitBlurPercent > 0) {
            val s512 = Bitmap.createScaledBitmap(bmp, 512, 512, true)
            modnetFuture = segExec.submit<FloatArray?> { try { ModNetMatte.run(s512) } finally { s512.recycle() } }
        }
        // highlight roll-off before the look: LUT looks do it inside the LUT pass, every other look gets it here
        val rollLevel = ToneFx.roll().coerceIn(0, 2)
        val rolled = if (rollLevel > 0 && !(sh.filterId > 0 && CineLut.has(sh.filterId))) runCatching { PhotoGpuProcessor.highlightRollOff(bmp, rollLevel) }.getOrNull() else null
        var out = Look.apply(rolled ?: bmp, sh.bw)
        if (rolled != null && out !== rolled) rolled.recycle()
        // Purkinje shift (below 0.15 luma): one GPU pass
        val purkLvl = ToneFx.purk().coerceIn(0, 3)
        if (purkLvl > 0) PhotoGpuProcessor.toneFinish(out, 0f, purkLvl)?.let { fr -> if (out !== bmp) out.recycle(); out = fr }
        if (out !== bmp) bmp.recycle()
        val rawMonoDone = sh.filterId == CineLut.RAW_MONO && sh.format == ImageFormat.RAW_SENSOR
        // colour enhancement corrects the photo before any look; a LOG picture is meant to stay flat
        if (sh.enhanceMode > 0 && sh.logId == 0 && !sh.bw && !rawMonoDone) {
            try {
                val better = Enhance.apply(AiModels.ctx, out, sh.enhanceMode, sh.enhanceStrength, sh.enhanceTune, sh.iso,
                    // HDR photos that already had shadow lift are not lifted twice
                    !(sh.hdr && AiModels.ctx.getSharedPreferences("iris_ui", 0).getInt("zerodce4", ZeroDce.DEFAULT_PCT) > 0))
                if (better !== out) { out.recycle(); out = better }
            } catch (t: Throwable) {
                Log.w("IrisCam", "Colour enhancement failed", t)
                handler.post { ui.onMessage("Colour enhancement could not run; photo saved without it") }
            }
        }
        // LOG first, so the look sits on top of it
        if (sh.logId > 0) {
            val logged = Look.applyPreset(out, sh.logId, 100)
            if (logged !== out) { out.recycle(); out = logged }
        }
        if (((sh.filterId > 0 && sh.filterIntensity > 0) || sh.bw) && !rawMonoDone) {
            val filtered = Look.applyPreset(out, sh.filterId, sh.filterIntensity)
            if (filtered !== out) {
                out.recycle()
                out = filtered
            }
        }
        // Subtle GPU denoise and detail recovery for photos already using an effect pipeline.
        if (!sh.fast && ((sh.filterId > 0 && sh.filterIntensity > 0) || sh.contrast > 0 ||
            sh.bw || sh.photoLook != 0 || sh.backgroundColorShift ||
            sh.portraitPhotoMode || sh.bokehEnhancement || autoPortraitSubject(sh) || sh.eyeWanted)) {
            // Portraits: no denoise (it smoothed skin and made the face look soft) and a firmer detail pass instead.
            val portraitShot = sh.portraitPhotoMode || sh.bokehEnhancement || autoPortraitSubject(sh)
            val detailed = PhotoGpuProcessor.enhanceDetails(out, 0f, if (portraitShot) 0.24f else 0.12f)
            if (detailed != null) {
                out.recycle()
                out = detailed
            }
        }
        // One cut-out serves portrait blur, colour shift and bokeh: the standby one from the live preview when it fits this
        // picture, otherwise a single segmentation of the finished photo (these effects used to run the model up to 3 times).
        if (needsCutout && cut == null) {
            cut = runCatching { cutFuture?.get(60, TimeUnit.SECONDS) }.getOrNull() ?: CutoutCache.segmentSubject(out)
        }
        // one hair-aware refinement (1080p-class) serves portrait blur, colour shift and bokeh
        if (cut != null && !cut.refined && (sh.backgroundColorShift || (portraitBlurSubject(sh) && sh.portraitBlurPercent > 0))) {
            // second model pass on a crop of the subject from the full-size photo (hair gets many more model pixels), then the matte
            val c0 = cut!!
            cut = runCatching {
                CutoutCache.cropPass(out, c0.mask, c0.w, c0.h, 1024, false) { b -> CutoutCache.segmentSmall(b)?.mask }
            }.getOrNull() ?: cut
            cut = HairMatte.refineCutout(cut!!, out) ?: cut
        }
        // Portrait processing requires the user's five-minute confirmation and exactly one or two faces.
        // Blur follows Smart (distance based) or the Manual amount; 0 = no blur is applied.
        if (portraitBlurSubject(sh) && sh.portraitBlurPercent > 0) {
            val blurPercent = sh.portraitBlurPercent
            val mm = runCatching { modnetFuture?.get(60, TimeUnit.SECONDS) }.getOrNull()
            val blurred = runCatching { PhotoPortraitBlur.apply(out, blurPercent, sh.detectedFaceCount, cut, cfg.portraitPhotoModel, mm, cfg.bgToneLevel) }.getOrNull()
            if (blurred != null) { out.recycle(); out = blurred }
            else handler.post { ui.onMessage("Portrait Photo Mode could not detect a clear subject; saved without blur.") }
        }
        if (sh.eyeWanted) { // photo-only eye radial blur, centred on the eye found in this very photo
            val e = PhotoEyeBlur.findEye(out, sh.eye) ?: sh.eye
            if (e == null) handler.post { ui.onMessage("No face found: photo saved without eye blur") }
            else {
                val eb = runCatching { PhotoEyeBlur.apply(out, e[0], e[1], e.getOrElse(2) { 0f }) }.getOrNull()
                if (eb != null) { if (eb !== out) out.recycle(); out = eb }
                else handler.post { ui.onMessage("Eye radial blur could not run on this photo") }
            }
        }
        if (sh.backgroundColorShift) {
            val shifted = runCatching {
                PhotoBackgroundColorShift.apply(out, sh.backgroundHueShift, sh.backgroundSaturation, sh.backgroundTemperature, cut)
            }.getOrNull()
            if (shifted != null) {
                out.recycle()
                out = shifted
            } else {
                handler.post { ui.onMessage("Background Colour Shift could not identify a clear subject; saved the photo without the effect.") }
            }
        }
        // Bokeh follows the same confirmation and one/two-face gate as portrait blur.
        if (autoPortraitSubject(sh)) {
            val enhanced = runCatching { PhotoBokehEnhancement.apply(out, sh.bokehStrength, sh.bokehGlow, sh.bokehShape, cut) }.getOrNull()
            if (enhanced != null) { out.recycle(); out = enhanced }
            else handler.post { ui.onMessage("Bokeh Enhancement found no suitable background highlights; saved the photo unchanged.") }
        }
        // contrast, RGB trim and EV gain: ONE matrix pass (was up to three separate 8-bit passes), dithered on the GPU
        val fm = ColorMatrix()
        var fmUsed = false
        if (sh.contrast > 0) {
            val factor = 1f + sh.contrast.coerceIn(0, 100) / 100f
            val offset = 127.5f * (1f - factor)
            fm.set(floatArrayOf(
                factor, 0f, 0f, 0f, offset,
                0f, factor, 0f, 0f, offset,
                0f, 0f, factor, 0f, offset,
                0f, 0f, 0f, 1f, 0f
            ))
            fmUsed = true
        }
        if (sh.rgbRed != 100 || sh.rgbGreen != 100 || sh.rgbBlue != 100) {
            fm.postConcat(Look.rgbMatrix(sh.rgbRed, sh.rgbGreen, sh.rgbBlue)); fmUsed = true
        }
        if (Perf.evGain != 1f && kotlin.math.abs(Perf.evGain - 1f) >= 0.01f) {
            val g = Perf.evGain
            fm.postConcat(ColorMatrix(floatArrayOf(g, 0f, 0f, 0f, 0f, 0f, g, 0f, 0f, 0f, 0f, 0f, g, 0f, 0f, 0f, 0f, 0f, 1f, 0f))); fmUsed = true
        }
        if (fmUsed) {
            val fin = PhotoGpuProcessor.applyColorMatrix(out, fm.array) ?: Deep.like(out).also { bitmap ->
                Canvas(bitmap).drawBitmap(out, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter = ColorMatrixColorFilter(fm) })
            }
            out.recycle()
            out = fin
        }
        return out
    }

    /** True when the shot has any look, profile, colour or portrait effect that has to be rendered into the pixels. */
    private fun needsPixelWork(sh: Shot): Boolean = sh.enhanceMode > 0 || sh.upscale || sh.eight || sh.eyeWanted ||
        sh.logId > 0 || (sh.filterId > 0 && sh.filterIntensity > 0) || sh.contrast > 0 ||
            sh.rgbRed != 100 || sh.rgbGreen != 100 || sh.rgbBlue != 100 ||
            sh.bw || sh.photoLook != 0 || sh.backgroundColorShift || ToneFx.purk() > 0 || ToneFx.roll() > 0 ||
            sh.portraitPhotoMode || sh.bokehEnhancement || autoPortraitSubject(sh)

    private fun processShot(sh: Shot) {
        var saved: Uri? = null
        prog(sh, 5)
        try {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val base = if (SmartName.on(tv.context)) SmartName.build(tv.context, sh.nameMode) else "IMG_${stamp}_L${sh.lens}"
            if (Build.VERSION.SDK_INT >= 34 && sh.format == ImageFormat.JPEG_R && !needsPixelWork(sh)) {
                // Nothing to render into the picture: keep the camera's native Ultra HDR file untouched.
                saved = saveBytes(sh.jpegs.first(), "$base.jpg", sh)
            } else if (Build.VERSION.SDK_INT >= 34 && sh.format == ImageFormat.JPEG_R) {
                // Looks and portrait effects are rendered into the pixels, so this shot is saved as a normal JPEG.
                val bytes = sh.jpegs.first()
                val bmp = ImgDecode.decode(bytes)
                    ?: throw IllegalStateException("Couldn't decode the Ultra HDR photo for face effects")
                val map = GainMaps.rotated(bmp, sh.rotDeg)
                val out = finishLook(rotateBy(bmp, sh.rotDeg), sh)
                saved = saveBitmap(out, "$base.jpg", sh.quality, sh, map)
                out.recycle()
            } else if (sh.hdr && sh.jpegs.size >= 2) {
                saved = processHdr(sh, base)
            } else if (sh.format == ImageFormat.RAW_SENSOR) {
                val img = sh.image!!
                val res = sh.result!!
                // the untouched sensor data first: a failure in processing must not lose it
                val dngUri = if (sh.dng) runCatching { saveDngFile(img, sh, res, "$base.dng") }
                    .onFailure { handler.post { ui.onMessage("DNG could not be saved; keeping the developed picture") } }
                    .getOrNull() else null
                if (sh.rawOnly && dngUri != null) {
                    img.close()
                    sh.image = null
                    saved = dngUri
                } else {
                    img.planes[0].buffer.rewind()
                    val dev = if (sh.filterId == CineLut.RAW_MONO) RawDeveloper.developMono(img, sh.chars, res, sh.tenBit)
                        else RawDeveloper.develop(img, sh.chars, res, Trim(), sh.p3, sh.tenBit)
                    img.close()
                    sh.image = null
                    if (sh.p3) PhotoNr.apply(dev, if (sh.scene in 1..2) 2 else sh.photoNr)
                    val out = finishLook(rotateBy(dev, sh.rotDeg), sh)
                    saved = saveBitmap(out, "$base.jpg", sh.quality, sh)
                    out.recycle()
                }
            } else if (sh.jpegs.size > 1) {
                // astro: several long frames added together (linear light) to make up the full exposure
                val sum = FrameStack.sum(sh.jpegs, sh.scene == 1) ?: throw IllegalStateException("Couldn't combine the frames")
                val out = finishLook(rotateBy(sum, sh.rotDeg), sh)
                saved = saveBitmap(out, "$base.jpg", sh.quality, sh)
                out.recycle()
            } else {
                val bytes = sh.jpegs[0]
                saved = if (needsPixelWork(sh) || (Build.VERSION.SDK_INT >= 34 && wantsGainMap(sh))) {
                    val bmp = ImgDecode.decode(bytes)
                    val out = finishLook(rotateBy(bmp, sh.rotDeg), sh)
                    val u = saveBitmap(out, "$base.jpg", sh.quality, sh)
                    out.recycle()
                    u
                } else {
                    saveBytes(if (sh.fromBuffer) uprightJpeg(bytes, sh.rotDeg) else bytes, "$base.jpg", sh)
                }
            }
        } catch (t: Throwable) {
            try {
                sh.image?.close()
            } catch (_: Exception) {
            }
            val msg = t.message ?: t.javaClass.simpleName
            handler.post { ui.onMessage("Photo failed: $msg") }
        } finally {
            if (sh.format == ImageFormat.RAW_SENSOR) rawJobs.decrementAndGet()
            jobCount.decrementAndGet()
            handler.removeCallbacks(releaseIdle)
            handler.postDelayed(releaseIdle, 6_000L)
            handler.post { ui.onProcessing(sh.id, -1) }
            val u = saved
            if (u != null) lastPhotoUri = u
            handler.post {
                ui.onBusy(false)
                if (u != null) ui.onPhotoSaved(u)
            }
        }
    }

    /**
     * Three-frame HDR: fuse, then (if any look / profile / portrait / colour effect is on) render those effects into the
     * fused picture exactly as for a normal photo. Without effects the fused picture is saved with an Ultra HDR gain map;
     * with effects the gain map would no longer match the pixels, so a standard JPEG is saved.
     */
    private fun processHdr(sh: Shot, base: String): Uri? = try {
        processHdrFrames(sh, base)
    } finally {
        PhotoGpuProcessor.releaseGl() // its full-size textures would otherwise stay allocated until the next photo
    }

    private fun processHdrFrames(sh: Shot, base: String): Uri? {
        if (!needsPixelWork(sh)) {
            fuseAndSave(sh, base)?.let { return it }
            // fusion failed (e.g. out of memory): the 0 EV frame untouched
            return saveBytes(uprightJpeg(sh.jpegs[sh.hdrRef], sh.rotDeg), "$base.jpg", sh)
        }
        val fused = fuseShot(sh)
        val map: Any? = if (Build.VERSION.SDK_INT >= 34 && sh.gainMap) fused?.gainMap?.let { GainMaps.merged(it, sh.hdrFactor) } else null
        val bmp = fused?.bitmap ?: run {
            val b = ImgDecode.decode(sh.jpegs[sh.hdrRef])
                ?: throw IllegalStateException("Couldn't decode the HDR base exposure")
            rotateBy(b, sh.rotDeg)
        }
        val out = finishLook(bmp, sh)
        val uri = saveBitmap(out, "$base.jpg", sh.quality, sh, map)
        out.recycle()
        fused?.gainMap?.recycle()
        return uri
    }

    /**
     * Mertens exposure fusion of the 3-frame bracket (order -1, 0, +1 EV; the 0 EV frame is the reference).
     * Returns the fused upright picture and its gain map, or null (after telling the user) if anything goes wrong.
     */
    private fun fuseShot(sh: Shot): MertensHdr.Result? {
        prog(sh, 12)
        val fused = try {
            MertensHdr.fuse(sh.jpegs, sh.hdrRef, sh.rotDeg, sh.hdrExposure, sh.hdrFactor, 0f, 0f,
                (sh.cutout ?: CutoutCache.fresh(4_000L))?.let { HdrMasks.Upright(it.mask, it.w, it.h) })
        } catch (t: Throwable) {
            Log.w("IrisCam", "Mertens fusion failed", t)
            handler.post { ui.onMessage("HDR fusion failed (${t.javaClass.simpleName}); using the normal 0 EV frame") }
            null
        } ?: return null
        prog(sh, 60)
        val lift = AiModels.ctx.getSharedPreferences("iris_ui", 0).getInt("zerodce4", ZeroDce.DEFAULT_PCT)
        if (lift > 0 && ZeroDce.available() && !ZeroDce.apply(fused.bitmap, lift / 100f))
            handler.post { ui.onMessage("Shadow lift could not run; saved plain HDR") }
        var clean = fused.bitmap
        fun step(next: android.graphics.Bitmap?) { if (next != null) { if (clean !== fused.bitmap) clean.recycle(); clean = next } }
        // Lifting shadows also lifts their noise, so after the ISP's own NR a light edge-preserving clean-up follows.
        // It scales with the lift, the ISO and Image > Noise reduction (Off = none), and only runs when shadow lift ran.
        val nr = sh.photoNr
        var denoise = 0f
        if (lift > 0 && nr > 0) {
            val k = (lift / 30f) * (if (nr == 2) 1.6f else 1f)
            step(runCatching { PhotoGpuProcessor.chromaDenoise(clean, (0.4f * k).coerceAtMost(0.9f)) }.getOrNull())
            denoise = (if (effectiveIso(sh) >= 800) 0.20f else 0.12f) * k
        }
        step(runCatching { PhotoGpuProcessor.enhanceDetails(clean, denoise.coerceAtMost(0.4f), 0.08f) }.getOrNull())
        if (clean !== fused.bitmap) {
            fused.bitmap.recycle()
            return MertensHdr.Result(clean, fused.gainMap, fused.ghostFraction, fused.shifts)
        }
        return fused
    }

    /** Fuses, encodes and saves the bracket. Returns the saved Uri, or null if fusion was not possible. */
    private fun fuseAndSave(sh: Shot, base: String): Uri? {
        val fused = fuseShot(sh) ?: return null
        var uri: Uri? = null
        try {
            val gm = if (sh.gainMap) fused.gainMap else null
            var withMap = false
            if (gm != null && Build.VERSION.SDK_INT >= 34) {
                // Android's own encoder writes the gain map
                withMap = runCatching { GainMaps.attach(fused.bitmap, GainMaps.merged(gm, sh.hdrFactor)) }
                    .onFailure { Log.w("IrisCam", "Gain map failed", it) }.isSuccess
            }
            val stream = ByteArrayOutputStream()
            if (!fused.bitmap.compress(Bitmap.CompressFormat.JPEG, sh.quality.coerceIn(97, 100), stream))
                throw IllegalStateException("Couldn't encode the fused HDR picture")
            val baseBytes = stream.toByteArray()
            fused.bitmap.recycle()
            val blob = if (withMap) baseBytes else null
            fused.gainMap?.recycle()
            uri = saveBytes(blob ?: baseBytes, "$base.jpg", sh)
            handler.post {
                when {
                    blob == null -> {} // saved as a normal JPEG
                    UltraHdr.recognised(blob) == false -> ui.onMessage("Saved, but this phone's decoder didn't report an HDR gain map")
                    else -> {} // saved: the progress pill just disappears
                }
            }
        } catch (t: Throwable) {
            Log.w("IrisCam", "Saving fused HDR failed", t)
            if (!fused.bitmap.isRecycled) fused.bitmap.recycle()
            fused.gainMap?.let { if (!it.isRecycled) it.recycle() }
            return null
        }
        return uri
    }

    private fun rotateBy(b: Bitmap, deg: Int): Bitmap {
        if (deg == 0) return b
        val m = Matrix()
        m.postRotate(deg.toFloat())
        val r = Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, false)
        b.recycle()
        return r
    }

    /** Decode, physically orient, and re-encode a JPEG frame for multi-frame HDR alignment. */
    private fun uprightJpeg(bytes: ByteArray, degrees: Int): ByteArray {
        if (degrees % 360 == 0) return bytes // already upright: no decode / re-encode generation
        var bitmap = ImgDecode.decode(bytes)
            ?: throw IllegalStateException("Couldn't decode an HDR frame")
        bitmap = rotateBy(bitmap, degrees)
        return try {
            val stream = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 100, stream))
                throw IllegalStateException("Couldn't encode an upright HDR frame")
            stream.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    private fun newImageUri(name: String, mime: String): Uri {
        val v = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Iris Cam/")
            put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        return ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v)
            ?: throw IllegalStateException("Can't create file")
    }

    private inline fun deleteOnFailure(uri: Uri, write: () -> Unit) {
        try {
            write()
        } catch (t: Throwable) {
            runCatching { ctx.contentResolver.delete(uri, null, null) }
            throw t
        }
    }

    private fun finishImageUri(uri: Uri) {
        val v = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
        ctx.contentResolver.update(uri, v, null, null)
    }

    private fun saveBytes(bytes: ByteArray, name: String, sh: Shot? = null): Uri {
        sh?.let { prog(it, 92) }
        val uri = newImageUri(name, "image/jpeg")
        deleteOnFailure(uri) {
            ctx.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
            writeExif(uri, sh)
            finishImageUri(uri)
        }
        if (sh?.fast != true) frameCopy(uri, name)
        return uri
    }

    /** A failed frame never affects the photo itself. */
    private fun frameCopy(src: Uri, name: String) {
        try {
            val framed = PhotoFrame.render(ctx, src) ?: return
            val uri = newImageUri(name.removeSuffix(".jpg") + "_frame.jpg", "image/jpeg")
            deleteOnFailure(uri) {
                ctx.contentResolver.openOutputStream(uri)!!.use { check(framed.compress(Bitmap.CompressFormat.JPEG, 97, it)) }
                finishImageUri(uri)
            }
            framed.recycle()
        } catch (t: Throwable) {
            Log.w("IrisCam", "Framed copy failed", t)
            handler.post { ui.onMessage("Photo saved, but the framed copy failed") }
        }
    }

    /** Area-friendly downscale (halving first) so 8 MP keeps the detail and averages out noise. */
    private fun eightMp(src: Bitmap): Bitmap {
        val k = kotlin.math.sqrt(8_000_000.0 / (src.width.toLong() * src.height))
        if (k >= 0.99) return src
        val w = (src.width * k).roundToInt()
        val h = (src.height * k).roundToInt()
        var big = src
        while (big.width / 2 >= w) {
            val half = Bitmap.createScaledBitmap(big, big.width / 2, big.height / 2, true)
            if (big !== src) big.recycle()
            big = half
        }
        val out = Bitmap.createScaledBitmap(big, w, h, true)
        if (big !== src && big !== out) big.recycle()
        return out
    }

    /** Bursts stay fast and sensor output stays untouched. */
    private fun wantsGainMap(sh: Shot) = sh.gainMap && !sh.fast && !sh.sensorOutput

    private fun saveBitmap(bmp: Bitmap, name: String, q: Int, sh: Shot? = null, hdrMap: Any? = null): Uri {
        sh?.let { prog(it, 92) }
        var small = if (sh?.eight == true) eightMp(bmp) else bmp
        if (sh?.upscale == true) {
            // Look.upscale works on 8-bit pixels; if memory runs out the photo is saved at its captured size
            try {
                val base = if (Deep.isDeep(small)) small.copy(Bitmap.Config.ARGB_8888, false) else small
                val big = Look.upscale(base, sh.upscaleMp * 1_000_000L)
                if (base !== small && base !== big) base.recycle()
                if (big !== small) { if (small !== bmp) small.recycle(); small = big }
            } catch (e: OutOfMemoryError) {
                handler.post { ui.onMessage("Not enough memory to upscale: saved at the normal size") }
            }
        }
        try {
            val jpeg = if (Deep.isDeep(small)) small.copy(Bitmap.Config.ARGB_8888, true) else small
            // the pixel values are P3 already: tag them so the JPEG carries the P3 profile
            if (sh?.p3 == true) jpeg.setColorSpace(ColorSpace.get(ColorSpace.Named.DISPLAY_P3))
            var wantHdr = false
            if (Build.VERSION.SDK_INT >= 34 && sh != null && (wantsGainMap(sh) || hdrMap != null)) {
                wantHdr = runCatching { GainMaps.attach(jpeg, hdrMap as GainMaps.Source?) }
                    .onFailure { Log.w("IrisCam", "Gain map failed", it) }.isSuccess
            }
            val uri = newImageUri(name, "image/jpeg")
            deleteOnFailure(uri) {
                ctx.contentResolver.openOutputStream(uri)!!.use {
                    check(jpeg.compress(Bitmap.CompressFormat.JPEG, q, it)) { "Couldn't encode the picture" }
                }
                if (jpeg !== small) jpeg.recycle()
                writeExif(uri, sh)
                finishImageUri(uri)
            }
            if (sh?.fast != true) frameCopy(uri, name)
            if (wantHdr) {
                // check the finished file, after the metadata was written
                val kept = runCatching { ctx.contentResolver.openInputStream(uri)!!.use {
                    BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = 16 })
                        ?.let { b -> b.hasGainmap().also { _ -> b.recycle() } }
                } }.getOrNull()
                if (kept == false) handler.post { ui.onMessage("Saved, but the Ultra HDR gain map was not kept") }
            }
            return uri
        } finally {
            if (small !== bmp) small.recycle()
        }
    }

    private fun saveDngFile(img: Image, sh: Shot, res: TotalCaptureResult, name: String): Uri {
        val uri = newImageUri(name, "image/x-adobe-dng")
        try {
            DngCreator(sh.chars, res).use { dng ->
                dng.setOrientation(when (sh.rotDeg) { 90 -> 6; 180 -> 3; 270 -> 8; else -> 1 })
                locationProvider?.invoke()?.let { dng.setLocation(it) }
                ctx.contentResolver.openOutputStream(uri)!!.use { dng.writeImage(it, img) }
            }
            finishImageUri(uri)
            return uri
        } catch (t: Throwable) {
            runCatching { ctx.contentResolver.delete(uri, null, null) }
            throw t
        }
    }

    /** Where the photo / video was taken (set by the UI when Tools > Location tag is on and permission is granted). */
    @Volatile var locationProvider: (() -> android.location.Location?)? = null

    /**
     * Writes the metadata a gallery or editor expects: make / model / software, date and time zone, exposure time, ISO,
     * aperture, focal length (and 35 mm equivalent), exposure bias, white balance, flash, lens, picture size and GPS.
     * Values come from the capture result when it is there, otherwise from the current settings.
     */
    private fun writeExif(uri: Uri, sh: Shot?) {
        try {
            ctx.contentResolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                val ex = androidx.exifinterface.media.ExifInterface(pfd.fileDescriptor)
                fillExif(ex, sh)
                ex.saveAttributes()
            }
        } catch (_: Throwable) {
            // metadata is best effort: the photo itself is already saved
        }
    }

    private fun fillExif(ex: androidx.exifinterface.media.ExifInterface, sh: Shot?) {
                val now = Date()
                val stamp = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(now)
                val tz = java.util.TimeZone.getDefault().getOffset(now.time) / 60000
                val offset = "%s%02d:%02d".format(if (tz < 0) "-" else "+", Math.abs(tz) / 60, Math.abs(tz) % 60)
                ex.setAttribute(androidx.exifinterface.media.ExifInterface.TAG_MAKE, Build.MANUFACTURER)
                ex.setAttribute(androidx.exifinterface.media.ExifInterface.TAG_MODEL, Build.MODEL)
                ex.setAttribute(androidx.exifinterface.media.ExifInterface.TAG_SOFTWARE, "Iris Cam")
                ex.setAttribute(androidx.exifinterface.media.ExifInterface.TAG_DATETIME, stamp)
                ex.setAttribute(androidx.exifinterface.media.ExifInterface.TAG_DATETIME_ORIGINAL, stamp)
                ex.setAttribute(androidx.exifinterface.media.ExifInterface.TAG_DATETIME_DIGITIZED, stamp)
                ex.setAttribute(androidx.exifinterface.media.ExifInterface.TAG_OFFSET_TIME, offset)
                ex.setAttribute(androidx.exifinterface.media.ExifInterface.TAG_OFFSET_TIME_ORIGINAL, offset)
                ex.setAttribute(androidx.exifinterface.media.ExifInterface.TAG_COLOR_SPACE, if (sh?.p3 == true) "65535" else "1")
                if (ex.getAttribute(androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION) == null)
                    ex.setAttribute(androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION, "1")
                if (sh != null) {
                    val r = sh.result
                    val ch = sh.chars
                    val expNs = r?.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                    if (expNs != null && expNs > 0) {
                        ex.setAttribute(androidx.exifinterface.media.ExifInterface.TAG_EXPOSURE_TIME, "%.9f".format(Locale.US, expNs / 1e9))
                    }
                    val iso = r?.get(CaptureResult.SENSOR_SENSITIVITY)
                    if (iso != null) ex.setAttribute(androidx.exifinterface.media.ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, iso.toString())
                    val ap = r?.get(CaptureResult.LENS_APERTURE) ?: ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull()
                    if (ap != null) ex.setAttribute(androidx.exifinterface.media.ExifInterface.TAG_F_NUMBER, "%.2f".format(Locale.US, ap))
                    val fl = r?.get(CaptureResult.LENS_FOCAL_LENGTH) ?: ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
                    if (fl != null) {
                        ex.setAttribute(androidx.exifinterface.media.ExifInterface.TAG_FOCAL_LENGTH, "${(fl * 1000).roundToInt()}/1000")
                        val size = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                        if (size != null && size.width > 0f && size.height > 0f) {
                            val diag = Math.hypot(size.width.toDouble(), size.height.toDouble())
                            val eq = (fl * 43.2666 / diag * (if (zoom > 1f) zoom else 1f)).roundToInt()
                            ex.setAttribute(androidx.exifinterface.media.ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, eq.toString())
                        }
                    }
                    ex.setAttribute(androidx.exifinterface.media.ExifInterface.TAG_LENS_MODEL, runCatching { cameraLabel(sh.lens) }.getOrDefault(sh.lens))
                    ex.setAttribute(androidx.exifinterface.media.ExifInterface.TAG_LENS_MAKE, Build.MANUFACTURER)
                    val awbAuto = (r?.get(CaptureResult.CONTROL_AWB_MODE) ?: CameraMetadata.CONTROL_AWB_MODE_AUTO) == CameraMetadata.CONTROL_AWB_MODE_AUTO
                    ex.setAttribute(androidx.exifinterface.media.ExifInterface.TAG_WHITE_BALANCE, if (awbAuto) "0" else "1")
                    val aeOff = r?.get(CaptureResult.CONTROL_AE_MODE) == CameraMetadata.CONTROL_AE_MODE_OFF
                    ex.setAttribute(androidx.exifinterface.media.ExifInterface.TAG_EXPOSURE_MODE, if (aeOff) "1" else "0")
                    ex.setAttribute(androidx.exifinterface.media.ExifInterface.TAG_EXPOSURE_PROGRAM, if (aeOff) "1" else "2")
                    val fired = r?.get(CaptureResult.FLASH_STATE) == CameraMetadata.FLASH_STATE_FIRED
                    ex.setAttribute(androidx.exifinterface.media.ExifInterface.TAG_FLASH, if (fired) "1" else "0")
                    val bias = cfg.ev * evStepEv + cfg.evExtra
                    ex.setAttribute(androidx.exifinterface.media.ExifInterface.TAG_EXPOSURE_BIAS_VALUE, "${(bias * 100).roundToInt()}/100")
                    ex.setAttribute(androidx.exifinterface.media.ExifInterface.TAG_METERING_MODE, "5")
                    ex.setAttribute(androidx.exifinterface.media.ExifInterface.TAG_SCENE_CAPTURE_TYPE, if (sh.portraitPhotoMode) "2" else "0")
                    ex.setAttribute(androidx.exifinterface.media.ExifInterface.TAG_USER_COMMENT, "Iris Cam")
                }
                locationProvider?.invoke()?.let { ex.setGpsInfo(it) }
    }

    /** Sensor details per lens, shown in Phone capabilities while in photo mode. */
    fun sensorReport(): String {
        val sb = StringBuilder()
        for (id in cameraIds) {
            try {
                val c = charsOf(id)
                val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
                val m = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                sb.append("CAMERA ").append(id).append("  ").append(cameraLabel(id)).append('\n')
                c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)?.let {
                    sb.append("  Sensor pixels: ").append(it.width).append(" x ").append(it.height).append('\n')
                }
                c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.let {
                    sb.append("  Sensor size: ").append("%.2f x %.2f mm".format(it.width, it.height)).append('\n')
                }
                c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.let {
                    sb.append("  Focal length: ").append(it.joinToString(", ")).append(" mm\n")
                }
                c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.let {
                    sb.append("  Aperture: f/").append(it.joinToString(", ")).append('\n')
                }
                c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)?.let {
                    val n = arrayOf("RGGB", "GRBG", "GBRG", "BGGR", "RGB").getOrElse(it) { "?" }
                    sb.append("  Colour filter: ").append(n).append('\n')
                }
                sb.append("  White level: ").append(c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 0).append('\n')
                c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)?.let {
                    val l = (0 until 4).map { i -> it.getOffsetForIndex(i and 1, i shr 1) }
                    sb.append("  Black levels: ").append(l.joinToString(", ")).append('\n')
                }
                c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.let {
                    sb.append("  ISO range: ").append(it.lower).append(" to ").append(it.upper).append('\n')
                }
                c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let {
                    sb.append("  Shutter range: 1/").append((1e9 / it.lower).roundToInt())
                        .append(" to ").append("%.1f s".format(it.upper / 1e9)).append('\n')
                }
                sb.append("  Closest focus: ").append(c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f)
                    .append(" diopters\n")
                sb.append("  Manual exposure: ")
                    .append(if (caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)) "yes" else "no").append('\n')
                val raw = m?.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width * it.height }
                sb.append("  RAW: ")
                    .append(if (caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW) && raw != null) "yes ($raw)" else "no")
                    .append('\n')
                m?.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.width * it.height }?.let {
                    sb.append("  Biggest JPEG: ").append(it).append('\n')
                }
                if (Build.VERSION.SDK_INT >= 34) {
                    val u = m?.getOutputSizes(ImageFormat.JPEG_R)
                    sb.append("  Ultra HDR (JPEG_R): ")
                        .append(if (u != null && u.isNotEmpty()) "yes" else "no").append('\n')
                }
                if (Build.VERSION.SDK_INT >= 30) {
                    c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let {
                        sb.append("  Zoom range: ").append(it.lower).append("x to ").append(it.upper).append("x\n")
                    }
                }
                val logical = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)
                if (logical && Build.VERSION.SDK_INT >= 28) {
                    sb.append("  Lenses inside: ").append(c.physicalCameraIds.joinToString(", ")).append('\n')
                }
                if (Build.VERSION.SDK_INT >= 31) {
                    try {
                        val ext = manager.getCameraExtensionCharacteristics(id).supportedExtensions
                        val names = ext.map {
                            when (it) {
                                0 -> "Auto"
                                1 -> "Face retouch"
                                2 -> "Portrait blur"
                                3 -> "HDR"
                                4 -> "Night"
                                else -> "#$it"
                            }
                        }
                        sb.append("  Built-in modes for apps: ")
                            .append(if (names.isEmpty()) "none" else names.joinToString(", ")).append('\n')
                    } catch (_: Exception) {
                    }
                }
                sb.append('\n')
            } catch (e: Exception) {
                sb.append("CAMERA ").append(id).append(": ").append(e.message).append("\n\n")
            }
        }
        return sb.toString().ifBlank { "No cameras found" }
    }

    // ---------- capabilities ----------

    fun capabilitiesReport(): String {
        val sb = StringBuilder()
        for (id in cameraIds) {
            val c = charsOf(id)
            sb.append("CAMERA ").append(id).append("  (").append(cameraLabel(id)).append(")\n")
            val level = when (c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
                CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "Legacy"
                CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "Limited"
                CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "Full"
                CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "Level 3"
                else -> "Unknown"
            }
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
            fun yn(x: Int) = if (caps.contains(x)) "yes" else "no"
            sb.append("  Hardware level: ").append(level).append('\n')
            sb.append("  Manual exposure: ").append(yn(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)).append('\n')
            sb.append("  RAW capture: ").append(yn(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)).append('\n')
            sb.append("  High-speed video: ")
                .append(yn(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO)).append('\n')
            val logical = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)
            sb.append("  Multi-lens camera: ").append(if (logical) "yes" else "no").append('\n')
            if (logical && Build.VERSION.SDK_INT >= 28) {
                sb.append("  Lenses inside: ").append(c.physicalCameraIds.joinToString(", ")).append('\n')
            }
            if (Build.VERSION.SDK_INT >= 30) {
                c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let {
                    sb.append("  Zoom range: ").append(it.lower).append("x to ").append(it.upper).append("x\n")
                }
                val bokeh = c.get(CameraCharacteristics.CONTROL_AVAILABLE_EXTENDED_SCENE_MODE_CAPABILITIES)
                sb.append("  Built-in blur (bokeh) for apps: ")
                    .append(if (bokeh.isNullOrEmpty()) "no" else "yes").append('\n')
            }
            sb.append("  Closest focus: ")
                .append(c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f).append(" diopters\n")
            sb.append("  Face detection: up to ")
                .append(c.get(CameraCharacteristics.STATISTICS_INFO_MAX_FACE_COUNT) ?: 0).append(" faces\n")
            sb.append("  Flashlight: ")
                .append(if (c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) "yes" else "no").append('\n')
            val m = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            m?.getOutputSizes(MediaRecorder::class.java)
                ?.filter { it.width * 9 == it.height * 16 }
                ?.sortedByDescending { it.width }?.take(4)
                ?.let { sb.append("  Biggest video sizes: ").append(it.joinToString(", ")).append('\n') }
            m?.highSpeedVideoSizes?.takeIf { it.isNotEmpty() }
                ?.let { sb.append("  High-speed sizes: ").append(it.joinToString(", ")).append('\n') }
            sb.append('\n')
        }
        return sb.toString().ifBlank { "No cameras found" }
    }

    // ---------- zoom ----------

    fun setZoom(z: Float) {
        // Preserve the requested zoom even while a Camera2 session is being configured.
        // updateRepeating() is intentionally safe when session == null; the next onReady()
        // applies the stored zoom when the repeating request is installed.
        if (highSpeed) return
        zoom = z.coerceIn(zoomRange.lower, zoomHi())
        updateRepeating()
        ui.onZoomChanged(zoom)
    }

    fun cancelZoomPull() {
        zoomAnim?.cancel()
        zoomAnim = null
    }

    /** Steady zoom move from one ratio to another over ms (even steps in ratio, good for dolly zoom). */
    fun zoomPull(from: Float, to: Float, ms: Long) {
        if (highSpeed || session == null) return
        cancelZoomPull()
        val a = max(from, 0.01f)
        val b = max(to, 0.01f)
        zoomAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ms
            interpolator = LinearInterpolator()
            addUpdateListener {
                val t = (it.animatedValue as Float).toDouble()
                setZoom((a * Math.pow((b / a).toDouble(), t)).toFloat())
            }
            start()
        }
    }

    fun toggleTorch() {
        when {
            !flashAvail -> ui.onMessage("This camera has no flashlight")
            highSpeed -> ui.onMessage("Torch isn't available at 120 fps")
            else -> {
                torch = !torch
                updateRepeating()
                ui.onStateChanged()
            }
        }
    }

    // ---------- locks ----------

    fun toggleAeLock() {
        when {
            highSpeed -> ui.onMessage("Locks aren't available at 120 fps")
            cfg.manualExposure -> ui.onMessage("Exposure is already fixed in Manual mode")
            !aeLockAvail -> ui.onMessage("This camera can't lock exposure")
            else -> {
                aeLock = !aeLock
                updateRepeating()
                ui.onStateChanged()
            }
        }
    }

    fun toggleAwbLock() {
        when {
            WbStore.active(tv.context, cfg.cameraId) -> ui.onMessage("White balance is calibrated, so no lock is needed")
            highSpeed -> ui.onMessage("Locks aren't available at 120 fps")
            !awbLockAvail -> ui.onMessage("This camera can't lock white balance")
            else -> {
                awbLock = !awbLock
                updateRepeating()
                ui.onStateChanged()
            }
        }
    }

    fun clearAeLock() {
        aeLock = false
    }

    // ---------- focus ----------

    fun setFocus(f: Float) {
        manualFocus = true
        afLocked = false
        afRegion = null
        focusFraction = f.coerceIn(0f, 1f)
        updateRepeating()
        ui.onFocusMoved(focusFraction)
    }

    fun setAutoFocus() {
        cancelRack()
        manualFocus = false
        afLocked = false
        afRegion = null
        updateRepeating()
        ui.onStateChanged()
    }

    /** Tap to focus. nx, ny are 0..1 across the video image. lock = hold focus there. */
    fun focusAt(nx: Float, ny: Float, lock: Boolean, size: Float = 0.06f) {
        if (highSpeed || session == null) return
        if ((chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) <= 0) {
            ui.onMessage("Tap-to-focus isn't supported by this camera")
            return
        }
        val a = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        cancelRack()
        manualFocus = false
        val sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val x: Float
        val y: Float
        when ((sensor - displayDegrees() + 360) % 360) {
            180 -> {
                x = 1f - nx
                y = 1f - ny
            }
            90 -> {
                x = ny
                y = 1f - nx
            }
            270 -> {
                x = 1f - ny
                y = nx
            }
            else -> {
                x = nx
                y = ny
            }
        }
        // the picture is a centred crop of the sensor area when its shape differs
        val ar = lastPreview.width.toFloat() / lastPreview.height
        val aa = a.width().toFloat() / a.height()
        val cw = if (ar >= aa) a.width() else (a.height() * ar).toInt()
        val chh = if (ar >= aa) (a.width() / ar).toInt() else a.height()
        val left = a.left + (a.width() - cw) / 2
        val top = a.top + (a.height() - chh) / 2
        val cx = left + (x * cw).toInt()
        val cy = top + (y * chh).toInt()
        val half = (a.width() * size).toInt()
        val r = Rect(
            max(cx - half, a.left), max(cy - half, a.top),
            min(cx + half, a.right - 1), min(cy + half, a.bottom - 1)
        )
        tapMs = SystemClock.elapsedRealtime()
        afRegion = MeteringRectangle(r, 1000)
        afLocked = lock
        afLockDiopters = -1f
        updateRepeating()
        if (lock) triggerAf()
        ui.onStateChanged()
    }

    /** FOCUS LOCK: focuses once and holds that focus until it is switched off (auto focus mode only). */
    fun toggleFocusLock() {
        if (manualFocus) return
        if (afLocked) {
            afLocked = false
            afLockDiopters = -1f
        } else if (minFocusDiopters > 0f && liveFocus >= 0f) {
            afLockDiopters = liveFocus.coerceIn(0f, minFocusDiopters)
            afLocked = true
            afRegion = null
        } else {
            afLocked = true // lens without focus data: AF-auto hold
            afLockDiopters = -1f
            triggerAf()
        }
        updateRepeating()
        ui.onStateChanged()
    }

    private fun triggerAf() {
        val s = session ?: return
        try {
            val b = currentBuilder() ?: return
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            s.capture(b.build(), null, handler)
        } catch (_: Exception) {
        }
    }

    /** Focal length divided by sensor width, for distance estimates. */
    val focalPerSensorWidth: Float
        get() {
            val f = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 4f
            val w = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width ?: 6f
            return f / w
        }

    /** Shutter time that is a whole number of light pulses (10 ms at 50 Hz, 8.33 ms at 60 Hz). */
    private fun flickerSafe(ns: Long): Long {
        val period = when (cfg.antiband) { 1 -> 10_000_000L; 2 -> 8_333_333L; else -> return ns }
        val most = maxOf(1L, (1_000_000_000L / cfg.fps.coerceAtLeast(1)) / period)
        return period * Math.round(ns.toDouble() / period).coerceIn(1L, most)
    }

    private var trackRegion: MeteringRectangle? = null
    val tracking: Boolean get() = !manualFocus && trackRegion != null && afRegion === trackRegion

    fun trackFocus(x: Float, y: Float, size: Float) {
        focusAt(x, y, false, size)
        trackRegion = afRegion
    }

    fun cancelRack() {
        rackAnim?.cancel()
        rackAnim = null
    }

    fun rack(from: Float, to: Float, ms: Long) {
        cancelRack()
        rackAnim = ValueAnimator.ofFloat(from, to).apply {
            duration = ms
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { setFocus(it.animatedValue as Float) }
            start()
        }
    }

    // ---------- recording ----------

    fun startRecording() {
        if (recording) return
        if (session == null) {
            ui.onMessage("Camera is still preparing the video session. Try again in a moment.")
            return
        }
        val activeRecorder = recorder
        if (activeRecorder == null) {
            ui.onMessage("Video recorder isn't ready. Rebuilding the recording session.")
            configureAndStart()
            return
        }
        if (stopping) {
            ui.onMessage("Still saving the last clip, one moment")
            return
        }
        try {
            activeRecorder.start()
            crop?.active = true
            recording = true
            recStartMs = SystemClock.elapsedRealtime()
            dropsInClip = 0
            lastSensorTs = 0L
            recAwbHold = true // white balance stays where it is for the whole clip
            gaStart()
            updateRepeating() // switches on the recording exposure lock for the current exposure
            ui.onRecording(true)
        } catch (e: Exception) {
            recAwbHold = false
            gaOn = false
            recording = false
            crop?.active = false
            ui.onRecording(false)
            ui.onMessage("Couldn't start recording: ${e.message}")
            releaseRecorder()
            configureAndStart()
        }
    }

    /**
     * Stop and save the clip. The slow parts (MediaRecorder.stop() writing the file, tearing the session down) run on a
     * worker thread, so the button and the screen react at once instead of freezing for a second or more.
     * The video and the audio now end at the same moment: the recorder is stopped first, straight after the last frame
     * was handed to the encoder. Before, stopping the camera repeat request and aborting captures (which can take
     * hundreds of milliseconds on the UI thread) came in between, so the audio kept running after the last picture
     * and players showed a frozen last frame.
     */
    fun stopRecording(after: (() -> Unit)? = null) {
        if (!recording) { after?.invoke(); return }
        recording = false
        recAwbHold = false
        gaOn = false
        Perf.gentleGain = 1f
        if (dropsInClip > 0) ui.onMessage("$dropsInClip frames were dropped in this clip")
        crop?.active = false // no more frames reach the encoder from this instant
        stopping = true
        val rec = recorder
        val sess = session
        ui.onRecording(false) // the screen goes back to standby immediately
        stopExec.execute {
            var ok = true
            try {
                rec?.stop() // first: video and audio end together
            } catch (e: RuntimeException) {
                ok = false
            }
            val tailEmpty = rec?.tailEmpty == true
            // Only now (every encoder thread has ended, so no file split can still happen) decide which files are which.
            // Taking them before the stop could discard the segment that a split had just started.
            val (completedOutput, unusedNextOutput) = synchronized(outLock) {
                val o = out; val n = nextOut
                out = null; nextOut = null
                o to n
            }
            try {
                sess?.stopRepeating()
                sess?.abortCaptures()
            } catch (_: Exception) {
            }
            handler.post {
                if (ok) completedOutput?.let { finalizeOutput(it) } else completedOutput?.let { discardOutput(it) }
                unusedNextOutput?.let { discardOutput(it) }
                releaseRecorder()
                stopping = false
                if (!ok && !tailEmpty) ui.onMessage("Recording was too short or contained no valid video frames; file discarded")
                if (after != null) after() else if (!released) configureAndStart()
                ui.onClipSaved()
            }
        }
    }

    @Volatile private var stopping = false
    private val outLock = Any() // guards out / nextOut, which the encoder thread swaps at a file split
    private val releaseExec = Executors.newSingleThreadExecutor()
    private val stopExec = Executors.newSingleThreadExecutor()

    /** Used when the app goes to the background: everything finishes before the camera is closed. */
    private fun stopRecordingBlocking() {
        recording = false
        recAwbHold = false
        gaOn = false
        Perf.gentleGain = 1f
        crop?.active = false
        var ok = true
        try {
            recorder?.stop()
        } catch (e: RuntimeException) {
            ok = false
        }
        try {
            session?.stopRepeating()
            session?.abortCaptures()
        } catch (_: Exception) {
        }
        val (completedOutput, unusedNextOutput) = synchronized(outLock) {
            val o = out; val n = nextOut
            out = null; nextOut = null
            o to n
        }
        if (ok) completedOutput?.let { finalizeOutput(it) } else completedOutput?.let { discardOutput(it) }
        unusedNextOutput?.let { discardOutput(it) }
        releaseRecorder()
        ui.onRecording(false)
        ui.onClipSaved()
    }

    /** Peak mic amplitude since last call (0..32767). Only valid while recording. */
    fun level(): Int = try {
        if (recording) recorder?.maxAmplitude ?: 0 else 0
    } catch (e: Exception) {
        0
    }
}