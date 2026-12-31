package com.example.videocam

import android.graphics.Bitmap
import android.graphics.Gainmap
import android.graphics.Matrix
import android.os.Build
import androidx.annotation.RequiresApi

/**
 * Attaches an Ultra HDR gain map to a finished picture. Android 14 then writes a standard Ultra HDR JPEG from
 * Bitmap.compress, so it also works after colour enhance, looks and portrait blur.
 */
@RequiresApi(34)
object GainMaps {
    /** A gain map made by the camera or the HDR merge. */
    class Source(val map: Gainmap)

    private fun gainmap(map: Bitmap, factor: Float) = Gainmap(map).apply {
        setRatioMin(1f, 1f, 1f)
        setRatioMax(factor, factor, factor)
        setGamma(1f, 1f, 1f)
        setEpsilonSdr(0.015625f, 0.015625f, 0.015625f)
        setEpsilonHdr(0.015625f, 0.015625f, 0.015625f)
        minDisplayRatioForHdrTransition = 1f
        displayRatioForFullHdr = factor
    }

    /** From the HDR merge: [map] is 0..255 = 1x..[factor]x brightness. */
    fun merged(map: Bitmap, factor: Float): Source? = if (factor >= 1.2f) Source(gainmap(map, factor)) else null

    fun attach(picture: Bitmap, source: Source?) {
        val own = source?.map?.takeIf { sameShape(it.gainmapContents, picture) }
        picture.gainmap = own ?: gainmap(fromHighlights(picture), BOOST)
    }

    /** The camera's own map, turned the same way as the picture, with all its settings unchanged. */
    fun rotated(picture: Bitmap, degrees: Int): Source? {
        val g = picture.gainmap ?: return null
        val c = g.gainmapContents
        // same pixel format: an ALPHA_8 map copied to ARGB would read as black
        val turned = if (degrees % 360 == 0) c.copy(c.config ?: Bitmap.Config.ARGB_8888, false)
            else Bitmap.createBitmap(c, 0, 0, c.width, c.height, Matrix().apply { postRotate(degrees.toFloat()) }, true)
        return Source(Gainmap(turned).apply {
            g.ratioMin.let { setRatioMin(it[0], it[1], it[2]) }
            g.ratioMax.let { setRatioMax(it[0], it[1], it[2]) }
            g.gamma.let { setGamma(it[0], it[1], it[2]) }
            g.epsilonSdr.let { setEpsilonSdr(it[0], it[1], it[2]) }
            g.epsilonHdr.let { setEpsilonHdr(it[0], it[1], it[2]) }
            minDisplayRatioForHdrTransition = g.minDisplayRatioForHdrTransition
            displayRatioForFullHdr = g.displayRatioForFullHdr
        })
    }

    private fun sameShape(a: Bitmap, b: Bitmap) =
        kotlin.math.abs(a.width.toFloat() / a.height - b.width.toFloat() / b.height) < 0.02f

    private const val BOOST = 2.5f

    /** Brightness (0..255) to gain: nothing below about 62%, rising smoothly to full at white. */
    private val curve = IntArray(256) {
        val t = ((it / 255f - 0.62f) / 0.36f).coerceIn(0f, 1f)
        val v = (t * t * (3f - 2f * t) * 255f).toInt()
        (0xFF shl 24) or (v shl 16) or (v shl 8) or v
    }

    /** One frame has no real HDR data: only the bright areas are boosted, mid-tones and shadows stay as they are. */
    private fun fromHighlights(src: Bitmap): Bitmap {
        val k = minOf(1f, 768f / maxOf(src.width, src.height))
        val w = maxOf(1, (src.width * k).toInt())
        val h = maxOf(1, (src.height * k).toInt())
        val scaled = Bitmap.createScaledBitmap(src, w, h, true)
        val small = if (scaled.config == Bitmap.Config.ARGB_8888) scaled else scaled.copy(Bitmap.Config.ARGB_8888, false)
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        if (small !== scaled) small.recycle()
        if (scaled !== src) scaled.recycle()
        for (i in px.indices) {
            val p = px[i]
            px[i] = curve[(77 * ((p shr 16) and 255) + 150 * ((p shr 8) and 255) + 29 * (p and 255)) shr 8]
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }
}
