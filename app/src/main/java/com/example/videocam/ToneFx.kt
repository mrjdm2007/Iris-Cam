package com.example.videocam

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Grading helpers shared by the preview, the recording shader and the photo passes:
 *  - Highlight roll-off (before the LUT): a soft shoulder above 0.75 luma that also takes over-range values from the
 *    contrast / gain stage instead of clipping them. 1 = Reinhard-style knee, 2 = filmic (exponential shoulder plus a gentle
 *    toe). Hue is kept because the colour is scaled by the luma ratio.
 *  - Skin-tone protection (hue vector lock): pixels on the skin line (the I axis of YIQ) keep their original hue angle
 *    while the LUT still sets their brightness and saturation, blended back by 20 / 30 / 40 %. In recording with portrait
 *    blur on it is limited to the subject by the portrait alpha.
 */
object ToneFx {
    /** Video highlight reduction: 0 = off; larger pulls bright areas down more. */
    @Volatile var hlc = 0f
    @Volatile var roll: () -> Int = { 0 }
    @Volatile var skin: () -> Int = { 0 }
    @Volatile var purk: () -> Int = { 0 }

    private val SKIN = floatArrayOf(0f, 0.2f, 0.3f, 0.4f)
    fun skinAmount() = SKIN[skin().coerceIn(0, 3)]

    val ROLL_NAMES = listOf("Off", "Soft (natural)", "Filmic (stronger, deeper shadows)")
    val PURK_NAMES = listOf("Off", "Subtle · red −5%, blue +3%", "Medium · red −7.5%, blue +4.5%", "Strong · red −10%, blue +6%")
    val SKIN_NAMES = listOf("Off", "20% hue lock", "30% hue lock", "40% hue lock")

    // skin line: 0.1 rad from the I axis; window +-0.25 rad solid, fading out by +-0.5 rad (cos 0.9689 / 0.8776)
    private const val SK_C = 0.995004f
    private const val SK_S = 0.099833f

    const val GLSL = "uniform float uRoll;uniform float uSkin;uniform float uPurk;" +
        "uniform float uHlc;vec3 hlc(vec3 c){if(uHlc<=0.0)return c;float L=dot(c,vec3(0.2126,0.7152,0.0722));" +
        "if(L<=0.7)return c;float x=(L-0.7)/0.3;return c*((0.7+0.3*x/(1.0+uHlc*x))/L);}" +
        "vec3 rollOff(vec3 c){float L=dot(c,vec3(0.2126,0.7152,0.0722));float n=L;" +
        "float k=uRoll<1.5?0.68:0.56;float a=uRoll<1.5?0.10:0.20;" +
        "if(L>k){float x=(L-k)/(1.0-k);float w=k+(1.0-k)/(1.0+a);" +
        "n=x<=1.0?k+(1.0-k)*x/(1.0+a*x):w+(1.0-w)*(1.0-exp(-3.0*(x-1.0)));}" +
        "if(uRoll>1.5&&L<0.1){n=L*(0.88+0.12*smoothstep(0.0,0.1,L));}" +
        "vec3 o=c*(n/max(L,0.0001));o=mix(vec3(n),o,1.0-0.25*smoothstep(0.8,1.0,n));" +
        "float m=max(o.r,max(o.g,o.b));if(m>1.0&&m>n){o=vec3(n)+(o-vec3(n))*((1.0-min(n,1.0))/(m-n));}return o;}" +
        "vec3 skinLock(vec3 pre,vec3 post,float alpha){" +
        "float I0=0.596*pre.r-0.274*pre.g-0.322*pre.b;float Q0=0.211*pre.r-0.523*pre.g+0.312*pre.b;" +
        "float ch=length(vec2(I0,Q0));float cs=dot(vec2(I0,Q0),vec2(0.995004,0.099833))/max(ch,0.0001);" +
        "float L=dot(pre,vec3(0.299,0.587,0.114));" +
        "float m=smoothstep(0.8776,0.9689,cs)*smoothstep(0.03,0.07,ch)*(1.0-smoothstep(0.28,0.40,ch))" +
        "*smoothstep(0.08,0.2,L)*(1.0-smoothstep(0.92,1.0,L))*alpha*uSkin;" +
        "if(m<0.002)return post;" +
        "float Y=dot(post,vec3(0.299,0.587,0.114));" +
        "float I1=0.596*post.r-0.274*post.g-0.322*post.b;float Q1=0.211*post.r-0.523*post.g+0.312*post.b;" +
        "vec2 d=vec2(I0,Q0)/max(ch,0.0001)*length(vec2(I1,Q1));" +
        "vec3 keep=vec3(Y+0.956*d.x+0.621*d.y,Y-0.272*d.x-0.647*d.y,Y-1.106*d.x+1.703*d.y);" +
        "return mix(post,keep,m);}" +
        // Purkinje shift: strictly below 0.15 luma, red down, blue / cyan up, shadow saturation down (fades to nothing at 0.15)
        "vec3 purkinje(vec3 c){float Y=dot(c,vec3(0.2126,0.7152,0.0722));float w=1.0-smoothstep(0.09,0.15,Y);if(w<0.001)return c;" +
        "float rr=uPurk<1.5?0.05:(uPurk<2.5?0.075:0.10);float bb=uPurk<1.5?0.03:(uPurk<2.5?0.045:0.06);float ss=uPurk<1.5?0.08:(uPurk<2.5?0.12:0.16);" +
        "c.r*=1.0-rr*w;c.b*=1.0+bb*w;c.g*=1.0+bb*0.4*w;" +
        "float y2=dot(c,vec3(0.2126,0.7152,0.0722));return mix(vec3(y2),c,1.0-ss*w);}"

