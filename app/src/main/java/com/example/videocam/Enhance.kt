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
    const val LIFT_PREF = "enhance_lift2"
    const val LIFT_DEFAULT = 18
    private const val MAX_LIFT = 0.6f // Zero-DCE opacity with the Shadow lifting slider at 100

    fun label(mode: Int) = if (mode == OFF) NAMES[0] else NAMES[1]
    val NAMES = listOf("Off", "AI Shadows + Colour")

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
        val lift = ctx.getSharedPreferences("iris_ui", 0).getInt(LIFT_PREF, LIFT_DEFAULT).coerceIn(0, 100)
        if (liftShadows && lift > 0 && ZeroDce.available()) {
            val copy = src.copy(Bitmap.Config.ARGB_8888, true)
            if (copy != null) {
                if (ZeroDce.apply(copy, MAX_LIFT * lift / 100f)) base = copy else copy.recycle()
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
        return twoPass(ctx, src, strength, liftShadows) // the only colour option
    }
}
