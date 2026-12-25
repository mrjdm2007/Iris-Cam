package com.example.videocam

import android.graphics.Bitmap
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.pow

/**
 * Photo-only "eye radial blur": a subtle blur that grows gently with distance from the eye. Two blur strengths are
 * blended in through smooth radial masks (a mild one starting early, a stronger one starting later), so there is no
 * edge and nothing looks cut out. Both blends run on the GPU.
 */
object PhotoEyeBlur {
    private fun smooth(e0: Float, e1: Float, v: Float): Float {
        val t = ((v - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** [ex], [ey]: the eye as a fraction of the upright picture (0,0 = top left). Returns a new bitmap, or null if the GPU path failed. */
    fun apply(src: Bitmap, ex: Float, ey: Float): Bitmap? {
        if (src.isRecycled || src.width < 16 || src.height < 16) return null
        val mw = 192
        val mh = (mw.toFloat() * src.height / src.width).toInt().coerceAtLeast(8)
        val w = src.width.toFloat(); val h = src.height.toFloat()
        val cx = ex.coerceIn(0f, 1f) * w; val cy = ey.coerceIn(0f, 1f) * h
        val maxD = max(max(hypot(cx, cy), hypot(w - cx, cy)), max(hypot(cx, h - cy), hypot(w - cx, h - cy)))
        val keep1 = FloatArray(mw * mh) // 1 = keep the sharp picture
        val keep2 = FloatArray(mw * mh)
        for (y in 0 until mh) for (x in 0 until mw) {
            val d = hypot((x + 0.5f) / mw * w - cx, (y + 0.5f) / mh * h - cy) / maxD
            keep1[y * mw + x] = 1f - smooth(0.13f, 0.60f, d)
            keep2[y * mw + x] = 1f - smooth(0.35f, 0.90f, d)
        }
        val scale = max(1f, max(src.width, src.height) / 3000f) // radius follows the picture size
        val blur1 = PhotoGpuProcessor.gaussianBlur(src, 8f * scale) ?: return null
        val blur2 = PhotoGpuProcessor.gaussianBlur(src, 30f * scale) ?: run { blur1.recycle(); return null }
        val o1 = PhotoGpuProcessor.blendPortrait(src, blur1, keep1, mw, mh)
        blur1.recycle()
        if (o1 == null) { blur2.recycle(); return null }
        val o2 = PhotoGpuProcessor.blendPortrait(o1, blur2, keep2, mw, mh)
        blur2.recycle()
        if (o2 == null) return o1
        o1.recycle()
        return o2
    }
}
