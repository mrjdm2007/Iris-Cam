package com.example.videocam

import android.graphics.Bitmap
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Accelerator
import java.io.File

/**
 * Zero-DCE used only to lift deep shadows after Mertens. The model (models/zerodce_512_fp16.tflite, float
 * [1,512,512,3] RGB 0..1) sees a small copy; only its brightening is kept, in a bilateral grid, blended at a low
 * opacity into dark areas. Midtones, highlights and colour stay as Mertens made them.
 */
object ZeroDce {
    private val FILES = listOf("models/zerodce_512_fp16.tflite", "models/zerodce_512.tflite")
    private const val S = 512
    private const val G = 16
    private const val Z = 8

    private fun name() = FILES.firstOrNull { AiModels.has(it) }
    private var cached: CompiledModel? = null
    fun available(): Boolean = name() != null

    /** Loads the model ahead of time (background thread) so the first HDR photo does not pay for it. */
    fun warmUp() {
        if (!available() || cached != null) return
        Thread {
            runCatching {
                synchronized(this) {
                    if (cached == null) {
                        val nm = requireNotNull(name())
                        val ctx = AiModels.ctx
                        val file = File(ctx.filesDir, nm)
                        fun load(a: Accelerator) = CompiledModel.Options(a).let {
                            if (file.isFile) CompiledModel.create(file.absolutePath, it) else CompiledModel.create(ctx.assets, nm, it)
                        }
                        cached = runCatching { load(Accelerator.GPU) }.getOrNull() ?: load(Accelerator.CPU)
                        cached?.let { m -> // one blank run: the GPU prepares itself now instead of on the first photo
                            val ins = m.createInputBuffers()
                            val outs = m.createOutputBuffers()
                            try { ins[0].writeFloat(FloatArray(S * S * 3)); m.run(ins, outs) }
                            finally { ins.forEach { it.close() }; outs.forEach { it.close() } }
                        }
                    }
                }
            }
        }.apply { priority = Thread.MIN_PRIORITY; isDaemon = true; start() }
    }

    @Synchronized fun release() {
        runCatching { cached?.close() }
        cached = null
    }

    private fun luma(r: Float, g: Float, b: Float) = 0.299f * r + 0.587f * g + 0.114f * b

    /** Changes [bmp] (mutable ARGB_8888) in place. Returns false, leaving it untouched, if the model cannot run. */
    /** Default shadow lift (percent of the model's suggested brightening) for HDR photos. */
    const val DEFAULT_PCT = 30

