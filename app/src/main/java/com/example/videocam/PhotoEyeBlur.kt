package com.example.videocam

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ComposeShader
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RadialGradient
import android.graphics.Shader
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.pow

/**
 * Photo-only "eye radial blur": a subtle blur that grows gently with distance from the eye. Two blur strengths are
 * blended in through smooth radial masks (a mild one starting early, a stronger one starting later), so there is no
 * edge and nothing looks cut out. Runs on the CPU canvas.
 */
object PhotoEyeBlur {
    /** User's intensity for photo and video: 0 = off, 1 = the standard look, 2 = double. */
    @Volatile var amount = 1f
    /** Portrait video: eye radial blur is the chosen effect, instead of background blur. */
    @Volatile var videoEye = false
    /** Transition sliders, 0..100: how gradual the change from sharp to blurred is. */
    @Volatile var eyeTransition = 50
    @Volatile var bgTransition = 0

    /** Video / preview: distance from the eye (fraction of the frame) where the blur starts and where it is full. */
    const val EYE_START = 0.07f
    fun eyeEnd() = EYE_START + 0.2f + eyeTransition / 100f * 0.8f
    fun eyeWeight(r: Float) = smooth(EYE_START, eyeEnd(), r)

    /** Softens a subject mask (0..1) in place with a box blur; [bgTransition] 0 leaves it untouched. */
    fun soften(mask: FloatArray, w: Int, h: Int) {
        val rad = (bgTransition / 100f * 0.03f * max(w, h)).toInt()
        if (rad < 1) return
        val tmp = FloatArray(mask.size)
        fun pass(src: FloatArray, dst: FloatArray, lines: Int, len: Int, step: Int, stride: Int) {
            for (l in 0 until lines) {
                var sum = 0f
                for (i in -rad..rad) sum += src[l * stride + i.coerceIn(0, len - 1) * step]
                for (i in 0 until len) {
                    dst[l * stride + i * step] = sum / (2 * rad + 1)
                    sum += src[l * stride + (i + rad + 1).coerceAtMost(len - 1) * step] - src[l * stride + (i - rad).coerceAtLeast(0) * step]
                }
            }
        }
        pass(mask, tmp, h, w, 1, w)
        pass(tmp, mask, w, h, w, 1)
    }

