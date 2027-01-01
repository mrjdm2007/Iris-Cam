package com.example.videocam

import android.graphics.Bitmap
import android.graphics.Color
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.GLES30
import android.util.Half
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLUtils
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Off-screen GLES2 renderer for still-photo pixel effects.
 *
 * ML Kit segmentation and JPEG encoding remain on the CPU. Full-resolution
 * compositing and background grading run in a GPU fragment shader. This class
 * is only called by the still-photo pipeline; video rendering is untouched.
 */
internal object PhotoGpuProcessor {
    private const val VERTEX_SHADER = """
        attribute vec2 aPosition;
        attribute vec2 aTexCoord;
        attribute vec4 aPointColor;
        attribute float aPointSize;
        varying vec2 vTexCoord;
        varying vec4 vPointColor;
        void main() {
            gl_Position = vec4(aPosition, 0.0, 1.0);
            vTexCoord = aTexCoord;
            vPointColor = aPointColor;
            gl_PointSize = aPointSize;
        }
    """

    private const val FRAGMENT_SHADER = """
        precision highp float;
        precision highp sampler2D;
        varying vec2 vTexCoord;
        uniform sampler2D uSource;
        uniform sampler2D uMask;
        uniform sampler2D uBlur;
        uniform int uMode;
        uniform float uHue;
        uniform float uSaturation;
        uniform float uWarmth;
        uniform vec4 uM0;
        uniform vec4 uM1;
        uniform vec4 uM2;
        uniform vec4 uM3;
        uniform vec4 uOffset;
        uniform vec2 uTexel;
        uniform float uRadius;
        uniform float uDenoise;
        uniform float uSharpen;
        uniform int uPointPass;
        uniform int uBokehShape;
        uniform float uBokehGlow;
        uniform int uUseMask;
        uniform int uRefined;
        uniform float uDither;


        vec3 rgbToHsv(vec3 c) {
            vec4 K = vec4(0.0, -1.0 / 3.0, 2.0 / 3.0, -1.0);
            vec4 p = mix(vec4(c.bg, K.wz), vec4(c.gb, K.xy), step(c.b, c.g));
            vec4 q = mix(vec4(p.xyw, c.r), vec4(c.r, p.yzx), step(p.x, c.r));
            float d = q.x - min(q.w, q.y);
            float e = 1.0e-10;
            return vec3(abs(q.z + (q.w - q.y) / (6.0 * d + e)), d / (q.x + e), q.x);
        }
        vec3 hsvToRgb(vec3 c) {
            vec3 p = abs(fract(c.xxx + vec3(0.0, 2.0 / 3.0, 1.0 / 3.0)) * 6.0 - 3.0);
            return c.z * mix(vec3(1.0), clamp(p - 1.0, 0.0, 1.0), c.y);
        }
        float fgOf(float c) {
            // refined (hair) mattes are already shaped: used as they are, so thin low-alpha strands survive
            if (uRefined == 1) return clamp(c, 0.0, 1.0);
            float t = clamp((c - 0.16) / 0.68, 0.0, 1.0);
            return t * t * (3.0 - 2.0 * t);
        }
        void main() {
            vec4 original = texture2D(uSource, vTexCoord);
            if (uPointPass == 1) {
                vec2 p = (gl_PointCoord - vec2(0.5)) * 2.0;
                float radial;
                if (uBokehShape == 1) {
                    radial = length(vec2(p.x * 0.78, p.y * 1.22));
                } else if (uBokehShape == 2) {
                    vec2 ap = abs(p);
                    radial = max(ap.x, ap.y) + 0.4142 * min(ap.x, ap.y);
                } else if (uBokehShape == 3) {
                    radial = length(p) / (0.82 + 0.16 * cos(atan(p.y, p.x) * 8.0));
                } else {
                    radial = length(p);
                }
                float inner = 1.0 / (1.0 + uBokehGlow * 0.75);
                float core = 1.0 - smoothstep(inner * 0.72, inner, radial);
                float halo = exp(-radial * radial * 5.0) * uBokehGlow * 0.22;
                float alpha = max(core * vPointColor.a, halo * vPointColor.a * 1.8);
                if (alpha < 0.003) discard;
                gl_FragColor = vec4(vPointColor.rgb, alpha);
            } else if (uMode == 10) {
                vec3 tc = original.rgb;
                if (uRadius > 0.0) {
                    vec2 dc2 = vTexCoord - vec2(0.5);
                    vec2 fo2 = dc2 * (uRadius * dot(dc2, dc2) * 2.0);
                    tc.r = texture2D(uSource, vTexCoord + fo2).r;
                    tc.b = texture2D(uSource, vTexCoord - fo2).b;
                }
                if (uDenoise > 0.5) {
                    float ty = dot(tc, vec3(0.2126, 0.7152, 0.0722));
                    float tw = 1.0 - smoothstep(0.08, 0.28, ty);
                    if (tw > 0.001) {
                        float trr = uDenoise < 1.5 ? 0.09 : (uDenoise < 2.5 ? 0.14 : 0.20);
                        float tbb = uDenoise < 1.5 ? 0.05 : (uDenoise < 2.5 ? 0.08 : 0.12);
                        float tss = uDenoise < 1.5 ? 0.12 : (uDenoise < 2.5 ? 0.20 : 0.28);
                        tc.r *= 1.0 - trr * tw; tc.b *= 1.0 + tbb * tw; tc.g *= 1.0 + tbb * 0.4 * tw;
                        float ty2 = dot(tc, vec3(0.2126, 0.7152, 0.0722));
                        tc = mix(vec3(ty2), tc, 1.0 - tss * tw);
                    }
                }
                gl_FragColor = vec4(tc, original.a);
            } else if (uMode == 9) {
                vec3 pc = original.rgb;
                float py = dot(pc, vec3(0.2126, 0.7152, 0.0722));
                float pw = 1.0 - smoothstep(0.08, 0.28, py);
                if (pw > 0.001) {
                    float prr = uRadius < 1.5 ? 0.09 : (uRadius < 2.5 ? 0.14 : 0.20);
                    float pbb = uRadius < 1.5 ? 0.05 : (uRadius < 2.5 ? 0.08 : 0.12);
                    float pss = uRadius < 1.5 ? 0.12 : (uRadius < 2.5 ? 0.20 : 0.28);
                    pc.r *= 1.0 - prr * pw; pc.b *= 1.0 + pbb * pw; pc.g *= 1.0 + pbb * 0.4 * pw;
                    float py2 = dot(pc, vec3(0.2126, 0.7152, 0.0722));
                    pc = mix(vec3(py2), pc, 1.0 - pss * pw);
                }
                gl_FragColor = vec4(pc, original.a);
            } else if (uMode == 7) {
                vec2 dc = vTexCoord - vec2(0.5);
                vec2 fo = dc * (uRadius * dot(dc, dc) * 2.0);
                gl_FragColor = vec4(texture2D(uSource, vTexCoord + fo).r, original.g, texture2D(uSource, vTexCoord - fo).b, original.a);
            } else if (uMode == 8) {
                vec3 rc = original.rgb;
                float rl = dot(rc, vec3(0.2126, 0.7152, 0.0722));
                float rn = rl;
                float kn = uRadius < 1.5 ? 0.68 : 0.56;
                float ra = uRadius < 1.5 ? 0.10 : 0.20;
                if (rl > kn) {
                    float rx = (rl - kn) / (1.0 - kn);
                    rn = kn + (1.0 - kn) * rx / (1.0 + ra * rx);
                }
                if (uRadius > 1.5 && rl < 0.1) { rn = rl * (0.88 + 0.12 * smoothstep(0.0, 0.1, rl)); }
                vec3 ro = rc * (rn / max(rl, 0.0001));
                ro = mix(vec3(rn), ro, 1.0 - 0.25 * smoothstep(0.8, 1.0, rn));
                float rm = max(ro.r, max(ro.g, ro.b));
                if (rm > 1.0 && rm > rn) { ro = vec3(rn) + (ro - vec3(rn)) * ((1.0 - min(rn, 1.0)) / (rm - rn)); }
                gl_FragColor = vec4(ro, original.a);
            } else if (uMode == 11) {
                // chroma-only bilateral: Cb/Cr smoothed along edges, luminance untouched (uDenoise = strength 0..1)
                float yc = dot(original.rgb, vec3(0.299, 0.587, 0.114));
                vec2 dc = vec2(original.b - yc, original.r - yc);
                vec2 dsum = dc;
                float dws = 1.0;
                for (int j = 0; j < 2; j++) {
                    float rad = 2.5 * (1.0 + float(j));
                    for (int i = 0; i < 8; i++) {
                        float ang = float(i) * 0.7853982;
                        vec3 q = texture2D(uSource, vTexCoord + vec2(cos(ang), sin(ang)) * uTexel * rad).rgb;
                        float yq = dot(q, vec3(0.299, 0.587, 0.114));
                        vec2 dq = vec2(q.b - yq, q.r - yq);
                        float dl = yq - yc;
                        vec2 dd = dq - dc;
                        float wq = exp(dl * dl * -78.0 + dot(dd, dd) * -312.0) * (j == 0 ? 1.0 : 0.6);
                        dsum += wq * dq;
                        dws += wq;
                    }
                }
                vec2 f = mix(dc, dsum / dws, clamp(uDenoise, 0.0, 1.0));
                gl_FragColor = vec4(yc + f.y, yc - (0.299 * f.y + 0.114 * f.x) / 0.587, yc + f.x, original.a);
            } else if (uMode == 6) {
                gl_FragColor = original;
            } else {
                float foreground = fgOf(texture2D(uMask, vTexCoord).r);
                if (uMode == 0) {
                vec3 softened = texture2D(uBlur, vTexCoord).rgb;
                gl_FragColor = vec4(mix(softened, original.rgb, foreground), original.a);
            } else if (uMode == 1) {
                vec3 hsv = rgbToHsv(original.rgb);
                hsv.x = fract(hsv.x + uHue);
                hsv.y = clamp(hsv.y * uSaturation, 0.0, 1.0);
                vec3 shifted = hsvToRgb(hsv);
                shifted.r = clamp(shifted.r + uWarmth, 0.0, 1.0);
                shifted.b = clamp(shifted.b - uWarmth, 0.0, 1.0);
                gl_FragColor = vec4(mix(shifted, original.rgb, foreground), original.a);
            } else if (uMode == 2) {
                vec4 over = texture2D(uBlur, vTexCoord);
                gl_FragColor = vec4(over.rgb + original.rgb * (1.0 - over.a), original.a);
            } else if (uMode == 4) {
                vec4 sum = vec4(0.0);
                float total = 0.0;
                float centerLuma = dot(original.rgb, vec3(0.299, 0.587, 0.114));
                for (int y = -2; y <= 2; y++) {
                    for (int x = -2; x <= 2; x++) {
                        float wx = (x == 0) ? 6.0 : ((x == -1 || x == 1) ? 4.0 : 1.0);
                        float wy = (y == 0) ? 6.0 : ((y == -1 || y == 1) ? 4.0 : 1.0);
                        vec4 sampleColor = texture2D(uSource, vTexCoord + vec2(float(x), float(y)) * uTexel);
                        float sampleLuma = dot(sampleColor.rgb, vec3(0.299, 0.587, 0.114));
                        float edgeWeight = uDenoise > 0.0 ? exp(-abs(sampleLuma - centerLuma) * 12.0) : 1.0;
                        float weight = wx * wy * mix(1.0, edgeWeight, uDenoise);
                        sum += sampleColor * weight;
                        total += weight;
                    }
                }
                vec4 softened = sum / max(total, 0.0001);
                vec3 denoised = mix(original.rgb, softened.rgb, uDenoise);
                vec3 sharpened = denoised + (original.rgb - softened.rgb) * uSharpen;
                gl_FragColor = vec4(clamp(sharpened, 0.0, 1.0), original.a);
            } else if (uMode == 5) {
                // foreground-aware disc blur: 48 golden-angle taps, Gaussian weights, subject pixels excluded when a mask is given
                vec3 bsA = vec3(0.0); float btA = 0.0;
                vec3 bsB = vec3(0.0); float btB = 0.0;
                float bRad = 2.5 * uRadius;
                for (int bi = 0; bi < 48; bi++) {
                    float bq = (float(bi) + 0.5) / 48.0;
                    float bang = float(bi) * 2.3999632;
                    vec2 bTc = vTexCoord + vec2(cos(bang), sin(bang)) * sqrt(bq) * bRad * uTexel;
                    vec3 bCol = texture2D(uSource, bTc).rgb;
                    float bwg = exp(-3.125 * bq);
                    bsA += bCol * bwg; btA += bwg;
                    if (uUseMask == 1) {
                        float bbw = 1.0 - fgOf(texture2D(uMask, bTc).r);
                        bsB += bCol * bwg * bbw; btB += bwg * bbw;
                    }
                }
                vec3 bPlain = bsA / btA;
                if (uUseMask == 1) {
                    gl_FragColor = vec4(mix(bPlain, bsB / max(btB, 0.0001), smoothstep(0.0, 0.15, btB / btA)), original.a);
                } else {
                    gl_FragColor = vec4(bPlain, original.a);
                }
            } else {
                vec4 c = original;
                vec4 graded = vec4(dot(uM0, c), dot(uM1, c), dot(uM2, c), dot(uM3, c)) + uOffset;
                float dn = fract(sin(dot(gl_FragCoord.xy, vec2(12.9898, 78.233))) * 43758.5453)
                         + fract(sin(dot(gl_FragCoord.xy + 17.0, vec2(39.3468, 11.135))) * 24634.6345) - 1.0;
                graded.rgb += dn * uDither; // triangular dither: stops banding in smooth gradients
                gl_FragColor = clamp(graded, 0.0, 1.0);
                }
            }
        }
    """

