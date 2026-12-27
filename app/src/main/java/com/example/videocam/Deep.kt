package com.example.videocam

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.os.Build
import android.util.Half
import java.nio.ShortBuffer

/**
 * 10-bit photo helpers. In 10-bit mode every working picture is an RGBA_F16 bitmap (half floats, gamma encoded,
 * 0..1), which holds more than 10 bits per channel. The numbers are tagged sRGB while they are processed so that no
 * step converts between colour spaces; the real gamut (Display P3) is written into the file by the encoder.
 *
 * getPixels / setPixels only speak 8-bit, so CPU effects must use [readRows] / [writeRows] on these bitmaps.
 */
object Deep {
    fun isDeep(b: Bitmap) = Build.VERSION.SDK_INT >= 26 && b.config == Bitmap.Config.RGBA_F16

    fun create(w: Int, h: Int, deep: Boolean): Bitmap =
        if (deep && Build.VERSION.SDK_INT >= 26)
            Bitmap.createBitmap(w, h, Bitmap.Config.RGBA_F16, true, ColorSpace.get(ColorSpace.Named.SRGB))
        else Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)

    /** An empty bitmap with the same precision as [src]. */
    fun like(src: Bitmap, w: Int = src.width, h: Int = src.height): Bitmap = create(w, h, isDeep(src))

    /** A mutable copy that keeps the precision of [src]. */
    fun copy(src: Bitmap): Bitmap = src.copy(if (isDeep(src)) src.config else Bitmap.Config.ARGB_8888, true)

    /** 8-bit version for the ML models (they do not accept RGBA_F16). Returns [src] itself when already 8-bit. */
    fun to8(src: Bitmap): Bitmap = if (isDeep(src)) src.copy(Bitmap.Config.ARGB_8888, false) else src

    /** Rows [y0, y0 + rows) of a deep bitmap as RGBA floats. */
    fun readRows(src: Bitmap, y0: Int, rows: Int): FloatArray {
        val w = src.width
        val band = Bitmap.createBitmap(src, 0, y0, w, rows)
        val stride = band.rowBytes / 2
        val raw = ShortArray(stride * rows)
        band.copyPixelsToBuffer(ShortBuffer.wrap(raw))
        if (band !== src) band.recycle()
        val out = FloatArray(w * rows * 4)
        for (y in 0 until rows) for (i in 0 until w * 4) out[y * w * 4 + i] = Half.toFloat(raw[y * stride + i])
        return out
    }

    /** Writes rows given as half floats (RGBA, tightly packed) to a deep bitmap. Safe to call from several threads. */
    fun writeHalfRows(dst: Bitmap, y0: Int, rows: Int, half: ShortArray) {
        val w = dst.width
        val band = create(w, rows, true)
        check(band.rowBytes == w * 8) { "Unexpected 16-bit row layout" }
        band.copyPixelsFromBuffer(ShortBuffer.wrap(half, 0, w * rows * 4))
        val paint = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC) }
        synchronized(dst) { Canvas(dst).drawBitmap(band, 0f, y0.toFloat(), paint) }
        band.recycle()
    }

    fun writeRows(dst: Bitmap, y0: Int, rows: Int, px: FloatArray) {
        val half = ShortArray(dst.width * rows * 4)
        for (i in half.indices) half[i] = Half.toHalf(px[i].coerceIn(0f, 1f))
        writeHalfRows(dst, y0, rows, half)
    }
}