    private fun smooth(e0: Float, e1: Float, v: Float): Float {
        val t = ((v - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** Eye of the largest face in the upright photo, as fractions of it, or null. Call off the main thread. */
    fun findEye(src: Bitmap, hint: FloatArray? = null): FloatArray? = runCatching {
        val k = minOf(1f, 1280f / max(src.width, src.height))
        val small = Bitmap.createScaledBitmap(src, (src.width * k).toInt(), (src.height * k).toInt(), true)
        val detector = FaceDetection.getClient(
            FaceDetectorOptions.Builder().setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
                .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL).setMinFaceSize(0.05f).build()
        )
        try {
            val face = Tasks.await(detector.process(InputImage.fromBitmap(if (small.config == Bitmap.Config.ARGB_8888) small else small.copy(Bitmap.Config.ARGB_8888, false), 0)), 8, TimeUnit.SECONDS)
                .let { faces ->
                    faces.firstOrNull { hint != null && it.boundingBox.contains((hint[0] * small.width).toInt(), (hint[1] * small.height).toInt()) }
                        ?: faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }
                } ?: return@runCatching null
            val eyes = listOfNotNull(face.getLandmark(FaceLandmark.LEFT_EYE)?.position, face.getLandmark(FaceLandmark.RIGHT_EYE)?.position)
            val eye = eyes.minByOrNull { abs(it.x - (hint?.get(0) ?: 0.5f) * small.width) }
            val x = eye?.x ?: face.boundingBox.exactCenterX()
            val y = eye?.y ?: (face.boundingBox.top + face.boundingBox.height() * 0.4f)
            floatArrayOf(x / small.width, y / small.height, face.boundingBox.width().toFloat() / small.width)
        } finally {
            detector.close()
            if (small !== src) small.recycle()
        }
    }.getOrNull()

    /** 3x3-style box blur of a small copy, so it enlarges without blocks. */
    private fun soften(b: Bitmap, r: Int) {
        val w = b.width; val h = b.height
        var a = IntArray(w * h); b.getPixels(a, 0, w, 0, 0, w, h)
        var c = IntArray(w * h)
        for (horizontal in booleanArrayOf(true, false)) {
            for (y in 0 until h) for (x in 0 until w) {
                var rs = 0; var gs = 0; var bs = 0
                for (i in -r..r) {
                    val p = a[if (horizontal) y * w + (x + i).coerceIn(0, w - 1) else (y + i).coerceIn(0, h - 1) * w + x]
                    rs += (p shr 16) and 255; gs += (p shr 8) and 255; bs += p and 255
                }
                val n = 2 * r + 1
                c[y * w + x] = (0xFF shl 24) or ((rs / n) shl 16) or ((gs / n) shl 8) or (bs / n)
            }
            val t = a; a = c; c = t
        }
        b.setPixels(a, 0, w, 0, 0, w, h)
    }

    /**
     * [ex], [ey]: the eye as a fraction of the upright picture (0,0 = top left). Drawn on the CPU canvas with small
     * blurred copies, so it needs no GPU context and no extra full-size bitmaps. Draws into [src] when it is mutable.
     */
    fun apply(src: Bitmap, ex: Float, ey: Float, faceW: Float = 0f): Bitmap? {
        if (src.isRecycled || src.width < 16 || src.height < 16) return null
        val strength = amount
        if (strength <= 0f) return src
        val w = src.width.toFloat(); val h = src.height.toFloat()
        val cx = ex.coerceIn(0f, 1f) * w; val cy = ey.coerceIn(0f, 1f) * h
        val maxD = max(max(hypot(cx, cy), hypot(w - cx, cy)), max(hypot(cx, h - cy), hypot(w - cx, h - cy)))
        val inner = (faceW * w * 0.5f / maxD).coerceIn(0f, 0.3f) // the face stays mostly sharp
        // copy factor, box radius, where the level starts and where it is fully in. Many small, overlapping
        // steps in blur size, so the change reads as one continuous gradient
        val levels = listOf(
            floatArrayOf(2f, 1f, 0.04f, 0.44f), floatArrayOf(2f, 2f, 0.11f, 0.53f), floatArrayOf(4f, 2f, 0.21f, 0.63f),
            floatArrayOf(4f, 3f, 0.31f, 0.75f), floatArrayOf(8f, 2f, 0.42f, 0.88f), floatArrayOf(8f, 3f, 0.53f, 1.0f)
        )
        val scale = max(1f, max(src.width, src.height) / 4000f)
        // all copies come from the sharp picture, before it is drawn on
        var cur = src
        var factor = 1f
        val copies = levels.map { l ->
            while (factor < l[0]) {
                val next = Bitmap.createScaledBitmap(cur, max(1, cur.width / 2), max(1, cur.height / 2), true)
                if (cur !== src && cur !== next) cur.recycle()
                cur = next; factor *= 2f
            }
            val copy = cur.copy(Bitmap.Config.ARGB_8888, true)
            soften(copy, (l[1] * scale * max(1f, strength)).toInt()) // above 100 %: wider blur
            copy
        }
        if (cur !== src) cur.recycle()
        val out = if (src.isMutable) src else src.copy(src.config ?: Bitmap.Config.ARGB_8888, true) ?: return null
        val canvas = Canvas(out)
        copies.forEachIndexed { i, copy ->
            val stretch = 0.4f + eyeTransition / 100f * 1.2f // 1.0 at the middle of the slider
            val base = max(0.04f, inner)
            val from = base + (levels[i][2] - 0.04f) * stretch + 0.02f * i
            val to = from + (levels[i][3] - levels[i][2]) * stretch
            val picture = BitmapShader(copy, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            picture.setLocalMatrix(Matrix().apply { setScale(w / copy.width, h / copy.height) })
            // an S-curve sampled finely: no visible ring where a level begins or ends
            val stops = 16
            val at = FloatArray(stops + 1) { n -> if (n == 0) 0f else (from + (to - from) * (n - 1) / (stops - 1)) / to }
            val alpha = IntArray(stops + 1) { n -> if (n == 0) 0 else (smooth(0f, 1f, (n - 1f) / (stops - 1)) * 255f).toInt() shl 24 }
            val mask = RadialGradient(cx, cy, maxD * to, alpha, at, Shader.TileMode.CLAMP)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
            paint.shader = ComposeShader(picture, mask, PorterDuff.Mode.DST_IN)
            paint.alpha = (minOf(strength, 1f) * 255f).toInt() // below 100 %: mixed with the sharp picture
            canvas.drawRect(0f, 0f, w, h, paint)
            copy.recycle()
        }
        return out
    }
}
