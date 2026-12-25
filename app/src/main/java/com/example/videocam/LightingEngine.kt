package com.example.videocam

import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sin

/** One entry of the lighting picker. [asset] is the photo or preview shown next to it. */
class LightingMode(val name: String, val desc: String, val asset: String)

object LightingModes {
    val all: List<LightingMode> = listOf(
        LightingMode("Thunder / Lightning", "Stark, sudden, cool electric blue-white flashes with hard dramatic shadows", "lighting/lt01.jpg"),
        LightingMode("Campfire / Fireplace", "Deep, flickering warm amber and fiery orange glow from a hearth or camp", "lighting/lt02.jpg"),
        LightingMode("TV Screen Glow", "Shifting, flickering cool cyan, teal and pale blue bouncing onto the viewer", "lighting/lt03.jpg"),
        LightingMode("Emergency / Siren", "Rapidly alternating, high-intensity split red and blue strobe illumination", "lighting/lt04.jpg"),
        LightingMode("Golden Hour / Sunset", "Deep, radiant honey-gold warm continuous glow with glowing rim-lit highlights", "lighting/lt05.jpg"),
        LightingMode("Neon Cyberpunk", "Saturated, vibrant pink and blue neon nightlife illumination", "lighting/lt06.jpg"),
        LightingMode("Bioluminescence", "Glowing, ethereal aquatic cyan lighting casting mysterious oceanic tones", "lighting/lt07.jpg"),
        LightingMode("Welding / Industrial", "Blinding, erratic cool blue-white electric spark flash with harsh-contrast shadows", "lighting/lt08.jpg"),
        LightingMode("Passing Headlights", "Sweeping, directional warm halogen and cool headlight beams passing by", "lighting/lt09.jpg"),
        LightingMode("Tactical Red", "Monochromatic red glow, dramatic combat / darkroom / submarine atmosphere", "lighting/lt10.jpg"),
        LightingMode("Aurora Borealis", "Ethereal, gently pulsing spectral green and violet ambient glow", "lighting/lt11.jpg"),
        LightingMode("Sci-Fi Alien Glow", "Eerie, radioactive vibrant acid green and phosphor glowing light", "lighting/lt12.jpg"),
        LightingMode("Soft Daylight Key", "Clean neutral 5600 K daylight wash: a bright, even key for faces, products and interviews", "lighting/lt13.jpg"),
        LightingMode("Warm Tungsten", "Cosy 3200 K tungsten bulb warmth with a barely visible lamp hum", "lighting/lt14.jpg"),
        LightingMode("Window Light", "Soft directional window light from one side with slow cloud drift and gentle falloff", "lighting/lt15.jpg"),
        LightingMode("Overcast Softbox", "Cool 6500 K overcast softbox from above: flat, clean and very forgiving", "lighting/lt16.jpg"),
        LightingMode("Beauty Glow", "Flattering soft pink-white glow that smooths skin and lifts the eyes", "lighting/lt17.jpg"),
        LightingMode("Teal & Orange Cinema", "Cinema split: cool teal on one side, warm orange on the other, slowly drifting", "lighting/lt18.jpg"),
        LightingMode("Dual Rim Blue / Amber", "Saturated blue and amber edge lights from opposite sides for separation and mood", "lighting/lt19.jpg"),
        LightingMode("Candlelight", "Soft, gently flickering warm candle light with a golden glow", "lighting/lt20.jpg"),
        LightingMode("Blue Hour Dusk", "Cool twilight sky above with a warm afterglow low on the horizon", "lighting/lt21.jpg"),
        LightingMode("Slow Colour Cycle", "Smooth, slow hue rotation for coloured backgrounds, products and music videos", "lighting/lt22.jpg"),
        LightingMode("Moonlight", "Clean cool moonlight key with a soft silver-blue fill: a night look without the murk", "lighting/lt23.jpg"),
        LightingMode("Concert Wash", "Slow drifting magenta, blue and violet stage wash with a soft beat, no strobing", "lighting/lt24.jpg"),
        LightingMode("Festival Diya Glow", "Warm golden diya glow with twinkling sparks, festive and flattering", "lighting/lt25.jpg"),
        LightingMode("Rainy Window", "Cool rainy-window light with sliding droplet highlights and warm bokeh from the street", "lighting/lt26.jpg"),
        LightingMode("Sunrise Dawn", "Soft sunrise gradient from deep blue sky through rose to warm gold", "lighting/lt27.jpg"),
        LightingMode("Night Drive", "Orange street lamps and cool headlights sweeping across the face on a night drive", "lighting/lt28.jpg"),
        LightingMode("Pool Caustics", "Bright aqua light with shimmering pool-water caustics", "lighting/lt29.jpg"),
        LightingMode("Magenta Sunset", "Purple, magenta and orange sunset sky with a low glowing sun", "lighting/lt30.jpg")
    )
}

