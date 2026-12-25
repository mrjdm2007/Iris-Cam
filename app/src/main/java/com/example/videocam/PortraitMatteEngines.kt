package com.example.videocam

import android.content.Context
import android.graphics.Bitmap
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.TensorBuffer
import java.util.concurrent.Executors

/** What CropRenderer needs from a portrait-video segmenter (the ML Kit one and the MODNet one both fit). */
interface PortraitSegmenter {
    val isBusy: Boolean
    var refine: Boolean
    /** Extra minimum gap between passes (0 = use the renderer's own cadence). */
    val minIntervalNs: Long get() = 0L
    fun submit(bitmap: Bitmap, tag: Any? = null)
    /** Forget temporal state (lens switch, portrait off, subject lost). */
    fun reset() {}
    fun close()
}

/** Model options kept in Config: 0 = current ML Kit model (unchanged), 1 = the new LiteRT model. */
object AiModels {
    lateinit var ctx: Context
    /** PowerManager thermal status (0 none .. 6 shutdown), kept up to date by MainActivity. */
    @Volatile var thermal = 0
    /** Portrait video fps chosen in Tools (5..24). */
    var videoFps: () -> Int = { 12 }
    /** Either file name works; the model repo calls it modnet.tflite. */
    fun modnet(): String = listOf("models/modnet.tflite", "models/modnet_fp16.tflite").firstOrNull { has(it) } ?: "models/modnet.tflite"
    fun bytes(asset: String): ByteArray { val f = file(asset); return if (f.isFile) f.readBytes() else ctx.assets.open(asset).use { it.readBytes() } }
    fun hasModnet() = has("models/modnet.tflite") || has("models/modnet_fp16.tflite")
    // Layout/normalisation of the exported files. Check against the .tflite input signature if the mask looks wrong.
    const val NCHW = true

    /** A model can be bundled in assets/models/ or copied to the app's files/models/ folder (no rebuild needed). */
    private fun file(asset: String) = java.io.File(ctx.filesDir, asset)

    fun has(asset: String): Boolean = file(asset).isFile || runCatching { ctx.assets.open(asset).close(); true }.getOrDefault(false)

    fun open(asset: String): CompiledModel {
        val f = file(asset)
        fun make(acc: Accelerator) =
            if (f.isFile) CompiledModel.create(f.absolutePath, CompiledModel.Options(acc))
            else CompiledModel.create(ctx.assets, asset, CompiledModel.Options(acc))
        return try { make(Accelerator.GPU) } catch (_: Throwable) { make(Accelerator.CPU) } // GPU compile failed
    }

    /** RGBA bitmap -> float tensor 0..1 (or -1..1 when [signed]), NCHW or NHWC. */
    private val pxLocal = ThreadLocal<IntArray>()
    fun toTensor(b: Bitmap, signed: Boolean, out: FloatArray) {
        val w = b.width; val h = b.height; val n = w * h
        val px = pxLocal.get()?.takeIf { it.size == n } ?: IntArray(n).also { pxLocal.set(it) }
        b.getPixels(px, 0, w, 0, 0, w, h)
        val k = if (signed) 2f / 255f else 1f / 255f
        val o = if (signed) -1f else 0f
        for (i in 0 until n) {
            val p = px[i]
            val r = ((p shr 16) and 255) * k + o
            val g = ((p shr 8) and 255) * k + o
            val bl = (p and 255) * k + o
            if (NCHW) { out[i] = r; out[n + i] = g; out[2 * n + i] = bl }
            else { out[i * 3] = r; out[i * 3 + 1] = g; out[i * 3 + 2] = bl }
        }
    }

    private val lutSigned = FloatArray(256) { it * 2f / 255f - 1f }
    private val lutUnsigned = FloatArray(256) { it / 255f }

    /** Straight from the GL read-back bytes (RGBA) to the tensor: no Bitmap, no per-frame allocation. */
    fun rgbaToTensor(px: ByteArray, n: Int, signed: Boolean, out: FloatArray) {
        val t = if (signed) lutSigned else lutUnsigned
        val side = Math.round(Math.sqrt(n.toDouble())).toInt()
        // rows are spread over the cores the Performance setting allows
        Perf.parallelFor(side) { y ->
            for (i in y * side until (y + 1) * side) {
                val o = i * 4
                val r = t[px[o].toInt() and 255]; val g = t[px[o + 1].toInt() and 255]; val b = t[px[o + 2].toInt() and 255]
                if (NCHW) { out[i] = r; out[n + i] = g; out[2 * n + i] = b }
                else { out[i * 3] = r; out[i * 3 + 1] = g; out[i * 3 + 2] = b }
            }
        }
    }

    /** RGBA s x s bytes -> d x d tensor with bilinear scaling (s == d is a plain copy). Lets a cheap 256 px read-back feed a 512 model. */
    fun rgbaToTensorScaled(px: ByteArray, s: Int, d: Int, signed: Boolean, out: FloatArray) {
        if (s == d) { rgbaToTensor(px, d * d, signed, out); return }
        val n = d * d
        val k = if (signed) 2f / 255f else 1f / 255f
        val o = if (signed) -1f else 0f
        val ratio = s.toFloat() / d
        val x0 = IntArray(d); val x1 = IntArray(d); val wx = FloatArray(d)
        for (x in 0 until d) {
            val f = ((x + 0.5f) * ratio - 0.5f).coerceIn(0f, s - 1f)
            x0[x] = f.toInt(); x1[x] = minOf(x0[x] + 1, s - 1); wx[x] = f - x0[x]
        }
        Perf.parallelFor(d) { y ->
            val fy = ((y + 0.5f) * ratio - 0.5f).coerceIn(0f, s - 1f)
            val y0 = fy.toInt(); val y1 = minOf(y0 + 1, s - 1); val wy = fy - y0
            for (x in 0 until d) {
                val a = (y0 * s + x0[x]) * 4; val b = (y0 * s + x1[x]) * 4
                val c = (y1 * s + x0[x]) * 4; val e = (y1 * s + x1[x]) * 4
                val w = wx[x]
                val i = y * d + x
                for (ch in 0..2) {
                    val top = (px[a + ch].toInt() and 255) * (1f - w) + (px[b + ch].toInt() and 255) * w
                    val bot = (px[c + ch].toInt() and 255) * (1f - w) + (px[e + ch].toInt() and 255) * w
                    val v = (top * (1f - wy) + bot * wy) * k + o
                    if (NCHW) out[ch * n + i] = v else out[i * 3 + ch] = v
                }
            }
        }
    }

