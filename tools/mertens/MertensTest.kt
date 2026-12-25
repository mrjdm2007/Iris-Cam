import com.example.videocam.*
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

fun load(p: String): Triple<IntArray, Int, Int> {
    val b = ImageIO.read(File(p)); val w = b.width; val h = b.height
    val a = IntArray(w * h); b.getRGB(0, 0, w, h, a, 0, w); return Triple(a, w, h)
}
fun box(a: IntArray, w: Int, h: Int, f: Int): IntArray {
    val ww = w / f; val hh = h / f; val o = IntArray(ww * hh)
    for (y in 0 until hh) for (x in 0 until ww) {
        var r = 0; var g = 0; var bl = 0
        for (j in 0 until f) for (i in 0 until f) { val p = a[(y * f + j) * w + x * f + i]; r += (p shr 16) and 255; g += (p shr 8) and 255; bl += p and 255 }
        val n = f * f
        o[y * ww + x] = (0xFF shl 24) or ((r / n) shl 16) or ((g / n) shl 8) or (bl / n)
    }
    return o
}
fun save(a: IntArray, w: Int, h: Int, p: String) {
    val b = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB); b.setRGB(0, 0, w, h, a, 0, w); ImageIO.write(b, "png", File(p))
}
fun main(args: Array<String>) {
    val dir = args[0]; val f = args[1].toInt(); val mode = args[2]
    val fr = (0..2).map { load("$dir/f$it.png") }
    val w = fr[0].second; val h = fr[0].third
    val frames = Array(3) { fr[it].first }
    val work = Array(3) { box(frames[it], w, h, f) }
    val p = when (mode) {
        "ident" -> MertensParams(saturationExp = 1f, refBias = 0f, finish = false, deghost = false)
        "raw" -> MertensParams(saturationExp = 1f, refBias = 0f, contrastFloor = 0f, saturationFloor = 0f, deghost = false, finish = false)
        else -> MertensParams(debug = true)
    }
    val t0 = System.nanoTime()
    val (prep, out) = Mertens.fuseInMemory(frames, w, h, work, w / f, h / f, 1, floatArrayOf(0.574f, 1f, 1.741f), p)
    println("time ms: ${(System.nanoTime() - t0) / 1e6}  shifts: " + prep.shifts.joinToString { "(%.2f,%.2f)".format(it[0], it[1]) } + "  ghost=${prep.ghostFraction}")
    prep.debugGhost?.forEachIndexed { k, g -> if (g != null) { var c = 0; for (v in g) if (v < 0.5f) c++; println("ghost frame $k: ${100.0 * c / g.size}%")
        save(IntArray(g.size) { val v = (g[it] * 255).toInt(); (0xFF shl 24) or (v shl 16) or (v shl 8) or v }, w / f, h / f, "$dir/ghost${k}_$mode.png") } }
    save(out, w, h, "$dir/out_$mode.png")
    save(prep.preview, w / f, h / f, "$dir/prev_$mode.png")
    prep.gain?.let { g ->
        val gi = IntArray(g.size) { val v = (g[it] * 255).toInt().coerceIn(0, 255); (0xFF shl 24) or (v shl 16) or (v shl 8) or v }
        save(gi, prep.gainW, prep.gainH, "$dir/gain_$mode.png")
        println("gain map ${prep.gainW}x${prep.gainH} mean=${g.average()} max=${g.max()}")
    }
}