/** A soft coloured light (or a tiny dot) in screen-relative coordinates. Radius is relative to sqrt(width * height). */
class LightSpot {
    var x = 0f
    var y = 0f
    var r = 0f
    var cr = 0
    var cg = 0
    var cb = 0
    var a = 0f
    var dot = false
}

/**
 * Live lighting conditions. Every frame is a pure function of the time inside a 15 second loop (the effect simply
 * repeats), made of a base colour plus a few coloured lights in different zones of the screen. It is drawn at low
 * resolution, so it costs very little GPU and battery. Mirror of the JavaScript engine in monitor.html.
 */
class LightingEngine(val mode: Int) {
    companion object {
        const val LOOP = 15.0
    }

    val baseRgb = FloatArray(3)
    val spots = ArrayList<LightSpot>(48)
    var count = 0
        private set

    private class Strike(val t: Double, val dts: DoubleArray, val amps: DoubleArray, val x: Double, val sc: Double)
    private class Scene(val t: Double, val c: Int, val c2: Int, val i: Double, val x: Double)
    private class Plank(val t: Double, val x: Double, val y: Double, val life: Double, val c: Int)
    private class Spark(val t: Double, val a: Double, val v: Double)
    private class Car(val t: Double, val dir: Double, val dur: Double, val warm: Boolean, val y: Double)
    private class Twinkle(val x: Double, val y: Double, val k: Int, val ph: Double)

    private val rnd = Random(1000L + mode * 77L)
    private val strikes = ArrayList<Strike>()
    private val scenes = ArrayList<Scene>()
    private val plank = ArrayList<Plank>()
    private val arcs = ArrayList<DoubleArray>()
    private val sparks = ArrayList<Spark>()
    private val cars = ArrayList<Car>()
    private val twinkles = ArrayList<Twinkle>()

    private fun rr(a: Double, b: Double) = a + rnd.nextDouble() * (b - a)

    init {
        when (mode) {
            0 -> {
                var t = 0.8
                while (t < 12.5) {
                    val n = 2 + rnd.nextInt(3)
                    var at = 0.0
                    val dts = DoubleArray(n)
                    val amps = DoubleArray(n)
                    for (i in 0 until n) {
                        dts[i] = at
                        amps[i] = (if (i == 0 || i == n - 1) 0.7 else 0.45) + rnd.nextDouble() * 0.3
                        at += 0.05 + rnd.nextDouble() * 0.12
                    }
                    strikes.add(Strike(t, dts, amps, 0.15 + rnd.nextDouble() * 0.7, if (rnd.nextDouble() < 0.3) 0.4 else 1.0))
                    t += 2.6 + rnd.nextDouble() * 3.2
                }
            }
            2 -> {
                var t = 0.0
                while (t < LOOP) {
                    val q = rnd.nextDouble()
                    scenes.add(Scene(t, rnd.nextInt(6), rnd.nextInt(6), if (q < 0.14) 0.12 else if (q < 0.3) 1.0 else 0.35 + rnd.nextDouble() * 0.55, 0.02 + rnd.nextDouble() * 0.2))
                    t += 0.1 + rnd.nextDouble() * (if (rnd.nextDouble() < 0.3) 1.5 else 0.5)
                }
            }
            6 -> for (j in 0 until 9) plank.add(Plank(j * 1.667 + rr(0.0, 0.6), rr(0.1, 0.9), rr(0.3, 0.95), rr(2.2, 3.6), rnd.nextInt(5)))
            7 -> {
                var u = 0.5
                while (u < 14.4) {
                    var d = rr(0.3, 1.5)
                    if (u + d > 14.6) d = 14.6 - u
                    if (d < 0.1) break
                    arcs.add(doubleArrayOf(u, u + d))
                    var s = u
                    while (s < u + d) {
                        sparks.add(Spark(s, rr(-PI * 0.95, -PI * 0.05), rr(0.25, 0.7)))
                        s += 1.0 / 45
                    }
                    u += d + rr(0.15, 0.7)
                }
            }
            8 -> for (k in 0 until 4) cars.add(Car(0.6 + k * 3.75 + rr(-0.4, 0.4), if (rnd.nextBoolean()) 1.0 else -1.0, rr(1.6, 3.4), rnd.nextDouble() < 0.55, rr(0.5, 0.68)))
            24 -> for (m in 0 until 14) twinkles.add(Twinkle(rr(0.05, 0.95), rr(0.05, 0.9), 2 + (m % 4), rr(0.0, 6.28)))
        }
    }