    @Synchronized fun apply(bmp: Bitmap, opacity: Float): Boolean = runCatching {
        val NAME = requireNotNull(name())
        val ctx = AiModels.ctx
        val model = cached ?: run {
            val file = File(ctx.filesDir, NAME)
            fun load(a: Accelerator) = CompiledModel.Options(a).let {
                if (file.isFile) CompiledModel.create(file.absolutePath, it) else CompiledModel.create(ctx.assets, NAME, it)
            }
            (runCatching { load(Accelerator.GPU) }.getOrNull() ?: load(Accelerator.CPU)).also { cached = it }
        }
        val small = Bitmap.createScaledBitmap(bmp, S, S, true)
        val px = IntArray(S * S)
        small.getPixels(px, 0, S, 0, 0, S, S)
        if (small !== bmp) small.recycle()
        val input = FloatArray(S * S * 3)
        for (i in px.indices) {
            input[i * 3] = ((px[i] shr 16) and 255) / 255f
            input[i * 3 + 1] = ((px[i] shr 8) and 255) / 255f
            input[i * 3 + 2] = (px[i] and 255) / 255f
        }
        val ins = model.createInputBuffers()
        val outs = model.createOutputBuffers()
        val result = try {
            ins[0].writeFloat(input)
            model.run(ins, outs)
            outs[0].readFloat()
        } finally {
            ins.forEach { it.close() }; outs.forEach { it.close() }
        }
        require(result.size == input.size) { "unexpected model output" }

        val sum = FloatArray(G * G * Z)
        val count = FloatArray(G * G * Z)
        for (i in px.indices) {
            val before = luma(input[i * 3], input[i * 3 + 1], input[i * 3 + 2])
            val after = luma(result[i * 3], result[i * 3 + 1], result[i * 3 + 2])
            val cell = ((before * (Z - 1) + 0.5f).toInt().coerceIn(0, Z - 1) * G + (i / S) * G / S) * G + (i % S) * G / S
            sum[cell] += ((after + 0.02f) / (before + 0.02f)).coerceIn(1f, 4f)
            count[cell] += 1f
        }

        val w = bmp.width
        val h = bmp.height
        // Per-column and per-luma tables are built once, so the full-size loop is only table lookups (same maths, far fewer operations)
        val colIx = IntArray(w); val colIx1 = IntArray(w); val colFx = FloatArray(w)
        for (x in 0 until w) {
            val gx = ((x + 0.5f) * G / w - 0.5f).coerceIn(0f, G - 1f)
            val i0 = gx.toInt()
            colIx[x] = i0; colIx1[x] = minOf(i0 + 1, G - 1); colFx[x] = gx - i0
        }
        val lumGz = FloatArray(256); val lumIz = IntArray(256); val lumIz1 = IntArray(256); val lumFz = FloatArray(256); val lumFall = FloatArray(256)
        for (l in 0 until 256) {
            val gz = (l / 255f) * (Z - 1)
            val i0 = gz.toInt()
            lumGz[l] = gz; lumIz[l] = minOf(i0, Z - 1); lumIz1[l] = minOf(i0 + 1, Z - 1); lumFz[l] = gz - i0
            val t = ((gz / (Z - 1) - 0.08f) / 0.37f).coerceIn(0f, 1f)
            lumFall[l] = 1f - t * t * (3f - 2f * t)
        }
        val bands = Perf.workers() * 4
        Perf.parallelFor(bands) { band ->
        val row = IntArray(w)
        val rowSum = FloatArray(Z * G) // the grid already blended for this line, so each pixel needs far fewer steps
        val rowCount = FloatArray(Z * G)
        for (y in h * band / bands until h * (band + 1) / bands) {
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            val gy = ((y + 0.5f) * G / h - 0.5f).coerceIn(0f, G - 1f)
            val iy0 = gy.toInt(); val iy1 = minOf(iy0 + 1, G - 1); val fy = gy - iy0
            for (iz in 0 until Z) for (gx in 0 until G) {
                val a = (iz * G + iy0) * G + gx
                val b = (iz * G + iy1) * G + gx
                rowSum[iz * G + gx] = sum[a] * (1f - fy) + sum[b] * fy
                rowCount[iz * G + gx] = count[a] * (1f - fy) + count[b] * fy
            }
            var changed = false
            for (x in 0 until w) {
                val p = row[x]
                val cr = (p shr 16) and 255
                val cg = (p shr 8) and 255
                val cb = p and 255
                val l8 = (cr * 77 + cg * 150 + cb * 29) shr 8
                if (l8 >= 115) continue // luma >= 0.451: no lift there
                val fall = lumFall[l8]
                if (fall <= 0f) continue
                val ix0 = colIx[x]; val ix1 = colIx1[x]; val fx = colFx[x]
                val iz0 = lumIz[l8]; val iz1 = lumIz1[l8]; val fz = lumFz[l8]
                val a = iz0 * G + ix0; val b = iz0 * G + ix1
                val c = iz1 * G + ix0; val d = iz1 * G + ix1
                val k0 = (1f - fz) * (1f - fx); val k1 = (1f - fz) * fx
                val k2 = fz * (1f - fx); val k3 = fz * fx
                val total = k0 * rowSum[a] + k1 * rowSum[b] + k2 * rowSum[c] + k3 * rowSum[d]
                val weight = k0 * rowCount[a] + k1 * rowCount[b] + k2 * rowCount[c] + k3 * rowCount[d]
                val lift = if (weight > 0f) total / weight else 1f
                val gain = 1f + (lift - 1f) * opacity * fall
                row[x] = (0xFF shl 24) or ((cr * gain).toInt().coerceIn(0, 255) shl 16) or
                    ((cg * gain).toInt().coerceIn(0, 255) shl 8) or (cb * gain).toInt().coerceIn(0, 255)
                changed = true
            }
            if (changed) bmp.setPixels(row, 0, w, 0, y, w, 1)
        }
        }
        true
    }.onFailure { android.util.Log.w("IrisCam", "Zero-DCE failed", it) }.getOrDefault(false)
}