    private val quad = floatArrayOf(
        -1f, -1f, 0f, 0f,
         1f, -1f, 1f, 0f,
        -1f,  1f, 0f, 1f,
         1f,  1f, 1f, 1f
    )

    /** [hiMask] = native-resolution 8-bit alpha (then [maskWidth] x [maskHeight] is its size and [mask] is ignored). */
    fun blendPortrait(source: Bitmap, blurred: Bitmap, mask: FloatArray, maskWidth: Int, maskHeight: Int, refined: Boolean = false, hiMask: ByteArray? = null): Bitmap? =
        render(source, blurred, mask, maskWidth, maskHeight, 0, 0f, 1f, 0f, refined = refined, hiMask = hiMask)

    fun shiftBackground(
        source: Bitmap,
        mask: FloatArray,
        maskWidth: Int,
        maskHeight: Int,
        hueDegrees: Int,
        saturationPercent: Int,
        temperature: Int,
        refined: Boolean = false
    ): Bitmap? = render(
        source, null, mask, maskWidth, maskHeight, 1,
        hueDegrees.coerceIn(-180, 180) / 360f,
        saturationPercent.coerceIn(0, 200) / 100f,
        temperature.coerceIn(-100, 100) * 0.22f / 255f,
        refined = refined
    )

    fun compositeOverlay(source: Bitmap, overlay: Bitmap): Bitmap? =
        render(source, overlay, FloatArray(1), 1, 1, 2, 0f, 1f, 0f)