    private fun hash(n: Int): Double {
        var x = n * 374761393 + 668265263
        x = (x xor (x ushr 13)) * 1274126177
        x = x xor (x ushr 16)
        return (x and 0xFFFFFF) / 16777215.0
    }

    /** value noise that repeats exactly every 15 s (f = roughly how many wobbles per second) */
    private fun nz(t: Double, f: Double, seed: Int): Double {
        val n = max(2, round(f * LOOP).toInt())
        val x = t / LOOP * n
        val i = floor(x).toInt()
        val fr = x - i
        val s = fr * fr * (3 - 2 * fr)
        val k = seed * 7919
        val a = hash((i % n) * 131 + k)
        val b = hash(((i + 1) % n) * 131 + k)
        return a + (b - a) * s
    }

    private fun s(t: Double, k: Int, ph: Double = 0.0) = sin(2 * PI * k * t / LOOP + ph)
    private fun c(t: Double, k: Int, ph: Double = 0.0) = cos(2 * PI * k * t / LOOP + ph)
    private fun clamp(v: Double, a: Double, b: Double) = if (v < a) a else if (v > b) b else v
    private fun mod(a: Double, m: Double) = ((a % m) + m) % m

    private fun setBase(r: Double, g: Double, b: Double) {
        baseRgb[0] = clamp(r, 0.0, 255.0).toFloat()
        baseRgb[1] = clamp(g, 0.0, 255.0).toFloat()
        baseRgb[2] = clamp(b, 0.0, 255.0).toFloat()
    }

    private fun add(x: Double, y: Double, r: Double, cr: Int, cg: Int, cb: Int, a: Double, dot: Boolean = false) {
        if (a <= 0.003) return
        val sp: LightSpot
        if (count < spots.size) sp = spots[count] else {
            sp = LightSpot()
            spots.add(sp)
        }
        sp.x = x.toFloat(); sp.y = y.toFloat(); sp.r = r.toFloat()
        sp.cr = cr; sp.cg = cg; sp.cb = cb
        sp.a = (if (a > 1.0) 1.0 else a).toFloat()
        sp.dot = dot
        count++
    }

    private fun add(x: Double, y: Double, r: Double, col: IntArray, a: Double, dot: Boolean = false) =
        add(x, y, r, col[0], col[1], col[2], a, dot)

