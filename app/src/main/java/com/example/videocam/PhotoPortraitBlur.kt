package com.example.videocam

import android.graphics.Bitmap
import android.graphics.Color
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenter
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Soft subject mask + intentionally mild background defocus for still photos. */
object PhotoPortraitBlur {
    private val segmenter: SubjectSegmenter by lazy {
        SubjectSegmentation.getClient(SubjectSegmenterOptions.Builder().enableForegroundConfidenceMask().build())
    }

    /** Two box-blur passes over the subject mask, so the outline fades instead of looking cut out. */
    private fun feather(m: FloatArray, w: Int, h: Int) {
        // a small feather only: the old wide one (~3% of the picture) let background blur creep into hair, ears and the sides of the face
        val r = maxOf(1, maxOf(w, h) / 400)
        val line = FloatArray(maxOf(w, h))
        fun pass(start: Int, step: Int, n: Int) {
            for (i in 0 until n) line[i] = m[start + i * step]
            var sum = 0f
            for (k in -r..r) sum += line[k.coerceIn(0, n - 1)]
            for (i in 0 until n) {
                m[start + i * step] = sum / (2 * r + 1)
                sum += line[(i + r + 1).coerceAtMost(n - 1)] - line[(i - r).coerceAtLeast(0)]
            }
        }
        repeat(1) {
            for (y in 0 until h) pass(y * w, 1, w)
            for (x in 0 until w) pass(x, w, h)
        }
    }

