package com.example.videocam

import android.graphics.Bitmap
import android.os.SystemClock
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.Segmenter
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenter
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Person cut-outs (foreground masks) for still photos.
 *
 * - [StandbyCutout] keeps a fresh mask of the live preview while the camera waits in photo mode (about 20 a second,
 *   only while a face is found), so half of the portrait work is already done when the shutter is pressed.
 * - [segmentSubject] is the one place a photo is segmented after the shot. Portrait blur, background colour shift
 *   and bokeh used to run the model three times each; now a photo is segmented at most once and the mask is shared.
 */
object CutoutCache {
    /** A foreground mask, 0..1 per pixel, [w] x [h], row 0 = top, upright like the picture. */
    class Cutout(
        val mask: FloatArray, val w: Int, val h: Int, val atMs: Long, val refined: Boolean = false,
        /** Native-resolution 8-bit alpha of the photo ([hiW] x [hiH]), made by HairMatte; null when the photo is small. */
        val hi: ByteArray? = null, val hiW: Int = 0, val hiH: Int = 0
    )

    /** Newest mask of the live preview. Null when no face has been seen for a moment. */
    @Volatile
    var standby: Cutout? = null

    /** The standby mask if it is younger than [maxAgeMs], else null. */
    fun fresh(maxAgeMs: Long = 800L): Cutout? {
        val c = standby ?: return null
        return if (SystemClock.elapsedRealtime() - c.atMs <= maxAgeMs) c else null
    }

    /** A mask can be reused for a picture of this size only if the shapes match (same orientation, same crop). */
    fun matches(c: Cutout, picW: Int, picH: Int): Boolean {
        if (picW < 2 || picH < 2) return false
        val a = c.w.toFloat() / c.h
        val b = picW.toFloat() / picH
        return abs(a - b) < 0.04f
    }

    private val subject: SubjectSegmenter by lazy {
        SubjectSegmentation.getClient(SubjectSegmenterOptions.Builder().enableForegroundConfidenceMask().build())
    }

    /** A private copy of [source] no larger than 1024 px, so segmentation can run on another thread while [source] is still being edited. */
    fun scaledForSeg(source: Bitmap): Bitmap {
        val scale = min(1f, 1024f / max(source.width, source.height))
        val w = max(1, (source.width * scale).roundToInt())
        val h = max(1, (source.height * scale).roundToInt())
        return if (w == source.width && h == source.height) source.copy(Bitmap.Config.ARGB_8888, false)
        else Bitmap.createScaledBitmap(source, w, h, true)
    }

    /** Subject Segmentation of a finished photo (down-scaled to 1024 px). Null when the model finds nothing. */
    fun segmentSubject(source: Bitmap): Cutout? {
        if (source.width < 16 || source.height < 16) return null
        val small = scaledForSeg(source)
        try {
            return segmentSmall(small)
        } finally {
            small.recycle()
        }
    }


