package com.example.videocam

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Android side of the Mertens exposure fusion ([Mertens] does the maths).
 *
 * Input: the camera JPEGs of one bracket, exactly as they came from Camera2 (sensor orientation).
 * Output: the fused, upright SDR picture, plus (optionally) the matching Ultra HDR gain map.
 *
 * The frames are never all held at full size: the pyramid runs on ~1.2 MP copies, and the full-size result is produced
 * strip by strip straight from the JPEGs ([BitmapRegionDecoder]), rotated while it is written. A 50 MP bracket therefore
 * needs a few hundred MB, not several GB.
 */
object MertensHdr {
    class Result(val bitmap: Bitmap, val gainMap: Bitmap?, val ghostFraction: Float, val shifts: Array<FloatArray>)

    /** Long side of the working copies the pyramid runs on. */
    private const val WORK_LONG = 1536

    private class JpegSource(private val bytes: ByteArray, override val width: Int, override val height: Int) : MertensSource {
        private var dec: BitmapRegionDecoder? = null
        private var full: Bitmap? = null

        /** One whole decode. A JPEG region decode has to walk past every row above the strip, so strips repeat work. */
        fun preload() {
            full = try {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 })
                    ?.takeIf { it.width == width && it.height == height }
            } catch (_: OutOfMemoryError) { null } // strip decoding still works
        }

        @Suppress("DEPRECATION")
        override fun readRows(y0: Int, y1: Int, dst: IntArray) {
            full?.let { it.getPixels(dst, 0, width, 0, y0, width, y1 - y0); return }
            val d = dec ?: BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false).also { dec = it }
            val o = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
            val b = d.decodeRegion(Rect(0, y0, width, y1), o) ?: throw IllegalStateException("Couldn't decode part of an HDR frame")
            try {
                if (b.width != width || b.height != y1 - y0) throw IllegalStateException("Unexpected HDR strip size")
                b.getPixels(dst, 0, width, 0, 0, width, y1 - y0)
            } finally {
                b.recycle()
            }
        }

        fun close() {
            full?.recycle()
            full = null
            try { dec?.recycle() } catch (_: Throwable) {}
            dec = null
        }
    }

    /** Writes sensor-orientation rows into a bitmap that is already rotated by [rot] degrees clockwise (0/90/180/270). */
    private class RotatingSink(private val out: Bitmap, private val fw: Int, private val fh: Int, private val rot: Int) : MertensSink {
        private var tmp = IntArray(0)

        override fun writeRows(y0: Int, y1: Int, rows: IntArray) {
            val r = y1 - y0
            when (rot) {
                90 -> {
                    ensure(r * fw)
                    for (yl in 0 until r) {
                        val xl = r - 1 - yl
                        val s = yl * fw
                        for (x in 0 until fw) tmp[x * r + xl] = rows[s + x]
                    }
                    out.setPixels(tmp, 0, r, fh - y1, 0, r, fw)
                }
                270 -> {
                    ensure(r * fw)
                    for (yl in 0 until r) {
                        val s = yl * fw
                        for (x in 0 until fw) tmp[(fw - 1 - x) * r + yl] = rows[s + x]
                    }
                    out.setPixels(tmp, 0, r, y0, 0, r, fw)
                }
                180 -> {
                    ensure(r * fw)
                    for (yl in 0 until r) {
                        val s = yl * fw
                        val d = (r - 1 - yl) * fw
                        for (x in 0 until fw) tmp[d + fw - 1 - x] = rows[s + x]
                    }
                    out.setPixels(tmp, 0, fw, 0, fh - y1, fw, r)
                }
                else -> out.setPixels(rows, 0, fw, 0, y0, fw, r)
            }
        }

        private fun ensure(n: Int) {
            if (tmp.size < n) tmp = IntArray(n)
        }
    }

    private fun decodeWork(bytes: ByteArray, fw: Int, fh: Int, ww: Int, wh: Int): IntArray? {
        var sample = 1
        while (fw / (sample * 2) >= ww && fh / (sample * 2) >= wh) sample *= 2
        val o = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o) ?: return null
        val s = if (b.width == ww && b.height == wh) b else Bitmap.createScaledBitmap(b, ww, wh, true)
        if (s !== b) b.recycle()
        val px = IntArray(ww * wh)
        s.getPixels(px, 0, ww, 0, 0, ww, wh)
        s.recycle()
        return px
    }

    /**
     * [jpegs]: the bracket (any order). [ref]: index of the frame that sets the geometry and mood (0 EV).
     * [rotDeg]: clockwise rotation that makes the picture upright. [exposure]: shutter x ISO of each frame relative to
     * the reference (null = no gain map). Returns null if the frames cannot be fused (caller falls back).
     */
    fun fuse(jpegs: List<ByteArray>, ref: Int, rotDeg: Int, exposure: FloatArray?, hdrFactor: Float, denoise: Float = 1f, chromaDenoise: Float = 0f, person: HdrMasks.Upright? = null): Result? {
        if (jpegs.size < 2 || ref !in jpegs.indices) return null
        val bo = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpegs[ref], 0, jpegs[ref].size, bo)
        val fw = bo.outWidth
        val fh = bo.outHeight
        if (fw < 256 || fh < 256) return null
        val scale = min(1f, WORK_LONG.toFloat() / max(fw, fh))
        val ww = max(64, (fw * scale).roundToInt())
        val wh = max(64, (fh * scale).roundToInt())

        // face detection only needs the reference JPEG: start it now so it overlaps the frame decode instead of following it
        val rotN = ((rotDeg % 360) + 360) % 360
        val facesTask = java.util.concurrent.FutureTask { HdrMasks.faces(jpegs[ref], rotN) }
        Thread(facesTask).apply { priority = Thread.NORM_PRIORITY - 1; isDaemon = true; start() }
        // frames are decoded to working size in parallel
        val workArr = arrayOfNulls<IntArray>(jpegs.size)
        Perf.parallelFor(jpegs.size) { i -> workArr[i] = decodeWork(jpegs[i], fw, fh, ww, wh) }
        if (workArr.any { it == null }) return null
        val work = ArrayList<IntArray>(jpegs.size)
        for (w in workArr) work.add(w!!)

        val t0 = android.os.SystemClock.elapsedRealtime()
        // face / person mask (ML Kit faces + the portrait cut-out when there is one) and a sky mask, both at working size
        val facesRes = try { facesTask.get() } catch (_: Throwable) { null }
        val faceUp = HdrMasks.combine(facesRes, person, 0.7f)
        val faceMask = faceUp?.let { HdrMasks.toSensor(it, rotN, ww, wh) }
        val skyMask = HdrMasks.sky(work[ref], ww, wh, rotN, faceMask)
        val params = MertensParams(hdrFactor = hdrFactor, ghostMargin = 8, denoise = denoise, chromaDenoise = chromaDenoise, chromaKeep = (0.30f + 0.04f * (jpegs.size - 3)).coerceIn(0.3f, 0.5f), weightBlur = 3, faceMask = faceMask, skyMask = skyMask)
        val prep = Mertens.prepare(work.toTypedArray(), ww, wh, ref, exposure, params)
        val t1 = android.os.SystemClock.elapsedRealtime()

        val rot = ((rotDeg % 360) + 360) % 360
        val ow = if (rot == 90 || rot == 270) fh else fw
        val oh = if (rot == 90 || rot == 270) fw else fh
        val out = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
        val sources = jpegs.map { JpegSource(it, fw, fh) }
        try {
            // frames stay as JPEG and are decoded a strip at a time: whole decodes cost width x height x 4 bytes each
            // One whole decode per frame is much faster than strip-by-strip region decodes (each strip walks past every row above it).
            // Only when the frames fit comfortably in memory; otherwise the strip path below keeps RAM low.
            if (sources.size.toLong() * fw * fh * 4L <= (220L shl 20)) Perf.parallelFor(sources.size) { sources[it].preload() }
            val srcArr = Array<MertensSource>(sources.size) { sources[it] }
            // the blend of the full-size frames runs on the GPU; the CPU loop is the fallback if the GPU can't do it
            val onGpu = MertensGpuPyr.render(srcArr, prep, rot, out) || MertensGpu.render(srcArr, prep, rot, out)
            if (!onGpu) Mertens.render(srcArr, prep, RotatingSink(out, fw, fh, rot))
            android.util.Log.i("IrisCam", "Mertens ${jpegs.size} frames ${fw}x$fh: prepare ${t1 - t0} ms, full-size blend ${android.os.SystemClock.elapsedRealtime() - t1} ms (${if (onGpu) "GPU" else "CPU"}), ${Perf.workers()} worker threads")
        } catch (t: Throwable) {
            out.recycle()
            throw t
        } finally {
            sources.forEach { it.close() }
        }
        return Result(out, gainBitmap(prep, rot), prep.ghostFraction, prep.shifts)
    }

    private fun gainBitmap(prep: MertensPrepared, rot: Int): Bitmap? {
        val g = prep.gain ?: return null
        val w = prep.gainW
        val h = prep.gainH
        if (w <= 0 || h <= 0) return null
        val ow = if (rot == 90 || rot == 270) h else w
        val oh = if (rot == 90 || rot == 270) w else h
        val px = IntArray(ow * oh)
        for (y in 0 until h) for (x in 0 until w) {
            val v = (g[y * w + x] * 255f + 0.5f).toInt().coerceIn(0, 255)
            val argb = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            val dx: Int
            val dy: Int
            when (rot) {
                90 -> { dx = h - 1 - y; dy = x }
                180 -> { dx = w - 1 - x; dy = h - 1 - y }
                270 -> { dx = y; dy = w - 1 - x }
                else -> { dx = x; dy = y }
            }
            px[dy * ow + dx] = argb
        }
        val b = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
        b.setPixels(px, 0, ow, 0, 0, ow, oh)
        return b
    }
}
