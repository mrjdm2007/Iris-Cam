package com.example.videocam

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import android.view.TextureView
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * One small GPU readback shared by every analysis consumer (eye tracker, histogram, peaking, false colour, smart focus,
 * cut-out). [PreviewRenderer] renders the finished preview picture into a tiny FBO and reads it back at most ~15x/s,
 * and only while somebody asked for it in the last 1.5 s. Consumers call [fill] instead of `TextureView.getBitmap`,
 * which composites the whole view and allocates on every call. Falls back to `getBitmap` when no frame is cached.
 */
object PreviewGrab {
    const val MAX_W = 640

    /** Read by the renderer: widest request in the last 2 s (0 = nobody wants frames). */
    @Volatile var wantW = 0
        private set
    @Volatile private var wantStamp = 0L
    @Volatile private var lastAsk = 0L

    private val lock = Any()
    private var tmp: Bitmap? = null
    private var gw = 0
    private var gh = 0
    private var gotMs = 0L
    private var cache: ByteArray? = null
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val srcR = Rect()
    private val dstR = Rect()

    fun wanted(now: Long): Boolean = wantW > 0 && now - lastAsk < 1500L

    /** Renderer thread: store a finished readback (rows are bottom-up as read from GL; flipped here). */
    fun publish(src: ByteBuffer, w: Int, h: Int) {
        synchronized(lock) {
            val n = w * h * 4
            var c = cache
            if (c == null || c.size != n) { c = ByteArray(n); cache = c }
            val row = w * 4
            src.position(0)
            for (y in 0 until h) {
                src.position(y * row)
                src.get(c, (h - 1 - y) * row, row)
            }
            gw = w; gh = h
            gotMs = SystemClock.elapsedRealtime()
        }
    }

    /** Ask the renderer to keep frames coming, ahead of a [latest] call. */
    fun ask(w: Int) {
        val now = SystemClock.elapsedRealtime()
        lastAsk = now
        wantStamp = now
        wantW = maxOf(wantW, w.coerceAtMost(MAX_W))
    }

    /** A copy of the newest frame read back from the renderer, or null if there is no recent one. */
    fun latest(): Bitmap? = synchronized(lock) {
        val c = cache
        if (c == null || SystemClock.elapsedRealtime() - gotMs > 300L) null
        else Bitmap.createBitmap(gw, gh, Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(ByteBuffer.wrap(c)) }
    }

    /** Fill [dst] with the current preview picture (same result as TextureView.getBitmap(dst), scaled to dst). */
    fun fill(tv: TextureView, dst: Bitmap) {
        val now = SystemClock.elapsedRealtime()
        lastAsk = now
        if (now - wantStamp > 2000L) wantW = dst.width.coerceAtMost(MAX_W) else wantW = maxOf(wantW, dst.width.coerceAtMost(MAX_W))
        wantStamp = now
        synchronized(lock) {
            val c = cache
            if (c != null && now - gotMs < 300L && gw >= dst.width && dst.width <= MAX_W &&
                abs(gw.toFloat() / gh - dst.width.toFloat() / dst.height) < 0.03f) {
                var t = tmp
                if (t == null || t.width != gw || t.height != gh) { t?.recycle(); t = Bitmap.createBitmap(gw, gh, Bitmap.Config.ARGB_8888); tmp = t }
                t!!.copyPixelsFromBuffer(ByteBuffer.wrap(c))
                if (gw == dst.width && gh == dst.height) {
                    dst.copyPixelsFromBuffer(ByteBuffer.wrap(c))
                } else {
                    srcR.set(0, 0, gw, gh); dstR.set(0, 0, dst.width, dst.height)
                    Canvas(dst).drawBitmap(t, srcR, dstR, paint)
                }
                return
            }
        }
        tv.getBitmap(dst) // nothing cached yet (first call, standby, photo mode): old path
    }
}