    fun applyColorMatrix(source: Bitmap, values: FloatArray): Bitmap? {
        if (values.size < 20) return null
        return render(source, null, FloatArray(1), 1, 1, 3, 0f, 1f, 0f, values)
    }

    /** Vintage-glass lateral colour fringing, growing toward the corners (amount = fringe at the corners, ~0.004..0.008). */
    fun chromaticFringe(source: Bitmap, amount: Float): Bitmap? {
        if (source.isRecycled || amount <= 0f) return null
        return render(source, null, FloatArray(1), 1, 1, 7, 0f, 1f, 0f, radiusPixels = amount)
    }

    /** Chromatic fringe (amount 0 = off) and Purkinje shift (level 0 = off) in a single pass. */
    fun toneFinish(source: Bitmap, caAmount: Float, purkLevel: Int): Bitmap? {
        if (source.isRecycled || (caAmount <= 0f && purkLevel <= 0)) return null
        return render(source, null, FloatArray(1), 1, 1, 10, 0f, 1f, 0f, radiusPixels = caAmount, denoiseStrength = purkLevel.toFloat())
    }

    /** Purkinje shift (mesopic low-light colour shift), level 1..3. */
    fun purkinjeShift(source: Bitmap, level: Int): Bitmap? {
        if (source.isRecycled || level <= 0) return null
        return render(source, null, FloatArray(1), 1, 1, 9, 0f, 1f, 0f, radiusPixels = level.toFloat())
    }

