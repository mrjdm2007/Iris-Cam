package com.example.videocam

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLES30
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/**
 * Full-resolution Mertens fusion on the GPU (OpenGL ES 3, half-float render targets).
 *
 *  - Input frames and the Laplacian pyramids stay at FULL resolution (e.g. 12 MP).
 *  - The weights are computed on the small working copy (contrast / saturation / exposure, normalised, in [Mertens.prepare])
 *    and are only sampled here, with bilinear filtering, at every pyramid level.
 *  - Frames are processed one after the other: decode -> Gaussian pyramid -> weighted Laplacian added to the result pyramid.
 *    Only one frame's pyramid lives in memory at a time.
 *  - A half-resolution weighted average (colour-true, no pyramid) supplies the chromaticity: the pyramid decides brightness and
 *    local contrast, the plain average keeps the colours ([MertensPrepared.chromaKeep]).
 *  - Edge-preserving denoise, sharpening, face / sky aware finish and rotation happen in the last pass.
 *
 * [render] returns false when this phone cannot do it (no ES 3, no half-float targets, picture too big); the caller then uses
 * the strip blend in [MertensGpu] and, if that fails too, the CPU.
 */
internal object MertensGpuPyr {
    private const val VS = "#version 300 es\nlayout(location=0) in vec2 aPos;void main(){gl_Position=vec4(aPos,0.0,1.0);}"

    private const val FS_DOWN = """#version 300 es
precision highp float;
uniform sampler2D uSrc;uniform vec2 uSrcSize;uniform vec2 uDstSize;uniform vec2 uShift;uniform float uBgr;uniform vec3 uCg;uniform float uCs;
out vec4 o;
vec3 ld(vec2 p){vec3 c=texture(uSrc,p/uSrcSize).rgb;if(uBgr>0.5){c=c.bgr*uCg;float yy=dot(c,vec3(0.299,0.587,0.114));c=yy+(c-yy)*uCs;}return c;}
void main(){
  vec2 p=gl_FragCoord.xy*(uSrcSize/uDstSize)+uShift;
  vec3 a=ld(p+vec2(-0.75,-0.75))+ld(p+vec2(0.75,-0.75))+ld(p+vec2(-0.75,0.75))+ld(p+vec2(0.75,0.75));
  o=vec4(a*0.25,1.0);
}"""

    /** Luminance of the reference frame (the guide for the edge-aware weight upsampling). */
    private const val FS_GLUMA = """#version 300 es
precision highp float;
uniform sampler2D uSrc;uniform vec2 uSize;
out vec4 o;
void main(){
  vec3 c=texture(uSrc,gl_FragCoord.xy/uSize).bgr;
  o=vec4(dot(c,vec3(0.299,0.587,0.114)),0.0,0.0,1.0);
}"""

    /**
     * Adds weight * Laplacian of one level. The weights live at working size; where a level is (almost) that fine they are
     * upsampled EDGE-AWARE (joint bilateral, guided by the reference frame's luminance), so a weight transition never crosses
     * a real edge: that is what removes the halos. The guide is the same for every frame, so the weights still sum to 1.
     */
    private const val FS_ACC = """#version 300 es
precision highp float;
uniform sampler2D uCur;uniform sampler2D uNext;uniform sampler2D uW;uniform sampler2D uGuide;uniform sampler2D uGL;
uniform vec2 uSize;uniform vec2 uShift;uniform float uBgr;uniform float uTop;uniform vec3 uCg;uniform float uCs;
uniform vec2 uWork;uniform float uGuided;
out vec4 o;
float wgt(vec2 uv){
  vec2 d=0.5/uSize;
  float bil=0.25*(texture(uW,uv+vec2(-d.x,-d.y)).r+texture(uW,uv+vec2(d.x,-d.y)).r+texture(uW,uv+vec2(-d.x,d.y)).r+texture(uW,uv+vec2(d.x,d.y)).r);
  if(uGuided<0.5)return bil;
  vec2 wp=uv*uWork-0.5;vec2 i0=floor(wp);vec2 f=wp-i0;
  float yc=texture(uGuide,uv).r;
  float tot=0.0;float nrm=0.0;
  for(int j=0;j<2;j++){for(int i=0;i<2;i++){
    vec2 q=(clamp(i0+vec2(float(i),float(j)),vec2(0.0),uWork-1.0)+0.5)/uWork;
    float bw=(i==0?1.0-f.x:f.x)*(j==0?1.0-f.y:f.y);
    float dy=texture(uGL,q).r-yc;
    float rw=bw*exp(dy*dy*-50.0);
    tot+=rw*texture(uW,q).r;nrm+=rw;
  }}
  float g=tot/max(nrm,1e-4);
  return mix(bil,g,smoothstep(0.0,0.05,nrm));
}
void main(){
  vec2 uv=gl_FragCoord.xy/uSize;
  vec3 c=texture(uCur,(gl_FragCoord.xy+uShift)/uSize).rgb;
  if(uBgr>0.5){c=c.bgr*uCg;float yy=dot(c,vec3(0.299,0.587,0.114));c=yy+(c-yy)*uCs;}
  vec3 l=uTop>0.5?c:c-texture(uNext,uv).rgb;
  o=vec4(l*wgt(uv),0.0);
}"""

