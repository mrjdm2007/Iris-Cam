package com.example.videocam

import android.content.Context
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.RggbChannelVector

/** Custom white balance, stored per lens. It stays until Auto white balance is turned back on. */
object WbStore {
    private fun prefs(c: Context) = c.getSharedPreferences("wb_cal", Context.MODE_PRIVATE)

    fun auto(c: Context) = prefs(c).getBoolean("auto", true)
    fun setAuto(c: Context, on: Boolean) = prefs(c).edit().putBoolean("auto", on).apply()

    /** The all-lenses camera (5) borrows the main lens's calibration. */
    private fun key(c: Context, id: String): String? =
        if (prefs(c).contains("g_$id")) id else if (LensStore.load(c).let { id == LensStore.all } && prefs(c).contains("g_${LensStore.main}")) LensStore.main else null

    fun active(c: Context, id: String) = !auto(c) && key(c, id) != null

    fun save(c: Context, id: String, g: RggbChannelVector, t: ColorSpaceTransform) {
        val m = IntArray(18).also { t.copyElements(it, 0) }
        prefs(c).edit()
            .putString("g_$id", "${g.red},${g.greenEven},${g.greenOdd},${g.blue}")
            .putString("t_$id", m.joinToString(","))
            .putLong("at_$id", System.currentTimeMillis())
            .apply()
    }

    fun apply(c: Context, b: CaptureRequest.Builder, id: String) {
        if (auto(c)) return
        val k = key(c, id) ?: return
        runCatching {
            val g = prefs(c).getString("g_$k", null)!!.split(",").map { it.toFloat() }
            val t = prefs(c).getString("t_$k", null)!!.split(",").map { it.toInt() }.toIntArray()
            b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
            b.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, ColorSpaceTransform(t))
            b.set(CaptureRequest.COLOR_CORRECTION_GAINS, RggbChannelVector(g[0], g[1], g[2], g[3]))
        }
    }

    fun lensAge(c: Context, id: String): Long? = prefs(c).getLong("at_$id", 0L).takeIf { it > 0 }?.let { (System.currentTimeMillis() - it) / 86_400_000L }

    private fun current(k: String) = k.startsWith("g_") || k.startsWith("t_") || k.startsWith("at_")
    fun profiles(c: Context) = prefs(c).all.keys.filter { it.startsWith("p:") }.map { it.split(":")[1] }.distinct().sorted()

    fun saveProfile(c: Context, name: String) = copy(c, "", "p:$name:", current = true)

    fun load(c: Context, name: String) {
        val e = prefs(c).edit()
        prefs(c).all.keys.filter(::current).forEach { e.remove(it) }
        e.apply()
        copy(c, "p:$name:", "", current = false)
        setAuto(c, false)
    }

    fun delete(c: Context, name: String) {
        val e = prefs(c).edit()
        prefs(c).all.keys.filter { it.startsWith("p:$name:") }.forEach { e.remove(it) }
        e.apply()
    }

    private fun copy(c: Context, from: String, to: String, current: Boolean) {
        val e = prefs(c).edit()
        if (current) prefs(c).all.keys.filter { it.startsWith(to) }.forEach { e.remove(it) }
        prefs(c).all.forEach { (k, v) ->
            if (if (current) current(k) else k.startsWith(from)) {
                val key = to + k.removePrefix(from)
                if (v is String) e.putString(key, v) else if (v is Long) e.putLong(key, v)
            }
        }
        e.apply()
    }

    /** Days since the oldest lens calibration, or null if nothing is calibrated. */
    fun ageDays(c: Context): Long? = prefs(c).all.filterKeys { it.startsWith("at_") }.values
        .mapNotNull { it as? Long }.minOrNull()?.let { (System.currentTimeMillis() - it) / 86_400_000L }
}
