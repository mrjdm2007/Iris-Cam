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
    private val lut: CineLut.Data? = null,
    private val lutStrength: Float = 1f,
    /** Red chroma kept after the look. 1.0 = no red chroma cut (left to the RGB sliders). */
    private val redChroma: Float = 1f,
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
    private val saturation: Float = 1f
) {
    private val thread = HandlerThread("crop-gl").apply { start() }
    private val handler = Handler(thread.looper)
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var texId = 0
    private var program = 0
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
    private val gridN = 512
    private val comp = FloatArray(gridN * gridN)
    private var compValid = false
    private var roiValid = false
    private var roi = floatArrayOf(0f, 0f, 1f, 1f)
    private val compLock = Any()
    private var passIndex = 0

    /** Portrait video strength 0..1 (the controller eases it in over 3 s when a face appears). */
    @Volatile
    var portraitStrength = 0f

    /** True while a face is present (keeps the cut-out analysis running while the strength is still 0). */
    @Volatile
    var portraitFace = false

    /** Portrait peaking in the preview wants a mask even without a face. */
    @Volatile
    var forcePeakMask = false
    private var uPStrength = 0
    private var uSat = 0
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
    private var segmenter: PortraitVideoSegmenter? = null
    private var lastSegNs = 0L
    private val mlSize = 256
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
            val lb = ByteBuffer.allocateDirect(lutData.strip.size).order(ByteOrder.nativeOrder())
            lb.put(lutData.strip).position(0)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, lutData.n * lutData.n, lutData.n, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, lb
            )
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
            val bf = IntArray(1)
            val bt = IntArray(1)
            GLES20.glGenFramebuffers(1, bf, 0)
            GLES20.glGenTextures(1, bt, 0)
            blurFbo = bf[0]
            blurTex = bt[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, blurTex)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, blurW, blurH, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
            )
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, blurFbo)
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, blurTex, 0
            )
            val blurStatus = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            val bvs = "attribute vec2 aP;varying vec2 vUv;void main(){gl_Position=vec4(aP,0.0,1.0);vUv=aP*0.5+0.5;}"
            val bfs = "#extension GL_OES_EGL_image_external : require\n" +
                "precision mediump float;varying vec2 vUv;uniform samplerExternalOES sTex;" +
                "uniform vec2 uTexel;uniform float uRad;uniform float uTaps;" +
                "void main(){vec3 acc=texture2D(sTex,vUv).rgb;" +
                "for(int i=0;i<12;i++){if(float(i)>=uTaps)break;" +
                "float a=float(i)*2.39996;float r=uRad*sqrt((float(i)+0.5)/uTaps);" +
                "acc+=texture2D(sTex,vUv+vec2(cos(a),sin(a))*r*uTexel).rgb;}" +
                "gl_FragColor=vec4(acc/(uTaps+1.0),1.0);}"
            blurProgram = link(compile(GLES20.GL_VERTEX_SHADER, bvs), compile(GLES20.GL_FRAGMENT_SHADER, bfs))
            bP = GLES20.glGetAttribLocation(blurProgram, "aP")
            bTexel = GLES20.glGetUniformLocation(blurProgram, "uTexel")
            bRad = GLES20.glGetUniformLocation(blurProgram, "uRad")
            bTaps = GLES20.glGetUniformLocation(blurProgram, "uTaps")
            val bq = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
            blurVerts = ByteBuffer.allocateDirect(bq.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            blurVerts.put(bq).position(0)
            if (status == GLES20.GL_FRAMEBUFFER_COMPLETE && blurStatus == GLES20.GL_FRAMEBUFFER_COMPLETE) {
                segmenter = PortraitVideoSegmenter(portraitSubject, 3) { vals, w, h, tag ->
                    val rect = (tag as? FloatArray) ?: floatArrayOf(0f, 0f, 1f, 1f)
                    val out = composite(vals, w, h, rect)
                    maskSink?.invoke(out, gridN, gridN)
                    handler.post { if (!released) uploadMask(out, gridN, gridN) }
                }
            }
        }

        val vs = "uniform mat4 uTex;uniform float uFlipY;attribute vec4 aPos;attribute vec2 aTc;varying vec2 vTc;varying vec2 vUp;" +
            "void main(){gl_Position=vec4(aPos.x,aPos.y*uFlipY,aPos.z,aPos.w);vUp=aTc;vTc=(uTex*vec4(aTc,0.0,1.0)).xy;}"
        val fs = "#extension GL_OES_EGL_image_external : require\n" +
            "precision highp float;varying vec2 vTc;varying vec2 vUp;uniform samplerExternalOES sTex;" +
            "uniform vec4 uR;uniform vec4 uG;uniform vec4 uB;uniform vec4 uA;uniform vec4 uOffset;" +
            "uniform int uEffect;uniform float uStrength;uniform float uContrast;uniform vec2 uTexel;" +
            "uniform sampler2D uLut;uniform float uLutOn;uniform float uLutN;uniform float uLutStrength;uniform float uRedChroma;" +
            "uniform sampler2D uMask;uniform sampler2D uBlur;uniform float uPortrait;uniform float uPStrength;uniform vec2 uView;uniform float uSat;" +
            "vec3 lutSample(vec3 c){" +
            "float n=uLutN;float bz=c.b*(n-1.0);float b0=floor(bz);float b1=min(b0+1.0,n-1.0);float fb=bz-b0;" +
            "float y=(c.g*(n-1.0)+0.5)/n;float rx=c.r*(n-1.0)+0.5;" +
            "vec3 a=texture2D(uLut,vec2((b0*n+rx)/(n*n),y)).rgb;" +
            "vec3 b=texture2D(uLut,vec2((b1*n+rx)/(n*n),y)).rgb;" +
            "return mix(a,b,fb);}" +
            "void main(){vec4 c=texture2D(sTex,vTc);" +
            "if(uPortrait>0.5){" +
            "float fg=smoothstep(0.36,0.64,texture2D(uMask,vec2(vUp.x,1.0-vUp.y)).r);" +
            "if(fg<0.99){c.rgb=mix(c.rgb,mix(texture2D(uBlur,vTc).rgb,c.rgb,fg),uPStrength);}}" +
            "vec4 g=vec4(dot(uR,c),dot(uG,c),dot(uB,c),dot(uA,c))+uOffset;" +
            "float contrast=1.0+clamp(uContrast,0.0,1.0);" +
            "vec3 rgb=(g.rgb-vec3(0.5))*contrast+vec3(0.5);" +
            "if(uLutOn>0.5){vec3 lc=clamp(rgb,0.0,1.0);rgb=mix(lc,lutSample(lc),uLutStrength);}" +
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
            "gl_FragColor=vec4(clamp(rgb,0.0,1.0),c.a);}"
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
        uSat = GLES20.glGetUniformLocation(program, "uSat")
        uMask = GLES20.glGetUniformLocation(program, "uMask")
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
        verts.put(q).position(0)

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
            val pStrength = portraitStrength.coerceIn(0f, 1f)
            val portraitOn = segmenter != null && pStrength > 0.01f
            GLES20.glUniform1f(uPortrait, if (portraitOn) 1f else 0f)
            GLES20.glUniform1f(uPStrength, pStrength)
            GLES20.glUniform1f(uSat, saturation)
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
            GLES20.glUniformMatrix4fv(uTex, 1, false, tm, 0)
            verts.position(0)
            GLES20.glEnableVertexAttribArray(aPos)
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, verts)
            verts.position(2)
            GLES20.glEnableVertexAttribArray(aTc)
            GLES20.glVertexAttribPointer(aTc, 2, GLES20.GL_FLOAT, false, 16, verts)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            if (segmenter != null) segmentationPass()
            if (!active) return // standby: only the cut-out analysis ran, nothing goes to the encoder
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
            GLES20.glUniform1f(bRad, (1f + 12f * portraitBlur.coerceIn(0f, 1f)) * (srcH / 1080f))
            // A light blur needs fewer taps: 6 up to 25%, 8 up to 50%, 12 above (less GPU work at low settings).
            GLES20.glUniform1f(bTaps, if (portraitBlur <= 0.25f) 6f else if (portraitBlur <= 0.5f) 8f else 12f)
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
        if (seg.isBusy || now - lastSegNs < 166_000_000L) return
        // Cut-outs are only taken while recording (or while peaking needs them in the preview), not in standby,
        // and only while a face is present (or the blur is still easing out).
        if (!segmentWhen()) return
        if (!portraitFace && portraitStrength <= 0.01f && !forcePeakMask) return
        lastSegNs = now
        // every third pass sees the whole frame (new people, recovery); the others zoom in on the subject
        val rect: FloatArray = synchronized(compLock) {
            val full = passIndex % 3 == 0 || !roiValid
            passIndex++
            if (full) floatArrayOf(0f, 0f, 1f, 1f) else roi.copyOf()
        }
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
            GLES20.glViewport(0, 0, mlSize, mlSize)
            GLES20.glUniform1f(uPortrait, 0f)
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
            GLES20.glUniform1f(uFlipY, 1f)
        }
    }

    private fun readMlPass(seg: PortraitVideoSegmenter, rect: FloatArray) {
        if (seg.isBusy) return // every worker is still busy: skip this picture
        try {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mlFbo)
            mlBuf.clear()
            GLES20.glReadPixels(0, 0, mlSize, mlSize, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, mlBuf)
            mlBuf.rewind()
            val bmp = Bitmap.createBitmap(mlSize, mlSize, Bitmap.Config.ARGB_8888)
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
    private val outBufs = Array(3) { ByteArray(gridN * gridN) }
    private var outIdx = 0
    private var compPool: java.util.concurrent.ExecutorService? = null

    private fun pool(): java.util.concurrent.ExecutorService =
        compPool ?: java.util.concurrent.Executors.newFixedThreadPool(3).also { compPool = it }

    /**
     * Merge a segmenter result (whole frame or a zoomed crop, [rect] in upright-frame uv, v up) into the shared
     * 512x512 mask (row 0 = top), smooth it over time and work out the crop for the next zoomed passes.
     */
    private fun composite(vals: FloatArray, w: Int, h: Int, rect: FloatArray): ByteArray {
        synchronized(compLock) {
            val out = outBufs[outIdx]
            outIdx = (outIdx + 1) % outBufs.size
            val u0 = rect[0]
            val v0 = rect[1]
            val u1 = rect[2]
            val v1 = rect[3]
            // per-column sampling tables, built once instead of for every pixel
            val inX = BooleanArray(gridN)
            val xa = IntArray(gridN)
            val xb = IntArray(gridN)
            val xf = FloatArray(gridN)
            for (c in 0 until gridN) {
                val u = (c + 0.5f) / gridN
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
                var minX = gridN
                var maxX = -1
                var minY = gridN
                var maxY = -1
                for (r in r0 until r1) {
                    val v = 1f - (r + 0.5f) / gridN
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
                    val rowBase = r * gridN
                    for (c in 0 until gridN) {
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
            val bandRows = gridN / 4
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
                val bu0 = minX / gridN.toFloat()
                val bu1 = (maxX + 1) / gridN.toFloat()
                val bvTop = 1f - minY / gridN.toFloat()
                val bvBottom = 1f - (maxY + 1) / gridN.toFloat()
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
