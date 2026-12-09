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
) {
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
            if (subjectMode) null else Segmentation.getClient(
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
    private val lock = Any()
    private var submitted = 0L
    private var delivered = 0L

    /** True when every worker is still busy with an earlier frame. */
    val isBusy: Boolean get() = pool.all { it.busy }

    /** Takes ownership of [bitmap] (recycled when the model is done with it). */
    fun submit(bitmap: Bitmap, tag: Any? = null) {
        val worker = pool.firstOrNull { !it.busy }
        if (worker == null || closed) {
            bitmap.recycle()
            return
        }
        worker.busy = true
        val seq = synchronized(lock) { ++submitted }
        try {
            val image = InputImage.fromBitmap(bitmap, 0)
            if (subjectMode) {
                worker.subject!!.process(image)
                    .addOnSuccessListener(worker.exec) { result ->
                        try {
                            val fb = result.foregroundConfidenceMask?.duplicate()
                            if (fb != null) {
                                val n = bitmap.width * bitmap.height
                                if (fb.remaining() >= n) {
                                    val values = FloatArray(n)
                                    fb.get(values)
                                    deliver(values, bitmap.width, bitmap.height, seq, tag)
                                }
                            }
                        } catch (_: Throwable) {
                        }
                    }
                    .addOnCompleteListener(worker.exec) {
                        bitmap.recycle()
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
                            deliver(values, w, h, seq, tag)
                        } catch (_: Throwable) {
                        }
                    }
                    .addOnCompleteListener(worker.exec) {
                        bitmap.recycle()
                        worker.busy = false
                    }
            }
        } catch (_: Throwable) {
            bitmap.recycle()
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

    fun close() {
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