    fun factory(subject: Boolean, onMask: (FloatArray, Int, Int, Any?) -> Unit): PortraitSegmenter =
        PortraitVideoSegmenter(subject, 3, onMask) // video: Basic (ML Kit) only
}

/** One model backend behind the video / photo matte code (LiteRT, MODNet). */
interface MatteEngine {
    val inSize: Int
    val signed: Boolean
    fun load()
    /** [src] = NCHW float tensor of side [inSize]. Returns the alpha (side*side); the array may be reused by the next call. */
    fun infer(src: FloatArray): FloatArray?
    fun reset() {}
    fun release()
}

class LiteRtEngine : MatteEngine {
    override var inSize = 512
    override val signed = true
    private var model: CompiledModel? = null
    private var ins: List<TensorBuffer> = emptyList()
    private var outs: List<TensorBuffer> = emptyList()

    override fun load() {
        if (model != null) return
        val m = AiModels.open(AiModels.modnet())
        ins = m.createInputBuffers(); outs = m.createOutputBuffers()
        inSize = Math.round(Math.sqrt((ins[0].readFloat().size / 3).toDouble())).toInt().coerceIn(128, 512)
        model = m
    }

    override fun infer(src: FloatArray): FloatArray? {
        val m = model ?: return null
        ins[0].writeFloat(src)
        m.run(ins, outs)
        return outs[0].readFloat()
    }

    override fun release() {
        runCatching { ins.forEach { it.close() }; outs.forEach { it.close() }; model?.close() }
        model = null; ins = emptyList(); outs = emptyList()
    }
}

/** Photo portrait: MODNet (FP16, 512x512, soft alpha 0..1). Loaded at the shutter, released straight after. */
object ModNetMatte {
    fun available() = AiModels.hasModnet()

    private val loadExec = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()
    @Volatile private var pre: java.util.concurrent.Future<CompiledModel>? = null

    /** Shutter pressed: compile the model now, while the picture is being taken and processed. Freed after 20 s if unused. */
    @Synchronized fun preload() {
        if (pre != null || !available()) return
        val f = loadExec.submit<CompiledModel> { AiModels.open(AiModels.modnet()) }
        pre = f
        loadExec.schedule({ synchronized(this) { if (pre === f) { pre = null; runCatching { f.get().close() } } } }, 20, java.util.concurrent.TimeUnit.SECONDS)
    }

    @Synchronized private fun take(): CompiledModel? {
        val f = pre ?: return null
        pre = null
        return runCatching { f.get() }.getOrNull()
    }

    /** [b] is 512x512; the model may be a 512 or a 256 export (detected). Returns a 512*512 alpha or null (caller keeps ML Kit). */
    fun run(b: Bitmap): FloatArray? {
        if (b.width != 512 || b.height != 512 || !available()) return null
        var m: CompiledModel? = null
        return try {
            m = take() ?: AiModels.open(AiModels.modnet())
            val i = m.createInputBuffers(); val o = m.createOutputBuffers()
            val side = Math.round(Math.sqrt((i[0].readFloat().size / 3).toDouble())).toInt().coerceIn(128, 512)
            val inBmp = if (side == 512) b else Bitmap.createScaledBitmap(b, side, side, true)
            val t = FloatArray(side * side * 3)
            AiModels.toTensor(inBmp, true, t)
            if (inBmp !== b) inBmp.recycle()
            i[0].writeFloat(t)
            m.run(i, o)
            val a = o[0].readFloat()
            i.forEach { it.close() }; o.forEach { it.close() }
            val os = Math.round(Math.sqrt(a.size.toDouble())).toInt()
            when {
                os * os != a.size -> null
                os == 512 -> FloatArray(512 * 512) { a[it].coerceIn(0f, 1f) }
                else -> up512(a, os)
            }
        } catch (_: Throwable) { null } finally { runCatching { m?.close() } }
    }

    /** Bilinear s x s -> 512 x 512 alpha. */
    private fun up512(a: FloatArray, s: Int): FloatArray {
        val out = FloatArray(512 * 512)
        val r = s / 512f
        for (y in 0 until 512) {
            val fy = ((y + 0.5f) * r - 0.5f).coerceIn(0f, s - 1f); val y0 = fy.toInt(); val y1 = minOf(y0 + 1, s - 1); val wy = fy - y0
            for (x in 0 until 512) {
                val fx = ((x + 0.5f) * r - 0.5f).coerceIn(0f, s - 1f); val x0 = fx.toInt(); val x1 = minOf(x0 + 1, s - 1); val wx = fx - x0
                val v = (a[y0 * s + x0] * (1 - wx) + a[y0 * s + x1] * wx) * (1 - wy) + (a[y1 * s + x0] * (1 - wx) + a[y1 * s + x1] * wx) * wy
                out[y * 512 + x] = v.coerceIn(0f, 1f)
            }
        }
        return out
    }
}
