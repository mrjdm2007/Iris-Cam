package com.example.videocam

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Super steady mode: gyro based electronic stabilization, the same method used by Gyroflow and by phone makers'
 * "gyro EIS" (rotation-only camera model):
 *
 *  1. The gyroscope (200-500 Hz) is integrated into a device orientation quaternion with its own timestamps.
 *     Sensor timestamps and camera frame timestamps share one clock (CLOCK_BOOTTIME) when the camera reports
 *     SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME, which is checked before the mode is allowed.
 *  2. For every frame the orientation at the middle of its exposure is looked up (interpolated) and a SMOOTHED virtual
 *     camera orientation is kept (spherical low-pass; the smoothing relaxes while you pan on purpose).
 *  3. The frame is re-drawn as seen by the smoothed camera: every output pixel's ray is rotated by
 *     Q = M * (R_dev^T * R_smooth) * M^T (M = device axes -> camera axes) and projected back into the 4K picture with
 *     the lens intrinsics. Only a window of 1/[crop] of the 4K frame is used, the rest is the stabilization margin;
 *     if the correction would leave the picture it is reduced so the window never shows black.
 *  4. The correction is drawn on a small mesh (16 x 9 cells), which makes a rotation homography exact enough to be
 *     invisible while staying inside the plain texture pipeline of [CropRenderer].
 *
 * Optical and the camera's own electronic stabilization must be OFF while this runs (the camera then reports plain
 * sensor motion that the gyro describes exactly).
 */
