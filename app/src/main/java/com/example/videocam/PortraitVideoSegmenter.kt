package com.example.videocam

import android.graphics.Bitmap
import android.os.Process
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.Segmenter
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenter
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Portrait video helper. Runs on small (256x256) frames and hands back a foreground mask.
 *
 * - People mode: ML Kit Selfie Segmentation, the fast video-oriented model (people only).
 * - Subject mode: ML Kit Subject Segmentation, which also finds objects and pets but is heavier.
 *
 * A small pool of workers (default two) analyses frames in parallel, so a slow frame doesn't hold up the next
 * one. ML Kit chooses its own internal thread count; this only adds parallel analyses. Results that arrive
 * out of order are dropped, and masks are smoothed over time so the blur doesn't flicker.
 */
class PortraitVideoSegmenter(
    private val subjectMode: Boolean,
    workers: Int = 2,
    /** Called off the GL thread with a raw 0..1 mask of [width] x [height] and the tag given to [submit]. */
    private val onMask: (mask: FloatArray, width: Int, height: Int, tag: Any?) -> Unit
) : PortraitSegmenter {
    private class Worker(
        val people: Segmenter?,
        val subject: SubjectSegmenter?,
        val exec: ExecutorService
    ) {
        @Volatile
        var busy = false
        var scratch: FloatArray? = null
    }

    private val pool: List<Worker> = List(workers.coerceIn(1, 3)) {
        Worker(
            Segmentation.getClient(
                SelfieSegmenterOptions.Builder()
                    .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE)
                    .enableRawSizeMask()
                    .build()
            ),
            if (subjectMode) SubjectSegmentation.getClient(
                SubjectSegmenterOptions.Builder().enableForegroundConfidenceMask().build()
            ) else null,
            Executors.newSingleThreadExecutor { r ->
                Thread {
                    try {
                        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
                    } catch (_: Throwable) {
                    }
                    r.run()
                }
            }
        )
    }

    @Volatile
    private var closed = false

    /** The ML Kit subject model comes from Google Play Services; phones without it (or before the module is downloaded) fail here: fall back to the bundled selfie model. */
    @Volatile
    private var subjectBroken = false

    /** Heavy model: turn the confidence mask into a refined continuous alpha matte (guided by the frame's own edges). */
    @Volatile
    override var refine = false
    private val lock = Any()
    private var submitted = 0L
    private var delivered = 0L

    /** True when every worker is still busy with an earlier frame. */
    override val isBusy: Boolean get() = pool.all { it.busy }

    /** Takes ownership of [bitmap]: it goes back to [MlFramePool] when the model is done with it. */
    override fun submit(bitmap: Bitmap, tag: Any?) {
        val worker = pool.firstOrNull { !it.busy }
        if (worker == null || closed) {
            MlFramePool.give(bitmap)
            return
        }
        worker.busy = true
        val seq = synchronized(lock) { ++submitted }
        try {
            val image = InputImage.fromBitmap(bitmap, 0)
            if (subjectMode && !subjectBroken && worker.subject != null) {
                worker.subject.process(image)
                    .addOnFailureListener(worker.exec) { subjectBroken = true }
                    .addOnSuccessListener(worker.exec) { result ->
                        try {
                            val fb = result.foregroundConfidenceMask?.duplicate()
                            if (fb != null) {
                                val n = bitmap.width * bitmap.height
                                if (fb.remaining() >= n) {
                                    val values = FloatArray(n)
                                    fb.get(values)
                                    if (refine) deliver(MatteRefiner.refineScaled(values, bitmap.width, bitmap.height, bitmap), bitmap.width, bitmap.height, seq, tag)
                                    else deliver(values, bitmap.width, bitmap.height, seq, tag)
                                }
                            }
                        } catch (_: Throwable) {
                        }
                    }
                    .addOnCompleteListener(worker.exec) {
                        MlFramePool.give(bitmap)
                        worker.busy = false
                    }
            } else {
                worker.people!!.process(image)
                    .addOnSuccessListener(worker.exec) { result ->
                        try {
                            val w = result.width
                            val h = result.height
                            val buf = result.buffer
                            buf.rewind()
                            val n = w * h
                            val values = worker.scratch?.takeIf { it.size == n } ?: FloatArray(n).also { worker.scratch = it }
                            for (i in 0 until n) values[i] = buf.float
                            if (refine) deliver(MatteRefiner.refineScaled(values, w, h, bitmap), bitmap.width, bitmap.height, seq, tag)
                            else deliver(values, w, h, seq, tag)
                        } catch (_: Throwable) {
                        }
                    }
                    .addOnCompleteListener(worker.exec) {
                        MlFramePool.give(bitmap)
                        worker.busy = false
                    }
            }
        } catch (_: Throwable) {
            MlFramePool.give(bitmap)
            worker.busy = false
        }
    }

    private fun deliver(values: FloatArray, w: Int, h: Int, seq: Long, tag: Any?) {
        synchronized(lock) {
            if (seq <= delivered) return // an older frame finished after a newer one
            delivered = seq
        }
        if (!closed) onMask(values, w, h, tag)
    }

    override fun close() {
        closed = true
        pool.forEach {
            try {
                it.people?.close()
                it.subject?.close()
            } catch (_: Throwable) {
            }
            it.exec.shutdown()
        }
    }
}

