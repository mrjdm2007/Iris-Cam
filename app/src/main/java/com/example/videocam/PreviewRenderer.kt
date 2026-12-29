package com.example.videocam

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Live preview settings read by [PreviewRenderer] on every frame. Survives renderer re-creation. */
class PreviewGrade {
    @Volatile var matrix: FloatArray = floatArrayOf(
        1f, 0f, 0f, 0f, 0f,
        0f, 1f, 0f, 0f, 0f,
        0f, 0f, 1f, 0f, 0f,
        0f, 0f, 0f, 1f, 0f
    )
    @Volatile var lut: CineLut.Data? = null
    @Volatile var lutVersion: Int = 0
    @Volatile var lutStrength: Float = 1f

    /** Focus peaking: 0 off, 1 low, 2 medium, 3 high sensitivity. */
    @Volatile var peak: Int = 0
    @Volatile var falseColor: Boolean = false
    @Volatile var zebra: Float = 0f

    /** When true the preview shows the untouched camera picture (laptop monitoring grabs this view). */
    @Volatile var clean: Boolean = false

    /** Extra output for the Wi-Fi video encoder, drawn by the GPU with the same shader as the screen. */
    @Volatile var mirror: android.view.Surface? = null
    @Volatile var mirrorW = 0
    @Volatile var mirrorH = 0
    @Volatile var mirrorGate: () -> Boolean = { false }
    @Volatile var srcW = 0
    @Volatile var srcH = 0

    /** Preview frame cap (0 = every camera frame). 30 keeps a 60 fps camera feed from doubling preview GPU work and heat. */
    @Volatile var maxFps: Int = 30

    /** Video keeps 80% of red chroma after the look (as the recorder shader does); photos use 1. */
    @Volatile var redChroma: Float = 1f

    /** Portrait video: person/subject mask shared by the recorder (upright camera frame, row 0 = top). */
    @Volatile var mask: ByteArray? = null
    @Volatile var maskW: Int = 0
    @Volatile var maskH: Int = 0
    @Volatile var maskVersion: Int = 0

    /** Share of the picture at (or very near) white, measured on the camera frame; -1 = not measured. */
    @Volatile var clipFraction: Float = -1f

    /** Average brightness (0..1, display-referred) of the camera frame; -1 = not measured. Used by gentle auto exposure. */
    @Volatile var meanLuma: Float = -1f

    /** Saturation multiplier for the preview (video saturation setting). */
    @Volatile var saturation: Float = 1f

    /** Only measure clipping while highlight-weighted metering is on. */
    @Volatile var wantClipStats: Boolean = false
    /** Video enhance: ask for a small copy of the camera picture, before any grading. */
    @Volatile var wantSample: Boolean = false
    @Volatile var sample: IntArray? = null

    /** Portrait video + peaking: show which parts stay sharp (inside the mask) instead of plain edges. */
    @Volatile var portraitPeak: Boolean = false

    /** Vintage film look: grain strength and running-film artifacts (0 = off). Set with the selected look. */
    @Volatile var filmGrain: Float = 0f
    @Volatile var filmArt: Float = 0f

    /** PREVIEW button on: the preview shows exactly what is recorded / saved (the controller also keeps segmentation running). */
    @Volatile var exact: Boolean = false

    /** Portrait cut-out in the preview: blur strength 0..1 (0 = off), blur size 0..1, edge-matte mask style, background tone (sat, gain, contrast, lift). */
    @Volatile var pStrength: Float = 0f
    @Volatile var pBlur: Float = 0f
    @Volatile var pMatte: Boolean = false
    @Volatile var bgTone: FloatArray = floatArrayOf(1f, 1f, 1f, 0f)

    fun publishMask(m: ByteArray, w: Int, h: Int) {
        mask = m
        maskW = w
        maskH = h
        maskVersion++
    }

    fun clearMask() {
        mask = null
        maskVersion++
    }

    fun useLut(d: CineLut.Data?) {
        if (d !== lut) {
            lut = d
            lutVersion++
        }
    }
}

/**
 * Sits between the camera and the on-screen TextureView. The camera writes into [input]; every frame is
 * drawn by the GPU onto the TextureView's surface with the selected look (colour matrix + optional 3D LUT)
 * and, when asked, focus peaking (Sobel edge detection) and false colour. All of it is monitoring only:
 * the recorded file is produced by a separate path and never contains peaking or false colour.
 */