class GyroStabilizer(
    ctx: Context,
    private val srcW: Int,
    private val srcH: Int,
    /** Focal length in pixels of the srcW x srcH stream (already including digital zoom). */
    private val focalPx: Float,
    /** CameraCharacteristics.SENSOR_ORIENTATION of the (rear) camera: 0, 90, 180 or 270. */
    sensorOrientation: Int,
    /** 1.25 = a window 1/1.25 of the frame is shown, the rest is margin. */
    private val crop: Float = 1.25f,
    /** Debug switch (Tools): inverts the correction if a phone turns out to need it. */
    private val invert: Boolean = false,
    /** Seconds of smoothing when the camera is still: longer = steadier but slower to follow (Subtle 0.4, Heavy 0.8). */
    private val tauStill: Double = 0.40,
    /** Rolling shutter skew: time from the first to the last picture row in ns (0 = unknown, no row correction). */
    private val skewNs: () -> Long = { 0L }
) : SensorEventListener {

    private val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyro: Sensor? = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val thread = HandlerThread("gyro-stab").apply { start() }
    private val handler = Handler(thread.looper)

    // ----- gyro history: cumulative orientation quaternions at gyro timestamps -----
    private val cap = 4096
    private val times = LongArray(cap)
    private val quats = DoubleArray(cap * 4)
    private var head = 0 // next write
    private var count = 0
    private var q = doubleArrayOf(1.0, 0.0, 0.0, 0.0) // device orientation (w, x, y, z)
    private var lastT = 0L
    private val lock = Any()

    // ----- smoothed virtual camera -----
    private var qs: DoubleArray? = null
    private var lastFrameT = 0L
    private var lastFrameQ: DoubleArray? = null

    /** Device axes -> camera axes (rear camera). Rows are the camera x / y / z axes written in device coordinates. */
    private val m: Array<DoubleArray> = when (sensorOrientation) {
        0 -> arrayOf(doubleArrayOf(1.0, 0.0, 0.0), doubleArrayOf(0.0, -1.0, 0.0), doubleArrayOf(0.0, 0.0, -1.0))
        90 -> arrayOf(doubleArrayOf(0.0, -1.0, 0.0), doubleArrayOf(-1.0, 0.0, 0.0), doubleArrayOf(0.0, 0.0, -1.0))
        180 -> arrayOf(doubleArrayOf(-1.0, 0.0, 0.0), doubleArrayOf(0.0, 1.0, 0.0), doubleArrayOf(0.0, 0.0, -1.0))
        else -> arrayOf(doubleArrayOf(0.0, 1.0, 0.0), doubleArrayOf(1.0, 0.0, 0.0), doubleArrayOf(0.0, 0.0, -1.0))
    }

    val available: Boolean get() = gyro != null

    @Volatile
    var samples = 0L
        private set

    fun start() {
        gyro?.let { sm.registerListener(this, it, 2500, handler) } // 400 Hz when the phone allows it
    }

    fun stop() {
        try {
            sm.unregisterListener(this)
        } catch (_: Throwable) {
        }
        thread.quitSafely()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onSensorChanged(e: SensorEvent) {
        val t = e.timestamp
        if (lastT == 0L) {
            lastT = t
            push(t)
            return
        }
        val dt = (t - lastT) / 1e9
        lastT = t
        if (dt <= 0.0 || dt > 0.1) {
            push(t)
            return
        }
        val wx = e.values[0].toDouble()
        val wy = e.values[1].toDouble()
        val wz = e.values[2].toDouble()
        val mag = sqrt(wx * wx + wy * wy + wz * wz)
        if (mag > 1e-9) {
            val half = mag * dt / 2.0
            val s = sin(half) / mag
            val dq = doubleArrayOf(cos(half), wx * s, wy * s, wz * s)
            q = normalize(mul(q, dq)) // body-frame rates: orientation * increment
        }
        push(t)
    }

    private fun push(t: Long) {
        synchronized(lock) {
            times[head] = t
            for (i in 0 until 4) quats[head * 4 + i] = q[i]
            head = (head + 1) % cap
            if (count < cap) count++
        }
        samples++
    }

    /** Device orientation at [t] (interpolated); the newest sample if [t] is later than all of them. */
    private fun orientationAt(t: Long): DoubleArray? {
        synchronized(lock) {
            if (count < 4) return null
            val newest = (head - 1 + cap) % cap
            if (t >= times[newest]) return doubleArrayOf(quats[newest * 4], quats[newest * 4 + 1], quats[newest * 4 + 2], quats[newest * 4 + 3])
            var lo = 0
            var hi = count - 1
            val oldest = (head - count + cap) % cap
            fun idx(i: Int) = (oldest + i) % cap
            if (t <= times[idx(0)]) return doubleArrayOf(quats[idx(0) * 4], quats[idx(0) * 4 + 1], quats[idx(0) * 4 + 2], quats[idx(0) * 4 + 3])
            while (hi - lo > 1) {
                val mid = (lo + hi) / 2
                if (times[idx(mid)] <= t) lo = mid else hi = mid
            }
            val a = idx(lo)
            val b = idx(hi)
            val span = (times[b] - times[a]).toDouble()
            val f = if (span <= 0.0) 0.0 else (t - times[a]) / span
            val qa = doubleArrayOf(quats[a * 4], quats[a * 4 + 1], quats[a * 4 + 2], quats[a * 4 + 3])
            val qb = doubleArrayOf(quats[b * 4], quats[b * 4 + 1], quats[b * 4 + 2], quats[b * 4 + 3])
            return slerp(qa, qb, f)
        }
    }

    // ----- quaternion helpers (w, x, y, z) -----
    private fun mul(a: DoubleArray, b: DoubleArray) = doubleArrayOf(
        a[0] * b[0] - a[1] * b[1] - a[2] * b[2] - a[3] * b[3],
        a[0] * b[1] + a[1] * b[0] + a[2] * b[3] - a[3] * b[2],
        a[0] * b[2] - a[1] * b[3] + a[2] * b[0] + a[3] * b[1],
        a[0] * b[3] + a[1] * b[2] - a[2] * b[1] + a[3] * b[0]
    )

    private fun conj(a: DoubleArray) = doubleArrayOf(a[0], -a[1], -a[2], -a[3])

    private fun normalize(a: DoubleArray): DoubleArray {
        val n = sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2] + a[3] * a[3])
        return if (n < 1e-12) doubleArrayOf(1.0, 0.0, 0.0, 0.0) else doubleArrayOf(a[0] / n, a[1] / n, a[2] / n, a[3] / n)
    }

    private fun slerp(a: DoubleArray, b0: DoubleArray, t: Double): DoubleArray {
        var b = b0
        var d = a[0] * b[0] + a[1] * b[1] + a[2] * b[2] + a[3] * b[3]
        if (d < 0.0) {
            b = doubleArrayOf(-b[0], -b[1], -b[2], -b[3])
            d = -d
        }
        if (d > 0.9995) return normalize(doubleArrayOf(a[0] + t * (b[0] - a[0]), a[1] + t * (b[1] - a[1]), a[2] + t * (b[2] - a[2]), a[3] + t * (b[3] - a[3])))
        val th = acos(d.coerceIn(-1.0, 1.0))
        val s = sin(th)
        val wa = sin((1 - t) * th) / s
        val wb = sin(t * th) / s
        return doubleArrayOf(wa * a[0] + wb * b[0], wa * a[1] + wb * b[1], wa * a[2] + wb * b[2], wa * a[3] + wb * b[3])
    }

    private fun angleOf(a: DoubleArray): Double = 2.0 * acos(abs(a[0]).coerceIn(0.0, 1.0))

    private fun toMatrix(a: DoubleArray): Array<DoubleArray> {
        val w = a[0]; val x = a[1]; val y = a[2]; val z = a[3]
        return arrayOf(
            doubleArrayOf(1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w)),
            doubleArrayOf(2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w)),
            doubleArrayOf(2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y))
        )
    }

    /** Q = M * R * M^T */
    private fun toCameraFrame(r: Array<DoubleArray>): Array<DoubleArray> {
        val t = Array(3) { DoubleArray(3) }
        for (i in 0 until 3) for (j in 0 until 3) {
            var s = 0.0
            for (k in 0 until 3) s += m[i][k] * r[k][j]
            t[i][j] = s
        }
        val out = Array(3) { DoubleArray(3) }
        for (i in 0 until 3) for (j in 0 until 3) {
            var s = 0.0
            for (k in 0 until 3) s += t[i][k] * m[j][k] // times M^T
            out[i][j] = s
        }
        return out
    }

    // ----- mesh -----
    private val cols = 24
    private val rows = 14
    private val meshBuf: FloatBuffer = ByteBuffer.allocateDirect(cols * rows * 6 * 4 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val px = FloatArray((cols + 1) * (rows + 1) * 2)   // output clip positions
    private val rawD = FloatArray((cols + 1) * (rows + 1) * 2) // offsets from the picture centre in pixels (x right, y down)
    private val outTc = FloatArray((cols + 1) * (rows + 1) * 2)
    private val nVerts = (cols + 1) * (rows + 1)
    private val rowQ = Array(nVerts) { doubleArrayOf(1.0, 0.0, 0.0, 0.0) }

    val vertexCount: Int get() = cols * rows * 6

    /**
     * Builds the triangle mesh for one frame. [baseQuad] is the 4 corner list (x, y, s, t) x 4 that [CropRenderer] draws
     * as a strip, [tm] the SurfaceTexture transform of this frame, [frameTsNs] its SurfaceTexture timestamp and
     * [midOffsetNs] the time from that timestamp to the middle of the picture's exposure (half the exposure time plus
     * half the rolling shutter skew). Returns null while there is no gyro data yet (the plain picture is drawn).
     * Vertices carry final texture coordinates, so the caller draws them with an identity texture matrix.
     */
    fun buildMesh(baseQuad: FloatArray, tm: FloatArray, frameTsNs: Long, midOffsetNs: Long): FloatBuffer? {
        val tMid = frameTsNs + midOffsetNs
        val qNow = orientationAt(tMid) ?: return null
        // --- smoothed virtual camera ---
        val prevS = qs
        val prevT = lastFrameT
        val prevQ = lastFrameQ
        val smooth: DoubleArray
        if (prevS == null || prevT == 0L || prevQ == null) {
            smooth = qNow
        } else {
            val dt = ((tMid - prevT) / 1e9).coerceIn(0.001, 0.2)
            val rate = angleOf(mul(conj(prevQ), qNow)) / dt // rad/s of real camera motion
            // still camera: long smoothing (0.40 s); deliberate pan: short (0.10 s) so the picture follows you
            val tau = tauStill - (tauStill - 0.10) * (rate / 0.6).coerceIn(0.0, 1.0)
            val alpha = 1.0 - exp(-dt / tau)
            smooth = slerp(prevS, qNow, alpha)
        }
        qs = smooth
        lastFrameT = tMid
        lastFrameQ = qNow

        // --- base geometry of the output mesh ---
        var vi = 0
        for (j in 0..rows) {
            val b = j / rows.toFloat()
            for (i in 0..cols) {
                val a = i / cols.toFloat()
                val x0 = lerp2(baseQuad[0], baseQuad[4], baseQuad[8], baseQuad[12], a, b)
                val y0 = lerp2(baseQuad[1], baseQuad[5], baseQuad[9], baseQuad[13], a, b)
                val s0 = lerp2(baseQuad[2], baseQuad[6], baseQuad[10], baseQuad[14], a, b)
                val t0 = lerp2(baseQuad[3], baseQuad[7], baseQuad[11], baseQuad[15], a, b)
                // sampler coordinates after the SurfaceTexture transform = raw picture coordinates (x right, y DOWN)
                val sx = tm[0] * s0 + tm[4] * t0 + tm[12]
                val sy = tm[1] * s0 + tm[5] * t0 + tm[13]
                px[vi] = x0; px[vi + 1] = y0
                rawD[vi] = (sx - 0.5f) * srcW / crop
                rawD[vi + 1] = (sy - 0.5f) * srcH / crop
                vi += 2
            }
        }
        // --- rolling shutter: every vertex is sampled from a picture row that was exposed at its OWN time, so the
        // orientation of the real camera is looked up per vertex (twice: the row depends on the correction and vice versa)
        val skew = skewNs()
        for (v in 0 until nVerts) rowQ[v] = qNow
        if (skew > 0L) {
            for (iter in 0 until 2) {
                for (v in 0 until nVerts) {
                    val rc = correction(rowQ[v], smooth, 1.0)
                    projectVertex(v, rc)
                    val sy = outTc[v * 2 + 1].coerceIn(0f, 1f) // picture row (0 = first row read out)
                    rowQ[v] = orientationAt(tMid + ((sy - 0.5f) * skew).toLong()) ?: qNow
                }
            }
        }
        // --- apply the correction, reduced if the window would leave the picture ---
        var applied = false
        for (step in 0..5) {
            val k = 1.0 - step / 5.0 // 1, 0.8, ... 0
            var ok = true
            for (v in 0 until nVerts) {
                val rc = correction(rowQ[v], smooth, k)
                if (!projectVertex(v, rc)) ok = false
            }
            if (ok || step == 5) {
                applied = true
                break
            }
        }
        if (!applied) for (v in 0 until nVerts) projectVertex(v, correction(qNow, qNow, 0.0))

        // --- triangles ---
        meshBuf.clear()
        val stride = cols + 1
        for (j in 0 until rows) for (i in 0 until cols) {
            val v00 = (j * stride + i) * 2
            val v10 = v00 + 2
            val v01 = ((j + 1) * stride + i) * 2
            val v11 = v01 + 2
            fun put(v: Int) {
                meshBuf.put(px[v]); meshBuf.put(px[v + 1]); meshBuf.put(outTc[v]); meshBuf.put(outTc[v + 1])
            }
            put(v00); put(v10); put(v01)
            put(v10); put(v11); put(v01)
        }
        meshBuf.position(0)
        return meshBuf
    }

    private fun lerp2(c0: Float, c1: Float, c2: Float, c3: Float, a: Float, b: Float): Float =
        (c0 * (1 - a) + c1 * a) * (1 - b) + (c2 * (1 - a) + c3 * a) * b

    /** Correction matrix in the camera frame for a row seen at orientation [real], towards the smoothed [smooth], scaled by [k]. */
    private fun correction(real: DoubleArray, smooth: DoubleArray, k: Double): Array<DoubleArray> {
        var qd = normalize(mul(conj(real), smooth))
        if (invert) qd = conj(qd)
        val part = if (k >= 0.999) qd else if (k <= 0.001) doubleArrayOf(1.0, 0.0, 0.0, 0.0) else slerp(doubleArrayOf(1.0, 0.0, 0.0, 0.0), qd, k)
        return toCameraFrame(toMatrix(part))
    }

    /** Projects mesh vertex [v] through [rc]; false if it lands outside the picture. */
    private fun projectVertex(v: Int, rc: Array<DoubleArray>): Boolean {
        val f = focalPx.toDouble()
        val vi = v * 2
        val x = rawD[vi].toDouble()
        val y = rawD[vi + 1].toDouble()
        val rx = rc[0][0] * x + rc[0][1] * y + rc[0][2] * f
        val ry = rc[1][0] * x + rc[1][1] * y + rc[1][2] * f
        val rz = rc[2][0] * x + rc[2][1] * y + rc[2][2] * f
        val zz = if (rz < 1e-6) 1e-6 else rz
        val sx = (f * rx / zz / srcW + 0.5).toFloat()
        val sy = (f * ry / zz / srcH + 0.5).toFloat()
        outTc[vi] = sx
        outTc[vi + 1] = sy
        return sx in 0f..1f && sy in 0f..1f
    }
}
