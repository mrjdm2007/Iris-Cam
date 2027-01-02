package com.example.videocam

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Draws the live subtitle onto a video frame. One per renderer, used only on its GL thread. */
class SubtitleBurn {
    private var program = 0
    private var texture = 0
    private var shown = ""
    private var wide = 0
    private var tall = 0
    private val quad = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder()).asFloatBuffer()

    fun draw(outW: Int, outH: Int) {
        val text = Speech.line
        if (!Speech.burnIn || text.isEmpty() || SystemClock.elapsedRealtime() - Speech.lineAt > 4000L) return
        if (program == 0) create()
        GLES20.glActiveTexture(GLES20.GL_TEXTURE7) // a unit the camera effects don't use
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        if (text != shown) upload(text, outW, outH) // only when the words change
        val w = wide * 2f / outW
        val bottom = -1f + 0.14f
        val top = bottom + tall * 2f / outH
        quad.position(0)
        quad.put(floatArrayOf(-w / 2, bottom, 0f, 1f, w / 2, bottom, 1f, 1f, -w / 2, top, 0f, 0f, w / 2, top, 1f, 0f))
        GLES20.glViewport(0, 0, outW, outH)
        GLES20.glUseProgram(program)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        val p = GLES20.glGetAttribLocation(program, "p")
        val t = GLES20.glGetAttribLocation(program, "t")
        quad.position(0); GLES20.glVertexAttribPointer(p, 2, GLES20.GL_FLOAT, false, 16, quad); GLES20.glEnableVertexAttribArray(p)
        quad.position(2); GLES20.glVertexAttribPointer(t, 2, GLES20.GL_FLOAT, false, 16, quad); GLES20.glEnableVertexAttribArray(t)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "s"), 7)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glDisableVertexAttribArray(p)
        GLES20.glDisableVertexAttribArray(t)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    private fun upload(text: String, outW: Int, outH: Int) {
        shown = text
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = minOf(outW, outH) * 0.045f; isFakeBoldText = true }
        val max = (outW * 0.86f).toInt()
        fun layout(s: String, width: Int) = StaticLayout.Builder.obtain(s, 0, s.length, paint, width).setAlignment(Layout.Alignment.ALIGN_CENTER).build()
        var s = text
        var box = layout(s, max)
        while (box.lineCount > 2) { // keep the newest two lines
            s = s.substring(box.getLineStart(1))
            box = layout(s, max)
        }
        var longest = 0f
        for (i in 0 until box.lineCount) longest = maxOf(longest, box.getLineWidth(i))
        val pad = paint.textSize * 0.5f
        val inner = minOf(max, longest.toInt() + 2)
        box = layout(s, inner)
        wide = inner + (pad * 2).toInt()
        tall = box.height + pad.toInt()
        val bmp = Bitmap.createBitmap(wide, tall, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawRoundRect(0f, 0f, wide.toFloat(), tall.toFloat(), pad, pad, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xA6000000.toInt() })
        c.translate(pad, pad / 2)
        box.draw(c)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
        bmp.recycle()
    }

    private fun create() {
        fun shader(type: Int, src: String) = GLES20.glCreateShader(type).also { GLES20.glShaderSource(it, src); GLES20.glCompileShader(it) }
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER, "attribute vec2 p;attribute vec2 t;varying vec2 v;void main(){v=t;gl_Position=vec4(p,0.0,1.0);}"))
        GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER, "precision mediump float;varying vec2 v;uniform sampler2D s;void main(){gl_FragColor=texture2D(s,v);}"))
        GLES20.glLinkProgram(program)
        val id = IntArray(1)
        GLES20.glGenTextures(1, id, 0)
        texture = id[0]
        GLES20.glActiveTexture(GLES20.GL_TEXTURE7)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        for ((k, v) in listOf(GLES20.GL_TEXTURE_MIN_FILTER to GLES20.GL_LINEAR, GLES20.GL_TEXTURE_MAG_FILTER to GLES20.GL_LINEAR,
            GLES20.GL_TEXTURE_WRAP_S to GLES20.GL_CLAMP_TO_EDGE, GLES20.GL_TEXTURE_WRAP_T to GLES20.GL_CLAMP_TO_EDGE)) GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, k, v)
    }
}