/**
 * Alpha matting by guided filtering: the model's soft person mask is re-fitted to the real edges of the frame
 * (a "guided filter", He et al.), which recovers hair strands and thin edges the network output smears.
 * [refine] works at the mask's own size (photos, light use); [refineScaled] is the Heavy video model: the 256 px mask
 * is lifted to the 512 px frame crop and refined at two scales (a wide pass for the outline, a tight pass for single
 * hair strands), so fine hair keeps a partial alpha instead of being cut away.
 */
object MatteRefiner {
    private const val RADIUS = 4
    private const val EPS = 0.0015f

    private fun box(src: FloatArray, w: Int, h: Int, r: Int, tmp: FloatArray, out: FloatArray) {
        for (y in 0 until h) {
            val row = y * w
            var sum = 0f
            for (x in 0..minOf(r, w - 1)) sum += src[row + x]
            for (x in 0 until w) {
                val lo = x - r - 1
                val hi = x + r
                if (hi < w && x > 0) sum += src[row + hi]
                if (lo >= 0) sum -= src[row + lo]
                val a = maxOf(0, x - r)
                val b = minOf(w - 1, x + r)
                tmp[row + x] = sum / (b - a + 1)
            }
        }
        for (x in 0 until w) {
            var sum = 0f
            for (y in 0..minOf(r, h - 1)) sum += tmp[y * w + x]
            for (y in 0 until h) {
                val lo = y - r - 1
                val hi = y + r
                if (hi < h && y > 0) sum += tmp[hi * w + x]
                if (lo >= 0) sum -= tmp[lo * w + x]
                val a = maxOf(0, y - r)
                val b = minOf(h - 1, y + r)
                out[y * w + x] = sum / (b - a + 1)
            }
        }
    }

    private fun luma(frame: Bitmap, w: Int, h: Int): FloatArray {
        val n = w * h
        val px = IntArray(n)
        frame.getPixels(px, 0, w, 0, 0, w, h)
        val g = FloatArray(n)
        for (i in 0 until n) {
            val p = px[i]
            g[i] = (0.2126f * ((p shr 16) and 0xFF) + 0.7152f * ((p shr 8) and 0xFF) + 0.0722f * (p and 0xFF)) / 255f
        }
        return g
    }

    // scratch buffers reused between frames (the segmenter worker runs one frame at a time), so no big allocations per frame
    private var scratchN = 0
    private var tmp = FloatArray(0)
    private var mI = FloatArray(0)
    private var mP = FloatArray(0)
    private var cII = FloatArray(0)
    private var cIP = FloatArray(0)
    private var prod = FloatArray(0)
    private var aBuf = FloatArray(0)
    private var bBuf = FloatArray(0)

    private fun ensure(n: Int) {
        if (scratchN == n) return
        scratchN = n
        tmp = FloatArray(n); mI = FloatArray(n); mP = FloatArray(n); cII = FloatArray(n)
        cIP = FloatArray(n); prod = FloatArray(n); aBuf = FloatArray(n); bBuf = FloatArray(n)
    }