    private const val FS_COLL = """#version 300 es
precision highp float;
uniform sampler2D uR;uniform sampler2D uC;uniform vec2 uSize;
out vec4 o;
void main(){
  vec2 uv=gl_FragCoord.xy/uSize;
  o=vec4(texture(uR,uv).rgb+texture(uC,uv).rgb,1.0);
}"""


    /** HDR micro-denoise: bilateral filter on the colour (Cb/Cr) differences only, luminance untouched. Needs c, l0, x, y, S(), YW, uCDn. */
    internal fun chromaDnGlsl(): String {
        val sb = StringBuilder()
        sb.append("if(uCDn>0.001){float cyc=dot(c,YW);vec2 dc=vec2(c.b-cyc,c.r-cyc);vec2 dsum=dc;float dws=1.0;vec3 q;float yq;float dl2;vec2 dq;float wq;\n")
        val taps = listOf("2.5,0.0,1.0", "-2.5,0.0,1.0", "0.0,2.5,1.0", "0.0,-2.5,1.0", "1.8,1.8,0.8", "-1.8,1.8,0.8", "1.8,-1.8,0.8", "-1.8,-1.8,0.8",
            "5.0,0.0,0.6", "-5.0,0.0,0.6", "0.0,5.0,0.6", "0.0,-5.0,0.6")
        for (t in taps) {
            val (dx, dy, sw) = t.split(',')
            sb.append("q=S(x+($dx),y+($dy));yq=dot(q,YW);dq=vec2(q.b-yq,q.r-yq);dl2=yq-l0;wq=exp(dl2*dl2*-78.0)*exp(dot(dq-dc,dq-dc)*-312.0)*$sw;dsum+=wq*dq;dws+=wq;\n")
        }
        sb.append("dc=mix(dc,dsum/dws,clamp(uCDn*2.0,0.0,1.0));c=vec3(cyc+dc.y,cyc-(0.299*dc.y+0.114*dc.x)/0.587,cyc+dc.x);}\n")
        return sb.toString()
    }

