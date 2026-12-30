package com.example.videocam

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import android.os.SystemClock
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Live load numbers for the on-screen readout.
 * CPU: whole-phone load from /proc/stat when Android lets the app read it, otherwise this app's share of all cores.
 * GPU: the phone's own counter when one can be read (Adreno / Mali / MediaTek nodes), otherwise an estimate from how
 *      long the app's own GL passes (preview + recorder) take per second. [gpuEstimated] tells which one it is.
 * RAM: share of the phone's memory in use.
 */
object SysStats {
    /** Nanoseconds the app's GL passes spent drawing (added by the preview and recorder renderers). */
    val gpuNs = AtomicLong()

    @Volatile var cpu = 0
    @Volatile var gpu = 0
    @Volatile var ram = 0 // this app, MB
    @Volatile var ramParts = "" // where it sits
    private var ramAt = -5000L
    @Volatile var temp = 0f // battery, Celsius
    @Volatile var gpuEstimated = true

    private var lastWall = 0L
    private var lastProc = 0L
    private var lastGpuNs = 0L
    private var lastTotal = 0L
    private var lastIdle = 0L
    private var procStatOk = true

    private val gpuNodes = listOf(
        "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage",
        "/sys/kernel/ged/hal/gpu_utilization",
        "/sys/module/ged/parameters/gpu_loading",
        "/sys/class/misc/mali0/device/utilisation",
        "/sys/devices/platform/soc/soc:mali/utilisation"
    )
    private var gpuNode: String? = null
    private var gpuScanned = false

    private fun firstInt(text: String): Int? = Regex("\\d+").find(text)?.value?.toIntOrNull()

    private fun readGpuNode(): Int? {
        if (!gpuScanned) {
            gpuScanned = true
            gpuNode = gpuNodes.firstOrNull { runCatching { File(it).canRead() && File(it).readText().isNotBlank() }.getOrDefault(false) }
        }
        val node = gpuNode ?: return null
        return runCatching { firstInt(File(node).readText()) }.getOrNull()?.coerceIn(0, 100)
    }

    private fun readSystemCpu(): Int? {
        if (!procStatOk) return null
        return try {
            val line = File("/proc/stat").bufferedReader().use { it.readLine() } ?: return null
            val p = line.trim().split(Regex("\\s+")).drop(1).mapNotNull { it.toLongOrNull() }
            if (p.size < 5) { procStatOk = false; return null }
            val idle = p[3] + p.getOrElse(4) { 0L }
            val total = p.sum()
            val dt = total - lastTotal
            val di = idle - lastIdle
            lastTotal = total
            lastIdle = idle
            if (dt <= 0L || lastTotal == dt) null else (100L * (dt - di) / dt).toInt().coerceIn(0, 100)
        } catch (_: Throwable) {
            procStatOk = false
            null
        }
    }

    /** Call about once a second. */
    fun update(ctx: Context) {
        val wall = SystemClock.elapsedRealtime()
        val proc = Process.getElapsedCpuTime()
        val dWall = wall - lastWall
        if (lastWall != 0L && dWall > 200L) {
            val sys = readSystemCpu()
            cpu = sys ?: (100L * (proc - lastProc) / (dWall * Perf.total())).toInt().coerceIn(0, 100)
            val real = readGpuNode()
            val g = gpuNs.get()
            if (real != null) {
                gpu = real
                gpuEstimated = false
            } else {
                gpu = (100L * (g - lastGpuNs) / (dWall * 1_000_000L)).toInt().coerceIn(0, 100)
                gpuEstimated = true
            }
            lastGpuNs = g
        } else {
            readSystemCpu()
            lastGpuNs = gpuNs.get()
        }
        lastWall = wall
        lastProc = proc
        val mi = ActivityManager.MemoryInfo()
        (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(mi)
        if (android.os.SystemClock.elapsedRealtime() - ramAt >= 5000L) {
            ramAt = android.os.SystemClock.elapsedRealtime()
            val m = android.os.Debug.MemoryInfo()
            android.os.Debug.getMemoryInfo(m)
            ram = m.totalPss / 1024
            fun part(k: String) = (m.getMemoryStat("summary.$k")?.toIntOrNull() ?: 0) / 1024
            ramParts = "(java ${part("java-heap")} · native ${part("native-heap")} · gfx ${part("graphics")})"
        }
        val bat = ctx.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        temp = (bat?.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
    }
}