    /** Chroma-only bilateral denoise (Cb/Cr), luminance untouched. [strength] 0..1. */
    fun chromaDenoise(source: Bitmap, strength: Float): Bitmap? {
        if (source.isRecycled || strength <= 0f) return null
        return render(source, null, FloatArray(1), 1, 1, 11, 0f, 1f, 0f, denoiseStrength = strength.coerceIn(0f, 1f))
    }

    /** Highlight roll-off before a non-LUT look (level 1 = soft knee, 2 = filmic). */
    fun highlightRollOff(source: Bitmap, level: Int): Bitmap? {
        if (source.isRecycled || level <= 0) return null
        return render(source, null, FloatArray(1), 1, 1, 8, 0f, 1f, 0f, radiusPixels = level.toFloat())
    }

    /** Full-resolution GPU portrait defocus. */
    fun gaussianBlur(source: Bitmap, radiusPixels: Float, mask: FloatArray? = null, maskWidth: Int = 0, maskHeight: Int = 0, refined: Boolean = false, hiMask: ByteArray? = null): Bitmap? {
        if (source.isRecycled || radiusPixels <= 0f) return null
        val radius = radiusPixels.coerceIn(0.5f, 320f)
        // wide blurs run on a halved copy (2x2 averages), so the 48 taps stay dense and the pass is far cheaper;
        // the caller's blend samples the result bilinearly, so it need not be full size
        var k = 1
        while (radius / k > 4f && k < 32) k *= 2
        var cur = source
        var f = k
        while (f > 1) {
            val nx = Bitmap.createScaledBitmap(cur, maxOf(1, cur.width / 2), maxOf(1, cur.height / 2), true)
            if (cur !== source) cur.recycle()
            cur = nx
            f /= 2
        }
        val useHi = hiMask != null && maskWidth > 0 && maskHeight > 0 && hiMask.size >= maskWidth * maskHeight
        val useMask = useHi || (mask != null && maskWidth > 0 && maskHeight > 0 && mask.size >= maskWidth * maskHeight)
        val out = render(cur, null, if (useMask && mask != null) mask else FloatArray(1), if (useMask) maskWidth else 1, if (useMask) maskHeight else 1,
            5, 0f, 1f, 0f, radiusPixels = radius / k, useMask = useMask, refined = refined, hiMask = if (useHi) hiMask else null)
        if (cur !== source) cur.recycle()
        return out
    }