    /** Advance to [now] seconds (any monotonic clock); fills [baseRgb] and [spots]. */
    fun update(now: Double) {
        count = 0
        val t = mod(now, LOOP)
        when (mode) {
            0 -> thunder(t); 1 -> campfire(t); 2 -> tv(t); 3 -> siren(t); 4 -> golden(t); 5 -> neon(t)
            6 -> bio(t); 7 -> welding(t); 8 -> headlights(t); 9 -> tactical(t); 10 -> aurora(t); 11 -> alien(t)
            12 -> { val br = 0.96 + 0.04 * nz(t, 0.3, 1); setBase(228 * br, 222 * br, 212 * br)
                add(0.5, 0.12, 1.1, 255, 252, 244, 0.8 * br); add(0.5, 0.85, 0.9, 255, 246, 232, 0.4) }
            13 -> { val f = 0.97 + 0.03 * nz(t, 6.0, 2); setBase(225 * f, 140 * f, 70 * f)
                add(0.5, 0.3, 1.1, 255, 190, 115, 0.8 * f); add(0.5, 0.9, 0.9, 255, 160, 80, 0.4) }
            14 -> { val cl = 0.82 + 0.18 * nz(t, 0.25, 3); setBase(125.0, 140.0, 165.0)
                add(0.0, 0.4, 1.3, 255, 252, 246, cl); add(0.08, 0.15, 0.9, 255, 255, 255, 0.7 * cl)
                add(0.05, 0.85, 0.8, 235, 245, 255, 0.5 * cl); add(0.95, 0.5, 0.7, 150, 170, 205, 0.4) }
            15 -> { val br = 0.97 + 0.03 * s(t, 1); setBase(190 * br, 205 * br, 228 * br)
                add(0.5, 0.0, 1.3, 242, 248, 255, 0.85 * br); add(0.5, 0.95, 0.8, 215, 230, 255, 0.35) }
            16 -> { val br = 0.97 + 0.03 * s(t, 1); setBase(232 * br, 178 * br, 184 * br)
                add(0.5, 0.35, 1.1, 255, 232, 226, 0.75 * br); add(0.5, 1.0, 0.9, 255, 160, 185, 0.5); add(0.0, 0.0, 0.7, 255, 205, 205, 0.3) }
            17 -> { setBase(105.0, 95.0, 100.0)
                add(0.05 + 0.08 * s(t, 1), 0.2 + 0.1 * s(t, 1, 1.0), 1.0, 0, 175, 195, 0.95); add(0.0, 0.8, 0.8, 20, 140, 175, 0.6)
                add(0.95 + 0.05 * s(t, 1, 2.0), 0.8 + 0.08 * s(t, 1, 3.0), 1.0, 255, 125, 35, 0.95); add(1.0, 0.2, 0.8, 255, 150, 60, 0.6) }
            18 -> { val p = 0.9 + 0.1 * s(t, 2); setBase(105.0, 95.0, 125.0)
                add(0.0, 0.5, 1.1, 40, 110, 255, p); add(0.0, 0.1, 0.7, 70, 150, 255, 0.6)
                add(1.0, 0.5, 1.1, 255, 150, 30, 1.8 - p); add(1.0, 0.9, 0.7, 255, 175, 60, 0.6) }
            19 -> { val f = clamp(0.85 + 0.15 * nz(t, 7.0, 4) + 0.06 * (nz(t, 17.0, 5) - 0.5), 0.6, 1.0)
                val f2 = clamp(0.88 + 0.12 * nz(t, 9.0, 6), 0.6, 1.0); setBase(165 * f, 82 * f, 18 * f)
                add(0.5 + 0.04 * (nz(t, 1.5, 7) - 0.5), 0.55, 1.1, 255, 175, 75, 0.8 * f); add(0.5, 0.95, 0.9, 255, 120, 30, 0.55 * f2) }
            20 -> { setBase(55.0, 80.0, 155.0)
                add(0.5, 0.0, 1.2, 70, 110, 215, 0.9); add(0.5 + 0.1 * s(t, 1), 1.0, 1.1, 255, 140, 80, 0.9 + 0.05 * s(t, 2)); add(0.15, 0.8, 0.7, 255, 110, 110, 0.4) }
            21 -> colourCycle(t)
            22 -> { val br = 0.95 + 0.05 * s(t, 1); setBase(62.0, 82.0, 135.0)
                add(0.78, 0.0, 0.9, 170, 200, 255, 0.6 * br); add(0.2, 0.9, 0.9, 70, 100, 190, 0.45); add(0.5, 0.5, 0.9, 120, 150, 215, 0.2) }
            23 -> concert(t)
            24 -> diya(t)
            25 -> rainy(t)
            26 -> { val br = 0.92 + 0.08 * s(t, 1); setBase(105 * br, 52 * br, 78 * br)
                add(0.5, 1.0, 1.1, 255, 150, 60, 0.7 * br); add(0.5, 0.6, 0.9, 255, 90, 130, 0.5 * br); add(0.5, 0.0, 1.1, 70, 100, 195, 0.7) }
            27 -> nightDrive(t)
            28 -> pool(t)
            else -> { setBase(150.0, 40.0, 110.0)
                add(0.5, 0.0, 1.1, 110, 60, 190, 0.8); add(0.5, 0.55, 1.0, 255, 60, 150, 0.8); add(0.5, 1.0, 1.2, 255, 140, 50, 0.9)
                add(0.5 + 0.1 * s(t, 1), 0.82, 0.3, 255, 200, 120, 0.8) }
        }
    }

