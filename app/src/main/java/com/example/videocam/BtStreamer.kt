package com.example.videocam

import java.io.DataInputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Camera side: controls and status travel over Bluetooth, picture and sound over Wi-Fi. */
class BtStreamer(
    private val control: BtLink,
    private val state: ((String) -> Unit) -> Unit,
    private val onCommand: (String, String) -> Unit,
    private val onClosed: () -> Unit,
    private val snapshot: (hd: Boolean, quality: Int, done: (ByteArray?) -> Unit) -> Boolean,
    private val h264: () -> Boolean,
    private val grade: () -> PreviewGrade,
    private val rotation: () -> Int,
    private val clips: () -> ByteArray,
    private val clip: (Long) -> Pair<Long, java.io.InputStream>?
) {
    @Volatile private var copying = -1L

    /** Sends one clip in small pieces, waiting for the link so the live picture keeps moving. */
    private fun copy(link: BtLink, id: Long) {
        copying = id
        if (id < 0) return
        Thread {
            runCatching {
                clip(id)?.second?.use { input ->
                    val buf = ByteArray(128 * 1024)
                    fun piece(n: Int) = java.nio.ByteBuffer.allocate(8 + n).putLong(id).put(buf, 0, n).array()
                    while (running && link.alive && copying == id) {
                        if (link.pending() > 1) { Thread.sleep(5); continue }
                        val n = input.read(buf)
                        if (n < 0) { link.send(BtLink.CLIP_DATA, piece(0)); break }
                        if (n > 0) link.send(BtLink.CLIP_DATA, piece(n))
                    }
                }
            }
        }.start()
    }

    @Volatile private var h264Failed = false
    @Volatile private var running = true
    @Volatile private var video: BtLink? = null
    private var server: ServerSocket? = null
    private var offeredAt = 0L
    @Volatile private var ackAt = 0L
    /** Why the camera side is paused (app in background, settings open), or null while live. */
    @Volatile var pause: String? = null
    @Volatile private var viewerAway = false
    @Volatile private var heard = System.currentTimeMillis()
    @Volatile private var hd = true
    @Volatile private var quality = 86
    @Volatile private var weak = false
    private val inFlight = AtomicInteger(0)
    private val sentTimes = java.util.concurrent.ConcurrentLinkedQueue<Long>()

    fun start() {
        heard = System.currentTimeMillis()
        control.onMessage = { type, data ->
            heard = System.currentTimeMillis()
            if (type == BtLink.WANT_VIDEO) { // data: 1 = the monitor has no video connection
                viewerAway = false
                if ((video?.alive != true || data.firstOrNull() == 1.toByte()) && System.currentTimeMillis() - offeredAt > 2500) offerVideo()
            }
            if (type == BtLink.PAUSE) viewerAway = true
            if (type == BtLink.CMD) String(data).split('\n').let { if (it.size == 2) { if (it[0] == "monres") hd = it[1] == "1080" else onCommand(it[0], it[1]) } }
        }
        control.onClosed = { onClosed() }
        Thread {
            while (running && control.alive) {
                // the monitor pings while it is watching; silence means the link is half-dead
                if (!viewerAway && System.currentTimeMillis() - heard > 10_000) { control.close(); break }
                val why = pause
                if (control.pending() > 2) { Thread.sleep(200); continue } // Bluetooth is behind: skip, don't pile up
                if (why == null) state { control.send(BtLink.STATE, it.toByteArray()) }
                else control.send(BtLink.STATE, org.json.JSONObject().put("paused", why).toString().toByteArray())
                Thread.sleep(400)
            }
        }.start()
        Thread { pictureLoop() }.start()
    }

    /** Microphone samples (48 kHz mono), sent over Wi-Fi with the picture. Dropped when the link is busy, to stay live. */
    fun pushAudio(pcm: ByteArray, n: Int) {
        val v = video?.takeIf { it.alive } ?: return
        if (pause == null && !viewerAway && v.pending() < 16) v.send(BtLink.AUDIO, Adpcm.encode(pcm, n))
    }

    fun stop(sayBye: Boolean = false) {
        running = false
        control.onClosed = {}
        if (sayBye) control.bye() else control.close()
        video?.close()
        runCatching { server?.close() }
    }

    private fun addresses(): List<String> = LanCameras.localAddresses()

    /** Opens a one-time port and tells the monitor, over Bluetooth, where to connect. */
    private fun offerVideo() {
        offeredAt = System.currentTimeMillis()
        video?.close()
        runCatching { server?.close() }
        val s = ServerSocket(0).also { server = it; it.soTimeout = 15_000 }
        val token = UUID.randomUUID().toString()
        Thread {
            runCatching {
                val sock = s.accept()
                sock.soTimeout = 3000
                val got = ByteArray(token.length).also { DataInputStream(sock.getInputStream()).readFully(it) }
                if (String(got) != token) { sock.close(); return@runCatching }
                sock.soTimeout = 0
                sock.tcpNoDelay = true
                sock.sendBufferSize = 512 * 1024
                sock.trafficClass = 0x88 // ask the network to treat this as video
                inFlight.set(0)
                sentTimes.clear()
                val link = BtLink(sock.getInputStream(), sock.getOutputStream(), sock, control.peer)
                link.onMessage = { type, data -> if (type == BtLink.ACK) acknowledged() else if (type == BtLink.PING) link.send(BtLink.PING, data)
                    else if (type == BtLink.CLIPS) Thread { runCatching { link.send(BtLink.CLIPS, clips()) } }.start()
                    else if (type == BtLink.CLIP_GET && data.size == 8) copy(link, java.nio.ByteBuffer.wrap(data).long) }
                video = link
                link.start()
            }
            runCatching { s.close() }
        }.start()
        control.send(BtLink.WIFI, "${s.localPort} $token ${addresses().joinToString(" ")}".toByteArray())
    }

    /** Lower the JPEG quality when pictures take long to arrive, raise it again when the network is quick. */
    private fun acknowledged() {
        val now = System.currentTimeMillis()
        ackAt = now
        val took = now - (sentTimes.poll() ?: now)
        quality = if (took > 250) (quality - 4).coerceAtLeast(60) else if (took < 140) (quality + 1).coerceAtMost(92) else quality
        if (quality <= 60) weak = true else if (quality >= 85) weak = false
        inFlight.updateAndGet { maxOf(0, it - 1) }
    }

    private fun pictureLoop() {
        try {
            while (running && control.alive) {
                val v = video?.takeIf { it.alive }
                if (v == null || pause != null || viewerAway) { Thread.sleep(100); continue }
                if (h264() && !h264Failed) {
                    try {
                        H264Sender.run(v, grade, rotation, { hd }) { running && pause == null && !viewerAway && video === v && h264() }
                    } catch (e: Exception) {
                        android.util.Log.w("IrisCam", "H.264 failed, using JPEG", e)
                        h264Failed = true
                    }
                    Thread.sleep(100)
                    continue
                }
                val start = System.currentTimeMillis()
                // at most 4 pictures on their way, so delay can't pile up
                if (inFlight.get() >= 4 && start - ackAt > 1500) { inFlight.set(0); sentTimes.clear(); ackAt = start }
                if (inFlight.get() < 4) {
                    inFlight.incrementAndGet()
                    val captured = snapshot(hd && !weak, quality) { jpeg ->
                        if (jpeg != null && v.alive) { sentTimes.add(System.currentTimeMillis()); v.send(BtLink.JPEG, jpeg) }
                        else inFlight.updateAndGet { maxOf(0, it - 1) }
                    }
                    if (!captured) inFlight.updateAndGet { maxOf(0, it - 1) }
                }
                Thread.sleep((33 - (System.currentTimeMillis() - start)).coerceAtLeast(5)) // 30 fps at most
            }
        } catch (t: Throwable) {
            android.util.Log.w("IrisCam", "Monitor video failed", t)
            control.close()
        }
    }
}