    /** Edge-aware GPU smoothing with restrained detail recovery. */
    fun enhanceDetails(source: Bitmap, denoise: Float = 0.08f, sharpen: Float = 0.12f): Bitmap? {
        if (source.isRecycled) return null
        return render(source, null, FloatArray(1), 1, 1, 4, 0f, 1f, 0f,
            denoiseStrength = denoise.coerceIn(0f, 0.45f),
            sharpenStrength = sharpen.coerceIn(0f, 0.6f))
    }

    /** Draw bokeh point sprites and their glow directly into the photo framebuffer. */
    fun renderBokeh(source: Bitmap, points: FloatArray, shape: Int, glow: Float): Bitmap? {
        if (source.isRecycled || points.isEmpty() || points.size % 7 != 0) return null
        return render(source, null, FloatArray(1), 1, 1, 6, 0f, 1f, 0f,
            pointData = points, bokehShape = shape.coerceIn(0, 3),
            bokehGlow = glow.coerceIn(0f, 1f))
    }

    private fun render(
        source: Bitmap,
        blurred: Bitmap?,
        mask: FloatArray,
        maskWidth: Int,
        maskHeight: Int,
        mode: Int,
        hue: Float,
        saturation: Float,
        warmth: Float,
        matrixValues: FloatArray? = null,
        radiusPixels: Float = 1f,
        denoiseStrength: Float = 0f,
        sharpenStrength: Float = 0f,
        pointData: FloatArray? = null,
        bokehShape: Int = 0,
        bokehGlow: Float = 0f,
        useMask: Boolean = false,
        refined: Boolean = false,
        hiMask: ByteArray? = null
    ): Bitmap? = synchronized(this) {
        renderLocked(source, blurred, mask, maskWidth, maskHeight, mode, hue, saturation, warmth, matrixValues, radiusPixels, denoiseStrength, sharpenStrength, pointData, bokehShape, bokehGlow, useMask, refined, hiMask)
    }

