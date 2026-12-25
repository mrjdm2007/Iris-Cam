package com.example.videocam

import java.util.concurrent.ForkJoinPool
import java.util.stream.IntStream

/**
 * Performance setting (TOOLS > Performance). [cores] = 0 means Auto (every core is used); 1..N limits how many
 * worker threads the app's heavy work uses: photo processing (colour pipeline), the portrait mask merge and the
 * portrait video analysis. Lower values run cooler, higher values are faster. Takes effect on the next photo / recording.
 */
object Perf {
    @Volatile var cores = 0

    /** Digital gain for exposure beyond the camera's own EV range (1 = none). Read by the preview and recorder shaders. */
    @Volatile var evGain = 1f

    /** Tiny digital gain that makes the gentle exposure glide continuous between the sensor's ISO steps (1 = none). */
    @Volatile var gentleGain = 1f

    fun total(): Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)

    /** Threads the heavy work may use right now. */
    fun workers(): Int = if (cores in 1..total()) cores else total()

    private var pool: ForkJoinPool? = null
    private var poolSize = 0

    @Synchronized
    private fun fj(): ForkJoinPool {
        val n = workers()
        val p = pool
        if (p != null && poolSize == n) return p
        p?.shutdown()
        return ForkJoinPool(n).also { pool = it; poolSize = n }
    }

    /** Runs [body] for 0 until [n] in parallel on at most [workers] threads. */
    fun parallelFor(n: Int, body: (Int) -> Unit) {
        if (n <= 0) return
        if (workers() <= 1) {
            for (i in 0 until n) body(i)
            return
        }
        fj().submit { IntStream.range(0, n).parallel().forEach { body(it) } }.get()
    }
}
