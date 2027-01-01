package com.example.videocam

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.view.Surface
import java.io.ByteArrayOutputStream

/**
 * Keeps the newest full-size frame of the running preview, so the shutter can save the picture that was already
 * taken when the finger landed. Frames arrive on [handler]; [take] must be called on that thread too.
 * [onBrightness] gets the average brightness (0..255) of some frames, for the fast-shutter auto exposure.
 */
class ZslBuffer(val width: Int, val height: Int, private val handler: Handler, private val onBrightness: (Float) -> Unit) {
    class Frame(val nv21: ByteArray, val width: Int, val height: Int) {
        /** The same pixels turned clockwise by 0, 90, 180 or 270 degrees (no quality loss). */
        fun rotated(degrees: Int): Frame {
            if (degrees != 90 && degrees != 180 && degrees != 270) return this
            val swap = degrees != 180
            val w = if (swap) height else width
            val h = if (swap) width else height
            val out = ByteArray(nv21.size)
            // [size] is the pair size: 1 for brightness, 2 for the interleaved colour plane
            fun turn(from: Int, sw: Int, sh: Int, size: Int) {
                var at = from
                val dw = if (swap) sh else sw
                val dh = if (swap) sw else sh
                for (y in 0 until dh) for (x in 0 until dw) {
                    val sx = when (degrees) { 90 -> y; 180 -> sw - 1 - x; else -> sw - 1 - y }
                    val sy = when (degrees) { 90 -> sh - 1 - x; 180 -> sh - 1 - y; else -> x }
                    val src = from + (sy * sw + sx) * size
                    out[at++] = nv21[src]
                    if (size == 2) out[at++] = nv21[src + 1]
                }
            }
            turn(0, width, height, 1)
            turn(width * height, width / 2, height / 2, 2)
            return Frame(out, w, h)
        }

        fun jpeg(quality: Int): ByteArray {
            val out = ByteArrayOutputStream(width * height / 4)
            YuvImage(nv21, ImageFormat.NV21, width, height, null).compressToJpeg(Rect(0, 0, width, height), quality, out)
            return out.toByteArray()
        }
    }

    private val reader = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, 4)
    private var latest: Image? = null
    private var previous: Image? = null
    private var count = 0
    private var closed = false

    val surface: Surface get() = reader.surface

    init {
        reader.setOnImageAvailableListener({ r ->
            if (closed) return@setOnImageAvailableListener
            val next = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            previous?.close()
            previous = latest
            latest = next
            if (++count % 5 == 0) onBrightness(brightness(next))
        }, handler)
    }

    private fun brightness(img: Image): Float {
        val plane = img.planes[0]
        val buf = plane.buffer
        var sum = 0L
        var n = 0
        var y = 0
        while (y < height) {
            var x = 0
            while (x < width) {
                sum += buf.get(y * plane.rowStride + x * plane.pixelStride).toInt() and 0xFF
                n++
                x += 64
            }
            y += 64
        }
        return if (n == 0) 0f else sum.toFloat() / n
    }

    /** Copies the newest frame that started at or before [pressNs] (camera clock), or null if none has arrived. */
    fun take(pressNs: Long): Frame? {
        val img = latest?.takeIf { it.timestamp <= pressNs } ?: previous ?: latest ?: return null
        val out = ByteArray(width * height * 3 / 2)
        val y = img.planes[0]
        val yBuf = y.buffer.duplicate()
        for (row in 0 until height) {
            yBuf.position(row * y.rowStride)
            yBuf.get(out, row * width, width)
        }
        // NV21 wants V and U interleaved; copy a row at a time whatever the planes' layout is
        var at = width * height
        val v = img.planes[2]
        val u = img.planes[1]
        val vBuf = v.buffer.duplicate()
        val uBuf = u.buffer.duplicate()
        val half = width / 2
        val vRow = ByteArray((half - 1) * v.pixelStride + 1)
        val uRow = ByteArray((half - 1) * u.pixelStride + 1)
        for (row in 0 until height / 2) {
            vBuf.position(row * v.rowStride)
            vBuf.get(vRow)
            uBuf.position(row * u.rowStride)
            uBuf.get(uRow)
            for (col in 0 until half) {
                out[at++] = vRow[col * v.pixelStride]
                out[at++] = uRow[col * u.pixelStride]
            }
        }
        return Frame(out, width, height)
    }

    fun close() {
        closed = true
        latest = null
        previous = null
        reader.close() // also releases the held image
    }
}