class PreviewRenderer(
    private val output: SurfaceTexture,
    /** Camera buffer size (what the camera writes). */
    private val bufW: Int,
    private val bufH: Int,
    private val grade: PreviewGrade,
    /**
     * Size of the picture drawn onto the TextureView. Camera buffers carry a 90 degree transform that is
     * applied while sampling, so the drawn picture is upright and its width/height are swapped.
     */
    private val outW: Int = bufW,
    private val outH: Int = bufH
) {
    private val thread = HandlerThread("preview-gl").apply { start() }
    private val handler = Handler(thread.looper)
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var texId = 0
    private var mirrorConfig: EGLConfig? = null
    private var mirrorEgl: EGLSurface = EGL14.EGL_NO_SURFACE
    private var mirrorFor: Surface? = null
    private var lutTex = 0
    private var uploadedLutVersion = -1
    private var lutN = 33
    private var program = 0
    private var uTex = 0
    private var uR = 0
    private var uG = 0
    private var uB = 0
    private var uA = 0
    private var uOffset = 0
    private var uLut = 0
    private var uLutOn = 0
    private var uLutN = 0
    private var uLutStrength = 0
    private var uPeak = 0
    private var uFalse = 0
    private var uTexel = 0
    private var uRedChroma = 0
    private var uMask = 0
    private var uPortraitPeak = 0
    private var uSat = 0
    private var uEvGain = 0
    private var uFilm = 0
    private var uRollLoc = 0
    private var uSkinLoc = 0
    private var uPurkLoc = 0
    private var uPStrengthLoc = 0
    private var uPMatteLoc = 0
    private var uPRadLoc = 0
    private var uBgTLoc = 0
    private var maskTex = 0
    private var blurFbo = 0
    private var blurTex = 0
    private var blurW = 2
    private var blurH = 2
    private var blurProgram = 0
    private var bP = 0
    private var bTexel = 0
    private var bRad = 0
    private var bTaps = 0
    private var uBlurLoc = 0
    private lateinit var blurVerts: FloatBuffer
    private var grabFbo = 0
    private var grabTex = 0
    private var grabW = 0
    private var grabH = 0
    private var lastGrabMs = 0L
    private var lastDrawTs = 0L
    private var grabBuf: ByteBuffer? = null
    private var uploadedMaskVersion = -1
    private var maskUploadBuf: ByteBuffer? = null
    private var statsFbo = 0
    private var statsTex = 0
    private var statsProgram = 0
    private var sP = 0
    private var statsOk = false
    private var frameCount = 0
    private lateinit var statsVerts: FloatBuffer
    private val statsBuf: ByteBuffer by lazy { ByteBuffer.allocateDirect(64 * 36 * 4).order(ByteOrder.nativeOrder()) }
    private var aPos = 0
    private var aTc = 0
    private var st: SurfaceTexture? = null
    private val tm = FloatArray(16)
    private lateinit var verts: FloatBuffer

    @Volatile
    private var released = false

    @Volatile
    var input: Surface? = null
        private set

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
            throw RuntimeException("Preview renderer: ${e.message}", e)
        }
    }

    private fun setup() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        if (!EGL14.eglInitialize(display, ver, 0, ver, 1)) throw IllegalStateException("EGL init failed")
        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            0x3142, 1, // EGL_RECORDABLE_ANDROID: lets the same context feed a video encoder
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, n, 0)
        val eglCfg = configs[0] ?: throw IllegalStateException("No EGL config")
        mirrorConfig = eglCfg
        context = EGL14.eglCreateContext(
            display, eglCfg, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
        eglSurface = EGL14.eglCreateWindowSurface(display, eglCfg, output, intArrayOf(EGL14.EGL_NONE), 0)
        if (eglSurface == EGL14.EGL_NO_SURFACE) throw IllegalStateException("Couldn't draw on the preview surface")
        EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)
        EGL14.eglSwapInterval(display, 0)

        val ids = IntArray(3)
        GLES20.glGenTextures(3, ids, 0)
        texId = ids[0]
        lutTex = ids[1]
        maskTex = ids[2]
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
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        // 1x1 placeholder so the sampler is always complete
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        val one = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
        one.put(byteArrayOf(0, 0, 0, -1)).position(0)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 1, 1, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, one)

        val vs = "uniform mat4 uTex;attribute vec4 aPos;attribute vec2 aTc;varying vec2 vTc;varying vec2 vUp;varying vec2 vCtr;" +
            "void main(){gl_Position=aPos;vUp=aTc;vTc=(uTex*vec4(aTc,0.0,1.0)).xy;vCtr=(uTex*vec4(0.5,0.5,0.0,1.0)).xy;}"
        val fs = "#extension GL_OES_EGL_image_external : require\n" +
            "precision highp float;varying vec2 vTc;varying vec2 vUp;varying vec2 vCtr;" +
            "uniform samplerExternalOES sTex;uniform sampler2D uLut;" +
            "uniform vec4 uR;uniform vec4 uG;uniform vec4 uB;uniform vec4 uA;uniform vec4 uOffset;" +
            "uniform float uLutOn;uniform float uLutN;uniform float uLutStrength;" +
            "uniform float uPeak;uniform float uFalse;uniform float uZebra;uniform vec2 uTexel;uniform float uRedChroma;" +
            "uniform sampler2D uMask;uniform float uPortraitPeak;uniform float uSat;uniform float uEvGain;uniform vec4 uFilm;" +
            "uniform float uPStrength;uniform float uPMatte;uniform float uPRad;uniform vec4 uBgT;" +
            FilmFx.GLSL +
            ToneFx.GLSL +
            "float luma(vec3 c){return dot(c,vec3(0.2126,0.7152,0.0722));}" +
            "vec3 lutSample(vec3 c){" +
            "float n=uLutN;float bz=c.b*(n-1.0);float b0=floor(bz);float b1=min(b0+1.0,n-1.0);float fb=bz-b0;" +
            "float y=(c.g*(n-1.0)+0.5)/n;float rx=c.r*(n-1.0)+0.5;" +
            "vec3 a=texture2D(uLut,vec2((b0*n+rx)/(n*n),y)).rgb;" +
            "vec3 b=texture2D(uLut,vec2((b1*n+rx)/(n*n),y)).rgb;" +
            "return mix(a,b,fb);}" +
            "vec3 bgTone(vec3 b){if(uBgT.x<0.999||uBgT.y<0.999){float l=dot(b,vec3(0.2126,0.7152,0.0722));b=mix(vec3(l),b,uBgT.x);b*=uBgT.y;b=(b-0.5)*uBgT.z+0.5;b=b*(1.0-uBgT.w)+uBgT.w;}return b;}" +
            "uniform sampler2D uBlur;"+
            "vec3 falseColor(float y){float p=y*100.0;" +
            "if(p<2.0)return vec3(0.482,0.122,0.635);" +
            "if(p<8.0)return vec3(0.082,0.396,0.753);" +
            "if(p>=38.0&&p<=48.0)return vec3(0.180,0.490,0.196);" +
            "if(p>=55.0&&p<=68.0)return vec3(0.957,0.561,0.694);" +
            "if(p>=90.0&&p<=97.0)return vec3(0.992,0.847,0.208);" +
            "if(p>97.0)return vec3(0.898,0.224,0.208);" +
            "return vec3(y);}" +
            "void main(){" +
            "vec4 c=texture2D(sTex,vTc);" +
            "if(uPStrength>0.01){float mk0=texture2D(uMask,vec2(vUp.x,1.0-vUp.y)).r;" +
            "float fg0=uPMatte>0.5?clamp((mk0-0.05)/0.90,0.0,1.0):smoothstep(0.36,0.64,mk0);" +
            "if(fg0<0.99){c.rgb=mix(c.rgb,mix(bgTone(texture2D(uBlur,vTc).rgb),c.rgb,fg0),uPStrength);}}" +
            "vec4 g=vec4(dot(uR,c),dot(uG,c),dot(uB,c),dot(uA,c))+uOffset;" +
            "vec3 rgb=max(g.rgb*uEvGain,vec3(0.0));" +
            "if(uRoll>0.5){rgb=rollOff(rgb);}rgb=hlc(rgb);" +
            "rgb=clamp(rgb,0.0,1.0);" +
            "if(uLutOn>0.5){vec3 lc=rgb;rgb=mix(rgb,lutSample(rgb),uLutStrength);if(uSkin>0.001){rgb=skinLock(lc,rgb,1.0);}}" +
            "if(abs(uSat-1.0)>0.001){float sl=luma(rgb);rgb=mix(vec3(sl),rgb,uSat);}" +
            "float rl=dot(rgb,vec3(0.2126,0.7152,0.0722));rgb.r=rl+(rgb.r-rl)*uRedChroma;" +
            "if(uPurk>0.5){rgb=purkinje(clamp(rgb,0.0,1.0));}" +
            "rgb=clamp(rgb,0.0,1.0);" +
            "rgb=filmFx(rgb,gl_FragCoord.xy,vUp);" +
            "vec3 outc=rgb;" +
            "if(uFalse>0.5){outc=falseColor(luma(rgb));}" +
            "if(uZebra>0.0&&luma(rgb)>=uZebra&&mod(gl_FragCoord.x+gl_FragCoord.y,14.0)<7.0){outc=vec3(0.0);}" +
            "else if(uPeak>0.0){" +
            "float l00=luma(texture2D(sTex,vTc+vec2(-uTexel.x,-uTexel.y)).rgb);" +
            "float l01=luma(texture2D(sTex,vTc+vec2(0.0,-uTexel.y)).rgb);" +
            "float l02=luma(texture2D(sTex,vTc+vec2(uTexel.x,-uTexel.y)).rgb);" +
            "float l10=luma(texture2D(sTex,vTc+vec2(-uTexel.x,0.0)).rgb);" +
            "float l12=luma(texture2D(sTex,vTc+vec2(uTexel.x,0.0)).rgb);" +
            "float l20=luma(texture2D(sTex,vTc+vec2(-uTexel.x,uTexel.y)).rgb);" +
            "float l21=luma(texture2D(sTex,vTc+vec2(0.0,uTexel.y)).rgb);" +
            "float l22=luma(texture2D(sTex,vTc+vec2(uTexel.x,uTexel.y)).rgb);" +
            "float gx=(l02+2.0*l12+l22)-(l00+2.0*l10+l20);" +
            "float gy=(l20+2.0*l21+l22)-(l00+2.0*l01+l02);" +
            "float mag=sqrt(gx*gx+gy*gy);" +
            "float m=1.0;if(uPortraitPeak>0.5){m=texture2D(uMask,vec2(vUp.x,1.0-vUp.y)).r;}" +
            "if(uPortraitPeak>0.5){" +
            // portrait video: sharp edges only where the picture stays unblurred, plus a line along the cut-out edge
            "if(mag>uPeak&&m>0.5){outc=mix(outc,vec3(${(Ui.TERTIARY shr 16 and 255) / 255f},${(Ui.TERTIARY shr 8 and 255) / 255f},${(Ui.TERTIARY and 255) / 255f}),0.92);}" +
            "float band=1.0-smoothstep(0.0,0.10,abs(m-0.5));" +
            "outc=mix(outc,vec3(1.0,0.85,0.2),0.85*band);" +
            "}else if(mag>uPeak){outc=mix(outc,vec3(${(Ui.TERTIARY shr 16 and 255) / 255f},${(Ui.TERTIARY shr 8 and 255) / 255f},${(Ui.TERTIARY and 255) / 255f}),0.92);}}" +
            "gl_FragColor=vec4(outc,1.0);}"
        program = link(compile(GLES20.GL_VERTEX_SHADER, vs), compile(GLES20.GL_FRAGMENT_SHADER, fs))
        uTex = GLES20.glGetUniformLocation(program, "uTex")
        uR = GLES20.glGetUniformLocation(program, "uR")
        uG = GLES20.glGetUniformLocation(program, "uG")
        uB = GLES20.glGetUniformLocation(program, "uB")
        uA = GLES20.glGetUniformLocation(program, "uA")
        uOffset = GLES20.glGetUniformLocation(program, "uOffset")
        uLut = GLES20.glGetUniformLocation(program, "uLut")
        uLutOn = GLES20.glGetUniformLocation(program, "uLutOn")
        uLutN = GLES20.glGetUniformLocation(program, "uLutN")
        uLutStrength = GLES20.glGetUniformLocation(program, "uLutStrength")
        uPeak = GLES20.glGetUniformLocation(program, "uPeak")
        uFalse = GLES20.glGetUniformLocation(program, "uFalse")
        uTexel = GLES20.glGetUniformLocation(program, "uTexel")
        uRedChroma = GLES20.glGetUniformLocation(program, "uRedChroma")
        uMask = GLES20.glGetUniformLocation(program, "uMask")
        uPortraitPeak = GLES20.glGetUniformLocation(program, "uPortraitPeak")
        uSat = GLES20.glGetUniformLocation(program, "uSat")
        uEvGain = GLES20.glGetUniformLocation(program, "uEvGain")
        uFilm = GLES20.glGetUniformLocation(program, "uFilm")
        uRollLoc = GLES20.glGetUniformLocation(program, "uRoll")
        uSkinLoc = GLES20.glGetUniformLocation(program, "uSkin")
        uPurkLoc = GLES20.glGetUniformLocation(program, "uPurk")
        uPStrengthLoc = GLES20.glGetUniformLocation(program, "uPStrength")
        uPMatteLoc = GLES20.glGetUniformLocation(program, "uPMatte")
        uPRadLoc = GLES20.glGetUniformLocation(program, "uPRad")
        uBlurLoc = GLES20.glGetUniformLocation(program, "uBlur")
        uBgTLoc = GLES20.glGetUniformLocation(program, "uBgT")
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        aTc = GLES20.glGetAttribLocation(program, "aTc")

        val q = floatArrayOf(
            -1f, -1f, 0f, 0f,
            1f, -1f, 1f, 0f,
            -1f, 1f, 0f, 1f,
            1f, 1f, 1f, 1f
        )
        verts = ByteBuffer.allocateDirect(q.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        verts.put(q).position(0)

        // Tiny 64x36 copy of the camera frame, read back a few times a second to measure clipped highlights.
        try {
            val fb = IntArray(1)
            val ft = IntArray(1)
            GLES20.glGenFramebuffers(1, fb, 0)
            GLES20.glGenTextures(1, ft, 0)
            statsFbo = fb[0]
            statsTex = ft[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, statsTex)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 64, 36, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, statsFbo)
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, statsTex, 0)
            val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            val svs = "attribute vec2 aP;varying vec2 vUv;void main(){gl_Position=vec4(aP,0.0,1.0);vUv=aP*0.5+0.5;}"
            val sfs = "#extension GL_OES_EGL_image_external : require\n" +
                "precision mediump float;varying vec2 vUv;uniform samplerExternalOES sTex;" +
                "void main(){gl_FragColor=vec4(texture2D(sTex,vUv).rgb,1.0);}"
            statsProgram = link(compile(GLES20.GL_VERTEX_SHADER, svs), compile(GLES20.GL_FRAGMENT_SHADER, sfs))
            sP = GLES20.glGetAttribLocation(statsProgram, "aP")
            val sq = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
            statsVerts = ByteBuffer.allocateDirect(sq.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            statsVerts.put(sq).position(0)
            statsOk = status == GLES20.GL_FRAMEBUFFER_COMPLETE
        } catch (_: Throwable) {
            statsOk = false
        }

        // Half-resolution blurred copy for the portrait background (computed once per frame instead of 12 taps per pixel).
        try {
            val div = if (bufH >= 1600) 4 else 2
            blurW = maxOf(2, (bufW / div) / 2 * 2)
            blurH = maxOf(2, (bufH / div) / 2 * 2)
            val tg = GlUtil.createTarget(blurW, blurH)
            if (tg != null) {
                blurFbo = tg[0]; blurTex = tg[1]
                blurProgram = link(compile(GLES20.GL_VERTEX_SHADER, GlUtil.BLUR_VS), compile(GLES20.GL_FRAGMENT_SHADER, GlUtil.BLUR_FS))
                bP = GLES20.glGetAttribLocation(blurProgram, "aP")
                bTexel = GLES20.glGetUniformLocation(blurProgram, "uTexel")
                bRad = GLES20.glGetUniformLocation(blurProgram, "uRad")
                bTaps = GLES20.glGetUniformLocation(blurProgram, "uTaps")
                val bq = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
                blurVerts = ByteBuffer.allocateDirect(bq.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                blurVerts.put(bq).position(0)
            }
        } catch (_: Throwable) {
            blurFbo = 0
        }

        val t = SurfaceTexture(texId)
        t.setDefaultBufferSize(bufW, bufH)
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

    private fun uploadLut(d: CineLut.Data?) {
        if (d == null) return
        val w = d.n * d.n
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex)
        GlUtil.uploadLutTexture(d)
        lutN = d.n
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
            EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)
            t.updateTexImage()
            // Preview is capped (default 30 fps): a 60 fps camera feed otherwise doubles the preview GPU work and heat.
            val ts = t.timestamp
            val cap = grade.maxFps
            if (cap > 0 && lastDrawTs != 0L && ts - lastDrawTs in 0 until (800_000_000L / cap)) return
            lastDrawTs = ts
            t.getTransformMatrix(tm)
            val version = grade.lutVersion
            val lut = grade.lut
            if (version != uploadedLutVersion) {
                uploadLut(lut)
                uploadedLutVersion = version
            }
            val clean = grade.clean
            val maskBytes = grade.mask
            if (grade.maskVersion != uploadedMaskVersion) {
                uploadedMaskVersion = grade.maskVersion
                if (maskBytes != null && grade.maskW > 0 && grade.maskH > 0) {
                    var mb = maskUploadBuf
                    if (mb == null || mb.capacity() < maskBytes.size) {
                        mb = ByteBuffer.allocateDirect(maskBytes.size).order(ByteOrder.nativeOrder())
                        maskUploadBuf = mb
                    }
                    mb!!.clear()
                    mb.put(maskBytes).position(0)
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex)
                    GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
                    GLES20.glTexImage2D(
                        GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, grade.maskW, grade.maskH, 0,
                        GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, mb
                    )
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                }
            }
            val pOn0 = !clean && grade.exact && maskBytes != null && grade.pStrength > 0.01f
            if (pOn0 && blurFbo != 0) blurPass()
            // The TextureView resizes its surface when the preview is laid out, so draw into the surface's
            // current size (not the size it had at creation) or the picture ends up in one corner.
            val sw = IntArray(1)
            val sh = IntArray(1)
            EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_WIDTH, sw, 0)
            EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_HEIGHT, sh, 0)
            // The TextureView resets its surface's default size to the view size whenever it is laid out, which
            // shrinks the picture into a corner. Put the size back; the viewport follows the real size.
            if (sw[0] != outW || sh[0] != outH) {
                try {
                    output.setDefaultBufferSize(outW, outH)
                } catch (_: Throwable) {
                }
            }
            GLES20.glViewport(0, 0, if (sw[0] > 0) sw[0] else outW, if (sh[0] > 0) sh[0] else outH)
            grade.srcW = outW; grade.srcH = outH
            GLES20.glUseProgram(program)
            val m = grade.matrix
            if (!clean && m.size >= 20) {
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
            GLES20.glUniform1f(uRedChroma, if (clean) 1f else grade.redChroma)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uVig"), if (clean || grade.lut == null) 0f else FilmFx.vignette())
            GLES20.glUniform4f(uFilm, if (clean) 0f else grade.filmGrain, (System.nanoTime() / 1_000_000L % 3_600_000L) / 1000f,
                if (clean) 0f else grade.filmArt, maxOf(1f, 1.7f * outH / 1080f))
            GLES20.glUniform1f(uRollLoc, if (clean || grade.lut?.pure == true) 0f else ToneFx.roll().toFloat())
            GLES20.glUniform1f(uSkinLoc, if (clean || grade.lut?.pure == true) 0f else ToneFx.skinAmount())
            GLES20.glUniform1f(uPurkLoc, if (clean) 0f else ToneFx.purk().toFloat())
            GLES20.glUniform1f(uSat, if (clean) 1f else grade.saturation)
            GLES20.glUniform1f(uEvGain, if (clean) 1f else Perf.evGain * Perf.gentleGain)
            GLES20.glUniform1f(uLutOn, if (!clean && lut != null) 1f else 0f)
            GLES20.glUniform1f(uLutN, lutN.toFloat())
            GLES20.glUniform1f(uLutStrength, grade.lutStrength.coerceIn(0f, 1f))
            val th = when (grade.peak) {
                1 -> 0.85f
                2 -> 0.50f
                3 -> 0.28f
                else -> 0f
            }
            GLES20.glUniform1f(uPeak, if (clean) 0f else th)
            GLES20.glUniform1f(uFalse, if (!clean && grade.falseColor) 1f else 0f)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uHlc"), ToneFx.hlc)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uZebra"), if (!clean) grade.zebra else 0f)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glUniform1i(uMask, 2)
            GLES20.glUniform1f(uPortraitPeak, if (!clean && grade.portraitPeak && maskBytes != null) 1f else 0f)
            val pOn = !clean && grade.exact && maskBytes != null && grade.pStrength > 0.01f
            GLES20.glUniform1f(uPStrengthLoc, if (pOn) grade.pStrength.coerceIn(0f, 1f) else 0f)
            GLES20.glUniform1f(uPMatteLoc, if (grade.pMatte) 1f else 0f)
            GLES20.glUniform1f(uPRadLoc, (1f + 12f * grade.pBlur.coerceIn(0f, 1f)) * (bufH / 1080f))
            val bt = grade.bgTone
            GLES20.glUniform4f(uBgTLoc, bt[0], bt[1], bt[2], bt[3])
            GLES20.glUniform2f(uTexel, 1f / bufW.coerceAtLeast(1), 1f / bufH.coerceAtLeast(1))
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glUniform1i(uLut, 1)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE3)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, if (blurFbo != 0) blurTex else 0)
            GLES20.glUniform1i(uBlurLoc, 3)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glUniformMatrix4fv(uTex, 1, false, tm, 0)
            verts.position(0)
            GLES20.glEnableVertexAttribArray(aPos)
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, verts)
            verts.position(2)
            GLES20.glEnableVertexAttribArray(aTc)
            GLES20.glVertexAttribPointer(aTc, 2, GLES20.GL_FLOAT, false, 16, verts)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            drawMirror(ts)
            grabPass(if (sw[0] > 0) sw[0] else outW, if (sh[0] > 0) sh[0] else outH)
            if (statsOk && (grade.wantClipStats || grade.wantSample)) {
                if (++frameCount % 8 == 0) clipStats()
            } else if (grade.clipFraction >= 0f || grade.meanLuma >= 0f) {
                grade.clipFraction = -1f
                grade.meanLuma = -1f
            }
            EGL14.eglSwapBuffers(display, eglSurface)
        } catch (_: Throwable) {
        }
    }

    private fun dropMirror() {
        if (mirrorEgl != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, mirrorEgl)
        mirrorEgl = EGL14.EGL_NO_SURFACE
        mirrorFor = null
    }

    /** Draws the same picture into the encoder; program, uniforms and vertices are still bound. */
    private fun drawMirror(ts: Long) {
        val target = grade.mirror
        if (target !== mirrorFor) {
            dropMirror()
            val cfg = mirrorConfig
            if (target != null && target.isValid && cfg != null) {
                mirrorEgl = EGL14.eglCreateWindowSurface(display, cfg, target, intArrayOf(EGL14.EGL_NONE), 0)
                if (mirrorEgl != EGL14.EGL_NO_SURFACE) mirrorFor = target
            }
        }
        if (mirrorEgl == EGL14.EGL_NO_SURFACE || !grade.mirrorGate()) return
        val vp = IntArray(4)
        GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, vp, 0)
        if (EGL14.eglMakeCurrent(display, mirrorEgl, mirrorEgl, context)) {
            GLES20.glViewport(0, 0, grade.mirrorW, grade.mirrorH)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            android.opengl.EGLExt.eglPresentationTimeANDROID(display, mirrorEgl, ts)
            EGL14.eglSwapBuffers(display, mirrorEgl)
        }
        EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)
        GLES20.glViewport(vp[0], vp[1], vp[2], vp[3])
    }

    /** Half-resolution blurred camera frame for the portrait background (same pre-pass the recorder uses). */
    private fun blurPass() {
        try {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, blurFbo)
            GLES20.glViewport(0, 0, blurW, blurH)
            GLES20.glUseProgram(blurProgram)
            GLES20.glUniform2f(bTexel, 1f / bufW.coerceAtLeast(1), 1f / bufH.coerceAtLeast(1))
            val amt = grade.pBlur.coerceIn(0f, 1f)
            GLES20.glUniform1f(bRad, (1f + 12f * amt) * (bufH / 1080f))
            GLES20.glUniform1f(bTaps, if (amt <= 0.25f) 6f else if (amt <= 0.5f) 8f else 12f)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
            blurVerts.position(0)
            GLES20.glEnableVertexAttribArray(bP)
            GLES20.glVertexAttribPointer(bP, 2, GLES20.GL_FLOAT, false, 8, blurVerts)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        } finally {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glUseProgram(program)
        }
    }

    /** Shared small readback for eye tracker / histogram / peaking / false colour / smart focus (see [PreviewGrab]). */
    private fun grabPass(vw: Int, vh: Int) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (!PreviewGrab.wanted(now)) return
        val w = PreviewGrab.wantW.coerceIn(32, PreviewGrab.MAX_W)
        val h = (w.toLong() * outH / outW.coerceAtLeast(1)).toInt().coerceAtLeast(2)
        if (now - lastGrabMs < (if (w * h > 300_000) 100L else 60L)) return
        lastGrabMs = now
        try {
            if (grabFbo == 0 || w != grabW || h != grabH) {
                if (grabFbo != 0) {
                    GLES20.glDeleteFramebuffers(1, intArrayOf(grabFbo), 0)
                    GLES20.glDeleteTextures(1, intArrayOf(grabTex), 0)
                    grabFbo = 0
                }
                val tg = GlUtil.createTarget(w, h, false) ?: return
                grabFbo = tg[0]; grabTex = tg[1]; grabW = w; grabH = h
                grabBuf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
            }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, grabFbo)
            GLES20.glViewport(0, 0, w, h)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4) // same program + uniforms as the picture on screen
            val buf = grabBuf ?: return
            buf.clear()
            GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
            PreviewGrab.publish(buf, w, h)
        } catch (_: Throwable) {
        } finally {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glViewport(0, 0, vw, vh)
        }
    }

    /** Measure the share of pixels at white on a 64x36 copy of the camera frame (before any look or overlay). */
    private fun clipStats() {
        try {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, statsFbo)
            GLES20.glViewport(0, 0, 64, 36)
            GLES20.glUseProgram(statsProgram)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
            statsVerts.position(0)
            GLES20.glEnableVertexAttribArray(sP)
            GLES20.glVertexAttribPointer(sP, 2, GLES20.GL_FLOAT, false, 8, statsVerts)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            statsBuf.clear()
            GLES20.glReadPixels(0, 0, 64, 36, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, statsBuf)
            var clipped = 0
            var lumaSum = 0
            for (i in 0 until 64 * 36) {
                val r = statsBuf.get(i * 4).toInt() and 0xFF
                val g = statsBuf.get(i * 4 + 1).toInt() and 0xFF
                val b = statsBuf.get(i * 4 + 2).toInt() and 0xFF
                if (maxOf(r, maxOf(g, b)) >= 250) clipped++
                lumaSum += (r * 54 + g * 183 + b * 19) shr 8
            }
            if (grade.wantSample) grade.sample = IntArray(64 * 36) {
                (0xFF shl 24) or ((statsBuf.get(it * 4).toInt() and 0xFF) shl 16) or
                    ((statsBuf.get(it * 4 + 1).toInt() and 0xFF) shl 8) or (statsBuf.get(it * 4 + 2).toInt() and 0xFF)
            }
            grade.clipFraction = clipped / (64f * 36f)
            grade.meanLuma = lumaSum / (64f * 36f * 255f)
        } catch (_: Throwable) {
        } finally {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        }
    }

    fun release() {
        if (released) return
        released = true
        val latch = CountDownLatch(1)
        handler.post {
            try {
                dropMirror()
                st?.setOnFrameAvailableListener(null)
                input?.release()
                st?.release()
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, eglSurface)
                    if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                    // The EGL display is shared with the recorder's renderer, so it is not terminated here.
                    EGL14.eglReleaseThread()
                }
            } catch (_: Throwable) {
            }
            latch.countDown()
        }
        latch.await(1500, TimeUnit.MILLISECONDS)
        thread.quitSafely()
    }
}
