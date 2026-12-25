package com.example.videocam

import android.opengl.GLES20

/** Small GL helpers shared by the preview and recorder renderers (ES 2.0 contexts). */
object GlUtil {
    private const val HALF_FLOAT_OES = 0x8D61

    /** True when RGBA half-float textures can be rendered to AND sampled with linear filtering. Needs a current context. */
    fun halfFloatTargets(): Boolean {
        val ext = GLES20.glGetString(GLES20.GL_EXTENSIONS) ?: return false
        return ext.contains("GL_EXT_color_buffer_half_float") &&
            ext.contains("GL_OES_texture_half_float") &&
            ext.contains("GL_OES_texture_half_float_linear")
    }

    /**
     * Colour target for intermediate passes. Tries RGBA16F first (no 8-bit banding in blurred skies / shadows) and falls
     * back to RGBA8 when the GPU refuses it. Returns [fbo, tex, 1 if half-float]. Leaves no framebuffer bound.
     */
    fun createTarget(w: Int, h: Int, allowHalf: Boolean = true): IntArray? {
        val tryHalf = allowHalf && halfFloatTargets()
        for (half in if (tryHalf) booleanArrayOf(true, false) else booleanArrayOf(false)) {
            val fb = IntArray(1)
            val tx = IntArray(1)
            GLES20.glGenFramebuffers(1, fb, 0)
            GLES20.glGenTextures(1, tx, 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tx[0])
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA,
                if (half) HALF_FLOAT_OES else GLES20.GL_UNSIGNED_BYTE, null
            )
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fb[0])
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, tx[0], 0)
            val ok = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            if (ok) return intArrayOf(fb[0], tx[0], if (half) 1 else 0)
            GLES20.glDeleteFramebuffers(1, fb, 0)
            GLES20.glDeleteTextures(1, tx, 0)
        }
        return null
    }

    /** Blur pre-pass fragment shader (spiral disc, highp). The source is sampled in raw texture space. */
    const val BLUR_VS = "attribute vec2 aP;varying vec2 vUv;void main(){gl_Position=vec4(aP,0.0,1.0);vUv=aP*0.5+0.5;}"
    const val BLUR_FS = "#extension GL_OES_EGL_image_external : require\n" +
        "#ifdef GL_FRAGMENT_PRECISION_HIGH\nprecision highp float;\n#else\nprecision mediump float;\n#endif\nvarying vec2 vUv;uniform samplerExternalOES sTex;" +
        "uniform vec2 uTexel;uniform float uRad;uniform float uTaps;" +
        "void main(){vec3 acc=texture2D(sTex,vUv).rgb;" +
        "for(int i=0;i<12;i++){if(float(i)>=uTaps)break;" +
        "float a=float(i)*2.39996;float r=uRad*sqrt((float(i)+0.5)/uTaps);" +
        "acc+=texture2D(sTex,vUv+vec2(cos(a),sin(a))*r*uTexel).rgb;}" +
        "gl_FragColor=vec4(acc/(uTaps+1.0),1.0);}"

    private var lutHalfOk: Boolean? = null

    /** Upload the LUT strip into the currently bound GL_TEXTURE_2D: half float when sampleable + linear, else RGBA8. */
    fun uploadLutTexture(d: CineLut.Data) {
        val w = d.n * d.n
        if (lutHalfOk == null) {
            val ext = GLES20.glGetString(GLES20.GL_EXTENSIONS) ?: ""
            lutHalfOk = android.os.Build.VERSION.SDK_INT >= 26 && ext.contains("GL_OES_texture_half_float") && ext.contains("GL_OES_texture_half_float_linear")
        }
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        if (lutHalfOk == true) {
            val hs = d.half
            val bb = java.nio.ByteBuffer.allocateDirect(hs.size * 2).order(java.nio.ByteOrder.nativeOrder())
            bb.asShortBuffer().put(hs)
            bb.position(0)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, d.n, 0, GLES20.GL_RGBA, HALF_FLOAT_OES, bb)
            if (GLES20.glGetError() == GLES20.GL_NO_ERROR) return
            lutHalfOk = false
        }
        val bb = java.nio.ByteBuffer.allocateDirect(d.strip.size).order(java.nio.ByteOrder.nativeOrder())
        bb.put(d.strip).position(0)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, d.n, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, bb)
    }
}
