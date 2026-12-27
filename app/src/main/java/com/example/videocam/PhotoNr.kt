package com.example.videocam

import android.graphics.Bitmap
import java.nio.ByteBuffer

/**
 * Noise reduction for pictures developed from RAW (Display P3), following Image > Noise reduction.
 * The camera's own hardware noise reduction only exists for its JPEGs, so this is the software stand-in:
 * strong on colour speckle, light on brightness grain, and it leaves edges alone. Works on the raw bytes,
 * so the P3 colours are never converted.
 */
object PhotoNr {
    fun apply(bmp: Bitmap, level: Int) {
        if (level <= 0 || bmp.config != Bitmap.Config.ARGB_8888 || !bmp.isMutable) return
        val w = bmp.width
        val h = bmp.height
        if (bmp.rowBytes != w * 4) return
        val src = ByteBuffer.allocateDirect(w * h * 4)
        bmp.copyPixelsToBuffer(src)
        val dst = ByteBuffer.allocateDirect(w * h * 4)
        val lumaEdge = if (level >= 2) 16 else 9
        val chromaEdge = if (level >= 2) 40 else 24
        val cores = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
        (0 until cores).map { n ->
            Thread {
                for (y in h * n / cores until h * (n + 1) / cores) for (x in 0 until w) {
                    val at = (y * w + x) * 4
                    val r = src.get(at).toInt() and 255
                    val g = src.get(at + 1).toInt() and 255
                    val b = src.get(at + 2).toInt() and 255
                    val l = (r + 2 * g + b) shr 2
                    var lSum = 0; var lCount = 0; var rd = 0; var bd = 0; var cCount = 0
                    for (dy in -1..1) for (dx in -1..1) {
                        // brightness looks at the touching pixels, colour reaches three times as far
                        for (step in 1..3 step 2) {
                            val p = ((y + dy * step).coerceIn(0, h - 1) * w + (x + dx * step).coerceIn(0, w - 1)) * 4
                            val pr = src.get(p).toInt() and 255
                            val pg = src.get(p + 1).toInt() and 255
                            val pb = src.get(p + 2).toInt() and 255
                            val pl = (pr + 2 * pg + pb) shr 2
                            val diff = Math.abs(pl - l)
                            if (step == 1 && diff <= lumaEdge) { lSum += pl; lCount++ }
                            if (diff <= chromaEdge) { rd += pr - pl; bd += pb - pl; cCount++ }
                        }
                    }
                    val nl = if (lCount > 0) (l + lSum / lCount) / 2 else l
                    val nr = nl + if (cCount > 0) rd / cCount else r - l
                    val nb = nl + if (cCount > 0) bd / cCount else b - l
                    // green follows from the brightness: l = (r + 2g + b) / 4
                    val ng = (4 * nl - nr - nb) / 2
                    dst.put(at, nr.coerceIn(0, 255).toByte())
                    dst.put(at + 1, ng.coerceIn(0, 255).toByte())
                    dst.put(at + 2, nb.coerceIn(0, 255).toByte())
                    dst.put(at + 3, src.get(at + 3))
                }
            }.also { it.start() }
        }.forEach { it.join() }
        dst.rewind()
        bmp.copyPixelsFromBuffer(dst)
    }
}