    /**
     * Second look at the subject (photos). The first model pass sees the whole picture at about 1 MP, so a head is only
     * a few hundred pixels wide and hair comes out as mush. Here the subject's box (square, 25% margin) is cut out of
     * the FULL-size photo, scaled to [maxSide] px (never upscaled unless [exact]) and segmented again by [seg]; the new
     * mask replaces the first one inside the box (soft border). Returns the merged mask at up to 2x the first mask's
     * size, or null when it would not help (no subject, subject already fills the frame, model failed).
     */
    fun cropPass(photo: Bitmap, mask: FloatArray, mw: Int, mh: Int, maxSide: Int, exact: Boolean, seg: (Bitmap) -> FloatArray?): Cutout? {
        if (mw < 8 || mh < 8 || mask.size < mw * mh || photo.isRecycled) return null
        var x0 = mw; var x1 = -1; var y0 = mh; var y1 = -1
        for (y in 0 until mh) {
            val o = y * mw
            for (x in 0 until mw) if (mask[o + x] > 0.5f) {
                if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y
            }
        }
        if (x1 < x0 || y1 < y0) return null
        val pw = photo.width; val ph = photo.height
        val bw = (x1 + 1 - x0).toFloat() / mw * pw
        val bh = (y1 + 1 - y0).toFloat() / mh * ph
        val cx = (x0 + x1 + 1) / 2f / mw * pw
        val cy = (y0 + y1 + 1) / 2f / mh * ph
        val rs = (max(bw, bh) * 1.25f).roundToInt().coerceAtMost(min(pw, ph))
        if (rs < 64 || rs >= 0.9f * min(pw, ph)) return null // too small, or the subject already fills the frame
        val rx = (cx - rs / 2f).roundToInt().coerceIn(0, pw - rs)
        val ry = (cy - rs / 2f).roundToInt().coerceIn(0, ph - rs)
        val tgt = if (exact) maxSide else min(maxSide, rs)
        var crop: Bitmap? = null
        var scaled: Bitmap? = null
        val cm: FloatArray? = try {
            val c0 = Bitmap.createBitmap(photo, rx, ry, rs, rs)
            crop = c0
            val s0 = if (rs == tgt) c0 else HairMatte.scaleTo(c0, tgt, tgt)
            scaled = s0
            seg(s0)
        } catch (_: Throwable) {
            null
        } finally {
            if (scaled != null && scaled !== crop) scaled.recycle()
            crop?.recycle()
        }
        if (cm == null || cm.size < tgt * tgt) return null
        val gw = min(mw * 2, 2048)
        val gh = max(8, (gw.toLong() * mh / mw).toInt())
        val out = FloatArray(gw * gh)
        fun bil(a: FloatArray, w: Int, h: Int, fx0: Float, fy0: Float): Float {
            val fx = fx0.coerceIn(0f, w - 1f); val fy = fy0.coerceIn(0f, h - 1f)
            val xa = fx.toInt(); val ya = fy.toInt(); val xb = min(xa + 1, w - 1); val yb = min(ya + 1, h - 1)
            val tx = fx - xa; val ty = fy - ya
            val t = a[ya * w + xa] * (1 - tx) + a[ya * w + xb] * tx
            val b = a[yb * w + xa] * (1 - tx) + a[yb * w + xb] * tx
            return t * (1 - ty) + b * ty
        }
        for (y in 0 until gh) {
            val v = (y + 0.5f) / gh
            val py = v * ph
            val cv = (py - ry) / rs
            for (x in 0 until gw) {
                val u = (x + 0.5f) / gw
                var m = bil(mask, mw, mh, u * mw - 0.5f, v * mh - 0.5f)
                val cu = (u * pw - rx) / rs
                if (cu in 0f..1f && cv in 0f..1f) {
                    val c = bil(cm, tgt, tgt, cu * tgt - 0.5f, cv * tgt - 0.5f)
                    val e = min(min(cu, 1f - cu), min(cv, 1f - cv))
                    val wgt = (e / 0.06f).coerceIn(0f, 1f)
                    m += (c - m) * wgt
                }
                out[y * gw + x] = m.coerceIn(0f, 1f)
            }
        }
        return Cutout(out, gw, gh, SystemClock.elapsedRealtime())
    }

    /** Runs the model on an already scaled copy (see [scaledForSeg]); the caller recycles it. */
    fun segmentSmall(small: Bitmap): Cutout? {
        val w = small.width
        val h = small.height
        try {
            val result = Tasks.await(subject.process(InputImage.fromBitmap(Deep.to8(small), 0)), 60, TimeUnit.SECONDS)
            val buf = result.foregroundConfidenceMask?.duplicate() ?: return null
            val mask = FloatArray(w * h)
            if (buf.remaining() < mask.size) return null
            buf.get(mask)
            return Cutout(mask, w, h, SystemClock.elapsedRealtime())
        } catch (_: Throwable) {
            return null
        }
    }
}

/**
 * Live cut-outs for photo standby. [submit] takes a small upright copy of the preview and, when the previous one is
 * finished, runs ML Kit Selfie Segmentation (stream mode) on it and stores the mask in [CutoutCache.standby].
 */
class StandbyCutout {
    private val seg: Segmenter = Segmentation.getClient(
        SelfieSegmenterOptions.Builder().setDetectorMode(SelfieSegmenterOptions.STREAM_MODE).build()
    )
    private val busyFlag = AtomicBoolean(false)

    @Volatile
    private var closed = false

    val isBusy: Boolean get() = busyFlag.get()

    /** Takes ownership of [bmp] (recycled when the model is done). */
    fun submit(bmp: Bitmap) {
        if (closed || !busyFlag.compareAndSet(false, true)) {
            bmp.recycle()
            return
        }
        try {
            seg.process(InputImage.fromBitmap(bmp, 0))
                .addOnSuccessListener { r ->
                    try {
                        val w = r.width
                        val h = r.height
                        val buf = r.buffer
                        buf.rewind()
                        val m = FloatArray(w * h)
                        for (i in m.indices) m[i] = buf.float
                        if (!closed) CutoutCache.standby = CutoutCache.Cutout(m, w, h, SystemClock.elapsedRealtime())
                    } catch (_: Throwable) {
                    }
                }
                .addOnCompleteListener {
                    bmp.recycle()
                    busyFlag.set(false)
                }
        } catch (_: Throwable) {
            bmp.recycle()
            busyFlag.set(false)
        }
    }

    fun close() {
        closed = true
        CutoutCache.standby = null
        try {
            seg.close()
        } catch (_: Throwable) {
        }
    }
}