    private fun thunder(t: Double) {
        var env = 0.0
        var tail = 0.0
        var x = 0.7
        for (st in strikes) for (k in st.dts.indices) {
            val age = t - st.t - st.dts[k]
            if (age < 0) continue
            val e = st.amps[k] * exp(-age * 16) * min(1.0, age / 0.012 + 0.15) * st.sc
            if (e > env) { env = e; x = st.x }
            tail = max(tail, st.amps[k] * 0.35 * st.sc * exp(-age * 3.2))
        }
        setBase(40 + env * 180 + tail * 40, 58 + env * 160 + tail * 40, 120 + env * 125 + tail * 40)
        add(0.2, 0.85, 1.0, 60, 100, 220, 0.4 + 0.1 * nz(t, 0.6, 1))
        add(x, 0.12, 0.9, 205, 225, 255, env)
        add(x, 0.3, 1.4, 120, 160, 255, env * 0.6 + tail * 0.5)
        add(1 - x, 0.7, 0.8, 90, 120, 230, tail * 0.5)
    }

    private fun campfire(t: Double) {
        val f1 = clamp(0.62 + 0.38 * nz(t, 8.0, 1) + 0.12 * (nz(t, 23.0, 2) - 0.5), 0.2, 1.0)
        val f2 = clamp(0.6 + 0.4 * nz(t, 9.0, 3), 0.2, 1.0)
        val f3 = clamp(0.6 + 0.4 * nz(t, 11.0, 4), 0.2, 1.0)
        val f4 = clamp(0.55 + 0.45 * nz(t, 14.0, 5), 0.2, 1.0)
        setBase(115.0, 36.0, 2.0)
        add(0.5 + 0.1 * (nz(t, 1.8, 6) - 0.5), 1.05, 0.95, 255, 100, 15, 0.9 * f1)
        add(0.25 + 0.1 * (nz(t, 2.2, 7) - 0.5), 1.0, 0.7, 255, 150, 30, 0.65 * f2)
        add(0.78 + 0.1 * (nz(t, 2.0, 8) - 0.5), 1.0, 0.7, 255, 60, 0, 0.65 * f3)
        add(0.5 + 0.06 * (nz(t, 3.1, 9) - 0.5), 0.82, 0.45, 255, 190, 70, 0.5 * f4)
        add(0.5, 0.15, 0.9, 200, 70, 5, 0.5 * f1)
    }

    private val tvPalette = arrayOf(
        intArrayOf(60, 200, 255), intArrayOf(0, 170, 190), intArrayOf(150, 215, 255),
        intArrayOf(30, 110, 200), intArrayOf(205, 240, 255), intArrayOf(10, 130, 150)
    )

    private fun tv(t: Double) {
        var i = scenes.size - 1
        while (i > 0 && scenes[i].t > t) i--
        val cur = scenes[i]
        val prev = scenes[(i + scenes.size - 1) % scenes.size]
        val e = t - cur.t
        val k = 1 - exp(-e * 16)
        val k2 = 1 - exp(-e * 4)
        val cc = tvPalette[cur.c]
        val pc = tvPalette[prev.c]
        val r = pc[0] + (cc[0] - pc[0]) * k
        val g = pc[1] + (cc[1] - pc[1]) * k
        val b = pc[2] + (cc[2] - pc[2]) * k
        val ci = prev.i + (cur.i - prev.i) * k
        val ci2 = prev.i * 0.7 + (cur.i * 0.7 - prev.i * 0.7) * k2
        val cx = prev.x + (cur.x - prev.x) * k2
        val c2 = tvPalette[cur.c2]
        setBase(15 + ci * 25, 62 + ci * 45, 105 + ci * 65)
        add(cx, 0.32, 1.1, r.toInt(), g.toInt(), b.toInt(), 0.95 * ci)
        add(0.45, 1.0, 0.8, c2, 0.55 * ci2)
        add(0.9, 0.7, 0.6, 20, 80, 120, 0.2)
    }

    private fun sirenEnv(p: Double): Double {
        var best = 0.0
        for (k in 0..2) {
            val a = p - k * 0.1
            if (a >= 0) best = max(best, exp(-a * 22))
        }
        return best
    }

    private fun siren(t: Double) {
        val cyc = t % 1.0
        val red = if (cyc < 0.5) sirenEnv(cyc) else 0.0
        val blue = if (cyc >= 0.5) sirenEnv(cyc - 0.5) else 0.0
        setBase(75 + red * 110, 0.0, 95 + blue * 110)
        add(0.0, 0.4, 1.0, 255, 20, 20, red); add(0.2, 0.85, 0.7, 255, 40, 30, red * 0.55)
        add(1.0, 0.4, 1.0, 30, 60, 255, blue); add(0.8, 0.85, 0.7, 40, 90, 255, blue * 0.55)
        add(0.5, 0.5, 1.0, 120, 0, 160, 0.3)
    }

