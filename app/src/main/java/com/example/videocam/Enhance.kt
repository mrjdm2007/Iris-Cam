package com.example.videocam

import android.content.Context
import android.graphics.Bitmap

/** Optional colour enhancement of saved photos (Settings). */
object Enhance {
    const val OFF = 0
    const val AUTO = 1
    const val AI = 2
    const val RICH = 3
    val NAMES = listOf("Off", "Auto Enhance", "AI Enhance", "Rich Colour")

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

    /** Returns [src] itself when there is nothing to do. */
    fun apply(ctx: Context, src: Bitmap, mode: Int, strength: Int, tune: IntArray, iso: Int = 100): Bitmap {
        if (mode == OFF || strength <= 0) return src
        val t = FloatArray(4) { tune[it] / 50f }
        val floats = if (mode == RICH) EnhanceCore.richLut(thumb(src, 128), iso, t[0], t[1], t[2], t[3]) else if (mode == AI) model(ctx).lut(thumb(src, EnhanceCore.AI_SIDE)) else EnhanceCore.autoLut(thumb(src, 128), tune[0] / 50f, tune[1] / 50f, tune[2] / 50f, tune[3] / 50f)
        return CineLut.applyBitmap(src, CineLut.Data(EnhanceCore.N, floats, pure = true), if (mode == RICH) (strength * 100 / 70).coerceAtMost(100) else strength)
    }
}