    private fun renderLocked(
        source: Bitmap,
        blurred: Bitmap?,
        mask: FloatArray,
        maskWidth: Int,
        maskHeight: Int,
        mode: Int,
        hue: Float,
        saturation: Float,
        warmth: Float,
        matrixValues: FloatArray?,
        radiusPixels: Float,
        denoiseStrength: Float,
        sharpenStrength: Float,
        pointData: FloatArray?,
        bokehShape: Int,
        bokehGlow: Float,
        useMask: Boolean,
        refined: Boolean,
        hiMask: ByteArray?
    ): Bitmap? {
        // overlay / blurred layers are sampled by normalised coordinates, so they may be smaller than the source
        if (source.isRecycled ||
            (mode == 0 && (blurred == null || blurred.isRecycled)) ||
            (mode == 2 && (blurred == null || blurred.isRecycled)) ||
            (mode == 3 && (matrixValues == null || matrixValues.size < 20)) ||
            ((mode <= 1 || useMask) && (maskWidth < 1 || maskHeight < 1 || (hiMask == null && mask.size < maskWidth * maskHeight) || (hiMask != null && hiMask.size < maskWidth * maskHeight)))
        ) return null

        val width = source.width
        val height = source.height
        var program = 0
        var framebuffer = 0
        val textures = IntArray(3)
        var maskBitmap: Bitmap? = null
        try {
            if (!ensureGl()) return null
            val maxTexture = IntArray(1)
            GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, maxTexture, 0)
            if (width > maxTexture[0] || height > maxTexture[0]) return null

            if (hiMask != null && (mode <= 1 || useMask)) {
                // native-resolution 8-bit matte: uploaded as it is below (no per-pixel IntArray / ARGB bitmap)
            } else if (mode <= 1 || useMask) {
                val maskPixels = IntArray(maskWidth * maskHeight)
                for (i in maskPixels.indices) {
                    val v = (mask[i].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                    maskPixels[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
                }
                maskBitmap = Bitmap.createBitmap(maskWidth, maskHeight, Bitmap.Config.ARGB_8888)
                maskBitmap.setPixels(maskPixels, 0, maskWidth, 0, 0, maskWidth, maskHeight)
            } else {
                maskBitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            }

            program = cachedProgram
            GLES20.glGenTextures(3, textures, 0)
            uploadTexture(textures[0], source)
            if (hiMask != null && (mode <= 1 || useMask)) uploadBytesMask(textures[1], hiMask, maskWidth, maskHeight)
            else maskBitmap?.let { uploadTexture(textures[1], it) }
            if (blurred != null) uploadTexture(textures[2], blurred)
            val blurTex = if (blurred != null) textures[2] else textures[0] // no second upload of the source

            val outputTexture = IntArray(1)
            GLES20.glGenTextures(1, outputTexture, 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, outputTexture[0])
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
            val deep = Deep.isDeep(source)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, if (deep) GLES30.GL_RGB10_A2 else GLES20.GL_RGBA, width, height, 0,
                GLES20.GL_RGBA, if (deep) GLES30.GL_UNSIGNED_INT_2_10_10_10_REV else GLES20.GL_UNSIGNED_BYTE, null
            )

            val fb = IntArray(1)
            GLES20.glGenFramebuffers(1, fb, 0)
            framebuffer = fb[0]
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer)
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, outputTexture[0], 0
            )
            if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                GLES20.glDeleteTextures(1, outputTexture, 0)
                return null
            }

            GLES20.glViewport(0, 0, width, height)
            GLES20.glUseProgram(program)
            GLES20.glDisable(GLES20.GL_DITHER)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uDither"), 1f / if (deep) 1023f else 255f)
            bindSampler(program, "uSource", textures[0], 0)
            bindSampler(program, "uMask", textures[1], 1)
            bindSampler(program, "uBlur", blurTex, 2)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uMode"), mode)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uHue"), hue)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uSaturation"), saturation)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uWarmth"), warmth)
            GLES20.glUniform2f(GLES20.glGetUniformLocation(program, "uTexel"), 1f / width, 1f / height)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uRadius"), radiusPixels)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uDenoise"), denoiseStrength)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uSharpen"), sharpenStrength)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uPointPass"), 0)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uBokehShape"), bokehShape)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uBokehGlow"), bokehGlow)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uUseMask"), if (useMask) 1 else 0)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uRefined"), if (refined) 1 else 0)
            if (mode == 3 && matrixValues != null) {
                GLES20.glUniform4fv(GLES20.glGetUniformLocation(program, "uM0"), 1, matrixValues, 0)
                GLES20.glUniform4fv(GLES20.glGetUniformLocation(program, "uM1"), 1, matrixValues, 5)
                GLES20.glUniform4fv(GLES20.glGetUniformLocation(program, "uM2"), 1, matrixValues, 10)
                GLES20.glUniform4fv(GLES20.glGetUniformLocation(program, "uM3"), 1, matrixValues, 15)
                GLES20.glUniform4f(
                    GLES20.glGetUniformLocation(program, "uOffset"),
                    matrixValues[4] / 255f, matrixValues[9] / 255f,
                    matrixValues[14] / 255f, matrixValues[19]
                )
            }

            val vertexBuffer = ByteBuffer.allocateDirect(quad.size * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer()
            vertexBuffer.put(quad).position(0)
            val position = GLES20.glGetAttribLocation(program, "aPosition")
            val texCoord = GLES20.glGetAttribLocation(program, "aTexCoord")
            GLES20.glEnableVertexAttribArray(position)
            GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer)
            vertexBuffer.position(2)
            GLES20.glEnableVertexAttribArray(texCoord)
            GLES20.glVertexAttribPointer(texCoord, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            if (mode == 6 && pointData != null && pointData.isNotEmpty()) {
                val pointCount = pointData.size / 7
                val pointBuffer = ByteBuffer.allocateDirect(pointData.size * 4)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer()
                val maxPointSize = FloatArray(2)
                GLES20.glGetFloatv(GLES20.GL_ALIASED_POINT_SIZE_RANGE, maxPointSize, 0)
                val maxSize = maxPointSize[1].coerceAtLeast(2f)
                for (i in 0 until pointCount) {
                    val base = i * 7
                    val px = pointData[base].coerceIn(0f, width.toFloat())
                    val py = pointData[base + 1].coerceIn(0f, height.toFloat())
                    val radius = pointData[base + 2].coerceIn(1f, width.coerceAtMost(height).toFloat())
                    val diameter = (radius * 2f * (1f + bokehGlow * 0.75f)).coerceIn(2f, maxSize)
                    pointBuffer.put(2f * px / width - 1f)
                    pointBuffer.put(1f - 2f * py / height)
                    pointBuffer.put(pointData[base + 3].coerceIn(0f, 1f))
                    pointBuffer.put(pointData[base + 4].coerceIn(0f, 1f))
                    pointBuffer.put(pointData[base + 5].coerceIn(0f, 1f))
                    pointBuffer.put(pointData[base + 6].coerceIn(0f, 1f))
                    pointBuffer.put(diameter)
                }
                pointBuffer.position(0)
                GLES20.glEnable(GLES20.GL_BLEND)
                GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
                GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uPointPass"), 1)
                GLES20.glDisableVertexAttribArray(texCoord)
                GLES20.glEnableVertexAttribArray(position)
                val pointColor = GLES20.glGetAttribLocation(program, "aPointColor")
                val pointSize = GLES20.glGetAttribLocation(program, "aPointSize")
                GLES20.glEnableVertexAttribArray(pointColor)
                GLES20.glEnableVertexAttribArray(pointSize)
                GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 28, pointBuffer)
                pointBuffer.position(2)
                GLES20.glVertexAttribPointer(pointColor, 4, GLES20.GL_FLOAT, false, 28, pointBuffer)
                pointBuffer.position(6)
                GLES20.glVertexAttribPointer(pointSize, 1, GLES20.GL_FLOAT, false, 28, pointBuffer)
                GLES20.glDrawArrays(GLES20.GL_POINTS, 0, pointCount)
                GLES20.glDisable(GLES20.GL_BLEND)
                GLES20.glDisableVertexAttribArray(pointColor)
                GLES20.glDisableVertexAttribArray(pointSize)
                GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uPointPass"), 0)
            }

            val bytes = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())
            GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA,
                if (deep) GLES30.GL_UNSIGNED_INT_2_10_10_10_REV else GLES20.GL_UNSIGNED_BYTE, bytes)
            if (GLES20.glGetError() != GLES20.GL_NO_ERROR) {
                GLES20.glDeleteTextures(1, outputTexture, 0)
                return null
            }

            val output = Deep.create(width, height, deep)
            bytes.rewind()
            if (deep) unpack1010102(bytes.asIntBuffer(), output)
            else output.copyPixelsFromBuffer(bytes) // one bulk copy instead of 4 ByteBuffer.get() calls per pixel
            GLES20.glDeleteTextures(1, outputTexture, 0)
            return output
        } catch (_: Throwable) {
            destroyGl() // context may be lost: rebuild on the next call
            return null
        } finally {
            maskBitmap?.recycle()
            try {
                if (framebuffer != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(framebuffer), 0)
                if (textures.any { it != 0 }) GLES20.glDeleteTextures(3, textures, 0)
                if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                }
            } catch (_: Throwable) {
            }
        }
    }

    /** RGB10_A2 read-back to the RGBA_F16 output, in bands. */
    private fun unpack1010102(packed: java.nio.IntBuffer, out: Bitmap) {
        val w = out.width
        val table = ShortArray(1024) { Half.toHalf(it / 1023f) }
        val one = Half.toHalf(1f)
        val row = IntArray(w)
        var y = 0
        while (y < out.height) {
            val n = minOf(64, out.height - y)
            val half = ShortArray(w * n * 4)
            for (r in 0 until n) {
                packed.position((y + r) * w)
                packed.get(row)
                for (x in 0 until w) {
                    val p = row[x]
                    val o = (r * w + x) * 4
                    half[o] = table[p and 1023]
                    half[o + 1] = table[(p ushr 10) and 1023]
                    half[o + 2] = table[(p ushr 20) and 1023]
                    half[o + 3] = one
                }
            }
            Deep.writeHalfRows(out, y, n, half)
            y += n
        }
    }

    // One EGL context + compiled program is kept for all still-photo passes (it used to be rebuilt for every pass).
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var cachedProgram = 0

    private fun ensureGl(): Boolean {
        if (eglDisplay == EGL14.EGL_NO_DISPLAY || eglContext == EGL14.EGL_NO_CONTEXT) {
            destroyGl()
            val d = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (d == EGL14.EGL_NO_DISPLAY) return false
            val versions = IntArray(2)
            if (!EGL14.eglInitialize(d, versions, 0, versions, 1)) return false
            val configAttributes = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val configCount = IntArray(1)
            if (!EGL14.eglChooseConfig(d, configAttributes, 0, configs, 0, 1, configCount, 0) || configCount[0] == 0) return false
            val ctx = EGL14.eglCreateContext(d, configs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
            val surf = EGL14.eglCreatePbufferSurface(d, configs[0], intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
            eglDisplay = d; eglContext = ctx; eglSurface = surf
            if (ctx == EGL14.EGL_NO_CONTEXT || surf == EGL14.EGL_NO_SURFACE) { destroyGl(); return false }
        }
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) { destroyGl(); return false }
        if (cachedProgram == 0) {
            cachedProgram = linkProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            if (cachedProgram == 0) { destroyGl(); return false }
        }
        return true
    }

    private fun destroyGl() {
        try {
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
            }
        } catch (_: Throwable) {
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY; eglContext = EGL14.EGL_NO_CONTEXT; eglSurface = EGL14.EGL_NO_SURFACE
        cachedProgram = 0
    }

    /** Frees the shared GL context (call when the app leaves the foreground, if desired). */
    fun releaseGl() { synchronized(this) { destroyGl() } }

    private fun uploadTexture(id: Int, bitmap: Bitmap) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
    }

    /** One-channel 8-bit matte straight from a ByteArray (the shader reads .r). */
    private fun uploadBytesMask(id: Int, a: ByteArray, w: Int, h: Int) {
        val buf = ByteBuffer.allocateDirect(w * h).order(ByteOrder.nativeOrder())
        buf.put(a, 0, w * h).position(0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, w, h, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, buf)
    }

    private fun bindSampler(program: Int, name: String, texture: Int, unit: Int) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, name), unit)
    }

    private fun linkProgram(vertexSource: String, fragmentSource: String): Int {
        val vertex = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fragment = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        if (vertex == 0 || fragment == 0) return 0
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertex)
        GLES20.glAttachShader(program, fragment)
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(vertex)
        GLES20.glDeleteShader(fragment)
        if (status[0] == 0) {
            GLES20.glDeleteProgram(program)
            return 0
        }
        return program
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }
}