    private fun golden(t: Double) {
        val br = 0.93 + 0.07 * nz(t, 0.4, 1)
        setBase(150.0, 70.0, 14.0)
        add(0.9 + 0.03 * s(t, 1), 0.1, 0.9, 255, 190, 90, 0.8 * br)
        add(0.78 + 0.04 * s(t, 1, 2.0), 0.0, 0.6, 255, 228, 150, 0.6 * br)
        add(0.2 + 0.05 * s(t, 1, 4.0), 0.95, 0.8, 255, 120, 30, 0.55)
        add(0.5 + 0.3 * s(t, 1), 0.5 + 0.2 * c(t, 1, 1.0), 0.5, 255, 210, 130, 0.22)
    }

    private fun neon(t: Double) {
        setBase(70.0, 8.0, 105.0)
        add(0.5 + 0.4 * s(t, 2), 0.3 + 0.25 * s(t, 3, 1.0), 0.6, 255, 20, 140, 0.9)
        add(0.5 + 0.4 * c(t, 2, 2.0), 0.6 + 0.3 * s(t, 3), 0.6, 0, 210, 255, 0.85)
        add(0.5 + 0.35 * s(t, 1, 4.0), 0.5 + 0.4 * c(t, 2), 0.65, 130, 40, 255, 0.65)
        val flick = if (nz(t, 1.3, 5) > 0.7 && nz(t, 30.0, 4) > 0.5) 0.15 else 1.0
        add(0.92, 0.22, 0.45, 255, 60, 200, 0.8 * flick)
        add(0.08, 0.72 + 0.05 * s(t, 3), 0.45, 0, 255, 230, 0.6 + 0.1 * nz(t, 4.0, 6))
        add(0.5, 0.95, 0.5, 255, 40, 120, 0.3 + 0.2 * s(t, 4))
    }

    private val bioPalette = arrayOf(
        intArrayOf(0, 255, 220), intArrayOf(0, 170, 255), intArrayOf(40, 255, 180), intArrayOf(0, 120, 200), intArrayOf(90, 255, 255)
    )

    private fun bio(t: Double) {
        setBase(0.0, 85.0, 110.0)
        add(0.5, -0.1, 1.2, 20, 110, 140, 0.5 + 0.15 * s(t, 2))
        for (i in 0 until 5) {
            val col = bioPalette[i]
            val q = s(t, 4 + (i % 3), i * 2.0)
            add(0.5 + 0.45 * s(t, 1 + (i % 2), i * 1.7), 0.5 + 0.45 * c(t, 1 + ((i + 1) % 2), i * 2.3), 0.4 + 0.12 * s(t, 2, i.toDouble()), col, 0.22 + 0.2 * q * q)
        }
        for (p in plank) {
            val age = mod(t - p.t, LOOP)
            val u = age / p.life
            if (u > 1) continue
            add(p.x, p.y - 0.06 * age, 0.2 + 0.15 * u, bioPalette[p.c], 0.8 * sin(PI * u))
        }
    }

    private fun welding(t: Double) {
        var on = false
        var g = 0.0
        for (a in arcs) {
            if (t >= a[0] && t < a[1]) { on = true; break }
            if (t >= a[1]) g = max(g, exp(-(t - a[1]) * 10))
        }
        if (on) {
            var i = 0.55 + 0.45 * nz(t, 60.0, 6)
            if (hash(floor(t * 60).toInt() * 17) < 0.12) i = 1.0
            g = i
        }
        setBase(38 + g * 110, 55 + g * 120, 112 + g * 125)
        val cx = 0.5 + 0.03 * (nz(t, 9.0, 7) - 0.5)
        add(cx, 0.6, 0.5 + 0.5 * g, 190, 215, 255, g)
        add(cx, 0.62, 0.22, 255, 255, 255, g * g)
        add(0.5, 0.5, 0.9, 70, 120, 255, 0.45 * g)
        var n = 0
        for (sp in sparks) {
            if (n >= 26) break
            val age = mod(t - sp.t, LOOP)
            if (age > 0.7) continue
            n++
            add(0.5 + cos(sp.a) * sp.v * age, 0.62 + sin(sp.a) * sp.v * age + 0.55 * age * age, 0.007, 255, 200, 120, 1 - age / 0.7, true)
        }
    }

