package com.example.videocam

import android.graphics.Bitmap
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Cinema colour LUTs.
 *
 * Three built-in looks (ids 33, 34, 35) are generated here as 33x33x33 3D LUTs, so they are original
 * work rather than copies of anyone's proprietary profile. Each one is a filmic tone curve (lifted but
 * clean blacks, gentle mid contrast, long highlight shoulder) plus restrained colour: saturation rolls
 * off in the highlights and deepest shadows, skin hues are pulled slightly toward orange, greens go a
 * little olive, blues lean a little teal, and the shadows/highlights get a faint cool/warm split.
 *
 * For video the three built-in looks are made to sit on top of the app's flat profile: the LUT first undoes
 * the flat tone curve ([Look.FLAT_POINTS]) and then grades, the way a log + LUT workflow does. The camera
 * records the flat, highlight-friendly image and the look turns it into the finished picture. Photos use the
 * normal (non-flat) variant.
 *
 * The same LUT is used by the live preview shader, the video recorder shader and (on the CPU) saved
 * photos, so what you see is what is recorded. Id [CUSTOM_ID] is a user-imported .cube file.
 *
 * LUT input is the camera's normal display-referred output (not log footage), so these looks are
 * tuned for that. Log-to-Rec.709 LUTs from camera makers expect log footage and will look wrong on it.
 */
object CineLut {
    const val CUSTOM_ID = 32
    const val FILM_ROSE = 36
    const val FILM_TEAL = 37
    const val FILM_MIST = 38
    const val FILM_LAVENDER = 39
    const val IR_COLOUR = 40
    const val IR_MONO = 41
    const val RAW_MONO = 42
    private const val N = 33
    private const val CUSTOM_FILE = "custom_look.cube"

    /** [floats] is n*n*n RGB triples, red fastest (the .cube ordering). */
    /** [pure] = a colour profile: applied at full strength with no roll-off or skin lock mixed in. */
    class Data(val n: Int, val floats: FloatArray, val pure: Boolean = false) {
        /** RGBA8 strip for GL: width n*n, height n, texel (b*n + r, g). */
        val strip: ByteArray = buildStrip(n, floats)

        /** Same strip as RGBA half floats (bit patterns): no 8-bit rounding of the 33^3 nodes. Built on first use. */
        val half: ShortArray by lazy { buildHalfStrip(n, floats) }
    }

