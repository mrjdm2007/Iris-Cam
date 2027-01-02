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
class ZslBuffer(
    val width: Int, val height: Int, private val handler: Handler,
    private val capacity: Int, private val spacingNs: Long, private val onBrightness: (Float) -> Unit
) {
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
                val dw = if (swap) sh else sw
                val dh = if (swap) sw else sh
                // Each output line is a straight walk through the source. Small square tiles keep memory access close
                // together, and the bands run on several cores.
                val step = (when (degrees) { 90 -> -sw; 180 -> -1; else -> sw }) * size
                val bands = Perf.workers() * 2
                Perf.parallelFor(bands) { band ->
                    val end = dh * (band + 1) / bands
                    var ty = dh * band / bands
                    while (ty < end) {
                        var tx = 0
                        while (tx < dw) {
                            for (y in ty until minOf(ty + 64, end)) {
                                val start = when (degrees) { 90 -> (sh - 1) * sw + y; 180 -> (sh - 1 - y) * sw + sw - 1; else -> sw - 1 - y }
                                var src = from + start * size + tx * step
                                var at = from + (y * dw + tx) * size
                                for (x in tx until minOf(tx + 64, dw)) {
                                    out[at++] = nv21[src]
                                    if (size == 2) out[at++] = nv21[src + 1]
                                    src += step
                                }
                            }
                            tx += 64
                        }
                        ty += 64
                    }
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

    private val reader = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, capacity + 2)
    private val held = ArrayDeque<Image>() // cached frames, oldest first; nothing is done to them until a press
    private var pinned = 0 // frames handed to a press and not yet copied out
    private var takenNs = 0L
    private var count = 0
    private var closed = false

    val surface: Surface get() = reader.surface

    init {
        reader.setOnImageAvailableListener({ r ->
            if (closed) return@setOnImageAvailableListener
            val room = capacity - pinned
            if (room < 1) return@setOnImageAvailableListener
            while (held.size >= room + 1) held.removeFirst().close()
            val next = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            // keep the cache spread over the whole look-back time; the newest frame is always kept
            if (held.size >= 2 && held.last().timestamp - held[held.size - 2].timestamp < spacingNs) held.removeLast().close()
            if (held.size >= room) held.removeFirst().close()
            held.addLast(next)
            if (++count % 5 == 0) onBrightness(brightness(next)) // exposure check only: the shutter speed needs it
        }, handler)
    }

    /** Edge strength over the middle of the picture: higher means less blur. Sparse, so it is cheap on every frame. */
    private fun sharpness(img: Image): Long {
        val plane = img.planes[0]
        val buf = plane.buffer
        var sum = 0L
        for (y in height / 5 until height * 4 / 5 step 24) {
            val row = y * plane.rowStride
            for (x in width / 5 until width * 4 / 5 step 12) {
                val a = buf.get(row + x * plane.pixelStride).toInt() and 0xFF
                val b = buf.get(row + (x + 3) * plane.pixelStride).toInt() and 0xFF
                sum += kotlin.math.abs(a - b)
            }
        }
        return sum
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

    /**
     * Picks [count] frames from the [windowNs] before [pressNs], one from each equal slice of that time, taking the
     * sharpest in each. Each result copies its frame when called (on [handler]'s thread), so only one copy exists at a time.
     */
    fun claim(pressNs: Long, count: Int, windowNs: Long): List<() -> Frame?> {
        val from = pressNs - windowNs - 34_000_000L
        val near = held.filter { it.timestamp in from..pressNs && it.timestamp > takenNs }
        val slice = (pressNs - from) / count
        var picks = (0 until count).mapNotNull { i ->
            near.filter { minOf((it.timestamp - from) / slice, count - 1L) == i.toLong() }.maxByOrNull { sharpness(it) }
        }
        if (picks.isEmpty()) picks = listOfNotNull(held.lastOrNull { it.timestamp <= pressNs } ?: held.lastOrNull())
        picks.forEach { held.remove(it) }
        pinned += picks.size
        picks.lastOrNull()?.let { takenNs = it.timestamp }
        return picks.map { img ->
            {
                if (closed) null else try { copy(img) } finally { img.close(); pinned-- }
            }
        }
    }

    private fun copy(img: Image): Frame {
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
        val vStep = v.pixelStride // read once: each lookup is a call into the camera image
        val uStep = u.pixelStride
        val vStride = v.rowStride
        val uStride = u.rowStride
        val vRow = ByteArray((half - 1) * vStep + 1)
        val uRow = ByteArray((half - 1) * uStep + 1)
        for (row in 0 until height / 2) {
            vBuf.position(row * vStride)
            vBuf.get(vRow)
            uBuf.position(row * uStride)
            uBuf.get(uRow)
            for (col in 0 until half) {
                out[at++] = vRow[col * vStep]
                out[at++] = uRow[col * uStep]
            }
        }
        return Frame(out, width, height)
    }

    fun close() {
        closed = true
        held.clear()
        reader.close() // also releases the held image
    }
}
