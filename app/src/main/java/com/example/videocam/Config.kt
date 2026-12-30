package com.example.videocam

import android.content.Context
import org.json.JSONObject
import kotlin.math.abs

/** Per-lens colour adjustment for photos. Neutral = sat 1, warm 0, tint 0, contrast 1. */
data class Trim(
    var sat: Float = 1f,        // saturation 0.6 .. 1.4
    var warm: Float = 0f,       // -1 (cooler) .. +1 (warmer)
    var tint: Float = 0f,       // -1 (greener) .. +1 (more magenta)
    var contrast: Float = 1f    // 0.8 .. 1.2
) {
    fun isNeutral() = abs(sat - 1f) < 0.005f && abs(warm) < 0.005f && abs(tint) < 0.005f && abs(contrast - 1f) < 0.005f
    fun toText() = "$sat,$warm,$tint,$contrast"

    companion object {
        fun fromText(s: String?): Trim {
            val p = s?.split(",")?.mapNotNull { it.toFloatOrNull() } ?: return Trim()
            return if (p.size == 4) Trim(p[0], p[1], p[2], p[3]) else Trim()
        }
    }
}

/** Cinematic frame shapes offered as real recording resolutions. Index 0 = the camera's own 16:9. */
/** Anamorphic adapter squeeze factors for the de-squeezed preview. */
object Squeeze {
    val NAMES = listOf("Off", "1.33x", "1.5x", "1.8x", "2.0x")
    val VALUES = listOf(1f, 1.33f, 1.5f, 1.8f, 2f)
}

object Ratios {
    val NAMES = listOf("16:9", "2.39:1", "2.35:1", "21:9", "1.85:1", "2:1", "16:10")
    val VALUES = listOf(0f, 2.39f, 2.35f, 21f / 9f, 1.85f, 2f, 16f / 10f)

    /** Height for a recording of this width in this shape, rounded to a multiple of 8 for the encoder. */
    fun heightFor(width: Int, idx: Int): Int {
        val ar = VALUES.getOrElse(idx) { 0f }
        if (ar <= 0f) return 0
        return (Math.round(width / ar / 8f) * 8)
    }
}

