package com.example.videocam

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.IntBuffer
import kotlin.math.floor
import kotlin.math.min

/**
 * GPU version of [Mertens.render]: the full-resolution stage that blends the original frames with the fusion weights,
 * adds the low-frequency correction, applies the tone finish and rotates the result upright.
 *
 * It does the same maths as the CPU loop (see [Mertens.render]); the weights and the correction (working size) are packed
 * into 16-bit-per-value RGBA8 textures and interpolated bilinearly in the shader, the full-size frames are uploaded one
 * strip at a time, and the GPU samples them with the per-frame alignment shift. JPEG decoding stays on the CPU.
 *
 * [render] returns false (nothing usable written) when anything about the GPU path is unavailable, and the caller then runs
 * the CPU version, so a phone whose GPU rejects the shader or the texture sizes still gets its photo.
 */
internal object MertensGpu {
    private const val VERTEX = "attribute vec2 aPos;varying vec2 vUv;void main(){vUv=aPos*0.5+0.5;gl_Position=vec4(aPos,0.0,1.0);}"

    private fun fragment(count: Int): String {
        val sb = StringBuilder()
        sb.append("precision highp float;\n")
        for (k in 0 until count) sb.append("uniform sampler2D uF$k;uniform vec4 uS$k;\n") // shift.xy, lo, hi (full-res pixel rows)
        sb.append("uniform sampler2D uW0;uniform sampler2D uW1;uniform sampler2D uC0;uniform sampler2D uC1;uniform sampler2D uM;\n")
        sb.append("uniform vec2 uWork;uniform vec2 uFull;uniform vec2 uScale;uniform float uTexH;\n")
        sb.append("uniform float uRot;uniform float uY0;uniform float uR;\n")
        sb.append("uniform vec4 uTone;uniform float uSat;uniform float uDn;uniform float uSharp;uniform float uCDn;\n")
        sb.append("varying vec2 vUv;\n")
        for (k in 0 until count) sb.append("float wt$k;\n")
        // one fetch function per frame (alignment shift applied), and S() = the weighted blend at any pixel offset
        for (k in 0 until count) {
            sb.append("vec3 F$k(float px,float py){float sx=px+uS$k.x;float sy=clamp(py+uS$k.y,uS$k.z,uS$k.w);")
            sb.append("return texture2D(uF$k,vec2((sx+0.5)/uFull.x,(sy-uS$k.z+0.5)/uTexH)).bgr;}\n")
        }
        sb.append("vec3 S(float px,float py){vec3 a=vec3(0.0);")
        for (k in 0 until count) sb.append("if(wt$k>=0.0001){a+=wt$k*F$k(px,py);}")
        sb.append("return a;}\n")
        sb.append("float dec(vec2 hl){return (floor(hl.x*255.0+0.5)*256.0+floor(hl.y*255.0+0.5))/65535.0;}\n")
        sb.append("vec2 ix(vec2 i){return (i+0.5)/uWork;}\n")
        sb.append("void main(){\n")
        sb.append("float ox=floor(gl_FragCoord.x);float oy=floor(gl_FragCoord.y);float x;float yl;\n")
        sb.append("if(uRot<45.0){x=ox;yl=oy;}else if(uRot<135.0){x=oy;yl=uR-1.0-ox;}else if(uRot<225.0){x=uFull.x-1.0-ox;yl=uR-1.0-oy;}else{x=uFull.x-1.0-oy;yl=ox;}\n")
        sb.append("float y=uY0+yl;\n")
        sb.append("float fx=clamp((x+0.5)/uScale.x-0.5,0.0,uWork.x-1.001);float fy=clamp((y+0.5)/uScale.y-0.5,0.0,uWork.y-1.001);\n")
        sb.append("vec2 i0=vec2(floor(fx),floor(fy));float f=fx-i0.x;float yf=fy-i0.y;\n")
        sb.append("vec2 p00=ix(i0);vec2 p10=ix(i0+vec2(1.0,0.0));vec2 p01=ix(i0+vec2(0.0,1.0));vec2 p11=ix(i0+vec2(1.0,1.0));\n")
        for (k in 0 until count) {
            val t = if (k < 2) "uW0" else "uW1"
            val c = if (k % 2 == 0) "xy" else "zw"
            sb.append("{float a=dec(texture2D($t,p00).$c);float b=dec(texture2D($t,p10).$c);float c=dec(texture2D($t,p01).$c);float d=dec(texture2D($t,p11).$c);\n")
            sb.append("wt$k=mix(mix(a,b,f),mix(c,d,f),yf);}\n")
        }
        // face / sky masks (work size, bilinear): R = face / person, G = sky
        sb.append("vec4 mk=texture2D(uM,(vec2(fx,fy)+0.5)/uWork);\n")
        sb.append("const vec3 YW=vec3(0.299,0.587,0.114);\n")
        sb.append("vec3 s0=S(x,y);float l0=dot(s0,YW);\n")
        // edge-preserving denoise (3x3 bilateral on luma, tolerance larger in the shadows, gentler on faces) + gentle sharpening
        sb.append("float dn=uDn*(1.0-0.5*mk.r);\n")
        sb.append("float sg=max(0.004,0.05*(0.6+0.4*uDn)*mix(1.0,0.3,smoothstep(0.08,0.55,l0)));float k2=-0.5/(sg*sg);\n")
        sb.append("vec3 sum=s0;float ws=1.0;vec3 t;float dl;float ww;vec3 bl=vec3(0.0);\n")
        val taps = listOf(
            Triple("1.5", "0.0", "1.0"), Triple("-1.5", "0.0", "1.0"), Triple("0.0", "1.5", "1.0"), Triple("0.0", "-1.5", "1.0"),
            Triple("1.1", "1.1", "0.7"), Triple("-1.1", "1.1", "0.7"), Triple("1.1", "-1.1", "0.7"), Triple("-1.1", "-1.1", "0.7")
        )
        for ((i, tp) in taps.withIndex()) {
            sb.append("t=S(x+(${tp.first}),y+(${tp.second}));dl=dot(t,YW)-l0;ww=exp(dl*dl*k2)*${tp.third}*dn;sum+=ww*t;ws+=ww;")
            if (i < 4) sb.append("bl+=t;")
            sb.append("\n")
        }
        sb.append("vec3 den=sum/ws;bl*=0.25;\n")
        sb.append("float dls=dot(den,YW)-dot(bl,YW);dls=sign(dls)*max(0.0,abs(dls)-0.006);\n")
        sb.append("den+=vec3(dls*uSharp*1.2*smoothstep(0.08,0.35,l0));\n")
        // low-frequency correction: 3 planes, 16 bit each, stored as (v + 256) / 512 in 0..255 units
        sb.append("vec4 q0=texture2D(uC0,p00);vec4 q1=texture2D(uC0,p10);vec4 q2=texture2D(uC0,p01);vec4 q3=texture2D(uC0,p11);\n")
        sb.append("vec4 r0=texture2D(uC1,p00);vec4 r1=texture2D(uC1,p10);vec4 r2=texture2D(uC1,p01);vec4 r3=texture2D(uC1,p11);\n")
        sb.append("float c0=mix(mix(dec(q0.xy),dec(q1.xy),f),mix(dec(q2.xy),dec(q3.xy),f),yf);\n")
        sb.append("float c1=mix(mix(dec(q0.zw),dec(q1.zw),f),mix(dec(q2.zw),dec(q3.zw),f),yf);\n")
        sb.append("float c2=mix(mix(dec(r0.xy),dec(r1.xy),f),mix(dec(r2.xy),dec(r3.xy),f),yf);\n")
        sb.append("vec3 c=den+(vec3(c0,c1,c2)*512.0-256.0)/255.0;\n")
        sb.append(MertensGpuPyr.chromaDnGlsl())
        // tone finish (same curve as MertensTone.argb); the sky keeps a little extra colour
        sb.append("float y0=dot(c,YW);float yc=clamp(y0,0.0,1.0);\n")
        sb.append("float v=clamp((yc-uTone.x)/(uTone.y-uTone.x),0.0,1.0);\n")
        sb.append("float y1=clamp(v-uTone.z*sin(6.2831853*v)/6.2831853,0.0,1.0);\n")
        sb.append("vec3 d=(c-y0)*uSat;float hi=max(d.r,max(d.g,d.b));float lo=min(d.r,min(d.g,d.b));float s=1.0;\n")
        sb.append("if(y1+hi>1.0&&hi>0.000001)s=min(s,(1.0-y1)/hi);\n")
        sb.append("if(y1+lo<0.0&&lo<-0.000001)s=min(s,y1/(-lo));\n")
        sb.append("d*=s;\n")
        sb.append("float n=fract(sin(dot(vec2(mod(x,1024.0),mod(y,1024.0)),vec2(12.9898,78.233)))*43758.5453)-0.5;\n")
        sb.append("vec3 o=clamp(floor((y1+d)*255.0+0.5+n),0.0,255.0)/255.0;\n")
        sb.append("gl_FragColor=vec4(o.b,o.g,o.r,1.0);}\n") // read back as little-endian ints = ARGB
        return sb.toString()
    }