    @android.annotation.SuppressLint("NewApi")
    private fun buildHalfStrip(n: Int, f: FloatArray): ShortArray {
        val out = ShortArray(n * n * n * 4)
        val one = android.util.Half.toHalf(1f)
        for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) {
            val src = ((b * n + g) * n + r) * 3
            val dst = (g * n * n + b * n + r) * 4
            out[dst] = android.util.Half.toHalf(f[src].coerceIn(0f, 1f))
            out[dst + 1] = android.util.Half.toHalf(f[src + 1].coerceIn(0f, 1f))
            out[dst + 2] = android.util.Half.toHalf(f[src + 2].coerceIn(0f, 1f))
            out[dst + 3] = one
        }
        return out
    }

    private fun q(v: Float): Int = (v.coerceIn(0f, 1f) * 255f + 0.5f).toInt()

    private fun buildStrip(n: Int, f: FloatArray): ByteArray {
        val out = ByteArray(n * n * n * 4)
        for (b in 0 until n) {
            for (g in 0 until n) {
                for (r in 0 until n) {
                    val src = ((b * n + g) * n + r) * 3
                    val dst = (g * n * n + b * n + r) * 4
                    out[dst] = q(f[src]).toByte()
                    out[dst + 1] = q(f[src + 1]).toByte()
                    out[dst + 2] = q(f[src + 2]).toByte()
                    out[dst + 3] = 0xFF.toByte()
                }
            }
        }
        return out
    }

    private class Curve(val xs: FloatArray, val ys: FloatArray) {
        private val m = FloatArray(xs.size)

        init {
            val n = xs.size
            val d = FloatArray(n - 1) { (ys[it + 1] - ys[it]) / (xs[it + 1] - xs[it]) }
            m[0] = d[0]
            m[n - 1] = d[n - 2]
            for (i in 1 until n - 1) {
                m[i] = if (d[i - 1] * d[i] <= 0f) 0f else (d[i - 1] + d[i]) / 2f
            }
            for (i in 0 until n - 1) {
                if (d[i] == 0f) {
                    m[i] = 0f
                    m[i + 1] = 0f
                } else {
                    val a = m[i] / d[i]
                    val b = m[i + 1] / d[i]
                    val s = a * a + b * b
                    if (s > 9f) {
                        val t = 3f / sqrt(s)
                        m[i] = t * a * d[i]
                        m[i + 1] = t * b * d[i]
                    }
                }
            }
        }

        fun eval(x: Float): Float {
            val xc = x.coerceIn(xs[0], xs[xs.size - 1])
            var i = 0
            while (i < xs.size - 2 && xc > xs[i + 1]) i++
            val h = xs[i + 1] - xs[i]
            val t = (xc - xs[i]) / h
            val t2 = t * t
            val t3 = t2 * t
            return (2f * t3 - 3f * t2 + 1f) * ys[i] +
                (t3 - 2f * t2 + t) * h * m[i] +
                (-2f * t3 + 3f * t2) * ys[i + 1] +
                (t3 - t2) * h * m[i + 1]
        }
    }

    private class Params(
        val ys: FloatArray,
        val chMix: Float,        // how much of the per-channel curve (filmic hue/saturation behaviour) to blend in
        val sat: Float,          // overall saturation
        val greenSat: Float,     // saturation of greens
        val blueShift: Float,    // degrees blues lean toward teal
        val blueSat: Float,      // saturation of blues
        val shadowTint: Float,   // strength of the cool shadow tint
        val highWarm: Float      // strength of the warm highlight tint
    )

    private val XS = floatArrayOf(0f, 0.05f, 0.12f, 0.25f, 0.40f, 0.55f, 0.70f, 0.82f, 0.92f, 1f)

    private val params: Map<Int, Params> = mapOf(
        // Cinema Natural: clean, neutral, soft shoulder
        33 to Params(
            floatArrayOf(0.020f, 0.045f, 0.110f, 0.235f, 0.395f, 0.560f, 0.715f, 0.825f, 0.905f, 0.955f),
            0.30f, 0.97f, 0.92f, 5f, 0.95f, 1.0f, 1.0f
        ),
        // Cinema Rich: more contrast and colour depth, deeper blacks, stronger teal/warm split
        34 to Params(
            floatArrayOf(0.012f, 0.030f, 0.085f, 0.205f, 0.385f, 0.575f, 0.735f, 0.845f, 0.920f, 0.965f),
            0.50f, 1.07f, 0.90f, 7f, 1.00f, 1.6f, 1.5f
        ),
        // Cinema Soft: low contrast, lifted blacks, creamy highlights, gentle colour
        35 to Params(
            floatArrayOf(0.040f, 0.065f, 0.125f, 0.245f, 0.395f, 0.545f, 0.690f, 0.800f, 0.885f, 0.940f),
            0.25f, 0.88f, 0.88f, 4f, 0.90f, 0.8f, 0.8f
        )
    )


    // ---------- vintage film looks (fitted to four reference film stills) ----------

    /** Per-channel tone curves (at [XS]) plus saturation. The tints, black lift and highlight roll-off come from the curves. */
    private class FilmParams(val r: FloatArray, val g: FloatArray, val b: FloatArray, val sat: Float)

    private val film: Map<Int, FilmParams> = mapOf(
        // Faded rose: magenta-pink wash, soft lifted blacks, low highlights (warm 90s print)
        FILM_ROSE to FilmParams(
            floatArrayOf(0.085f, 0.110f, 0.175f, 0.300f, 0.440f, 0.570f, 0.680f, 0.760f, 0.815f, 0.855f),
            floatArrayOf(0.055f, 0.080f, 0.140f, 0.250f, 0.380f, 0.500f, 0.610f, 0.690f, 0.745f, 0.785f),
            floatArrayOf(0.065f, 0.090f, 0.150f, 0.265f, 0.395f, 0.520f, 0.625f, 0.705f, 0.760f, 0.800f),
            0.90f
        ),
        // Cross-processed teal: cyan highlights, green mids, purple shadows, red crushed in the highlights, high saturation
        FILM_TEAL to FilmParams(
            floatArrayOf(0.085f, 0.100f, 0.135f, 0.205f, 0.295f, 0.375f, 0.440f, 0.490f, 0.525f, 0.550f),
            floatArrayOf(0.030f, 0.050f, 0.110f, 0.240f, 0.400f, 0.560f, 0.700f, 0.800f, 0.865f, 0.910f),
            floatArrayOf(0.095f, 0.110f, 0.150f, 0.250f, 0.380f, 0.500f, 0.620f, 0.700f, 0.760f, 0.805f),
            1.12f
        ),
        // Sea mist: muted green-teal, low saturation, lifted blacks, soft cool highlights
        FILM_MIST to FilmParams(
            floatArrayOf(0.120f, 0.135f, 0.175f, 0.265f, 0.385f, 0.500f, 0.600f, 0.675f, 0.730f, 0.770f),
            floatArrayOf(0.100f, 0.120f, 0.170f, 0.280f, 0.415f, 0.550f, 0.670f, 0.760f, 0.820f, 0.865f),
            floatArrayOf(0.140f, 0.155f, 0.195f, 0.285f, 0.405f, 0.530f, 0.640f, 0.720f, 0.780f, 0.820f),
            0.78f
        ),
        // Lavender haze: strong blue/violet lift in the blacks, periwinkle highlights, low contrast
        FILM_LAVENDER to FilmParams(
            floatArrayOf(0.110f, 0.125f, 0.165f, 0.260f, 0.365f, 0.465f, 0.535f, 0.585f, 0.625f, 0.655f),
            floatArrayOf(0.120f, 0.135f, 0.175f, 0.275f, 0.385f, 0.485f, 0.565f, 0.625f, 0.665f, 0.695f),
            floatArrayOf(0.220f, 0.235f, 0.275f, 0.360f, 0.460f, 0.575f, 0.675f, 0.745f, 0.795f, 0.825f),
            0.82f
        )
    )

    private fun generateFilm(p: FilmParams, flat: Boolean): Data {
        val cr = Curve(XS, p.r)
        val cg = Curve(XS, p.g)
        val cb = Curve(XS, p.b)
        val f = FloatArray(N * N * N * 3)
        for (b in 0 until N) for (g in 0 until N) for (r in 0 until N) {
            var ri = r / (N - 1f)
            var gi = g / (N - 1f)
            var bi = b / (N - 1f)
            if (flat) {
                ri = flatInv(ri); gi = flatInv(gi); bi = flatInv(bi)
            }
            val ro = cr.eval(ri)
            val go = cg.eval(gi)
            val bo = cb.eval(bi)
            val l = 0.2126f * ro + 0.7152f * go + 0.0722f * bo
            val i = ((b * N + g) * N + r) * 3
            f[i] = (l + (ro - l) * p.sat).coerceIn(0f, 1f)
            f[i + 1] = (l + (go - l) * p.sat).coerceIn(0f, 1f)
            f[i + 2] = (l + (bo - l) * p.sat).coerceIn(0f, 1f)
        }
        return Data(N, f)
    }

    // ---------- infrared looks ----------

    /** Foliage-bright, sky-dark "infrared" brightness from visible RGB (green reflects strongly, blue is absorbed). */
    private fun irLevel(r: Float, g: Float, b: Float): Float = (0.25f * r + 1.0f * g - 0.55f * b + 0.10f).coerceIn(0f, 1f)

    private fun generateIr(colour: Boolean, flat: Boolean): Data {
        val f = FloatArray(N * N * N * 3)
        for (b in 0 until N) for (g in 0 until N) for (r in 0 until N) {
            var ri = r / (N - 1f)
            var gi = g / (N - 1f)
            var bi = b / (N - 1f)
            if (flat) {
                ri = flatInv(ri); gi = flatInv(gi); bi = flatInv(bi)
            }
            val ir = irLevel(ri, gi, bi)
            val i = ((b * N + g) * N + r) * 3
            if (colour) {
                // false-colour infrared: foliage turns pink/red, sky and water cyan, skin pale and warm
                val oR = ir
                val oG = 0.88f * bi + 0.10f * ri - 0.15f * ir
                val oB = 0.60f * bi + 0.34f * ir + 0.10f * ri
                f[i] = oR.coerceIn(0f, 1f)
                f[i + 1] = oG.coerceIn(0f, 1f)
                f[i + 2] = oB.coerceIn(0f, 1f)
            } else {
                // black and white infrared: bright glowing foliage, deep dark sky, gentle S-curve
                val s = ir * ir * (3f - 2f * ir)
                val v = (ir * 0.45f + s * 0.55f).coerceIn(0f, 1f)
                f[i] = v
                f[i + 1] = v
                f[i + 2] = v
            }
        }
        return Data(N, f)
    }

    // Safe to read from any thread without a lock: building one look must not make the screen wait for another.
    private val cache = java.util.concurrent.ConcurrentHashMap<Int, Data>()
    private val customLock = Any()

    @Volatile
    var customDir: File? = null
    @Volatile private var custom: Data? = null
    @Volatile private var customLoaded = false

    /** Whether a look has a LUT. Answers at once (no building, no file parsing), so menus can call it freely. */
    fun has(id: Int): Boolean {
        if (id != CUSTOM_ID) return isBuiltin(id) || ColourProfiles.isColour(id)
        if (customLoaded) return custom != null
        return customDir?.let { File(it, CUSTOM_FILE).exists() } == true
    }

    /** True for the three built-in cinema looks (they are designed to be applied to flat video). */
    fun isBuiltin(id: Int): Boolean = params.containsKey(id) || film.containsKey(id) || id == IR_COLOUR || id == IR_MONO

    /**
     * [flat] = the incoming picture was recorded with the flat tone curve, so the LUT starts by undoing it.
     * Only the built-in looks have a flat variant; an imported .cube is used as is.
     */
    fun get(id: Int, flat: Boolean = false): Data? {
        if (id == CUSTOM_ID) {
            val dir = customDir ?: return custom
            if (!customLoaded) synchronized(customLock) {
                if (!customLoaded) {
                    custom = try {
                        val f = File(dir, CUSTOM_FILE)
                        if (f.exists()) parseCube(f.readText()) else null
                    } catch (_: Throwable) {
                        null
                    }
                    customLoaded = true
                }
            }
            return custom
        }
        if (ColourProfiles.isColour(id)) return cache.getOrPut(id) { Data(N, ColourProfiles.build(id, N), true) }
        val fp = film[id]
        if (fp != null) return cache.getOrPut(if (flat) id + 100 else id) { generateFilm(fp, flat) }
        if (id == IR_COLOUR || id == IR_MONO) return cache.getOrPut(if (flat) id + 100 else id) { generateIr(id == IR_COLOUR, flat) }
        val p = params[id] ?: return null
        return cache.getOrPut(if (flat) id + 100 else id) { generate(p, flat) }
    }

    /** Parse, resample to at most 33 points per side, and keep an imported .cube as the custom look. */
    fun importCube(text: String): Boolean {
        val d = parseCube(text) ?: return false
        val dir = customDir ?: return false
        return try {
            synchronized(customLock) {
                File(dir, CUSTOM_FILE).writeText(text)
                custom = d
                customLoaded = true
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun parseCube(text: String): Data? {
        var size = 0
        var oneD = false
        val vals = ArrayList<Float>()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val up = line.uppercase()
            val parts = line.split(Regex("\\s+"))
            when {
                up.startsWith("LUT_3D_SIZE") -> size = parts.getOrNull(1)?.toIntOrNull() ?: 0
                up.startsWith("LUT_1D_SIZE") -> oneD = true
                up.startsWith("TITLE") || up.startsWith("DOMAIN") || up.startsWith("LUT_") -> {}
                else -> {
                    if (parts.size >= 3) {
                        val r = parts[0].toFloatOrNull()
                        val g = parts[1].toFloatOrNull()
                        val b = parts[2].toFloatOrNull()
                        if (r != null && g != null && b != null) {
                            vals.add(r)
                            vals.add(g)
                            vals.add(b)
                        }
                    }
                }
            }
        }
        if (oneD || size < 2 || size > 129 || vals.size != size * size * size * 3) return null
        val src = FloatArray(vals.size) { vals[it] }
        if (size <= N) return Data(size, src)
        // resample big cubes down to 33 so the GL texture stays small
        val out = FloatArray(N * N * N * 3)
        val rgb = FloatArray(3)
        for (b in 0 until N) {
            for (g in 0 until N) {
                for (r in 0 until N) {
                    sample(src, size, r / (N - 1f), g / (N - 1f), b / (N - 1f), rgb)
                    val i = ((b * N + g) * N + r) * 3
                    out[i] = rgb[0]
                    out[i + 1] = rgb[1]
                    out[i + 2] = rgb[2]
                }
            }
        }
        return Data(N, out)
    }

    /** Trilinear lookup of a cube of [n] points per side. */
    private fun sample(f: FloatArray, n: Int, r: Float, g: Float, b: Float, out: FloatArray) {
        val sc = (n - 1).toFloat()
        val rp = r.coerceIn(0f, 1f) * sc
        val gp = g.coerceIn(0f, 1f) * sc
        val bp = b.coerceIn(0f, 1f) * sc
        val r0 = min(rp.toInt(), n - 2)
        val g0 = min(gp.toInt(), n - 2)
        val b0 = min(bp.toInt(), n - 2)
        val fr = rp - r0
        val fg = gp - g0
        val fb = bp - b0
        var oR = 0f
        var oG = 0f
        var oB = 0f
        for (db in 0..1) {
            for (dg in 0..1) {
                for (dr in 0..1) {
                    val w = (if (dr == 1) fr else 1f - fr) * (if (dg == 1) fg else 1f - fg) * (if (db == 1) fb else 1f - fb)
                    val idx = (((b0 + db) * n + (g0 + dg)) * n + (r0 + dr)) * 3
                    oR += f[idx] * w
                    oG += f[idx + 1] * w
                    oB += f[idx + 2] * w
                }
            }
        }
        out[0] = oR
        out[1] = oG
        out[2] = oB
    }

    /**
     * The LOG layer with a look on top of it, as one LUT: [look] sees the log picture. [matrix] is used for looks
     * that are colour matrices rather than LUTs.
     */
    @Synchronized
    fun stack(logId: Int, look: Int, strength: Float, matrix: FloatArray?): Data? {
        val base = get(logId) ?: return null
        if (look <= 0 || strength <= 0f) return base
        val key = java.util.Objects.hash(logId, look, (strength * 100).toInt(), matrix?.contentHashCode() ?: 0).and(0x3FFFFFFF) or 0x40000000
        cache[key]?.let { return it }
        val top = get(look)
        if (top == null && matrix == null) return base
        val out = base.floats.copyOf()
        val v = FloatArray(3)
        val c = FloatArray(3)
        var i = 0
        while (i < out.size) {
            for (k in 0..2) { v[k] = out[i + k]; c[k] = v[k] }
            if (top != null) ColourProfiles.lookup(top.floats, top.n, c)
            else for (k in 0..2) c[k] = matrix!![k * 5] * v[0] + matrix[k * 5 + 1] * v[1] + matrix[k * 5 + 2] * v[2] + matrix[k * 5 + 4] / 255f
            val s = if (top != null) strength else 1f // a matrix already carries its strength
            for (k in 0..2) out[i + k] = (v[k] + (c[k] - v[k]) * s).coerceIn(0f, 1f)
            i += 3
        }
        cache.keys.removeAll { it >= 0x40000000 } // only the combination in use is kept
        return Data(base.n, out, true).also { cache[key] = it }
    }

    /** Colour profiles ignore the look strength slider. */
    fun strength(id: Int, percent: Int) = if (ColourProfiles.isColour(id)) 100 else percent

    /** Apply a LUT to a saved still. [strength] is 0..100. */
    fun applyBitmap(src: Bitmap, d: Data, strength: Int): Bitmap {
        val amount = strength.coerceIn(0, 100) / 100f
        if (amount <= 0f) return src
        val w = src.width
        val h = src.height
        val out = Deep.like(src, w, h)
        val deep = Deep.isDeep(src)
        val roll = if (d.pure) 0 else ToneFx.roll().coerceIn(0, 2)
        val skinA = if (d.pure) 0f else ToneFx.skinAmount()
        // 32-row bands spread over the cores the Performance setting allows
        val band = 32
        if (!deep && d.pure) {
            fastGrade(src, out, d, amount)
            return out
        }
        Perf.parallelFor((h + band - 1) / band) { bi ->
            val y0 = bi * band
            val rows = minOf(band, h - y0)
            val rgb = FloatArray(3)
            val tmp = FloatArray(3)
            val graded = FloatArray(3)
            fun grade(r0: Float, g0: Float, b0: Float) {
                var r = r0; var g = g0; var b = b0
                if (roll > 0) { ToneFx.rollOffCpu(r, g, b, roll, tmp); r = tmp[0].coerceIn(0f, 1f); g = tmp[1].coerceIn(0f, 1f); b = tmp[2].coerceIn(0f, 1f) }
                sample(d.floats, d.n, r, g, b, rgb)
                var nr = r + (rgb[0] - r) * amount
                var ng = g + (rgb[1] - g) * amount
                var nb = b + (rgb[2] - b) * amount
                if (skinA > 0f) { ToneFx.skinLockCpu(r, g, b, nr, ng, nb, skinA, tmp); nr = tmp[0]; ng = tmp[1]; nb = tmp[2] }
                graded[0] = nr; graded[1] = ng; graded[2] = nb
            }
            if (deep) {
                val px = Deep.readRows(src, y0, rows)
                for (i in 0 until w * rows) {
                    val o = i * 4
                    grade(px[o].coerceIn(0f, 1f), px[o + 1].coerceIn(0f, 1f), px[o + 2].coerceIn(0f, 1f))
                    px[o] = graded[0]; px[o + 1] = graded[1]; px[o + 2] = graded[2]
                }
                Deep.writeRows(out, y0, rows, px)
            } else {
                val buf = IntArray(w * rows)
                src.getPixels(buf, 0, w, 0, y0, w, rows)
                for (i in buf.indices) {
                    val px = buf[i]
                    grade(((px shr 16) and 0xFF) / 255f, ((px shr 8) and 0xFF) / 255f, (px and 0xFF) / 255f)
                    buf[i] = (px and 0xFF000000.toInt()) or (q(graded[0]) shl 16) or (q(graded[1]) shl 8) or q(graded[2])
                }
                out.setPixels(buf, 0, w, 0, y0, w, rows)
            }
        }
        return out
    }

    /** 8-bit fast path for pure LUTs (colour enhance): table lookups for the cell positions. */
    private fun fastGrade(src: Bitmap, out: Bitmap, d: Data, amount: Float) {
        val n = d.n
        val w = src.width
        val h = src.height
        // same float maths and 8-point blend as sample(), so colours match exactly; only repeated work is skipped
        val cell = IntArray(256) { min((it / 255f * (n - 1)).toInt(), n - 2) }
        val frac = FloatArray(256) { it / 255f * (n - 1) - cell[it] }
        val f = d.floats
        val sg = 3 * n
        val sb = 3 * n * n
        val band = 32
        Perf.parallelFor((h + band - 1) / band) { bi ->
            val y0 = bi * band
            val rows = minOf(band, h - y0)
            val buf = IntArray(w * rows)
            src.getPixels(buf, 0, w, 0, y0, w, rows)
            var last = 0
            var lastOut = 0
            var have = false
            for (i in buf.indices) {
                val px = buf[i]
                if (have && px == last) { buf[i] = lastOut; continue }
                val r = (px shr 16) and 255
                val g = (px shr 8) and 255
                val b = px and 255
                val x = frac[r]; val y = frac[g]; val z = frac[b]
                val p = cell[b] * sb + cell[g] * sg + cell[r] * 3
                val u = 1f - z
                val xy = x * y
                val a3 = xy; val a1 = x - xy; val a2 = y - xy; val a0 = 1f - x - y + xy
                val w0 = u * a0; val w1 = u * a1; val w2 = u * a2; val w3 = u * a3
                val w4 = z * a0; val w5 = z * a1; val w6 = z * a2; val w7 = z * a3
                val p1 = p + 3; val p2 = p + sg; val p3 = p2 + 3
                val p4 = p + sb; val p5 = p4 + 3; val p6 = p4 + sg; val p7 = p6 + 3
                val gr = w0 * f[p] + w1 * f[p1] + w2 * f[p2] + w3 * f[p3] + w4 * f[p4] + w5 * f[p5] + w6 * f[p6] + w7 * f[p7]
                val gg = w0 * f[p + 1] + w1 * f[p1 + 1] + w2 * f[p2 + 1] + w3 * f[p3 + 1] + w4 * f[p4 + 1] + w5 * f[p5 + 1] + w6 * f[p6 + 1] + w7 * f[p7 + 1]
                val gb = w0 * f[p + 2] + w1 * f[p1 + 2] + w2 * f[p2 + 2] + w3 * f[p3 + 2] + w4 * f[p4 + 2] + w5 * f[p5 + 2] + w6 * f[p6 + 2] + w7 * f[p7 + 2]
                // from + (graded - from) * amount, in 0..255 units
                val keep = 1f - amount
                val scale = 255f * amount
                var nr = (r * keep + gr * scale + 0.5f).toInt()
                var ng = (g * keep + gg * scale + 0.5f).toInt()
                var nb = (b * keep + gb * scale + 0.5f).toInt()
                if (nr < 0) nr = 0 else if (nr > 255) nr = 255
                if (ng < 0) ng = 0 else if (ng > 255) ng = 255
                if (nb < 0) nb = 0 else if (nb > 255) nb = 255
                val res = (px and 0xFF000000.toInt()) or (nr shl 16) or (ng shl 8) or nb
                last = px; lastOut = res; have = true
                buf[i] = res
            }
            out.setPixels(buf, 0, w, 0, y0, w, rows)
        }
    }

    // ---------- procedural generation ----------

    /** Inverse of the flat tone curve: flat code value -> normal display-referred value. */
    private fun flatInv(y: Float): Float {
        val p = Look.FLAT_POINTS
        if (y <= p[1]) return p[0]
        var k = 0
        while (k + 3 < p.size) {
            val y1 = p[k + 3]
            if (y <= y1) {
                val x0 = p[k]
                val y0 = p[k + 1]
                val x1 = p[k + 2]
                return x0 + (x1 - x0) * (y - y0) / (y1 - y0)
            }
            k += 2
        }
        return p[p.size - 2]
    }

    private fun generate(p: Params, flat: Boolean): Data {
        val curve = Curve(XS, p.ys)
        val f = FloatArray(N * N * N * 3)
        val o = FloatArray(3)
        val hs = FloatArray(3)
        for (b in 0 until N) {
            for (g in 0 until N) {
                for (r in 0 until N) {
                    grade(p, curve, flat, r / (N - 1f), g / (N - 1f), b / (N - 1f), o, hs)
                    val i = ((b * N + g) * N + r) * 3
                    f[i] = o[0]
                    f[i + 1] = o[1]
                    f[i + 2] = o[2]
                }
            }
        }
        return Data(N, f)
    }

    private fun smooth(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun angleDiff(a: Float, b: Float): Float {
        var d = abs(a - b) % 360f
        if (d > 180f) d = 360f - d
        return d
    }

    /** 1 at [center] degrees, falling smoothly to 0 at [width] degrees away. */
    private fun bump(h: Float, center: Float, width: Float): Float {
        val d = angleDiff(h, center)
        return if (d >= width) 0f else 0.5f * (1f + cos(PI.toFloat() * d / width))
    }

    private fun toHsv(r: Float, g: Float, b: Float, out: FloatArray) {
        val mx = max(r, max(g, b))
        val mn = min(r, min(g, b))
        val d = mx - mn
        var h = 0f
        if (d > 1e-6f) {
            h = if (mx == r) ((g - b) / d) % 6f else if (mx == g) (b - r) / d + 2f else (r - g) / d + 4f
            h *= 60f
            if (h < 0f) h += 360f
        }
        out[0] = h
        out[1] = if (mx <= 1e-6f) 0f else d / mx
        out[2] = mx
    }

    private fun fromHsv(h: Float, s: Float, v: Float, out: FloatArray) {
        val hh = (((h % 360f) + 360f) % 360f) / 60f
        val c = v * s
        val x = c * (1f - abs(hh % 2f - 1f))
        val m = v - c
        var r = 0f
        var g = 0f
        var b = 0f
        when (hh.toInt()) {
            0 -> { r = c; g = x }
            1 -> { r = x; g = c }
            2 -> { g = c; b = x }
            3 -> { g = x; b = c }
            4 -> { r = x; b = c }
            else -> { r = c; b = x }
        }
        out[0] = r + m
        out[1] = g + m
        out[2] = b + m
    }

    private fun grade(
        p: Params, curve: Curve, flat: Boolean, rIn: Float, gIn: Float, bIn: Float, o: FloatArray, hs: FloatArray
    ) {
        val r0 = if (flat) flatInv(rIn) else rIn
        val g0 = if (flat) flatInv(gIn) else gIn
        val b0 = if (flat) flatInv(bIn) else bIn
        val y0 = 0.2126f * r0 + 0.7152f * g0 + 0.0722f * b0
        val yT = curve.eval(y0)
        val k = if (y0 > 1e-4f) yT / y0 else 1f
        // luminance-preserving path keeps hue; the per-channel path adds filmic hue/saturation behaviour
        val rL = r0 * k
        val gL = g0 * k
        val bL = b0 * k
        val rC = curve.eval(r0)
        val gC = curve.eval(g0)
        val bC = curve.eval(b0)
        var r = (rL + (rC - rL) * p.chMix).coerceIn(0f, 1f)
        var g = (gL + (gC - gL) * p.chMix).coerceIn(0f, 1f)
        var b = (bL + (bC - bL) * p.chMix).coerceIn(0f, 1f)

        toHsv(r, g, b, hs)
        var h = hs[0]
        var s = hs[1]
        val v = hs[2]
        val hiRoll = 1f - 0.38f * smooth(0.70f, 1.0f, yT)
        val loRoll = 0.72f + 0.28f * smooth(0.0f, 0.16f, yT)
        s *= p.sat * hiRoll * loRoll
        val skin = bump(h, 28f, 28f)
        h += (28f - h) * 0.10f * skin
        s *= 1f - 0.04f * skin
        val red = bump(h, 0f, 14f)
        h += 3.5f * red
        s *= 1f - 0.05f * red
        val green = bump(h, 110f, 45f)
        h -= 6f * green
        s *= 1f - (1f - p.greenSat) * green
        val blue = bump(h, 225f, 40f)
        h -= p.blueShift * blue
        s *= 1f - (1f - p.blueSat) * blue
        fromHsv(h, s.coerceIn(0f, 1f), v, o)

        val sh = 1f - smooth(0.0f, 0.35f, yT)
        val hi = smooth(0.55f, 1f, yT)
        r = o[0] - 0.010f * p.shadowTint * sh + 0.012f * p.highWarm * hi
        g = o[1] + 0.002f * p.shadowTint * sh
        b = o[2] + 0.014f * p.shadowTint * sh - 0.012f * p.highWarm * hi
        o[0] = r.coerceIn(0f, 1f)
        o[1] = g.coerceIn(0f, 1f)
        o[2] = b.coerceIn(0f, 1f)
    }
}