data class Config(
    var cameraId: String = "",
    var hiddenUi: String = "",
    var denoiseMode: Int = 1,            // 0 Off, 1 Basic (phone ISP / fused-image denoise), 2 Heavy (HDR: chroma micro-denoise, photo: DnCNN)
    var portraitPhotoModel: Int = 0,     // photo portrait model: 0 = Basic (ML Kit), 1 = MODNet (LiteRT GPU)
    var width: Int = 3840,
    var height: Int = 2160,
    var fps: Int = 30,
    var bitrateMbps: Int = 50,
    var encMode: Int = 0,            // video encoder bitrate mode: 0 VBR, 1 CBR, 2 CQ
    var videoTenBit: Boolean = false, // HLG 10-bit H.265 video
    var hevc: Boolean = false,       // false = H.264, true = H.265
    var nrOff: Boolean = true,
    var videoNr: Int = 2,            // when not off: 1 = standard (fast), 2 = high quality
    var stab: Int = 2,               // 0 = off, 2 = OIS + EIS where supported
    var manualExposure: Boolean = false, // video exposure only
    var photoExposureMode: Int = 0, // 0 = Auto (default), 1 = Smart, 2 = Manual
    var shutterDenom: Int = 50,      // shutter = 1/shutterDenom seconds
    var iso: Int = 100,
    var ev: Int = 0,                 // exposure compensation in camera steps (auto mode)
    var afFast: Boolean = false,
    var faceAf: Boolean = true,
    var shutterAngle: Float = 0f,    // video: 0 = use shutterDenom, else degrees (follows the frame rate)
    var lutPreviewOnly: Boolean = false, // LOG + look: false = the file is graded, true = the file stays flat
    var logId: Int = 0,             // 0 = off, else ColourProfiles.LOGC3 / LOGC4 / AGX; the look goes on top
    var micId: Int = -1,
    var audioSource: Int = 0,        // 0 = camcorder, 1 = mic, 2 = unprocessed
    var grid: Int = 11,
    var ratio: Int = 0,              // cinematic shape of the video resolution (index into Ratios), 0 = 16:9
    var gridFlip: Int = 0,
    var previewP: Int = 540,         // video preview stream height: 540p by default (light on the GPU/CPU)
    var previewPhotoP: Int = 720,    // photo preview stream height: 720p by default
    var vignettePct: Int = 0,        // vintage film looks: extra corner darkening chosen by the user (0-100%)
    var filmGrainPct: Int = 100,     // vintage film looks: how much of the artificial grain to keep (0-100%)
    var antiband: Int = 0,           // 0 = auto, 1 = 50 Hz, 2 = 60 Hz, 3 = off
    var zoomMethod: Int = 0,         // 0 = zoom ratio, 1 = crop region
    var peak: Int = 0,               // focus peaking: 0 = off, 1 = low, 2 = medium, 3 = high
    var timer: Int = 0,              // self-timer seconds (0, 3, 5, 10)
    var mode: Int = 0,               // 0 = video, 1 = photo
    var photoFormat: Int = 0,        // 0 = phone JPEG, 1 = RAW develop, 2 = Ultra HDR 3-frame bracket, 3 = native Ultra HDR JPEG_R
    var saveDng: Boolean = false,
    var photoFile: Int = 0,          // photo file type: 0 JPEG, 1 JPEG XL, 2 HEIF (RAW is photoFormat 1)
    var photoP3: Boolean = false,    // 8-bit JPEG in Display P3, developed from RAW
    var photoTenBit: Boolean = false, // 10-bit RAW pipeline, saved as HEIF or JPEG XL
    var photoQuality: Int = 95,
    var photoW: Int = 0,             // 0 = default ~8 MP capture
    var photoH: Int = 0,
    var flashMode: Int = 0,          // 0 off, 1 on, 2 auto
    var photoNrOff: Boolean = false,
    var backgroundColorShiftEnabled: Boolean = false,
    var portraitPhotoModeEnabled: Boolean = false,
    var portraitBlurPercent: Int = 50,
    var bokehEnhancementEnabled: Boolean = false,
    var bokehStrength: Int = 25,
    var bokehGlow: Int = 50,
    var bokehShape: Int = 0,
    var backgroundHueShift: Int = 0,           // neutral hue for grayscale background
    var backgroundSaturation: Int = 0,         // default monochrome background
    var backgroundTemperature: Int = 0,        // neutral temperature
    var portrait: Boolean = false,
    var scene: Int = 0,              // photo scene: 0 normal, 1 night, 2 astro, 3 multi-frame HDR fusion
    var hdrFrames: Int = 2,          // HDR bracket: 2 or 3 frames (Mertens), default 2
    var upscale: Boolean = false,    // Settings: enlarge saved photos to upscaleMp
    var videoEnhance: Int = 1,       // live video colour: 0 off, 1 Auto Enhance, 2 Rich Colour
    var enhanceMode: Int = 4,        // saved photos: 0 off, 1 Auto, 2 AI, 3 Rich, 4 AI Shadows + Colour (default)
    var enhanceStrength: Int = 100,
    var enhanceShadows: Int = 0,        // Auto Enhance fine tune, -50..50
    var enhanceContrast: Int = 0,        // Auto Enhance fine tune, -50..50
    var enhanceColour: Int = 0,        // Auto Enhance fine tune, -50..50
    var enhanceWarmth: Int = 0,        // Auto Enhance fine tune, -50..50
    var upscaleMp: Int = 24,         // upscale target in megapixels (16-36)
    var bw: Boolean = false,         // photo black and white, high contrast
    var blue: Boolean = false,        // cool blue cinematic photo filter
    var glow: Boolean = false,       // legacy setting migrated to filterId
    var filterId: Int = 0,           // default Natural (no look); the last look you pick is remembered
    var filterIntensity: Int = 100,  // default video look strength, 0..100
    var photoFilterIntensity: Int = 100, // default photo look strength, 0..100
    var rgbRed: Int = 100, // active lens RGB channel intensity, 0..200%; 100 = neutral
    var rgbGreen: Int = 100,
    var rgbBlue: Int = 100,
    var rgbByLens: MutableMap<String, String> = mutableMapOf(), // per-camera RGB values encoded as R,G,B
    var photoContrast: Int = 0, // default contrast strength for every lens, 0..100 (0 = untouched Natural JPEG)
    var photoContrastByLens: MutableMap<String, Int> = mutableMapOf(), // per-camera photo contrast
    var videoContrast: Int = 0, // legacy fallback for video contrast, 0..100 (0 = untouched "Natural" output)
    var videoContrastByLens: MutableMap<String, Int> = mutableMapOf(), // per-camera video contrast
    var smartIso: Boolean = true, // auto photo ISO cap at 500
    var fastMovingObjects: Boolean = false, // short-exposure photo mode; main lens only
    var photoLook: Int = 0,          // 0 natural, 1 golden hour, 2 dream glow
    var photoNr: Int = 1,            // photo noise reduction: 0 minimal, 1 standard, 2 high
    var edgeLevel: Int = 0,          // video edge enhancement: 0 off, 1 standard (camera default), 2 high
    var photoEdgeLevel: Int = 1,     // photo edge enhancement: 0 off, 1 standard (camera default), 2 high
    var sensorOutput: Boolean = false, // image menu: no processing (sensor output); portrait and bokeh stay on
    var zsl: Boolean = true,             // Tools > ZSL: zero shutter lag for ordinary JPEG photos (where the camera supports it)
    var metering: Int = 3,             // 0 matrix, 1 spot, 2 centre weighted, 3 highlight // highlight-weighted metering: exposure follows how much of the picture clips
    var videoSaturation: Int = 100,      // video saturation in %, 100 = the camera's own colours (works through the GPU renderer)
    var outH: Int = 0,                 // 0 = record at the camera size; otherwise record this height (16:9) rendered by the GPU
    var portraitVideo: Boolean = false, // video: subtle background blur from selfie segmentation (1080p30 and below)
    var portraitVideoBlur: Int = 10,    // portrait video blur amount 0..100 (10 = very subtle)
    var portraitVideoHeavy: Boolean = false,   // portrait video model at 1080p/1440p 30 fps: false = Basic, true = Heavy (alpha matting + edge refinement)
    var zebra: Int = 0, // highlight stripes threshold in percent, 0 = off
    var openGate: Boolean = false, // video: full 4:3 sensor picture
    var segFps: Int = 7, // portrait video: segmentation masks per second (5-30)
    var portraitVideoSubject: Boolean = false, // portrait video: also find objects (Subject Segmentation, heavier) instead of people only
    var sensorDisableStab: Boolean = false, // sensor output: also switch stabilization off (default: keep it)
    var sensorDisableNr: Boolean = false,   // sensor output: also switch noise reduction off (default: keep it)
    var chromaticAberrationCorrection: Boolean = true, // request ISP lateral colour-fringe correction
    var lensKeys: Boolean = false,   // show the 0.5x / 1x / 2.7x shortcut buttons
    var haptics: Boolean = true,     // subtle shutter and manual slider feedback
    var smartFocus: Int = 0,
    var smartFocusSec: Int = 2,
    var gentleExposure: Boolean = false, // video: exposure changes ramp over 3 seconds instead of jumping
    var superSteadyHeavy: Boolean = false, // Super steady strength: false = Subtle (1440p crop, camera EIS + OIS), true = Heavy (3K crop, gyro + rolling shutter)
    var superSteady: Boolean = false,   // gyro stabilization: record 4K, stabilize, output 1080p
    var superSteadyInvert: Boolean = false, // debug: invert the gyro correction
    var exactPreview: Boolean = false,   // PREVIEW button: 1080p preview that shows exactly what will be recorded / saved (LUT, portrait cut-out, ...)
    var autoLut: Boolean = true,         // video: LUT strength follows the scene (outdoors 25%, indoors 35%)
    var evExtra: Float = 0f,             // exposure compensation (stops) beyond the camera's own EV range, applied digitally
    var portraitSmart: Boolean = true,   // portrait blur: true = Smart blur (distance based algorithm), false = Manual (fixed amount)
    var eyeRadialBlur: Boolean = false,  // subtle radial blur centred on the detected eye (photo mode only)
    var bgToneLevel: Int = 0,            // subtle background tone-down for portrait blur: 0 off, 1 subtle, 2 medium, 3 strong
    var highlightRollOff: Int = 0,       // pre-LUT highlight shoulder: 0 off, 1 Reinhard knee, 2 filmic
    var skinLock: Int = 0,               // skin-tone hue lock: 0 off, 1..3 = 20/30/40%
    var purkinje: Int = 0,               // Purkinje shift (mesopic low-light colour shift): 0 off, 1..3
    var ver: Int = 30
) {
    private fun angleOn() = shutterAngle > 0f && mode == 0

    fun shutterNs(): Long = if (angleOn()) (1e9 * shutterAngle / (360.0 * fps)).toLong() else (1e9 / shutterDenom).toLong()

    /** The "1/x" shown on screen for the manual shutter. */
    fun shownShutterDenom(): Int = if (angleOn()) Math.round(360f * fps / shutterAngle) else shutterDenom

    // A creative LUT is made for a normal picture: on flat log it looks washed out. The log here is made from the
    // phone's finished picture, so converting it back gives that picture again, and the look then goes on it.
    /** The LOG profile that goes into the saved file when [look] is selected. */
    fun logInFile(look: Int): Int = if (ColourProfiles.isFlatLog(logId) && look > 0 && !lutPreviewOnly) 0 else logId

    /** The look that goes into the saved file. */
    fun lookInFile(look: Int): Int = if (ColourProfiles.isFlatLog(logId) && look > 0 && lutPreviewOnly) 0 else look

    fun resetVideo() {
        val d = Config()
        width = d.width; height = d.height; outH = d.outH; openGate = d.openGate; ratio = d.ratio
        fps = d.fps; bitrateMbps = d.bitrateMbps; encMode = d.encMode; hevc = d.hevc
        nrOff = d.nrOff; videoNr = d.videoNr; stab = d.stab; edgeLevel = d.edgeLevel
        manualExposure = d.manualExposure; shutterDenom = d.shutterDenom; shutterAngle = d.shutterAngle
        iso = d.iso; ev = d.ev; evExtra = d.evExtra; gentleExposure = d.gentleExposure
        previewP = d.previewP; videoSaturation = d.videoSaturation; filterIntensity = d.filterIntensity; autoLut = d.autoLut
        videoContrast = d.videoContrast; videoContrastByLens = mutableMapOf()
        portraitVideo = d.portraitVideo; portraitVideoBlur = d.portraitVideoBlur; portraitVideoHeavy = d.portraitVideoHeavy
        portraitVideoSubject = d.portraitVideoSubject; segFps = d.segFps
        superSteady = d.superSteady; superSteadyHeavy = d.superSteadyHeavy; superSteadyInvert = d.superSteadyInvert
        micId = d.micId; audioSource = d.audioSource
    }

    fun resetPhoto() {
        val d = Config()
        photoExposureMode = d.photoExposureMode; iso = d.iso; ev = d.ev; evExtra = d.evExtra
        previewPhotoP = d.previewPhotoP; photoFormat = d.photoFormat; saveDng = d.saveDng; photoFile = d.photoFile; photoP3 = d.photoP3; photoTenBit = d.photoTenBit; photoQuality = d.photoQuality
        photoW = d.photoW; photoH = d.photoH; flashMode = d.flashMode; timer = d.timer; zsl = d.zsl
        photoNr = d.photoNr; photoNrOff = d.photoNrOff; denoiseMode = d.denoiseMode; photoEdgeLevel = d.photoEdgeLevel
        photoFilterIntensity = d.photoFilterIntensity; photoContrast = d.photoContrast; photoContrastByLens = mutableMapOf()
        scene = d.scene; hdrFrames = d.hdrFrames; upscale = d.upscale; upscaleMp = d.upscaleMp; enhanceMode = d.enhanceMode; videoEnhance = d.videoEnhance; enhanceStrength = d.enhanceStrength; enhanceShadows = d.enhanceShadows; enhanceContrast = d.enhanceContrast; enhanceColour = d.enhanceColour; enhanceWarmth = d.enhanceWarmth; smartIso = d.smartIso; fastMovingObjects = d.fastMovingObjects
        bw = d.bw; blue = d.blue; glow = d.glow; photoLook = d.photoLook
        portraitPhotoModeEnabled = d.portraitPhotoModeEnabled; portraitPhotoModel = d.portraitPhotoModel
        portraitBlurPercent = d.portraitBlurPercent; eyeRadialBlur = d.eyeRadialBlur
        bokehEnhancementEnabled = d.bokehEnhancementEnabled; bokehStrength = d.bokehStrength; bokehGlow = d.bokehGlow; bokehShape = d.bokehShape
        backgroundColorShiftEnabled = d.backgroundColorShiftEnabled; backgroundHueShift = d.backgroundHueShift
        backgroundSaturation = d.backgroundSaturation; backgroundTemperature = d.backgroundTemperature
    }

    fun copyFrom(o: Config) {
        cameraId = o.cameraId
        hiddenUi = o.hiddenUi
        denoiseMode = o.denoiseMode
        portraitPhotoModel = o.portraitPhotoModel
        width = o.width
        height = o.height
        fps = o.fps
        bitrateMbps = o.bitrateMbps
        hevc = o.hevc
        encMode = o.encMode
        nrOff = o.nrOff
        videoNr = o.videoNr
        stab = o.stab
        manualExposure = o.manualExposure
        photoExposureMode = o.photoExposureMode
        shutterDenom = o.shutterDenom
        iso = o.iso
        ev = o.ev
        afFast = o.afFast
        faceAf = o.faceAf
        shutterAngle = o.shutterAngle
        logId = o.logId
        lutPreviewOnly = o.lutPreviewOnly
        micId = o.micId
        audioSource = o.audioSource
        grid = o.grid
        ratio = o.ratio
        gridFlip = o.gridFlip
        previewP = o.previewP
        previewPhotoP = o.previewPhotoP
        filmGrainPct = o.filmGrainPct
        vignettePct = o.vignettePct
        antiband = o.antiband
        zoomMethod = o.zoomMethod
        peak = o.peak
        timer = o.timer
        mode = o.mode
        photoFormat = o.photoFormat
        saveDng = o.saveDng
        photoFile = o.photoFile
        photoP3 = o.photoP3
        photoTenBit = o.photoTenBit
        photoQuality = o.photoQuality
        photoW = o.photoW
        photoH = o.photoH
        flashMode = o.flashMode
        photoNrOff = o.photoNrOff
        backgroundColorShiftEnabled = o.backgroundColorShiftEnabled
        portraitPhotoModeEnabled = o.portraitPhotoModeEnabled
        portraitBlurPercent = o.portraitBlurPercent
        bokehEnhancementEnabled = o.bokehEnhancementEnabled
        bokehStrength = o.bokehStrength
        bokehGlow = o.bokehGlow
        bokehShape = o.bokehShape
        backgroundHueShift = o.backgroundHueShift
        backgroundSaturation = o.backgroundSaturation
        backgroundTemperature = o.backgroundTemperature
        portrait = o.portrait
        scene = o.scene
        hdrFrames = o.hdrFrames
        upscale = o.upscale
        upscaleMp = o.upscaleMp
        enhanceMode = o.enhanceMode
        videoEnhance = o.videoEnhance
        enhanceStrength = o.enhanceStrength
        enhanceShadows = o.enhanceShadows
        enhanceContrast = o.enhanceContrast
        enhanceColour = o.enhanceColour
        enhanceWarmth = o.enhanceWarmth
        bw = o.bw
        blue = o.blue
        glow = o.glow
        filterId = o.filterId
        filterIntensity = o.filterIntensity
        photoFilterIntensity = o.photoFilterIntensity
        rgbRed = o.rgbRed
        rgbGreen = o.rgbGreen
        rgbBlue = o.rgbBlue
        rgbByLens = o.rgbByLens.toMutableMap()
        photoContrast = o.photoContrast
        photoContrastByLens = o.photoContrastByLens.toMutableMap()
        videoContrast = o.videoContrast
        videoContrastByLens = o.videoContrastByLens.toMutableMap()
        smartIso = o.smartIso
        fastMovingObjects = o.fastMovingObjects
        photoLook = o.photoLook
        photoNr = o.photoNr
        edgeLevel = o.edgeLevel
        photoEdgeLevel = o.photoEdgeLevel
        sensorOutput = o.sensorOutput
        zsl = o.zsl
        metering = o.metering
        videoSaturation = o.videoSaturation
        outH = o.outH
        portraitVideo = o.portraitVideo
        portraitVideoBlur = o.portraitVideoBlur
        portraitVideoSubject = o.portraitVideoSubject
        segFps = o.segFps
        openGate = o.openGate
        zebra = o.zebra
        portraitVideoHeavy = o.portraitVideoHeavy
        sensorDisableStab = o.sensorDisableStab
        sensorDisableNr = o.sensorDisableNr
        chromaticAberrationCorrection = o.chromaticAberrationCorrection
        lensKeys = o.lensKeys
        haptics = o.haptics
        gentleExposure = o.gentleExposure
        smartFocus = o.smartFocus
        smartFocusSec = o.smartFocusSec
        portraitSmart = o.portraitSmart
        eyeRadialBlur = o.eyeRadialBlur
        bgToneLevel = o.bgToneLevel
        highlightRollOff = o.highlightRollOff
        skinLock = o.skinLock
        purkinje = o.purkinje
        evExtra = o.evExtra
        autoLut = o.autoLut
        exactPreview = o.exactPreview
        superSteady = o.superSteady
        superSteadyHeavy = o.superSteadyHeavy
        superSteadyInvert = o.superSteadyInvert
        ver = o.ver
    }

    fun toJson(): String = JSONObject()
        .put("cameraId", cameraId)
        .put("hiddenUi", hiddenUi)
        .put("denoiseMode", denoiseMode)
        .put("portraitPhotoModel", portraitPhotoModel)
        .put("width", width)
        .put("height", height)
        .put("fps", fps)
        .put("bitrateMbps", bitrateMbps)
        .put("hevc", hevc)
        .put("videoTenBit", videoTenBit)
        .put("encMode", encMode)
        .put("nrOff", nrOff)
        .put("videoNr", videoNr)
        .put("stab", stab)
        .put("manualExposure", manualExposure)
        .put("photoExposureMode", photoExposureMode.coerceIn(0, 2))
        .put("shutterDenom", shutterDenom)
        .put("iso", iso)
        .put("ev", ev)
        .put("afFast", afFast)
        .put("faceAf", faceAf)
        .put("shutterAngle", shutterAngle.toDouble())
        .put("logId", logId)
        .put("lutPreviewOnly", lutPreviewOnly)
        .put("micId", micId)
        .put("audioSource", audioSource)
        .put("grid", grid)
        .put("ratio", ratio)
        .put("gridFlip", gridFlip)
        .put("previewP", previewP)
        .put("previewPhotoP", previewPhotoP)
        .put("filmGrainPct", filmGrainPct)
        .put("vignettePct", vignettePct)
        .put("antiband", antiband)
        .put("zoomMethod", zoomMethod)
        .put("peak", peak)
        .put("timer", timer)
        .put("mode", mode)
        .put("photoFormat", photoFormat)
        .put("saveDng", saveDng)
        .put("photoFile", photoFile)
        .put("photoP3", photoP3)
        .put("photoTenBit", photoTenBit)
        .put("photoQuality", photoQuality)
        .put("photoW", photoW)
        .put("photoH", photoH)
        .put("flashMode", flashMode)
        .put("photoNrOff", photoNrOff)
        .put("backgroundColorShiftEnabled", backgroundColorShiftEnabled)
        .put("portraitPhotoModeEnabled", portraitPhotoModeEnabled)
        .put("portraitBlurPercent", portraitBlurPercent.coerceIn(0, 200))
        .put("bokehEnhancementEnabled", bokehEnhancementEnabled)
        .put("bokehStrength", bokehStrength.coerceIn(0, 100))
        .put("bokehGlow", bokehGlow.coerceIn(0, 100))
        .put("bokehShape", bokehShape.coerceIn(0, 3))
        .put("backgroundHueShift", backgroundHueShift.coerceIn(-180, 180))
        .put("backgroundSaturation", backgroundSaturation.coerceIn(0, 200))
        .put("backgroundTemperature", backgroundTemperature.coerceIn(-100, 100))
        .put("portrait", portrait)
        .put("scene", scene)
        .put("hdrFrames", hdrFrames)
        .put("upscale", upscale)
        .put("upscaleMp", upscaleMp)
        .put("enhanceMode", enhanceMode)
        .put("videoEnhance", videoEnhance)
        .put("enhanceStrength", enhanceStrength)
        .put("enhanceShadows", enhanceShadows)
        .put("enhanceContrast", enhanceContrast)
        .put("enhanceColour", enhanceColour)
        .put("enhanceWarmth", enhanceWarmth)
        .put("bw", bw)
        .put("blue", blue)
        .put("glow", glow)
        .put("filterId", filterId)
        .put("filterIntensity", filterIntensity)
        .put("photoFilterIntensity", photoFilterIntensity)
        .put("rgbRed", rgbRed.coerceIn(0, 200))
        .put("rgbGreen", rgbGreen.coerceIn(0, 200))
        .put("rgbBlue", rgbBlue.coerceIn(0, 200))
        .put("rgbByLens", JSONObject().apply { rgbByLens.forEach { (lens, values) -> put(lens, values) } })
        .put("photoContrast", photoContrast)
        .put("photoContrastByLens", JSONObject().apply { photoContrastByLens.forEach { (lens, value) -> put(lens, value.coerceIn(0, 100)) } })
        .put("videoContrast", videoContrast.coerceIn(0, 100))
        .put("videoContrastByLens", JSONObject().apply { videoContrastByLens.forEach { (lens, value) -> put(lens, value.coerceIn(0, 100)) } })
        .put("smartIso", smartIso)
        .put("fastMovingObjects", fastMovingObjects)
        .put("photoLook", photoLook)
        .put("photoNr", photoNr)
        .put("edgeLevel", edgeLevel)
        .put("photoEdgeLevel", photoEdgeLevel)
        .put("sensorOutput", sensorOutput)
        .put("zsl", zsl)
        .put("metering", metering)
        .put("videoSaturation", videoSaturation)
        .put("outH", outH)
        .put("portraitVideo", portraitVideo)
        .put("portraitVideoBlur", portraitVideoBlur)
        .put("portraitVideoSubject", portraitVideoSubject)
        .put("segFps", segFps)
        .put("openGate", openGate)
        .put("zebra", zebra)
        .put("portraitVideoHeavy", portraitVideoHeavy)
        .put("sensorDisableStab", sensorDisableStab)
        .put("sensorDisableNr", sensorDisableNr)
        .put("chromaticAberrationCorrection", chromaticAberrationCorrection)
        .put("lensKeys", lensKeys)
        .put("haptics", haptics)
        .put("gentleExposure", gentleExposure)
        .put("smartFocus", smartFocus)
        .put("smartFocusSec", smartFocusSec)
        .put("portraitSmart2", portraitSmart)
        .put("eyeRadialBlur", eyeRadialBlur)
        .put("bgToneLevel", bgToneLevel)
        .put("highlightRollOff", highlightRollOff)
        .put("skinLock", skinLock)
        .put("purkinje", purkinje)
        .put("evExtra", evExtra.toDouble())
        .put("autoLut", autoLut)
        .put("exactPreview", exactPreview)
        .put("superSteady", superSteady)
        .put("superSteadyHeavy", superSteadyHeavy)
        .put("superSteadyInvert", superSteadyInvert)
        .put("ver", ver)
        .toString()

    companion object {
        fun fromJson(s: String): Config {
            val d = Config()
            val o = JSONObject(s)
            val legacyFilter = when {
                o.optBoolean("bw", d.bw) -> 1
                o.optBoolean("blue", d.blue) -> 11
                o.optBoolean("glow", d.glow) -> 14
                o.optInt("photoLook", d.photoLook) == 1 -> 12
                o.optInt("photoLook", d.photoLook) == 2 -> 13
                else -> 0
            }
            val storedFilter = o.optInt("filterId", legacyFilter)
            val oldVersion = o.optInt("ver", 0)
            // Upgrade only the old untouched Natural/100% default; preserve explicitly selected looks.
            val migrateDefaultLook = oldVersion < 2 && storedFilter == 0 && o.optInt("filterIntensity", 100) == 100
            val selectedFilter = if (migrateDefaultLook) 18 else storedFilter.coerceIn(0, 43).let { if (it == 30 || it == 43) 0 else it }
            val storedVideoIntensity = o.optInt("filterIntensity", if (migrateDefaultLook) 25 else d.filterIntensity).coerceIn(0, 100)
            val storedPhotoIntensity = o.optInt("photoFilterIntensity", d.photoFilterIntensity).coerceIn(0, 100)
            // Version 3: raise only the untouched previous Zeiss defaults.
            // Any intensity the user had already changed is preserved.
            val selectedIntensity = if (oldVersion < 3 && selectedFilter == 18 && storedVideoIntensity == 25) 50 else storedVideoIntensity
            val selectedPhotoIntensity = if (oldVersion < 3 && selectedFilter == 18 && storedPhotoIntensity == 40) 70 else storedPhotoIntensity
            // Migrate only the untouched previous Zeiss defaults to Sony S-Cinetone at full strength.
            val migrateSonyDefault = oldVersion < 5 && selectedFilter == 18 && selectedIntensity == 50 && selectedPhotoIntensity == 70
            val finalFilterId = if (migrateSonyDefault) 27 else selectedFilter
            val finalVideoIntensity = if (migrateSonyDefault) 100 else selectedIntensity
            val finalPhotoIntensity = if (migrateSonyDefault) 100 else selectedPhotoIntensity
            val lensRgb = o.optJSONObject("rgbByLens")?.let { obj ->
                mutableMapOf<String, String>().apply {
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val values = obj.optString(key, "").split(',').mapNotNull { it.trim().toIntOrNull() }
                        if (values.size == 3) put(key, values.joinToString(",") { it.coerceIn(0, 200).toString() })
                    }
                }
            } ?: mutableMapOf()
            val videoLensContrast = o.optJSONObject("videoContrastByLens")?.let { obj ->
                mutableMapOf<String, Int>().apply {
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val storedContrast = obj.optInt(key, o.optInt("videoContrast", d.videoContrast)).coerceIn(0, 100)
                        // v16: the hidden 10% default contrast forced every recording through the GL renderer
                        put(key, if (oldVersion < 16 && storedContrast == 10) 0 else storedContrast)
                    }
                }
            } ?: mutableMapOf()
            val lensContrast = o.optJSONObject("photoContrastByLens")?.let { obj ->
                mutableMapOf<String, Int>().apply {
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val stored = obj.optInt(key, d.photoContrast).coerceIn(0, 100)
                        put(key, if (oldVersion < 7 && stored == 40) 0 else if (oldVersion < 16 && stored == 10) 0 else stored)
                    }
                }
            } ?: mutableMapOf()
            return Config(
                cameraId = o.optString("cameraId", d.cameraId),
                hiddenUi = o.optString("hiddenUi", ""),
                denoiseMode = o.optInt("denoiseMode", 1).coerceIn(0, 2),
                hdrFrames = o.optInt("hdrFrames", 2).coerceIn(2, 3),
                portraitPhotoModel = o.optInt("portraitPhotoModel", 0).coerceIn(0, 1),
                width = o.optInt("width", d.width),
                height = o.optInt("height", d.height),
                fps = o.optInt("fps", d.fps),
                bitrateMbps = o.optInt("bitrateMbps", d.bitrateMbps),
                hevc = o.optBoolean("hevc", d.hevc),
                videoTenBit = o.optBoolean("videoTenBit", d.videoTenBit),
                encMode = o.optInt("encMode", d.encMode).coerceIn(0, 2),
                nrOff = o.optBoolean("nrOff", d.nrOff),
                videoNr = o.optInt("videoNr", 2).coerceIn(1, 2),
                stab = o.optInt("stab", d.stab),
                manualExposure = o.optBoolean("manualExposure", d.manualExposure),
                photoExposureMode = o.optInt("photoExposureMode", if (o.optInt("mode", d.mode) == 1 && o.optBoolean("manualExposure", false)) 2 else 0).coerceIn(0, 2).let { if (oldVersion < 17 && it == 1) 0 else it },
                shutterDenom = o.optInt("shutterDenom", d.shutterDenom),
                iso = o.optInt("iso", d.iso),
                ev = o.optInt("ev", d.ev),
                afFast = o.optBoolean("afFast", d.afFast),
                faceAf = if (oldVersion < 7) true else o.optBoolean("faceAf", d.faceAf),
                shutterAngle = o.optDouble("shutterAngle", 0.0).toFloat(),
                lutPreviewOnly = false,
                logId = o.optInt("logId", 0).let { if (it in 43..45) it else 0 },
                micId = o.optInt("micId", d.micId),
                audioSource = o.optInt("audioSource", d.audioSource),
                grid = o.optInt("grid", d.grid).let { if (oldVersion < 25 && it == 7) 11 else it },
                ratio = o.optInt("ratio", d.ratio),
                gridFlip = o.optInt("gridFlip", d.gridFlip),
                // v19: the untouched 720p default becomes 480p; an explicit 1080p/480p choice is kept
                previewP = o.optInt("previewP", d.previewP).let { if (oldVersion < 19 && it == 720) 540 else if (oldVersion < 24 && it == 480) 540 else it },
                previewPhotoP = o.optInt("previewPhotoP", d.previewPhotoP),
                filmGrainPct = o.optInt("filmGrainPct", d.filmGrainPct).coerceIn(0, 100),
                vignettePct = o.optInt("vignettePct", d.vignettePct).coerceIn(0, 100),
                antiband = o.optInt("antiband", d.antiband),
                zoomMethod = o.optInt("zoomMethod", d.zoomMethod),
                peak = o.optInt("peak", d.peak),
                timer = o.optInt("timer", d.timer),
                mode = o.optInt("mode", d.mode),
                photoFormat = o.optInt("photoFormat", d.photoFormat),
                saveDng = o.optBoolean("saveDng", d.saveDng),
                photoFile = o.optInt("photoFile", d.photoFile).coerceIn(0, 2),
                photoP3 = o.optBoolean("photoP3", d.photoP3),
                photoTenBit = o.optBoolean("photoTenBit", d.photoTenBit),
                photoQuality = o.optInt("photoQuality", d.photoQuality),
                photoW = if (oldVersion < 7) 0 else o.optInt("photoW", d.photoW),
                photoH = if (oldVersion < 7) 0 else o.optInt("photoH", d.photoH),
                flashMode = o.optInt("flashMode", d.flashMode),
                photoNrOff = o.optBoolean("photoNrOff", d.photoNrOff),
                backgroundColorShiftEnabled = o.optBoolean("backgroundColorShiftEnabled", d.backgroundColorShiftEnabled),
                portraitPhotoModeEnabled = if (oldVersion < 11) false else o.optBoolean("portraitPhotoModeEnabled", d.portraitPhotoModeEnabled),
                portraitBlurPercent = if (oldVersion < 12) 50 else o.optInt("portraitBlurPercent", d.portraitBlurPercent).coerceIn(0, 200),
                bokehEnhancementEnabled = if (oldVersion < 11) false else o.optBoolean("bokehEnhancementEnabled", d.bokehEnhancementEnabled),
                bokehStrength = if (oldVersion < 13) 25 else o.optInt("bokehStrength", d.bokehStrength).coerceIn(0, 100),
                bokehGlow = (o.optInt("bokehGlow", d.bokehGlow).let { stored -> if (oldVersion < 9 && stored == 40) 50 else stored }).coerceIn(0, 100),
                bokehShape = o.optInt("bokehShape", d.bokehShape).coerceIn(0, 3),
                backgroundHueShift = (o.optInt("backgroundHueShift", d.backgroundHueShift).let { if (it == 24) 0 else it }).coerceIn(-180, 180),
                backgroundSaturation = (o.optInt("backgroundSaturation", d.backgroundSaturation).let { if (it == 115) 0 else it }).coerceIn(0, 200),
                backgroundTemperature = (o.optInt("backgroundTemperature", d.backgroundTemperature).let { if (it == 4) 0 else it }).coerceIn(-100, 100),
                portrait = o.optBoolean("portrait", d.portrait),
                scene = o.optInt("scene", d.scene),
                upscale = o.optBoolean("upscale", d.upscale),
                upscaleMp = o.optInt("upscaleMp", d.upscaleMp).coerceIn(16, 36),
                // v28: AI Shadows + Colour became the default; saved settings move to it once, at full strength
                enhanceMode = if (oldVersion >= 28 && o.optInt("enhanceMode", d.enhanceMode) == 0) 0 else 4, // Off or AI Shadows + Colour
                videoEnhance = o.optInt("videoEnhance", d.videoEnhance).let { if (oldVersion < 27 && it == 0) 1 else it }.coerceIn(0, 2),
                enhanceStrength = if (oldVersion < 30) 100 else o.optInt("enhanceStrength", d.enhanceStrength).coerceIn(10, 100),
                enhanceShadows = o.optInt("enhanceShadows", d.enhanceShadows).coerceIn(-50, 50),
                enhanceContrast = o.optInt("enhanceContrast", d.enhanceContrast).coerceIn(-50, 50),
                enhanceColour = o.optInt("enhanceColour", d.enhanceColour).coerceIn(-50, 50),
                enhanceWarmth = o.optInt("enhanceWarmth", d.enhanceWarmth).coerceIn(-50, 50),
                bw = selectedFilter == 1,
                blue = false,
                glow = false,
                filterId = finalFilterId,
                filterIntensity = finalVideoIntensity,
                photoFilterIntensity = finalPhotoIntensity,
                rgbRed = o.optInt("rgbRed", d.rgbRed).coerceIn(0, 200),
                rgbGreen = o.optInt("rgbGreen", d.rgbGreen).coerceIn(0, 200),
                rgbBlue = o.optInt("rgbBlue", d.rgbBlue).coerceIn(0, 200),
                rgbByLens = lensRgb,
                photoContrast = (if (oldVersion < 7 && o.optInt("photoContrast", 40) == 40) 0 else o.optInt("photoContrast", d.photoContrast)).let { if (oldVersion < 16 && it == 10) 0 else it }.coerceIn(0, 100),
                photoContrastByLens = lensContrast,
                videoContrast = o.optInt("videoContrast", d.videoContrast).coerceIn(0, 100).let { if (oldVersion < 16 && it == 10) 0 else it },
                videoContrastByLens = videoLensContrast,
                smartIso = o.optBoolean("smartIso", d.smartIso),
                fastMovingObjects = o.optBoolean("fastMovingObjects", d.fastMovingObjects),
                photoLook = 0,
                photoNr = o.optInt("photoNr", if (o.optBoolean("photoNrOff", false)) 0 else d.photoNr),
                // v19: video edge enhancement "Off" was the old default and made footage softer than the camera's
                // own pipeline; move untouched "Off" to the camera default (Standard).
                edgeLevel = if (oldVersion < 22) 0 else o.optInt("edgeLevel", 0).coerceIn(0, 2), // video edge enhancement is off by default
                photoEdgeLevel = o.optInt("photoEdgeLevel", d.photoEdgeLevel).coerceIn(0, 2),
                sensorOutput = o.optBoolean("sensorOutput", d.sensorOutput),
                zsl = o.optBoolean("zsl", d.zsl),
                metering = o.optInt("metering", if (oldVersion < 23 || o.optBoolean("highlightMeter", true)) 3 else 0).coerceIn(0, 3),
                videoSaturation = o.optInt("videoSaturation", d.videoSaturation).coerceIn(0, 200),
                outH = o.optInt("outH", d.outH).coerceIn(0, 2160),
                portraitVideo = o.optBoolean("portraitVideo", d.portraitVideo),
                portraitVideoBlur = o.optInt("portraitVideoBlur", d.portraitVideoBlur).coerceIn(0, 100)
                    .let { if (oldVersion < 18 && it == 15) 10 else it },
                zebra = o.optInt("zebra", d.zebra).coerceIn(0, 100),
                openGate = o.optBoolean("openGate", d.openGate),
                segFps = o.optInt("segFps", d.segFps).coerceIn(5, 30),
                portraitVideoSubject = o.optBoolean("portraitVideoSubject", d.portraitVideoSubject),
                portraitVideoHeavy = o.optBoolean("portraitVideoHeavy", d.portraitVideoHeavy),
                sensorDisableStab = o.optBoolean("sensorDisableStab", d.sensorDisableStab),
                sensorDisableNr = o.optBoolean("sensorDisableNr", d.sensorDisableNr),
                chromaticAberrationCorrection = o.optBoolean("chromaticAberrationCorrection", d.chromaticAberrationCorrection),
                lensKeys = o.optBoolean("lensKeys", d.lensKeys),
                haptics = o.optBoolean("haptics", d.haptics),
                gentleExposure = o.optBoolean("gentleExposure", d.gentleExposure) && o.optInt("antiband", d.antiband) in 1..2,
                smartFocus = o.optInt("smartFocus", 0),
                smartFocusSec = o.optInt("smartFocusSec", 2),
                portraitSmart = o.optBoolean("portraitSmart2", d.portraitSmart),
                eyeRadialBlur = o.optBoolean("eyeRadialBlur", false),
                bgToneLevel = o.optInt("bgToneLevel", 0).coerceIn(0, 3),
                highlightRollOff = o.optInt("highlightRollOff", 0).coerceIn(0, 2),
                skinLock = o.optInt("skinLock", 0).coerceIn(0, 3),
                purkinje = o.optInt("purkinje", 0).coerceIn(0, 3),
                evExtra = o.optDouble("evExtra", 0.0).toFloat().coerceIn(-8f, 8f),
                autoLut = o.optBoolean("autoLut", d.autoLut),
                exactPreview = o.optBoolean("exactPreview", d.exactPreview),
                superSteady = o.optBoolean("superSteady", false),
                superSteadyHeavy = o.optBoolean("superSteadyHeavy", false),
                superSteadyInvert = o.optBoolean("superSteadyInvert", false),
                ver = maxOf(30, o.optInt("ver", d.ver)) // stamp the current schema so one-time migrations do not repeat
            )
        }
    }
}

class Store(ctx: Context) {
    private val p = ctx.getSharedPreferences("videocam", Context.MODE_PRIVATE)

    fun save(key: String, c: Config) {
        p.edit().putString(key, c.toJson()).apply()
    }

    fun trim(lensId: String): Trim = Trim.fromText(p.getString("trim:$lensId", null))

    fun saveTrim(lensId: String, t: Trim) {
        p.edit().putString("trim:$lensId", t.toText()).apply()
    }

    fun load(key: String): Config? =
        p.getString(key, null)?.let { runCatching { Config.fromJson(it) }.getOrNull() }
}