    private fun headlights(t: Double) {
        var gl = 0.0
        add(0.08, 0.05, 0.6, 255, 190, 90, 0.25)
        add(0.9, 0.1, 0.5, 200, 230, 255, 0.18)
        for (car in cars) {
            val age = mod(t - car.t, LOOP)
            val u = age / car.dur
            if (u > 1) continue
            val bell = sin(PI * u).pow(1.5)
            val x = if (car.dir > 0) -0.4 + 1.8 * u else 1.4 - 1.8 * u
            val r = if (car.warm) 255 else 190
            val g = if (car.warm) 215 else 220
            val b = if (car.warm) 140 else 255
            add(x, car.y, 0.8, r, g, b, 0.95 * bell)
            add(x - car.dir * 0.12, car.y + 0.02, 0.35, 255, 255, 255, 0.55 * bell)
            add(x, 0.88, 0.6, r, g, b, 0.4 * bell)
            gl = max(gl, bell)
        }
        setBase(68 + gl * 170, 76 + gl * 160, 112 + gl * 130)
    }

    private fun tactical(t: Double) {
        val p = 0.5 + 0.5 * s(t, 6)
        val fl = if (nz(t, 40.0, 8) > 0.92) 0.5 else 1.0
        setBase(112 + 50 * p, 0.0, 0.0)
        add(0.5, 0.0, 1.0, 255, 15, 10, (0.35 + 0.65 * p) * fl)
        add(0.05, 0.55, 0.7, 255, 30, 20, (0.3 + 0.3 * p) * fl)
        add(0.95, 0.55, 0.7, 255, 30, 20, (0.3 + 0.3 * p) * fl)
        add(0.5 + 0.55 * s(t, 6), 0.55 + 0.1 * s(t, 3), 0.5, 255, 60, 40, 0.55)
    }

    private fun aurora(t: Double) {
        setBase(6.0, 60.0, 80.0)
        add(0.2 + 0.3 * s(t, 1), 0.15 + 0.1 * s(t, 2), 0.7, 70, 255, 150, 0.6 + 0.25 * s(t, 2))
        add(0.7 + 0.25 * s(t, 1, 2.0), 0.2 + 0.1 * s(t, 2, 1.0), 0.7, 40, 230, 190, 0.5)
        add(0.5 + 0.3 * s(t, 1, 4.0), 0.05, 0.65, 150, 80, 230, 0.4 + 0.2 * s(t, 2, 1.0))
        add(0.4 + 0.2 * s(t, 1), 0.38 + 0.08 * s(t, 2), 0.5, 120, 255, 170, 0.3 * (0.5 + 0.5 * s(t, 3)))
        add(0.5, 1.0, 0.8, 30, 90, 190, 0.5)
    }

    private fun alien(t: Double) {
        val g = 0.55 + 0.45 * nz(t, 1.7, 10)
        val m = if (nz(t, 8.0, 12) > 0.88) 0.2 else 1.0
        setBase(22.0, 100.0, 16.0)
        add(0.5 + 0.1 * s(t, 1), 0.35, 0.8, 130, 255, 40, 0.75 * g * m)
        add(0.2, 0.8, 0.6, 0, 255, 120, 0.45 * (0.5 + 0.5 * s(t, 2, 1.0)) * m)
        add(0.85, 0.6, 0.55, 190, 255, 60, 0.4 * nz(t, 1.1, 11) * m)
        add(0.5, ((t * 4 / LOOP) % 1) * 1.3 - 0.15, 0.4, 160, 255, 120, 0.45 * m)
    }

    private fun hsv(h0: Double, sat: Double, v: Double): IntArray {
        val h = mod(h0, 360.0) / 60
        val i = floor(h).toInt()
        val f = h - i
        val p = v * (1 - sat)
        val q = v * (1 - sat * f)
        val u = v * (1 - sat * (1 - f))
        val (r, g, b) = when (i) {
            0 -> Triple(v, u, p); 1 -> Triple(q, v, p); 2 -> Triple(p, v, u)
            3 -> Triple(p, q, v); 4 -> Triple(u, p, v); else -> Triple(v, p, q)
        }
        return intArrayOf((r * 255).toInt(), (g * 255).toInt(), (b * 255).toInt())
    }

