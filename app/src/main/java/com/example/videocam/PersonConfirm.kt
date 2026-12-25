package com.example.videocam

/**
 * The eye radial blur only starts once the eye-autofocus detection has found the same face in 10 consecutive frames and it
 * barely moved in that time (a person, not a passing object or a false hit). Stays confirmed until eye AF drops out.
 */
class PersonConfirm {
    private val n = 10
    private val xs = FloatArray(n); private val ys = FloatArray(n); private val ws = FloatArray(n)
    private var count = 0
    @Volatile var confirmed = false
        private set

    fun push(cx: Float, cy: Float, w: Float): Boolean {
        if (confirmed) return true
        val i = count % n
        xs[i] = cx; ys[i] = cy; ws[i] = w
        count++
        if (count >= n && spread(xs) < 0.08f && spread(ys) < 0.08f && spread(ws) < 0.05f) confirmed = true
        return confirmed
    }

    fun reset() { count = 0; confirmed = false }

    private fun spread(a: FloatArray): Float { var lo = a[0]; var hi = a[0]; for (v in a) { if (v < lo) lo = v; if (v > hi) hi = v }; return hi - lo }
}