    private fun pack16(dst: ByteArray, pixel: Int, channelPair: Int, v: Float) {
        val q = (v.coerceIn(0f, 1f) * 65535f + 0.5f).toInt()
        dst[pixel * 4 + channelPair * 2] = (q ushr 8).toByte()
        dst[pixel * 4 + channelPair * 2 + 1] = (q and 255).toByte()
    }

    private fun newTexture(w: Int, h: Int, filter: Int, data: ByteBuffer?): Int {
        val id = IntArray(1)
        GLES20.glGenTextures(1, id, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, filter)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, filter)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, data)
        return id[0]
    }

    private fun shader(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            GLES20.glDeleteShader(s)
            return 0
        }
        return s
    }

    /**
     * Renders every strip into [out] (already the upright size: rotated by [rot] degrees clockwise from the sources).
     * Returns false if the GPU path could not be used (the caller falls back to the CPU renderer).
     */
    fun render(src: Array<MertensSource>, prep: MertensPrepared, rot: Int, out: Bitmap, stripBudgetInts: Int = 14_000_000): Boolean {
        val count = prep.count
        if (count !in 2..4 || src.size != count) return false
        val fw = src[0].width
        val fh = src[0].height
        val w = prep.w
        val h = prep.h
        val sx = fw.toFloat() / w
        val sy = fh.toFloat() / h

        var stripRows = (stripBudgetInts / (count.toLong() * fw)).toInt().coerceIn(16, fh)
        if (stripRows > 16) stripRows = (stripRows / 16) * 16
        val texH = min(fh, stripRows + 8)

        var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var context: EGLContext = EGL14.EGL_NO_CONTEXT
        var surface: EGLSurface = EGL14.EGL_NO_SURFACE
        var program = 0
        var fbo = 0
        val texIds = ArrayList<Int>()
        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) return false
            val ver = IntArray(2)
            if (!EGL14.eglInitialize(display, ver, 0, ver, 1)) return false
            val cfgAttr = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE
            )
            val cfgs = arrayOfNulls<EGLConfig>(1)
            val n = IntArray(1)
            if (!EGL14.eglChooseConfig(display, cfgAttr, 0, cfgs, 0, 1, n, 0) || n[0] == 0) return false
            context = EGL14.eglCreateContext(display, cfgs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
            surface = EGL14.eglCreatePbufferSurface(display, cfgs[0], intArrayOf(EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE), 0)
            if (context == EGL14.EGL_NO_CONTEXT || surface == EGL14.EGL_NO_SURFACE || !EGL14.eglMakeCurrent(display, surface, surface, context)) return false

            val maxTex = IntArray(1)
            GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, maxTex, 0)
            val stripOutW = if (rot == 90 || rot == 270) stripRows else fw
            val stripOutH = if (rot == 90 || rot == 270) fw else stripRows
            if (maxOf(fw, texH, w, h, stripOutW, stripOutH) > maxTex[0]) return false

            val maxUnits = IntArray(1)
            GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_IMAGE_UNITS, maxUnits, 0)
            if (maxUnits[0] < count + 5) return false

            val vs = shader(GLES20.GL_VERTEX_SHADER, VERTEX)
            val fs = shader(GLES20.GL_FRAGMENT_SHADER, fragment(count))
            if (vs == 0 || fs == 0) return false
            program = GLES20.glCreateProgram()
            GLES20.glAttachShader(program, vs)
            GLES20.glAttachShader(program, fs)
            GLES20.glBindAttribLocation(program, 0, "aPos")
            GLES20.glLinkProgram(program)
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
            val linked = IntArray(1)
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0)
            if (linked[0] == 0) return false
            GLES20.glUseProgram(program)

            // --- working-size data: weights and correction, packed as 16 bit pairs ---
            val np = w * h
            val wBytes = Array(2) { ByteArray(np * 4) }
            for (k in 0 until count) {
                val arr = prep.weights[k]
                val t = wBytes[k / 2]
                val pair = k % 2
                for (i in 0 until np) pack16(t, i, pair, arr[i])
            }
            val cBytes = Array(2) { ByteArray(np * 4) }
            for (pl in 0 until 3) {
                val arr = prep.corr[pl]
                val t = cBytes[pl / 2]
                val pair = pl % 2
                for (i in 0 until np) pack16(t, i, pair, (arr[i] + 256f) / 512f)
            }
            fun workTex(b: ByteArray): Int {
                val bb = ByteBuffer.allocateDirect(b.size).order(ByteOrder.nativeOrder())
                bb.put(b).position(0)
                return newTexture(w, h, GLES20.GL_NEAREST, bb).also { texIds.add(it) }
            }
            val tW0 = workTex(wBytes[0]); val tW1 = workTex(wBytes[1])
            val tC0 = workTex(cBytes[0]); val tC1 = workTex(cBytes[1])
            val maskData = ByteBuffer.allocateDirect(if (prep.maskBytes != null) np * 4 else 4).order(ByteOrder.nativeOrder())
            maskData.put(prep.maskBytes ?: ByteArray(4)).position(0)
            val tM = (if (prep.maskBytes != null) newTexture(w, h, GLES20.GL_LINEAR, maskData) else newTexture(1, 1, GLES20.GL_LINEAR, maskData)).also { texIds.add(it) }
            val frameTex = IntArray(count) { newTexture(fw, texH, GLES20.GL_LINEAR, null).also { id -> texIds.add(id) } }

            // output target (largest strip)
            val outTex = newTexture(stripOutW, stripOutH, GLES20.GL_NEAREST, null).also { texIds.add(it) }
            val fb = IntArray(1)
            GLES20.glGenFramebuffers(1, fb, 0)
            fbo = fb[0]
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, outTex, 0)
            if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE) return false

            fun u(name: String) = GLES20.glGetUniformLocation(program, name)
            // texture units: frames 0..count-1, then W0, W1, C0, C1
            for (k in 0 until count) GLES20.glUniform1i(u("uF$k"), k)
            GLES20.glUniform1i(u("uW0"), count); GLES20.glUniform1i(u("uW1"), count + 1)
            GLES20.glUniform1i(u("uC0"), count + 2); GLES20.glUniform1i(u("uC1"), count + 3)
            GLES20.glUniform1i(u("uM"), count + 4)
            GLES20.glUniform1f(u("uDn"), prep.denoise)
            GLES20.glUniform1f(u("uSharp"), prep.sharpen)
            GLES20.glUniform1f(u("uCDn"), prep.chromaDn)
            fun bind(unit: Int, tex: Int) {
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
            }
            bind(count, tW0); bind(count + 1, tW1); bind(count + 2, tC0); bind(count + 3, tC1); bind(count + 4, tM)
            GLES20.glUniform2f(u("uWork"), w.toFloat(), h.toFloat())
            GLES20.glUniform2f(u("uFull"), fw.toFloat(), fh.toFloat())
            GLES20.glUniform2f(u("uScale"), sx, sy)
            GLES20.glUniform1f(u("uTexH"), texH.toFloat())
            GLES20.glUniform1f(u("uRot"), rot.toFloat())
            val tone = prep.tone
            GLES20.glUniform4f(u("uTone"), tone.black, tone.white, tone.sCurve, 0f)
            GLES20.glUniform1f(u("uSat"), tone.sat)

            // fullscreen quad
            val quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            quad.put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)).position(0)
            GLES20.glEnableVertexAttribArray(0)
            // copy the quad into GPU memory: a client-side buffer can be freed by the GC while later draws still read it
            val vbo = IntArray(1)
            GLES20.glGenBuffers(1, vbo, 0)
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vbo[0])
            GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, 8 * 4, quad, GLES20.GL_STATIC_DRAW)
            GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, 0)

            val fdx = FloatArray(count) { prep.shifts[it][0] * sx }
            val fdy = FloatArray(count) { prep.shifts[it][1] * sy }
            val bufs = Array(count) { IntArray(texH * fw) }
            val upload: IntBuffer = ByteBuffer.allocateDirect(texH * fw * 4).order(ByteOrder.nativeOrder()).asIntBuffer()
            val readBuf = ByteBuffer.allocateDirect(stripOutW * stripOutH * 4).order(ByteOrder.nativeOrder())
            val outInts = IntArray(stripOutW * stripOutH)
            val rowLo = IntArray(count)
            val rowHi = IntArray(count)

            var y0 = 0
            while (y0 < fh) {
                val y1 = min(fh, y0 + stripRows)
                val r = y1 - y0
                for (k in 0 until count) {
                    rowLo[k] = (y0 + floor(fdy[k]).toInt() - 1).coerceIn(0, fh - 1)
                    rowHi[k] = (y1 + floor(fdy[k]).toInt() + 3).coerceIn(rowLo[k] + 1, fh)
                    if (rowHi[k] - rowLo[k] > texH) rowHi[k] = rowLo[k] + texH
                }
                MPar.each(count) { k -> src[k].readRows(rowLo[k], rowHi[k], bufs[k]) }
                for (k in 0 until count) {
                    val rows = rowHi[k] - rowLo[k]
                    upload.clear()
                    upload.put(bufs[k], 0, rows * fw)
                    upload.flip()
                    bind(k, frameTex[k])
                    GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, fw, rows, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, upload)
                    GLES20.glUniform4f(u("uS$k"), fdx[k], fdy[k], rowLo[k].toFloat(), (rowHi[k] - 1).toFloat())
                }
                val ow = if (rot == 90 || rot == 270) r else fw
                val oh = if (rot == 90 || rot == 270) fw else r
                GLES20.glUniform1f(u("uY0"), y0.toFloat())
                GLES20.glUniform1f(u("uR"), r.toFloat())
                GLES20.glViewport(0, 0, ow, oh)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                readBuf.clear()
                GLES20.glReadPixels(0, 0, ow, oh, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, readBuf)
                if (GLES20.glGetError() != GLES20.GL_NO_ERROR) return false
                readBuf.position(0)
                readBuf.asIntBuffer().get(outInts, 0, ow * oh)
                when (rot) {
                    90 -> out.setPixels(outInts, 0, ow, fh - y1, 0, ow, oh)
                    270 -> out.setPixels(outInts, 0, ow, y0, 0, ow, oh)
                    180 -> out.setPixels(outInts, 0, ow, 0, fh - y1, ow, oh)
                    else -> out.setPixels(outInts, 0, ow, 0, y0, ow, oh)
                }
                y0 = y1
            }
            return true
        } catch (t: Throwable) {
            android.util.Log.w("IrisCam", "GPU Mertens render failed, using the CPU path", t)
            return false
        } finally {
            try {
                if (display != EGL14.EGL_NO_DISPLAY && context != EGL14.EGL_NO_CONTEXT) {
                    if (fbo != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
                    if (texIds.isNotEmpty()) GLES20.glDeleteTextures(texIds.size, texIds.toIntArray(), 0)
                    if (program != 0) GLES20.glDeleteProgram(program)
                }
            } catch (_: Throwable) {
            }
            try {
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                    if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                }
            } catch (_: Throwable) {
            }
        }
    }
}
