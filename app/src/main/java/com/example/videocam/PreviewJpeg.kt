package com.example.videocam

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.RectF
import android.view.Surface
import kotlin.math.roundToInt
import android.view.TextureView
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The camera preview as JPEG pictures, the same method as the URL monitor. The picture keeps the preview's own
 * shape, so nothing is stretched. Three pictures are compressed at once to keep the frame rate up.
 */
class PreviewJpeg(private val tv: TextureView, private val shape: () -> Pair<Int, Int>) {
    private val upright = ThreadLocal<Bitmap>()
    // idle threads end by themselves, so a finished session leaves nothing behind
    private val pack = ThreadPoolExecutor(3, 3, 5, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>()).apply { allowCoreThreadTimeOut(true) }
    private val free = ConcurrentLinkedQueue<Bitmap>()
    private val busy = AtomicInteger(0)
    private var taken = 0L
    private var delivered = 0L

    /** False if nothing was captured. Otherwise [done] is called once, with null if the picture was dropped. */
    fun capture(longEdge: Int, quality: Int, done: (ByteArray?) -> Unit): Boolean {
        val (a, c) = shape()
        if (!tv.isAvailable || a <= 0 || c <= 0 || busy.get() >= 3) return false
        // The preview's own picture is always portrait-shaped, whatever the screen is doing; turn it afterwards.
        val h = minOf(longEdge, maxOf(a, c))
        val w = h * minOf(a, c) / maxOf(a, c)
        val turn = when (tv.display?.rotation) { Surface.ROTATION_90 -> 270f; Surface.ROTATION_180 -> 180f; Surface.ROTATION_270 -> 90f; else -> 0f }
        var b = free.poll()
        if (b == null || b.width != w || b.height != h) b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val picture: Bitmap = b
        if (runCatching { tv.getBitmap(picture) }.isFailure) return false
        busy.incrementAndGet()
        val number = ++taken
        pack.execute {
            var bytes: ByteArray? = null
            try {
                val out = streams.get() ?: ByteArrayOutputStream(250_000).also { streams.set(it) }
                out.reset()
                turned(picture, turn).compress(Bitmap.CompressFormat.JPEG, quality, out)
                bytes = out.toByteArray()
            } catch (_: Throwable) {
            }
            synchronized(this) { // never deliver an older picture after a newer one
                if (number > delivered) { delivered = number; done(bytes) } else done(null)
            }
            free.add(picture)
            busy.decrementAndGet()
        }
        return true
    }

    private val streams = ThreadLocal<ByteArrayOutputStream>()

    private fun turned(src: Bitmap, degrees: Float): Bitmap {
        if (degrees == 0f) return src
        val m = Matrix().apply { setRotate(degrees) }
        val box = RectF(0f, 0f, src.width.toFloat(), src.height.toFloat())
        m.mapRect(box)
        m.postTranslate(-box.left, -box.top)
        val w = box.width().roundToInt()
        val h = box.height().roundToInt()
        val out = upright.get()?.takeIf { it.width == w && it.height == h }
            ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { upright.set(it) }
        Canvas(out).drawBitmap(src, m, null)
        return out
    }
}
