package com.example.videocam

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Face / person and sky masks for the HDR fusion, built from models and data the app already has:
 * ML Kit face detection (bundled), the portrait cut-out when one exists, and a colour/position test for sky.
 * All masks come out at working size in SENSOR orientation (what [Mertens.prepare] sees).
 */
object HdrMasks {
    /** An upright (display-oriented) soft mask, row 0 = top. */
    class Upright(val data: FloatArray, val w: Int, val h: Int)

    private fun smooth(e0: Float, e1: Float, v: Float): Float {
        val t = ((v - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** Soft ellipses around every detected face of the (upright) reference frame. Null if nothing was found or detection failed. */
    fun faces(jpeg: ByteArray, rotDeg: Int): Upright? {
        var bmp: Bitmap? = null
        try {
            val bo = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bo)
            var sample = 1
            while (max(bo.outWidth, bo.outHeight) / (sample * 2) >= 800) sample *= 2
            val o = BitmapFactory.Options().apply { inSampleSize = sample }
            val raw = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, o) ?: return null
            bmp = if (rotDeg % 360 != 0) {
                val m = Matrix(); m.postRotate(rotDeg.toFloat())
                Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true).also { if (it !== raw) raw.recycle() }
            } else raw
            val det = FaceDetection.getClient(
                FaceDetectorOptions.Builder().setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST).setMinFaceSize(0.05f).build()
            )
            val faces = try { Tasks.await(det.process(InputImage.fromBitmap(bmp, 0)), 3, TimeUnit.SECONDS) } finally { det.close() }
            if (faces.isEmpty()) return null
            val w = bmp.width; val h = bmp.height
            val d = FloatArray(w * h)
            for (f in faces) {
                val b = f.boundingBox
                val cx = b.exactCenterX(); val cy = b.exactCenterY() + b.height() * 0.05f
                val rx = b.width() * 0.75f; val ry = b.height() * 0.85f
                val x0 = max(0, (cx - rx).toInt()); val x1 = min(w - 1, (cx + rx).toInt())
                val y0 = max(0, (cy - ry).toInt()); val y1 = min(h - 1, (cy + ry).toInt())
                for (y in y0..y1) for (x in x0..x1) {
                    val dx = (x - cx) / rx; val dy = (y - cy) / ry
                    val r = sqrt(dx * dx + dy * dy)
                    val v = 1f - smooth(0.55f, 1f, r)
                    if (v > d[y * w + x]) d[y * w + x] = v
                }
            }
            return Upright(d, w, h)
        } catch (_: Throwable) {
            return null
        } finally {
            bmp?.recycle()
        }
    }

    /** Max of two upright masks resampled to a common size (b scaled by [bScale]). Either may be null. */
    fun combine(a: Upright?, b: Upright?, bScale: Float): Upright? {
        if (a == null && b == null) return null
        if (b == null) return a
        if (a == null) return Upright(FloatArray(b.data.size) { b.data[it] * bScale }, b.w, b.h)
        val out = FloatArray(a.data.size)
        for (y in 0 until a.h) for (x in 0 until a.w) {
            val bx = ((x + 0.5f) / a.w * b.w).toInt().coerceIn(0, b.w - 1)
            val by = ((y + 0.5f) / a.h * b.h).toInt().coerceIn(0, b.h - 1)
            out[y * a.w + x] = max(a.data[y * a.w + x], b.data[by * b.w + bx] * bScale)
        }
        return Upright(out, a.w, a.h)
    }

    /** Upright mask -> working-size mask in sensor orientation (same rotation convention as MertensHdr's RotatingSink). */
    fun toSensor(m: Upright, rot: Int, ww: Int, wh: Int): FloatArray {
        val uw = if (rot == 90 || rot == 270) wh else ww
        val uh = if (rot == 90 || rot == 270) ww else wh
        val out = FloatArray(ww * wh)
        for (y in 0 until wh) for (x in 0 until ww) {
            val dx: Int; val dy: Int
            when (rot) {
                90 -> { dx = wh - 1 - y; dy = x }
                180 -> { dx = ww - 1 - x; dy = wh - 1 - y }
                270 -> { dx = y; dy = ww - 1 - x }
                else -> { dx = x; dy = y }
            }
            val mx = ((dx + 0.5f) / uw * m.w).toInt().coerceIn(0, m.w - 1)
            val my = ((dy + 0.5f) / uh * m.h).toInt().coerceIn(0, m.h - 1)
            out[y * ww + x] = m.data[my * m.w + mx]
        }
        return out
    }

    /**
     * Sky = bright, blue-leaning (or very bright and neutral), smooth areas in the upper part of the upright picture,
     * never on a person. Returns a soft 0..1 mask at working size in sensor orientation, or null if there is hardly any sky.
     */
    fun sky(px: IntArray, ww: Int, wh: Int, rot: Int, person: FloatArray?): FloatArray? {
        val n = ww * wh
        val out = FloatArray(n)
        val uw = if (rot == 90 || rot == 270) wh else ww
        val uh = if (rot == 90 || rot == 270) ww else wh
        var cnt = 0
        for (y in 0 until wh) for (x in 0 until ww) {
            val i = y * ww + x
            val q = px[i]
            val r = ((q shr 16) and 255) / 255f; val g = ((q shr 8) and 255) / 255f; val b = (q and 255) / 255f
            val l = 0.299f * r + 0.587f * g + 0.114f * b
            // vertical position in the upright picture (0 = top)
            val dy = when (rot) { 90 -> x; 180 -> wh - 1 - y; 270 -> ww - 1 - x; else -> y }
            val v = (dy + 0.5f) / uh
            val up = 1f - smooth(0.35f, 0.75f, v)
            val blue = smooth(0.02f, 0.12f, b - max(r, g * 0.92f))
            val bright = smooth(0.35f, 0.6f, l)
            val haze = smooth(0.82f, 0.95f, l) * (1f - smooth(0.04f, 0.12f, max(r, max(g, b)) - min(r, min(g, b)))) // overcast white sky
            var s = max(blue, haze * 0.8f) * bright * up
            if (person != null) s *= 1f - person[i]
            out[i] = s
            if (s > 0.3f) cnt++
        }
        if (cnt < n / 40) return null // under 2.5% of the picture
        // soften (3 box passes of radius 4) so the mask has no hard edges
        var a = out
        repeat(3) {
            val tmp = FloatArray(n)
            val r = 4
            for (y in 0 until wh) {
                var acc = 0f
                for (x in -r..r) acc += a[y * ww + x.coerceIn(0, ww - 1)]
                for (x in 0 until ww) {
                    tmp[y * ww + x] = acc / (2 * r + 1)
                    acc += a[y * ww + (x + r + 1).coerceAtMost(ww - 1)] - a[y * ww + (x - r).coerceAtLeast(0)]
                }
            }
            val t2 = FloatArray(n)
            for (x in 0 until ww) {
                var acc = 0f
                for (y in -r..r) acc += tmp[y.coerceIn(0, wh - 1) * ww + x]
                for (y in 0 until wh) {
                    t2[y * ww + x] = acc / (2 * r + 1)
                    acc += tmp[(y + r + 1).coerceAtMost(wh - 1) * ww + x] - tmp[(y - r).coerceAtLeast(0) * ww + x]
                }
            }
            a = t2
        }
        for (i in 0 until n) a[i] = smooth(0.15f, 0.7f, a[i])
        return a
    }
}