    private fun finalShader(): String {
        val sb = StringBuilder()
        sb.append("#version 300 es\nprecision highp float;\n")
        sb.append("uniform sampler2D uR0;uniform sampler2D uC1;uniform sampler2D uN1;uniform sampler2D uM;\n")
        sb.append("uniform vec2 uFull;uniform float uRot;uniform float uY0;uniform float uR;\n")
        sb.append("uniform vec4 uTone;uniform float uSat;uniform float uDn;uniform float uSharp;uniform float uChroma;uniform float uCDn;\n")
        sb.append("out vec4 fragColor;\n")
        sb.append("const vec3 YW=vec3(0.299,0.587,0.114);\n")
        // the fused picture at any full-size pixel = level-0 detail + the collapsed rest of the pyramid
        sb.append("vec3 S(float px,float py){vec2 uv=(vec2(px,py)+0.5)/uFull;return texture(uR0,uv).rgb+texture(uC1,uv).rgb;}\n")
        sb.append("void main(){\n")
        sb.append("float ox=floor(gl_FragCoord.x);float oy=floor(gl_FragCoord.y);float x;float yl;\n")
        sb.append("if(uRot<45.0){x=ox;yl=oy;}else if(uRot<135.0){x=oy;yl=uR-1.0-ox;}else if(uRot<225.0){x=uFull.x-1.0-ox;yl=uR-1.0-oy;}else{x=uFull.x-1.0-oy;yl=ox;}\n")
        sb.append("float y=uY0+yl;vec2 puv=(vec2(x,y)+0.5)/uFull;\n")
        sb.append("vec4 mk=texture(uM,puv);\n") // R = face / person, G = sky
        sb.append("vec3 s0=S(x,y);float l0=dot(s0,YW);\n")
        // edge-preserving 3x3 bilateral denoise (wider tolerance in shadows, gentler on faces) + cored sharpening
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
        sb.append("vec3 c=sum/ws;bl*=0.25;\n")
        sb.append("float dls=dot(c,YW)-dot(bl,YW);dls=sign(dls)*max(0.0,abs(dls)-0.006);\n")
        sb.append("c+=vec3(dls*uSharp*1.2*smoothstep(0.08,0.35,l0));\n")
        sb.append(chromaDnGlsl())
        // colour fidelity: chromaticity of the plain weighted average, brightness of the pyramid result
        sb.append("vec3 nv=texture(uN1,puv).rgb;float yn=max(dot(nv,YW),0.03);float yf0=max(dot(c,YW),0.0);\n")
        // the pyramid result may differ from the plain weighted average, but only by a bounded amount: beyond that it is ringing / a speck
        sb.append("float yf=clamp(yf0,max(yn-0.16,0.0),yn+0.16);c*=yf/max(yf0,0.0001);\n")
        sb.append("c=mix(c,nv*clamp(yf/yn,0.0,3.0),uChroma);\n")
        // tone finish (same curve as MertensTone.argb)
        sb.append("float y0=dot(c,YW);float yc=clamp(y0,0.0,1.0);\n")
        sb.append("float v=clamp((yc-uTone.x)/(uTone.y-uTone.x),0.0,1.0);\n")
        sb.append("float y1=clamp(v-uTone.z*sin(6.2831853*v)/6.2831853,0.0,1.0);\n")
        sb.append("vec3 d=(c-y0)*uSat;float hi=max(d.r,max(d.g,d.b));float lo=min(d.r,min(d.g,d.b));float s=1.0;\n")
        sb.append("if(y1+hi>1.0&&hi>0.000001)s=min(s,(1.0-y1)/hi);\n")
        sb.append("if(y1+lo<0.0&&lo<-0.000001)s=min(s,y1/(-lo));\n")
        sb.append("d*=s;\n")
        sb.append("float n=fract(sin(dot(vec2(mod(x,1024.0),mod(y,1024.0)),vec2(12.9898,78.233)))*43758.5453)-0.5;\n")
        sb.append("vec3 o=clamp(floor((y1+d)*255.0+0.5+n),0.0,255.0)/255.0;\n")
        sb.append("fragColor=vec4(o.b,o.g,o.r,1.0);}\n") // read back as little-endian ints = ARGB
        return sb.toString()
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, src)
        GLES30.glCompileShader(s)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            android.util.Log.w("IrisCam", "pyramid shader: " + GLES30.glGetShaderInfoLog(s))
            GLES30.glDeleteShader(s)
            return 0
        }
        return s
    }

    private fun program(fs: String): Int {
        val v = compile(GLES30.GL_VERTEX_SHADER, VS)
        val f = compile(GLES30.GL_FRAGMENT_SHADER, fs)
        if (v == 0 || f == 0) return 0
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, v)
        GLES30.glAttachShader(p, f)
        GLES30.glLinkProgram(p)
        GLES30.glDeleteShader(v)
        GLES30.glDeleteShader(f)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) { GLES30.glDeleteProgram(p); return 0 }
        return p
    }

    private fun newTex(w: Int, h: Int, internal: Int, format: Int, type: Int, linear: Boolean, data: java.nio.Buffer? = null): Int {
        val id = IntArray(1)
        GLES30.glGenTextures(1, id, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, id[0])
        val f = if (linear) GLES30.GL_LINEAR else GLES30.GL_NEAREST
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, f)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, f)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, internal, w, h, 0, format, type, data)
        return id[0]
    }

    fun render(src: Array<MertensSource>, prep: MertensPrepared, rot: Int, out: Bitmap): Boolean {
        val count = prep.count
        if (count < 2 || src.size != count) return false
        val fw = src[0].width
        val fh = src[0].height
        if (fw.toLong() * fh > 20_000_000L) return false // bigger pictures use the lighter strip blend
        val w = prep.w
        val h = prep.h
        val sx = fw.toFloat() / w
        val sy = fh.toFloat() / h

        var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var context: EGLContext = EGL14.EGL_NO_CONTEXT
        var surface: EGLSurface = EGL14.EGL_NO_SURFACE
        val progs = ArrayList<Int>()
        val texs = HashSet<Int>()
        var fbo = 0
        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) return false
            val ver = IntArray(2)
            if (!EGL14.eglInitialize(display, ver, 0, ver, 1)) return false
            val cfgAttr = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, 0x0040, // EGL_OPENGL_ES3_BIT_KHR
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE
            )
            val cfgs = arrayOfNulls<EGLConfig>(1)
            val nc = IntArray(1)
            if (!EGL14.eglChooseConfig(display, cfgAttr, 0, cfgs, 0, 1, nc, 0) || nc[0] == 0) return false
            context = EGL14.eglCreateContext(display, cfgs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
            surface = EGL14.eglCreatePbufferSurface(display, cfgs[0], intArrayOf(EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE), 0)
            if (context == EGL14.EGL_NO_CONTEXT || surface == EGL14.EGL_NO_SURFACE || !EGL14.eglMakeCurrent(display, surface, surface, context)) return false

            val ext = GLES20.glGetString(GLES20.GL_EXTENSIONS) ?: ""
            if (!ext.contains("GL_EXT_color_buffer_float") && !ext.contains("GL_EXT_color_buffer_half_float")) return false
            val maxTex = IntArray(1)
            GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, maxTex, 0)
            if (maxOf(fw, fh) > maxTex[0]) return false

            // pyramid geometry (level 0 = full size)
            val lv = ArrayList<IntArray>()
            var cw = fw; var ch = fh
            lv.add(intArrayOf(cw, ch))
            while (min(cw, ch) > 32 && lv.size < 10) { cw = (cw + 1) / 2; ch = (ch + 1) / 2; lv.add(intArrayOf(cw, ch)) }
            val top = lv.size - 1
            if (top < 2) return false

            val pDown = program(FS_DOWN).also { if (it != 0) progs.add(it) }
            val pAcc = program(FS_ACC).also { if (it != 0) progs.add(it) }
            val pColl = program(FS_COLL).also { if (it != 0) progs.add(it) }
            val pFin = program(finalShader()).also { if (it != 0) progs.add(it) }
            val pGl = program(FS_GLUMA).also { if (it != 0) progs.add(it) }
            if (pDown == 0 || pAcc == 0 || pColl == 0 || pFin == 0) return false

            val quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            quad.put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)).position(0)
            GLES30.glEnableVertexAttribArray(0)
            // copy the quad into GPU memory: a client-side buffer can be freed by the GC while later draws still read it
            val vbo = IntArray(1)
            GLES30.glGenBuffers(1, vbo, 0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo[0])
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, 8 * 4, quad, GLES30.GL_STATIC_DRAW)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, 0)

            val fb = IntArray(1)
            GLES30.glGenFramebuffers(1, fb, 0)
            fbo = fb[0]
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)

            fun half(w0: Int, h0: Int) = newTex(w0, h0, GLES30.GL_RGBA16F, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, true).also { texs.add(it) }
            fun del(t: Int) { if (texs.remove(t)) GLES30.glDeleteTextures(1, intArrayOf(t), 0) }
            fun target(tex: Int, tw: Int, th: Int) {
                GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0)
                GLES30.glViewport(0, 0, tw, th)
            }
            fun bind(unit: Int, tex: Int) { GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex) }
            fun clear() { GLES30.glClearColor(0f, 0f, 0f, 0f); GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT) }
            fun draw() = GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            fun u(p: Int, n: String) = GLES30.glGetUniformLocation(p, n)

            // result pyramid (level 0..top), the weighted average at half size, one frame's Gaussian pyramid (1..top)
            val rT = IntArray(top + 1) { half(lv[it][0], lv[it][1]) }
            val nT = half(lv[1][0], lv[1][1])
            val gT = IntArray(top + 1)
            for (l in 1..top) gT[l] = half(lv[l][0], lv[l][1])
            target(rT[0], lv[0][0], lv[0][1])
            if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) return false
            for (l in 0..top) { target(rT[l], lv[l][0], lv[l][1]); clear() }
            target(nT, lv[1][0], lv[1][1]); clear()

            // guide pyramid (reference frame luminance, one channel) + the reference luminance at working size
            var guided = pGl != 0 && prep.refLuma != null
            val gdT = IntArray(top + 1)
            var lumaTex = 0
            if (guided) {
                for (l in 0..top) gdT[l] = newTex(lv[l][0], lv[l][1], GLES30.GL_R16F, GLES30.GL_RED, GLES30.GL_HALF_FLOAT, true).also { texs.add(it) }
                GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
                val lb = ByteBuffer.allocateDirect(w * h).order(ByteOrder.nativeOrder())
                lb.put(prep.refLuma!!, 0, w * h).position(0)
                lumaTex = newTex(w, h, GLES30.GL_R8, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, false, lb).also { texs.add(it) }
            }
            val frameTex = newTex(fw, fh, GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, true).also { texs.add(it) }
            val wTex = newTex(w, h, GLES30.GL_R16F, GLES30.GL_RED, GLES30.GL_FLOAT, true).also { texs.add(it) }
            val wBuf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            val stripRows = (4_000_000 / fw).coerceIn(16, fh)
            val rowInts = IntArray(stripRows * fw)
            val rowUpload = ByteBuffer.allocateDirect(stripRows * fw * 4).order(ByteOrder.nativeOrder()).asIntBuffer()

            GLES30.glUseProgram(pDown)
            GLES30.glUniform1i(u(pDown, "uSrc"), 0)
            GLES30.glUseProgram(pAcc)
            GLES30.glUniform1i(u(pAcc, "uCur"), 0); GLES30.glUniform1i(u(pAcc, "uNext"), 1); GLES30.glUniform1i(u(pAcc, "uW"), 2)
            GLES30.glUniform1i(u(pAcc, "uGuide"), 3); GLES30.glUniform1i(u(pAcc, "uGL"), 4)
            GLES30.glUniform2f(u(pAcc, "uWork"), w.toFloat(), h.toFloat())

            val order = listOf(prep.ref) + (0 until count).filter { it != prep.ref }
            for (k in order) {
                // frame k, strip by strip, into the single full-size frame texture (the CPU never holds more than one strip)
                var y = 0
                while (y < fh) {
                    val y1 = min(fh, y + stripRows)
                    src[k].readRows(y, y1, rowInts)
                    rowUpload.clear(); rowUpload.put(rowInts, 0, (y1 - y) * fw); rowUpload.flip()
                    bind(0, frameTex)
                    GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, y, fw, y1 - y, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, rowUpload)
                    y = y1
                }
                // weights of frame k (working size) -> sampled bilinearly at every level
                wBuf.clear(); wBuf.put(prep.weights[k], 0, w * h); wBuf.flip()
                bind(2, wTex)
                GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R16F, w, h, 0, GLES30.GL_RED, GLES30.GL_FLOAT, wBuf)
                val fdx = prep.shifts[k][0] * sx
                val fdy = prep.shifts[k][1] * sy
                val cg = prep.colorGain?.get(k) ?: floatArrayOf(1f, 1f, 1f)
                val cs = prep.colorSat?.get(k) ?: 1f

                GLES30.glDisable(GLES30.GL_BLEND)
                if (k == prep.ref && guided) { // the reference frame comes first: build the guide pyramid from it
                    GLES30.glUseProgram(pGl)
                    GLES30.glUniform1i(u(pGl, "uSrc"), 0)
                    GLES30.glUniform2f(u(pGl, "uSize"), fw.toFloat(), fh.toFloat())
                    target(gdT[0], fw, fh)
                    if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) guided = false
                    else {
                        bind(0, frameTex)
                        draw()
                        GLES30.glUseProgram(pDown)
                        GLES30.glUniform3f(u(pDown, "uCg"), 1f, 1f, 1f); GLES30.glUniform1f(u(pDown, "uCs"), 1f)
                        GLES30.glUniform2f(u(pDown, "uShift"), 0f, 0f); GLES30.glUniform1f(u(pDown, "uBgr"), 0f)
                        for (l in 1..top) {
                            target(gdT[l], lv[l][0], lv[l][1])
                            bind(0, gdT[l - 1])
                            GLES30.glUniform2f(u(pDown, "uSrcSize"), lv[l - 1][0].toFloat(), lv[l - 1][1].toFloat())
                            GLES30.glUniform2f(u(pDown, "uDstSize"), lv[l][0].toFloat(), lv[l][1].toFloat())
                            draw()
                        }
                    }
                }
                // Gaussian pyramid of the (aligned) frame
                GLES30.glUseProgram(pDown)
                for (l in 1..top) {
                    val srcSize = lv[l - 1]
                    target(gT[l], lv[l][0], lv[l][1])
                    bind(0, if (l == 1) frameTex else gT[l - 1])
                    GLES30.glUniform2f(u(pDown, "uSrcSize"), srcSize[0].toFloat(), srcSize[1].toFloat())
                    GLES30.glUniform2f(u(pDown, "uDstSize"), lv[l][0].toFloat(), lv[l][1].toFloat())
                    GLES30.glUniform2f(u(pDown, "uShift"), if (l == 1) fdx else 0f, if (l == 1) fdy else 0f)
                    GLES30.glUniform1f(u(pDown, "uBgr"), if (l == 1) 1f else 0f)
                    GLES30.glUniform3f(u(pDown, "uCg"), cg[0], cg[1], cg[2]); GLES30.glUniform1f(u(pDown, "uCs"), cs)
                    draw()
                }
                // weighted Laplacian of every level added to the result pyramid
                GLES30.glUseProgram(pAcc)
                GLES30.glEnable(GLES30.GL_BLEND)
                GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE)
                for (l in 0..top) {
                    target(rT[l], lv[l][0], lv[l][1])
                    bind(0, if (l == 0) frameTex else gT[l])
                    bind(1, if (l < top) gT[l + 1] else gT[l])
                    bind(2, wTex)
                    val useGuide = guided && lv[l][0] * 2 >= w // only the fine levels need edge-aware weights
                    if (useGuide) { bind(3, gdT[l]); bind(4, lumaTex) }
                    GLES30.glUniform1f(u(pAcc, "uGuided"), if (useGuide) 1f else 0f)
                    GLES30.glUniform2f(u(pAcc, "uSize"), lv[l][0].toFloat(), lv[l][1].toFloat())
                    GLES30.glUniform2f(u(pAcc, "uShift"), if (l == 0) fdx else 0f, if (l == 0) fdy else 0f)
                    GLES30.glUniform1f(u(pAcc, "uBgr"), if (l == 0) 1f else 0f)
                    GLES30.glUniform1f(u(pAcc, "uTop"), if (l == top) 1f else 0f)
                    GLES30.glUniform3f(u(pAcc, "uCg"), cg[0], cg[1], cg[2]); GLES30.glUniform1f(u(pAcc, "uCs"), cs)
                    draw()
                }
                // plain weighted average at half size (colour reference)
                target(nT, lv[1][0], lv[1][1])
                bind(0, gT[1]); bind(1, gT[1]); bind(2, wTex)
                val useGuide1 = guided && lv[1][0] * 2 >= w
                if (useGuide1) { bind(3, gdT[1]); bind(4, lumaTex) }
                GLES30.glUniform1f(u(pAcc, "uGuided"), if (useGuide1) 1f else 0f)
                GLES30.glUniform2f(u(pAcc, "uSize"), lv[1][0].toFloat(), lv[1][1].toFloat())
                GLES30.glUniform2f(u(pAcc, "uShift"), 0f, 0f)
                GLES30.glUniform1f(u(pAcc, "uBgr"), 0f)
                GLES30.glUniform1f(u(pAcc, "uTop"), 1f)
                draw()
                GLES30.glDisable(GLES30.GL_BLEND)
            }
            // the input-side memory is no longer needed
            del(frameTex); del(wTex)
            if (lumaTex != 0) del(lumaTex)
            for (l in 0..top) if (gdT[l] != 0) del(gdT[l])
            for (l in 1..top) del(gT[l])
            if (GLES30.glGetError() != GLES30.GL_NO_ERROR) return false

            // collapse: C[l] = R[l] + up(C[l+1]), down to level 1 (level 0 is added in the final pass)
            GLES30.glUseProgram(pColl)
            GLES30.glUniform1i(u(pColl, "uR"), 0); GLES30.glUniform1i(u(pColl, "uC"), 1)
            val cT = IntArray(top + 1)
            for (l in top - 1 downTo 1) {
                cT[l] = half(lv[l][0], lv[l][1])
                target(cT[l], lv[l][0], lv[l][1])
                bind(0, rT[l]); bind(1, if (l + 1 == top) rT[top] else cT[l + 1])
                GLES30.glUniform2f(u(pColl, "uSize"), lv[l][0].toFloat(), lv[l][1].toFloat())
                draw()
                if (l + 1 < top) del(cT[l + 1])
            }
            for (l in 2..top) del(rT[l])
            del(rT[1])
            val c1 = cT[1]
            val r0 = rT[0]

            // face / sky masks (working size, bilinear): R = face / person, G = sky
            val maskBuf = ByteBuffer.allocateDirect(if (prep.maskBytes != null) w * h * 4 else 4).order(ByteOrder.nativeOrder())
            maskBuf.put(prep.maskBytes ?: ByteArray(4)).position(0)
            val mTex = (if (prep.maskBytes != null) newTex(w, h, GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, true, maskBuf)
                        else newTex(1, 1, GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, true, maskBuf)).also { texs.add(it) }

            // final pass, a band of rows at a time (rotated while it is written)
            val outRows = (4_000_000 / fw).coerceIn(16, fh)
            val sw = if (rot == 90 || rot == 270) outRows else fw
            val shh = if (rot == 90 || rot == 270) fw else outRows
            val outTex = newTex(sw, shh, GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, false).also { texs.add(it) }
            GLES30.glUseProgram(pFin)
            GLES30.glUniform1i(u(pFin, "uR0"), 0); GLES30.glUniform1i(u(pFin, "uC1"), 1); GLES30.glUniform1i(u(pFin, "uN1"), 2); GLES30.glUniform1i(u(pFin, "uM"), 3)
            bind(0, r0); bind(1, c1); bind(2, nT); bind(3, mTex)
            GLES30.glUniform2f(u(pFin, "uFull"), fw.toFloat(), fh.toFloat())
            GLES30.glUniform1f(u(pFin, "uRot"), rot.toFloat())
            val tone = prep.tone
            GLES30.glUniform4f(u(pFin, "uTone"), tone.black, tone.white, tone.sCurve, 0f)
            GLES30.glUniform1f(u(pFin, "uSat"), tone.sat)
            GLES30.glUniform1f(u(pFin, "uDn"), prep.denoise)
            GLES30.glUniform1f(u(pFin, "uSharp"), prep.sharpen)
            GLES30.glUniform1f(u(pFin, "uChroma"), prep.chromaKeep)
            GLES30.glUniform1f(u(pFin, "uCDn"), prep.chromaDn)
            val readBuf = ByteBuffer.allocateDirect(sw * shh * 4).order(ByteOrder.nativeOrder())
            val outInts = IntArray(sw * shh)
            var y0 = 0
            while (y0 < fh) {
                val y1 = min(fh, y0 + outRows)
                val r = y1 - y0
                val ow = if (rot == 90 || rot == 270) r else fw
                val oh = if (rot == 90 || rot == 270) fw else r
                target(outTex, ow, oh)
                GLES30.glUniform1f(u(pFin, "uY0"), y0.toFloat())
                GLES30.glUniform1f(u(pFin, "uR"), r.toFloat())
                draw()
                readBuf.clear()
                GLES30.glReadPixels(0, 0, ow, oh, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, readBuf)
                if (GLES30.glGetError() != GLES30.GL_NO_ERROR) return false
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
            android.util.Log.w("IrisCam", "GPU pyramid Mertens failed, using the strip blend", t)
            return false
        } finally {
            try {
                if (display != EGL14.EGL_NO_DISPLAY && context != EGL14.EGL_NO_CONTEXT) {
                    if (fbo != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
                    if (texs.isNotEmpty()) GLES30.glDeleteTextures(texs.size, texs.toIntArray(), 0)
                    progs.forEach { GLES30.glDeleteProgram(it) }
                }
            } catch (_: Throwable) {
            }
            try {
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                    if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                    EGL14.eglTerminate(display)
                }
            } catch (_: Throwable) {
            }
        }
    }
}
