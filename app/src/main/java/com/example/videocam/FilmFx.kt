package com.example.videocam

import android.graphics.Bitmap
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Real-film texture for the four vintage film looks (ids 36..39): animated luminance-weighted grain with a little
 * colour noise, plus, in video, the artifacts of a running print: frame-to-frame exposure flicker, vertical scratches
 * and dust specks that change every frame. Photos get the grain, a soft vignette and a few dust specks.
 * The preview shader, the recorder shader and the still-photo path all use the same numbers, so they match.
 */
object FilmFx {
    fun isFilm(id: Int) = id in CineLut.FILM_ROSE..CineLut.FILM_LAVENDER

    /** Grain strength (0..~0.1) for a look id; 0 = no film texture. */
    /** User's "Film grain" amount from the Looks panel, 0..1 (1 = the full vintage grain). */
    @Volatile
    var userScale: Float = 1f

    /** Look intensity slider 0..1 (video or photo, whichever mode is active): scales every film effect, not just the LUT colour. */
    @Volatile
    var intensity: () -> Float = { 1f }

    /** The user's vignette slider 0..1 for the selected film look; 0 for every other look. */
    @Volatile
    var vignette: () -> Float = { 0f }

    fun grain(id: Int): Float = userScale * intensity() * when (id) {
        CineLut.FILM_ROSE -> 0.070f
        CineLut.FILM_TEAL -> 0.085f
        CineLut.FILM_MIST -> 0.060f
        CineLut.FILM_LAVENDER -> 0.065f
        else -> 0f
    }

    /** Running-film artifacts (flicker, scratches, dust) strength 0..1 for video. */
    /** Film print artifacts (flicker, scratches, dust), scaled by the look intensity. */
    fun artifacts(id: Int): Float = if (isFilm(id)) intensity() else 0f

    /** GLSL helpers; [uFilm] = (grain, seconds, artifacts, 0). Add `uniform vec4 uFilm;` to the shader. */
    const val GLSL =
        "float fh11(float p){p=fract(p*0.1031);p*=p+33.33;p*=p+p;return fract(p);}" +
        "float fh21(vec2 p){vec3 q=fract(vec3(p.xyx)*0.1031);q+=dot(q,q.yzx+33.33);return fract((q.x+q.y)*q.z);}" +
        "uniform float uVig;" +
        "vec3 filmFx(vec3 c,vec2 fc,vec2 uv){" +
        "c*=1.0-0.75*uVig*smoothstep(0.06,0.5,dot(uv-0.5,uv-0.5));" +
        "float gr=uFilm.x;if(gr<=0.0&&uFilm.z<=0.0)return c;" +
        "float az=uFilm.z;" +
        "float seed=floor(uFilm.y*24.0);float cs=max(uFilm.w,1.0);" +
        "float l=dot(c,vec3(0.2126,0.7152,0.0722));" +
        "vec2 cell=floor(fc/cs);" +
        "float n=fh21(cell+seed*17.31)-0.5;float n2=fract(n*7.13+0.37)-0.5;" +
        "float w=gr*(0.35+1.3*l*(1.0-l)*2.0);" +
        "c+=(vec3(n)+vec3(n2*0.5,0.0,-n2*0.5))*w*2.0;" +
        "c*=1.0-0.18*clamp(gr*14.0,0.0,1.0)*dot(uv-0.5,uv-0.5);" +
        "if(az>0.0){" +
        "c*=1.0+(fh11(seed*3.7)-0.5)*0.05*az;" +
        "float sx=fh11(seed*1.3+2.0);float on=step(0.72,fh11(seed*5.1));" +
        "c+=on*smoothstep(0.0013,0.0,abs(uv.x-sx))*0.16*az*(0.5+0.5*fh11(floor(uv.y*40.0)+seed));" +
        "vec2 sc=uv*vec2(34.0,60.0);vec2 ce=floor(sc);vec2 cp=fract(sc);" +
        "if(fh21(ce+seed*13.0)>0.993){vec2 ctr=vec2(fh21(ce+1.7),fh21(ce+9.1));" +
        "float dd=length((cp-ctr)*vec2(1.0,0.57));float s=smoothstep(0.13,0.04,dd);" +
        "float lit=step(0.5,fh21(ce+4.3));c=mix(c,vec3(0.04+0.86*lit),s*0.75*az);}" +
        "}" +
        "return clamp(c,0.0,1.0);}"

    private fun hash(x: Int, y: Int, s: Int): Float {
        var h = x * 374761393 + y * 668265263 + s * 1274126177
        h = (h xor (h ushr 13)) * 1274126177
        h = h xor (h ushr 16)
        return (h and 0xFFFFFF) / 16777215f
    }