    private fun colourCycle(t: Double) {
        val h = t / LOOP * 360
        val a = hsv(h, 0.75, 0.82)
        val b = hsv(h + 120, 0.8, 1.0)
        val cc = hsv(h + 240, 0.8, 1.0)
        setBase(a[0].toDouble(), a[1].toDouble(), a[2].toDouble())
        add(0.5 + 0.4 * s(t, 1), 0.3, 0.9, b, 0.6)
        add(0.5 + 0.4 * c(t, 1), 0.75, 0.9, cc, 0.6)
    }

    private fun concert(t: Double) {
        val beat = 0.9 + 0.1 * s(t, 15)
        setBase(80.0, 20.0, 110.0)
        add(0.5 + 0.4 * s(t, 2), 0.3 + 0.2 * s(t, 3, 1.0), 0.7, 255, 40, 170, 0.9 * beat)
        add(0.5 + 0.4 * c(t, 1, 1.0), 0.6 + 0.25 * s(t, 2), 0.7, 50, 90, 255, 0.9 * beat)
        add(0.5 + 0.35 * s(t, 1, 3.0), 0.5 + 0.35 * c(t, 3), 0.7, 150, 60, 255, 0.8)
        add(0.5 + 0.45 * c(t, 3, 2.0), 0.85, 0.5, 255, 150, 60, 0.45 * beat)
    }

    private fun diya(t: Double) {
        setBase(115.0, 48.0, 6.0)
        for (i in 0 until 5) {
            val f = clamp(0.8 + 0.2 * nz(t, 7.0 + i, i + 1), 0.5, 1.0)
            add(0.1 + i * 0.2, 0.97, 0.5, 255, 150, 30, 0.6 * f)
        }
        add(0.5, 0.45, 1.0, 255, 120, 25, 0.35)
        add(0.5, 0.05, 0.9, 190, 70, 10, 0.4)
        for (w in twinkles) {
            val tw = max(0.0, s(t, w.k, w.ph))
            add(w.x, w.y, 0.012, 255, 225, 150, tw.pow(6) * 0.9, true)
        }
    }

    private val rainX = doubleArrayOf(0.15, 0.35, 0.55, 0.72, 0.9)

    private fun rainy(t: Double) {
        setBase(70.0, 88.0, 115.0)
        add(0.5, 0.0, 1.2, 120, 150, 200, 0.6)
        for (i in 0 until 5) add(rainX[i], mod(t / LOOP * (1 + (i % 3)) + i * 0.21, 1.0) * 1.3 - 0.15, 0.3, 150, 185, 230, 0.35)
        add(0.25, 0.3, 0.5, 255, 190, 110, 0.35 + 0.1 * s(t, 3))
        add(0.7, 0.2, 0.45, 255, 150, 90, 0.3 + 0.1 * s(t, 2, 1.0))
        add(0.5, 0.65, 0.5, 120, 200, 255, 0.3 + 0.1 * s(t, 4, 2.0))
    }

    private fun nightDrive(t: Double) {
        val u = (t % 3) / 3
        val bell = sin(PI * u).pow(1.2)
        add(1.3 - 1.6 * u, 0.2, 0.55, 255, 140, 30, 0.7 * bell)
        add(1.3 - 1.6 * u, 0.5, 0.8, 255, 130, 40, 0.3 * bell)
        val v = (t % 5) / 5
        val b2 = sin(PI * v).pow(1.5)
        add(-0.3 + 1.6 * v, 0.55, 0.7, 170, 205, 255, 0.55 * b2)
        add(0.5, 1.0, 0.9, 40, 120, 200, 0.45)
        setBase(48 + 40 * bell + 15 * b2, 60 + 25 * bell + 25 * b2, 105 + 5 * bell + 20 * b2)
    }

    private val poolCols = arrayOf(intArrayOf(120, 255, 255), intArrayOf(60, 220, 255), intArrayOf(0, 200, 230))

    private fun pool(t: Double) {
        setBase(0.0, 120.0, 150.0)
        add(0.5, 0.0, 1.2, 150, 255, 255, 0.5)
        for (i in 0 until 8) {
            val q = s(t, 5 + (i % 4), i * 1.3)
            add(0.5 + 0.45 * s(t, 3 + (i % 3), i * 1.1), 0.5 + 0.45 * c(t, 4 + (i % 2), i * 0.9), 0.3, poolCols[i % 3], 0.3 + 0.25 * q * q)
        }
    }
}
