package com.example.videocam

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.os.Build

/**
 * Photo JPEG decode that always lands in sRGB, 8-bit ARGB. A Display P3 JPEG otherwise decodes into a P3 bitmap whose
 * pixel values the GPU passes treat as sRGB (desaturated / shifted colour after re-encode).
 */
object ImgDecode {
    fun opts(o: BitmapFactory.Options = BitmapFactory.Options()): BitmapFactory.Options = o.apply {
        inPreferredConfig = Bitmap.Config.ARGB_8888
        if (Build.VERSION.SDK_INT >= 26) inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
    }

    fun decode(b: ByteArray): Bitmap =
        BitmapFactory.decodeByteArray(b, 0, b.size, opts()) ?: throw IllegalStateException("JPEG could not be decoded")
}