    // ---- CPU mirrors for photos ----
    private fun smooth(a: Float, b: Float, x: Float): Float { val t = ((x - a) / (b - a)).coerceIn(0f, 1f); return t * t * (3f - 2f * t) }

    fun rollOffCpu(r: Float, g: Float, b: Float, level: Int, out: FloatArray) {
        val l = 0.2126f * r + 0.7152f * g + 0.0722f * b
        val knee = if (level < 2) 0.68f else 0.56f
        if (l <= knee && (level < 2 || l >= 0.1f)) { out[0] = r; out[1] = g; out[2] = b; return } // untouched range
        var n = l
        if (l > knee) {
            val a = if (level < 2) 0.10f else 0.20f
            val x = (l - knee) / (1f - knee)
            val white = knee + (1f - knee) / (1f + a)
            n = if (x <= 1f) knee + (1f - knee) * x / (1f + a * x) else white + (1f - white) * (1f - exp(-3f * (x - 1f)))
        }
        if (level >= 2 && l < 0.1f) n = l * (0.88f + 0.12f * smooth(0f, 0.1f, l))
        val k = n / max(l, 0.0001f)
        val keep = 1f - 0.25f * smooth(0.8f, 1f, n) // colour fades gently near white
        out[0] = n + (r * k - n) * keep; out[1] = n + (g * k - n) * keep; out[2] = n + (b * k - n) * keep
        val top = maxOf(out[0], out[1], out[2])
        if (top > 1f && top > n) for (i in 0..2) out[i] = n + (out[i] - n) * ((1f - minOf(n, 1f)) / (top - n))
    }

    /** [out] = post with the skin-line pixels' hue locked back toward pre (same maths as skinLock in GLSL). */
    fun skinLockCpu(pr: Float, pg: Float, pb: Float, qr: Float, qg: Float, qb: Float, amount: Float, out: FloatArray) {
        val i0 = 0.596f * pr - 0.274f * pg - 0.322f * pb
        val q0 = 0.211f * pr - 0.523f * pg + 0.312f * pb
        val ch = sqrt(i0 * i0 + q0 * q0)
        val cs = (i0 * SK_C + q0 * SK_S) / max(ch, 0.0001f)
        if (ch <= 0.03f || ch >= 0.40f || cs <= 0.8776f) { out[0] = qr; out[1] = qg; out[2] = qb; return } // not on the skin line
        val l = 0.299f * pr + 0.587f * pg + 0.114f * pb
        val m = smooth(0.8776f, 0.9689f, cs) * smooth(0.03f, 0.07f, ch) * (1f - smooth(0.28f, 0.40f, ch)) *
            smooth(0.08f, 0.2f, l) * (1f - smooth(0.92f, 1f, l)) * amount
        if (m < 0.002f) { out[0] = qr; out[1] = qg; out[2] = qb; return }
        val y = 0.299f * qr + 0.587f * qg + 0.114f * qb
        val i1 = 0.596f * qr - 0.274f * qg - 0.322f * qb
        val q1 = 0.211f * qr - 0.523f * qg + 0.312f * qb
        val k = sqrt(i1 * i1 + q1 * q1) / max(ch, 0.0001f)
        val di = i0 * k; val dq = q0 * k
        out[0] = qr + (y + 0.956f * di + 0.621f * dq - qr) * m
        out[1] = qg + (y - 0.272f * di - 0.647f * dq - qg) * m
        out[2] = qb + (y - 1.106f * di + 1.703f * dq - qb) * m
    }
}