    /** One guided-filter pass: returns the refined mask (not yet shaped). */
    private fun guided(mask: FloatArray, w: Int, h: Int, guide: FloatArray, radius: Int, eps: Float): FloatArray {
        val n = w * h
        ensure(n)
        box(guide, w, h, radius, tmp, mI)
        box(mask, w, h, radius, tmp, mP)
        for (i in 0 until n) prod[i] = guide[i] * guide[i]
        box(prod, w, h, radius, tmp, cII)
        for (i in 0 until n) prod[i] = guide[i] * mask[i]
        box(prod, w, h, radius, tmp, cIP)
        val a = aBuf
        val b = bBuf
        for (i in 0 until n) {
            val varI = cII[i] - mI[i] * mI[i]
            val ai = (cIP[i] - mI[i] * mP[i]) / (varI + eps)
            a[i] = ai
            b[i] = mP[i] - ai * mI[i]
        }
        box(a, w, h, radius, tmp, mI)
        box(b, w, h, radius, tmp, mP)
        val q = FloatArray(n)
        for (i in 0 until n) q[i] = mI[i] * guide[i] + mP[i]
        return q
    }

    @Synchronized
    fun refine(mask: FloatArray, w: Int, h: Int, frame: Bitmap, radius: Int = RADIUS, eps: Float = EPS) {
        val n = w * h
        if (mask.size < n || frame.width != w || frame.height != h) return
        val q = guided(mask, w, h, luma(frame, w, h), radius, eps)
        for (i in 0 until n) {
            val v = ((q[i] - 0.08f) / 0.84f).coerceIn(0f, 1f)
            val s = v * v * (3f - 2f * v)
            mask[i] = 0.55f * s + 0.45f * v
        }
    }

    /** Heavy model: mask of any size -> refined alpha at the frame's size (e.g. 512 x 512). */
    @Synchronized
    fun refineScaled(mask: FloatArray, mw: Int, mh: Int, frame: Bitmap): FloatArray {
        val w = frame.width
        val h = frame.height
        if (mask.size < mw * mh) return mask
        val up: FloatArray
        if (mw == w && mh == h) {
            up = mask.copyOf(w * h)
        } else {
            up = FloatArray(w * h)
            for (y in 0 until h) {
                val fy = ((y + 0.5f) * mh / h - 0.5f).coerceIn(0f, (mh - 1).toFloat())
                val y0 = fy.toInt()
                val y1 = minOf(y0 + 1, mh - 1)
                val wy = fy - y0
                for (x in 0 until w) {
                    val fx = ((x + 0.5f) * mw / w - 0.5f).coerceIn(0f, (mw - 1).toFloat())
                    val x0 = fx.toInt()
                    val x1 = minOf(x0 + 1, mw - 1)
                    val wx = fx - x0
                    val top = mask[y0 * mw + x0] + (mask[y0 * mw + x1] - mask[y0 * mw + x0]) * wx
                    val bot = mask[y1 * mw + x0] + (mask[y1 * mw + x1] - mask[y1 * mw + x0]) * wx
                    up[y * w + x] = top + (bot - top) * wy
                }
            }
        }
        val guide = luma(frame, w, h)
        val wide = guided(up, w, h, guide, maxOf(5, w / 85), 0.0005f)    // outline of head and body
        val fine = guided(up, w, h, guide, 2, 0.00012f)                   // single hair strands
        val out = FloatArray(w * h)
        for (i in 0 until w * h) {
            // strands: where the tight pass sees more subject than the wide pass, keep it (hair is thin and low in confidence)
            val q = maxOf(wide[i], 0.5f * (wide[i] + fine[i]) + 0.5f * maxOf(0f, fine[i] - wide[i]) * 1.4f)
            val v = ((q - 0.04f) / 0.90f).coerceIn(0f, 1f)
            val s = v * v * (3f - 2f * v)
            out[i] = 0.35f * s + 0.65f * v
        }
        return out
    }
}

/** A few reusable square frames for the segmentation passes, so the video pipeline doesn't allocate a bitmap per pass. */
object MlFramePool {
    private val free = ArrayList<Bitmap>()

    fun take(size: Int): Bitmap = synchronized(this) {
        val i = free.indexOfFirst { !it.isRecycled && it.width == size && it.height == size }
        if (i >= 0) free.removeAt(i) else null
    } ?: Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)

    fun give(b: Bitmap) {
        synchronized(this) {
            if (!b.isRecycled && b.isMutable && free.size < 4) { free.add(b); return }
        }
        b.recycle()
    }
}
