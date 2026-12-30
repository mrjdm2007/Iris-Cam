package com.example.videocam

import android.content.Context
import android.graphics.Bitmap

/** Optional colour enhancement of saved photos (Settings). */
object Enhance {
    const val OFF = 0
    const val AUTO = 1
    const val AI = 2
    const val RICH = 3
    const val PRO = 4
    private const val MAX_PRO = 40
    val NAMES = listOf("Off", "Auto Enhance", "AI Enhance", "Rich Colour", "AI Shadows + Colour")

    private var model: EnhanceCore.Model? = null

    @Synchronized
    private fun model(ctx: Context) = model
        ?: ctx.assets.open("models/enhance_3dlut.bin").buffered().use { EnhanceCore.Model(it) }.also { model = it }

    private fun thumb(src: Bitmap, side: Int): IntArray {
        // halve first: one big jump down would skip most pixels
        var b = src
        while (b.width >= side * 4 && b.height >= side * 4) {
            val half = Bitmap.createScaledBitmap(b, b.width / 2, b.height / 2, true)
            if (b !== src) b.recycle()
            b = half
        }
        val small = Bitmap.createScaledBitmap(b, side, side, true)
        if (b !== src && b !== small) b.recycle()
        val px = IntArray(side * side)
        small.getPixels(px, 0, side, 0, 0, side, side)
        if (small !== src) small.recycle()
        return px
    }

    /**
     * Pass 1: Zero-DCE sees a 512x512 copy; its gain map lifts only the shadows of the full photo (gain is never
     * below 1, so nothing is crushed, and highlights are left alone). Pass 2: the adaptive 3D LUT model grades
     * the lifted picture, then vibrance, skin protection and a gentle toe are folded into the same LUT.
     */
    private fun twoPass(ctx: Context, src: Bitmap, strength: Int, liftShadows: Boolean): Bitmap {
        // the slider's 100 % is what 40 % used to be: the full effect was oversaturated
        val amount = (strength.coerceIn(0, 100) * MAX_PRO + 50) / 100
        var base = src
        if (liftShadows && ZeroDce.available()) {
            val copy = src.copy(Bitmap.Config.ARGB_8888, true)
            if (copy != null) {
                if (ZeroDce.apply(copy, 0.45f * amount / 100f)) base = copy else copy.recycle()
            }
        }
        return try {
            val floats = EnhanceCore.vivid(model(ctx).lut(thumb(base, EnhanceCore.AI_SIDE)))
            val out = CineLut.applyBitmap(base, CineLut.Data(EnhanceCore.N, floats, pure = true), amount)
            if (base !== src && base !== out) base.recycle()
            out
        } catch (t: Throwable) {
            if (base !== src) base.recycle()
            throw t
        }
    }

    /** Returns [src] itself when there is nothing to do. */
    fun apply(ctx: Context, src: Bitmap, mode: Int, strength: Int, tune: IntArray, iso: Int = 100, liftShadows: Boolean = true): Bitmap {
        if (mode == OFF || strength <= 0) return src
        if (mode == PRO) return twoPass(ctx, src, strength, liftShadows)
        val t = FloatArray(4) { tune[it] / 50f }
        val floats = if (mode == RICH) EnhanceCore.richLut(thumb(src, 128), iso, t[0], t[1], t[2], t[3]) else if (mode == AI) model(ctx).lut(thumb(src, EnhanceCore.AI_SIDE)) else EnhanceCore.autoLut(thumb(src, 128), tune[0] / 50f, tune[1] / 50f, tune[2] / 50f, tune[3] / 50f)
        return CineLut.applyBitmap(src, CineLut.Data(EnhanceCore.N, floats, pure = true), if (mode == RICH) (strength * 100 / 70).coerceAtMost(100) else strength)
    }
}
