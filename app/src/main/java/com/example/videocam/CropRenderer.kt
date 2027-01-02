package com.example.videocam

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Sits between the camera and the video recorder when a cinematic-ratio resolution is chosen.
 * The camera writes its normal 16:9 picture into [input]; every frame is drawn upright and
 * centre-cropped into the recorder's surface, so the file really is e.g. 3840x1608.
 * Only used in landscape (display rotation 90 or 270).
 */
class CropRenderer(
    private val target: Surface,
    private val outW: Int,
    private val outH: Int,
    private val srcW: Int,
    private val srcH: Int,
    private val rotation: Int,
    private val fullFrame: Boolean = false,
    filterMatrix: FloatArray? = null,
    private val effectId: Int = 0,
    private val effectStrength: Float = 1f,
    contrastStrength: Float = 0.1f,
    private val portraitOutput: Boolean = false,
    private val onRenderError: ((String) -> Unit)? = null,
    @Volatile private var lut: CineLut.Data? = null,
    /** Live LUT strength 0..1 (adaptive indoor / outdoor strength changes it while recording). */
    @Volatile var lutStrength: Float = 1f,
    /** Red chroma kept after the look. 1.0 = no red chroma cut (left to the RGB sliders). */
    private val redChroma: Float = 1f,
    /** Vintage film look: grain strength and running-film artifact strength (0 = off). */
    private val filmGrain: Float = 0f,
    private val filmArt: Float = 0f,
    /** Portrait video: background blur amount 0..1 (0 = off). Uses ML Kit selfie segmentation at ~8 fps. */
    private val portraitBlur: Float = 0f,
    /** Portrait video: true = Subject Segmentation (objects too, heavier), false = Selfie Segmentation (people). */
    private val portraitSubject: Boolean = false,
    /** Segmentation only runs while this returns true (recording, or portrait peaking in the preview). */
    private val segmentWhen: () -> Boolean = { true },
    /** Receives every new mask (upright camera frame, row 0 = top) so the preview can show it. */
    private val maskSink: ((ByteArray, Int, Int) -> Unit)? = null,
    /** Frame rate the recording should hold; frames the renderer misses are reported through [onFrameDrop]. */
    private val expectedFps: Int = 30,
    private val onFrameDrop: ((Int) -> Unit)? = null,
    /** Saturation multiplier applied after the look (1 = untouched). */
    private val saturation: Float = 1f,
    /** Super steady: gyro stabilizer that re-draws every frame on a warped mesh (null = plain picture). */
    private val stabilizer: GyroStabilizer? = null,
    /** Plain centre crop (1 = whole frame): Super steady Subtle shows the middle 1/centerCrop of the camera's stabilized picture. */
    private val centerCrop: Float = 1f,
    /** Time from a frame's timestamp to the middle of its exposure (for the gyro lookup). */
    private val midExposureNs: () -> Long = { 0L },
) {
    private var baseQuad = FloatArray(16)
    private val identity = FloatArray(16).also { it[0] = 1f; it[5] = 1f; it[10] = 1f; it[15] = 1f }
    private val thread = HandlerThread("crop-gl").apply { start() }
    private val handler = Handler(thread.looper)
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var texId = 0
    private var program = 0
    private val subtitle = SubtitleBurn() // its GL objects go away with this renderer's context
    private var uTex = 0
    private var uR = 0
    private var uG = 0
    private var uB = 0
    private var uA = 0
    private var uOffset = 0
    private var uEffect = 0
    private var uStrength = 0
    private var uContrast = 0
    private var uTexel = 0
    private var uLut = 0
    private var uLutOn = 0
    private var uLutN = 0
    private var uLutStrength = 0
    private var uRedChroma = 0
    private var lutTex = 0
    private var uView = 0
    private var uPortrait = 0
    private var uBlur = 0
    private var blurProgram = 0
    private var bP = 0
    private var bTexel = 0
    private var bRad = 0
    private var bTaps = 0
    private val mlVerts: FloatBuffer by lazy {
        val a = floatArrayOf(-1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f, -1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f)
        ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().also {
            it.put(a)
            it.position(0)
        }
    }
    // Portrait video mask: the segmenter looks at the whole frame every third time and at a zoomed crop around the
    // subject otherwise (so the person fills the model's 256x256 input). Results are merged into one 512x512 mask.
    // The mask grid follows the upright frame's shape (it used to be a 512x512 square stretched over 16:9, which gave a
    // mask pixel of 3.75 x 2.1 camera pixels at 1080p: hair strands were thinner than one mask pixel).
    private val gridLong = 768
    private var gridW = 512
    private var gridH = 512
    private var comp = FloatArray(gridW * gridH)
    private var compValid = false
    private var roiValid = false
    private var roi = floatArrayOf(0f, 0f, 1f, 1f)
    private val compLock = Any()
    private var passIndex = 0

    /** Blur radius amount 0..1 (0.12 = the Smart maximum). Manual portrait blur changes it live. */
    @Volatile
    var blurAmount = portraitBlur

    /** Portrait video strength 0..1 (the controller eases it in over 3 s when a face appears). */
    @Volatile
    var portraitStrength = 0f

    /** True while a face is present (keeps the cut-out analysis running while the strength is still 0). */
    @Volatile
    var portraitFace = false

    /** Portrait peaking in the preview wants a mask even without a face. */
    @Volatile
    var forcePeakMask = false

    /** False while the wanted blur is 0%: no segmentation is run (saves GPU/CPU). */
    @Volatile
    var segAllowed = true

    /** Heavy portrait model: refined continuous alpha matte (hair/edge detail) instead of the plain thresholded cut-out. */
    @Volatile
    var matting = false
    private var uMatte = 0
    private var uDsLoc = 0
    private var uBicLoc = 0

    /** Minimum time between segmentation passes: 5 per second when the blur is under 3%, otherwise 7 per second. */
    @Volatile
    var segIntervalNs = 142_857_143L
    private var uPStrength = 0
    private var uEyeLoc = 0
    private var uRollLoc = 0
    private var uSkinLoc = 0
    private var uPurkLoc = 0
    private var uBgTLoc = 0
    /** 0 off, 1-3: subtle background tone-down (see BgTone). */
    @Volatile var bgToneLevel = 0
    private var uRadial = 0
    @Volatile private var eyeTx = 0.5f
    @Volatile private var eyeTy = 0.5f
    @Volatile private var eyeStampNs = 0L
    private var radialAmt = 0f
    private var shownEyeX = 0.5f
    private var shownEyeY = 0.5f
    private var uEyeEnd = 0
    private var uSoft = 0
    private var radialT = 0L

    /** Eye position in upright frame coordinates (x right, y up), or x < 0 for none. Fades in/out over ~0.6 s; expires if not refreshed. */
    fun setEyeRadial(x: Float, y: Float) {
        if (x < 0f) { eyeStampNs = 0L; return }
        eyeTx = x; eyeTy = y; eyeStampNs = System.nanoTime()
    }
    private var uSat = 0
    private var uEvGain = 0
    private var uFilm = 0
    private var lastFrameTs = 0L
    private var framesSinceStart = 0
    @Volatile
    private var upW = 1
    @Volatile
    private var upH = 1
    private var blurFbo = 0
    private var blurTex = 0
    private var blurW = 2
    private var blurH = 2
    private lateinit var blurVerts: FloatBuffer
    private var uMask = 0
    private var uFlipY = 0
    private var maskTex = 0
    private var mlFbo = 0
    private var mlTex = 0
    private var segmenter: PortraitSegmenter? = null
    @Volatile private var firstMaskNs = 0L
    private fun setToneUniforms(on: Boolean) {
        GLES20.glUniform1f(uRollLoc, if (on) ToneFx.roll().toFloat() else 0f)
        GLES20.glUniform1f(uSkinLoc, if (on) ToneFx.skinAmount() else 0f)
        GLES20.glUniform1f(uPurkLoc, if (on) ToneFx.purk().toFloat() else 0f)
    }

    private fun maskFade(): Float {
        return 1f
    }
    private var lastSegNs = 0L
    private val mlSize = 512 // largest picture handed to the segmenter (Heavy model); Basic uses the top-left 256 x 256
    @Volatile
    private var passSize = 256
    private var passSizeRendered = 256
    private val mlBuf: java.nio.ByteBuffer by lazy {
        ByteBuffer.allocateDirect(mlSize * mlSize * 4).order(ByteOrder.nativeOrder())
    }
    private var aPos = 0
    private var aTc = 0
    private var st: SurfaceTexture? = null
    private val tm = FloatArray(16)
    private lateinit var verts: FloatBuffer

    @Volatile
    private var released = false
    @Volatile private var activeFilterMatrix: FloatArray? = filterMatrix?.copyOf()
    @Volatile private var activeContrastStrength: Float = contrastStrength
    private var renderErrorReported = false

    /** Update per-physical-lens grading without rebuilding an active recording session. */
    fun updateColorGrade(matrix: FloatArray, contrast: Float) {
        if (released) return
        val copy = matrix.copyOf()
        handler.post {
            if (!released) {
                activeFilterMatrix = copy
                activeContrastStrength = contrast.coerceIn(0f, 1f)
            }
        }
    }

    /** Replaces the LUT while recording (video enhance follows the scene). */
    fun setLut(d: CineLut.Data) {
        if (released) return
        handler.post {
            if (released) return@post
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex)
            GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
            GlUtil.uploadLutTexture(d)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            lut = d
        }
    }

    @Volatile
    var input: Surface? = null
        private set

    /** Frames are only passed on to the recorder while this is true (set once recording has started). */
    @Volatile
    var active = false

    init {
        val latch = CountDownLatch(1)
        var err: Throwable? = null
        handler.post {
            try {
                setup()
            } catch (t: Throwable) {
                err = t
            } finally {
                latch.countDown()
            }
        }
        latch.await()
        val e = err
        if (e != null) {
            release()
            throw RuntimeException("Crop renderer: ${e.message}", e)
        }
    }

    private fun setup() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        if (!EGL14.eglInitialize(display, ver, 0, ver, 1)) throw IllegalStateException("EGL init failed")
        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            0x3142, 1, // EGL_RECORDABLE_ANDROID
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, n, 0)
        val cfg = configs[0] ?: throw IllegalStateException("No EGL config")
        context = EGL14.eglCreateContext(
            display, cfg, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
        eglSurface = EGL14.eglCreateWindowSurface(display, cfg, target, intArrayOf(EGL14.EGL_NONE), 0)
        if (eglSurface == EGL14.EGL_NO_SURFACE) throw IllegalStateException("Couldn't use the recorder surface")
        EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)
        EGL14.eglSwapInterval(display, 0)

        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        texId = ids[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        // 3D LUT as a 2D strip (width n*n, height n); a 1x1 placeholder when there is no LUT
        val lutIds = IntArray(1)
        GLES20.glGenTextures(1, lutIds, 0)
        lutTex = lutIds[0]
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        val lutData = lut
        if (lutData != null) {
            GlUtil.uploadLutTexture(lutData)
        } else {
            val one = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
            one.put(byteArrayOf(0, 0, 0, -1)).position(0)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 1, 1, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, one)
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)

        // Portrait video: person mask texture (starts all-foreground = no blur) and a 256x256 render target
        // whose picture is handed to the segmenter.
        val maskIds = IntArray(1)
        GLES20.glGenTextures(1, maskIds, 0)
        maskTex = maskIds[0]
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        val white = ByteBuffer.allocateDirect(1).order(ByteOrder.nativeOrder())
        white.put(0xFF.toByte()).position(0)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, 1, 1, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, white)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        if (portraitBlur > 0f) {
            val fb = IntArray(1)
            val ft = IntArray(1)
            GLES20.glGenFramebuffers(1, fb, 0)
            GLES20.glGenTextures(1, ft, 0)
            mlFbo = fb[0]
            mlTex = ft[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mlTex)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, mlSize, mlSize, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
            )
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mlFbo)
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, mlTex, 0
            )
            val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            // Half-resolution blurred copy of the camera frame: the blur is computed once per frame here and the
            // main pass only does one lookup, instead of a 12-tap blur on every full-size background pixel.
            // half resolution up to 1440p, quarter resolution for bigger sources (keeps the pre-pass about 1 MP)
            val blurDiv = if (srcH >= 1600) 4 else 2
            blurW = maxOf(2, (srcW / blurDiv) / 2 * 2)
            blurH = maxOf(2, (srcH / blurDiv) / 2 * 2)
            val tgt = GlUtil.createTarget(blurW, blurH)
            blurFbo = tgt?.get(0) ?: 0
            blurTex = tgt?.get(1) ?: 0
            val blurStatus = if (tgt != null) GLES20.GL_FRAMEBUFFER_COMPLETE else 0
            val bvs = GlUtil.BLUR_VS
            val bfs = GlUtil.BLUR_FS
            blurProgram = link(compile(GLES20.GL_VERTEX_SHADER, bvs), compile(GLES20.GL_FRAGMENT_SHADER, bfs))
            bP = GLES20.glGetAttribLocation(blurProgram, "aP")
            bTexel = GLES20.glGetUniformLocation(blurProgram, "uTexel")
            bRad = GLES20.glGetUniformLocation(blurProgram, "uRad")
            bTaps = GLES20.glGetUniformLocation(blurProgram, "uTaps")
            val bq = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
            blurVerts = ByteBuffer.allocateDirect(bq.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            blurVerts.put(bq).position(0)
            if (status == GLES20.GL_FRAMEBUFFER_COMPLETE && blurStatus == GLES20.GL_FRAMEBUFFER_COMPLETE) {
                segmenter = AiModels.factory(portraitSubject) { vals, w, h, tag ->
                    if (firstMaskNs == 0L) firstMaskNs = System.nanoTime()
                    val rect = (tag as? FloatArray) ?: floatArrayOf(0f, 0f, 1f, 1f)
                    val out = composite(vals, w, h, rect)
                    maskSink?.invoke(out, gridW, gridH)
                    handler.post { if (!released) uploadMask(out, gridW, gridH) }
                }
            }
        }

        val vs = "uniform mat4 uTex;uniform float uFlipY;uniform vec2 uEye;attribute vec4 aPos;attribute vec2 aTc;varying vec2 vTc;varying vec2 vUp;varying vec2 vEye;varying vec2 vCtr;" +
            "void main(){gl_Position=vec4(aPos.x,aPos.y*uFlipY,aPos.z,aPos.w);vUp=aTc;vTc=(uTex*vec4(aTc,0.0,1.0)).xy;vEye=(uTex*vec4(uEye,0.0,1.0)).xy;vCtr=(uTex*vec4(0.5,0.5,0.0,1.0)).xy;}"
        val fs = "#extension GL_OES_EGL_image_external : require\n" +
            "precision highp float;varying vec2 vTc;varying vec2 vUp;varying vec2 vEye;varying vec2 vCtr;uniform vec2 uEye;uniform float uRadial;uniform float uEyeEnd;uniform float uSoft;uniform samplerExternalOES sTex;" +
            "uniform vec4 uR;uniform vec4 uG;uniform vec4 uB;uniform vec4 uA;uniform vec4 uOffset;" +
            "uniform int uEffect;uniform float uStrength;uniform float uContrast;uniform vec2 uTexel;" +
            "uniform sampler2D uLut;uniform float uLutOn;uniform float uLutN;uniform float uLutStrength;uniform float uRedChroma;" +
            "uniform float uDs;uniform float uBic;uniform sampler2D uMask;uniform sampler2D uBlur;uniform float uPortrait;uniform float uPStrength;uniform vec4 uBgT;uniform float uMatte;uniform vec2 uView;uniform float uSat;uniform float uEvGain;uniform vec4 uFilm;" +
            FilmFx.GLSL +
            ToneFx.GLSL +
            "vec3 bgTone(vec3 b){if(uBgT.x<0.999||uBgT.y<0.999){float l=dot(b,vec3(0.2126,0.7152,0.0722));b=mix(vec3(l),b,uBgT.x);b*=uBgT.y;b=(b-0.5)*uBgT.z+0.5;b=b*(1.0-uBgT.w)+uBgT.w;}return b;}" +
            "vec3 lutSample(vec3 c){" +
            "float n=uLutN;float bz=c.b*(n-1.0);float b0=floor(bz);float b1=min(b0+1.0,n-1.0);float fb=bz-b0;" +
            "float y=(c.g*(n-1.0)+0.5)/n;float rx=c.r*(n-1.0)+0.5;" +
            "vec3 a=texture2D(uLut,vec2((b0*n+rx)/(n*n),y)).rgb;" +
            "vec3 b=texture2D(uLut,vec2((b1*n+rx)/(n*n),y)).rgb;" +
            "return mix(a,b,fb);}" +
            "vec4 bicubicTap(vec2 uv){vec2 sz=1.0/uTexel;vec2 p=uv*sz;vec2 c=floor(p-0.5)+0.5;vec2 f=p-c;"+
            "vec2 w0=f*(-0.5+f*(1.0-0.5*f));vec2 w1=1.0+f*f*(-2.5+1.5*f);vec2 w2=f*(0.5+f*(2.0-1.5*f));vec2 w3=f*f*(-0.5+0.5*f);"+
            "vec2 w12=w1+w2;vec2 t0=(c-1.0)*uTexel;vec2 t3=(c+2.0)*uTexel;vec2 t12=(c+w2/w12)*uTexel;"+
            "vec4 r=texture2D(sTex,vec2(t12.x,t12.y))*(w12.x*w12.y)+texture2D(sTex,vec2(t0.x,t12.y))*(w0.x*w12.y)+texture2D(sTex,vec2(t3.x,t12.y))*(w3.x*w12.y)"+
            "+texture2D(sTex,vec2(t12.x,t0.y))*(w12.x*w0.y)+texture2D(sTex,vec2(t12.x,t3.y))*(w12.x*w3.y);"+
            "return r/(w12.x*w12.y+w0.x*w12.y+w3.x*w12.y+w12.x*w0.y+w12.x*w3.y);}"+
            "vec4 srcTap(){if(uDs<1.25){if(uBic>0.5)return bicubicTap(vTc);return texture2D(sTex,vTc);}vec2 st=uTexel*uDs;vec4 a=vec4(0.0);" +
            "if(uDs<2.2){vec2 o=st*0.25;a=texture2D(sTex,vTc+vec2(-o.x,-o.y))+texture2D(sTex,vTc+vec2(o.x,-o.y))+texture2D(sTex,vTc+vec2(-o.x,o.y))+texture2D(sTex,vTc+vec2(o.x,o.y));return a*0.25;}" +
            "vec2 o=st/3.0;for(int j=-1;j<=1;j++){for(int i=-1;i<=1;i++){a+=texture2D(sTex,vTc+vec2(float(i),float(j))*o);}}return a/9.0;}" +
            "void main(){vec4 c=srcTap();float sfg=1.0;" +
            "if(uRadial>0.001){float k=0.09*uRadial*smoothstep(0.07,uEyeEnd,distance(vUp,uEye));vec2 d=vTc-vEye;if(k*length(d)>0.0008){" +
            "vec3 a=c.rgb;for(int i=1;i<12;i++){a+=texture2D(sTex,vEye+d*(1.0-k*float(i)/11.0)).rgb;}c.rgb=a/12.0;}}" +
            "if(uPortrait>0.5){" +
            "vec2 mu=vec2(vUp.x,1.0-vUp.y);float mk=texture2D(uMask,mu).r;if(uSoft>0.0){for(int q=0;q<8;q++){float an=float(q)*0.7854;mk+=texture2D(uMask,mu+vec2(cos(an),sin(an))*uSoft).r;}mk/=9.0;}float fg=uMatte>0.5?clamp((mk-0.05)/0.90,0.0,1.0):smoothstep(0.36,0.64,mk);sfg=fg;" +
            "if(fg<0.99){c.rgb=mix(c.rgb,mix(bgTone(texture2D(uBlur,vTc).rgb),c.rgb,fg),uPStrength);}}" +
            "vec4 g=vec4(dot(uR,c),dot(uG,c),dot(uB,c),dot(uA,c))+uOffset;g.rgb*=uEvGain;" +
            "float contrast=1.0+clamp(uContrast,0.0,1.0);" +
            "vec3 rgb=(g.rgb-vec3(0.5))*contrast+vec3(0.5);" +
            "if(uRoll>0.5){rgb=rollOff(max(rgb,vec3(0.0)));}" +
            "rgb=hlc(rgb);" +
            "if(uLutOn>0.5){vec3 lc=clamp(rgb,0.0,1.0);rgb=mix(lc,lutSample(lc),uLutStrength);if(uSkin>0.001){rgb=skinLock(lc,rgb,sfg);}}" +
            "if(abs(uSat-1.0)>0.001){float sl=dot(rgb,vec3(0.2126,0.7152,0.0722));rgb=mix(vec3(sl),rgb,uSat);}" +
                        "if(uEffect==14){vec3 b=(texture2D(sTex,vTc+vec2(uTexel.x*3.0,0.0)).rgb+" +
            "texture2D(sTex,vTc-vec2(uTexel.x*3.0,0.0)).rgb+" +
            "texture2D(sTex,vTc+vec2(0.0,uTexel.y*3.0)).rgb+" +
            "texture2D(sTex,vTc-vec2(0.0,uTexel.y*3.0)).rgb)*0.25;" +
            "float lum=dot(b,vec3(0.2126,0.7152,0.0722));float gate=clamp((lum-0.62)*3.0,0.0,1.0);" +
            "rgb=1.0-(1.0-rgb)*(1.0-b*gate*0.35*uStrength);}" +
            "else if(uEffect==15){vec3 blur=(texture2D(sTex,vTc+vec2(uTexel.x*2.0,0.0)).rgb+" +
            "texture2D(sTex,vTc-vec2(uTexel.x*2.0,0.0)).rgb+" +
            "texture2D(sTex,vTc+vec2(0.0,uTexel.y*2.0)).rgb+" +
            "texture2D(sTex,vTc-vec2(0.0,uTexel.y*2.0)).rgb)*0.25;" +
            "rgb=mix(rgb,blur,0.16*uStrength);}" +
            "else if(uEffect==16){float n=fract(sin(dot(gl_FragCoord.xy,vec2(12.9898,78.233)))*43758.5453)-0.5;" +
            "rgb+=n*0.045*uStrength;}" +
            "else if(uEffect==17){float lum=dot(rgb,vec3(0.2126,0.7152,0.0722));" +
            "float flare=clamp((lum-0.82)*5.0,0.0,1.0)*0.12*uStrength;rgb+=vec3(flare);}" +
            "float redLuma=dot(rgb,vec3(0.2126,0.7152,0.0722));" +
            "rgb.r=redLuma+(rgb.r-redLuma)*uRedChroma;" +
            "if(uPurk>0.5){rgb=purkinje(clamp(rgb,0.0,1.0));}" +
            "rgb=filmFx(clamp(rgb,0.0,1.0),gl_FragCoord.xy,vUp);" +
            "float d1=fract(sin(dot(gl_FragCoord.xy,vec2(12.9898,78.233)))*43758.5453);float d2=fract(sin(dot(gl_FragCoord.yx+vec2(7.1,3.7),vec2(12.9898,78.233)))*43758.5453);" +
            "rgb=clamp(clamp(rgb,0.0,1.0)+(d1+d2-1.0)/255.0,0.0,1.0);" +
            "gl_FragColor=vec4(rgb,c.a);}"
        program = link(compile(GLES20.GL_VERTEX_SHADER, vs), compile(GLES20.GL_FRAGMENT_SHADER, fs))
        uTex = GLES20.glGetUniformLocation(program, "uTex")
        uR = GLES20.glGetUniformLocation(program, "uR")
        uG = GLES20.glGetUniformLocation(program, "uG")
        uB = GLES20.glGetUniformLocation(program, "uB")
        uA = GLES20.glGetUniformLocation(program, "uA")
        uOffset = GLES20.glGetUniformLocation(program, "uOffset")
        uEffect = GLES20.glGetUniformLocation(program, "uEffect")
        uStrength = GLES20.glGetUniformLocation(program, "uStrength")
        uContrast = GLES20.glGetUniformLocation(program, "uContrast")
        uTexel = GLES20.glGetUniformLocation(program, "uTexel")
        uLut = GLES20.glGetUniformLocation(program, "uLut")
        uLutOn = GLES20.glGetUniformLocation(program, "uLutOn")
        uLutN = GLES20.glGetUniformLocation(program, "uLutN")
        uLutStrength = GLES20.glGetUniformLocation(program, "uLutStrength")
        uRedChroma = GLES20.glGetUniformLocation(program, "uRedChroma")
        uView = GLES20.glGetUniformLocation(program, "uView")
        uPortrait = GLES20.glGetUniformLocation(program, "uPortrait")
        uBlur = GLES20.glGetUniformLocation(program, "uBlur")
        uPStrength = GLES20.glGetUniformLocation(program, "uPStrength")
        uEyeLoc = GLES20.glGetUniformLocation(program, "uEye")
        uRollLoc = GLES20.glGetUniformLocation(program, "uRoll")
        uSkinLoc = GLES20.glGetUniformLocation(program, "uSkin")
        uPurkLoc = GLES20.glGetUniformLocation(program, "uPurk")
        uBgTLoc = GLES20.glGetUniformLocation(program, "uBgT")
        uRadial = GLES20.glGetUniformLocation(program, "uRadial")
        uEyeEnd = GLES20.glGetUniformLocation(program, "uEyeEnd")
        uSoft = GLES20.glGetUniformLocation(program, "uSoft")
        uMatte = GLES20.glGetUniformLocation(program, "uMatte")
        uSat = GLES20.glGetUniformLocation(program, "uSat")
        uEvGain = GLES20.glGetUniformLocation(program, "uEvGain")
        uFilm = GLES20.glGetUniformLocation(program, "uFilm")
        uMask = GLES20.glGetUniformLocation(program, "uMask")
        uDsLoc = GLES20.glGetUniformLocation(program, "uDs")
        uBicLoc = GLES20.glGetUniformLocation(program, "uBic")
        uFlipY = GLES20.glGetUniformLocation(program, "uFlipY")
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        aTc = GLES20.glGetAttribLocation(program, "aTc")

        // Restore workflow #497's handling: SurfaceTexture's transform already
        // presents the camera frame upright. Do not add another quarter-turn here.
        val sourceAspect = if (portraitOutput) {
            srcH.toFloat() / srcW.coerceAtLeast(1)
        } else {
            srcW.toFloat() / srcH.coerceAtLeast(1)
        }
        val targetAspect = outW.toFloat() / outH.coerceAtLeast(1)
        val cropX = maxOf(1f, sourceAspect / targetAspect)
        val cropY = maxOf(1f, targetAspect / sourceAspect)
        val q = if (portraitOutput) {
            floatArrayOf(
                -cropX, -cropY, 0f, 0f,
                 cropX, -cropY, 1f, 0f,
                -cropX,  cropY, 0f, 1f,
                 cropX,  cropY, 1f, 1f
            )
        } else {
            val yh = (outW * srcH.toFloat() / srcW.coerceAtLeast(1)) / outH.coerceAtLeast(1)
            val xh = maxOf(1f, 1f / yh)
            val y = maxOf(1f, yh)
            if (fullFrame && rotation == Surface.ROTATION_0) {
                floatArrayOf(
                    -xh, -y, 0f, 0f,
                     xh, -y, 1f, 0f,
                    -xh,  y, 0f, 1f,
                     xh,  y, 1f, 1f
                )
            } else if (fullFrame && rotation == Surface.ROTATION_180) {
                floatArrayOf(
                    -xh, -y, 1f, 1f,
                     xh, -y, 0f, 1f,
                    -xh,  y, 1f, 0f,
                     xh,  y, 0f, 0f
                )
            } else if (rotation == Surface.ROTATION_270) {
                floatArrayOf(
                    -xh, -y, 1f, 0f,
                     xh, -y, 1f, 1f,
                    -xh,  y, 0f, 0f,
                     xh,  y, 0f, 1f
                )
            } else {
                floatArrayOf(
                    -xh, -y, 0f, 1f,
                     xh, -y, 0f, 0f,
                    -xh,  y, 1f, 1f,
                     xh,  y, 1f, 0f
                )
            }
        }
        verts = ByteBuffer.allocateDirect(q.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        if (centerCrop > 1.001f) {
            for (k in 0 until 4) {
                q[k * 4 + 2] = 0.5f + (q[k * 4 + 2] - 0.5f) / centerCrop
                q[k * 4 + 3] = 0.5f + (q[k * 4 + 3] - 0.5f) / centerCrop
            }
        }
        verts.put(q).position(0)
        baseQuad = q

        val t = SurfaceTexture(texId)
        t.setDefaultBufferSize(srcW, srcH)
        st = t
        input = Surface(t)
        t.setOnFrameAvailableListener({ if (!released) draw() }, handler)
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) throw IllegalStateException("Shader: " + GLES20.glGetShaderInfoLog(s))
        return s
    }

    private fun link(v: Int, f: Int): Int {
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, v)
        GLES20.glAttachShader(p, f)
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) throw IllegalStateException("Program: " + GLES20.glGetProgramInfoLog(p))
        return p
    }

    private fun draw() {
        val t0 = System.nanoTime()
        try {
            drawImpl()
        } finally {
            SysStats.gpuNs.addAndGet(System.nanoTime() - t0)
        }
    }

    private fun drawImpl() {
        val t = st ?: return
        try {
            if (!EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) {
                throw IllegalStateException("EGL could not activate the encoder surface")
            }
            t.updateTexImage()
            // In standby the renderer only keeps running when the portrait cut-out is needed for the peaking preview.
            if (!active && !(segmenter != null && segmentWhen())) return
            t.getTransformMatrix(tm)
            // size of the upright camera frame (the transform rotates it by 90 degrees on most phones)
            val rotated = Math.abs(tm[1]) > 0.5f
            upW = if (rotated) srcH else srcW
            upH = if (rotated) srcW else srcH
            if (segmenter != null && portraitStrength > 0.01f) blurPass()
            GLES20.glViewport(0, 0, outW, outH)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glUseProgram(program)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uHlc"), ToneFx.hlc)
            val m = activeFilterMatrix
            if (m != null && m.size >= 20) {
                GLES20.glUniform4f(uR, m[0], m[1], m[2], m[3])
                GLES20.glUniform4f(uG, m[5], m[6], m[7], m[8])
                GLES20.glUniform4f(uB, m[10], m[11], m[12], m[13])
                GLES20.glUniform4f(uA, m[15], m[16], m[17], m[18])
                GLES20.glUniform4f(uOffset, m[4] / 255f, m[9] / 255f, m[14] / 255f, m[19] / 255f)
            } else {
                GLES20.glUniform4f(uR, 1f, 0f, 0f, 0f)
                GLES20.glUniform4f(uG, 0f, 1f, 0f, 0f)
                GLES20.glUniform4f(uB, 0f, 0f, 1f, 0f)
                GLES20.glUniform4f(uA, 0f, 0f, 0f, 1f)
                GLES20.glUniform4f(uOffset, 0f, 0f, 0f, 0f)
            }
            GLES20.glUniform1i(uEffect, effectId)
            GLES20.glUniform1f(uStrength, effectStrength.coerceIn(0f, 1f))
            GLES20.glUniform1f(uContrast, activeContrastStrength.coerceIn(0f, 1f))
            GLES20.glUniform2f(uTexel, 1f / srcW.coerceAtLeast(1), 1f / srcH.coerceAtLeast(1))
            GLES20.glUniform1f(uRedChroma, redChroma)
            // downscale ratio (camera size -> recorded size): 4 or 9 taps instead of one bilinear tap, no aliasing / moire
            GLES20.glUniform1f(uDsLoc, ((if (portraitOutput) srcH else srcW).toFloat() / outW.coerceAtLeast(1)).coerceIn(1f, 4f))
            GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uVig"), FilmFx.vignette())
            GLES20.glUniform4f(uFilm, filmGrain, (System.nanoTime() / 1_000_000L % 3_600_000L) / 1000f, filmArt, maxOf(1f, 1.7f * outH / 1080f))
            setToneUniforms(true)
            val pStrength = (portraitStrength * maskFade()).coerceIn(0f, 1f)
            val portraitOn = segmenter != null && pStrength > 0.01f
            run {
                val nn = System.nanoTime()
                val dtr = ((nn - radialT) / 1e9f).coerceIn(0f, 0.1f); radialT = nn
                val want = if (PhotoEyeBlur.videoEye && AiModels.thermal < 3 && eyeStampNs != 0L && nn - eyeStampNs < 1_500_000_000L) 1f else 0f
                // glide towards the newest eye position (jump there if the effect is not showing yet)
                val follow = if (radialAmt <= 0f) 1f else (dtr * 10f).coerceAtMost(1f)
                shownEyeX += (eyeTx - shownEyeX) * follow
                shownEyeY += (eyeTy - shownEyeY) * follow
                radialAmt += (want - radialAmt).coerceIn(-dtr / 0.6f, dtr / 0.6f)
                GLES20.glUniform2f(uEyeLoc, shownEyeX, shownEyeY)
                GLES20.glUniform1f(uRadial, radialAmt * PhotoEyeBlur.amount)
            GLES20.glUniform1f(uEyeEnd, PhotoEyeBlur.eyeEnd())
            GLES20.glUniform1f(uSoft, PhotoEyeBlur.bgTransition * 0.0003f)
            }
            run {
                val bl = if (portraitOn) bgToneLevel else 0
                if (bl > 0) GLES20.glUniform4f(uBgTLoc, BgTone.sat(bl), BgTone.gain(bl), BgTone.contrast(bl), BgTone.LIFT)
                else GLES20.glUniform4f(uBgTLoc, 1f, 1f, 1f, 0f)
            }
            GLES20.glUniform1f(uPortrait, if (portraitOn) 1f else 0f)
            GLES20.glUniform1f(uPStrength, pStrength)
            GLES20.glUniform1f(uMatte, if (matting) 1f else 0f)
            segmenter?.refine = matting
            GLES20.glUniform1f(uSat, saturation)
            GLES20.glUniform1f(uEvGain, Perf.evGain * Perf.gentleGain)
            GLES20.glUniform2f(uView, outW.toFloat(), outH.toFloat())
            GLES20.glActiveTexture(GLES20.GL_TEXTURE3)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, blurTex)
            GLES20.glUniform1i(uBlur, 3)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glUniform1f(uFlipY, 1f)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex)
            GLES20.glUniform1i(uMask, 2)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glUniform1f(uLutOn, if (lut != null) 1f else 0f)
            GLES20.glUniform1f(uLutN, (lut?.n ?: 1).toFloat())
            GLES20.glUniform1f(uLutStrength, lutStrength.coerceIn(0f, 1f))
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex)
            GLES20.glUniform1i(uLut, 1)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
            val mesh = stabilizer?.buildMesh(baseQuad, tm, t.timestamp, midExposureNs())
            // Super steady resamples every pixel at a fractional position: a 5-tap Catmull-Rom keeps the detail bilinear would blur.
            GLES20.glUniform1f(uBicLoc, if (mesh != null) 1f else 0f)
            if (mesh != null) {
                // Super steady: the mesh already carries final texture coordinates, so no texture transform
                GLES20.glUniformMatrix4fv(uTex, 1, false, identity, 0)
                mesh.position(0)
                GLES20.glEnableVertexAttribArray(aPos)
                GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, mesh)
                mesh.position(2)
                GLES20.glEnableVertexAttribArray(aTc)
                GLES20.glVertexAttribPointer(aTc, 2, GLES20.GL_FLOAT, false, 16, mesh)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, stabilizer!!.vertexCount)
            } else {
                GLES20.glUniformMatrix4fv(uTex, 1, false, tm, 0)
                verts.position(0)
                GLES20.glEnableVertexAttribArray(aPos)
                GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, verts)
                verts.position(2)
                GLES20.glEnableVertexAttribArray(aTc)
                GLES20.glVertexAttribPointer(aTc, 2, GLES20.GL_FLOAT, false, 16, verts)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            }
            if (segmenter != null) segmentationPass()
            if (!active) return // standby: only the cut-out analysis ran, nothing goes to the encoder
            subtitle.draw(outW, outH)
            // The recorder's audio runs on the monotonic clock; frames that reach us straight from the camera are
            // stamped on the boot clock (it keeps counting while the phone sleeps), which made clips look hours long.
            val ts = t.timestamp
            run {
                val prev = lastFrameTs
                lastFrameTs = ts
                if (prev != 0L && ++framesSinceStart > 5 && expectedFps > 0) {
                    val expected = 1_000_000_000L / expectedFps
                    val delta = ts - prev
                    if (delta > expected * 3 / 2) onFrameDrop?.invoke(((delta / expected) - 1).toInt().coerceAtLeast(1))
                }
            }
            val boot = SystemClock.elapsedRealtimeNanos()
            val mono = System.nanoTime()
            val pts = if (abs(ts - boot) < abs(ts - mono)) ts - (boot - mono) else ts
            if (!EGLExt.eglPresentationTimeANDROID(display, eglSurface, pts)) {
                throw IllegalStateException("EGL rejected the video frame timestamp")
            }
            if (!EGL14.eglSwapBuffers(display, eglSurface)) {
                throw IllegalStateException("EGL could not submit a frame to the video encoder")
            }
        } catch (t: Throwable) {
            // Don't silently create a black/frozen clip if portrait rotation or EGL rendering fails.
            if (!renderErrorReported) {
                renderErrorReported = true
                onRenderError?.invoke(t.message ?: t.javaClass.simpleName)
            }
        }
    }

    /** Every frame: blurred half-resolution copy of the camera picture (subtle: about 1 px up to 13 px at 1080p). */
    private fun blurPass() {
        try {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, blurFbo)
            GLES20.glViewport(0, 0, blurW, blurH)
            GLES20.glUseProgram(blurProgram)
            GLES20.glUniform2f(bTexel, 1f / srcW.coerceAtLeast(1), 1f / srcH.coerceAtLeast(1))
            val amt = blurAmount.coerceIn(0f, 1f)
            GLES20.glUniform1f(bRad, (1f + 12f * amt) * (srcH / 1080f))
            // A light blur needs fewer taps: 6 up to 25%, 8 up to 50%, 12 above (less GPU work at low settings).
            GLES20.glUniform1f(bTaps, if (amt <= 0.25f) 6f else if (amt <= 0.5f) 8f else 12f)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
            blurVerts.position(0)
            GLES20.glEnableVertexAttribArray(bP)
            GLES20.glVertexAttribPointer(bP, 2, GLES20.GL_FLOAT, false, 8, blurVerts)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        } finally {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        }
    }

    /** Crop of the 256x256 picture rendered on the previous frame, waiting to be read back. */
    private var mlPending: FloatArray? = null
    private var maskUploadBuf: ByteBuffer? = null

    /**
     * About 6 times a second: draw the camera frame (or a zoomed crop) at 256x256 on one frame and read it back on
     * the NEXT frame, so the CPU never waits for the GPU to finish, then hand it to the segmenter.
     */
    private fun segmentationPass() {
        val seg = segmenter ?: return
        val pending = mlPending
        if (pending != null) {
            mlPending = null
            readMlPass(seg, pending)
            return
        }
        val now = System.nanoTime()
        // 6 masks per second (the analysis runs on its own workers, so the recorder never waits for it)
        if (seg.isBusy || now - lastSegNs < maxOf(segIntervalNs, seg.minIntervalNs)) return
        // Cut-outs are only taken while recording (or while peaking needs them in the preview), not in standby,
        // and only while a face is present (or the blur is still easing out).
        if (!segmentWhen()) return
        val peak = forcePeakMask
        if (!segAllowed && !peak) { seg.reset(); firstMaskNs = 0L; return }
        if (!portraitFace && portraitStrength <= 0.01f && !peak) { seg.reset(); firstMaskNs = 0L; return } // subject lost / portrait off
        lastSegNs = now
        // every third pass sees the whole frame (new people, recovery); the others zoom in on the subject
        val rect: FloatArray = synchronized(compLock) {
            val full = passIndex % 3 == 0 || !roiValid
            passIndex++
            if (full) floatArrayOf(0f, 0f, 1f, 1f) else roi.copyOf()
        }
        passSize = if (matting) 512 else 256
        renderMlPass(rect)
        mlPending = rect
    }

    private fun renderMlPass(rect: FloatArray) {
        try {
            val a = floatArrayOf(
                -1f, -1f, rect[0], rect[1],
                1f, -1f, rect[2], rect[1],
                -1f, 1f, rect[0], rect[3],
                1f, 1f, rect[2], rect[3]
            )
            mlVerts.position(0)
            mlVerts.put(a)
            mlVerts.position(0)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mlFbo)
            passSizeRendered = passSize
            GLES20.glViewport(0, 0, passSizeRendered, passSizeRendered)
            GLES20.glUniform1f(uPortrait, 0f)
            GLES20.glUniform1f(uRadial, 0f)
            GLES20.glUniform1f(uBicLoc, 0f)
            setToneUniforms(false) // the segmentation picture stays neutral
            GLES20.glUniform1f(uFlipY, -1f)
            mlVerts.position(0)
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, mlVerts)
            mlVerts.position(2)
            GLES20.glVertexAttribPointer(aTc, 2, GLES20.GL_FLOAT, false, 16, mlVerts)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        } finally {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glViewport(0, 0, outW, outH)
            GLES20.glUniform1f(uPortrait, 1f)
            GLES20.glUniform1f(uRadial, radialAmt * PhotoEyeBlur.amount)
            GLES20.glUniform1f(uEyeEnd, PhotoEyeBlur.eyeEnd())
            GLES20.glUniform1f(uSoft, PhotoEyeBlur.bgTransition * 0.0003f)
            setToneUniforms(true)
            GLES20.glUniform1f(uFlipY, 1f)
        }
    }

    private fun readMlPass(seg: PortraitSegmenter, rect: FloatArray) {
        if (seg.isBusy) return // every worker is still busy: skip this picture
        try {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mlFbo)
            mlBuf.clear()
            val ps = passSizeRendered
            GLES20.glReadPixels(0, 0, ps, ps, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, mlBuf)
            mlBuf.rewind()
            val bmp = MlFramePool.take(ps)
            bmp.copyPixelsFromBuffer(mlBuf)
            seg.submit(bmp, rect)
        } finally {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        }
    }

    private fun sampleBilinear(v: FloatArray, w: Int, h: Int, x: Float, y: Float): Float {
        val xf = x.coerceIn(0f, (w - 1).toFloat())
        val yf = y.coerceIn(0f, (h - 1).toFloat())
        val x0 = xf.toInt()
        val y0 = yf.toInt()
        val x1 = minOf(x0 + 1, w - 1)
        val y1 = minOf(y0 + 1, h - 1)
        val fx = xf - x0
        val fy = yf - y0
        val top = v[y0 * w + x0] * (1f - fx) + v[y0 * w + x1] * fx
        val bottom = v[y1 * w + x0] * (1f - fx) + v[y1 * w + x1] * fx
        return top * (1f - fy) + bottom * fy
    }

    // The 512x512 merge is split into four horizontal bands that run on four cores. Output buffers are rotated so a
    // mask that is still being uploaded is never overwritten by the next one.
    private var outBufs = Array(3) { ByteArray(gridW * gridH) }
    private var outIdx = 0
    private var compPool: java.util.concurrent.ExecutorService? = null

    private fun pool(): java.util.concurrent.ExecutorService =
        compPool ?: java.util.concurrent.Executors.newFixedThreadPool((Perf.workers() - 1).coerceIn(1, 3)).also { compPool = it }

    /**
     * Merge a segmenter result (whole frame or a zoomed crop, [rect] in upright-frame uv, v up) into the shared
     * 512x512 mask (row 0 = top), smooth it over time and work out the crop for the next zoomed passes.
     */
    private fun ensureGrid() {
        val uw = upW; val uh = upH
        if (uw <= 1 || uh <= 1) return
        val nw: Int
        val nh: Int
        if (uw >= uh) { nw = gridLong; nh = ((gridLong.toLong() * uh / uw).toInt() / 4 * 4).coerceAtLeast(64) }
        else { nh = gridLong; nw = ((gridLong.toLong() * uw / uh).toInt()).coerceAtLeast(64) }
        if (nw == gridW && nh == gridH) return
        gridW = nw; gridH = nh
        comp = FloatArray(gridW * gridH)
        outBufs = Array(3) { ByteArray(gridW * gridH) }
        outIdx = 0
        compValid = false
        roiValid = false
    }

    private fun composite(vals: FloatArray, w: Int, h: Int, rect: FloatArray): ByteArray {
        synchronized(compLock) {
            ensureGrid()
            val gridW = this.gridW
            val gridH = this.gridH
            val out = outBufs[outIdx]
            outIdx = (outIdx + 1) % outBufs.size
            val u0 = rect[0]
            val v0 = rect[1]
            val u1 = rect[2]
            val v1 = rect[3]
            // per-column sampling tables, built once instead of for every pixel
            val inX = BooleanArray(gridW)
            val xa = IntArray(gridW)
            val xb = IntArray(gridW)
            val xf = FloatArray(gridW)
            for (c in 0 until gridW) {
                val u = (c + 0.5f) / gridW
                if (u >= u0 && u <= u1) {
                    val x = (((u - u0) / (u1 - u0)) * w - 0.5f).coerceIn(0f, (w - 1).toFloat())
                    xa[c] = x.toInt()
                    xb[c] = minOf(xa[c] + 1, w - 1)
                    xf[c] = x - xa[c]
                    inX[c] = true
                }
            }
            val valid = compValid
            fun band(r0: Int, r1: Int): IntArray {
                var minX = gridW
                var maxX = -1
                var minY = gridH
                var maxY = -1
                for (r in r0 until r1) {
                    val v = 1f - (r + 0.5f) / gridH
                    val rowIn = v >= v0 && v <= v1
                    var ya = 0
                    var yb = 0
                    var yf = 0f
                    if (rowIn) {
                        val y = ((1f - (v - v0) / (v1 - v0)) * h - 0.5f).coerceIn(0f, (h - 1).toFloat())
                        ya = y.toInt()
                        yb = minOf(ya + 1, h - 1)
                        yf = y - ya
                    }
                    val rowBase = r * gridW
                    for (c in 0 until gridW) {
                        var value = 0f
                        if (rowIn && inX[c]) {
                            val top = vals[ya * w + xa[c]] * (1f - xf[c]) + vals[ya * w + xb[c]] * xf[c]
                            val bottom = vals[yb * w + xa[c]] * (1f - xf[c]) + vals[yb * w + xb[c]] * xf[c]
                            value = top * (1f - yf) + bottom * yf
                            if (value < 0f) value = 0f else if (value > 1f) value = 1f
                        }
                        val i = rowBase + c
                        val sm = if (valid) comp[i] * 0.4f + value * 0.6f else value
                        comp[i] = sm
                        out[i] = (sm * 255f + 0.5f).toInt().toByte()
                        if (sm > 0.5f) {
                            if (c < minX) minX = c
                            if (c > maxX) maxX = c
                            if (r < minY) minY = r
                            if (r > maxY) maxY = r
                        }
                    }
                }
                return intArrayOf(minX, maxX, minY, maxY)
            }
            val bandRows = gridH / 4
            val futures = (1 until 4).map { k ->
                pool().submit(java.util.concurrent.Callable { band(k * bandRows, (k + 1) * bandRows) })
            }
            val first = band(0, bandRows)
            var minX = first[0]
            var maxX = first[1]
            var minY = first[2]
            var maxY = first[3]
            for (f in futures) {
                val b = f.get()
                if (b[0] < minX) minX = b[0]
                if (b[1] > maxX) maxX = b[1]
                if (b[2] < minY) minY = b[2]
                if (b[3] > maxY) maxY = b[3]
            }
            compValid = true
            if (maxX < minX || maxY < minY) {
                roiValid = false
            } else {
                val bu0 = minX / gridW.toFloat()
                val bu1 = (maxX + 1) / gridW.toFloat()
                val bvTop = 1f - minY / gridH.toFloat()
                val bvBottom = 1f - (maxY + 1) / gridH.toFloat()
                val cu = (bu0 + bu1) / 2f
                val cv = (bvTop + bvBottom) / 2f
                val wPx = (bu1 - bu0) * upW
                val hPx = (bvTop - bvBottom) * upH
                // a square (in pixels) around the subject with 25% margin
                val side = maxOf(wPx, hPx) * 1.25f + 0.04f * maxOf(upW, upH)
                val su = minOf(side / upW, 1f)
                val sv = minOf(side / upH, 1f)
                if (su >= 0.9f && sv >= 0.9f) {
                    roi = floatArrayOf(0f, 0f, 1f, 1f)
                } else {
                    var a0 = cu - su / 2f
                    var a1 = cu + su / 2f
                    if (a0 < 0f) { a1 -= a0; a0 = 0f }
                    if (a1 > 1f) { a0 -= a1 - 1f; a1 = 1f }
                    var b0 = cv - sv / 2f
                    var b1 = cv + sv / 2f
                    if (b0 < 0f) { b1 -= b0; b0 = 0f }
                    if (b1 > 1f) { b0 -= b1 - 1f; b1 = 1f }
                    roi = floatArrayOf(a0.coerceIn(0f, 1f), b0.coerceIn(0f, 1f), a1.coerceIn(0f, 1f), b1.coerceIn(0f, 1f))
                }
                roiValid = true
            }
            return out
        }
    }

    /** Runs on the GL thread: replace the person mask. */
    private fun uploadMask(mask: ByteArray, w: Int, h: Int) {
        try {
            if (!EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) return
            var buf = maskUploadBuf
            if (buf == null || buf.capacity() < w * h) {
                buf = ByteBuffer.allocateDirect(w * h).order(ByteOrder.nativeOrder())
                maskUploadBuf = buf
            }
            buf!!.clear()
            buf.put(mask, 0, w * h).position(0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex)
            GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, w, h, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, buf)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        } catch (_: Throwable) {
        }
    }

    fun release() {
        if (released) return
        released = true
        try {
            segmenter?.close()
        } catch (_: Throwable) {
        }
        segmenter = null
        compPool?.shutdown()
        compPool = null
        val latch = CountDownLatch(1)
        handler.post {
            try {
                st?.setOnFrameAvailableListener(null)
                input?.release()
                st?.release()
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, eglSurface)
                    if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                    EGL14.eglReleaseThread()
                    EGL14.eglTerminate(display)
                }
            } catch (_: Throwable) {
            }
            latch.countDown()
        }
        latch.await(1500, TimeUnit.MILLISECONDS)
        thread.quitSafely()
    }
}