    /** Film texture for a saved still. Returns [src] untouched for non-film looks. */
    fun applyPhoto(src: Bitmap, id: Int): Bitmap {
        val gr = grain(id)
        if (gr <= 0f && !isFilm(id)) return src
        val bmp = if (src.isMutable) src else Deep.copy(src)
        val deep = Deep.isDeep(bmp)
        val w = bmp.width
        val h = bmp.height
        val cellSize = max(1, (max(w, h) / 1500f).toInt())
        val seed = (System.nanoTime() and 0xFFFF).toInt()
        val cx = w / 2f
        val cy = h / 2f
        val inv = 1f / (cx * cx + cy * cy)
        val band = 16
        val userVig = vignette()
        Perf.parallelFor((h + band - 1) / band) { bi ->
            val y0 = bi * band
            val rows = min(band, h - y0)
            // RGB floats of this band, from either precision
            val row = IntArray(if (deep) 0 else w * rows)
            val wide = if (deep) Deep.readRows(bmp, y0, rows) else FloatArray(0)
            if (!deep) bmp.getPixels(row, 0, w, 0, y0, w, rows)
            for (idx in 0 until w * rows) {
                val x = idx % w
                val y = y0 + idx / w
                val dy = (y - cy)
                val p = if (deep) 0 else row[idx]
                var r = if (deep) wide[idx * 4] else ((p shr 16) and 0xFF) / 255f
                var g = if (deep) wide[idx * 4 + 1] else ((p shr 8) and 0xFF) / 255f
                var b = if (deep) wide[idx * 4 + 2] else (p and 0xFF) / 255f
                val l = 0.2126f * r + 0.7152f * g + 0.0722f * b
                val gx = x / cellSize
                val gy = y / cellSize
                val n = hash(gx, gy, seed) - 0.5f
                val n2 = ((n * 7.13f + 0.37f) % 1f) - 0.5f
                val wgt = gr * (0.35f + 2.6f * l * (1f - l)) * 2f
                val r2 = ((x - cx) * (x - cx) + dy * dy) * inv
                val t = ((0.5f * r2 - 0.06f) / 0.44f).coerceIn(0f, 1f)
                val vig = (1f - 0.09f * min(1f, gr * 14f) * r2) * (1f - 0.75f * userVig * t * t * (3f - 2f * t))
                r = (r + (n + n2 * 0.5f) * wgt) * vig
                g = (g + n * wgt) * vig
                b = (b + (n - n2 * 0.5f) * wgt) * vig
                if (deep) {
                    wide[idx * 4] = r; wide[idx * 4 + 1] = g; wide[idx * 4 + 2] = b
                } else row[idx] = (p and 0xFF000000.toInt()) or
                    ((r.coerceIn(0f, 1f) * 255f + 0.5f).toInt() shl 16) or
                    ((g.coerceIn(0f, 1f) * 255f + 0.5f).toInt() shl 8) or
                    (b.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            }
            if (deep) Deep.writeRows(bmp, y0, rows, wide)
            else synchronized(bmp) { bmp.setPixels(row, 0, w, 0, y0, w, rows) }
        }
        // a handful of dust specks, like a scanned negative
        val rnd = java.util.Random(seed.toLong())
        val specks = (max(3, (w.toLong() * h / 2_500_000L).toInt() * 4) * intensity()).toInt()
        val rad = max(1.5f, w / 1800f)
        for (i in 0 until specks) {
            val px = rnd.nextInt(w)
            val py = rnd.nextInt(h)
            val rr = rad * (0.6f + rnd.nextFloat())
            val white = rnd.nextBoolean()
            val ir = rr.toInt() + 1
            if (deep) {
                val v = if (white) 235 else 12
                android.graphics.Canvas(bmp).drawCircle(px.toFloat(), py.toFloat(), rr,
                    android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.argb(115, v, v, v) })
                continue
            }
            for (yy in max(0, py - ir)..min(h - 1, py + ir)) for (xx in max(0, px - ir)..min(w - 1, px + ir)) {
                val d = sqrt(((xx - px) * (xx - px) + (yy - py) * (yy - py)).toFloat())
                if (d > rr) continue
                val a = (1f - d / rr) * 0.7f
                val p = bmp.getPixel(xx, yy)
                val tr = if (white) 235 else 12
                val rch = (((p shr 16) and 0xFF) * (1 - a) + tr * a).toInt()
                val gch = (((p shr 8) and 0xFF) * (1 - a) + tr * a).toInt()
                val bch = ((p and 0xFF) * (1 - a) + tr * a).toInt()
                bmp.setPixel(xx, yy, (p and 0xFF000000.toInt()) or (rch shl 16) or (gch shl 8) or bch)
            }
        }
        return bmp
    }
}
