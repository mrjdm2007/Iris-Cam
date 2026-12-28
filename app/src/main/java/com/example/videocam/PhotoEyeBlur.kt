package com.example.videocam

import android.graphics.Bitmap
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
 * edge and nothing looks cut out. Both blends run on the GPU.
 */
object PhotoEyeBlur {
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
            val face = Tasks.await(detector.process(InputImage.fromBitmap(small, 0)), 8, TimeUnit.SECONDS)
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

    /** [ex], [ey]: the eye as a fraction of the upright picture (0,0 = top left). Returns a new bitmap, or null if the GPU path failed. */
    fun apply(src: Bitmap, ex: Float, ey: Float, faceW: Float = 0f): Bitmap? {
        if (src.isRecycled || src.width < 16 || src.height < 16) return null
        val mw = 192
        val mh = (mw.toFloat() * src.height / src.width).toInt().coerceAtLeast(8)
        val w = src.width.toFloat(); val h = src.height.toFloat()
        val cx = ex.coerceIn(0f, 1f) * w; val cy = ey.coerceIn(0f, 1f) * h
        val maxD = max(max(hypot(cx, cy), hypot(w - cx, cy)), max(hypot(cx, h - cy), hypot(w - cx, h - cy)))
        // three strengths fade in one after another with wide overlaps, so the blur builds up gradually
        val scale = max(1f, max(src.width, src.height) / 3000f) // radius follows the picture size
        val levels = listOf(Triple(5f, 0.08f, 0.45f), Triple(14f, 0.28f, 0.70f), Triple(32f, 0.50f, 1.0f))
        var out: Bitmap = src
        val inner = (faceW * w * 0.7f / maxD).coerceAtMost(0.4f) // the whole face stays sharp
        for ((radius, from, to) in levels) {
            val keep = FloatArray(mw * mh) // 1 = keep the sharper picture
            for (y in 0 until mh) for (x in 0 until mw) {
                val d = hypot((x + 0.5f) / mw * w - cx, (y + 0.5f) / mh * h - cy) / maxD
                keep[y * mw + x] = 1f - smooth(max(from, inner), max(to, inner + 0.35f), d)
            }
            val blur = PhotoGpuProcessor.gaussianBlur(src, radius * scale)
            val next = blur?.let { PhotoGpuProcessor.blendPortrait(out, it, keep, mw, mh) }
            blur?.recycle()
            if (next == null) return if (out === src) null else out
            if (out !== src) out.recycle()
            out = next
        }
        return out
    }
}