    fun apply(source: Bitmap, percent: Int, detectedFaceCount: Int = 0, preIn: CutoutCache.Cutout? = null, engine: Int = 0, modnetMask: FloatArray? = null, toneLevel: Int = 0): Bitmap? {
        val modnet = engine == 1 && ModNetMatte.available()
        val pre = if (modnet) null else preIn // MODNet makes its own matte
        val manual = percent.coerceIn(0, 200) != 40
        if (source.width < 2 || source.height < 2) return Deep.copy(source)
        if (manual && percent.coerceIn(0, 200) == 0) return Deep.copy(source)
        if (!manual && detectedFaceCount <= 0 && !modnet) return Deep.copy(source)
        val scale = min(1f, 1024f / max(source.width, source.height))
        // With a ready-made cut-out (from standby or shared with the other effects) the model is not run again.
        val sw = pre?.w ?: if (modnet) 512 else max(1, (source.width * scale).roundToInt())
        val sh = pre?.h ?: if (modnet) 512 else max(1, (source.height * scale).roundToInt())
        val small = if (pre != null || (modnet && modnetMask != null) || (sw == source.width && sh == source.height)) source else Bitmap.createScaledBitmap(source, sw, sh, true)
        try {
            var mask: FloatArray = FloatArray(0)
            var fromModnet = false
            var mw = sw; var mh = sh
            var hi: ByteArray? = pre?.hi
            var hiW = pre?.hiW ?: 0
            var hiH = pre?.hiH ?: 0
            if (pre != null) {
                mask = pre.mask.copyOf()
            } else if (modnet && ((modnetMask != null).also { if (it) mask = modnetMask!! } || ModNetMatte.run(small)?.also { mask = it } != null)) {
                fromModnet = true // soft alpha from MODNet (model already released)
            } else {
                val result = Tasks.await(segmenter.process(InputImage.fromBitmap(Deep.to8(small), 0)), 60, TimeUnit.SECONDS)
                val buf = result.foregroundConfidenceMask?.duplicate() ?: return null
                mask = FloatArray(sw * sh)
                if (buf.remaining() < mask.size) return null
                buf.get(mask)
            }
            val foregroundRatio = mask.count { it >= 0.5f }.toFloat() / mask.size.coerceAtLeast(1)
            // Slider position 40% means Auto. A single face with a small foreground
            // footprint is treated as a person in a wide landscape composition.
            // The slider runs to 200%: up to 100% is the established blur, 100-200% keeps adding blur.
            val amount = if (manual) percent.coerceIn(0, 200) else when {
                detectedFaceCount >= 2 -> 35
                detectedFaceCount == 1 && foregroundRatio < 0.20f -> 40
                detectedFaceCount == 1 -> 80
                else -> if (modnet) (if (foregroundRatio < 0.20f) 40 else 80) else 0 // MODNet needs no face
            }
            if (amount == 0) return Deep.copy(source)

            // Hair-aware refinement at a 1080p-class size (outline + single strands + colour model). A cut-out that was
            // already refined by the caller (shared with the other effects) is used as it is.
            var refined = pre?.refined == true
            if (!refined) {
                // second look at the subject: crop the head / body out of the full-size photo and segment that, so hair gets
                // far more model pixels than the whole-picture pass gave it
                val cp = runCatching {
                    CutoutCache.cropPass(source, mask, mw, mh, if (fromModnet) 512 else 1024, fromModnet) { b ->
                        if (fromModnet) ModNetMatte.run(b) else CutoutCache.segmentSmall(b)?.mask
                    }
                }.getOrNull()
                if (cp != null) { mask = cp.mask; mw = cp.w; mh = cp.h }
                val hm = runCatching { HairMatte.refineMask(mask, mw, mh, source) }.getOrNull()
                if (hm != null) {
                    mask = hm.mask; mw = hm.w; mh = hm.h; refined = true
                    hi = hm.hi; hiW = hm.hiW; hiH = hm.hiH
                } else if (fromModnet) {
                    // fallback: guided-filter upscale using the photo as the guide
                    val g = if (Perf.workers() >= 4) 1024 else 768
                    val gb = runCatching { Bitmap.createScaledBitmap(source, g, g, true) }.getOrNull()
                    if (gb != null) {
                        runCatching { val r = GuidedMatte.refine(mask, sw, gb, g); mask = r; mw = g; mh = g }
                        gb.recycle()
                    }
                } else if (small.width == sw && small.height == sh) {
                    runCatching { MatteRefiner.refine(mask, sw, sh, small, maxOf(4, max(sw, sh) / 150), 0.0008f) }
                }
            }
            if (!refined) feather(mask, mw, mh) // refined mattes keep their strands: no extra blur
            if (PhotoEyeBlur.bgTransition > 0) { PhotoEyeBlur.soften(mask, mw, mh); hi = null } // Transition slider
            // Prefer a full-resolution GPU blur; retain the original CPU resize fallback.
            val downsample = (100 - (amount * 0.36f)).roundToInt().coerceIn(6, 100)
            // radius in pixels of the FULL picture: ~0.6% of the long side at 40%, ~1.2% at 100%, ~2.2% at 200% (it used to be 1-4 px, invisible on a 12 MP photo)
            val radius = (max(source.width, source.height) * (0.002f + 0.032f * amount / 100f)).coerceIn(2f, 320f)
            // native-resolution matte (no resolution cap) when HairMatte made one for this exact photo size
            val hiOk = hi != null && hiW == source.width && hiH == source.height
            val gpuBlur = runCatching {
                if (hiOk) PhotoGpuProcessor.gaussianBlur(source, radius, null, hiW, hiH, true, hi)
                else PhotoGpuProcessor.gaussianBlur(source, radius, mask, mw, mh, refined)
            }.getOrNull()
            val blur = gpuBlur ?: run {
                val bw = max(1, source.width * downsample / 100)
                val bh = max(1, source.height * downsample / 100)
                val tiny = Bitmap.createScaledBitmap(source, bw, bh, true)
                Bitmap.createScaledBitmap(tiny, source.width, source.height, true).also { tiny.recycle() }
            }
            // A lens blurs things next to the person less than things far away: mix a light blur near them into the full one.
            val graded = runCatching {
                fun soft(k: Float) = if (hiOk) PhotoGpuProcessor.gaussianBlur(source, radius * k, null, hiW, hiH, true, hi)
                    else PhotoGpuProcessor.gaussianBlur(source, radius * k, mask, mw, mh, refined)
                val mid = soft(0.55f) ?: return@runCatching null
                val light = soft(0.22f) ?: run { mid.recycle(); return@runCatching null }
                val near = PortraitFalloff.nearness(mask, mw, mh)
                // far half of the ramp: full blur to medium; near half: medium to light
                val toMid = FloatArray(near.map.size) { (near.map[it] * 2f).coerceAtMost(1f) }
                val toLight = FloatArray(near.map.size) { (near.map[it] * 2f - 1f).coerceAtLeast(0f) }
                val outer = PhotoGpuProcessor.blendPortrait(mid, blur, toMid, near.w, near.h, true)
                mid.recycle()
                outer?.let { o -> PhotoGpuProcessor.blendPortrait(light, o, toLight, near.w, near.h, true).also { o.recycle() } }
                    .also { light.recycle() }
            }.getOrNull()
            if (graded != null) { blur.recycle() }
            val backdrop = graded ?: blur
            // subtle background tone-down on the blurred layer only (blended across the soft alpha edge)
            val blurUse = BgTone.matrix(toneLevel)?.let { m -> runCatching { PhotoGpuProcessor.applyColorMatrix(backdrop, m.array) }.getOrNull() } ?: backdrop
            // The subject mask is still produced by ML Kit; the full-resolution
            // blend is delegated to GLES. Keep the established CPU blend as fallback.
            if (foregroundRatio >= 0.01f) {
                val gpu = runCatching {
                    if (hiOk) PhotoGpuProcessor.blendPortrait(source, blurUse, mask, hiW, hiH, true, hi)
                    else PhotoGpuProcessor.blendPortrait(source, blurUse, mask, mw, mh, refined)
                }.getOrNull()
                if (gpu != null) {
                    if (blurUse !== backdrop) blurUse.recycle()
                    backdrop.recycle()
                    return gpu
                }
            }
            // the CPU blend below is 8-bit only: never let it flatten a 10-bit picture
            if (Deep.isDeep(source)) {
                if (blurUse !== backdrop) blurUse.recycle()
                backdrop.recycle()
                return null
            }
            val w = source.width; val h = source.height
            // the GPU blur may be a reduced-size layer: the CPU blend below needs it at full size
            val blurFull = if (blurUse.width == w && blurUse.height == h) blurUse else Bitmap.createScaledBitmap(blurUse, w, h, true)
            val output = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val srcRow = IntArray(w); val blurRow = IntArray(w); val outRow = IntArray(w)
            var foregroundCount = 0
            for (y in 0 until h) {
                source.getPixels(srcRow, 0, w, 0, y, w, 1)
                blurFull.getPixels(blurRow, 0, w, 0, y, w, 1)
                val fy = ((y + 0.5f) * mh / h - 0.5f).coerceIn(0f, (mh-1).toFloat())
                val y0=fy.toInt(); val y1=min(mh-1,y0+1); val wy=fy-y0
                for (x in 0 until w) {
                    val fx=((x+0.5f)*mw/w-0.5f).coerceIn(0f,(mw-1).toFloat())
                    val x0=fx.toInt(); val x1=min(mw-1,x0+1); val wx=fx-x0
                    val top=mask[y0*mw+x0]+(mask[y0*mw+x1]-mask[y0*mw+x0])*wx
                    val bottom=mask[y1*mw+x0]+(mask[y1*mw+x1]-mask[y1*mw+x0])*wx
                    val confidence=(top+(bottom-top)*wy).coerceIn(0f,1f)
                    val t=((confidence-0.18f)/0.62f).coerceIn(0f,1f)
                    val fg=t*t*(3f-2f*t)
                    if(fg>0.8f) foregroundCount++
                    val orig=srcRow[x]; val softened=blurRow[x]; val bg=1f-fg
                    outRow[x]=Color.argb(Color.alpha(orig),
                        (Color.red(orig)*fg+Color.red(softened)*bg).roundToInt().coerceIn(0,255),
                        (Color.green(orig)*fg+Color.green(softened)*bg).roundToInt().coerceIn(0,255),
                        (Color.blue(orig)*fg+Color.blue(softened)*bg).roundToInt().coerceIn(0,255))
                }
                output.setPixels(outRow,0,w,0,y,w,1)
            }
            if (blurFull !== blurUse) blurFull.recycle()
            if (blurUse !== backdrop) blurUse.recycle()
            backdrop.recycle()
            if(foregroundCount < (w.toLong()*h/100L).toInt()) { output.recycle(); return null }
            return output
        } finally {
            if(small !== source) small.recycle()
        }
    }
}
